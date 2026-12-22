package io.hiki.app.inbox

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.MaterialSymbols
import io.hiki.app.sidebar.InputKind
import io.hiki.app.sidebar.SidebarMetrics
import io.hiki.app.ui.focusVisible

/** Unread items over all workspaces (the sidebar count ignores the panel's scope and filters). */
@Composable
fun inboxUnreadCount(controller: InboxController): Int {
    val state by controller.repository.state.collectAsState()
    return remember(state.items) { state.items.count { it.unread } }
}

/** "Inbox, 3 unread" / "Inbox, no unread". */
internal fun inboxEntryDescription(unread: Int): String = if (unread == 0) "Inbox, no unread" else "Inbox, $unread unread"

/**
 * The sidebar's "Inbox" row (ui-inbox.md "Entry point"), under the rail's top row, above Pinned: the Trash row's shape
 * and metrics (full pill, 40 dp / 48 dp touch, 12 dp start padding, 20 dp icon, labelLarge); selected
 * (`secondaryContainer`, filled icon) while the inbox is open; the unread count as trailing text in `primary`.
 */
@Composable
fun InboxSidebarRow(controller: InboxController, inputKind: InputKind, onClick: () -> Unit = controller::toggle, modifier: Modifier = Modifier) {
    val unread = inboxUnreadCount(controller)
    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()
    val isPressed by interactionSource.collectIsPressedAsState()
    val keyboardFocus = focusVisible(interactionSource)
    val colors = MaterialTheme.colorScheme
    val selected = controller.isOpen
    val stateLayerAlpha by animateFloatAsState(
        targetValue = when {
            isPressed || keyboardFocus -> 0.10f
            isHovered -> 0.08f
            else -> 0f
        },
        animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(),
    )
    val contentColor = if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant
    val focusRequester = remember { FocusRequester() }
    DisposableEffect(controller, focusRequester) {
        controller.entryFocusRequester = focusRequester
        onDispose { if (controller.entryFocusRequester === focusRequester) controller.entryFocusRequester = null }
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .padding(vertical = SidebarMetrics.RowVerticalMargin)
            .fillMaxWidth()
            .height(SidebarMetrics.rowHeight(inputKind))
            .clip(CircleShape)
            .then(if (selected) Modifier.background(colors.secondaryContainer) else Modifier)
            .background(contentColor.copy(alpha = stateLayerAlpha))
            .then(if (keyboardFocus) Modifier.border(2.dp, colors.secondary, CircleShape) else Modifier)
            .focusRequester(focusRequester)
            .clickable(interactionSource = interactionSource, indication = null, role = Role.Button, onClick = onClick)
            .clearAndSetSemantics {
                role = Role.Button
                this.selected = selected
                contentDescription = inboxEntryDescription(unread)
                onClick(label = if (selected) "Close inbox" else "Open inbox") { onClick(); true }
            }
            .testTag(InboxTestTags.SIDEBAR_ROW)
            .padding(start = SidebarMetrics.LeadingPaddingStart, end = 16.dp),
    ) {
        Icon(
            imageVector = if (selected) MaterialSymbols.InboxFilled else MaterialSymbols.Inbox,
            contentDescription = null,
            tint = contentColor,
            modifier = Modifier.size(SidebarMetrics.PageIconSize),
        )
        Spacer(Modifier.width(SidebarMetrics.PageIconLabelGap))
        Text(
            text = "Inbox",
            style = MaterialTheme.typography.labelLarge,
            color = contentColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        InboxText.count(unread)?.let { count ->
            Text(text = count, style = MaterialTheme.typography.labelLarge, color = if (selected) colors.onSecondaryContainer else colors.primary)
        }
    }
}

/** The collapsed rail's "Inbox" icon: an M3 large badge (error / onError, labelSmall) with the unread count. */
@Composable
fun InboxRailIcon(controller: InboxController) {
    val unread = inboxUnreadCount(controller)
    val selected = controller.isOpen
    BadgedBox(
        badge = {
            InboxText.count(unread)?.let { count -> Badge { Text(count) } }
        },
    ) {
        Icon(
            imageVector = if (selected) MaterialSymbols.InboxFilled else MaterialSymbols.Inbox,
            contentDescription = null,
            modifier = Modifier.size(SidebarMetrics.TopBarIconSize),
        )
    }
}

/** The phone top app bar's menu icon with an M3 small badge (6 dp) while anything is unread. */
@Composable
fun InboxMenuBadge(controller: InboxController?, icon: @Composable () -> Unit) {
    val unread = controller?.let { inboxUnreadCount(it) } ?: 0
    if (unread == 0) {
        icon()
    } else {
        BadgedBox(badge = { Badge() }) { icon() }
    }
}

/** The phone menu button's label: "Open sidebar, 3 unread in Inbox". */
fun inboxMenuDescription(base: String, unread: Int): String = if (unread == 0) base else "$base, $unread unread in Inbox"
