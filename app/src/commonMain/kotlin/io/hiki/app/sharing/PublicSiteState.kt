package io.hiki.app.sharing

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.hiki.app.publish.PageAddress
import io.hiki.app.publish.PublicSite
import io.hiki.app.publish.PublicSites
import io.hiki.app.publish.PublishBackend
import io.hiki.app.publish.PublishScope
import io.hiki.app.publish.defaultAddressLabel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/*
 * Workspace settings → Sharing → Public site (docs/publish.md §11.4, §11.5; reference
 * Protiki/publish/publish-addresses.html, "Workspace settings"): the workspace's sites by address, "Publish the whole
 * workspace" for workspace Admins, the Offline section, and a site's page listing all its pages with their addresses.
 * No Compose UI here, so jvmTest drives it directly.
 */

/** "Manage addresses"'s supporting line: where the browser lands (the organization's Settings, its Addresses group). */
const val MANAGE_ADDRESSES_SUPPORT: String = "Organization settings → Addresses, in your browser"

/** How the share dialog opens from Public site: on the Publish tab, or there with the whole workspace chosen. */
enum class SharePublishStart { Publish, WholeWorkspace }

/** What Public site needs from Settings and the app around it. */
interface PublicSiteHost {
    suspend fun showSnackbar(message: String, actionLabel: String? = null): Boolean

    /** Opens a site's page (its pages and their addresses). */
    fun openSite(publicationId: String)

    /** Opens an address in the browser (a site's live address). */
    fun openAddress(address: String) {}

    /** Leaves Settings for Share → Publish: of [pageId], or the whole workspace (§11.4). */
    fun openPublishing(pageId: String?, wholeWorkspace: Boolean) {}

    /**
     * The organization's Settings › Addresses in the browser (`/admin/publishing/addresses`, which lands there), for org
     * Owners and Admins; null: the row isn't shown.
     */
    val organizationAddressesUrl: String? get() = null

    fun openOrganizationAddresses() {}
}

