package io.hiki.core.query

import io.hiki.core.databases.BoardOptions
import io.hiki.core.databases.DatabaseBlockSource
import io.hiki.core.databases.DatabaseConfig
import io.hiki.core.databases.DatabaseField
import io.hiki.core.databases.SavedViewId
import io.hiki.core.databases.StoredCode
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.ViewKind
import io.hiki.core.databases.ViewSlot
import io.hiki.core.databases.ViewSlotId
import io.hiki.core.databases.fieldKey
import io.hiki.core.databases.holdsOldGroupSortView
import io.hiki.core.databases.isOldGroupSortConfig
import io.hiki.core.databases.parseDatabaseBlock
import io.hiki.core.databases.planGroupSortRewrites
import io.hiki.core.databases.renderDatabaseBlock
import io.hiki.core.databases.renderSavedViewConfig
import io.hiki.core.databases.withField
import io.hiki.core.lang.FormulaPlace
import io.hiki.core.lang.LangFixture
import io.hiki.core.lang.LangFixture.assessment
import io.hiki.core.lang.LangFixture.oral
import io.hiki.core.lang.LangFixture.written
import io.hiki.core.lang.LangType
import io.hiki.core.lang.rewriteOldGroupSorts
import io.hiki.core.model.BlockId
import io.hiki.core.model.SavedView
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.query.ViewFixture.Companion.property
import io.hiki.core.query.ViewFixture.Companion.view
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Group sorts (decided 2026-11-25, databases.md D2.1): a `.sort(…)` before `.group(…)` sorts the rows, one right after
 * it sorts the groups (`it` is the group); "No value" stays last; OPS 20's rewrite of stored row sorts after a group.
 */
class GroupSortTest {
    private val evaluator = ViewEvaluator()
    private val query = LangFixture.context(thisTypes = emptySet(), place = FormulaPlace.Query)

    private fun error(text: String) = LangFixture.error(text, query)

    // ---- the language ----

    @Test
    fun insideAGroupSortItIsTheGroup() {
        val type = LangFixture.type("pages(Assessment).sort(it.grade).group(it.kind).sort(it.key, desc(it.max(it.grade)), it.count())", query)
        assertEquals(LangType.Items(setOf(assessment)), type)
        LangFixture.type("pages(Assessment).group(it.kind).sort(g -> g.avg(it.grade))", query)
        LangFixture.type("pages(Assessment).group(it.tags()).sort(asc(it.key))", query)
        LangFixture.type("pages(Book).group(it.status).sort(it.min(it.due))", query)
    }

    @Test
    fun rowPropertiesOnAGroupGetAHelpfulMessage() {
        assertEquals("A group has no “grade”. Did you mean it.avg(it.grade)?", error("pages(Assessment).group(it.kind).sort(it.grade)"))
        assertEquals("A group has no “grade”. Did you mean it.avg(it.grade)?", error("pages(Assessment).group(it.kind).sort(desc(grade))"))
        assertEquals("A group has no “due”. Did you mean it.min(it.due)?", error("pages(Book).group(it.status).sort(it.due)"))
        assertEquals("A group has no “test”: sort groups by it.key, it.count() or a total like it.avg(…)", error("pages(Assessment).group(it.kind).sort(it.test)"))
        assertEquals("A group has no “grade”. Did you mean g.avg(it.grade)?", error("pages(Assessment).group(it.kind).sort(g -> g.grade)"))
        assertEquals(
            "“.title(…)” doesn’t work on a group; sort groups by it.key, it.count() or a total like it.avg(…)",
            error("pages(Assessment).group(it.kind).sort(it.title())"),
        )
        assertEquals("Sort by a single value; this is Group of Assessment pages: use it.key", error("pages(Assessment).group(it.kind).sort(it)"))
        val suggestion = LangFixture.analyze("pages(Assessment).group(it.kind).sort(it.grade)", query).error!!.suggestion
        assertEquals("avg(it.grade)", suggestion)
    }

