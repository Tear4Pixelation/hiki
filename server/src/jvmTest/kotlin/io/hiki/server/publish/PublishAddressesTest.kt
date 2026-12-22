package io.hiki.server.publish

import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.publish.BundleBlock
import io.hiki.core.publish.BundlePage
import io.hiki.core.publish.GrantAddressBody
import io.hiki.core.publish.GrantChangeResponse
import io.hiki.core.publish.MakeLiveBody
import io.hiki.core.publish.OfflineReasons
import io.hiki.core.publish.OrgAddressesResponse
import io.hiki.core.publish.PageAddressBody
import io.hiki.core.publish.PathCheckReasons
import io.hiki.core.publish.PathCheckResponse
import io.hiki.core.publish.PublicationWire
import io.hiki.core.publish.PublishBody
import io.hiki.core.publish.PublishBundle
import io.hiki.core.publish.PublishResultResponse
import io.hiki.core.publish.PublishScopes
import io.hiki.core.publish.PublishStateResponse
import io.hiki.core.publish.SiteAddressBody
import io.hiki.core.sync.SyncApi
import io.hiki.server.TestDevice
import io.hiki.server.access.json
import io.hiki.server.access.push
import io.hiki.server.access.workspaceIds
import io.hiki.server.accounts.Actor
import io.hiki.server.accounts.AdminResult
import io.hiki.server.accounts.Browser
import io.hiki.server.accounts.GOOD_PASSWORD
import io.hiki.server.accounts.HostedServer
import io.hiki.server.accounts.ServerRole
import io.hiki.server.accounts.TEST_HOST
import io.hiki.server.accounts.browser
import io.hiki.server.accounts.firstAdminThroughSetup
import io.hiki.server.createBlock
import io.hiki.server.createPage
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * docs/publish.md §11 (custom addresses and page addresses): the admin adds hosts (DNS faked, never the network),
 * Owners grant them, sites move there with 301s from `/p/`, page addresses nest and are edited at once, losing an
 * address takes the sites offline (410, nothing forwards), the TLS ask answers Caddy only; and the leak checks: only Org
 * Owners and Admins grant, and a custom host never answers an app route.
 */
class PublishAddressesTest {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private val root = PageId.generate()
    private val child = PageId.generate()
    private val grandchild = PageId.generate()
    private val other = PageId.generate()
    private val science = "science.example.org"
    private val wrong = "wrong.example.org"

    /** DNS: the server's name and [science] point to the same address; [wrong] to another. */
    private val resolver: (String) -> List<String> = { host ->
        when (host) {
            TEST_HOST, science -> listOf("192.0.2.80")
            wrong -> listOf("198.51.100.9")
            else -> emptyList()
        }
    }

    private class Site(val server: HostedServer, val owner: Browser, val workspaceId: String, val orgId: String, val workspaceRef: String)

    private suspend fun ApplicationTestBuilder.site(): Site {
        val server = HostedServer(addressResolver = resolver)
        server.install(this)
        startApplication()
        val owner = browser()
        firstAdminThroughSetup(server, owner, "admin", GOOD_PASSWORD)
        val workspaceId = owner.workspaceIds().single()
        assertEquals(
            HttpStatusCode.OK,
            owner.push(
                workspaceId, TestDevice(),
                createPage(root, title = "Hiki docs"), createPage(child, title = "Installation", parentId = root, key = "a1"),
                createPage(grandchild, title = "Linux", parentId = child, key = "a2"), createPage(other, title = "Other", key = "a3"),
                createBlock(BlockId.generate(), root, "Welcome"),
            ).status,
            owner.lastBody,
        )
        assertEquals(HttpStatusCode.NoContent, owner.json(HttpMethod.Put, "${SyncApi.WORKSPACE_PREFIX}/$workspaceId/publish/settings", """{"allowPublishing":true}""").status)
        val orgId = server.accounts(this).database.transaction { queryOne("SELECT id FROM organizations") { it.text(0) } }!!
        val adminId = server.accounts(this).userByUsername("admin")!!.id.value
        return Site(server, owner, workspaceId, orgId, "personal:$adminId")
    }

    private fun bundle(pages: List<BundlePage>, rootId: String? = root.value, scope: String = PublishScopes.PAGE_AND_SUBPAGES) =
        PublishBundle(scope = scope, rootPageId = rootId, siteName = "Hiki docs", language = "en", asOf = 1_795_000_000_000L, pages = pages)

