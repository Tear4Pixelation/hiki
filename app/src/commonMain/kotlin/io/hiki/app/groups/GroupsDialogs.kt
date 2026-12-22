package io.hiki.app.groups

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import io.hiki.app.identity.IdentityText
import io.hiki.app.identity.SegmentedTextField
import io.hiki.app.sharing.ConfirmButton
import io.hiki.app.sharing.ConnectedList
import io.hiki.app.sharing.DialogLede
import io.hiki.app.sharing.DialogTextButton
import io.hiki.app.sharing.GroupAvatar
import io.hiki.app.sharing.GroupHead
import io.hiki.app.sharing.GroupOption
import io.hiki.app.sharing.PersonAvatar
import io.hiki.app.sharing.PersonChip
import io.hiki.app.sharing.PlaceAvatar
import io.hiki.app.sharing.ShareBanner
import io.hiki.app.sharing.ShareBannerTone
import io.hiki.app.sharing.ShareButtonGroup
import io.hiki.app.sharing.ShareListRow
import io.hiki.app.sharing.ShareSmallDialogFrame
import io.hiki.app.sharing.ShareText
import io.hiki.app.sharing.impactText
import io.hiki.app.sharing.keepsText
import io.hiki.app.sharing.levelLabel
import io.hiki.app.sharing.shareRowTone
import io.hiki.app.sharing.valueOrNull
import io.hiki.core.accounts.AccessPreviewResponse
import io.hiki.core.accounts.PersonSummary
import kotlinx.coroutines.delay

/*
 * The dialogs of Members & Groups (hiki/docs/ui-groups.md §1.4, §1.7): the share dialog's small-dialog frame (pinned
 * headline and actions, the body scrolling between them; 440 dp, What changes 560 dp), FilledTonal confirms,
 * `errorContainer` for destroying, errors inside the segment, no supporting text under fields. Content-sized: the
 * height animates (`animateContentSize`, `defaultSpatialSpec`) when a segmented choice changes the body.
 */

/** The dialog that is open over Settings, if any (drawn over the whole window). */
@Composable
internal fun GroupsDialogHost(state: MembersGroupsState) {
    val dialog = state.dialog ?: return
    // Esc closes the dialog (not Settings) while focus is inside it.
    androidx.compose.foundation.layout.Box(
        Modifier.onPreviewKeyEvent { event ->
            if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                state.dialog = null
                true
            } else {
                false
            }
        },
    ) {
        when (dialog) {
            GroupsDialog.Add -> AddDialog(state)
            is GroupsDialog.Pages -> PagesDialog(state, dialog)
            GroupsDialog.NewGroup -> NewGroupDialog(state)
            is GroupsDialog.Rename -> RenameDialog(state, dialog)
            is GroupsDialog.Delete -> DeleteGroupDialog(state, dialog)
            is GroupsDialog.AddPeople -> AddPeopleDialog(state, dialog)
            is GroupsDialog.Block -> BlockDialog(state, dialog)
            is GroupsDialog.Confirm -> ConfirmDialog(state, dialog)
        }
    }
}

@Composable
private fun dialogMotion(): Modifier = Modifier.animateContentSize(MaterialTheme.motionScheme.defaultSpatialSpec())

