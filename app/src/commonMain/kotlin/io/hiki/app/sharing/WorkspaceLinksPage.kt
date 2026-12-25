package io.hiki.app.sharing

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.hiki.app.groups.GroupsPageHead
import io.hiki.app.groups.PageMessage
import io.hiki.app.groups.Section
import io.hiki.app.icons.ShareSymbols
import io.hiki.app.identity.IdentityText
import io.hiki.app.ui.menu.HikiPanelMenu
import io.hiki.core.access.AccessLevel
import io.hiki.core.accounts.LinkStatuses
import io.hiki.core.accounts.LinkSummary
import io.hiki.core.accounts.LinkTargetKinds
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first

/**
 * Workspace settings → Sharing → **Share links** (ui-share.md §7): the page head with the "Sharing ›" crumb, the
 * search field, "Your links" then (Admins) one section per person, and the collapsed Revoked section. Nothing on it
 * animates but the rows' own hover and the Revoked chevron.
 */
@Composable
fun WorkspaceLinksPage(state: WorkspaceLinksState, compact: Boolean, onBack: () -> Unit) {
    LaunchedEffect(state) { state.ensureLoaded() }
    val response = state.response
    val plan = state.plan()
    val subtitle = when {
        response == null -> state.workspaceName
        response.seesAll -> "${state.workspaceName} · ${linkCount(plan.total)}, ${plan.ownTotal} yours"
        else -> "${state.workspaceName} · the links you created"
    }
    Column(Modifier.fillMaxWidth().testTag("workspace-links")) {
        GroupsPageHead(title = "Share links", subtitle = subtitle, compact = compact, crumb = "Sharing", onCrumb = onBack)
        val error = state.loadError
        when {
            error != null -> PageMessage(error, Modifier.testTag("workspace-links-error"), error = true)
            response == null -> PageMessage("Loading links…", Modifier.testTag("workspace-links-loading"))
            response.links.isEmpty() -> WorkspaceLinksEmpty(state, response.seesAll)
            else -> {
                LinksSearchField(state.query, { state.query = it }, if (response.seesAll) "Search pages and people" else "Search pages")
                if (plan.sections.isEmpty() && plan.revoked.isEmpty()) {
                    PageMessage("No links match “${state.query.trim()}”.", Modifier.padding(top = 16.dp).testTag("workspace-links-no-match"))
                }
                plan.sections.forEach { section ->
                    Section(modifier = Modifier.testTag(if (section.own) "workspace-links-own" else "workspace-links-by-${section.creatorId}")) {
                        GroupHead("${section.name} · ${section.links.size}")
                        ConnectedList {
                            section.links.forEachIndexed { index, link -> WorkspaceLinkRow(state, link, index, section.links.size) }
                        }
                    }
                }
                if (plan.revoked.isNotEmpty()) RevokedSection(state, plan.revoked)
            }
        }
    }
}

private fun linkCount(count: Int): String = if (count == 1) "1 link" else "$count links"

/** The search field: 48 dp, full corners, `surfaceContainerHighest`, as Settings' own search. */
@Composable
internal fun LinksSearchField(query: String, onQuery: (String) -> Unit, placeholder: String, testTag: String = "workspace-links-search", fieldModifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(colors.surfaceContainerHighest)
            .padding(start = 16.dp, end = 4.dp)
            .testTag(testTag),
    ) {
        Icon(ShareSymbols.Search, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(24.dp))
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (query.isEmpty()) Text(placeholder, style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant, maxLines = 1)
            BasicTextField(
                value = query,
                onValueChange = onQuery,
                singleLine = true,
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = colors.onSurface),
                cursorBrush = SolidColor(colors.primary),
                modifier = fieldModifier.fillMaxWidth().testTag("$testTag-field"),
            )
        }
        if (query.isNotEmpty()) ShareIconButton(ShareSymbols.Close, "Clear", { onQuery("") })
    }
}

/** "Anyone with the link · Password · Until 15 December · Used 2 hours ago" (the creator is the section's). */
internal fun workspaceLinkSupport(link: LinkSummary, organizationName: String?, now: Long = kotlin.time.Clock.System.now().toEpochMilliseconds()): String {
    val parts = mutableListOf(audienceShort(link.audience, organizationName))
    if (link.target.kind == LinkTargetKinds.TYPE_PAGES) parts += "Opens as a table"
    if (link.hasPassword) parts += "Password"
    when {
        link.status == LinkStatuses.REVOKED -> link.revokedAt?.let { parts += "Revoked ${dayMonth(it)}" }
        link.status == LinkStatuses.EXPIRED -> link.expiresAt?.let { parts += "Expired ${dayMonth(it)}" }
        else -> link.expiresAt?.let { parts += "Until ${dayMonth(it)}" }
    }
    if (link.status != LinkStatuses.REVOKED) parts += link.lastUsedAt?.let { "Used ${agoText(it, now)}" } ?: "Never used"
    if (!link.mayManage) parts.add(0, "Read-only: you no longer have full access")
    return parts.joinToString(" · ")
}

