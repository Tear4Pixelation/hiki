package io.hiki.core.databases

import io.hiki.core.lang.LangFixture
import io.hiki.core.lang.SchemaRename
import io.hiki.core.markdown.BlockSyntax
import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import io.hiki.core.model.PageId
import io.hiki.core.operations.ApplyContext
import io.hiki.core.operations.ApplyResult
import io.hiki.core.operations.Change
import io.hiki.core.operations.ConflictAspect
import io.hiki.core.operations.DatabaseGoldenJson
import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.InMemoryStateView
import io.hiki.core.operations.OperationFixtures
import io.hiki.core.operations.OperationFixtures.Companion.uuid
import io.hiki.core.operations.RejectionReason
import io.hiki.core.operations.UndoPlan
import io.hiki.core.operations.UndoPrecondition
import io.hiki.core.operations.alreadyInPlaceMirror
import io.hiki.core.operations.applyOperation
import io.hiki.core.operations.applyOrFail
import io.hiki.core.operations.conflictCopyChanges
import io.hiki.core.operations.detectTextConflict
import io.hiki.core.operations.planUndo
import io.hiki.core.operations.undo
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.search.TextSearch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** D1: the codec, `database.set` (apply, validation, inverse, preconditions, races), planners, search (D1.6). */
class DatabaseBlockTest {
    private val fixtures = OperationFixtures()
    private val pageId = PageId(uuid(1))
    private val blockId = BlockId(uuid(3))
    private val slot = ViewSlotId(uuid(12))
    private val otherSlot = ViewSlotId(uuid(13))
    private val registry = LangFixture.registry
    private val position = FractionalIndex.between(null, null)

    private val sampleView = ViewConfig(
        name = "Class tests",
        query = StoredCode("pages(Assessment)\n  .where(\"school\" in it.tags())"),
        columns = mapOf("tags" to ColumnConfig(FractionalIndex("a0"), 140)),
        footer = true,
        footerCells = mapOf("title" to FooterCell.Preset(AggregateKind.Count)),
    )
    private val sampleConfig = DatabaseConfig(views = mapOf(slot to ViewSlot.Local(FractionalIndex("a0"), view = sampleView)))

    private suspend fun world(config: DatabaseConfig = sampleConfig): InMemoryStateView {
        val state = InMemoryStateView()
        state.applyOrFail(fixtures.operation(Change.PageCreate(pageId, null, position, "Physics"), Change.BlockCreate(blockId, pageId, position, renderDatabaseBlock(config))))
        return state
    }

    private suspend fun InMemoryStateView.config(): DatabaseConfig = assertNotNull(parseDatabaseBlock(block(blockId)!!.text))

    private fun set(field: DatabaseField, value: kotlinx.serialization.json.JsonElement?) = Change.DatabaseSet(blockId, field, value)
    private fun width(key: FieldKey, width: Int, at: String = "a0") =
        set(DatabaseField.View(slot, ViewField.Column(key)), fieldValue(ColumnConfig.serializer(), ColumnConfig(FractionalIndex(at), width)))
    private fun query(text: String) = set(DatabaseField.View(slot, ViewField.Query), fieldValue(StoredCode.serializer(), StoredCode(text)))

    // ---- codec ----

    @Test
    fun theTextIsAFencedCanonicalJson() {
        val text = renderDatabaseBlock(sampleConfig)
        assertEquals(
            "```hiki-database\n" +
                """{"views":{"${uuid(12)}":{"position":"a0","type":"local","view":{"columns":{"tags":{"position":"a0","width":140}},""" +
                """"footer":true,"footerCells":{"title":{"kind":"count","type":"preset"}},"name":"Class tests",""" +
                """"query":{"text":"pages(Assessment)\n  .where(\"school\" in it.tags())"}}}}}""" +
                "\n```",
            text,
        )
        assertEquals(sampleConfig, parseDatabaseBlock(text))
        assertEquals(text, renderDatabaseBlock(parseDatabaseBlock(text)!!), "canonical: equal configs give equal text")
        assertEquals("```hiki-database\n{}\n```", renderDatabaseBlock(DatabaseConfig()))
        assertTrue(BlockSyntax.of(text).isDatabase)
        assertTrue(!BlockSyntax.of("```kotlin\nval x = 1\n```").isDatabase)
    }

