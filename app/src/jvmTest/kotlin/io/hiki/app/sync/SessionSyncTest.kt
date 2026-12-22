package io.hiki.app.sync

import io.hiki.app.data.HikiSession
import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.data.StorePageTreeStore
import io.hiki.app.data.toCore
import io.hiki.app.editor.CaretPlacement
import io.hiki.app.sidebar.DeleteMode
import io.hiki.app.sidebar.HistoryOutcome
import io.hiki.app.sidebar.PageId
import io.hiki.app.sidebar.SidebarNode
import io.hiki.core.operations.Change
import io.hiki.core.sync.PushResult
import io.hiki.server.EmbeddedHikiServer
import io.hiki.storage.BlockedReason
import io.hiki.storage.HttpSyncTransport
import io.hiki.storage.SyncCredentials
import io.hiki.storage.SyncPhase
import io.hiki.storage.SyncTransport
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import androidx.compose.ui.text.TextRange as FieldRange

/**
 * The app's sync wiring end to end (docs/operations.md §6): real sessions (SQLite stores, page trees, undo history,
 * [SessionSync]) against the in-process server, over HTTP and the WebSocket, with real time.
 */
class SessionSyncTest {
    private companion object {
        /**
         * Hang guards only, not timing assumptions: every wait polls for its condition and returns as soon as it holds.
         * Generous because real servers, sockets and SQLite run on real threads, and a parallel build (the web
         * distribution) once made a 20 s wait time out.
         */
        val WAIT_GUARD: Duration = 2.minutes
        val TEST_GUARD: Duration = 5.minutes
    }

    private val temporaryRoot: File = Files.createTempDirectory("hiki-app-sync-test").toFile()
    private val servers = ArrayList<EmbeddedHikiServer>()

    @AfterTest
    fun cleanUp() {
        servers.forEach { it.stop(0, 500) }
        temporaryRoot.deleteRecursively()
    }

    private fun directory(name: String): File = File(temporaryRoot, name).apply { mkdirs() }

    private suspend fun startServer(name: String = "server"): EmbeddedHikiServer =
        EmbeddedHikiServer.start(directory(name).absolutePath, port = 0).also(servers::add)

    private fun EmbeddedHikiServer.target() = SyncTarget(baseUrl, SyncCredentials.Bearer(token))

    private suspend fun CoroutineScope.openSession(
        clientName: String,
        target: SyncTarget?,
        transport: SyncTransport? = null,
    ): HikiSession = HikiSession.open(
        store = openDesktopStore(directory(clientName)),
        localStorage = InMemoryKeyValueStorage(),
        uiScope = this,
        syncTarget = target,
        syncTransport = transport,
    )

    /**
     * Runs [body] with sessions it opens through [sessions]; closes them all afterwards (also on failure), inside the
     * timeout's scope, whose children (the sessions' coroutines) would otherwise keep it waiting.
     */
    private fun runSessions(body: suspend CoroutineScope.(sessions: MutableList<HikiSession>) -> Unit) = runBlocking {
        withTimeout(TEST_GUARD) {
            val sessions = ArrayList<HikiSession>()
            try {
                body(sessions)
            } finally {
                sessions.forEach { it.close() }
            }
        }
    }

    private suspend fun eventually(description: String, timeout: Duration = WAIT_GUARD, condition: suspend () -> Boolean) {
        try {
            withTimeout(timeout) {
                while (!condition()) delay(25)
            }
        } catch (failure: Exception) {
            throw AssertionError("Timed out waiting for: $description", failure)
        }
    }

    /** The tree as text, e.g. `A[B, C], D`. */
    private fun outline(nodes: List<SidebarNode>): String = nodes.joinToString(", ") { node ->
        if (node.children.isEmpty()) node.title else "${node.title}[${outline(node.children)}]"
    }

    private fun outline(session: HikiSession): String = outline(session.pageTree.tree.value)

    private fun idOf(pageTree: StorePageTreeStore, title: String): PageId {
        fun search(nodes: List<SidebarNode>): SidebarNode? =
            nodes.firstNotNullOfOrNull { node -> if (node.title == title) node else search(node.children) }
        return assertNotNull(search(pageTree.tree.value), "no page “$title”").id
    }