/** The headline: the page's title or the type's name; a page the caller can't open any more says so. */
private fun workspaceLinkHeadline(link: LinkSummary): String = link.targetTitle ?: if (link.target.kind == LinkTargetKinds.PAGE) "A page you can’t open" else "A type you can’t see"

/**
 * One link: the audience tile, the target's title (with Template or Type), the support line, then the level button
 * (levels and Properties) and the ⋮ with Copy link and the rest (§1.7 "Row menus"). A read-only link keeps its level as text; a template
 * link has no level.
 */
@Composable
private fun WorkspaceLinkRow(state: WorkspaceLinksState, link: LinkSummary, index: Int, count: Int) {
    val kindTag = when (link.target.kind) {
        LinkTargetKinds.TYPE_TEMPLATE -> "Template"
        LinkTargetKinds.TYPE_PAGES -> "Type"
        else -> null
    }
    val statusTag = linkStatusTag(link.status)
    ShareListRow(
        index = index,
        count = count,
        headline = workspaceLinkHeadline(link),
        supporting = AnnotatedString(workspaceLinkSupport(link, state.organizationName)),
        tags = if (kindTag != null || statusTag != null) ({
            if (kindTag != null) ShareTag(kindTag)
            if (statusTag != null) ShareTag(statusTag, TagTone.Warning, modifier = Modifier.testTag("workspace-link-status-${link.linkId}"))
        }) else null,
        leading = { LeadTile(audienceIcon(link.audience), TileTone.Tertiary) },
        trailing = {
            if (link.target.kind != LinkTargetKinds.TYPE_TEMPLATE) {
                Box {
                    LevelButton(
                        levelLabel(link.level),
                        onClick = if (link.mayManage) ({ state.openMenu = WorkspaceLinksMenu.Level(link.linkId) }) else null,
                        testTag = "workspace-link-level-${link.linkId}",
                    )
                    if (link.mayManage) WorkspaceLinkLevelMenu(state, link)
                }
            }
            LinkMoreButton(
                linkId = link.linkId,
                expanded = state.openMenu == WorkspaceLinksMenu.More(link.linkId),
                onOpen = { state.openMenu = WorkspaceLinksMenu.More(link.linkId) },
                onDismiss = { state.openMenu = null },
                actions = state.moreActions(link),
                modifier = Modifier.overhangEnd(4.dp),
            )
        },
        onClick = if (link.mayManage) ({ state.openSettings(link) }) else null,
        tall = true,
        // Phones: the level and the ⋮ go under the text when the row is too narrow for both.
        wrapTrailing = true,
        modifier = Modifier.testTag("workspace-link-${link.linkId}"),
    )
}

/** The level menu: only the levels, with the Properties panel beside them (the share dialog's own-link menu, §1.10). */
@Composable
private fun WorkspaceLinkLevelMenu(state: WorkspaceLinksState, link: LinkSummary) {
    val level = levelOfWire(link.level)
    HikiPanelMenu(
        expanded = state.openMenu == WorkspaceLinksMenu.Level(link.linkId),
        onDismissRequest = { state.openMenu = null },
        main = {
            group {
                listOf(AccessLevel.Edit, AccessLevel.Comment, AccessLevel.View).forEach { option ->
                    item(
                        text = levelLabel(option),
                        selected = option.wire() == link.level,
                        onClick = { state.setLevel(link, option.wire()) },
                        modifier = Modifier.testTag("workspace-link-menu-${option.wire()}"),
                    )
                }
            }
        },
        side = if (link.target.kind == LinkTargetKinds.PAGE) propertiesPanel(level, link.shownPropertyAccess) { access -> state.setPropertyAccess(link, access) } else null,
    )
}

