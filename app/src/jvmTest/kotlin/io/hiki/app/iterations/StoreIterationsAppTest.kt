package io.hiki.app.iterations

import io.hiki.app.data.HikiSession
import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.sync.SyncTarget
import io.hiki.core.iterations.BlockDiff
import io.hiki.core.iterations.IterationId
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.server.EmbeddedHikiServer
import io.hiki.storage.SqliteHikiStore
import io.hiki.storage.SubmitResult
import io.hiki.storage.SyncCredentials
import io.hiki.storage.SyncPhase
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/**
 * The app's real Iterations backend (`iterationsBackendOf`, the one `HikiApp` provides) against the in-process server:
 * save (captured by the server and fed back), list, view, diff, restore with its undo, and Copy to new page.
 */
class StoreIterationsAppTest {
    private val temporaryRoot: File = File("build/test-tmp").apply { mkdirs() }.let { kotlin.io.path.createTempDirectory(it.toPath(), "hiki-iterations-app").toFile() }
    private val servers = ArrayList<EmbeddedHikiServer>()

    @AfterTest
    fun cleanUp() {
        servers.forEach { it.stop(0, 500) }
        temporaryRoot.deleteRecursively()
    }

    private fun directory(name: String): File = File(temporaryRoot, name).apply { mkdirs() }

    private suspend fun CoroutineScope.openSession(server: EmbeddedHikiServer): HikiSession = HikiSession.open(
        store = openDesktopStore(directory("client")),
        localStorage = InMemoryKeyValueStorage(),
        uiScope = this,
        syncTarget = SyncTarget(server.baseUrl, SyncCredentials.Bearer(server.token)),
    )

    private suspend fun eventually(description: String, condition: suspend () -> Boolean) {
        try {
            withTimeout(2.minutes) { while (!condition()) delay(25) }
        } catch (failure: Exception) {
            throw AssertionError("Timed out waiting for: $description", failure)
        }
    }

    private suspend fun awaitSynced(session: HikiSession) = eventually("synced") {
        val status = session.sync.status.value
        status.lastSyncedAt != null && status.pendingOperations == 0 && status.phase == SyncPhase.Idle && session.store.pendingOperationCount() == 0
    }

    private val texts = listOf("# Plan", "First week: laptop and accounts.", "Meet your buddy on Tuesday.")

    private suspend fun HikiSession.texts(pageId: PageId): List<String> = editing.editorStore.loadBlocks(pageId).sortedBy { it.position }.map { it.text }

    private suspend fun HikiSession.saved(backend: IterationsBackend, pageId: PageId, id: IterationId): IterationEntry {
        var entry: IterationEntry? = null
        eventually("iteration $id saved by the server") {
            val listed = backend.iterations(pageId).first().entries.firstOrNull { it.id == id }
            entry = listed?.takeIf { it.state == IterationState.Saved }
            entry != null
        }
        return assertNotNull(entry)
    }

    @Test
    fun saveListViewDiffRestoreUndoAndCopy() = runBlocking {
        withTimeout(5.minutes) {
            val server = EmbeddedHikiServer.start(directory("server").absolutePath, port = 0).also(servers::add)
            val session = openSession(server)
            try {
                awaitSynced(session)
                val store = session.store as SqliteHikiStore
                val pageId = PageId.generate()
                val blockIds = texts.map { BlockId.generate() }
                val positions = FractionalIndex.nBetween(null, null, texts.size)
                assertIs<SubmitResult.Committed>(
                    store.writer.submit(
                        listOf(Change.PageCreate(pageId, null, FractionalIndex("a5"), "Onboarding")) +
                            texts.mapIndexed { index, text -> Change.BlockCreate(blockIds[index], pageId, positions[index], text) },
                    ),
                )
                awaitSynced(session)
                val backend = assertNotNull(iterationsBackendOf(session, sharing = null), "a SQLite store has iterations")
                // As in the app: the page is open in the editor (restores are its undo steps).
                val editor = session.editing.open(pageId)

                // Save: listed at once (waiting), saved once the server captured it.
                val saved = assertIs<IterationCall.Ok<IterationId>>(backend.save(pageId, "  Before the edit  ")).value
                val entry = session.saved(backend, pageId, saved)
                assertEquals("Before the edit", entry.message)
                val list = backend.iterations(pageId).first()
                assertEquals(listOf(saved), list.entries.map { it.id })
                assertTrue(list.rights.canEdit)

                // An edit after it: view shows the old text, the diff (old → now) has the change.
                val second = session.editing.editorStore.loadBlocks(pageId).first { it.id == blockIds[1] }
                assertIs<SubmitResult.Committed>(store.writer.submit(listOf(Change.BlockEditText(blockIds[1], "First week: laptop, accounts and badge.", second.textVersion))))
                session.editing.close(editor)
                awaitSynced(session)
                val view = assertIs<IterationCall.Ok<IterationView>>(backend.read(pageId, saved)).value
                assertEquals(texts, view.snapshot.blocks.map { it.text })
                val comparison = assertIs<IterationCall.Ok<IterationComparison>>(backend.diff(pageId, IterationRef.Of(saved), IterationRef.Now)).value
                val changed = comparison.diff.blocks.filterIsInstance<BlockDiff.Changed>()
                assertEquals(listOf(blockIds[1]), changed.map { it.blockId })
                assertEquals(1, comparison.diff.summary.blocksChanged)

                // Restore the page: the old text again, "Before restoring" saved first; Undo takes it back.
                val reopened = session.editing.open(pageId)
                val restored = assertIs<IterationCall.Ok<RestoreResult>>(backend.restore(pageId, saved, RestoreTarget.Page())).value
                assertTrue(restored.changed)
                eventually("the page restored") { session.texts(pageId) == texts }
                assertNotNull(restored.beforeRestore, "a Before restoring iteration")
                assertIs<IterationCall.Ok<Unit>>(backend.undoRestore(restored))
                eventually("the restore undone") { session.texts(pageId)[1] == "First week: laptop, accounts and badge." }
                session.editing.close(reopened)

                // Copy to new page: a new page with the old blocks.
                val copy = assertIs<IterationCall.Ok<PageId>>(backend.copyToNewPage(pageId, saved)).value
                eventually("the copy has the old blocks") { session.texts(copy) == texts }
                assertTrue(copy != pageId)
            } finally {
                session.close()
            }
        }
    }
}
