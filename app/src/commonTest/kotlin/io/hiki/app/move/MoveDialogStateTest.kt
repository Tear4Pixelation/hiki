package io.hiki.app.move

import io.hiki.app.sidebar.PageChangeAccess
import io.hiki.app.sidebar.PageId
import io.hiki.app.sidebar.SidebarNode
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MoveDialogStateTest {
    private val tree = listOf(
        SidebarNode(PageId("inbox"), "Inbox", "inbox"),
        SidebarNode(
            PageId("reading"), "Reading list", "menu_book",
            listOf(SidebarNode(PageId("dune"), "Dune", "book")),
        ),
        SidebarNode(
            PageId("projects"), "Projects", "folder",
            listOf(SidebarNode(PageId("roadmap"), "Hiki roadmap", "description", listOf(SidebarNode(PageId("q1"), "Q1 plan", "description")))),
        ),
    )

    private class Recorder {
        var movedHere: String? = "unset"
        var done: MoveResult? = null
    }

    private fun TestScope.state(backend: MoveBackend?, recorder: Recorder, roots: List<String> = listOf("reading"), mode: MoveVerb = MoveVerb.Move): MoveDialogState {
        val tags = mapOf("projects" to listOf("work"), "roadmap" to listOf("work", "ideas"), "inbox" to listOf("Ideas"))
        return MoveDialogState(
            backend = backend,
            scope = this,
            sourceName = "Jan Novak",
            rootPageIds = roots,
            singleTitle = "Reading list",
            sourceDestinations = MoveLists.source(tree, roots.map(::PageId).toSet(), PageChangeAccess.Unrestricted, tags),
            sourceRecents = listOf("q1", "inbox"),
            onMoveHere = { recorder.movedHere = it },
            onDone = { recorder.done = it },
            mode = mode,
        )
    }

    @Test
    fun sourceListLeavesOutTheMovedSubtreeAndKeepsTreeOrder() = runTest {
        val dialog = state(null, Recorder())
        val view = dialog.view
        assertFalse(view.flat)
        // "Reading list" is at the top level already, so Top level isn't offered.
        assertEquals(listOf("inbox", "projects", "roadmap", "q1"), view.rows.map { (it as? MoveRow.Page)?.page?.id ?: "top" })
        assertEquals(2, (view.rows.last() as MoveRow.Page).page.depth)
        // Without a backend: this workspace only, loaded at once, and choosing moves here.
        assertTrue(dialog.loaded)
        assertEquals("Move “Reading list” to…", dialog.title)
    }

    @Test
    fun tagsFilterFlattensWithPathsAndCountsCaseInsensitively() = runTest {
        val dialog = state(null, Recorder())
        assertEquals(listOf("ideas", "work"), dialog.allTags.map { it.lowercase() })
        dialog.toggleTag("ideas")
        val view = dialog.view
        assertTrue(view.flat)
        assertEquals(listOf("inbox", "roadmap"), view.rows.map { (it as? MoveRow.Page)?.page?.id ?: "top" })
        assertEquals("Projects", MoveLists.pathText((view.rows[1] as MoveRow.Page).page))
        assertEquals("2 of 4 pages", view.countText)
        assertEquals("#ideas", MoveLists.tagChipLabel(dialog.tags.toList()))
        dialog.toggleTag("Ideas")
        assertTrue(dialog.tags.isEmpty())
    }

    @Test
    fun sortsByTitleAndByThisDevicesRecents() = runTest {
        val dialog = state(null, Recorder())
        dialog.chooseSort(MoveSort.Title)
        assertEquals(listOf("roadmap", "inbox", "projects", "q1"), dialog.view.rows.mapNotNull { (it as? MoveRow.Page)?.page?.id })
        dialog.chooseSort(MoveSort.Recent)
        assertEquals(listOf("q1", "inbox", "projects", "roadmap"), dialog.view.rows.mapNotNull { (it as? MoveRow.Page)?.page?.id })
    }

    @Test
    fun choosingInThisWorkspaceMovesAtOnce() = runTest {
        val recorder = Recorder()
        val backend = StubMoveBackend()
        val dialog = state(backend, recorder)
        dialog.load()
        advanceUntilIdle()
        dialog.choose("projects", "Projects")
        assertEquals("projects", recorder.movedHere)
        assertTrue(backend.calls.none { it.startsWith("preview") })
    }

    @Test
    fun agentsPopupThenReviewThenMoveWithTypeOutcome() = runTest {
        val recorder = Recorder()
        val backend = StubMoveBackend()
        val dialog = state(backend, recorder)
        dialog.load()
        advanceUntilIdle()
        dialog.selectWorkspace(StubMoveBackend.WORKSPACES.first { it.id == StubMoveBackend.ONTIC })
        advanceUntilIdle()
        assertEquals("Another workspace. You’ll see what changes before anything moves.", MoveTexts.supportText(true, dialog.verb, true, null))
        assertTrue(dialog.view.rows.any { (it as? MoveRow.Page)?.page?.id == "specs" })
        dialog.choose("research", "Research")
        advanceUntilIdle()
        assertEquals(MoveStep.Conflict, dialog.step)
        assertEquals(ConflictKind.Agents, dialog.conflict)
        dialog.confirmConflict()
        assertEquals(MoveStep.Review, dialog.step)
        assertTrue(dialog.choices.removeAgents)
        dialog.chooseType("t-book", TypeChoice.KeepAsProperties)
        dialog.commit()
        advanceUntilIdle()
        val result = recorder.done!!
        assertEquals(MoveVerb.Move, result.verb)
        assertEquals("Moved “Reading list” to Ontic Labs. Book: kept as page properties", MoveTexts.doneText(result, "Reading list", 1))
    }

    @Test
    fun cancelMoveReturnsToTheListAndForgetsAnswers() = runTest {
        val dialog = state(StubMoveBackend(), Recorder())
        dialog.load()
        advanceUntilIdle()
        dialog.selectWorkspace(StubMoveBackend.WORKSPACES.first { it.id == StubMoveBackend.DESIGN })
        advanceUntilIdle()
        dialog.choose(null, "Top level")
        advanceUntilIdle()
        assertEquals(ConflictKind.Shares, dialog.conflict)
        dialog.cancelConflict()
        assertEquals(MoveStep.List, dialog.step)
        assertNull(dialog.preview)
        assertFalse(dialog.choices.removeShares)
    }

    @Test
    fun moveToKeepsMembersInThisWorkspaceAndPointsToCopyTo() = runTest {
        val recorder = Recorder()
        val dialog = state(StubMoveBackend(verbOut = MoveVerb.Copy), recorder)
        dialog.load()
        advanceUntilIdle()
        // The other workspaces stay listed, but disabled: Move to… no longer turns into Copy (decided 2026-11-25).
        assertFalse(dialog.canMoveOut)
        assertFalse(dialog.othersEnabled)
        assertTrue(dialog.otherWorkspaces.isNotEmpty())
        dialog.selectWorkspace(StubMoveBackend.WORKSPACES.first { it.id == StubMoveBackend.ARCHIVE })
        advanceUntilIdle()
        assertNull(dialog.selected)
        assertEquals("Move “Reading list” to…", dialog.title)
        assertEquals("Only admins can move pages out of Jan Novak. Use Copy to…", MoveTexts.adminsOnlyMoveOut("Jan Novak"))
        // Within this workspace it still moves at once.
        dialog.choose("inbox", "Inbox")
        assertEquals("inbox", recorder.movedHere)
    }

    @Test
    fun copyToStartsWithoutAWorkspaceAndNeverOffersThisOne() = runTest {
        val recorder = Recorder()
        val backend = StubMoveBackend(verbOut = MoveVerb.Move)
        val dialog = state(backend, recorder, mode = MoveVerb.Copy)
        dialog.load()
        advanceUntilIdle()
        assertEquals("Copy “Reading list” to…", dialog.title)
        assertTrue(dialog.awaitingWorkspace)
        assertNull(dialog.shownWorkspace)
        assertTrue(dialog.view.rows.isEmpty())
        assertTrue(dialog.otherWorkspaces.none { it.id == StubMoveBackend.SOURCE_ID })
        assertEquals("The copy gets new pages there; the original stays here.", MoveTexts.supportText(false, dialog.verb, true, null))
        // No row of this workspace to choose, and nothing moves here.
        dialog.choose("inbox", "Inbox")
        dialog.selectWorkspace(null)
        assertEquals("unset", recorder.movedHere)
        assertTrue(backend.calls.none { it.startsWith("preview") })
        // An admin copies too (Copy to… is its own action).
        dialog.selectWorkspace(StubMoveBackend.WORKSPACES.first { it.id == StubMoveBackend.ONTIC })
        advanceUntilIdle()
        assertFalse(dialog.awaitingWorkspace)
        assertTrue(dialog.view.rows.any { (it as? MoveRow.Page)?.page?.id == "research" })
        dialog.selectWorkspace(null)
        assertEquals(StubMoveBackend.ONTIC, dialog.selected?.id)
        dialog.choose("research", "Research")
        advanceUntilIdle()
        assertEquals(MoveVerb.Copy, backend.lastVerb)
    }

    @Test
    fun membersCopyAndAChangedPlanPreviewsAgain() = runTest {
        val recorder = Recorder()
        val backend = StubMoveBackend(verbOut = MoveVerb.Copy, failNextCommit = MoveCall.Changed)
        val dialog = state(backend, recorder, mode = MoveVerb.Copy)
        dialog.load()
        advanceUntilIdle()
        assertEquals("Copy “Reading list” to…", dialog.title)
        dialog.selectWorkspace(StubMoveBackend.WORKSPACES.first { it.id == StubMoveBackend.ARCHIVE })
        advanceUntilIdle()
        assertEquals("Copy “Reading list” to…", dialog.title)
        dialog.choose(null, "Top level")
        advanceUntilIdle()
        // A copy carries no shares, so no pop-up: straight to the review.
        assertEquals(MoveStep.Review, dialog.step)
        assertEquals("Copy to Archive?", MoveTexts.reviewTitle(dialog.verb, "Archive"))
        dialog.commit()
        advanceUntilIdle()
        assertEquals("Something changed: check again", dialog.error)
        assertEquals(MoveStep.Review, dialog.step)
        dialog.commit()
        advanceUntilIdle()
        assertEquals(MoveVerb.Copy, recorder.done?.verb)
        assertEquals(listOf("targets", "preview:w-archive", "commit:w-archive", "preview:w-archive", "commit:w-archive"), backend.calls)
    }

    @Test
    fun offlineOffersOnlyThisWorkspace() = runTest {
        val dialog = state(StubMoveBackend(offline = true), Recorder())
        dialog.load()
        advanceUntilIdle()
        dialog.selectWorkspace(StubMoveBackend.WORKSPACES.first())
        assertNull(dialog.selected)
        assertEquals("Moving to another workspace needs a connection.", MoveTexts.menuNote(MoveVerb.Move, online = false))
    }

    private fun TestScope.review(dialog: MoveDialogState, workspaceId: String) {
        dialog.load()
        advanceUntilIdle()
        dialog.selectWorkspace(StubMoveBackend.WORKSPACES.first { it.id == workspaceId })
        advanceUntilIdle()
        dialog.choose(null, "Top level")
        advanceUntilIdle()
        assertEquals(MoveStep.Review, dialog.step)
    }

    @Test
    fun savedViewsComeAsCopiesByDefaultAndFollowTheSwitchAndTheTypeChoice() = runTest {
        val backend = StubMoveBackend()
        val dialog = state(backend, Recorder())
        review(dialog, StubMoveBackend.ARCHIVE)
        // Allowed: on by default; Book's default there is Bring a copy.
        assertTrue(dialog.savedViewsAllowed)
        assertTrue(dialog.bringSavedViews)
        val rows = dialog.savedViewRows
        assertEquals(listOf("Reading now", "By author", "Unread Books"), rows.map { it.view.name })
        assertEquals(
            listOf("Board · a tab on “Reading list”", "Table · a tab on “Reading list” and 2 other pages", "Table · a view of Book"),
            rows.map { it.supporting },
        )
        assertEquals(listOf("Copied", "Copied", "Copied"), rows.map { it.trailing })
        assertTrue(rows.none { it.stays })
        assertEquals(
            "Copies go to Archive, and the moved tables use them. Jan Novak keeps its own, so other pages still show them. “Unread Books” comes along with Book 2.",
            dialog.savedViewsText,
        )

        dialog.chooseType("t-book", TypeChoice.UseTheirs)
        assertTrue(dialog.savedViewsText.endsWith(" “Unread Books” comes along as a view of their Book."))
        dialog.chooseType("t-book", TypeChoice.KeepAsProperties)
        assertEquals(listOf("Copied", "Copied", "Stays here"), dialog.savedViewRows.map { it.trailing })
        assertEquals(listOf(false, false, true), dialog.savedViewRows.map { it.stays })
        assertTrue(dialog.savedViewsText.endsWith(" “Unread Books” stays: Book doesn’t come along."))

        dialog.toggleSavedViews()
        assertFalse(dialog.bringSavedViews)
        dialog.chooseType("t-book", TypeChoice.BringCopy)
        assertEquals(listOf("This table only", "This table only", "Stays here"), dialog.savedViewRows.map { it.trailing })
        assertTrue(dialog.savedViewRows.last().stays)
        assertEquals("The tabs keep their setup as views of their table only. Jan Novak keeps every saved view.", dialog.savedViewsText)

        dialog.commit()
        advanceUntilIdle()
        assertEquals(false, backend.lastChoices?.bringSavedViews)
    }

    @Test
    fun savedViewsCommitOnByDefaultAndCopyWordsTheirTables() = runTest {
        val backend = StubMoveBackend()
        val dialog = state(backend, Recorder(), mode = MoveVerb.Copy)
        review(dialog, StubMoveBackend.ARCHIVE)
        assertTrue(dialog.savedViewsText.startsWith("Copies go to Archive, the copied tables use them. Jan Novak keeps its own"))
        dialog.commit()
        advanceUntilIdle()
        assertEquals(true, backend.lastChoices?.bringSavedViews)
    }

    @Test
    fun savedViewsCanNotBeCopiedWithoutTheRight() = runTest {
        val backend = StubMoveBackend()
        val dialog = state(backend, Recorder(), mode = MoveVerb.Copy)
        review(dialog, StubMoveBackend.DESIGN)
        assertFalse(dialog.savedViewsAllowed)
        assertFalse(dialog.bringSavedViews)
        assertFalse(dialog.choices.bringSavedViews)
        dialog.toggleSavedViews()
        assertFalse(dialog.bringSavedViews)
        assertEquals(listOf("This table only", "This table only", "Stays here"), dialog.savedViewRows.map { it.trailing })
        assertEquals(
            "Only admins and editors of Design Team add saved views. The tabs keep their setup as views of their table only.",
            dialog.savedViewsText,
        )
        dialog.commit()
        advanceUntilIdle()
        assertEquals(false, backend.lastChoices?.bringSavedViews)
    }

    @Test
    fun noSavedViewsNoRows() = runTest {
        val dialog = state(StubMoveBackend(withSavedViews = false), Recorder())
        review(dialog, StubMoveBackend.ARCHIVE)
        assertTrue(dialog.savedViewRows.isEmpty())
        assertEquals("Board · a tab on “Untitled” and 1 other page", MoveTexts.savedViewSupporting(MoveSavedView("v", "V", SavedViewKind.Board, tabPages = 1, otherPages = 1)))
        assertEquals("Board · a tab on “Untitled” and 1 more", MoveTexts.savedViewSupporting(MoveSavedView("v", "V", SavedViewKind.Board, tabPages = 2)))
        assertEquals("Board · a tab on “Untitled” and 2 more, and 3 other pages", MoveTexts.savedViewSupporting(MoveSavedView("v", "V", SavedViewKind.Board, tabPages = 3, otherPages = 3)))
    }

    @Test
    fun useTheirsNamesTheTargetsTypeAsTheTargetSpellsIt() {
        val view = MoveSavedView("v", "Unread Books", SavedViewKind.Table, typeId = "t", typeName = "Book")
        val text = MoveTexts.savedViewsText(MoveVerb.Move, "Jan Novak", "Archive", allowed = true, copying = true, listOf(MoveTexts.TypeView(view, TypeChoice.UseTheirs, copyName = null, targetTypeName = "book")))
        assertTrue(text.endsWith(" “Unread Books” comes along as a view of their book."), text)
    }

    @Test
    fun snackbarTextsSayWhatHappenedToTypes() {
        fun result(vararg outcomes: TypeOutcome) = MoveResult("m", MoveVerb.Move, "w", "Ontic Labs", listOf("p"), outcomes.toList(), 0)
        assertEquals("Moved 3 pages to Ontic Labs", MoveTexts.doneText(result(), null, 3))
        assertEquals(
            "Moved “X” to Ontic Labs. Book: used theirs, Film: brought a copy",
            MoveTexts.doneText(result(TypeOutcome("Book", TypeChoice.UseTheirs), TypeOutcome("Film", TypeChoice.BringCopy)), "X", 1),
        )
        assertEquals(
            "Moved “X” to Ontic Labs. 3 types: 2 used theirs, 1 kept as page properties",
            MoveTexts.doneText(result(TypeOutcome("A", TypeChoice.UseTheirs), TypeOutcome("B", TypeChoice.KeepAsProperties), TypeOutcome("C", TypeChoice.UseTheirs)), "X", 1),
        )
        assertEquals("Open in Ontic Labs", MoveForwarding.snackbar(PageLocation("w", "Ontic Labs")).actionLabel)
        assertNull(MoveForwarding.snackbar(null).actionLabel)
    }
}
