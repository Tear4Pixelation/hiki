package io.hiki.app.data

import io.hiki.app.sidebar.ChangedAspect
import io.hiki.app.sidebar.DeleteMode
import io.hiki.app.sidebar.HistoryDirection
import io.hiki.app.sidebar.HistoryOutcome
import io.hiki.app.sidebar.PageId
import io.hiki.app.sidebar.PageTreeEdits
import io.hiki.app.sidebar.SidebarNode
import io.hiki.core.model.BlockId
import io.hiki.core.model.TypeId
import io.hiki.core.model.descriptionPageIdOf
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.storage.HikiStore
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The sidebar's page tree over a real SQLite store (JVM driver, temporary directory). */
class StorePageTreeStoreTest {
    private val dataDirectory: File = Files.createTempDirectory("hiki-app-test").toFile()
    private val openStores = ArrayList<HikiStore>()

    @AfterTest
    fun deleteDataDirectory() {
        runBlocking { openStores.forEach { store -> runCatching { store.close() } } }
        dataDirectory.deleteRecursively()
    }

    private suspend fun openStore(): HikiStore = openDesktopStore(dataDirectory).also(openStores::add)

    private suspend fun openAdapter(store: HikiStore, scope: CoroutineScope): StorePageTreeStore =
        StorePageTreeStore.open(store, LocalPinnedPages(InMemoryKeyValueStorage()), scope)

    /** The tree as text, e.g. `A[B, C], D`. */
    private fun outline(nodes: List<SidebarNode>): String = nodes.joinToString(", ") { node ->
        if (node.children.isEmpty()) node.title else "${node.title}[${outline(node.children)}]"
    }

    private fun idOf(adapter: StorePageTreeStore, title: String): PageId {
        fun search(nodes: List<SidebarNode>): SidebarNode? =
            nodes.firstNotNullOfOrNull { node -> if (node.title == title) node else search(node.children) }
        return assertNotNull(search(adapter.tree.value), "no page “$title”").id
    }

    /** Creates a titled page under [parentTitle] (null = top level). */
    private suspend fun TestScope.create(adapter: StorePageTreeStore, title: String, parentTitle: String? = null): PageId {
        val pageId = assertNotNull(adapter.createPage(parentTitle?.let { idOf(adapter, it) }))
        adapter.rename(pageId, title)
        return pageId
    }

    /** Root[Before, Design[Colors, Type], After], Other — built through operations. */
    private suspend fun TestScope.buildSampleTree(adapter: StorePageTreeStore) {
        create(adapter, "Root")
        create(adapter, "Before", "Root")
        create(adapter, "Design", "Root")
        create(adapter, "Colors", "Design")
        create(adapter, "Type", "Design")
        create(adapter, "After", "Root")
        create(adapter, "Other")
    }

    private val sampleOutline = "Root[Before, Design[Colors, Type], After], Other"

    @Test
    fun createRenameAndMoveSurviveReopening() = runTest {
        val store = openStore()
        val adapter = openAdapter(store, backgroundScope)
        buildSampleTree(adapter)
        assertEquals(sampleOutline, outline(adapter.tree.value))
        adapter.move(idOf(adapter, "Other"), idOf(adapter, "Before"))
        // A move into its own subtree is refused before it reaches the store.
        adapter.move(idOf(adapter, "Root"), idOf(adapter, "Colors"))
        assertEquals("Root[Before[Other], Design[Colors, Type], After]", outline(adapter.tree.value))
        store.close()

        val reopened = openAdapter(openStore(), backgroundScope)
        assertEquals("Root[Before[Other], Design[Colors, Type], After]", outline(reopened.tree.value))
    }

    @Test
    fun createAtIndexInsertsBetweenSiblings() = runTest {
        val adapter = openAdapter(openStore(), backgroundScope)
        buildSampleTree(adapter)
        val created = assertNotNull(adapter.createPage(idOf(adapter, "Root"), index = 2))
        adapter.rename(created, "Inserted")
        assertEquals("Root[Before, Design[Colors, Type], Inserted, After], Other", outline(adapter.tree.value))
    }

