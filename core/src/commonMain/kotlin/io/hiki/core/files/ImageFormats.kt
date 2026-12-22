package io.hiki.core.files

/** The image formats a page may hold (docs/images.md §4), recognised by their bytes, never by a name or a claim. */
enum class ImageFormat(val mimeType: String, val extension: String) {
    Png("image/png", "png"),
    Jpeg("image/jpeg", "jpg"),
    Gif("image/gif", "gif"),
    WebP("image/webp", "webp"),
    Avif("image/avif", "avif"),
    Bmp("image/bmp", "bmp"),
    Svg("image/svg+xml", "svg"),
    ;

    /** Raster formats a thumbnail ("variant") may be written in: the ones every platform encodes or decodes. */
    val isVariantFormat: Boolean get() = this == Png || this == Jpeg || this == WebP

    companion object {
        fun ofMimeType(mimeType: String): ImageFormat? = entries.firstOrNull { it.mimeType == mimeType }
    }
}

/**
 * What an image's header says: its [format], pixel size (an SVG's from `width`/`height` or `viewBox`, 0 when it has
 * neither) and whether it may be [animated] (an APNG, a GIF with a loop extension, an animated WebP or AVIF sequence).
 */
data class ImageInfo(val format: ImageFormat, val width: Int, val height: Int, val animated: Boolean = false) {
    val pixels: Long get() = width.toLong() * height.toLong()
}

/**
 * Reads an image's format and size from its first bytes (docs/images.md §4). **Header only**: no pixel is decoded, so
 * it is safe on untrusted data, on the server too. Null for anything that isn't one of [ImageFormat] or whose header
 * is cut short or inconsistent.
 */
object ImageSniffer {
    private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

    /** How far into a file the AVIF and PNG scans look for their boxes and chunks. */
    private const val SCAN_LIMIT = 256 * 1024

    fun sniff(bytes: ByteArray): ImageInfo? = when {
        startsWith(bytes, PNG_SIGNATURE) -> png(bytes)
        bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte() -> jpeg(bytes)
        startsWithAscii(bytes, 0, "GIF87a") || startsWithAscii(bytes, 0, "GIF89a") -> gif(bytes)
        startsWithAscii(bytes, 0, "RIFF") && startsWithAscii(bytes, 8, "WEBP") -> webp(bytes)
        startsWithAscii(bytes, 4, "ftyp") -> avif(bytes)
        startsWithAscii(bytes, 0, "BM") -> bmp(bytes)
        else -> svg(bytes)
    }

    private fun png(bytes: ByteArray): ImageInfo? {
        if (bytes.size < 24 || !startsWithAscii(bytes, 12, "IHDR")) return null
        val width = int32BigEndian(bytes, 16)
        val height = int32BigEndian(bytes, 20)
        if (width <= 0 || height <= 0) return null
        // An APNG has an `acTL` chunk before its first `IDAT`.
        var offset = 8
        var animated = false
        while (offset + 8 <= bytes.size && offset < SCAN_LIMIT) {
            val length = int32BigEndian(bytes, offset)
            if (length < 0 || length > bytes.size) break
            if (startsWithAscii(bytes, offset + 4, "acTL")) animated = true
            if (startsWithAscii(bytes, offset + 4, "IDAT")) break
            offset += 12 + length
        }
        return ImageInfo(ImageFormat.Png, width, height, animated)
    }

    private fun jpeg(bytes: ByteArray): ImageInfo? {
        var offset = 2
        while (offset + 4 <= bytes.size) {
            if (bytes[offset] != 0xFF.toByte()) return null
            var marker = bytes[offset + 1].toInt() and 0xFF
            // Fill bytes: any number of 0xFF before a marker.
            while (marker == 0xFF && offset + 2 < bytes.size) {
                offset++
                marker = bytes[offset + 1].toInt() and 0xFF
            }
            if (marker == 0xD8 || marker == 0x01 || marker in 0xD0..0xD7) {
                offset += 2
                continue
            }
            if (marker == 0xD9 || marker == 0xDA) return null // end of image, or scan data before any frame header
            if (offset + 4 > bytes.size) return null
            val length = uint16BigEndian(bytes, offset + 2)
            if (length < 2) return null
            val isFrameHeader = marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC
            if (isFrameHeader) {
                if (offset + 9 > bytes.size) return null
                val height = uint16BigEndian(bytes, offset + 5)
                val width = uint16BigEndian(bytes, offset + 7)
                if (width <= 0 || height <= 0) return null
                return ImageInfo(ImageFormat.Jpeg, width, height)
            }
            offset += 2 + length
        }
        return null
    }

