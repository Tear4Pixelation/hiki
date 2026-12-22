package io.hiki.core.export.pdf

import io.hiki.core.export.codec.ByteBuilder
import kotlin.math.roundToInt

/**
 * A variable TrueType font (fvar, gvar, optional avar) fixed at one point of its design space: the outlines and advance
 * widths of single glyphs as a static font draws them (docs/pdf-export-options.md §2, "instance at export time").
 *
 * A PDF embeds fixed outlines, so a theme's variable font (one file per family, any weight) is instanced here, at
 * export time and only for the glyphs a document uses, instead of shipping static files per weight. Only what
 * export needs is implemented:
 * - every axis of `fvar` (the build pinned all but `wght`, so in practice one), normalized and mapped through `avar`;
 * - `gvar` tuples with embedded or shared peaks and intermediate regions, shared and private point numbers, and the
 *   inferred deltas (IUP) of points a tuple leaves out;
 * - simple glyphs re-encoded with the deltas applied (instructions dropped: hints don't survive variation), composite
 *   glyphs with their component offsets moved;
 * - advances from the phantom points' deltas.
 *
 * [coordinates] are user-space values by axis tag (`wght` → 600f); axes not given stay at their default.
 */
internal class GlyphVariations private constructor(
    private val data: ByteArray,
    private val gvar: Int,
    private val axisCount: Int,
    /** The normalized coordinate per axis, −1 … 1. */
    private val normalized: FloatArray,
    private val glyphRange: (Int) -> IntRange,
) {
    private val sharedTuples: Int
    private val sharedTupleCount: Int
    private val longOffsets: Boolean
    private val dataArray: Int
    private val offsets: Int

    init {
        sharedTupleCount = u16(gvar + 6)
        sharedTuples = gvar + u32(gvar + 8)
        longOffsets = u16(gvar + 14) and 1 != 0
        dataArray = gvar + u32(gvar + 16)
        offsets = gvar + 20
    }

    /** The deltas of a glyph: per point (phantom points included), x and y, already scaled and summed. */
    private class Deltas(val x: FloatArray, val y: FloatArray)

    private val cache = HashMap<Int, Deltas?>()

    /** [glyph]'s advance change in font units (0 when it doesn't vary). */
    fun advanceDelta(glyph: Int): Int {
        val outline = outlineOf(glyph) ?: return 0
        val deltas = deltasOf(glyph, outline) ?: return 0
        val first = outline.pointCount
        return (deltas.x[first + 1] - deltas.x[first]).roundToInt()
    }

    /** [glyph]'s glyf record at this instance; null to copy the original (empty, or no variation data). */
    fun instancedGlyph(glyph: Int): ByteArray? {
        val outline = outlineOf(glyph) ?: return null
        if (outline is Outline.Simple && outline.pointCount == 0) return null // empty (a space): only its advance varies
        val deltas = deltasOf(glyph, outline) ?: return null
        return when (outline) {
            is Outline.Simple -> encodeSimple(outline, deltas)
            is Outline.Composite -> encodeComposite(outline, deltas, instancedBounds(glyph))
        }
    }

    /** The left side bearing to write for [glyph] (its new xMin), or null to keep the original. */
    fun xMin(glyph: Int): Int? {
        val outline = outlineOf(glyph) as? Outline.Simple ?: return null
        val deltas = deltasOf(glyph, outline) ?: return outline.xs.minOrNull()
        return outline.xs.indices.minOfOrNull { (outline.xs[it] + deltas.x[it]).roundToInt() }
    }

    // ---- Outlines ----

    private sealed interface Outline {
        /** Points of the outline (simple: on/off-curve points; composite: one per component), phantom points excluded. */
        val pointCount: Int

        class Simple(val endPoints: IntArray, val flags: IntArray, val xs: IntArray, val ys: IntArray) : Outline {
            override val pointCount: Int get() = xs.size
        }

        class Composite(val components: List<Component>, val start: Int, val end: Int) : Outline {
            override val pointCount: Int get() = components.size
        }
    }

    /** One component of a composite glyph: its record's bytes from [recordStart], with offsets [dx], [dy] when [xyValues]. */
    private class Component(val flags: Int, val glyph: Int, val dx: Int, val dy: Int, val xyValues: Boolean, val transform: ByteArray)

    private val outlines = HashMap<Int, Outline?>()

    private fun outlineOf(glyph: Int): Outline? = outlines.getOrPut(glyph) {
        val range = glyphRange(glyph)
        // An empty glyph (a space) has no points, but its phantom points still vary: its advance.
        if (range.isEmpty()) return@getOrPut Outline.Simple(IntArray(0), IntArray(0), IntArray(0), IntArray(0))
        val contours = s16(range.first)
        if (contours >= 0) readSimple(range.first, contours) else readComposite(range.first, range.last + 1)
    }

    private fun readSimple(start: Int, contours: Int): Outline.Simple {
        var cursor = start + 10
        val endPoints = IntArray(contours) { index -> u16(cursor + 2 * index) }
        cursor += 2 * contours
        val pointCount = if (contours == 0) 0 else endPoints.last() + 1
        val instructionLength = u16(cursor)
        cursor += 2 + instructionLength
        val flags = IntArray(pointCount)
        var index = 0
        while (index < pointCount) {
            val flag = data[cursor++].toInt() and 0xFF
            flags[index++] = flag
            if (flag and 0x08 != 0) {
                val repeat = data[cursor++].toInt() and 0xFF
                repeat(repeat) { if (index < pointCount) flags[index++] = flag }
            }
        }
        val xs = IntArray(pointCount)
        var value = 0
        for (point in 0 until pointCount) {
            val flag = flags[point]
            value += when {
                flag and 0x02 != 0 -> (data[cursor++].toInt() and 0xFF).let { if (flag and 0x10 != 0) it else -it }
                flag and 0x10 != 0 -> 0
                else -> s16(cursor).also { cursor += 2 }
            }
            xs[point] = value
        }
        val ys = IntArray(pointCount)
        value = 0
        for (point in 0 until pointCount) {
            val flag = flags[point]
            value += when {
                flag and 0x04 != 0 -> (data[cursor++].toInt() and 0xFF).let { if (flag and 0x20 != 0) it else -it }
                flag and 0x20 != 0 -> 0
                else -> s16(cursor).also { cursor += 2 }
            }
            ys[point] = value
        }
        return Outline.Simple(endPoints, flags, xs, ys)
    }

    private fun readComposite(start: Int, end: Int): Outline.Composite {
        val components = ArrayList<Component>()
        var cursor = start + 10
        while (true) {
            val flags = u16(cursor)
            val glyph = u16(cursor + 2)
            cursor += 4
            val words = flags and 0x0001 != 0
            val xyValues = flags and 0x0002 != 0
            val first: Int
            val second: Int
            if (words) {
                first = if (xyValues) s16(cursor) else u16(cursor)
                second = if (xyValues) s16(cursor + 2) else u16(cursor + 2)
                cursor += 4
            } else {
                first = if (xyValues) data[cursor].toInt() else data[cursor].toInt() and 0xFF
                second = if (xyValues) data[cursor + 1].toInt() else data[cursor + 1].toInt() and 0xFF
                cursor += 2
            }
            val transformSize = when {
                flags and 0x0008 != 0 -> 2
                flags and 0x0040 != 0 -> 4
                flags and 0x0080 != 0 -> 8
                else -> 0
            }
            components += Component(flags, glyph, first, second, xyValues, data.copyOfRange(cursor, cursor + transformSize))
            cursor += transformSize
            if (flags and 0x0020 == 0) break
        }
        return Outline.Composite(components, start, end)
    }

    // ---- Deltas ----

    private fun deltasOf(glyph: Int, outline: Outline): Deltas? = cache.getOrPut(glyph) {
        if (glyph + 1 > u16(gvar + 12)) return@getOrPut null
        val start = if (longOffsets) u32(offsets + 4 * glyph) else u16(offsets + 2 * glyph) * 2
        val end = if (longOffsets) u32(offsets + 4 * glyph + 4) else u16(offsets + 2 * glyph + 2) * 2
        if (end <= start) return@getOrPut null
        val variationData = dataArray + start
        val total = outline.pointCount + 4
        val sumX = FloatArray(total)
        val sumY = FloatArray(total)
        var any = false
        val tupleCount = u16(variationData) and 0x0FFF
        val sharedPointNumbers = u16(variationData) and 0x8000 != 0
        var serialized = variationData + u16(variationData + 2)
        var shared: IntArray? = null
        if (sharedPointNumbers) {
            val (points, next) = readPoints(serialized)
            shared = points
            serialized = next
        }
        var header = variationData + 4
        repeat(tupleCount) {
            val size = u16(header)
            val tupleIndex = u16(header + 2)
            header += 4
            val peak = FloatArray(axisCount)
            if (tupleIndex and 0x8000 != 0) {
                for (axis in 0 until axisCount) peak[axis] = f2dot14(header + 2 * axis)
                header += 2 * axisCount
            } else {
                val base = sharedTuples + 2 * axisCount * (tupleIndex and 0x0FFF)
                for (axis in 0 until axisCount) peak[axis] = f2dot14(base + 2 * axis)
            }
            var startTuple: FloatArray? = null
            var endTuple: FloatArray? = null
            if (tupleIndex and 0x4000 != 0) {
                startTuple = FloatArray(axisCount) { f2dot14(header + 2 * it) }
                endTuple = FloatArray(axisCount) { f2dot14(header + 2 * axisCount + 2 * it) }
                header += 4 * axisCount
            }
            val scalar = scalar(peak, startTuple, endTuple)
            val tupleData = serialized
            serialized += size
            if (scalar == 0f) return@repeat
            var cursor = tupleData
            val points: IntArray? = if (tupleIndex and 0x2000 != 0) {
                val (own, next) = readPoints(cursor)
                cursor = next
                own
            } else {
                shared
            }
            // null: every point, phantom points included.
            val count = points?.size ?: total
            val (deltaX, afterX) = readDeltas(cursor, count)
            val (deltaY, _) = readDeltas(afterX, count)
            any = true
            if (points == null) {
                for (index in 0 until total) {
                    sumX[index] += scalar * deltaX[index]
                    sumY[index] += scalar * deltaY[index]
                }
                return@repeat
            }
            val tupleX = FloatArray(total)
            val tupleY = FloatArray(total)
            val touched = BooleanArray(total)
            points.forEachIndexed { index, point ->
                if (point < total) {
                    tupleX[point] += deltaX[index].toFloat()
                    tupleY[point] += deltaY[index].toFloat()
                    touched[point] = true
                }
            }
            if (outline is Outline.Simple) inferDeltas(outline, touched, tupleX, tupleY)
            for (index in 0 until total) {
                sumX[index] += scalar * tupleX[index]
                sumY[index] += scalar * tupleY[index]
            }
        }
        if (any) Deltas(sumX, sumY) else null
    }

    /** IUP: the deltas of the points a tuple leaves out, interpolated per contour from the touched points around them. */
    private fun inferDeltas(outline: Outline.Simple, touched: BooleanArray, deltaX: FloatArray, deltaY: FloatArray) {
        var contourStart = 0
        for (contourEnd in outline.endPoints) {
            val indices = (contourStart..contourEnd).filter { touched[it] }
            if (indices.isNotEmpty() && indices.size <= contourEnd - contourStart) {
                for (point in contourStart..contourEnd) {
                    if (touched[point]) continue
                    // The touched points before and after this one, cyclically within the contour.
                    val previous = indices.lastOrNull { it < point } ?: indices.last()
                    val next = indices.firstOrNull { it > point } ?: indices.first()
                    deltaX[point] = interpolate(outline.xs[point], outline.xs[previous], outline.xs[next], deltaX[previous], deltaX[next])
                    deltaY[point] = interpolate(outline.ys[point], outline.ys[previous], outline.ys[next], deltaY[previous], deltaY[next])
                }
            }
            contourStart = contourEnd + 1
        }
    }

    private fun interpolate(coordinate: Int, firstCoordinate: Int, secondCoordinate: Int, firstDelta: Float, secondDelta: Float): Float {
        if (firstCoordinate == secondCoordinate) return if (firstDelta == secondDelta) firstDelta else 0f
        val (lowCoordinate, lowDelta, highCoordinate, highDelta) = if (firstCoordinate < secondCoordinate) {
            Quad(firstCoordinate, firstDelta, secondCoordinate, secondDelta)
        } else {
            Quad(secondCoordinate, secondDelta, firstCoordinate, firstDelta)
        }
        return when {
            coordinate <= lowCoordinate -> lowDelta
            coordinate >= highCoordinate -> highDelta
            else -> lowDelta + (coordinate - lowCoordinate) * (highDelta - lowDelta) / (highCoordinate - lowCoordinate)
        }
    }

    private data class Quad(val lowCoordinate: Int, val lowDelta: Float, val highCoordinate: Int, val highDelta: Float)

    /** A tuple's weight at [normalized] (OpenType "Algorithm for interpolation of instance values"). */
    private fun scalar(peak: FloatArray, start: FloatArray?, end: FloatArray?): Float {
        var scalar = 1f
        for (axis in 0 until axisCount) {
            val peakValue = peak[axis]
            if (peakValue == 0f) continue
            val value = normalized[axis]
            if (value == peakValue) continue
            if (start != null && end != null) {
                val low = start[axis]
                val high = end[axis]
                if (low > peakValue || peakValue > high || (low < 0f && high > 0f)) continue
                if (value < low || value > high) return 0f
                scalar *= if (value < peakValue) (value - low) / (peakValue - low) else (high - value) / (high - peakValue)
            } else {
                if (value == 0f || value < minOf(0f, peakValue) || value > maxOf(0f, peakValue)) return 0f
                scalar *= value / peakValue
            }
        }
        return scalar
    }

    /** Packed point numbers at [offset]: the points (null = all) and the offset after them. */
    private fun readPoints(offset: Int): Pair<IntArray?, Int> {
        var cursor = offset
        val first = data[cursor++].toInt() and 0xFF
        if (first == 0) return null to cursor
        val count = if (first and 0x80 != 0) ((first and 0x7F) shl 8) or (data[cursor++].toInt() and 0xFF) else first
        val points = IntArray(count)
        var index = 0
        var point = 0
        while (index < count) {
            val control = data[cursor++].toInt() and 0xFF
            val run = (control and 0x7F) + 1
            val words = control and 0x80 != 0
            repeat(run) {
                if (index >= count) return@repeat
                point += if (words) u16(cursor).also { cursor += 2 } else (data[cursor++].toInt() and 0xFF)
                points[index++] = point
            }
        }
        return points to cursor
    }

    /** [count] packed deltas at [offset] and the offset after them. */
    private fun readDeltas(offset: Int, count: Int): Pair<IntArray, Int> {
        var cursor = offset
        val deltas = IntArray(count)
        var index = 0
        while (index < count) {
            val control = data[cursor++].toInt() and 0xFF
            val run = (control and 0x3F) + 1
            repeat(run) {
                if (index >= count) return@repeat
                deltas[index++] = when {
                    control and 0x80 != 0 -> 0
                    control and 0x40 != 0 -> s16(cursor).also { cursor += 2 }
                    else -> data[cursor++].toInt()
                }
            }
        }
        return deltas to cursor
    }

    // ---- Encoding ----

    private fun encodeSimple(outline: Outline.Simple, deltas: Deltas): ByteArray {
        val count = outline.pointCount
        val xs = IntArray(count) { (outline.xs[it] + deltas.x[it]).roundToInt() }
        val ys = IntArray(count) { (outline.ys[it] + deltas.y[it]).roundToInt() }
        val out = ByteBuilder()
        out.int16(outline.endPoints.size)
        out.int16(xs.minOrNull() ?: 0).int16(ys.minOrNull() ?: 0).int16(xs.maxOrNull() ?: 0).int16(ys.maxOrNull() ?: 0)
        for (end in outline.endPoints) out.int16(end)
        out.int16(0) // no instructions: hints don't survive variation
        // Every coordinate as a signed 16-bit delta: only the on-curve bit (and overlap bit) of the flags is kept.
        for (flag in outline.flags) out.append((flag and 0x41).toByte())
        var previous = 0
        for (x in xs) { out.int16(x - previous); previous = x }
        previous = 0
        for (y in ys) { out.int16(y - previous); previous = y }
        while (out.size % 4 != 0) out.append(0)
        return out.toByteArray()
    }

    /** [glyph]'s box at this instance (xMin, yMin, xMax, yMax); null when empty or not computable (scaled components). */
    private fun instancedBounds(glyph: Int, depth: Int = 0): IntArray? {
        if (depth > 8) return null
        val outline = outlineOf(glyph) ?: return null
        val deltas = deltasOf(glyph, outline)
        return when (outline) {
            is Outline.Simple -> {
                if (outline.pointCount == 0) return null
                val xs = IntArray(outline.pointCount) { (outline.xs[it] + (deltas?.x?.get(it) ?: 0f)).roundToInt() }
                val ys = IntArray(outline.pointCount) { (outline.ys[it] + (deltas?.y?.get(it) ?: 0f)).roundToInt() }
                intArrayOf(xs.min(), ys.min(), xs.max(), ys.max())
            }
            is Outline.Composite -> {
                var box: IntArray? = null
                outline.components.forEachIndexed { index, component ->
                    if (!component.xyValues || component.transform.isNotEmpty()) return null
                    val inner = instancedBounds(component.glyph, depth + 1) ?: return@forEachIndexed
                    val dx = component.dx + (deltas?.x?.get(index)?.roundToInt() ?: 0)
                    val dy = component.dy + (deltas?.y?.get(index)?.roundToInt() ?: 0)
                    val moved = intArrayOf(inner[0] + dx, inner[1] + dy, inner[2] + dx, inner[3] + dy)
                    box = box?.let { intArrayOf(minOf(it[0], moved[0]), minOf(it[1], moved[1]), maxOf(it[2], moved[2]), maxOf(it[3], moved[3])) } ?: moved
                }
                box
            }
        }
    }

    private fun encodeComposite(outline: Outline.Composite, deltas: Deltas, box: IntArray?): ByteArray {
        val out = ByteBuilder()
        // Contours −1 and the box at this instance (the original's when it can't be computed).
        if (box == null) out.append(data, outline.start, outline.start + 10)
        else out.int16(-1).int16(box[0]).int16(box[1]).int16(box[2]).int16(box[3])
        outline.components.forEachIndexed { index, component ->
            // Arguments always as words; instructions dropped.
            val flags = (component.flags or 0x0001) and 0x0100.inv()
            out.int16(flags).int16(component.glyph)
            if (component.xyValues) {
                out.int16(component.dx + deltas.x[index].roundToInt()).int16(component.dy + deltas.y[index].roundToInt())
            } else {
                out.int16(component.dx).int16(component.dy)
            }
            out.append(component.transform)
        }
        while (out.size % 4 != 0) out.append(0)
        return out.toByteArray()
    }

    private fun u16(offset: Int): Int = ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)

    private fun s16(offset: Int): Int = u16(offset).toShort().toInt()

    private fun u32(offset: Int): Int = (u16(offset) shl 16) or u16(offset + 2)

    private fun f2dot14(offset: Int): Float = s16(offset) / 16384f

    companion object {
        /**
         * The instancer of a font whose tables are [tables] (tag → byte range in [data]) at [coordinates]; null when the
         * font isn't variable (no fvar or gvar) or every coordinate is the default.
         */
        fun of(data: ByteArray, tables: Map<String, IntRange>, coordinates: Map<String, Float>, glyphRange: (Int) -> IntRange): GlyphVariations? {
            val fvar = tables["fvar"]?.first ?: return null
            val gvar = tables["gvar"]?.first ?: return null
            if ("glyf" !in tables) return null
            fun u16(offset: Int) = ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
            fun fixed(offset: Int) = ((u16(offset) shl 16) or u16(offset + 2)) / 65536f
            val axesOffset = fvar + u16(fvar + 4)
            val axisCount = u16(fvar + 8)
            val axisSize = u16(fvar + 10)
            val normalized = FloatArray(axisCount)
            for (axis in 0 until axisCount) {
                val record = axesOffset + axis * axisSize
                val tag = (0 until 4).map { data[record + it].toInt().toChar() }.joinToString("")
                val minimum = fixed(record + 4)
                val default = fixed(record + 8)
                val maximum = fixed(record + 12)
                val value = (coordinates[tag] ?: default).coerceIn(minimum, maximum)
                normalized[axis] = when {
                    value < default -> (value - default) / (default - minimum)
                    value > default -> (value - default) / (maximum - default)
                    else -> 0f
                }
            }
            tables["avar"]?.first?.let { avar -> applyAvar(data, avar, normalized) }
            // F2DOT14 precision, as the tuples are stored.
            for (axis in 0 until axisCount) normalized[axis] = (normalized[axis] * 16384f).roundToInt() / 16384f
            if (normalized.all { it == 0f }) return null
            return GlyphVariations(data, gvar, axisCount, normalized, glyphRange)
        }

        /** `avar` segment maps: each axis's normalized value through its piecewise-linear map. */
        private fun applyAvar(data: ByteArray, avar: Int, normalized: FloatArray) {
            fun u16(offset: Int) = ((data[offset].toInt() and 0xFF) shl 8) or (data[offset + 1].toInt() and 0xFF)
            fun f2dot14(offset: Int) = u16(offset).toShort() / 16384f
            var cursor = avar + 8
            for (axis in 0 until minOf(u16(avar + 6), normalized.size)) {
                val count = u16(cursor)
                cursor += 2
                val from = FloatArray(count) { f2dot14(cursor + 4 * it) }
                val to = FloatArray(count) { f2dot14(cursor + 4 * it + 2) }
                cursor += 4 * count
                if (count < 2) continue
                val value = normalized[axis]
                val upper = (1 until count).firstOrNull { from[it] >= value } ?: (count - 1)
                val lower = upper - 1
                normalized[axis] = when {
                    value <= from[0] -> to[0]
                    value >= from[count - 1] -> to[count - 1]
                    from[upper] == from[lower] -> to[upper]
                    else -> to[lower] + (value - from[lower]) * (to[upper] - to[lower]) / (from[upper] - from[lower])
                }
            }
        }
    }
}
