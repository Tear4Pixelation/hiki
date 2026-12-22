package io.hiki.app.publish

import io.hiki.app.sharing.ShareCall
import io.hiki.core.export.ExportPage
import io.hiki.core.export.MathImage
import io.hiki.core.export.MathKey

/*
 * The seam between the Publish tab of the Share dialog (docs/publish.md §1) and the server's publish API (§2, §3).
 * The tab is built against [PublishBackend] only: `HttpPublishBackend` is the real one (the workspace's server, its
 * session, plus the open session's [PublishGatherer] that turns pages into a bundle); tests and previews use a
 * TEMPORARY in-memory stub.
 *
 * Every call answers a [ShareCall] (the same answers as the share API: refused with a reason, not found, offline,
 * signed out, rate limited); nothing here throws for a server's answer.
 *
 * Publishing is "the app gathers, the server renders": the app builds the pages of the scope "as a reader" (formulas
 * and rollups from published pages only, properties only when shown), uploads them as data, and the server writes the
 * static HTML itself (core's `SiteExport`).
 */

/** The publish API of **one workspace** on its server, as the signed-in caller (null for local-only workspaces). */
interface PublishBackend {
    /** The workspace this backend publishes from. */
    val workspaceId: String

    /** Everything the Publish tab shows for [pageId], as the caller: who may publish, the site, versions, changes. */
    suspend fun publishTab(pageId: String): ShareCall<PublishTab>

    /** "Before you publish" and the page count for [scope] rooted at [pageId] (the app gathers the pages to tell). */
    suspend fun preflight(pageId: String, scope: PublishScope): ShareCall<PublishPreflight>

    /** The address check while typing; [publicationId] null for a new site. */
    suspend fun checkSlug(slug: String, publicationId: String?): ShareCall<SlugCheck>

    /**
     * Publishes for the first time or an update (a new slug, site name or language of an existing site takes effect
     * here too; a new slug 301s from the old one). Answers the new live version. Refusals: `labelTaken`, `slugTaken`,
     * `slugReserved`, `slugInvalid`, `needsFullAccess`, `needsAdmin`, `publishingOff`, `overQuota`, `tooLarge`.
     */
    suspend fun publish(request: PublishRequest): ShareCall<PublishedVersion>

    /** The diff of [pageId] between the latest version of [publicationId] and the page now. */
    suspend fun pageDiff(publicationId: String, pageId: String): ShareCall<PageDiff>

    /** "List in search engines": applied at once (headers, robots.txt, sitemap; the HTML is unchanged). */
    suspend fun setListed(publicationId: String, listed: Boolean): ShareCall<Unit>

    /** Rollback: makes an older version live. */
    suspend fun makeLive(publicationId: String, versionId: String): ShareCall<Unit>

    /** Unpublishes the site: every address answers 410, the slug stays reserved for 90 days; versions are kept. */
    suspend fun unpublish(publicationId: String): ShareCall<Unit>

    /** Deletes a version (not the live one): its address answers 410 at once. */
    suspend fun deleteVersion(publicationId: String, versionId: String): ShareCall<Unit>

    /** Undo of [deleteVersion] (within the snackbar time; works until the server purges it). */
    suspend fun restoreVersion(publicationId: String, versionId: String): ShareCall<Unit>

    // -----------------------------------------------------------------------------------------------------------------
    // Custom addresses and page addresses (§11). Publishing at an address, and Publish again of an offline site, go
    // through [publish] with [PublishRequest.addressId] and the path in [PublishRequest.slug].

    /** The addresses granted to this workspace, the one last used here, and the sites on them (§11.5). */
    suspend fun addresses(): ShareCall<WorkspaceAddresses>

    /**
     * Checks [path] on [addressId] (null: `/p/`) for [publicationId] (null: a new site): another site's path, an
     * overlap, a page address of the bare-host site, the bare host taken (§11.2, §11.8.2).
     */
    suspend fun checkSitePath(addressId: String?, path: String, publicationId: String?): ShareCall<SitePathCheck>

    /** Workspace settings → Public site: every site of the workspace with its address, and the offline ones (§11.5). */
    suspend fun publicSites(): ShareCall<PublicSites>

    /** A site's pages with their page addresses (the pinned ones marked). */
    suspend fun sitePages(publicationId: String): ShareCall<SitePages>

    /**
     * Sets a page's address by hand, pinned ([address] null: unpinned, it follows the title again). Takes effect at once; the old URL
     * forwards (§11.8.8). Refusals: `pageAddressTaken`, `siteClash`, `invalid`, `needsFullAccess`.
     */
    suspend fun setPageAddress(publicationId: String, pageId: String, address: String?): ShareCall<PageAddress>

