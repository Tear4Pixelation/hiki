package io.hiki.app.shell

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hiki.app.icons.MaterialSymbols
import io.hiki.app.platform.isApplePlatform
import io.hiki.app.theme.withThemeFontFamily
import io.hiki.app.types.Breadcrumb
import io.hiki.app.properties.focusRing
import io.hiki.app.properties.overhang
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role

/** What the Undo and Redo buttons show and do. */
internal class UndoRedoState(
    val canUndo: Boolean,
    val canRedo: Boolean,
    val onUndo: () -> Unit,
    val onRedo: () -> Unit,
)

/** The shortcut texts for the tooltips: "Ctrl+Z" etc., "⌘Z" etc. on Apple platforms. */
internal fun undoShortcutLabel(isApple: Boolean): String = if (isApple) "⌘Z" else "Ctrl+Z"

internal fun redoShortcutLabel(isApple: Boolean): String = if (isApple) "⇧⌘Z" else "Ctrl+Shift+Z"

/**
 * The Undo and Redo icon buttons (docs/ui-sidebar.md, "Undo and redo buttons"): standard M3 icon buttons
 * with 24 dp `undo`/`redo` symbols and plain tooltips naming the shortcut. With nothing to undo (or redo)
 * the button uses the M3 disabled state.
 */
@Composable
internal fun UndoRedoButtons(state: UndoRedoState) {
    val isApple = remember { isApplePlatform() }
    HistoryIconButton(
        icon = MaterialSymbols.UndoSize24,
        label = "Undo",
        tooltip = "Undo (${undoShortcutLabel(isApple)})",
        enabled = state.canUndo,
        onClick = state.onUndo,
    )
    HistoryIconButton(
        icon = MaterialSymbols.RedoSize24,
        label = "Redo",
        tooltip = "Redo (${redoShortcutLabel(isApple)})",
        enabled = state.canRedo,
        onClick = state.onRedo,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HistoryIconButton(icon: ImageVector, label: String, tooltip: String, enabled: Boolean, onClick: () -> Unit) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
        tooltip = { PlainTooltip { Text(tooltip) } },
        state = rememberTooltipState(),
    ) {
        IconButton(onClick = onClick, enabled = enabled) {
            Icon(icon, contentDescription = label, modifier = Modifier.size(24.dp))
        }
    }
}

private val BreadcrumbTextStyle = TextStyle(fontSize = 13.sp, lineHeight = 16.sp)

/**
 * The content area's top bar in wide windows: the open page's breadcrumbs on the start side (aligned with
 * the title below), [leadingActions] (the sync indicator), the Undo and Redo buttons and [trailingActions] on the end side.
 * 48 dp high with [topPadding] above (4 dp inside the content pane, so the row lines up with the sidebar's top
 * row: ui-sidebar.md "Content pane"); end inset 4 dp as in M3 top app bars.
 */
@Composable
internal fun ContentTopBar(
    breadcrumbs: List<Breadcrumb>,
    undoRedo: UndoRedoState,
    modifier: Modifier = Modifier,
    leadingActions: @Composable () -> Unit = {},
    topPadding: Dp = 8.dp,
    /** After Redo: the page's Outline button (docs/ui-outline.md §2). */
    trailingActions: @Composable () -> Unit = {},
) {
    Row(
        modifier = modifier.fillMaxWidth().padding(top = topPadding, end = 4.dp).height(48.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BreadcrumbLine(breadcrumbs, Modifier.weight(1f).padding(start = 40.dp, end = 16.dp))
        leadingActions()
        UndoRedoButtons(undoRedo)
        trailingActions()
    }
}

/**
 * Breadcrumbs, 13 sp `onSurfaceVariant`, joined by " / ". A crumb with an action (`Types` on a type's screen) is a
 * link: `.crumb` in the types reference (2 / 4 dp padding, 6 dp corners, an 8 % layer and `onSurface` on hover),
 * its padding drawn into the gap so its text stays where plain text would be.
 */
@Composable
internal fun BreadcrumbLine(breadcrumbs: List<Breadcrumb>, modifier: Modifier = Modifier) {
    val style = BreadcrumbTextStyle.withThemeFontFamily()
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    if (breadcrumbs.none { it.onClick != null }) {
        Text(
            text = breadcrumbs.joinToString(" / ") { it.label },
            style = style,
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = modifier,
        )
        return
    }
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        breadcrumbs.forEachIndexed { index, crumb ->
            if (index > 0) Text(" / ", style = style, color = color, maxLines = 1)
            val onClick = crumb.onClick
            if (onClick == null) {
                Text(crumb.label, style = style, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
            } else {
                CrumbLink(crumb.label, style, onClick)
            }
        }
    }
}

@Composable
private fun CrumbLink(label: String, style: TextStyle, onClick: () -> Unit) {
    val colorScheme = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val shape = RoundedCornerShape(6.dp)
    Text(
        label,
        style = style,
        color = if (hovered) colorScheme.onSurface else colorScheme.onSurfaceVariant,
        maxLines = 1,
        modifier = Modifier
            .overhang(start = 4.dp, vertical = 2.dp, end = 4.dp)
            .background(if (hovered) colorScheme.onSurface.copy(alpha = 0.08f) else colorScheme.onSurface.copy(alpha = 0f), shape)
            .focusRing(interactionSource, shape)
            .hoverable(interactionSource)
            .clickable(interactionSource, indication = null, role = Role.Button, onClick = onClick)
            .padding(horizontal = 4.dp, vertical = 2.dp)
            .testTag("type-crumb-$label"),
    )
}