/** A choice card (the reference's stacked `citem` with a full-width button group): title, its support, the group. */
@Composable
private fun <Value> ChoiceCard(title: String, support: String, options: List<GroupOption<Value>>, selected: Value, onSelect: (Value) -> Unit, modifier: Modifier = Modifier) {
    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(shareRowTone())
            .padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Text(title, style = IdentityText.headline(), color = MaterialTheme.colorScheme.onSurface)
        Text(support, style = IdentityText.supporting(), color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(8.dp))
        ShareButtonGroup(options, selected, onSelect, fullWidth = true)
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Add (ui-agents.md §1, M9.3): one picker for people and groups, Role (Viewer by default), May add agents, Add.

@Composable
private fun AddDialog(state: MembersGroupsState) {
    val form = state.addForm
    val focus = remember(form) { FocusRequester() }
    LaunchedEffect(form) { runCatching { focus.requestFocus() } }
    LaunchedEffect(form, form.query) {
        if (form.query.isNotBlank()) delay(150)
        state.findPeopleToAdd(form.query)
    }
    ShareSmallDialogFrame(
        title = "Add to ${state.workspaceName}",
        onDismiss = { state.dialog = null },
        wide = true,
        modifier = dialogMotion(),
        testTag = "add-dialog",
        actions = {
            DialogTextButton("Cancel", { state.dialog = null })
            ConfirmButton("Add", state::confirmAdd, enabled = form.picks.isNotEmpty() && !state.busy, modifier = Modifier.testTag("add-confirm"))
        },
    ) {
        AddPickerField(form, focus, onSubmit = state::pickTypedToAdd)
        form.error?.let { error ->
            Text(error, style = IdentityText.supporting(), color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp).testTag("add-error"))
        }
        AddResults(state)
        Spacer(Modifier.height(16.dp))
        ConnectedList(Modifier.testTag("add-settings")) {
            StackedChoiceRow(
                0, 2, "Role", roleOrNoneDescription(form.role),
                (WorkspaceRoles + listOf<String?>(null)).map { role -> GroupOption(role, roleLabel(role), testTag = "add-role-${role ?: "none"}") },
                form.role, { form.role = it }, fullWidth = true, modifier = Modifier.testTag("add-role"),
            )
            AgentsSwitchRow(1, 2, admin = form.role == "admin", on = form.mayAddAgents, onToggle = { form.mayAddAgents = !form.mayAddAgents }, modifier = Modifier.testTag("add-agents"))
        }
        InfoNote("People and groups you pick get both at once. Nobody gets an invitation.")
    }
}

/** The Add picker's field: `person_add`, "People or groups", the picks as chips (people and groups), the input. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AddPickerField(form: AddForm, focus: FocusRequester, onSubmit: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(colors.surfaceContainerHighest)
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp)
            .testTag("add-field"),
    ) {
        Icon(GroupsSymbols.PersonAdd, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text("People or groups", style = ShareText.tag().copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Normal), color = if (focused) colors.primary else colors.onSurfaceVariant)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
                form.picks.forEach { pick ->
                    when (pick) {
                        is AddPick.Person -> PersonChip(pick.name, onRemove = { form.picks.remove(pick) })
                        is AddPick.Group -> io.hiki.app.sharing.GroupChip(pick.name, onRemove = { form.picks.remove(pick) })
                    }
                }
                BasicTextField(
                    value = form.query,
                    onValueChange = {
                        form.query = it
                        form.error = null
                    },
                    singleLine = true,
                    interactionSource = interaction,
                    textStyle = IdentityText.headline().copy(color = colors.onSurface),
                    cursorBrush = SolidColor(colors.primary),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done, autoCorrectEnabled = false),
                    keyboardActions = KeyboardActions(onDone = { onSubmit() }),
                    decorationBox = { inner ->
                        androidx.compose.foundation.layout.Box {
                            if (form.query.isEmpty() && form.picks.isEmpty()) Text("Name, username or group", style = IdentityText.headline(), color = colors.onSurfaceVariant)
                            inner()
                        }
                    },
                    modifier = Modifier.widthIn(min = 120.dp).height(32.dp).padding(top = 4.dp).focusRequester(focus).testTag("add-input"),
                )
            }
        }
    }
}

/**
 * The Add picker's results under the field (ui-agents.md §1): People (once something is typed) and Groups, each with
 * its scope; members and groups with a role here read "Here" and can't be picked. Hidden after a pick until typing.
 */