    private suspend fun createPage(session: HikiSession, title: String, parentTitle: String? = null): PageId {
        val pageId = assertNotNull(session.pageTree.createPage(parentTitle?.let { idOf(session.pageTree, it) }))
        session.pageTree.rename(pageId, title)
        return pageId
    }

    private suspend fun awaitSynced(session: HikiSession) = eventually("${session.store.deviceId} synced") {
        val status = session.sync.status.value
        status.lastSyncedAt != null && status.pendingOperations == 0 && status.phase == SyncPhase.Idle &&
            session.store.pendingOperationCount() == 0
    }

    @Test
    fun twoDevicesConvergeAndTheWelcomePagesAreSeededOnce() = runSessions { sessions ->
        val server = startServer()
        val first = openSession("first", server.target()).also(sessions::add)
        // A new device on an empty server: welcome pages after the first sync, then pushed.
        eventually("welcome pages on the first device") { first.pageTree.tree.value.size == 3 }
        awaitSynced(first)
        val second = openSession("second", server.target()).also(sessions::add)
        eventually("the second device has the first's tree") { outline(second) == outline(first) }
        assertEquals(6, second.pageTree.pages.size, "no second welcome tree")
        // The pulled tree shows before the first sync cycle ends (its push and status update); the page opens after.
        eventually("the first page is opened after the first sync") {
            second.controller.currentPageId.value == second.pageTree.tree.value.first().id
        }

        createPage(first, "Shared", parentTitle = "Projects")
        eventually("create reaches the second device") { "Shared" in outline(second) }
        second.pageTree.rename(idOf(second.pageTree, "Shared"), "Shared v2")
        eventually("rename reaches the first device") { "Shared v2" in outline(first) }
        assertTrue(first.pageTree.moveToTrash(idOf(first.pageTree, "Start"), DeleteMode.WithSubpages))
        eventually("trash reaches the second device") { second.pageTree.trash.value.any { it.node.title == "Start" } }
        eventually("same tree") { outline(first) == outline(second) }
        assertFalse("Start" in outline(second))
        eventually("the indicator says synced") { first.sync.details.value.indicator == SyncIndicator.Synced }
    }

    @Test
    fun dataWrittenBeforeSyncWasConfiguredReachesTheServer() = runSessions { sessions ->
        // The desktop app before M3: local data, never synced (the user's existing database).
        val localOnly = openSession("existing", target = null)
        createPage(localOnly, "Written offline")
        assertTrue(localOnly.sync.isLocalOnly)
        assertEquals(SyncIndicator.LocalOnly, localOnly.sync.details.value.indicator)
        val localOutline = outline(localOnly)
        localOnly.close()

        val server = startServer()
        val existing = openSession("existing", server.target()).also(sessions::add)
        awaitSynced(existing)
        assertEquals(localOutline, outline(existing), "nothing lost or added when syncing for the first time")
        val newDevice = openSession("new", server.target()).also(sessions::add)
        eventually("the new device has everything") { outline(newDevice) == localOutline }
        assertEquals(7, newDevice.pageTree.pages.size, "no second welcome tree")
    }

