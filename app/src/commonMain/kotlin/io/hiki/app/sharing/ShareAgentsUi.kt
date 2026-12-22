package io.hiki.app.sharing

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hiki.app.agents.KeySecret
import io.hiki.app.agents.mcpConfigSnippet
import io.hiki.app.groups.AgentAvatar
import io.hiki.app.icons.DatabaseSymbols
import io.hiki.app.icons.FontSymbols
import io.hiki.app.icons.ShareSymbols
import io.hiki.app.identity.IdentityText
import io.hiki.app.identity.SegmentedTextField
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.app.ui.menu.HikiMenuPlacement
import io.hiki.core.access.AccessLevel

/*
 * The agents parts of the share dialog (hiki/docs/ui-agents.md §3; reference Protiki/agents/agents.html screens 3 and
 * 4, variant A "Agent button segmented to the field"): the Agent button joined to the people field and its menu, the
 * agent chip, New agent in the People zone (name, then the key once with the MCP config snippet and the level), the
 * agent rows and the Agents row of Who has access with their menus, and the agents' why dialog.
 */

/** The `smart_toy` glyph of agents. */
internal val AgentGlyph get() = FontSymbols.SmartToy

// ---------------------------------------------------------------------------------------------------------------
// Add agent (§3)

/**
 * **Agent** (`smart_toy`), joined to the people field: the field's 56 dp, 2 dp gap, its tone; [top] and [bottom] are
 * the outer corners of its end (the field's segment). Disabled, it says why as a tooltip. Opens your agents' menu.
 */
@Composable
internal fun AgentButton(state: ShareDialogState, top: Dp, bottom: Dp, modifier: Modifier = Modifier, iconOnly: Boolean = false) {
    val agents = state.agents
    val reason = agents.blockedReason()
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(topStart = ShareMetrics.RowInnerCorner, bottomStart = ShareMetrics.RowInnerCorner, topEnd = top, bottomEnd = bottom)
    val content: @Composable () -> Unit = {
        val interaction = remember { MutableInteractionSource() }
        val hovered by interaction.collectIsHoveredAsState()
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = if (iconOnly) Arrangement.Center else Arrangement.spacedBy(8.dp),
            modifier = modifier
                .heightIn(min = 56.dp)
                .clip(shape)
                .background(colors.surfaceContainerHighest)
                .then(
                    if (reason == null) {
                        Modifier.hoverable(interaction)
                            .background(colors.onSurfaceVariant.copy(alpha = if (hovered) 0.08f else 0f))
                            .clickable(interaction, indication = null, role = Role.DropdownList, onClick = agents::openPickerMenu)
                    } else {
                        Modifier.semantics { disabled() }
                    },
                )
                .semantics { contentDescription = "Add agent" }
                .then(if (iconOnly) Modifier.width(56.dp) else Modifier.padding(start = 16.dp, end = 20.dp))
                .testTag("share-agent-button"),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.alpha(if (reason == null) 1f else 0.38f)) {
                Icon(AgentGlyph, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(if (iconOnly) 24.dp else 20.dp))
                if (!iconOnly) Text("Agent", style = ShareText.label(), color = colors.onSurfaceVariant, maxLines = 1)
            }
        }
    }
    Box {
        // guest-accounts.md §13: on a phone Agent is a 56 dp icon button, its name in the tooltip.
        val tooltip = reason ?: "Add agent".takeIf { iconOnly }
        if (tooltip != null) ShareTooltip(tooltip) { content() } else content()
        AgentPickerMenuView(state)
    }
}

/**
 * **Invite a guest** (guest-accounts.md §13 entry A, the user's "the invite link should be a plus", 2026-12-01): a 56 dp
 * `add` icon button joined after Agent (or after the field), its tone and height; [top] and [bottom] are its end corners.
 * Its name, or why it is disabled, is the tooltip. Opens the invite view with an empty username.
 */
