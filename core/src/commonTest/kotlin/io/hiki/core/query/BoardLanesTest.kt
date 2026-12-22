package io.hiki.core.query

import io.hiki.core.databases.BoardMove
import io.hiki.core.databases.BoardOptions
import io.hiki.core.databases.EmptyColumns
import io.hiki.core.databases.LaneTarget
import io.hiki.core.databases.ViewKind
import io.hiki.core.databases.boardNewPresets
import io.hiki.core.databases.fieldKey
import io.hiki.core.databases.planBoardMove
import io.hiki.core.lang.LangFixture
import io.hiki.core.lang.LangFixture.assessment
import io.hiki.core.lang.LangFixture.oral
import io.hiki.core.lang.LangFixture.written
import io.hiki.core.lang.LangValue
import io.hiki.core.model.PropertyValue
import io.hiki.core.operations.Change
import io.hiki.core.query.ViewFixture.Companion.property
import io.hiki.core.query.ViewFixture.Companion.view
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Boards with board options (OPS 18): columns from the options, the query's group as swimlanes, the board rule. */
class BoardLanesTest {
    private val evaluator = ViewEvaluator()
    private val kindField = property(assessment, LangFixture.kind)
    private val testField = property(assessment, LangFixture.test)

    private fun school(): Pair<ViewFixture, io.hiki.core.model.PageId> {
        val fixture = ViewFixture()
        val host = fixture.page("Host")
        fun assessmentWith(title: String, kind: io.hiki.core.model.SelectChoice?, test: String) =
            fixture.assessment(title, 2.0, kind).also { fixture.set(it, fixture.slot(LangFixture.test), PropertyValue.Text(test)) }
        assessmentWith("A1", written, "A")
        assessmentWith("A2", oral, "A")
        assessmentWith("B1", written, "B")
        return fixture to host
    }

    private fun board(query: String, options: BoardOptions?): io.hiki.core.databases.ViewConfig =
        view(query, testField) { copy(kind = ViewKind.Board, board = options) }

    @Test
    fun theQueryGroupBecomesSwimlanesAcrossTheColumns() {
        val (fixture, host) = school()
        val result = evaluator.evaluate(fixture.index(), ViewRequest(null, host, board("pages(Assessment).group(it.test)", BoardOptions(columns = kindField.fieldKey))))
        assertEquals(ViewStatus.Ready, result.status)
        assertEquals(LangFixture.kind, result.boardProperty)
        // kind may not be empty and every card has it: no "No value" column.
        assertEquals(listOf("written", "oral"), result.groups.map { it.label })
        // Column counts are across every lane.
        assertEquals(listOf(2, 1), result.groups.map { it.count })
        assertEquals(listOf("A", "B"), result.lanes.map { it.label })
        assertEquals(listOf(listOf("A1"), listOf("A2")), result.lanes[0].cells.map { cell -> cell.map { it.title } })
        assertEquals(listOf(listOf("B1"), emptyList()), result.lanes[1].cells.map { cell -> cell.map { it.title } })
        assertEquals(1, result.lanes[1].cells[0].single().laneIndex)
        assertEquals(0, result.lanes[1].cells[0].single().groupIndex)
        // Cards can move between text lanes of their own type.
        assertEquals(testField, result.laneField)
    }

    @Test
    fun aGroupByTheColumnsOwnSelectMakesNoLanesAndALegacyBoardReadsAsBefore() {
        val (fixture, host) = school()
        val rule = evaluator.evaluate(fixture.index(), ViewRequest(null, host, board("pages(Assessment).group(it.kind)", BoardOptions(columns = kindField.fieldKey))))
        assertTrue(rule.lanes.isEmpty())
        assertEquals(listOf(2, 1), rule.groups.map { it.count })
        val legacy = evaluator.evaluate(fixture.index(), ViewRequest(null, host, board("pages(Assessment).group(it.kind)", null)))
        assertTrue(legacy.board!!.legacy)
        assertTrue(legacy.lanes.isEmpty())
        assertEquals(rule.groups.map { it.label to it.count }, legacy.groups.map { it.label to it.count })
        assertEquals(LangFixture.kind, legacy.boardProperty)
        val unchosen = evaluator.evaluate(fixture.index(), ViewRequest(null, host, board("pages(Assessment)", BoardOptions())))
        assertTrue(unchosen.boardNeedsSelect)
    }

    @Test
    fun tagLanesHoldCardsWithoutTagsInNoTagsAndCantBeWritten() {
        val fixture = ViewFixture()
        val host = fixture.page("Host")
        fixture.assessment("Tagged", 2.0, written, tags = listOf("school"))
        fixture.assessment("Untagged", 2.0, oral, tags = emptyList())
        val result = evaluator.evaluate(fixture.index(), ViewRequest(null, host, board("pages(Assessment).group(it.tags())", BoardOptions(columns = kindField.fieldKey))))
        assertEquals(listOf("school", "No tags"), result.lanes.map { it.label })
        assertEquals(2, result.lanes.sumOf { it.count })
        assertNull(result.laneField)
    }

