package io.hiki.core.databases

import io.hiki.core.lang.LangFixture.uuid
import io.hiki.core.lang.SchemaRename
import io.hiki.core.lang.schemaRenamesOf
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyId
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValueType
import io.hiki.core.operations.ApplyContext
import io.hiki.core.operations.ApplyResult
import io.hiki.core.operations.Change
import io.hiki.core.operations.DatabaseGoldenJson
import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.InMemoryStateView
import io.hiki.core.operations.OperationFixtures
import io.hiki.core.operations.RejectionReason
import io.hiki.core.operations.RowWrite
import io.hiki.core.operations.UndoPlan
import io.hiki.core.operations.applyOperation
import io.hiki.core.operations.applyOrFail
import io.hiki.core.operations.planUndo
import io.hiki.core.operations.undo
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.properties.TypeRegistry
import io.hiki.core.properties.planRenameProperty
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * G22: shared columns are keyed by name (`s:<shareKey>:<name>`), so renaming a shareable property moves the keys of
 * columns, footer cells, footer splits and group header fields in database blocks and saved views
 * (`view.renameSharedField`, a compare-and-set on the old key), undo sets them back, and a view edit racing the
 * rename converges in both server orders (the follow-up).
 */
class SharedFieldRenameTest {
    private val fixtures = OperationFixtures()
    private val pageId = PageId(uuid(1))
    private val blockId = BlockId(uuid(3))
    private val slot = ViewSlotId(uuid(12))
    private val savedViewId = SavedViewId(uuid(14))
    private val book = TypeId(uuid(20))
    private val task = TypeId(uuid(21))
    private val bookDue = PropertyId(uuid(22))
    private val taskDue = PropertyId(uuid(23))
    private val position = FractionalIndex("a0")

    private lateinit var shareKey: String
    private val due get() = FieldRef.Shared(shareKey, "due")
    private val deadline get() = FieldRef.Shared(shareKey, "deadline")

    private fun view() = ViewConfig(
        name = "Table",
        query = StoredCode("pages(Book, Task)"),
        columns = mapOf(due.fieldKey to ColumnConfig(position, 150), "tags" to ColumnConfig(FractionalIndex("a1"), 120)),
        footer = true,
        footerCells = mapOf(due.fieldKey to FooterCell.Preset(AggregateKind.Earliest), "title" to FooterCell.Preset(AggregateKind.Count, splitBy = due)),
        groupHeader = GroupHeaderConfig.Fields(listOf(FieldRef.Title, due)),
    )

    private suspend fun world(): InMemoryStateView {
        val state = InMemoryStateView()
        state.applyOrFail(
            fixtures.operation(
                Change.TypeCreate(book, "Book"),
                Change.TypeCreate(task, "Task"),
                Change.PropertyCreate(bookDue, book, "due", ValueType.Date, shareable = true, position = position),
                Change.PropertyCreate(taskDue, task, "due", ValueType.Date, shareable = true, position = position),
                Change.PageCreate(pageId, null, position, "Reading"),
            ),
        )
        shareKey = (registryOf(state).property(bookDue)!!.slotSegment as PathSegment.Shared).shareKey
        state.applyOrFail(
            fixtures.operation(
                Change.BlockCreate(blockId, pageId, position, renderDatabaseBlock(DatabaseConfig(views = mapOf(slot to ViewSlot.Local(position, view = view()))))),
                Change.SavedViewCreate(savedViewId, savedViewValue(view())),
            ),
        )
        return state
    }

    private fun registryOf(state: InMemoryStateView): TypeRegistry =
        state.snapshot().let { TypeRegistry(it.types.values.toList(), it.properties.values.toList()) }

    private suspend fun InMemoryStateView.blockView(): ViewConfig =
        (parseDatabaseBlock(block(blockId)!!.text)!!.views.getValue(slot) as ViewSlot.Local).view

    private suspend fun InMemoryStateView.savedConfig(): ViewConfig = parseSavedViewConfig(savedView(savedViewId)!!.config)!!

    private suspend fun InMemoryStateView.blocks() = listOf(DatabaseBlockSource(blockId, block(blockId)!!.text, emptySet()))

    /** The rename of [properties] to "deadline" with the view changes the planners add (as the type editor does). */
    private suspend fun renameOperation(state: InMemoryStateView, properties: List<PropertyId>): List<Change> {
        val before = registryOf(state)
        val renameChanges = properties.flatMap { planRenameProperty(it, "deadline") }
        val renames = schemaRenamesOf(renameChanges, before)
        return renameChanges + planFormulaRewrites(state.blocks(), before, renames).changes +
            planSharedFieldRenames(emptyList(), listOfNotNull(state.savedView(savedViewId)), before, renames)
    }

