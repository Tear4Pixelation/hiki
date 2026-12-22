package io.hiki.core.databases

import io.hiki.core.lang.LangFixture
import io.hiki.core.lang.SchemaRename
import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import io.hiki.core.model.PageId
import io.hiki.core.model.SavedView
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
import io.hiki.core.operations.planUndo
import io.hiki.core.operations.primaryEntity
import io.hiki.core.operations.undo
import io.hiki.core.model.EntityKind
import io.hiki.core.ordering.FractionalIndex
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** D11: the saved-view row kind, its four change kinds, planners, reads and races (D11.6). */
class SavedViewTest {
    private val fixtures = OperationFixtures()
    private val physics = PageId(uuid(1))
    private val maths = PageId(uuid(2))
    private val blockId = BlockId(uuid(3))
    private val mathsBlock = BlockId(uuid(4))
    private val slot = ViewSlotId(uuid(12))
    private val otherSlot = ViewSlotId(uuid(13))
    private val savedId = SavedViewId(uuid(14))
    private val otherSaved = SavedViewId(uuid(15))
    private val registry = LangFixture.registry
    private val position = FractionalIndex.between(null, null)

    private val sampleView = ViewConfig(
        name = "Class tests",
        query = StoredCode("pages(Assessment)\n  .where(\"school\" in it.tags() && this.subjectTag in it.tags())"),
        columns = mapOf("tags" to ColumnConfig(FractionalIndex("a0"), 140)),
        footer = true,
        footerCells = mapOf("title" to FooterCell.Preset(AggregateKind.Count)),
    )
    private val localConfig = DatabaseConfig(views = mapOf(slot to ViewSlot.Local(FractionalIndex("a0"), view = sampleView)))

    private suspend fun world(config: DatabaseConfig = localConfig): InMemoryStateView {
        val state = InMemoryStateView()
        state.applyOrFail(
            fixtures.operation(
                Change.PageCreate(physics, null, position, "Physics"),
                Change.BlockCreate(blockId, physics, position, renderDatabaseBlock(config)),
            ),
        )
        return state
    }

    private suspend fun InMemoryStateView.config(): DatabaseConfig = assertNotNull(parseDatabaseBlock(block(blockId)!!.text))
    private suspend fun InMemoryStateView.saved(id: SavedViewId = savedId): ViewConfig = assertNotNull(savedView(id)?.view)

    private suspend fun InMemoryStateView.reject(vararg changes: Change): RejectionReason =
        assertIs<ApplyResult.Rejected>(applyOperation(this, fixtures.operation(changes.toList()), ApplyContext.Local)).reason

    private fun set(field: ViewField, value: JsonElement?, id: SavedViewId = savedId) = Change.SavedViewSet(id, field, value)
    private fun width(key: FieldKey, width: Int) = set(ViewField.Column(key), fieldValue(ColumnConfig.serializer(), ColumnConfig(FractionalIndex("a0"), width)))

    private suspend fun savedWorld(): InMemoryStateView = world().also { it.applyOrFail(fixtures.operation(planCreateSavedView(savedId, sampleView))) }

    // ---- codec ----

    @Test
    fun theConfigIsCanonicalJsonOfTheView() {
        val text = renderSavedViewConfig(sampleView)
        assertEquals(
            """{"columns":{"tags":{"position":"a0","width":140}},"footer":true,"footerCells":{"title":{"kind":"count","type":"preset"}},""" +
                """"name":"Class tests","query":{"text":"pages(Assessment)\n  .where(\"school\" in it.tags() && this.subjectTag in it.tags())"}}""",
            text,
        )
        assertEquals(sampleView, parseSavedViewConfig(text))
        assertEquals(text, renderSavedViewConfig(parseSavedViewConfig(text)!!))
        assertEquals(text, savedViewValue(sampleView).toString())
    }

    @Test
    fun aNewerConfigIsUnreadableButKeepsItsName() {
        val newer = """{"future":1,"name":"Due soon"}"""
        assertNull(parseSavedViewConfig(newer))
        assertEquals("Due soon", savedViewName(newer))
        assertNull(parseSavedViewConfig("""{"name":""}"""), "an invalid view")
        assertNull(savedViewName("not json"))
        assertNull(SavedView(savedId, newer).view)
    }

