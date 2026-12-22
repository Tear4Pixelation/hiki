package io.hiki.server.access

import io.hiki.core.sync.SyncApi
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days

/**
 * `GET /api/v1/w/{id}/links/overview` (ui-share.md §7, accounts.md A24 "The workspace's links") on
 * [HostedCanaryFixture]'s workspace A: workspace Admins get every link (page, type, template, revoked for 30 days), their
 * own first; Editors and Viewers only their own, even with Full on pages that have other links; guests get 404. A
 * creator who lost Full sees their link read-only and may still revoke it.
 */
class WorkspaceLinksApiTest {
    private fun JsonObject.text(key: String): String? = this[key]?.let { if (it is kotlinx.serialization.json.JsonNull) null else it.jsonPrimitive.content }

    private fun linksOf(body: String): List<JsonObject> = Json.parseToJsonElement(body).jsonObject["links"]!!.jsonArray.map { it.jsonObject }

    @Test
    fun adminsSeeEveryLinkOwnFirstAndMembersOnlyTheirOwn() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val base = "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}"
        val shared = fixture.canaryWorkspace.shared
        val type = fixture.canaryWorkspace.visibleType
        suspend fun create(browser: io.hiki.server.accounts.Browser, target: String): String {
            assertEquals(HttpStatusCode.Created, browser.json(HttpMethod.Post, "$base/links", target).status, browser.lastBody)
            return Json.parseToJsonElement(browser.lastBody).jsonObject["link"]!!.jsonObject.text("linkId")!!
        }
        // Maria (an Editor) gets Full on `shared` and makes a link there; the admin makes a page link, a template link and
        // one more page link that is revoked.
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Post, "$base/access/commands", """{"commands":[{"kind":"setEntry","pageId":"${shared.value}","subject":{"kind":"user","id":"${fixture.mariaId.value}"},"level":"full"}]}""").status, fixture.admin.lastBody)
        val adminPage = create(fixture.admin, """{"target":{"kind":"page","id":"${shared.value}"},"audience":"signedIn","level":"view"}""")
        val adminTemplate = create(fixture.admin, """{"target":{"kind":"typeTemplate","id":"${type.value}"},"audience":"signedIn"}""")
        val adminRevoked = create(fixture.admin, """{"target":{"kind":"page","id":"${shared.value}"},"audience":"signedIn","level":"view"}""")
        assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Delete, "$base/links/$adminRevoked").status, fixture.admin.lastBody)
        fixture.server.clock.advance(kotlin.time.Duration.parse("1m"))
        val mariaLink = create(fixture.maria, """{"target":{"kind":"page","id":"${shared.value}"},"audience":"signedIn","level":"view"}""")

        // The admin: every link, own first (newest first), then Maria's; titles; the revoked one with its date.
        assertEquals(HttpStatusCode.OK, fixture.admin.get("$base/links/overview").status, fixture.admin.lastBody)
        val adminView = Json.parseToJsonElement(fixture.admin.lastBody).jsonObject
        assertEquals("true", adminView.text("seesAll"))
        val adminLinks = linksOf(fixture.admin.lastBody)
        assertEquals(listOf(adminRevoked, adminTemplate, adminPage, mariaLink), adminLinks.map { it.text("linkId") }, "own first, newest first; then the others")
        assertTrue(adminLinks.all { it.text("workspaceId") == fixture.workspaceA }, "only this workspace's links")
        val revoked = adminLinks.first { it.text("linkId") == adminRevoked }
        assertEquals("revoked", revoked.text("status"))
        assertNotNull(revoked.text("revokedAt"))
        assertNotNull(adminLinks.first { it.text("linkId") == adminPage }.text("targetTitle"), "a page's title")
        assertNotNull(adminLinks.first { it.text("linkId") == adminTemplate }.text("targetTitle"), "a type's name")
        assertTrue(adminLinks.all { (it.text("mayManage") ?: "true") == "true" })

        // Maria: only her own link, although she has Full on `shared`, where the admin's links are.
        assertEquals(HttpStatusCode.OK, fixture.maria.get("$base/links/overview").status, fixture.maria.lastBody)
        assertEquals("false", Json.parseToJsonElement(fixture.maria.lastBody).jsonObject.text("seesAll"))
        assertEquals(listOf(mariaLink), linksOf(fixture.maria.lastBody).map { it.text("linkId") })
        listOf(adminPage, adminTemplate, adminRevoked).forEach { assertFalse(it in fixture.maria.lastBody, "no other link's id for a member") }

        // A guest gets 404, like anyone outside the workspace.
        assertEquals(HttpStatusCode.NotFound, fixture.gina.get("$base/links/overview").status, fixture.gina.lastBody)
    }

    @Test
    fun aCreatorWhoLostFullSeesTheLinkReadOnlyAndMayOnlyRevokeIt() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val base = "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}"
        val shared = fixture.canaryWorkspace.shared
        fun entry(level: String?) = """{"commands":[{"kind":"setEntry","pageId":"${shared.value}","subject":{"kind":"user","id":"${fixture.mariaId.value}"},"level":${level?.let { "\"$it\"" } ?: "null"}}]}"""
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Post, "$base/access/commands", entry("full")).status, fixture.admin.lastBody)
        assertEquals(HttpStatusCode.Created, fixture.maria.json(HttpMethod.Post, "$base/links", """{"target":{"kind":"page","id":"${shared.value}"},"audience":"signedIn","level":"view"}""").status, fixture.maria.lastBody)
        val linkId = Json.parseToJsonElement(fixture.maria.lastBody).jsonObject["link"]!!.jsonObject.text("linkId")!!
        // The admin takes Maria's Full away.
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Post, "$base/access/commands", entry(null)).status, fixture.admin.lastBody)

        fixture.maria.get("$base/links/overview")
        val listed = linksOf(fixture.maria.lastBody).single()
        assertEquals(linkId, listed.text("linkId"))
        assertEquals("false", listed.text("mayManage"), "listed read-only")
        // Changing it is refused (it reads not found, as before); revoking it is allowed.
        assertEquals(HttpStatusCode.NotFound, fixture.maria.json(HttpMethod.Patch, "$base/links/$linkId", """{"level":"edit"}""").status, fixture.maria.lastBody)
        assertEquals(HttpStatusCode.OK, fixture.maria.request(HttpMethod.Delete, "$base/links/$linkId").status, fixture.maria.lastBody)
        fixture.maria.get("$base/links/overview")
        assertEquals("revoked", linksOf(fixture.maria.lastBody).single().text("status"))
        // Restoring would give access back: only those who may manage it.
        assertEquals(HttpStatusCode.NotFound, fixture.maria.request(HttpMethod.Post, "$base/links/$linkId/restore").status, fixture.maria.lastBody)
        // Someone else's link stays out of reach for Maria (not found).
        assertEquals(HttpStatusCode.Created, fixture.admin.json(HttpMethod.Post, "$base/links", """{"target":{"kind":"page","id":"${shared.value}"},"audience":"signedIn","level":"view"}""").status, fixture.admin.lastBody)
        val adminLink = Json.parseToJsonElement(fixture.admin.lastBody).jsonObject["link"]!!.jsonObject.text("linkId")!!
        assertEquals(HttpStatusCode.NotFound, fixture.maria.request(HttpMethod.Delete, "$base/links/$adminLink").status, fixture.maria.lastBody)
    }

    @Test
    fun revokedLinksAreKeptThirtyDaysThenPurged() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val base = "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}"
        val shared = fixture.canaryWorkspace.shared
        assertEquals(HttpStatusCode.Created, fixture.admin.json(HttpMethod.Post, "$base/links", """{"target":{"kind":"page","id":"${shared.value}"},"audience":"signedIn","level":"view"}""").status, fixture.admin.lastBody)
        val linkId = Json.parseToJsonElement(fixture.admin.lastBody).jsonObject["link"]!!.jsonObject.text("linkId")!!
        assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Delete, "$base/links/$linkId").status, fixture.admin.lastBody)
        val accounts = fixture.server.accounts(fixture.builder)

        val storedLink = io.hiki.core.access.LinkId(linkId)
        fixture.admin.get("$base/links/overview")
        assertEquals("revoked", linksOf(fixture.admin.lastBody).single().text("status"), "listed with its status for Restore")

        // (Sessions run out over a month, so the rest is checked on the server's link store.)
        fixture.server.clock.advance(29.days)
        accounts.maintenance()
        assertNotNull(accounts.links.current().link(storedLink), "still kept after 29 days")

        fixture.server.clock.advance(2.days)
        accounts.maintenance()
        assertEquals(null, accounts.links.current().link(storedLink), "deleted after 30 days")
    }
}