    private fun rootPage(title: String = "Hiki docs") = BundlePage(root.value, null, title, blocks = listOf(BundleBlock("Welcome. See [Installation](hiki:page/${child.value}).")))
    private fun childPage(title: String = "Installation") = BundlePage(child.value, root.value, title, blocks = listOf(BundleBlock("Download it.")))
    private val grandchildPage get() = BundlePage(grandchild.value, child.value, "Linux", blocks = listOf(BundleBlock("Use the AppImage.")))

    private suspend fun Site.publish(bundle: PublishBundle, slug: String, addressId: String? = null): HttpResponse =
        owner.json(HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/$workspaceId/publish", json.encodeToString(PublishBody.serializer(), PublishBody("", "", slug, false, bundle, addressId)))

    private suspend fun Site.publishOk(bundle: PublishBundle, slug: String, addressId: String? = null): PublicationWire {
        assertEquals(HttpStatusCode.OK, publish(bundle, slug, addressId).status, owner.lastBody)
        return json.decodeFromString(PublishResultResponse.serializer(), owner.lastBody).publication
    }

    /** The admin account adds [host] through `/admin/addresses`; returns the address id (from the redirect). */
    private suspend fun Site.adminAdds(host: String): String {
        owner.get("/admin/addresses")
        val added = owner.post("/admin/addresses", mapOf("host" to host))
        assertEquals(HttpStatusCode.SeeOther, added.status, owner.lastBody)
        return assertNotNull(Regex("id=([0-9a-f-]{36})").find(added.headers[HttpHeaders.Location].orEmpty())).groupValues[1]
    }

    private suspend fun Site.grant(addressId: String, workspace: String = workspaceRef, browser: Browser = owner): HttpResponse =
        browser.json(HttpMethod.Put, "/api/v1/orgs/$orgId/publish/addresses/$addressId/grant", json.encodeToString(GrantAddressBody.serializer(), GrantAddressBody(workspace)))

    private fun ApplicationTestBuilder.reader(host: String): Browser = browser("203.0.113.7").also { it.host = host }

    @Test
    fun theAdminAddsHostsOnlyAndTheDnsDecidesTheState() = testApplication {
        val site = site()
        val owner = site.owner
        assertEquals(HttpStatusCode.OK, owner.get("/admin/addresses").status, owner.lastBody)
        assertTrue("Addresses" in owner.lastBody && "hiki.test/p/" in owner.lastBody, owner.lastBody)
        for ((typed, message) in listOf(
            "science.example.org/one" to "Only the host",
            "hiki.test" to "this server’s own name",
            "203.0.113.7" to "valid host name",
            "localhost" to "valid host name",
        )) {
            val refused = owner.post("/admin/addresses", mapOf("host" to typed))
            assertEquals(HttpStatusCode.UnprocessableEntity, refused.status, typed)
            assertTrue(message in owner.lastBody, "$typed: ${owner.lastBody.take(400)}")
            owner.get("/admin/addresses")
        }
        val scienceId = site.adminAdds(science)
        owner.get("/admin/addresses?dialog=result&id=$scienceId")
        assertTrue("$science is ready" in owner.lastBody, owner.lastBody)
        owner.get("/admin/addresses")
        assertEquals(HttpStatusCode.UnprocessableEntity, owner.post("/admin/addresses", mapOf("host" to science)).status, "no duplicates")
        owner.get("/admin/addresses")
        val wrongId = site.adminAdds(wrong)
        owner.get("/admin/addresses?dialog=result&id=$wrongId")
        assertTrue("Point $wrong here" in owner.lastBody, owner.lastBody)
        owner.get("/admin/addresses")
        assertTrue("DNS doesn’t point here" in owner.lastBody && "Ready" in owner.lastBody, owner.lastBody)

        // Caddy's ask: only from this machine (no forwarding headers), only Ready addresses.
        val caddy = createClient { followRedirects = false }
        assertEquals(HttpStatusCode.OK, caddy.get("/_hiki/tls/allowed?domain=$science").status)
        assertEquals(HttpStatusCode.NotFound, caddy.get("/_hiki/tls/allowed?domain=$wrong").status)
        assertEquals(HttpStatusCode.NotFound, caddy.get("/_hiki/tls/allowed?domain=$TEST_HOST").status)
        assertEquals(HttpStatusCode.NotFound, caddy.get("/_hiki/tls/allowed?domain=$science") { header("X-Forwarded-For", "203.0.113.7") }.status, "proxied: not Caddy")

        // A Ready address that stops pointing here stays Ready, with a warning; the admin audit has the events.
        val accounts = site.server.accounts(this)
        val addresses = AddressService(accounts, AddressDns(TEST_HOST, resolve = { emptyList() }), site.server.clock)
        val checked = assertNotNull(addresses.check(scienceId))
        assertEquals("ready", checked.state)
        assertNotNull(checked.warningSince)
        owner.get("/admin/addresses")
        assertTrue("stopped pointing to this server" in owner.lastBody, owner.lastBody)
        val actions = accounts.database.transaction { query("SELECT action FROM audit_events WHERE action LIKE 'publish.address%'") { it.text(0) } }
        assertTrue("publish.addressAdded" in actions && "publish.addressStateChanged" in actions, actions.toString())
    }

    @Test
    fun aSiteMovesToAGrantedAddressAndLosesItOffline() = testApplication {
        val site = site()
        val owner = site.owner
        val scienceId = site.adminAdds(science)
        val first = site.publishOk(bundle(listOf(rootPage(), childPage(), grandchildPage)), "hiki-docs")
        assertEquals("https://hiki.test/p/hiki-docs/", first.address)

        // Not granted yet: refused, and the path check says so.
        assertEquals(HttpStatusCode.Conflict, site.publish(bundle(listOf(rootPage(), childPage(), grandchildPage)), "one", scienceId).status)
        assertEquals(HttpStatusCode.OK, site.grant(scienceId).status, owner.lastBody)
        val state = json.decodeFromString(PublishStateResponse.serializer(), owner.get("${SyncApi.WORKSPACE_PREFIX}/${site.workspaceId}/publish?page=${root.value}").let { owner.lastBody })
        assertEquals(listOf(science), state.addresses.map { it.host })
        assertNull(state.lastUsedAddressId, "last used: /p/")

        // Publish to the address: canonical there, the /p/ URLs forward.
        val moved = site.publishOk(bundle(listOf(rootPage(), childPage(), grandchildPage)), "one", scienceId)
        assertEquals("https://$science/one/", moved.address)
        assertEquals(scienceId, moved.addressId)
        assertEquals(science, moved.host)
        assertEquals("https://$science/one/installation", moved.pages.single { it.pageId == child.value }.address)
        val reader = reader(science)
        assertEquals(HttpStatusCode.OK, reader.get("/one/").status, reader.lastBody)
        assertTrue("https://$science/one/" in reader.lastBody && "hiki.test" !in reader.lastBody, reader.lastBody.take(1500))
        val stylesheet = assertNotNull(Regex("/_hiki/site/hiki-site\\.[0-9a-f]+\\.css").find(reader.lastBody)).value
        assertEquals("/one/", reader.get("/one").headers[HttpHeaders.Location])
        assertEquals(HttpStatusCode.OK, reader.get("/one/installation").status)
        assertEquals(HttpStatusCode.NotFound, reader.get("/").status, "nothing at the bare host")
        assertTrue("Allow: /" in reader.get("/robots.txt").let { reader.lastBody })
        assertEquals(HttpStatusCode.OK, reader.get(stylesheet).status, "the site's assets answer on the address")
        val pReader = browser("203.0.113.8")
        val forwarded = pReader.get("/p/hiki-docs/installation")
        assertEquals(HttpStatusCode.MovedPermanently, forwarded.status)
        assertEquals("https://$science/one/installation", forwarded.headers[HttpHeaders.Location])
        val again = json.decodeFromString(PublishStateResponse.serializer(), owner.get("${SyncApi.WORKSPACE_PREFIX}/${site.workspaceId}/publish").let { owner.lastBody })
        assertEquals(scienceId, again.lastUsedAddressId)

        // Paths: no site inside another's, named; a page address may not be another site's path.
        val check = owner.get("${SyncApi.WORKSPACE_PREFIX}/${site.workspaceId}/publish/path-check?address=$scienceId&path=one/two")
        assertEquals(HttpStatusCode.OK, check.status)
        val clash = json.decodeFromString(PathCheckResponse.serializer(), owner.lastBody)
        assertFalse(clash.ok)
        assertEquals(PathCheckReasons.OVERLAPS_SITE, clash.reason)
        assertEquals("one", clash.clash?.path)
        val single = bundle(listOf(BundlePage(other.value, null, "Other")), rootId = other.value, scope = PublishScopes.PAGE)
        assertEquals(HttpStatusCode.Conflict, site.publish(single, "one/two", scienceId).status, owner.lastBody)
        assertTrue("pathTaken" in owner.lastBody, owner.lastBody)
        // A site at the bare host next to the path site.
        val bare = site.publishOk(bundle(listOf(BundlePage(other.value, null, "Other"))).copy(rootPageId = other.value, scope = PublishScopes.PAGE), "", scienceId)
        assertEquals("https://$science/", bare.address)
        assertEquals(HttpStatusCode.OK, reader.get("/").status)
        assertEquals(HttpStatusCode.OK, reader.get("/one/").status, "the path site still wins below its path")

        // Editing a page address applies at once, 301 from the old one, and stays when the title changes.
        val edited = owner.json(
            HttpMethod.Put, "${SyncApi.WORKSPACE_PREFIX}/${site.workspaceId}/publish/sites/${moved.id}/pages/${child.value}/address",
            json.encodeToString(PageAddressBody.serializer(), PageAddressBody("setup")),
        )
        assertEquals(HttpStatusCode.OK, edited.status, owner.lastBody)
        val afterEdit = json.decodeFromString(PublicationWire.serializer(), owner.lastBody)
        assertTrue(afterEdit.pages.single { it.pageId == child.value }.pinned)
        assertEquals(HttpStatusCode.OK, reader.get("/one/setup").status)
        assertEquals("/one/setup", reader.get("/one/installation").headers[HttpHeaders.Location])
        assertTrue("href=\"setup\"" in reader.get("/one/").let { reader.lastBody }, "the site links the new address")
        val renamed = site.publishOk(bundle(listOf(rootPage(), childPage("Getting started"), grandchildPage)), "one", scienceId)
        assertEquals("setup", renamed.pages.single { it.pageId == child.value }.slug, "pinned")
        val audit = site.server.accounts(this).database.transaction { query("SELECT action FROM audit_events WHERE action LIKE 'publish.%'") { it.text(0) } }
        assertTrue("publish.siteMoved" in audit && "publish.pageAddressChanged" in audit && "publish.addressGranted" in audit, audit.toString())

        // Withdrawn: both sites go offline (410), nothing forwards, versions stay; Publish again on /p/.
        val withdrawn = owner.request(HttpMethod.Delete, "/api/v1/orgs/${site.orgId}/publish/addresses/$scienceId/grant")
        assertEquals(HttpStatusCode.OK, withdrawn.status, owner.lastBody)
        val change = json.decodeFromString(GrantChangeResponse.serializer(), owner.lastBody)
        assertEquals(setOf("https://$science/one/", "https://$science/"), change.offline.map { it.address }.toSet())
        assertEquals(HttpStatusCode.Gone, reader.get("/one/setup").status)
        assertEquals(HttpStatusCode.Gone, reader.get("/").status)
        assertEquals(HttpStatusCode.NotFound, pReader.get("/p/hiki-docs/").status, "no redirect left")
        val offline = json.decodeFromString(PublishStateResponse.serializer(), owner.get("${SyncApi.WORKSPACE_PREFIX}/${site.workspaceId}/publish").let { owner.lastBody })
            .sites.single { it.id == moved.id }
        assertEquals(OfflineReasons.ADDRESS_LOST, offline.offlineReason)
        assertEquals("https://$science/one/", offline.offlineFrom)
        assertTrue((offline.offlineSince ?: 0L) > 0L, "the Publish tab says since when")
        assertTrue(offline.versions.size >= 2)
        val live = offline.versions.first().id
        assertEquals(HttpStatusCode.Conflict, owner.json(HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/${site.workspaceId}/publish/sites/${moved.id}/live", json.encodeToString(MakeLiveBody.serializer(), MakeLiveBody(live))).status)
        assertTrue("needsAddress" in owner.lastBody, owner.lastBody)
        val back = owner.json(HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/${site.workspaceId}/publish/sites/${moved.id}/live", json.encodeToString(MakeLiveBody.serializer(), MakeLiveBody(live, null, "hiki-docs")))
        assertEquals(HttpStatusCode.OK, back.status, owner.lastBody)
        assertEquals(HttpStatusCode.OK, pReader.get("/p/hiki-docs/setup").status, "page addresses kept")

        // Moving a site back to the address (granted again) works with the move endpoint.
        assertEquals(HttpStatusCode.OK, site.grant(scienceId).status)
        val toAddress = owner.json(
            HttpMethod.Put, "${SyncApi.WORKSPACE_PREFIX}/${site.workspaceId}/publish/sites/${moved.id}/address",
            json.encodeToString(SiteAddressBody.serializer(), SiteAddressBody(scienceId, "labs/one")),
        )
        assertEquals(HttpStatusCode.OK, toAddress.status, owner.lastBody)
        assertEquals(HttpStatusCode.OK, reader.get("/labs/one/setup").status)
        assertEquals("https://$science/labs/one/setup", pReader.get("/p/hiki-docs/setup").headers[HttpHeaders.Location])

        // The admin removes the address: the site goes offline again, the host is no longer served.
        owner.get("/admin/addresses?dialog=remove&id=$scienceId")
        assertTrue("1 site goes offline" in owner.lastBody && "https://$science/labs/one/" in owner.lastBody, owner.lastBody)
        assertEquals(HttpStatusCode.SeeOther, owner.post("/admin/addresses/$scienceId/remove", emptyMap()).status)
        assertEquals(HttpStatusCode.Forbidden, reader.get("/labs/one/").status, "an unknown host again")
    }

    @Test
    fun pageAddressesNestOnAClashAndKeepOldSlugs() = testApplication {
        val site = site()
        val chapter = PageId.generate()
        val nested = PageId.generate()
        site.owner.push(site.workspaceId, TestDevice(), createPage(chapter, title = "Chapter 2", parentId = root, key = "a4"), createPage(nested, title = "Linux", parentId = chapter, key = "a5"))
        val pages = listOf(rootPage(), childPage(), grandchildPage, BundlePage(chapter.value, root.value, "Chapter 2"), BundlePage(nested.value, chapter.value, "Linux"))
        val published = site.publishOk(bundle(pages), "hiki-docs")
        assertEquals("linux", published.pages.single { it.pageId == grandchild.value }.slug)
        assertEquals("chapter-2/linux", published.pages.single { it.pageId == nested.value }.slug)
        val reader = browser("203.0.113.9")
        assertEquals(HttpStatusCode.OK, reader.get("/p/hiki-docs/chapter-2/linux").status, reader.lastBody)
        assertTrue("href=\"../installation\"" in reader.lastBody, "relative links from a nested page")
    }

    @Test
    fun clearingAHandEditedPageAddressFollowsTheTitleAgain() = testApplication {
        val site = site()
        val owner = site.owner
        val chapter = PageId.generate()
        val nested = PageId.generate()
        site.owner.push(site.workspaceId, TestDevice(), createPage(chapter, title = "Chapter 2", parentId = root, key = "a4"), createPage(nested, title = "Linux", parentId = chapter, key = "a5"))
        val pages = listOf(rootPage(), childPage(), grandchildPage, BundlePage(chapter.value, root.value, "Chapter 2"), BundlePage(nested.value, chapter.value, "Linux"))
        val published = site.publishOk(bundle(pages), "hiki-docs")
        suspend fun setAddress(pageId: PageId, address: String?): PublicationWire {
            val answer = owner.json(
                HttpMethod.Put, "${SyncApi.WORKSPACE_PREFIX}/${site.workspaceId}/publish/sites/${published.id}/pages/${pageId.value}/address",
                json.encodeToString(PageAddressBody.serializer(), PageAddressBody(address)),
            )
            assertEquals(HttpStatusCode.OK, answer.status, owner.lastBody)
            return json.decodeFromString(PublicationWire.serializer(), owner.lastBody)
        }
        val reader = browser("203.0.113.10")

        // Pinned by hand, then unpinned: the title's address again, the hand-edited one forwards to it.
        assertTrue(setAddress(child, "setup").pages.single { it.pageId == child.value }.pinned)
        val unpinned = setAddress(child, null).pages.single { it.pageId == child.value }
        assertEquals("installation", unpinned.slug)
        assertFalse(unpinned.pinned, "follows the title again")
        assertEquals(HttpStatusCode.OK, reader.get("/p/hiki-docs/installation").status, reader.lastBody)
        val forwarded = reader.get("/p/hiki-docs/setup")
        assertEquals(HttpStatusCode.MovedPermanently, forwarded.status)
        assertEquals("/p/hiki-docs/installation", forwarded.headers[HttpHeaders.Location])
        assertTrue("href=\"installation\"" in reader.get("/p/hiki-docs/").let { reader.lastBody }, "the site links the title's address")
        val audit = site.server.accounts(this).database.transaction {
            query("SELECT detail_json FROM audit_events WHERE action = 'publish.pageAddressChanged'") { it.text(0) }
        }
        assertEquals(2, audit.size, audit.toString())
        assertTrue(audit.any { "followsTitle" in it }, audit.toString())

        // Later title changes move it again.
        val renamed = site.publishOk(bundle(listOf(rootPage(), childPage("Getting started"), grandchildPage) + pages.drop(3)), "hiki-docs")
        assertEquals("getting-started", renamed.pages.single { it.pageId == child.value }.slug)
        assertEquals("/p/hiki-docs/getting-started", reader.get("/p/hiki-docs/installation").headers[HttpHeaders.Location])

        // The same rules as at publish: below its parent when the flat address is taken.
        assertEquals("tux", setAddress(nested, "tux").pages.single { it.pageId == nested.value }.slug)
        val nestedAgain = setAddress(nested, null).pages.single { it.pageId == nested.value }
        assertEquals("chapter-2/linux", nestedAgain.slug)
        assertFalse(nestedAgain.pinned)

        // Unpinning an address that already is the title's only clears the pin.
        assertTrue(setAddress(chapter, "chapter-2").pages.single { it.pageId == chapter.value }.pinned)
        val chapterAgain = setAddress(chapter, null).pages.single { it.pageId == chapter.value }
        assertEquals("chapter-2", chapterAgain.slug)
        assertFalse(chapterAgain.pinned)
        val retitled = site.publishOk(bundle(listOf(rootPage(), childPage("Getting started"), grandchildPage, BundlePage(chapter.value, root.value, "Part two"), pages[4])), "hiki-docs")
        assertEquals("part-two", retitled.pages.single { it.pageId == chapter.value }.slug)
    }

    private suspend fun ApplicationTestBuilder.member(site: Site, username: String = "mira", displayName: String = "Mira", ip: String = "192.0.2.201"): Browser {
        val accounts = site.server.accounts(this)
        val admin = accounts.userByUsername("admin")!!
        val (_, link) = (accounts.admin.createAccount(username, displayName, ServerRole.User, Actor.Person(admin.id, null)) as AdminResult.Done).value
        val member = browser(ip)
        member.get(link.path)
        member.post(link.path, mapOf("displayName" to displayName, "password" to GOOD_PASSWORD, "confirm" to GOOD_PASSWORD))
        member.get("/account")
        return member
    }

    /** §11.3: a pasted URL is the host it names; a real path, a port, a user name or a query is still refused. */
    @Test
    fun aPastedUrlIsItsHostButPathsPortsAndQueriesAreRefused() = testApplication {
        val site = site()
        val owner = site.owner
        assertEquals("wiki.example.org", AddressService.hostOf(" https://Wiki.Example.org./ "))
        assertEquals("wiki.example.org", AddressService.hostOf("http://wiki.example.org/"))
        assertEquals("wiki.example.org/docs", AddressService.hostOf("https://wiki.example.org/docs/"))
        for ((typed, message) in listOf(
            "wiki.example.com/docs" to "Only the host, no path. Paths are chosen when publishing.",
            "https://wiki.example.com/docs/" to "Only the host, no path.",
            "wiki.example.com:8443" to "Only the host, no port.",
            "https://jan@wiki.example.com/" to "Only the host, no user name.",
            "https://wiki.example.com/?page=1" to "Only the host, no query.",
        )) {
            owner.get("/admin/addresses")
            val refused = owner.post("/admin/addresses", mapOf("host" to typed))
            assertEquals(HttpStatusCode.UnprocessableEntity, refused.status, typed)
            assertTrue(message in owner.lastBody, "$typed: ${owner.lastBody.take(400)}")
        }
        val pastedId = site.adminAdds("https://$science/")
        owner.get("/admin/addresses?dialog=result&id=$pastedId")
        assertTrue("$science is ready" in owner.lastBody, owner.lastBody)
        owner.get("/admin/addresses")
        assertEquals(HttpStatusCode.UnprocessableEntity, owner.post("/admin/addresses", mapOf("host" to "HTTPS://${science.uppercase()}./")).status, "the same host again")
    }

    /**
     * The app's "Manage addresses" (`/admin/publishing/addresses`): an Owner lands on Settings at the Addresses group; the
     * admin account gets Switch account, which returns there after the Owner signs in; signed out, the sign-in card
     * first; a Member 404.
     */
    @Test
    fun manageAddressesLeadsToTheAddressesGroupOfWhoeverGrants() = testApplication {
        val site = site()
        site.adminAdds(science)
        val entry = io.hiki.core.publish.PublishApi.ORGANIZATION_ADDRESSES_PATH
        val signedOut = browser("192.0.2.209")
        val toSignIn = signedOut.get(entry)
        assertEquals(HttpStatusCode.SeeOther, toSignIn.status)
        assertEquals("/admin/login?next=%2Fadmin%2Fpublishing%2Faddresses", toSignIn.headers[HttpHeaders.Location])

        // The admin account: its own Addresses page with Switch account, never the Overview.
        val admin = site.owner
        val toSwitch = admin.get(entry)
        assertEquals(HttpStatusCode.SeeOther, toSwitch.status)
        assertEquals("/admin/addresses?dialog=switch", toSwitch.headers[HttpHeaders.Location])
        assertEquals(HttpStatusCode.OK, admin.get("/admin/addresses?dialog=switch").status, admin.lastBody)
        assertTrue("Sign in as an Owner or Admin" in admin.lastBody && "Switch account" in admin.lastBody, admin.lastBody)
        assertTrue("name=\"next\" value=\"$entry\"" in admin.lastBody, admin.lastBody)
        val switched = admin.post("/admin/logout", mapOf("next" to entry))
        assertEquals(HttpStatusCode.SeeOther, switched.status, admin.lastBody)
        assertEquals("/admin/login?next=%2Fadmin%2Fpublishing%2Faddresses", switched.headers[HttpHeaders.Location])

        // An Owner: Settings at the Addresses group, which names the default address with the origin's port kept.
        val owner = member(site)
        val accounts = site.server.accounts(this)
        accounts.organizations.setRole(
            io.hiki.core.access.OrgId(site.orgId), accounts.userByUsername("mira")!!.id, io.hiki.core.access.OrgRole.Owner,
            Actor.Person(accounts.userByUsername("admin")!!.id, null),
        )
        val toSettings = owner.get(entry)
        assertEquals(HttpStatusCode.SeeOther, toSettings.status, owner.lastBody)
        assertEquals("/admin/settings#addresses", toSettings.headers[HttpHeaders.Location])
        owner.get("/admin/settings")
        assertTrue("id=\"addresses\"" in owner.lastBody && ">hiki.test/p/<" in owner.lastBody, owner.lastBody)

        val member = member(site, "noor", "Noor", "192.0.2.202")
        assertEquals(HttpStatusCode.NotFound, member.get(entry).status)
    }

    /** §11.4 in the organization's Settings: the Addresses group, an address's grant page, Withdraw's confirmation. */
    @Test
    fun theOrganizationSettingsGrantAndWithdrawAddresses() = testApplication {
        val site = site()
        val scienceId = site.adminAdds(science)
        val wrongId = site.adminAdds(wrong)
        // An Owner of the organization (not the one who runs the server): the org's pages, no Add address row.
        val owner = member(site)
        val accounts = site.server.accounts(this)
        accounts.organizations.setRole(
            io.hiki.core.access.OrgId(site.orgId), accounts.userByUsername("mira")!!.id, io.hiki.core.access.OrgRole.Owner,
            Actor.Person(accounts.userByUsername("admin")!!.id, null),
        )
        assertEquals(HttpStatusCode.OK, owner.get("/admin/settings").status, owner.lastBody)
        val settings = owner.lastBody
        assertTrue("hiki.test/p/" in settings && "every workspace, always" in settings, settings)
        assertTrue("The server admin adds addresses and checks their DNS. Ask them for a new one." in settings && "Add address" !in settings, settings)
        assertTrue(science in settings && "Not granted · 0 sites" in settings && "/admin/publishing/addresses/$scienceId" in settings, settings)
        assertTrue(wrong in settings && "The server admin is setting it up" in settings, settings)
        assertTrue("/admin/publishing/addresses/$wrongId" !in settings, "not Ready: no grant page")
        assertEquals(HttpStatusCode.NotFound, owner.get("/admin/publishing/addresses/$wrongId").status)

        // Grant: the picker lists the personal workspace by its owner's name.
        assertEquals(HttpStatusCode.OK, owner.get("/admin/publishing/addresses/$scienceId").status, owner.lastBody)
        assertTrue("Grant to a workspace" in owner.lastBody || "Granted to" in owner.lastBody)
        assertTrue("The Admin’s workspace" in owner.lastBody && "type=\"radio\"" in owner.lastBody, owner.lastBody)
        val granted = owner.post("/admin/publishing/addresses/$scienceId/grant", mapOf("workspace" to site.workspaceRef))
        assertEquals(HttpStatusCode.SeeOther, granted.status, owner.lastBody)
        assertEquals("/admin/publishing/addresses/$scienceId?m=granted", granted.headers[HttpHeaders.Location])
        site.publishOk(bundle(listOf(rootPage(), childPage())), "one", scienceId)
        owner.get("/admin/publishing/addresses/$scienceId")
        assertTrue("https://$science/one/" in owner.lastBody && "Version " in owner.lastBody && " · published " in owner.lastBody && "Withdraw" in owner.lastBody, owner.lastBody)
        assertTrue("Hiki docs" !in owner.lastBody, "URLs, not titles")

        // Withdraw confirms, listing the sites that go offline; then they answer 410.
        owner.get("/admin/publishing/addresses/$scienceId?dialog=withdraw")
        assertTrue("These sites go offline. They aren’t deleted: publishers can publish them again." in owner.lastBody, owner.lastBody)
        assertTrue("https://$science/one/" in owner.lastBody)
        val withdrawn = owner.post("/admin/publishing/addresses/$scienceId/withdraw", emptyMap())
        assertEquals("/admin/publishing/addresses/$scienceId?m=withdrawn&n=1", withdrawn.headers[HttpHeaders.Location])
        assertEquals(HttpStatusCode.Gone, reader(science).get("/one/").status)
        owner.get("/admin/settings")
        assertTrue("Not granted · 0 sites" in owner.lastBody, owner.lastBody)

        // A Member: 404 on the grant page and its forms; the settings page isn't theirs either.
        val member = member(site, "noor", "Noor", "192.0.2.202")
        assertEquals(HttpStatusCode.NotFound, member.get("/admin/publishing/addresses/$scienceId").status)
        assertEquals(HttpStatusCode.NotFound, member.post("/admin/publishing/addresses/$scienceId/grant", mapOf("workspace" to site.workspaceRef)).status)
        assertEquals(HttpStatusCode.NotFound, member.post("/admin/publishing/addresses/$scienceId/withdraw", emptyMap()).status)
        assertEquals(HttpStatusCode.NotFound, member.get("/admin/settings").status)
    }

    /** Leak checks: only the organization's Owners and Admins grant; a custom host never answers an app route. */
    @Test
    fun onlyOwnersAndAdminsGrantAndCustomHostsNeverExposeTheApp() = testApplication {
        val site = site()
        val scienceId = site.adminAdds(science)
        val member = member(site)
        assertEquals(HttpStatusCode.NotFound, member.get("/api/v1/orgs/${site.orgId}/publish/addresses").status, "a Member: 404")
        assertEquals(HttpStatusCode.NotFound, site.grant(scienceId, browser = member).status, "a Member can't grant")
        assertEquals(HttpStatusCode.NotFound, member.get("/admin/addresses").status, "not the admin account: 404")
        val memberWorkspace = member.workspaceIds().firstOrNull()
        if (memberWorkspace != null) assertEquals(HttpStatusCode.NotFound, site.grant(scienceId, memberWorkspace, member).status)
        // The Owner sees the addresses (with the workspaces to grant to) and grants; the admin account sees no titles.
        assertEquals(HttpStatusCode.OK, site.owner.get("/api/v1/orgs/${site.orgId}/publish/addresses").status)
        val view = json.decodeFromString(OrgAddressesResponse.serializer(), site.owner.lastBody)
        assertTrue(view.owner && view.workspaces.any { it.id == site.workspaceRef && it.personal && it.name == "The Admin’s workspace" }, view.toString())
        assertFalse(site.workspaceId in site.owner.lastBody, "a personal workspace's id stays private (A30)")
        assertEquals(HttpStatusCode.NotFound, site.grant(scienceId, site.workspaceId).status, "personal workspaces by their owner only")
        assertEquals(HttpStatusCode.OK, site.grant(scienceId).status)
        site.publishOk(bundle(listOf(rootPage(), childPage())), "one", scienceId)
        site.owner.get("/admin/addresses")
        assertTrue("The Admin’s workspace" in site.owner.lastBody && "1 site" in site.owner.lastBody && "Hiki docs" !in site.owner.lastBody, site.owner.lastBody)

        // The custom host: the app's routes are 404 even with the owner's cookies, and no cookie is set there.
        val intruder = reader(science)
        intruder.cookies.putAll(site.owner.cookies)
        for (path in listOf("/api/v1/me", "/api/v1/w/${site.workspaceId}/publish", "/admin", "/admin/addresses", "/login", "/s/abc", "/", "/app", "/w/${site.workspaceId}")) {
            assertEquals(HttpStatusCode.NotFound, intruder.get(path).status, path)
            assertTrue("The Admin" !in intruder.lastBody, path)
        }
        assertEquals(HttpStatusCode.NotFound, intruder.json(HttpMethod.Post, "/api/v1/w/${site.workspaceId}/publish", "{}").status)
        assertEquals(HttpStatusCode.OK, intruder.get("/one/").status)
        assertTrue(intruder.setCookies.isEmpty(), intruder.setCookies.toString())
        // An added address that isn't Ready serves nothing at all.
        site.adminAdds(wrong)
        val wrongReader = reader(wrong)
        assertEquals(HttpStatusCode.NotFound, wrongReader.get("/login").status)
        assertEquals(HttpStatusCode.NotFound, wrongReader.get("/one/").status)
    }
}
