package io.hiki.core.files

/** What [FileRules.check] says about bytes to upload as a file (docs/files.md §2). */
sealed interface FileCheck {
    /** Fine to store. [image]: also a safe image ([ImageRules]), which pages may draw; null: only ever downloaded. */
    data class Ok(val image: ImageInfo?) : FileCheck

    /** Over [FileRules.MAX_UPLOAD_BYTES]. */
    data class TooLarge(val bytes: Long) : FileCheck

    data object Empty : FileCheck
}

/** The limits of uploaded files of any type. Images put into a page as pictures keep [ImageRules]. */
object FileRules {
    /** 20 MB. */
    const val MAX_UPLOAD_BYTES: Long = 20_000_000

    /** After this long on no page the uploader is told and the Files page warns (§5). */
    const val UNUSED_AFTER_DAYS: Int = 7

    /** "Keep" silences both for everyone this long. */
    const val KEEP_DAYS: Int = 90

    /**
     * Any type is allowed. Bytes that aren't an image Hiki draws safely (an unsafe SVG, a decompression bomb, a picture
     * over the image limit) are still a file, but never drawn: [FileCheck.Ok.image] is null.
     */
    fun check(bytes: ByteArray): FileCheck = when {
        bytes.isEmpty() -> FileCheck.Empty
        bytes.size > MAX_UPLOAD_BYTES -> FileCheck.TooLarge(bytes.size.toLong())
        else -> FileCheck.Ok((ImageRules.check(bytes) as? ImageCheck.Ok)?.info)
    }

    /** `12 bytes`, `340 KB`, `1.4 MB`: decimal units, like the limits. */
    fun sizeText(bytes: Long): String = when {
        bytes >= 999_500 -> {
            val tenths = (bytes + 50_000) / 100_000
            if (tenths % 10 == 0L) "${tenths / 10} MB" else "${tenths / 10}.${tenths % 10} MB"
        }
        bytes >= 1_000 -> "${(bytes + 500) / 1_000} KB"
        bytes == 1L -> "1 byte"
        else -> "$bytes bytes"
    }
}

/** Who may do what with a file (docs/files.md §4): the one rule set, used by the server's checks. */
object FileAccess {
    /** Rename: Can edit on every page it is on; on no page its uploader or Full on the workspace. */
    fun mayRename(use: FileUse): Boolean = use.workspaceFull || if (use.onPages) use.editOnEveryPage else use.isUploader

    /** Delete, also while it is in use: Full on every page it is on; on no page its uploader or Full on the workspace. */
    fun mayDelete(use: FileUse): Boolean = use.workspaceFull || if (use.onPages) use.fullOnEveryPage else use.isUploader

    /** See and download: a page it is on, or its home place; on no page also its uploader. */
    fun maySee(use: FileUse): Boolean = use.workspaceFull || use.viewOnSomePage || use.viewOnHome || (use.isUploader && !use.onPages)
}

/**
 * How one principal stands to one file. "Every page" counts pages the principal can't open too (they fail it), and
 * pages in the trash.
 */
data class FileUse(
    val onPages: Boolean,
    val viewOnSomePage: Boolean,
    val editOnEveryPage: Boolean,
    val fullOnEveryPage: Boolean,
    /** Can open the page it was uploaded on; for a file uploaded on Files, is a member of the workspace. */
    val viewOnHome: Boolean,
    val isUploader: Boolean,
    /** Full on the whole workspace (its Admins). */
    val workspaceFull: Boolean,
)