    private fun renamedView(keepOld: Boolean): ViewConfig {
        val original = view()
        return if (keepOld) {
            original.copy(
                columns = original.columns + (deadline.fieldKey to ColumnConfig(position, 150)),
                footerCells = original.footerCells + (deadline.fieldKey to FooterCell.Preset(AggregateKind.Earliest)),
            )
        } else {
            original.copy(
                columns = mapOf(deadline.fieldKey to ColumnConfig(position, 150), "tags" to ColumnConfig(FractionalIndex("a1"), 120)),
                footerCells = mapOf(deadline.fieldKey to FooterCell.Preset(AggregateKind.Earliest), "title" to FooterCell.Preset(AggregateKind.Count, splitBy = deadline)),
                groupHeader = GroupHeaderConfig.Fields(listOf(FieldRef.Title, deadline)),
            )
        }
    }

    @Test
    fun renamingTheSharedPropertyMovesEveryKeyOfBlocksAndSavedViewsAndUndoSetsThemBack() = runTest {
        val state = world()
        val blockText = state.block(blockId)!!.text
        val savedConfig = state.savedView(savedViewId)!!.config
        val changes = renameOperation(state, listOf(bookDue, taskDue))
        // One compare-and-set per block and saved view; nothing else reads `due`: a move.
        assertEquals(
            listOf(
                Change.RenameSharedField(SharedFieldTarget.Block(blockId), shareKey, "due", "deadline"),
                Change.RenameSharedField(SharedFieldTarget.SavedView(savedViewId), shareKey, "due", "deadline"),
            ),
            changes.filterIsInstance<Change.RenameSharedField>(),
        )
        val applied = state.applyOrFail(fixtures.operation(changes))
        assertEquals(renamedView(keepOld = false), state.blockView())
        assertEquals(renamedView(keepOld = false), state.savedConfig())
        // The renamed column still resolves (to both types' properties).
        val columns = io.hiki.core.query.columnsOf(state.blockView(), listOf(book, task), registryOf(state), null)
        assertEquals(listOf("Title", "deadline", "tags"), columns.map { it.label.name })
        assertEquals(FieldKind.Date, columns[1].kind, "the key reads the renamed properties")
        // Undo: the property names and every view field back, exactly.
        assertIs<UndoPlan.Ready>(state.undo(applied, fixtures))
        assertEquals(blockText, state.block(blockId)!!.text)
        assertEquals(savedConfig, state.savedView(savedViewId)!!.config)
        assertEquals("due", state.property(bookDue)!!.name)
    }

    @Test
    fun renamingOneOfTwoSharingPropertiesCopiesTheColumnAndFooterAndKeepsTheOld() = runTest {
        val state = world()
        val changes = renameOperation(state, listOf(bookDue))
        assertEquals(
            Change.RenameSharedField(SharedFieldTarget.Block(blockId), shareKey, "due", "deadline", keep = true),
            changes.filterIsInstance<Change.RenameSharedField>().first(),
        )
        state.applyOrFail(fixtures.operation(changes))
        assertEquals(renamedView(keepOld = true), state.blockView())
        assertEquals(renamedView(keepOld = true), state.savedConfig())
        // Renaming the other one later: the old key goes, the new one (already there) stays; splits and headers follow.
        state.applyOrFail(fixtures.operation(renameOperation(state, listOf(taskDue))))
        assertEquals(renamedView(keepOld = false), state.blockView())
    }

    @Test
    fun aRenameIsACompareAndSetOnTheOldKey() = runTest {
        val state = world()
        // Nothing names `owner`: an accepted no-op with nothing to undo.
        val stale = state.applyOrFail(fixtures.operation(Change.RenameSharedField(SharedFieldTarget.Block(blockId), shareKey, "owner", "lead")))
        assertTrue(stale.rowWrites.isEmpty())
        assertTrue(stale.inverse.isEmpty())
        // Malformed names and keys are rejected on every replica; a missing saved view is not found.
        for (bad in listOf(
            Change.RenameSharedField(SharedFieldTarget.Block(blockId), "da:te", "due", "deadline"),
            Change.RenameSharedField(SharedFieldTarget.Block(blockId), shareKey, "", "deadline"),
        )) {
            assertEquals(RejectionReason.Malformed, assertIs<ApplyResult.Rejected>(applyOperation(state, fixtures.operation(bad), ApplyContext.Local)).reason)
        }
        val missing = Change.RenameSharedField(SharedFieldTarget.SavedView(SavedViewId(uuid(77))), shareKey, "due", "deadline")
        assertEquals(RejectionReason.NotFound, assertIs<ApplyResult.Rejected>(applyOperation(state, fixtures.operation(missing), ApplyContext.Local)).reason)
        // Not shareable: no shared keys to move.
        val before = registryOf(state)
        assertTrue(planSharedFieldRenames(state.blocks(), emptyList(), before, listOf(SchemaRename.TypeRenamed(book, "Novel"))).isEmpty())
    }

    @Test
    fun undoAsksFirstWhenAFieldWasEditedSince() = runTest {
        val state = world()
        val applied = state.applyOrFail(fixtures.operation(Change.RenameSharedField(SharedFieldTarget.Block(blockId), shareKey, "due", "deadline")))
        // Another device resizes the renamed column: undo asks first (like a `database.set`'s undo); forced, it
        // sets every field back, the resized column too.
        state.applyOrFail(fixtures.operation(Change.DatabaseSet(blockId, DatabaseField.View(slot, ViewField.Column(deadline.fieldKey)), fieldValue(ColumnConfig.serializer(), ColumnConfig(position, 300)))))
        assertIs<UndoPlan.Conflicted>(planUndo(applied.inverse, state, force = false))
        val forced = assertIs<UndoPlan.Ready>(planUndo(applied.inverse, state, force = true))
        state.applyOrFail(fixtures.operation(forced.changes))
        assertEquals(view(), state.blockView())
    }

