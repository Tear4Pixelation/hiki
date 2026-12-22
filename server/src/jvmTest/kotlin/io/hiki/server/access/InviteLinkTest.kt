package io.hiki.server.access

import io.hiki.core.access.GroupScope
import io.hiki.core.access.OrgId
import io.hiki.core.access.UserId
import io.hiki.core.model.newUuidV7
import io.hiki.core.sync.SyncApi
import io.hiki.server.accounts.Actor
import io.hiki.server.accounts.Browser
import io.hiki.server.accounts.GOOD_PASSWORD
import io.hiki.server.accounts.InviteAccountsParts
import io.hiki.server.accounts.InviteLinkDirectory
import io.hiki.server.accounts.InvitePayloadOfLink
import io.hiki.server.accounts.browser
import io.hiki.server.accounts.signInThroughLogin
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days

/**
 * Invite links on a real hosted server (docs/accounts.md §7a GR6, M8.7 GR-M5): what a use gives at both levels, the
 * limits, a blocked user refused **before** a use is spent (mutant 16), used-up / expired / revoked / reset / unknown
 * links, the pending join through sign-in and a new account, and a use count that concurrent uses can't overrun
 * (mutant 9: `use_count <= max_uses`).
 */
class InviteLinkTest {
    private fun body(browser: Browser): JsonObject = Json.parseToJsonElement(browser.lastBody).jsonObject

    private fun HostedCanaryFixture.inDays(days: Int): Long = (server.clock.now() + days.days).toEpochMilliseconds()

    private val HostedCanaryFixture.org get() = "/api/v1/orgs/$orgId"

    /** Creates an invite link through the API; returns its id and the token of its address. */
    private suspend fun HostedCanaryFixture.createLink(path: String, json: String): Pair<String, String> {
        assertEquals(HttpStatusCode.Created, admin.json(HttpMethod.Post, path, json).status, admin.lastBody)
        val created = body(admin)
        val url = created["url"]!!.jsonPrimitive.content
        assertTrue(url.startsWith("https://hiki.test/join/"), url)
        return created["link"]!!.jsonObject["id"]!!.jsonPrimitive.content to url.substringAfterLast('/')
    }

    private suspend fun HostedCanaryFixture.useCount(linkId: String): Int {
        assertEquals(HttpStatusCode.OK, admin.get("/api/v1/invite-links/$linkId").status, admin.lastBody)
        return body(admin)["summary"]!!.jsonObject["useCount"]!!.jsonPrimitive.int
    }

    /** Opens the join page and presses Join; returns the answer's status. */
    private suspend fun Browser.join(token: String): HttpStatusCode {
        val page = get("/join/$token")
        if (page.status != HttpStatusCode.OK) return page.status
        return post("/join/$token", emptyMap()).status
    }

    private suspend fun HostedCanaryFixture.engineering(): String {
        assertEquals(HttpStatusCode.Created, admin.json(HttpMethod.Post, SyncApi.WORKSPACES_PATH, """{"name":"Engineering","organizationId":"$orgId","orgAccess":"closed"}""").status, admin.lastBody)
        return body(admin)["id"]!!.jsonPrimitive.content
    }

