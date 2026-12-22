package io.hiki.core.accounts

/**
 * **The one upload format for images** (workspace icons and the server image; deploy.md D1, decided 2026-11-18): the
 * client decodes the picked file itself, crops the square, scales it to 256 × 256 and uploads the raw pixels in this
 * format. The server never decodes an image file: it checks this fixed header and the exact length, then writes its own
 * PNG from the pixels (`server/images/PngWriter`).
 *
 * Layout (12-byte header, then the pixels):
 *
 * | Bytes | Value |
 * |---|---|
 * | 0–7 | ASCII `HIKIRGBA` ([MAGIC]) |
 * | 8–9 | width, unsigned 16-bit big-endian: always [SIZE] |
 * | 10–11 | height, unsigned 16-bit big-endian: always [SIZE] |
 * | 12– | `width × height` pixels, row by row from the top left, 4 bytes each: red, green, blue, alpha (not premultiplied) |
 *
 * Exactly [TOTAL_BYTES] bytes: nothing may follow the pixels (no room for a polyglot).
 */
object IconUploadFormat {
    /** Width and height of every upload and of the stored PNG. */
    const val SIZE: Int = 256

    const val HEADER_BYTES: Int = 12
    const val PIXEL_BYTES: Int = SIZE * SIZE * 4
    const val TOTAL_BYTES: Int = HEADER_BYTES + PIXEL_BYTES

    /** `HIKIRGBA`. */
    val MAGIC: ByteArray = "HIKIRGBA".encodeToByteArray()

    /** True when [bytes] start with [MAGIC]. */
    fun hasMagic(bytes: ByteArray): Boolean = bytes.size >= MAGIC.size && MAGIC.indices.all { bytes[it] == MAGIC[it] }

    /** The upload of [argb]: [SIZE] × [SIZE] non-premultiplied `0xAARRGGBB` pixels, row by row from the top left. */
    fun encode(argb: IntArray): ByteArray {
        require(argb.size == SIZE * SIZE) { "expected ${SIZE * SIZE} pixels, got ${argb.size}" }
        val bytes = ByteArray(TOTAL_BYTES)
        MAGIC.copyInto(bytes)
        bytes[8] = (SIZE shr 8).toByte()
        bytes[9] = SIZE.toByte()
        bytes[10] = (SIZE shr 8).toByte()
        bytes[11] = SIZE.toByte()
        for ((index, pixel) in argb.withIndex()) {
            val at = HEADER_BYTES + index * 4
            bytes[at] = (pixel shr 16).toByte()
            bytes[at + 1] = (pixel shr 8).toByte()
            bytes[at + 2] = pixel.toByte()
            bytes[at + 3] = (pixel ushr 24).toByte()
        }
        return bytes
    }
}

/**
 * What the **clients** check in a picked file before they decode it (the server never sees the file, only
 * [IconUploadFormat]): at most [MAX_BYTES], PNG, JPEG or WebP by the magic bytes, and a pixel size from the header within
 * [MAX_DIMENSION] per side and [MAX_PIXELS] in all, so a decompression bomb never reaches the platform decoder.
 */
object SourceImages {
    const val MAX_BYTES: Long = 1_000_000L
    const val MAX_DIMENSION: Int = 8000

    /** About 16.8 megapixels (4096²): the decoded image is held in memory at 4 bytes a pixel. */
    const val MAX_PIXELS: Long = 4096L * 4096L

    /** A file type the pickers accept, from its magic bytes. */
    enum class Type { Png, Jpeg, WebP }

    /** The type by magic bytes, or null. */
    fun typeOf(bytes: ByteArray): Type? = when {
        bytes.size >= 8 && PNG_SIGNATURE.indices.all { bytes[it] == PNG_SIGNATURE[it] } -> Type.Png
        bytes.size >= 3 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte() -> Type.Jpeg
        bytes.size >= 12 && bytes.ascii(0, 4) == "RIFF" && bytes.ascii(8, 4) == "WEBP" -> Type.WebP
        else -> null
    }

    /** True for a GIF (refused like any other type, but recognised so a served page can say what to do). */
    fun isGif(bytes: ByteArray): Boolean = bytes.size >= 6 && (bytes.ascii(0, 6) == "GIF87a" || bytes.ascii(0, 6) == "GIF89a")

    /** Width and height from the header, or null when it is malformed (or the type unknown). */
    fun dimensionsOf(bytes: ByteArray): Pair<Int, Int>? = when (typeOf(bytes)) {
        Type.Png -> if (bytes.size >= 24 && bytes.ascii(12, 4) == "IHDR") bytes.int32(16) to bytes.int32(20) else null
        Type.Jpeg -> jpegDimensions(bytes)
        Type.WebP -> webpDimensions(bytes)
        null -> null
    }

    /**
     * The [ImageRefusals] code for a picked file, checked before decoding (null: decode it). [size] is the file's real
     * size (a picker may read only the first bytes of a file over the limit).
     */
    fun refusalOf(bytes: ByteArray, size: Long = bytes.size.toLong()): String? {
        if (size > MAX_BYTES) return ImageRefusals.TOO_LARGE
        if (looksLikeSvg(bytes)) return ImageRefusals.SVG
        if (typeOf(bytes) == null) return ImageRefusals.UNSUPPORTED_TYPE
        val (width, height) = dimensionsOf(bytes) ?: return ImageRefusals.UNDECODABLE
        if (width <= 0 || height <= 0) return ImageRefusals.UNDECODABLE
        if (width > MAX_DIMENSION || height > MAX_DIMENSION || width.toLong() * height > MAX_PIXELS) return ImageRefusals.TOO_MANY_PIXELS
        return null
    }