    @Test
    fun variantsEncodeAsGolden() {
        for ((change, json) in DatabaseGoldenJson.sharedFieldRenameVariants) {
            assertEquals(json, HikiJson.client.encodeToString(Change.serializer(), change))
            assertEquals(change, HikiJson.server.decodeFromString(Change.serializer(), json))
        }
    }

    // ---- The race: a view edit and the rename, in both server orders ----

    @Test
    fun aViewEditOrderedBeforeTheRenameMovesWithIt() = runTest { race(editFirst = true) }

    @Test
    fun aViewEditOrderedAfterTheRenameIsMovedByTheFollowUp() = runTest { race(editFirst = false) }

    /**
     * Device A renames both `due`s to `deadline` (with the view changes it plans); device B, not having seen the rename,
     * resizes the `due` column and adds a footer cell on the group header's old key. Ordered first, B's edits move
     * with the rename; ordered after, they re-create the old key and every device's follow-up moves them, the same
     * compare-and-set (only the first writes). Either way no view names the old key at the end.
     */
    private suspend fun race(editFirst: Boolean) {
        val server = world()
        val rename = fixtures.operation(renameOperation(server, listOf(bookDue, taskDue)))
        val edit = fixtures.operation(
            Change.DatabaseSet(blockId, DatabaseField.View(slot, ViewField.Column(due.fieldKey)), fieldValue(ColumnConfig.serializer(), ColumnConfig(position, 300))),
            Change.SavedViewSet(savedViewId, ViewField.FooterCell(due.fieldKey), fieldValue(FooterCell.serializer(), FooterCell.Preset(AggregateKind.Latest))),
        )
        val writes = ArrayList<RowWrite>()
        for (operation in if (editFirst) listOf(edit, rename) else listOf(rename, edit)) writes += server.applyOrFail(operation).rowWrites

        val current = registryOf(server)
        val pulled = assertNotNull(pulledRenames(writes, current))
        assertTrue(sharedFieldRenamesPossible(pulled))
        suspend fun followUp() = planSharedFieldFollowUps(server.blocks(), listOfNotNull(server.savedView(savedViewId)), current, pulled)
        val deviceA = followUp()
        val deviceB = followUp()
        assertEquals(deviceA, deviceB)
        if (editFirst) assertTrue(deviceA.isEmpty(), "nothing names the old key")
        if (deviceA.isNotEmpty()) server.applyOrFail(fixtures.operation(deviceA))
        if (deviceB.isNotEmpty()) assertTrue(server.applyOrFail(fixtures.operation(deviceB)).rowWrites.isEmpty(), "the second follow-up is a no-op")

        for (config in listOf(server.blockView(), server.savedConfig())) {
            assertTrue(!mentionsSharedField(config, shareKey, "due"), "no view names the old key: $config")
            assertNotNull(config.columns[deadline.fieldKey])
        }
        // Ordered first, B's resize moved with the rename; ordered after, the renamed column (already there) wins.
        assertEquals(if (editFirst) 300 else 150, server.blockView().columns.getValue(deadline.fieldKey).width)
        // B's footer change on the saved view: ordered first it moved; ordered after, the moved footer was there already.
        assertEquals(
            if (editFirst) FooterCell.Preset(AggregateKind.Latest) else FooterCell.Preset(AggregateKind.Earliest),
            server.savedConfig().footerCells[deadline.fieldKey],
        )
        assertTrue(followUp().isEmpty(), "nothing left to follow up")
    }

    /** A new column on the old key, added after the rename by a device that hadn't seen it, survives under the new key. */
    @Test
    fun aColumnAddedOnTheOldKeyAfterTheRenameSurvivesUnderTheNewKey() = runTest {
        val server = world()
        // The view has no `due` column yet.
        server.applyOrFail(fixtures.operation(Change.DatabaseSet(blockId, DatabaseField.View(slot, ViewField.Column(due.fieldKey)), null)))
        val writes = ArrayList<RowWrite>()
        writes += server.applyOrFail(fixtures.operation(renameOperation(server, listOf(bookDue, taskDue)))).rowWrites
        writes += server.applyOrFail(
            fixtures.operation(Change.DatabaseSet(blockId, DatabaseField.View(slot, ViewField.Column(due.fieldKey)), fieldValue(ColumnConfig.serializer(), ColumnConfig(position, 222)))),
        ).rowWrites
        val current = registryOf(server)
        server.applyOrFail(fixtures.operation(planSharedFieldFollowUps(server.blocks(), emptyList(), current, assertNotNull(pulledRenames(writes, current)))))
        assertEquals(ColumnConfig(position, 222), server.blockView().columns[deadline.fieldKey])
        assertEquals(null, server.blockView().columns[due.fieldKey])
    }
}