    @Test
    fun unreadableTextIsNotAConfig() {
        assertNull(parseDatabaseBlock("Hello"))
        assertNull(parseDatabaseBlock("```hiki-database\n{\"views\":{}, \"future\":1}\n```"), "unknown fields: an older client leaves it alone")
        assertNull(parseDatabaseBlock("```hiki-database\n{\"version\":2}\n```"))
        assertNull(parseDatabaseBlock("```hiki-database\n{}"), "unclosed")
        assertNull(parseDatabaseBlock("```hiki-databases\n{}\n```"))
        assertNull(parseDatabaseBlock("```hiki-database\n{\"height\":{\"type\":\"fixed\",\"px\":5}}\n```"), "out of range")
        assertTrue(isDatabaseBlockText("```hiki-database\nnot json\n```"))
        assertEquals(DatabaseConfig(), parseDatabaseBlock("```hiki-database\n{ }\n```"))
    }

    @Test
    fun fieldKeys() {
        val property = FieldRef.Property(LangFixture.book, listOf(LangFixture.review, LangFixture.deadlineDue), holder = listOf(LangFixture.review))
        for (field in listOf(FieldRef.Title, FieldRef.Tags, property, FieldRef.Property(LangFixture.book, listOf(LangFixture.bookDue)), FieldRef.Shared("text", "owner: who"))) {
            assertEquals(field, parseFieldKey(field.fieldKey), field.fieldKey)
        }
        assertEquals("p:${LangFixture.book}:${LangFixture.review}.${LangFixture.deadlineDue}@${LangFixture.review}", property.fieldKey)
        for (bad in listOf("", "titles", "p:x:y", "p:${LangFixture.book}:", "p:${LangFixture.book}:a.b", "s:text:", "s::x")) assertNull(parseFieldKey(bad), bad)
    }

    @Test
    fun goldenVariantsDecodeStrictly() {
        for ((change, json) in DatabaseGoldenJson.variants) {
            assertEquals(json, HikiJson.client.encodeToString(Change.serializer(), change))
            assertEquals(change, HikiJson.server.decodeFromString(Change.serializer(), json))
        }
    }

    // ---- apply and validation ----

    @Test
    fun eachFieldWritesTheCanonicalText() = runTest {
        val state = world()
        state.applyOrFail(fixtures.operation(width("tags", 200), query("pages(Book)"), set(DatabaseField.Height, fieldValue(BlockHeight.serializer(), BlockHeight.Fixed(300)))))
        state.applyOrFail(fixtures.operation(set(DatabaseField.View(slot, ViewField.FooterCell("title")), null), set(DatabaseField.View(slot, ViewField.Name), JsonPrimitive("Books"))))
        state.applyOrFail(fixtures.operation(set(DatabaseField.View(slot, ViewField.Kind), JsonPrimitive("board")), set(DatabaseField.View(slot, ViewField.RowMode), JsonPrimitive("perInstance"))))
        state.applyOrFail(fixtures.operation(set(DatabaseField.View(slot, ViewField.ShowIncomplete), JsonPrimitive(true)), set(DatabaseField.View(slot, ViewField.GroupHeader), fieldValue(GroupHeaderConfig.serializer(), GroupHeaderConfig.None))))
        val config = state.config()
        val view = (config.views.getValue(slot) as ViewSlot.Local).view
        assertEquals(BlockHeight.Fixed(300), config.height)
        assertEquals(ViewConfig("Books", ViewKind.Board, StoredCode("pages(Book)"), mapOf("tags" to ColumnConfig(FractionalIndex("a0"), 200)), RowMode.PerInstance, showIncomplete = true, footer = true, groupHeader = GroupHeaderConfig.None), view)
        assertEquals(renderDatabaseBlock(config), state.block(blockId)!!.text)
    }

