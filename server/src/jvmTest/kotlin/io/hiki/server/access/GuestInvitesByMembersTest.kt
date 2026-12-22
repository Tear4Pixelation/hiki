package io.hiki.server.access

import io.hiki.core.access.UserId
import io.hiki.core.model.PageId
import io.hiki.core.sync.SyncApi
import io.hiki.server.accounts.Browser
import io.hiki.server.accounts.GOOD_PASSWORD
import io.hiki.server.accounts.UserStatus
import io.hiki.server.accounts.browser
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * **Guest invites by members** (docs/guest-accounts.md Q2, decided 2026-11-30): any organization member may invite a guest
 * only from a page they can share, the invite carrying that share; the inviter is the guest's sponsor; "Members may
 * invite guests" and "Guests per member" are organization settings enforced by the server; a guest with no access left
 * for 30 days is disabled and due for removal. On [HostedCanaryFixture]: `maria` is an Editor of A and an organization
 * member, `admin` the Owner, `gina` an organization guest.
 */
class GuestInvitesByMembersTest {
    private fun body(browser: Browser): JsonObject = Json.parseToJsonElement(browser.lastBody).jsonObject

    private fun JsonObject.text(key: String): String? = this[key]?.jsonPrimitive?.content

    private fun shareJson(workspace: String, pageId: PageId, level: String = "comment", mayAddAgents: Boolean = false): String =
        """{"workspaceId":"$workspace","pageId":"${pageId.value}","level":"$level","mayAddAgents":$mayAddAgents}"""

    private suspend fun Browser.invite(share: String?, username: String? = null): HttpStatusCode {
        val fields = listOfNotNull(username?.let { """"username":"$it"""" }, share?.let { """"share":$it""" }).joinToString(",")
        return json(HttpMethod.Post, "/api/v1/guest-invites", "{$fields}").status
    }

    private suspend fun Browser.setEntry(workspace: String, pageId: PageId, userId: UserId, level: String?): HttpStatusCode {
        val levelJson = if (level == null) "null" else "\"$level\""
        return json(
            HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/$workspace/access/commands",
            """{"commands":[{"kind":"setEntry","pageId":"${pageId.value}","subject":{"kind":"user","id":"${userId.value}"},"level":$levelJson}]}""",
        ).status
    }

    private suspend fun Browser.shareDialog(workspace: String, pageId: PageId): JsonObject {
        assertEquals(HttpStatusCode.OK, get("${SyncApi.WORKSPACE_PREFIX}/$workspace/pages/${pageId.value}/share").status, lastBody)
        return Json.parseToJsonElement(lastBody).jsonObject
    }

    /** Accepts the invite [inviter] just created (its answer is [Browser.lastBody]) in a new browser. */
    private suspend fun HostedCanaryFixture.accept(inviter: Browser, username: String, address: String): Pair<Browser, UserId> {
        val path = "/invite/" + body(inviter).text("url")!!.substringAfter("/invite/")
        val guest = builder.browser(address)
        guest.get(path)
        val joined = guest.post(path, mapOf("displayName" to username.replaceFirstChar { it.uppercase() }, "password" to GOOD_PASSWORD, "confirm" to GOOD_PASSWORD))
        assertEquals(HttpStatusCode.SeeOther, joined.status, guest.lastBody)
        return guest to accounts.userByUsername(username)!!.id
    }