    @Test
    fun aRejectedChangeIsPrunedFromUndoAndReportedForTheSnackbar() = runSessions { sessions ->
        val server = startServer()
        val first = openSession("first", server.target()).also(sessions::add)
        awaitSynced(first)
        createPage(first, "X")
        createPage(first, "Y")
        awaitSynced(first)
        val gate = MutableStateFlow(true)
        val secondTransport = GatedTransport(HttpSyncTransport(server.baseUrl, SyncCredentials.Bearer(server.token)), gate)
        val second = openSession("second", server.target(), secondTransport).also(sessions::add)
        eventually("the second device has X and Y") { "X" in outline(second) && "Y" in outline(second) }
        awaitSynced(second)

        // Offline, the second device moves X under Y while the first moves Y under X: the second one is a cycle.
        gate.value = false
        first.pageTree.move(idOf(first.pageTree, "Y"), idOf(first.pageTree, "X"))
        awaitSynced(first)
        second.pageTree.move(idOf(second.pageTree, "X"), idOf(second.pageTree, "Y"))
        assertTrue(second.pageTree.canUndo.value)
        assertTrue("Y[X]" in outline(second))
        gate.value = true
        second.sync.syncNow()

        val notice = withTimeout(WAIT_GUARD) { second.sync.rejectionNotice.first { it != null } }
        assertNotNull(notice)
        assertEquals(1, notice.changeCount)
        val unsaved = notice.operations.single()
        assertEquals(listOf("“X” moved"), unsaved.changes)
        assertEquals("it would have put a page inside its own subpage", unsaved.reason)
        assertFalse(second.pageTree.canUndo.value, "the rejected move left the undo history")
        eventually("both devices show the server's tree") { outline(first) == outline(second) }
        assertTrue("X[Y]" in outline(second))
        eventually("details count the kept change") { second.sync.details.value.unsavedChanges == 1 }
        assertEquals(1, second.sync.keptUnsavedOperations().size)
        second.sync.consumeRejectionNotice(notice)
        assertEquals(null, second.sync.rejectionNotice.value)
    }

    @Test
    fun anotherWorkspaceOnTheServerBlocksSyncUntilConfirmed() = runSessions { sessions ->
        val originalServer = startServer("original")
        val device = openSession("device", originalServer.target())
        awaitSynced(device)
        createPage(device, "Before reset")
        awaitSynced(device)
        device.close()
        originalServer.stop(0, 500)

        // A different (or reset) server with a page of its own.
        val otherServer = startServer("other")
        val otherDevice = openSession("other-device", otherServer.target()).also(sessions::add)
        awaitSynced(otherDevice)
        createPage(otherDevice, "On the other server")
        awaitSynced(otherDevice)

        val reopened = openSession("device", otherServer.target()).also(sessions::add)
        val change = withTimeout(WAIT_GUARD) { reopened.sync.workspaceChange.first { it != null } }
        assertEquals(otherServer.baseUrl, change?.serverUrl)
        val phase = reopened.sync.status.value.phase
        assertIs<SyncPhase.Blocked>(phase)
        assertIs<BlockedReason.WorkspaceChanged>(phase.reason)
        eventually("the indicator shows the problem") { reopened.sync.details.value.indicator == SyncIndicator.Problem }
        assertTrue("Before reset" in outline(reopened), "nothing changes before the user confirms")

        // "Not now" keeps sync stopped and the dialog closed until the user asks again.
        reopened.sync.dismissWorkspaceChange()
        assertEquals(null, reopened.sync.workspaceChange.value)
        reopened.sync.reviewWorkspaceChange()
        assertNotNull(reopened.sync.workspaceChange.value)

        reopened.sync.adoptServerWorkspace()
        eventually("the device now shows the server's workspace") { outline(reopened) == outline(otherDevice) }
        awaitSynced(reopened)
        assertEquals(null, reopened.sync.workspaceChange.value)
        assertFalse("Before reset" in outline(reopened))
    }

