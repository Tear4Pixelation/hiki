package io.hiki.app.sidebar

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.MaterialSymbols

/** Gap above the Trash row, separating it from the tree. */
private val TrashRowTopGap = 8.dp

/**
 * "Trash" at the end of the Pages section (docs/ui-sidebar.md, "Trash"): the tree row's shape and
 * metrics (full pill, 12 dp start padding, 20 dp icon, 8 dp gap, labelLarge) but visually secondary:
 * label in `onSurfaceVariant`, no chevron or extras, never selected. The number of entries is shown at
 * the end like a navigation drawer item's badge label. One Tab stop of its own (not part of the tree's
 * roving focus); Enter or Space opens the trash.
 */
@Composable
internal fun TrashRow(trashCount: Int, inputKind: InputKind, onClick: () -> Unit, modifier: Modifier = Modifier, isDropTarget: Boolean = false) {
    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()
    val isFocused by interactionSource.collectIsFocusedAsState()
    val isPressed by interactionSource.collectIsPressedAsState()
    val colorScheme = MaterialTheme.colorScheme
    val stateLayerAlpha by animateFloatAsState(
        targetValue = when {
            isPressed -> 0.10f
            isFocused -> 0.10f
            isHovered -> 0.08f
            else -> 0f
        },
        animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
    )
    val description = when (trashCount) {
        0 -> "Trash, empty"
        1 -> "Trash, 1 page"
        else -> "Trash, $trashCount pages"
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .padding(top = TrashRowTopGap, bottom = SidebarMetrics.RowVerticalMargin)
            .fillMaxWidth()
            .height(SidebarMetrics.rowHeight(inputKind))
            .dropTargetOutline(isDropTarget)
            .clip(CircleShape)
            .background(colorScheme.onSurface.copy(alpha = stateLayerAlpha))
            .then(if (isFocused) Modifier.border(2.dp, colorScheme.secondary, CircleShape) else Modifier)
            .clickable(interactionSource = interactionSource, indication = null, role = Role.Button, onClick = onClick)
            .clearAndSetSemantics {
                role = Role.Button
                contentDescription = description
                onClick(label = "Open trash") { onClick(); true }
            }
            .padding(start = SidebarMetrics.LeadingPaddingStart, end = 16.dp),
    ) {
        Icon(
            imageVector = MaterialSymbols.Delete,
            contentDescription = null,
            tint = colorScheme.onSurfaceVariant,
            modifier = Modifier.size(SidebarMetrics.PageIconSize),
        )
        Spacer(Modifier.width(SidebarMetrics.PageIconLabelGap))
        Text(
            text = "Trash",
            style = MaterialTheme.typography.labelLarge,
            color = colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (trashCount > 0) {
            Text(
                text = trashCount.toString(),
                style = MaterialTheme.typography.labelLarge,
                color = colorScheme.onSurfaceVariant,
            )
        }
    }
}