/** Public site's state for the open workspace on [backend]. Call [ensureLoaded] when the page is shown. */
class PublicSiteState(
    val backend: PublishBackend,
    private val scope: CoroutineScope,
    val workspaceName: String,
    val organizationName: String?,
    private val host: PublicSiteHost,
    private val now: () -> Long = { kotlin.time.Clock.System.now().toEpochMilliseconds() },
) {
    var sites: PublicSites? by mutableStateOf(null)
        private set
    var loadError: String? by mutableStateOf(null)
        private set

    /** A site's page: its search field. */
    var query: String by mutableStateOf("")

    /** The open site's pages and the page address being edited. */
    val pageAddresses = PageAddressEditor(backend, scope) { message -> host.showSnackbar(message) }

    private var started = false

    fun ensureLoaded() {
        if (started) return
        started = true
        scope.launch { reload() }
    }

    suspend fun reload() {
        when (val call = backend.publicSites()) {
            is ShareCall.Ok -> {
                sites = call.value
                loadError = null
            }
            else -> if (sites == null) loadError = call.failureText() ?: "Can't load the sites right now"
        }
    }

    fun site(publicationId: String): PublicSite? = sites?.sites?.firstOrNull { it.publicationId == publicationId }

    /** The sites on [addressId] (null: `/p/`) that readers see now. */
    fun sitesOn(addressId: String?): List<PublicSite> = sites?.sites.orEmpty().filter { it.published && it.addressId == addressId && it.offline == null }

    /** Sites that went offline because the workspace lost their address (§11.6). */
    val offlineSites: List<PublicSite> get() = sites?.sites.orEmpty().filter { it.offline != null && !it.published }

    /** The whole-workspace site, if there is one (published or not). */
    val wholeWorkspaceSite: PublicSite? get() = sites?.sites?.firstOrNull { it.scope == PublishScope.Workspace }

    /** "Publish the whole workspace" shows for workspace Admins (§11.4). */
    val showsWholeWorkspace: Boolean get() = sites?.workspaceAdmin == true

    /** Where a new site starts (§11.8.6): `docs.onticlabs.io`, or `hronopik.de/p/`. */
    val startingAddress: String
        get() {
            val loaded = sites ?: return ""
            return loaded.granted.firstOrNull { it.id == loaded.lastUsedAddressId }?.host ?: defaultAddressLabel(loaded.defaultHost)
        }

    /** The page's subtitle (§11.5). */
    val subtitle: String
        get() {
            val organization = organizationName?.let { "$it’s" } ?: "The organization’s"
            val loaded = sites
            return if (loaded != null && loaded.granted.isNotEmpty()) "Where $workspaceName publishes its sites. $organization Owners and Admins grant the addresses."
            else "$workspaceName publishes at ${defaultAddressLabel(loaded?.defaultHost.orEmpty())}. $organization Owners and Admins can grant it an address of its own."
        }

    /** "Version 4.1 · published 9 December", "Published 12 December" (spelled out, §11.5). */
    fun versionText(site: PublicSite): String {
        val day = site.publishedAtEpochMillis?.let { dayText(it) }
        return when {
            site.liveLabel != null && day != null -> "Version ${site.liveLabel.removePrefix("v")} · published $day"
            site.liveLabel != null -> "Version ${site.liveLabel.removePrefix("v")}"
            day != null -> "Published $day"
            else -> "Published"
        }
    }

    /** "9 December" (the app's day-and-month text, as Share links). */
    fun dayText(epochMillis: Long): String = dayMonth(epochMillis)

    /** A row's click: the site's page with all its page addresses. */
    fun openSite(site: PublicSite) {
        query = ""
        if (pageAddresses.pages?.publicationId != site.publicationId) pageAddresses.clear()
        host.openSite(site.publicationId)
    }

    /** Loads a site's pages for its page (once per site). */
    suspend fun loadPages(publicationId: String) {
        if (pageAddresses.pages?.publicationId == publicationId) return
        pageAddresses.load(publicationId)
    }

    /** The open site's pages matching the search (title or address). */
    fun matchingPages(): List<PageAddress> {
        val pages = pageAddresses.pages?.pages.orEmpty()
        val words = query.trim().lowercase()
        if (words.isEmpty()) return pages
        return pages.filter { it.title.lowercase().contains(words) || it.path.contains(words) }
    }

    /** "Publish the whole workspace", or the published whole-workspace site: Share → Publish of the workspace. */
    fun publishWholeWorkspace() = host.openPublishing(pageId = null, wholeWorkspace = true)

    /** An offline site's row: its Share → Publish, where Publish again puts it back (§11.6). */
    fun openOffline(site: PublicSite) {
        if (site.rootPageId == null) host.openPublishing(null, wholeWorkspace = true) else host.openPublishing(site.rootPageId, wholeWorkspace = false)
    }

    fun openLive(site: PublicSite) = host.openAddress(site.url)

    /** The site whose "Unpublish site?" confirmation is open. */
    var unpublishing: PublicSite? by mutableStateOf(null)
        private set

    /**
     * A site's page offers "Unpublish site" (2026-12-22) to whoever manages the site (Full on its root page, a workspace
     * Admin for a whole-workspace site: the pages' [io.hiki.app.publish.SitePages.editable]) while readers see it.
     */
    fun mayUnpublish(site: PublicSite): Boolean =
        site.published && pageAddresses.pages?.publicationId == site.publicationId && pageAddresses.pages?.editable == true

    fun askUnpublish(site: PublicSite) {
        if (mayUnpublish(site)) unpublishing = site
    }

    fun cancelUnpublish() {
        unpublishing = null
    }

    /** The confirmation's Unpublish: as the Publish tab's (versions kept; publishing again puts it back). */
    fun confirmUnpublish() {
        val site = unpublishing ?: return
        unpublishing = null
        scope.launch {
            val call = backend.unpublish(site.publicationId)
            if (call !is ShareCall.Ok) {
                host.showSnackbar(call.failureText() ?: "")
                return@launch
            }
            reload()
            host.showSnackbar("Unpublished")
        }
    }

    /** Ready addresses nobody has yet, for the organization's Owners and Admins (with "Manage addresses" to grant them). */
    val ungrantedAddressText: String?
        get() {
            val ungranted = sites?.ungranted.orEmpty()
            if (ungranted.isEmpty() || organizationAddressesUrl == null) return null
            val hosts = ungranted.joinToString(", ") { it.host }
            return if (ungranted.size == 1) "$hosts isn’t granted to a workspace yet" else "$hosts aren’t granted to a workspace yet"
        }

    val organizationAddressesUrl: String? get() = host.organizationAddressesUrl

    fun openOrganizationAddresses() = host.openOrganizationAddresses()
}