    @Test
    fun flattenUndoAndRedo() = runTest {
        val adapter = openAdapter(openStore(), backgroundScope)
        buildSampleTree(adapter)
        assertTrue(adapter.moveToTrash(idOf(adapter, "Design"), DeleteMode.Flatten))
        val flattened = "Root[Before, Colors, Type, After], Other"
        assertEquals(flattened, outline(adapter.tree.value))
        assertEquals(listOf("Design"), adapter.trash.value.map { it.node.title })

        assertIs<HistoryOutcome.Applied>(adapter.undo())
        assertEquals(sampleOutline, outline(adapter.tree.value))
        assertTrue(adapter.trash.value.isEmpty())
        assertIs<HistoryOutcome.Applied>(adapter.redo())
        assertEquals(flattened, outline(adapter.tree.value))
    }

    /** Multiselect (ui-sidebar.md "Multiselect"): a bulk move is `page.move`s only, one undo group, order kept. */
    @Test
    fun moveAllIsOneUndoGroupAndKeepsOrder() = runTest {
        val adapter = openAdapter(openStore(), backgroundScope)
        buildSampleTree(adapter)
        val moved = adapter.moveAll(listOf(idOf(adapter, "Other"), idOf(adapter, "After")), idOf(adapter, "Root"), idOf(adapter, "Design"))
        assertEquals(2, moved)
        assertEquals("Root[Before, Other, After, Design[Colors, Type]]", outline(adapter.tree.value))
        // Into its own subtree: refused, nothing written.
        assertEquals(0, adapter.moveAll(listOf(idOf(adapter, "Root")), idOf(adapter, "Colors"), null))
        assertIs<HistoryOutcome.Applied>(adapter.undo())
        assertEquals(sampleOutline, outline(adapter.tree.value))
    }

    /** Decision 3: the flattened parent first, then its picked subpage (with its own choice), as one undo group. */
    @Test
    fun moveAllToTrashFlattensThenTrashesPickedSubpages() = runTest {
        val adapter = openAdapter(openStore(), backgroundScope)
        buildSampleTree(adapter)
        val trashed = adapter.moveAllToTrash(
            listOf(idOf(adapter, "Root") to DeleteMode.Flatten, idOf(adapter, "Design") to DeleteMode.WithSubpages, idOf(adapter, "Other") to DeleteMode.WithSubpages),
        )
        assertEquals(3, trashed)
        assertEquals("Before, After", outline(adapter.tree.value))
        assertIs<HistoryOutcome.Applied>(adapter.undo())
        assertEquals(sampleOutline, outline(adapter.tree.value))
        assertTrue(adapter.trash.value.isEmpty())
    }

    @Test
    fun deleteWithSubpagesAndRestoreFromTrash() = runTest {
        val adapter = openAdapter(openStore(), backgroundScope)
        buildSampleTree(adapter)
        assertTrue(adapter.moveToTrash(idOf(adapter, "Design"), DeleteMode.WithSubpages))
        assertEquals("Root[Before, After], Other", outline(adapter.tree.value))
        val entry = adapter.trash.value.single()
        assertEquals("Design[Colors, Type]", outline(listOf(entry.node)))
        assertEquals(2, entry.subpageCount)
        assertEquals(1, entry.originalPosition.index)
        assertTrue(entry.deletedAtEpochMillis > 0)

        assertTrue(adapter.restoreFromTrash(entry.node.id))
        assertEquals(sampleOutline, outline(adapter.tree.value))
        // Restoring is undoable like any other change.
        assertIs<HistoryOutcome.Applied>(adapter.undo())
        assertEquals("Root[Before, After], Other", outline(adapter.tree.value))
        assertTrue(adapter.restoreFromTrash(entry.node.id, toTopLevel = true))
        assertEquals("Root[Before, After], Other, Design[Colors, Type]", outline(adapter.tree.value))
    }

    @Test
    fun deleteForeverAndEmptyTrashPurgeOnTheDeviceAndLeaveNothingToUndo() = runTest {
        val store = openStore()
        val adapter = openAdapter(store, backgroundScope)
        buildSampleTree(adapter)
        assertTrue(adapter.moveToTrash(idOf(adapter, "Design"), DeleteMode.WithSubpages))
        assertTrue(adapter.moveToTrash(idOf(adapter, "Other"), DeleteMode.WithSubpages))
        val design = adapter.trash.value.single { it.node.title == "Design" }
        assertFalse(adapter.deleteForever(idOf(adapter, "Root")), "only pages in the trash")

        assertTrue(adapter.deleteForever(design.node.id))
        assertEquals(listOf("Other"), adapter.trash.value.map { it.node.title })
        val titles = store.loadAllPages().map { it.title }
        assertTrue(titles.none { it in setOf("Design", "Colors", "Type") }, "the subtree's rows are gone: $titles")
        assertEquals(1, adapter.emptyTrash())
        assertTrue(adapter.trash.value.isEmpty())
        assertTrue(store.loadAllPages().none { it.title == "Other" })
        assertEquals(0, adapter.emptyTrash(), "nothing left")
        // Undo can't bring back a page deleted forever: the groups naming it were dropped.
        while (adapter.undo() is HistoryOutcome.Applied) {
            val shown = outline(adapter.tree.value) + adapter.trash.value.joinToString { it.node.title }
            assertFalse("Design" in shown || "Other" in shown, shown)
        }
    }

