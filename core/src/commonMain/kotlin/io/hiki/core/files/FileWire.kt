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
 *
 * Files of any type (docs/files.md §6). `?page=` may be left out where marked; then the file's home decides:
 *
 * - `PUT  files/{id}[?page=]` with [NAME_HEADER] ([encodeName]); no page: uploaded on Files
 * - `GET  files/{id}[?page=]`, `GET files/{id}/info[?page=]`
 * - `GET  files` → [FileList]: every file the caller may see
 * - `POST files/names` with a [FileNamesRequest] → [FileNamesAnswer]: the current names for chips
 * - `POST files/{id}/rename` with a [RenameFile] → [FileEntry]
 * - `POST files/{id}/keep` → [FileEntry]
 * - `DELETE files/{id}` → 204
 */
object FileApi {
    const val NONCE_HEADER: String = "Hiki-File-Nonce"
    const val VARIANT_WIDTH_HEADER: String = "Hiki-Variant-Width"
    const val PAGE_PARAMETER: String = "page"
    const val WIDTH_PARAMETER: String = "width"

    /** The file's name on upload, [encodeName]d (headers are ASCII). Missing for pictures pasted without one. */
    const val NAME_HEADER: String = "Hiki-File-Name"

    fun listPath(workspaceId: String): String = "/api/v1/w/$workspaceId/files"

    fun namesPath(workspaceId: String): String = listPath(workspaceId) + "/names"

    fun renamePath(workspaceId: String, id: FileId): String = filePath(workspaceId, id) + "/rename"

    fun keepPath(workspaceId: String, id: FileId): String = filePath(workspaceId, id) + "/keep"

    /** [name] as the hex of its UTF-8 bytes, for [NAME_HEADER]. */
    fun encodeName(name: String): String = name.encodeToByteArray().toHexString()

    /** The [FileNames.clean] name of a [NAME_HEADER] value, or null for anything malformed. */
    fun decodeName(header: String): String? = try {
        FileNames.clean(header.hexToByteArray().decodeToString(throwOnInvalidSequence = true))
    } catch (malformed: IllegalArgumentException) {
        null
    } catch (malformed: CharacterCodingException) {
        null
    }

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
    /** The current name ([FileNames.clean]); "" while unknown (an image from before names, or pasted). */
    val name: String = "",
)

/** One file as the caller may see it (the Files page, the `/file` picker, a chip's details). */
@Serializable
data class FileEntry(
    val id: String,
    val name: String,
    val byteSize: Long,
    /** An [ImageFormat]'s type when pages may draw it, else `application/octet-stream`; the ending says the rest. */
    val mimeType: String,
    val uploaderUserId: String? = null,
    val uploadedAt: Long,
    /** The pages it is on that the caller can open (none in the trash), in the page tree's order. */
    val pageIds: List<String> = emptyList(),
    /** Also on a page the caller can't open, or on one in the trash. Says why [mayDelete] can be false; never which. */
    val onOtherPages: Boolean = false,
    /** Only a saved version of a page still shows it. */
    val inSavedVersion: Boolean = false,
    /** The page it was uploaded on, if the caller can open it; null: Files, or a page the caller can't open. */
    val homePageId: String? = null,
    /** Uploaded on Files: every member of the workspace sees it. */
    val onFilesHome: Boolean = false,
    /** On no page since (epoch ms); null while it is on one. */
    val unusedSince: Long? = null,
    /** Listed in the warning (docs/files.md §5): on no page for a week, not kept, and the caller may delete it. */
    val warn: Boolean = false,
    val mayRename: Boolean = false,
    val mayDelete: Boolean = false,
)

/** `GET files`, newest first. [mayUpload]: the caller may upload on Files. */
@Serializable
data class FileList(val files: List<FileEntry>, val mayUpload: Boolean = false)

/** `POST files/names`: the chips of page [pageId] (at most [MAX_IDS]). */
@Serializable
data class FileNamesRequest(val pageId: String, val ids: List<String>) {
    companion object {
        const val MAX_IDS: Int = 500
    }
}

/** One [FileInfo] per asked file the page references; others are left out. */
@Serializable
data class FileNamesAnswer(val files: List<FileInfo>)

@Serializable
data class RenameFile(val name: String)

/** The body of `PUT files/{id}/pending`: what the uploading device already knows, so others can lay out a placeholder. */
@Serializable
data class PendingFile(val mimeType: String, val width: Int, val height: Int, val byteSize: Long)

/** [FileInfo.state] values. */
object FileStates {
    const val READY: String = "ready"
    const val PENDING: String = "pending"
    const val STALLED: String = "stalled"

    /** Deleted by someone: its bytes are gone everywhere; its chips stay, struck through, with [FileInfo.name]. */
    const val DELETED: String = "deleted"

    /** A pending upload older than this is shown as stalled ("Upload didn't finish"). */
    const val STALLED_AFTER_MILLIS: Long = 24L * 60 * 60 * 1000
}

/** Error codes of the file routes (`{"error": code}`). */
object FileErrors {
    /** 400: the bytes and the nonce don't give the id in the URL. */
    const val FILE_ID_MISMATCH: String = "fileIdMismatch"

    /** 413: over [FileRules.MAX_UPLOAD_BYTES]. */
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

    /** 410: the file was deleted; it can't be uploaded again under this id. */
    const val FILE_DELETED: String = "fileDeleted"

    /** 422: a name [FileNames.clean] leaves nothing of. */
    const val FILE_NAME_INVALID: String = "fileNameInvalid"

    /** 403: seen, but not allowed ([FileAccess]). */
    const val FILE_FORBIDDEN: String = "fileForbidden"

    /** 422: the variant isn't one [ImageRules.acceptsVariant] takes. */
    const val VARIANT_INVALID: String = "variantInvalid"
}
