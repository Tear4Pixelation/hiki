package io.hiki.app.sharing

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SelectableDates
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.ShareSymbols
import io.hiki.app.identity.IdentityText
import io.hiki.app.identity.SegmentedTextField
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.app.ui.menu.HikiMenuScope
import io.hiki.app.ui.menu.HikiPanelMenu
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.PropertyAccess
import io.hiki.core.accounts.LinkAudiences
import io.hiki.core.accounts.LinkStatuses
import io.hiki.core.accounts.LinkSummary
import io.hiki.core.accounts.ShareDialogResponse
import io.hiki.core.accounts.SubjectKinds
import io.hiki.core.accounts.SubjectRef

/*
 * The Links zone of the share dialog (hiki/docs/ui-share.md §1.7): the zone header ("Links" + Create link, or the
 * editor's back arrow and title), the link rows with Copy (alternative A) and their menus, and the link editor that
 * slides in inside the zone (compact: the whole screen).
 */

/** The audience's glyph: `public`, `login`, `groups`, `admin_panel_settings`. */
internal fun audienceIcon(audience: String): ImageVector = when (audience) {
    LinkAudiences.ANYONE -> ShareSymbols.Public
    LinkAudiences.SIGNED_IN -> ShareSymbols.Login
    LinkAudiences.ORG_MEMBERS -> ShareSymbols.Groups
    else -> ShareSymbols.AdminPanelSettings
}

/**
 * The zone header (pinned, 40 dp): "Links" (16/24 medium, 16 dp in) and a trailing Create link TextButton (`add_link`,
 * its end 12 dp from the zone's end); in the editor, a back arrow with its glyph on the start edge and the title.
 */
@Composable
internal fun LinksHeader(state: ShareDialogState, readOnly: Boolean, modifier: Modifier = Modifier, onCreate: () -> Unit = state::openNewLink) {
    val editor = state.linkEditor
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = modifier.shareRowEntry().fillMaxWidth().heightIn(min = 40.dp).testTag("share-links-header")) {
        if (editor != null) {
            ShareIconButton(ShareSymbols.ArrowBack, "Back to the links", state::closeLinkEditor, modifier = Modifier.padding(start = 8.dp).testTag("share-editor-back"))
            Text(
                editor.title(state.organizationName),
                style = ShareText.zoneTitle(),
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(start = 4.dp, end = 16.dp).testTag("share-editor-title"),
            )
        } else {
            Text("Links", style = ShareText.zoneTitle(), color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f).padding(horizontal = 16.dp))
            if (!readOnly) {
                TextButton(onClick = onCreate, contentPadding = PaddingValues(start = 12.dp, end = 16.dp), modifier = Modifier.offset(x = 12.dp).testTag("share-create-link")) {
                    Icon(ShareSymbols.AddLink, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Create link", style = ShareText.label())
                }
            }
        }
    }
}

/** The Links zone's list: the error banner, the link rows, "No links yet.", or the read-only line (§1.9). */
@Composable
internal fun LinksList(state: ShareDialogState, response: ShareDialogResponse, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().testTag("share-links-list")) {
        if (!response.canShare) {
            Text(
                "Only people with full access see and manage links",
                style = IdentityText.supporting(),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp).testTag("share-links-readonly"),
            )
            state.publish?.let { PublishedLinksRow(state, it) }
            return@Column
        }
        state.linksError?.let { error ->
            ShareBanner(error, ShareSymbols.Error, ShareBannerTone.Error, modifier = Modifier.padding(bottom = 16.dp).testTag("share-links-error"))
        }
        val shown = orderedLinks(response.links)
        if (shown.isEmpty()) {
            Text("No links yet.", style = IdentityText.supporting(), color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.shareRowEntry().padding(horizontal = 16.dp))
        } else {
            ConnectedList {
                shown.forEachIndexed { index, link -> LinkRow(state, response, link, index, shown.size) }
            }
        }
        // "Published · v2.3", leading to the Publish tab (docs/publish.md §1).
        state.publish?.let { PublishedLinksRow(state, it) }
    }
}

/**
 * The links in the dialog's order (the user, 2026-11-17): every working link first, in the server's order; then the
 * expired and switched-off ones with their status; revoked links never (the admin panel restores them).
 */