    @Test
    fun undoConflictAfterARemoteRenameAndUndoAnyway() = runTest {
        val adapter = openAdapter(openStore(), backgroundScope)
        buildSampleTree(adapter)
        val designId = idOf(adapter, "Design")
        adapter.rename(designId, "Spec")
        assertTrue(adapter.simulateRemoteEdit(designId))
        assertEquals("Spec (remote)", PageTreeEdits.find(adapter.tree.value, designId)?.title)

        val conflict = assertIs<HistoryOutcome.Conflict>(adapter.undo()).conflict
        assertEquals(HistoryDirection.Undo, conflict.direction)
        val change = conflict.changes.single()
        assertEquals(ChangedAspect.Title, change.aspect)
        assertEquals("Spec", change.titleAtLocalChange)
        assertEquals("Spec (remote)", change.newTitle)
        // Cancel: nothing changed, the group is still there.
        assertEquals("Spec (remote)", PageTreeEdits.find(adapter.tree.value, designId)?.title)
        assertTrue(adapter.canUndo.value)

        assertIs<HistoryOutcome.Applied>(adapter.applyAnyway(conflict))
        assertEquals("Design", PageTreeEdits.find(adapter.tree.value, designId)?.title)
        // Redo after "Undo anyway" brings the other device's value back.
        assertIs<HistoryOutcome.Applied>(adapter.redo())
        assertEquals("Spec (remote)", PageTreeEdits.find(adapter.tree.value, designId)?.title)
    }

    /**
     * Symptom "sometimes it just deletes the page": the debug action used to pick its change from the newest undo
     * group, so after a restore (or a redo of an undone creation, whose undo is a delete) it trashed the page. It
     * only ever renames now, and leaves both stacks alone.
     */
    @Test
    fun simulatedRemoteEditNeverDeletesAndKeepsTheHistory() = runTest {
        val adapter = openAdapter(openStore(), backgroundScope)
        buildSampleTree(adapter)
        val otherId = idOf(adapter, "Other")
        adapter.moveToTrash(otherId)
        assertTrue(adapter.restoreFromTrash(otherId, toTopLevel = false))
        assertTrue(adapter.simulateRemoteEdit(otherId))
        assertEquals("$sampleOutline (remote)", outline(adapter.tree.value))

        val newPageId = assertNotNull(adapter.createPage(null))
        assertIs<HistoryOutcome.Applied>(adapter.undo())
        assertIs<HistoryOutcome.Applied>(adapter.redo())
        assertIs<HistoryOutcome.Applied>(adapter.undo())
        assertIs<HistoryOutcome.Applied>(adapter.redo())
        assertTrue(adapter.canUndo.value)
        assertTrue(adapter.simulateRemoteEdit(newPageId))
        assertEquals("$sampleOutline (remote), Untitled (remote)", outline(adapter.tree.value))
        assertTrue(adapter.trash.value.isEmpty(), "nothing was trashed")
        assertTrue(adapter.canUndo.value)
        assertFalse(adapter.canRedo.value)

        // The rename touches no precondition of these groups: undo runs without asking.
        assertIs<HistoryOutcome.Applied>(adapter.undo())
        assertEquals(sampleOutline + " (remote)", outline(adapter.tree.value))
        assertTrue(adapter.canRedo.value, "the remote rename did not take the redo away")
    }

