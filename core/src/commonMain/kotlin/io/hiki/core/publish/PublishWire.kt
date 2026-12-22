package io.hiki.core.publish

import io.hiki.core.export.ExportBlock
import io.hiki.core.export.ExportPage
import io.hiki.core.export.ExportProperty
import io.hiki.core.markdown.ColumnAlignment
import io.hiki.core.markdown.Table
import io.hiki.core.model.PageId
import kotlinx.serialization.Serializable

/*
 * JSON wire types of publishing (docs/publish.md §2): the bundle the app uploads, and the publish API's requests and
 * answers, shared by the server and the apps. Times are epoch milliseconds.
 *
 * The bundle is **data, never HTML**: the server writes every byte of the published HTML itself (`SiteExport`),
 * escaping everything, and keeps the bundle as `model.json`, the version's source of truth.
 */

/** Values of [PublishBundle.scope]. */
object PublishScopes {
    const val PAGE: String = "page"
    const val PAGE_AND_SUBPAGES: String = "pageAndSubpages"
    const val WORKSPACE: String = "workspace"

    val all: Set<String> = setOf(PAGE, PAGE_AND_SUBPAGES, WORKSPACE)
}

/**
 * What the app uploads: the pages of the scope "as a reader" (computed values from published pages only; properties
 * only when [propertiesShown]), in depth-first order with the root first; formulas the MathML converter can't express
 * as images the app rendered ([mathFallbacks]).
 */
@Serializable
data class PublishBundle(
    val format: Int = FORMAT,
    /** One of [PublishScopes]. */
    val scope: String,
    /** The root page; null for a whole-workspace site (its root is the site's own index of the top-level pages). */
    val rootPageId: String? = null,
    val siteName: String,
    /** BCP-47 (`en`, `de-AT`). */
    val language: String,
    val propertiesShown: Boolean = false,
    /** When the app gathered the pages: the "As of" of database tables. */
    val asOf: Long,
    val pages: List<BundlePage>,
    val mathFallbacks: List<BundleMath> = emptyList(),
) {
    companion object {
        const val FORMAT: Int = 1

        /** The most pages one bundle may hold. */
        const val MAX_PAGES: Int = 5_000
    }
}

/** One page: [parentId] null for the root (and for top-level pages of a workspace site). */
@Serializable
data class BundlePage(
    val id: String,
    val parentId: String? = null,
    val title: String,
    /** The "Description" text property: published even when properties are hidden (docs/publish.md §3.5). */
    val description: String? = null,
    val properties: List<BundleProperty> = emptyList(),
    val blocks: List<BundleBlock> = emptyList(),
)

@Serializable
data class BundleProperty(val name: String, val value: String, val children: List<BundleProperty> = emptyList())

/** A block: its Markdown, or a database view resolved to a table (exactly one of the two). */
@Serializable
data class BundleBlock(val markdown: String? = null, val database: BundleDatabase? = null)

/**
 * A database block as the table its active view shows: [alignments] `start` | `center` | `end` per column, [rows]
 * with the header first; null [rows] when the view could not be evaluated. [rowPageIds] per data row (not the header):
 * the row's page, which the site links when it is published.
 */
@Serializable
data class BundleDatabase(
    val title: String,
    val alignments: List<String>? = null,
    val rows: List<List<String>>? = null,
    val rowPageIds: List<String?> = emptyList(),
)

/** A formula the app rendered: PNG bytes as base64, drawn [widthPt] × [heightPt], [depthPt] below the baseline. */
@Serializable
data class BundleMath(val latex: String, val display: Boolean, val png: String, val widthPt: Float, val heightPt: Float, val depthPt: Float = 0f)

/** Builds bundle pages from the app's export model (the tree flattened depth first, root first). */
object PublishBundles {
    fun pagesOf(root: ExportPage, rootIsSynthetic: Boolean, descriptions: Map<String, String> = emptyMap()): List<BundlePage> = buildList {
        fun visit(page: ExportPage, parentId: String?) {
            add(
                BundlePage(
                    id = page.id.value,
                    parentId = parentId,
                    title = page.title,
                    description = descriptions[page.id.value],
                    properties = page.properties.map(::propertyOf),
                    blocks = page.blocks.map(::blockOf),
                ),
            )
            page.subpages.forEach { visit(it, page.id.value) }
        }
        if (rootIsSynthetic) root.subpages.forEach { visit(it, null) } else visit(root, null)
    }

