package io.hiki.server.favicons

import io.hiki.core.accounts.SourceImages

/**
 * The image formats the favicon proxy passes through (docs/links.md §3.3; user decision 2026-11-26): recognised **by
 * their magic bytes only**, never decoded (deploy.md D1 stays intact: the server never decodes an image). The served
 * `Content-Type` is the one fixed for the sniffed format ([mediaType]), never the site's. Clients decode with their own
 * image stack (Skia, Android) and pick the ICO frame themselves.
 */
enum class FaviconFormat(val code: Int, val mediaType: String) {
    Png(1, "image/png"),
    Ico(2, "image/x-icon"),
    Gif(3, "image/gif"),
    Jpeg(4, "image/jpeg"),
    WebP(5, "image/webp"),
    Bmp(6, "image/bmp");

    companion object {
        fun ofCode(code: Int): FaviconFormat? = entries.firstOrNull { it.code == code }

        /**
         * The format of [bytes] by its magic number, or null: anything else, and anything that looks like SVG, XML,
         * HTML or gzip ([SourceImages.looksLikeSvg]) is refused, also when it carries an image's magic further on.
         */
        fun sniff(bytes: ByteArray): FaviconFormat? {
            if (bytes.size < 12 || SourceImages.looksLikeSvg(bytes)) return null
            fun at(index: Int) = bytes[index].toInt() and 0xFF
            fun ascii(from: Int, length: Int) = (from until from + length).map { at(it).toChar() }.joinToString("")
            return when {
                ascii(1, 3) == "PNG" && at(0) == 0x89 && at(4) == 0x0D && at(5) == 0x0A && at(6) == 0x1A && at(7) == 0x0A -> Png
                // ICONDIR: reserved 0, type 1 (icon), 1–255 images.
                at(0) == 0 && at(1) == 0 && at(2) == 1 && at(3) == 0 && (at(4) or (at(5) shl 8)) in 1..255 -> Ico
                ascii(0, 6) == "GIF87a" || ascii(0, 6) == "GIF89a" -> Gif
                at(0) == 0xFF && at(1) == 0xD8 && at(2) == 0xFF -> Jpeg
                ascii(0, 4) == "RIFF" && ascii(8, 4) == "WEBP" -> WebP
                // BITMAPFILEHEADER: "BM", then a 40-byte or larger info header at offset 14.
                ascii(0, 2) == "BM" && bytes.size >= 18 && (at(14) or (at(15) shl 8)) >= 12 -> Bmp
                else -> null
            }
        }
    }
}

/** A fetched favicon: the site's bytes as they came, and the format they were sniffed as. */
class FaviconImage(val format: FaviconFormat, val bytes: ByteArray)