@Composable
internal fun InviteJoinedButton(state: ShareDialogState, top: Dp, bottom: Dp, modifier: Modifier = Modifier) {
    val reason = state.inviteDisabledReason
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(topStart = ShareMetrics.RowInnerCorner, bottomStart = ShareMetrics.RowInnerCorner, topEnd = top, bottomEnd = bottom)
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    ShareTooltip(reason ?: "Invite a guest") {
        Box(
            contentAlignment = Alignment.Center,
            modifier = modifier
                .width(56.dp)
                .heightIn(min = 56.dp)
                .clip(shape)
                .background(colors.surfaceContainerHighest)
                .then(
                    if (reason == null) {
                        Modifier.hoverable(interaction)
                            .background(colors.onSurfaceVariant.copy(alpha = if (hovered) 0.08f else 0f))
                            .clickable(interaction, indication = null, role = Role.Button) { state.openGuestInvite() }
                    } else {
                        Modifier.semantics { disabled() }
                    },
                )
                .semantics { contentDescription = if (reason == null) "Invite a guest" else "Invite a guest: $reason" }
                .testTag("share-invite-button"),
        ) {
            Icon(ShareSymbols.Add, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(24.dp).alpha(if (reason == null) 1f else 0.38f))
        }
    }
}

/** Add agent's menu (§3): "Your agents" (those here disabled with **Here**), then **New agent…**. */
@Composable
private fun AgentPickerMenuView(state: ShareDialogState) {
    val agents = state.agents
    val page = agents.page ?: return
    HikiMenu(
        expanded = state.openMenu == AgentPickerMenu,
        onDismissRequest = { state.openMenu = null },
        placement = HikiMenuPlacement.BelowEndWithGap,
        leadingSlotWidth = 24.dp,
    ) {
        if (page.mine.isNotEmpty()) {
            group(label = "Your agents") {
                page.mine.forEach { agent ->
                    val here = agents.isHere(agent)
                    item(
                        text = agent.name,
                        supportingText = myAgentSupport(agent, state.nowMillis()),
                        leadingIcon = { AgentAvatar(size = 24.dp) },
                        trailingText = if (here) "Here" else null,
                        enabled = !here,
                        onClick = { agents.pick(agent) },
                        modifier = Modifier.testTag("share-agent-pick-${agent.agentId}"),
                    )
                }
            }
        }
        group {
            item(
                text = "New agent…",
                supportingText = "Name it, then connect it with a key",
                leadingIcon = { Icon(ShareSymbols.Add, contentDescription = null, modifier = Modifier.size(20.dp)) },
                onClick = agents::openNewAgent,
                modifier = Modifier.testTag("share-agent-new"),
            )
        }
    }
}

/** "2 keys · last used 2 hours ago", "1 key · not used yet"; null when the keys aren't known. */
internal fun myAgentSupport(agent: MyAgent, now: Long = kotlin.time.Clock.System.now().toEpochMilliseconds()): String? {
    val keys = agent.keyCount ?: return null
    return "${keysText(keys)} · ${agent.lastUsedAt?.let { "last used ${agoText(it, now)}" } ?: "not used yet"}"
}

/** "1 key", "2 keys". */
internal fun keysText(count: Int): String = if (count == 1) "1 key" else "$count keys"

/** A picked agent's chip: the agent avatar, its name, the remove ×. */
@Composable
internal fun AgentChip(name: String, onRemove: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = modifier
            .height(32.dp)
            .clip(RoundedCornerShape(8.dp))
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(8.dp))
            .padding(horizontal = 4.dp)
            .testTag("share-picker-chip-agent"),
    ) {
        AgentAvatar(size = 24.dp)
        Text(name, style = ShareText.label(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.size(24.dp).clip(CircleShape).clickable(role = Role.Button, onClickLabel = "Remove $name", onClick = onRemove),
        ) {
            Icon(ShareSymbols.Close, contentDescription = "Remove $name", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
        }
    }
}

/** The picker's info line for picked agents: "Claude can then read Budget and its subpages through MCP, never more than you." */
internal fun pickedAgentsInfo(state: ShareDialogState): String? {
    val names = state.picker.picked.filter { it.isAgent }.map { it.name }
    if (names.isEmpty()) return null
    val verb = if (minOf(state.picker.level, AccessLevel.Edit) == AccessLevel.Edit) "edit" else "read"
    return "${joinNames(names)} can then $verb ${state.page.title} and its subpages through MCP, never more than you."
}

// ---------------------------------------------------------------------------------------------------------------
// New agent (§3), inside the People zone as the link editor is inside the Links zone

/** New agent's pinned header: the back arrow and "New agent". */
@Composable
internal fun NewAgentHeader(state: ShareDialogState, modifier: Modifier = Modifier) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = modifier.fillMaxWidth().heightIn(min = 40.dp).testTag("share-new-agent-header")) {
        ShareIconButton(ShareSymbols.ArrowBack, "Back to who has access", state.agents::closeNewAgent, modifier = Modifier.padding(start = 8.dp).testTag("share-new-agent-back"))
        Text("New agent", style = ShareText.zoneTitle(), color = MaterialTheme.colorScheme.onSurface, maxLines = 1, modifier = Modifier.weight(1f).padding(start = 4.dp, end = 16.dp))
    }
}