    @Test
    fun aWorkspaceLinkGivesItsRoleAndGroupsAndAnOrganizationLinkTheOrganization() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val admin = fixture.admin
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, "${fixture.org}/members", """{"username":"maria","role":"member"}""").status, admin.lastBody)
        val workspace = fixture.engineering()
        assertEquals(HttpStatusCode.Created, admin.json(HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/$workspace/groups", """{"name":"Reviewers"}""").status)
        val reviewers = body(admin)["id"]!!.jsonPrimitive.content
        val (workspaceLink, workspaceToken) = fixture.createLink(
            "${SyncApi.WORKSPACE_PREFIX}/$workspace/invite-links",
            """{"role":"editor","groups":["$reviewers"],"maxUses":5,"expiresAt":${fixture.inDays(7)}}""",
        )
        // Only the workspace's Admins see its links: Maria (a member of the organization, not of the workspace) gets 404.
        assertEquals(HttpStatusCode.NotFound, fixture.maria.get("/api/v1/invite-links/$workspaceLink").status)
        assertEquals(HttpStatusCode.NotFound, fixture.maria.get("${SyncApi.WORKSPACE_PREFIX}/$workspace/invite-links").status)
        // The join page names what it gives; Join applies it.
        assertEquals(HttpStatusCode.OK, fixture.maria.get("/join/$workspaceToken").status)
        assertTrue("Join Engineering" in fixture.maria.lastBody && "Reviewers" in fixture.maria.lastBody, fixture.maria.lastBody)
        assertEquals(HttpStatusCode.SeeOther, fixture.maria.post("/join/$workspaceToken", emptyMap()).status, fixture.maria.lastBody)
        assertTrue(workspace in fixture.maria.workspaceIds())
        assertEquals(HttpStatusCode.OK, admin.get("/api/v1/groups/$reviewers").status)
        assertEquals(listOf("maria"), body(admin)["members"]!!.jsonArray.map { it.jsonObject["username"]!!.jsonPrimitive.content })
        assertEquals("invite", body(admin)["members"]!!.jsonArray.single().jsonObject["source"]!!.jsonPrimitive.content)
        assertEquals(HttpStatusCode.OK, admin.get("${SyncApi.WORKSPACE_PREFIX}/$workspace/members/${fixture.mariaId.value}").status, admin.lastBody)
        assertEquals("editor", body(admin)["directRole"]!!.jsonPrimitive.content)
        // A second use by the same person spends nothing.
        assertEquals(HttpStatusCode.OK, fixture.maria.join(workspaceToken))
        assertTrue("already joined" in fixture.maria.lastBody, fixture.maria.lastBody)
        assertEquals(1, fixture.useCount(workspaceLink))
        assertEquals(listOf("maria"), body(admin)["joined"]!!.jsonArray.map { it.jsonObject["username"]!!.jsonPrimitive.content })

        // An organization link: Felix (taken out of the organization first; item 14 makes every account a member) becomes
        // a Member again, joins its group and the workspace.
        fixture.makeGuest(fixture.felixId)
        val (orgLink, orgToken) = fixture.createLink(
            "${fixture.org}/invite-links",
            """{"orgRole":"member","groups":["${fixture.orgGroupId}"],"workspaces":[{"workspaceId":"$workspace","role":"viewer"}],"maxUses":10,"expiresAt":${fixture.inDays(30)}}""",
        )
        assertEquals(HttpStatusCode.NotFound, fixture.felix.get("${fixture.org}/groups").status, "not a member yet")
        assertEquals(HttpStatusCode.SeeOther, fixture.felix.join(orgToken), fixture.felix.lastBody)
        assertEquals(HttpStatusCode.OK, fixture.felix.get("${fixture.org}/groups").status)
        assertTrue(workspace in fixture.felix.workspaceIds())
        assertEquals(HttpStatusCode.OK, admin.get("/api/v1/groups/${fixture.orgGroupId}").status)
        assertTrue("felix" in admin.lastBody)
        assertEquals(1, fixture.useCount(orgLink))
        // Who joined → Remove: out of the organization again; the use isn't given back.
        assertEquals(HttpStatusCode.OK, admin.request(HttpMethod.Delete, "/api/v1/invite-links/$orgLink/joined/${fixture.felixId.value}").status, admin.lastBody)
        assertEquals(HttpStatusCode.NotFound, fixture.felix.get("${fixture.org}/groups").status)
        assertFalse(workspace in fixture.felix.workspaceIds())
        assertEquals(1, fixture.useCount(orgLink))
        // Lists: the scope's admins only; Members are refused, outsiders read 404.
        assertEquals(HttpStatusCode.OK, admin.get("${fixture.org}/invite-links").status)
        assertEquals(listOf(orgLink), body(admin)["links"]!!.jsonArray.map { it.jsonObject["id"]!!.jsonPrimitive.content })
        assertEquals(HttpStatusCode.Forbidden, fixture.maria.get("${fixture.org}/invite-links").status)
        assertEquals(HttpStatusCode.NotFound, fixture.gina.get("${fixture.org}/invite-links").status)
        // The token never shows in a list, a detail or the audit log.
        assertFalse(orgToken in admin.lastBody)
        assertFalse(fixture.accounts.organizations.auditEvents(OrgId(fixture.orgId)).any { (_, event) -> orgToken in event.toString() || workspaceToken in event.toString() })
    }

    @Test
    fun limitsAreCheckedAndAtMostTwentyLinksAreActivePerScope() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val path = "${fixture.org}/invite-links"
        for (json in listOf(
            """{"orgRole":"member","maxUses":0,"expiresAt":${fixture.inDays(7)}}""",
            """{"orgRole":"member","maxUses":1001,"expiresAt":${fixture.inDays(7)}}""",
            """{"orgRole":"member","maxUses":5,"expiresAt":${fixture.inDays(31)}}""",
            """{"orgRole":"member","maxUses":5,"expiresAt":${fixture.inDays(-1)}}""",
        )) {
            assertEquals(HttpStatusCode.Conflict, fixture.admin.json(HttpMethod.Post, path, json).status, json)
            assertTrue("invalidLimits" in fixture.admin.lastBody, fixture.admin.lastBody)
        }
        assertEquals(HttpStatusCode.Conflict, fixture.admin.json(HttpMethod.Post, path, """{"orgRole":"owner","maxUses":5,"expiresAt":${fixture.inDays(7)}}""").status, "never Owner")
        assertEquals(HttpStatusCode.Conflict, fixture.admin.json(HttpMethod.Post, path, """{"orgRole":"member","groups":["${newUuidV7()}"],"maxUses":5,"expiresAt":${fixture.inDays(7)}}""").status, "unknown group")
        repeat(20) { fixture.createLink(path, """{"orgRole":"member","maxUses":1000,"expiresAt":${fixture.inDays(30)}}""") }
        assertEquals(HttpStatusCode.Conflict, fixture.admin.json(HttpMethod.Post, path, """{"orgRole":"member","maxUses":5,"expiresAt":${fixture.inDays(7)}}""").status)
        assertTrue("tooManyInviteLinks" in fixture.admin.lastBody)
        assertEquals(HttpStatusCode.NotFound, fixture.gina.json(HttpMethod.Post, path, """{"orgRole":"member","maxUses":5,"expiresAt":${fixture.inDays(7)}}""").status, "outside the organization")
    }

    /** GR13 (mutant 16): a blocked user's use is refused before step 1, reads "no longer works", and spends nothing. */
    @Test
    fun blockedUsersAreRefusedBeforeAUseIsSpent() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val admin = fixture.admin
        val (orgLink, orgToken) = fixture.createLink("${fixture.org}/invite-links", """{"orgRole":"member","maxUses":1,"expiresAt":${fixture.inDays(7)}}""")
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Put, "${fixture.org}/blocks/${fixture.felixId.value}", "{}").status, admin.lastBody)
        // The page reads as a dead link to Felix, and so does the form posted from before the block.
        assertEquals(HttpStatusCode.OK, fixture.maria.get("/join/$orgToken").status)
        fixture.felix.get("/join/$orgToken")
        assertTrue("This invite link no longer works" in fixture.felix.lastBody, fixture.felix.lastBody)
        assertFalse("You’re blocked" in fixture.felix.lastBody || "blocked" in fixture.felix.lastBody.lowercase())
        assertEquals(HttpStatusCode.Gone, fixture.felix.post("/join/$orgToken", emptyMap(), csrf = fixture.felix.csrfOfSession()).status)
        assertTrue("This invite link no longer works" in fixture.felix.lastBody)
        assertEquals(0, fixture.useCount(orgLink), "no use spent")
        assertEquals(HttpStatusCode.NotFound, fixture.felix.get("${fixture.org}/groups").status)
        // The one use is still there for someone else.
        assertEquals(HttpStatusCode.SeeOther, fixture.maria.join(orgToken), fixture.maria.lastBody)
        assertEquals(1, fixture.useCount(orgLink))

        // A workspace block: the same.
        val workspace = fixture.engineering()
        val (workspaceLink, workspaceToken) = fixture.createLink("${SyncApi.WORKSPACE_PREFIX}/$workspace/invite-links", """{"role":"viewer","maxUses":3,"expiresAt":${fixture.inDays(7)}}""")
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Put, "${SyncApi.WORKSPACE_PREFIX}/$workspace/blocks/${fixture.mariaId.value}", "{}").status, admin.lastBody)
        assertEquals(HttpStatusCode.Gone, fixture.maria.post("/join/$workspaceToken", emptyMap(), csrf = fixture.maria.csrfOfSession()).status)
        assertEquals(0, fixture.useCount(workspaceLink))
        assertFalse(workspace in fixture.maria.workspaceIds())
    }

    /** The session's CSRF token, read from the account page (the join page of a blocked user has no form). */
    private suspend fun Browser.csrfOfSession(): String {
        get("/account/password")
        return csrf
    }

    @Test
    fun usedUpExpiredRevokedResetAndUnknownLinks() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val admin = fixture.admin
        val (link, token) = fixture.createLink("${fixture.org}/invite-links", """{"orgRole":"member","maxUses":1,"expiresAt":${fixture.inDays(7)},"lifetime":"7d"}""")
        assertEquals(HttpStatusCode.SeeOther, fixture.maria.join(token))
        // Used up.
        assertEquals(HttpStatusCode.Gone, fixture.felix.get("/join/$token").status)
        assertTrue("This invite link no longer works" in fixture.felix.lastBody)
        assertEquals(HttpStatusCode.OK, admin.get("${fixture.org}/invite-links").status)
        assertEquals("usedUp", body(admin)["links"]!!.jsonArray.single().jsonObject["status"]!!.jsonPrimitive.content)
        assertEquals("7d", body(admin)["links"]!!.jsonArray.single().jsonObject["lifetime"]!!.jsonPrimitive.content)
        // "Allow 1 more" reopens it.
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Patch, "/api/v1/invite-links/$link", """{"maxUses":2}""").status, admin.lastBody)
        assertEquals(HttpStatusCode.OK, fixture.felix.get("/join/$token").status)
        // Revoked: no longer works; Undo brings the same address back.
        assertEquals(HttpStatusCode.OK, admin.request(HttpMethod.Delete, "/api/v1/invite-links/$link").status)
        assertEquals(HttpStatusCode.Gone, fixture.felix.get("/join/$token").status)
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, "/api/v1/invite-links/$link/restore", "{}").status, admin.lastBody)
        assertEquals(HttpStatusCode.OK, fixture.felix.get("/join/$token").status)
        // Reset: a new address; the old token is now unknown (the generic 404); the count stays.
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, "/api/v1/invite-links/$link/reset", "{}").status)
        val newToken = body(admin)["url"]!!.jsonPrimitive.content.substringAfterLast('/')
        assertEquals(HttpStatusCode.NotFound, fixture.felix.get("/join/$token").status)
        assertTrue("Not found" in fixture.felix.lastBody)
        assertEquals(HttpStatusCode.OK, admin.get("/api/v1/invite-links/$link/address").status)
        assertEquals(newToken, body(admin)["url"]!!.jsonPrimitive.content.substringAfterLast('/'))
        assertEquals(1, fixture.useCount(link))
        // Expired.
        fixture.server.clock.advance(8.days)
        assertEquals(HttpStatusCode.Gone, fixture.felix.get("/join/$newToken").status)
        val expired = fixture.accounts.inviteLinks.link(link)!!
        assertEquals(
            InviteLinkDirectory.UseResult.NoLongerWorks,
            fixture.accounts.inviteLinks.reserveUse(expired, fixture.felixId, false, InviteAccountsParts(null, null, emptyList(), emptyList()), Actor.System),
        )
        assertEquals(1, fixture.accounts.inviteLinks.link(link)!!.useCount)
        // Unknown and malformed tokens: the generic 404, like any hidden route.
        assertEquals(HttpStatusCode.NotFound, fixture.felix.get("/join/" + "B".repeat(43)).status)
        assertEquals(HttpStatusCode.NotFound, fixture.felix.get("/join/short").status)
    }

    /**
     * Member | Guest on workspace links (2026-12-01): a Guest link is capped at Editor, says so on the join page, and its
     * new accounts are guest accounts invited by the link's creator (no organization, no personal workspace, a remove
     * date), each one counted toward the creator's guests; Member joins outsiders to the organization; a stored link
     * without the field reads as Member; only people who may invite guests may choose Guest.
     */
    @Test
    fun guestLinksMakeGuestAccountsCappedAndCounted() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val admin = fixture.admin
        val workspace = fixture.engineering()
        val links = "${SyncApi.WORKSPACE_PREFIX}/$workspace/invite-links"
        assertEquals(HttpStatusCode.OK, admin.get(links).status)
        assertEquals(true, body(admin)["mayInviteGuests"]!!.jsonPrimitive.content.toBoolean())
        // ★Q5: never Admin for guests.
        val adminRole = admin.json(HttpMethod.Post, links, """{"role":"admin","account":"guest","maxUses":5,"expiresAt":${fixture.inDays(7)}}""")
        assertFalse(adminRole.status.isSuccess(), admin.lastBody)
        assertTrue("guestCap" in admin.lastBody, admin.lastBody)
        val (linkId, token) = fixture.createLink(links, """{"role":"editor","account":"guest","removeAfterDays":30,"allowNewAccounts":true,"maxUses":5,"expiresAt":${fixture.inDays(7)}}""")
        assertEquals(HttpStatusCode.OK, admin.get("/api/v1/invite-links/$linkId").status)
        val summary = body(admin)["summary"]!!.jsonObject
        assertEquals("guest", summary["account"]!!.jsonPrimitive.content)
        assertEquals(30, summary["removeAfterDays"]!!.jsonPrimitive.int)

        val sponsoredBefore = fixture.accounts.guests.sponsoredBy(fixture.adminId)
        val newcomer = browser("192.0.2.150")
        assertEquals(HttpStatusCode.OK, newcomer.get("/join/$token").status)
        assertTrue("A guest account, if you’re new" in newcomer.lastBody, newcomer.lastBody.take(600))
        assertEquals(HttpStatusCode.OK, newcomer.get("/join/$token/signup").status)
        val created = newcomer.post("/join/$token/signup", mapOf("username" to "quinn.g", "displayName" to "Quinn", "password" to GOOD_PASSWORD, "confirm" to GOOD_PASSWORD))
        assertEquals(HttpStatusCode.SeeOther, created.status, newcomer.lastBody)
        val gina = fixture.accounts.userByUsername("quinn.g")!!
        assertTrue(gina.isGuestAccount, "a guest account")
        assertEquals(fixture.adminId, gina.invitedBy, "invited by the link's creator")
        assertTrue(gina.removeAfter != null && gina.removeAfter!! > fixture.server.clock.now() + 29.days, "${gina.removeAfter}")
        assertEquals(sponsoredBefore + 1, fixture.accounts.guests.sponsoredBy(fixture.adminId), "counted toward the creator's guests")
        assertEquals(HttpStatusCode.NotFound, newcomer.get("${fixture.org}/groups").status, "not in the organization")
        assertTrue(workspace in newcomer.workspaceIds())
        assertEquals(HttpStatusCode.OK, admin.get("${SyncApi.WORKSPACE_PREFIX}/$workspace/members/${gina.id.value}").status, admin.lastBody)
        assertEquals("editor", body(admin)["directRole"]!!.jsonPrimitive.content)

        // Member, by an Owner: an outsider joins the organization too; a stored link without the field reads as Member.
        val (memberLink, _) = fixture.createLink(links, """{"role":"viewer","account":"member","maxUses":5,"expiresAt":${fixture.inDays(7)}}""")
        assertEquals(HttpStatusCode.OK, admin.get("/api/v1/invite-links/$memberLink").status)
        assertEquals("member", body(admin)["summary"]!!.jsonObject["account"]!!.jsonPrimitive.content)
        assertTrue(fixture.accounts.inviteLinks.link(memberLink)!!.payload.alsoJoinOrg, "an Owner's Member link joins the organization")
        val (oldLink, _) = fixture.createLink(links, """{"role":"viewer","maxUses":5,"expiresAt":${fixture.inDays(7)}}""")
        assertEquals(null, fixture.accounts.inviteLinks.link(oldLink)!!.payload.account)
        assertEquals(HttpStatusCode.OK, admin.get("/api/v1/invite-links/$oldLink").status)
        assertEquals("member", body(admin)["summary"]!!.jsonObject["account"]!!.jsonPrimitive.content)

        // Organization links take no Member | Guest.
        assertFalse(admin.json(HttpMethod.Post, "${fixture.org}/invite-links", """{"orgRole":"member","account":"guest","maxUses":5,"expiresAt":${fixture.inDays(7)}}""").status.isSuccess())

        // "Members may invite guests" off: a member (Admin of the workspace) can't choose Guest, and their Guest link stops making accounts.
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, "${fixture.org}/members", """{"username":"maria","role":"member"}""").status, admin.lastBody)
        assertTrue(admin.json(HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/$workspace/members", """{"username":"maria","role":"admin"}""").status.isSuccess(), admin.lastBody)
        val maria = fixture.maria
        assertEquals(HttpStatusCode.Created, maria.json(HttpMethod.Post, links, """{"role":"viewer","account":"guest","allowNewAccounts":true,"maxUses":5,"expiresAt":${fixture.inDays(7)}}""").status, maria.lastBody)
        val mariaToken = Json.parseToJsonElement(maria.lastBody).jsonObject["url"]!!.jsonPrimitive.content.substringAfterLast('/')
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Patch, fixture.org, """{"membersMayInviteGuests":false}""").status, admin.lastBody)
        assertEquals(HttpStatusCode.Forbidden, maria.json(HttpMethod.Post, links, """{"role":"viewer","account":"guest","maxUses":5,"expiresAt":${fixture.inDays(7)}}""").status)
        assertTrue("membersMayNotInvite" in maria.lastBody, maria.lastBody)
        maria.get(links)
        assertEquals("membersMayNotInvite", Json.parseToJsonElement(maria.lastBody).jsonObject["guestInviteRefusal"]!!.jsonPrimitive.content)
        assertEquals(HttpStatusCode.NotFound, browser("192.0.2.151").get("/join/$mariaToken/signup").status, "no new guest accounts now")
    }

    @Test
    fun signedOutVisitorsSignInOrCreateAnAccountAndTheTokenStaysInThePath() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val (link, token) = fixture.createLink("${fixture.org}/invite-links", """{"orgRole":"member","allowNewAccounts":true,"maxUses":5,"expiresAt":${fixture.inDays(7)}}""")
        val visitor = browser("192.0.2.140")
        assertEquals(HttpStatusCode.OK, visitor.get("/join/$token").status)
        assertTrue("Sign in to join" in visitor.lastBody && "Create an account" in visitor.lastBody, visitor.lastBody)
        assertTrue(visitor.setCookies.any { it.startsWith("__Host-hiki_pending=join.$link.") && token !in it }, "${visitor.setCookies}")
        assertEquals(HttpStatusCode.SeeOther, signInThroughLogin(visitor, "felix", next = "/join/continue").status, visitor.lastBody)
        assertEquals(HttpStatusCode.OK, visitor.get("/join/continue").status, visitor.lastBody)
        assertTrue("Join Canary org" in visitor.lastBody, visitor.lastBody)
        val joined = visitor.post("/join/continue", emptyMap())
        assertEquals(HttpStatusCode.SeeOther, joined.status, visitor.lastBody)
        assertEquals("/", joined.headers[HttpHeaders.Location])
        assertEquals(HttpStatusCode.OK, fixture.felix.get("${fixture.org}/groups").status)
        // A new account from the link: signed in, in the organization, counted as a new account.
        val newcomer = browser("192.0.2.141")
        assertEquals(HttpStatusCode.OK, newcomer.get("/join/$token/signup").status)
        val created = newcomer.post("/join/$token/signup", mapOf("username" to "nora", "displayName" to "Nora", "password" to GOOD_PASSWORD, "confirm" to GOOD_PASSWORD))
        assertEquals(HttpStatusCode.SeeOther, created.status, newcomer.lastBody)
        assertEquals(HttpStatusCode.OK, newcomer.get("${fixture.org}/groups").status, "Nora is a member")
        assertEquals(2, fixture.useCount(link))
        assertEquals(listOf(false, true), body(fixture.admin)["joined"]!!.jsonArray.map { it.jsonObject["newAccount"]!!.jsonPrimitive.content.toBoolean() })
        // Without "can create an account" the sign-up page doesn't exist.
        val (_, closedToken) = fixture.createLink("${fixture.org}/invite-links", """{"orgRole":"member","maxUses":5,"expiresAt":${fixture.inDays(7)}}""")
        assertEquals(HttpStatusCode.NotFound, browser("192.0.2.142").get("/join/$closedToken/signup").status)
    }

    /**
     * Security review L2: a link works only while its creator still administers its scope (demoted: "no longer works",
     * no account made), and a sign-up spends its use in the account's own transaction, so racing sign-ups on a
     * one-use link make one account.
     */
    @Test
    fun linksStopWithTheirCreatorsRightsAndSignUpsCantOverrunTheCount() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val admin = fixture.admin
        val felixMember = "${fixture.org}/members/${fixture.felixId.value}"
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Patch, felixMember, """{"role":"admin"}""").status, admin.lastBody)
        val felix = fixture.felix
        assertEquals(
            HttpStatusCode.Created,
            felix.json(HttpMethod.Post, "${fixture.org}/invite-links", """{"orgRole":"member","allowNewAccounts":true,"maxUses":5,"expiresAt":${fixture.inDays(7)}}""").status,
            felix.lastBody,
        )
        val token = body(felix)["url"]!!.jsonPrimitive.content.substringAfterLast('/')
        val early = browser("192.0.2.160")
        assertEquals(HttpStatusCode.OK, early.get("/join/$token/signup").status)
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Patch, felixMember, """{"role":"member"}""").status, admin.lastBody)
        assertEquals(HttpStatusCode.Gone, browser("192.0.2.161").get("/join/$token").status)
        val refused = early.post("/join/$token/signup", mapOf("username" to "olga", "displayName" to "Olga", "password" to GOOD_PASSWORD, "confirm" to GOOD_PASSWORD))
        assertEquals(HttpStatusCode.Gone, refused.status, early.lastBody)
        assertEquals(null, fixture.accounts.userByUsername("olga"), "no account from a demoted creator's link")
        // Admin again: the link works again.
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Patch, felixMember, """{"role":"admin"}""").status, admin.lastBody)
        assertEquals(HttpStatusCode.OK, browser("192.0.2.162").get("/join/$token").status)

        val (link, oneUse) = fixture.createLink("${fixture.org}/invite-links", """{"orgRole":"member","allowNewAccounts":true,"maxUses":1,"expiresAt":${fixture.inDays(7)}}""")
        val visitors = (1..4).map { index -> browser("192.0.2.${170 + index}") }
        for (visitor in visitors) assertEquals(HttpStatusCode.OK, visitor.get("/join/$oneUse/signup").status)
        val statuses = coroutineScope {
            visitors.mapIndexed { index, visitor ->
                async {
                    visitor.post("/join/$oneUse/signup", mapOf("username" to "racer$index", "displayName" to "Racer", "password" to GOOD_PASSWORD, "confirm" to GOOD_PASSWORD)).status
                }
            }.awaitAll()
        }
        assertEquals(1, statuses.count { it == HttpStatusCode.SeeOther }, "$statuses")
        assertEquals(3, statuses.count { it == HttpStatusCode.Gone }, "$statuses")
        assertEquals(1, (0 until 4).count { index -> fixture.accounts.userByUsername("racer$index") != null })
        assertEquals(1, fixture.useCount(link))
    }

    /** GR6 (mutant 9): concurrent uses never take more than `max_uses`, through the routes and through the counter itself. */
    @Test
    fun concurrentUsesNeverOverrunTheCount() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val (link, token) = fixture.createLink("${fixture.org}/invite-links", """{"orgRole":"member","maxUses":2,"expiresAt":${fixture.inDays(7)}}""")
        val joiners = (1..6).map { index -> fixture.newUser("joiner$index", "192.0.2.${150 + index}") }
        for (joiner in joiners) assertEquals(HttpStatusCode.OK, joiner.get("/join/$token").status)
        val statuses = coroutineScope { joiners.map { joiner -> async { joiner.post("/join/$token", emptyMap()).status } }.awaitAll() }
        assertEquals(2, statuses.count { it == HttpStatusCode.SeeOther }, "$statuses")
        assertEquals(4, statuses.count { it == HttpStatusCode.Gone }, "$statuses")
        assertEquals(2, fixture.useCount(link))
        // The counter alone, many at once (no accounts.db parts): exactly max_uses reservations.
        val directory = fixture.accounts.inviteLinks
        val adminUser = fixture.accounts.userByUsername("admin")!!
        val created = directory.create(
            GroupScope.Org(OrgId(fixture.orgId)), InvitePayloadOfLink(orgRole = "member"), maxUses = 7,
            expiresAt = fixture.server.clock.now() + 1.days, allowNewAccounts = false, actor = Actor.Person(adminUser.id, null), orgId = OrgId(fixture.orgId),
        ) as InviteLinkDirectory.CreateResult.Done
        val parts = InviteAccountsParts(null, null, emptyList(), emptyList())
        val results = coroutineScope {
            (1..40).map { async { directory.reserveUse(created.link, UserId(newUuidV7()), newAccount = false, parts = parts, actor = Actor.System) } }.awaitAll()
        }
        assertEquals(7, results.count { it == InviteLinkDirectory.UseResult.Reserved }, "$results")
        assertEquals(33, results.count { it == InviteLinkDirectory.UseResult.NoLongerWorks })
        assertEquals(7, directory.link(created.link.id)!!.useCount)
        assertEquals(7, directory.usesOf(created.link.id).size, "refused reservations leave no row")
    }

    /** GR6: a crash between `accounts.db` and the workspace writers leaves `reserved` rows; the startup check finishes them. */
    @Test
    fun reservedUsesAreFinishedByTheStartupCheck() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspace = fixture.engineering()
        val (link, _) = fixture.createLink("${SyncApi.WORKSPACE_PREFIX}/$workspace/invite-links", """{"role":"editor","maxUses":5,"expiresAt":${fixture.inDays(7)}}""")
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Post, "${fixture.org}/members", """{"username":"maria","role":"member"}""").status)
        val directory = fixture.accounts.inviteLinks
        val stored = directory.link(link)!!
        // Step 1–3 only, as if the server stopped before the workspace part.
        assertEquals(InviteLinkDirectory.UseResult.Reserved, directory.reserveUse(stored, fixture.mariaId, false, InviteAccountsParts(OrgId(fixture.orgId), null, emptyList(), listOf(workspace)), Actor.System))
        assertFalse(workspace in fixture.maria.workspaceIds())
        assertEquals("reserved", directory.reservedUses().single().state)
        val organizations = application.attributes[io.hiki.server.OrganizationsKey]
        val groups = io.hiki.server.workspaces.Groups(fixture.workspaces, fixture.accounts, organizations)
        io.hiki.server.workspaces.InviteLinks(fixture.workspaces, fixture.accounts, organizations, groups).reapplyReserved()
        assertTrue(workspace in fixture.maria.workspaceIds())
        assertTrue(directory.reservedUses().isEmpty())
        assertEquals("applied", directory.usesOf(link).single().state)
    }
}