    /** The export model of [pages] (the inverse of [pagesOf]): the root (or a synthetic one titled [siteName]). */
    fun treeOf(pages: List<BundlePage>, rootPageId: String?, siteName: String): ExportPage {
        val children = pages.groupBy { it.parentId }
        fun build(page: BundlePage): ExportPage = ExportPage(
            id = PageId(page.id),
            title = page.title,
            properties = page.properties.map(::exportPropertyOf),
            blocks = page.blocks.map(::exportBlockOf),
            subpages = children[page.id].orEmpty().map(::build),
        )
        val root = rootPageId?.let { id -> pages.firstOrNull { it.id == id } }
        return root?.let(::build) ?: ExportPage(PageId(SYNTHETIC_ROOT_ID), siteName, subpages = children[null].orEmpty().map(::build))
    }

    /** A formula the app rendered, as the bundle carries it (a PNG, base64). */
    @OptIn(kotlin.io.encoding.ExperimentalEncodingApi::class)
    fun mathFallbackOf(key: io.hiki.core.export.MathKey, image: io.hiki.core.export.MathImage): BundleMath = BundleMath(
        latex = key.latex,
        display = key.display,
        png = kotlin.io.encoding.Base64.encode(io.hiki.core.export.codec.PngWriter.encode(image.image)),
        widthPt = image.widthPt,
        heightPt = image.heightPt,
        depthPt = image.depthPt,
    )

    /** The id of a workspace site's synthetic root (never a real page id: those are UUIDs). */
    const val SYNTHETIC_ROOT_ID: String = "site-root"

    private fun propertyOf(property: ExportProperty): BundleProperty =
        BundleProperty(property.name, property.value, property.children.map(::propertyOf))

    private fun exportPropertyOf(property: BundleProperty): ExportProperty =
        ExportProperty(property.name, property.value, property.children.map(::exportPropertyOf))

    private fun blockOf(block: ExportBlock): BundleBlock = when (block) {
        is ExportBlock.Text -> BundleBlock(markdown = block.markdown)
        is ExportBlock.Database -> BundleBlock(
            database = BundleDatabase(
                title = block.title,
                alignments = block.table?.alignments?.map { alignmentName(it) },
                rows = block.table?.rows,
                rowPageIds = block.rowPageIds.map { it?.value },
            ),
        )
    }

    fun exportBlockOf(block: BundleBlock): ExportBlock {
        val database = block.database ?: return ExportBlock.Text(block.markdown.orEmpty())
        val rows = database.rows
        val alignments = database.alignments
        val table = if (rows.isNullOrEmpty() || alignments == null || rows.any { it.size != alignments.size }) {
            null
        } else {
            Table(alignments.map(::alignmentOf), rows)
        }
        return ExportBlock.Database(database.title, table, database.rowPageIds.map { id -> id?.let(::PageId) })
    }

    private fun alignmentName(alignment: ColumnAlignment): String = when (alignment) {
        ColumnAlignment.Start -> "start"
        ColumnAlignment.Center -> "center"
        ColumnAlignment.End -> "end"
    }

    private fun alignmentOf(name: String): ColumnAlignment = when (name) {
        "center" -> ColumnAlignment.Center
        "end" -> ColumnAlignment.End
        else -> ColumnAlignment.Start
    }
}

// ---- The publish API (docs/publish.md §2; the app's PublishBackend). ----

/** Paths of the publish API. */
object PublishApi {
    /** `GET {workspace}/publish?page=<id>`: [PublishStateResponse]; `POST {workspace}/publish`: [PublishBody]. */
    fun workspacePath(workspaceId: String): String = "/api/v1/w/$workspaceId/publish"

    fun sitePath(workspaceId: String, publicationId: String): String = "${workspacePath(workspaceId)}/sites/$publicationId"

    /** `GET /api/v1/publish/slug?slug=…&publication=…`: [SlugCheckResponse]. */
    const val SLUG_CHECK_PATH: String = "/api/v1/publish/slug"

    /** `POST`: [MathCheckBody] → [MathCheckResponse]. */
    const val MATH_CHECK_PATH: String = "/api/v1/publish/math-check"

    /**
     * The browser page "Manage addresses" opens (docs/publish.md §11.4): the organization's Settings › Addresses for its
     * Owners and Admins; the admin account is offered Switch account, a signed-out browser the sign-in card first.
     */
    const val ORGANIZATION_ADDRESSES_PATH: String = "/admin/publishing/addresses"
}

