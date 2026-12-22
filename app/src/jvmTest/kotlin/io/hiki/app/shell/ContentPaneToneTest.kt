package io.hiki.app.shell

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.expressiveLightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import io.hiki.app.theme.contentPaneColor
import io.hiki.app.theme.forContentPane
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The colour scheme inside the content pane (ui-sidebar.md "Content pane"): variant A tones, the dark ladder lifted. */
class ContentPaneToneTest {
    private fun tone(color: Color): Float = color.convert(ColorSpaces.CieLab).red

    private fun near(actual: Float, expected: Float, what: String) {
        println("TONE | $what | $actual | expected $expected")
        assertTrue(abs(actual - expected) <= 1f, "$what: $actual, expected $expected")
    }

    @Test
    fun lightOnlyMovesSurfaceToThePane() {
        val scheme = expressiveLightColorScheme()
        val pane = scheme.forContentPane()
        assertEquals(scheme.surfaceContainerLowest, scheme.contentPaneColor())
        assertEquals(scheme.surfaceContainerLowest, pane.surface)
        assertEquals(scheme.surfaceContainerLowest, pane.background)
        assertEquals(scheme.surfaceContainerLow, pane.surfaceContainerLow)
        assertEquals(scheme.surfaceContainerHigh, pane.surfaceContainerHigh)
        assertEquals(scheme.surfaceContainerHighest, pane.surfaceContainerHighest)
    }

    @Test
    fun darkLiftsTheLadderAboveThePane() {
        val scheme = darkColorScheme()
        val pane = scheme.forContentPane()
        assertEquals(scheme.surfaceContainerHigh, scheme.contentPaneColor())
        assertEquals(scheme.surfaceContainerHigh, pane.surface)
        val lift = tone(scheme.surfaceContainerHigh) - tone(scheme.surface)
        near(lift, 11f, "lift (pane − surface)")
        near(tone(pane.surfaceContainerLow), tone(scheme.surfaceContainerLow) + lift, "surfaceContainerLow")
        near(tone(pane.surfaceContainer), tone(scheme.surfaceContainer) + lift, "surfaceContainer")
        near(tone(pane.surfaceContainerHigh), tone(scheme.surfaceContainerHigh) + lift, "surfaceContainerHigh")
        near(tone(pane.surfaceContainerHighest), tone(scheme.surfaceContainerHighest) + lift, "surfaceContainerHighest")
        // Every container a component puts on the page lies above the pane, in the original order.
        val ladder = listOf(pane.surface, pane.surfaceContainerLow, pane.surfaceContainer, pane.surfaceContainerHigh, pane.surfaceContainerHighest).map(::tone)
        assertEquals(ladder.sorted(), ladder)
        assertEquals(ladder.size, ladder.toSet().size)
        // Text stays readable on the highest container (onSurface T90 vs ≈ T33).
        assertTrue(tone(pane.onSurface) - tone(pane.surfaceContainerHighest) > 50f)
    }
}