@Composable
private fun AddResults(state: MembersGroupsState) {
    val form = state.addForm
    val people = state.addPeopleCandidates()
    val groups = state.addGroupCandidates()
    val memberIds = state.members?.members.orEmpty().map { it.userId }.toSet()
    if (people.isEmpty() && groups.isEmpty()) {
        if (form.query.isNotBlank()) PageMessage("Nobody matches. Others: type their exact username.", Modifier.padding(top = 16.dp).testTag("add-no-match"))
        return
    }
    if (people.isNotEmpty()) {
        Column(Modifier.padding(top = 16.dp)) {
            GroupHead("People")
            ConnectedList(Modifier.testTag("add-people")) {
                people.forEachIndexed { index, person ->
                    val name = person.name.ifBlank { person.username }
                    val member = person.userId in memberIds
                    val guest = person.kind == io.hiki.core.accounts.PersonKinds.GUEST
                    ShareListRow(
                        index = index,
                        count = people.size,
                        headline = name,
                        tags = if (guest) ({ PersonTags(you = false, guest = true) }) else null,
                        supporting = AnnotatedString(
                            "@${person.username} · " + when {
                                member -> person.role?.let { "${roleLabel(it.lowercase())} here" } ?: "member here"
                                person.kind == io.hiki.core.accounts.PersonKinds.USER -> "not in ${state.organization?.name ?: state.serverName} yet"
                                else -> "on ${state.organization?.name ?: state.serverName}"
                            },
                        ),
                        leading = { PersonAvatar(name) },
                        trailing = if (member) ({ Text("Here", style = IdentityText.supporting(), color = MaterialTheme.colorScheme.onSurfaceVariant) }) else null,
                        onClick = if (member) null else ({ state.pickToAdd(AddPick.Person(person.userId, person.username, name, guest)) }),
                        enabled = !member,
                        modifier = Modifier.testTag("add-person-${person.username}"),
                    )
                }
            }
        }
    }
    if (groups.isNotEmpty()) {
        Column(Modifier.padding(top = 16.dp)) {
            GroupHead("Groups")
            ConnectedList(Modifier.testTag("add-groups")) {
                groups.forEachIndexed { index, candidate ->
                    val group = candidate.group
                    val taken = candidate.role != null
                    ShareListRow(
                        index = index,
                        count = groups.size,
                        headline = group.name,
                        tags = ssoProvider(group)?.let { sso -> { SsoTag(sso) } },
                        supporting = AnnotatedString(
                            listOfNotNull(
                                scopeName(group.scope),
                                memberCount(group.memberCount),
                                when {
                                    taken -> "${roleLabel(candidate.role)} here"
                                    candidate.here -> "no role yet"
                                    else -> null
                                },
                            ).joinToString(" · "),
                        ),
                        leading = { GroupAvatar() },
                        trailing = if (taken) ({ Text("Here", style = IdentityText.supporting(), color = MaterialTheme.colorScheme.onSurfaceVariant) }) else null,
                        onClick = if (taken) null else ({ state.pickToAdd(AddPick.Group(group)) }),
                        enabled = !taken,
                        modifier = Modifier.testTag("add-group-${group.id}"),
                    )
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Pages (Who has access, ui-agents.md §2)

@Composable
private fun PagesDialog(state: MembersGroupsState, dialog: GroupsDialog.Pages) {
    val agent = dialog.holder is AccessHolder.Agent
    val title = if (agent) "Where ${dialog.name} has access" else "Pages shared with ${if (dialog.holder is AccessHolder.Person) firstName(dialog.name) else dialog.name}"
    ShareSmallDialogFrame(
        title = title,
        onDismiss = { state.dialog = null },
        modifier = dialogMotion(),
        testTag = "pages-dialog",
        actions = {
            DialogTextButton("Remove from all", { state.askRemoveEverywhere(dialog.holder, dialog.name) }, Modifier.testTag("pages-remove-all"), error = true)
            Spacer(Modifier.weight(1f))
            ConfirmButton("Done", { state.dialog = null }, modifier = Modifier.testTag("pages-done"))
        },
    ) {
        val reach = dialog.reach
        when {
            reach == null && !dialog.missing -> PageMessage("Loading…", Modifier.testTag("pages-loading"))
            reach == null -> InfoNote("The list of pages isn’t available from this server yet.", Modifier.testTag("pages-missing"))
            reach.entries.isEmpty() -> PageMessage("No pages yet.", Modifier.testTag("pages-empty"))
            else -> ConnectedList(Modifier.testTag("pages-list")) {
                reach.entries.forEachIndexed { index, entry ->
                    val text = reachText(entry, state.workspaceName)
                    ShareListRow(
                        index = index,
                        count = reach.entries.size,
                        headline = if (entry.kind == "role") state.workspaceName else text.headline,
                        supporting = AnnotatedString(if (entry.kind == "role") "Whole workspace · can create top-level pages and types" else text.support),
                        leading = {
                            when (entry.kind) {
                                "role" -> PlaceAvatar(state.workspaceName)
                                "type" -> io.hiki.app.sharing.LeadTile(GroupsSymbols.Category, corner = 12.dp)
                                else -> io.hiki.app.sharing.LeadTile(GroupsSymbols.Description, corner = 12.dp)
                            }
                        },
                        trailing = { Text(if (entry.kind == "role") "Can edit" else text.level, style = ShareText.label(), color = MaterialTheme.colorScheme.onSurfaceVariant) },
                        modifier = Modifier.testTag("pages-row-$index"),
                    )
                }
            }
        }
        InfoNote(
            if (agent) "Your agent never gets more than you. Change it from each page’s Share button, or in Account → Agents."
            else "Change or take it back from each page’s Share button.",
        )
    }
}

// ---------------------------------------------------------------------------------------------------------------
// New group, Rename (§1.4)

@Composable
private fun NewGroupDialog(state: MembersGroupsState) {
    var name by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var home by remember { mutableStateOf(GroupHome.Workspace) }
    val picked = remember { mutableStateListOf<PickedPerson>() }
    val organizationName = state.organization?.name
    val canChoose = organizationName != null && state.groups?.canCreateOrgGroups == true
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    fun submit() {
        if (state.busy) return
        state.createGroup(name, if (canChoose) home else GroupHome.Workspace, picked.toList()) { error = it }
    }
    ShareSmallDialogFrame(
        title = "New group",
        onDismiss = { state.dialog = null },
        modifier = dialogMotion(),
        testTag = "new-group-dialog",
        actions = {
            DialogTextButton("Cancel", { state.dialog = null })
            ConfirmButton("Create", ::submit, modifier = Modifier.testTag("new-group-create"))
        },
    ) {
        SegmentedTextField(
            value = name,
            onValueChange = {
                name = it.take(60)
                error = null
            },
            label = "Name",
            index = 0,
            count = 1,
            placeholder = "Reviewers, Family, Board…",
            error = error,
            onSubmit = ::submit,
            fieldModifier = Modifier.focusRequester(focus),
            modifier = Modifier.testTag("new-group-name"),
        )
        if (canChoose) {
            Spacer(Modifier.height(16.dp))
            ChoiceCard(
                "Use it in",
                if (home == GroupHome.Workspace) "Only in ${state.workspaceName}" else "Every workspace of $organizationName; anyone in it can share with it",
                listOf(
                    GroupOption(GroupHome.Workspace, state.workspaceName, testTag = "new-group-home-workspace"),
                    GroupOption(GroupHome.Organization, "All of $organizationName", testTag = "new-group-home-organization"),
                ),
                home,
                { home = it },
                Modifier.testTag("new-group-home"),
            )
            InfoNote("You see “All of $organizationName” as an owner of $organizationName, or when $organizationName lets members create groups.")
        }
        Spacer(Modifier.height(16.dp))
        PeoplePicker(state, picked, label = "Add people", showMembers = false, excluded = emptySet())
        InfoNote("You manage it. Nobody gets an invitation: people get access when something is shared with the group.")
    }
}

@Composable
private fun RenameDialog(state: MembersGroupsState, dialog: GroupsDialog.Rename) {
    var name by remember(dialog.groupId) { mutableStateOf(dialog.name) }
    var error by remember { mutableStateOf<String?>(null) }
    fun submit() {
        if (state.busy) return
        state.renameGroup(dialog.groupId, name) { error = it }
    }
    ShareSmallDialogFrame(
        title = "Rename ${dialog.name}",
        onDismiss = { state.dialog = null },
        testTag = "rename-group-dialog",
        actions = {
            DialogTextButton("Cancel", { state.dialog = null })
            ConfirmButton("Rename", ::submit, modifier = Modifier.testTag("rename-group-confirm"))
        },
    ) {
        SegmentedTextField(
            value = name,
            onValueChange = {
                name = it.take(60)
                error = null
            },
            label = "Name",
            index = 0,
            count = 1,
            error = error,
            onSubmit = ::submit,
            modifier = Modifier.testTag("rename-group-name"),
        )
        InfoNote("Everyone who can share with it sees the new name at once.")
    }
}

// ---------------------------------------------------------------------------------------------------------------
// What changes (shared by Delete, Block and Confirm)

/** What changes and No change of [preview] (ui-share.md §1.6), or "Checking…" / the note that no list is available. */
@Composable
private fun PreviewSections(preview: AccessPreviewResponse?, previewMissing: Boolean) {
    when {
        preview == null && !previewMissing -> {
            Spacer(Modifier.height(16.dp))
            PageMessage("Checking what changes…", Modifier.testTag("groups-preview-loading"))
        }
        preview == null -> {
            Spacer(Modifier.height(8.dp))
            InfoNote("What changes isn’t available from this server yet.", Modifier.testTag("groups-preview-missing"))
        }
        else -> {
            val changes = buildList {
                if (preview.you.before != preview.you.after) add(preview.you)
                addAll(preview.changes)
            }
            if (changes.isNotEmpty()) {
                Column(Modifier.padding(top = 16.dp)) {
                    GroupHead("What changes")
                    ConnectedList(Modifier.testTag("groups-preview-changes")) {
                        changes.forEachIndexed { index, row ->
                            ShareListRow(
                                index = index,
                                count = changes.size,
                                headline = if (row.you) "You" else row.name,
                                supporting = AnnotatedString(impactText(row)),
                                leading = { PersonAvatar(row.name) },
                            )
                        }
                    }
                }
            }
            if (preview.unchanged.isNotEmpty()) {
                Column(Modifier.padding(top = 16.dp)) {
                    GroupHead("No change")
                    ConnectedList(Modifier.testTag("groups-preview-unchanged")) {
                        preview.unchanged.forEachIndexed { index, row ->
                            ShareListRow(
                                index = index,
                                count = preview.unchanged.size,
                                headline = row.name,
                                supporting = AnnotatedString(keepsText(row.level, row.why, row.source) { null }),
                                leading = { PersonAvatar(row.name) },
                            )
                        }
                    }
                }
            }
            InfoNote("Counts only pages you can see")
        }
    }
}

@Composable
private fun DeleteGroupDialog(state: MembersGroupsState, dialog: GroupsDialog.Delete) {
    val name = dialog.group.name
    val pages = dialog.pageCount
    ShareSmallDialogFrame(
        title = "Delete $name?",
        onDismiss = { state.dialog = null },
        wide = true,
        modifier = dialogMotion(),
        testTag = "delete-group-dialog",
        actions = {
            DialogTextButton("Cancel", { state.dialog = null })
            ConfirmButton("Delete", state::deleteGroup, destructive = true, modifier = Modifier.testTag("delete-group-confirm"))
        },
    ) {
        DialogLede(
            "Everything shared with **$name** goes away" + (if (pages > 0) ": ${pageCount(pages)} in ${state.workspaceName}." else ".") +
                " People keep what they have in other ways. This can’t be undone.",
        )
        PreviewSections(dialog.preview, dialog.previewMissing)
    }
}

@Composable
private fun ConfirmDialog(state: MembersGroupsState, dialog: GroupsDialog.Confirm) {
    ShareSmallDialogFrame(
        title = dialog.title,
        onDismiss = { state.dialog = null },
        wide = dialog.previews,
        modifier = dialogMotion(),
        testTag = "groups-confirm-dialog",
        actions = {
            DialogTextButton("Cancel", { state.dialog = null })
            ConfirmButton(dialog.confirmLabel, state::confirm, destructive = dialog.destructive, modifier = Modifier.testTag("groups-confirm"))
        },
    ) {
        DialogLede(dialog.lede)
        if (dialog.previews) PreviewSections(dialog.preview, dialog.previewMissing)
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Block (§1.7)

@Composable
private fun BlockDialog(state: MembersGroupsState, dialog: GroupsDialog.Block) {
    val first = firstName(dialog.name)
    val organizationName = state.organization?.name
    val organizationScope = dialog.scope == BlockScope.Organization
    val where = if (organizationScope) "all of $organizationName" else state.workspaceName
    LaunchedEffect(dialog.userId) { if (dialog.userId !in state.memberDetails) state.loadMember(dialog.userId) }
    ShareSmallDialogFrame(
        title = "Block $first from ${if (organizationScope) "all of $organizationName" else state.workspaceName}?",
        onDismiss = { state.dialog = null },
        wide = true,
        modifier = dialogMotion(),
        testTag = "block-dialog",
        actions = {
            DialogTextButton("Cancel", { state.dialog = null })
            ConfirmButton("Block", state::block, destructive = true, modifier = Modifier.testTag("block-confirm"))
        },
    ) {
        DialogLede("$first loses all access to **$where** at once, even through groups, their role, links and pages shared with them. Unblock any time to give it back.")
        if (dialog.organizationBlockable && organizationName != null) {
            Spacer(Modifier.height(16.dp))
            ChoiceCard(
                "Block from",
                if (organizationScope) "Every workspace and group of $organizationName" else "This workspace only",
                listOf(
                    GroupOption(BlockScope.Workspace, state.workspaceName, testTag = "block-scope-workspace"),
                    GroupOption(BlockScope.Organization, "All of $organizationName", testTag = "block-scope-organization"),
                ),
                dialog.scope,
                state::setBlockScope,
                Modifier.testTag("block-scope"),
            )
        }
        BlockWhatChanges(state, dialog)
        val groups = state.memberDetails[dialog.userId]?.groups.orEmpty()
        if (groups.isNotEmpty()) {
            Column(Modifier.padding(top = 16.dp)) {
                GroupHead("Kept, but ignored")
                ConnectedList(Modifier.testTag("block-kept")) {
                    groups.forEachIndexed { index, row ->
                        val organizationGroup = row.group.scope.kind != "workspace"
                        ShareListRow(
                            index = index,
                            count = groups.size,
                            headline = row.group.name,
                            supporting = AnnotatedString(
                                "Stays a member · ignored in $where" + if (organizationGroup && !organizationScope) ", still works in other workspaces" else "",
                            ),
                            leading = { GroupAvatar() },
                        )
                    }
                }
            }
        }
        ShareBanner(
            "$first can’t rejoin through invite links or Browse while blocked. They aren’t told why: they get the same “not found” as anyone without access.",
            GroupsSymbols.Warning,
            ShareBannerTone.Warning,
            modifier = Modifier.padding(top = 16.dp).testTag("block-warning"),
        )
        Spacer(Modifier.height(16.dp))
        SegmentedTextField(
            value = dialog.note,
            onValueChange = state::setBlockNote,
            label = "Note for admins (optional)",
            index = 0,
            count = 1,
            modifier = Modifier.testTag("block-note"),
        )
        InfoNote("Shown to admins in the Blocked list, never to $first. Counts only pages you can see.")
    }
}

/** What changes of a block: the place ("Ontic Labs · Viewer via Engineering → blocked · 214 pages"), then pages that change. */
@Composable
private fun BlockWhatChanges(state: MembersGroupsState, dialog: GroupsDialog.Block) {
    val preview = dialog.preview
    if (preview == null) {
        PreviewSections(null, dialog.previewMissing)
        return
    }
    val target = preview.changes.firstOrNull { it.subject.id == dialog.userId } ?: preview.changes.firstOrNull()
    val member = state.member(dialog.userId)
    val organizationScope = dialog.scope == BlockScope.Organization
    val place = if (organizationScope) state.organization?.name ?: state.workspaceName else state.workspaceName
    val before = member?.let { if (isGroupOnly(it)) viaGroupsText(it) else roleLabel(it.role) } ?: target?.before?.let(::levelLabel) ?: "Access"
    val pages = target?.let { it.pagesLost + it.pagesChanged } ?: 0
    Column(Modifier.padding(top = 16.dp)) {
        GroupHead("What changes")
        ConnectedList(Modifier.testTag("block-changes")) {
            ShareListRow(
                index = 0,
                count = 1,
                headline = place,
                supporting = AnnotatedString("$before → blocked" + if (pages > 0) " · ${pageCount(pages)}" else ""),
                leading = { PlaceAvatar(place, organization = organizationScope) },
            )
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Add people to a group, Add a manager (§1.4)

@Composable
private fun AddPeopleDialog(state: MembersGroupsState, dialog: GroupsDialog.AddPeople) {
    val picked = remember(dialog) { mutableStateListOf<PickedPerson>() }
    val detail = state.groupDetails[dialog.groupId]
    val excluded = if (dialog.managers) detail?.managers?.map { it.userId }?.toSet().orEmpty() else detail?.members?.map { it.userId }?.toSet().orEmpty()
    ShareSmallDialogFrame(
        title = if (dialog.managers) "Add a manager to ${dialog.groupName}" else "Add people to ${dialog.groupName}",
        onDismiss = { state.dialog = null },
        modifier = dialogMotion(),
        testTag = "group-add-people-dialog",
        actions = {
            DialogTextButton("Cancel", { state.dialog = null })
            ConfirmButton("Add", { state.addToGroup(dialog.groupId, dialog.groupName, picked.toList(), dialog.managers) }, modifier = Modifier.testTag("group-add-people-confirm"))
        },
    ) {
        PeoplePicker(state, picked, label = "Name or username", showMembers = true, excluded = excluded)
        InfoNote(
            if (dialog.managers) "Managers add and remove members. They needn’t be in the group."
            else "Others: type their exact username. Someone outside ${state.organization?.name ?: state.workspaceName} becomes a guest.",
        )
    }
}

/**
 * The people picker of Add people and New group (§1.4): a segmented field with the picked people as chips; below it
 * ([showMembers]) "Members of <workspace>" as check rows, filtered by what's typed; an exact username from the
 * server's people search joins the list. [excluded]: people already in.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PeoplePicker(state: MembersGroupsState, picked: MutableList<PickedPerson>, label: String, showMembers: Boolean, excluded: Set<String>) {
    var query by remember { mutableStateOf("") }
    var found by remember { mutableStateOf<List<PersonSummary>>(emptyList()) }
    LaunchedEffect(query) {
        if (query.isBlank()) {
            found = emptyList()
            return@LaunchedEffect
        }
        delay(150)
        found = state.backend.people(query).valueOrNull()?.people.orEmpty()
    }
    val members = state.members?.members.orEmpty()
        .filter { it.userId !in excluded }
        .map { PickedPerson(it.userId, it.username, displayName(it)) }
    val text = query.trim().removePrefix("@").lowercase()
    val matches = (members + found.filter { person -> members.none { it.userId == person.userId } && person.userId !in excluded }.map { PickedPerson(it.userId, it.username, it.name.ifBlank { it.username }) })
        .filter { text.isEmpty() || it.name.lowercase().split(' ').any { word -> word.startsWith(text) } || it.username.lowercase().startsWith(text) }
    val supportOf: (PickedPerson) -> String = { person ->
        val inWorkspace = members.any { it.userId == person.userId }
        "@${person.username}" + if (inWorkspace) " · member of ${state.workspaceName}" else ""
    }
    fun toggle(person: PickedPerson) {
        val existing = picked.indexOfFirst { it.userId == person.userId && it.username == person.username }
        if (existing >= 0) picked.removeAt(existing) else picked.add(person)
    }
    PickerField(label, query, { query = it }, picked, onRemove = { person -> picked.remove(person) }, onSubmit = {
        val first = matches.firstOrNull()
        when {
            first != null -> toggle(first)
            text.isNotEmpty() -> picked.add(PickedPerson(null, text, "@$text"))
        }
        query = ""
    })
    val rows = if (showMembers) matches else matches.takeIf { text.isNotEmpty() }.orEmpty().take(5)
    if (rows.isNotEmpty()) {
        Column(Modifier.padding(top = 16.dp)) {
            if (showMembers) GroupHead("Members of ${state.workspaceName}")
            ConnectedList(Modifier.testTag("people-picker-rows")) {
                rows.forEachIndexed { index, person ->
                    val checked = picked.any { it.userId == person.userId && it.username == person.username }
                    ShareListRow(
                        index = index,
                        count = rows.size,
                        headline = person.name,
                        supporting = AnnotatedString(supportOf(person)),
                        leading = { PersonAvatar(person.name) },
                        trailing = { Checkbox(checked = checked, onCheckedChange = null) },
                        onClick = { toggle(person) },
                        role = Role.Checkbox,
                        modifier = Modifier.testTag("people-picker-${person.username}"),
                    )
                }
            }
        }
    }
}

/** The segmented picker field: `person_add`, the label, the chips and the input (14 dp under the label). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PickerField(label: String, query: String, onQuery: (String) -> Unit, picked: List<PickedPerson>, onRemove: (PickedPerson) -> Unit, onSubmit: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val focused by interaction.collectIsFocusedAsState()
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(colors.surfaceContainerHighest)
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp)
            .testTag("people-picker-field"),
    ) {
        Icon(GroupsSymbols.PersonAdd, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(label, style = ShareText.tag().copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Normal), color = if (focused) colors.primary else colors.onSurfaceVariant)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
                picked.forEach { person -> PersonChip(person.name, onRemove = { onRemove(person) }) }
                BasicTextField(
                    value = query,
                    onValueChange = onQuery,
                    singleLine = true,
                    interactionSource = interaction,
                    textStyle = IdentityText.headline().copy(color = colors.onSurface),
                    cursorBrush = SolidColor(colors.primary),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done, autoCorrectEnabled = false),
                    keyboardActions = KeyboardActions(onDone = { onSubmit() }),
                    modifier = Modifier.widthIn(min = 120.dp).height(32.dp).padding(top = 4.dp).testTag("people-picker-input"),
                )
            }
        }
    }
}