/** New agent's content: the name (with the note), or the created state (the key once, the snippet, the level). */
@Composable
internal fun NewAgentContent(state: ShareDialogState, editor: NewAgentEditor) {
    val created = editor.created
    Column(Modifier.fillMaxWidth().testTag("share-new-agent")) {
        if (created == null) {
            val focus = remember(editor) { FocusRequester() }
            LaunchedEffect(editor) { runCatching { focus.requestFocus() } }
            SegmentedTextField(
                value = editor.name,
                onValueChange = {
                    editor.name = it.take(60)
                    editor.error = null
                },
                label = "Name",
                index = 0,
                count = 1,
                placeholder = "Claude, Sorting bot…",
                error = editor.error,
                onSubmit = state.agents::createNewAgent,
                fieldModifier = Modifier.focusRequester(focus).testTag("share-new-agent-name-input"),
                modifier = Modifier.testTag("share-new-agent-name"),
            )
            ShareNote(
                AnnotatedString("Your agent acts for you through MCP. It reaches only pages you share with it, never more than you can, and never shares or deletes forever."),
                AgentGlyph,
            )
        } else {
            KeyOnce(created.firstKey, onCopyKey = state.agents::copyKey, onCopyConfig = state.agents::copyConfig)
            EditorSection("${created.agent.name} gets", first = false) {
                LevelChoiceCard(
                    title = "Access to ${state.page.title}",
                    support = if (editor.level == WireLevels.EDIT) "Edit ${state.page.title} and its subpages, but not share" else "Read ${state.page.title} and its subpages",
                    selected = editor.level,
                    onSelect = state.agents::chooseNewAgentLevel,
                )
                ShareNote(AnnotatedString("Agents can never have full access."), ShareSymbols.Info)
            }
        }
    }
}

/** New agent's pinned actions: Cancel / Create agent, then Not now / Share. */
@Composable
internal fun NewAgentActions(state: ShareDialogState, editor: NewAgentEditor, modifier: Modifier = Modifier) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically, modifier = modifier.fillMaxWidth().testTag("share-new-agent-actions")) {
        if (editor.created == null) {
            TextButton(onClick = state.agents::closeNewAgent, contentPadding = PaddingValues(horizontal = 12.dp)) { Text("Cancel", style = ShareText.label()) }
            FilledTonalButton(onClick = state.agents::createNewAgent, enabled = !editor.busy, modifier = Modifier.testTag("share-new-agent-create")) { Text("Create agent", style = ShareText.label()) }
        } else {
            TextButton(onClick = state.agents::notNow, contentPadding = PaddingValues(horizontal = 12.dp), modifier = Modifier.testTag("share-new-agent-not-now")) { Text("Not now", style = ShareText.label()) }
            FilledTonalButton(onClick = state.agents::shareNewAgent, modifier = Modifier.testTag("share-new-agent-share")) { Text("Share", style = ShareText.label()) }
        }
    }
}

/**
 * The key, once (§3, §4; the reference's `keyOnceHtml`): **Key** with the secret (monospace) and Copy, the warning
 * "Shown once. Store it now; you can create another key later.", then **MCP config** with Copy, the snippet and the
 * hint. Used by New agent here and by New agent and New key in Account → Agents.
 */
@Composable
internal fun KeyOnce(key: KeySecret, onCopyKey: () -> Unit, onCopyConfig: () -> Unit, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().testTag("key-once")) {
        GroupHead("Key")
        CopySegment(key.secret, onCopyKey, testTag = "key-once-secret")
        ShareBanner(
            "Shown once. Store it now; you can create another key later.",
            ShareSymbols.Warning,
            ShareBannerTone.Warning,
            modifier = Modifier.padding(top = 8.dp).testTag("key-once-warning"),
        )
        Spacer(Modifier.height(24.dp))
        GroupHead("MCP config") {
            TextButton(
                onClick = onCopyConfig,
                contentPadding = PaddingValues(start = 8.dp, end = 12.dp),
                modifier = Modifier.offset(x = 12.dp).height(32.dp).testTag("key-once-copy-config"),
            ) {
                Icon(ShareSymbols.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Copy", style = ShareText.label())
            }
        }
        Box(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                .padding(16.dp)
                .testTag("key-once-config"),
        ) {
            Text(mcpConfigSnippet(key.mcpUrl, key.secret), style = TextStyle(fontSize = 12.sp, lineHeight = 18.sp, fontFamily = io.hiki.app.HikiFonts.monospace), color = MaterialTheme.colorScheme.onSurface)
        }
        ShareNote(AnnotatedString("Paste it into your client’s MCP settings, for example .mcp.json for Claude Code."), ShareSymbols.Info)
    }
}

