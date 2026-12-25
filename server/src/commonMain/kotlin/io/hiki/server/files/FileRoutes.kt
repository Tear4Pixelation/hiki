package io.hiki.server.files

import io.hiki.core.files.FileAccess
import io.hiki.core.files.FileApi
import io.hiki.core.files.FileCheck
import io.hiki.core.files.FileErrors
import io.hiki.core.files.FileId
import io.hiki.core.files.FileIds
import io.hiki.core.files.FileInfo
import io.hiki.core.files.FileNames
import io.hiki.core.files.FileNamesAnswer
import io.hiki.core.files.FileNamesRequest
import io.hiki.core.files.FileRules
import io.hiki.core.files.FileStates
import io.hiki.core.files.ImageFormat
import io.hiki.core.files.ImageRules
import io.hiki.core.files.ImageSniffer
import io.hiki.core.files.PendingFile
import io.hiki.core.files.RenameFile
import io.hiki.core.model.PageId
import io.hiki.core.model.isValidUuid
import io.hiki.core.operations.HikiJson
import io.hiki.core.sync.FeedScope
import io.hiki.core.sync.ScopeLevel
import io.hiki.core.sync.SyncApi
import io.hiki.core.sync.SyncErrors
import io.hiki.server.DeviceGate
import io.hiki.server.dosLimits
import io.hiki.server.refuseTooManyRequests
import io.hiki.server.respondError
import io.hiki.server.respondOutgoing
import io.hiki.server.workspaces.OpenWorkspace
import io.hiki.server.workspaces.Workspaces
import io.hiki.server.workspaces.receiveJson
import io.hiki.server.workspaces.refuseOverQuota
import io.hiki.server.workspaces.withWorkspace
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.utils.io.readRemaining
import kotlin.time.Clock
import kotlinx.io.readByteArray
import kotlinx.serialization.SerializationException

/** The route of one file under a workspace. */
internal const val FILE_ROUTE = "${SyncApi.WORKSPACE_PREFIX}/{workspaceId}/files/{fileId}"

/** The files of a workspace. */
internal const val FILES_ROUTE = "${SyncApi.WORKSPACE_PREFIX}/{workspaceId}/files"

/** How long the uploader may read a file no page names yet (its block may still be in its outbox). */
internal const val UPLOADER_GRACE_MILLIS: Long = 24L * 60 * 60 * 1000

/** The most a variant upload may be: the largest original. */
private const val VARIANT_MAX_BYTES: Long = ImageRules.MAX_UPLOAD_BYTES

/** `Retry-After` of an upload that found no server-wide slot in time (F4). */
private val UPLOAD_RETRY = kotlin.time.Duration.parse("5s")

/**
 * The file routes (docs/files.md §6, docs/images.md §6), all through [withWorkspace] (an unlisted workspace is 404).
 * With `?page=`, the page the file is shown on or inserted into:
 *
 * - **read** (`GET`, `GET info`): View on the page and a block of it references the file, or the uploader within
 *   [UPLOADER_GRACE_MILLIS]; anything else is 404 `notFound`, as for a file that doesn't exist;
 * - **upload** (`PUT`, `PUT pending`): Edit on the page; the quota check runs before the body is read;
 * - **variants** (`PUT variants/{width}`): the original's uploader only, first write wins.
 *
 * Without it (never for link sessions, whose holders have no Files page) the rights of docs/files.md §4 decide
 * ([io.hiki.core.files.FileAccess] over [DeviceGate.fileUse]), as they do for the list, renaming, keeping and deleting;
 * uploading on Files needs a workspace role of Editor or higher.
 *
 * Every byte response is inert: an image's sniffed type or `application/octet-stream` (never the client's), `nosniff`, a
 * sandboxed CSP that allows nothing, `attachment`, and same-origin only (images.md §9).
 */
