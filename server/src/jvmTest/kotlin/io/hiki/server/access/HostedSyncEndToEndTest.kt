package io.hiki.server.access

import io.hiki.core.model.DeviceId
import io.hiki.core.model.PageId
import io.hiki.core.sync.FeedScope
import io.hiki.core.sync.FeedScopeKind
import io.hiki.core.sync.SyncApi
import io.hiki.server.DEBUG_ACCESS_PATH
import io.hiki.server.DEBUG_PRINCIPAL_HEADER
import io.hiki.server.DEBUG_REFUSED
import io.hiki.server.TestDevice
import io.hiki.server.createPage
import io.hiki.server.accounts.browser
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Hosted mode end to end, where M8.4a (identity), M8.3 (filtered sync) and M8.4b (the registry, members, page access)
 * meet: a local server's canary workspace (A35 suite 2) upgraded to hosted mode (A12) is synced in full by its first
 * admin; a user without access gets 404; **a guest syncs exactly the page granted to them** (and its subtree and schema
 * closure), nothing else; nobody can pick a principal with the debug header or use the debug access API.
 */
class HostedSyncEndToEndTest {
    @Test
    fun theOwnerSyncsEverythingAnOutsiderNothingAndAGuestExactlyTheirPage() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val canaries = fixture.canaryWorkspace
        val admin = fixture.admin
        val workspaceA = fixture.workspaceA

        // A12 (21): the migrated workspace is the admin's (a shared workspace of the organization they own since the
        // fixture's M9.2 set-up: its implicit Admin); they sync all of it, every canary included.
        assertEquals(HttpStatusCode.OK, admin.workspaceFeed(workspaceA).status, admin.lastBody)
        val adminBytes = admin.lastBody
        val missing = canaries.canaries.keys.filter { it !in adminBytes }
        assertTrue(missing.isEmpty(), "the owner's feed lacks: $missing")
        val pushedTitle = "CANARYxADMINPUSHEDZ"
        assertEquals(HttpStatusCode.OK, admin.push(workspaceA, TestDevice(), createPage(PageId.generate(), pushedTitle)).status, admin.lastBody)
        assertTrue("rejected" !in admin.lastBody.lowercase(), "the owner's push was refused: ${admin.lastBody}")
        // Sync health is the owner's (a personal workspace's owner): Felix reads his own workspace's.
        assertEquals(HttpStatusCode.OK, fixture.felix.request(HttpMethod.Get, "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceB}/sync/health").status, "the owner reads sync health")

        // Felix has no membership and no grant in A: every route of A is 404 (A4, proposal (93)), and A isn't in his list.
        val felix = fixture.felix
        assertEquals(HttpStatusCode.NotFound, felix.workspaceFeed(workspaceA).status, "not listed for the workspace: 404")
        assertEquals(emptyList(), fixture.leaks(felix.lastBody, { false }, mayHaveWorkspaceB = true))
        assertTrue(workspaceA !in felix.workspaceIds())
        assertEquals(HttpStatusCode.NotFound, felix.request(HttpMethod.Get, "${SyncApi.WORKSPACE_PREFIX}/$workspaceA/sync/health").status)
        // Even listed by a stale cache, the file (the authority) decides: still 404.
        fixture.accounts.database.transaction {
            execute("INSERT INTO workspace_index(user_id, workspace_id, relation) VALUES (?, ?, ?)", fixture.felixId.value, workspaceA, "guest")
        }
        assertEquals(HttpStatusCode.NotFound, felix.workspaceFeed(workspaceA).status, "a stale workspace_index row grants nothing")
        assertEquals(emptyList(), fixture.leaks(felix.lastBody, { false }, mayHaveWorkspaceB = true))
        assertTrue(workspaceA !in felix.workspaceIds(), "the refused open repaired the cache: A is no longer listed")

