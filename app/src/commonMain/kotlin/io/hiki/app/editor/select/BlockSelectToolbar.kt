package io.hiki.app.editor.select

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.EmbedSymbols
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.app.ui.menu.HikiMenuPlacement
import io.hiki.app.ui.menu.HikiMenuScope

const val BLOCK_SELECT_TOOLBAR_TAG = "block-select-toolbar"

/**
 * One action of the select toolbar (select-blocks.md §2, §4). [disabledReason]: shown disabled, the reason as its
 * tooltip. [labelled]: the label shows beside the icon on the floating toolbar (Comment, Embed elsewhere…). [menu]:
 * opens an M3 menu above the button instead of running [onClick] (Turn into ▾, the overflow ⋯). [docked]: one of the
 * phone's five docked slots, with [shortLabel] under the icon.
 */
class SelectAction(
    val label: String,
    val icon: ImageVector,
    val onClick: () -> Unit = {},
    val disabledReason: String? = null,
    val labelled: Boolean = false,
    val danger: Boolean = false,
    /** The toolbar's one filled button (the range picker's Embed): `primary` container, label shown. */
    val filled: Boolean = false,
    val docked: Boolean = false,
    val shortLabel: String = label,
    val testTag: String? = null,
    val menu: (HikiMenuScope.(close: () -> Unit) -> Unit)? = null,
    /**
     * Composed in the button's box, so a popup in it is anchored at the button (the page picker of Embed elsewhere…
     * and, on the ⋯ button, Move to…). The caller decides when it shows.
     */
    val popup: (@Composable () -> Unit)? = null,
)

/** Sizes of the M3 Expressive floating toolbar (FloatingToolbarTokens) and the docked toolbar. */
internal object SelectToolbarMetrics {
    val Height = 64.dp
    val BottomOffset = 16.dp
    val ButtonHeight = 48.dp
    val DockedHeight = 80.dp
}

/**
 * The select toolbar: on desktop the M3 Expressive **floating toolbar** (vibrant: `primaryContainer`, elevation level 3,
 * 64 dp, 16 dp above the pane's bottom, centred): `[✕] N blocks │ actions │ trailing` (Delete after a divider).
 * [docked] (phones): the **docked toolbar**, full width at the bottom, a header row (✕, the count, Select all, the
 * trailing actions) above five labelled slots.
 */
@Composable
fun BlockSelectToolbar(
    count: Int,
    actions: List<SelectAction>,
    trailing: List<SelectAction>,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    docked: Boolean = false,
    /** Phones: Select all in the header row. */
    onSelectAll: (() -> Unit)? = null,
    /** The count's text; "N blocks" by default (the range picker says "Blocks 3–6 · 4 blocks"). */
    label: String = blocksText(count),
) {
    val colors = MaterialTheme.colorScheme
    if (docked) {
        Column(
            modifier
                .fillMaxWidth()
                .background(colors.surfaceContainer)
                .navigationBarsPadding()
                .testTag(BLOCK_SELECT_TOOLBAR_TAG),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 4.dp)) {
                CompositionLocalProvider(LocalContentColor provides colors.onSurface) {
                    ToolbarButton(SelectAction("Leave select mode", EmbedSymbols.Close, onClose))
                    Text(label, style = MaterialTheme.typography.titleMedium, maxLines = 1, modifier = Modifier.weight(1f).padding(horizontal = 8.dp).liveCount(label))
                    if (onSelectAll != null) ToolbarButton(SelectAction("Select all", EmbedSymbols.SelectAll, onSelectAll))
                    trailing.forEach { ToolbarButton(it) }
                }
            }
            Row(
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth().height(SelectToolbarMetrics.DockedHeight).padding(horizontal = 8.dp),
            ) {
                CompositionLocalProvider(LocalContentColor provides colors.onSurfaceVariant) {
                    actions.filter { it.docked }.take(5).forEach { action -> DockedSlot(action, Modifier.weight(1f)) }
                }
            }
        }
        return
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        modifier = modifier
            .padding(bottom = SelectToolbarMetrics.BottomOffset)
            .shadow(6.dp, CircleShape) // elevation level 3
            .background(colors.primaryContainer, CircleShape)
            .height(SelectToolbarMetrics.Height)
            .padding(horizontal = 8.dp)
            .testTag(BLOCK_SELECT_TOOLBAR_TAG),
    ) {
        CompositionLocalProvider(LocalContentColor provides colors.onPrimaryContainer) {
            ToolbarButton(SelectAction("Leave select mode (Esc)", EmbedSymbols.Close, onClose, testTag = "select-close"))
            Text(
                label,
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                modifier = Modifier.padding(start = 4.dp, end = 12.dp).liveCount(label),
            )
            if (actions.isNotEmpty()) {
                ToolbarDivider()
                actions.forEach { ToolbarButton(it) }
            }
            if (trailing.isNotEmpty()) {
                ToolbarDivider()
                trailing.forEach { ToolbarButton(it) }
            }
        }
    }
}

