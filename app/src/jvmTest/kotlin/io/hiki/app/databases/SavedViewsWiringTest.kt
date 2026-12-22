package io.hiki.app.databases

import io.hiki.core.databases.DatabaseConfig
import io.hiki.core.databases.SavedViewId
import io.hiki.core.databases.SavedViewState
import io.hiki.core.databases.ViewSlot
import io.hiki.core.databases.ViewSlotId
import io.hiki.core.databases.renderDatabaseBlock
import io.hiki.core.ordering.FractionalIndex
import io.hiki.storage.SubmitResult
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * D11 wired into the database UI (databases.md D11.6): saved views are store rows changed by `savedView.*` operations
 * that the block submits through the page editor (one undo step on the host page), read back with `loadSavedViews`.
 */
class SavedViewsWiringTest {
    /** Waits for [submitted] and both editors' writes, then re-reads [blocks]' saved views as the block does. */
    private fun DatabasesFixture.settle(submitted: Deferred<SubmitResult>?, vararg blocks: DatabaseBlockState) {
        runBlocking { assertIs<SubmitResult.Committed>(assertNotNull(submitted).await()) }
        awaitWrites()
        runBlocking {
            for (block in blocks) {
                block.loadSavedRows()
                block.loadSavedSummaries()
            }
        }
    }

    /** "Class tests" saved from the host's "By kind" view and inserted on the second page; returns its id and the second block. */
    private fun DatabasesFixture.saveAndInsert(): Pair<SavedViewId, DatabaseBlockState> {
        settle(block.saveActiveAsReusable("Class tests"), block)
        val savedViewId = assertNotNull(block.activeSavedId)
        val second = openSecondPage()
        runBlocking { second.loadSavedSummaries() }
        settle(second.insertSavedView(savedViewId, "Class tests"), second, block)
        return savedViewId to second
    }

    private fun DatabasesFixture.storedSaved() = runBlocking { store.loadSavedViews(includeDeleted = true) }

    @Test
    fun savedOnOnePageInsertedOnAnotherAndEditedThereShowsOnBoth() {
        DatabasesFixture().open().use { fixture ->
            val (savedViewId, second) = fixture.saveAndInsert()
            // Saved: a store row, and the host's slot shows it (same slot id, the block text says Saved).
            assertEquals(listOf("Class tests"), fixture.storedSaved().map { it.name })
            assertIs<ViewSlot.Saved>(fixture.storedConfig()!!.views[fixture.tableSlot])
            assertIs<SavedViewState.Live>(fixture.block.activeSavedState)
            // Inserted on the second page: it shows the same view; "Used on 2 pages".
            assertEquals("Class tests", second.activeView.name)
            assertEquals(savedViewId, second.activeSavedId)
            val summary = fixture.storedSaved().single()
            assertEquals(2, summary.pageCount)
            assertEquals(listOf("Grades", "Physics"), summary.pages.map { it.pageTitle })
            assertEquals(2, second.savedSummary(savedViewId)?.pageCount)
            // The insert submenu says "already here" on both pages.
            assertTrue(io.hiki.core.databases.isSavedViewInBlock(second.config, savedViewId))

            // Edited from the second page's settings dialog (Done = `savedView.set`s): the host shows the change.
            val footerBefore = fixture.block.activeView.footer
            second.openSettings()
            second.updateView { it.copy(footer = !footerBefore) }
            second.finishSettings()
            fixture.awaitWrites()
            runBlocking { fixture.block.loadSavedRows() }
            assertEquals(!footerBefore, fixture.block.activeView.footer)
            // A rename from the host's view bar ("on every page") shows on the second page.
            fixture.block.renameView(fixture.tableSlot, "Class tests (all)")
            fixture.awaitWrites()
            runBlocking { second.loadSavedRows() }
            assertEquals("Class tests (all)", second.activeView.name)
            // Neither block's text changed for the edits: the saved view did.
            assertEquals(listOf("Class tests (all)"), fixture.storedSaved().map { it.name })
        }
    }