    @Test
    fun hiddenEmptyColumnsLeaveOutColumnsEmptyInEveryLane() {
        val (fixture, host) = school()
        val result = evaluator.evaluate(
            fixture.index(),
            ViewRequest(null, host, board("pages(Assessment).group(it.test)", BoardOptions(columns = kindField.fieldKey, emptyColumns = EmptyColumns.Hide))),
        )
        assertEquals(listOf("written", "oral"), result.groups.map { it.label })
        assertEquals(2, result.lanes[0].cells.size)
    }

    /** Proposal 62 (user decision 2026-11-25): "No value" of a required select only while it has cards. */
    @Test
    fun aRequiredSelectShowsNoValueOnlyWithCardsAnOptionalOneFollowsEmptyColumns() {
        val (fixture, host) = school()
        fun columns(options: BoardOptions, showIncomplete: Boolean = false, properties: List<io.hiki.core.model.PropertyDefinition> = LangFixture.properties) =
            evaluator.evaluate(
                fixture.index(properties = properties),
                ViewRequest(null, host, board("pages(Assessment).group(it.test)", options).copy(showIncomplete = showIncomplete)),
            ).groups.map { it.label to it.count }
        val shown = BoardOptions(columns = kindField.fieldKey, emptyColumns = EmptyColumns.Show)
        val hidden = shown.copy(emptyColumns = EmptyColumns.Hide)
        // Required, every card has a kind: no "No value", even with Empty columns Shown (oral stays, empty or not).
        assertEquals(listOf("written" to 2, "oral" to 1), columns(shown))
        fixture.assessment("Draft", 2.0, null).also { fixture.set(it, fixture.slot(LangFixture.test), PropertyValue.Text("A")) }
        // An incomplete page without a kind, shown: "No value" with its card, even with Empty columns Hidden.
        assertEquals(listOf("written" to 2, "oral" to 1, "No value" to 1), columns(hidden, showIncomplete = true))
        assertEquals(listOf("written" to 2, "oral" to 1, "No value" to 1), columns(shown, showIncomplete = true))
        // May be empty: "No value" follows Empty columns as before.
        val optional = LangFixture.properties.map { if (it.id == LangFixture.kind) it.copy(mayBeEmpty = true) else it }
        val school = school()
        fun optionalColumns(options: BoardOptions) = evaluator.evaluate(
            school.first.index(properties = optional),
            ViewRequest(null, school.second, board("pages(Assessment).group(it.test)", options)),
        ).groups.map { it.label to it.count }
        assertEquals(listOf("written" to 2, "oral" to 1, "No value" to 0), optionalColumns(shown))
        assertEquals(listOf("written" to 2, "oral" to 1), optionalColumns(hidden))
        // A "No value" swimlane only ever holds cards: lanes are the query's groups that have some.
        assertTrue(evaluator.evaluate(fixture.index(), ViewRequest(null, host, board("pages(Assessment).group(it.test)", shown))).lanes.none { it.count == 0 })
    }

    @Test
    fun aMoveToAnotherLaneWritesBothValuesInOneOperationOrIsRefused() {
        val (fixture, host) = school()
        val result = evaluator.evaluate(fixture.index(), ViewRequest(null, host, board("pages(Assessment).group(it.test)", BoardOptions(columns = kindField.fieldKey))))
        val card = result.lanes[0].cells[0].single()
        val rows = fixture.values.filter { it.pageId == card.pageId }
        val moved = assertIs<BoardMove.Move>(
            planBoardMove(card.pageId, LangFixture.kind, oral.id, LangFixture.registry, rows, LaneTarget(result.laneField, LangValue.Text("B"))),
        )
        val writtenValues = moved.changes.filterIsInstance<Change.ValueSet>().map { it.value }
        assertEquals(listOf(PropertyValue.Select(oral.id), PropertyValue.Text("B")), writtenValues)
        // The same column, another lane: only the lane's value.
        val laneOnly = assertIs<BoardMove.Move>(planBoardMove(card.pageId, LangFixture.kind, written.id, LangFixture.registry, rows, LaneTarget(result.laneField, LangValue.Text("B"))))
        assertEquals(listOf<PropertyValue>(PropertyValue.Text("B")), laneOnly.changes.filterIsInstance<Change.ValueSet>().map { it.value })
        // Lanes a card can't take (here: no lane field) refuse the move.
        assertEquals(BoardMove.LaneNotEditable, planBoardMove(card.pageId, LangFixture.kind, oral.id, LangFixture.registry, rows, LaneTarget(null, LangValue.Text("B"))))
        // + New in a cell presets the column and the lane.
        val presets = boardNewPresets(kindField, oral.id, LaneTarget(result.laneField, LangValue.Text("B")), LangFixture.registry)
        assertEquals(mapOf<io.hiki.core.databases.FieldRef, PropertyValue>(kindField to PropertyValue.Select(oral.id), testField to PropertyValue.Text("B")), presets)
        assertTrue(boardNewPresets(null, null, null, LangFixture.registry).isEmpty())
    }
}
