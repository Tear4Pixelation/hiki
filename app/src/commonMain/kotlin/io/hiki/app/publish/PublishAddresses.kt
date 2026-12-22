package io.hiki.app.publish

/*
 * Custom addresses and page addresses (docs/publish.md §11, approved 2026-12-19; reference
 * Protiki/publish/publish-addresses.html): the app's models of the seam's §11 calls. A site lives at an address (a
 * host granted to the workspace, or the default `hronopik.de/p/`) and a path below it; each of its pages has a page
 * address below the site. These are app models, not wire types: `HttpPublishBackend` maps the server's answers
 * (§11.10) onto them. Granting addresses is the organization's, in the server's `/admin` pages, not the app's.
 */

/** A custom address (a host the server admin added, Ready) granted to this workspace (§11.4). */
data class PublishAddress(val id: String, val host: String)

/** A site on one of the workspace's addresses, as the address picker describes it ("Sites at /, /changelog"). */
data class AddressSite(val publicationId: String, val addressId: String?, val path: String, val title: String)

/**
 * What the Publish tab's Address row offers (§11.5): the addresses granted to this workspace (empty: the row isn't
 * shown and nothing changes), the address last used in the workspace (null: `/p/`, or nothing published yet; §11.8.6)
 * and the workspace's published sites per address.
 */
data class WorkspaceAddresses(
    val granted: List<PublishAddress>,
    val lastUsedAddressId: String?,
    val sites: List<AddressSite> = emptyList(),
    /**
     * Ready addresses the server admin added that no workspace has yet (2026-12-22): only for the organization's Owners
     * and Admins, who can grant them ([organizationAddressesUrl]); empty for everyone else.
     */
    val ungranted: List<PublishAddress> = emptyList(),
    /** The organization's Settings › Addresses in the browser, for its Owners and Admins; null otherwise. */
    val organizationAddressesUrl: String? = null,
)

/** Why a site path can't be used (§11.2, §11.8.2), named so the field can say what it clashes with. */
sealed interface PathClash {
    /** Another site of this address has this path: "`one` is already the address of the site Study One". */
    data class Site(val path: String, val siteTitle: String) : PathClash

    /** The path sits inside another site's path or around it: "`labs` overlaps the site Labs at `labs/one`". */
    data class Overlap(val path: String, val siteTitle: String, val sitePath: String) : PathClash

    /** The first word is a page address of the bare-host site: "`one` is already the address of the page One (wiki)". */
    data class Page(val word: String, val pageTitle: String, val siteTitle: String) : PathClash

    /** An empty path where another site already opens at the bare host. */
    data class BareHost(val siteTitle: String, val host: String) : PathClash

    /** Taken on `/p/` by a site this caller can't see. */
    data object Taken : PathClash

    /** Unpublished recently on `/p/` and not free yet. */
    data object Reserved : PathClash

    /** Not words of a–z, 0–9 and hyphens. */
    data object Invalid : PathClash

    /** The address isn't granted to this workspace any more (or isn't Ready). */
    data object NotGranted : PathClash
}

/** The server's answer for a site path; [clash] null when it's free. */
data class SitePathCheck(val clash: PathClash?)

/**
 * A site that went offline because its workspace lost the address (§11.6): unpublished, versions, settings and page
 * addresses kept; [host] and [path] where it was. [addressId] is that address while it is granted to this workspace
 * again (null otherwise: the server forgets the address of an offline site).
 */
data class OfflineSite(val addressId: String?, val host: String, val path: String, val sinceEpochMillis: Long)

/** One page of a site with its page address (§11.2). */
data class PageAddress(
    val pageId: String,
    val title: String,
    /** Null for the site's top page, which opens at the site's own address. */
    val parentPageId: String?,
    /** Below the site (`results`, `chapter-2/results` when nested on a clash, §11.8.1); empty for the top page. */
    val path: String,
    /** Edited by hand: kept when the title changes (§11.8.3). */
    val pinned: Boolean,
    /** What readers open now (the live version), when it differs from [path]: it changes with the next publish. */
    val publishedPath: String? = null,
    /** An earlier address of this page that forwards here (https, no scheme), shown as "… forwards here". */
    val formerAddress: String? = null,
    /** Depth below the top page (the top page 0, its children 1…), for the indented list. */
    val depth: Int = 0,
)

