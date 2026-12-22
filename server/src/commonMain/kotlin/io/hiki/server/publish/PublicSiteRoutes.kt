package io.hiki.server.publish

import io.hiki.core.publish.PublicationStatuses
import io.hiki.core.publish.SiteHead
import io.hiki.core.publish.SiteMaps
import io.hiki.core.publish.SitePages
import io.hiki.core.publish.SiteScript
import io.hiki.core.publish.SiteSlugs
import io.hiki.core.publish.SiteStyles
import io.hiki.server.accounts.Accounts
import io.hiki.server.accounts.AccountsSql
import io.hiki.server.accounts.AuthAssets
import io.hiki.server.crypto.sha256
import io.hiki.server.crypto.toHex
import io.hiki.server.publish.AddressStore.address
import io.hiki.server.publish.PublishStore.file
import io.hiki.server.publish.PublishStore.firstSeen
import io.hiki.server.publish.PublishStore.listedPublications
import io.hiki.server.publish.PublishStore.offlineSitesOn
import io.hiki.server.publish.PublishStore.pageBySlug
import io.hiki.server.publish.PublishStore.pageOfEarlierSlug
import io.hiki.server.publish.PublishStore.pagesOf
import io.hiki.server.publish.PublishStore.publication
import io.hiki.server.publish.PublishStore.publicationBySlug
import io.hiki.server.publish.PublishStore.publicationsOn
import io.hiki.server.publish.PublishStore.retiredPaths
import io.hiki.server.publish.PublishStore.retiredSlugOwner
import io.hiki.server.publish.PublishStore.version
import io.hiki.server.publish.PublishStore.versionByLabel
import io.hiki.server.publish.PublishStore.versionsOf
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.decodeURLPart
import io.ktor.http.toHttpDate
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.util.date.GMTDate
import kotlinx.coroutines.sync.withLock
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes

/**
 * The published sites (docs/publish.md §2.3, §3, §11.7): anonymous, read-only, sessionless. A request resolves the site
 * in `accounts.db`, picks the version (live, or `/v/<label>`), and streams a stored file; no workspace is opened, no
 * cookie is read or set, no ACL is checked (a stored file is public by construction: unpublishing removes the pointer).
 *
 * On the server's own host ([publicSiteRoutes]):
 *
 * | Path | Answer |
 * |---|---|
 * | `/robots.txt` | `Allow: /p/`, `Disallow: /`, one `Sitemap:` per listed site |
 * | `/_hiki/site/hiki-site.<hash>.css` | the reader's stylesheet |
 * | `/p/<slug>` | 301 to `/p/<slug>/` (one form) |
 * | `/p/<slug>/[v/<label>/]` , `…/<page>` | the page: canonical (live) or `noindex, follow` (older), `noindex, nofollow` (unlisted) |
 * | `…/_f/<hash>.<ext>` | an image (immutable) |
 * | `…/search?q=` | the script-free search results (`noindex`) |
 * | `/p/<slug>/sitemap.xml` | the live pages of a listed site |
 *
 * On a Ready custom address ([serveAddress], from [CustomHostSites] before any app route): its sites at their paths
 * (`/` and `/<path>/` with the same paths below them), `/robots.txt` (`Allow: /`, a `Sitemap:` per listed site there),
 * each site's `sitemap.xml`, `/_hiki/site/…`; anything else 404.
 *
 * Status codes: 410 for an unpublished site (90 days, the slug reserved), a deleted version or a page removed from the
 * site; 301 from a page's or the site's earlier address (also from `/p/` to a site's custom address); 404 otherwise (a
 * small page in the site's style, `noindex`).
 */
