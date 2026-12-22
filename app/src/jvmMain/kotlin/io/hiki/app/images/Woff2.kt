package io.hiki.app.images

import org.brotli.dec.BrotliInputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer

/**
 * A WOFF2 font (W3C WOFF 2.0) unpacked to the TrueType/OpenType file Skia reads: Skia's font manager has no WOFF2
 * support (measured: `makeFromData` gives null), and Excalidraw embeds its fonts as WOFF2. Brotli-decompresses the
 * table data and undoes the `glyf`/`loca` and `hmtx` transforms. Font collections aren't supported (null).
 *
 * Bounded: the unpacked font may be at most [MAX_FONT_BYTES]; anything malformed gives null, never an exception.
 */
internal object Woff2 {
    const val MAX_FONT_BYTES = 32 * 1024 * 1024
    private const val SIGNATURE = 0x774F4632 // "wOF2"
    private const val COLLECTION = 0x74746366 // "ttcf"
    private val GLYF = tag("glyf")
    private val LOCA = tag("loca")
    private val HMTX = tag("hmtx")
    private val HEAD = tag("head")
    private val HHEA = tag("hhea")

    private val KNOWN_TAGS = listOf(
        "cmap", "head", "hhea", "hmtx", "maxp", "name", "OS/2", "post", "cvt ", "fpgm", "glyf", "loca", "prep", "CFF ",
        "VORG", "EBDT", "EBLC", "gasp", "hdmx", "kern", "LTSH", "PCLT", "VDMX", "vhea", "vmtx", "BASE", "GDEF", "GPOS",
        "GSUB", "EBSC", "JSTF", "MATH", "CBDT", "CBLC", "COLR", "CPAL", "SVG ", "sbix", "acnt", "avar", "bdat", "bloc",
        "bsln", "cvar", "fdsc", "feat", "fmtx", "fvar", "gvar", "hsty", "just", "lcar", "mort", "morx", "opbd", "prop",
        "trak", "Zapf", "Silf", "Glat", "Gloc", "Feat", "Sill",
    ).map(::tag)

    fun isWoff2(bytes: ByteArray): Boolean = bytes.size >= 4 && ByteBuffer.wrap(bytes, 0, 4).int == SIGNATURE

    private class TableEntry(val tag: Int, val originalLength: Int, val transformed: Boolean, val storedLength: Int) {
        var data: ByteArray = ByteArray(0)
    }

    /** The SFNT (TrueType/OpenType) bytes of the WOFF2 [bytes]; null when they aren't a WOFF2 font Hiki can unpack. */
    fun decode(bytes: ByteArray): ByteArray? = try {
        decodeOrThrow(bytes)
    } catch (failure: IOException) {
        null
    } catch (failure: RuntimeException) {
        // Truncated or inconsistent data (BufferUnderflowException, IndexOutOfBounds…, Brotli's own errors).
        null
    }

    private fun decodeOrThrow(bytes: ByteArray): ByteArray? {
        val header = ByteBuffer.wrap(bytes)
        if (header.int != SIGNATURE) return null
        val flavor = header.int
        if (flavor == COLLECTION) return null
        header.int // length
        val tableCount = header.short.toInt() and 0xFFFF
        header.short // reserved
        val totalSfntSize = header.int.toLong() and 0xFFFFFFFFL
        val compressedSize = header.int.toLong() and 0xFFFFFFFFL
        header.position(48)
        if (tableCount == 0 || totalSfntSize > MAX_FONT_BYTES) return null
        val tables = ArrayList<TableEntry>(tableCount)
        repeat(tableCount) {
            val flags = header.get().toInt() and 0xFF
            val tag = if (flags and 0x3F == 0x3F) header.int else KNOWN_TAGS.getOrNull(flags and 0x3F) ?: return null
            val transformVersion = (flags shr 6) and 3
            val originalLength = readBase128(header) ?: return null
            val transformed = if (tag == GLYF || tag == LOCA) transformVersion == 0 else transformVersion != 0
            val storedLength = if (transformed) readBase128(header) ?: return null else originalLength
            if (originalLength > MAX_FONT_BYTES || storedLength > MAX_FONT_BYTES) return null
            tables += TableEntry(tag, originalLength, transformed, storedLength)
        }
        if (compressedSize > bytes.size - header.position()) return null
        val unpacked = brotli(bytes, header.position(), compressedSize.toInt(), tables.sumOf { it.storedLength.toLong() }) ?: return null
        var offset = 0
        for (table in tables) {
            table.data = unpacked.copyOfRange(offset, offset + table.storedLength)
            offset += table.storedLength
        }
        val byTag = tables.associateBy { it.tag }
        var glyphXMins: ShortArray? = null
        val glyf = byTag[GLYF]
        if (glyf != null && glyf.transformed) {
            val loca = byTag[LOCA] ?: return null
            val glyphs = reconstructGlyf(glyf.data) ?: return null
            glyf.data = glyphs.glyf
            loca.data = glyphs.loca
            glyphXMins = glyphs.xMins
            byTag[HEAD]?.let { head -> if (head.data.size >= 52) head.data = head.data.copyOf().also { it[50] = 0; it[51] = 1 } } // long loca
        }
        val hmtx = byTag[HMTX]
        if (hmtx != null && hmtx.transformed) {
            val hhea = byTag[HHEA] ?: return null
            hmtx.data = reconstructHmtx(hmtx.data, hhea.data, glyphXMins ?: return null) ?: return null
        }
        return sfnt(flavor, tables)
    }

