package io.hiki.app.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import io.hiki.app.databases.DatabasesFixture
import io.hiki.app.properties.FxMarker
import io.hiki.app.theme.HikiTheme
import io.hiki.core.editing.TextWithSelection
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Pixel measurements of the `fx` marker: the glyphs' ink must be centred vertically in the marker's tinted box (the
 * inline chip in a text line and the standalone marker), within 0.5 dp.
 */
@OptIn(ExperimentalTestApi::class)
class FxChipAlignmentTest {

    private val testTag = "fx-marker-under-test"

    /** The vertical extent (first, last row) of pixels in [columns] that [matches]. */
    private fun rowsWhere(image: java.awt.image.BufferedImage, columns: IntRange, matches: (Int) -> Boolean): IntRange? {
        var first = -1
        var last = -1
        for (row in 0 until image.height) {
            if (columns.any { column -> column in 0 until image.width && matches(image.getRGB(column, row)) }) {
                if (first < 0) first = row
                last = row
            }
        }
        return if (first < 0) null else first..last
    }

    private fun distance(first: Int, second: Int): Int =
        kotlin.math.abs(((first shr 16) and 255) - ((second shr 16) and 255)) + kotlin.math.abs(((first shr 8) and 255) - ((second shr 8) and 255)) + kotlin.math.abs((first and 255) - (second and 255))

    /**
     * [tint] columns lie inside the box but left of the glyphs; [glyphs] are the glyph columns. Returns the box's and
     * the ink's vertical centre in pixels.
     */
    private fun centres(image: ImageBitmap, tint: IntRange, glyphs: IntRange): Pair<Double, Double> {
        val awt = image.toAwtImage()
        val background = awt.getRGB(0, 0)
        val boxRows = rowsWhere(awt, tint) { pixel -> distance(pixel, background) > 12 }!!
        val fill = awt.getRGB(tint.first, (boxRows.first + boxRows.last) / 2)
        val inkRows = rowsWhere(awt, glyphs) { pixel -> distance(pixel, fill) > 150 }!!
        return (boxRows.first + boxRows.last + 1) / 2.0 to (inkRows.first + inkRows.last + 1) / 2.0
    }

    @Test
    fun standaloneMarkerInkIsCentredInItsBox() = runComposeUiTest {
        setContent {
            HikiTheme(darkTheme = false) {
                Box(Modifier.size(60.dp).testTag(testTag).background(androidx.compose.ui.graphics.Color.White)) { FxMarker() }
            }
        }
        waitForIdle()
        val image = onNodeWithTag(testTag).captureToImage()
        val density = density.density
        // The marker is 4 dp padding + glyphs; the tint column sits in the left padding, the glyphs in the middle.
        val (boxCentre, inkCentre) = centres(image, (1.5f * density).toInt()..(2f * density).toInt(), (5f * density).toInt()..(11f * density).toInt())
        assertTrue(kotlin.math.abs(boxCentre - inkCentre) <= 0.5 * density, "ink centre $inkCentre vs box centre $boxCentre")
    }

    @Test
    fun inlineChipFxInkIsCentredInItsPill() = runComposeUiTest {
        DatabasesFixture(withBlock = false).open().use { fixture ->
            setContent {
                androidx.compose.runtime.CompositionLocalProvider(androidx.compose.ui.platform.LocalDensity provides androidx.compose.ui.unit.Density(2f)) {
                HikiTheme(darkTheme = false) {
                    PageEditor(
                        editor = fixture.editor,
                        pageTitle = { "Grades" },
                        onOpenPage = {},
                        onHistoryShortcut = { false },
                        contentPadding = PaddingValues(16.dp),
                        linkablePages = emptyList(),
                        storedTitle = "Grades",
                        modifier = Modifier.size(900.dp, 300.dp).background(androidx.compose.ui.graphics.Color.White),
                        header = {},
                    )
                }
                }
            }
            val text = "Grades of this school year. {= pages(Assessment).count() }"
            runOnIdle {
                fixture.editor.activate(fixture.firstBlockId, CaretPlacement.AtOffset(0))
                fixture.editor.editActiveText { TextWithSelection(text, text.length, text.length) }
                fixture.editor.deactivate()
            }
            waitUntil(timeoutMillis = 10_000) { fixture.editor.formulaValues["pages(Assessment).count()"] != null }
            waitForIdle()
            val node = onNode(hasText("fx", substring = true))
            val layouts = ArrayList<TextLayoutResult>()
            node.fetchSemanticsNode().config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
            val layout = layouts.single()
            val fxStart = layout.layoutInput.text.text.indexOf("fx")
            val start = layout.getBoundingBox(fxStart)
            val end = layout.getBoundingBox(fxStart + 1)
            val density = 2f
            val image = node.captureToImage()
            val glyphs = (start.left + 1f).toInt()..(end.right - 1f).toInt()
            val tint = (start.left - 2.5f * density).toInt()..(start.left - 1.5f * density).toInt()
            val (_, inkCentre) = centres(image, tint, glyphs)
            // The pill is drawn centred on the line (drawChips); the digits of the value are the text to match.
            val boxCentre = (layout.getLineTop(0) + layout.getLineBottom(0)) / 2.0
            var valueCentre = 0.0
            run {
                val awt = image.toAwtImage()
                val background = awt.getRGB(0, 0)
                val outline = rowsWhere(awt, (start.left - 4.2f * density).toInt()..(start.left - 3.8f * density).toInt()) { pixel -> distance(pixel, background) > 12 }
                val first = layout.getBoundingBox(0)
                val letter = rowsWhere(awt, (first.left + 1f).toInt()..(first.right - 1f).toInt()) { pixel -> distance(pixel, background) > 300 }
                val valueBox = layout.getBoundingBox(layout.layoutInput.text.text.indexOf("5"))
                val value = rowsWhere(awt, valueBox.left.toInt()..valueBox.right.toInt()) { pixel -> distance(pixel, background) > 300 }
                valueCentre = (value!!.first + value.last + 1) / 2.0
            }
            assertTrue(kotlin.math.abs(boxCentre - inkCentre) <= 0.5 * density, "ink centre $inkCentre vs pill centre $boxCentre")
            assertTrue(kotlin.math.abs(valueCentre - inkCentre) <= 1.0 * density, "ink centre $inkCentre vs the chip's value text centre $valueCentre")
        }
    }
}
