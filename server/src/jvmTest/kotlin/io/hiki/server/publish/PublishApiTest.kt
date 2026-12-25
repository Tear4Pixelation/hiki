package io.hiki.server.publish

import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.publish.BundleBlock
import io.hiki.core.publish.BundlePage
import io.hiki.core.publish.PublishBody
import io.hiki.core.publish.PublishAvailabilities
import io.hiki.core.publish.PublishBundle
import io.hiki.core.publish.PublishResultResponse
import io.hiki.core.publish.PublishScopes
import io.hiki.core.publish.PublishStateResponse
import io.hiki.core.sync.SyncApi
import io.hiki.server.TestDevice
import io.hiki.server.access.HostedCanaryFixture
import io.hiki.server.access.json
import io.hiki.server.access.push
import io.hiki.server.access.workspaceIds
import io.hiki.server.accounts.Browser
import io.hiki.server.accounts.HostedServer
import io.hiki.server.accounts.browser
import io.hiki.server.accounts.firstAdminThroughSetup
import io.hiki.server.createBlock
import io.hiki.server.createPage
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * docs/publish.md §6.2: publish a bundle through the API, then read the site anonymously: status codes (200, 301 after
 * renames, 410 after unpublish or removal, 404), `X-Robots-Tag` for listed and unlisted sites, `Cache-Control`, `ETag`
 * and 304, robots.txt, sitemap.xml as XML, no cookies; plus the publish API's checks (scope, slugs, labels, versions).
 */
class PublishApiTest {
    private val json = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    private val root = PageId.generate()
    private val child = PageId.generate()
    private val grandchild = PageId.generate()
    private val secret = PageId.generate()
    private val adminName = "admin"
    private val password = "a long and unusual passphrase"

    /** A 1 × 1 PNG (a fallback formula image). */
    private val pngBase64 = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg=="

    private class Site(val admin: Browser, val reader: Browser, val workspaceId: String, val dataDirectory: String)

    /** [allowPublishing]: the workspace Admin turns the workspace's "Allow publishing" on (it starts off). */
    private suspend fun ApplicationTestBuilder.site(allowPublishing: Boolean = true): Site {
        val server = HostedServer()
        server.install(this)
        startApplication()
        val admin = browser()
        firstAdminThroughSetup(server, admin, adminName, password)
        val workspaceId = admin.workspaceIds().single()
        val device = TestDevice()
        assertEquals(
            HttpStatusCode.OK,
            admin.push(
                workspaceId, device,
                createPage(root, title = "Hiki docs"), createPage(child, title = "Installation", parentId = root, key = "a1"),
                createPage(grandchild, title = "Linux", parentId = child, key = "a2"), createPage(secret, title = "Roadmap", key = "a3"),
                createBlock(BlockId.generate(), root, "Welcome"),
            ).status,
            admin.lastBody,
        )
        if (allowPublishing) assertEquals(HttpStatusCode.NoContent, admin.setAllowPublishing(workspaceId, true).status, admin.lastBody)
        return Site(admin, browser("203.0.113.7"), workspaceId, server.config.dataDirectory)
    }

    private suspend fun Browser.setAllowPublishing(workspaceId: String, allowed: Boolean): HttpResponse =
        json(HttpMethod.Put, "${SyncApi.WORKSPACE_PREFIX}/$workspaceId/publish/settings", """{"allowPublishing":$allowed}""")

    private suspend fun Browser.publishState(workspaceId: String, pageId: PageId? = null): PublishStateResponse {
        val response = get("${SyncApi.WORKSPACE_PREFIX}/$workspaceId/publish" + (pageId?.let { "?page=${it.value}" } ?: ""))
        assertEquals(HttpStatusCode.OK, response.status, lastBody)
        return json.decodeFromString(PublishStateResponse.serializer(), lastBody)
    }

    private fun bundle(pages: List<BundlePage>, scope: String = PublishScopes.PAGE_AND_SUBPAGES, rootId: String? = root.value) =
        PublishBundle(scope = scope, rootPageId = rootId, siteName = "Hiki docs", language = "en", asOf = 1_795_000_000_000L, pages = pages)

    private val rootPage get() = BundlePage(root.value, null, "Hiki docs", blocks = listOf(BundleBlock("Welcome. See [roadmap](hiki:page/${secret.value}) and [Installation](hiki:page/${child.value}).")))
    private val childPage get() = BundlePage(child.value, root.value, "Installation", description = "How to install.", blocks = listOf(BundleBlock("Download it.")))
    private val grandchildPage get() = BundlePage(grandchild.value, child.value, "Linux", blocks = listOf(BundleBlock("Use the AppImage.")))

