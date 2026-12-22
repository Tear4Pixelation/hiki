package io.hiki.core.databases

import io.hiki.core.lang.LangFixture
import io.hiki.core.lang.SchemaRename
import io.hiki.core.model.BlockId
import io.hiki.core.model.ValueType
import io.hiki.core.operations.RowWrite
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.properties.TypeRegistry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** D12 after a sync race: formulas written with names a pulled rename changed are rewritten, nothing else. */
class RenameFollowUpTest {
    private val before = LangFixture.registry
    private val gradeBefore = before.property(LangFixture.grade)!!
    private val kindBefore = before.property(LangFixture.kind)!!
    private val gradeAfter = gradeBefore.copy(name = "score")
    private val kindAfter = kindBefore.copy(
        valueType = ValueType.Select(listOf(LangFixture.written.copy(label = "written test"), LangFixture.oral)),
    )
    private val after = TypeRegistry(before.allTypes, before.allProperties.map { if (it.id == gradeAfter.id) gradeAfter else if (it.id == kindAfter.id) kindAfter else it })
    private val pulled = listOf(RowWrite.of(gradeBefore, gradeAfter), RowWrite.of(kindBefore, kindAfter))
    private val slotId = ViewSlotId(LangFixture.uuid(900))
    private val blockId = BlockId(LangFixture.uuid(901))

    private fun block(query: String, footer: String? = null): DatabaseBlockSource {
        val view = ViewConfig(
            name = "Table",
            query = StoredCode(query),
            footerCells = footer?.let { mapOf(FieldRef.Title.fieldKey to FooterCell.Custom("x", StoredCode(it))) }.orEmpty(),
        )
        val config = DatabaseConfig(views = mapOf(slotId to ViewSlot.Local(FractionalIndex("a0"), view = view)))
        return DatabaseBlockSource(blockId, renderDatabaseBlock(config), setOf(LangFixture.subject))
    }

    @Test
    fun theRenamesComeFromThePulledBeforeImages() {
        val renames = pulledRenames(pulled, after)!!
        assertEquals(
            setOf(SchemaRename.PropertyRenamed(LangFixture.grade, "score"), SchemaRename.ChoiceRelabelled(LangFixture.kind, LangFixture.written.id, "written test")),
            renames.renames.toSet(),
        )
        assertEquals("grade", renames.before.property(LangFixture.grade)!!.name)
        assertNull(pulledRenames(listOf(RowWrite.of(gradeBefore, gradeBefore.copy(preview = true))), before), "no name changed")
    }

    @Test
    fun aFormulaBrokenByTheRenameIsRewrittenAndOneThatChecksIsLeftAlone() {
        val renames = pulledRenames(pulled, after)!!
        val stale = block("pages(Assessment).where(it.grade > 2 && it.kind == \"written\")", footer = "rows.avg(it.grade)")
        val changes = planRenameFollowUps(listOf(stale), after, renames)
        assertEquals(2, changes.size)
        // Compare-and-sets from the current text (G23).
        val query = changes.first { it.target is BlockFormulaTarget.ViewQuery }
        assertEquals("pages(Assessment).where(it.grade > 2 && it.kind == \"written\")", query.from)
        assertEquals("pages(Assessment).where(it.score > 2 && it.kind == \"written test\")", query.to)
        val footer = changes.first { it.target is BlockFormulaTarget.FooterFormula }
        assertEquals("rows.avg(it.grade)" to "rows.avg(it.score)", footer.from to footer.to)
        // Already up to date (another device rewrote it, or it was written after the rename): nothing to do.
        assertTrue(planRenameFollowUps(listOf(block("pages(Assessment).where(it.score > 2)")), after, renames).isEmpty())
        // Broken for another reason as well: left as it is (rewriting can't make it check).
        assertTrue(planRenameFollowUps(listOf(block("pages(Assessment).where(it.grade > it.nope)")), after, renames).isEmpty())
    }

    @Test
    fun inlineFormulasFollowTooOneChangePerDistinctCode() {
        val renames = pulledRenames(pulled, after)!!
        val text = "Mean {= pages(Assessment).avg(it.grade) } twice {= pages(Assessment).avg(it.grade) } ok {= this.writtenWeight }"
        val inline = InlineFormulaBlockSource(blockId, text, setOf(LangFixture.subject))
        val changes = planRenameFollowUps(emptyList(), after, renames, inlineBlocks = listOf(inline))
        assertEquals(listOf(" pages(Assessment).avg(it.score) "), changes.map { it.to })
        assertEquals(BlockFormulaTarget.Inline(blockId), changes.single().target)
    }

    @Test
    fun savedViewsFollowToo() {
        // D11 with G23: a saved view's query edited with the old name (or left by the rename's compare-and-set).
        val renames = pulledRenames(pulled, after)!!
        val savedViewId = SavedViewId(LangFixture.uuid(902))
        val view = ViewConfig(
            name = "Tests",
            query = StoredCode("pages(Assessment).where(it.grade > 2)"),
            footerCells = mapOf(FieldRef.Title.fieldKey to FooterCell.Custom("x", StoredCode("rows.avg(it.score)"))),
        )
        val savedView = io.hiki.core.model.SavedView(savedViewId, renderSavedViewConfig(view))
        val changes = planRenameFollowUps(emptyList(), after, renames, savedViews = listOf(savedView))
        assertEquals(SavedViewFormulaTarget.Query(savedViewId), changes.single().target)
        assertEquals("pages(Assessment).where(it.score > 2)", changes.single().to)
    }
}
