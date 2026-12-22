package io.hiki.storage

import io.hiki.core.databases.DatabaseConfig
import io.hiki.core.databases.SavedViewId
import io.hiki.core.databases.SavedViewState
import io.hiki.core.databases.SavedViewUse
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.ViewSlot
import io.hiki.core.databases.ViewSlotId
import io.hiki.core.databases.parseDatabaseBlock
import io.hiki.core.databases.planCreateSavedView
import io.hiki.core.databases.planDeleteSavedView
import io.hiki.core.databases.planInsertSavedView
import io.hiki.core.databases.planRenameSavedView
import io.hiki.core.databases.renderDatabaseBlock
import io.hiki.core.databases.resolveSlots
import io.hiki.core.databases.savedViewState
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** D11.3 on SQLite: the manage dialog's list, "used on N pages", the pages using a view, placeholders, search. */
class SavedViewStoreTest {
    private val directory = newTestDirectory()

    @AfterTest
    fun deleteDirectory() {
        directory.deleteRecursively()
    }

    @Test
    fun listUsageSearchAndPlaceholder() = runTest {
        val store = openTestStore(directory)
        val physics = PageId.generate()
        val maths = PageId.generate()
        val old = PageId.generate()
        val physicsBlock = BlockId.generate()
        val mathsBlock = BlockId.generate()
        val oldBlock = BlockId.generate()
        val classTests = SavedViewId.generate()
        val dueSoon = SavedViewId.generate()
        val empty = DatabaseConfig(views = mapOf(ViewSlotId.generate() to ViewSlot.Local(FractionalIndex("a0"), view = ViewConfig("Table"))))
        store.commit(
            listOf(
                Change.PageCreate(physics, null, FractionalIndex("a0"), "Physics"),
                Change.PageCreate(maths, null, FractionalIndex("a1"), "Maths"),
                Change.PageCreate(old, null, FractionalIndex("a2"), "Old"),
                Change.BlockCreate(physicsBlock, physics, FractionalIndex("a0"), renderDatabaseBlock(empty)),
                Change.BlockCreate(mathsBlock, maths, FractionalIndex("a0"), renderDatabaseBlock(empty)),
                Change.BlockCreate(oldBlock, old, FractionalIndex("a0"), renderDatabaseBlock(empty)),
                Change.BlockCreate(BlockId.generate(), maths, FractionalIndex("a1"), "mentions $classTests in plain text"),
                planCreateSavedView(classTests, ViewConfig("Class tests")),
                planCreateSavedView(dueSoon, ViewConfig("Due soon")),
            ),
        )
        suspend fun insert(blockId: BlockId, savedViewId: SavedViewId) {
            val config = parseDatabaseBlock(store.stateView.block(blockId)!!.text)!!
            store.commit(listOf(planInsertSavedView(blockId, config, savedViewId, ViewSlotId.generate())))
        }
        insert(physicsBlock, classTests)
        insert(mathsBlock, classTests)
        insert(oldBlock, classTests)
        insert(oldBlock, dueSoon)
        store.commit(listOf(Change.PageDelete(old)))

        assertEquals(listOf("Class tests" to 2, "Due soon" to 0), store.loadSavedViews().map { it.name to it.pageCount })
        assertEquals(
            listOf(SavedViewUse(mathsBlock, maths, "Maths"), SavedViewUse(physicsBlock, physics, "Physics")),
            store.savedViewUsage(classTests),
            "trashed pages and plain text mentioning the id don't count",
        )
        assertEquals(listOf("Due soon"), store.searchSavedViews("due").map { it.name })
        assertEquals(emptyList(), store.searchSavedViews(" "))

        store.commit(listOf(planRenameSavedView(classTests, "Tests"), planDeleteSavedView(dueSoon)))
        assertEquals(listOf("Tests"), store.loadSavedViews().map { it.name })
        assertEquals(listOf("Due soon" to true, "Tests" to false), store.loadSavedViews(includeDeleted = true).map { it.name to it.deleted })

        // A block showing the deleted one gets the placeholder once its page is back.
        store.commit(listOf(Change.PageRestore(old)))
        val config = parseDatabaseBlock(store.stateView.block(oldBlock)!!.text)!!
        val resolved = resolveSlots(config, store.loadSavedViews(listOf(classTests, dueSoon)))
        assertEquals(listOf(ViewConfig("Table"), ViewConfig("Tests"), null), resolved.map { it.view })
        assertEquals(SavedViewState.Deleted("Due soon"), resolved.last().saved)
        assertIs<SavedViewState.Deleted>(savedViewState(store.loadSavedView(dueSoon)))
        assertEquals(2, store.loadAllSavedViews().size)
        store.close()
    }
}