internal class PublicSites(
    private val accounts: Accounts,
    private val blobs: PublishedBlobs,
    /** The rate limit's key of a request's client (behind the proxy: the forwarded address). */
    private val clientKey: (ApplicationCall) -> String,
    clock: Clock = Clock.System,
    /** Generates a version's files again from its bundle (workspace id, version id), for a blob missing on disk. */
    private val restore: (suspend (String, String) -> Unit)? = null,
) {
    private val origin = accounts.config.publicOrigin.trimEnd('/')
    private val limiter = SiteRateLimiter(clock)

    // Latin Modern Math (GUST Font License), fetched only by pages that show <math>.
    private val mathFont = AuthAssets.decode(MATH_FONT_ASSET)
    private val mathFontHref = "$FONT_PREFIX${sha256(mathFont).toHex().take(12)}.woff2"
    private val stylesheet = SiteStyles.css(AuthAssets.fontVersion, mathFontHref).encodeToByteArray()
    private val stylesheetHash = sha256(stylesheet).toHex().take(12)
    private val stylesheetHref = "$STYLESHEET_PREFIX$stylesheetHash.css"
    private val scriptSource = "'sha256-" + Base64.encode(sha256(SiteScript.SOURCE.encodeToByteArray())) + "'"
    private val policy = "default-src 'none'; script-src $scriptSource; style-src 'self'; font-src 'self'; img-src 'self' data:; " +
        "connect-src 'self'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'"
    private val database = accounts.database

    private fun pSiteAddress(slug: String) = "$origin/p/$slug/"

    /** The site's current URL (absolute): on `/p/` or on its custom address. */
    private fun AccountsSql.siteUrlOf(publication: Publication): String? {
        val slug = publication.slug ?: return null
        val addressId = publication.addressId ?: return pSiteAddress(slug)
        val address = address(addressId)?.takeIf { it.ready } ?: return null
        return AddressService.siteUrlOf(address.host, slug, origin)
    }

    /** A version's file by path; a blob missing on disk is generated again once from the stored bundle. */
    private suspend fun read(workspaceId: String, versionId: String, path: String): ByteArray? {
        val file = database.transaction { file(versionId, path) } ?: return null
        blobs.get(file.blobHash)?.let { return it }
        val regenerate = restore ?: return null
        regenerate(workspaceId, versionId)
        val again = database.transaction { file(versionId, path) } ?: return null
        return blobs.get(again.blobHash)
    }

    private suspend fun ApplicationCall.status(code: HttpStatusCode, siteName: String?, language: String, heading: String, message: String) {
        response.header("X-Robots-Tag", "noindex")
        response.header("Content-Security-Policy", policy)
        response.header(HttpHeaders.CacheControl, "public, max-age=60")
        respondText(SitePages.status(siteName, language, stylesheetHref, heading, message), ContentType.Text.Html.withParameter("charset", "utf-8"), code)
    }

    suspend fun ApplicationCall.notFound(siteName: String? = null, language: String = "en") =
        status(HttpStatusCode.NotFound, siteName, language, "Page not found", "There is no page at this address.")

    private suspend fun ApplicationCall.gone(siteName: String? = null, language: String = "en") =
        status(HttpStatusCode.Gone, siteName, language, "No longer published", "This page was published here, but it isn’t any more.")

    /** `/robots.txt` of the server's own host: the listed `/p/` sites. */
    suspend fun robots(call: ApplicationCall) {
        val listed = database.transaction { listedPublications() }
        call.response.header(HttpHeaders.CacheControl, "public, max-age=300")
        call.respondText(SiteMaps.robots(listed.mapNotNull { it.slug?.let { slug -> pSiteAddress(slug) + "sitemap.xml" } }), ContentType.Text.Plain)
    }

    /** `/_hiki/site/…`: the stylesheet and the math font; false when [path] is neither. */
    suspend fun asset(call: ApplicationCall, path: String): Boolean {
        if (path.startsWith(STYLESHEET_PREFIX)) {
            val file = path.removePrefix(STYLESHEET_PREFIX)
            if (!file.endsWith(".css") || '/' in file) return false
            // A page stored before a server update may name an older hash: it gets the current stylesheet, briefly cached.
            val current = file == "$stylesheetHash.css"
            call.response.header(HttpHeaders.CacheControl, if (current) IMMUTABLE else "public, max-age=300")
            call.respondBytes(stylesheet, ContentType.Text.CSS.withParameter("charset", "utf-8"))
            return true
        }
        if (path == mathFontHref) {
            call.response.header(HttpHeaders.CacheControl, IMMUTABLE)
            call.respondBytes(mathFont, ContentType("font", "woff2"))
            return true
        }
        return false
    }

    /** Admits the request under the rate limits; false (and 429 answered) when over. */
    private suspend fun admit(call: ApplicationCall, isSearch: Boolean): Boolean {
        val retryAfter = limiter.admit(clientKey(call), isSearch) ?: return true
        call.response.header(HttpHeaders.RetryAfter, retryAfter.toString())
        call.respondText("Too many requests", ContentType.Text.Plain, HttpStatusCode.TooManyRequests)
        return false
    }

    private fun decode(raw: String): List<String>? = raw.split('/').map { segment ->
        try {
            segment.decodeURLPart()
        } catch (failure: Exception) {
            return null
        }
    }

    /** `/p/{segments...}` on the server's own host. */
    suspend fun servePath(call: ApplicationCall) {
        val raw = call.request.path().removePrefix("/p/")
        val segments = decode(raw) ?: return call.notFound()
        val slug = segments.first()
        if (slug.isEmpty()) return call.notFound()
        if (!admit(call, segments.lastOrNull() == "search")) return
        // `/p/<slug>` → `/p/<slug>/`.
        if (segments.size == 1) return call.respondRedirect("/p/${raw.substringBefore('/')}/", permanent = true)

        val publication = database.transaction { publicationBySlug(slug) }
        if (publication == null) {
            // An earlier slug of a site: 301 to its current URL (on `/p/` or, since §11, its custom address).
            val current = database.transaction { retiredSlugOwner(slug)?.let { publication(it) }?.takeIf { it.status == PublicationStatuses.LIVE }?.let { siteUrlOf(it) } }
            if (current != null) return call.respondRedirect(current.removePrefix(origin) + raw.substringAfter('/', ""), permanent = true)
            return call.notFound()
        }
        serveSite(call, publication, pSiteAddress(slug), "/p/$slug/", segments.drop(1))
    }

    /**
     * Any path on the Ready custom address [address] (§11.7): its sites by path (the longest site path that is a
     * word-wise prefix; else the site at the bare host), an earlier site path's 301, robots.txt, the site assets.
     */
    suspend fun serveAddress(call: ApplicationCall, address: PublishAddress) {
        val path = call.request.path()
        if (path == "/robots.txt") {
            val listed = database.transaction { listedPublications(address.id) }
            call.response.header(HttpHeaders.CacheControl, "public, max-age=300")
            return call.respondText(SiteMaps.addressRobots(listed.map { AddressService.siteUrlOf(address.host, it.slug.orEmpty(), origin) + "sitemap.xml" }), ContentType.Text.Plain)
        }
        if (path.startsWith("/_hiki/")) {
            if (!asset(call, path)) call.notFound()
            return
        }
        val raw = path.removePrefix("/")
        val segments = decode(raw) ?: return call.notFound()
        val decoded = segments.joinToString("/")
        if (!admit(call, segments.lastOrNull() == "search")) return
        val sites = database.transaction { publicationsOn(address.id) }
        val match = sites.filter { site -> val sitePath = site.slug.orEmpty(); sitePath.isNotEmpty() && (decoded == sitePath || decoded.startsWith("$sitePath/")) }
            .maxByOrNull { it.slug.orEmpty().length }
        if (match != null) {
            val sitePath = match.slug.orEmpty()
            if (decoded == sitePath) return call.respondRedirect("/$raw/", permanent = true)
            val rest = segments.drop(sitePath.count { it == '/' } + 1)
            return serveSite(call, match, AddressService.siteUrlOf(address.host, sitePath, origin), "/$sitePath/", rest)
        }
        // An earlier site path on this address: 301 to the site's current URL.
        val moved = database.transaction {
            retiredPaths(address.id).firstOrNull { (earlier, _) -> decoded == earlier || decoded.startsWith("$earlier/") }?.let { (earlier, publicationId) ->
                val owner = publication(publicationId)?.takeIf { it.status == PublicationStatuses.LIVE } ?: return@let null
                siteUrlOf(owner)?.let { url -> url + decoded.removePrefix(earlier).removePrefix("/") }
            }
        }
        if (moved != null) return call.respondRedirect(moved, permanent = true)
        val bare = sites.firstOrNull { it.slug == "" }
        if (bare != null) return serveSite(call, bare, AddressService.siteUrlOf(address.host, "", origin), "/", segments)
        // A site that went offline with its address (§11.6) answers 410 like an unpublished one, while nothing else
        // took its path (it holds no reservation: the next workspace starts clean).
        val url = io.hiki.core.publish.PublishOrigins.customAddressOrigin(address.host, origin) + "/$decoded"
        val offline = database.transaction { offlineSitesOn(io.hiki.core.publish.PublishOrigins.customAddressOrigin(address.host, origin)) }.firstOrNull { site ->
            val from = site.offlineFrom.orEmpty()
            url == from.removeSuffix("/") || url.startsWith(from)
        }
        if (offline != null) return call.gone(offline.siteName, offline.language)
        call.notFound()
    }

    /**
     * One site's answer. [siteUrl] is its absolute live URL, [basePath] the same as a path on its host (`/p/<slug>/`,
     * `/one/`, `/`); [segments] are the request's decoded path segments after the site path (`[""]` for the site's
     * root, `["installation"]`, `["chapter-2", "results"]` for a nested page address).
     */
    private suspend fun serveSite(call: ApplicationCall, publication: Publication, siteUrl: String, basePath: String, segments: List<String>) {
        val workspaceGone = accounts.workspaces.registered(publication.workspaceId) == null
        if (publication.status != PublicationStatuses.LIVE || workspaceGone) return call.gone(publication.siteName, publication.language)

        var rest = segments
        val versionId: String
        val label: String
        val versioned = rest.firstOrNull() == "v" && rest.size >= 2
        if (versioned) {
            val requested = rest[1]
            if (rest.size == 2) return call.respondRedirect(call.request.path() + "/", permanent = true)
            val version = database.transaction { versionByLabel(publication.id, requested) } ?: return call.notFound(publication.siteName, publication.language)
            if (version.deletedAt != null) return call.gone(publication.siteName, publication.language)
            versionId = version.id
            label = version.label
            rest = rest.drop(2)
        } else {
            versionId = publication.liveVersionId ?: return call.gone(publication.siteName, publication.language)
            label = database.transaction { version(versionId) }?.label.orEmpty()
        }
        val live = versionId == publication.liveVersionId
        val servedBase = if (versioned) "${siteUrl}v/${SiteSlugs.labelSegment(label)}/" else siteUrl
        val servedPath = if (versioned) "${basePath}v/${SiteSlugs.labelSegment(label)}/" else basePath
        val path = rest.joinToString("/")
        val robots = SiteHead.robots(publication.listed, live)

        when {
            path.startsWith("_f/") -> {
                val file = database.transaction { file(versionId, path) } ?: return call.notFound(publication.siteName, publication.language)
                val bytes = read(publication.workspaceId, versionId, path) ?: return call.notFound(publication.siteName, publication.language)
                call.response.header(HttpHeaders.CacheControl, IMMUTABLE)
                call.response.header("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; sandbox")
                return call.respondBytes(bytes, ContentType.parse(file.contentType))
            }
            path == "sitemap.xml" -> {
                if (versioned || !publication.listed) return call.notFound(publication.siteName, publication.language)
                val entries = database.transaction {
                    pagesOf(versionId).map { page -> SiteMaps.Entry(siteUrl + page.slug, firstSeen(publication.id, page.pageId, page.contentHash)) }
                }
                call.response.header(HttpHeaders.CacheControl, LIVE_CACHE)
                return call.respondText(SiteMaps.sitemap(entries), ContentType.Application.Xml.withParameter("charset", "utf-8"))
            }
            path == "search-index.json" -> {
                database.transaction { file(versionId, path) } ?: return call.notFound()
                val bytes = read(publication.workspaceId, versionId, path) ?: return call.notFound()
                call.response.header(HttpHeaders.CacheControl, if (versioned) IMMUTABLE else LIVE_CACHE)
                call.response.header("X-Robots-Tag", "noindex")
                return call.respondBytes(bytes, ContentType.Application.Json)
            }
            path == "search" -> {
                val query = call.request.queryParameters["q"].orEmpty().take(MAX_QUERY)
                val index = read(publication.workspaceId, versionId, "search-index.json")?.decodeToString() ?: "[]"
                val hits = SitePages.search(index, query)
                call.response.header("X-Robots-Tag", "noindex, follow")
                call.response.header("Content-Security-Policy", policy)
                call.response.header(HttpHeaders.CacheControl, "public, max-age=60")
                return call.respondText(
                    SitePages.searchResults(publication.siteName, publication.language, stylesheetHref, query, hits),
                    ContentType.Text.Html.withParameter("charset", "utf-8"),
                )
            }
        }

        val page = database.transaction { pageBySlug(versionId, path) }
        if (page == null) {
            // A page's earlier address: 301 to its current one when it is in this version; 410 when it left the site.
            val earlier = database.transaction {
                pageOfEarlierSlug(publication.id, path)?.let { pageId -> pageId to pagesOf(versionId).firstOrNull { it.pageId == pageId } }
            }
            if (earlier != null) {
                val moved = earlier.second
                return if (moved != null) call.respondRedirect(servedPath + moved.slug, permanent = true) else call.gone(publication.siteName, publication.language)
            }
            return call.notFound(publication.siteName, publication.language)
        }
        val stored = database.transaction { file(versionId, page.file) } ?: return call.notFound(publication.siteName, publication.language)
        val lastModified = database.transaction { firstSeen(publication.id, page.pageId, page.contentHash) }
        val tag = "\"${versionId.takeLast(12)}-${page.contentHash.take(16)}-${if (publication.listed) 1 else 0}-${stylesheetHash}\""
        call.response.header(HttpHeaders.ETag, tag)
        call.response.header(HttpHeaders.CacheControl, if (versioned) IMMUTABLE else LIVE_CACHE)
        lastModified?.let { call.response.header(HttpHeaders.LastModified, GMTDate(it).toHttpDate()) }
        robots?.let { call.response.header("X-Robots-Tag", it) }
        call.response.header("Content-Security-Policy", policy)
        if (call.request.headers[HttpHeaders.IfNoneMatch] == tag) return call.respondText("", status = HttpStatusCode.NotModified)
        val html = read(publication.workspaceId, versionId, stored.path)?.decodeToString() ?: return call.notFound(publication.siteName, publication.language)
        val crumbs = database.transaction {
            val pages = pagesOf(versionId).associateBy { it.pageId }
            val chain = ArrayList<SiteHead.Crumb>()
            var parent = page.parentId
            while (parent != null && chain.size < 100) {
                val ancestor = pages[parent] ?: break
                chain.add(0, SiteHead.Crumb(ancestor.slug, ancestor.title))
                parent = ancestor.parentId
            }
            chain
        }
        val versions = database.transaction { versionsOf(publication.id) }.map { version ->
            val address = if (version.id == publication.liveVersionId) basePath else "${basePath}v/${SiteSlugs.labelSegment(version.label)}/"
            SiteHead.VersionLink(version.label, address, version.id == publication.liveVersionId)
        }
        val served = SiteHead.inject(
            html,
            SiteHead.Context(
                siteUrl = siteUrl, servedBase = servedBase, slug = page.slug, title = page.title, siteName = publication.siteName,
                language = publication.language, description = page.description, firstImage = page.firstImage, crumbs = crumbs,
                live = live, listed = publication.listed, lastModified = lastModified, stylesheetHref = stylesheetHref,
                versions = versions, currentLabel = label,
            ),
        )
        call.respondText(served, ContentType.Text.Html.withParameter("charset", "utf-8"))
    }
}

