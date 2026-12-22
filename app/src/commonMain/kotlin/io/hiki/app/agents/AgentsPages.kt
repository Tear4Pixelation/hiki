package io.hiki.app.agents

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import io.hiki.app.groups.AgentAvatar
import io.hiki.app.groups.GroupsPageHead
import io.hiki.app.groups.GroupsSymbols
import io.hiki.app.groups.HeadTextButton
import io.hiki.app.groups.InfoNote
import io.hiki.app.groups.PageAction
import io.hiki.app.groups.PageMessage
import io.hiki.app.groups.RowTextButton
import io.hiki.app.groups.Section
import io.hiki.app.icons.IdentitySymbols
import io.hiki.app.icons.PageIcons
import io.hiki.app.icons.ShareSymbols
import io.hiki.app.identity.IdentityText
import io.hiki.app.identity.SegmentedTextField
import io.hiki.app.sharing.ConfirmButton
import io.hiki.app.sharing.ConnectedList
import io.hiki.app.sharing.CopySegment
import io.hiki.app.sharing.DialogLede
import io.hiki.app.sharing.DialogTextButton
import io.hiki.app.sharing.GroupHead
import io.hiki.app.sharing.GroupOption
import io.hiki.app.sharing.KeyOnce
import io.hiki.app.sharing.LeadTile
import io.hiki.app.sharing.LevelButton
import io.hiki.app.sharing.PlaceAvatar
import io.hiki.app.sharing.ShareBanner
import io.hiki.app.sharing.ShareBannerTone
import io.hiki.app.sharing.ShareButtonGroup
import io.hiki.app.sharing.ShareListRow
import io.hiki.app.sharing.ShareSmallDialogFrame
import io.hiki.app.sharing.ShareTag
import io.hiki.app.sharing.TagTone
import io.hiki.app.sharing.TileTone
import io.hiki.app.sharing.dayMonth
import io.hiki.app.sharing.levelLabel
import io.hiki.app.sharing.shareRowTone

/*
 * The pages of Account settings → Agents (hiki/docs/ui-agents.md §4; reference Protiki/agents/agents.html screen 5;
 * connections M9.8, ui-oauth.md §6, Protiki/oauth-consent/oauth-consent.html screen 6),
 * built from Members & Groups' approved parts (page head with its crumb, sections, connected rows, row text buttons,
 * notes) and the share dialog's small dialogs.
 */

/** The `smart_toy` glyph. */
private val AgentGlyph get() = GroupsSymbols.SmartToy

/** Agents: the head with New agent, your agents (or the empty state), and Connect with the server's MCP address. */
@Composable
fun AgentsListPage(state: AgentsSettingsState, compact: Boolean) {
    LaunchedEffect(state) { state.ensureLoaded() }
    GroupsPageHead(
        title = "Agents",
        subtitle = "AI agents that act for you through MCP. They only reach pages you share with them, and never more than you can.",
        compact = compact,
        actions = { PageAction("New agent", GroupsSymbols.Add, state::startNewAgent, Modifier.testTag("agents-new")) },
    )
    val list = state.list
    when {
        list == null && state.unavailable -> PageMessage("Agents aren’t available on ${state.serverName} yet.", Modifier.testTag("agents-unavailable"))
        list == null && state.loadError != null -> PageMessage(state.loadError!!, Modifier.testTag("agents-error"), error = true)
        list == null -> PageMessage("Loading…", Modifier.testTag("agents-loading"))
        list.agents.isEmpty() -> ShareBanner(
            "No agents yet. Create one, connect your AI client with its key, then share pages with it from a page’s Share button.",
            AgentGlyph,
            ShareBannerTone.Info,
            modifier = Modifier.testTag("agents-empty"),
            actions = { io.hiki.app.sharing.InlineTextButton("New agent", state::startNewAgent, Modifier.testTag("agents-empty-new")) },
        )
        else -> Section(first = true) {
            GroupHead("Your agents")
            ConnectedList(Modifier.testTag("agents-list")) {
                list.agents.forEachIndexed { index, agent ->
                    ShareListRow(
                        index = index,
                        count = list.agents.size,
                        headline = agent.name,
                        supporting = AnnotatedString(state.listSupport(agent)),
                        leading = { AgentAvatar() },
                        trailing = { Icon(GroupsSymbols.ChevronRight, contentDescription = null, modifier = Modifier.size(20.dp)) },
                        onClick = { state.openAgent(agent.agentId) },
                        tall = true,
                        modifier = Modifier.testTag("agents-row-${agent.agentId}"),
                    )
                }
            }
            InfoNote("Only you add your agents to pages. At most they can edit: they never share, manage links or delete forever.")
        }
    }
    if (list != null) {
        Section {
            GroupHead("Connect")
            CopySegment(list.mcpUrl, state::copyMcpAddress, testTag = "agents-connect")
            InfoNote("Add it as a connector in claude.ai or ChatGPT: you sign in here and allow it, which creates an agent. Other clients use a key.", icon = ShareSymbols.Link)
        }
    }
}

