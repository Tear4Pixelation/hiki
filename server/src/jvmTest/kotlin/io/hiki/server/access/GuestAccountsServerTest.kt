package io.hiki.server.access

import io.hiki.core.access.AccessLevel
import io.hiki.core.access.PropertyAccess
import io.hiki.core.access.propertyAccessAt
import io.hiki.core.access.Subject
import io.hiki.core.access.UserId
import io.hiki.core.model.PageId
import io.hiki.core.sync.ScopeLevel
import io.hiki.core.sync.SyncApi
import io.hiki.server.accounts.AccountType
import io.hiki.server.accounts.Actor
import io.hiki.server.accounts.AdminResult
import io.hiki.server.accounts.Browser
import io.hiki.server.accounts.GOOD_PASSWORD
import io.hiki.server.accounts.UserFilter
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
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * **Guest accounts** on a hosted server (docs/guest-accounts.md §10, §11): an invite marked guest makes an account with
 * no organization membership and no personal workspace; it can't create workspaces; it is capped at Can edit / Editor;
 * it has agents only where a page share allows it; its remove-after date disables it; Make member gives it a personal
 * workspace; deleting any account removes its grants (and can erase the name); a guest may delete itself; and a guest
 * account receives only what is shared with it ([aGuestAccountReceivesOnlyItsGrants]). On [HostedCanaryFixture]: A is a
 * shared organization workspace, `admin` the organization's Owner.
 */
class GuestAccountsServerTest {
    private fun body(browser: Browser): JsonObject = Json.parseToJsonElement(browser.lastBody).jsonObject

    private fun JsonObject.text(key: String): String? = this[key]?.jsonPrimitive?.content

