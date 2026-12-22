package io.hiki.app.properties

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.layout
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.PropertySymbols
import io.hiki.app.icons.TypeSymbols
import io.hiki.app.ui.focusIndicatorSemantics
import io.hiki.app.ui.focusVisible

internal fun PropertyIcon.vector(): ImageVector = when (this) {
    PropertyIcon.Text -> PropertySymbols.Notes
    PropertyIcon.Number -> PropertySymbols.Tag
    PropertyIcon.Checkbox -> PropertySymbols.CheckBox
    PropertyIcon.Date -> PropertySymbols.CalendarToday
    PropertyIcon.DateTime -> PropertySymbols.Schedule
    PropertyIcon.Select -> PropertySymbols.ArrowDropDownCircle
    PropertyIcon.List -> PropertySymbols.FormatListBulleted
    PropertyIcon.Group -> PropertySymbols.DataObject
    PropertyIcon.Tag -> io.hiki.app.icons.DatabaseSymbols.Sell
    PropertyIcon.Computed -> io.hiki.app.icons.DatabaseSymbols.Function
    is PropertyIcon.Type -> typeIcon(symbol)
}

/**
 * A type's icon from its `TypeDefinition.icon` (a Material Symbols name): the matching vector of [TypeSymbols], else
 * `category` (no icon, or one outside the app's set; proposed).
 */
internal fun typeIcon(symbol: String?): ImageVector = symbol?.let(TypeSymbols::byName) ?: PropertySymbols.Category

/**
 * Lets the content start [start] before its slot and overhang [vertical] above and below without taking that room
 * (CSS negative margins): `.val-input` / `.val-btn` draw their padding into the gap so their text lines up with the
 * value column.
 */
internal fun Modifier.overhang(start: Dp, vertical: Dp = 0.dp, end: Dp = 0.dp): Modifier = layout { measurable, constraints ->
    val startPx = start.roundToPx()
    val endPx = end.roundToPx()
    val verticalPx = vertical.roundToPx()
    val widened = if (constraints.hasBoundedWidth) {
        constraints.copy(
            minWidth = (constraints.minWidth + startPx + endPx).coerceAtLeast(0),
            maxWidth = constraints.maxWidth + startPx + endPx,
        )
    } else {
        constraints
    }
    val placeable = measurable.measure(widened)
    val width = (placeable.width - startPx - endPx).coerceAtLeast(0)
    val height = (placeable.height - 2 * verticalPx).coerceAtLeast(0)
    layout(width, height) { placeable.place(-startPx, -verticalPx) }
}

/** A flat hover state layer (no ripple) in [color] at [alpha], clipped to [shape]. */
@Composable
internal fun Modifier.hoverLayer(
    interactionSource: MutableInteractionSource,
    shape: Shape,
    color: Color = MaterialTheme.colorScheme.onSurface,
    alpha: Float = PropertiesMetrics.ButtonHoverAlpha,
    forced: Boolean = false,
): Modifier {
    val hovered by interactionSource.collectIsHoveredAsState()
    return hoverable(interactionSource).then(
        if (hovered || forced) Modifier.background(color.copy(alpha = alpha), shape) else Modifier,
    )
}

/**
 * The 2 dp `primary` ring of keyboard focus (`:focus-visible` in the reference): not after a click, which also focuses
 * a clickable on desktop (see [focusVisible]).
 */
@Composable
internal fun Modifier.focusRing(interactionSource: MutableInteractionSource, shape: Shape): Modifier {
    val visible = focusVisible(interactionSource)
    return focusIndicatorSemantics(visible).then(if (visible) Modifier.border(2.dp, MaterialTheme.colorScheme.primary, shape) else Modifier)
}

/** A filled field's bottom indicator ([thickness] in [color]). */
internal fun Modifier.bottomIndicator(thickness: Dp, color: Color): Modifier = drawBehind {
    val height = thickness.toPx()
    drawRect(color, topLeft = Offset(0f, size.height - height), size = Size(size.width, height))
}

/** A small round icon button without ripple: [size] slot, [iconSize] glyph, hover 8 % of its content colour. */
@Composable
internal fun SmallIconButton(
    icon: ImageVector,
    contentDescription: String?,
    onClick: () -> Unit,
    size: Dp,
    iconSize: Dp,
    tint: Color,
    modifier: Modifier = Modifier,
    hoverAlpha: Float = PropertiesMetrics.ButtonHoverAlpha,
    hoverColor: Color = MaterialTheme.colorScheme.onSurface,
) {
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        modifier = modifier
            .size(size)
            .hoverLayer(interactionSource, CircleShape, hoverColor, hoverAlpha)
            .focusRing(interactionSource, CircleShape)
            .clickable(interactionSource, indication = null, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription, tint = tint, modifier = Modifier.size(iconSize))
    }
}