    @Test
    fun malformedValuesAreRejected() = runTest {
        val state = world()
        suspend fun reason(change: Change): RejectionReason = assertIs<ApplyResult.Rejected>(applyOperation(state, fixtures.operation(change), ApplyContext.Local)).reason
        val bad = listOf(
            set(DatabaseField.View(slot, ViewField.Name), JsonPrimitive("")),
            set(DatabaseField.View(slot, ViewField.Name), JsonPrimitive("a\u0001b")),
            set(DatabaseField.View(slot, ViewField.Name), JsonPrimitive(3)),
            set(DatabaseField.View(slot, ViewField.Name), null),
            width("tags", 20),
            width("not a key", 140),
            set(DatabaseField.Height, fieldValue(BlockHeight.serializer(), BlockHeight.Fixed(99_999))),
            set(DatabaseField.Slot(ViewSlotId("nope")), fieldValue(ViewSlot.serializer(), ViewSlot.Local(position, view = sampleView))),
            query("x".repeat(DatabaseLimits.MAX_CODE_LENGTH + 1)),
            set(DatabaseField.View(slot, ViewField.Kind), JsonPrimitive("calendar")),
            set(DatabaseField.View(slot, ViewField.FooterCell("title")), fieldValue(FooterCell.serializer(), FooterCell.Custom("x".repeat(61), StoredCode("rows.count()")))),
        )
        for (change in bad) assertEquals(RejectionReason.Malformed, reason(change), change.toString())
        assertEquals(RejectionReason.NotFound, reason(Change.DatabaseSet(BlockId(uuid(99)), DatabaseField.Height, fieldValue(BlockHeight.serializer(), BlockHeight.All))))
    }

    @Test
    fun aNonDatabaseBlockOrAMissingSlotIsAnAcceptedNoOp() = runTest {
        val state = world()
        state.applyOrFail(fixtures.operation(Change.BlockEditText(blockId, "Just text now", 0)))
        val noOp = state.applyOrFail(fixtures.operation(width("tags", 200)))
        assertEquals(emptyList(), noOp.rowWrites)
        assertEquals(emptyList(), noOp.inverse)
        val fresh = world()
        val missing = fresh.applyOrFail(fixtures.operation(set(DatabaseField.View(otherSlot, ViewField.Name), JsonPrimitive("X")), set(DatabaseField.SlotDeleted(otherSlot), JsonPrimitive(true))))
        assertEquals(emptyList(), missing.rowWrites)
        val saved = world(DatabaseConfig(views = mapOf(slot to ViewSlot.Saved(position, savedViewId = SavedViewId(uuid(40))))))
        assertEquals(emptyList(), saved.applyOrFail(fixtures.operation(width("tags", 200))).rowWrites, "view fields of a saved slot: no-op")
        val same = world().applyOrFail(fixtures.operation(width("tags", 140)))
        assertEquals(emptyList(), same.rowWrites, "writing the value it has writes nothing")
    }

    @Test
    fun atMostThirtyTwoSlots() = runTest {
        val slots = (0 until DatabaseLimits.MAX_SLOTS).associate { ViewSlotId(uuid(100L + it)) to ViewSlot.Local(FractionalIndex.between(null, null), deleted = it > 0, view = sampleView) as ViewSlot }
        val state = world(DatabaseConfig(views = slots))
        val add = set(DatabaseField.Slot(ViewSlotId(uuid(500))), fieldValue(ViewSlot.serializer(), ViewSlot.Local(position, view = sampleView)))
        assertEquals(RejectionReason.Malformed, assertIs<ApplyResult.Rejected>(applyOperation(state, fixtures.operation(add), ApplyContext.Local)).reason)
        state.applyOrFail(fixtures.operation(set(DatabaseField.SlotDeleted(ViewSlotId(uuid(105))), JsonPrimitive(false))))
        assertEquals(2, liveSlots(state.config()).size, "a block with 32 slots can still revive one")
    }

