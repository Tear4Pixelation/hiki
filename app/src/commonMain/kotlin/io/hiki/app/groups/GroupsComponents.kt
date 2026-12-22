package io.hiki.app.groups

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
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
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hiki.app.icons.DatabaseSymbols
import io.hiki.app.icons.FontSymbols
import io.hiki.app.icons.ShareSymbols
import io.hiki.app.identity.IdentityText
import io.hiki.app.identity.LocalPageHeadEndInset
import io.hiki.app.sharing.ConfirmButton
import io.hiki.app.sharing.ShareNote
import io.hiki.app.sharing.ShareTag
import io.hiki.app.sharing.ShareText
import io.hiki.app.sharing.TagTone
import io.hiki.app.theme.withThemeFontFamily

/*
 * The building blocks of Members & Groups (ui-groups.md §1; reference Protiki/groups/groups.html): the page head with
 * its crumb and actions, the trailing text buttons of rows, tags and notes. Rows, avatars, level buttons, group heads
 * and button groups are the share dialog's (ui-share.md), reused as they are.
 */

/** The glyphs of Members & Groups (the sharing set, plus `group_add` and `sync_lock` from [FontSymbols]). */
internal object GroupsSymbols {
    val Group: ImageVector get() = ShareSymbols.Group

    /** New group, Add to a group. */
    val GroupAdd: ImageVector get() = FontSymbols.GroupAdd
    val PersonAdd: ImageVector get() = ShareSymbols.PersonAdd
    val AddLink: ImageVector get() = ShareSymbols.AddLink

    /** SSO groups. */
    val SyncLock: ImageVector get() = FontSymbols.SyncLock
    val Block: ImageVector get() = DatabaseSymbols.Block
    val Lock: ImageVector get() = ShareSymbols.Lock
    val Info: ImageVector get() = ShareSymbols.Info
    val ChevronRight: ImageVector get() = ShareSymbols.ChevronRight
    val MoreVert: ImageVector get() = ShareSymbols.MoreVert
    val MoreHoriz: ImageVector get() = io.hiki.app.icons.MaterialSymbols.MoreHoriz
    val Badge: ImageVector get() = ShareSymbols.Badge
    val Delete: ImageVector get() = io.hiki.app.icons.MaterialSymbols.Delete
    val Warning: ImageVector get() = ShareSymbols.Warning
    val Description: ImageVector get() = io.hiki.app.icons.MaterialSymbols.Description
    val Category: ImageVector get() = ShareSymbols.Category
    val Add: ImageVector get() = ShareSymbols.Add
    val Link: ImageVector get() = ShareSymbols.Link
    val Copy: ImageVector get() = ShareSymbols.ContentCopy

    /** Agents (ui-agents.md "Common rules": `smart_toy`): the Agents tag, May add agents, agent rows. */
    val SmartToy: ImageVector get() = FontSymbols.SmartToy

    /** The personal workspace banner of Who has access. */
    val LockPerson: ImageVector get() = FontSymbols.LockPerson
    val Share: ImageVector get() = ShareSymbols.Share
    val GroupRemove: ImageVector get() = FontSymbols.GroupRemove
}

/** Text styles of the page head (the reference's `.ptitle`, `.psub`, `.crumb`). */
internal object GroupsText {
    @Composable
    fun title(compact: Boolean): TextStyle = IdentityText.title(compact, headingFont = false)

    @Composable
    fun subtitle(): TextStyle = IdentityText.supporting()

    @Composable
    fun crumb(): TextStyle = TextStyle(
        fontSize = 14.sp,
        lineHeight = 20.sp,
        fontWeight = FontWeight.Medium,
        lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None),
    ).withThemeFontFamily()
}

/**
 * A negative end margin of [amount] (the reference's `margin-right: -4px` on a trailing level button, `-12px` on a text
 * button): the element reports [amount] less width, so it reaches [amount] into the row's end padding.
 */
