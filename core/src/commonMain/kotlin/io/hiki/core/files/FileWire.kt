package io.hiki.core.files

import kotlinx.serialization.Serializable

/**
 * The file routes (docs/images-api.md §6), all under `/api/v1/w/{workspaceId}`, authenticated (link sessions too):
 *
 * - `PUT  files/{id}?page=` with [NONCE_HEADER], body the bytes → 201/200 [FileInfo]
 * - `GET  files/{id}?page=[&width=]` → the bytes ([VARIANT_WIDTH_HEADER] when a variant is served)
 * - `GET  files/{id}/info?page=` → [FileInfo] (pending ones too)
 * - `PUT  files/{id}/pending?page=` with a [PendingFile] → 204 (the uploading device's declaration)
 * - `PUT  files/{id}/variants/{width}`, body a PNG/JPEG/WebP → 201
 */
object FileApi {
    const val NONCE_HEADER: String = "Hiki-File-Nonce"
    const val VARIANT_WIDTH_HEADER: String = "Hiki-Variant-Width"
    const val PAGE_PARAMETER: String = "page"
    const val WIDTH_PARAMETER: String = "width"

    /** `/api/v1/w/{workspaceId}/files/{id}`. */
    fun filePath(workspaceId: String, id: FileId): String = "/api/v1/w/$workspaceId/files/${id.value}"

    fun infoPath(workspaceId: String, id: FileId): String = filePath(workspaceId, id) + "/info"

    fun variantPath(workspaceId: String, id: FileId, width: Int): String = filePath(workspaceId, id) + "/variants/$width"

    /** The file routes for [LinkHolderRoutes]-style allowlists: `files/<id>`, `files/<id>/info`, `files/<id>/variants/<w>`. */
    val ROUTE_SUFFIX: Regex = Regex("/files/[0-9a-f]{32}(/info|/pending|/variants/[0-9]{1,5})?")

    fun pendingPath(workspaceId: String, id: FileId): String = filePath(workspaceId, id) + "/pending"
}

/**
 * A file as the server describes it. [state] `ready`: stored ([nonce] lets a reader copy it into another workspace
 * under the same id). `pending`: a page references it (or a device declared it, [PendingFile]) but its bytes haven't
 * arrived yet; [uploaderUserId] (null when unknown, e.g. local mode) is who is uploading, [since] when it was declared
 * or first seen (epoch ms). `stalled`: pending for more than [FileStates.STALLED_AFTER_MILLIS]. Size fields are 0
 * while unknown.
 */
@Serializable
data class FileInfo(
    val id: String,
    val state: String = FileStates.READY,
    val mimeType: String = "",
    val width: Int = 0,
    val height: Int = 0,
    val byteSize: Long = 0,
    val nonce: String = "",
    /** The variant widths the server holds, smallest first. */
    val variants: List<Int> = emptyList(),
    val uploaderUserId: String? = null,
    val since: Long? = null,
)

/** The body of `PUT files/{id}/pending`: what the uploading device already knows, so others can lay out a placeholder. */
@Serializable
data class PendingFile(val mimeType: String, val width: Int, val height: Int, val byteSize: Long)

/** [FileInfo.state] values. */
object FileStates {
    const val READY: String = "ready"
    const val PENDING: String = "pending"
    const val STALLED: String = "stalled"

    /** A pending upload older than this is shown as stalled ("Upload didn't finish"). */
    const val STALLED_AFTER_MILLIS: Long = 24L * 60 * 60 * 1000
}

/** Error codes of the file routes (`{"error": code}`). */
object FileErrors {
    /** 400: the bytes and the nonce don't give the id in the URL. */
    const val FILE_ID_MISMATCH: String = "fileIdMismatch"

    /** 413: over [ImageRules.MAX_UPLOAD_BYTES]. */
    const val FILE_TOO_LARGE: String = "fileTooLarge"

    /** 415: not one of [ImageFormat]. */
    const val FILE_UNSUPPORTED_TYPE: String = "fileUnsupportedType"

    /** 422: over [ImageRules.MAX_DIMENSION] or [ImageRules.MAX_PIXELS]. */
    const val FILE_TOO_MANY_PIXELS: String = "fileTooManyPixels"

    /** 422: an SVG [SvgSafety] refuses. */
    const val FILE_UNSAFE_SVG: String = "fileUnsafeSvg"

    /** 404 on `GET files/{id}`: a page references the file but its bytes haven't arrived (see `info`). */
    const val FILE_PENDING: String = "filePending"

    /** 409: that variant was stored already (first write wins). */
    const val VARIANT_EXISTS: String = "variantExists"

    /** 422: the variant isn't one [ImageRules.acceptsVariant] takes. */
    const val VARIANT_INVALID: String = "variantInvalid"
}