internal fun orderedLinks(links: List<LinkSummary>): List<LinkSummary> {
    val shown = links.filter { it.status != LinkStatuses.REVOKED }
    return shown.filter { it.status == LinkStatuses.ACTIVE } + shown.filter { it.status != LinkStatuses.ACTIVE }
}

/** The status tag of a link that doesn't work: "Expired", "Switched off"; null for a working one. */
internal fun linkStatusTag(status: String): String? = when (status) {
    LinkStatuses.EXPIRED -> "Expired"
    LinkStatuses.OFF -> "Switched off"
    else -> null
}

@Composable
private fun LinkRow(state: ShareDialogState, response: ShareDialogResponse, link: LinkSummary, index: Int, count: Int) {
    val organization = response.organizationName
    ShareListRow(
        index = index,
        count = count,
        headline = audienceShort(link.audience, organization),
        supporting = AnnotatedString(
            linkSupport(link, state.titleOf, ::dayMonth, propertyRestrictionText(levelOfWire(linkLevelHere(link)), link.shownPropertyAccess)),
        ),
        // Expired and switched-off links say so (the user, 2026-11-17); they sit below every working link.
        tags = linkStatusTag(link.status)?.let { label -> { ShareTag(label, TagTone.Warning, modifier = Modifier.testTag("share-link-status-${link.linkId}")) } },
        leading = { LeadTile(audienceIcon(link.audience), TileTone.Tertiary) },
        trailing = {
            // Copy link is in the ⋮ (the row's own Copy icon left with the ⋮'s arrival, 2026-12-02: three trailing
            // buttons don't fit the 400 dp Links zone).
            Box {
                LevelButton(levelLabel(linkLevelHere(link)), onClick = { state.openMenu = OpenMenu.Link(link.linkId) }, testTag = "share-link-level-${link.linkId}")
                LinkMenu(state, link)
            }
            // The ⋮ right after the level button (§1.7 "Row menus").
            LinkMoreButton(
                linkId = link.linkId,
                expanded = state.openMenu == OpenMenu.LinkMore(link.linkId),
                onOpen = { state.openMenu = OpenMenu.LinkMore(link.linkId) },
                onDismiss = { state.openMenu = null },
                actions = linkMoreActions(state, link),
                modifier = Modifier.overhangEnd(4.dp),
            )
        },
        onClick = {
            if (link.inherited) {
                state.openWhy(SubjectRef(SubjectKinds.LINK, link.linkId), "Why ${audienceLong(link.audience, organization).lowercase()} ${levelPhrase(linkLevelHere(link))}", inheritedLinkNote(state, link))
            } else {
                state.openLinkSettings(link)
            }
        },
        modifier = Modifier.testTag("share-link-${link.linkId}"),
    )
}

/** "Can edit via Projects · created on Projects by Jan; covers its subpages" (§1.5 inherited link rows). */
private fun inheritedLinkNote(state: ShareDialogState, link: LinkSummary): String {
    val where = link.setOn?.let(state.titleOf) ?: "a parent page"
    return "${levelLabel(link.level)} via $where · created on $where by ${link.createdByName ?: "someone"}; covers its subpages. Change it in the sharing of $where."
}

/**
 * The ⋮ of a link row in the share dialog (§1.7 "Row menus"): an own link's Link settings, Copy link, Reset link and
 * Revoke; an inherited link's Copy link and Open sharing of <page> (it is changed there). Open page is left out: the
 * dialog is the page's own.
 */
internal fun linkMoreActions(state: ShareDialogState, link: LinkSummary): List<LinkMoreAction> {
    val working = link.status == LinkStatuses.ACTIVE
    if (link.inherited) {
        val where = link.setOn?.let(state.titleOf) ?: "a parent page"
        return listOfNotNull(
            LinkMoreAction("Copy link", { state.copyLink(link) }).takeIf { working && !link.excludedHere },
            link.setOn?.let { pageId ->
                LinkMoreAction("Open sharing of $where", {
                    state.openMenu = null
                    state.host.openSharingOf(pageId)
                })
            },
        )
    }
    return listOfNotNull(
        LinkMoreAction("Link settings", { state.openLinkSettings(link) }, testTag = "share-link-settings"),
        LinkMoreAction("Copy link", { state.copyLink(link) }).takeIf { working },
        LinkMoreAction("Reset link", { state.resetLink(link) }, supportingText = RESET_LINK_SUPPORT).takeIf { working },
        LinkMoreAction("Revoke", { state.revokeLink(link) }, danger = true, testTag = "share-link-revoke"),
    )
}