    private fun gif(bytes: ByteArray): ImageInfo? {
        if (bytes.size < 10) return null
        val width = uint16LittleEndian(bytes, 6)
        val height = uint16LittleEndian(bytes, 8)
        if (width <= 0 || height <= 0) return null
        val animated = indexOfAscii(bytes, "NETSCAPE2.0", limit = SCAN_LIMIT) >= 0 || indexOfAscii(bytes, "ANIMEXTS1.0", limit = SCAN_LIMIT) >= 0
        return ImageInfo(ImageFormat.Gif, width, height, animated)
    }

    private fun webp(bytes: ByteArray): ImageInfo? {
        if (bytes.size < 30) return null
        return when {
            startsWithAscii(bytes, 12, "VP8 ") -> {
                // Lossy: a 3-byte frame tag, the start code 9d 01 2a, then 14-bit width and height.
                if (bytes[23] != 0x9D.toByte() || bytes[24] != 0x01.toByte() || bytes[25] != 0x2A.toByte()) return null
                val width = uint16LittleEndian(bytes, 26) and 0x3FFF
                val height = uint16LittleEndian(bytes, 28) and 0x3FFF
                if (width <= 0 || height <= 0) null else ImageInfo(ImageFormat.WebP, width, height)
            }
            startsWithAscii(bytes, 12, "VP8L") -> {
                if (bytes[20] != 0x2F.toByte()) return null
                val bits = (bytes[21].toLong() and 0xFF) or ((bytes[22].toLong() and 0xFF) shl 8) or
                    ((bytes[23].toLong() and 0xFF) shl 16) or ((bytes[24].toLong() and 0xFF) shl 24)
                val width = (bits and 0x3FFF).toInt() + 1
                val height = ((bits shr 14) and 0x3FFF).toInt() + 1
                ImageInfo(ImageFormat.WebP, width, height)
            }
            startsWithAscii(bytes, 12, "VP8X") -> {
                val animated = (bytes[20].toInt() and 0x02) != 0
                val width = uint24LittleEndian(bytes, 24) + 1
                val height = uint24LittleEndian(bytes, 27) + 1
                ImageInfo(ImageFormat.WebP, width, height, animated)
            }
            else -> null
        }
    }

    private fun avif(bytes: ByteArray): ImageInfo? {
        if (bytes.size < 16) return null
        val ftypSize = int32BigEndian(bytes, 0)
        if (ftypSize < 16 || ftypSize > bytes.size) return null
        val brands = buildList {
            add(asciiAt(bytes, 8, 4))
            var brandOffset = 16
            while (brandOffset + 4 <= ftypSize) {
                add(asciiAt(bytes, brandOffset, 4))
                brandOffset += 4
            }
        }
        if ("avif" !in brands && "avis" !in brands) return null
        // The image spatial extents (`ispe`): the largest is the primary image (a grid's tiles are smaller).
        var width = 0
        var height = 0
        var searchFrom = 0
        while (true) {
            val at = indexOfAscii(bytes, "ispe", from = searchFrom, limit = SCAN_LIMIT)
            if (at < 0 || at + 16 > bytes.size) break
            val boxWidth = int32BigEndian(bytes, at + 8)
            val boxHeight = int32BigEndian(bytes, at + 12)
            if (boxWidth > 0 && boxHeight > 0 && boxWidth.toLong() * boxHeight > width.toLong() * height) {
                width = boxWidth
                height = boxHeight
            }
            searchFrom = at + 4
        }
        if (width <= 0 || height <= 0) return null
        return ImageInfo(ImageFormat.Avif, width, height, animated = asciiAt(bytes, 8, 4) == "avis")
    }

    private fun bmp(bytes: ByteArray): ImageInfo? {
        if (bytes.size < 26) return null
        val headerSize = int32LittleEndian(bytes, 14)
        val (width, height) = when {
            headerSize == 12 -> uint16LittleEndian(bytes, 18) to uint16LittleEndian(bytes, 20)
            headerSize >= 40 -> int32LittleEndian(bytes, 18) to int32LittleEndian(bytes, 22).let { if (it == Int.MIN_VALUE) 0 else kotlin.math.abs(it) }
            else -> return null
        }
        if (width <= 0 || height <= 0) return null
        return ImageInfo(ImageFormat.Bmp, width, height)
    }