/** "Revoked · 2" with a chevron; open, the revoked links (kept 30 days) with Restore. */
@Composable
private fun RevokedSection(state: WorkspaceLinksState, revoked: List<LinkSummary>) {
    Section(modifier = Modifier.testTag("workspace-links-revoked")) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 40.dp)
                .clip(RoundedCornerShape(20.dp))
                .clickable(role = Role.Button) { state.revokedExpanded = !state.revokedExpanded }
                .padding(start = 16.dp, end = 8.dp)
                .testTag("workspace-links-revoked-head"),
        ) {
            Text("Revoked · ${revoked.size}", style = IdentityText.groupHeader(), color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
            Icon(
                io.hiki.app.icons.PropertySymbols.ExpandMore,
                contentDescription = if (state.revokedExpanded) "Hide revoked links" else "Show revoked links",
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(24.dp).rotate(if (state.revokedExpanded) 180f else 0f),
            )
        }
        if (state.revokedExpanded) {
            Spacer(Modifier.height(6.dp))
            ConnectedList {
                revoked.forEachIndexed { index, link ->
                    val creator = if (state.isOwn(link)) null else link.createdByName
                    ShareListRow(
                        index = index,
                        count = revoked.size,
                        headline = workspaceLinkHeadline(link),
                        supporting = AnnotatedString(listOfNotNull(workspaceLinkSupport(link, state.organizationName), creator?.let { "by $it" }).joinToString(" · ")),
                        leading = { LeadTile(audienceIcon(link.audience), TileTone.Tertiary) },
                        trailing = if (link.mayManage) ({
                            TextButton(onClick = { state.restoreLink(link) }, modifier = Modifier.testTag("workspace-link-restore-${link.linkId}")) { Text("Restore", style = ShareText.label()) }
                        }) else null,
                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
                        tall = true,
                        modifier = Modifier.testTag("workspace-link-${link.linkId}"),
                    )
                }
            }
            InfoNote("Revoked links stop working at once. Restore brings the same address back; after 30 days they’re gone.")
        }
    }
}

@Composable
private fun InfoNote(text: String) = ShareNote(AnnotatedString(text), ShareSymbols.Info, Modifier.padding(top = 8.dp))

/** No links yet: a 64 dp tile, a title and what to do. */
@Composable
private fun WorkspaceLinksEmpty(state: WorkspaceLinksState, seesAll: Boolean) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).testTag("workspace-links-empty")) {
        LeadTile(ShareSymbols.Link, size = 64.dp, corner = 20.dp)
        Spacer(Modifier.height(24.dp))
        Text("No links yet", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface)
        Spacer(Modifier.height(8.dp))
        Text(
            if (seesAll) "Nobody has shared a page of ${state.workspaceName} with a link yet. Links people create in a page’s Share → Links show up here."
            else "You haven’t created any links in ${state.workspaceName}. Create one from a page’s Share → Links; it shows up here.",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * Link settings (§7): the share dialog's link editor for the chosen link, in a 560 dp dialog over Settings (phones:
 * full screen with a back arrow). It opens the editor once the link's page (or type) has loaded and closes with Done,
 * the back arrow, Escape via Settings' back, or a revoke in the editor.
 */
@Composable
fun WorkspaceLinksDialogHost(state: WorkspaceLinksState, compact: Boolean) {
    val share = state.settings ?: return
    val link = state.settingsLink ?: return
    LaunchedEffect(share) {
        val loaded = snapshotFlow { share.response }.filterNotNull().first()
        val current = (loaded.links + share.typeResponse?.templateLinks.orEmpty()).firstOrNull { it.linkId == link.linkId } ?: link
        share.openLinkSettings(current)
        // Revoke in the editor closes it: the dialog follows.
        snapshotFlow { share.linkEditor }.filterNotNull().first()
        snapshotFlow { share.linkEditor }.first { it == null }
        state.closeSettings()
    }
    val editor = share.linkEditor
    val template = link.target.kind == LinkTargetKinds.TYPE_TEMPLATE
    val title = link.targetTitle ?: "Link settings"
    val content: @Composable () -> Unit = {
        if (editor == null) {
            PageMessage("Loading…", Modifier.testTag("workspace-link-settings-loading"))
        } else {
            LinkEditorContent(share, editor, share.response, showAccess = !template, audienceTitle = if (template) "Who can import" else "Who can open it")
        }
    }
    if (compact) {
        Column(
            Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.surface)
                .semantics { paneTitle = title }
                .testTag("workspace-link-settings"),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 4.dp)) {
                ShareIconButton(ShareSymbols.ArrowBack, "Back", state::closeSettings, size = 48.dp, modifier = Modifier.testTag("workspace-link-settings-back"))
                Text(title, style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(start = 4.dp))
            }
            Spacer(Modifier.height(16.dp))
            Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 24.dp)) {
                androidx.compose.runtime.CompositionLocalProvider(LocalShareRowTone provides MaterialTheme.colorScheme.surfaceContainer) { content() }
            }
        }
    } else {
        ShareSmallDialogFrame(
            title = title,
            onDismiss = state::closeSettings,
            wide = true,
            testTag = "workspace-link-settings",
            actions = { ConfirmButton("Done", state::closeSettings, modifier = Modifier.testTag("workspace-link-settings-done")) },
        ) { content() }
    }
    ShareSmallDialogHost(share)
}