/**
 * A link's level menu (§1.7): only access. An own link's levels; an inherited link's levels here and Exclude / Include
 * again. Link holders are outside the workspace (§1.10): beside the levels, the Properties of the level here; a level
 * pick keeps the menu open. Everything else is in the row's ⋮ ([linkMoreActions]).
 */
@Composable
private fun LinkMenu(state: ShareDialogState, link: LinkSummary) {
    val expanded = state.openMenu == OpenMenu.Link(link.linkId)
    val here = levelOfWire(linkLevelHere(link))
    val levels: HikiMenuScope.() -> Unit = {
        if (link.inherited) {
            val where = link.setOn?.let(state.titleOf) ?: "a parent page"
            group(label = "Set on $where") {
                listOf(AccessLevel.Edit, AccessLevel.Comment, AccessLevel.View).forEach { option ->
                    item(
                        text = levelLabel(option),
                        selected = !link.excludedHere && option == here,
                        onClick = { state.setLinkLevel(link, option.wire(), keepMenuOpen = true) },
                    )
                }
            }
            group {
                if (link.excludedHere) {
                    item(text = "Include again", onClick = { state.setLinkExcluded(link, excluded = false) }, modifier = Modifier.testTag("share-link-include"))
                } else {
                    item(
                        text = "Exclude from this link",
                        supportingText = "Its holders don't see ${state.page.title} or its subpages",
                        danger = true,
                        onClick = { state.setLinkExcluded(link, excluded = true) },
                        modifier = Modifier.testTag("share-link-exclude"),
                    )
                }
            }
        } else {
            group {
                listOf(AccessLevel.Edit, AccessLevel.Comment, AccessLevel.View).forEach { option ->
                    item(
                        text = levelLabel(option),
                        selected = option.wire() == link.level,
                        onClick = { state.setLinkLevel(link, option.wire(), keepMenuOpen = true) },
                        modifier = Modifier.testTag("share-link-menu-${option.wire()}"),
                    )
                }
            }
        }
    }
    HikiPanelMenu(
        expanded = expanded,
        onDismissRequest = { state.openMenu = null },
        main = levels,
        side = propertiesPanel(here, link.shownPropertyAccess) { access -> state.setLinkPropertyAccess(link, access) },
    )
}

// ---------------------------------------------------------------------------------------------------------------
// The link editor (§1.7 "Create link / Link settings")

/** The URL segment (`surfaceContainerHighest`, mono 14 sp, the host and path) with a trailing tonal Copy. */
@Composable
internal fun UrlSegment(url: String, onCopy: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = modifier
            .zoneRow()
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(androidx.compose.foundation.shape.RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHighest)
            .padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp)
            .testTag("share-url"),
    ) {
        Text(url.removePrefix("https://"), style = ShareText.mono(), color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        FilledTonalButton(onClick = onCopy, contentPadding = PaddingValues(start = 12.dp, end = 16.dp), modifier = Modifier.testTag("share-url-copy")) {
            Icon(ShareSymbols.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text("Copy", style = ShareText.label())
        }
    }
}

/** A section of the editor: 24 dp above it unless it is first, a group head, its content. */
@Composable
internal fun EditorSection(title: String?, first: Boolean, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(top = if (first) 0.dp else 24.dp)) {
        if (title != null) GroupHead(title)
        content()
    }
}

/** A switch row of the editor: the whole row toggles it. */
@Composable
internal fun SwitchListRow(index: Int, count: Int, headline: String, checked: Boolean, onChange: (Boolean) -> Unit, supporting: String? = null, enabled: Boolean = true, testTag: String? = null) {
    ShareListRow(
        index = index,
        count = count,
        headline = headline,
        supporting = supporting?.let(::AnnotatedString),
        trailing = { ShareSwitch(checked, onCheckedChange = null, enabled = enabled) },
        // A row that can't change (Properties and formulas, always on) keeps its text; only the switch is disabled.
        onClick = if (enabled) ({ onChange(!checked) }) else null,
        role = Role.Switch,
        modifier = if (testTag != null) Modifier.testTag(testTag) else Modifier,
    )
}