    /** A guest invite made by [inviter] through the API, then accepted in a new browser: the guest's browser and id. */
    private suspend fun HostedCanaryFixture.guest(
        inviter: Browser,
        username: String,
        address: String,
        share: String? = null,
        removeAfter: Long? = null,
    ): Pair<Browser, UserId> {
        val fields = buildList {
            add(""""username":"$username"""")
            if (share != null) add(""""share":$share""")
            if (removeAfter != null) add(""""removeAfter":$removeAfter""")
        }.joinToString(",")
        assertEquals(HttpStatusCode.Created, inviter.json(HttpMethod.Post, "/api/v1/guest-invites", "{$fields}").status, inviter.lastBody)
        val path = "/invite/" + body(inviter).text("url")!!.substringAfter("/invite/")
        val guest = builder.browser(address)
        guest.get(path)
        assertTrue("as a guest" in guest.lastBody, "the invite page says it: ${guest.lastBody.take(400)}")
        val joined = guest.post(path, mapOf("displayName" to username.replaceFirstChar { it.uppercase() }, "password" to GOOD_PASSWORD, "confirm" to GOOD_PASSWORD))
        assertEquals(HttpStatusCode.SeeOther, joined.status, guest.lastBody)
        return guest to accounts.userByUsername(username)!!.id
    }

    private fun shareJson(workspace: String, pageId: PageId, level: String, mayAddAgents: Boolean = false, propertyAccess: String? = null): String {
        val access = if (propertyAccess == null) "" else ""","propertyAccess":"$propertyAccess""""
        return """{"workspaceId":"$workspace","pageId":"${pageId.value}","level":"$level","mayAddAgents":$mayAddAgents$access}"""
    }

    private suspend fun Browser.command(workspace: String, pageId: PageId, userId: UserId, level: String?, mayAddAgents: Boolean? = null): HttpStatusCode {
        val levelJson = if (level == null) "null" else "\"$level\""
        val flag = if (mayAddAgents == null) "" else ""","mayAddAgents":$mayAddAgents"""
        return json(
            HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/$workspace/access/commands",
            """{"commands":[{"kind":"setEntry","pageId":"${pageId.value}","subject":{"kind":"user","id":"${userId.value}"},"level":$levelJson$flag}]}""",
        ).status
    }

    /**
     * The invite's page share carries its property access (A16, 2026-12-02): stored on the guest's entry after sign-up as
     * chosen (`edit` with Can comment too, capped when resolved, like any share); none stores none (the guest default,
     * `read`); an unknown name is refused before any link is made.
     */
    @Test
    fun aGuestInvitesShareCarriesItsPropertyAccess() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspace = fixture.workspaceA
        val shared = fixture.canaryWorkspace.shared
        val openInvites = "SELECT COUNT(*) FROM one_time_links WHERE kind = 'invite' AND used_at IS NULL AND revoked_at IS NULL"
        val invitesBefore = fixture.accounts.database.transaction { count(openInvites) }
        val invalid = fixture.admin.json(HttpMethod.Post, "/api/v1/guest-invites", """{"share":${shareJson(workspace, shared, "edit", propertyAccess = "full")}}""")
        assertEquals(HttpStatusCode.BadRequest, invalid.status, fixture.admin.lastBody)
        assertTrue("invalidPropertyAccess" in fixture.admin.lastBody, fixture.admin.lastBody)
        assertEquals(invitesBefore, fixture.accounts.database.transaction { count(openInvites) })

        val cases = listOf(
            Triple("edit", "hidden", PropertyAccess.Hidden),
            Triple("edit", "read", PropertyAccess.Read),
            Triple("edit", "edit", PropertyAccess.Edit),
            Triple("comment", "edit", PropertyAccess.Edit),
        )
        cases.forEachIndexed { index, (level, wireName, stored) ->
            val (_, guestId) = fixture.guest(fixture.admin, "prop.guest$index", "198.51.100.${80 + index}", share = shareJson(workspace, shared, level, propertyAccess = wireName))
            val access = fixture.open(workspace).service.accessSnapshot.tree.access
            assertEquals(AccessLevel.entries.single { it.name.lowercase() == level }, access.entriesOf(shared)[Subject.User(guestId)])
            assertEquals(stored, access.propertyAccessOf(shared, Subject.User(guestId)), "$level / $wireName")
        }
        // Can comment caps a stored `edit` at Can view properties when resolved (core propertyAccessAt).
        assertEquals(PropertyAccess.Read, propertyAccessAt(AccessLevel.Comment, PropertyAccess.Edit))
        // None given: no stored value, the guest default applies.
        val (_, plainId) = fixture.guest(fixture.admin, "prop.plain", "198.51.100.89", share = shareJson(workspace, shared, "edit"))
        val access = fixture.open(workspace).service.accessSnapshot.tree.access
        assertEquals(AccessLevel.Edit, access.entriesOf(shared)[Subject.User(plainId)])
        assertEquals(null, access.propertyAccessOf(shared, Subject.User(plainId)))
    }

    @Test
    fun aGuestInviteMakesAnAccountWithoutOrganizationOrPersonalWorkspace() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspace = fixture.workspaceA
        val shared = fixture.canaryWorkspace.shared
        // Q2 (2026-11-30): members invite guests only from a page they share (GuestInvitesByMembersTest); Owners may without.
        assertEquals(HttpStatusCode.BadRequest, fixture.maria.json(HttpMethod.Post, "/api/v1/guest-invites", "{}").status)
        assertTrue("shareRequired" in fixture.maria.lastBody)
        // ★Q5: never Full on the invite's share.
        assertEquals(HttpStatusCode.BadRequest, fixture.admin.json(HttpMethod.Post, "/api/v1/guest-invites", """{"share":${shareJson(workspace, shared, "full")}}""").status)
        val (lukas, lukasId) = fixture.guest(fixture.admin, "lukas.g", "198.51.100.60", share = shareJson(workspace, shared, "comment"))