fun Route.fileRoutes(workspaces: Workspaces, localMode: Boolean, clock: Clock = Clock.System) {
    val now = { clock.now().toEpochMilliseconds() }
    route(FILE_ROUTE) {
        put {
            call.withWorkspace(workspaces, localMode) { open, principalKey ->
                val id = fileIdOrRespond() ?: return@withWorkspace
                val home = uploadHomeOrRespond(open, principalKey) ?: return@withWorkspace
                if (refuseOverQuota(open.service)) return@withWorkspace
                val declared = request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
                if (declared != null && declared > FileRules.MAX_UPLOAD_BYTES) return@withWorkspace respondError(HttpStatusCode.PayloadTooLarge, FileErrors.FILE_TOO_LARGE)
                val nonce = request.headers[FileApi.NONCE_HEADER]?.let(FileIds::nonceOf)
                    ?: return@withWorkspace respondError(HttpStatusCode.BadRequest, FileErrors.FILE_ID_MISMATCH)
                val name = request.headers[FileApi.NAME_HEADER]?.let { FileApi.decodeName(it) ?: return@withWorkspace respondError(HttpStatusCode.UnprocessableEntity, FileErrors.FILE_NAME_INVALID) }
                // Security review 2026-11-28 F4: a rate per principal and a few server-wide slots for the bodies in memory.
                val limits = dosLimits
                if (limits != null) {
                    limits.takeUpload(principalKey)?.let { wait -> return@withWorkspace refuseTooManyRequests(wait) }
                    if (!limits.enterUploadSlot()) return@withWorkspace refuseTooManyRequests(UPLOAD_RETRY)
                }
                try {
                    val bytes = receiveChannel().readRemaining(FileRules.MAX_UPLOAD_BYTES + 1).readByteArray()
                    // Other uploads may have filled the workspace while this one was read.
                    if (refuseOverQuota(open.service)) return@withWorkspace
                    val image = when (val check = FileRules.check(bytes)) {
                        is FileCheck.Ok -> check.image
                        is FileCheck.TooLarge -> return@withWorkspace respondError(HttpStatusCode.PayloadTooLarge, FileErrors.FILE_TOO_LARGE)
                        FileCheck.Empty -> return@withWorkspace respondError(HttpStatusCode.BadRequest, FileErrors.FILE_ID_MISMATCH)
                    }
                    if (!FileIds.matches(id, nonce, bytes)) return@withWorkspace respondError(HttpStatusCode.BadRequest, FileErrors.FILE_ID_MISMATCH)
                    val store = FileStore(open.service, now)
                    val outcome = store.put(id, nonce, bytes, image, principalKey, home, name.orEmpty())
                    if (outcome == PutOutcome.Deleted) return@withWorkspace respondError(HttpStatusCode.Gone, FileErrors.FILE_DELETED)
                    val stored = store.file(id) ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                    val readable = Readable(stored, (home as? FileHome.Page)?.pageId, store.facts(stored))
                    respondFileInfo(open.service.gateFor(principalKey), readable, store.describe(stored), if (outcome == PutOutcome.Created) HttpStatusCode.Created else HttpStatusCode.OK)
                } finally {
                    limits?.releaseUploadSlot()
                }
            }
        }
        get {
            call.withWorkspace(workspaces, localMode) { open, principalKey ->
                val id = fileIdOrRespond() ?: return@withWorkspace
                val store = FileStore(open.service, now)
                val readable = readableFileOrRespond(open, principalKey, store, id, now) ?: return@withWorkspace
                val file = readable.file
                if (file.isDeleted) return@withWorkspace respondError(HttpStatusCode.Gone, FileErrors.FILE_DELETED)
                if (!file.isReady) return@withWorkspace respondError(HttpStatusCode.NotFound, FileErrors.FILE_PENDING)
                val gate = open.service.gateFor(principalKey)
                val width = request.queryParameters[FileApi.WIDTH_PARAMETER]?.toIntOrNull()?.takeIf { it > 0 && file.info != null }
                val variant = width?.let { store.variantFor(id, it) }
                if (variant != null) {
                    response.header(FileApi.VARIANT_WIDTH_HEADER, variant.width.toString())
                    respondInert(gate, readable, variant.bytes, variant.mimeType, "${id.value}-${variant.width}")
                    return@withWorkspace
                }
                val bytes = store.bytes(file) ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                respondInert(gate, readable, bytes, file.servedType, id.value)
            }
        }
        get("info") {
            call.withWorkspace(workspaces, localMode) { open, principalKey ->
                val id = fileIdOrRespond() ?: return@withWorkspace
                val store = FileStore(open.service, now)
                val readable = readableFileOrRespond(open, principalKey, store, id, now) ?: return@withWorkspace
                respondFileInfo(open.service.gateFor(principalKey), readable, store.describe(readable.file))
            }
        }
        put("pending") {
            call.withWorkspace(workspaces, localMode) { open, principalKey ->
                val id = fileIdOrRespond() ?: return@withWorkspace
                if (uploadHomeOrRespond(open, principalKey) == null) return@withWorkspace
                if (refuseOverQuota(open.service)) return@withWorkspace
                val body = receiveChannel().readRemaining(SyncApi.MAX_BODY_BYTES).readByteArray().decodeToString()
                val pending = try {
                    HikiJson.client.decodeFromString(PendingFile.serializer(), body)
                } catch (failure: SerializationException) {
                    return@withWorkspace respondError(HttpStatusCode.BadRequest, "invalidBody")
                } catch (failure: IllegalArgumentException) {
                    return@withWorkspace respondError(HttpStatusCode.BadRequest, "invalidBody")
                }
                FileStore(open.service, now).declarePending(id, pending, principalKey)
                respondOutgoing(DeviceGate.emptyBody(), HttpStatusCode.NoContent)
            }
        }
        put("variants/{width}") {
            call.withWorkspace(workspaces, localMode) { open, principalKey ->
                val id = fileIdOrRespond() ?: return@withWorkspace
                val width = parameters["width"]?.toIntOrNull() ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                val store = FileStore(open.service, now)
                val file = store.file(id)?.takeIf { it.isReady && it.createdBy == principalKey }
                    ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                if (refuseOverQuota(open.service)) return@withWorkspace
                // F4 (2026-11-28): variants count against the uploader's upload rate and share the upload slots.
                val limits = dosLimits
                if (limits != null) {
                    limits.takeUpload(principalKey)?.let { wait -> return@withWorkspace refuseTooManyRequests(wait) }
                    if (!limits.enterUploadSlot()) return@withWorkspace refuseTooManyRequests(UPLOAD_RETRY)
                }
                try {
                    val bytes = receiveChannel().readRemaining(VARIANT_MAX_BYTES + 1).readByteArray()
                    val original = file.info ?: return@withWorkspace respondError(HttpStatusCode.UnprocessableEntity, FileErrors.VARIANT_INVALID)
                    val variant = ImageSniffer.sniff(bytes)
                    if (!ImageRules.acceptsVariant(original, file.byteSize, width, variant, bytes.size.toLong())) {
                        return@withWorkspace respondError(HttpStatusCode.UnprocessableEntity, FileErrors.VARIANT_INVALID)
                    }
                    if (!store.putVariant(id, width, variant!!.height, variant.format.mimeType, bytes)) {
                        return@withWorkspace respondError(HttpStatusCode.Conflict, FileErrors.VARIANT_EXISTS)
                    }
                    respondOutgoing(DeviceGate.emptyBody(), HttpStatusCode.Created)
                } finally {
                    limits?.releaseUploadSlot()
                }
            }
        }
        post("rename") {
            call.withWorkspace(workspaces, localMode) { open, principalKey ->
                val id = fileIdOrRespond() ?: return@withWorkspace
                val body = receiveJson(RenameFile.serializer()) ?: return@withWorkspace
                val store = FileStore(open.service, now)
                val name = FileNames.clean(body.name)
                if (name == null) {
                    // Only someone who sees the file learns that the name was the problem.
                    val seen = store.file(id)?.takeIf { !it.isDeleted && it.isReady && FileAccess.maySee(open.service.gateFor(principalKey).fileUse(store.facts(it))) }
                    return@withWorkspace if (seen == null) respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND) else respondError(HttpStatusCode.UnprocessableEntity, FileErrors.FILE_NAME_INVALID)
                }
                val change = doneOrRespond(store.rename(id, principalKey, name)) ?: return@withWorkspace
                workspaces.onFilesChanged(open, change.facts)
                respondFileEntry(open, principalKey, store, id, now)
            }
        }
        post("keep") {
            call.withWorkspace(workspaces, localMode) { open, principalKey ->
                val id = fileIdOrRespond() ?: return@withWorkspace
                val store = FileStore(open.service, now)
                doneOrRespond(store.keep(id, principalKey)) ?: return@withWorkspace
                workspaces.onFileSettled(open.id, id)
                respondFileEntry(open, principalKey, store, id, now)
            }
        }
        delete {
            call.withWorkspace(workspaces, localMode) { open, principalKey ->
                val id = fileIdOrRespond() ?: return@withWorkspace
                val change = doneOrRespond(FileStore(open.service, now).delete(id, principalKey)) ?: return@withWorkspace
                workspaces.onFilesChanged(open, change.facts)
                workspaces.onFileSettled(open.id, id)
                respondOutgoing(DeviceGate.emptyBody(), HttpStatusCode.NoContent)
            }
        }
    }
    get(FILES_ROUTE) {
        call.withWorkspace(workspaces, localMode) { open, principalKey ->
            val files = FileStore(open.service, now).listFacts()
            response.header(HttpHeaders.CacheControl, "no-store")
            respondOutgoing(open.service.gateFor(principalKey).fileList(files, now()), HttpStatusCode.OK)
        }
    }
    post("$FILES_ROUTE/names") {
        call.withWorkspace(workspaces, localMode) { open, principalKey ->
            val body = receiveJson(FileNamesRequest.serializer()) ?: return@withWorkspace
            if (body.ids.size > FileNamesRequest.MAX_IDS) return@withWorkspace respondError(HttpStatusCode.BadRequest, "invalidBody")
            val pageId = body.pageId.takeIf(::isValidUuid)?.let(::PageId)?.takeIf { FeedScope.page(it) in open.service.visibilityOf(principalKey).levels }
                ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
            val store = FileStore(open.service, now)
            val shown = store.idsOnPage(pageId)
            val asked = body.ids.mapNotNullTo(LinkedHashSet()) { id -> FileId.parse(id)?.takeIf { it in shown } }
            val stored = store.filesOf(asked).associateBy { (file, _) -> file.id }
            val answer = asked.map { id -> stored[id]?.let { (file, variants) -> store.describe(file, variants) } ?: store.describe(undeclared(id, author = null, now()), emptyList()) }
            val outgoing = open.service.gateFor(principalKey).fileNames(pageId, FileNamesAnswer(answer))
                ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
            response.header(HttpHeaders.CacheControl, "no-store")
            respondOutgoing(outgoing, HttpStatusCode.OK)
        }
    }
}

