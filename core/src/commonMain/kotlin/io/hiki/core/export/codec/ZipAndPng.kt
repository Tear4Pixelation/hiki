package io.hiki.core.export.codec

import io.hiki.core.export.RasterImage

/** A ZIP archive writer (PKWARE APPNOTE, deflated entries, UTF-8 names, no ZIP64: exports stay far below 4 GB). */
internal object ZipWriter {
    class Entry(val path: String, val bytes: ByteArray)

    private const val DEFLATED = 8
    private const val UTF8_NAMES = 0x0800

    // 1980-01-01 00:00, the earliest DOS time: the exporters are pure and have no clock.
    private const val DOS_TIME = 0
    private const val DOS_DATE = (0 shl 9) or (1 shl 5) or 1

    fun write(entries: List<Entry>): ByteArray {
        val output = ByteBuilder()
        val central = ByteBuilder()
        for (entry in entries) {
            val name = entry.path.encodeToByteArray()
            val compressed = Deflate.deflate(entry.bytes)
            val crc = Checksums.crc32(entry.bytes)
            val offset = output.size
            output.int32LittleEndian(0x04034b50).int16LittleEndian(20).int16LittleEndian(UTF8_NAMES).int16LittleEndian(DEFLATED)
                .int16LittleEndian(DOS_TIME).int16LittleEndian(DOS_DATE).int32LittleEndian(crc)
                .int32LittleEndian(compressed.size).int32LittleEndian(entry.bytes.size)
                .int16LittleEndian(name.size).int16LittleEndian(0).append(name).append(compressed)
            central.int32LittleEndian(0x02014b50).int16LittleEndian(20).int16LittleEndian(20).int16LittleEndian(UTF8_NAMES)
                .int16LittleEndian(DEFLATED).int16LittleEndian(DOS_TIME).int16LittleEndian(DOS_DATE).int32LittleEndian(crc)
                .int32LittleEndian(compressed.size).int32LittleEndian(entry.bytes.size).int16LittleEndian(name.size)
                .int16LittleEndian(0).int16LittleEndian(0).int16LittleEndian(0).int16LittleEndian(0).int32LittleEndian(0)
                .int32LittleEndian(offset).append(name)
        }
        val centralOffset = output.size
        val centralBytes = central.toByteArray()
        output.append(centralBytes)
        output.int32LittleEndian(0x06054b50).int16LittleEndian(0).int16LittleEndian(0).int16LittleEndian(entries.size)
            .int16LittleEndian(entries.size).int32LittleEndian(centralBytes.size).int32LittleEndian(centralOffset).int16LittleEndian(0)
        return output.toByteArray()
    }
}

/** A PNG encoder for rendered math in HTML exports: 8-bit RGBA, no filtering. */
internal object PngWriter {
    private val SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

    fun encode(image: RasterImage): ByteArray {
        val raw = ByteArray(image.height * (1 + image.width * 4))
        var cursor = 0
        for (row in 0 until image.height) {
            raw[cursor++] = 0 // filter: none
            for (column in 0 until image.width) {
                val pixel = image.argb[row * image.width + column]
                raw[cursor++] = (pixel ushr 16).toByte()
                raw[cursor++] = (pixel ushr 8).toByte()
                raw[cursor++] = pixel.toByte()
                raw[cursor++] = (pixel ushr 24).toByte()
            }
        }
        val header = ByteBuilder(13).int32(image.width).int32(image.height)
            .append(8).append(6).append(0).append(0).append(0) // depth 8, RGBA, deflate, adaptive filtering, no interlace
            .toByteArray()
        val output = ByteBuilder(raw.size / 2).append(SIGNATURE)
        chunk(output, "IHDR", header)
        chunk(output, "IDAT", Deflate.zlib(raw))
        chunk(output, "IEND", ByteArray(0))
        return output.toByteArray()
    }

    private fun chunk(output: ByteBuilder, type: String, data: ByteArray) {
        val typed = ByteBuilder(data.size + 4).append(type).append(data).toByteArray()
        output.int32(data.size).append(typed).int32(Checksums.crc32(typed))
    }
}
