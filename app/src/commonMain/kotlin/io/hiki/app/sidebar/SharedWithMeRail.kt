package io.hiki.app.sidebar

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hiki.app.theme.withThemeFontFamily
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.app.ui.menu.HikiMenuScope

/*
 * The rail's **Shared with me** section (ui-groups.md §5.4; reference Protiki/groups/groups.html, screen "notice",
 * states "shared" and "shared-hidden"): under the pages, before Trash. Rows have the tree row's metrics (40 dp, full
 * pill, 12 dp start, 20 dp icon, 8 dp gap, 14/20 medium in `onSurfaceVariant`), a trailing 12 sp hint (where it comes
 * from) or the **New** pill. A row with a menu opens it on a click (Open first, then Hide), as the reference does; a row
 * without one opens at once. The last row, "1 hidden" (`visibility_off`), opens the hidden ones with **Show**.
 */

/** One row of Shared with me. [menu] fills the row's menu (Open, Hide); [onRemove] shows a × (a kept link). */
internal data class SharedRailEntry(
    val key: String,
    val title: String,
    val icon: ImageVector,
    val hint: String?,
    val isNew: Boolean,
    val selected: Boolean,
    val onOpen: () -> Unit,
    val menu: (HikiMenuScope.(close: () -> Unit) -> Unit)? = null,
)

/** The 20 dp **New** pill (ui-groups.md §5.1): `tertiary` / `onTertiary`, 11 sp semibold, 8 dp side padding. */
@Composable
internal fun NewPill(modifier: Modifier = Modifier) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .testTag("new-pill")
            .height(20.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.tertiary)
            .padding(horizontal = 8.dp),
    ) {
        Text(
            "New",
            style = TextStyle(fontSize = 11.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 0.3.sp).withThemeFontFamily(),
            color = MaterialTheme.colorScheme.onTertiary,
            maxLines = 1,
        )
    }
}

/**
 * The section: its header ("Shared with me", the sidebar's section header) and [entries], then the "N hidden" row when
 * [hiddenCount] > 0 ([hiddenMenu] lists them with Show). Nothing at all without entries or hidden ones.
 */
@Composable
internal fun SharedWithMeRail(
    entries: List<SharedRailEntry>,
    hiddenCount: Int,
    hiddenMenu: HikiMenuScope.(close: () -> Unit) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (entries.isEmpty() && hiddenCount == 0) return
    Column(modifier.fillMaxWidth().testTag("rail-shared-with-me")) {
        SectionHeader(title = "Shared with me")
        entries.forEach { entry -> SharedRailRow(entry) }
        if (hiddenCount > 0) {
            var open by remember { mutableStateOf(false) }
            Box {
                SharedRailRow(
                    SharedRailEntry(
                        key = "hidden",
                        title = "$hiddenCount hidden",
                        icon = io.hiki.app.icons.DatabaseSymbols.VisibilityOff,
                        hint = null,
                        isNew = false,
                        selected = false,
                        onOpen = { open = true },
                    ),
                )
                HikiMenu(expanded = open, onDismissRequest = { open = false }, leadingSlotWidth = 24.dp, modifier = Modifier.testTag("rail-shared-hidden-menu")) {
                    hiddenMenu { open = false }
                }
            }
        }
    }
}

@Composable
private fun SharedRailRow(entry: SharedRailEntry) {
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val focused by interactionSource.collectIsFocusedAsState()
    val pressed by interactionSource.collectIsPressedAsState()
    val colors = MaterialTheme.colorScheme
    val layerAlpha by animateFloatAsState(
        when {
            pressed || focused -> 0.10f
            hovered -> 0.08f
            else -> 0f
        },
        MaterialTheme.motionScheme.fastEffectsSpec(),
    )
    var menuOpen by remember { mutableStateOf(false) }
    val content = if (entry.selected) colors.onSecondaryContainer else colors.onSurfaceVariant
    Box(Modifier.fillMaxWidth().padding(vertical = SidebarMetrics.RowVerticalMargin)) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .height(40.dp)
                .clip(RoundedCornerShape(20.dp))
                .background(if (entry.selected) colors.secondaryContainer else colors.surface.copy(alpha = 0f))
                .background(content.copy(alpha = layerAlpha))
                .clickable(interactionSource, indication = null, role = Role.Button, onClick = { if (entry.menu != null) menuOpen = true else entry.onOpen() })
                .testTag("rail-shared-${entry.key}")
                .padding(start = SidebarMetrics.LeadingPaddingStart, end = SidebarMetrics.LeadingPaddingEnd),
        ) {
            Icon(entry.icon, contentDescription = null, tint = content, modifier = Modifier.size(SidebarMetrics.PageIconSize))
            Spacer(Modifier.width(SidebarMetrics.PageIconLabelGap))
            Text(
                entry.title,
                style = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium).withThemeFontFamily(),
                color = content,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (entry.isNew) {
                Spacer(Modifier.width(8.dp))
                NewPill()
            } else if (entry.hint != null) {
                Spacer(Modifier.width(8.dp))
                Text(
                    entry.hint,
                    style = TextStyle(fontSize = 12.sp, lineHeight = 16.sp).withThemeFontFamily(),
                    color = content.copy(alpha = 0.8f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (entry.menu != null) {
            HikiMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }, leadingSlotWidth = 24.dp) {
                entry.menu.invoke(this) { menuOpen = false }
            }
        }
    }
}