    // ---- undo ----

    @Test
    fun undoSetsTheFieldBackAndChecksItIsStillOurs() = runTest {
        val state = world()
        val before = state.block(blockId)!!.text
        val applied = state.applyOrFail(fixtures.operation(width("tags", 200), set(DatabaseField.View(slot, ViewField.FooterCell("title")), null)))
        assertEquals(2, applied.inverse.size)
        assertIs<UndoPlan.Ready>(state.undo(applied, fixtures))
        assertEquals(before, state.block(blockId)!!.text)

        val again = state.applyOrFail(fixtures.operation(width("tags", 200)))
        state.applyOrFail(fixtures.operation(width("tags", 300)))
        val conflicted = assertIs<UndoPlan.Conflicted>(planUndo(again.inverse, state, force = false))
        assertEquals(ConflictAspect.View, conflicted.conflicts.single().aspect)
        assertIs<UndoPlan.Ready>(planUndo(again.inverse, state, force = true))
    }

    @Test
    fun undoingAnAddedViewRemovesItsSlotAndRemovingOneLeavesATombstone() = runTest {
        val state = world()
        val before = state.block(blockId)!!.text
        val added = state.applyOrFail(fixtures.operation(planAddView(blockId, state.config(), ViewKind.Board, slot, registry, otherSlot)))
        assertEquals(set(DatabaseField.Slot(otherSlot), null), added.inverse.single().change)
        assertIs<UndoPlan.Ready>(state.undo(added, fixtures))
        assertEquals(before, state.block(blockId)!!.text, "apply then undo is the identity")
        val removed = state.applyOrFail(fixtures.operation(planRemoveSlot(blockId, slot)))
        assertTrue(state.config().views.getValue(slot).deleted)
        assertIs<UndoPlan.Ready>(state.undo(removed, fixtures))
        assertEquals(before, state.block(blockId)!!.text)
    }

    @Test
    fun theRedoOfAnUndoAlreadyInPlacePutsOurValueBack() = runTest {
        val state = world()
        val applied = state.applyOrFail(fixtures.operation(width("tags", 200)))
        val undo = applied.inverse.single()
        val mirror = assertNotNull(alreadyInPlaceMirror(undo))
        assertEquals(width("tags", 200), mirror.change)
        val precondition = assertIs<UndoPrecondition.DatabaseFieldIs>(mirror.precondition)
        assertEquals(fieldValue(ColumnConfig.serializer(), ColumnConfig(FractionalIndex("a0"), 140)), precondition.value)
        // Another device already set it back: the undo is "already in place".
        state.applyOrFail(fixtures.operation(width("tags", 140)))
        val plan = assertIs<UndoPlan.Ready>(planUndo(applied.inverse, state, force = true))
        assertEquals(listOf(0), plan.alreadyInPlace)
    }

    // ---- sync ----

    @Test
    fun aConfirmedSetRecordsTheTextVersionSoStaleTextEditsGetACopy() = runTest {
        val state = world()
        val deviceA = DeviceId(uuid(0xA1))
        val deviceB = DeviceId(uuid(0xB1))
        state.applyOrFail(fixtures.operation(listOf(width("tags", 200)), deviceA), ApplyContext.confirmed(5, OperationFixtures.RECEIVED_AT))
        val block = state.block(blockId)!!
        assertEquals(1, block.textVersion, "row-local: one confirmed write of a block never confirmed before (A18)")
        assertEquals(deviceA, block.textDeviceId)
        assertTrue(detectTextConflict(block, Change.BlockEditText(blockId, "overwritten", baseTextVersion = 0), deviceB))
        val copies = conflictCopyChanges(state, block, "Anna") { BlockId(uuid(0xC0)) }
        assertEquals(2, copies.size, "a label paragraph and the verbatim fenced block")
        assertEquals("⚠ Conflict copy from Anna:", copies[0].text)
        assertEquals(block.text, copies[1].text)
        assertNotNull(parseDatabaseBlock(copies[1].text))
    }