        val user = fixture.accounts.user(lukasId)!!
        assertEquals(AccountType.Guest, user.accountType)
        assertEquals(fixture.adminId, user.invitedBy)
        assertEquals(0L, fixture.accounts.database.transaction { count("SELECT COUNT(*) FROM org_members WHERE user_id = ? AND role != 'guest'", lukasId.value) })
        // No personal workspace, ever: the list holds only A, shared through the invite's page share (Can comment).
        assertEquals(listOf(workspace), lukas.workspaceIds())
        val listed = body(lukas)["workspaces"]!!.jsonArray.single().jsonObject
        assertEquals("guest", listed.text("relation"))
        assertTrue(fixture.accounts.workspaces.ownedBy(lukasId).isEmpty())
        assertEquals(AccessLevel.Comment, fixture.open(workspace).service.accessSnapshot.tree.access.entriesOf(shared)[Subject.User(lukasId)])
        // 403 on create.
        assertEquals(HttpStatusCode.Forbidden, lukas.json(HttpMethod.Post, SyncApi.WORKSPACES_PATH, """{"name":"Mine"}""").status)
        assertTrue("guestAccount" in lukas.lastBody, lukas.lastBody)
        // `/me` says so.
        assertEquals(HttpStatusCode.OK, lukas.get("/api/v1/me").status)
        val me = body(lukas)
        assertEquals("guest", me.text("accountType"))
        assertEquals(false, me["mayInviteGuests"]!!.jsonPrimitive.boolean)
        assertEquals(false, me["mayHaveAgents"]!!.jsonPrimitive.boolean)
        assertNotNull(me.text("invitedBy"))
        // Audited.
        val actions = fixture.accounts.database.transaction { query("SELECT action || ' ' || detail_json FROM audit_events WHERE action IN ('invite.created', 'account.signedUp')") { it.text(0) } }
        assertTrue(actions.any { it.startsWith("invite.created") && "\"guest\":\"true\"" in it }, "$actions")
        assertTrue(actions.any { it.startsWith("account.signedUp") && "\"as\":\"guest\"" in it }, "$actions")
        // The organization's guests list has the account; the admin's Guests filter too.
        assertEquals(HttpStatusCode.OK, fixture.admin.get("/api/v1/orgs/${fixture.orgId}/guests").status, fixture.admin.lastBody)
        val row = body(fixture.admin)["guests"]!!.jsonArray.map { it.jsonObject }.single { it.text("userId") == lukasId.value }
        assertEquals("guest", row.text("accountType"))
        assertEquals(listOf(lukasId), fixture.accounts.admin.listUsers(UserFilter.Guests).map { it.user.id })
    }

    @Test
    fun guestAccountsAreCappedAtCanEditAndEditor() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspace = fixture.workspaceA
        val shared = fixture.canaryWorkspace.shared
        val (lukas, lukasId) = fixture.guest(fixture.admin, "lukas.g", "198.51.100.61", share = shareJson(workspace, shared, "edit"))
        // Full on a page: 409 guestCap; Admin role: 409 guestCap.
        assertEquals(HttpStatusCode.Conflict, fixture.admin.command(workspace, shared, lukasId, "full"), fixture.admin.lastBody)
        assertTrue("guestCap" in fixture.admin.lastBody, fixture.admin.lastBody)
        val asAdmin = fixture.admin.json(HttpMethod.Post, SyncApi.workspaceMembersPath(workspace), """{"username":"lukas.g","role":"admin"}""")
        assertEquals(HttpStatusCode.Conflict, asAdmin.status, fixture.admin.lastBody)
        assertTrue("guestCap" in fixture.admin.lastBody, fixture.admin.lastBody)
        // Editor is allowed, but an Editor's Full baseline (editors may share) is capped at Can edit for a guest.
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Post, SyncApi.workspaceMembersPath(workspace), """{"username":"lukas.g","role":"editor"}""").status, fixture.admin.lastBody)
        val levels = fixture.open(workspace).service.visibilityOf("u:${lukasId.value}").levels
        assertTrue(levels.values.any { it == ScopeLevel.Edit }, "$levels")
        assertFalse(levels.values.any { it == ScopeLevel.Full }, "no Full anywhere: $levels")
        // So no sharing onward.
        assertEquals(HttpStatusCode.Forbidden, lukas.command(workspace, shared, fixture.felixId, "view"), lukas.lastBody)
        assertTrue("needsFullAccess" in lukas.lastBody, lukas.lastBody)
    }

    @Test
    fun aGuestHasAgentsOnlyWhereAPageShareAllowsIt() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspace = fixture.workspaceA
        val shared = fixture.canaryWorkspace.shared
        val (lukas, lukasId) = fixture.guest(fixture.admin, "lukas.g", "198.51.100.62", share = shareJson(workspace, shared, "comment"))
        assertEquals(HttpStatusCode.Forbidden, lukas.json(HttpMethod.Post, "/api/v1/account/agents", """{"name":"Bot","keyName":"Laptop"}""").status)
        assertTrue("guestAccount" in lukas.lastBody, lukas.lastBody)
        assertEquals(HttpStatusCode.OK, fixture.admin.command(workspace, shared, lukasId, "comment", mayAddAgents = true), fixture.admin.lastBody)
        assertEquals(HttpStatusCode.Created, lukas.json(HttpMethod.Post, "/api/v1/account/agents", """{"name":"Bot","keyName":"Laptop"}""").status, lukas.lastBody)
        lukas.get("/api/v1/me")
        assertEquals(true, body(lukas)["mayHaveAgents"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun theRemoveAfterDateDisablesTheGuestAndItsKeys() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspace = fixture.workspaceA
        val shared = fixture.canaryWorkspace.shared
        val tomorrow = fixture.accounts.clock.now().toEpochMilliseconds() + 86_400_000L
        val (lukas, lukasId) = fixture.guest(fixture.admin, "lukas.g", "198.51.100.63", share = shareJson(workspace, shared, "comment", mayAddAgents = true), removeAfter = tomorrow)
        assertEquals(tomorrow, fixture.accounts.user(lukasId)!!.removeAfter?.toEpochMilliseconds())
        assertEquals(HttpStatusCode.Created, lukas.json(HttpMethod.Post, "/api/v1/account/agents", """{"name":"Bot","keyName":"Laptop"}""").status, lukas.lastBody)
        // Not due yet; listed as due soon.
        assertTrue(fixture.accounts.guests.expireDue().isEmpty())
        assertEquals(listOf(lukasId), fixture.accounts.guests.dueForRemoval().map { it.id })
        // The date passes (set directly: the API refuses past dates).
        fixture.accounts.database.transaction { execute("UPDATE users SET remove_after = ? WHERE id = ?", 1L, lukasId.value) }
        assertEquals(listOf(lukasId), fixture.accounts.guests.expireDue())
        assertEquals(UserStatus.Disabled, fixture.accounts.user(lukasId)!!.status)
        assertTrue(fixture.accounts.guests.expireDue().isEmpty(), "idempotent")
        assertEquals(listOf(lukasId), fixture.accounts.guests.expired().map { it.id })
        assertEquals(HttpStatusCode.Unauthorized, lukas.get("/api/v1/me").status)
        val (expired, liveKeys) = fixture.accounts.database.transaction {
            count("SELECT COUNT(*) FROM audit_events WHERE action = 'account.expired' AND target_id = ?", lukasId.value) to
                count("SELECT COUNT(*) FROM agent_keys JOIN agents ON agents.id = agent_keys.agent_id WHERE agents.owner_user_id = ? AND agent_keys.revoked_at IS NULL", lukasId.value)
        }
        assertEquals(1L, expired)
        assertEquals(0L, liveKeys)
        // The share stays (inert while disabled).
        assertEquals(AccessLevel.Comment, fixture.open(workspace).service.accessSnapshot.tree.access.entriesOf(shared)[Subject.User(lukasId)])
    }

    @Test
    fun makeMemberGivesThePersonalWorkspace() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val (lukas, lukasId) = fixture.guest(fixture.admin, "lukas.g", "198.51.100.64", removeAfter = fixture.accounts.clock.now().toEpochMilliseconds() + 86_400_000L)
        assertTrue(lukas.workspaceIds().isEmpty(), "nothing shared yet: no workspaces at all")
        // Felix (not an organization admin here) can't; the Owner can.
        val byFelix = fixture.felix.request(HttpMethod.Post, "/api/v1/orgs/${fixture.orgId}/guests/${lukasId.value}/make-member").status
        assertTrue(byFelix == HttpStatusCode.NotFound || byFelix == HttpStatusCode.Forbidden, "$byFelix")
        assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Post, "/api/v1/orgs/${fixture.orgId}/guests/${lukasId.value}/make-member").status, fixture.admin.lastBody)
        val user = fixture.accounts.user(lukasId)!!
        assertEquals(AccountType.Member, user.accountType)
        assertEquals(null, user.removeAfter)
        assertEquals("member", fixture.accounts.organizations.roleOf(io.hiki.core.access.OrgId(fixture.orgId), lukasId)?.wireName)
        val personal = lukas.workspaceIds()
        assertEquals(1, personal.size, "the personal workspace appears on the next list")
        assertEquals(listOf(personal.single()), fixture.accounts.workspaces.ownedBy(lukasId).map { it.id })
        assertEquals(1L, fixture.accounts.database.transaction { count("SELECT COUNT(*) FROM audit_events WHERE action = 'account.madeMember' AND target_id = ?", lukasId.value) })
        // Now a member: 409 alreadyMember.
        assertEquals(HttpStatusCode.Conflict, fixture.admin.request(HttpMethod.Post, "/api/v1/orgs/${fixture.orgId}/guests/${lukasId.value}/make-member").status)
    }

    @Test
    fun deletingAnAccountRemovesItsGrantsAndMayEraseTheName() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspace = fixture.workspaceA
        val shared = fixture.canaryWorkspace.shared
        val (_, noraId) = fixture.guest(fixture.admin, "nora", "198.51.100.65", share = shareJson(workspace, shared, "comment"))
        val result = fixture.accounts.admin.deleteUser(noraId, Actor.System, eraseName = true)
        assertTrue(result is AdminResult.Done, "$result")
        val nora = fixture.accounts.user(noraId)!!
        assertEquals("Former user", nora.shownName)
        assertEquals(null, fixture.open(workspace).service.accessSnapshot.tree.access.entriesOf(shared)[Subject.User(noraId)])
        assertEquals(0L, fixture.accounts.database.transaction { count("SELECT COUNT(*) FROM workspace_index WHERE user_id = ?", noraId.value) })
        assertFalse(fixture.accounts.guests.isGuest(noraId), "out of the in-memory set")
        // Any account (★Q8): Maria, an Editor member of A, loses her membership there; her name stays "(deleted)".
        assertTrue(fixture.accounts.admin.deleteUser(fixture.mariaId, Actor.System) is AdminResult.Done)
        assertFalse(fixture.mariaId in fixture.open(workspace).service.accessSnapshot.tree.access.members)
        assertEquals("Maria (deleted)", fixture.accounts.user(fixture.mariaId)!!.shownName)
    }

    @Test
    fun aGuestMayDeleteItsOwnAccountAndAMemberMayNot() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val (ida, idaId) = fixture.guest(fixture.admin, "ida", "198.51.100.66", share = shareJson(fixture.workspaceA, fixture.canaryWorkspace.shared, "view"))
        assertEquals(HttpStatusCode.Conflict, fixture.felix.json(HttpMethod.Delete, "/api/v1/account", "{}").status)
        assertEquals(UserStatus.Active, fixture.accounts.user(fixture.felixId)!!.status)
        // Signed up just now: the password entry is recent.
        assertEquals(HttpStatusCode.OK, ida.json(HttpMethod.Delete, "/api/v1/account", """{"eraseName":false}""").status, ida.lastBody)
        val deleted = fixture.accounts.user(idaId)!!
        assertEquals(UserStatus.Deleted, deleted.status)
        assertEquals("Ida (deleted)", deleted.shownName)
        assertEquals(HttpStatusCode.Unauthorized, ida.get("/api/v1/me").status)
        val audit = fixture.accounts.database.transaction { query("SELECT detail_json FROM audit_events WHERE action = 'user.deleted' AND target_id = ?", idaId.value) { it.text(0) } }
        assertTrue(audit.single().contains("\"by\":\"self\""), "$audit")
    }

    @Test
    fun theAdminAccountInvitesAGuestWithARemoveAfterDate() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val admin = fixture.adminAccount
        admin.get("/admin/invites?dialog=invite")
        assertEquals(HttpStatusCode.OK, admin.post("/admin/invites", mapOf("account" to "guest", "removeAfter" to "30", "days" to "7", "back" to "/admin/invites")).status, admin.lastBody)
        assertTrue("guest account" in admin.lastBody, admin.lastBody.take(600))
        val invite = fixture.accounts.admin.listInvites().single()
        assertTrue(invite.payload.guest)
        assertNotNull(invite.payload.removeAfter)
        assertEquals(null, invite.payload.orgId)
    }

    /**
     * guest-accounts.md §13: the People page's split button Invite | ▾ (Invite a member… / Invite a guest…, Guest
     * preselected), and `/me` saying why a member may not invite (the palette's disabled entry).
     */
    @Test
    fun thePeoplePageOffersInviteAndMeSaysWhyNot() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val owner = fixture.admin
        assertEquals(HttpStatusCode.OK, owner.get("/admin/people").status)
        assertTrue("split-btn" in owner.lastBody && "Invite a guest…" in owner.lastBody, owner.lastBody.take(400))
        assertTrue("/admin/people?dialog=invite&amp;account=guest" in owner.lastBody || "/admin/people?dialog=invite&account=guest" in owner.lastBody)
        assertEquals(HttpStatusCode.OK, owner.get("/admin/people?dialog=invite&account=guest").status)
        assertTrue(Regex("""value="guest"[^>]*checked""").containsMatchIn(owner.lastBody), "Guest is preselected")
        owner.get("/api/v1/me")
        assertEquals(null, body(owner).text("peopleInviteRefusal"))
        assertEquals(null, body(owner).text("guestInviteRefusal"))

        // A member while "Members may invite guests" is off: the reason, for the palette.
        assertEquals(HttpStatusCode.OK, owner.json(HttpMethod.Patch, "/api/v1/orgs/${fixture.orgId}", """{"membersMayInviteGuests":false}""").status, owner.lastBody)
        fixture.felix.get("/api/v1/me")
        assertEquals("false", body(fixture.felix).text("mayInviteGuests"))
        assertEquals(io.hiki.core.accounts.GuestRefusals.MEMBERS_MAY_NOT_INVITE, body(fixture.felix).text("guestInviteRefusal"))
        assertEquals(null, body(fixture.felix).text("peopleInviteRefusal"), "only Owners and Admins hear about it")
    }

    /**
     * The leak suite for guest accounts (OrganizationLeakTest style): a guest account with one Can comment share on A's
     * `shared` receives exactly what the oracle allows there, nothing of B, and no organization data.
     */
    @Test
    fun aGuestAccountReceivesOnlyItsGrants() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspace = fixture.workspaceA
        val (lukas, lukasId) = fixture.guest(fixture.admin, "lukas.g", "198.51.100.67", share = shareJson(workspace, fixture.canaryWorkspace.shared, "comment"))
        val oracle = fixture.oracleFor(lukasId)
        val problems = ArrayList<String>()
        suspend fun check(label: String, status: HttpStatusCode? = null) {
            val leaks = fixture.leaks(lukas.lastBody, oracle)
            if (leaks.isNotEmpty()) problems += "$label → $leaks"
            if (fixture.workspaceB in lukas.lastBody) problems += "$label → workspace B's id"
        }
        lukas.workspaceFeed(workspace)
        check("feed of A")
        assertTrue(fixture.canaryWorkspace.shared.value in lukas.lastBody, "the shared page arrives")
        lukas.workspaceFeed(fixture.workspaceB)
        check("feed of B")
        for (path in listOf(
            SyncApi.WORKSPACES_PATH, "/api/v1/me", "/api/v1/shared-with-me", "${SyncApi.WORKSPACE_PREFIX}/$workspace/members",
            "${SyncApi.WORKSPACE_PREFIX}/$workspace/people?query=m", "/api/v1/orgs/${fixture.orgId}/members", "/api/v1/orgs/${fixture.orgId}/guests",
            "${SyncApi.WORKSPACE_PREFIX}/$workspace/pages/${fixture.canaryWorkspace.hidden.value}/share",
            "${SyncApi.WORKSPACE_PREFIX}/$workspace/pages/${fixture.canaryWorkspace.shared.value}/share",
        )) {
            lukas.get(path)
            check(path)
        }
        // No member list and no organization for a guest.
        assertEquals(HttpStatusCode.NotFound, lukas.get("/api/v1/orgs/${fixture.orgId}/members").status)
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }

    /**
     * The leak case of Guest invite links (Member | Guest, 2026-12-01): a guest account made from a workspace link of A
     * (Viewer) receives exactly what the oracle allows on A, nothing of B, no organization data and no invite links.
     */
    @Test
    fun aGuestFromAWorkspaceLinkReceivesOnlyItsGrants() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspace = fixture.workspaceA
        val expiresAt = (fixture.server.clock.now() + kotlin.time.Duration.parse("7d")).toEpochMilliseconds()
        val links = "${SyncApi.WORKSPACE_PREFIX}/$workspace/invite-links"
        assertEquals(
            HttpStatusCode.Created,
            fixture.admin.json(HttpMethod.Post, links, """{"role":"viewer","account":"guest","allowNewAccounts":true,"maxUses":3,"expiresAt":$expiresAt}""").status,
            fixture.admin.lastBody,
        )
        val created = body(fixture.admin)
        val linkId = created["link"]!!.jsonObject.text("id")!!
        val token = created.text("url")!!.substringAfterLast('/')
        val rita = fixture.builder.browser("198.51.100.68")
        assertEquals(HttpStatusCode.OK, rita.get("/join/$token/signup").status, rita.lastBody)
        val joined = rita.post("/join/$token/signup", mapOf("username" to "rita.g", "displayName" to "Rita", "password" to GOOD_PASSWORD, "confirm" to GOOD_PASSWORD))
        assertEquals(HttpStatusCode.SeeOther, joined.status, rita.lastBody)
        val ritaId = fixture.accounts.userByUsername("rita.g")!!.id
        assertTrue(fixture.accounts.user(ritaId)!!.isGuestAccount)
        val oracle = fixture.oracleFor(ritaId)
        val problems = ArrayList<String>()
        suspend fun check(label: String) {
            val leaks = fixture.leaks(rita.lastBody, oracle)
            if (leaks.isNotEmpty()) problems += "$label → $leaks"
            if (fixture.workspaceB in rita.lastBody) problems += "$label → workspace B's id"
            if (token in rita.lastBody) problems += "$label → the link's token"
        }
        rita.workspaceFeed(workspace)
        check("feed of A")
        rita.workspaceFeed(fixture.workspaceB)
        check("feed of B")
        for (path in listOf(
            SyncApi.WORKSPACES_PATH, "/api/v1/me", "/api/v1/shared-with-me", "${SyncApi.WORKSPACE_PREFIX}/$workspace/members",
            "${SyncApi.WORKSPACE_PREFIX}/$workspace/people?query=m", "/api/v1/orgs/${fixture.orgId}/members", "/api/v1/orgs/${fixture.orgId}/guests",
            links, "/api/v1/invite-links/$linkId", "/api/v1/invite-links/$linkId/address", "/api/v1/orgs/${fixture.orgId}/invite-links",
            "${SyncApi.WORKSPACE_PREFIX}/$workspace/pages/${fixture.canaryWorkspace.hidden.value}/share",
        )) {
            rita.get(path)
            check(path)
        }
        assertEquals(HttpStatusCode.NotFound, rita.get("/api/v1/invite-links/$linkId").status, "a guest doesn't see the link")
        assertEquals(HttpStatusCode.NotFound, rita.get("/api/v1/orgs/${fixture.orgId}/members").status)
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }

    /**
     * `GET …/w/{id}/names` (guest-accounts.md §8): a guest learns the shown names of the comment authors on pages it can
     * see, never of ids written in a comment's text or unrelated to the workspace (security review A6); members also get
     * members and people with page shares; deleted accounts read "Name (deleted)".
     */
    @Test
    fun namesAnswerOnlyPeopleRelatedToTheWorkspace() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspace = fixture.workspaceA
        val shared = fixture.canaryWorkspace.shared
        val (lukas, lukasId) = fixture.guest(fixture.admin, "lukas.g", "198.51.100.68", share = shareJson(workspace, shared, "comment"))
        // Gina (an organization guest, raised to Can comment) comments on the shared page and mentions Felix (not in A).
        assertEquals(HttpStatusCode.OK, fixture.admin.command(workspace, shared, fixture.ginaId, "comment"), fixture.admin.lastBody)
        val comment = io.hiki.core.operations.Change.CommentCreate(
            io.hiki.core.comments.ThreadId.generate(), shared, io.hiki.core.notifications.CommentLevel.Page, io.hiki.core.comments.CommentId.generate(),
            io.hiki.core.comments.CommentAuthorRef.Person(fixture.ginaId.value), "Ask [@Felix](hiki:user/${fixture.felixId.value})",
        )
        assertEquals(HttpStatusCode.OK, fixture.gina.push(workspace, io.hiki.server.TestDevice(), comment).status, fixture.gina.lastBody)
        assertFalse("rejected" in fixture.gina.lastBody, fixture.gina.lastBody)
        val stranger = java.util.UUID.randomUUID().toString()
        val ids = listOf(fixture.mariaId, fixture.felixId, fixture.ginaId, fixture.adminId, lukasId).joinToString(",") { it.value } + ",$stranger,not-an-id"
        assertEquals(HttpStatusCode.OK, lukas.get("${SyncApi.WORKSPACE_PREFIX}/$workspace/names?ids=$ids").status, lukas.lastBody)
        // The guest: the comment's author and itself; not Maria (a member it has no reason to know), Felix (only in the
        // text), the admin or a stranger.
        assertEquals(mapOf(fixture.ginaId.value to "Gina", lukasId.value to "Lukas.g"), body(lukas)["names"]!!.jsonObject.mapValues { it.value.jsonPrimitive.content })
        // A member (the Owner) also gets members (Maria) and page shares; still not Felix or a stranger.
        assertEquals(HttpStatusCode.OK, fixture.admin.get("${SyncApi.WORKSPACE_PREFIX}/$workspace/names?ids=$ids").status, fixture.admin.lastBody)
        val forAdmin = body(fixture.admin)["names"]!!.jsonObject.keys
        assertTrue(fixture.ginaId.value in forAdmin && fixture.mariaId.value in forAdmin && lukasId.value in forAdmin, "$forAdmin")
        assertFalse(fixture.felixId.value in forAdmin || stranger in forAdmin, "$forAdmin")
        // A deleted author keeps the name, marked (its share is gone, its comment stays).
        assertTrue(fixture.accounts.admin.deleteUser(fixture.ginaId, Actor.System) is AdminResult.Done)
        lukas.get("${SyncApi.WORKSPACE_PREFIX}/$workspace/names?ids=${fixture.ginaId.value}")
        assertEquals("Gina (deleted)", body(lukas)["names"]!!.jsonObject[fixture.ginaId.value]!!.jsonPrimitive.content)
        // Felix, outside A: 404, whatever he asks.
        assertEquals(HttpStatusCode.NotFound, fixture.felix.get("${SyncApi.WORKSPACE_PREFIX}/$workspace/names?ids=$ids").status)
        // Too many ids.
        val many = (1..101).joinToString(",") { java.util.UUID.randomUUID().toString() }
        assertEquals(HttpStatusCode.BadRequest, lukas.get("${SyncApi.WORKSPACE_PREFIX}/$workspace/names?ids=$many").status)
    }
}
