package io.hiki.app.canvas

import androidx.compose.material3.ColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import io.hiki.app.editor.CalloutPalette
import io.hiki.core.canvas.ItemColor
import io.hiki.core.markdown.CalloutType

/**
 * The canvas's surfaces, chosen per mode (docs/canvas.md §6.5, decided 3/11): no outlines, no shadow at rest.
 *
 * | Layer | Light | Dark |
 * |---|---|---|
 * | Plane | surfaceContainer | surfaceContainerLowest |
 * | Frame | surfaceContainerLowest | surfaceContainer |
 * | Card in a frame | surfaceContainerLow | surfaceContainerHighest |
 * | Card on the plane | surfaceContainerLowest | surfaceContainerHighest |
 */
class CanvasSurfaces(val scheme: ColorScheme) {
    val dark: Boolean = scheme.surface.luminance() < 0.5f
    val plane: Color = if (dark) scheme.surfaceContainerLowest else scheme.surfaceContainer
    val frame: Color = if (dark) scheme.surfaceContainer else scheme.surfaceContainerLowest
    val cardInFrame: Color = if (dark) scheme.surfaceContainerHighest else scheme.surfaceContainerLow
    val cardOnPlane: Color = if (dark) scheme.surfaceContainerHighest else scheme.surfaceContainerLowest

    /** The plane's grid dots (shown ≥ 60 % zoom, §6.2). */
    val gridDot: Color = scheme.outlineVariant.copy(alpha = if (dark) 0.5f else 0.7f)

    /** A frame at Overview: `primaryContainer` 45 % into the frame surface (mockup). */
    val overviewFrame: Color = scheme.primaryContainer.copy(alpha = 0.45f).compositeOver(frame)

    /** Greek bars of the Compact level. */
    val greek: Color = scheme.onSurfaceVariant.copy(alpha = 0.28f)

    /** An item colour's container and on-container (§6.5: the callout palette; Red = error roles; Grey = surfaceVariant). */
    fun colors(color: ItemColor): ItemColors = when (color) {
        ItemColor.Blue -> callout(CalloutType.Note)
        ItemColor.Green -> callout(CalloutType.Tip)
        ItemColor.Purple -> callout(CalloutType.Important)
        ItemColor.Amber -> callout(CalloutType.Warning)
        ItemColor.Red -> ItemColors(scheme.errorContainer, scheme.onErrorContainer)
        ItemColor.Grey -> ItemColors(scheme.surfaceVariant, scheme.onSurfaceVariant)
    }

    private fun callout(type: CalloutType): ItemColors = CalloutPalette.colors(type, scheme).let { ItemColors(it.container, it.onContainer) }

    /** A card's fill: its colour's container, else the surface for where it sits. */
    fun cardFill(color: ItemColor?, inFrame: Boolean): Color = color?.let { colors(it).container } ?: if (inFrame) cardInFrame else cardOnPlane

    fun cardText(color: ItemColor?): Color = color?.let { colors(it).onContainer } ?: scheme.onSurface

    /** A coloured frame: the container at 50 % mixed into the frame surface (still opaque). */
    fun frameFill(color: ItemColor?): Color = color?.let { colors(it).container.copy(alpha = 0.5f).compositeOver(frame) } ?: frame

    fun frameTitle(color: ItemColor?): Color = color?.let { colors(it).onContainer } ?: scheme.onSurfaceVariant
}

data class ItemColors(val container: Color, val onContainer: Color)