/** The done change, or answers why not (404 for a file the caller can't see) and null. */
private suspend fun ApplicationCall.doneOrRespond(change: FileChange): FileChange.Done? {
    when (change) {
        is FileChange.Done -> return change
        FileChange.Hidden -> respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        FileChange.Deleted -> respondError(HttpStatusCode.Gone, FileErrors.FILE_DELETED)
        FileChange.Forbidden -> respondError(HttpStatusCode.Forbidden, FileErrors.FILE_FORBIDDEN)
    }
    return null
}

/** File [id] as it is now, as a [io.hiki.core.files.FileEntry] for this principal. */
private suspend fun ApplicationCall.respondFileEntry(open: OpenWorkspace, principalKey: String, store: FileStore, id: FileId, now: () -> Long) {
    val facts = store.file(id)?.takeIf { it.isReady }?.let { store.facts(it) }
    val outgoing = facts?.let { open.service.gateFor(principalKey).fileEntry(it, now()) } ?: return respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
    response.header(HttpHeaders.CacheControl, "no-store")
    respondOutgoing(outgoing, HttpStatusCode.OK)
}

/** The path's file id, or answers 404 and null. */
private suspend fun ApplicationCall.fileIdOrRespond(): FileId? {
    val id = parameters["fileId"]?.let(FileId::parse)
    if (id == null) respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
    return id
}