/** Values of [PublishStateResponse.availability]. */
object PublishAvailabilities {
    const val AVAILABLE: String = "available"
    const val SERVER_OFF: String = "serverOff"
    const val ORGANIZATION_OFF: String = "organizationOff"
    const val WORKSPACE_OFF: String = "workspaceOff"
}

/** Values of [PublishStateResponse.role]. */
object PublishRoles {
    const val ADMIN: String = "admin"
    const val FULL: String = "full"
    const val READ_ONLY: String = "readOnly"
}

/** Values of [PublicationWire.status]. */
object PublicationStatuses {
    const val LIVE: String = "live"
    const val UNPUBLISHED: String = "unpublished"
}

/** The Publish tab's server state for one page, as the caller. */
@Serializable
data class PublishStateResponse(
    /** One of [PublishAvailabilities]. */
    val availability: String,
    /** One of [PublishRoles], the caller's on the page (`admin`: Full there and a workspace Admin). */
    val role: String,
    /** The public host, `hronopik.de`. */
    val host: String,
    /** The workspace's sites (the caller sees them when they can see their root; a workspace site always). */
    val sites: List<PublicationWire> = emptyList(),
    /**
     * The workspace's own "Allow publishing" (off by default), whatever the server and organization say: Settings shows
     * it even while [availability] is [PublishAvailabilities.SERVER_OFF] or [PublishAvailabilities.ORGANIZATION_OFF].
     */
    val workspaceAllowed: Boolean = false,
    /**
     * docs/publish.md §11.5: the custom addresses granted to this workspace (Ready or not; only Ready ones can be
     * chosen). Empty: the Publish tab shows no Address row.
     */
    val addresses: List<GrantedAddressWire> = emptyList(),
    /** §11.8.6: the address the workspace last published to (null: `/p/`), where a first publish starts. */
    val lastUsedAddressId: String? = null,
    /**
     * The origin `/p/` sites are served at (`https://hronopik.de`, `http://localhost:18760` on a test server), so the
     * app shows their URLs with the server's own scheme. Empty from servers before 2026-12-22 (the app assumes https).
     */
    val publicOrigin: String = "",
)

/** An address granted to the workspace, as the Publish tab's picker lists it. */
@Serializable
data class GrantedAddressWire(
    val id: String,
    /** `science.onticlabs.io`. */
    val host: String,
    /** False while the address isn't Ready (DNS): listed disabled. */
    val ready: Boolean = true,
)

@Serializable
data class PublicationWire(
    val id: String,
    val workspaceId: String,
    /** Null for a whole-workspace site. */
    val rootPageId: String? = null,
    /** One of [PublishScopes]. */
    val scope: String,
    val slug: String,
    /** One of [PublicationStatuses]. */
    val status: String,
    val liveVersionId: String? = null,
    val listed: Boolean,
    val propertiesShown: Boolean,
    val siteName: String,
    val language: String,
    /** `https://<host>/p/<slug>/`. */
    val address: String,
    /** Newest first, deleted ones left out. */
    val versions: List<PublishedVersionWire> = emptyList(),
    /** The page ids of the live version (or the newest one when unpublished), with their published address paths. */
    val pages: List<PublishedPageWire> = emptyList(),
    /** docs/publish.md §11: the custom address the site is on; null: `/p/` (then [slug] is the site slug). */
    val addressId: String? = null,
    /** The host the site is served at (`hronopik.de` for `/p/`, else the custom host). */
    val host: String = "",
    /**
     * The site path: on `/p/` the slug; on a custom address empty (the bare host) or words joined by `/`. Empty with
     * [offlineReason] set: the site lost its address and has none until it is published again.
     */
    val sitePath: String = "",
    /** Why an unpublished site is offline, one of [OfflineReasons]; null: unpublished by someone (or live). */
    val offlineReason: String? = null,
    /** The address the site was at before it went offline (`https://science.onticlabs.io/one/`), for the Publish tab. */
    val offlineFrom: String? = null,
    /** When the site went offline (with [offlineReason]), epoch milliseconds. */
    val offlineSince: Long? = null,
)

/** Values of [PublicationWire.offlineReason]. */
object OfflineReasons {
    /** The address was withdrawn, handed to another workspace or removed by the admin (§11.6). */
    const val ADDRESS_LOST: String = "addressLost"
}