/** A site's pages and their addresses; [editable]: the caller may change them (Full on the site; Can edit reads). */
data class SitePages(val publicationId: String, val pages: List<PageAddress>, val editable: Boolean)

/** A site as Workspace settings → Sharing → Public site lists it (§11.5). */
data class PublicSite(
    val publicationId: String,
    val title: String,
    /** Null for a whole-workspace site. */
    val rootPageId: String?,
    val scope: PublishScope,
    /** Null: `/p/`. */
    val addressId: String?,
    /** `docs.onticlabs.io`, or `hronopik.de/p` for the default address. */
    val host: String,
    val path: String,
    /** The live version's label, null while unpublished or for a version without a number. */
    val liveLabel: String?,
    /** When the live (or, unpublished, the last) version was published. */
    val publishedAtEpochMillis: Long?,
    val published: Boolean,
    val offline: OfflineSite? = null,
    val pageCount: Int = 0,
    /** How readers reach it: https, or http on a development server (§11.11). */
    val scheme: String = "https",
) {
    /** `docs.onticlabs.io/sdk/`, `hronopik.de/p/hiki-docs/`, `docs.onticlabs.io/` (no scheme). */
    val siteBase: String get() = siteBaseOf(host, addressId, path)

    /** The full URL readers open. */
    val url: String get() = "$scheme://$siteBase"
}

/** Workspace settings → Public site: the workspace's addresses, its sites, and what the caller may do there. */
data class PublicSites(
    /** The public host of `/p/`, `hronopik.de`. */
    val defaultHost: String,
    val granted: List<PublishAddress>,
    val lastUsedAddressId: String?,
    val sites: List<PublicSite>,
    /** The caller is a workspace Admin: "Publish the whole workspace" (§11.4). */
    val workspaceAdmin: Boolean,
    /** Ready addresses no workspace has yet, for the organization's Owners and Admins ([WorkspaceAddresses.ungranted]). */
    val ungranted: List<PublishAddress> = emptyList(),
)

/** A site's address without the scheme: `host/` + `path/` on a custom address, `host/p/path/` on the default one. */
fun siteBaseOf(host: String, addressId: String?, path: String): String =
    if (addressId == null) "${host.removeSuffix("/p")}/p/${if (path.isEmpty()) "" else "$path/"}" else "$host/${if (path.isEmpty()) "" else "$path/"}"

/**
 * A custom address as readers reach it, without the scheme: `docs.onticlabs.io`, or `wiki.localhost:18760` behind a
 * private http development origin ([io.hiki.core.publish.PublishOrigins]).
 */
fun customHostBase(host: String, publicOrigin: String): String =
    io.hiki.core.publish.PublishOrigins.customAddressOrigin(host, publicOrigin).substringAfter("://")

/** A custom address's scheme: https, or http behind a private http development origin. */
fun customScheme(host: String, publicOrigin: String): String =
    io.hiki.core.publish.PublishOrigins.customAddressOrigin(host, publicOrigin).substringBefore("://")

/** The default address as the picker names it: `hronopik.de/p/`. */
fun defaultAddressLabel(host: String): String = "${host.removeSuffix("/p")}/p/"

/** A page address's words: one or more of a–z, 0–9 and hyphens, separated by `/`. */
val AddressPathPattern: Regex = Regex("[a-z0-9-]+(/[a-z0-9-]+)*")

/** The address a title gives (§3.1): lower case, accents dropped, words joined by hyphens. */
fun addressFromTitle(title: String): String {
    val folded = buildString {
        for (character in title.lowercase()) {
            append(
                when (character) {
                    'à', 'á', 'â', 'ã', 'ä', 'å' -> 'a'
                    'è', 'é', 'ê', 'ë' -> 'e'
                    'ì', 'í', 'î', 'ï' -> 'i'
                    'ò', 'ó', 'ô', 'õ', 'ö' -> 'o'
                    'ù', 'ú', 'û', 'ü' -> 'u'
                    'ç', 'č' -> 'c'
                    'ñ' -> 'n'
                    'š' -> 's'
                    'ž' -> 'z'
                    'ß' -> 's'
                    else -> character
                },
            )
        }
    }
    return folded.replace(Regex("[^a-z0-9\\s-]"), "").trim().replace(Regex("\\s+"), "-").replace(Regex("-+"), "-")
}