internal fun Modifier.endOverhang(amount: androidx.compose.ui.unit.Dp): Modifier = layout { measurable, constraints ->
    val overhang = amount.roundToPx()
    val placeable = measurable.measure(constraints)
    layout((placeable.width - overhang).coerceAtLeast(0), placeable.height) { placeable.place(0, 0) }
}

/** Negative vertical margins ([top] above, [bottom] below): the element reports less height and is drawn [top] higher. */
internal fun Modifier.verticalOverhang(top: androidx.compose.ui.unit.Dp, bottom: androidx.compose.ui.unit.Dp): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    val above = top.roundToPx()
    val below = bottom.roundToPx()
    layout(placeable.width, (placeable.height - above - below).coerceAtLeast(0)) { placeable.place(0, -above) }
}

/**
 * The page head (the reference's `.page-head`): an optional crumb ("Members & Groups ›", 14/20 medium `primary`, 4 dp
 * above the title), the title (32/40 SemiBold, 28/36 on phones), the subtitle (14/20, 4 dp below), all on the 16 dp
 * text edge; [actions] at the end, top-aligned 2 dp down, 12 dp from the titles (phones: under the head, 16 dp down).
 * 24 dp follow it. The end keeps [LocalPageHeadEndInset] clear for the pane's close button.
 */
@Composable
internal fun GroupsPageHead(
    title: String,
    subtitle: String?,
    compact: Boolean,
    crumb: String? = null,
    onCrumb: (() -> Unit)? = null,
    actions: (@Composable RowScope.() -> Unit)? = null,
) {
    Column(Modifier.fillMaxWidth().padding(bottom = 24.dp).testTag("groups-page-head")) {
        Row(Modifier.fillMaxWidth().padding(end = LocalPageHeadEndInset.current), verticalAlignment = Alignment.Top) {
            Column(Modifier.weight(1f).padding(horizontal = 16.dp)) {
                if (crumb != null) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(2.dp), modifier = Modifier.padding(bottom = 4.dp)) {
                        Text(
                            crumb,
                            style = GroupsText.crumb(),
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier
                                .clip(RoundedCornerShape(4.dp))
                                .clickable(role = Role.Button, enabled = onCrumb != null) { onCrumb?.invoke() }
                                .testTag("settings-breadcrumb"),
                        )
                        Icon(GroupsSymbols.ChevronRight, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
                    }
                }
                Text(title, style = GroupsText.title(compact), color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.semantics { heading() }.testTag("groups-page-title"))
                if (subtitle != null) {
                    Text(subtitle, style = GroupsText.subtitle(), color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp).testTag("groups-page-subtitle"))
                }
            }
            if (actions != null && !compact) {
                Spacer(Modifier.width(12.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 2.dp).testTag("groups-page-actions"), content = actions)
            }
        }
        if (actions != null && compact) {
            // 16 dp under the head plus the actions' own 2 dp (the reference's `.page-actions` padding).
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 16.dp, top = 18.dp).testTag("groups-page-actions"), content = actions)
        }
    }
}

/** A page's tonal action (the reference's `.btn.tonal.icon-lead`): 40 dp, 12/16 dp padding, an 18 dp icon. */
@Composable
internal fun PageAction(text: String, icon: ImageVector, onClick: () -> Unit, modifier: Modifier = Modifier) {
    ConfirmButton(text, onClick, modifier = modifier.height(40.dp), icon = icon)
}

/** A text button at a row's end (Remove, Unblock): its label overhangs the row's padding by 12 dp (`margin-right: -12px`). */
@Composable
internal fun RowTextButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, error: Boolean = false) {
    TextButton(
        onClick = onClick,
        modifier = modifier.endOverhang(12.dp).height(40.dp),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp),
    ) {
        Text(text, style = ShareText.label(), color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
    }
}

/**
 * A text button in a group head ("Add a group"): 36 dp, with the reference's `margin: -8px -12px -2px 0`, so the head
 * keeps its 26 dp and the label ends on the text edge.
 */
