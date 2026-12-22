package io.hiki.app.groups

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.hiki.app.identity.IdentityText
import io.hiki.app.identity.SegmentedTextField
import io.hiki.app.identity.segmentShape
import io.hiki.app.properties.CalendarDate
import io.hiki.app.properties.DockedDatePicker
import io.hiki.app.sharing.ConfirmButton
import io.hiki.app.sharing.ConnectedList
import io.hiki.app.sharing.DialogTextButton
import io.hiki.app.sharing.GroupAvatar
import io.hiki.app.sharing.GroupHead
import io.hiki.app.sharing.GroupOption
import io.hiki.app.sharing.InlineTextButton
import io.hiki.app.sharing.LeadTile
import io.hiki.app.sharing.PersonAvatar
import io.hiki.app.sharing.PlaceAvatar
import io.hiki.app.sharing.ShareBanner
import io.hiki.app.sharing.ShareBannerTone
import io.hiki.app.sharing.ShareButtonGroup
import io.hiki.app.sharing.ShareIconButton
import io.hiki.app.sharing.ShareListRow
import io.hiki.app.sharing.ShareSwitch
import io.hiki.app.sharing.ShareTag
import io.hiki.app.sharing.ShareText
import io.hiki.app.sharing.TagTone
import io.hiki.app.sharing.TileTone
import io.hiki.app.sharing.shareRowTone
import io.hiki.core.accounts.GroupSummary
import io.hiki.core.accounts.InviteLinkAccounts
import io.hiki.core.accounts.InviteLinkSummary

/*
 * Invite links in Settings → Members & Groups (hiki/docs/ui-groups.md §1.5): the tab's list, New invite link (a page
 * in the pane) and its "Invite link created" view, and a link's page. The reference's rows: settings rows on the 16 dp
 * edge with their button group under the text (`citem stack`), the URL segment in mono with a tonal Copy, the 4 dp
 * Uses meter (`error` when full).
 */

private const val DAY_MILLIS: Long = 86_400_000L

/** The calendar day of an epoch day (UTC). */
private fun calendarDateOf(epochDay: Long): CalendarDate = io.hiki.app.identity.civilDate(epochDay * DAY_MILLIS).let { (year, month, day) -> CalendarDate(year, month, day) }

/** The Invite links tab (Admins): link rows with Copy and `chevron_right`; Used up tagged; the note. */
@Composable
internal fun InviteLinksTab(state: MembersGroupsState) {
    val invites = state.invites
    LaunchedEffect(invites) { invites.load() }
    val response = invites.response
    val error = invites.loadError
    GroupHead("Invite links", Modifier.testTag("invite-links-head"))
    when {
        error != null -> PageMessage(error, Modifier.testTag("invite-links-error"), error = true)
        response == null -> PageMessage("Loading invite links…", Modifier.testTag("invite-links-loading"))
        response.links.isEmpty() -> PageMessage("No invite links yet. Create invite link makes one.", Modifier.testTag("invite-links-empty"))
        else -> {
            val now = remember { invites.now() }
            ConnectedList(Modifier.testTag("invite-links")) {
                response.links.forEachIndexed { index, link ->
                    val usedUp = isUsedUp(link)
                    ShareListRow(
                        index = index,
                        count = response.links.size,
                        headline = inviteLinkTitle(link),
                        tags = if (usedUp || invites.mayAddAgents(link)) ({
                            if (usedUp) ShareTag("Used up", TagTone.Error)
                            if (invites.mayAddAgents(link)) AgentsTag()
                        }) else null,
                        supporting = AnnotatedString(inviteLinkSupport(link, now)),
                        leading = { LeadTile(GroupsSymbols.Link, TileTone.Tertiary) },
                        trailing = {
                            if (!usedUp) ShareIconButton(GroupsSymbols.Copy, "Copy link", { invites.copy(link.id) }, modifier = Modifier.testTag("invite-link-copy-${link.id}"))
                            Icon(GroupsSymbols.ChevronRight, contentDescription = null, modifier = Modifier.size(20.dp))
                        },
                        onClick = { state.openInviteLinkPage(link.id) },
                        tall = true,
                        modifier = Modifier.testTag("invite-link-${link.id}"),
                    )
                }
            }
        }
    }
    InfoNote("People who open a link and sign in join ${state.workspaceName}. A link stops after its last use or when it expires.")
}

// ---------------------------------------------------------------------------------------------------------------
// Shared rows