    /**
     * The debug "simulate remote edit" end to end (symptom "it greys out undo and redo"): it renames the open page as
     * a different device, through the server, and both undo histories (the page tree's and the page's) keep their
     * groups, so the undo buttons stay as they were.
     */
    @Test
    fun simulatedRemoteEditArrivesFromAnotherDeviceAndKeepsBothHistories() = runSessions { sessions ->
        val server = startServer()
        val session = openSession("first", server.target()).also(sessions::add)
        eventually("welcome pages") { session.pageTree.tree.value.size == 3 }
        awaitSynced(session)
        val pageTree = session.pageTree
        // Page tree history: one rename to undo, one undone rename to redo.
        pageTree.rename(idOf(pageTree, "Projects"), "Work")
        pageTree.rename(idOf(pageTree, "Start"), "Mail")
        assertIs<HistoryOutcome.Applied>(pageTree.undo())
        // Page history: typing in the open page.
        val openPageId = assertNotNull(session.controller.currentPageId.value)
        val editor = session.editing.open(openPageId.toCore())
        editor.activate(editor.blocks.first().id, CaretPlacement.AtOffset(0))
        editor.blockField.edit {
            replace(0, 0, "Typed. ")
            selection = FieldRange(7)
        }
        editor.syncFromField()
        editor.flush()
        assertTrue(editor.canUndo)
        awaitSynced(session)

        assertTrue(session.controller.simulateRemoteEdit(null))
        assertEquals(0, session.store.pendingOperationCount(), "not this device's operation")
        eventually("the rename comes back from the server") { "Welcome to Hiki (remote)" in outline(session) }
        awaitSynced(session)
        // The server's own log (devices never see it, A18): the rename was applied once, by another device.
        val renames = server.syncService.operationLog(0, 1000).filter { operation ->
            operation.operation.changes.any { it is Change.PageRename && it.title == "Welcome to Hiki (remote)" }
        }
        assertEquals(1, renames.size, "applied once")
        assertNotEquals(session.store.deviceId, renames.single().operation.deviceId)

        assertTrue(pageTree.canUndo.value)
        assertTrue(pageTree.canRedo.value)
        assertTrue(editor.canUndo)
        assertIs<HistoryOutcome.Applied>(pageTree.redo())
        assertTrue("Mail" in outline(session))
        assertIs<HistoryOutcome.Applied>(editor.undo())
        assertFalse(editor.blocks.first().text.startsWith("Typed. "))
        assertEquals("Welcome to Hiki (remote)", pageTree.titleOf(openPageId.toCore()))
    }

    /**
     * Symptom "undo shows the dialog, but Undo anyway does nothing": another device trashed the page we had restored.
     * "Undo anyway" has nothing to write (it is in the trash already), but it must stay reversible: redo restores it.
     */
    @Test
    fun undoAnywayAfterAnotherDeviceTrashedTheRestoredPageIsRedoable() = runSessions { sessions ->
        val server = startServer()
        val first = openSession("first", server.target()).also(sessions::add)
        eventually("welcome pages") { first.pageTree.tree.value.size == 3 }
        awaitSynced(first)
        val second = openSession("second", server.target()).also(sessions::add)
        eventually("the second device has the tree") { outline(second) == outline(first) }
        val inbox = idOf(first.pageTree, "Start")
        assertTrue(first.pageTree.moveToTrash(inbox, DeleteMode.WithSubpages))
        assertTrue(first.pageTree.restoreFromTrash(inbox, toTopLevel = false))
        awaitSynced(first)
        eventually("the restore reaches the second device") { "Start" in outline(second) }
        assertTrue(second.pageTree.moveToTrash(idOf(second.pageTree, "Start"), DeleteMode.WithSubpages))
        eventually("the trash reaches the first device") { "Start" !in outline(first) }

        val conflict = assertIs<HistoryOutcome.Conflict>(first.pageTree.undo()).conflict
        assertIs<HistoryOutcome.Applied>(first.pageTree.applyAnyway(conflict))
        assertFalse("Start" in outline(first), "undoing the restore: in the trash, as it already was")
        assertTrue(first.pageTree.canRedo.value, "Undo anyway is itself reversible")
        assertIs<HistoryOutcome.Applied>(first.pageTree.redo())
        assertTrue("Start" in outline(first))
        eventually("the redo reaches the second device") { "Start" in outline(second) }
    }

    /** Holds push and feed while [open] is false ("offline" without errors or backoff). */
    private class GatedTransport(private val delegate: SyncTransport, private val open: MutableStateFlow<Boolean>) : SyncTransport {
        override suspend fun push(operationJsons: List<String>, expectedWorkspaceId: String?): List<PushResult> {
            open.first { it }
            return delegate.push(operationJsons, expectedWorkspaceId)
        }

        override suspend fun feed(
            cursor: String?,
            deviceId: io.hiki.core.model.DeviceId,
            expectedWorkspaceId: String?,
            consume: suspend (io.hiki.core.sync.FeedLine) -> Unit,
        ) {
            open.first { it }
            delegate.feed(cursor, deviceId, expectedWorkspaceId, consume)
        }

        override fun notifications(): Flow<Unit> = delegate.notifications()
    }
}
