package io.hiki.server.files

import io.hiki.core.files.FileApi
import io.hiki.core.files.FileErrors
import io.hiki.core.files.FileId
import io.hiki.core.files.FileIds
import io.hiki.core.files.FileInfo
import io.hiki.core.files.FileStates
import io.hiki.core.files.ImageCheck
import io.hiki.core.files.ImageFormat
import io.hiki.core.files.ImageRules
import io.hiki.core.files.ImageSniffer
import io.hiki.core.files.PendingFile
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
import io.hiki.server.workspaces.refuseOverQuota
import io.hiki.server.workspaces.withWorkspace
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.put
import io.ktor.server.routing.route
import io.ktor.utils.io.readRemaining
import kotlinx.io.readByteArray
import kotlinx.serialization.SerializationException
import kotlin.time.Clock

/** The route of one file under a workspace. */
internal const val FILE_ROUTE = "${SyncApi.WORKSPACE_PREFIX}/{workspaceId}/files/{fileId}"

/** How long the uploader may read a file no page names yet (its block may still be in its outbox). */
internal const val UPLOADER_GRACE_MILLIS: Long = 24L * 60 * 60 * 1000

/** The most a variant upload may be: the largest original. */
private const val VARIANT_MAX_BYTES: Long = ImageRules.MAX_UPLOAD_BYTES

/** `Retry-After` of an upload that found no server-wide slot in time (F4). */
private val UPLOAD_RETRY = kotlin.time.Duration.parse("5s")

/**
 * The file routes (docs/images.md §6, docs/images-api.md §6), all through [withWorkspace] (an unlisted workspace is
 * 404), every one naming the page the file is shown on or inserted into (`?page=`):
 *
 * - **read** (`GET`, `GET info`): View on the page and a block of it references the file, or the uploader within
 *   [UPLOADER_GRACE_MILLIS]; anything else is 404 `notFound`, as for a file that doesn't exist;
 * - **upload** (`PUT`, `PUT pending`): Edit on the page; the quota check runs before the body is read;
 * - **variants** (`PUT variants/{width}`): the original's uploader only, first write wins.
 *
 * Every byte response is inert: the sniffed type (never the client's), `nosniff`, a sandboxed CSP that allows nothing,
 * `attachment`, and same-origin only (§9).
 */