/** The `?page=` the principal sees, with its level; else null (no answer sent). */
private fun ApplicationCall.pageLevel(open: OpenWorkspace, principalKey: String): Pair<PageId, ScopeLevel>? {
    val pageId = request.queryParameters[FileApi.PAGE_PARAMETER]?.takeIf(::isValidUuid)?.let(::PageId) ?: return null
    val level = open.service.visibilityOf(principalKey).levels[FeedScope.page(pageId)] ?: return null
    return pageId to level
}

/** True if the request names a page, or must: a link holder's access is its page. */
private fun ApplicationCall.isPageBound(principalKey: String): Boolean =
    request.queryParameters[FileApi.PAGE_PARAMETER] != null || principalKey.startsWith("l:")

/** Where an upload goes: `?page=` if the principal may edit it, else Files for an Editor or Admin; or answers why not and null. */
private suspend fun ApplicationCall.uploadHomeOrRespond(open: OpenWorkspace, principalKey: String): FileHome? {
    if (isPageBound(principalKey)) return editablePageOrRespond(open, principalKey)?.let { FileHome.Page(it) }
    if (open.service.gateFor(principalKey).mayUploadOnFiles) return FileHome.Files
    respondError(HttpStatusCode.Forbidden, READ_ONLY)
    return null
}