private fun Modifier.liveCount(label: String): Modifier = semantics {
    contentDescription = label
    liveRegion = LiveRegionMode.Polite
}

@Composable
private fun ToolbarDivider() {
    Box(Modifier.padding(horizontal = 4.dp).width(1.dp).height(32.dp).background(MaterialTheme.colorScheme.outlineVariant))
}

/** A toolbar button: 48 dp high, full corners, an 8 % state layer on hover; with [SelectAction.labelled] icon + label. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ToolbarButton(action: SelectAction, showLabel: Boolean = action.labelled) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    val enabled = action.disabledReason == null
    var menuOpen by remember { mutableStateOf(false) }
    val contentColor = when {
        action.filled -> MaterialTheme.colorScheme.onPrimary
        action.danger -> MaterialTheme.colorScheme.error
        else -> LocalContentColor.current
    }
    val stateLayer = when {
        !enabled -> 0f
        pressed -> 0.10f
        hovered || menuOpen -> 0.08f
        else -> 0f
    }
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text(action.disabledReason ?: action.label) } },
        state = rememberTooltipState(),
    ) {
        Box {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                modifier = Modifier
                    .height(SelectToolbarMetrics.ButtonHeight)
                    .widthIn(min = SelectToolbarMetrics.ButtonHeight)
                    .clip(CircleShape)
                    .then(if (action.filled) Modifier.background(MaterialTheme.colorScheme.primary.copy(alpha = if (enabled) 1f else 0.38f)) else Modifier)
                    .background(contentColor.copy(alpha = stateLayer))
                    .focusProperties { canFocus = false }
                    .hoverable(interaction)
                    .clickable(interactionSource = interaction, indication = null, enabled = enabled, role = Role.Button) {
                        if (action.menu != null) menuOpen = true else action.onClick()
                    }
                    .then(if (action.testTag != null) Modifier.testTag(action.testTag) else Modifier)
                    .semantics { contentDescription = action.label }
                    .padding(horizontal = if (action.filled) 20.dp else 12.dp),
            ) {
                val tint = if (enabled) contentColor else contentColor.copy(alpha = 0.38f)
                Icon(action.icon, contentDescription = null, tint = tint, modifier = Modifier.size(24.dp))
                if (showLabel || action.filled) Text(action.label, style = MaterialTheme.typography.labelLarge, color = tint, maxLines = 1)
            }
            val menu = action.menu
            if (menu != null) {
                HikiMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }, placement = HikiMenuPlacement.Above) {
                    menu { menuOpen = false }
                }
            }
            action.popup?.invoke()
        }
    }
}

/** A docked toolbar slot: the icon in a 32 dp pill above a short label (labelMedium). */
@Composable
private fun DockedSlot(action: SelectAction, modifier: Modifier) {
    val enabled = action.disabledReason == null
    var menuOpen by remember { mutableStateOf(false) }
    val tint = LocalContentColor.current.let { if (enabled) it else it.copy(alpha = 0.38f) }
    Box(modifier, contentAlignment = Alignment.Center) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier
                .clip(RoundedCornerShape(16.dp))
                .clickable(enabled = enabled, role = Role.Button) { if (action.menu != null) menuOpen = true else action.onClick() }
                .then(if (action.testTag != null) Modifier.testTag(action.testTag) else Modifier)
                .semantics { contentDescription = action.label }
                .heightIn(min = 56.dp)
                .padding(horizontal = 4.dp, vertical = 4.dp),
        ) {
            Box(Modifier.size(width = 56.dp, height = 32.dp).clip(CircleShape), contentAlignment = Alignment.Center) {
                Icon(action.icon, contentDescription = null, tint = tint, modifier = Modifier.size(24.dp))
            }
            Spacer(Modifier.height(4.dp))
            Text(action.shortLabel, style = MaterialTheme.typography.labelMedium, color = tint, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        val menu = action.menu
        if (menu != null) {
            HikiMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }, placement = HikiMenuPlacement.Above) {
                menu { menuOpen = false }
            }
        }
        action.popup?.invoke()
    }
}