/** A monospace value with a trailing tonal Copy (the URL segment's shape): a key, the server's MCP address. */
@Composable
internal fun CopySegment(text: String, onCopy: () -> Unit, testTag: String, modifier: Modifier = Modifier) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp)
            .testTag(testTag),
    ) {
        Text(text, style = ShareText.mono(), color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        FilledTonalButton(onClick = onCopy, contentPadding = PaddingValues(start = 12.dp, end = 16.dp), modifier = Modifier.testTag("$testTag-copy")) {
            Icon(ShareSymbols.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Copy", style = ShareText.label())
        }
    }
}

/** The level card of the created state (the reference's stacked `citem` with the full-width Can view | Can edit). */
@Composable
private fun LevelChoiceCard(title: String, support: String, selected: String, onSelect: (String) -> Unit) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(shareRowTone())
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .testTag("share-new-agent-level"),
    ) {
        Text(title, style = IdentityText.headline(), color = MaterialTheme.colorScheme.onSurface)
        Text(support, style = IdentityText.supporting(), color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(8.dp))
        ShareButtonGroup(
            options = listOf(GroupOption(WireLevels.VIEW, "Can view", testTag = "share-new-agent-view"), GroupOption(WireLevels.EDIT, "Can edit", testTag = "share-new-agent-edit")),
            selected = selected,
            onSelect = onSelect,
            fullWidth = true,
        )
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Who has access: the Agents row and the agent rows (§3)

/** The Agents row's avatar: a 40 dp rounded square (12 dp) with `smart_toy`, standing for every agent. */
@Composable
internal fun AgentsRowAvatar(size: Dp = 40.dp) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.size(size).clip(RoundedCornerShape(if (size >= 40.dp) 12.dp else 8.dp)).background(MaterialTheme.colorScheme.secondaryContainer),
    ) {
        Icon(AgentGlyph, contentDescription = null, tint = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.size(if (size >= 40.dp) 24.dp else 16.dp))
    }
}

/** Adds the page's **Agents** row (after the members row; never on a personal page). */
internal fun MutableList<@Composable (Int, Int) -> Unit>.addAgentsRow(state: ShareDialogState, readOnly: Boolean) {
    val row = state.agents.page?.agentsRow ?: return
    add { index, count ->
        ShareListRow(
            index = index,
            count = count,
            headline = "Agents",
            supporting = AnnotatedString(agentsRowSupport(row, state.titleOf)),
            leading = { AgentsRowAvatar() },
            trailing = {
                Box(Modifier.overhangEnd(4.dp)) {
                    LevelButton(agentsRowLabel(row.level), onClick = if (readOnly) null else ({ state.openMenu = AgentsRowMenu }), testTag = "share-agents-level")
                    if (!readOnly) AgentsRowMenuView(state, row)
                }
            },
            onClick = state.agents::openAgentsRowWhy,
            modifier = Modifier.testTag("share-row-agents"),
        )
    }
}

/** Adds one row per agent with access: name + **Agent**, "Jan’s agent · via Projects", its level button. */
internal fun MutableList<@Composable (Int, Int) -> Unit>.addAgentRows(state: ShareDialogState, readOnly: Boolean) {
    state.agents.page?.agents.orEmpty().forEach { row ->
        // The owner changes their own agent's level on pages they can't otherwise change; the server says who may.
        val locked = !row.editable || (readOnly && !row.yours)
        add { index, count ->
            ShareListRow(
                index = index,
                count = count,
                headline = row.name,
                tags = { ShareTag("Agent", TagTone.Secondary) },
                supporting = AnnotatedString(agentRowSupport(row, state.titleOf)),
                leading = { AgentAvatar() },
                trailing = {
                    Box(Modifier.overhangEnd(4.dp)) {
                        if (row.agentsOff) {
                            LevelButton("No access", onClick = null, tooltip = "The Agents row of this page is No access", testTag = "share-agent-level-${row.agentId}")
                        } else {
                            LevelButton(levelLabel(row.level), onClick = if (locked) null else ({ state.openMenu = AgentRowMenu(row.agentId) }), testTag = "share-agent-level-${row.agentId}")
                            if (!locked) AgentRowMenuView(state, row)
                        }
                    }
                },
                onClick = { state.agents.openWhy(row) },
                modifier = Modifier.testTag("share-row-agent-${row.agentId}"),
            )
        }
    }
}

