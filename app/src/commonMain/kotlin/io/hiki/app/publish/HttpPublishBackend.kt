package io.hiki.app.publish

import io.hiki.storage.accounts.AccountApiResult
import io.hiki.storage.accounts.AccountHttpApi
import io.hiki.app.sharing.ShareCall
import io.hiki.app.sharing.valueOrNull
import io.hiki.core.export.PublishReview
import io.hiki.core.publish.BundlePage
import io.hiki.core.publish.GrantedAddressWire
import io.hiki.core.publish.MakeLiveBody
import io.hiki.core.publish.PageAddressBody
import io.hiki.core.publish.PathCheckReasons
import io.hiki.core.publish.PathCheckResponse
import io.hiki.core.publish.PublicationWire
import io.hiki.core.publish.PublishRefusals
import io.hiki.core.publish.PublishedPageWire
import io.hiki.core.publish.PublishApi
import io.hiki.core.publish.PublishAvailabilities
import io.hiki.core.publish.PublishBody
import io.hiki.core.publish.PublishBundle
import io.hiki.core.publish.PublishBundles
import io.hiki.core.publish.PublishResultResponse
import io.hiki.core.publish.PublishRoles
import io.hiki.core.publish.PublishScopes
import io.hiki.core.publish.PublishStateResponse
import io.hiki.core.publish.PublishedVersionWire
import io.hiki.core.publish.SiteSlugs
import io.hiki.core.publish.SlugCheckResponse
import io.hiki.core.publish.UpdatePublicationBody
import io.ktor.http.HttpMethod
import io.ktor.http.encodeURLParameter
import io.ktor.http.encodeURLPathPart
import kotlin.time.Clock

/**
 * The real [PublishBackend] (docs/publish.md §2): the server's publish API for one workspace through the account's
 * [AccountHttpApi], plus the open session's [gatherer], which builds the bundle "as a reader" (the app gathers, the
 * server renders). The change list, the per-page diff and "Before you publish" are computed here with core's
 * [PublishReview] from the bundle about to be uploaded and the last version's bundle (`…/versions/{id}/model`).
 */
