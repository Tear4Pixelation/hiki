package io.hiki.app.sharing

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import io.hiki.app.groups.GroupsPageHead
import io.hiki.app.groups.PageMessage
import io.hiki.app.groups.Section
import io.hiki.app.icons.PublishSymbols
import io.hiki.app.icons.ShareSymbols
import io.hiki.app.identity.IdentityText
import io.hiki.app.publish.PublicSite
import io.hiki.app.publish.PublishScope
import io.hiki.app.publish.defaultAddressLabel
import io.hiki.app.settings.settingAnchor

/*
 * Workspace settings → Sharing → **Public site** (docs/publish.md §11.4, §11.5; reference
 * Protiki/publish/publish-addresses.html, "Workspace settings"): for workspace Admins "Publish the whole workspace" (or
 * the site that does) at the top, one section per address granted to the workspace with its sites, the default
 * address, Offline, and for org Owners and Admins the way to the grant page. A site opens its page, which lists all its
 * pages with their full addresses (searchable, each editable by those who publish it). Nothing here animates but the
 * rows' own hover.
 */

@Composable
fun PublicSitePage(state: PublicSiteState, compact: Boolean) {
    val controller = io.hiki.app.settings.LocalSettingsHost.current?.controller
    LaunchedEffect(state) { state.ensureLoaded() }
    val sites = state.sites
    Column(Modifier.fillMaxWidth().testTag("public-site")) {
        GroupsPageHead(
            title = "Public site",
            subtitle = if (sites == null) state.workspaceName else state.subtitle,
            compact = compact,
            crumb = "Sharing",
            onCrumb = controller?.let { settings -> { settings.back() } },
        )
        val error = state.loadError
        when {
            error != null -> PageMessage(error, Modifier.testTag("public-site-error"), error = true)
            sites == null -> PageMessage("Loading sites…", Modifier.testTag("public-site-loading"))
            else -> {
                var first = true
                if (state.showsWholeWorkspace) {
                    WholeWorkspaceSection(state)
                    first = false
                }
                sites.granted.forEach { address ->
                    AddressSection(state, address.host, state.sitesOn(address.id), note = siteCount(state.sitesOn(address.id).size), first = first, testTag = "public-site-address-${address.id}")
                    first = false
                }
                AddressSection(state, defaultAddressLabel(sites.defaultHost), state.sitesOn(null), note = "The default address", first = first, testTag = "public-site-default")
                val offline = state.offlineSites
                if (offline.isNotEmpty()) {
                    Section(modifier = Modifier.testTag("public-site-offline")) {
                        GroupHead("Offline", trailing = { GroupNote(siteCount(offline.size)) })
                        ConnectedList {
                            offline.forEachIndexed { index, site ->
                                val lost = site.offline ?: return@forEachIndexed
                                ShareListRow(
                                    index, offline.size,
                                    headline = site.title,
                                    tags = { ShareTag("Lost ${lost.host}") },
                                    supporting = AnnotatedString(
                                        "Offline since ${state.dayText(lost.sinceEpochMillis)} · not deleted\n" +
                                            "Last version ${site.liveLabel?.let { "$it · " } ?: ""}${site.publishedAtEpochMillis?.let(state::dayText) ?: ""}".trimEnd(' ', '·'),
                                    ),
                                    leading = { LeadTile(PublishSymbols.PublicOff) },
                                    trailing = { Icon(ShareSymbols.ChevronRight, contentDescription = null, modifier = Modifier.size(20.dp)) },
                                    onClick = { state.openOffline(site) },
                                    tall = true,
                                    modifier = Modifier.testTag("public-site-offline-${site.publicationId}"),
                                )
                            }
                        }
                        ShareNote(AnnotatedString("Its workspace lost the address. Publishers put it back from Share → Publish → Publish again."), ShareSymbols.Info)
                    }
                }
                Spacer(Modifier.height(8.dp))
                ShareNote(
                    AnnotatedString(
                        (if (sites.granted.isNotEmpty()) "To publish at an address, choose it in Share → Publish. Each site gets its own path there."
                        else "Nothing to choose: there’s no address of its own yet.") + " Open a site to see and change its page addresses.",
                    ),
                    ShareSymbols.Info,
                )
                if (state.organizationAddressesUrl != null) {
                    val ungranted = state.ungrantedAddressText
                    Section {
                        ConnectedList {
                            ShareListRow(
                                0, 1,
                                headline = "Manage addresses",
                                // Addresses nobody has yet are named here, so an Owner knows to grant them (2026-12-22).
                                supporting = AnnotatedString(if (ungranted != null) "$ungranted\n$MANAGE_ADDRESSES_SUPPORT" else MANAGE_ADDRESSES_SUPPORT),
                                leading = { PlaceAvatar(state.organizationName ?: "Organization", organization = true) },
                                trailing = { Icon(ShareSymbols.OpenInNew, contentDescription = null, modifier = Modifier.size(20.dp)) },
                                onClick = state::openOrganizationAddresses,
                                tall = true,
                                modifier = Modifier.testTag("public-site-manage-addresses"),
                            )
                        }
                    }
                }
            }
        }
    }
}

