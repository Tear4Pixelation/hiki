package io.hiki.app.publish

import io.hiki.app.sharing.ShareCall
import io.hiki.core.publish.AddressStates

/*
 * TEMPORARY (until HttpPublishBackend lands): an in-memory [PublishBackend] for the Publish tab's tests, previews and
 * the debug share stub. It keeps one site per root page, its versions and a canned change list (the mockup's
 * `Protiki/publish/publish.html`: "Hiki docs", v2.3 live, 12 changes since). Remove with the debug share stub.
 */

/** TEMPORARY: the in-memory publish API of one workspace. */
class StubPublishBackend(
    override val workspaceId: String = "w-stub",
    /** The caller's role on every page. */
    var role: PublishRole = PublishRole.Admin,
    var availability: PublishAvailability = PublishAvailability.Available,
    /** Seeds the mockup's site (v2.3 live, three older versions, seven changed pages) on the first page asked about. */
    private val seedPublished: Boolean = true,
    private val host: String = "hronopik.de",
    private val now: () -> Long = { kotlin.time.Clock.System.now().toEpochMilliseconds() },
    /** Pages in the subtree of a page (for the scope counts); the mockup's docs tree has 8. */
    private val subtreePages: Int = 8,
    private val workspacePages: Int = 23,
    /**
     * Seeds the custom-addresses mockup (Protiki/publish/publish-addresses.html, §11): `docs.onticlabs.io` granted to
     * this workspace and last used here, with API reference at its bare host, Changelog and SDK guide; the
     * organization's other addresses; an offline site. Off: no address is granted and the tab is as before.
     */
    private val customAddresses: Boolean = false,
    /** The scheme of `/p/` (the server's public origin): `http` as on a test server. */
    private val scheme: String = "https",
    /** The server's public origin (`http://localhost:18760`: custom addresses on http with that port). */
    private val publicOrigin: String = "",
    /** The organization's Settings › Addresses for an Owner or Admin (null: the caller isn't one). */
    private val organizationAddressesUrl: String? = null,
) : PublishBackend {
    private class Site(var publication: Publication, val versions: MutableList<PublishedVersion>, var changes: List<PageChange>)

    private val sites = mutableMapOf<String, Site>()
    private val deleted = mutableMapOf<String, Pair<Int, PublishedVersion>>()
    private var counter = 0

    /** Pages inside another page's site: page id → root page id. */
    val coveredPages = mutableMapOf<String, Pair<String, String>>()

    /** Slugs another site has (answers `taken`). */
    val takenSlugs = mutableSetOf("hiki", "docs", "admin")

    /** Every call's name, for tests. */
    val calls = mutableListOf<String>()

    /** The preflight answer per scope (default: the mockup's docs tree). */
    var preflightOf: (PublishScope) -> PublishPreflight = { scope -> defaultPreflight(scope) }

    /** Makes the next call answer this instead (then clears it). */
    var nextFailure: ShareCall<Nothing>? = null

    private fun <Value> answer(name: String, value: () -> ShareCall<Value>): ShareCall<Value> {
        calls += name
        nextFailure?.let { failure ->
            nextFailure = null
            return failure
        }
        return value()
    }

    private fun address(slug: String, label: String? = null): String =
        "$scheme://$host/p/$slug" + (label?.let { "/v/${it.removePrefix("v")}" } ?: "")

    private fun siteOf(pageId: String): Site? {
        sites[pageId]?.let { return it }
        if (!seedPublished || sites.isNotEmpty() || pageId in coveredPages) return null
        return seed(pageId).also { sites[pageId] = it }
    }

    private fun seed(pageId: String): Site {
        val day = 86_400_000L
        val hour = 3_600_000L
        val nowMillis = now()
        val slug = "hiki-docs"
        fun version(label: String, daysAgo: Long, by: String, note: String, pages: Int, bytes: Long) =
            PublishedVersion("ver-$label", label, note, by, nowMillis - daysAgo * day, pages, address(slug, label), bytes)
        val versions = mutableListOf(
            version("v2.3", 3, "Jan", "Sharing and links", 8, 1_240_000),
            version("v2.2", 24, "Mira", "Databases and views", 7, 310_000),
            version("v2.1", 45, "Jan", "Search and the command palette", 7, 280_000),
            version("v1.0", 87, "Jan", "First public docs", 5, 820_000),
        )
        versions[0] = versions[0].copy(address = address(slug))
        val changes = listOf(
            PageChange("p-install", "Installation", ChangeKind.Edited, 3, null, "Mira", nowMillis - 2 * hour),
            PageChange("p-sync", "Sync and offline", ChangeKind.New, 1, null, "Jan", nowMillis - day),
            PageChange("p-keys", "Keyboard shortcuts", ChangeKind.Renamed, 2, "Shortcuts", "Lea", nowMillis - 4 * hour),
            PageChange("p-start", "Getting started", ChangeKind.Edited, 2, null, "Jan", nowMillis - day),
            PageChange("p-sharing", "Sharing", ChangeKind.Edited, 1, null, "Mira", nowMillis - 3 * hour),
            PageChange("p-faq", "FAQ", ChangeKind.Edited, 2, null, "Tomás", nowMillis - 5 * hour),
            PageChange("p-legacy", "Legacy import", ChangeKind.Trashed, 1, null, "Jan", nowMillis - day),
        )
        val publication = Publication(
            id = "pub-${pageId}",
            slug = slug,
            scope = PublishScope.PageAndSubpages,
            liveVersionId = "ver-v2.3",
            listed = false,
            propertiesShown = false,
            address = address(slug),
            siteName = "Hiki docs",
            language = "en",
        )
        return Site(publication, versions, changes)
    }

    private fun counts(): Map<PublishScope, Int> = buildMap {
        put(PublishScope.Page, 1)
        put(PublishScope.PageAndSubpages, subtreePages)
        if (role == PublishRole.Admin) put(PublishScope.Workspace, workspacePages)
    }

    override suspend fun publishTab(pageId: String): ShareCall<PublishTab> = answer("publishTab") {
        val site = siteOf(pageId)
        val covering = coveredPages[pageId]?.let { (rootId, rootTitle) ->
            val rootSite = sites[rootId]
            val live = rootSite?.versions?.firstOrNull { it.id == rootSite.publication.liveVersionId }
            // This page's address in the covering site, as the server gives it: the site's URL and the page's address.
            val pageAddress = rootSite?.let { covering ->
                val publication = covering.publication
                val pagePath = pagesOf(publication.id, rootId).firstOrNull { it.pageId == pageId }?.path ?: pageId.removePrefix("p-")
                (if (publication.addressId == null) scheme else "https") + "://" + siteBaseOf(hostOf(publication.addressId), publication.addressId, publication.slug) + pagePath
            }
            CoveringSite(rootId, rootTitle, live?.label, pageAddress, rootSite?.publication?.id)
        }
        ShareCall.Ok(
            PublishTab(
                availability = availability,
                role = role,
                host = host,
                scopePageCounts = counts(),
                publication = site?.publication,
                coveredBy = covering,
                versions = site?.versions?.toList().orEmpty(),
                changes = site?.changes.orEmpty(),
                suggestedLabel = nextLabel(site?.versions?.firstOrNull()?.label),
                suggestedSlug = "hiki-docs",
                suggestedSiteName = "Hiki docs",
                defaultLanguage = "en",
                defaultScheme = scheme,
                publicOrigin = publicOrigin,
            ),
        )
    }

    override suspend fun preflight(pageId: String, scope: PublishScope): ShareCall<PublishPreflight> = answer("preflight") { ShareCall.Ok(preflightOf(scope)) }

    override suspend fun checkSlug(slug: String, publicationId: String?): ShareCall<SlugCheck> = answer("checkSlug") {
        val own = sites.values.firstOrNull { it.publication.id == publicationId }?.publication?.slug
        ShareCall.Ok(
            when {
                !Regex("[a-z0-9-]+").matches(slug) -> SlugCheck(false, "invalid")
                slug != own && slug in takenSlugs -> SlugCheck(false, "taken")
                slug != own && sites.values.any { it.publication.slug == slug } -> SlugCheck(false, "taken")
                else -> SlugCheck(true, null)
            },
        )
    }

    override suspend fun publish(request: PublishRequest): ShareCall<PublishedVersion> = answer("publish") {
        if (role == PublishRole.ReadOnly) return@answer ShareCall.Refused("readOnly", "needsFullAccess")
        if (request.scope == PublishScope.Workspace && role != PublishRole.Admin) return@answer ShareCall.Refused("readOnly", "needsAdmin")
        val existing = sites[request.pageId]
        if (existing != null && existing.versions.any { it.label.equals(request.label, ignoreCase = true) && request.label.isNotEmpty() }) {
            return@answer ShareCall.Refused("notPossible", "labelTaken")
        }
        if (request.addressId == null && request.slug in takenSlugs && request.slug != existing?.publication?.slug) return@answer ShareCall.Refused("notPossible", "slugTaken")
        if (request.addressId != null && pathClash(request.addressId, request.slug, existing?.publication?.id) != null) return@answer ShareCall.Refused("notPossible", "slugTaken")
        counter++
        val label = request.label.ifEmpty { "Version ${counter}" }
        val siteAddress = urlOf(request.addressId, request.slug)
        val version = PublishedVersion("ver-new-$counter", label, request.note, "Jan", now(), counts()[request.scope] ?: 1, siteAddress, 64_000)
        val publication = Publication(
            id = existing?.publication?.id ?: "pub-${request.pageId}",
            slug = request.slug,
            scope = request.scope,
            liveVersionId = version.id,
            listed = request.listed,
            propertiesShown = request.propertiesShown,
            address = siteAddress,
            siteName = request.siteName,
            language = request.language,
            addressId = request.addressId,
        )
        lastUsedAddressId = request.addressId
        val site = existing ?: Site(publication, mutableListOf(), emptyList()).also { sites[request.pageId] = it }
        // The earlier versions keep their own /v/ address once a newer one is live.
        site.versions.mapInPlace { it.copy(address = address(request.slug, it.label)) }
        site.versions.add(0, version)
        site.publication = publication
        site.changes = emptyList()
        ShareCall.Ok(version)
    }

    override suspend fun pageDiff(publicationId: String, pageId: String): ShareCall<PageDiff> = answer("pageDiff") {
        val change = sites.values.firstOrNull { it.publication.id == publicationId }?.changes?.firstOrNull { it.pageId == pageId }
            ?: return@answer ShareCall.NotFound
        ShareCall.Ok(
            PageDiff(
                change.title,
                when (change.kind) {
                    ChangeKind.Renamed -> listOf(DiffLine(DiffKind.Removed, "Title: ${change.previousTitle}"), DiffLine(DiffKind.Added, "Title: ${change.title}"), DiffLine(DiffKind.Added, "Row: Ctrl+D · Duplicate the block"))
                    ChangeKind.New -> listOf(DiffLine(DiffKind.Added, "Every device keeps a copy of the pages you can see. Changes sync when you are back online, merged block by block."))
                    ChangeKind.Trashed, ChangeKind.Removed -> listOf(DiffLine(DiffKind.Removed, "${change.title} (the whole page)"))
                    ChangeKind.Edited -> listOf(
                        DiffLine(DiffKind.Same, "Hiki runs on Linux, macOS and Windows, in the browser and on phones."),
                        DiffLine(DiffKind.Added, "Every app keeps a full copy of your pages, so it works offline."),
                        DiffLine(DiffKind.Removed, "Create a workspace, then a first page."),
                    )
                },
            ),
        )
    }

    private fun siteById(publicationId: String): Site? = sites.values.firstOrNull { it.publication.id == publicationId }

    override suspend fun setListed(publicationId: String, listed: Boolean): ShareCall<Unit> = answer("setListed") {
        val site = siteById(publicationId) ?: return@answer ShareCall.NotFound
        // Like the server: listing goes on only while publishing is allowed; off always works.
        if (listed && !site.publication.listed && availability != PublishAvailability.Available) return@answer ShareCall.Refused("readOnly", "publishingOff")
        site.publication = site.publication.copy(listed = listed)
        ShareCall.Ok(Unit)
    }

    override suspend fun makeLive(publicationId: String, versionId: String): ShareCall<Unit> = answer("makeLive") {
        if (availability != PublishAvailability.Available) return@answer ShareCall.Refused("readOnly", "publishingOff")
        val site = siteById(publicationId) ?: return@answer ShareCall.NotFound
        if (site.versions.none { it.id == versionId }) return@answer ShareCall.NotFound
        site.publication = site.publication.copy(liveVersionId = versionId)
        site.versions.mapInPlace { version ->
            version.copy(address = if (version.id == versionId) site.publication.address else address(site.publication.slug, version.label))
        }
        ShareCall.Ok(Unit)
    }

    override suspend fun unpublish(publicationId: String): ShareCall<Unit> = answer("unpublish") {
        val site = siteById(publicationId) ?: return@answer ShareCall.NotFound
        site.publication = site.publication.copy(liveVersionId = null)
        ShareCall.Ok(Unit)
    }

    override suspend fun deleteVersion(publicationId: String, versionId: String): ShareCall<Unit> = answer("deleteVersion") {
        val site = siteById(publicationId) ?: return@answer ShareCall.NotFound
        if (site.publication.liveVersionId == versionId) return@answer ShareCall.Refused("notPossible", "liveVersion")
        val index = site.versions.indexOfFirst { it.id == versionId }
        if (index < 0) return@answer ShareCall.NotFound
        deleted[versionId] = index to site.versions.removeAt(index)
        ShareCall.Ok(Unit)
    }

    override suspend fun restoreVersion(publicationId: String, versionId: String): ShareCall<Unit> = answer("restoreVersion") {
        val site = siteById(publicationId) ?: return@answer ShareCall.NotFound
        val (index, version) = deleted.remove(versionId) ?: return@answer ShareCall.NotFound
        site.versions.add(index.coerceAtMost(site.versions.size), version)
        ShareCall.Ok(Unit)
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Custom addresses and page addresses (§11), in memory.

    private val day = 86_400_000L

    /** The organization's addresses: id → (host, state, granted workspace id). */
    private class StubAddress(val id: String, val host: String, val state: String, var workspaceId: String?, val addedDaysAgo: Long, val dnsChangedDaysAgo: Long? = null)

    private val stubAddresses: MutableList<StubAddress> = if (!customAddresses) mutableListOf() else mutableListOf(
        StubAddress("a1", "docs.onticlabs.io", AddressStates.READY, workspaceId, addedDaysAgo = 10),
        StubAddress("a2", "science.onticlabs.io", AddressStates.READY, "w-research", addedDaysAgo = 10),
        StubAddress("a4", "wiki.ontic.eu", AddressStates.READY, null, addedDaysAgo = 17, dnsChangedDaysAgo = 2),
        StubAddress("a5", "status.onticlabs.io", AddressStates.CHECKING, null, addedDaysAgo = 0),
        StubAddress("a6", "help.ontic.eu", AddressStates.WRONG, null, addedDaysAgo = 1),
    )

    /** The address last used in this workspace (null: `/p/`). */
    var lastUsedAddressId: String? = if (customAddresses) "a1" else null

    /** Sites that aren't the tab's own (other pages' sites in this workspace, and other workspaces' on the addresses). */
    private class OtherSite(var site: PublicSite, val workspaceId: String, val pages: MutableList<PageAddress>)

    private val otherSites: MutableList<OtherSite> = if (!customAddresses) mutableListOf() else mutableListOf(
        otherSite("pub-api", "API reference", "a1", "", "4.1", 10, listOf("API reference", "Authentication", "Pages", "Databases")),
        otherSite("pub-changelog", "Changelog", "a1", "changelog", null, 7, listOf("Changelog")),
        otherSite("pub-sdk", "SDK guide", "a1", "sdk", "1.2", 17, listOf("SDK guide", "Install", "Examples")),
        otherSite("pub-lab", "Lab wiki", "a2", "", "2.0", 21, listOf("Lab wiki", "Methods"), workspace = "w-research"),
        OtherSite(
            PublicSite(
                "pub-field", "Field notes", "p-field", PublishScope.PageAndSubpages, addressId = null, host = host, path = "field-notes", liveLabel = null,
                publishedAtEpochMillis = now() - 30 * day, published = false, offline = OfflineSite("a3", "wiki.onticlabs.io", "", now() - 7 * day), pageCount = 3,
            ),
            workspaceId, pagesFrom("p-field", listOf("Field notes", "Week 1", "Week 2")),
        ),
    )

    private fun otherSite(id: String, title: String, addressId: String, path: String, label: String?, daysAgo: Long, titles: List<String>, workspace: String = workspaceId): OtherSite {
        val pages = pagesFrom("p-$id", titles)
        return OtherSite(
            PublicSite(id, title, "p-$id", if (titles.size == 1) PublishScope.Page else PublishScope.PageAndSubpages, addressId, hostOf(addressId), path, label, now() - daysAgo * day, published = true, pageCount = titles.size),
            workspace, pages,
        )
    }

    /** Pages of a site: the first is the top page, the rest its children, with addresses from their titles. */
    private fun pagesFrom(rootId: String, titles: List<String>): MutableList<PageAddress> = titles.mapIndexed { index, title ->
        if (index == 0) PageAddress(rootId, title, null, "", pinned = false, depth = 0) else PageAddress("$rootId-$index", title, rootId, addressFromTitle(title), pinned = false, depth = 1)
    }.toMutableList()

    /** The pages of the tab's sites, by publication id (made on first ask from the mockup's docs tree). */
    private val tabSitePages = mutableMapOf<String, MutableList<PageAddress>>()

    private fun mockupPages(rootPageId: String): MutableList<PageAddress> {
        val parents = mapOf("p-install" to "p-start")
        return MockupPages.mapIndexed { index, page ->
            val id = if (index == 0) rootPageId else page.pageId
            val parent = if (index == 0) null else parents[page.pageId] ?: rootPageId
            PageAddress(id, page.title, parent, if (index == 0) "" else addressFromTitle(page.title), pinned = false, depth = if (index == 0) 0 else if (page.pageId in parents) 2 else 1)
        }.toMutableList()
    }

    private fun hostOf(addressId: String?): String = addressId?.let { id -> stubAddresses.firstOrNull { it.id == id }?.host } ?: host

    private fun urlOf(addressId: String?, path: String): String = if (addressId == null) address(path) else "https://" + siteBaseOf(hostOf(addressId), addressId, path)

    private fun publicSiteOfTab(rootPageId: String, site: Site): PublicSite {
        val publication = site.publication
        val live = site.versions.firstOrNull { it.id == publication.liveVersionId }
        return PublicSite(
            publication.id, publication.siteName, rootPageId.takeIf { publication.scope != PublishScope.Workspace }, publication.scope, publication.addressId, hostOf(publication.addressId),
            publication.slug, live?.label, (live ?: site.versions.firstOrNull())?.createdAtEpochMillis, published = live != null, offline = publication.offline,
            pageCount = pagesOf(publication.id, rootPageId).size,
        )
    }

    private fun pagesOf(publicationId: String, rootPageId: String?): MutableList<PageAddress> =
        otherSites.firstOrNull { it.site.publicationId == publicationId }?.pages ?: tabSitePages.getOrPut(publicationId) { mockupPages(rootPageId ?: "p-docs") }

    /** Every site of this workspace (the tab's and the others), as Public site lists them. */
    private fun workspaceSites(): List<PublicSite> =
        sites.map { (rootPageId, site) -> publicSiteOfTab(rootPageId, site) } + otherSites.filter { it.workspaceId == workspaceId }.map { it.site }

    /** Every published site on [addressId] (any workspace), with its pages. */
    private fun sitesOn(addressId: String?): List<Pair<PublicSite, List<PageAddress>>> =
        sites.map { (rootPageId, site) -> publicSiteOfTab(rootPageId, site) to pagesOf(site.publication.id, rootPageId) }.filter { it.first.published && it.first.addressId == addressId } +
            otherSites.filter { it.site.published && it.site.addressId == addressId }.map { it.site to it.pages }

    override suspend fun addresses(): ShareCall<WorkspaceAddresses> = answer("addresses") {
        val granted = stubAddresses.filter { it.state == AddressStates.READY && it.workspaceId == workspaceId }.map { PublishAddress(it.id, it.host) }
        val onThem = (granted.map { it.id } + listOf<String?>(null)).flatMap { addressId -> sitesOn(addressId).map { AddressSite(it.first.publicationId, addressId, it.first.path, it.first.title) } }
        ShareCall.Ok(WorkspaceAddresses(granted, lastUsedAddressId?.takeIf { id -> granted.any { it.id == id } }, onThem, ungranted(), organizationAddressesUrl))
    }

    /** Ready addresses nobody has, for an organization Owner or Admin (the stub: whenever [organizationAddressesUrl] is set). */
    private fun ungranted(): List<PublishAddress> =
        if (organizationAddressesUrl == null) emptyList() else stubAddresses.filter { it.state == AddressStates.READY && it.workspaceId == null }.map { PublishAddress(it.id, it.host) }

    override suspend fun checkSitePath(addressId: String?, path: String, publicationId: String?): ShareCall<SitePathCheck> = answer("checkSitePath") {
        ShareCall.Ok(SitePathCheck(pathClash(addressId, path, publicationId)))
    }

    /** The mockup's `pathError` and `bareHostError`: one namespace per address (§11.2). */
    private fun pathClash(addressId: String?, path: String, publicationId: String?): PathClash? {
        if (path.isEmpty()) {
            if (addressId == null) return PathClash.Invalid
            val bare = sitesOn(addressId).firstOrNull { it.first.path.isEmpty() && it.first.publicationId != publicationId } ?: return null
            return PathClash.BareHost(bare.first.title, hostOf(addressId))
        }
        if (!AddressPathPattern.matches(path)) return PathClash.Invalid
        val others = sitesOn(addressId).filter { it.first.publicationId != publicationId }
        others.firstOrNull { it.first.path == path }?.let { return PathClash.Site(path, it.first.title) }
        if (addressId == null && path in takenSlugs) return PathClash.Taken
        others.firstOrNull { other -> other.first.path.isNotEmpty() && (other.first.path.startsWith("$path/") || path.startsWith(other.first.path + "/")) }
            ?.let { return PathClash.Overlap(path, it.first.title, it.first.path) }
        if (addressId != null) {
            val firstWord = path.substringBefore('/')
            val bare = others.firstOrNull { it.first.path.isEmpty() }
            bare?.second?.firstOrNull { it.parentPageId != null && it.path.substringBefore('/') == firstWord }?.let { return PathClash.Page(firstWord, it.title, bare.first.title) }
        }
        return null
    }

    override suspend fun publicSites(): ShareCall<PublicSites> = answer("publicSites") {
        val granted = stubAddresses.filter { it.state == AddressStates.READY && it.workspaceId == workspaceId }.map { PublishAddress(it.id, it.host) }
        ShareCall.Ok(PublicSites(host, granted, lastUsedAddressId?.takeIf { id -> granted.any { it.id == id } }, workspaceSites(), workspaceAdmin = role == PublishRole.Admin, ungranted = ungranted()))
    }

    override suspend fun sitePages(publicationId: String): ShareCall<SitePages> = answer("sitePages") {
        val rootPageId = sites.entries.firstOrNull { it.value.publication.id == publicationId }?.key
        if (rootPageId == null && otherSites.none { it.site.publicationId == publicationId }) return@answer ShareCall.NotFound
        // Editable only with the custom-addresses seed, so the stub's tab without it stays as before §11.
        ShareCall.Ok(SitePages(publicationId, pagesOf(publicationId, rootPageId).toList(), editable = customAddresses && role != PublishRole.ReadOnly))
    }

    override suspend fun setPageAddress(publicationId: String, pageId: String, address: String?): ShareCall<PageAddress> = answer("setPageAddress") {
        if (role == PublishRole.ReadOnly) return@answer ShareCall.Refused("readOnly", "needsFullAccess")
        val rootPageId = sites.entries.firstOrNull { it.value.publication.id == publicationId }?.key
        val pages = pagesOf(publicationId, rootPageId)
        val index = pages.indexOfFirst { it.pageId == pageId }
        if (index < 0 || pages[index].parentPageId == null) return@answer ShareCall.NotFound
        val page = pages[index]
        val wanted = address?.trim()?.takeIf { it.isNotEmpty() && it != addressFromTitle(page.title) }
        if (wanted != null && !AddressPathPattern.matches(wanted)) return@answer ShareCall.Refused("notPossible", "invalid")
        if (wanted != null && pages.any { it.pageId != pageId && it.parentPageId != null && it.path == wanted }) return@answer ShareCall.Refused("notPossible", "pageAddressTaken")
        val path = wanted ?: addressFromTitle(page.title)
        val site = sites.values.firstOrNull { it.publication.id == publicationId }
        val live = site?.publication?.liveVersionId != null || otherSites.any { it.site.publicationId == publicationId && it.site.published }
        val base = site?.publication?.let { siteBaseOf(hostOf(it.addressId), it.addressId, it.slug) }
            ?: otherSites.firstOrNull { it.site.publicationId == publicationId }?.site?.siteBase.orEmpty()
        val updated = page.copy(path = path, pinned = wanted != null, formerAddress = if (live && path != page.path) base + page.path else page.formerAddress)
        pages[index] = updated
        ShareCall.Ok(updated)
    }

    /**
     * The organization's side (the server's `/admin` grant pages, not the app's): grants [addressId] to [workspaceId],
     * hands it over or withdraws it (null), so tests can take the workspace's sites offline (§11.6).
     */
    fun grantAddress(addressId: String, workspaceId: String?): ShareCall<List<PublicSite>> = answer("grantAddress") {
        val entry = stubAddresses.firstOrNull { it.id == addressId } ?: return@answer ShareCall.NotFound
        if (entry.state != AddressStates.READY) return@answer ShareCall.Refused("notPossible", "notReady")
        val offline = sitesOn(addressId).map { it.first }
        val since = now()
        // §11.6: the sites go offline, not deleted: unpublished, on /p/ again with their path (or their title's).
        sites.values.filter { it.publication.addressId == addressId && it.publication.liveVersionId != null }.forEach { site ->
            val publication = site.publication
            val path = publication.slug.ifEmpty { addressFromTitle(publication.siteName) }
            site.publication = publication.copy(
                liveVersionId = null, addressId = null, slug = path, address = address(path),
                offline = OfflineSite(addressId, entry.host, publication.slug, since),
            )
        }
        otherSites.filter { it.site.addressId == addressId && it.site.published }.forEach { other ->
            other.site = other.site.copy(published = false, addressId = null, host = host, path = other.site.path.ifEmpty { addressFromTitle(other.site.title) }, offline = OfflineSite(addressId, entry.host, other.site.path, since))
        }
        if (lastUsedAddressId == addressId) lastUsedAddressId = null
        entry.workspaceId = workspaceId
        ShareCall.Ok(offline)
    }

    companion object {
        /** The mockup's checks: two links to unpublished pages, one database, two images (one without alt text). */
        fun defaultPreflight(scope: PublishScope): PublishPreflight = PublishPreflight(
            pageCount = when (scope) {
                PublishScope.Page -> 1
                PublishScope.PageAndSubpages -> 8
                PublishScope.Workspace -> 23
            },
            unpublishedLinks = if (scope == PublishScope.Workspace) emptyList() else listOf(
                UnpublishedLink("internal roadmap", "p-start", "Getting started", "Roadmap"),
                UnpublishedLink("the budget", "p-faq", "FAQ", "Budget 2026"),
            ),
            databaseCount = if (scope == PublishScope.Page) 0 else 1,
            imageCount = if (scope == PublishScope.Page) 0 else 2,
            imagesWithoutAlt = if (scope == PublishScope.Page) 0 else 1,
            imageBytes = if (scope == PublishScope.Page) 0 else 820_000,
            formulasAsImages = 0,
            pages = when (scope) {
                PublishScope.Page -> MockupPages.take(1)
                else -> MockupPages
            },
        )

        private val MockupPages = listOf(
            PreflightPage("p-docs", "Hiki docs", "menu_book", 0, 0),
            PreflightPage("p-start", "Getting started", null, 1, 0),
            PreflightPage("p-install", "Installation", null, 0, 1),
            PreflightPage("p-sync", "Sync and offline", null, 0, 0),
            PreflightPage("p-sharing", "Sharing", null, 0, 0),
            PreflightPage("p-keys", "Keyboard shortcuts", null, 0, 0),
            PreflightPage("p-faq", "FAQ", null, 1, 0),
            PreflightPage("p-changelog", "Changelog", null, 0, 0),
        )
    }
}

/** Replaces every element with [transform] of it (`replaceAll` is JVM-only). */
private fun <Element> MutableList<Element>.mapInPlace(transform: (Element) -> Element) {
    for (i in indices) this[i] = transform(this[i])
}

/** The next version number after [latest]: `v2.3` → `v2.4`, none → `v1.0`, a name that isn't a number → "". */
fun nextLabel(latest: String?): String {
    if (latest == null) return "v1.0"
    val match = Regex("^v?(\\d+)\\.(\\d+)(?:\\.(\\d+))?$").find(latest) ?: return ""
    val (major, minor) = match.destructured
    return "v$major.${minor.toInt() + 1}"
}
