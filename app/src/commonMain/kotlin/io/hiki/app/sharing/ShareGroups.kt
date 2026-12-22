package io.hiki.app.sharing

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.PropertySymbols
import io.hiki.app.icons.ShareSymbols
import io.hiki.app.identity.IdentityText
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.app.ui.menu.HikiMenuColors
import io.hiki.core.access.AccessLevel
import io.hiki.core.accounts.GroupScopeRef
import io.hiki.core.accounts.ShareDialogResponse
import io.hiki.core.accounts.ShareSubjectRow
import io.hiki.core.accounts.SubjectKinds

/*
 * Groups in the Share dialog (ui-groups.md §2, approved; accounts.md §7a GR4): the group avatar, the picker's kind
 * filter, a group's row with its expandable members, and a group's level menu. Everything else is the approved
 * share dialog's (ui-share.md).
 */

/** The picker's kind filter (ui-groups.md §2.1, alternative A): kept while the dialog is open. */
enum class PickerKind(val label: String) { All("All"), People("People"), Groups("Groups") }

/** [PickedSubject.kind] of a picked group. */
internal const val PICKED_GROUP_KIND: String = "group"

/**
 * A group's avatar (ui-groups.md "Common rules", alternative A): a circle with the `group` glyph in
 * `secondaryContainer`: a group is people, and people are circles; the glyph tells it apart from initials.
 */
@Composable
internal fun GroupAvatar(modifier: Modifier = Modifier, size: Dp = 40.dp) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier.size(size).clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer),
    ) {
        Icon(ShareSymbols.Group, contentDescription = null, tint = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.size(if (size >= 40.dp) 24.dp else 16.dp))
    }
}

/**
 * "Ontic", "This workspace" (the scope label, first in the supporting line: alternative A). In a [personal] workspace
 * its own groups are the owner's: "Your group" (ui-agents.md §3 personal page).
 */
internal fun scopeLabel(scope: GroupScopeRef?, personal: Boolean = false): String? = when (scope?.kind) {
    null -> null
    "workspace" -> if (personal) "Your group" else "This workspace"
    else -> scope.name
}

/** "Engineering · Ontic", "Reviewers · this workspace", "Family · Your group" (menus carry the scope in the label itself). */
internal fun groupMenuLabel(name: String, scope: GroupScopeRef?, personal: Boolean = false): String = when (scope?.kind) {
    null -> name
    "workspace" -> if (personal) "$name · Your group" else "$name · this workspace"
    else -> "$name · ${scope.name}"
}

/** A group row's support: "Ontic · 12 members · via Projects" / "This workspace · 3 members" / "Your group · 4 members". */
internal fun groupSupport(row: ShareSubjectRow, titleOf: (String) -> String?, personal: Boolean = false): String {
    // ui-share.md §1.10: a group without a workspace role is limited by property access ([PROPERTY_PANEL_FOR_GROUPS]).
    val restriction = if (row.hasPropertyPanel) propertyRestrictionText(levelOfWire(row.level), row.shownPropertyAccess) else null
    return listOfNotNull(scopeLabel(row.groupScope, personal), memberCountText(row.memberCount ?: 0), restriction, sourcePhrase(row.source, row.changedHere, titleOf)).joinToString(" · ")
}

/**
 * The kind filter chips at the top of the picker's dropdown (M3 filter chips, 32 dp, the selected one with a check, in
 * the menu's tones).
 */
@Composable
internal fun PickerKindChips(state: ShareDialogState, colors: HikiMenuColors) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp).testTag("share-picker-kinds"),
    ) {
        PickerKind.entries.forEach { kind ->
            val selected = state.picker.kind == kind
            FilterChip(
                selected = selected,
                onClick = { state.picker.kind = kind },
                label = { Text(kind.label, style = ShareText.label()) },
                leadingIcon = if (selected) ({ Icon(PropertySymbols.Check, contentDescription = null, modifier = Modifier.size(18.dp)) }) else null,
                colors = FilterChipDefaults.filterChipColors(
                    containerColor = colors.groupContainer,
                    labelColor = colors.itemText,
                    selectedContainerColor = colors.selectedContainer,
                    selectedLabelColor = colors.selectedContent,
                    selectedLeadingIconColor = colors.selectedContent,
                ),
                modifier = Modifier.height(32.dp).testTag("share-picker-kind-${kind.name.lowercase()}"),
            )
        }
    }
}