    private suspend fun Site.publish(bundle: PublishBundle, slug: String = "hiki-docs", label: String = "", listed: Boolean = false): HttpResponse =
        admin.json(HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/$workspaceId/publish", json.encodeToString(PublishBody.serializer(), PublishBody(label, "", slug, listed, bundle)))

    private suspend fun Site.publishOk(bundle: PublishBundle, slug: String = "hiki-docs", label: String = "", listed: Boolean = false): PublishResultResponse {
        assertEquals(HttpStatusCode.OK, publish(bundle, slug, label, listed).status, admin.lastBody)
        return json.decodeFromString(PublishResultResponse.serializer(), admin.lastBody)
    }

    @Test
    fun aPublishedSiteIsServedStaticallyWithTheCrawlerRules() = testApplication {
        val site = site()
        val result = site.publishOk(bundle(listOf(rootPage, childPage, grandchildPage)), label = "v1.0")
        assertEquals("https://hiki.test/p/hiki-docs/", result.publication.address)
        assertEquals(listOf("", "installation", "linux"), result.publication.pages.map { it.slug })
        val reader = site.reader

        // One form of the root address.
        val bare = reader.get("/p/hiki-docs")
        assertEquals(HttpStatusCode.MovedPermanently, bare.status)
        assertEquals("/p/hiki-docs/", bare.headers[HttpHeaders.Location])

        val home = reader.get("/p/hiki-docs/")
        assertEquals(HttpStatusCode.OK, home.status, reader.lastBody)
        assertTrue("<h1>Hiki docs</h1>" in reader.lastBody)
        assertEquals("noindex, nofollow", home.headers["X-Robots-Tag"], "unlisted by default")
        assertTrue("<meta name=\"robots\" content=\"noindex, nofollow\">" in reader.lastBody)
        assertFalse("rel=\"canonical\"" in reader.lastBody, "no canonical while unlisted")
        assertNull(home.headers[HttpHeaders.SetCookie], "no cookies")
        assertTrue(reader.setCookies.isEmpty())
        assertTrue("script-src 'sha256-" in home.headers["Content-Security-Policy"].orEmpty())
        // The unpublished page: text marked "Not published", no id, no address.
        assertTrue("<span class=\"unpublished\" tabindex=\"0\" data-tip=\"Not published\" aria-description=\"Not published\">roadmap</span>" in reader.lastBody)
        assertFalse(secret.value in reader.lastBody)
        assertTrue("<a href=\"installation\">Installation</a>" in reader.lastBody)

        // Live pages: short cache, ETag and 304.
        val page = reader.get("/p/hiki-docs/installation")
        assertEquals(HttpStatusCode.OK, page.status)
        assertEquals("public, max-age=60, stale-while-revalidate=600", page.headers[HttpHeaders.CacheControl])
        val tag = page.headers[HttpHeaders.ETag]!!
        assertTrue(page.headers[HttpHeaders.LastModified] != null)
        val again = reader.get("/p/hiki-docs/installation") { headers.append(HttpHeaders.IfNoneMatch, tag) }
        assertEquals(HttpStatusCode.NotModified, again.status)
        assertEquals(HttpStatusCode.NotFound, reader.get("/p/hiki-docs/nothing-here").status)
        assertTrue("noindex" in reader.lastBody)
        assertEquals(HttpStatusCode.NotFound, reader.get("/p/no-such-site/").status)

        // Unlisted: robots.txt names no site, there is no sitemap.
        assertEquals(HttpStatusCode.OK, reader.get("/robots.txt").status)
        assertEquals("User-agent: *\nAllow: /p/\nDisallow: /\n", reader.lastBody)
        assertEquals(HttpStatusCode.NotFound, reader.get("/p/hiki-docs/sitemap.xml").status)

        // "List in search engines" applies at once: headers, canonical, robots.txt, sitemap.
        val siteId = result.publication.id
        assertEquals(HttpStatusCode.OK, site.admin.json(HttpMethod.Patch, "${SyncApi.WORKSPACE_PREFIX}/${site.workspaceId}/publish/sites/$siteId", """{"listed":true}""").status, site.admin.lastBody)
        val listed = reader.get("/p/hiki-docs/installation")
        assertNull(listed.headers["X-Robots-Tag"])
        assertTrue("<link rel=\"canonical\" href=\"https://hiki.test/p/hiki-docs/installation\">" in reader.lastBody)
        reader.get("/robots.txt")
        assertTrue("Sitemap: https://hiki.test/p/hiki-docs/sitemap.xml" in reader.lastBody)
        assertEquals(HttpStatusCode.OK, reader.get("/p/hiki-docs/sitemap.xml").status)
        val sitemap = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(reader.lastBody.byteInputStream())
        assertEquals(3, sitemap.getElementsByTagName("loc").length)

        // Search without script.
        assertEquals(HttpStatusCode.OK, reader.get("/p/hiki-docs/search?q=appimage").status)
        assertTrue("<a href=\"linux\">Linux</a>" in reader.lastBody, reader.lastBody)
        assertTrue("noindex" in reader.lastBody)
    }

    /** docs/iterations.md §12: each version saves a "Published" iteration of its root page; deleting the version deletes it. */
    /** docs/files.md §9: a chip is published as the file's current name, never as a link or a file; a deleted file blocks nothing. */
    @Test
    fun fileChipsArePublishedAsTheirCurrentNames() = testApplication {
        val site = site()
        suspend fun upload(name: String, bytes: ByteArray, page: PageId): io.hiki.core.files.FileId {
            val nonce = io.hiki.core.files.FileIds.newNonce()
            val id = io.hiki.core.files.FileIds.derive(nonce, bytes)
            val response = site.admin.request(HttpMethod.Put, "${io.hiki.core.files.FileApi.filePath(site.workspaceId, id)}?page=${page.value}") {
                headers.append(io.hiki.core.files.FileApi.NONCE_HEADER, io.hiki.core.files.FileIds.nonceHex(nonce))
                headers.append(io.hiki.core.files.FileApi.NAME_HEADER, io.hiki.core.files.FileApi.encodeName(name))
                setBody(bytes)
            }
            assertEquals(HttpStatusCode.Created, response.status, site.admin.lastBody)
            return id
        }
        val shown = upload("Before.gpx", "track".encodeToByteArray(), root)
        val elsewhere = upload("Roadmap secrets.pdf", "secret".encodeToByteArray(), secret)
        val picture = upload("gone.png", kotlin.io.encoding.Base64.decode(pngBase64), root)
        val chip = io.hiki.core.markdown.FileLinkSyntax.write(shown, "Before.gpx")
        site.admin.push(
            site.workspaceId, TestDevice(),
            createBlock(BlockId.generate(), root, chip, key = "a5"), createBlock(BlockId.generate(), root, "![Gone](hiki:file/${picture.value})", key = "a6"),
            createBlock(BlockId.generate(), secret, io.hiki.core.markdown.FileLinkSyntax.write(elsewhere, "Roadmap secrets.pdf"), key = "a5"),
        )
        assertEquals(HttpStatusCode.OK, site.admin.json(HttpMethod.Post, io.hiki.core.files.FileApi.renamePath(site.workspaceId, shown), """{"name":"After.gpx"}""").status, site.admin.lastBody)
        assertEquals(HttpStatusCode.NoContent, site.admin.request(HttpMethod.Delete, io.hiki.core.files.FileApi.filePath(site.workspaceId, picture)).status)
        val page = BundlePage(
            root.value, null, "Hiki docs",
            blocks = listOf(
                BundleBlock("Take $chip along"), BundleBlock("![Gone](hiki:file/${picture.value})"),
                BundleBlock("And ${io.hiki.core.markdown.FileLinkSyntax.write(elsewhere, "x")}"),
            ),
        )
        site.publishOk(bundle(listOf(page)))
        site.reader.get("/p/hiki-docs/")
        val body = site.reader.lastBody
        assertTrue("Take After.gpx along" in body, body)
        assertFalse("hiki:file" in body || shown.value in body || "Roadmap secrets" in body, body)
    }

    @Test
    fun publishingSavesAPublishedIteration() = testApplication {
        val site = site()
        val first = site.publishOk(bundle(listOf(rootPage)), label = "v1.0")
        val listPath = io.hiki.core.iterations.IterationApi.listPath(site.workspaceId, root)
        assertEquals(HttpStatusCode.OK, site.admin.get(listPath).status, site.admin.lastBody)
        val listed = json.decodeFromString(io.hiki.core.iterations.IterationListResponse.serializer(), site.admin.lastBody).iterations
        val published = listed.single()
        assertEquals(io.hiki.core.iterations.IterationKind.Published, published.kind)
        assertEquals("v1.0", published.message)
        assertTrue(published.captured)
        // A second version saves another; deleting it (not live) keeps its iteration, now "Unpublished" (automatic).
        val second = site.publishOk(bundle(listOf(rootPage)), label = "v2.0")
        val base = "${SyncApi.WORKSPACE_PREFIX}/${site.workspaceId}/publish/sites/${first.publication.id}"
        assertEquals(HttpStatusCode.OK, site.admin.json(HttpMethod.Post, "$base/live", """{"versionId":"${first.versionId}"}""").status, site.admin.lastBody)
        assertEquals(HttpStatusCode.OK, site.admin.request(HttpMethod.Delete, "$base/versions/${second.versionId}").status, site.admin.lastBody)
        suspend fun listed(): Map<String, io.hiki.core.model.PageIterationRow> {
            site.admin.get(listPath)
            return json.decodeFromString(io.hiki.core.iterations.IterationListResponse.serializer(), site.admin.lastBody).iterations.associateBy { it.message }
        }
        val after = listed()
        assertEquals(setOf("v1.0", "v2.0"), after.keys)
        assertTrue(after.getValue("v1.0").published)
        val unpublished = after.getValue("v2.0")
        assertTrue(unpublished.unpublishedAt != null && !unpublished.published && unpublished.automatic, "$unpublished")
        // Restoring the version makes it Published again.
        assertEquals(HttpStatusCode.OK, site.admin.request(HttpMethod.Post, "$base/versions/${second.versionId}/restore").status, site.admin.lastBody)
        val restored = listed().getValue("v2.0")
        assertTrue(restored.published && restored.unpublishedAt == null, "$restored")
    }

    @Test
    fun versionsRenamesRemovalsRollbackAndUnpublish() = testApplication {
        val site = site()
        val first = site.publishOk(bundle(listOf(rootPage, childPage, grandchildPage)), label = "v1.0", listed = true)
        val siteId = first.publication.id
        val base = "${SyncApi.WORKSPACE_PREFIX}/${site.workspaceId}/publish/sites/$siteId"
        // A duplicate label is refused.
        assertEquals(HttpStatusCode.Conflict, site.publish(bundle(listOf(rootPage)), label = "v1.0", listed = true).status)
        assertTrue("labelTaken" in site.admin.lastBody)

        // v2: the child is renamed (its slug moves; the old one 301s), the grandchild left out (410).
        val second = site.publishOk(bundle(listOf(rootPage, childPage.copy(title = "Setup"))), label = "v2.0", listed = true)
        assertEquals(listOf("", "setup"), second.publication.pages.map { it.slug })
        val reader = site.reader
        val renamed = reader.get("/p/hiki-docs/installation")
        assertEquals(HttpStatusCode.MovedPermanently, renamed.status)
        assertEquals("/p/hiki-docs/setup", renamed.headers[HttpHeaders.Location])
        assertEquals(HttpStatusCode.Gone, reader.get("/p/hiki-docs/linux").status)

        // The older version stays public at /v/<label>: noindex, follow, no canonical, immutable.
        val old = reader.get("/p/hiki-docs/v/v1.0/linux")
        assertEquals(HttpStatusCode.OK, old.status, reader.lastBody)
        assertEquals("noindex, follow", old.headers["X-Robots-Tag"])
        assertEquals("public, max-age=31536000, immutable", old.headers[HttpHeaders.CacheControl])
        assertFalse("rel=\"canonical\"" in reader.lastBody)
        // The live version at its label is the same page as the unversioned one: canonical to it.
        assertEquals(HttpStatusCode.OK, reader.get("/p/hiki-docs/v/v2.0/setup").status)
        assertTrue("<link rel=\"canonical\" href=\"https://hiki.test/p/hiki-docs/setup\">" in reader.lastBody)
        assertEquals(HttpStatusCode.NotFound, reader.get("/p/hiki-docs/v/v9/").status)

        // Rollback: v1.0 is live again.
        val firstVersion = first.versionId
        assertEquals(HttpStatusCode.OK, site.admin.json(HttpMethod.Post, "$base/live", """{"versionId":"$firstVersion"}""").status, site.admin.lastBody)
        assertEquals(HttpStatusCode.OK, reader.get("/p/hiki-docs/linux").status)

        // Delete a version that isn't live: 410, then Undo.
        val secondVersion = second.versionId
        assertEquals(HttpStatusCode.OK, site.admin.request(HttpMethod.Delete, "$base/versions/$secondVersion").status, site.admin.lastBody)
        assertEquals(HttpStatusCode.Gone, reader.get("/p/hiki-docs/v/v2.0/").status)
        assertEquals(HttpStatusCode.OK, site.admin.request(HttpMethod.Post, "$base/versions/$secondVersion/restore").status)
        assertEquals(HttpStatusCode.OK, reader.get("/p/hiki-docs/v/v2.0/").status)
        // The live one can't be deleted.
        assertEquals(HttpStatusCode.Conflict, site.admin.request(HttpMethod.Delete, "$base/versions/$firstVersion").status)

        // The state lists the site with both versions.
        assertEquals(HttpStatusCode.OK, site.admin.get("${SyncApi.WORKSPACE_PREFIX}/${site.workspaceId}/publish?page=${root.value}").status)
        val state = json.decodeFromString(PublishStateResponse.serializer(), site.admin.lastBody)
        assertEquals("available", state.availability)
        assertEquals("admin", state.role)
        assertEquals(listOf("v2.0", "v1.0"), state.sites.single().versions.map { it.label })

        // Unpublish: 410 everywhere, the slug reserved.
        assertEquals(HttpStatusCode.OK, site.admin.request(HttpMethod.Post, "$base/unpublish").status)
        assertEquals(HttpStatusCode.Gone, reader.get("/p/hiki-docs/").status)
        assertEquals(HttpStatusCode.Gone, reader.get("/p/hiki-docs/v/v1.0/linux").status)
        site.admin.get("/api/v1/publish/slug?slug=hiki-docs")
        assertTrue("\"reason\":\"reserved\"" in site.admin.lastBody, site.admin.lastBody)
        // Another site of the workspace can't take it.
        val other = bundle(listOf(BundlePage(secret.value, null, "Roadmap")), rootId = secret.value, scope = PublishScopes.PAGE)
        assertEquals(HttpStatusCode.Conflict, site.publish(other, slug = "hiki-docs").status)
        assertTrue("slugReserved" in site.admin.lastBody)
        // The site's own slug change: the old address 301s.
        val moved = site.publishOk(bundle(listOf(rootPage)), slug = "hiki-handbook", label = "v3")
        assertEquals("https://hiki.test/p/hiki-handbook/", moved.publication.address)
        val redirect = reader.get("/p/hiki-docs/")
        assertEquals(HttpStatusCode.MovedPermanently, redirect.status)
        assertEquals("/p/hiki-handbook/", redirect.headers[HttpHeaders.Location])
    }

    /**
     * The coordinator's fix of 2026-11-28: a version's bundle (for diffs and the change list) and the site's page list
     * hold only the pages the caller can view now. Felix manages the site (Full on the root) but has No access on a
     * subpage that the admin published: he gets neither its text, its title, its formulas nor its database row.
     */
    @Test
    fun theStoredBundleShowsOnlyPagesTheCallerCanViewNow() = testApplication {
        val server = HostedServer()
        server.install(this)
        startApplication()
        val admin = browser()
        firstAdminThroughSetup(server, admin, adminName, password)
        val workspaceId = admin.workspaceIds().single()
        val device = TestDevice()
        assertEquals(
            HttpStatusCode.OK,
            admin.push(workspaceId, device, createPage(root, title = "Hiki docs"), createPage(child, title = "Installation", parentId = root, key = "a1")).status,
            admin.lastBody,
        )
        val accounts = server.accounts(this)
        val adminUser = accounts.userByUsername(adminName)!!
        val invite = (accounts.admin.createInvite(io.hiki.server.accounts.InvitePayload(), actor = io.hiki.server.accounts.Actor.Person(adminUser.id, null)) as io.hiki.server.accounts.AdminResult.Done).value
        val felix = browser("198.51.100.20")
        felix.get(invite.path)
        assertEquals(HttpStatusCode.SeeOther, felix.post(invite.path, mapOf("username" to "felix", "displayName" to "Felix", "password" to password, "confirm" to password)).status, felix.lastBody)
        val felixId = accounts.userByUsername("felix")!!.id.value
        val commands = """{"commands":[""" +
            """{"kind":"setEntry","pageId":"${root.value}","subject":{"kind":"user","id":"$felixId"},"level":"full"},""" +
            """{"kind":"setEntry","pageId":"${child.value}","subject":{"kind":"user","id":"$felixId"},"level":"none"}]}"""
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/$workspaceId/access/commands", commands).status, admin.lastBody)

        val secretText = "Restricted install notes"
        val pages = listOf(
            BundlePage(root.value, null, "Hiki docs", blocks = listOf(
                BundleBlock("Welcome."),
                BundleBlock(database = io.hiki.core.publish.BundleDatabase("Pages", listOf("start"), listOf(listOf("Title"), listOf("Installation")), listOf(child.value))),
            )),
            BundlePage(child.value, root.value, "Installation", description = "Secret description", blocks = listOf(BundleBlock(secretText), BundleBlock("$$\\nosuchmacro{x}$$"))),
        )
        assertEquals(HttpStatusCode.NoContent, admin.setAllowPublishing(workspaceId, true).status, admin.lastBody)
        val body = PublishBody("v1", "", "hiki-docs", false, bundle(pages).copy(mathFallbacks = listOf(io.hiki.core.publish.BundleMath("\\nosuchmacro{x}", true, pngBase64, 10f, 10f))))
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/$workspaceId/publish", json.encodeToString(PublishBody.serializer(), body)).status, admin.lastBody)
        val result = json.decodeFromString(PublishResultResponse.serializer(), admin.lastBody)
        val modelPath = "${SyncApi.WORKSPACE_PREFIX}/$workspaceId/publish/sites/${result.publication.id}/versions/${result.versionId}/model"

        // The admin sees everything; Felix only the root, without the subpage's row in its table.
        assertEquals(HttpStatusCode.OK, admin.get(modelPath).status)
        assertTrue(secretText in admin.lastBody)
        assertEquals(HttpStatusCode.OK, felix.get(modelPath).status, felix.lastBody)
        val model = json.decodeFromString(PublishBundle.serializer(), felix.lastBody)
        assertEquals(listOf(root.value), model.pages.map { it.id })
        for (leak in listOf(secretText, "Secret description", "nosuchmacro", child.value)) assertFalse(leak in felix.lastBody, "leaked: $leak")
        assertEquals(listOf(listOf("Title")), model.pages.single().blocks[1].database!!.rows)

        // The state's page list (titles and slugs) leaves it out too.
        assertEquals(HttpStatusCode.OK, felix.get("${SyncApi.WORKSPACE_PREFIX}/$workspaceId/publish?page=${root.value}").status, felix.lastBody)
        val state = json.decodeFromString(PublishStateResponse.serializer(), felix.lastBody)
        assertEquals(listOf(""), state.sites.single().pages.map { it.slug })
        assertEquals("full", state.role)
    }

    /** A restore without `<data>/published/`: serving generates the files again from the stored bundle. */
    @Test
    fun missingFilesAreGeneratedAgainFromTheBundle() = testApplication {
        val site = site()
        site.publishOk(bundle(listOf(rootPage, childPage, BundlePage(grandchild.value, child.value, "Linux", blocks = listOf(BundleBlock("$$\\frac{1}{2}$$"))))), label = "v1")
        java.io.File(site.dataDirectory, "published").deleteRecursively()
        assertEquals(HttpStatusCode.OK, site.reader.get("/p/hiki-docs/installation").status, site.reader.lastBody)
        assertTrue("Download it." in site.reader.lastBody)
        assertEquals(HttpStatusCode.OK, site.reader.get("/p/hiki-docs/linux").status)
        assertTrue("<annotation encoding=\"application/x-tex\">\\frac{1}{2}</annotation>" in site.reader.lastBody, site.reader.lastBody)
        // The math font is served (pages with math load it), and the math check names what needs a fallback image.
        val css = Regex("href=\"(/_hiki/site/hiki-site\\.[0-9a-f]+\\.css)\"").find(site.reader.lastBody)!!.groupValues[1]
        site.reader.get(css)
        val font = Regex("url\\((/_hiki/site/fonts/latinmodern-math\\.[0-9a-f]+\\.woff2)\\)").find(site.reader.lastBody)!!.groupValues[1]
        val fontResponse = site.reader.get(font)
        assertEquals(HttpStatusCode.OK, fontResponse.status)
        assertEquals("public, max-age=31536000, immutable", fontResponse.headers[HttpHeaders.CacheControl])
        assertEquals(HttpStatusCode.OK, site.admin.json(HttpMethod.Post, "/api/v1/publish/math-check", """{"formulas":[{"latex":"x^2","display":false},{"latex":"\\\\nosuchmacro{x}","display":true}]}""").status, site.admin.lastBody)
        assertEquals("""{"unsupported":[1]}""", site.admin.lastBody)
    }

    /** Decided 2026-11-27: purging a page rewrites the published versions without it (and its subpages). */
    @Test
    fun aPurgedPageLeavesEveryVersion() = testApplication {
        val site = site()
        site.publishOk(bundle(listOf(rootPage, childPage, grandchildPage)), label = "v1")
        site.publishOk(bundle(listOf(rootPage, childPage)), label = "v2")
        assertEquals(HttpStatusCode.OK, site.reader.get("/p/hiki-docs/v/v1/linux").status)
        val device = TestDevice()
        assertEquals(HttpStatusCode.OK, site.admin.push(site.workspaceId, device, io.hiki.core.operations.Change.PageDelete(child)).status, site.admin.lastBody)
        assertEquals(HttpStatusCode.OK, site.admin.push(site.workspaceId, device, io.hiki.core.operations.Change.PagePurge(child)).status, site.admin.lastBody)
        kotlinx.coroutines.withTimeout(kotlin.time.Duration.parse("10s")) {
            while (site.reader.get("/p/hiki-docs/v/v1/installation").status == HttpStatusCode.OK) kotlinx.coroutines.delay(50)
        }
        assertEquals(HttpStatusCode.Gone, site.reader.get("/p/hiki-docs/v/v1/installation").status, "a page the site had: 410")
        assertEquals(HttpStatusCode.Gone, site.reader.get("/p/hiki-docs/v/v1/linux").status, "its subpage left too")
        assertEquals(HttpStatusCode.Gone, site.reader.get("/p/hiki-docs/installation").status)
        assertEquals(HttpStatusCode.OK, site.reader.get("/p/hiki-docs/").status)
        assertFalse("href=\"installation\"" in site.reader.lastBody, "the root no longer links it")
        assertFalse(child.value in site.reader.lastBody)
    }

    @Test
    fun theBundleIsCheckedAgainstTheWorkspace() = testApplication {
        val site = site()
        // A page outside the root's subtree.
        val outside = bundle(listOf(rootPage, BundlePage(secret.value, root.value, "Roadmap")))
        assertEquals(HttpStatusCode.Conflict, site.publish(outside).status)
        assertTrue("notInScope" in site.admin.lastBody)
        // "This page" holds one page.
        assertEquals(HttpStatusCode.Conflict, site.publish(bundle(listOf(rootPage, childPage), scope = PublishScopes.PAGE)).status)
        // A page that doesn't exist.
        assertEquals(HttpStatusCode.Conflict, site.publish(bundle(listOf(rootPage, BundlePage(PageId.generate().value, root.value, "Ghost")))).status)
        // Bad slugs and labels.
        assertEquals(HttpStatusCode.BadRequest, site.publish(bundle(listOf(rootPage)), slug = "Hiki Docs").status)
        assertTrue("slugInvalid" in site.admin.lastBody)
        assertEquals(HttpStatusCode.BadRequest, site.publish(bundle(listOf(rootPage)), label = "a/b").status)
        // An empty label becomes the date.
        val dated = site.publishOk(bundle(listOf(rootPage)))
        assertEquals(Regex("\\d{4}-\\d{2}-\\d{2}").matches(dated.publication.versions.single().label), true)
        // A whole-workspace site (the owner is its Admin): an index root.
        val workspace = bundle(listOf(rootPage, childPage, BundlePage(secret.value, null, "Roadmap")), scope = PublishScopes.WORKSPACE, rootId = null)
        site.publishOk(workspace, slug = "team-space")
        assertEquals(HttpStatusCode.OK, site.reader.get("/p/team-space/").status)
        assertTrue("<ul class=\"site-index\">" in site.reader.lastBody)
        assertTrue("<a href=\"roadmap\">Roadmap</a>" in site.reader.lastBody)

        // The API needs a session (a reader of the site has none), and publishing off refuses.
        val stranger = site.reader
        assertEquals(HttpStatusCode.Unauthorized, stranger.get("${SyncApi.WORKSPACE_PREFIX}/${site.workspaceId}/publish?page=${root.value}").status)
        assertEquals(HttpStatusCode.NoContent, site.admin.json(HttpMethod.Put, "${SyncApi.WORKSPACE_PREFIX}/${site.workspaceId}/publish/settings", """{"allowPublishing":false}""").status)
        assertEquals(HttpStatusCode.Forbidden, site.publish(bundle(listOf(rootPage)), label = "later").status)
        assertTrue("publishingOff" in site.admin.lastBody)
        // Published sites stay readable.
        assertEquals(HttpStatusCode.OK, site.reader.get("/p/hiki-docs/").status)
    }

    /**
     * "Allow publishing" at workspace level is **off by default** (decided 2026-11-28; no row = off, for existing
     * workspaces too): no publish and no rollback until a workspace Admin turns it on. Turned off again, the site stays
     * served (and can still be unpublished), but nothing new goes out.
     */
    @Test
    fun publishingIsOffUntilAWorkspaceAdminTurnsItOn() = testApplication {
        val site = site(allowPublishing = false)
        val before = site.admin.publishState(site.workspaceId, root)
        assertEquals(PublishAvailabilities.WORKSPACE_OFF, before.availability)
        assertFalse(before.workspaceAllowed)
        assertEquals(HttpStatusCode.Forbidden, site.publish(bundle(listOf(rootPage))).status)
        assertTrue("publishingOff" in site.admin.lastBody)

        assertEquals(HttpStatusCode.NoContent, site.admin.setAllowPublishing(site.workspaceId, true).status, site.admin.lastBody)
        val on = site.admin.publishState(site.workspaceId, root)
        assertEquals(PublishAvailabilities.AVAILABLE, on.availability)
        assertTrue(on.workspaceAllowed)
        val first = site.publishOk(bundle(listOf(rootPage)), label = "v1")
        site.publishOk(bundle(listOf(rootPage, childPage)), label = "v2")

        assertEquals(HttpStatusCode.NoContent, site.admin.setAllowPublishing(site.workspaceId, false).status, site.admin.lastBody)
        val off = site.admin.publishState(site.workspaceId, root)
        assertEquals(PublishAvailabilities.WORKSPACE_OFF, off.availability)
        assertFalse(off.workspaceAllowed)
        assertEquals(1, off.sites.size, "the published site still shows in the tab")
        // No update and no rollback while off.
        assertEquals(HttpStatusCode.Forbidden, site.publish(bundle(listOf(rootPage)), label = "v3").status)
        assertTrue("publishingOff" in site.admin.lastBody)
        val sitePath = "${SyncApi.WORKSPACE_PREFIX}/${site.workspaceId}/publish/sites/${first.publication.id}"
        assertEquals(HttpStatusCode.Forbidden, site.admin.json(HttpMethod.Post, "$sitePath/live", """{"versionId":"${first.versionId}"}""").status, site.admin.lastBody)
        assertTrue("publishingOff" in site.admin.lastBody)
        // What was published stays served.
        assertEquals(HttpStatusCode.OK, site.reader.get("/p/hiki-docs/").status)
        assertEquals(HttpStatusCode.OK, site.reader.get("/p/hiki-docs/installation").status)
        // Unpublishing still works (it only takes something down).
        assertEquals(HttpStatusCode.OK, site.admin.json(HttpMethod.Post, "$sitePath/unpublish", "").status, site.admin.lastBody)
        assertEquals(HttpStatusCode.Gone, site.reader.get("/p/hiki-docs/").status)
    }

    /**
     * While publishing is off, "List in search engines" can't be switched on (it widens exposure), but switching it off
     * (noindex) still works (decided 2026-11-28).
     */
    @Test
    fun listingCantBeSwitchedOnWhilePublishingIsOff() = testApplication {
        val site = site()
        val published = site.publishOk(bundle(listOf(rootPage, childPage)), label = "v1")
        val sitePath = "${SyncApi.WORKSPACE_PREFIX}/${site.workspaceId}/publish/sites/${published.publication.id}"
        assertEquals(HttpStatusCode.NoContent, site.admin.setAllowPublishing(site.workspaceId, false).status, site.admin.lastBody)

        assertEquals(HttpStatusCode.Forbidden, site.admin.json(HttpMethod.Patch, sitePath, """{"listed":true}""").status, site.admin.lastBody)
        assertTrue("publishingOff" in site.admin.lastBody)
        assertEquals("noindex, nofollow", site.reader.get("/p/hiki-docs/installation").headers["X-Robots-Tag"], "still unlisted")

        // Listed while on, then off again: switching it off is allowed.
        assertEquals(HttpStatusCode.NoContent, site.admin.setAllowPublishing(site.workspaceId, true).status, site.admin.lastBody)
        assertEquals(HttpStatusCode.OK, site.admin.json(HttpMethod.Patch, sitePath, """{"listed":true}""").status, site.admin.lastBody)
        assertEquals(HttpStatusCode.NoContent, site.admin.setAllowPublishing(site.workspaceId, false).status, site.admin.lastBody)
        assertNull(site.reader.get("/p/hiki-docs/installation").headers["X-Robots-Tag"], "listed sites stay listed")
        assertEquals(HttpStatusCode.OK, site.admin.json(HttpMethod.Patch, sitePath, """{"listed":false}""").status, site.admin.lastBody)
        assertEquals("noindex, nofollow", site.reader.get("/p/hiki-docs/installation").headers["X-Robots-Tag"])
        assertFalse(site.admin.publishState(site.workspaceId, root).sites.single().listed)
    }

    /** Only workspace Admins change the switch: an Editor member is refused, and the setting doesn't move. */
    @Test
    fun onlyWorkspaceAdminsChangeAllowPublishing() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspaceId = fixture.workspaceA
        assertEquals(PublishAvailabilities.WORKSPACE_OFF, fixture.maria.publishState(workspaceId).availability)
        assertEquals(HttpStatusCode.Forbidden, fixture.maria.setAllowPublishing(workspaceId, true).status, fixture.maria.lastBody)
        assertTrue("needsAdmin" in fixture.maria.lastBody)
        assertFalse(fixture.admin.publishState(workspaceId).workspaceAllowed)

        assertEquals(HttpStatusCode.NoContent, fixture.admin.setAllowPublishing(workspaceId, true).status, fixture.admin.lastBody)
        val state = fixture.maria.publishState(workspaceId)
        assertEquals(PublishAvailabilities.AVAILABLE, state.availability)
        assertTrue(state.workspaceAllowed)
    }
}
