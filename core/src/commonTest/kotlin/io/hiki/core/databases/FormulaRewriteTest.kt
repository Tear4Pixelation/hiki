package io.hiki.core.databases

import io.hiki.core.lang.LangFixture
import io.hiki.core.lang.LangFixture.uuid
import io.hiki.core.lang.SchemaRename
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.model.ValueType
import io.hiki.core.operations.ApplyResult
import io.hiki.core.operations.Change
import io.hiki.core.operations.DatabaseGoldenJson
import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.InMemoryStateView
import io.hiki.core.operations.OperationFixtures
import io.hiki.core.operations.RejectionReason
import io.hiki.core.operations.RowWrite
import io.hiki.core.operations.UndoPlan
import io.hiki.core.operations.UndoPrecondition
import io.hiki.core.operations.alreadyInPlaceMirror
import io.hiki.core.operations.applyOperation
import io.hiki.core.operations.applyOrFail
import io.hiki.core.operations.ApplyContext
import io.hiki.core.operations.planUndo
import io.hiki.core.operations.undo
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.properties.TypeRegistry
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * G23 (decided 2026-11-15: "the rename is re-applied to the edited text"): `formula.rewrite` is a compare-and-set,
 * a rename never overwrites a concurrent formula edit, the follow-up re-applies the rename, and every device converges.
 */
class FormulaRewriteTest {
    private val fixtures = OperationFixtures()
    private val pageId = PageId(uuid(1))
    private val blockId = BlockId(uuid(3))
    private val textBlockId = BlockId(uuid(4))
    private val slot = ViewSlotId(uuid(12))
    private val position = FractionalIndex("a0")
    private val grade = LangFixture.grade
    private val assessment = LangFixture.assessment

    private val query = "pages(Assessment).where(it.grade < 3)"
    private val footer = "rows.avg(it.grade)"
    private val inline = " pages(Assessment).avg(it.grade) "
    private val text = "Mean {=$inline} and again {=$inline}, **bold**"

    private fun config(queryText: String = query) = DatabaseConfig(
        views = mapOf(
            slot to ViewSlot.Local(position, view = ViewConfig(name = "Table", query = StoredCode(queryText), footerCells = mapOf("title" to FooterCell.Custom("Mean", StoredCode(footer))))),
        ),
    )

    private suspend fun world(): InMemoryStateView {
        val state = InMemoryStateView()
        state.applyOrFail(
            fixtures.operation(
                Change.TypeCreate(assessment, "Assessment"),
                Change.PropertyCreate(grade, assessment, "grade", ValueType.Number, position = position),
                Change.PageCreate(pageId, null, position, "Physics"),
                Change.BlockCreate(blockId, pageId, position, renderDatabaseBlock(config())),
                Change.BlockCreate(textBlockId, pageId, FractionalIndex("a1"), text),
            ),
        )
        return state
    }

    private fun registryOf(state: InMemoryStateView): TypeRegistry =
        state.snapshot().let { TypeRegistry(it.types.values.toList(), it.properties.values.toList()) }

    private suspend fun InMemoryStateView.queryText(): String =
        (parseDatabaseBlock(block(blockId)!!.text)!!.views.getValue(slot) as ViewSlot.Local).view.query.text

    private suspend fun InMemoryStateView.footerText(): String =
        ((parseDatabaseBlock(block(blockId)!!.text)!!.views.getValue(slot) as ViewSlot.Local).view.footerCells.getValue("title") as FooterCell.Custom).formula.text

    private val queryTarget = BlockFormulaTarget.ViewQuery(blockId, slot)
    private val inlineTarget = BlockFormulaTarget.Inline(textBlockId)

    // ---- The compare-and-set ----