    @Test
    fun aMemberInvitesAGuestFromAPageTheyShareAndSponsorsIt() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspace = fixture.workspaceA
        val shared = fixture.canaryWorkspace.shared
        assertEquals(HttpStatusCode.OK, fixture.admin.setEntry(workspace, shared, fixture.mariaId, "full"), fixture.admin.lastBody)
        // Without the page share: refused; an organization guest never invites.
        assertEquals(HttpStatusCode.BadRequest, fixture.maria.invite(share = null), fixture.maria.lastBody)
        assertTrue("shareRequired" in fixture.maria.lastBody)
        assertEquals(HttpStatusCode.Forbidden, fixture.gina.invite(shareJson(workspace, shared)), fixture.gina.lastBody)
        assertTrue("mayNotInvite" in fixture.gina.lastBody, fixture.gina.lastBody)
        // The share dialog offers it to Maria (Full here, guests allowed).
        val dialog = fixture.maria.shareDialog(workspace, shared)
        assertEquals(true, dialog["mayInviteGuests"]!!.jsonPrimitive.boolean)
        assertNull(dialog.text("guestInviteRefusal"))
        // With the share: the invite, accepted, gives the page at the chosen level and names Maria as the sponsor.
        assertEquals(HttpStatusCode.Created, fixture.maria.invite(shareJson(workspace, shared, "edit", mayAddAgents = true), username = "lukas.g"), fixture.maria.lastBody)
        val (_, lukasId) = fixture.accept(fixture.maria, "lukas.g", "198.51.100.90")
        assertEquals(fixture.mariaId, fixture.accounts.user(lukasId)!!.invitedBy)
        val entry = fixture.open(workspace).service.accessSnapshot.tree.access
        assertEquals(io.hiki.core.access.AccessLevel.Edit, entry.entriesOf(shared)[io.hiki.core.access.Subject.User(lukasId)])
        assertTrue(entry.mayAddAgentsOf(shared, io.hiki.core.access.Subject.User(lukasId)), "the invite's agents choice")
        // "Invited by Maria" in the organization's guests list.
        assertEquals(HttpStatusCode.OK, fixture.admin.get("/api/v1/orgs/${fixture.orgId}/guests").status, fixture.admin.lastBody)
        val row = body(fixture.admin)["guests"]!!.jsonArray.map { it.jsonObject }.single { it.text("userId") == lukasId.value }
        assertEquals("Maria", row.text("invitedBy"))
        assertEquals(1, fixture.accounts.guests.sponsoredBy(fixture.mariaId))
    }

    @Test
    fun theOrganizationSettingsLimitMembersInvites() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspace = fixture.workspaceA
        val shared = fixture.canaryWorkspace.shared
        assertEquals(HttpStatusCode.OK, fixture.admin.setEntry(workspace, shared, fixture.mariaId, "full"), fixture.admin.lastBody)
        val org = "/api/v1/orgs/${fixture.orgId}"
        // Defaults: on, 20.
        assertEquals(HttpStatusCode.OK, fixture.admin.get(org).status, fixture.admin.lastBody)
        val settings = body(fixture.admin)["settings"]!!.jsonObject
        assertEquals("true", settings.text("membersMayInviteGuests"))
        assertEquals("20", settings.text("guestsPerMember"))
        // Only the offered limits.
        assertEquals(HttpStatusCode.Conflict, fixture.admin.json(HttpMethod.Patch, org, """{"guestsPerMember":7}""").status, fixture.admin.lastBody)
        assertTrue("invalidLimit" in fixture.admin.lastBody, fixture.admin.lastBody)
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Patch, org, """{"guestsPerMember":5}""").status, fixture.admin.lastBody)
        // Five open guest invites, then the limit; revoking one makes room again.
        val ids = (1..5).map {
            assertEquals(HttpStatusCode.Created, fixture.maria.invite(shareJson(workspace, shared)), fixture.maria.lastBody)
            body(fixture.maria).text("id")!!
        }
        assertEquals(HttpStatusCode.Conflict, fixture.maria.invite(shareJson(workspace, shared)), fixture.maria.lastBody)
        assertTrue("guestLimitReached" in fixture.maria.lastBody, fixture.maria.lastBody)
        val limited = fixture.maria.shareDialog(workspace, shared)
        assertEquals(false, limited["mayInviteGuests"]!!.jsonPrimitive.boolean)
        assertEquals("guestLimitReached", limited.text("guestInviteRefusal"))
        assertEquals("5", limited.text("guestsPerMember"))
        assertEquals(HttpStatusCode.OK, fixture.maria.json(HttpMethod.Delete, "/api/v1/guest-invites/${ids.first()}", "").status, fixture.maria.lastBody)
        assertEquals(HttpStatusCode.Created, fixture.maria.invite(shareJson(workspace, shared)), fixture.maria.lastBody)
        // Owners keep their rights: no limit, no share needed.
        assertEquals(HttpStatusCode.Created, fixture.admin.invite(share = null), fixture.admin.lastBody)
        // "Members may invite guests" off: members refused, Owners still invite; audited.
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Patch, org, """{"membersMayInviteGuests":false}""").status, fixture.admin.lastBody)
        assertEquals(HttpStatusCode.Forbidden, fixture.maria.invite(shareJson(workspace, shared)), fixture.maria.lastBody)
        assertTrue("membersMayNotInvite" in fixture.maria.lastBody, fixture.maria.lastBody)
        assertEquals("membersMayNotInvite", fixture.maria.shareDialog(workspace, shared).text("guestInviteRefusal"))
        assertEquals(HttpStatusCode.Created, fixture.admin.invite(share = null), fixture.admin.lastBody)
        assertEquals(HttpStatusCode.OK, fixture.maria.get("/api/v1/me").status)
        assertEquals(false, body(fixture.maria)["mayInviteGuests"]!!.jsonPrimitive.boolean)
        val changed = fixture.accounts.database.transaction {
            query("SELECT detail_json FROM audit_events WHERE action = 'org.settingChanged'") { it.text(0) }
        }
        assertTrue(changed.any { "membersMayInviteGuests" in it } && changed.any { "guestsPerMember" in it }, "$changed")
    }

    @Test
    fun ownersSetBothInTheAdminAreasSettings() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val panel = fixture.builder.application.attributes[io.hiki.server.AdminPanelKey]
        // Felix becomes an Owner (the fixture's admin account sees no organization pages).
        panel.directory.makeOwner(io.hiki.server.accounts.Actor.Person(fixture.adminId, null), fixture.felixId, null)
        val owner = fixture.felix
        owner.get("/admin/settings")
        assertTrue("Members may invite guests" in owner.lastBody && "Guests per member" in owner.lastBody, owner.lastBody.take(400))
        assertEquals(HttpStatusCode.SeeOther, owner.post("/admin/settings", mapOf("key" to "guestsPerMember", "value" to "50")).status, owner.lastBody)
        owner.get("/admin/settings")
        assertEquals(HttpStatusCode.SeeOther, owner.post("/admin/settings", mapOf("key" to "membersMayInviteGuests", "value" to "false")).status, owner.lastBody)
        val settings = fixture.accounts.organizations.organization(io.hiki.core.access.OrgId(fixture.orgId))!!.settings
        assertEquals(50, settings.guestsPerMember)
        assertEquals(false, settings.membersMayInviteGuests)
        // A limit that isn't offered changes nothing.
        owner.get("/admin/settings")
        owner.post("/admin/settings", mapOf("key" to "guestsPerMember", "value" to "7"))
        assertEquals(50, fixture.accounts.organizations.organization(io.hiki.core.access.OrgId(fixture.orgId))!!.settings.guestsPerMember)
    }

    @Test
    fun aGuestWithNoAccessFor30DaysIsDisabledAndDueForRemoval() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspace = fixture.workspaceA
        val shared = fixture.canaryWorkspace.shared
        assertEquals(HttpStatusCode.Created, fixture.admin.invite(shareJson(workspace, shared), username = "lukas.g"), fixture.admin.lastBody)
        val (lukas, lukasId) = fixture.accept(fixture.admin, "lukas.g", "198.51.100.91")
        // With access: nothing happens.
        assertTrue(fixture.accounts.guests.expireWithoutAccess().isEmpty())
        assertNull(fixture.accounts.guests.noAccessSince(lukasId))
        // Everything unshared: marked on the next run, not disabled yet.
        assertEquals(HttpStatusCode.OK, fixture.admin.setEntry(workspace, shared, lukasId, null), fixture.admin.lastBody)
        assertTrue(fixture.accounts.guests.expireWithoutAccess().isEmpty())
        val since = assertNotNull(fixture.accounts.guests.noAccessSince(lukasId))
        assertTrue(fixture.accounts.guests.expireWithoutAccess().isEmpty(), "the mark stays")
        assertEquals(since, fixture.accounts.guests.noAccessSince(lukasId))
        // Shared again: the mark goes.
        assertEquals(HttpStatusCode.OK, fixture.admin.setEntry(workspace, shared, lukasId, "view"), fixture.admin.lastBody)
        assertTrue(fixture.accounts.guests.expireWithoutAccess().isEmpty())
        assertNull(fixture.accounts.guests.noAccessSince(lukasId))
        // Unshared for 30 days (the mark set back directly): disabled, signed out, due for removal, audited; idempotent.
        assertEquals(HttpStatusCode.OK, fixture.admin.setEntry(workspace, shared, lukasId, null), fixture.admin.lastBody)
        val longAgo = fixture.accounts.clock.now().toEpochMilliseconds() - 31L * 86_400_000L
        fixture.accounts.database.transaction { execute("UPDATE users SET no_access_since = ? WHERE id = ?", longAgo, lukasId.value) }
        assertEquals(listOf(lukasId), fixture.accounts.guests.expireWithoutAccess())
        assertEquals(UserStatus.Disabled, fixture.accounts.user(lukasId)!!.status)
        assertEquals(HttpStatusCode.Unauthorized, lukas.get("/api/v1/me").status)
        assertTrue(fixture.accounts.guests.expireWithoutAccess().isEmpty(), "idempotent")
        assertEquals(listOf(lukasId), fixture.accounts.guests.expired().map { it.id })
        val audited = fixture.accounts.database.transaction {
            count("SELECT COUNT(*) FROM audit_events WHERE action = 'account.noAccessExpired' AND target_id = ?", lukasId.value)
        }
        assertEquals(1L, audited)
        // The Overview lists it as due for removal.
        val due = io.hiki.server.accounts.GuestPages.dueForRemoval(fixture.accounts).single()
        assertTrue(due.disabled && due.noAccess)
        // Enabling it starts the 30 days afresh.
        fixture.accounts.admin.setDisabled(lukasId, disabled = false, actor = io.hiki.server.accounts.Actor.System)
        assertNull(fixture.accounts.guests.noAccessSince(lukasId))
    }
}
