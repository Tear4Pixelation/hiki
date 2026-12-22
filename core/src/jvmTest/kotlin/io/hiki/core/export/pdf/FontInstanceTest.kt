package io.hiki.core.export.pdf

import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The export-time instancer ([GlyphVariations], docs/pdf-export-options.md §2): a variable font drawn at a weight must
 * match the static instance fontTools builds from the same file (hiki/tools/fonts: Inter's `inter-600.ttf` comes from
 * `inter_variable.ttf`, both with opsz pinned at 14).
 */
class FontInstanceTest {
    private val resources = File("../app/src/commonMain/composeResources")
    private fun read(path: String) = File(resources, path).readBytes()

    private val variable = read("font/inter_variable.ttf")
    private val sample = "Hamburgefonstiv ÄÖÜ äöü 0123456789 &?!"

    @Test
    fun advancesMatchTheStaticInstances() {
        for ((weight, file) in listOf(400f to "files/pdf/inter-400.ttf", 600f to "files/pdf/inter-600.ttf", 700f to "files/pdf/inter-700.ttf")) {
            val instanced = TrueTypeFont(variable, mapOf("wght" to weight))
            val static = TrueTypeFont(read(file))
            for (character in sample) {
                val code = character.code
                val expected = static.advance(static.glyph(code))
                val actual = instanced.advance(instanced.glyph(code))
                assertTrue(abs(expected - actual) <= 1, "'$character' at $weight: $actual, static $expected")
            }
        }
    }

    @Test
    fun outlinesMatchTheStaticInstance() {
        val instanced = TrueTypeFont(variable, mapOf("wght" to 700f))
        val static = TrueTypeFont(read("files/pdf/inter-700.ttf"))
        val glyphs = sample.filter { it != ' ' }.map { instanced.glyph(it.code) }.toSet()
        val subset = TrueTypeFont(instanced.subset(glyphs))
        for (character in sample.filter { it != ' ' }) {
            val bounds = assertNotNull(subset.bounds(instanced.glyph(character.code)), "'$character' is empty")
            val expected = assertNotNull(static.bounds(static.glyph(character.code)))
            for (side in 0 until 4) assertTrue(abs(bounds[side] - expected[side]) <= 2, "'$character' side $side: ${bounds.toList()} vs ${expected.toList()}")
        }
        // The subset carries the instance's advances.
        val heavy = instanced.glyph('H'.code)
        assertEquals(instanced.advance(heavy), subset.advance(heavy))
    }

    @Test
    fun weightsWidenAndTheDefaultChangesNothing() {
        val regular = TrueTypeFont(variable)
        val atDefault = TrueTypeFont(variable, mapOf("wght" to 400f))
        val black = TrueTypeFont(variable, mapOf("wght" to 900f))
        val glyph = regular.glyph('m'.code)
        assertEquals(regular.advance(glyph), atDefault.advance(glyph))
        assertTrue(black.advance(glyph) > regular.advance(glyph))
        // Out of range is clamped to the axis (Inter: 100–900).
        assertEquals(black.advance(glyph), TrueTypeFont(variable, mapOf("wght" to 2000f)).advance(glyph))
    }

    @Test
    fun everyThemeFamilyInstancesWithoutErrors() {
        val families = listOf("google_sans_flex", "raleway", "atkinson_hyperlegible_next", "bricolage_grotesque", "playfair_display", "space_grotesk", "funnel_display", "atkinson_hyperlegible_mono")
        for (family in families) {
            val font = TrueTypeFont(read("font/$family.ttf"), mapOf("wght" to 650f))
            val glyphs = sample.map { font.glyph(it.code) }.filter { it != 0 }.toSet()
            assertTrue(glyphs.isNotEmpty(), family)
            val subset = TrueTypeFont(font.subset(glyphs))
            for (glyph in glyphs) assertEquals(font.advance(glyph), subset.advance(glyph), "$family glyph $glyph")
            assertTrue(font.advance(font.glyph('H'.code)) > 0, family)
        }
    }
}