    @Test
    fun goldenVariantsDecodeStrictly() {
        for ((change, json) in DatabaseGoldenJson.savedViewVariants) {
            assertEquals(json, HikiJson.client.encodeToString(Change.serializer(), change))
            assertEquals(change, HikiJson.server.decodeFromString(Change.serializer(), json))
        }
        assertEquals(EntityKind.SavedView to savedId.value, Change.SavedViewSet(savedId, ViewField.Name, JsonPrimitive("x")).primaryEntity())
    }

    // ---- apply and validation ----

    @Test
    fun createWritesTheCanonicalRow() = runTest {
        val state = savedWorld()
        val row = assertNotNull(state.savedView(savedId))
        assertEquals(SavedView(savedId, renderSavedViewConfig(sampleView)), row)
        assertEquals(sampleView, row.view)
        assertEquals(RejectionReason.AlreadyExists, state.reject(planCreateSavedView(savedId, sampleView)))
    }

    @Test
    fun malformedChangesAreRejected() = runTest {
        val state = savedWorld()
        assertEquals(RejectionReason.Malformed, state.reject(planCreateSavedView(SavedViewId("nope"), sampleView)))
        assertEquals(RejectionReason.Malformed, state.reject(planCreateSavedView(otherSaved, sampleView.copy(name = ""))))
        assertEquals(RejectionReason.Malformed, state.reject(Change.SavedViewCreate(otherSaved, JsonPrimitive("x"))))
        assertEquals(
            RejectionReason.Malformed,
            state.reject(Change.SavedViewCreate(otherSaved, kotlinx.serialization.json.Json.parseToJsonElement("""{"name":"X","future":1}"""))),
            "strict: unknown fields",
        )
        assertEquals(RejectionReason.Malformed, state.reject(set(ViewField.Name, null)), "only map entries may be null")
        assertEquals(RejectionReason.Malformed, state.reject(set(ViewField.Name, JsonPrimitive(""))))
        assertEquals(RejectionReason.Malformed, state.reject(width("tags", 5)))
        assertEquals(RejectionReason.Malformed, state.reject(set(ViewField.Column("nope:"), null)))
        assertEquals(RejectionReason.NotFound, state.reject(set(ViewField.Name, JsonPrimitive("X"), otherSaved)))
        assertEquals(RejectionReason.NotFound, state.reject(Change.SavedViewDelete(otherSaved)))
        assertEquals(RejectionReason.NotFound, state.reject(Change.SavedViewRestore(otherSaved)))
    }

    @Test
    fun eachFieldWritesTheView() = runTest {
        val state = savedWorld()
        state.applyOrFail(
            fixtures.operation(
                planRenameSavedView(savedId, "  Tests  "),
                width("tags", 200),
                set(ViewField.FooterCell("title"), null),
                set(ViewField.Kind, fieldValue(ViewKind.serializer(), ViewKind.Board)),
                set(ViewField.ShowIncomplete, JsonPrimitive(true)),
            ),
        )
        assertEquals(
            sampleView.copy(
                name = "Tests",
                kind = ViewKind.Board,
                columns = mapOf("tags" to ColumnConfig(FractionalIndex("a0"), 200)),
                footerCells = emptyMap(),
                showIncomplete = true,
            ),
            state.saved(),
        )
        // A set that changes nothing writes nothing.
        val same = applyOperation(state, fixtures.operation(width("tags", 200)), ApplyContext.Local)
        assertEquals(emptyList(), assertIs<ApplyResult.Applied>(same).rowWrites)
    }

    @Test
    fun anUnreadableConfigTakesSetsAsNoOpsAndKeepsItsText() = runTest {
        val newer = SavedView(savedId, """{"future":1,"name":"Due soon"}""")
        val state = InMemoryStateView(propertyRows = listOf(newer))
        val applied = state.applyOrFail(fixtures.operation(set(ViewField.Name, JsonPrimitive("Other"))))
        assertEquals(emptyList(), applied.rowWrites)
        assertEquals(emptyList(), applied.inverse)
        assertEquals(newer, state.savedView(savedId))
        state.applyOrFail(fixtures.operation(planDeleteSavedView(savedId)))
        assertEquals(newer.copy(deleted = true), state.savedView(savedId), "delete still works")
    }

    @Test
    fun editsLandOnADeletedSavedView() = runTest {
        val state = savedWorld()
        state.applyOrFail(fixtures.operation(planDeleteSavedView(savedId)))
        state.applyOrFail(fixtures.operation(width("tags", 300)))
        assertTrue(state.savedView(savedId)!!.deleted)
        state.applyOrFail(fixtures.operation(planRestoreSavedView(savedId)))
        assertEquals(300, state.saved().columns.getValue("tags").width)
    }

