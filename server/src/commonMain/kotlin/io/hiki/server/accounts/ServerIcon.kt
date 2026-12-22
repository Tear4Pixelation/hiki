package io.hiki.server.accounts

import io.hiki.core.accounts.ImageRefusals
import io.hiki.server.ServerSecurity
import io.hiki.server.crypto.constantTimeEquals
import io.hiki.server.crypto.sha256
import io.hiki.server.crypto.toHex
import io.hiki.server.images.ImageRules
import io.hiki.server.images.ImageUpload
import io.hiki.server.images.normalizeImage
import io.hiki.server.restrictToOwner
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveMultipart
import io.ktor.server.request.receiveParameters
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.utils.io.discard
import io.ktor.utils.io.readRemaining
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readByteArray
import kotlinx.serialization.Serializable
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** The server image's file in the data directory (ui-login.md "Server image"; part of the backups, A33). */
const val SERVER_ICON_FILE_NAME = "server-icon.png"

/** Request paths that take an image upload: their body limit is [ICON_UPLOAD_BODY_LIMIT] instead of the API's 1 MiB. */
val ICON_UPLOAD_PATHS: Set<String> = setOf("/setup/server", "/admin/server-icon", "/admin/server/image")

/**
 * The body limit of an image upload: well above the 1 MB image limit, so a too-large file reaches the form and gets
 * "That file is 2.4 MB. Use an image up to 1 MB" instead of a bare 413. The file part is read up to 1 MB + 1 byte and
 * the rest only counted.
 */
const val ICON_UPLOAD_BODY_LIMIT: Long = 16L * 1024 * 1024

/**
 * The server image (ui-login.md "Server image"): stored as our own 256 × 256 PNG, written from the pixels the browser
 * prepared ([normalizeImage]; deploy.md D1) in `server-icon.png`, never the uploaded bytes. Shown instead of the initials on every served
 * page, and offered to the apps through `/api/v1/health` (`icon: {url, hash}`).
 */
@OptIn(ExperimentalAtomicApi::class)
class ServerIconStore(private val dataDirectory: String) {
    /** The stored PNG and its SHA-256 (lowercase hex). */
    class Stored(val png: ByteArray, val hash: String) {
        /** The cache-busting URL: `/server-icon?v=<hash>`. */
        val url: String get() = "/server-icon?v=$hash"
    }

    private val path = Path(dataDirectory, SERVER_ICON_FILE_NAME)

    /** null: not read yet; [NONE]: no image. */
    private val cached = AtomicReference<Any?>(null)

    fun current(): Stored? {
        when (val value = cached.load()) {
            NONE -> return null
            is Stored -> return value
        }
        val stored = if (SystemFileSystem.exists(path)) {
            val png = SystemFileSystem.source(path).buffered().use { it.readByteArray() }
            Stored(png, sha256(png).toHex())
        } else {
            null
        }
        cached.store(stored ?: NONE)
        return stored
    }

    /**
     * Validates the prepared upload [bytes] by [normalizeImage]'s rules (the same as workspace icons: only the
     * `HIKIRGBA` pixels of 256 × 256, never an image file) and stores the PNG written from them.
     */
    fun save(bytes: ByteArray): ImageUpload {
        val result = normalizeImage(bytes)
        if (result is ImageUpload.Accepted) {
            val temporary = Path(dataDirectory, "$SERVER_ICON_FILE_NAME.${newSecret().take(8)}.tmp")
            SystemFileSystem.sink(temporary).close()
            restrictToOwner(temporary.toString(), isDirectory = false)
            SystemFileSystem.sink(temporary).buffered().use { it.write(result.png) }
            SystemFileSystem.atomicMove(temporary, path)
            cached.store(Stored(result.png, result.hash))
        }
        return result
    }

    fun remove() {
        if (SystemFileSystem.exists(path)) SystemFileSystem.delete(path)
        cached.store(NONE)
    }

    /** Reads the file again on the next [current] (a restore replaced it, A33). */
    fun reload() = cached.store(null)

    companion object {
        private val NONE = Any()
    }
}

/** A multipart form with one file part: its fields, and the file read up to 1 MB + 1 byte ([fileSize] counts it all). */
internal class IconForm(val fields: Map<String, String>, val file: ByteArray?, val fileSize: Long)