/** The published sites' routes on the server's own host (the custom addresses are [CustomHostSites]'). */
internal fun Route.publicSiteRoutes(sites: PublicSites) {
    get("/robots.txt") { sites.robots(call) }
    get("$STYLESHEET_PREFIX{file}") { if (!sites.asset(call, call.request.path())) with(sites) { call.notFound() } }
    get("$FONT_PREFIX{file}") { if (!sites.asset(call, call.request.path())) with(sites) { call.notFound() } }
    get("/p/{segments...}") { sites.servePath(call) }
}

private const val STYLESHEET_PREFIX = "/_hiki/site/hiki-site."
private const val FONT_PREFIX = "/_hiki/site/fonts/latinmodern-math."
private const val MATH_FONT_ASSET = "latinmodern-math.woff2"
private const val IMMUTABLE = "public, max-age=31536000, immutable"
private const val LIVE_CACHE = "public, max-age=60, stale-while-revalidate=600"
private const val MAX_QUERY = 200

/**
 * Rate limits per client address for the public routes (docs/publish.md §3): 600 requests a minute for pages and files,
 * 60 for search (it reads the index each time). A fixed one-minute window; stale clients are forgotten.
 */
internal class SiteRateLimiter(private val clock: Clock, private val pagesPerMinute: Int = 600, private val searchesPerMinute: Int = 60) {
    private class Window(var start: Long, var pages: Int, var searches: Int)

    private val windows = HashMap<String, Window>()
    private val lock = kotlinx.coroutines.sync.Mutex()

    /** Null if admitted, else the seconds to wait. */
    suspend fun admit(client: String, search: Boolean): Long? = lock.withLock {
        val now = clock.now().toEpochMilliseconds()
        val minute = 1.minutes.inWholeMilliseconds
        if (windows.size > MAX_CLIENTS) windows.entries.removeAll { now - it.value.start >= minute }
        val window = windows.getOrPut(client) { Window(now, 0, 0) }
        if (now - window.start >= minute) {
            window.start = now
            window.pages = 0
            window.searches = 0
        }
        window.pages++
        if (search) window.searches++
        val over = window.pages > pagesPerMinute || (search && window.searches > searchesPerMinute)
        if (over) ((window.start + minute - now) / 1000).coerceAtLeast(1) else null
    }

    private companion object {
        const val MAX_CLIENTS = 10_000
    }
}