    // ---- undo ----

    @Test
    fun undoOfEachKind() = runTest {
        val state = world()
        val created = state.applyOrFail(fixtures.operation(planCreateSavedView(savedId, sampleView)))
        assertEquals(Change.SavedViewDelete(savedId), created.inverse.single().change)
        assertIs<UndoPlan.Ready>(state.undo(created, fixtures))
        assertTrue(state.savedView(savedId)!!.deleted, "undoing a create leaves a tombstone, like type.create")

        state.applyOrFail(fixtures.operation(planRestoreSavedView(savedId)))
        val edited = state.applyOrFail(fixtures.operation(width("tags", 200), set(ViewField.FooterCell("title"), null)))
        assertEquals(2, edited.inverse.size)
        assertIs<UndoPlan.Ready>(state.undo(edited, fixtures))
        assertEquals(sampleView, state.saved())

        val deleted = state.applyOrFail(fixtures.operation(planDeleteSavedView(savedId)))
        assertEquals(UndoPrecondition.SavedViewDeletedIs(savedId, deleted = true), deleted.inverse.single().precondition)
        assertIs<UndoPlan.Ready>(state.undo(deleted, fixtures))
        assertFalse(state.savedView(savedId)!!.deleted)
        assertEquals(emptyList(), state.applyOrFail(fixtures.operation(planRestoreSavedView(savedId))).inverse, "already live: nothing to undo")
    }

    @Test
    fun undoChecksTheFieldIsStillOursAndMirrors() = runTest {
        val state = savedWorld()
        val applied = state.applyOrFail(fixtures.operation(width("tags", 200)))
        state.applyOrFail(fixtures.operation(listOf(width("tags", 300)), DeviceId(uuid(0xB1))))
        val conflicted = assertIs<UndoPlan.Conflicted>(planUndo(applied.inverse, state, force = false))
        assertEquals(ConflictAspect.View, conflicted.conflicts.single().aspect)
        assertEquals(EntityKind.SavedView, conflicted.conflicts.single().entityKind)
        assertIs<UndoPlan.Ready>(planUndo(applied.inverse, state, force = true))

        val mirror = assertNotNull(alreadyInPlaceMirror(applied.inverse.single()))
        assertEquals(width("tags", 200), mirror.change)
        // Another device already set it back: "already in place".
        state.applyOrFail(fixtures.operation(width("tags", 140)))
        assertEquals(listOf(0), assertIs<UndoPlan.Ready>(planUndo(applied.inverse, state, force = true)).alreadyInPlace)

        val deleted = state.applyOrFail(fixtures.operation(planDeleteSavedView(savedId)))
        assertEquals(Change.SavedViewDelete(savedId), alreadyInPlaceMirror(deleted.inverse.single())?.change)
    }

    // ---- planners ----

    @Test
    fun saveAsReusableViewTurnsTheSlotIntoASavedOneInOneStep() = runTest {
        val state = world()
        val before = state.block(blockId)!!.text
        val changes = planSaveAsReusableView(blockId, state.config(), slot, savedId, " Class tests ")
        assertEquals(2, changes.size)
        val applied = state.applyOrFail(fixtures.operation(changes))
        assertEquals(ViewSlot.Saved(FractionalIndex("a0"), savedViewId = savedId), state.config().views.getValue(slot))
        assertEquals(sampleView, state.saved())
        assertTrue(isSavedViewInBlock(state.config(), savedId))
        assertIs<UndoPlan.Ready>(state.undo(applied, fixtures))
        assertEquals(before, state.block(blockId)!!.text, "undo brings the local view back")
        assertTrue(state.savedView(savedId)!!.deleted)

        assertEquals(emptyList(), planSaveAsReusableView(blockId, state.config(), slot, otherSaved, "  "), "empty name refused")
        assertEquals(emptyList(), planSaveAsReusableView(blockId, state.config(), otherSlot, otherSaved, "X"), "not a local slot")
    }