    // Granting addresses to workspaces (§11.4) is the organization's Owners' and Admins', in the server's `/admin`
    // pages (Settings › Addresses), which Workspace settings → Public site links to; the app doesn't call it.
}

/** What to publish (§1 "What to publish"). */
enum class PublishScope { Page, PageAndSubpages, Workspace }

data class PublishTab(
    val availability: PublishAvailability,
    /** Admin may also publish the workspace; ReadOnly (Can edit / Can view) sees the site but can't publish. */
    val role: PublishRole,
    /** The public host, `hronopik.de`. */
    val host: String,
    /** Pages each scope covers; Workspace absent when the caller isn't a workspace Admin. */
    val scopePageCounts: Map<PublishScope, Int>,
    /** The site rooted at this page (or the workspace site when this page is the workspace's root view). */
    val publication: Publication?,
    /** This page is inside another page's (or the workspace's) published site. */
    val coveredBy: CoveringSite?,
    /** Newest first, including the versions of an unpublished site. */
    val versions: List<PublishedVersion>,
    /** Since the latest version. */
    val changes: List<PageChange>,
    /** The next number (`v2.4`); `v1.0` the first time. */
    val suggestedLabel: String,
    /** From the title, the first time. */
    val suggestedSlug: String,
    /** The root page's title (the workspace name for a workspace site). */
    val suggestedSiteName: String,
    /** BCP-47, the publisher's app language. */
    val defaultLanguage: String,
    /** The scheme `/p/` sites are served with (the server's public origin: `http` on a test server); custom addresses are https. */
    val defaultScheme: String = "https",
    /** The server's public origin (empty from older servers): custom addresses are http with its port behind a private http one. */
    val publicOrigin: String = "",
    /**
     * The other published sites this page is also part of (2026-12-22), besides [publication] or [coveredBy]: a page of
     * a "page and subpages" site that a whole-workspace site covers too.
     */
    val alsoIn: List<CoveringSite> = emptyList(),
)

sealed interface PublishAvailability {
    data object Available : PublishAvailability

    /** [reason]: `localOnly`, `serverOff`, `organizationOff`, `workspaceOff`. */
    data class Off(val reason: String) : PublishAvailability
}

enum class PublishRole { Admin, Full, ReadOnly }

data class Publication(
    val id: String,
    val slug: String,
    val scope: PublishScope,
    /** Null: unpublished (the versions are kept). */
    val liveVersionId: String?,
    val listed: Boolean,
    val propertiesShown: Boolean,
    /** The full https address of the site's root. */
    val address: String,
    val siteName: String,
    /** BCP-47. */
    val language: String,
    /** The custom address the site is on (§11); null: `/p/`, the site path then being [slug]. */
    val addressId: String? = null,
    /** Offline since its workspace lost the address (§11.6); then [liveVersionId] is null. */
    val offline: OfflineSite? = null,
)

data class CoveringSite(
    val rootPageId: String,
    val rootTitle: String,
    val liveLabel: String?,
    val pageAddress: String?,
    /** The covering site, for this page's address in it (§11.5). */
    val publicationId: String? = null,
    /** A whole-workspace site: [rootPageId] is the workspace's first page (or the synthetic root where unknown). */
    val wholeWorkspace: Boolean = false,
)

data class PublishedVersion(
    val id: String,
    val label: String,
    val note: String,
    val createdByName: String,
    val createdAtEpochMillis: Long,
    val pageCount: Int,
    /** The `/v/<label>` address; for the live one the site's address. */
    val address: String,
    /** Bytes not shared with other versions (what this version adds to the quota). */
    val bytes: Long,
)

data class PageChange(
    val pageId: String,
    val title: String,
    val kind: ChangeKind,
    /** Changed blocks. */
    val changeCount: Int,
    val previousTitle: String?,
    val lastEditedByName: String?,
    val lastEditedAtEpochMillis: Long?,
)

/** Removed: moved out of the scope or no longer visible to the publisher. */
enum class ChangeKind { Edited, New, Renamed, Trashed, Removed }

data class PageDiff(val title: String, val lines: List<DiffLine>)

data class DiffLine(val kind: DiffKind, val text: String)

enum class DiffKind { Same, Added, Removed }