/** An agent's page: Name with Rename, Connections (Disconnect), Keys (Revoke, New key), Where it has access, Delete agent. */
@Composable
fun AgentPage(state: AgentsSettingsState, agentId: String, compact: Boolean, onBack: () -> Unit) {
    LaunchedEffect(state, agentId) { state.loadAgent(agentId) }
    val detail = state.details[agentId]
    val summary = detail?.agent ?: state.summaryOf(agentId)
    GroupsPageHead(
        title = summary?.name ?: "Agent",
        subtitle = summary?.let { agent ->
            listOf("Your agent", "created ${dayMonth(agent.createdAt)}", agent.lastUsedAt?.let { "last used ${io.hiki.app.sharing.agoText(it, state.now())}" } ?: "not used yet").joinToString(" · ")
        },
        compact = compact,
        crumb = if (compact) null else "Agents",
        onCrumb = onBack,
    )
    val error = state.pageErrors[agentId]
    if (detail == null) {
        PageMessage(error ?: "Loading…", Modifier.testTag(if (error != null) "agent-error" else "agent-loading"), error = error != null)
        return
    }
    val agent = detail.agent
    Section(first = true) {
        GroupHead("Name")
        ShareListRow(
            index = 0,
            count = 1,
            headline = agent.name,
            supporting = AnnotatedString(agentShownAsText(agent.name, state.myName)),
            leading = { AgentAvatar() },
            trailing = { RowTextButton("Rename", { state.startRename(agent) }, Modifier.testTag("agent-rename")) },
            modifier = Modifier.testTag("agent-name"),
        )
    }
    val disconnectedFrom = state.disconnectedFrom[agentId]
    if (detail.connections.isNotEmpty() || disconnectedFrom != null) {
        Section {
            GroupHead("Connections")
            if (detail.connections.isEmpty()) {
                PageMessage("Not connected. Connect again from $disconnectedFrom, or use a key.", Modifier.testTag("agent-no-connections"))
            } else {
                ConnectedList(Modifier.testTag("agent-connections")) {
                    detail.connections.forEachIndexed { index, connection ->
                        ShareListRow(
                            index = index,
                            count = detail.connections.size,
                            headline = connection.clientName,
                            supporting = AnnotatedString(connectionSupport(connection, state.now())),
                            tags = { ShareTag(connectionAccessText(connection), if (connection.canEdit) TagTone.Primary else TagTone.Neutral) },
                            leading = { LeadTile(ShareSymbols.Link) },
                            trailing = { RowTextButton("Disconnect", { state.startDisconnect(agent, connection) }, Modifier.testTag("agent-disconnect-${connection.connectionId}")) },
                            tall = true,
                            modifier = Modifier.testTag("agent-connection-${connection.connectionId}"),
                        )
                    }
                }
            }
            InfoNote("Apps you allowed on Hiki. Disconnect signs the app out at once; the agent and its access stay.")
        }
    }
    Section {
        GroupHead("Keys") { HeadTextButton("New key", GroupsSymbols.Add, { state.startNewKey(agent) }, Modifier.testTag("agent-new-key")) }
        if (detail.keys.isEmpty()) {
            PageMessage(
                if (detail.connections.isNotEmpty()) "No keys. It connects through the app above." else "No keys. It can’t connect.",
                Modifier.testTag("agent-no-keys"),
            )
        } else {
            ConnectedList(Modifier.testTag("agent-keys")) {
                detail.keys.forEachIndexed { index, key ->
                    ShareListRow(
                        index = index,
                        count = detail.keys.size,
                        headline = key.name,
                        supporting = AnnotatedString(keySupport(key, state.now())),
                        leading = { LeadTile(IdentitySymbols.Key) },
                        trailing = { RowTextButton("Revoke", { state.revokeKey(agent.agentId, key) }, Modifier.testTag("agent-revoke-${key.keyId}")) },
                        tall = true,
                        modifier = Modifier.testTag("agent-key-${key.keyId}"),
                    )
                }
            }
        }
        InfoNote("For clients without a connector. A key is shown once; use one per client.")
    }
    Section {
        GroupHead("Where it has access")
        if (detail.access.isEmpty()) {
            PageMessage("No pages yet. Share pages with it from a page’s Share button.", Modifier.testTag("agent-no-access"))
        } else {
            AccessRows(detail.access, Modifier.testTag("agent-access"))
        }
        InfoNote("Change it from each page’s Share dialog. If you lose access to a page, so does ${agent.name}.")
    }
    // "May read my inbox" (user request 2026-11-28): off by default; the switch row of ui-agents.md ("May add agents").
    Section {
        GroupHead("Inbox")
        ConnectedList(Modifier.testTag("agent-inbox")) {
            ShareListRow(
                index = 0,
                count = 1,
                headline = "May read my inbox",
                supporting = AnnotatedString("It sees your notifications about pages it can reach. It can’t mark them read."),
                leading = { LeadTile(io.hiki.app.icons.MaterialSymbols.Inbox) },
                trailing = { io.hiki.app.sharing.ShareSwitch(checked = agent.mayReadInbox, onCheckedChange = null) },
                onClick = { state.setMayReadInbox(agent, !agent.mayReadInbox) },
                role = androidx.compose.ui.semantics.Role.Switch,
                modifier = Modifier.testTag("agent-may-read-inbox"),
            )
        }
    }
    Section {
        ShareListRow(
            index = 0,
            count = 1,
            headline = "Delete agent",
            supporting = AnnotatedString("Its keys and connections stop working and it leaves every page. This can’t be undone."),
            leading = { LeadTile(GroupsSymbols.Delete, TileTone.Error) },
            onClick = { state.startDelete(agent.agentId) },
            contentColor = MaterialTheme.colorScheme.error,
            supportingColor = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("agent-delete"),
        )
    }
}