    @Test
    fun insertRemoveAndDuplicate() = runTest {
        val state = savedWorld()
        assertFalse(isSavedViewInBlock(state.config(), savedId))
        val inserted = state.applyOrFail(fixtures.operation(planInsertSavedView(blockId, state.config(), savedId, otherSlot)))
        assertEquals(listOf(slot, otherSlot), liveSlots(state.config()).map { it.first })
        assertEquals(setOf(savedId), savedViewRefs(state.config()))
        assertIs<UndoPlan.Ready>(state.undo(inserted, fixtures))
        assertNull(state.config().views[otherSlot])

        state.applyOrFail(fixtures.operation(planInsertSavedView(blockId, state.config(), savedId, otherSlot)))
        state.applyOrFail(fixtures.operation(planRemoveSlot(blockId, otherSlot)))
        assertEquals(emptySet(), savedViewRefs(state.config()), "removed from this page")
        assertFalse(state.savedView(savedId)!!.deleted, "it stays saved")

        val copySlot = ViewSlotId(uuid(16))
        val saved = state.saved()
        state.applyOrFail(fixtures.operation(planDuplicateView(blockId, state.config(), otherSlot, copySlot, saved)))
        assertEquals(saved.copy(name = "Class tests (copy)"), (state.config().views.getValue(copySlot) as ViewSlot.Local).view)
    }

    @Test
    fun editingWritesOnlyTheFieldsThatDiffer() = runTest {
        val state = savedWorld()
        val edited = sampleView.copy(name = "Tests", columns = emptyMap(), rowMode = RowMode.PerInstance)
        val changes = planEditSavedView(savedId, sampleView, edited)
        assertEquals(
            listOf(
                set(ViewField.Name, JsonPrimitive("Tests")),
                set(ViewField.RowMode, fieldValue(RowMode.serializer(), RowMode.PerInstance)),
                set(ViewField.Column("tags"), null),
            ),
            changes,
        )
        // Another device changed the query meanwhile: it survives the dialog's Done.
        state.applyOrFail(fixtures.operation(set(ViewField.Query, fieldValue(StoredCode.serializer(), StoredCode("pages(Book)")))))
        state.applyOrFail(fixtures.operation(changes))
        assertEquals(edited.copy(query = StoredCode("pages(Book)")), state.saved())
        assertEquals(emptyList(), planEditSavedView(savedId, sampleView, sampleView))
    }

    @Test
    fun theSettingsDiffFollowsTheSlotsTarget() {
        // G27: a saved slot's Done goes to the saved view, a local slot's to the block.
        val edited = sampleView.copy(name = "Tests")
        val slotId = ViewSlotId(PageId.generate().value)
        val savedTarget = viewTarget(blockId, slotId, ViewSlot.Saved(FractionalIndex("a0"), savedViewId = savedId))
        assertEquals(ViewTarget.Saved(savedId), savedTarget)
        assertEquals(planEditSavedView(savedId, sampleView, edited), diffViewConfig(sampleView, edited, savedTarget))
        val localTarget = viewTarget(blockId, slotId, ViewSlot.Local(FractionalIndex("a0"), view = sampleView))
        assertEquals(diffViewConfig(blockId, slotId, sampleView, edited), diffViewConfig(sampleView, edited, localTarget))
    }

    // ---- reads: what a block shows, where a view is used ----

    @Test
    fun slotsResolveToTheSavedViewOrAPlaceholder() = runTest {
        val newer = SavedView(otherSaved, """{"future":1,"name":"Due soon"}""")
        val missing = SavedViewId(uuid(17))
        val config = DatabaseConfig(
            views = mapOf(
                slot to ViewSlot.Local(FractionalIndex("a0"), view = sampleView),
                otherSlot to ViewSlot.Saved(FractionalIndex("a1"), savedViewId = savedId),
                ViewSlotId(uuid(18)) to ViewSlot.Saved(FractionalIndex("a2"), savedViewId = otherSaved),
                ViewSlotId(uuid(19)) to ViewSlot.Saved(FractionalIndex("a3"), savedViewId = missing),
                ViewSlotId(uuid(20)) to ViewSlot.Saved(FractionalIndex("a4"), deleted = true, savedViewId = missing),
            ),
        )
        val live = SavedView(savedId, renderSavedViewConfig(sampleView))
        val resolved = resolveSlots(config, mapOf(savedId to live, otherSaved to newer))
        assertEquals(4, resolved.size, "tombstoned slots left out")
        assertEquals(listOf(null, SavedViewState.Live(sampleView), SavedViewState.Unreadable("Due soon"), SavedViewState.Missing), resolved.map { it.saved })
        assertEquals(listOf(sampleView, sampleView, null, null), resolved.map { it.view })

        val deleted = resolveSlots(config, mapOf(savedId to live.copy(deleted = true)))[1]
        assertEquals(SavedViewState.Deleted("Class tests"), deleted.saved, "Saved view “Class tests” was deleted")
        assertNull(deleted.view)
        assertEquals(SavedViewState.Deleted("Due soon"), savedViewState(newer.copy(deleted = true)))
    }