    @Test
    fun aRewriteAppliesOnlyToTheTextItWasPlannedFrom() = runTest {
        val state = world()
        state.applyOrFail(fixtures.operation(Change.RewriteFormula(queryTarget, "pages(Assessment)", "pages(Book)")))
        assertEquals(query, state.queryText(), "stale: a no-op")
        state.applyOrFail(fixtures.operation(Change.RewriteFormula(queryTarget, query, "pages(Assessment).where(it.mark < 3)")))
        assertEquals("pages(Assessment).where(it.mark < 3)", state.queryText())
        state.applyOrFail(fixtures.operation(Change.RewriteFormula(BlockFormulaTarget.FooterFormula(blockId, slot, "title"), footer, "rows.avg(it.mark)")))
        assertEquals("rows.avg(it.mark)", state.footerText())
        // Every copy of the inline code, nothing else of the text; the text version is kept (a fix-up).
        val before = state.block(textBlockId)!!
        state.applyOrFail(fixtures.operation(Change.RewriteFormula(inlineTarget, inline, " pages(Assessment).avg(it.mark) ")), ApplyContext(7, kotlin.time.Instant.parse("2026-11-15T10:00:00Z")))
        val after = state.block(textBlockId)!!
        assertEquals("Mean {= pages(Assessment).avg(it.mark) } and again {= pages(Assessment).avg(it.mark) }, **bold**", after.text)
        assertEquals(before.textVersion, after.textVersion)
        // A missing slot or cell: a no-op.
        state.applyOrFail(fixtures.operation(Change.RewriteFormula(BlockFormulaTarget.ViewQuery(blockId, ViewSlotId(uuid(99))), query, "x")))
        state.applyOrFail(fixtures.operation(Change.RewriteFormula(BlockFormulaTarget.FooterFormula(blockId, slot, "tags"), footer, "x")))
    }

    @Test
    fun anInlineRewriteMustStayOneFormula() = runTest {
        val state = world()
        val result = applyOperation(state, fixtures.operation(Change.RewriteFormula(inlineTarget, inline, " 1 } x {= 2 ")), ApplyContext.Local)
        assertEquals(RejectionReason.Malformed, assertIs<ApplyResult.Rejected>(result).reason)
        val missing = applyOperation(state, fixtures.operation(Change.RewriteFormula(BlockFormulaTarget.Inline(BlockId(uuid(77))), inline, " 1 ")), ApplyContext.Local)
        assertEquals(RejectionReason.NotFound, assertIs<ApplyResult.Rejected>(missing).reason)
    }

    @Test
    fun undoRewritesBackUnlessTheFormulaChangedSince() = runTest {
        val state = world()
        val applied = state.applyOrFail(fixtures.operation(Change.RewriteFormula(queryTarget, query, "pages(Book)")))
        val undoChange = applied.inverse.single()
        assertEquals(Change.RewriteFormula(queryTarget, "pages(Book)", query), undoChange.change)
        assertEquals(UndoPrecondition.FormulaTextIs(queryTarget, "pages(Book)"), undoChange.precondition)
        // The redo of an undo whose effect was already in place: our text back, from the undone text.
        assertEquals(
            io.hiki.core.operations.UndoChange(Change.RewriteFormula(queryTarget, query, "pages(Book)"), UndoPrecondition.FormulaTextIs(queryTarget, query)),
            alreadyInPlaceMirror(undoChange),
        )
        // Another device edited the query: undo asks first; forced, it writes nothing (the edit stays).
        state.applyOrFail(fixtures.operation(Change.DatabaseSet(blockId, DatabaseField.View(slot, ViewField.Query), fieldValue(StoredCode.serializer(), StoredCode("pages(Task)")))))
        assertIs<UndoPlan.Conflicted>(planUndo(applied.inverse, state, force = false))
        val forced = assertIs<UndoPlan.Ready>(planUndo(applied.inverse, state, force = true))
        assertEquals(listOf(0), forced.alreadyInPlace)
        assertEquals("pages(Task)", state.queryText())
        // Without the edit, undo restores the text; a rewrite that found other text has nothing to undo.
        val fresh = world()
        val rewritten = fresh.applyOrFail(fixtures.operation(Change.RewriteFormula(inlineTarget, inline, " 1 ")))
        assertIs<UndoPlan.Ready>(fresh.undo(rewritten, fixtures))
        assertEquals(text, fresh.block(textBlockId)!!.text)
        assertEquals(emptyList(), fresh.applyOrFail(fixtures.operation(Change.RewriteFormula(inlineTarget, " nope ", " 1 "))).inverse)
    }

    @Test
    fun targetsEncodeAsGolden() {
        for ((change, json) in DatabaseGoldenJson.rewriteVariants) {
            assertEquals(json, HikiJson.client.encodeToString(Change.serializer(), change))
            assertEquals(change, HikiJson.server.decodeFromString(Change.serializer(), json))
        }
    }

    // ---- The reference index (G20) ----