    @Test
    fun afterTheGroupEverythingIsAboutGroups() {
        // Group filters and the group sort in any order (2026-11-25), `it` the group in each.
        for (text in listOf(
            "pages(Assessment).group(it.kind).where(it.count() > 1)",
            "pages(Assessment).group(it.kind).where(it.avg(it.grade) > 2).where(it.key != \"oral\")",
            "pages(Assessment).group(it.kind).where(it.avg(grade) > 2)",
            "pages(Assessment).group(it.kind).where(g -> g.max(it.grade) > 2)",
            "pages(Assessment).group(it.kind).sort(it.count()).where(it.count() > 1)",
            "pages(Assessment).where(it.grade > 1).sort(it.grade).group(it.kind).where(it.count() > 1).sort(desc(it.key)).filter(it.key != null)",
            "pages(Book).group(it.status).where(it.min(it.due) < today())",
        )) {
            assertEquals(LangType.Items(setOf(if ("Book" in text) LangFixture.book else assessment)), LangFixture.type(text, query), text)
        }
        assertEquals(
            "Sort the groups once: put all keys into one .sort(…), e.g. .sort(it.key, it.count())",
            error("pages(Assessment).group(it.kind).sort(it.count()).where(it.count() > 1).sort(it.key)"),
        )
        assertEquals(
            "After .group(…) only .where(…) and .sort(…) work, on the groups; for a total over the rows write it before .group(…)",
            error("pages(Assessment).group(it.kind).count()"),
        )
        assertEquals("After .group(…) only .where(…) and .sort(…) work, on the groups", error("pages(Assessment).group(it.kind).group(it.test)"))
        assertEquals(
            "After .group(…), .where(…) works on the groups a view shows, so it only works at the end of the query itself",
            error("val q = pages(Assessment).group(it.kind).where(it.count() > 1)\nq"),
        )
        assertEquals("“.where(…)” after .group(…) needs a yes/no condition on each group, not Number, e.g. it.count() > 2", error("pages(Assessment).group(it.kind).where(it.count())"))
    }

    @Test
    fun rowPropertiesInAGroupFilterGetTheHint() {
        assertEquals("A group has no “grade”. Did you mean it.avg(it.grade)?", error("pages(Assessment).group(it.kind).where(it.grade > 1)"))
        assertEquals("A group has no “grade”. Did you mean it.avg(it.grade)?", error("pages(Assessment).group(it.kind).where(grade > 1)"))
        assertEquals("A group has no “test”: filter groups by it.key, it.count() or a total like it.avg(…)", error("pages(Assessment).group(it.kind).where(it.test == \"x\")"))
        assertEquals(
            "“.tags(…)” doesn’t work on a group; filter groups by it.key, it.count() or a total like it.avg(…)",
            error("pages(Assessment).group(it.kind).where(\"x\" in it.tags())"),
        )
        // A sort after a group filter sorts groups too.
        assertEquals("A group has no “grade”. Did you mean it.avg(it.grade)?", error("pages(Assessment).group(it.kind).where(it.count() > 1).sort(it.grade)"))
    }

    // ---- views ----

    private fun school(): Pair<ViewFixture, io.hiki.core.model.PageId> {
        val fixture = ViewFixture()
        val host = fixture.page("Host")
        fixture.assessment("A1", 2.0, written, tags = listOf("school", "x"))
        fixture.assessment("A2", 3.0, oral, tags = listOf("school"))
        fixture.assessment("A3", 5.0, oral, tags = listOf("school"))
        fixture.assessment("A4", 4.0, null, tags = listOf("school"))
        fixture.assessment("A5", 1.0, written, tags = listOf("school", "x", "y"))
        return fixture to host
    }

    private fun groups(text: String): List<Pair<String, List<String>>> {
        val (fixture, host) = school()
        // A4 has no kind (a required select): shown, so it lands in "No value".
        val result = evaluator.evaluate(fixture.index(), ViewRequest(null, host, view(text) { copy(showIncomplete = true) }))
        assertEquals(ViewStatus.Ready, result.status, text)
        return result.groups.map { group -> group.label to group.rows.map { it.title } }
    }

    @Test
    fun theRowSortBeforeTheGroupSortsRowsWithinGroups() {
        assertEquals(
            listOf("written" to listOf("A1", "A5"), "oral" to listOf("A3", "A2"), "No value" to listOf("A4")),
            groups("pages(Assessment).sort(desc(it.grade)).group(it.kind)"),
        )
    }

    @Test
    fun theGroupSortOrdersGroupsAndNoValueStaysLast() {
        // Default: choice order, then "No value".
        assertEquals(listOf("written", "oral", "No value"), groups("pages(Assessment).group(it.kind)").map { it.first })
        // Average grade, highest first (oral 4, written 1.5); A4's group has the highest but stays last.
        assertEquals(listOf("oral", "written", "No value"), groups("pages(Assessment).group(it.kind).sort(desc(it.avg(it.grade)))").map { it.first })
        // A tie (2 and 2) keeps the default order; "No value" (1) would come first but stays last.
        assertEquals(listOf("written", "oral", "No value"), groups("pages(Assessment).group(it.kind).sort(it.count())").map { it.first })
        // The key in its natural order, descending: choice order reversed.
        assertEquals(listOf("oral", "written", "No value"), groups("pages(Assessment).group(it.kind).sort(desc(it.key))").map { it.first })
        // Both at once: rows by grade within groups ordered by their smallest grade.
        assertEquals(
            listOf("written" to listOf("A5", "A1"), "oral" to listOf("A2", "A3"), "No value" to listOf("A4")),
            groups("pages(Assessment).sort(it.grade).group(it.kind).sort(it.min(it.grade))"),
        )
        // Tags: one group per tag; by count, fewest first.
        assertEquals(listOf("y", "x", "school"), groups("pages(Assessment).group(it.tags()).sort(it.count())").map { it.first })
    }

