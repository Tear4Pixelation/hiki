package io.hiki.app.sharing

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.runDesktopComposeUiTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The Share dialog on a page of a personal workspace (hiki/docs/ui-agents.md §3 "Personal page", M9.2): no "Everyone
 * in …" row and no Admins row, the line "Personal · only the people you share with", the server's groups in the picker.
 */
class PersonalShareTest {
    private fun personalState(): ShareDialogState =
        stubDialogState(backend = StubShareBackend(workspaceName = "Jan’s notes", organizationName = null), page = SharedPageInfo(StubShareBackend.BUDGET, "Budget", "Jan’s notes › Projects"))

    @Test
    fun aPersonalPageHasNoMembersRowAndNoViewerToViewAs() {
        val state = personalState()
        assertTrue(state.personal)
        assertEquals(PERSONAL_PAGE_LINE, pagePathText(state))
        assertTrue(state.viewAsOptions().none { it.kind == ViewAsKind.Workspace }, "a personal workspace has no viewers")
        assertFalse(stubDialogState().personal)
        assertEquals("Ontic Labs › Projects", pagePathText(stubDialogState()))
    }

    @Test
    fun thePickerOffersTheServersGroupsLabelledWithTheirScope() {
        val state = personalState()
        state.searchNow("eng")
        val group = state.pickerGroups().single()
        assertEquals("Engineering · Ontic", groupMenuLabel(group.name, group.scope, personal = true))
        assertEquals("Family · Your group", groupMenuLabel("Family", io.hiki.core.accounts.GroupScopeRef("workspace", "w", "Jan’s notes"), personal = true))
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun theDialogDrawsNeitherTheMembersNorTheAdminsRow() = runDesktopComposeUiTest(width = 1280, height = 900) {
        val state = personalState()
        setContent { ShareDialogForTest(state, dark = false) }
        waitUntil(timeoutMillis = 10_000) { onAllNodes(hasTestTag("share-row-you"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(0, onAllNodes(hasTestTag("share-row-members"), useUnmergedTree = true).fetchSemanticsNodes().size)
        assertEquals(0, onAllNodes(hasTestTag("share-row-admins"), useUnmergedTree = true).fetchSemanticsNodes().size)
        onNodeWithTag("share-page-path", useUnmergedTree = true).assertTextEquals(PERSONAL_PAGE_LINE)
        assertTrue(onAllNodes(hasTestTag("share-personal-note"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        assertTrue(onAllNodes(hasText("Everyone in", substring = true), useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
    }
}