/** The `?page=` if the principal may edit it; else answers 404 (hidden) or 403 `readOnly` and null. */
private suspend fun ApplicationCall.editablePageOrRespond(open: OpenWorkspace, principalKey: String): PageId? {
    val (pageId, level) = pageLevel(open, principalKey) ?: run {
        respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        return null
    }
    if (level.ordinal < ScopeLevel.Edit.ordinal) {
        respondError(HttpStatusCode.Forbidden, READ_ONLY)
        return null
    }
    return pageId
}

/** A file the principal may read: on page [pageId], or (null) by the rights of docs/files.md §4 over [facts]. */
private class Readable(val file: StoredFile, val pageId: PageId?, val facts: FileFacts?)

/**
 * The file if the principal may read it. With `?page=` (docs/images.md §6): View on that page and a block of it
 * references the file, or it uploaded the file within [UPLOADER_GRACE_MILLIS]; a referenced file without a row is
 * pending (a row is made for the answer, not stored). Without: docs/files.md §4, and only stored or deleted files.
 * Else answers 404 and null.
 */
private suspend fun ApplicationCall.readableFileOrRespond(
    open: OpenWorkspace,
    principalKey: String,
    store: FileStore,
    id: FileId,
    now: () -> Long,
): Readable? {
    val notFound: suspend () -> Readable? = {
        respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        null
    }
    val file = store.file(id)
    if (!isPageBound(principalKey)) {
        val facts = file?.takeIf { it.isReady || it.isDeleted }?.let { store.facts(it) } ?: return notFound()
        return if (FileAccess.maySee(open.service.gateFor(principalKey).fileUse(facts))) Readable(file, null, facts) else notFound()
    }
    val (pageId, _) = pageLevel(open, principalKey) ?: return notFound()
    val ownRecentUpload = file != null && file.createdBy == principalKey && now() - file.createdAt < UPLOADER_GRACE_MILLIS
    if (!ownRecentUpload && !store.pageReferences(pageId, id)) return notFound()
    // Named by the page, never declared or uploaded: pending, by whoever wrote the block (if the log still knows).
    return Readable(file ?: undeclared(id, store.referenceAuthor(pageId, id), now()), pageId, facts = null)
}