/** Where it has access: a page (its tile, path, subpages) or a whole workspace, with its level (static). */
@Composable
private fun AccessRows(access: List<AgentAccess>, modifier: Modifier = Modifier, transition: ((AgentAccess) -> String)? = null) {
    ConnectedList(modifier) {
        access.forEachIndexed { index, entry ->
            val support = when {
                transition != null -> transition(entry)
                entry.pageId == null -> entry.path
                entry.subpageCount > 0 -> "${entry.path} · and its ${if (entry.subpageCount == 1) "subpage" else "${entry.subpageCount} subpages"}"
                else -> entry.path
            }
            ShareListRow(
                index = index,
                count = access.size,
                headline = entry.title,
                supporting = AnnotatedString(support),
                leading = {
                    if (entry.pageId == null) {
                        PlaceAvatar(entry.workspaceName)
                    } else {
                        Box(
                            contentAlignment = Alignment.Center,
                            modifier = Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.secondaryContainer),
                        ) {
                            Icon(PageIcons.forKey(entry.iconKey, filled = false), contentDescription = null, tint = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.size(20.dp))
                        }
                    }
                },
                trailing = if (transition == null) ({ LevelButton(levelLabel(entry.level), onClick = null) }) else null,
                modifier = Modifier.testTag("agent-access-${entry.workspaceId}-${entry.pageId ?: "workspace"}"),
            )
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Dialogs (§4)

/** The dialog open over Settings, if any (drawn over the whole window); Escape closes it. */
@Composable
fun AgentsDialogHost(state: AgentsSettingsState) {
    val dialog = state.dialog ?: return
    Box(
        Modifier.onPreviewKeyEvent { event ->
            if (event.type == KeyEventType.KeyDown && event.key == Key.Escape) {
                state.closeDialog()
                true
            } else {
                false
            }
        },
    ) {
        when (dialog) {
            is AgentsDialog.NewAgent -> NewAgentDialog(state, dialog)
            is AgentsDialog.NewKey -> NewKeyDialog(state, dialog)
            is AgentsDialog.Rename -> RenameDialog(state, dialog)
            is AgentsDialog.Delete -> DeleteDialog(state, dialog)
            is AgentsDialog.Disconnect -> DisconnectDialog(state, dialog)
        }
    }
}

/** The dialog's name field (focused when it opens). */
@Composable
private fun NameField(state: AgentsSettingsState, placeholder: String?, onSubmit: () -> Unit, testTag: String) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    SegmentedTextField(
        value = state.dialogName,
        onValueChange = { state.dialogName = it.take(60) },
        label = "Name",
        index = 0,
        count = 1,
        placeholder = placeholder,
        error = state.dialogError,
        onSubmit = onSubmit,
        fieldModifier = Modifier.focusRequester(focus),
        modifier = Modifier.testTag(testTag),
    )
}

@Composable
private fun NewAgentDialog(state: AgentsSettingsState, dialog: AgentsDialog.NewAgent) {
    val created = dialog.created
    if (created != null) {
        ShareSmallDialogFrame(
            title = "${created.agent.name} is ready",
            onDismiss = state::closeDialog,
            wide = true,
            testTag = "agents-created-dialog",
            actions = { ConfirmButton("Done", state::closeDialog, modifier = Modifier.testTag("agents-created-done")) },
        ) {
            DialogLede("Connect your client with this key. Then share pages with it from a page’s Share button: it has no access until you do.")
            Spacer(Modifier.height(16.dp))
            KeyOnce(created.firstKey, onCopyKey = state::copyKey, onCopyConfig = state::copyConfig)
        }
        return
    }
    ShareSmallDialogFrame(
        title = "New agent",
        onDismiss = state::closeDialog,
        testTag = "agents-new-dialog",
        actions = {
            DialogTextButton("Cancel", state::closeDialog)
            ConfirmButton("Create", state::createAgent, enabled = !state.busy, modifier = Modifier.testTag("agents-new-create"))
        },
    ) {
        NameField(state, "Claude, Sorting bot…", state::createAgent, "agents-new-name")
        InfoNote("It acts for you through MCP, starts with no access, and never gets more than you. Its first key is shown next.", icon = AgentGlyph)
    }
}

@Composable
private fun NewKeyDialog(state: AgentsSettingsState, dialog: AgentsDialog.NewKey) {
    val created = dialog.created
    if (created != null) {
        ShareSmallDialogFrame(
            title = "Key created",
            onDismiss = state::closeDialog,
            wide = true,
            testTag = "agents-key-created-dialog",
            actions = { ConfirmButton("Done", state::closeDialog, modifier = Modifier.testTag("agents-key-done")) },
        ) {
            DialogLede("For **${dialog.agentName}** · ${created.key.name} · ${created.key.expiresAt?.let { "expires ${dayMonth(it)}" } ?: "never expires"}")
            Spacer(Modifier.height(16.dp))
            KeyOnce(created, onCopyKey = state::copyKey, onCopyConfig = state::copyConfig)
        }
        return
    }
    ShareSmallDialogFrame(
        title = "New key for ${dialog.agentName}",
        onDismiss = state::closeDialog,
        testTag = "agents-new-key-dialog",
        actions = {
            DialogTextButton("Cancel", state::closeDialog)
            ConfirmButton("Create key", state::createKey, enabled = !state.busy, modifier = Modifier.testTag("agents-new-key-create"))
        },
    ) {
        NameField(state, "Laptop, CI, Claude Code…", state::createKey, "agents-new-key-name")
        Spacer(Modifier.height(16.dp))
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .background(shareRowTone())
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .testTag("agents-new-key-expiry"),
        ) {
            Text("Expires", style = IdentityText.headline(), color = MaterialTheme.colorScheme.onSurface)
            Text(expiryLine(dialog.expiry, state.now()), style = IdentityText.supporting(), color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(8.dp))
            ShareButtonGroup(
                options = KeyExpiry.entries.map { GroupOption(it, it.label, testTag = "agents-expiry-${it.name.lowercase()}") },
                selected = dialog.expiry,
                onSelect = state::chooseKeyExpiry,
                fullWidth = true,
            )
        }
        InfoNote("The key is shown once, right after you create it.")
    }
}