/**
 * The link editor's content (§1.7 steps 1–5): Link (the URL segment), Who can open it, Access, Conditions, Manage. It
 * scrolls in the Links zone (or the full-screen view on phones); its actions are pinned by the caller.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LinkEditorContent(
    state: ShareDialogState,
    editor: LinkEditorState,
    response: ShareDialogResponse?,
    /** False for template links: they have no level (§2 "As a template"). */
    showAccess: Boolean = true,
    audienceTitle: String = "Who can open it",
) {
    val rules = response?.linkRules
    val organization = response?.organizationName
    var first = true
    Column(Modifier.fillMaxWidth().testTag("share-link-editor")) {
        val address = editor.address
        if (address != null) {
            EditorSection("Link", first) { UrlSegment(address, state::copyEditorAddress) }
            first = false
        }
        EditorSection(audienceTitle, first) {
            ConnectedList(Modifier.testTag("share-audiences")) {
                LinkAudiences.all.forEachIndexed { index, audience ->
                    val allowed = rules == null || audience in rules.allowed
                    val selected = editor.audience == audience
                    ShareListRow(
                        index = index,
                        count = LinkAudiences.all.size,
                        headline = audienceShort(audience, organization),
                        supporting = AnnotatedString(if (allowed) audienceDescription(audience, organization, state.serverName) else audienceRefusal(rules?.reasons?.get(audience))),
                        leading = {
                            Icon(
                                if (selected) ShareSymbols.RadioChecked else ShareSymbols.RadioUnchecked,
                                contentDescription = null,
                                tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp),
                            )
                        },
                        trailing = { Icon(audienceIcon(audience), contentDescription = null, modifier = Modifier.size(20.dp)) },
                        onClick = { state.chooseAudience(audience) },
                        enabled = allowed,
                        role = Role.RadioButton,
                        modifier = Modifier.testTag("share-audience-$audience"),
                    )
                }
            }
        }
        first = false
        if (showAccess) EditorSection("Access", first) {
            // Page links (user, 2026-12-02): Link holders, then Properties and Comments as dropdowns like a person's level.
            // Comments map onto the link's level: Can view + Can comment is the level Comment; Can edit includes commenting.
            val properties = state.typeId == null
            val editing = editor.level == WireLevels.EDIT
            val count = if (properties) 3 else 1
            ConnectedList(Modifier.testTag("share-link-access")) {
                ShareListRow(
                    index = 0,
                    count = count,
                    headline = "Link holders",
                    trailing = {
                        ShareButtonGroup(
                            options = listOf(GroupOption(WireLevels.VIEW, "Can view", testTag = "share-link-view"), GroupOption(WireLevels.EDIT, "Can edit", testTag = "share-link-edit")),
                            selected = if (editing) WireLevels.EDIT else WireLevels.VIEW,
                            onSelect = { level -> if (level != WireLevels.VIEW || editing) state.chooseLinkLevel(level) },
                        )
                    },
                )
                if (properties) {
                    // Can edit properties needs Can edit; below it the link reads them at most.
                    val access = editor.propertyAccess.let { if (!editing && it == PropertyAccess.Edit) PropertyAccess.Read else it }
                    ShareListRow(
                        index = 1,
                        count = count,
                        headline = "Properties",
                        trailing = {
                            Box {
                                LevelButton(propertyAccessLabel(access), onClick = { state.openMenu = OpenMenu.LinkProperties }, testTag = "share-link-properties")
                                HikiMenu(expanded = state.openMenu == OpenMenu.LinkProperties, onDismissRequest = { state.openMenu = null }) {
                                    group {
                                        listOf(PropertyAccess.Edit, PropertyAccess.Read, PropertyAccess.Hidden).forEach { option ->
                                            item(
                                                text = propertyAccessLabel(option),
                                                supportingText = if (option == PropertyAccess.Edit && !editing) "Needs Can edit" else null,
                                                selected = option == access,
                                                enabled = option != PropertyAccess.Edit || editing,
                                                onClick = {
                                                    state.openMenu = null
                                                    if (option != access) state.chooseLinkPropertyAccess(option)
                                                },
                                                modifier = Modifier.testTag("share-link-properties-${option.wireName}"),
                                            )
                                        }
                                    }
                                }
                            }
                        },
                    )
                    // Anonymous holders only read comments (comments.md §5); signed-in holders comment at Can comment.
                    val commenting = editor.level != WireLevels.VIEW
                    ShareListRow(
                        index = 2,
                        count = count,
                        headline = "Comments",
                        supporting = when {
                            editing -> AnnotatedString("Included in Can edit")
                            commenting && editor.audience == LinkAudiences.ANYONE -> AnnotatedString("Only holders who are signed in")
                            else -> null
                        },
                        trailing = {
                            Box {
                                LevelButton(
                                    if (commenting) "Can comment" else "Can view",
                                    onClick = if (editing) null else ({ state.openMenu = OpenMenu.LinkComments }),
                                    testTag = "share-link-comments",
                                )
                                HikiMenu(expanded = state.openMenu == OpenMenu.LinkComments, onDismissRequest = { state.openMenu = null }) {
                                    group {
                                        listOf(WireLevels.COMMENT to "Can comment", WireLevels.VIEW to "Can view").forEach { (level, label) ->
                                            item(
                                                text = label,
                                                supportingText = if (level == WireLevels.COMMENT) "Read and comment" else "Read only",
                                                selected = level == editor.level,
                                                onClick = {
                                                    state.openMenu = null
                                                    state.chooseLinkLevel(level)
                                                },
                                                modifier = Modifier.testTag("share-link-comments-$level"),
                                            )
                                        }
                                    }
                                }
                            }
                        },
                    )
                }
            }
        }
        EditorSection("Conditions", first) {
            val anyone = editor.audience == LinkAudiences.ANYONE
            val rows = buildList<@Composable (Int, Int) -> Unit> {
                add { index, count -> SwitchListRow(index, count, "Password", editor.passwordOn, state::togglePassword, testTag = "share-password-switch") }
                if (editor.passwordOn) {
                    add { index, count ->
                        SegmentedTextField(
                            value = editor.password,
                            onValueChange = {
                                editor.password = it
                                editor.passwordError = null
                            },
                            label = "Password",
                            index = index,
                            count = count,
                            error = editor.passwordError,
                            keyboardType = KeyboardType.Password,
                            imeAction = ImeAction.Next,
                            visualTransformation = if (editor.showPassword) androidx.compose.ui.text.input.VisualTransformation.None else PasswordVisualTransformation(),
                            trailing = {
                                ShareIconButton(
                                    if (editor.showPassword) ShareSymbols.VisibilityOff else ShareSymbols.Visibility,
                                    if (editor.showPassword) "Hide password" else "Show password",
                                    { editor.showPassword = !editor.showPassword },
                                    glyph = 20.dp,
                                )
                            },
                            fieldModifier = Modifier.testTag("share-password"),
                        )
                    }
                    add { index, count ->
                        SegmentedTextField(
                            value = editor.repeat,
                            onValueChange = {
                                editor.repeat = it
                                editor.repeatError = null
                            },
                            label = "Repeat password",
                            index = index,
                            count = count,
                            error = editor.repeatError,
                            keyboardType = KeyboardType.Password,
                            onSubmit = state::submitPassword,
                            visualTransformation = if (editor.showPassword) androidx.compose.ui.text.input.VisualTransformation.None else PasswordVisualTransformation(),
                            fieldModifier = Modifier.testTag("share-password-repeat"),
                        )
                    }
                }
                add { index, count ->
                    val until = if (editor.expiresOn) state.expiryOf(editor) else null
                    SwitchListRow(index, count, "Expires", editor.expiresOn, state::toggleExpiry, supporting = until?.let { "On ${dayMonth(it)}" }, testTag = "share-expires-switch")
                }
                if (editor.expiresOn) {
                    add { index, count ->
                        Box(
                            Modifier
                                .zoneRow()
                                .fillMaxWidth()
                                .heightIn(min = 56.dp)
                                .clip(rowShape(index, count))
                                .background(shareRowTone())
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            ShareButtonGroup(
                                options = ExpiryChoice.entries.map { GroupOption(it, it.label, testTag = "share-expiry-${it.name.lowercase()}") },
                                selected = editor.expiry,
                                onSelect = state::chooseExpiry,
                                fullWidth = true,
                            )
                        }
                    }
                }
                if (anyone) {
                    add { index, count -> SwitchListRow(index, count, "Show the title in link previews", editor.showPreview, state::togglePreview, testTag = "share-preview-switch") }
                }
            }
            ConnectedList { rows.forEachIndexed { index, row -> row(index, rows.size) } }
        }
        val existing = editor.existing
        if (existing != null && editor.createdUrl == null && editor.linkId != null) {
            Column(Modifier.fillMaxWidth().padding(top = 24.dp)) {
                ConnectedList {
                    ShareListRow(
                        index = 0,
                        count = 2,
                        headline = "Reset link",
                        supporting = AnnotatedString("The old address stops working. People who aren't signed in need the new one; people who saved the page keep it."),
                        leading = { LeadTile(ShareSymbols.Autorenew) },
                        onClick = { state.resetLink(existing) },
                        modifier = Modifier.testTag("share-editor-reset"),
                    )
                    ShareListRow(
                        index = 1,
                        count = 2,
                        headline = "Revoke link",
                        supporting = AnnotatedString("Stops working at once, for everyone who has it"),
                        leading = { LeadTile(ShareSymbols.LinkOff, TileTone.Error) },
                        onClick = { state.revokeLink(existing) },
                        modifier = Modifier.testTag("share-editor-revoke"),
                    )
                }
                ShareNote(
                    AnnotatedString(listOfNotNull("Created by ${existing.createdByName ?: "someone"}", existing.lastUsedAt?.let { "last used ${agoText(it)}" }).joinToString(" · ")),
                    ShareSymbols.History,
                )
            }
        }
    }
    if (editor.datePickerOpen) {
        val latest = state.latestExpiry()
        val pickerState = rememberDatePickerState(
            initialSelectedDateMillis = editor.expiresAt,
            selectableDates = object : SelectableDates {
                override fun isSelectableDate(utcTimeMillis: Long): Boolean = utcTimeMillis >= kotlin.time.Clock.System.now().toEpochMilliseconds() - 86_400_000L && (latest == null || utcTimeMillis <= latest)
            },
        )
        DatePickerDialog(
            onDismissRequest = { editor.datePickerOpen = false },
            confirmButton = { TextButton(onClick = { pickerState.selectedDateMillis?.let(state::pickExpiryDate) ?: run { editor.datePickerOpen = false } }) { Text("OK") } },
            dismissButton = { TextButton(onClick = { editor.datePickerOpen = false }) { Text("Cancel") } },
        ) { DatePicker(pickerState) }
    }
}

