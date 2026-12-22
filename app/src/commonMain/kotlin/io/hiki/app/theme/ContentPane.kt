package io.hiki.app.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.colorspace.ColorSpaces
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * The raised content pane of the wide shell (hiki/docs/ui-sidebar.md "Content pane (requested 2026-11-17)"): the
 * window is the sidebar's `surfaceContainer`, and everything right of the sidebar sits in a pane with large corners,
 * as in the Settings dialog and the admin frame (ui-admin.md "Frame", variant A tones).
 */
object ContentPaneMetrics {
    /** The pane's corners (the admin pane's 28 dp). */
    val Corner: Dp = 28.dp

    /** Margin on the pane's top, end and bottom. The start has none: the sidebar's 12 dp end padding is the gap. */
    val Margin: Dp = 8.dp

    /**
     * The content top bar's top padding inside the pane: 8 dp margin + 4 dp = 12 dp from the window's top, the
     * sidebar's top padding, so the bar's 48 dp row lines up with the sidebar's top row.
     */
    val TopBarTopPadding: Dp = 4.dp

    /** The content's scrollbar: 4 dp off the pane's end, as in the Settings pane. */
    val ScrollbarEndInset: Dp = 4.dp

    /** Free track below the content's scrollbar, so its thumb never runs into the rounded corner. */
    val ScrollbarBottomInset: Dp = Corner
}

/** Whether [this] is a dark scheme (judged by its surface, so dynamic colour schemes work too). */
internal fun ColorScheme.isDark(): Boolean = surface.luminance() < 0.5f

/** The pane's tone (variant A): `surfaceContainerLowest` light, `surfaceContainerHigh` dark. */
internal fun ColorScheme.contentPaneColor(): Color = if (isDark()) surfaceContainerHigh else surfaceContainerLowest

/**
 * The colour scheme inside the pane: `surface` and `background` are the pane's tone, so whatever paints `surface`
 * (sticky headers, `Surface` defaults, bars) matches the pane.
 *
 * - **Light:** the pane (`surfaceContainerLowest`, T100) is just above the old `surface` (T98); every container is
 *   below it, so nothing else changes.
 * - **Dark:** the pane (`surfaceContainerHigh`, T17) is far above the old `surface` (T6), so the containers would
 *   sink into it (rows on `surfaceContainerHigh` vanish, `surfaceContainer` menus look darker than the page). The
 *   whole surface ladder is lifted by the same L* step (pane − surface ≈ 11), which keeps every distance the
 *   components were designed with: rows `surfaceContainerHigh` T17 → T28, headers `surfaceContainerHighest`
 *   T22 → T33, menus `surfaceContainer` T12 → T23. Hue and chroma are kept, so dynamic schemes lift the same way.
 *   This is the admin frame's variant A: its items inside a dark pane are `surfaceContainerHighest` (T22), the same
 *   lift applied to `surfaceContainerLow` (T10).
 */
internal fun ColorScheme.forContentPane(): ColorScheme {
    val pane = contentPaneColor()
    if (!isDark()) return copy(surface = pane, background = pane)
    val lift = lightness(pane) - lightness(surface)
    fun Color.lifted(): Color = withLightness(this, lightness(this) + lift)
    return copy(
        surface = pane,
        background = pane,
        surfaceDim = surfaceDim.lifted(),
        surfaceBright = surfaceBright.lifted(),
        surfaceContainerLowest = surfaceContainerLowest.lifted(),
        surfaceContainerLow = surfaceContainerLow.lifted(),
        surfaceContainer = surfaceContainer.lifted(),
        surfaceContainerHigh = surfaceContainerHigh.lifted(),
        surfaceContainerHighest = surfaceContainerHighest.lifted(),
    )
}

/** CIE L* of [color] (M3's "tone"). */
private fun lightness(color: Color): Float = color.convert(ColorSpaces.CieLab).red

/** [color] with CIE L* [lightness], hue and chroma kept. */
private fun withLightness(color: Color, lightness: Float): Color {
    val lab = color.convert(ColorSpaces.CieLab)
    return Color(lightness.coerceIn(0f, 100f), lab.green, lab.blue, color.alpha, ColorSpaces.CieLab).convert(ColorSpaces.Srgb)
}

/**
 * Provides the pane's colour scheme ([forContentPane]) to [content], with the theme's motion, shapes and typography,
 * and `onSurface` as the content colour.
 */
@Composable
fun ContentPaneTheme(content: @Composable () -> Unit) {
    val outer = MaterialTheme.colorScheme
    val paneScheme = remember(outer) { outer.forContentPane() }
    MaterialExpressiveTheme(
        colorScheme = paneScheme,
        motionScheme = MaterialTheme.motionScheme,
        shapes = MaterialTheme.shapes,
        typography = MaterialTheme.typography,
    ) {
        CompositionLocalProvider(LocalContentColor provides paneScheme.onSurface, content = content)
    }
}