    @Test
    fun theReferenceIndexFindsBlocksByTheNamesTheirFormulasUse() = runTest {
        val state = world()
        val index = FormulaReferenceIndex()
        index.update(blockId, state.block(blockId)!!.text)
        index.update(textBlockId, state.block(textBlockId)!!.text)
        index.update(BlockId(uuid(50)), "plain text, grade")
        assertEquals(2, index.size)
        assertEquals(setOf(blockId, textBlockId), index.blocksMentioning(setOf("grade")))
        assertEquals(setOf(blockId), index.blocksMentioning(setOf("rows")))
        index.update(textBlockId, null)
        assertEquals(setOf(blockId), index.blocksMentioning(setOf("grade", "nope")))
        val registry = registryOf(state)
        assertEquals(setOf("grade"), oldNamesOf(listOf(SchemaRename.PropertyRenamed(grade, "score")), registry))
    }

    // ---- The race (G23): an edited formula and a rename, in both server orders ----

    @Test
    fun anEditOrderedBeforeTheRenameKeepsTheEditAndGetsTheRename() = runTest { race(editFirst = true) }

    @Test
    fun anEditOrderedAfterTheRenameKeepsTheEditAndGetsTheRename() = runTest { race(editFirst = false) }

    /**
     * Device A renames `grade` to `score` (rewriting the query, the footer and the inline formulas it saw); device B,
     * not having seen the rename, edits the query and an inline formula (old names). The server orders them either
     * way; then each device runs its follow-up on the state it converged to. Both edits and the rename survive.
     */
    private suspend fun race(editFirst: Boolean) {
        val server = world()
        val before = registryOf(server)
        val renames = listOf(SchemaRename.PropertyRenamed(grade, "score"))
        val hostTypes = emptySet<io.hiki.core.model.TypeId>()
        val databaseBlocks = listOf(DatabaseBlockSource(blockId, server.block(blockId)!!.text, hostTypes))
        val inlineBlocks = listOf(InlineFormulaBlockSource(textBlockId, server.block(textBlockId)!!.text, hostTypes))
        val rename = fixtures.operation(
            listOf(Change.PropertyRename(grade, "score")) +
                planFormulaRewrites(databaseBlocks, before, renames).changes +
                planInlineFormulaRewrites(inlineBlocks, before, renames).changes,
        )
        assertEquals(4, rename.changes.size, "the rename and three compare-and-sets (query, footer, inline)")
        val editedQuery = "pages(Assessment).where(it.grade < 3 && it.grade > 1)"
        val editedText = "Mean {= pages(Assessment).max(it.grade) } and again {=$inline}, **bold**"
        val edit = fixtures.operation(
            Change.DatabaseSet(blockId, DatabaseField.View(slot, ViewField.Query), fieldValue(StoredCode.serializer(), StoredCode(editedQuery))),
            Change.BlockEditText(textBlockId, editedText, baseTextVersion = 0),
        )
        val writes = ArrayList<RowWrite>()
        for (operation in if (editFirst) listOf(edit, rename) else listOf(rename, edit)) writes += server.applyOrFail(operation).rowWrites

        // Each device's follow-up, from the converged state (both see the same rows): the same compare-and-sets.
        val current = registryOf(server)
        val pulled = assertNotNull(pulledRenames(writes, current))
        fun followUp(state: String, textNow: String) = planRenameFollowUps(
            listOf(DatabaseBlockSource(blockId, state, hostTypes)), current, pulled,
            inlineBlocks = listOf(InlineFormulaBlockSource(textBlockId, textNow, hostTypes)),
        )
        val deviceA = followUp(server.block(blockId)!!.text, server.block(textBlockId)!!.text)
        val deviceB = followUp(server.block(blockId)!!.text, server.block(textBlockId)!!.text)
        assertEquals(deviceA, deviceB)
        if (deviceA.isNotEmpty()) server.applyOrFail(fixtures.operation(deviceA))
        // The second device's follow-up arrives later: it finds the new text and writes nothing.
        if (deviceB.isNotEmpty()) assertTrue(server.applyOrFail(fixtures.operation(deviceB)).rowWrites.isEmpty())

        assertEquals("score", server.snapshot().properties.getValue(grade).name)
        assertEquals("pages(Assessment).where(it.score < 3 && it.score > 1)", server.queryText(), "the edit survives with the new name")
        assertEquals("rows.avg(it.score)", server.footerText())
        assertEquals("Mean {= pages(Assessment).max(it.score) } and again {= pages(Assessment).avg(it.score) }, **bold**", server.block(textBlockId)!!.text)
        // Nothing is left to follow up.
        assertTrue(followUp(server.block(blockId)!!.text, server.block(textBlockId)!!.text).isEmpty())
    }
}