/** Reads a `multipart/form-data` body: text fields and the `icon` file (others ignored). */
internal suspend fun ApplicationCall.receiveIconForm(): IconForm {
    val fields = LinkedHashMap<String, String>()
    var file: ByteArray? = null
    var fileSize = 0L
    // The limit applies to every part, the file too; the file is read only up to 1 MB + 1 byte below.
    receiveMultipart(formFieldLimit = ICON_UPLOAD_BODY_LIMIT).forEachPart { part ->
        when (part) {
            is PartData.FormItem -> part.name?.let { fields[it] = part.value }
            is PartData.FileItem -> if (part.name == "icon" && file == null) {
                val channel = part.provider()
                val head = channel.readRemaining(ImageRules.MAX_BYTES + 1L).readByteArray()
                fileSize = head.size + if (head.size > ImageRules.MAX_BYTES) channel.discard() else 0L
                file = head.takeIf { it.isNotEmpty() }
            }
            else -> Unit
        }
        part.dispose()
    }
    return IconForm(fields, file, fileSize)
}

/** The page message for an upload refusal (ui-login.md "Server image": one line, no full stop). */
internal fun iconRefusalMessage(refused: ImageUpload.Refused, fileSize: Long): String = when (refused.error) {
    ImageRefusals.TOO_LARGE -> "That file is ${formatMegabytes(refused.bytes ?: fileSize)}. Use an image up to 1 MB"
    ImageRefusals.SVG -> "Use a PNG, JPEG or WebP image (that was an SVG)"
    ImageRefusals.UNSUPPORTED_TYPE -> "Use a PNG, JPEG or WebP image"
    ImageRefusals.TOO_MANY_PIXELS -> "That image is too large. Use one up to 8000 × 8000 pixels"
    ImageRefusals.UNDECODABLE -> "That image can’t be read. Try another file"
    // The page's script prepares the image in the browser (deploy.md D1); without it the file arrives as it is.
    ImageRefusals.NOT_PREPARED -> "Your browser has to prepare the image: turn on JavaScript for this page and try again"
    else -> "That image can’t be used. Try a PNG or JPEG"
}

/** "2.4 MB" (decimal megabytes, one decimal). */
internal fun formatMegabytes(bytes: Long): String {
    val tenths = (bytes * 10 + 500_000) / 1_000_000
    return "${tenths / 10}.${tenths % 10} MB"
}

/** `GET /api/v1/health`'s `icon`, and `POST /admin/server-icon`'s answer. */
@Serializable
data class ServerIconInfo(val url: String, val hash: String)

@Serializable
data class ServerIconResponse(val icon: ServerIconInfo?)

@Serializable
data class ServerIconRefusalBody(val error: String, val bytes: Long? = null)

/** Writes the audit event of a server image change (A34): `server.iconChanged` with the new hash or `removed`. */
internal suspend fun Accounts.auditIconChange(actor: Actor, hash: String?, client: ClientAddress) {
    val now = clock.now()
    database.transaction { audit(actor, "server.iconChanged", now, "server", "icon", client.coarse, mapOf("hash" to (hash ?: "removed"))) }
}

/**
 * The server image's public route and its admin endpoints (ui-login.md "Server image"; the admin panel's control comes
 * with M8.8):
 *
 * | Route | Who | Answers |
 * |---|---|---|
 * | `GET /server-icon[?v=<hash>]` | anyone | the PNG: a year immutable with the current `v`, else 5 min + `ETag` (304 on `If-None-Match`); 404 when unset |
 * | `POST /admin/server-icon` (multipart `csrf`, `icon`: the prepared `HIKIRGBA` pixels, deploy.md D1) | Owners (M9.7), recent auth | 200 `{"icon": {url, hash}}`; 422 `{"error": "imageTooLarge" …}`; 403 `reauthRequired` / `formExpired`; 404 others |
 * | `DELETE /admin/server-icon` (header `Hiki-CSRF-Token`) | Owners (M9.7), recent auth | 200 `{"icon": null}` |
 *
 * Both changes write `server.iconChanged` to the audit log.
 */
