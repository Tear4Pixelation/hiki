package io.hiki.app.sidebar

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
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
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hiki.app.accounts.initialsOf
import io.hiki.app.icons.IdentitySymbols
import io.hiki.app.identity.UserAvatar
import io.hiki.app.identity.WorkspaceAvatar
import io.hiki.app.identity.WorkspaceAvatarSize
import io.hiki.app.theme.withThemeFontFamily

// The sidebar's identity controls (hiki/docs/ui-app-identity.md §1, §5): the workspace button in the header, the user
// row in the footer, and their collapsed-rail forms. Visuals only; the menus are attached by the caller.

/** A pill-shaped clickable with the `onSurface` state layer: 8 % hover, 10 % focus, press and while [active]. */
@Composable
private fun Modifier.stateLayerButton(
    interactionSource: MutableInteractionSource,
    active: Boolean,
    onClick: (() -> Unit)?,
    label: String,
): Modifier {
    val hovered by interactionSource.collectIsHoveredAsState()
    val pressed by interactionSource.collectIsPressedAsState()
    val focused by interactionSource.collectIsFocusedAsState()
    val alpha by animateFloatAsState(
        when {
            onClick == null -> 0f
            pressed || focused || active -> 0.10f
            hovered -> 0.08f
            else -> 0f
        },
        MaterialTheme.motionScheme.fastEffectsSpec(),
    )
    val layer = MaterialTheme.colorScheme.onSurface.copy(alpha = alpha)
    return this
        .clip(CircleShape)
        .background(layer)
        .then(
            if (onClick != null) {
                Modifier
                    .hoverable(interactionSource)
                    .clickable(interactionSource, indication = null, role = Role.Button, onClickLabel = label, onClick = onClick)
            } else {
                Modifier
            },
        )
        .semantics { contentDescription = label }
}

/**
 * The header's workspace button (§1): 48 dp, fully round, transparent; 12 dp start, 4 dp end; the 32 dp workspace
 * avatar; 12 dp gap; the name (16 sp medium, ellipsized, shrinking before the chevron); `unfold_more` 20 dp 2 dp after
 * it. [expanded]: its menu is open (the 10 % state layer). A plain tooltip shows the full name when ellipsized.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkspaceHeaderButton(
    name: String,
    image: ImageBitmap?,
    onClick: (() -> Unit)?,
    expanded: Boolean,
    modifier: Modifier = Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    var ellipsized by remember { mutableStateOf(false) }
    val label = if (onClick != null) "Workspace: $name. Switch workspace" else "Workspace: $name"
    val button: @Composable () -> Unit = {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = modifier
                .height(48.dp)
                .stateLayerButton(interactionSource, expanded, onClick, label)
                .padding(start = 12.dp, end = 4.dp)
                .testTag("workspace-button"),
        ) {
            WorkspaceAvatar(initialsOf(name), image, WorkspaceAvatarSize.Header, Modifier.testTag("workspace-avatar"))
            Spacer(Modifier.width(12.dp))
            Text(
                text = name,
                style = TextStyle(fontSize = 16.sp, fontWeight = FontWeight.Medium, lineHeight = 24.sp).withThemeFontFamily(),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                onTextLayout = { layout -> ellipsized = layout.hasVisualOverflow },
                modifier = Modifier.weight(1f, fill = false).testTag("workspace-name"),
            )
            if (onClick != null) {
                Spacer(Modifier.width(2.dp))
                Icon(IdentitySymbols.UnfoldMore, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
            }
        }
    }
    if (ellipsized) {
        TooltipBox(
            positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
            tooltip = { PlainTooltip { Text(name) } },
            state = rememberTooltipState(),
        ) { button() }
    } else {
        button()
    }
}

/** The collapsed rail's workspace icon: a 48 dp round button with the 32 dp avatar (§1 "Collapsed rail"). */
@Composable
fun CollapsedWorkspaceIcon(name: String, image: ImageBitmap?, onClick: (() -> Unit)?, modifier: Modifier = Modifier, expanded: Boolean = false) {
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .size(48.dp)
            .stateLayerButton(interactionSource, expanded, onClick, if (onClick != null) "Workspace: $name. Switch workspace" else "Workspace: $name")
            .testTag("collapsed-workspace-button"),
    ) {
        WorkspaceAvatar(initialsOf(name), image, WorkspaceAvatarSize.Header)
    }
}