    /**
     * An SVG: UTF-8 text whose first element (after an optional BOM, XML declaration, comments, DOCTYPE and whitespace) is
     * `<svg`. Its size from the root's `width`/`height` (in pixels, absolute units converted: [SvgRootSize]), else
     * `viewBox`, else 0 × 0. Whether it is
     * safe is [SvgSafety]'s question, not this one's.
     */
    private fun svg(bytes: ByteArray): ImageInfo? {
        val head = try {
            bytes.copyOf(minOf(bytes.size, SCAN_LIMIT)).decodeToString(throwOnInvalidSequence = false)
        } catch (failure: Exception) {
            return null
        }
        // The prologue: a BOM, the XML declaration (or other processing instructions), comments, then at most one
        // DOCTYPE (Excalidraw, Illustrator and older Inkscape write one) and more comments. Skipping them here only
        // recognises the file as an SVG; whether it may be used is SvgSafety's question (2026-12-01: an Excalidraw
        // export with a DOCTYPE was called "not an image").
        var offset = SvgSafety.prologueEnd(head) ?: return null
        if (head.startsWith("<!DOCTYPE", offset)) {
            offset = SvgSafety.doctypeEnd(head, offset) ?: return null
            offset = SvgSafety.prologueEnd(head, from = offset) ?: return null
        }
        if (!head.startsWith("<svg", offset)) return null
        val after = head.getOrNull(offset + 4) ?: return null
        if (!(after.isWhitespace() || after == '>' || after == '/')) return null
        val tagEnd = head.indexOf('>', offset).takeIf { it >= 0 } ?: return null
        // Attributes it can't read (an undeclared entity, say) still make an SVG, of unknown size: SvgSafety refuses it
        // with its reason rather than the user hearing "not an image".
        val attributes = SvgSafety.attributesOf(head.substring(offset + 4, tagEnd).removeSuffix("/")).orEmpty()
        val width = attributes["width"]?.let(::svgLength)
        val height = attributes["height"]?.let(::svgLength)
        val viewBox = attributes["viewBox"]?.trim()?.split(Regex("[\\s,]+"))?.mapNotNull { it.toDoubleOrNull() }?.takeIf { it.size == 4 }
        val resolvedWidth = width ?: viewBox?.get(2)?.toInt() ?: 0
        val resolvedHeight = height ?: viewBox?.get(3)?.toInt() ?: 0
        return ImageInfo(ImageFormat.Svg, resolvedWidth.coerceAtLeast(0), resolvedHeight.coerceAtLeast(0))
    }

    /** `480`, `480px`, `480.5` → 480, `210mm` → 793; percentages and font-relative units → null (the viewBox decides). */
    private fun svgLength(value: String): Int? = SvgRootSize.pixels(value)?.toInt()

    private fun startsWith(bytes: ByteArray, prefix: ByteArray): Boolean =
        bytes.size >= prefix.size && prefix.indices.all { bytes[it] == prefix[it] }

    private fun startsWithAscii(bytes: ByteArray, offset: Int, text: String): Boolean =
        bytes.size >= offset + text.length && text.indices.all { bytes[offset + it] == text[it].code.toByte() }

    private fun asciiAt(bytes: ByteArray, offset: Int, length: Int): String =
        if (offset + length > bytes.size) "" else (0 until length).map { bytes[offset + it].toInt().toChar() }.joinToString("")

    private fun indexOfAscii(bytes: ByteArray, text: String, from: Int = 0, limit: Int = bytes.size): Int {
        val end = minOf(bytes.size, limit) - text.length
        for (start in from..end) {
            if (startsWithAscii(bytes, start, text)) return start
        }
        return -1
    }

    private fun int32BigEndian(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or (bytes[offset + 3].toInt() and 0xFF)

    private fun int32LittleEndian(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    private fun uint16BigEndian(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)

    private fun uint16LittleEndian(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)

    private fun uint24LittleEndian(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8) or ((bytes[offset + 2].toInt() and 0xFF) shl 16)
}