    @Test
    fun groupFiltersHideWholeGroups() {
        // Counts: written 2 (A1, A5), oral 2 (A2, A3), No value 1 (A4); averages 1.5, 4, 4.
        assertEquals(listOf("written", "oral"), groups("pages(Assessment).group(it.kind).where(it.count() > 1)").map { it.first })
        assertEquals(listOf("oral", "No value"), groups("pages(Assessment).group(it.kind).where(it.avg(grade) > 2)").map { it.first })
        assertEquals(listOf("oral"), groups("pages(Assessment).group(it.kind).where(it.key == \"oral\")").map { it.first })
        // "No value" is filtered like any other group.
        assertEquals(listOf("written", "oral"), groups("pages(Assessment).group(it.kind).where(it.key != null)").map { it.first })
        // Several filters mean &&; a sort after (or before) a filter sorts the groups shown.
        assertEquals(listOf("oral", "written"), groups("pages(Assessment).group(it.kind).where(it.count() > 1).sort(desc(it.avg(it.grade)))").map { it.first })
        assertEquals(listOf("oral", "written"), groups("pages(Assessment).group(it.kind).sort(desc(it.avg(it.grade))).where(it.count() > 1)").map { it.first })
        assertEquals(listOf("oral"), groups("pages(Assessment).group(it.kind).where(it.count() > 1).where(it.min(it.grade) > 1)").map { it.first })
        // A row condition before the group is counted first: grades above 1.5 leave written with A1 only.
        assertEquals(listOf("oral", "No value"), groups("pages(Assessment).where(it.grade > 1.5).group(it.kind).where(it.max(it.grade) > 2)").map { it.first })
        // Tags: a page stays while one of its groups is shown (A1 and A5 in x, though y is hidden).
        assertEquals(listOf("school" to listOf("A1", "A2", "A3", "A4", "A5"), "x" to listOf("A1", "A5")), groups("pages(Assessment).group(it.tags()).where(it.count() > 1)"))
    }

    @Test
    fun hiddenGroupsCountNowhere() {
        val (fixture, host) = school()
        val result = evaluator.evaluate(
            fixture.index(), ViewRequest(null, host, view("pages(Assessment).group(it.kind).where(it.count() > 1)") { copy(showIncomplete = true) }),
        )
        assertEquals(listOf("A1", "A5", "A2", "A3"), result.rows.map { it.title })
        assertEquals(listOf(2, 2), result.groups.map { it.count })
    }

    @Test
    fun groupFiltersHideSwimlanesNotColumns() {
        val (fixture, host) = school()
        val board = view("pages(Assessment).group(it.tags()).where(it.count() > 1)") {
            copy(kind = ViewKind.Board, board = BoardOptions(columns = property(assessment, LangFixture.kind).fieldKey), showIncomplete = true)
        }
        val result = evaluator.evaluate(fixture.index(), ViewRequest(null, host, board))
        assertEquals(listOf("school", "x"), result.lanes.map { it.label })
        assertEquals(listOf("written", "oral", "No value"), result.groups.map { it.label })
        // Only the "y" lane is gone: its card A5 is still in x.
        val hiddenLane = evaluator.evaluate(fixture.index(), ViewRequest(null, host, board.copy(query = StoredCode("pages(Assessment).group(it.tags()).where(it.key != \"school\")"))))
        assertEquals(listOf("x", "y"), hiddenLane.lanes.map { it.label })
        assertEquals(setOf("A1", "A5"), hiddenLane.rows.map { it.title }.toSet())
    }