    @Test
    fun usesCountLiveSlotsOnVisiblePagesOnly() = runTest {
        val state = savedWorld()
        state.applyOrFail(fixtures.operation(planCreateSavedView(otherSaved, sampleView.copy(name = "Archive"))))
        state.applyOrFail(fixtures.operation(planInsertSavedView(blockId, state.config(), savedId, otherSlot)))
        val trashed = PageId(uuid(30))
        val child = PageId(uuid(31))
        val usedTwice = DatabaseConfig(
            views = mapOf(
                ViewSlotId(uuid(21)) to ViewSlot.Saved(FractionalIndex("a0"), savedViewId = savedId),
                ViewSlotId(uuid(22)) to ViewSlot.Saved(FractionalIndex("a1"), deleted = true, savedViewId = otherSaved),
            ),
        )
        state.applyOrFail(
            fixtures.operation(
                Change.PageCreate(maths, null, FractionalIndex("a1"), "maths"),
                Change.BlockCreate(mathsBlock, maths, position, renderDatabaseBlock(usedTwice)),
                Change.BlockCreate(BlockId(uuid(5)), maths, FractionalIndex("a1"), renderDatabaseBlock(usedTwice)),
                Change.PageCreate(trashed, null, FractionalIndex("a2"), "Old"),
                Change.PageCreate(child, trashed, FractionalIndex("a0"), "Under old"),
                Change.BlockCreate(BlockId(uuid(6)), trashed, position, renderDatabaseBlock(usedTwice)),
                Change.BlockCreate(BlockId(uuid(7)), child, position, renderDatabaseBlock(usedTwice)),
                Change.BlockCreate(BlockId(uuid(8)), maths, FractionalIndex("a2"), renderDatabaseBlock(usedTwice)),
                Change.BlockDelete(BlockId(uuid(8))),
                Change.PageDelete(trashed),
            ),
        )
        val uses = collectSavedViewUses(state.allBlocks, state.allPages.associateBy { it.id })
        assertEquals(
            listOf(
                SavedViewUse(mathsBlock, maths, "maths"),
                SavedViewUse(BlockId(uuid(5)), maths, "maths"),
                SavedViewUse(blockId, physics, "Physics"),
            ),
            uses.getValue(savedId),
            "by title ignoring case; trashed pages, pages under them, deleted blocks and tombstoned slots left out",
        )
        assertNull(uses[otherSaved])

        state.applyOrFail(fixtures.operation(planDeleteSavedView(otherSaved)))
        val summaries = summarizeSavedViews(state.allSavedViews, uses)
        assertEquals(listOf("Class tests"), summaries.map { it.name })
        assertEquals(2, summaries.single().pageCount, "Used on 2 pages")
        assertEquals(listOf(maths, physics), summaries.single().pages.map { it.pageId })
        val all = summarizeSavedViews(state.allSavedViews, uses, includeDeleted = true)
        assertEquals(listOf("Archive" to true, "Class tests" to false), all.map { it.name to it.deleted })
        assertEquals(0, all.first().pageCount)
    }

    @Test
    fun searchFindsLiveSavedViewsByName() {
        fun summary(id: Long, name: String, deleted: Boolean = false) =
            SavedViewSummary(SavedViewId(uuid(id)), name, ViewKind.Table, deleted, readable = true, uses = emptyList())
        val summaries = listOf(summary(40, "Class tests"), summary(41, "Tests due"), summary(42, "Old tests", deleted = true), summary(43, "Board"))
        assertEquals(listOf("Tests due", "Class tests"), searchSavedViews(summaries, " TEST ").map { it.name })
        assertEquals(emptyList(), searchSavedViews(summaries, " "))
        assertEquals(listOf("Tests due"), searchSavedViews(summaries, "test", limit = 1).map { it.name })
    }

    // ---- renames (D12) ----

