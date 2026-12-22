package io.hiki.core.databases

import io.hiki.core.lang.LangFixture
import io.hiki.core.model.BlockId
import io.hiki.core.model.SavedView
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.query.ViewEvaluator
import io.hiki.core.query.ViewFixture
import io.hiki.core.query.ViewRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Board options (ui-databases.md "View kinds", OPS 18): the model and its field, and the all-at-once conversion of
 * boards from before 18 ("Migration (production)") on a fixture of OPS 17 configs.
 */
class BoardViewsTest {
    private val registry = LangFixture.registry
    private val kindKey = FieldRef.Property(LangFixture.assessment, listOf(LangFixture.kind)).fieldKey
    private fun slot(number: Int) = ViewSlotId(LangFixture.uuid(900 + number))
    private val positions = FractionalIndex.nBetween(null, null, 10)
    private fun local(index: Int, view: ViewConfig) = ViewSlot.Local(positions[index], view = view)

    @Test
    fun boardOptionsAreLeftOutWhileNullAndTheirDefaultsAreLeftOutInside() {
        val table = ViewConfig(name = "Table")
        assertFalse("board" in canonicalElement(ViewConfig.serializer(), table).toString())
        val board = table.copy(kind = ViewKind.Board, board = BoardOptions())
        assertTrue("\"board\":{}" in canonicalElement(ViewConfig.serializer(), board).toString())
        val full = board.copy(board = BoardOptions(kindKey, CardSize.Large, EmptyColumns.Hide))
        val json = canonicalElement(ViewConfig.serializer(), full).toString()
        assertTrue("\"board\":{\"cardSize\":\"large\",\"columns\":\"$kindKey\",\"emptyColumns\":\"hide\"}" in json, json)
        assertEquals(full, DatabaseJson.decodeFromString(ViewConfig.serializer(), json))
    }

    @Test
    fun theBoardFieldSetsClearsAndValidates() {
        val board = ViewConfig(name = "Board", kind = ViewKind.Board)
        val value = fieldValue(BoardOptions.serializer(), BoardOptions(columns = kindKey))
        validateViewFieldValue(ViewField.Board, value)
        validateViewFieldValue(ViewField.Board, null)
        val set = viewWithField(board, ViewField.Board, value)
        assertEquals(kindKey, set.board?.columns)
        assertEquals(value, viewFieldValue(set, ViewField.Board))
        assertNull(viewWithField(set, ViewField.Board, null).board)
        assertFailsWith<InvalidDatabaseValue> { validateViewFieldValue(ViewField.Board, fieldValue(BoardOptions.serializer(), BoardOptions(columns = "title"))) }
        // The editor's diff writes it as one field; null clears it.
        val blockId = BlockId(LangFixture.uuid(800))
        val changes = diffViewConfig(blockId, slot(1), board, set)
        assertEquals(listOf<DatabaseField>(DatabaseField.View(slot(1), ViewField.Board)), changes.map { it.field })
        assertNull(diffViewConfig(blockId, slot(1), set, board).single().value)
        // A board's columns are a reference of its config (access closure).
        assertTrue(LangFixture.kind in viewReferences(set).propertyIds)
    }