    @Test
    fun deleteEverywhereLeavesPlaceholdersAndRestoreBringsTheViewBack() {
        DatabasesFixture().open().use { fixture ->
            val (savedViewId, second) = fixture.saveAndInsert()
            fixture.settle(fixture.block.deleteSavedView(savedViewId, "Class tests"), fixture.block, second)
            // Both blocks keep their slot and show the placeholder with the name.
            assertEquals(SavedViewState.Deleted("Class tests"), fixture.block.activeSavedState)
            assertEquals(SavedViewState.Deleted("Class tests"), second.activeSavedState)
            assertIs<ViewSlot.Saved>(fixture.storedConfig()!!.views[fixture.tableSlot])
            assertTrue(fixture.storedSaved().single().deleted)
            // Restore from the second page's placeholder: both show the view again.
            fixture.settle(second.restoreSavedView(savedViewId, "Class tests"), fixture.block, second)
            assertIs<SavedViewState.Live>(fixture.block.activeSavedState)
            assertEquals("Class tests", fixture.block.activeView.name)
            assertIs<SavedViewState.Live>(second.activeSavedState)
            // Remove from this page: the slot leaves the second page, the saved view stays (still on the host).
            val removedSlot = second.activeSlotId
            fixture.settle(second.removeSlot(removedSlot), second)
            fixture.awaitWrites()
            val secondConfig = runBlocking { fixture.store.loadBlocks(fixture.secondPageId).single().text }
            assertTrue(io.hiki.core.databases.parseDatabaseBlock(secondConfig)!!.views[removedSlot]!!.deleted)
            assertEquals(1, fixture.storedSaved().size)
            assertEquals(listOf("Grades"), fixture.storedSaved().single().pages.map { it.pageTitle })
        }
    }

    @Test
    fun savedViewsPersistAcrossAReload() {
        DatabasesFixture().open().use { fixture ->
            fixture.settle(fixture.block.saveActiveAsReusable("Class tests"), fixture.block)
            val savedViewId = assertNotNull(fixture.block.activeSavedId)
            // A reload reads everything from the store again (new editor, new backend, new block state).
            fixture.openEditor()
            val reloaded = fixture.block
            runBlocking {
                reloaded.loadSavedRows()
                reloaded.loadSavedSummaries()
            }
            assertEquals(savedViewId, reloaded.activeSavedId)
            assertIs<SavedViewState.Live>(reloaded.activeSavedState)
            assertEquals("Class tests", reloaded.activeView.name)
            assertEquals(1, reloaded.savedSummary(savedViewId)?.pageCount)
        }
    }

    @Test
    fun undoReversesSaveDeleteAndEditsAsOneStepEach() {
        DatabasesFixture().open().use { fixture ->
            val block = fixture.block
            fixture.settle(block.saveActiveAsReusable("Class tests"), block)
            val savedViewId = assertNotNull(block.activeSavedId)
            // Rename the saved view, then undo: the old name.
            block.renameView(fixture.tableSlot, "Renamed")
            fixture.awaitWrites()
            runBlocking { fixture.editor.undo() }
            fixture.awaitWrites()
            runBlocking { block.loadSavedRows() }
            assertEquals("Class tests", block.activeView.name)
            // Delete everywhere, then undo: live again.
            fixture.settle(block.deleteSavedView(savedViewId, "Class tests"), block)
            assertIs<SavedViewState.Deleted>(block.activeSavedState)
            runBlocking { fixture.editor.undo() }
            fixture.awaitWrites()
            runBlocking { block.loadSavedRows() }
            assertIs<SavedViewState.Live>(block.activeSavedState)
            // Undo the save itself: the slot is the local view again and the saved view is gone (a tombstone).
            runBlocking { fixture.editor.undo() }
            fixture.awaitWrites()
            assertIs<ViewSlot.Local>(fixture.storedConfig()!!.views[fixture.tableSlot])
            assertEquals(emptyList(), runBlocking { fixture.store.loadSavedViews() })
        }
    }

    @Test
    fun aSavedSlotOfAnUnknownSavedViewShowsTheMissingPlaceholder() {
        DatabasesFixture().open().use { fixture ->
            val slotId = ViewSlotId.generate()
            val config = DatabaseConfig(views = mapOf(slotId to ViewSlot.Saved(FractionalIndex.between(null, null), savedViewId = SavedViewId.generate())))
            runBlocking {
                val stored = fixture.store.loadBlocks(fixture.hostPageId).first { it.id == fixture.blockId }
                fixture.store.writer.submit(listOf(io.hiki.core.operations.Change.BlockEditText(fixture.blockId, renderDatabaseBlock(config), baseTextVersion = stored.textVersion)))
            }
            fixture.openEditor()
            runBlocking { fixture.block.loadSavedRows() }
            assertEquals(SavedViewState.Missing, fixture.block.activeSavedState)
            assertEquals("Saved view", fixture.block.activeView.name)
        }
    }
}
