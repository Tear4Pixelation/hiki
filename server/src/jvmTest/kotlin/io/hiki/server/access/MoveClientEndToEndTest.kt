package io.hiki.server.access

import io.hiki.app.move.HttpMoveBackend
import io.hiki.app.move.MoveCall
import io.hiki.app.move.MoveChoices
import io.hiki.app.move.MoveRequest
import io.hiki.app.move.MoveVerb
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.OrgAccess
import io.hiki.core.access.OrgId
import io.hiki.core.access.Subject
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.server.TestDevice
import io.hiki.server.accounts.Browser
import io.hiki.server.accounts.TEST_HOST
import io.hiki.server.accounts.TEST_ORIGIN
import io.hiki.server.createBlock
import io.hiki.server.createPage
import io.hiki.server.workspaces.OrganizationWorkspaceCreation
import io.hiki.storage.SyncCredentials
import io.hiki.storage.accounts.AccountHttpApi
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The app's real move client ([HttpMoveBackend] over [AccountHttpApi], signed in by session cookie as the web app) against
 * the real hosted server ([HostedCanaryFixture]): the picker, the destination list, preview, commit, link forwarding and
 * Undo for an admin, and the refusals a member gets (Copy only, someone else's Undo, the Agents switch).
 */
class MoveClientEndToEndTest {
    private fun ApplicationTestBuilder.moveClient(browser: Browser, workspaceId: String): HttpMoveBackend {
        val http = createClient {
            install(HttpTimeout)
            defaultRequest {
                header(HttpHeaders.Host, TEST_HOST)
                header(HttpHeaders.Origin, TEST_ORIGIN)
                header("X-Forwarded-For", browser.address)
                header(HttpHeaders.Cookie, browser.cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
            }
        }
        return HttpMoveBackend(workspaceId, AccountHttpApi("http://localhost", SyncCredentials.BrowserSession(), http))
    }

    private suspend fun Browser.newPage(workspaceId: String, title: String, parentId: PageId? = null, text: String? = null): PageId {
        val pageId = PageId.generate()
        val changes = listOfNotNull(createPage(pageId, title, parentId, "a0"), text?.let { createBlock(BlockId.generate(), pageId, it) })
        assertEquals(HttpStatusCode.OK, push(workspaceId, TestDevice(), *changes.toTypedArray()).status, lastBody)
        return pageId
    }

    private suspend fun HostedCanaryFixture.targetWorkspace(): String {
        val created = workspaces.createForOrganization("u:${adminId.value}", OrgId(orgId), "Move target", OrgAccess.Closed)
        return (created as OrganizationWorkspaceCreation.Created).workspace.id
    }

    @Test
    fun anAdminPreviewsMovesForwardsAndUndoesThroughTheClient() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspaceA = fixture.workspaceA
        val root = fixture.admin.newPage(workspaceA, "Reading list", text = "hello")
        val child = fixture.admin.newPage(workspaceA, "Chapter", parentId = root)
        val shared = fixture.admin.json(HttpMethod.Put, pageAccessPath(workspaceA, root, fixture.mariaId), """{"level":"edit"}""")
        assertEquals(HttpStatusCode.OK, shared.status, fixture.admin.lastBody)
        val target = fixture.targetWorkspace()
        val client = moveClient(fixture.admin, workspaceA)

        val targets = client.moveTargets("Workspace A", listOf(root.value))
        assertEquals(MoveVerb.Move, targets.verbOut)
        assertEquals(workspaceA, targets.source.id)
        assertTrue(targets.others.any { it.id == target && it.name == "Move target" }, "$targets")
        assertTrue(targets.others.none { it.id == fixture.workspaceB }, "never someone else's personal workspace")

        val destinations = assertIs<MoveCall.Done<io.hiki.app.move.DestinationTree>>(client.destinations(target)).value
        assertTrue(destinations.canCreateTopLevel)

        val request = MoveRequest(workspaceA, listOf(root.value), target, parentId = null, verb = MoveVerb.Move)
        val preview = assertIs<MoveCall.Done<io.hiki.app.move.MovePreview>>(client.preview(request)).value
        assertEquals("“Reading list” and its subpage · links to them keep working", preview.summary)
        assertEquals(null, preview.agentConflict)
        assertEquals(null, preview.shareConflict)
        assertTrue(preview.keeps.any { it.name.contains("aria", ignoreCase = true) && it.level == "Can edit" }, "Maria's share comes along: ${preview.keeps}")

        val result = assertIs<MoveCall.Done<io.hiki.app.move.MoveResult>>(client.commit(request, preview.planToken, MoveChoices())).value
        assertEquals(listOf(root.value), result.rootPageIds, "same ids")
        assertEquals(target, result.targetWorkspaceId)
        assertEquals("Move target", result.targetWorkspaceName)
        assertTrue(result.undoUntilEpochMillis > 0)
        assertTrue(fixture.open(workspaceA).service.pageFacts(listOf(root, child)).isEmpty(), "the rows left the source")
        assertEquals(setOf(root, child), fixture.open(target).service.pageFacts(listOf(root, child)).keys)
        assertEquals(AccessLevel.Edit, fixture.open(target).service.accessSnapshot.tree.entries(root)[Subject.User(fixture.mariaId)])

        // A second commit with the spent plan is refused, never a second move.
        assertTrue(client.commit(request, preview.planToken, MoveChoices()) !is MoveCall.Done)

        // Link forwarding: where the admin can open it now; a page nobody can see reads as missing.
        assertEquals(target, client.locate(root.value)?.workspaceId)
        assertEquals(null, client.locate(PageId.generate().value))
        assertEquals(null, moveClient(fixture.felix, workspaceA).locate(root.value), "Felix can't see it anywhere")

        // Undo: someone else's is refused (404, as a missing move); the mover's moves it back.
        assertIs<MoveCall.Refused>(moveClient(fixture.maria, workspaceA).undo(result.moveId))
        assertIs<MoveCall.Done<Unit>>(client.undo(result.moveId))
        assertEquals(setOf(root, child), fixture.open(workspaceA).service.pageFacts(listOf(root, child)).keys, "moved back")
        assertTrue(fixture.open(target).service.pageFacts(listOf(root, child)).isEmpty())
        assertIs<MoveCall.Refused>(client.undo(result.moveId), "a second Undo is refused")
    }

    /**
     * The moved signal (§2.5) through the real storage client: Maria's device holds the shared page; after the move its
     * feed removes it with the target (she can view it there), so the app can say "Moved to …". (Who gets the plain
     * removal instead is MoveLeakTest's.)
     */
    @Test
    fun aSecondDevicesClientLearnsTheTargetOnlyWhereItsUserCanViewThePage() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspaceA = fixture.workspaceA
        val root = fixture.admin.newPage(workspaceA, "Reading list", text = "hello")
        val shared = fixture.admin.json(HttpMethod.Put, pageAccessPath(workspaceA, root, fixture.mariaId), """{"level":"edit"}""")
        assertEquals(HttpStatusCode.OK, shared.status, fixture.admin.lastBody)
        val target = fixture.targetWorkspace()
        val directory = java.nio.file.Files.createTempDirectory("hiki-move-signal").toFile()
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Default)
        try {
            val http = createClient {
                install(HttpTimeout)
                defaultRequest {
                    header(HttpHeaders.Host, TEST_HOST)
                    header(HttpHeaders.Origin, TEST_ORIGIN)
                    header("X-Forwarded-For", fixture.maria.address)
                    header(HttpHeaders.Cookie, fixture.maria.cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
                }
            }
            val store = io.hiki.server.sync.openClientStore(java.io.File(directory, "maria.db"))
            val transport = io.hiki.storage.HttpSyncTransport("http://localhost", SyncCredentials.BrowserSession(), http, workspaceId = workspaceA)
            val sync = io.hiki.storage.SyncClient(store, transport, scope)
            sync.syncOnce()
            assertTrue(store.loadAllPages().any { it.id == root }, "Maria's device holds the shared page")

            val client = moveClient(fixture.admin, workspaceA)
            val request = MoveRequest(workspaceA, listOf(root.value), target, parentId = null, verb = MoveVerb.Move)
            val preview = assertIs<MoveCall.Done<io.hiki.app.move.MovePreview>>(client.preview(request)).value
            assertIs<MoveCall.Done<io.hiki.app.move.MoveResult>>(client.commit(request, preview.planToken, MoveChoices()))

            val rebased = scope.async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                store.writer.events.filterIsInstance<io.hiki.storage.StoreEvent.Rebased>().first { it.removedScopes.isNotEmpty() }
            }
            sync.syncOnce()
            val event = kotlinx.coroutines.withTimeout(30_000) { rebased.await() }
            assertEquals(mapOf(io.hiki.core.sync.FeedScope.page(root) to target), event.movedOut)
            assertTrue(store.loadAllPages().none { it.id == root }, "the page left Maria's device")
            store.close()
        } finally {
            scope.cancel()
            directory.deleteRecursively()
        }
    }

    @Test
    fun aMemberGetsCopyOnlyAndIsRefusedWhatOnlyAdminsMayDo() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspaceA = fixture.workspaceA
        val page = fixture.admin.newPage(workspaceA, "Team notes", text = "notes")
        val client = moveClient(fixture.maria, workspaceA)
        val personal = fixture.maria.workspaceIds().first { it != workspaceA }

        val targets = client.moveTargets("Workspace A", listOf(page.value))
        assertEquals(MoveVerb.Copy, targets.verbOut, "members copy out of a shared workspace")
        assertTrue(targets.others.any { it.id == personal && it.personal }, "$targets")

        // Moving anyway is refused with the admins-only words; copying works and Undo trashes the copy.
        val move = MoveRequest(workspaceA, listOf(page.value), personal, parentId = null, verb = MoveVerb.Move)
        val refused = assertIs<MoveCall.Refused>(client.preview(move))
        assertEquals(HttpMoveBackend.refusalReasonText("adminsOnlyMoveOut"), refused.message)

        val copy = move.copy(verb = MoveVerb.Copy)
        val preview = assertIs<MoveCall.Done<io.hiki.app.move.MovePreview>>(client.preview(copy)).value
        assertTrue(preview.summary.startsWith("A copy of “Team notes”"), preview.summary)
        val result = assertIs<MoveCall.Done<io.hiki.app.move.MoveResult>>(client.commit(copy, preview.planToken, MoveChoices())).value
        assertEquals(MoveVerb.Copy, result.verb)
        val copyRoot = PageId(result.rootPageIds.single())
        assertTrue(copyRoot != page, "a copy has new ids")
        assertTrue(page in fixture.open(workspaceA).service.pageFacts(listOf(page)), "the original stays")
        assertIs<MoveCall.Done<Unit>>(client.undo(result.moveId))
        assertEquals(true, fixture.open(personal).service.pageFacts(listOf(copyRoot))[copyRoot]?.second, "Undo trashes the copy")

        // The Agents switch: members read it, only admins change it.
        assertEquals(true, client.agentsAllowed(workspaceA))
        val switched = assertIs<MoveCall.Refused>(client.setAgentsAllowed(workspaceA, false))
        assertEquals(HttpMoveBackend.refusalReasonText("needsWorkspaceAdmin"), switched.message)
        assertEquals(true, moveClient(fixture.admin, workspaceA).agentsAllowed(workspaceA))
        assertIs<MoveCall.Done<Unit>>(moveClient(fixture.admin, workspaceA).setAgentsAllowed(workspaceA, false))
        assertEquals(false, client.agentsAllowed(workspaceA))

        // A workspace the member isn't in reads as missing.
        assertIs<MoveCall.Refused>(client.destinations(fixture.workspaceB))
        assertNotNull(targets.source)
    }
}