    /** SVG or other XML, after an optional UTF-8 byte order mark and whitespace (`<…`), or gzip (svgz). */
    fun looksLikeSvg(bytes: ByteArray): Boolean {
        var index = 0
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) index = 3
        while (index < bytes.size && bytes[index].toInt().toChar().isWhitespace()) index++
        if (index < bytes.size && bytes[index] == '<'.code.toByte()) return true
        return bytes.size >= 2 && bytes[0] == 0x1F.toByte() && bytes[1] == 0x8B.toByte()
    }

    /** EXIF orientation (1–8) of a JPEG's APP1 `Exif` segment; 1 for anything else. */
    fun orientationOf(bytes: ByteArray): Int {
        if (typeOf(bytes) != Type.Jpeg) return 1
        var index = 2
        while (index + 4 <= bytes.size && bytes[index] == 0xFF.toByte()) {
            val marker = bytes[index + 1].toInt() and 0xFF
            if (marker == 0xDA || marker == 0xD9) break
            val length = bytes.uint16(index + 2)
            if (length < 2 || index + 2 + length > bytes.size) break
            val start = index + 4
            if (marker == 0xE1 && length >= 16 && bytes.ascii(start, 4) == "Exif" && bytes[start + 4] == 0.toByte() && bytes[start + 5] == 0.toByte()) {
                return exifOrientation(bytes, start + 6, start - 2 + length) ?: 1
            }
            index += 2 + length
        }
        return 1
    }

    private fun exifOrientation(bytes: ByteArray, tiff: Int, end: Int): Int? {
        if (tiff + 8 > end) return null
        val littleEndian = bytes[tiff] == 'I'.code.toByte()
        fun unsigned16(at: Int): Int = when {
            at < 0 || at + 2 > end -> -1
            littleEndian -> (bytes[at].toInt() and 0xFF) or ((bytes[at + 1].toInt() and 0xFF) shl 8)
            else -> ((bytes[at].toInt() and 0xFF) shl 8) or (bytes[at + 1].toInt() and 0xFF)
        }
        fun unsigned32(at: Int): Int = if (littleEndian) unsigned16(at) or (unsigned16(at + 2) shl 16) else (unsigned16(at) shl 16) or unsigned16(at + 2)
        val directory = tiff + unsigned32(tiff + 4)
        val entries = unsigned16(directory)
        if (entries < 0) return null
        for (entry in 0 until entries) {
            val at = directory + 2 + entry * 12
            if (at < 0 || at + 12 > end) return null
            if (unsigned16(at) == 0x0112) return unsigned16(at + 8).takeIf { it in 1..8 }
        }
        return null
    }

    private fun jpegDimensions(bytes: ByteArray): Pair<Int, Int>? {
        var index = 2
        while (index + 4 <= bytes.size) {
            if (bytes[index] != 0xFF.toByte()) return null
            val marker = bytes[index + 1].toInt() and 0xFF
            if (marker == 0xFF) {
                index++
                continue
            }
            if (marker == 0xD8 || marker in 0xD0..0xD7 || marker == 0x01) {
                index += 2
                continue
            }
            val length = bytes.uint16(index + 2)
            val isStartOfFrame = marker in 0xC0..0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC
            if (isStartOfFrame) {
                if (index + 9 > bytes.size) return null
                return bytes.uint16(index + 7) to bytes.uint16(index + 5)
            }
            if (length < 2) return null
            index += 2 + length
        }
        return null
    }

    private fun webpDimensions(bytes: ByteArray): Pair<Int, Int>? {
        if (bytes.size < 30) return null
        return when (bytes.ascii(12, 4)) {
            "VP8 " -> (bytes.uint16LittleEndian(26) and 0x3FFF) to (bytes.uint16LittleEndian(28) and 0x3FFF)
            "VP8L" -> {
                val bits = (bytes[21].toInt() and 0xFF) or ((bytes[22].toInt() and 0xFF) shl 8) or ((bytes[23].toInt() and 0xFF) shl 16) or
                    ((bytes[24].toInt() and 0xFF) shl 24)
                ((bits and 0x3FFF) + 1) to (((bits shr 14) and 0x3FFF) + 1)
            }
            "VP8X" -> (bytes.uint24LittleEndian(24) + 1) to (bytes.uint24LittleEndian(27) + 1)
            else -> null
        }
    }

    private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

    private fun ByteArray.ascii(offset: Int, length: Int): String =
        if (offset < 0 || offset + length > size) "" else copyOfRange(offset, offset + length).decodeToString()

    private fun ByteArray.int32(offset: Int): Int =
        ((this[offset].toInt() and 0xFF) shl 24) or ((this[offset + 1].toInt() and 0xFF) shl 16) or
            ((this[offset + 2].toInt() and 0xFF) shl 8) or (this[offset + 3].toInt() and 0xFF)

    private fun ByteArray.uint16(offset: Int): Int = ((this[offset].toInt() and 0xFF) shl 8) or (this[offset + 1].toInt() and 0xFF)

    private fun ByteArray.uint16LittleEndian(offset: Int): Int = (this[offset].toInt() and 0xFF) or ((this[offset + 1].toInt() and 0xFF) shl 8)

    private fun ByteArray.uint24LittleEndian(offset: Int): Int =
        (this[offset].toInt() and 0xFF) or ((this[offset + 1].toInt() and 0xFF) shl 8) or ((this[offset + 2].toInt() and 0xFF) shl 16)
}