@Serializable
data class PublishedVersionWire(
    val id: String,
    val label: String,
    val note: String = "",
    val createdBy: String? = null,
    val createdByName: String? = null,
    val createdAt: Long,
    val pageCount: Int,
    /** The version's own address, `https://<host>/p/<slug>/v/<label>/`. */
    val address: String,
    /** Bytes not shared with other versions of the site. */
    val bytes: Long,
)

/**
 * A page of a version: [slug] its address below the site (empty for the root; words joined by `/` when nested,
 * §11.8.1). [address] is the full URL on the site's address; [pinned]: edited by hand, so it stays when the title
 * changes (§11.8.3).
 */
@Serializable
data class PublishedPageWire(val pageId: String, val slug: String, val title: String, val address: String = "", val pinned: Boolean = false)

/** `POST {workspace}/publish`. An empty [label] lets the server pick the date. */
@Serializable
data class PublishBody(
    val label: String = "",
    val note: String = "",
    /** The site path: the `/p/` slug, or (with [addressId]) a path on that address, empty for the bare host. */
    val slug: String,
    val listed: Boolean = false,
    val bundle: PublishBundle,
    /** docs/publish.md §11: a custom address granted to the workspace; null: `/p/`. */
    val addressId: String? = null,
)

@Serializable
data class PublishResultResponse(val publication: PublicationWire, val versionId: String)

/** `PATCH {site}`: "List in search engines", applied at once. */
@Serializable
data class UpdatePublicationBody(val listed: Boolean? = null)

/**
 * `POST {site}/live`: rollback, and "Publish again" of an unpublished site. With [sitePath] set the site goes on
 * [addressId] (null: `/p/`) at that path first: needed for a site that lost its address (§11.6), optional otherwise.
 */
@Serializable
data class MakeLiveBody(val versionId: String, val addressId: String? = null, val sitePath: String? = null)

/** `PUT {site}/address`: moves a site to [addressId] (null: `/p/`) at [sitePath]; the old URLs answer 301 (§11.2). */
@Serializable
data class SiteAddressBody(val addressId: String? = null, val sitePath: String)

/**
 * `PUT {site}/pages/{pageId}/address`: a page's address edited by hand: applied at once, pinned, the old URL 301
 * (§11.8.8). [address] null (or absent): unpinned, the page follows its title again (its address made from the title
 * as at publish, the old URL 301 when that changes it).
 */
@Serializable
data class PageAddressBody(val address: String? = null)

/**
 * `GET {workspace}/publish/path-check?address=&path=&publication=&page=`: may [path] be a site path on the address (or,
 * with `page`, that page's address in `publication`)? [reason] one of [PathCheckReasons]; [clash] names what uses it.
 */
@Serializable
data class PathCheckResponse(val ok: Boolean, val reason: String? = null, val clash: PathClashWire? = null)

/**
 * What a path clashes with: [kind] `site` (another site's path) or `page` (a page address of the bare-host site there,
 * or of the same site); [path] its path; [title] the site's name or page's title when the caller may see it.
 */
@Serializable
data class PathClashWire(val kind: String, val path: String, val title: String? = null)

/** Values of [PathCheckResponse.reason]. */
object PathCheckReasons {
    const val INVALID: String = "invalid"
    const val TAKEN: String = "taken"
    const val RESERVED: String = "reserved"

    /** The path sits inside another site's path, or another site sits inside it (11.8.2). */
    const val OVERLAPS_SITE: String = "overlapsSite"

    /** The path is a page address of the bare-host site there, or a page address is another site's path (§11.2). */
    const val OVERLAPS_PAGE: String = "overlapsPage"
    const val NOT_GRANTED: String = "notGranted"
}

// ---- Addresses (docs/publish.md §11.3, §11.4): the organization's side. ----

/** Values of [OrgAddressWire.state]. */
object AddressStates {
    const val CHECKING: String = "checking"
    const val READY: String = "ready"

    /** DNS doesn't point here. */
    const val WRONG: String = "wrong"
}

/** Paths of the organization's address API (Org Owners and Admins). */
object PublishAddressApi {
    /** `GET`: [OrgAddressesResponse]. */
    fun addressesPath(orgId: String): String = "/api/v1/orgs/$orgId/publish/addresses"

    /** `PUT` [GrantAddressBody], `DELETE`: [GrantChangeResponse]. */
    fun grantPath(orgId: String, addressId: String): String = "${addressesPath(orgId)}/$addressId/grant"
}