fun Route.fileRoutes(workspaces: Workspaces, localMode: Boolean, clock: Clock = Clock.System) {
    val now = { clock.now().toEpochMilliseconds() }
    route(FILE_ROUTE) {
        put {
            call.withWorkspace(workspaces, localMode) { open, principalKey ->
                val id = fileIdOrRespond() ?: return@withWorkspace
                val pageId = editablePageOrRespond(open, principalKey) ?: return@withWorkspace
                if (refuseOverQuota(open.service)) return@withWorkspace
                val declared = request.headers[HttpHeaders.ContentLength]?.toLongOrNull()
                if (declared != null && declared > ImageRules.MAX_UPLOAD_BYTES) return@withWorkspace respondError(HttpStatusCode.PayloadTooLarge, FileErrors.FILE_TOO_LARGE)
                val nonce = request.headers[FileApi.NONCE_HEADER]?.let(FileIds::nonceOf)
                    ?: return@withWorkspace respondError(HttpStatusCode.BadRequest, FileErrors.FILE_ID_MISMATCH)
                // Security review 2026-11-28 F4: a rate per principal and a few server-wide slots for the bodies in memory.
                val limits = dosLimits
                if (limits != null) {
                    limits.takeUpload(principalKey)?.let { wait -> return@withWorkspace refuseTooManyRequests(wait) }
                    if (!limits.enterUploadSlot()) return@withWorkspace refuseTooManyRequests(UPLOAD_RETRY)
                }
                try {
                    val bytes = receiveChannel().readRemaining(ImageRules.MAX_UPLOAD_BYTES + 1).readByteArray()
                    // Other uploads may have filled the workspace while this one was read.
                    if (refuseOverQuota(open.service)) return@withWorkspace
                    val info = when (val check = ImageRules.check(bytes)) {
                        is ImageCheck.Ok -> check.info
                        is ImageCheck.TooLarge -> return@withWorkspace respondError(HttpStatusCode.PayloadTooLarge, FileErrors.FILE_TOO_LARGE)
                        ImageCheck.Unsupported -> return@withWorkspace respondError(HttpStatusCode.UnsupportedMediaType, FileErrors.FILE_UNSUPPORTED_TYPE)
                        is ImageCheck.TooManyPixels -> return@withWorkspace respondError(HttpStatusCode.UnprocessableEntity, FileErrors.FILE_TOO_MANY_PIXELS)
                        is ImageCheck.UnsafeSvg -> return@withWorkspace respondError(HttpStatusCode.UnprocessableEntity, FileErrors.FILE_UNSAFE_SVG)
                    }
                    if (!FileIds.matches(id, nonce, bytes)) return@withWorkspace respondError(HttpStatusCode.BadRequest, FileErrors.FILE_ID_MISMATCH)
                    val store = FileStore(open.service, now)
                    val outcome = store.put(id, nonce, bytes, info, principalKey)
                    val stored = store.file(id) ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                    val gate = open.service.gateFor(principalKey)
                    respondFileInfo(gate, pageId, store.describe(stored, userIdOf(stored.createdBy)), if (outcome == PutOutcome.Created) HttpStatusCode.Created else HttpStatusCode.OK)
                } finally {
                    limits?.releaseUploadSlot()
                }
            }
        }
        get {
            call.withWorkspace(workspaces, localMode) { open, principalKey ->
                val id = fileIdOrRespond() ?: return@withWorkspace
                val store = FileStore(open.service, now)
                val (file, pageId) = readableFileOrRespond(open, principalKey, store, id, now) ?: return@withWorkspace
                if (!file.isReady) return@withWorkspace respondError(HttpStatusCode.NotFound, FileErrors.FILE_PENDING)
                val gate = open.service.gateFor(principalKey)
                val width = request.queryParameters[FileApi.WIDTH_PARAMETER]?.toIntOrNull()?.takeIf { it > 0 }
                val variant = width?.let { store.variantFor(id, it) }
                if (variant != null) {
                    response.header(FileApi.VARIANT_WIDTH_HEADER, variant.width.toString())
                    respondInert(gate, pageId, variant.bytes, variant.mimeType, "${id.value}-${variant.width}")
                    return@withWorkspace
                }
                val bytes = store.bytes(file) ?: return@withWorkspace respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                respondInert(gate, pageId, bytes, file.mimeType, id.value)
            }
        }
        get("info") {
            call.withWorkspace(workspaces, localMode) { open, principalKey ->
                val id = fileIdOrRespond() ?: return@withWorkspace
                val store = FileStore(open.service, now)
                val (file, pageId) = readableFileOrRespond(open, principalKey, store, id, now) ?: return@withWorkspace
                respondFileInfo(open.service.gateFor(principalKey), pageId, store.describe(file, userIdOf(file.createdBy)))
            }
        }
        put("pending") {
            call.withWorkspace(workspaces, localMode) { open, principalKey ->
                val id = fileIdOrRespond() ?: return@withWorkspace
                if (editablePageOrRespond(open, principalKey) == null) return@withWorkspace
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
    }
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

/**
 * The file if the principal may read it (docs/images.md §6): View on `?page=` and a block of that page references it,
 * or it uploaded the file within [UPLOADER_GRACE_MILLIS]. A referenced file without a row is pending (a row is made
 * for the answer, not stored). Else answers 404 and null.
 */
private suspend fun ApplicationCall.readableFileOrRespond(
    open: OpenWorkspace,
    principalKey: String,
    store: FileStore,
    id: FileId,
    now: () -> Long,
): Pair<StoredFile, PageId>? {
    val notFound: suspend () -> Pair<StoredFile, PageId>? = {
        respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        null
    }
    val (pageId, _) = pageLevel(open, principalKey) ?: return notFound()
    val file = store.file(id)
    val ownRecentUpload = file != null && file.createdBy == principalKey && now() - file.createdAt < UPLOADER_GRACE_MILLIS
    if (!ownRecentUpload && !store.pageReferences(pageId, id)) return notFound()
    if (file != null) return file to pageId
    // Named by the page, never declared or uploaded: pending, by whoever wrote the block (if the log still knows).
    return StoredFile(
        id = id, state = FileStates.PENDING, sha256 = null, nonce = null, mimeType = "", width = 0, height = 0, animated = false,
        byteSize = 0, createdBy = store.referenceAuthor(pageId, id), createdAt = now(), everReferenced = true, unreferencedSince = null,
    ) to pageId
}

/** A principal key's user id (`u:<id>`), null for anything else (local mode's owner, link sessions, agents). */
private fun userIdOf(principalKey: String?): String? =
    principalKey?.takeIf { it.startsWith("u:") }?.removePrefix("u:")?.takeIf { isValidUuid(it) }

/** A [FileInfo] through the [gate]: only for a page its principal sees (404 otherwise). */
private suspend fun ApplicationCall.respondFileInfo(gate: DeviceGate, pageId: PageId, info: FileInfo, status: HttpStatusCode = HttpStatusCode.OK) {
    val outgoing = gate.fileInfo(pageId, info) ?: return respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
    response.header(HttpHeaders.CacheControl, "no-store")
    respondOutgoing(outgoing, status)
}

/**
 * File bytes through the [gate] (only for a page its principal sees, 404 otherwise), never active content (§9); cached
 * privately for a year, since an id's bytes never change.
 */
private suspend fun ApplicationCall.respondInert(gate: DeviceGate, pageId: PageId, bytes: ByteArray, mimeType: String, etag: String) {
    val outgoing = gate.fileBytes(pageId, bytes) ?: return respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
    val format = ImageFormat.ofMimeType(mimeType)
    response.header("X-Content-Type-Options", "nosniff")
    response.header("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; sandbox")
    response.header("Cross-Origin-Resource-Policy", "same-origin")
    response.header(HttpHeaders.ContentDisposition, "attachment; filename=\"image.${format?.extension ?: "bin"}\"")
    response.header(HttpHeaders.ETag, "\"$etag\"")
    response.header(HttpHeaders.CacheControl, "private, max-age=31536000, immutable")
    respondOutgoing(outgoing, HttpStatusCode.OK, format?.let { ContentType.parse(it.mimeType) } ?: ContentType.Application.OctetStream)
}

private const val READ_ONLY = "readOnly"