    /** OPS 17 configs as they are stored in production: tables, grouped tables and boards without `board`. */
    private fun ops17Block(): String {
        val config = DatabaseConfig(
            views = mapOf(
                slot(1) to local(0, ViewConfig(name = "Table", query = StoredCode("pages(Assessment)"))),
                slot(2) to local(1, ViewConfig(name = "Grouped", query = StoredCode("pages(Assessment)\n  .group(it.kind)"))),
                slot(3) to local(2, ViewConfig(name = "Board", kind = ViewKind.Board, query = StoredCode("pages(Assessment)\n  .where(it.grade > 1)\n  .group(it.kind)\n  .sort(it.grade)"))),
                slot(4) to local(3, ViewConfig(name = "By test", kind = ViewKind.Board, query = StoredCode("pages(Assessment).group(it.test)"))),
                slot(5) to local(4, ViewConfig(name = "Empty board", kind = ViewKind.Board, query = StoredCode("pages(Assessment)"))),
                slot(6) to ViewSlot.Local(positions[5], deleted = true, view = ViewConfig(name = "Old board", kind = ViewKind.Board, query = StoredCode("pages(Assessment).group(it.kind)"))),
                slot(7) to local(6, ViewConfig(name = "Broken", kind = ViewKind.Board, query = StoredCode("pages(Nope).group(it.kind)"))),
            ),
        )
        val text = renderDatabaseBlock(config)
        assertFalse("\"board\":" in text, "an OPS 17 config has no board options")
        assertEquals(config, parseDatabaseBlock(text))
        return text
    }

    @Test
    fun theConversionPlansExactlyTheLegacyBoardsAndIsIdempotent() {
        val blockId = BlockId(LangFixture.uuid(800))
        val text = ops17Block()
        val savedBoard = SavedView(SavedViewId(LangFixture.uuid(850)), renderSavedViewConfig(ViewConfig(name = "Saved board", kind = ViewKind.Board, query = StoredCode("pages(Assessment).group(it.kind)"))))
        val savedTable = SavedView(SavedViewId(LangFixture.uuid(851)), renderSavedViewConfig(ViewConfig(name = "Saved table", query = StoredCode("pages(Assessment).group(it.kind)"))))
        val changes = planBoardAdoptions(listOf(DatabaseBlockSource(blockId, text, emptySet())), listOf(savedBoard, savedTable), registry)
        val byTarget = changes.map { change ->
            when (change) {
                is Change.DatabaseSet -> (change.field as DatabaseField.View).let { it.slotId.value to it.field }
                is Change.SavedViewSet -> change.savedViewId.value to change.field
                else -> error("unexpected $change")
            }
        }
        assertEquals(
            listOf(
                slot(3).value to ViewField.Board, slot(3).value to ViewField.Query,
                slot(5).value to ViewField.Board,
                slot(6).value to ViewField.Board, slot(6).value to ViewField.Query,
                savedBoard.id.value to ViewField.Board, savedBoard.id.value to ViewField.Query,
            ),
            byTarget,
        )
        // Apply them: the select group is cut exactly, the rest of the query and every other view stay as they were.
        var config = parseDatabaseBlock(text)!!
        for (change in changes.filterIsInstance<Change.DatabaseSet>()) {
            validateFieldValue(change.field, change.value)
            config = withField(config, change.field, change.value)!!
        }
        val board = (config.views.getValue(slot(3)) as ViewSlot.Local).view
        assertEquals(BoardOptions(columns = kindKey), board.board)
        assertEquals("pages(Assessment)\n  .where(it.grade > 1)\n  .sort(it.grade)", board.query.text)
        assertEquals(BoardOptions(), (config.views.getValue(slot(5)) as ViewSlot.Local).view.board)
        // A group by a text and a query with an error are left for the lenient reading.
        assertNull((config.views.getValue(slot(4)) as ViewSlot.Local).view.board)
        assertNull((config.views.getValue(slot(7)) as ViewSlot.Local).view.board)
        val original = parseDatabaseBlock(text)!!
        for (untouched in listOf(slot(1), slot(2), slot(4), slot(7))) assertEquals(original.views[untouched], config.views[untouched])
        // A second run plans nothing more.
        val converted = renderDatabaseBlock(config)
        val savedAfter = SavedView(savedBoard.id, renderSavedViewConfig(adoptLegacyBoard(savedBoard.view!!, registry, null)!!))
        assertEquals(emptyList(), planBoardAdoptions(listOf(DatabaseBlockSource(blockId, converted, emptySet())), listOf(savedAfter, savedTable), registry))
        assertTrue(holdsLegacyBoard(text))
    }

