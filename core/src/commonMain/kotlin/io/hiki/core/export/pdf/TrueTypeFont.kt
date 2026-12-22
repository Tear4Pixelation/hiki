package io.hiki.core.export.pdf

import io.hiki.core.export.codec.ByteBuilder

/**
 * The parts of a TrueType font (glyf outlines) a PDF export needs: the character map, advance widths, vertical
 * metrics, and [subset], which keeps only the glyphs a document uses. Glyph ids stay the same in the subset (unused
 * glyphs become empty), so text can be written as glyph ids with PDF's Identity encoding.
 *
 * A variable font is drawn at [coordinates] (axis tag → user value, e.g. `wght` → 600): advances and the subset's
 * outlines are those of that instance ([GlyphVariations]); a static font ignores them.
 */
internal class TrueTypeFont(private val data: ByteArray, coordinates: Map<String, Float> = emptyMap()) {
    private val tables: Map<String, IntRange>

    val unitsPerEm: Int
    val ascender: Int
    val descender: Int
    val glyphCount: Int
    private val longLoca: Boolean
    private val advances: IntArray
    private val characterMap: Map<Int, Int>

    /** The instance's variations; null for a static font or the default instance. */
    private val variations: GlyphVariations?

    init {
        val tableCount = u16(4)
        tables = (0 until tableCount).associate { index ->
            val record = 12 + 16 * index
            val tag = (0 until 4).map { data[record + it].toInt().toChar() }.joinToString("")
            val offset = u32(record + 8)
            tag to (offset until offset + u32(record + 12))
        }
        val head = table("head")
        unitsPerEm = u16(head + 18)
        longLoca = s16(head + 50) == 1
        val hhea = table("hhea")
        ascender = s16(hhea + 4)
        descender = s16(hhea + 6)
        val metricCount = u16(hhea + 34)
        glyphCount = u16(table("maxp") + 4)
        val hmtx = table("hmtx")
        advances = IntArray(glyphCount) { glyph -> u16(hmtx + 4 * minOf(glyph, metricCount - 1)) }
        characterMap = readCharacterMap()
        variations = if (coordinates.isEmpty()) null else GlyphVariations.of(data, tables, coordinates, ::glyphRange)
    }

    private val instancedAdvances = HashMap<Int, Int>()

    /** The glyph for [codePoint]; 0 (`.notdef`) when the font has none. */
    fun glyph(codePoint: Int): Int = characterMap[codePoint] ?: 0

    fun hasGlyph(codePoint: Int): Boolean = codePoint in characterMap

    /** [glyph]'s advance width in font units. */
    fun advance(glyph: Int): Int {
        val base = advances.getOrElse(glyph) { 0 }
        val instance = variations ?: return base
        return instancedAdvances.getOrPut(glyph) { (base + instance.advanceDelta(glyph)).coerceAtLeast(0) }
    }

    /** [glyph]'s bounding box as stored (xMin, yMin, xMax, yMax), null for an empty glyph. */
    fun bounds(glyph: Int): IntArray? {
        val range = glyphRange(glyph)
        if (range.isEmpty()) return null
        return IntArray(4) { s16(range.first + 2 + 2 * it) }
    }

    /** [glyph]'s advance in thousandths of the font size (PDF's glyph space). */
    fun advance1000(glyph: Int): Int = advance(glyph) * 1000 / unitsPerEm

    /**
     * A font file with only [glyphs] (plus `.notdef` and the components of composite glyphs) and the tables a PDF
     * renderer reads: head, hhea, maxp, hmtx, loca, glyf, and the hinting tables when present. No cmap: the PDF maps
     * glyph ids itself.
     */
    fun subset(glyphs: Set<Int>): ByteArray {
        val keep = HashSet<Int>()
        val pending = ArrayDeque(glyphs + 0)
        while (pending.isNotEmpty()) {
            val glyph = pending.removeFirst()
            if (glyph !in 0 until glyphCount || !keep.add(glyph)) continue
            pending.addAll(components(glyph))
        }
        val glyf = ByteBuilder()
        val loca = ByteBuilder(4 * (glyphCount + 1))
        for (glyph in 0 until glyphCount) {
            loca.int32(glyf.size)
            if (glyph in keep) {
                val instanced = variations?.instancedGlyph(glyph)
                if (instanced != null) {
                    glyf.append(instanced)
                } else {
                    val range = glyphRange(glyph)
                    glyf.append(data, range.first, range.last + 1)
                }
                while (glyf.size % 4 != 0) glyf.append(0)
            }
        }
        loca.int32(glyf.size)
        val head = tableBytes("head").also { bytes ->
            bytes[8] = 0; bytes[9] = 0; bytes[10] = 0; bytes[11] = 0 // checkSumAdjustment, recomputed by readers that care
            bytes[50] = 0; bytes[51] = 1 // long loca
        }
        val instance = variations
        val output = if (instance == null) {
            linkedMapOf("head" to head, "hhea" to tableBytes("hhea"), "maxp" to tableBytes("maxp"), "hmtx" to tableBytes("hmtx"))
        } else {
            // The instance's advances for every glyph (one long metric each); hints are left out: they don't vary.
            val hmtx = ByteBuilder(4 * glyphCount)
            for (glyph in 0 until glyphCount) {
                val kept = glyph in keep
                hmtx.int16(if (kept) advance(glyph) else advances.getOrElse(glyph) { 0 }).int16(if (kept) instance.xMin(glyph) ?: 0 else 0)
            }
            val hhea = tableBytes("hhea").also { bytes ->
                bytes[34] = (glyphCount ushr 8).toByte()
                bytes[35] = glyphCount.toByte()
            }
            linkedMapOf("head" to head, "hhea" to hhea, "maxp" to tableBytes("maxp"), "hmtx" to hmtx.toByteArray())
        }
        if (instance == null) for (hinting in listOf("cvt ", "fpgm", "prep")) if (hinting in tables) output[hinting] = tableBytes(hinting)
        output["loca"] = loca.toByteArray()
        output["glyf"] = glyf.toByteArray()
        return writeFont(output.entries.sortedBy { it.key }.associate { it.key to it.value })
    }