private fun siteCount(count: Int): String = if (count == 1) "1 site" else "$count sites"

/** A group head's note (the reference's `.ghead .note`): the same 14/20 in `onSurfaceVariant`, at the end. */
@Composable
private fun GroupNote(text: String) {
    Text(text, style = IdentityText.supporting(), color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** Workspace Admins: "Publish the whole workspace" (§11.4), or once published that site, opening its Publish view. */
@Composable
private fun WholeWorkspaceSection(state: PublicSiteState) {
    val whole = state.wholeWorkspaceSite
    Section(first = true, modifier = Modifier.testTag("public-site-whole")) {
        GroupHead("Whole workspace")
        ConnectedList {
            if (whole != null && whole.published) {
                ShareListRow(
                    0, 1,
                    headline = whole.title,
                    tags = { ShareTag("Whole workspace") },
                    supporting = addressMarked("`${whole.url}`\n${state.versionText(whole)}"),
                    leading = { LeadTile(PublishSymbols.SelectAll, TileTone.Tertiary) },
                    trailing = { Icon(ShareSymbols.ChevronRight, contentDescription = null, modifier = Modifier.size(20.dp)) },
                    onClick = state::publishWholeWorkspace,
                    tall = true,
                    modifier = Modifier.testTag("public-site-whole-row"),
                )
            } else {
                ShareListRow(
                    0, 1,
                    headline = "Publish the whole workspace",
                    supporting = addressMarked("Every page of ${state.workspaceName} as one site, starting on `${state.startingAddress}`"),
                    leading = { LeadTile(PublishSymbols.SelectAll) },
                    trailing = { Icon(ShareSymbols.ChevronRight, contentDescription = null, modifier = Modifier.size(20.dp)) },
                    onClick = state::publishWholeWorkspace,
                    tall = true,
                    modifier = Modifier.settingAnchor(io.hiki.app.settings.SettingIds.WORKSPACE_PUBLISH_WHOLE).testTag("public-site-whole-row"),
                )
            }
        }
    }
}

/** One address's section: its sites, or "Nothing published here yet". */
@Composable
private fun AddressSection(state: PublicSiteState, title: String, sites: List<PublicSite>, note: String, first: Boolean, testTag: String) {
    Section(first = first, modifier = Modifier.testTag(testTag)) {
        GroupHead(title, trailing = { GroupNote(note) })
        ConnectedList {
            if (sites.isEmpty()) {
                ShareListRow(
                    0, 1,
                    headline = "Nothing published here yet",
                    supporting = AnnotatedString("Choose it in Share → Publish."),
                    leading = { LeadTile(PublishSymbols.PublicOff) },
                    tall = true,
                    modifier = Modifier.testTag("$testTag-empty"),
                )
            } else {
                sites.forEachIndexed { index, site -> SiteRow(state, site, index, sites.size) }
            }
        }
    }
}

/** A site as everyone sees it: its title, its full address and the version or date spelled out. */
@Composable
private fun SiteRow(state: PublicSiteState, site: PublicSite, index: Int, count: Int) {
    val whole = site.scope == PublishScope.Workspace
    ShareListRow(
        index, count,
        headline = site.title,
        tags = if (whole) ({ ShareTag("Whole workspace") }) else null,
        supporting = addressMarked("`${site.url}`\n${state.versionText(site)}"),
        leading = { LeadTile(if (whole) PublishSymbols.SelectAll else ShareSymbols.Public, TileTone.Tertiary) },
        trailing = { Icon(ShareSymbols.ChevronRight, contentDescription = null, modifier = Modifier.size(20.dp)) },
        onClick = { state.openSite(site) },
        tall = true,
        modifier = Modifier.testTag("public-site-site-${site.publicationId}"),
    )
}

/**
 * A site's page under Public site: its title, full address and version, the search field, and every page with its
 * address (the one place where all page addresses are managed). Can edit reads them.
 */
@Composable
fun PublicSitePagesPage(state: PublicSiteState, publicationId: String, compact: Boolean) {
    val controller = io.hiki.app.settings.LocalSettingsHost.current?.controller
    LaunchedEffect(state, publicationId) {
        state.ensureLoaded()
        state.loadPages(publicationId)
    }
    val site = state.site(publicationId)
    val pages = state.pageAddresses.pages?.takeIf { it.publicationId == publicationId }
    Column(Modifier.fillMaxWidth().testTag("public-site-pages")) {
        GroupsPageHead(
            title = site?.title ?: "Site",
            subtitle = site?.let { "${it.url} · ${state.versionText(it)}" },
            compact = compact,
            crumb = "Public site",
            onCrumb = controller?.let { settings -> { settings.back() } },
        )
        if (site == null || pages == null) {
            PageMessage(if (state.loadError != null) state.loadError ?: "" else "Loading pages…", Modifier.testTag("public-site-pages-loading"), error = state.loadError != null)
            return@Column
        }
        LinksSearchField(state.query, { state.query = it }, "Search pages", testTag = "public-site-pages-search")
        val matches = state.matchingPages()
        Section {
            GroupHead(if (pages.pages.size == 1) "1 page" else "${pages.pages.size} pages")
            if (matches.isEmpty()) {
                PageMessage("No page matches “${state.query.trim()}”.", Modifier.testTag("public-site-pages-no-match"))
            } else {
                ConnectedList(Modifier.testTag("public-site-pages-list")) {
                    matches.forEachIndexed { index, page -> PageAddressRow(state.pageAddresses, page, site.siteBase, live = site.published, index = index, count = matches.size, scheme = site.scheme) }
                }
            }
            ShareNote(AnnotatedString("Page addresses sit right below the site and stay when a page moves. When two pages share a title, the later one goes under its parent’s address."), ShareSymbols.Info)
            if (!pages.editable) ShareNote(AnnotatedString("Only people who publish this site change its page addresses."), ShareSymbols.Lock, modifier = Modifier.testTag("public-site-pages-read-only"))
        }
        if (state.mayUnpublish(site)) {
            Section {
                ConnectedList {
                    ShareListRow(
                        0, 1,
                        headline = "Unpublish site",
                        supporting = AnnotatedString("Readers lose it at once. Its versions are kept, so you can publish it again."),
                        leading = { LeadTile(io.hiki.app.icons.PublishSymbols.PublicOff) },
                        contentColor = androidx.compose.material3.MaterialTheme.colorScheme.error,
                        onClick = { state.askUnpublish(site) },
                        tall = true,
                        modifier = Modifier.testTag("public-site-unpublish"),
                    )
                }
            }
        }
    }
    val unpublishing = state.unpublishing
    if (unpublishing != null) {
        ShareSmallDialogFrame(
            title = "Unpublish ${unpublishing.title}?",
            onDismiss = state::cancelUnpublish,
            testTag = "public-site-unpublish-dialog",
            actions = {
                DialogTextButton("Cancel", state::cancelUnpublish)
                ConfirmButton("Unpublish", state::confirmUnpublish, destructive = true, modifier = Modifier.testTag("public-site-unpublish-confirm"))
            },
        ) {
            DialogLede("**${unpublishing.siteBase}** stops working at once, and so do the addresses of older versions. Versions are kept, so you can publish again later.")
        }
    }
}