/** A site on an address, as the grant page and the confirm dialogs list it. */
@Serializable
data class AddressSiteWire(
    val publicationId: String,
    val workspaceId: String,
    val siteName: String,
    /** `https://science.onticlabs.io/one/`. */
    val address: String,
    /** One of [PublicationStatuses]. */
    val status: String,
    val liveVersionLabel: String? = null,
    val publishedAt: Long? = null,
)

@Serializable
data class OrgAddressWire(
    val id: String,
    val host: String,
    /** One of [AddressStates]. */
    val state: String,
    /** A Ready address whose daily check found it no longer pointing here (it stays served): since when. */
    val dnsWarningSince: Long? = null,
    val workspaceId: String? = null,
    /** The workspace's name; a personal workspace reads "<owner>’s workspace". */
    val workspaceName: String? = null,
    val siteCount: Int = 0,
    val sites: List<AddressSiteWire> = emptyList(),
)

/**
 * A workspace an address can be granted to (organization workspaces and members' personal ones). [id] is the
 * workspace id, or `personal:<userId>` for a personal workspace (its id stays private, A30); the same form appears in
 * [OrgAddressWire.workspaceId], [AddressSiteWire.workspaceId] and [GrantAddressBody.workspaceId].
 */
@Serializable
data class GrantableWorkspaceWire(val id: String, val name: String, val personal: Boolean = false)

@Serializable
data class OrgAddressesResponse(
    val addresses: List<OrgAddressWire>,
    val workspaces: List<GrantableWorkspaceWire> = emptyList(),
    /** Whether the caller is an Owner (the "Add address" button is the Owners'). */
    val owner: Boolean = false,
    /** Where the server admin adds addresses: `https://<host>/admin/addresses?dialog=add`. */
    val addUrl: String = "",
)

/** `PUT …/grant`: grant (or hand over) the address to [workspaceId]. */
@Serializable
data class GrantAddressBody(val workspaceId: String)

/** The address after a grant change and the sites that went offline (empty for a first grant). */
@Serializable
data class GrantChangeResponse(val address: OrgAddressWire, val offline: List<AddressSiteWire> = emptyList())

/** One formula for [MathCheckBody]. */
@Serializable
data class BundleFormula(val latex: String, val display: Boolean)

/**
 * `POST /api/v1/publish/math-check` (signed in): which formulas the server's MathML converter can't express, so the
 * app renders only those to fallback images (the converter is server-only). At most [MAX_FORMULAS].
 */
@Serializable
data class MathCheckBody(val formulas: List<BundleFormula>) {
    companion object {
        const val MAX_FORMULAS: Int = 5_000
    }
}

/** The indexes (into [MathCheckBody.formulas]) of the formulas that need a fallback image. */
@Serializable
data class MathCheckResponse(val unsupported: List<Int>)

/** `PUT {workspace}/publish/settings` (workspace Admins): the workspace's "Allow publishing". */
@Serializable
data class PublishSettingsBody(val allowPublishing: Boolean)

/** [reason]: `taken`, `reserved`, `invalid`. */
@Serializable
data class SlugCheckResponse(val ok: Boolean, val reason: String? = null)

/** Refusal reasons of the publish API (`{"error": …, "reason": …}`). */
object PublishRefusals {
    const val LABEL_TAKEN: String = "labelTaken"
    const val LABEL_INVALID: String = "labelInvalid"
    const val SLUG_TAKEN: String = "slugTaken"
    const val SLUG_RESERVED: String = "slugReserved"
    const val SLUG_INVALID: String = "slugInvalid"
    const val NEEDS_FULL_ACCESS: String = "needsFullAccess"
    const val NEEDS_ADMIN: String = "needsAdmin"
    const val PUBLISHING_OFF: String = "publishingOff"
    const val OVER_QUOTA: String = "overQuota"
    const val TOO_LARGE: String = "tooLarge"
    const val NOT_IN_SCOPE: String = "notInScope"
    const val LIVE_VERSION: String = "liveVersion"
    const val BAD_BUNDLE: String = "badBundle"

    /** §11: the address isn't granted to this workspace (or isn't Ready). */
    const val ADDRESS_NOT_GRANTED: String = "addressNotGranted"

    /** §11: the site path or page address isn't valid, or clashes (the path check says with what). */
    const val PATH_INVALID: String = "pathInvalid"
    const val PATH_TAKEN: String = "pathTaken"

    /** §11.6: a site that lost its address needs an address and path to go live again. */
    const val NEEDS_ADDRESS: String = "needsAddress"
}