@Composable
internal fun HeadTextButton(text: String, icon: ImageVector?, onClick: () -> Unit, modifier: Modifier = Modifier) {
    TextButton(
        onClick = onClick,
        modifier = modifier.endOverhang(12.dp).verticalOverhang(top = 8.dp, bottom = 2.dp).height(36.dp),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(start = if (icon != null) 8.dp else 12.dp, end = 12.dp),
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
        }
        Text(text, style = ShareText.label())
    }
}

/** "You" (neutral), "Guest" (tertiary) and "Blocked" (error, with `block`) after a person's name. */
@Composable
internal fun PersonTags(you: Boolean, guest: Boolean, blocked: Boolean = false) {
    if (you) ShareTag("You", TagTone.Neutral)
    if (guest) ShareTag("Guest", TagTone.Tertiary)
    if (blocked) ShareTag("Blocked", TagTone.Error, icon = GroupsSymbols.Block)
}

/** An agent's avatar (ui-agents.md "Common rules"): a circle in `secondaryContainer` with `smart_toy`. */
@Composable
internal fun AgentAvatar(size: androidx.compose.ui.unit.Dp = 40.dp) {
    androidx.compose.foundation.layout.Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.size(size).clip(androidx.compose.foundation.shape.CircleShape).background(MaterialTheme.colorScheme.secondaryContainer),
    ) {
        Icon(GroupsSymbols.SmartToy, contentDescription = null, tint = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.size(if (size >= 40.dp) 24.dp else 16.dp))
    }
}

/**
 * The May add agents switch row (ui-agents.md "Common rules"): [support] under it (the Add dialog's and link editor's
 * "Their own AI agents can be invited to pages they can edit"); for an Admin ([admin]) on, disabled and "Always, as an
 * admin". [withTile] puts the `smart_toy` tile at its start (member and group pages). Null [onToggle]: read-only.
 */
@Composable
internal fun AgentsSwitchRow(
    index: Int,
    count: Int,
    admin: Boolean,
    on: Boolean,
    onToggle: (() -> Unit)?,
    modifier: Modifier = Modifier,
    support: String = AGENTS_SUPPORT,
    withTile: Boolean = false,
) {
    val fixed = admin || onToggle == null
    io.hiki.app.sharing.ShareListRow(
        index = index,
        count = count,
        headline = "May add agents",
        supporting = AnnotatedString(if (admin) AGENTS_ALWAYS else support),
        leading = if (withTile) ({ io.hiki.app.sharing.LeadTile(GroupsSymbols.SmartToy) }) else null,
        trailing = { io.hiki.app.sharing.ShareSwitch(checked = admin || on, onCheckedChange = null, enabled = !fixed) },
        onClick = if (fixed) null else onToggle,
        role = Role.Switch,
        modifier = modifier,
    )
}

/** The small Agents tag (`smart_toy`) of people, groups and invite links who may add agents (ui-agents.md "Common rules"). */
@Composable
internal fun AgentsTag() = ShareTag("Agents", TagTone.Neutral, icon = GroupsSymbols.SmartToy)

/** The neutral `sync_lock` tag of an SSO group ("Okta"). */
@Composable
internal fun SsoTag(provider: String) = ShareTag(provider, TagTone.Neutral, icon = GroupsSymbols.SyncLock)

/** A note under a group with the `info` icon (the reference's `.gnote`). */
@Composable
internal fun InfoNote(text: String, modifier: Modifier = Modifier, icon: ImageVector = GroupsSymbols.Info) =
    ShareNote(AnnotatedString(text), icon, modifier)

/** A loading or error line on the text edge. */
@Composable
internal fun PageMessage(text: String, modifier: Modifier = Modifier, error: Boolean = false) {
    Text(
        text,
        style = IdentityText.supporting(),
        color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp),
    )
}

/** A section: 24 dp above it unless it's the first ([first]). */
@Composable
internal fun Section(first: Boolean = false, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Column(modifier.fillMaxWidth().padding(top = if (first) 0.dp else 24.dp)) { content() }
}