    private fun brotli(bytes: ByteArray, offset: Int, length: Int, expected: Long): ByteArray? {
        if (expected > MAX_FONT_BYTES) return null
        val output = ByteArrayOutputStream(expected.toInt())
        BrotliInputStream(ByteArrayInputStream(bytes, offset, length)).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                output.write(buffer, 0, read)
                if (output.size() > expected) return null
            }
        }
        return output.toByteArray().takeIf { it.size.toLong() == expected }
    }

    private class Glyphs(val glyf: ByteArray, val loca: ByteArray, val xMins: ShortArray)

    /** The `glyf` and (long) `loca` tables of a transformed `glyf` (WOFF2 §5.1). */
    private fun reconstructGlyf(data: ByteArray): Glyphs? {
        val header = ByteBuffer.wrap(data)
        header.short // reserved
        val optionFlags = header.short.toInt() and 0xFFFF
        val glyphCount = header.short.toInt() and 0xFFFF
        header.short // index format (the output is always long)
        val streamSizes = IntArray(7) { header.int }
        if (streamSizes.any { it < 0 }) return null
        var streamOffset = header.position()
        val streams = streamSizes.map { size ->
            if (streamOffset.toLong() + size > data.size) return null
            ByteBuffer.wrap(data, streamOffset, size).slice().also { streamOffset += size }
        }
        val (contourCounts, pointCounts, flagStream, glyphStream, compositeStream, bboxStream, instructionStream) = streams
        val overlapBitmap = if (optionFlags and 1 != 0) data.copyOfRange(streamOffset, streamOffset + (glyphCount + 7) / 8) else null
        val bboxBitmap = ByteArray(4 * ((glyphCount + 31) / 32)).also { bboxStream.get(it) }
        val glyf = ByteArrayOutputStream()
        val loca = ByteBuffer.allocate(4 * (glyphCount + 1))
        val xMins = ShortArray(glyphCount)
        for (glyphIndex in 0 until glyphCount) {
            loca.putInt(glyf.size())
            val contourCount = contourCounts.short.toInt()
            val hasBbox = bboxBitmap[glyphIndex shr 3].toInt() and (0x80 shr (glyphIndex and 7)) != 0
            val glyph = when {
                contourCount == 0 -> ByteArray(0)
                contourCount < 0 -> compositeGlyph(compositeStream, glyphStream, instructionStream, bboxStream.takeIf { hasBbox } ?: return null)
                else -> simpleGlyph(
                    contourCount, pointCounts, flagStream, glyphStream, instructionStream, bboxStream.takeIf { hasBbox },
                    overlap = overlapBitmap != null && overlapBitmap[glyphIndex shr 3].toInt() and (0x80 shr (glyphIndex and 7)) != 0,
                )
            }
            if (glyph.size >= 4) xMins[glyphIndex] = ((glyph[2].toInt() shl 8) or (glyph[3].toInt() and 0xFF)).toShort()
            glyf.write(glyph)
            while (glyf.size() % 4 != 0) glyf.write(0)
            if (glyf.size() > MAX_FONT_BYTES) return null
        }
        loca.putInt(glyf.size())
        return Glyphs(glyf.toByteArray(), loca.array(), xMins)
    }

    private operator fun <T> List<T>.component6(): T = this[5]

    private operator fun <T> List<T>.component7(): T = this[6]

    private fun compositeGlyph(composites: ByteBuffer, glyphStream: ByteBuffer, instructions: ByteBuffer, bboxStream: ByteBuffer): ByteArray {
        val output = ByteArrayOutputStream()
        val writer = java.io.DataOutputStream(output)
        writer.writeShort(-1)
        repeat(4) { writer.writeShort(bboxStream.short.toInt()) }
        var hasInstructions = false
        do {
            val flags = composites.short.toInt() and 0xFFFF
            writer.writeShort(flags)
            writer.writeShort(composites.short.toInt()) // glyph index
            var argumentBytes = if (flags and 0x0001 != 0) 4 else 2
            argumentBytes += when {
                flags and 0x0008 != 0 -> 2
                flags and 0x0040 != 0 -> 4
                flags and 0x0080 != 0 -> 8
                else -> 0
            }
            repeat(argumentBytes) { writer.writeByte(composites.get().toInt()) }
            if (flags and 0x0100 != 0) hasInstructions = true
        } while (flags and 0x0020 != 0)
        if (hasInstructions) {
            val instructionLength = read255UShort(glyphStream)
            writer.writeShort(instructionLength)
            repeat(instructionLength) { writer.writeByte(instructions.get().toInt()) }
        }
        return output.toByteArray()
    }

    private fun simpleGlyph(
        contourCount: Int,
        pointCounts: ByteBuffer,
        flagStream: ByteBuffer,
        glyphStream: ByteBuffer,
        instructions: ByteBuffer,
        bboxStream: ByteBuffer?,
        overlap: Boolean,
    ): ByteArray {
        val endPoints = IntArray(contourCount)
        var totalPoints = 0
        for (contour in 0 until contourCount) {
            totalPoints += read255UShort(pointCounts)
            endPoints[contour] = totalPoints - 1
        }
        require(totalPoints <= 0xFFFF)
        val xs = IntArray(totalPoints)
        val ys = IntArray(totalPoints)
        val onCurve = BooleanArray(totalPoints)
        var x = 0
        var y = 0
        for (point in 0 until totalPoints) {
            val flagByte = flagStream.get().toInt() and 0xFF
            onCurve[point] = flagByte and 0x80 == 0
            val flag = flagByte and 0x7F
            val (deltaX, deltaY) = tripletDelta(flag, glyphStream)
            x += deltaX
            y += deltaY
            xs[point] = x
            ys[point] = y
        }
        val instructionLength = read255UShort(glyphStream)
        val output = ByteArrayOutputStream()
        val writer = java.io.DataOutputStream(output)
        writer.writeShort(contourCount)
        if (bboxStream != null) {
            repeat(4) { writer.writeShort(bboxStream.short.toInt()) }
        } else {
            writer.writeShort(xs.minOrNull() ?: 0)
            writer.writeShort(ys.minOrNull() ?: 0)
            writer.writeShort(xs.maxOrNull() ?: 0)
            writer.writeShort(ys.maxOrNull() ?: 0)
        }
        endPoints.forEach(writer::writeShort)
        writer.writeShort(instructionLength)
        repeat(instructionLength) { writer.writeByte(instructions.get().toInt()) }
        // Plain encoding: every delta as a 16-bit value (0x10 for "same as before" when it is 0).
        var previousX = 0
        var previousY = 0
        val deltasX = IntArray(totalPoints) { point -> (xs[point] - previousX).also { previousX = xs[point] } }
        val deltasY = IntArray(totalPoints) { point -> (ys[point] - previousY).also { previousY = ys[point] } }
        for (point in 0 until totalPoints) {
            var flag = if (onCurve[point]) 0x01 else 0x00
            if (deltasX[point] == 0) flag = flag or 0x10
            if (deltasY[point] == 0) flag = flag or 0x20
            if (point == 0 && overlap) flag = flag or 0x40
            writer.writeByte(flag)
        }
        for (point in 0 until totalPoints) if (deltasX[point] != 0) writer.writeShort(deltasX[point])
        for (point in 0 until totalPoints) if (deltasY[point] != 0) writer.writeShort(deltasY[point])
        return output.toByteArray()
    }

    /** A point's (dx, dy) from its [flag] and the glyph stream's bytes (WOFF2 §5.2's triplet encoding). */
    private fun tripletDelta(flag: Int, glyphStream: ByteBuffer): Pair<Int, Int> {
        fun next(): Int = glyphStream.get().toInt() and 0xFF
        fun withSign(signFlag: Int, value: Int): Int = if (signFlag and 1 != 0) value else -value
        return when {
            flag < 10 -> 0 to withSign(flag, ((flag and 14) shl 7) + next())
            flag < 20 -> withSign(flag, (((flag - 10) and 14) shl 7) + next()) to 0
            flag < 84 -> {
                val high = flag - 20
                val packed = next()
                withSign(flag, 1 + (high and 0x30) + (packed shr 4)) to withSign(flag shr 1, 1 + ((high and 0x0C) shl 2) + (packed and 0x0F))
            }
            flag < 120 -> {
                val high = flag - 84
                val first = next()
                val second = next()
                withSign(flag, 1 + ((high / 12) shl 8) + first) to withSign(flag shr 1, 1 + (((high % 12) shr 2) shl 8) + second)
            }
            flag < 124 -> {
                val first = next()
                val packed = next()
                val third = next()
                withSign(flag, (first shl 4) + (packed shr 4)) to withSign(flag shr 1, ((packed and 0x0F) shl 8) + third)
            }
            else -> {
                val first = next()
                val second = next()
                val third = next()
                val fourth = next()
                withSign(flag, (first shl 8) + second) to withSign(flag shr 1, (third shl 8) + fourth)
            }
        }
    }

    /** The `hmtx` of a transformed one (WOFF2 §5.4): left side bearings it left out are the glyphs' xMin. */
    private fun reconstructHmtx(data: ByteArray, hhea: ByteArray, xMins: ShortArray): ByteArray? {
        if (hhea.size < 36) return null
        val metricCount = ((hhea[34].toInt() and 0xFF) shl 8) or (hhea[35].toInt() and 0xFF)
        val glyphCount = xMins.size
        if (metricCount < 1 || metricCount > glyphCount) return null
        val input = ByteBuffer.wrap(data)
        val flags = input.get().toInt() and 0xFF
        val advances = IntArray(metricCount) { input.short.toInt() and 0xFFFF }
        val proportionalBearings = IntArray(metricCount) { glyph -> if (flags and 1 != 0) xMins[glyph].toInt() else input.short.toInt() }
        val monospacedBearings = IntArray(glyphCount - metricCount) { index -> if (flags and 2 != 0) xMins[metricCount + index].toInt() else input.short.toInt() }
        val output = ByteBuffer.allocate(4 * metricCount + 2 * (glyphCount - metricCount))
        for (glyph in 0 until metricCount) {
            output.putShort(advances[glyph].toShort())
            output.putShort(proportionalBearings[glyph].toShort())
        }
        monospacedBearings.forEach { output.putShort(it.toShort()) }
        return output.array()
    }

    /** The SFNT file of [tables]: the offset table, the records sorted by tag, each table 4-byte aligned. */
    private fun sfnt(flavor: Int, tables: List<TableEntry>): ByteArray? {
        val sorted = tables.sortedBy { it.tag.toLong() and 0xFFFFFFFFL }
        val headerSize = 12 + 16 * sorted.size
        val totalSize = headerSize + sorted.sumOf { (it.data.size + 3) / 4 * 4 }
        if (totalSize > MAX_FONT_BYTES) return null
        val output = ByteBuffer.allocate(totalSize)
        var power = 1
        var log = 0
        while (power * 2 <= sorted.size) {
            power *= 2
            log++
        }
        output.putInt(flavor)
        output.putShort(sorted.size.toShort())
        output.putShort((power * 16).toShort())
        output.putShort(log.toShort())
        output.putShort((sorted.size * 16 - power * 16).toShort())
        var dataOffset = headerSize
        var headOffset = -1
        for (table in sorted) {
            if (table.tag == HEAD && table.data.size >= 12) {
                table.data = table.data.copyOf().also { head -> for (index in 8 until 12) head[index] = 0 }
                headOffset = dataOffset
            }
            output.putInt(table.tag)
            output.putInt(checksum(table.data, 0, table.data.size))
            output.putInt(dataOffset)
            output.putInt(table.data.size)
            dataOffset += (table.data.size + 3) / 4 * 4
        }
        for (table in sorted) {
            output.put(table.data)
            while (output.position() % 4 != 0) output.put(0)
        }
        val font = output.array()
        if (headOffset >= 0) {
            val adjustment = (0xB1B0AFBAL - (checksum(font, 0, font.size).toLong() and 0xFFFFFFFFL)).toInt()
            ByteBuffer.wrap(font).putInt(headOffset + 8, adjustment)
        }
        return font
    }

    private fun checksum(data: ByteArray, offset: Int, length: Int): Int {
        var sum = 0
        var index = offset
        while (index < offset + length) {
            var word = 0
            for (byte in 0 until 4) word = (word shl 8) or (if (index + byte < offset + length) data[index + byte].toInt() and 0xFF else 0)
            sum += word
            index += 4
        }
        return sum
    }

    /** WOFF2's UIntBase128; null when malformed (a leading zero, more than five bytes, an overflow). */
    private fun readBase128(buffer: ByteBuffer): Int? {
        var value = 0L
        for (index in 0 until 5) {
            val byte = buffer.get().toInt() and 0xFF
            if (index == 0 && byte == 0x80) return null
            if (value and 0xFE000000L != 0L) return null
            value = (value shl 7) or (byte and 0x7F).toLong()
            if (byte and 0x80 == 0) return value.takeIf { it <= Int.MAX_VALUE }?.toInt()
        }
        return null
    }

    /** WOFF2's 255UInt16. */
    private fun read255UShort(buffer: ByteBuffer): Int {
        val code = buffer.get().toInt() and 0xFF
        return when (code) {
            253 -> buffer.short.toInt() and 0xFFFF
            255 -> (buffer.get().toInt() and 0xFF) + 253
            254 -> (buffer.get().toInt() and 0xFF) + 506
            else -> code
        }
    }

    private fun tag(name: String): Int = name.fold(0) { value, character -> (value shl 8) or character.code }
}