/**
 * The footer row's trailing status (only when it needs a glance): `sync_problem` in `error`, `cloud_off`, or for a full
 * workspace `cloud_off` in `error` (ui-storage.md).
 */
enum class FooterStatus { None, SyncStopped, Offline, WorkspaceFull }

/**
 * The footer's user row (§5, alternative A plain): 56 dp, fully round, 12 dp start and end (the avatar's left edge on
 * the rail's 24 dp edge); 40 dp avatar; 12 dp gap; the name (14 sp medium) over the organization or "Personal"
 * (12 sp, `onSurfaceVariant`); the status icon when it needs a glance; `unfold_more`.
 */
@Composable
fun UserRowButton(
    line1: String,
    line2: String,
    initials: String,
    status: FooterStatus,
    onClick: () -> Unit,
    expanded: Boolean,
    modifier: Modifier = Modifier,
    avatarIcon: ImageVector? = null,
    label: String = "$line1, $line2. Account menu",
) {
    val interactionSource = remember { MutableInteractionSource() }
    val colors = MaterialTheme.colorScheme
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .height(56.dp)
            .stateLayerButton(interactionSource, expanded, onClick, label)
            .padding(horizontal = 12.dp)
            .testTag("user-row"),
    ) {
        UserAvatar(initials, icon = avatarIcon, modifier = Modifier.testTag("user-avatar"))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(line1, style = MaterialTheme.typography.labelLarge, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("user-name"))
            Text(
                line2,
                style = TextStyle(fontSize = 12.sp, lineHeight = 16.sp).withThemeFontFamily(),
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        when (status) {
            FooterStatus.SyncStopped -> {
                Spacer(Modifier.width(8.dp))
                Icon(IdentitySymbols.SyncProblem, contentDescription = "Sync stopped", tint = colors.error, modifier = Modifier.size(20.dp))
            }
            FooterStatus.Offline -> {
                Spacer(Modifier.width(8.dp))
                Icon(IdentitySymbols.CloudOff, contentDescription = "Offline: changes are kept on this device", tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
            }
            FooterStatus.WorkspaceFull -> {
                Spacer(Modifier.width(8.dp))
                Icon(
                    IdentitySymbols.CloudOff,
                    contentDescription = "Workspace full: changes are kept on this device",
                    tint = colors.error,
                    modifier = Modifier.size(20.dp).testTag("user-row-workspace-full"),
                )
            }
            FooterStatus.None -> Unit
        }
        Spacer(Modifier.width(8.dp))
        Icon(IdentitySymbols.UnfoldMore, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
    }
}

/** The collapsed rail's avatar: a 48 dp round button, with an 8 dp `error` badge for Sync stopped or Offline. */
@Composable
fun CollapsedUserAvatar(
    initials: String,
    status: FooterStatus,
    onClick: () -> Unit,
    label: String,
    modifier: Modifier = Modifier,
    expanded: Boolean = false,
    avatarIcon: ImageVector? = null,
) {
    val interactionSource = remember { MutableInteractionSource() }
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier.size(48.dp).stateLayerButton(interactionSource, expanded, onClick, label).testTag("collapsed-user-button"),
    ) {
        UserAvatar(initials, icon = avatarIcon)
        if (status != FooterStatus.None) {
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .offset(x = (-4).dp, y = 4.dp)
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(MaterialTheme.colorScheme.error)
                    .testTag("footer-badge"),
            )
        }
    }
}

/**
 * The **Personal** tag on the account's own personal workspace in the switcher (ui-agents.md §5, the reference's menu
 * `.tag`): 24 dp high, 8 dp side padding and corners, 12 sp medium; `tertiary` / `onTertiary`, inverted on the selected
 * item (whose background is `tertiary`).
 */
@Composable
internal fun PersonalTag(selected: Boolean, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .testTag("personal-tag")
            .height(24.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (selected) colors.onTertiary else colors.tertiary)
            .padding(horizontal = 8.dp),
    ) {
        Text(
            PERSONAL_TAG_LABEL,
            style = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium).withThemeFontFamily(),
            color = if (selected) colors.tertiary else colors.onTertiary,
            maxLines = 1,
        )
    }
}

/** The tag's text (ui-agents.md §5). */
const val PERSONAL_TAG_LABEL = "Personal"