    /** `DatabaseRaceTest` of D1.6: different fields both survive in either server order; the same field: later wins. */
    @Test
    fun perFieldMergesInBothServerOrders() = runTest {
        suspend fun race(first: Change, second: Change): DatabaseConfig {
            val state = world()
            state.applyOrFail(fixtures.operation(listOf(first), DeviceId(uuid(0xA1))), ApplyContext.confirmed(5, OperationFixtures.RECEIVED_AT))
            state.applyOrFail(fixtures.operation(listOf(second), DeviceId(uuid(0xB1))), ApplyContext.confirmed(6, OperationFixtures.RECEIVED_AT))
            return state.config()
        }
        val widthChange = width("tags", 200)
        val filterChange = query("pages(Assessment).where(it.grade > 2)")
        val one = race(widthChange, filterChange)
        assertEquals(one, race(filterChange, widthChange))
        val view = (one.views.getValue(slot) as ViewSlot.Local).view
        assertEquals(200, view.columns.getValue("tags").width)
        assertEquals("pages(Assessment).where(it.grade > 2)", view.query.text)

        val remove = planRemoveSlot(blockId, slot)
        val rename = set(DatabaseField.View(slot, ViewField.Name), JsonPrimitive("Renamed"))
        val removedThenEdited = race(remove, rename)
        assertEquals(removedThenEdited, race(rename, remove))
        assertTrue(removedThenEdited.views.getValue(slot).deleted)
        assertEquals("Renamed", (removedThenEdited.views.getValue(slot) as ViewSlot.Local).view.name, "the edit lands on the tombstone")

        val config = world().config()
        val addA = planAddView(blockId, config, ViewKind.Table, null, registry, otherSlot).single()
        val addB = planAddView(blockId, config, ViewKind.Board, null, registry, ViewSlotId(uuid(14))).single()
        assertEquals(3, liveSlots(race(addA, addB)).size, "two adds add two slots")

        val later = race(width("tags", 200), width("tags", 300))
        assertEquals(300, (later.views.getValue(slot) as ViewSlot.Local).view.columns.getValue("tags").width)
    }

    // ---- planners ----

    @Test
    fun newBlocksAndViews() = runTest {
        val create = newDatabaseBlock(blockId, pageId, position, emptyList(), registry, slot)
        val empty = assertNotNull(parseDatabaseBlock(create.text))
        val view = (empty.views.getValue(slot) as ViewSlot.Local).view
        assertEquals(ViewConfig("Table"), view, "G1: one empty table view, no sources yet")
        val withSources = (parseDatabaseBlock(newDatabaseBlock(blockId, pageId, position, listOf(LangFixture.assessment), registry, slot).text)!!.views.getValue(slot) as ViewSlot.Local).view
        assertEquals("pages(Assessment)", withSources.query.text)

        val state = world()
        state.applyOrFail(fixtures.operation(planAddView(blockId, state.config(), ViewKind.Table, slot, registry, otherSlot)))
        val copy = (state.config().views.getValue(otherSlot) as ViewSlot.Local).view
        assertEquals("Table", copy.name)
        assertEquals(sampleView.query, copy.query, "based on the current view")
        state.applyOrFail(fixtures.operation(planDuplicateView(blockId, state.config(), slot, ViewSlotId(uuid(14)))))
        assertEquals(listOf("Class tests", "Table", "Class tests (copy)"), liveSlots(state.config()).map { (it.second as ViewSlot.Local).view.name })
        state.applyOrFail(fixtures.operation(planMoveSlot(blockId, ViewSlotId(uuid(14)), FractionalIndex.between(null, FractionalIndex("a0")))))
        assertEquals(ViewSlotId(uuid(14)), liveSlots(state.config()).first().first)
        state.applyOrFail(fixtures.operation(planRemoveSlot(blockId, slot), planSetHeight(blockId, BlockHeight.All)))
        assertEquals(2, liveSlots(state.config()).size)
        assertEquals(BlockHeight.All, state.config().height)
        assertEquals("Table 2", defaultViewName(ViewKind.Table, listOf("Table")))
    }