    @Test
    fun swimlanesAreOrderedByTheGroupSortAndColumnsAreNot() {
        val (fixture, host) = school()
        val board = view("pages(Assessment).group(it.tags()).sort(it.count())") {
            copy(kind = ViewKind.Board, board = BoardOptions(columns = property(assessment, LangFixture.kind).fieldKey), showIncomplete = true)
        }
        val result = evaluator.evaluate(fixture.index(), ViewRequest(null, host, board))
        assertEquals(listOf("y", "x", "school"), result.lanes.map { it.label })
        assertEquals(listOf("written", "oral", "No value"), result.groups.map { it.label })
        val byDefault = evaluator.evaluate(fixture.index(), ViewRequest(null, host, board.copy(query = StoredCode("pages(Assessment).group(it.tags())"))))
        assertEquals(listOf("school", "x", "y"), byDefault.lanes.map { it.label })
    }

    // ---- OPS 20: stored row sorts after a group ----

    @Test
    fun rowSortsAfterAGroupMoveBeforeIt() {
        assertEquals(
            "pages(Assessment)\n  .where(it.grade > 1)\n  .sort(desc(it.grade), it.title())\n  .group(it.kind)",
            rewriteOldGroupSorts("pages(Assessment)\n  .where(it.grade > 1)\n  .group(it.kind)\n  .sort(desc(it.grade), it.title())"),
        )
        assertEquals("pages(Assessment).sort(grade).group(it.kind)", rewriteOldGroupSorts("pages(Assessment).group(it.kind).sort(grade)"))
        assertEquals("pages(Assessment).sort(a -> a.grade).group(it.kind)", rewriteOldGroupSorts("pages(Assessment).group(it.kind).sort(a -> a.grade)"))
        assertEquals("pages(Book).sort(it.Book.due).group(it.status)", rewriteOldGroupSorts("pages(Book).group(it.status).sort(it.Book.due)"))
        // Inside a val, and past two groups.
        assertEquals("val q = pages(Assessment).sort(it.grade).group(it.kind)\nq", rewriteOldGroupSorts("val q = pages(Assessment).group(it.kind).sort(it.grade)\nq"))
        assertEquals(
            "pages(Assessment).sort(it.grade).group(it.kind).group(it.test)",
            rewriteOldGroupSorts("pages(Assessment).group(it.kind).group(it.test).sort(it.grade)"),
        )
        // A comment moves with the call it precedes.
        assertEquals(
            "pages(Assessment)\n  // best first\n  .sort(desc(it.grade))\n  .group(it.kind)",
            rewriteOldGroupSorts("pages(Assessment)\n  .group(it.kind)\n  // best first\n  .sort(desc(it.grade))"),
        )
        // Each rewrite checks in the new meaning.
        for (old in listOf("pages(Assessment).group(it.kind).sort(it.grade)", "pages(Assessment).group(pages(Subject).filter(s -> s.subjectTag in it.tags()) ?: \"None\").sort(it.title())")) {
            LangFixture.type(rewriteOldGroupSorts(old)!!, query)
        }
    }

    @Test
    fun rowFiltersAfterAGroupMoveBeforeIt() {
        assertEquals("pages(Assessment).where(it.grade > 1).group(it.kind)", rewriteOldGroupSorts("pages(Assessment).group(it.kind).where(it.grade > 1)"))
        assertEquals("pages(Assessment).filter(a -> a.grade > 1).group(it.kind)", rewriteOldGroupSorts("pages(Assessment).group(it.kind).filter(a -> a.grade > 1)"))
        assertEquals("pages(Assessment).where(\"x\" in it.tags()).group(it.kind)", rewriteOldGroupSorts("pages(Assessment).group(it.kind).where(\"x\" in it.tags())"))
        // A where and then a sort after the group (the OPS 19 text-only form) keep their order before it.
        assertEquals(
            "pages(Assessment)\n  .where(it.grade > 1)\n  .sort(desc(it.grade))\n  .group(it.kind)",
            rewriteOldGroupSorts("pages(Assessment)\n  .group(it.kind)\n  .where(it.grade > 1)\n  .sort(desc(it.grade))"),
        )
        assertEquals("pages(Assessment).sort(it.grade).where(it.grade > 1).group(it.kind)", rewriteOldGroupSorts("pages(Assessment).group(it.kind).sort(it.grade).where(it.grade > 1)"))
        // The same rows in the same groups and order before and after.
        val old = "pages(Assessment).group(it.kind).where(it.grade > 1).sort(desc(it.grade))"
        val rewritten = rewriteOldGroupSorts(old)!!
        assertEquals(listOf("written" to listOf("A1"), "oral" to listOf("A3", "A2"), "No value" to listOf("A4")), groups(rewritten))
        assertNull(rewriteOldGroupSorts(rewritten))
        // Group filters, mixed and constant conditions are left alone.
        for (text in listOf(
            "pages(Assessment).group(it.kind).where(it.count() > 1)",
            "pages(Assessment).group(it.kind).where(it.key == \"oral\")",
            "pages(Assessment).group(it.kind).where(g -> g.avg(it.grade) > 1)",
            "pages(Assessment).group(it.kind).where(it.count() > 1 && it.grade > 1)",
            "pages(Assessment).group(it.kind).where(true)",
            "pages(Assessment).group(it.kind).where(it.count() > 1).sort(it.key)",
        )) {
            assertNull(rewriteOldGroupSorts(text), text)
        }
    }