    private fun writeFont(tablesByTag: Map<String, ByteArray>): ByteArray {
        val count = tablesByTag.size
        var power = 1
        var log = 0
        while (power * 2 <= count) { power *= 2; log++ }
        val output = ByteBuilder()
        output.int32(0x00010000).int16(count).int16(power * 16).int16(log).int16(count * 16 - power * 16)
        var offset = 12 + 16 * count
        for ((tag, bytes) in tablesByTag) {
            output.append(tag).int32(checksum(bytes)).int32(offset).int32(bytes.size)
            offset += (bytes.size + 3) / 4 * 4
        }
        for (bytes in tablesByTag.values) {
            output.append(bytes)
            repeat((4 - bytes.size % 4) % 4) { output.append(0) }
        }
        return output.toByteArray()
    }

    private fun checksum(bytes: ByteArray): Int {
        var sum = 0
        for (index in bytes.indices step 4) {
            var word = 0
            for (offset in 0 until 4) word = (word shl 8) or (bytes.getOrElse(index + offset) { 0 }.toInt() and 0xFF)
            sum += word
        }
        return sum
    }

    private fun glyphRange(glyph: Int): IntRange {
        val loca = table("loca")
        val start = if (longLoca) u32(loca + 4 * glyph) else u16(loca + 2 * glyph) * 2
        val end = if (longLoca) u32(loca + 4 * glyph + 4) else u16(loca + 2 * glyph + 2) * 2
        val glyf = table("glyf")
        return (glyf + start) until (glyf + end)
    }

    /** The glyphs a composite glyph is built from (none for a simple glyph). */
    private fun components(glyph: Int): List<Int> {
        val range = glyphRange(glyph)
        if (range.isEmpty() || s16(range.first) >= 0) return emptyList()
        val result = ArrayList<Int>()
        var cursor = range.first + 10
        while (true) {
            val flags = u16(cursor)
            result += u16(cursor + 2)
            cursor += 4 + (if (flags and 0x0001 != 0) 4 else 2)
            cursor += when {
                flags and 0x0008 != 0 -> 2 // a scale
                flags and 0x0040 != 0 -> 4 // x and y scale
                flags and 0x0080 != 0 -> 8 // a 2×2 matrix
                else -> 0
            }
            if (flags and 0x0020 == 0) break // no more components
        }
        return result
    }

    /** The Unicode character map: format 12 (full Unicode) when present, else format 4 (BMP). */
    private fun readCharacterMap(): Map<Int, Int> {
        val cmap = tables["cmap"]?.first ?: return emptyMap() // a subset has none
        val subtables = (0 until u16(cmap + 2)).map { index ->
            val record = cmap + 4 + 8 * index
            Triple(u16(record), u16(record + 2), cmap + u32(record + 4))
        }
        fun find(format: Int) = subtables.firstOrNull { (platform, encoding, offset) ->
            u16(offset) == format && (platform == 0 || (platform == 3 && (encoding == 1 || encoding == 10)))
        }?.third
        val map = HashMap<Int, Int>()
        val full = find(12)
        if (full != null) {
            for (group in 0 until u32(full + 12)) {
                val record = full + 16 + 12 * group
                val first = u32(record)
                val last = u32(record + 4)
                val glyph = u32(record + 8)
                for (codePoint in first..last) map[codePoint] = glyph + codePoint - first
            }
            return map
        }
        val basic = find(4) ?: return map
        val segments = u16(basic + 6) / 2
        val ends = basic + 14
        val starts = ends + 2 * segments + 2
        val deltas = starts + 2 * segments
        val rangeOffsets = deltas + 2 * segments
        for (segment in 0 until segments) {
            val start = u16(starts + 2 * segment)
            val end = u16(ends + 2 * segment)
            val delta = u16(deltas + 2 * segment)
            val rangeOffset = u16(rangeOffsets + 2 * segment)
            if (start == 0xFFFF) continue
            for (codePoint in start..end) {
                val glyph = if (rangeOffset == 0) {
                    (codePoint + delta) and 0xFFFF
                } else {
                    val address = rangeOffsets + 2 * segment + rangeOffset + 2 * (codePoint - start)
                    val raw = u16(address)
                    if (raw == 0) 0 else (raw + delta) and 0xFFFF
                }
                if (glyph != 0) map[codePoint] = glyph
            }
        }
        return map
    }

    private fun table(tag: String): Int = tables[tag]?.first ?: throw IllegalArgumentException("not a TrueType font with glyf outlines (no $tag table)")

    private fun tableBytes(tag: String): ByteArray = tables.getValue(tag).let { data.copyOfRange(it.first, it.last + 1) }

    private fun u16(offset: Int): Int = ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

    private fun s16(offset: Int): Int = u16(offset).toShort().toInt()

    private fun u32(offset: Int): Int = (u16(offset) shl 16) or u16(offset + 2)
}