    @Test
    fun diffWritesOnlyTheFieldsThatDiffer() = runTest {
        val edited = sampleView.copy(
            name = "Tests",
            columns = mapOf("title" to ColumnConfig(FractionalIndex("a1"), 200)),
            footerCells = sampleView.footerCells + ("tags" to FooterCell.Preset(AggregateKind.CountEmpty)),
        )
        val changes = diffViewConfig(blockId, slot, sampleView, edited)
        assertEquals(
            listOf(
                set(DatabaseField.View(slot, ViewField.Name), JsonPrimitive("Tests")),
                set(DatabaseField.View(slot, ViewField.Column("tags")), null),
                set(DatabaseField.View(slot, ViewField.Column("title")), fieldValue(ColumnConfig.serializer(), ColumnConfig(FractionalIndex("a1"), 200))),
                set(DatabaseField.View(slot, ViewField.FooterCell("tags")), fieldValue(FooterCell.serializer(), FooterCell.Preset(AggregateKind.CountEmpty))),
            ),
            changes,
        )
        val state = world()
        // Another device changed the query meanwhile: Done keeps it.
        state.applyOrFail(fixtures.operation(query("pages(Book)")))
        state.applyOrFail(fixtures.operation(changes))
        assertEquals(edited.copy(query = StoredCode("pages(Book)")), (state.config().views.getValue(slot) as ViewSlot.Local).view)
        assertEquals(emptyList(), diffViewConfig(blockId, slot, sampleView, sampleView))
    }

    @Test
    fun renamesRewriteQueriesAndFooterFormulas() = runTest {
        val view = sampleView.copy(
            query = StoredCode("pages(Assessment) // tests\n  .where(it.grade > 2)"),
            footerCells = mapOf("title" to FooterCell.Custom("Average", StoredCode("rows.avg(it.grade)")), "tags" to FooterCell.Preset(AggregateKind.Count)),
        )
        val config = DatabaseConfig(views = mapOf(slot to ViewSlot.Local(position, view = view), otherSlot to ViewSlot.Local(position, deleted = true, view = view.copy(query = StoredCode("pages(Assessment).where(it.nope)"), footerCells = emptyMap()))))
        val state = world(config)
        val plan = planFormulaRewrites(listOf(DatabaseBlockSource(blockId, state.block(blockId)!!.text, setOf(LangFixture.subject))), registry, listOf(SchemaRename.PropertyRenamed(LangFixture.grade, "mark")))
        assertEquals(2, plan.changes.size)
        assertEquals(listOf(SkippedRewrite(blockId, otherSlot, DatabaseField.View(otherSlot, ViewField.Query), "the query has an error")), plan.skipped)
        state.applyOrFail(fixtures.operation(plan.changes))
        val rewritten = (state.config().views.getValue(slot) as ViewSlot.Local).view
        assertEquals("pages(Assessment) // tests\n  .where(it.mark > 2)", rewritten.query.text)
        assertEquals(FooterCell.Custom("Average", StoredCode("rows.avg(it.mark)")), rewritten.footerCells["title"])
        assertEquals(FormulaRewritePlan(emptyList(), emptyList()), planFormulaRewrites(emptyList(), registry, emptyList()))
    }

    @Test
    fun searchSeesViewNamesNotJson() {
        assertEquals("Class tests", TextSearch.searchableBlockText(renderDatabaseBlock(sampleConfig)))
        assertEquals("", TextSearch.searchableBlockText("```hiki-database\nnot json\n```"))
    }

    @Test
    fun valuesEncodeCanonically() {
        assertEquals(JsonPrimitive("x"), fieldValue(String.serializer(), "x"))
        assertEquals("""{"position":"a0","width":140}""", fieldValue(ColumnConfig.serializer(), ColumnConfig(FractionalIndex("a0"), 140)).toString())
        assertEquals("""{"type":"fit"}""", fieldValue(BlockHeight.serializer(), BlockHeight.Fit).toString())
    }
}