data class PublishPreflight(
    val pageCount: Int,
    val unpublishedLinks: List<UnpublishedLink>,
    val databaseCount: Int,
    val imageCount: Int,
    val imagesWithoutAlt: Int,
    val imageBytes: Long,
    /** Formulas the MathML converter can't express; they are published as images rendered by the app. */
    val formulasAsImages: Int,
    /** The pages of the scope in scope order, root first (the first publish lists them). */
    val pages: List<PreflightPage> = emptyList(),
    /** Pages embedded but not published (docs/embeds.md §6.3): publishing asks first ("Some embedded pages aren't published"). */
    val unpublishedEmbeds: List<UnpublishedEmbedSource> = emptyList(),
)

data class PreflightPage(val pageId: String, val title: String, val iconKey: String?, val unpublishedLinks: Int, val databases: Int)

data class UnpublishedLink(val label: String, val fromPageId: String, val fromTitle: String, val toTitle: String)

/** [reason]: `taken`, `reserved` (90 days after an unpublish), `invalid`. */
data class SlugCheck(val ok: Boolean, val reason: String?)

data class PublishRequest(
    val pageId: String,
    val scope: PublishScope,
    val label: String,
    val note: String,
    val slug: String,
    val propertiesShown: Boolean,
    val listed: Boolean,
    val siteName: String,
    /** BCP-47. */
    val language: String,
    /** A custom address granted to the workspace (§11.5); null: `/p/`. [slug] is the site path there (may be empty on one). */
    val addressId: String? = null,
)

/**
 * The open session's side of publishing: resolves the pages of a scope into [ExportPage]s "as a reader" (the app's
 * `ExportPageBuilder`) and renders the formulas the MathML converter can't handle. `HttpPublishBackend` uses it to
 * build the bundle it uploads, the change list and the "Before you publish" checks.
 */
interface PublishGatherer {
    suspend fun gather(rootPageId: String, scope: PublishScope, propertiesShown: Boolean): GatheredSite

    /**
     * Fallback images for [keys], the formulas the server's MathML converter can't express (the server says which:
     * `POST /api/v1/publish/math-check`). Default: none (the site then shows their LaTeX as code).
     */
    suspend fun renderMath(keys: Set<MathKey>): Map<MathKey, MathImage> = emptyMap()

    /** How many pages [scope] covers (a whole workspace: its pages, without the site's index). */
    /**
     * The workspace's first page (the top of the page tree), where the whole-workspace site shows as the page's own in
     * the Publish tab (2026-12-22); null where unknown (the site then shows as covering every page).
     */
    suspend fun firstPageId(): String? = null

    suspend fun pageCount(rootPageId: String, scope: PublishScope): Int {
        val pages = gather(rootPageId, scope, propertiesShown = false).root.allPages().size
        return if (scope == PublishScope.Workspace) pages - 1 else pages
    }
}

/**
 * The gatherer of a [PublishBackend] used outside an open session (Workspace settings → Public site): it lists sites
 * and edits page addresses, never publishes, so gathering pages is refused.
 */
object NoPagesGatherer : PublishGatherer {
    override suspend fun gather(rootPageId: String, scope: PublishScope, propertiesShown: Boolean): GatheredSite =
        error("Workspace settings doesn't publish: open Share → Publish for that")
}

/**
 * The gathered pages: [root] with its published subpages ([ExportPage.subpages]; for a workspace a synthetic root
 * whose subpages are the top-level pages), [description] per page id (the "Description" text property, published even
 * when properties are hidden), [mathFallbacks] for the formulas only images can show, and per page what the gatherer
 * knows about its last edit.
 */
data class GatheredSite(
    val root: ExportPage,
    val description: Map<String, String> = emptyMap(),
    val mathFallbacks: Map<MathKey, MathImage> = emptyMap(),
    val lastEdits: Map<String, PageEdit> = emptyMap(),
    /** Pages of the scope now in the trash (for [ChangeKind.Trashed]). */
    val trashedPageIds: Set<String> = emptySet(),
    /** Page icon keys by page id, where a page has one. */
    val icons: Map<String, String> = emptyMap(),
    /** Pages the site's pages embed that aren't part of it (docs/embeds.md §6.3). */
    val unpublishedEmbeds: List<UnpublishedEmbedSource> = emptyList(),
)

/**
 * A page embedded by the site but not published with it: [title] null when the publisher can't open it (counted, not
 * named); [path] its ancestors' titles, top first.
 */
data class UnpublishedEmbedSource(val pageId: String, val title: String?, val path: List<String> = emptyList())

data class PageEdit(val byName: String?, val atEpochMillis: Long?)