/** An agent's level menu: Can edit / Can view (never Full), then Remove. */
@Composable
private fun AgentRowMenuView(state: ShareDialogState, row: PageAgentRow) {
    val level = levelOfWire(row.level)
    val owner = if (row.yours) "Your agent" else "${firstName(row.ownerName)}’s agent"
    HikiMenu(expanded = state.openMenu == AgentRowMenu(row.agentId), onDismissRequest = { state.openMenu = null }) {
        group(label = "$owner · at most Can edit") {
            state.agents.agentLevels.forEach { option ->
                item(
                    text = levelLabel(option),
                    supportingText = levelDescription(option),
                    selected = option == level,
                    onClick = { if (option != level || row.viaPageId != null) state.agents.setLevel(row, option) else state.openMenu = null },
                    modifier = Modifier.testTag("share-agent-menu-${option.wire()}"),
                )
            }
        }
        group {
            item(
                text = "Remove",
                supportingText = when {
                    row.viaPageId != null -> "No access here and in subpages"
                    row.yours -> "Add it again any time"
                    else -> "Only ${firstName(row.ownerName)} can add it again"
                },
                danger = true,
                onClick = { state.agents.setLevel(row, null) },
                modifier = Modifier.testTag("share-agent-menu-remove"),
            )
        }
    }
}

/** The Agents row's menu: Can edit / Can view / No access. */
@Composable
private fun AgentsRowMenuView(state: ShareDialogState, row: AgentsRowState) {
    val label = when {
        row.changedHere -> "Agents · changed here"
        row.viaPageId != null -> "Agents · shared on ${state.titleOf(row.viaPageId) ?: "a parent page"}"
        else -> "Agents · set here"
    }
    HikiMenu(expanded = state.openMenu == AgentsRowMenu, onDismissRequest = { state.openMenu = null }) {
        group(label = label) {
            listOf(
                Triple(WireLevels.EDIT, "Can edit", "Agents edit, up to what their owner can"),
                Triple(WireLevels.VIEW, "Can view", "Agents only read"),
                Triple(WireLevels.NONE, "No access", "No agents here or in subpages"),
            ).forEach { (option, text, support) ->
                item(
                    text = text,
                    supportingText = support,
                    selected = option == row.level,
                    onClick = { state.agents.setAgentsRow(option) },
                    modifier = Modifier.testTag("share-agents-menu-$option"),
                )
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------
// The agents' why (§3)

/** An agent's (or the Agents row's) why: reasons with their leads, **Decides** on the decisive one, a note, Done. */
@Composable
internal fun AgentWhyDialogView(state: ShareDialogState, dialog: AgentWhyDialog) {
    ShareSmallDialogFrame(
        title = dialog.title,
        onDismiss = state::closeSmallDialog,
        testTag = "share-why",
        actions = { ConfirmButton("Done", state::closeSmallDialog, modifier = Modifier.testTag("share-why-done")) },
    ) {
        val reasons = dialog.reasons
        if (reasons == null) {
            DialogLede("Checking…")
            return@ShareSmallDialogFrame
        }
        ConnectedList {
            reasons.forEachIndexed { index, reason ->
                ShareListRow(
                    index = index,
                    count = reasons.size,
                    headline = reason.headline,
                    tags = if (reason.decides) ({ ShareTag("Decides", TagTone.Primary) }) else null,
                    supporting = AnnotatedString(reason.supporting),
                    leading = {
                        when (reason.lead) {
                            AgentReasonLead.Owner -> PersonAvatar(reason.ownerName ?: "")
                            AgentReasonLead.AgentsRow -> AgentsRowAvatar()
                            AgentReasonLead.Share -> LeadTile(ShareSymbols.Share)
                            AgentReasonLead.Person -> LeadTile(ShareSymbols.Person)
                            AgentReasonLead.Block -> LeadTile(DatabaseSymbols.Block)
                            AgentReasonLead.Agent -> LeadTile(AgentGlyph)
                        }
                    },
                    modifier = Modifier.testTag("share-why-reason-$index"),
                )
            }
        }
        dialog.note?.let { ShareNote(AnnotatedString(it), ShareSymbols.Info) }
    }
}