    @Test
    fun simulatedRemoteEditKeepsTheRedoStack() = runTest {
        val adapter = openAdapter(openStore(), backgroundScope)
        buildSampleTree(adapter)
        adapter.rename(idOf(adapter, "Other"), "Elsewhere")
        assertIs<HistoryOutcome.Applied>(adapter.undo())
        assertTrue(adapter.canRedo.value)
        assertTrue(adapter.simulateRemoteEdit(idOf(adapter, "Before")))
        assertTrue(adapter.canUndo.value)
        assertTrue(adapter.canRedo.value)
        assertIs<HistoryOutcome.Applied>(adapter.redo())
        assertEquals("Root[Before (remote), Design[Colors, Type], After], Elsewhere", outline(adapter.tree.value))
    }

    /** The inline title's live preview: shown in the tree at once, ended by the committed rename (also if undone). */
    @Test
    fun titlePreviewShowsUntilTheRenameIsCommitted() = runTest {
        val store = openStore()
        val adapter = openAdapter(store, backgroundScope)
        buildSampleTree(adapter)
        val otherId = idOf(adapter, "Other")
        adapter.previewTitle(otherId.toCore(), "Other tit")
        assertEquals("Root[Before, Design[Colors, Type], After], Other tit", outline(adapter.tree.value))
        assertEquals("Other", adapter.titleOf(otherId.toCore()), "the stored title is unchanged")
        // The editor writes the rename (not through the adapter) and then the user undoes it at once.
        store.writer.submit(listOf(Change.PageRename(otherId.toCore(), "Other tit")))
        store.writer.submit(listOf(Change.PageRename(otherId.toCore(), "Other")))
        eventuallyTrue { outline(adapter.tree.value) == sampleOutline }
        assertEquals(sampleOutline, outline(adapter.tree.value), "the preview ended with the committed rename")
    }

    /** Waits (real time: the store's writer and reads run on their own threads) until [condition] holds. */
    private suspend fun TestScope.eventuallyTrue(condition: () -> Boolean) {
        repeat(1000) {
            if (condition()) return
            testScheduler.runCurrent()
            withContext(Dispatchers.Default) { delay(5) }
        }
    }

    @Test
    fun staleConflictAppliesNothing() = runTest {
        val adapter = openAdapter(openStore(), backgroundScope)
        buildSampleTree(adapter)
        adapter.rename(idOf(adapter, "Design"), "Spec")
        adapter.simulateRemoteEdit(idOf(adapter, "Spec"))
        val conflict = assertIs<HistoryOutcome.Conflict>(adapter.undo()).conflict
        adapter.rename(idOf(adapter, "Other"), "Elsewhere")
        assertEquals(HistoryOutcome.Nothing, adapter.applyAnyway(conflict))
        assertFalse(adapter.canRedo.value)
    }

    @Test
    fun aWorkspaceWithOnlyTypesAndTypeDescriptionsStillGetsTheWelcomePages() = runTest {
        val store = openStore()
        val typeId = TypeId.generate()
        val descriptionPageId = descriptionPageIdOf(typeId)
        store.writer.submit(
            listOf(
                Change.TypeCreate(typeId, "Book"),
                Change.TypeCreateDescription(typeId, descriptionPageId),
                Change.BlockCreate(BlockId.generate(), descriptionPageId, FractionalIndex.between(null, null), "A book I own"),
            ),
        )
        store.awaitIdle()
        val session = HikiSession.open(store, InMemoryKeyValueStorage(), backgroundScope)
        assertEquals(
            "Welcome to Hiki[Getting started, Keyboard shortcuts], Start, Projects[First project]",
            outline(session.pageTree.tree.value),
        )
        session.close()
    }

    @Test
    fun sessionSeedsWelcomePagesOnceAndReopensTheLastPage() = runTest {
        val localStorage = InMemoryKeyValueStorage()
        val session = HikiSession.open(openStore(), localStorage, backgroundScope)
        val welcome = session.pageTree.tree.value
        assertEquals(
            "Welcome to Hiki[Getting started, Keyboard shortcuts], Start, Projects[First project]",
            outline(welcome),
        )
        assertEquals(welcome.first().id, session.controller.currentPageId.value)
        val inbox = welcome[1].id
        session.controller.open(inbox)
        // The session persists the open page from a collector in backgroundScope, which advanceUntilIdle() does not
        // run (it stops when only background work is left): wait for the write itself instead.
        session.settings.lastOpenedPageId.first { it == inbox }
        session.close()

        val reopened = HikiSession.open(openStore(), localStorage, backgroundScope)
        assertEquals(outline(welcome), outline(reopened.pageTree.tree.value))
        assertEquals(inbox, reopened.controller.currentPageId.value)
        reopened.close()
    }
}