internal fun Route.serverIconRoutes(accounts: Accounts, security: ServerSecurity) {
    get("/server-icon") {
        val stored = accounts.serverIcon?.current() ?: return@get call.respondAuthJson(ServerIconRefusalBody.serializer(), ServerIconRefusalBody("notFound"), HttpStatusCode.NotFound)
        val etag = call.request.headers[HttpHeaders.IfNoneMatch]?.trim()?.removeSurrounding("\"")
        if (etag == stored.hash && call.request.queryParameters["v"] == null) return@get call.respondNotModified(stored.hash)
        call.respondServerIcon(stored.png, stored.hash, immutable = call.request.queryParameters["v"] == stored.hash)
    }

    /**
     * The changer's session after the checks, or null when an answer was written. M9.7 (accounts.md item 19): Owners set
     * the server's image (with their own account; a transitional server admin still may); the admin account sees it
     * read-only, so its cookie is not read here.
     */
    suspend fun ApplicationCall.adminForIconChange(presentedCsrf: String?): AuthenticatedSession? {
        val session = security.personSession(this)
        val mayChange = session != null && when (val viewer = AdminViewers.of(accounts, session)) {
            is AdminViewer.OrganizationAdministrator -> viewer.isOwner
            is AdminViewer.TransitionalServerAdmin -> true
            else -> false
        }
        if (session == null || !mayChange) {
            respondAuthJson(ServerIconRefusalBody.serializer(), ServerIconRefusalBody(AuthRefusal.NotFound.code), HttpStatusCode.NotFound)
            return null
        }
        if (!constantTimeEquals(presentedCsrf.orEmpty().encodeToByteArray(), session.session.csrfToken.encodeToByteArray())) {
            respondAuthJson(ServerIconRefusalBody.serializer(), ServerIconRefusalBody(AuthRefusal.FormExpired.code), HttpStatusCode.Forbidden)
            return null
        }
        if (!accounts.sessions.hasRecentAuth(session)) {
            respondAuthJson(ServerIconRefusalBody.serializer(), ServerIconRefusalBody(AuthRefusal.ReauthRequired.code), HttpStatusCode.Forbidden)
            return null
        }
        return session
    }

    post("/admin/server-icon") {
        val store = accounts.serverIcon ?: return@post call.respondAuthJson(ServerIconRefusalBody.serializer(), ServerIconRefusalBody("notFound"), HttpStatusCode.NotFound)
        // Any other body (a cross-site urlencoded form, say) is read for its fields only, so the session and CSRF checks
        // answer it (403 formExpired) rather than a bare 415; without a file part it is never applied.
        val form = when {
            call.request.contentType().match(ContentType.MultiPart.FormData) -> call.receiveIconForm()
            call.request.contentType().match(ContentType.Application.FormUrlEncoded) ->
                IconForm(call.receiveParameters().entries().associate { it.key to it.value.first() }, null, 0)
            else -> IconForm(emptyMap(), null, 0)
        }
        val session = call.adminForIconChange(form.fields["csrf"]) ?: return@post
        val bytes = form.file ?: return@post call.respondAuthJson(
            ServerIconRefusalBody.serializer(), ServerIconRefusalBody(ImageRefusals.UNSUPPORTED_TYPE), HttpStatusCode.UnprocessableEntity,
        )
        when (val result = if (form.fileSize > ImageRules.MAX_BYTES) ImageUpload.Refused(ImageRefusals.TOO_LARGE, form.fileSize) else store.save(bytes)) {
            is ImageUpload.Accepted -> {
                accounts.auditIconChange(Actor.Person(session.userId, session.sessionId), result.hash, security.clientAddress(call))
                val stored = store.current()
                call.respondAuthJson(ServerIconResponse.serializer(), ServerIconResponse(stored?.let { ServerIconInfo(it.url, it.hash) }))
            }
            is ImageUpload.Refused -> call.respondAuthJson(
                ServerIconRefusalBody.serializer(), ServerIconRefusalBody(result.error, result.bytes ?: form.fileSize.takeIf { result.error == ImageRefusals.TOO_LARGE }),
                HttpStatusCode.UnprocessableEntity,
            )
        }
    }

    delete("/admin/server-icon") {
        val store = accounts.serverIcon ?: return@delete call.respondAuthJson(ServerIconRefusalBody.serializer(), ServerIconRefusalBody("notFound"), HttpStatusCode.NotFound)
        val session = call.adminForIconChange(call.request.headers["Hiki-CSRF-Token"]) ?: return@delete
        store.remove()
        accounts.auditIconChange(Actor.Person(session.userId, session.sessionId), null, security.clientAddress(call))
        call.respondAuthJson(ServerIconResponse.serializer(), ServerIconResponse(null))
    }
}