/** A settings row with its button group under the text (the reference's `citem stack`): 8 × 16 dp, 8 dp gap. */
@Composable
internal fun <Value> StackedChoiceRow(
    index: Int,
    count: Int,
    headline: String,
    support: String,
    options: List<GroupOption<Value>>,
    selected: Value,
    onSelect: (Value) -> Unit,
    fullWidth: Boolean,
    modifier: Modifier = Modifier,
    supportError: Boolean = false,
) {
    Column(
        modifier
            .fillMaxWidth()
            .clip(segmentShape(index, count))
            .background(shareRowTone())
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Text(headline, style = IdentityText.headline(), color = MaterialTheme.colorScheme.onSurface)
        Text(support, style = IdentityText.supporting(), color = if (supportError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(8.dp))
        ShareButtonGroup(options, selected, onSelect, fullWidth = fullWidth)
    }
}

/** The URL segment (the reference's `.urlrow`): mono address, a tonal Copy; 56 dp, 8 × 8 × 8 × 16 dp padding. */
@Composable
private fun UrlSegment(url: String?, onCopy: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .testTag("invite-link-url")
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
    ) {
        Text(
            url?.substringAfter("://") ?: "…",
            style = ShareText.mono(),
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        Spacer(Modifier.size(12.dp))
        ConfirmButton("Copy", onCopy, icon = GroupsSymbols.Copy, modifier = Modifier.height(40.dp).testTag("invite-link-url-copy"))
    }
}

/** "People who join get": the role here ("Editor of Ontic Labs" with its description), May add agents, the groups. */
@Composable
private fun SummaryRows(state: MembersGroupsState, role: String?, groups: List<GroupSummary>, agents: Boolean = false) {
    val leadRows = (if (role != null) 1 else 0) + (if (agents) 1 else 0)
    val count = leadRows + groups.size
    if (count == 0) return
    ConnectedList(Modifier.testTag("invite-link-summary")) {
        if (role != null) {
            ShareListRow(
                index = 0,
                count = count,
                headline = "${roleLabel(role)} of ${state.workspaceName}",
                supporting = AnnotatedString(roleDescription(role)),
                leading = { PlaceAvatar(state.workspaceName) },
            )
        }
        if (agents) AgentsSwitchRow(leadRows - 1, count, admin = role == "admin", on = true, onToggle = null, withTile = true, modifier = Modifier.testTag("invite-link-summary-agents"))
        groups.forEachIndexed { index, group ->
            ShareListRow(
                index = index + leadRows,
                count = count,
                headline = group.name,
                supporting = AnnotatedString("${scopeName(group.scope)} · ${memberCount(group.memberCount)}"),
                leading = { GroupAvatar() },
            )
        }
    }
}

/** Maximum uses and Expires (§1.5 "Limits"): button groups, Custom's number field, Pick a date's picker. */
@Composable
private fun LimitsRows(
    usesSupport: String,
    maxUses: MaxUsesChoice,
    customUses: String,
    usesError: String?,
    expiry: ExpiryChoice,
    expirySupport: String,
    expiryError: Boolean,
    pickedDay: Long?,
    now: Long,
    onMaxUses: (MaxUsesChoice) -> Unit,
    onCustomUses: (String) -> Unit,
    onExpiry: (ExpiryChoice) -> Unit,
    onPickDay: (Long) -> Unit,
    onCustomSubmit: () -> Unit = {},
) {
    val custom = maxUses == MaxUsesChoice.Custom
    val count = if (custom) 3 else 2
    var picking by remember { mutableStateOf(false) }
    ConnectedList(Modifier.testTag("invite-link-limits")) {
        StackedChoiceRow(
            0, count, "Maximum uses", usesSupport,
            MaxUsesChoice.entries.map { GroupOption(it, it.label, testTag = "invite-uses-${it.name.lowercase()}") },
            maxUses, onMaxUses, fullWidth = true, modifier = Modifier.testTag("invite-link-max-uses"),
        )
        if (custom) {
            SegmentedTextField(
                value = customUses,
                onValueChange = { text -> onCustomUses(text.filter { it.isDigit() }.take(4)) },
                label = "Uses (at most 1,000)",
                index = 1,
                count = count,
                error = usesError,
                keyboardType = KeyboardType.Number,
                onSubmit = onCustomSubmit,
                modifier = Modifier.testTag("invite-link-custom-uses"),
            )
        }
        Box {
            StackedChoiceRow(
                count - 1, count, "Expires", expirySupport,
                ExpiryChoice.entries.map { GroupOption(it, it.label, testTag = "invite-expiry-${it.name.lowercase()}") },
                expiry,
                { choice ->
                    onExpiry(choice)
                    if (choice == ExpiryChoice.Pick) picking = true
                },
                fullWidth = true,
                supportError = expiryError,
                modifier = Modifier.testTag("invite-link-expiry"),
            )
            if (picking) {
                val today = remember(now) { calendarDateOf(now / DAY_MILLIS) }
                DockedDatePicker(
                    selected = pickedDay?.let(::calendarDateOf),
                    allowsEmpty = false,
                    onPick = { date ->
                        picking = false
                        if (date != null) onPickDay(date.epochDay)
                    },
                    onDismiss = { picking = false },
                    today = today,
                )
            }
        }
    }
}

/** The Expires row's support: "On 24 November", or the bound as an error. */
private fun expirySupportOf(expiry: ExpiryChoice, pickedDay: Long?, now: Long): Pair<String, Boolean> {
    val expiresAt = expiryOf(expiry, pickedDay, now)
    return when {
        expiresAt != null -> expiryLine(expiresAt, now) to false
        expiry == ExpiryChoice.Pick && pickedDay == null -> "Pick a day within 30 days" to false
        else -> "At most 30 days from today" to true
    }
}

// ---------------------------------------------------------------------------------------------------------------
// New invite link and "Invite link created"

/** New invite link (a page in the pane, §1.5), or "Invite link created" once made. */
@Composable
internal fun NewInviteLinkPage(state: MembersGroupsState, compact: Boolean) {
    val invites = state.invites
    LaunchedEffect(invites) { if (invites.response == null) invites.load() }
    val created = invites.created
    if (created != null) {
        CreatedView(state, compact)
        return
    }
    val form = invites.form
    val response = invites.response
    val now = remember { invites.now() }
    GroupsPageHead("New invite link", "For ${state.workspaceName}", compact, crumb = "Members & Groups", onCrumb = state::backToList)
    val groups = response?.groups.orEmpty().filter { it.sso == null }
    // People who join get: the role (No role: "only pages shared with them", ui-agents.md §1) and May add agents.
    Section(first = true) {
        GroupHead("People who join get")
        // Member | Guest (2026-12-01): a connected button group like Invite someone's Account; a guest is at most an Editor.
        val accountShown = invites.accountChoiceShown
        val guest = accountShown && form.guest
        val roles: List<String?> = when {
            state.personal -> listOf(null, "viewer", "editor")
            guest -> listOf("editor", "viewer", null)
            else -> listOf("admin", "editor", "viewer", null)
        }
        val joined = groups.filter { it.id in form.groupIds }.joinToString(" and ") { it.name }
        val roleSupport = form.role?.let(::roleDescription) ?: ("Only pages shared with them" + if (joined.isNotEmpty()) " or with $joined" else "")
        val rowCount = (if (accountShown) 1 else 0) + 2 + (if (guest) 1 else 0)
        val roleIndex = if (accountShown) 1 else 0
        ConnectedList(Modifier.testTag("invite-link-gets")) {
            if (accountShown) {
                val organizationName = state.organization?.name ?: ""
                val guestReason = invites.guestDisabledReason
                val accountSupport = when {
                    guest -> "New accounts are guest accounts: no workspace of their own, at most Editor, counted toward your guests"
                    response?.canAddToOrganization == true -> "They join $organizationName and ${state.workspaceName}"
                    guestReason != null -> "They join ${state.workspaceName}. Guest: $guestReason"
                    else -> "They join ${state.workspaceName}"
                }
                StackedChoiceRow(
                    0, rowCount, "Account", accountSupport,
                    listOf(
                        GroupOption(InviteLinkAccounts.MEMBER, "Member", testTag = "invite-account-member"),
                        GroupOption(InviteLinkAccounts.GUEST, "Guest", testTag = "invite-account-guest", enabled = guestReason == null || guest),
                    ),
                    form.account, form::chooseAccount, fullWidth = true, modifier = Modifier.testTag("invite-link-account"),
                )
            }
            StackedChoiceRow(
                roleIndex, rowCount, if (guest) "Role in ${state.workspaceName}, at most Editor" else "Role in ${state.workspaceName}", roleSupport,
                roles.map { role -> GroupOption(role, roleLabel(role), testTag = "invite-role-${role ?: "none"}") },
                form.role, { form.role = it }, fullWidth = compact, modifier = Modifier.testTag("invite-link-role"),
            )
            AgentsSwitchRow(roleIndex + 1, rowCount, admin = form.role == "admin", on = form.mayAddAgents, onToggle = { form.mayAddAgents = !form.mayAddAgents }, modifier = Modifier.testTag("invite-link-agents"))
            if (guest) {
                StackedChoiceRow(
                    roleIndex + 2, rowCount, "Remove the account", form.removeAfterDays?.let { "Each guest account is removed $it days after it joins" } ?: "Guest accounts stay until someone removes them",
                    listOf(
                        GroupOption<Int?>(null, "Never", testTag = "invite-remove-never"),
                        GroupOption<Int?>(30, "In 30 days", testTag = "invite-remove-30"),
                        GroupOption<Int?>(90, "In 90 days", testTag = "invite-remove-90"),
                    ),
                    form.removeAfterDays, { form.removeAfterDays = it }, fullWidth = true, modifier = Modifier.testTag("invite-link-remove"),
                )
            }
        }
        InfoNote("Their own AI agents, never anyone else’s. An agent never gets more than its owner.", icon = GroupsSymbols.SmartToy)
    }
    if (groups.isNotEmpty()) Section {
        GroupHead("And join these groups")
        val count = groups.size
        ConnectedList(Modifier.testTag("invite-link-groups")) {
            groups.forEachIndexed { index, group ->
                val on = group.id in form.groupIds
                ShareListRow(
                    index = index,
                    count = count,
                    headline = group.name,
                    supporting = AnnotatedString("${scopeName(group.scope)} · ${memberCount(group.memberCount)}"),
                    leading = { GroupAvatar() },
                    trailing = { ShareSwitch(checked = on, onCheckedChange = null) },
                    onClick = { form.groupIds = if (on) form.groupIds - group.id else form.groupIds + group.id },
                    role = androidx.compose.ui.semantics.Role.Switch,
                    tall = true,
                    modifier = Modifier.testTag("invite-group-${group.id}"),
                )
            }
        }
        if (!state.personal) InfoNote("Only groups of this workspace. ${state.organization?.name}’s invite links add people to ${state.organization?.name} groups.")
    }
    Section {
        GroupHead("Limits")
        val (expirySupport, expiryError) = expirySupportOf(form.expiry, form.pickedDay, now)
        LimitsRows(
            usesSupport = "Each person who joins uses it once",
            maxUses = form.maxUses,
            customUses = form.customUses,
            usesError = form.usesError,
            expiry = form.expiry,
            expirySupport = expirySupport,
            expiryError = expiryError,
            pickedDay = form.pickedDay,
            now = now,
            onMaxUses = { form.maxUses = it },
            onCustomUses = { form.customUses = it },
            onExpiry = { form.expiry = it },
            onPickDay = { form.pickedDay = it },
        )
    }
    val newAccounts = invites.newAccountsOffered(form)
    if (newAccounts) {
        Section {
            GroupHead("New people")
            ConnectedList(Modifier.testTag("invite-link-outside")) {
                run {
                    ShareListRow(
                        index = 0,
                        count = 1,
                        headline = "People without an account can create one",
                        supporting = AnnotatedString(if (invites.accountChoiceShown && form.guest) "A guest account each, counted toward your guests" else "${state.serverName} lets workspace admins invite new users"),
                        trailing = { ShareSwitch(checked = form.allowNewAccounts, onCheckedChange = null) },
                        onClick = { form.allowNewAccounts = !form.allowNewAccounts },
                        role = androidx.compose.ui.semantics.Role.Switch,
                        modifier = Modifier.testTag("invite-new-accounts"),
                    )
                }
            }
        }
    }
    val ready = form.uses != null && form.expiresAt(now) != null && (form.role != null || form.groupIds.isNotEmpty())
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), modifier = Modifier.fillMaxWidth().padding(top = 24.dp).testTag("invite-link-actions")) {
        DialogTextButton("Cancel", state::backToList)
        ConfirmButton(if (invites.busy) "Creating…" else "Create link", { if (ready) invites.create() }, modifier = Modifier.testTag("invite-link-create"))
    }
}