class HttpPublishBackend(
    override val workspaceId: String,
    private val api: AccountHttpApi,
    private val gatherer: PublishGatherer,
    /** BCP-47, the publisher's app language (the site's default language). */
    private val appLanguage: () -> String = { "en" },
    private val clock: Clock = Clock.System,
    /** The organization the account is an Owner or Admin of (null: neither), for the addresses nobody has yet. */
    private val administeredOrganizationId: String? = null,
    /** Its Settings › Addresses in the browser (`/admin/publishing/addresses`), for granting them. */
    private val organizationAddressesUrl: String? = null,
    private val onSignedOut: suspend () -> Unit = {},
) : PublishBackend {
    private val base: String get() = PublishApi.workspacePath(workspaceId.encodeURLPathPart())

    private suspend fun <Value> answer(result: AccountApiResult<Value>): ShareCall<Value> = when (result) {
        is AccountApiResult.Success -> ShareCall.Ok(result.value)
        is AccountApiResult.SessionEnded -> {
            onSignedOut()
            ShareCall.SignedOut
        }
        is AccountApiResult.Refused -> when {
            result.status == 404 -> ShareCall.NotFound
            result.status == 429 -> ShareCall.RateLimited(result.retryAfterSeconds ?: 60)
            else -> ShareCall.Refused(result.error ?: "notPossible", result.reason)
        }
        is AccountApiResult.Unreachable -> ShareCall.Offline
    }

    private inline fun <Value, Mapped> ShareCall<Value>.map(transform: (Value) -> Mapped): ShareCall<Mapped> = when (this) {
        is ShareCall.Ok -> ShareCall.Ok(transform(value))
        is ShareCall.Refused -> this
        ShareCall.NotFound -> ShareCall.NotFound
        ShareCall.Offline -> ShareCall.Offline
        ShareCall.SignedOut -> ShareCall.SignedOut
        is ShareCall.RateLimited -> this
    }

    /** The newest state the server sent (for the names and hosts a path check's answer leaves out). */
    private var latestState: PublishStateResponse? = null

    /** The state of the last [publishTab], which [addresses] uses once instead of asking again (the tab's reload). */
    private var tabState: PublishStateResponse? = null

    /** `GET …/publish[?page=]`: the state for [pageId] (null: the workspace's, as Workspace settings asks). */
    private suspend fun state(pageId: String?): ShareCall<PublishStateResponse> {
        val query = pageId?.let { "?page=${it.encodeURLParameter()}" }.orEmpty()
        val call = answer(api.getJson("$base$query", PublishStateResponse.serializer()))
        if (call is ShareCall.Ok) latestState = call.value
        return call
    }

    private suspend fun model(publicationId: String, versionId: String): PublishBundle? {
        val result = api.getJson("$base/sites/${publicationId.encodeURLPathPart()}/versions/${versionId.encodeURLPathPart()}/model", PublishBundle.serializer())
        return (result as? AccountApiResult.Success)?.value
    }

    /** The formulas of [keys] the server's MathML converter can't express (unknown when unreachable: none). */
    private suspend fun unsupportedMath(keys: Set<io.hiki.core.export.MathKey>): Set<io.hiki.core.export.MathKey> {
        if (keys.isEmpty()) return emptySet()
        val list = keys.toList().take(io.hiki.core.publish.MathCheckBody.MAX_FORMULAS)
        val body = io.hiki.core.publish.MathCheckBody(list.map { io.hiki.core.publish.BundleFormula(it.latex, it.display) })
        val result = api.sendJson(
            HttpMethod.Post, PublishApi.MATH_CHECK_PATH, io.hiki.core.publish.MathCheckBody.serializer(), body,
            io.hiki.core.publish.MathCheckResponse.serializer(),
        )
        val unsupported = (result as? AccountApiResult.Success)?.value?.unsupported ?: return emptySet()
        return unsupported.mapNotNull { list.getOrNull(it) }.toSet()
    }

    private suspend fun gathered(pageId: String, scope: PublishScope, propertiesShown: Boolean): Pair<GatheredSite, List<BundlePage>> {
        val site = gatherer.gather(pageId, scope, propertiesShown)
        return site to PublishBundles.pagesOf(site.root, rootIsSynthetic = scope == PublishScope.Workspace, descriptions = site.description)
    }

    override suspend fun publishTab(pageId: String): ShareCall<PublishTab> {
        val state = when (val call = state(pageId)) {
            is ShareCall.Ok -> call.value
            else -> return call.map { error("unreachable") }
        }
        tabState = state
        // The whole-workspace site has no root page: it is the workspace's first page's own (Unpublish, Publish update
        // there), and "Open" from the other pages leads to that page (2026-12-22).
        val firstPageId = state.sites.takeIf { sites -> sites.any { it.rootPageId == null } }?.let { gatherer.firstPageId() }
        val workspaceSite = state.sites.firstOrNull { it.rootPageId == null }
        val publication = state.sites.firstOrNull { it.rootPageId == pageId } ?: workspaceSite?.takeIf { firstPageId == pageId }
        val coveringSites = state.sites.filter { it.id != publication?.id && it.pages.any { page -> page.pageId == pageId } }
            .sortedByDescending { it.liveVersionId != null }
        val covering = coveringSites.firstOrNull()
        val role = when (state.role) {
            PublishRoles.ADMIN -> PublishRole.Admin
            PublishRoles.FULL -> PublishRole.Full
            else -> PublishRole.ReadOnly
        }
        val pageSite = gathered(pageId, publication?.let { scopeOf(it.scope) } ?: PublishScope.PageAndSubpages, publication?.propertiesShown ?: false)
        val counts = buildMap {
            put(PublishScope.Page, 1)
            put(PublishScope.PageAndSubpages, pageSite.first.root.allPages().size)
            if (role == PublishRole.Admin) put(PublishScope.Workspace, gatherer.pageCount(pageId, PublishScope.Workspace))
        }
        val newest = publication?.versions?.firstOrNull()
        val changes = if (publication != null && newest != null && role != PublishRole.ReadOnly) {
            val previous = model(publication.id, newest.id)?.pages
            changesOf(previous, pageSite.second, pageSite.first)
        } else {
            emptyList()
        }
        val title = pageSite.first.root.displayTitle
        return ShareCall.Ok(
            PublishTab(
                availability = availabilityOf(state.availability),
                role = role,
                host = state.host,
                scopePageCounts = counts,
                publication = publication?.let { publicationOf(it, state.addresses) },
                // A page site's own covers it first; any other site it's part of is named too ("Also in").
                coveredBy = covering?.let { coveringOf(it, pageId, firstPageId) },
                // Besides the site the tab shows (its own, else the covering one): the other live sites this page is in.
                alsoIn = coveringSites.filter { site -> (publication != null || site.id != covering?.id) && site.liveVersionId != null }
                    .map { coveringOf(it, pageId, firstPageId) },
                versions = publication?.versions?.map(::versionOf).orEmpty(),
                changes = changes,
                suggestedLabel = nextLabel(newest?.label),
                // A site at a bare host (or offline, without a path) suggests the title's path for `/p/`.
                suggestedSlug = publication?.slug?.ifEmpty { null } ?: SiteSlugs.suggestSiteSlug(title),
                suggestedSiteName = publication?.siteName ?: title,
                defaultLanguage = publication?.language ?: appLanguage(),
                defaultScheme = schemeOf(state.publicOrigin),
                publicOrigin = state.publicOrigin,
            ),
        )
    }

    /** [site] as covering [pageId]: its root (the workspace's first page for a whole-workspace site), live label, this page's address. */
    private fun coveringOf(site: PublicationWire, pageId: String, firstPageId: String?): CoveringSite {
        val page = site.pages.firstOrNull { it.pageId == pageId }
        return CoveringSite(
            rootPageId = site.rootPageId ?: firstPageId ?: PublishBundles.SYNTHETIC_ROOT_ID,
            rootTitle = site.siteName,
            liveLabel = site.versions.firstOrNull { it.id == site.liveVersionId }?.label,
            pageAddress = if (site.liveVersionId != null && page != null) page.address.ifEmpty { site.address + page.slug } else null,
            publicationId = site.id,
            wholeWorkspace = site.rootPageId == null,
        )
    }

    private fun changesOf(previous: List<BundlePage>?, current: List<BundlePage>, site: GatheredSite): List<PageChange> =
        PublishReview.changes(previous, current).map { change ->
            val edit = site.lastEdits[change.pageId]
            val kind = when (change.kind) {
                PublishReview.ChangeKind.New -> ChangeKind.New
                PublishReview.ChangeKind.Edited -> ChangeKind.Edited
                PublishReview.ChangeKind.Renamed -> ChangeKind.Renamed
                PublishReview.ChangeKind.Removed -> if (change.pageId in site.trashedPageIds) ChangeKind.Trashed else ChangeKind.Removed
            }
            PageChange(change.pageId, change.title, kind, change.changeCount, change.previousTitle, edit?.byName, edit?.atEpochMillis)
        }

    override suspend fun preflight(pageId: String, scope: PublishScope): ShareCall<PublishPreflight> {
        val (site, pages) = gathered(pageId, scope, propertiesShown = false)
        val checks = PublishReview.checks(pages)
        val titles = pages.associate { it.id to (it.title.ifBlank { "Untitled" }) }
        return ShareCall.Ok(
            PublishPreflight(
                pageCount = pages.size,
                unpublishedLinks = checks.unpublishedLinks.map { UnpublishedLink(it.label, it.fromPageId, it.fromTitle, titles[it.toPageId] ?: it.label) },
                databaseCount = checks.databaseCount,
                imageCount = checks.imageIds.size,
                imagesWithoutAlt = checks.imagesWithoutAlt,
                imageBytes = 0,
                formulasAsImages = unsupportedMath(checks.formulas).size,
                pages = checks.pages.map { PreflightPage(it.pageId, it.title, site.icons[it.pageId], it.unpublishedLinks, it.databases) },
                unpublishedEmbeds = site.unpublishedEmbeds,
            ),
        )
    }

    override suspend fun checkSlug(slug: String, publicationId: String?): ShareCall<SlugCheck> {
        val query = "slug=${slug.encodeURLParameter()}" + (publicationId?.let { "&publication=${it.encodeURLParameter()}" } ?: "")
        return answer(api.getJson("${PublishApi.SLUG_CHECK_PATH}?$query", SlugCheckResponse.serializer())).map { SlugCheck(it.ok, it.reason) }
    }

    override suspend fun publish(request: PublishRequest): ShareCall<PublishedVersion> {
        val (site, pages) = gathered(request.pageId, request.scope, request.propertiesShown)
        // Fallback images only for the formulas the server can't write as MathML (§4.2).
        val fallbacks = site.mathFallbacks + gatherer.renderMath(unsupportedMath(PublishReview.checks(pages).formulas))
        val bundle = PublishBundle(
            scope = scopeName(request.scope),
            rootPageId = if (request.scope == PublishScope.Workspace) null else request.pageId,
            siteName = request.siteName.ifBlank { site.root.displayTitle },
            language = request.language.ifBlank { appLanguage() },
            propertiesShown = request.propertiesShown,
            asOf = clock.now().toEpochMilliseconds(),
            pages = pages,
            mathFallbacks = fallbacks.map { (key, image) -> PublishBundles.mathFallbackOf(key, image) },
        )
        // On a custom address the slug is the site path there (§11.10). Another address or path than the site's moves
        // it (the old URL forwards), and an offline site goes live again where this says: the server does both here.
        val body = PublishBody(
            label = request.label.trim(), note = request.note, slug = request.slug, listed = request.listed, bundle = bundle,
            addressId = request.addressId,
        )
        return answer(api.sendJson(HttpMethod.Post, base, PublishBody.serializer(), body, PublishResultResponse.serializer())).map { result ->
            val version = result.publication.versions.first { it.id == result.versionId }
            versionOf(version)
        }
    }

    override suspend fun pageDiff(publicationId: String, pageId: String): ShareCall<PageDiff> {
        val state = when (val call = state(pageId)) {
            is ShareCall.Ok -> call.value
            else -> return call.map { error("unreachable") }
        }
        val publication = state.sites.firstOrNull { it.id == publicationId } ?: return ShareCall.NotFound
        val newest = publication.versions.firstOrNull()
        val previous = newest?.let { model(publicationId, it.id) }?.pages?.firstOrNull { it.id == pageId }
        val current = runCatching { gathered(pageId, PublishScope.Page, publication.propertiesShown).second.firstOrNull() }.getOrNull()
        val lines = PublishReview.diff(previous, current).map { line ->
            DiffLine(
                when (line.kind) {
                    PublishReview.DiffKind.Same -> DiffKind.Same
                    PublishReview.DiffKind.Added -> DiffKind.Added
                    PublishReview.DiffKind.Removed -> DiffKind.Removed
                },
                line.text,
            )
        }
        return ShareCall.Ok(PageDiff((current ?: previous)?.title?.ifBlank { "Untitled" } ?: "Untitled", lines))
    }

    private fun sitePath(publicationId: String) = PublishApi.sitePath(workspaceId.encodeURLPathPart(), publicationId.encodeURLPathPart())

    override suspend fun setListed(publicationId: String, listed: Boolean): ShareCall<Unit> =
        answer(api.sendJson(HttpMethod.Patch, sitePath(publicationId), UpdatePublicationBody.serializer(), UpdatePublicationBody(listed), PublicationWire.serializer())).map { }

    override suspend fun makeLive(publicationId: String, versionId: String): ShareCall<Unit> =
        answer(api.sendJson(HttpMethod.Post, "${sitePath(publicationId)}/live", MakeLiveBody.serializer(), MakeLiveBody(versionId), PublicationWire.serializer())).map { }

    override suspend fun unpublish(publicationId: String): ShareCall<Unit> =
        answer(api.sendJson<Unit, PublicationWire>(HttpMethod.Post, "${sitePath(publicationId)}/unpublish", null, null, PublicationWire.serializer())).map { }

    override suspend fun deleteVersion(publicationId: String, versionId: String): ShareCall<Unit> = answer(
        api.sendJson<Unit, PublicationWire>(HttpMethod.Delete, "${sitePath(publicationId)}/versions/${versionId.encodeURLPathPart()}", null, null, PublicationWire.serializer()),
    ).map { }

    override suspend fun restoreVersion(publicationId: String, versionId: String): ShareCall<Unit> = answer(
        api.sendJson<Unit, PublicationWire>(HttpMethod.Post, "${sitePath(publicationId)}/versions/${versionId.encodeURLPathPart()}/restore", null, null, PublicationWire.serializer()),
    ).map { }

    // -----------------------------------------------------------------------------------------------------------------
    // Custom addresses and page addresses (§11.10). Moving a site and Publish again of an offline one go through
    // [publish] (its body names the address and path); granting addresses is the organization's, in `/admin`.

    /** The workspace's state for the settings side (no page). */
    private suspend fun workspaceState(): ShareCall<PublishStateResponse> = state(pageId = null)

    override suspend fun addresses(): ShareCall<WorkspaceAddresses> {
        val fromTab = tabState
        tabState = null
        val call = if (fromTab != null) ShareCall.Ok(workspaceAddressesOf(fromTab)) else workspaceState().map(::workspaceAddressesOf)
        return call.map { addresses -> addresses.copy(ungranted = ungrantedAddresses(), organizationAddressesUrl = organizationAddressesUrl) }
    }

    /**
     * Ready addresses no workspace has (2026-12-22), from the organization's address list (§11.10), which answers its
     * Owners and Admins only; empty for anyone else, on failure, or without [administeredOrganizationId].
     */
    private suspend fun ungrantedAddresses(): List<PublishAddress> {
        val organizationId = administeredOrganizationId ?: return emptyList()
        val result = api.getJson("/api/v1/orgs/${organizationId.encodeURLPathPart()}/publish/addresses", io.hiki.core.publish.OrgAddressesResponse.serializer())
        val view = (result as? AccountApiResult.Success)?.value ?: return emptyList()
        return view.addresses.filter { it.state == io.hiki.core.publish.AddressStates.READY && it.workspaceId == null }.map { PublishAddress(it.id, it.host) }
    }

    /** `/p/` paths are one word and go through the slug check; a custom address's through `…/publish/path-check`. */
    override suspend fun checkSitePath(addressId: String?, path: String, publicationId: String?): ShareCall<SitePathCheck> {
        if (addressId == null) {
            return checkSlug(path, publicationId).map { check ->
                SitePathCheck(
                    when {
                        check.ok -> null
                        check.reason == PathCheckReasons.RESERVED -> PathClash.Reserved
                        check.reason == PathCheckReasons.INVALID -> PathClash.Invalid
                        else -> PathClash.Taken
                    },
                )
            }
        }
        return pathCheck(addressId, path, publicationId, pageId = null).map { check -> SitePathCheck(clashOf(addressId, path, check)) }
    }

    private suspend fun pathCheck(addressId: String?, path: String, publicationId: String?, pageId: String?): ShareCall<PathCheckResponse> {
        val query = buildList {
            if (addressId != null) add("address=${addressId.encodeURLParameter()}")
            add("path=${path.encodeURLParameter()}")
            if (publicationId != null) add("publication=${publicationId.encodeURLParameter()}")
            if (pageId != null) add("page=${pageId.encodeURLParameter()}")
        }.joinToString("&")
        return answer(api.getJson("$base/path-check?$query", PathCheckResponse.serializer()))
    }

    /** The server's path check as the Path field words it (§11.2); titles the caller can't see stay empty. */
    private fun clashOf(addressId: String, path: String, check: PathCheckResponse): PathClash? {
        if (check.ok) return null
        val clash = check.clash
        val title = clash?.title.orEmpty()
        return when (check.reason) {
            PathCheckReasons.INVALID -> PathClash.Invalid
            PathCheckReasons.NOT_GRANTED -> PathClash.NotGranted
            PathCheckReasons.OVERLAPS_SITE -> PathClash.Overlap(path, title, clash?.path.orEmpty())
            // The bare host's own page addresses overlapping another site: publishing assigns them around it.
            PathCheckReasons.OVERLAPS_PAGE -> if (clash?.kind == "site") null else PathClash.Page(clash?.path ?: path, title, bareHostSiteName(addressId))
            else -> if (path.isEmpty()) PathClash.BareHost(title, hostOf(addressId)) else PathClash.Site(clash?.path ?: path, title)
        }
    }

    private fun hostOf(addressId: String): String = latestState?.addresses?.firstOrNull { it.id == addressId }?.host.orEmpty()

    /** The name of the site at [addressId]'s bare host (the address is this workspace's alone, so its sites are too). */
    private fun bareHostSiteName(addressId: String): String =
        latestState?.sites?.firstOrNull { it.addressId == addressId && it.sitePath.isEmpty() }?.siteName.orEmpty()

    override suspend fun publicSites(): ShareCall<PublicSites> = workspaceState().map { state ->
        PublicSites(
            defaultHost = state.host,
            granted = grantedOf(state.addresses),
            lastUsedAddressId = state.lastUsedAddressId,
            sites = state.sites.map { publicSiteOf(it, state.addresses, state.publicOrigin) },
            workspaceAdmin = state.role == PublishRoles.ADMIN,
            ungranted = ungrantedAddresses(),
        )
    }

    /**
     * A site's pages with their addresses. Editable by whoever manages the site: Full access on its root page (a
     * workspace Admin for a whole-workspace site), which the state for that page tells.
     */
    override suspend fun sitePages(publicationId: String): ShareCall<SitePages> {
        val state = when (val call = workspaceState()) {
            is ShareCall.Ok -> call.value
            else -> return call.map { error("unreachable") }
        }
        val site = state.sites.firstOrNull { it.id == publicationId } ?: return ShareCall.NotFound
        val rootPageId = site.rootPageId
        val managesSite = if (rootPageId == null) {
            state.role == PublishRoles.ADMIN
        } else {
            state(rootPageId).valueOrNull()?.role.let { role -> role == PublishRoles.ADMIN || role == PublishRoles.FULL }
        }
        return ShareCall.Ok(SitePages(publicationId, site.pages.map { pageAddressOf(site, it) }, editable = managesSite && site.pages.isNotEmpty()))
    }

    /**
     * `PUT {site}/pages/{pageId}/address`: at once, pinned, the old URL forwarding; [address] null unpins it (the
     * server makes it from the title again, as at publish). Refusals are worded as the editor knows them: `invalid`,
     * `pageAddressTaken` (another page of the site) or `siteClash` (another site's path).
     */
    override suspend fun setPageAddress(publicationId: String, pageId: String, address: String?): ShareCall<PageAddress> {
        val path = "${sitePath(publicationId)}/pages/${pageId.encodeURLPathPart()}/address"
        val call = answer(api.sendJson(HttpMethod.Put, path, PageAddressBody.serializer(), PageAddressBody(address), PublicationWire.serializer()))
        if (call is ShareCall.Refused) {
            return when (call.reason) {
                PublishRefusals.PATH_INVALID -> ShareCall.Refused(call.error, "invalid")
                PublishRefusals.PATH_TAKEN -> {
                    val check = address?.let { pathCheck(addressId = null, it, publicationId, pageId).valueOrNull() }
                    ShareCall.Refused(call.error, if (check?.reason == PathCheckReasons.OVERLAPS_SITE) "siteClash" else "pageAddressTaken")
                }
                else -> call
            }
        }
        return when (call) {
            is ShareCall.Ok -> {
                val site = call.value
                val page = site.pages.firstOrNull { it.pageId == pageId } ?: return ShareCall.NotFound
                ShareCall.Ok(pageAddressOf(site, page))
            }
            else -> call.map { error("unreachable") }
        }
    }

    companion object {
        /** The scheme of `/p/` sites from the server's public origin; https when it doesn't say (older servers). */
        fun schemeOf(publicOrigin: String): String = if (publicOrigin.startsWith("http://")) "http" else "https"

        /** The addresses the picker offers: granted to this workspace and Ready (the server refuses the others). */
        fun grantedOf(addresses: List<GrantedAddressWire>): List<PublishAddress> = addresses.filter { it.ready }.map { PublishAddress(it.id, it.host) }

        /** The Publish tab's Address row: the granted addresses, the last used one, and the sites on them. */
        fun workspaceAddressesOf(state: PublishStateResponse): WorkspaceAddresses = WorkspaceAddresses(
            granted = grantedOf(state.addresses),
            lastUsedAddressId = state.lastUsedAddressId,
            sites = state.sites.mapNotNull { site -> site.addressId?.let { AddressSite(site.id, it, site.sitePath, site.siteName) } },
        )

        /**
         * Where a site that lost its address was (§11.6), from its former URL `https://science.onticlabs.io/one/`; the
         * address id when that host is granted to the workspace again (the form then starts there).
         */
        fun offlineOf(site: PublicationWire, granted: List<GrantedAddressWire>): OfflineSite? {
            if (site.offlineReason == null) return null
            val former = site.offlineFrom.orEmpty().removePrefix("https://").removePrefix("http://")
            // A development server's custom addresses carry its port (`wiki.localhost:18760`); the grant names the host.
            val host = former.substringBefore('/').substringBefore(':')
            val path = former.substringAfter('/', "").trim('/')
            val since = site.offlineSince ?: site.versions.firstOrNull()?.createdAt ?: 0L
            return OfflineSite(granted.firstOrNull { it.host == host && it.ready }?.id, host, path, since)
        }

        /** A site as Public site lists it: on `/p/` or its custom address, or offline. */
        fun publicSiteOf(site: PublicationWire, granted: List<GrantedAddressWire> = emptyList(), publicOrigin: String = ""): PublicSite {
            val live = site.versions.firstOrNull { it.id == site.liveVersionId }
            val shown = live ?: site.versions.firstOrNull()
            val defaultHost = site.address.removePrefix("https://").removePrefix("http://").substringBefore("/p/")
            val custom = site.addressId != null && site.host.isNotEmpty()
            return PublicSite(
                publicationId = site.id,
                title = site.siteName,
                rootPageId = site.rootPageId,
                scope = scopeOf(site.scope),
                addressId = site.addressId,
                host = if (custom) customHostBase(site.host, publicOrigin) else site.host.ifEmpty { defaultHost },
                scheme = if (custom) customScheme(site.host, publicOrigin) else site.address.substringBefore("://", "https"),
                path = site.sitePath.ifEmpty { site.slug },
                liveLabel = live?.label,
                publishedAtEpochMillis = shown?.createdAt,
                published = site.liveVersionId != null,
                offline = offlineOf(site, granted),
                pageCount = site.pages.size,
            )
        }

        /**
         * A page of [site] with its address (flat below the site, so one level under the top page; the wire carries no
         * parents). [PublishedPageWire.slug] may hold several words when nested on a clash (§11.8.1).
         */
        fun pageAddressOf(site: PublicationWire, page: PublishedPageWire): PageAddress {
            val top = page.slug.isEmpty()
            return PageAddress(
                pageId = page.pageId,
                title = page.title,
                parentPageId = if (top) null else site.rootPageId ?: PublishBundles.SYNTHETIC_ROOT_ID,
                path = page.slug.trim('/'),
                pinned = page.pinned,
                depth = if (top) 0 else 1,
            )
        }

        /** The next version number after [label] (`v2.3` → `v2.4`, `Beta 3` → `Beta 4`); `v1.0` the first time. */
        fun nextLabel(label: String?): String {
            if (label == null) return "v1.0"
            val match = Regex("(\\d+)(\\D*)$").find(label) ?: return "$label-2"
            val number = match.groupValues[1]
            val next = (number.toLongOrNull() ?: return "$label-2") + 1
            return label.substring(0, match.range.first) + next.toString().padStart(number.length, '0') + match.groupValues[2]
        }

        fun scopeOf(name: String): PublishScope = when (name) {
            PublishScopes.PAGE -> PublishScope.Page
            PublishScopes.WORKSPACE -> PublishScope.Workspace
            else -> PublishScope.PageAndSubpages
        }

        fun scopeName(scope: PublishScope): String = when (scope) {
            PublishScope.Page -> PublishScopes.PAGE
            PublishScope.PageAndSubpages -> PublishScopes.PAGE_AND_SUBPAGES
            PublishScope.Workspace -> PublishScopes.WORKSPACE
        }

        fun availabilityOf(name: String): PublishAvailability =
            if (name == PublishAvailabilities.AVAILABLE) PublishAvailability.Available else PublishAvailability.Off(name)

        /** [Publication.slug] is the site path: the `/p/` slug, or the path on the custom address (empty: its bare host). */
        fun publicationOf(site: PublicationWire, granted: List<GrantedAddressWire> = emptyList()): Publication = Publication(
            id = site.id, slug = site.slug, scope = scopeOf(site.scope), liveVersionId = site.liveVersionId, listed = site.listed,
            propertiesShown = site.propertiesShown, address = site.address, siteName = site.siteName, language = site.language,
            addressId = site.addressId, offline = offlineOf(site, granted),
        )

        fun versionOf(version: PublishedVersionWire): PublishedVersion = PublishedVersion(
            id = version.id, label = version.label, note = version.note, createdByName = version.createdByName ?: "",
            createdAtEpochMillis = version.createdAt, pageCount = version.pageCount, address = version.address, bytes = version.bytes,
        )
    }
}