    @Test
    fun groupSortsAndAnythingUnclearAreLeftAlone() {
        val untouched = listOf(
            "pages(Assessment).group(it.kind).sort(it.count())",
            "pages(Assessment).group(it.kind).sort(desc(it.avg(it.grade)))",
            "pages(Assessment).group(it.kind).sort(it.key)",
            "pages(Assessment).group(it.kind).sort(g -> g.max(it.grade))",
            // Mixed (an error either way), constants, a sort before the group, no group.
            "pages(Assessment).group(it.kind).sort(it.count(), it.grade)",
            "pages(Assessment).group(it.kind).sort(1)",
            "pages(Assessment).sort(it.grade).group(it.kind)",
            "pages(Assessment).sort(it.grade)",
            // Brackets around the receiver, text that doesn't parse, nothing.
            "(pages(Assessment)).group(it.kind).sort(it.grade)",
            "pages(Assessment).group(it.kind",
            "",
        )
        for (text in untouched) assertNull(rewriteOldGroupSorts(text), text)
        // Idempotent: a rewritten query is rewritten no more.
        val once = rewriteOldGroupSorts("pages(Assessment).group(it.kind).sort(it.grade)")!!
        assertNull(rewriteOldGroupSorts(once))
    }

    @Test
    fun thePlanRewritesBlockViewsAndSavedViewsOnce() {
        val positions = FractionalIndex.nBetween(null, null, 4)
        fun slot(number: Int) = ViewSlotId(LangFixture.uuid(900 + number))
        val config = DatabaseConfig(
            views = mapOf(
                slot(1) to ViewSlot.Local(positions[0], view = ViewConfig(name = "Old", query = StoredCode("pages(Assessment)\n  .group(it.kind)\n  .sort(it.grade)"))),
                slot(2) to ViewSlot.Local(positions[1], view = ViewConfig(name = "New", query = StoredCode("pages(Assessment)\n  .group(it.kind)\n  .sort(it.count())"))),
                slot(3) to ViewSlot.Local(positions[2], deleted = true, view = ViewConfig(name = "Gone", query = StoredCode("pages(Assessment).group(it.test).sort(it.title())"))),
            ),
        )
        val blockId = BlockId(LangFixture.uuid(800))
        val text = renderDatabaseBlock(config)
        assertTrue(holdsOldGroupSortView(text))
        val saved = SavedView(SavedViewId(LangFixture.uuid(850)), renderSavedViewConfig(ViewConfig(name = "Saved", query = StoredCode("pages(Assessment).group(it.kind).sort(desc(it.grade))"))))
        assertTrue(isOldGroupSortConfig(saved.config))
        val changes = planGroupSortRewrites(listOf(DatabaseBlockSource(blockId, text, emptySet())), listOf(saved))
        assertEquals(3, changes.size)
        var applied = parseDatabaseBlock(text)!!
        for (change in changes.filterIsInstance<Change.DatabaseSet>()) applied = withField(applied, change.field, change.value)!!
        assertEquals("pages(Assessment)\n  .sort(it.grade)\n  .group(it.kind)", (applied.views.getValue(slot(1)) as ViewSlot.Local).view.query.text)
        assertEquals(config.views[slot(2)], applied.views[slot(2)])
        assertEquals("pages(Assessment).sort(it.title()).group(it.test)", (applied.views.getValue(slot(3)) as ViewSlot.Local).view.query.text)
        val savedChange = changes.filterIsInstance<Change.SavedViewSet>().single()
        assertEquals(saved.id, savedChange.savedViewId)
        assertTrue((changes.first() as Change.DatabaseSet).field is DatabaseField.View)
        // Once applied, nothing more is planned.
        val savedAfter = SavedView(saved.id, renderSavedViewConfig(saved.view!!.copy(query = StoredCode("pages(Assessment).sort(desc(it.grade)).group(it.kind)"))))
        assertEquals(emptyList(), planGroupSortRewrites(listOf(DatabaseBlockSource(blockId, renderDatabaseBlock(applied), emptySet())), listOf(savedAfter)))
    }
}
