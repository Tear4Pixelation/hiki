package io.hiki.app.publish

import com.sun.net.httpserver.HttpServer
import io.hiki.app.sharing.ShareCall
import io.hiki.core.export.ExportPage
import io.hiki.core.model.PageId
import io.hiki.core.operations.HikiJson
import io.hiki.core.publish.GrantedAddressWire
import io.hiki.core.publish.OfflineReasons
import io.hiki.core.publish.PageAddressBody
import io.hiki.core.publish.PathCheckReasons
import io.hiki.core.publish.PathCheckResponse
import io.hiki.core.publish.PathClashWire
import io.hiki.core.publish.PublicationStatuses
import io.hiki.core.publish.PublicationWire
import io.hiki.core.publish.PublishAvailabilities
import io.hiki.core.publish.PublishBody
import io.hiki.core.publish.PublishResultResponse
import io.hiki.core.publish.PublishRoles
import io.hiki.core.publish.PublishScopes
import io.hiki.core.publish.PublishStateResponse
import io.hiki.core.publish.PublishedPageWire
import io.hiki.core.publish.PublishedVersionWire
import io.hiki.storage.SyncCredentials
import io.hiki.storage.accounts.AccountHttpApi
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.KSerializer
import java.net.InetAddress
import java.net.InetSocketAddress
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * [HttpPublishBackend]'s custom addresses and page addresses (docs/publish.md §11.10, §11.11) against a recording HTTP
 * server (the JDK's, as `HttpAgentsBackendTest`): the routes each call takes, what it sends, and how the server's
 * answers and refusals reach the Publish tab's models.
 */
class HttpPublishAddressesTest {
    private class Recorded(val method: String, val path: String, val body: String)

    private val requests = ArrayList<Recorded>()

    /** "METHOD path?query" → status and JSON body. */
    private val answers = HashMap<String, Pair<Int, String>>()

    private val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
        createContext("/") { exchange ->
            val target = exchange.requestURI.rawPath + (exchange.requestURI.rawQuery?.let { "?$it" } ?: "")
            val body = exchange.requestBody.readBytes().decodeToString()
            synchronized(requests) { requests += Recorded(exchange.requestMethod, target, body) }
            val (status, text) = answers["${exchange.requestMethod} $target"] ?: (404 to """{"error":"notFound"}""")
            exchange.responseHeaders.add("Content-Type", "application/json")
            val bytes = text.encodeToByteArray()
            exchange.sendResponseHeaders(status, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        start()
    }

    private val baseUrl = "http://127.0.0.1:${server.address.port}"

    private val gatherer = object : PublishGatherer {
        override suspend fun gather(rootPageId: String, scope: PublishScope, propertiesShown: Boolean): GatheredSite =
            GatheredSite(ExportPage(PageId(rootPageId), "Study One"))
    }

    private val backend = HttpPublishBackend("w1", AccountHttpApi(baseUrl, SyncCredentials.Bearer("token")), gatherer)

    private val statePath = "/api/v1/w/w1/publish"

    @AfterTest
    fun stop() = server.stop(0)

    private fun <Value> answer(method: String, path: String, serializer: KSerializer<Value>, value: Value) {
        answers["$method $path"] = 200 to HikiJson.client.encodeToString(serializer, value)
    }

    private fun refuse(method: String, path: String, reason: String) {
        answers["$method $path"] = 409 to """{"error":"notPossible","reason":"$reason"}"""
    }

    private fun sent(method: String, path: String): Recorded = requests.last { it.method == method && it.path == path }

    private fun version(id: String, label: String) = PublishedVersionWire(id, label, createdAt = 1_000L, pageCount = 2, address = "https://x/", bytes = 10)

    private fun site(
        id: String,
        name: String,
        addressId: String?,
        host: String,
        path: String,
        rootPageId: String? = "r-$id",
        pages: List<PublishedPageWire> = emptyList(),
        offlineFrom: String? = null,
    ) = PublicationWire(
        id = id, workspaceId = "w1", rootPageId = rootPageId, scope = PublishScopes.PAGE_AND_SUBPAGES, slug = path,
        status = if (offlineFrom == null) PublicationStatuses.LIVE else PublicationStatuses.UNPUBLISHED,
        liveVersionId = if (offlineFrom == null) "v-$id" else null, listed = false, propertiesShown = false, siteName = name, language = "en",
        address = if (addressId == null) "https://hronopik.de/p/$path/" else "https://$host/${if (path.isEmpty()) "" else "$path/"}",
        versions = listOf(version("v-$id", "1.0")), pages = pages, addressId = addressId, host = host, sitePath = path,
        offlineReason = offlineFrom?.let { OfflineReasons.ADDRESS_LOST }, offlineFrom = offlineFrom, offlineSince = offlineFrom?.let { 5_000L },
    )

    private val granted = listOf(GrantedAddressWire("a1", "docs.example.org"), GrantedAddressWire("a2", "help.example.org", ready = false))

    private fun state(role: String = PublishRoles.ADMIN, sites: List<PublicationWire>) = PublishStateResponse(
        availability = PublishAvailabilities.AVAILABLE, role = role, host = "hronopik.de", sites = sites, workspaceAllowed = true,
        addresses = granted, lastUsedAddressId = "a1",
    )

    @Test
    fun addressesAreTheReadyGrantedOnesWithTheirSites() = runBlocking {
        answer("GET", statePath, PublishStateResponse.serializer(), state(sites = listOf(site("p1", "API reference", "a1", "docs.example.org", ""), site("p2", "Old", null, "hronopik.de", "old"))))
        val addresses = assertIs<ShareCall.Ok<WorkspaceAddresses>>(backend.addresses()).value
        assertEquals(listOf(PublishAddress("a1", "docs.example.org")), addresses.granted, "a2 isn't Ready: the server would refuse it")
        assertEquals("a1", addresses.lastUsedAddressId)
        assertEquals(listOf(AddressSite("p1", "a1", "", "API reference")), addresses.sites)
    }

    @Test
    fun aCustomPathIsCheckedOnTheServerAndItsClashesNamed() = runBlocking {
        answer("GET", statePath, PublishStateResponse.serializer(), state(sites = listOf(site("p1", "API reference", "a1", "docs.example.org", ""))))
        backend.addresses()
        val check = "$statePath/path-check?address=a1"
        answer("GET", "$check&path=labs&publication=p9", PathCheckResponse.serializer(), PathCheckResponse(false, PathCheckReasons.OVERLAPS_SITE, PathClashWire("site", "labs/one", "Labs")))
        assertEquals(PathClash.Overlap("labs", "Labs", "labs/one"), assertIs<ShareCall.Ok<SitePathCheck>>(backend.checkSitePath("a1", "labs", "p9")).value.clash)

        answer("GET", "$check&path=", PathCheckResponse.serializer(), PathCheckResponse(false, PathCheckReasons.TAKEN, PathClashWire("site", "", null)))
        assertEquals(PathClash.BareHost("", "docs.example.org"), assertIs<ShareCall.Ok<SitePathCheck>>(backend.checkSitePath("a1", "", null)).value.clash)

        answer("GET", "$check&path=one", PathCheckResponse.serializer(), PathCheckResponse(false, PathCheckReasons.OVERLAPS_PAGE, PathClashWire("page", "one", "One")))
        assertEquals(PathClash.Page("one", "One", "API reference"), assertIs<ShareCall.Ok<SitePathCheck>>(backend.checkSitePath("a1", "one", null)).value.clash)

        answer("GET", "$check&path=sdk", PathCheckResponse.serializer(), PathCheckResponse(false, PathCheckReasons.TAKEN, PathClashWire("site", "sdk", "SDK guide")))
        assertEquals(PathClash.Site("sdk", "SDK guide"), assertIs<ShareCall.Ok<SitePathCheck>>(backend.checkSitePath("a1", "sdk", null)).value.clash)

        answer("GET", "$check&path=free", PathCheckResponse.serializer(), PathCheckResponse(true))
        assertNull(assertIs<ShareCall.Ok<SitePathCheck>>(backend.checkSitePath("a1", "free", null)).value.clash)

        answer("GET", "$check&path=gone", PathCheckResponse.serializer(), PathCheckResponse(false, PathCheckReasons.NOT_GRANTED))
        assertEquals(PathClash.NotGranted, assertIs<ShareCall.Ok<SitePathCheck>>(backend.checkSitePath("a1", "gone", null)).value.clash)
    }

    @Test
    fun publishSendsTheAddressAndPath() = runBlocking {
        val published = site("p1", "Study One", "a1", "docs.example.org", "one")
        answer("POST", statePath, PublishResultResponse.serializer(), PublishResultResponse(published, "v-p1"))
        val request = PublishRequest("r-p1", PublishScope.PageAndSubpages, "1.0", "", "one", false, false, "Study One", "en", addressId = "a1")
        assertIs<ShareCall.Ok<PublishedVersion>>(backend.publish(request))
        val body = HikiJson.client.decodeFromString(PublishBody.serializer(), sent("POST", statePath).body)
        assertEquals("a1", body.addressId)
        assertEquals("one", body.slug)
    }

    @Test
    fun aRefusedPathOnPublishReachesTheTabAsItsReason() = runBlocking {
        refuse("POST", statePath, "pathTaken")
        val request = PublishRequest("r-p1", PublishScope.PageAndSubpages, "1.0", "", "one", false, false, "Study One", "en", addressId = "a1")
        assertEquals("pathTaken", assertIs<ShareCall.Refused>(backend.publish(request)).reason)
    }

    @Test
    fun publicSiteListsCustomAndOfflineSites() = runBlocking {
        val offline = site("p3", "Field notes", null, "hronopik.de", "", offlineFrom = "https://docs.example.org/field/")
        answer("GET", statePath, PublishStateResponse.serializer(), state(sites = listOf(site("p1", "SDK guide", "a1", "docs.example.org", "sdk"), offline)))
        val sites = assertIs<ShareCall.Ok<PublicSites>>(backend.publicSites()).value
        assertEquals(listOf(PublishAddress("a1", "docs.example.org")), sites.granted)
        assertTrue(sites.workspaceAdmin)
        val sdk = sites.sites.first { it.publicationId == "p1" }
        assertEquals("docs.example.org/sdk/", sdk.siteBase)
        assertTrue(sdk.published)
        val lost = sites.sites.first { it.publicationId == "p3" }
        assertFalse(lost.published)
        assertEquals(OfflineSite("a1", "docs.example.org", "field", 5_000L), lost.offline, "granted again: Publish again starts there")
    }

    @Test
    fun pageAddressesAreEditableByWhoeverManagesTheSite() = runBlocking {
        val pages = listOf(PublishedPageWire("r-p1", "", "Study One"), PublishedPageWire("g1", "results", "Results", pinned = true))
        answer("GET", statePath, PublishStateResponse.serializer(), state(role = PublishRoles.READ_ONLY, sites = listOf(site("p1", "Study One", "a1", "docs.example.org", "one", pages = pages))))
        answer("GET", "$statePath?page=r-p1", PublishStateResponse.serializer(), state(role = PublishRoles.FULL, sites = emptyList()))
        val sitePages = assertIs<ShareCall.Ok<SitePages>>(backend.sitePages("p1")).value
        assertTrue(sitePages.editable, "Full access on the root manages a page site")
        val results = sitePages.pages.first { it.pageId == "g1" }
        assertEquals("results", results.path)
        assertTrue(results.pinned)
        assertNull(sitePages.pages.first { it.pageId == "r-p1" }.parentPageId)

        answer("GET", "$statePath?page=r-p1", PublishStateResponse.serializer(), state(role = PublishRoles.READ_ONLY, sites = emptyList()))
        assertFalse(assertIs<ShareCall.Ok<SitePages>>(backend.sitePages("p1")).value.editable, "Can edit reads the addresses")
    }

    @Test
    fun aPageAddressIsSavedAndItsRefusalsWorded() = runBlocking {
        val pages = listOf(PublishedPageWire("r-p1", "", "Study One"), PublishedPageWire("g1", "results", "Results"))
        answer("GET", statePath, PublishStateResponse.serializer(), state(sites = listOf(site("p1", "Study One", "a1", "docs.example.org", "one", pages = pages))))
        val route = "$statePath/sites/p1/pages/g1/address"
        val saved = site("p1", "Study One", "a1", "docs.example.org", "one", pages = listOf(pages[0], PublishedPageWire("g1", "findings", "Results", pinned = true)))
        answer("PUT", route, PublicationWire.serializer(), saved)
        val updated = assertIs<ShareCall.Ok<PageAddress>>(backend.setPageAddress("p1", "g1", "findings")).value
        assertEquals("findings", updated.path)
        assertTrue(updated.pinned)
        assertEquals("findings", HikiJson.client.decodeFromString(PageAddressBody.serializer(), sent("PUT", route).body).address)

        // Cleared: the unpin request (no address), and the page follows its title again as the server answers.
        val following = site("p1", "Study One", "a1", "docs.example.org", "one", pages = listOf(pages[0], PublishedPageWire("g1", "results", "Results", pinned = false)))
        answer("PUT", route, PublicationWire.serializer(), following)
        val unpinned = assertIs<ShareCall.Ok<PageAddress>>(backend.setPageAddress("p1", "g1", null)).value
        val unpinBody = sent("PUT", route).body
        assertNull(HikiJson.client.decodeFromString(PageAddressBody.serializer(), unpinBody).address, unpinBody)
        assertFalse("results" in unpinBody, "no address of its own: $unpinBody")
        assertEquals("results", unpinned.path)
        assertFalse(unpinned.pinned)

        refuse("PUT", route, "pathTaken")
        answer("GET", "$statePath/path-check?path=labs&publication=p1&page=g1", PathCheckResponse.serializer(), PathCheckResponse(false, PathCheckReasons.OVERLAPS_SITE, PathClashWire("site", "labs", "Labs")))
        assertEquals("siteClash", assertIs<ShareCall.Refused>(backend.setPageAddress("p1", "g1", "labs")).reason)
        answer("GET", "$statePath/path-check?path=methods&publication=p1&page=g1", PathCheckResponse.serializer(), PathCheckResponse(false, PathCheckReasons.TAKEN, PathClashWire("page", "methods", "Methods")))
        assertEquals("pageAddressTaken", assertIs<ShareCall.Refused>(backend.setPageAddress("p1", "g1", "methods")).reason)
        refuse("PUT", route, "pathInvalid")
        assertEquals("invalid", assertIs<ShareCall.Refused>(backend.setPageAddress("p1", "g1", "x")).reason)
    }

    /**
     * A page in a "page and subpages" site and in the whole-workspace site names both ("Also in"); the whole-workspace
     * site is the workspace's first page's own, and "Open" from the others leads there (2026-12-22).
     */
    @Test
    fun aPageInTwoSitesNamesBothAndTheWorkspaceSiteBelongsToTheFirstPage() = runBlocking {
        val firstPageGatherer = object : PublishGatherer by gatherer {
            override suspend fun firstPageId(): String = "first"
        }
        val workspaceBackend = HttpPublishBackend("w1", AccountHttpApi(baseUrl, SyncCredentials.Bearer("token")), firstPageGatherer)
        val pageSite = site("p1", "Handbook", null, "hronopik.de", "handbook", rootPageId = "r-p1", pages = listOf(PublishedPageWire("r-p1", "", "Handbook"), PublishedPageWire("child", "intro", "Intro")))
        val workspaceSite = site("w", "Ontic Labs", null, "hronopik.de", "ontic", rootPageId = null, pages = listOf(PublishedPageWire("first", "", "Welcome"), PublishedPageWire("child", "intro", "Intro")))
            .copy(scope = PublishScopes.WORKSPACE)
        for (page in listOf("child", "first")) {
            answer("GET", "$statePath?page=$page", PublishStateResponse.serializer(), state(sites = listOf(pageSite, workspaceSite)).copy(publicOrigin = "http://localhost:18760"))
        }
        val child = assertIs<ShareCall.Ok<PublishTab>>(workspaceBackend.publishTab("child")).value
        assertEquals("p1", child.coveredBy?.publicationId)
        assertEquals(listOf("w"), child.alsoIn.map { it.publicationId })
        assertEquals("first", child.alsoIn.single().rootPageId, "the whole-workspace site opens on the first page")
        assertTrue(child.alsoIn.single().wholeWorkspace)
        assertEquals("http", child.defaultScheme)
        val first = assertIs<ShareCall.Ok<PublishTab>>(workspaceBackend.publishTab("first")).value
        assertEquals("w", first.publication?.id, "the first page's Publish tab is the whole-workspace site's (Unpublish there)")
    }

    /** An Owner or Admin learns of Ready addresses no workspace has yet, from the organization's list (2026-12-22). */
    @Test
    fun ungrantedReadyAddressesReachOrganizationAdminsOnly() = runBlocking {
        answer("GET", statePath, PublishStateResponse.serializer(), state(sites = emptyList()))
        answer(
            "GET", "/api/v1/orgs/o1/publish/addresses", io.hiki.core.publish.OrgAddressesResponse.serializer(),
            io.hiki.core.publish.OrgAddressesResponse(
                listOf(
                    io.hiki.core.publish.OrgAddressWire("a1", "docs.example.org", io.hiki.core.publish.AddressStates.READY, workspaceId = "w1"),
                    io.hiki.core.publish.OrgAddressWire("a3", "wiki.localhost", io.hiki.core.publish.AddressStates.READY),
                    io.hiki.core.publish.OrgAddressWire("a4", "new.example.org", io.hiki.core.publish.AddressStates.CHECKING),
                ),
            ),
        )
        val ownerBackend = HttpPublishBackend(
            "w1", AccountHttpApi(baseUrl, SyncCredentials.Bearer("token")), gatherer,
            administeredOrganizationId = "o1", organizationAddressesUrl = "$baseUrl/admin/publishing/addresses",
        )
        val addresses = assertIs<ShareCall.Ok<WorkspaceAddresses>>(ownerBackend.addresses()).value
        assertEquals(listOf(PublishAddress("a3", "wiki.localhost")), addresses.ungranted)
        assertEquals("$baseUrl/admin/publishing/addresses", addresses.organizationAddressesUrl)
        val asked = requests.count { it.path.startsWith("/api/v1/orgs/") }
        assertEquals(emptyList(), assertIs<ShareCall.Ok<WorkspaceAddresses>>(backend.addresses()).value.ungranted, "a member: nothing shown")
        assertEquals(asked, requests.count { it.path.startsWith("/api/v1/orgs/") }, "nor asked")
    }

    /** A development server (http origin with a port on a private host) serves custom addresses on http with its port. */
    @Test
    fun customAddressesOnADevelopmentServerKeepItsSchemeAndPort() {
        assertEquals("http://wiki.localhost:18760", io.hiki.core.publish.PublishOrigins.customAddressOrigin("wiki.localhost", "http://localhost:18760"))
        assertEquals("https://wiki.example.org", io.hiki.core.publish.PublishOrigins.customAddressOrigin("wiki.example.org", "https://hronopik.de"))
        assertEquals("https://wiki.example.org", io.hiki.core.publish.PublishOrigins.customAddressOrigin("wiki.example.org", "http://hronopik.de:8080"), "a public http origin: no")
        assertEquals("http://wiki.localhost:18760/one/", io.hiki.core.publish.PublishOrigins.customSiteUrl("wiki.localhost", "one", "http://192.168.0.51:18760"))
        val site = HttpPublishBackend.publicSiteOf(site("p1", "Docs", "a1", "wiki.localhost", ""), publicOrigin = "http://localhost:18760")
        assertEquals("http://wiki.localhost:18760/", site.url)
        val offline = HttpPublishBackend.offlineOf(site("p2", "Old", null, "", "", offlineFrom = "http://docs.example.org:18760/one/"), granted)
        assertEquals("docs.example.org", offline?.host)
        assertEquals("a1", offline?.addressId)
    }
}