        // Gina is a guest: View on `shared` and nothing else. She lists A as a guest workspace and syncs exactly her pages.
        val gina = fixture.gina
        val ginaWorkspaces = gina.workspaceIds()
        assertTrue(workspaceA in ginaWorkspaces, "a guest lists the workspace (\"Shared with me\")")
        assertTrue("\"relation\":\"guest\"" in gina.lastBody, gina.lastBody)
        assertEquals(HttpStatusCode.OK, gina.workspaceFeed(workspaceA, DeviceId.generate()).status, gina.lastBody)
        val ginaBytes = gina.lastBody
        val oracle = fixture.oracleFor(fixture.ginaId)
        assertEquals(emptyList(), fixture.leaks(ginaBytes, oracle), "canaries of scopes the guest can't see")
        val levelScopes = PrincipalDevice.lines(ginaBytes).mapNotNull { it.level?.scope }.toSet()
        val canaryScopes = canaries.canaries.values.toSet()
        assertTrue(levelScopes.all(oracle), "levels for scopes the guest can't see: ${levelScopes.filterNot(oracle)}")
        val expected = canaryScopes.filter(oracle).toSet()
        assertEquals(expected, levelScopes.intersect(canaryScopes), "exactly the granted page's scopes")
        assertTrue(FeedScope.page(canaries.shared) in levelScopes, "the granted page itself")
        val pages = levelScopes.filter { it.kind == FeedScopeKind.Page }.map { PageId(it.id) }.toSet()
        assertTrue(canaries.hidden !in pages && canaries.open !in pages && canaries.linkTarget !in pages, "nothing outside the grant: $pages")
        val missingForGuest = canaries.canaries.filter { (_, scope) -> oracle(scope) }.keys.filter { it !in ginaBytes }
        assertTrue(missingForGuest.isEmpty(), "the guest's feed lacks what she may see: $missingForGuest")
        assertTrue(pushedTitle !in ginaBytes, "the admin's new top-level page reached a guest")
        // A guest isn't a member: no members list, no sync health.
        assertEquals(HttpStatusCode.NotFound, gina.request(HttpMethod.Get, SyncApi.workspaceMembersPath(workspaceA)).status)
        assertEquals(HttpStatusCode.NotFound, gina.request(HttpMethod.Get, "${SyncApi.WORKSPACE_PREFIX}/$workspaceA/sync/health").status)

        // Hosted mode has no single-workspace paths (proposal (51)).
        assertEquals(HttpStatusCode.NotFound, admin.request(HttpMethod.Get, SyncApi.FEED_PATH).status)

        // The debug principal header is refused in hosted mode: nobody picks their principal.
        for (browser in listOf(admin, felix, gina)) {
            for (principal in listOf(LeakPrincipals.SERVER_ADMIN, "u:local", "u:${fixture.adminId.value}")) {
                assertEquals(HttpStatusCode.BadRequest, browser.workspaceFeed(workspaceA, extraHeader = DEBUG_PRINCIPAL_HEADER to principal).status, browser.lastBody)
                assertTrue(DEBUG_REFUSED in browser.lastBody, browser.lastBody)
                assertEquals(emptyList(), fixture.leaks(browser.lastBody, { false }))
            }
        }

        // So is the debug access API, with or without a session.
        for (browser in listOf(admin, felix, gina, browser("192.0.2.99"))) {
            assertEquals(HttpStatusCode.NotFound, browser.request(HttpMethod.Get, "$DEBUG_ACCESS_PATH?principal=u:local").status)
            assertTrue(DEBUG_REFUSED in browser.lastBody, browser.lastBody)
            val granted = browser.request(HttpMethod.Post, DEBUG_ACCESS_PATH) {
                contentType(ContentType.Application.Json)
                setBody("""{"command":{"type":"setMember","userId":"${fixture.felixId.value}","role":"Admin"},"actor":"u:local"}""")
            }
            assertEquals(HttpStatusCode.NotFound, granted.status, browser.lastBody)
        }
        assertEquals(HttpStatusCode.NotFound, felix.workspaceFeed(workspaceA).status, "a debug attempt changed what the user may see")
    }
}
