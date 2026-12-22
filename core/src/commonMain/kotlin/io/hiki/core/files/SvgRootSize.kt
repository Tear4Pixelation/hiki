package io.hiki.core.files

import kotlin.math.roundToInt

/**
 * The size of an SVG's root in CSS pixels, when its `width`/`height` are in absolute units (2026-12-21: an Inkscape
 * drawing saved as `width="210mm" height="297mm"` without a `viewBox` showed as an empty 210 × 297 corner: Skia's SVG
 * painter reads "210mm" as 210 px, while the drawing's user units are pixels on a 794 × 1123 page).
 *
 * CSS units at 96 px per inch: `mm`, `cm`, `Q`, `in`, `pt`, `pc`, `px` and unitless. Percentages and font-relative
 * units have no size of their own (null).
 */
object SvgRootSize {
    private val LENGTH = Regex("^\\s*([+-]?(?:\\d+\\.?\\d*|\\.\\d+)(?:[eE][+-]?\\d+)?)\\s*([A-Za-z]*)\\s*$")
    private val PIXELS_PER_UNIT = mapOf(
        "" to 1.0,
        "px" to 1.0,
        "in" to 96.0,
        "cm" to 96.0 / 2.54,
        "mm" to 96.0 / 25.4,
        "q" to 96.0 / 101.6,
        "pt" to 96.0 / 72.0,
        "pc" to 16.0,
    )

    /** [value] (`210mm`, `480`, `12.5pt`) in CSS pixels; null for percentages, `em` and the like, or a size ≤ 0. */
    fun pixels(value: String): Double? {
        val match = LENGTH.matchEntire(value) ?: return null
        val number = match.groupValues[1].toDoubleOrNull() ?: return null
        val perUnit = PIXELS_PER_UNIT[match.groupValues[2].lowercase()] ?: return null
        return (number * perUnit).takeIf { it > 0 && it.isFinite() }
    }

    /**
     * [svg] with a root sized in absolute units other than pixels rewritten for renderers that only know pixels: its
     * `width`/`height` in pixels and, when it has no `viewBox`, the one the units imply (`0 0 width height`, as without a
     * viewBox one user unit is one pixel). [svg] itself (the same instance) when there is nothing to rewrite.
     */
    fun withPixelSize(svg: String): String {
        var offset = SvgSafety.prologueEnd(svg) ?: return svg
        if (svg.startsWith("<!DOCTYPE", offset)) {
            offset = SvgSafety.doctypeEnd(svg, offset) ?: return svg
            offset = SvgSafety.prologueEnd(svg, from = offset) ?: return svg
        }
        if (!svg.startsWith("<svg", offset)) return svg
        val nameEnd = offset + 4
        if (svg.getOrNull(nameEnd)?.isWhitespace() != true) return svg
        val tagEnd = SvgSafety.tagEnd(svg, offset) ?: return svg
        val inside = svg.substring(nameEnd, tagEnd).removeSuffix("/")
        val attributes = SvgSafety.attributesOf(inside) ?: return svg
        val width = attributes["width"] ?: return svg
        val height = attributes["height"] ?: return svg
        if (!hasAbsoluteUnit(width) && !hasAbsoluteUnit(height)) return svg
        val widthPixels = pixels(width) ?: return svg
        val heightPixels = pixels(height) ?: return svg
        var rewritten = replaceAttribute(inside, "width", number(widthPixels)) ?: return svg
        rewritten = replaceAttribute(rewritten, "height", number(heightPixels)) ?: return svg
        if ("viewBox" !in attributes) rewritten += " viewBox=\"0 0 ${number(widthPixels)} ${number(heightPixels)}\""
        val selfClosing = svg.substring(nameEnd, tagEnd).endsWith("/")
        return svg.substring(0, nameEnd) + rewritten + (if (selfClosing) "/" else "") + svg.substring(tagEnd)
    }

    /** Whether [value] is a length in a unit other than pixels that [pixels] converts. */
    private fun hasAbsoluteUnit(value: String): Boolean {
        val unit = LENGTH.matchEntire(value)?.groupValues?.get(2)?.lowercase() ?: return false
        return unit.isNotEmpty() && unit != "px" && unit in PIXELS_PER_UNIT
    }

    /** [inside] with the attribute [name]'s value replaced by [value]; null if it isn't found exactly once. */
    private fun replaceAttribute(inside: String, name: String, value: String): String? {
        val pattern = Regex("(?<=^|\\s)$name\\s*=\\s*(\"[^\"]*\"|'[^']*')")
        val matches = pattern.findAll(inside).toList()
        if (matches.size != 1) return null
        val match = matches.single()
        return inside.replaceRange(match.range, "$name=\"$value\"")
    }

    /** [pixels] to three decimals, without trailing zeros. */
    private fun number(pixels: Double): String {
        val thousandths = (pixels * 1000).roundToInt()
        val whole = thousandths / 1000
        val fraction = (thousandths % 1000).toString().padStart(3, '0').trimEnd('0')
        return if (fraction.isEmpty()) "$whole" else "$whole.$fraction"
    }
}