@Composable
private fun RenameDialog(state: AgentsSettingsState, dialog: AgentsDialog.Rename) {
    ShareSmallDialogFrame(
        title = "Rename agent",
        onDismiss = state::closeDialog,
        testTag = "agents-rename-dialog",
        actions = {
            DialogTextButton("Cancel", state::closeDialog)
            ConfirmButton("Rename", state::rename, enabled = !state.busy, modifier = Modifier.testTag("agents-rename-confirm"))
        },
    ) {
        NameField(state, null, state::rename, "agents-rename-name")
        InfoNote("Everyone who sees it in Who has access sees the new name.")
    }
}

@Composable
private fun DeleteDialog(state: AgentsSettingsState, dialog: AgentsDialog.Delete) {
    val agent = dialog.detail.agent
    val keys = dialog.detail.keys.size
    ShareSmallDialogFrame(
        title = "Delete ${agent.name}?",
        onDismiss = state::closeDialog,
        wide = true,
        testTag = "agents-delete-dialog",
        actions = {
            DialogTextButton("Cancel", state::closeDialog)
            ConfirmButton("Delete", state::delete, destructive = true, enabled = !state.busy, modifier = Modifier.testTag("agents-delete-confirm"))
        },
    ) {
        val connections = dialog.detail.connections.size
        val keysText = when {
            connections == 0 && keys == 1 -> "Its key stops"
            connections == 0 -> "Its $keys keys stop"
            keys == 0 -> if (connections == 1) "Its connection stops" else "Its $connections connections stop"
            else -> "Its keys and connections stop"
        }
        val reach = agentReachSummary(agent).takeIf { it != "no pages yet" }
        DialogLede("$keysText working at once${if (reach != null) " and it loses access to $reach" else ""}. This can’t be undone.")
        if (dialog.detail.access.isNotEmpty()) {
            Spacer(Modifier.height(16.dp))
            GroupHead("What changes")
            AccessRows(dialog.detail.access, transition = { "${levelLabel(it.level)} → no access" })
        }
    }
}

/** Disconnect: the app's sign-in is revoked at once; the agent keeps its access, so it can connect again. */
@Composable
private fun DisconnectDialog(state: AgentsSettingsState, dialog: AgentsDialog.Disconnect) {
    val connection = dialog.connection
    ShareSmallDialogFrame(
        title = "Disconnect ${connection.clientName}?",
        onDismiss = state::closeDialog,
        testTag = "agents-disconnect-dialog",
        actions = {
            DialogTextButton("Cancel", state::closeDialog)
            ConfirmButton("Disconnect", state::disconnect, destructive = true, enabled = !state.busy, modifier = Modifier.testTag("agents-disconnect-confirm"))
        },
    ) {
        DialogLede(
            "${connection.clientName} on **${connection.clientHost}** stops working at once: its sign-in is revoked. " +
                "The agent **${dialog.agentName}** keeps its access, so you can connect again from ${connection.clientHost}.",
        )
    }
}
