package io.hiki.server.images

import io.hiki.core.accounts.IconUploadFormat
import io.hiki.core.accounts.ImageRefusals
import io.hiki.core.accounts.SourceImages
import io.hiki.server.crypto.sha256
import io.hiki.server.crypto.toHex

/**
 * **The shared image-upload seam** (ui-login.md "Server image"; workspace icons, M8.4b; deploy.md D1): the server never
 * decodes an image file. The clients (the apps, and the served pages' first-party scripts) decode the picked file
 * themselves, crop the square, scale it to 256 × 256 and upload the raw pixels in [IconUploadFormat]. [normalizeImage]
 * checks that fixed format and writes the server's own PNG from the pixels ([PngWriter]), so no uploaded byte is stored
 * or served as it came, and no image decoder (C or JVM) runs on untrusted data.
 *
 * [normalizeImage]'s rules, in this order:
 * 1. at most [ImageRules.MAX_BYTES] (the upload is 262,156 bytes; anything larger is refused unread);
 * 2. never SVG (refused by name: `imageSvg`);
 * 3. the [IconUploadFormat] magic `HIKIRGBA`; an image file posted as it is (PNG, JPEG, WebP, GIF by its magic bytes:
 *    a served page whose script didn't run) is `imageNotPrepared`, anything else `imageUnsupportedType`;
 * 4. the size from the 12-byte header: over 256 × 256 is `imageTooManyPixels`, any other size `imageUndecodable`;
 * 5. exactly [IconUploadFormat.TOTAL_BYTES] bytes: a truncated upload, or bytes after the pixels (a **polyglot**), is
 *    `imageUndecodable`;
 * then [PngWriter] encodes the pixels as a new PNG (IHDR, IDAT, IEND only).
 */
object ImageRules {
    /** How much of an upload body is read: well above the 262,156-byte upload, so "too large" can name the size. */
    const val MAX_BYTES: Int = 1024 * 1024
    const val OUTPUT_SIZE: Int = IconUploadFormat.SIZE
}

/** The outcome of [normalizeImage]. */
sealed interface ImageUpload {
    /** The stored and served PNG and its SHA-256 (lowercase hex; the cache key and `?v=`). */
    class Accepted(val png: ByteArray, val hash: String) : ImageUpload

    /** [error] is one of [ImageRefusals]; [bytes] the upload's size for "That file is 2.4 MB". */
    data class Refused(val error: String, val bytes: Long? = null) : ImageUpload
}

/** Validates an [IconUploadFormat] upload by [ImageRules] and writes its PNG (see [ImageRules]). */
fun normalizeImage(bytes: ByteArray): ImageUpload {
    if (bytes.size > ImageRules.MAX_BYTES) return ImageUpload.Refused(ImageRefusals.TOO_LARGE, bytes.size.toLong())
    if (SourceImages.looksLikeSvg(bytes)) return ImageUpload.Refused(ImageRefusals.SVG)
    if (!IconUploadFormat.hasMagic(bytes)) {
        val isImageFile = SourceImages.typeOf(bytes) != null || SourceImages.isGif(bytes)
        return ImageUpload.Refused(if (isImageFile) ImageRefusals.NOT_PREPARED else ImageRefusals.UNSUPPORTED_TYPE)
    }
    if (bytes.size < IconUploadFormat.HEADER_BYTES) return ImageUpload.Refused(ImageRefusals.UNDECODABLE)
    val width = ((bytes[8].toInt() and 0xFF) shl 8) or (bytes[9].toInt() and 0xFF)
    val height = ((bytes[10].toInt() and 0xFF) shl 8) or (bytes[11].toInt() and 0xFF)
    val size = IconUploadFormat.SIZE
    if (width > size || height > size) return ImageUpload.Refused(ImageRefusals.TOO_MANY_PIXELS)
    if (width != size || height != size) return ImageUpload.Refused(ImageRefusals.UNDECODABLE)
    if (bytes.size != IconUploadFormat.TOTAL_BYTES) return ImageUpload.Refused(ImageRefusals.UNDECODABLE)
    val png = PngWriter.rgba(size, size, bytes, IconUploadFormat.HEADER_BYTES)
    return ImageUpload.Accepted(png, sha256(png).toHex())
}

private val CRC_TABLE = IntArray(256) { entry ->
    var value = entry
    repeat(8) { value = if (value and 1 != 0) (value ushr 1) xor 0xEDB88320.toInt() else value ushr 1 }
    value
}

/** CRC-32 (ISO 3309, as PNG uses it). */
internal fun crc32(bytes: ByteArray): Int {
    var crc = -1
    for (byte in bytes) crc = CRC_TABLE[(crc xor byte.toInt()) and 0xFF] xor (crc ushr 8)
    return crc.inv()
}