/** The editor's pinned actions (§1.7 "Actions"): Cancel and Create link while creating, Done afterwards, none otherwise. */
@Composable
internal fun LinkEditorActions(state: ShareDialogState, editor: LinkEditorState, modifier: Modifier = Modifier) {
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), verticalAlignment = Alignment.CenterVertically, modifier = modifier.fillMaxWidth().testTag("share-editor-actions")) {
        if (editor.createdUrl != null) {
            FilledTonalButton(onClick = state::closeLinkEditor, modifier = Modifier.testTag("share-editor-done")) { Text("Done", style = ShareText.label()) }
        } else {
            TextButton(onClick = state::closeLinkEditor, contentPadding = PaddingValues(horizontal = 12.dp)) { Text("Cancel", style = ShareText.label()) }
            FilledTonalButton(onClick = state::createLink, modifier = Modifier.testTag("share-editor-create")) { Text("Create link", style = ShareText.label()) }
        }
    }
}

/** Whether the editor has pinned actions (an existing link's settings have none). */
internal fun LinkEditorState.hasActions(): Boolean = creating || createdUrl != null

/** "2 hours ago", "yesterday", "3 days ago" for the Manage note. */
internal fun agoText(epochMillis: Long, now: Long = kotlin.time.Clock.System.now().toEpochMilliseconds()): String {
    val minutes = (now - epochMillis) / 60_000L
    return when {
        minutes < 1 -> "just now"
        minutes < 60 -> if (minutes == 1L) "a minute ago" else "$minutes minutes ago"
        minutes < 24 * 60 -> (minutes / 60).let { if (it == 1L) "an hour ago" else "$it hours ago" }
        minutes < 48 * 60 -> "yesterday"
        else -> "${minutes / (24 * 60)} days ago"
    }
}