/** A picked group's chip: the group's 24 dp avatar, its name, the remove button. */
@Composable
internal fun GroupChip(name: String, onRemove: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = modifier
            .height(32.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .padding(horizontal = 4.dp)
            .testTag("share-picker-chip-group"),
    ) {
        GroupAvatar(size = 24.dp)
        Text(name, style = ShareText.label(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.size(24.dp).clip(CircleShape).clickable(role = Role.Button, onClickLabel = "Remove $name", onClick = onRemove),
        ) {
            Icon(ShareSymbols.Close, contentDescription = "Remove $name", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
        }
    }
}

/**
 * The rows a group contributes to Who has access (ui-groups.md §2.2): the group row (avatar, name, "Ontic · 12 members ·
 * via Projects", a 40 dp expand button when its members are known and the dialog isn't read-only, the level button),
 * then, expanded, one 48 dp row per member with the 24 dp avatar on the group's headline edge (72 dp in) and "@user"
 * trailing in 12 sp. Members are never shown to callers who may not see them ([ShareSubjectRow.groupMembers] null, GR7).
 */
internal fun MutableList<@Composable (Int, Int) -> Unit>.addGroupRows(state: ShareDialogState, response: ShareDialogResponse, row: ShareSubjectRow) {
    val readOnly = !response.canShare
    val groupId = row.subject.id ?: return
    val members = row.groupMembers
    val expanded = groupId in state.expandedGroups && members != null && !readOnly
    add { index, count ->
        ShareListRow(
            index = index,
            count = count,
            headline = row.name,
            supporting = AnnotatedString(groupSupport(row, state.titleOf, state.personal)),
            leading = { GroupAvatar() },
            trailing = {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(start = 4.dp)) {
                    if (members != null && !readOnly) {
                        val rotation by animateFloatAsState(if (expanded) 180f else 0f, MaterialTheme.motionScheme.fastSpatialSpec())
                        ShareIconButton(
                            PropertySymbols.ExpandMore,
                            contentDescription = if (expanded) "Hide members" else "Show members",
                            onClick = { state.toggleGroup(groupId) },
                            modifier = Modifier.rotate(rotation).testTag("share-group-expand-$groupId"),
                        )
                    }
                    Box(Modifier.overhangEnd(4.dp)) {
                        LevelButton(
                            levelLabel(row.level),
                            onClick = if (readOnly || row.editable != null) null else ({ state.openMenu = OpenMenu.Person(row.subject) }),
                            testTag = "share-level-$groupId",
                        )
                        if (!readOnly) GroupLevelMenu(state, row)
                    }
                }
            },
            onClick = { state.openWhy(row.subject, whyTitle(row.name, row.level), GROUP_WHY_NOTE) },
            modifier = Modifier.testTag("share-row-group-$groupId"),
        )
    }
    if (!expanded) return
    members.orEmpty().forEach { person ->
        add { index, count ->
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .clip(rowShape(index, count))
                    .background(shareRowTone())
                    .clickable { state.openWhy(io.hiki.core.accounts.SubjectRef(SubjectKinds.USER, person.userId), whyTitle(person.name, row.level), GROUP_MEMBER_WHY_NOTE) }
                    .padding(start = 72.dp, end = 16.dp)
                    .testTag("share-group-member-${person.username}"),
            ) {
                PersonAvatar(person.name, size = 24.dp)
                Spacer(Modifier.width(12.dp))
                Text(person.name, style = ShareText.label(), color = MaterialTheme.colorScheme.onSurface, maxLines = 1, modifier = Modifier.weight(1f))
                if (person.kind == io.hiki.core.accounts.PersonKinds.GUEST) {
                    ShareTag("Guest", TagTone.Tertiary)
                    Spacer(Modifier.width(8.dp))
                }
                Text("@${person.username}", style = IdentityText.note(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
        }
    }
}

/** ui-groups.md §2.4's note under a group's Why. */
internal const val GROUP_WHY_NOTE: String = "Each member gets the highest level of all their routes: their own shares, their groups and their role."

private const val GROUP_MEMBER_WHY_NOTE: String = "The highest level wins, and a block beats them all."

/**
 * A group's level menu (ui-groups.md §2.3): the label ("Shared on Projects", "Changed here · …", or "Reviewers · this
 * workspace"), the levels, then **No access** ("Restricts Engineering here and in subpages", inherited rows) or
 * **Remove** ("Its members keep what they have in other ways", own rows). Lowering, No access and Remove preview
 * (What changes) because a group is many people ([ShareDialogState.setPersonLevel]).
 */
@Composable
private fun GroupLevelMenu(state: ShareDialogState, row: ShareSubjectRow) {
    val expanded = state.openMenu == OpenMenu.Person(row.subject)
    val level = levelOfWire(row.level)
    val inherited = row.source.inherited && !row.changedHere
    // ui-share.md §1.10: without a workspace role, the Properties panel beside the levels ([PROPERTY_PANEL_FOR_GROUPS]).
    val outside = row.hasPropertyPanel
    val inheritedAccess = io.hiki.core.access.PropertyAccess.ofWire(row.inheritedPropertyAccess)
    val inheritedSummary = if (outside && inheritedAccess != null && inheritedAccess != row.shownPropertyAccess) {
        accessSummary(levelOfWire(row.inheritedLevel), inheritedAccess)
    } else {
        levelLabel(row.inheritedLevel)
    }
    val label = when {
        row.changedHere -> "Changed here · $inheritedSummary ${viaPhrase(row.inheritedSource, state.titleOf)}"
        inherited -> "Shared on ${row.source.pageId?.let(state.titleOf) ?: "a parent page"}"
        else -> groupMenuLabel(row.name, row.groupScope, state.personal)
    }
    val levels: io.hiki.app.ui.menu.HikiMenuScope.() -> Unit = {
        group(label = label) {
            listOf(AccessLevel.Full, AccessLevel.Edit, AccessLevel.Comment, AccessLevel.View).forEach { option ->
                item(
                    text = levelLabel(option),
                    supportingText = levelDescription(option),
                    selected = option == level,
                    onClick = {
                        when {
                            option != level -> state.setPersonLevel(row, option, keepMenuOpen = outside)
                            !outside -> state.openMenu = null
                        }
                    },
                    modifier = Modifier.testTag("share-menu-${option.wire()}"),
                )
            }
        }
        group {
            if (row.changedHere) {
                item(text = "Restore $inheritedSummary ${viaPhrase(row.inheritedSource, state.titleOf)}", onClick = { state.restore(row) })
            }
            if (inherited) {
                item(
                    text = "No access",
                    supportingText = "Restricts ${row.name} here and in subpages",
                    danger = true,
                    onClick = { state.setPersonLevel(row, AccessLevel.None) },
                    modifier = Modifier.testTag("share-menu-none"),
                )
            } else if (!row.changedHere) {
                item(
                    text = "Remove",
                    supportingText = "Its members keep what they have in other ways",
                    danger = true,
                    onClick = { state.setPersonLevel(row, null) },
                    modifier = Modifier.testTag("share-menu-remove"),
                )
            }
            val openGroup = state.onOpenGroup
            if (openGroup != null) {
                item(
                    text = "Open ${row.name}",
                    supportingText = "Members, managers, where it has access",
                    onClick = {
                        state.openMenu = null
                        row.subject.id?.let(openGroup)
                    },
                    modifier = Modifier.testTag("share-menu-open-group"),
                )
            }
        }
    }
    if (outside) {
        io.hiki.app.ui.menu.HikiPanelMenu(
            expanded = expanded,
            onDismissRequest = { state.openMenu = null },
            main = levels,
            side = propertiesPanel(level, row.shownPropertyAccess) { access -> state.setPersonPropertyAccess(row, access) },
        )
    } else {
        HikiMenu(expanded = expanded, onDismissRequest = { state.openMenu = null }, content = levels)
    }
}