@Composable
private fun CreatedView(state: MembersGroupsState, compact: Boolean) {
    val invites = state.invites
    val created = invites.created ?: return
    val link = created.link
    GroupsPageHead("Invite link created", "${inviteLinkTitle(link)} · ${state.workspaceName}", compact, crumb = "Members & Groups", onCrumb = invites::done)
    Section(first = true) {
        GroupHead("Link")
        UrlSegment(created.url) { invites.copy(link.id) }
        InfoNote("Send it to the people you want. It works until it’s used up or expires, and you can copy it again from Invite links.")
    }
    Section {
        GroupHead("People who join get")
        SummaryRows(state, link.role, link.groups.mapNotNull { ref -> state.groupSummary(ref.id) ?: invites.response?.groups?.firstOrNull { it.id == ref.id } }, invites.mayAddAgents(link))
    }
    Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth().padding(top = 24.dp)) {
        ConfirmButton("Done", invites::done, modifier = Modifier.testTag("invite-link-done"))
    }
}

// ---------------------------------------------------------------------------------------------------------------
// A link's page

/** A link's page (§1.5): Used up banner, Link, Uses, People who join get, Limits (at once), Who joined, Manage. */
@Composable
internal fun InviteLinkPage(state: MembersGroupsState, linkId: String, compact: Boolean) {
    val invites = state.invites
    LaunchedEffect(linkId) {
        state.ensureLoaded()
        invites.loadLink(linkId)
    }
    val detail = invites.details[linkId]
    val error = state.pageErrors[linkId]
    val link = detail?.summary
    val now = remember { invites.now() }
    GroupsPageHead(
        title = link?.let(::inviteLinkTitle) ?: "Invite link",
        subtitle = link?.let { summary -> listOfNotNull(summary.createdByName?.let { "Created by ${firstName(it)}" }, "on ${io.hiki.app.identity.dayAndMonth(summary.createdAt, io.hiki.app.identity.civilDate(now).first)}").joinToString(" ") },
        compact = compact,
        crumb = "Members & Groups",
        onCrumb = state::backToList,
    )
    when {
        error != null -> PageMessage(error, Modifier.testTag("invite-link-error"), error = true)
        detail == null || link == null -> PageMessage("Loading…", Modifier.testTag("invite-link-loading"))
        else -> {
            val usedUp = isUsedUp(link)
            if (usedUp) {
                val more = InviteLinksState.moreUsesOf(link)
                ShareBanner(
                    "All ${link.maxUses} uses are taken. Nobody else can join with this link.",
                    GroupsSymbols.Block,
                    ShareBannerTone.Warning,
                    modifier = Modifier.padding(bottom = 24.dp).testTag("invite-link-used-up"),
                    actions = if (more > 0) ({ InlineTextButton("Allow $more more", { invites.allowMore(link) }, modifier = Modifier.testTag("invite-link-allow-more")) }) else null,
                )
            }
            Section(first = true) {
                GroupHead("Link")
                UrlSegment(invites.addresses[linkId]) { invites.copy(linkId) }
            }
            Section {
                GroupHead("Uses")
                UsesMeter(link)
            }
            Section {
                GroupHead("People who join get")
                SummaryRows(state, link.role, link.groups.mapNotNull { ref -> state.groupSummary(ref.id) }, invites.mayAddAgents(link))
            }
            Section {
                GroupHead("Limits")
                LinkLimits(state, link, now)
                InfoNote("Changes apply to the next people who join.")
            }
            Section {
                GroupHead("Who joined")
                if (detail.joined.isEmpty()) {
                    PageMessage("Nobody yet.", Modifier.testTag("invite-link-joined-empty"))
                } else {
                    ConnectedList(Modifier.testTag("invite-link-joined")) {
                        detail.joined.forEachIndexed { index, person ->
                            val name = person.name.ifBlank { person.username }
                            ShareListRow(
                                index = index,
                                count = detail.joined.size,
                                headline = name,
                                supporting = AnnotatedString(
                                    "Joined ${io.hiki.app.identity.dayAndMonth(person.joinedAt, io.hiki.app.identity.civilDate(now).first)}" +
                                        (if (person.newAccount) " · new account" else "") + if (person.pending) " · finishing" else "",
                                ),
                                leading = { PersonAvatar(name) },
                                trailing = { RowTextButton("Remove", { invites.askRemoveJoined(linkId, person.userId, name) }, Modifier.testTag("invite-joined-remove-${person.username}")) },
                                tall = true,
                                modifier = Modifier.testTag("invite-joined-${person.username}"),
                            )
                        }
                    }
                }
                InfoNote("Removing someone here doesn’t give the use back.")
            }
            Section {
                GroupHead("Manage")
                ConnectedList(Modifier.testTag("invite-link-manage")) {
                    ShareListRow(
                        index = 0,
                        count = 2,
                        headline = "Reset link",
                        supporting = AnnotatedString("New address; the old one stops working. Uses and limits stay."),
                        leading = { LeadTile(io.hiki.app.icons.ShareSymbols.Autorenew) },
                        onClick = { invites.reset(linkId) },
                        modifier = Modifier.testTag("invite-link-reset"),
                    )
                    ShareListRow(
                        index = 1,
                        count = 2,
                        headline = "Revoke link",
                        supporting = AnnotatedString("Stops working at once. People who joined stay."),
                        leading = { LeadTile(io.hiki.app.icons.ShareSymbols.LinkOff, TileTone.Error) },
                        onClick = { invites.revoke(linkId) },
                        modifier = Modifier.testTag("invite-link-revoke"),
                    )
                }
            }
        }
    }
}

