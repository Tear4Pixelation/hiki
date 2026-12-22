package io.hiki.core.databases

import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import io.hiki.core.model.EntityKind
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyId
import io.hiki.core.operations.ApplyContext
import io.hiki.core.operations.Change
import io.hiki.core.operations.ConflictAspect
import io.hiki.core.operations.ConflictedEntity
import io.hiki.core.operations.InMemoryStateView
import io.hiki.core.operations.OperationFixtures
import io.hiki.core.operations.OperationFixtures.Companion.RECEIVED_AT
import io.hiki.core.operations.OperationFixtures.Companion.uuid
import io.hiki.core.operations.SubmittedOperation
import io.hiki.core.operations.UndoGrouping
import io.hiki.core.operations.UndoManager
import io.hiki.core.operations.UndoOutcome
import io.hiki.core.operations.UndoScope
import io.hiki.core.operations.UndoSubmitter
import io.hiki.core.operations.applyOrFail
import io.hiki.core.ordering.FractionalIndex
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** D10: database actions as undo steps (settings Done, drags), remote changes during the dialog, `Editing` grouping. */
class DatabaseUndoTest {
    private val fixtures = OperationFixtures()
    private val pageId = PageId(uuid(1))
    private val blockId = BlockId(uuid(3))
    private val slot = ViewSlotId(uuid(12))
    private val position = FractionalIndex.between(null, null)
    private val scope = UndoScope.OnPage(pageId)
    private val undoManager = UndoManager()
    private val remoteDevice = DeviceId(uuid(0xEE))
    private var nextServerSequence = 100L

    private val opened = ViewConfig(
        name = "Class tests",
        query = StoredCode("pages(Assessment)"),
        columns = mapOf("tags" to ColumnConfig(FractionalIndex("a0"), 140)),
    )
    private val state = InMemoryStateView()

    private val submit: UndoSubmitter = { changes ->
        val operation = fixtures.operation(changes)
        SubmittedOperation(operation.operationId, state.applyOrFail(operation).inverse)
    }

    private suspend fun setUp() {
        val config = DatabaseConfig(views = mapOf(slot to ViewSlot.Local(FractionalIndex("a0"), view = opened)))
        state.applyOrFail(fixtures.operation(Change.PageCreate(pageId, null, position, "Physics"), Change.BlockCreate(blockId, pageId, position, renderDatabaseBlock(config))))
    }

    /** A local operation, recorded as one undo step (or with [grouping]). */
    private suspend fun local(changes: List<Change>, grouping: UndoGrouping = UndoGrouping.Separate, undoScope: UndoScope = scope, label: String? = null) {
        undoManager.recordLocal(undoScope, submit(changes)!!, grouping, label = label)
    }

    private suspend fun remote(vararg changes: Change) {
        state.applyOrFail(fixtures.operation(changes.toList(), remoteDevice), ApplyContext.confirmed(nextServerSequence++, RECEIVED_AT))
    }

    private suspend fun config(): DatabaseConfig = assertNotNull(parseDatabaseBlock(state.block(blockId)!!.text))
    private suspend fun view(): ViewConfig = (config().views.getValue(slot) as ViewSlot.Local).view

    @Test
    fun settingsDoneIsOneUndoStepAndCancelWritesNothing() = runTest {
        setUp()
        val before = state.block(blockId)!!.text
        // The dialog edits a draft; Cancel drops it: nothing to submit.
        assertEquals(emptyList(), diffViewConfig(blockId, slot, opened, opened) + diffBlockHeight(blockId, BlockHeight.Fit, BlockHeight.Fit))
        // Done: every field that differs (query, a column, an option, the footer, the height) in one operation.
        val draft = opened.copy(
            query = StoredCode("pages(Assessment).where(it.grade > 2)"),
            columns = opened.columns + ("title" to ColumnConfig(FractionalIndex("a0"), 300)),
            showIncomplete = true,
            footer = true,
            footerCells = mapOf("title" to FooterCell.Preset(AggregateKind.Count)),
        )
        val done = diffViewConfig(blockId, slot, opened, draft) + diffBlockHeight(blockId, BlockHeight.Fit, BlockHeight.All)
        assertEquals(6, done.size)
        local(done, label = "Database settings (Class tests)")
        assertEquals(draft, view())
        assertEquals(BlockHeight.All, config().height)
        assertEquals(1, undoManager.undoGroups(scope).size)

        val undone = assertIs<UndoOutcome.Done>(undoManager.undo(scope, state, submit))
        assertEquals("Database settings (Class tests)", undone.label, "\"Undone: …\" names the step")
        assertEquals(before, state.block(blockId)!!.text, "one undo restores the whole dialog")
        assertEquals("Database settings (Class tests)", assertIs<UndoOutcome.Done>(undoManager.redo(scope, state, submit)).label)
        assertEquals(draft, view())
    }