    @Test
    fun aConvertedBoardShowsTheSameColumnsAndCards() {
        val fixture = ViewFixture()
        val host = fixture.page("Host")
        fixture.assessment("A1", 2.0, LangFixture.written)
        fixture.assessment("A2", 3.0, LangFixture.oral)
        fixture.assessment("A3", 3.0, null)
        // As OPS 20 left it: the row sort before the group (GroupSortTest).
        val legacy = ViewConfig(name = "Board", kind = ViewKind.Board, query = StoredCode("pages(Assessment)\n  .sort(it.grade)\n  .group(it.kind)"))
        val converted = assertNotNull(adoptLegacyBoard(legacy, registry, emptySet()))
        val evaluator = ViewEvaluator()
        val before = evaluator.evaluate(fixture.index(), ViewRequest(null, host, legacy))
        val after = evaluator.evaluate(fixture.index(), ViewRequest(null, host, converted))
        assertEquals(before.groups.map { it.label to it.rows.map { row -> row.title } }, after.groups.map { it.label to it.rows.map { row -> row.title } })
        assertEquals(before.boardProperty, after.boardProperty)
        assertTrue(after.lanes.isEmpty())
    }

    @Test
    fun changingTheKindFollowsTheRules() {
        val grouped = ViewConfig(name = "Table 2", query = StoredCode("pages(Assessment)\n  .group(it.kind)"))
        val board = withKind(grouped, ViewKind.Board, registry, listOf(LangFixture.assessment), emptySet(), taken = listOf("Table"))
        assertEquals("Board", board.name)
        assertEquals(BoardOptions(columns = kindKey), board.board)
        assertEquals("pages(Assessment)", board.query.text)
        // Board → Table keeps the options (Board → Table → Board restores them) and the swimlanes become the grouping.
        val lanes = board.copy(board = board.board!!.copy(cardSize = CardSize.Small), query = StoredCode("pages(Assessment).group(it.test)"))
        val table = withKind(lanes, ViewKind.Table, registry, listOf(LangFixture.assessment), emptySet())
        assertEquals("pages(Assessment).group(it.test)", table.query.text)
        assertEquals(lanes.board, withKind(table, ViewKind.Board, registry, listOf(LangFixture.assessment), emptySet()).board)
        // A plain table: the first select of the sources.
        val plain = withKind(ViewConfig(name = "Mine", query = StoredCode("pages(Assessment)")), ViewKind.Board, registry, listOf(LangFixture.assessment), emptySet())
        assertEquals("Mine", plain.name)
        assertEquals(kindKey, plain.board?.columns)
    }

    @Test
    fun aNewViewStartsWithTheSourcesOnlyAndCopyQueryCopiesTheQueryOnly() {
        val draft = newViewDraft(listOf(LangFixture.assessment), ViewKind.Board, registry, taken = listOf("Board"), thisTypes = emptySet())
        assertEquals("Board 2", draft.name)
        assertEquals(kindKey, draft.board?.columns)
        assertEquals("pages(Assessment)", draft.query.text)
        val other = ViewConfig(name = "Other", query = StoredCode("pages(Assessment)\n  .where(it.grade > 2)\n  .group(it.kind)"), footer = true)
        val copied = withCopiedQuery(draft, other, registry, emptySet())
        // The group by the board's own columns is dropped; name, columns and options stay.
        assertEquals("pages(Assessment)\n  .where(it.grade > 2)", copied.query.text)
        assertEquals(draft.columns, copied.columns)
        assertEquals(draft.board, copied.board)
        assertFalse(copied.footer)
        // Another source type brings its preview columns, a removed one takes its columns away.
        val books = withCopiedQuery(draft, ViewConfig(name = "Books", query = StoredCode("pages(Book)")), registry, emptySet())
        assertTrue(books.columns.keys.none { (parseFieldKey(it) as? FieldRef.Property)?.typeId == LangFixture.assessment })
    }
}