/** "3 of 10 used" with the 4 dp meter (`primary`; `error` when full). */
@Composable
private fun UsesMeter(link: InviteLinkSummary) {
    val full = isUsedUp(link)
    val fraction = if (link.maxUses <= 0) 0f else (link.useCount.toFloat() / link.maxUses).coerceIn(0f, 1f)
    Column(
        Modifier
            .testTag("invite-link-uses")
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(shareRowTone())
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Text("${link.useCount} of ${link.maxUses} used", style = IdentityText.headline(), color = MaterialTheme.colorScheme.onSurface)
        Spacer(Modifier.height(8.dp))
        Box(Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)).background(MaterialTheme.colorScheme.surfaceContainerHighest)) {
            Box(
                Modifier
                    .fillMaxWidth(fraction)
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(if (full) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                    .testTag("invite-link-meter"),
            )
        }
    }
}

/** A link's Limits, applied at once (Custom applies on a valid number; Pick a date on the picked day). */
@Composable
private fun LinkLimits(state: MembersGroupsState, link: InviteLinkSummary, now: Long) {
    val invites = state.invites
    var maxUses by remember(link.id, link.maxUses) { mutableStateOf(maxUsesChoiceOf(link.maxUses)) }
    var customUses by remember(link.id, link.maxUses) { mutableStateOf(if (maxUsesChoiceOf(link.maxUses) == MaxUsesChoice.Custom) link.maxUses.toString() else "") }
    var expiry by remember(link.id, link.expiresAt, link.lifetime) { mutableStateOf(expiryChoiceOf(link.lifetime, link.expiresAt, now)) }
    var pickedDay by remember(link.id, link.expiresAt) { mutableStateOf<Long?>(link.expiresAt / DAY_MILLIS) }
    val customValue = customUses.toIntOrNull()?.takeIf { it in link.useCount.coerceAtLeast(1)..io.hiki.core.accounts.InviteLinkLimits.MAX_USES }
    val usesError = if (maxUses == MaxUsesChoice.Custom && customUses.isNotBlank() && customValue == null) "${link.useCount.coerceAtLeast(1)} to 1,000" else null
    val (expirySupport, expiryError) = if (expiry == ExpiryChoice.Pick && pickedDay != null && expiryOf(expiry, pickedDay, now) == null) {
        "At most 30 days from today" to true
    } else {
        expiryLine(expiryOf(expiry, pickedDay, now) ?: link.expiresAt, now) to false
    }
    LimitsRows(
        usesSupport = "${link.useCount} used so far",
        maxUses = maxUses,
        customUses = customUses,
        usesError = usesError,
        expiry = expiry,
        expirySupport = expirySupport,
        expiryError = expiryError,
        pickedDay = pickedDay,
        now = now,
        onMaxUses = { choice ->
            maxUses = choice
            choice.uses?.let { uses -> if (uses != link.maxUses) invites.setLimits(link.id, maxUses = uses) }
        },
        onCustomUses = { text -> customUses = text },
        // Custom applies on Enter (not on every digit typed).
        onCustomSubmit = { customValue?.takeIf { it != link.maxUses }?.let { invites.setLimits(link.id, maxUses = it) } },
        onExpiry = { choice ->
            expiry = choice
            if (choice != ExpiryChoice.Pick) expiryOf(choice, null, now)?.let { invites.setLimits(link.id, expiresAt = it, lifetime = choice) }
        },
        onPickDay = { day ->
            pickedDay = day
            expiryOf(ExpiryChoice.Pick, day, now)?.let { invites.setLimits(link.id, expiresAt = it, lifetime = ExpiryChoice.Pick) }
        },
    )
}