    @Test
    fun aRemoteChangeWhileTheDialogIsOpenSurvivesDoneAndItsUndo() = runTest {
        setUp()
        // Another device renames the view while this one edits the query in the dialog (opened before the rename).
        remote(Change.DatabaseSet(blockId, DatabaseField.View(slot, ViewField.Name), kotlinx.serialization.json.JsonPrimitive("Tests")))
        val draft = opened.copy(query = StoredCode("pages(Assessment).where(it.grade > 2)"))
        local(diffViewConfig(blockId, slot, opened, draft))
        assertEquals("Tests", view().name, "only the fields the user touched are written")
        assertEquals(draft.query, view().query)
        assertIs<UndoOutcome.Done>(undoManager.undo(scope, state, submit))
        assertEquals("Tests", view().name)
        assertEquals(opened.query, view().query)
    }

    @Test
    fun undoAfterAnotherDeviceChangedTheSameFieldIsAViewConflictUndoAnywayRestores() = runTest {
        setUp()
        val width = opened.copy(columns = mapOf("tags" to ColumnConfig(FractionalIndex("a0"), 200)))
        val drag = diffViewConfig(blockId, slot, opened, width)
        assertEquals(1, drag.size, "a column resize is one change at drag end")
        local(drag)
        remote(Change.DatabaseSet(blockId, DatabaseField.View(slot, ViewField.Column("tags")), fieldValue(ColumnConfig.serializer(), ColumnConfig(FractionalIndex("a0"), 400))))
        val conflict = assertIs<UndoOutcome.Conflict>(undoManager.undo(scope, state, submit)).conflict
        assertEquals(listOf(ConflictedEntity(EntityKind.Block, blockId.value, ConflictAspect.View)), conflict.conflicts)
        assertEquals(400, view().columns.getValue("tags").width, "nothing changed")
        assertIs<UndoOutcome.Done>(undoManager.force(conflict, state, submit))
        assertEquals(140, view().columns.getValue("tags").width)
        assertIs<UndoOutcome.Done>(undoManager.redo(scope, state, submit))
        assertEquals(400, view().columns.getValue("tags").width, "redo brings back what Undo anyway overwrote")
    }

    // ---- UndoGrouping.Editing (formula saves while typing, G11) ----

    private val formula = "formula:${PropertyId(uuid(101))}"
    private val other = "formula:${PropertyId(uuid(102))}"
    private val workspace = UndoScope.Workspace

    /** A debounced save: a page rename stands in for `property.setFormula` (D5), which only the grouping sees. */
    private suspend fun save(title: String, grouping: UndoGrouping) = local(listOf(Change.PageRename(pageId, title)), grouping, workspace)

    @Test
    fun editingSavesCoalesceWithinTheWindowAndSplitAfterIt() = runTest {
        setUp()
        local(listOf(Change.PageRename(pageId, "a")), UndoGrouping.Editing(formula, atMillis = 1_000, sinceMillis = 500), workspace, label = "Edit formula")
        save("ab", UndoGrouping.Editing(formula, atMillis = 1_800, sinceMillis = 1_600))
        assertEquals(1, undoManager.undoGroups(workspace).size, "within 1 s of the previous save's last keystroke")
        save("abc", UndoGrouping.Editing(formula, atMillis = 3_200, sinceMillis = 2_900))
        assertEquals(2, undoManager.undoGroups(workspace).size, "a pause of more than 1 s starts a new step")
        save("abcd", UndoGrouping.Editing(other, atMillis = 3_300))
        assertEquals(3, undoManager.undoGroups(workspace).size, "another field is another step")
        assertIs<UndoOutcome.Done>(undoManager.undo(workspace, state, submit))
        assertIs<UndoOutcome.Done>(undoManager.undo(workspace, state, submit))
        assertEquals("ab", state.page(pageId)!!.title)
        assertEquals("Edit formula", assertIs<UndoOutcome.Done>(undoManager.undo(workspace, state, submit)).label, "a joined group keeps its first label")
        assertEquals("Physics", state.page(pageId)!!.title)
    }

    @Test
    fun editingUntilBrokenIsOneStepPerFocusSession() = runTest {
        setUp()
        save("a", UndoGrouping.Editing(formula, atMillis = 1_000, untilBroken = true))
        save("ab", UndoGrouping.Editing(formula, atMillis = 60_000, untilBroken = true))
        assertEquals(1, undoManager.undoGroups(workspace).size, "no time window while the field keeps the focus")
        undoManager.breakTypingGroup(workspace)
        save("abc", UndoGrouping.Editing(formula, atMillis = 60_100, untilBroken = true))
        assertEquals(2, undoManager.undoGroups(workspace).size, "leaving the field ends the step")
        local(listOf(Change.PageRename(pageId, "x")), UndoGrouping.Separate, workspace)
        save("y", UndoGrouping.Editing(formula, atMillis = 60_200, untilBroken = true))
        assertEquals(4, undoManager.undoGroups(workspace).size, "another change in between ends it too")
        assertTrue(undoManager.undoGroups(scope).isEmpty())
    }
}