/** The pending file of an id a page names and no device declared. */
private fun undeclared(id: FileId, author: String?, now: Long) = StoredFile(
    id = id, state = FileStates.PENDING, sha256 = null, nonce = null, mimeType = "", width = 0, height = 0, animated = false,
    byteSize = 0, createdBy = author, createdAt = now, everReferenced = true, unreferencedSince = null,
)

/** A [FileInfo] through the [gate]: only for a [readable] its principal sees (404 otherwise). */
private suspend fun ApplicationCall.respondFileInfo(gate: DeviceGate, readable: Readable, info: FileInfo, status: HttpStatusCode = HttpStatusCode.OK) {
    val outgoing = (if (readable.pageId != null) gate.fileInfo(readable.pageId, info) else gate.fileInfo(readable.facts!!, info))
        ?: return respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
    response.header(HttpHeaders.CacheControl, "no-store")
    respondOutgoing(outgoing, status)
}

/**
 * File bytes through the [gate] (only for a [readable] its principal sees, 404 otherwise), never active content
 * (images.md §9), named as the file is now. Pictures are cached privately for a year, since an id's bytes never change;
 * other files aren't cached on the way: the apps keep them.
 */
private suspend fun ApplicationCall.respondInert(gate: DeviceGate, readable: Readable, bytes: ByteArray, mimeType: String, etag: String) {
    val outgoing = (if (readable.pageId != null) gate.fileBytes(readable.pageId, bytes) else gate.fileBytes(readable.facts!!, bytes))
        ?: return respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
    val format = ImageFormat.ofMimeType(mimeType)
    response.header("X-Content-Type-Options", "nosniff")
    response.header("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; sandbox")
    response.header("Cross-Origin-Resource-Policy", "same-origin")
    response.header(HttpHeaders.ContentDisposition, attachmentHeader(readable.file.name.ifEmpty { format?.let { "image.${it.extension}" } ?: "file" }))
    if (format == null) {
        response.header(HttpHeaders.CacheControl, "no-store")
    } else {
        response.header(HttpHeaders.ETag, "\"$etag\"")
        response.header(HttpHeaders.CacheControl, "private, max-age=31536000, immutable")
    }
    respondOutgoing(outgoing, HttpStatusCode.OK, format?.let { ContentType.parse(it.mimeType) } ?: ContentType.Application.OctetStream)
}

/**
 * `Content-Disposition: attachment` for [name] (RFC 6266): an ASCII stand-in for old clients, and the whole name as
 * `filename*` in percent-encoded UTF-8 when the stand-in isn't it. Only unreserved characters pass unencoded, so no name
 * can end the header or add a parameter.
 */
internal fun attachmentHeader(name: String): String {
    val ascii = name.map { character -> if (character in ' '..'~' && character != '"' && character != '\\' && character != '%') character else '_' }.joinToString("")
    if (ascii == name) return "attachment; filename=\"$ascii\""
    val encoded = buildString {
        for (byte in name.encodeToByteArray()) {
            val character = (byte.toInt() and 0xFF).toChar()
            if (character in 'a'..'z' || character in 'A'..'Z' || character in '0'..'9' || character in "-._~") append(character)
            else append('%').append((byte.toInt() and 0xFF).toString(16).uppercase().padStart(2, '0'))
        }
    }
    return "attachment; filename=\"$ascii\"; filename*=UTF-8''$encoded"
}

private const val READ_ONLY = "readOnly"