    @Test
    fun renamesRewriteSavedViewsToo() = runTest {
        val view = sampleView.copy(
            query = StoredCode("pages(Assessment) // mine\n  .where(it.grade > 2 && this.subjectTag in it.tags())"),
            footerCells = mapOf("title" to FooterCell.Custom("Average", StoredCode("rows.avg(it.grade)"))),
        )
        val rows = listOf(
            SavedView(savedId, renderSavedViewConfig(view)),
            SavedView(otherSaved, renderSavedViewConfig(view.copy(query = StoredCode("pages(Assessment).where(it.nope)"), footerCells = emptyMap())), deleted = true),
            SavedView(SavedViewId(uuid(17)), """{"future":1,"name":"X"}"""),
        )
        val renames = listOf(SchemaRename.PropertyRenamed(LangFixture.grade, "mark"), SchemaRename.PropertyRenamed(LangFixture.subjectTag, "tag"))
        val plan = planSavedViewFormulaRewrites(rows, registry, renames)
        assertEquals(listOf(SkippedSite(SavedViewFormulaTarget.Query(otherSaved), "the formula has an error")), plan.skipped)
        val state = InMemoryStateView(propertyRows = rows)
        state.applyOrFail(fixtures.operation(plan.changes))
        val rewritten = state.saved()
        assertEquals("pages(Assessment) // mine\n  .where(it.mark > 2 && this.tag in it.tags())", rewritten.query.text)
        assertEquals(FooterCell.Custom("Average", StoredCode("rows.avg(it.mark)")), rewritten.footerCells["title"])
        assertEquals(SiteRewritePlan(emptyList(), emptyList()), planSavedViewFormulaRewrites(rows, registry, emptyList()))
        // G23: a rewrite is a compare-and-set; an edit that landed first is kept (the follow-up re-applies the rename).
        val edited = InMemoryStateView(propertyRows = rows)
        edited.applyOrFail(fixtures.operation(set(ViewField.Query, fieldValue(StoredCode.serializer(), StoredCode("pages(Assessment).where(it.grade > 3)")))))
        edited.applyOrFail(fixtures.operation(plan.changes))
        assertEquals("pages(Assessment).where(it.grade > 3)", edited.saved().query.text)
        assertEquals(FooterCell.Custom("Average", StoredCode("rows.avg(it.mark)")), edited.saved().footerCells["title"])
    }

    // ---- races (D11.5), both server orders ----

    private suspend fun race(first: Change, second: Change): InMemoryStateView {
        val state = savedWorld()
        state.applyOrFail(fixtures.operation(listOf(first), DeviceId(uuid(0xA1))), ApplyContext.confirmed(5, OperationFixtures.RECEIVED_AT))
        state.applyOrFail(fixtures.operation(listOf(second), DeviceId(uuid(0xB1))), ApplyContext.confirmed(6, OperationFixtures.RECEIVED_AT))
        return state
    }

    @Test
    fun differentFieldsBothSurviveTheSameFieldLaterWins() = runTest {
        val widthChange = width("tags", 200)
        val queryChange = set(ViewField.Query, fieldValue(StoredCode.serializer(), StoredCode("pages(Book)")))
        val expected = sampleView.copy(query = StoredCode("pages(Book)"), columns = mapOf("tags" to ColumnConfig(FractionalIndex("a0"), 200)))
        assertEquals(expected, race(widthChange, queryChange).saved())
        assertEquals(expected, race(queryChange, widthChange).saved())
        assertEquals(300, race(width("tags", 200), width("tags", 300)).saved().columns.getValue("tags").width)
    }

    @Test
    fun deleteVersusEditAndDeleteVersusUse() = runTest {
        val delete = planDeleteSavedView(savedId)
        val edit = width("tags", 200)
        for ((first, second) in listOf(delete to edit, edit to delete)) {
            val state = race(first, second)
            val row = state.savedView(savedId)!!
            assertTrue(row.deleted)
            assertEquals(200, row.view!!.columns.getValue("tags").width, "the edit lands on the tombstone")
        }
        // Device B inserts the saved view into a block while device A deletes it: the block shows the placeholder.
        val state = savedWorld()
        val insert = planInsertSavedView(blockId, state.config(), savedId, otherSlot)
        for ((first, second) in listOf(delete to insert, insert to delete)) {
            val raced = race(first, second)
            val resolved = resolveSlots(raced.config(), raced.allSavedViews.associateBy { it.id })
            assertEquals(SavedViewState.Deleted("Class tests"), resolved.single { it.slotId == otherSlot }.saved)
        }
    }
}
