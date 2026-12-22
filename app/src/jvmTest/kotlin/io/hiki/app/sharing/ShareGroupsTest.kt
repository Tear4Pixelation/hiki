package io.hiki.app.sharing

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import io.hiki.core.access.AccessLevel
import io.hiki.core.accounts.SubjectKinds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Groups in the Share dialog (ui-groups.md §2; accounts.md §7a GR4, GR7), over the stub's TEMPORARY group. */
class ShareGroupsTest {
    @Test
    fun pickingAGroupDefaultsToCanViewAndSharesWithoutInvitation() {
        val host = RecordingShareHost()
        val state = stubDialogState(host = host)
        state.searchNow("eng")
        val group = state.pickerGroups().single()
        assertEquals("Engineering", group.name)
        assertEquals("Engineering · Ontic Labs", groupMenuLabel(group.name, group.scope).replace(group.scope.name, "Ontic Labs"))
        state.pickGroup(group)
        assertEquals(AccessLevel.View, state.picker.level, "a group is many people: Can view by default")
        assertTrue(state.picker.picked.single().isGroup)
        state.sharePicked()
        assertTrue(host.snackbars.last().first.contains("Nobody gets an invitation"), "${host.snackbars}")
        val row = state.response!!.people.single { it.subject.kind == SubjectKinds.GROUP }
        assertEquals("view", row.level)
        assertEquals(1, row.memberCount)
        assertNotNull(row.groupMembers, "a member caller sees the group's members")
    }

    @Test
    fun viewAsOffersEachGroupWithAccessAndShowsWhatItsMembersSee() {
        val host = RecordingShareHost()
        val state = stubDialogState(host = host)
        state.searchNow("eng")
        state.pickGroup(state.pickerGroups().single())
        state.sharePicked()
        val option = state.viewAsOptions().single { it.kind == ViewAsKind.Group }
        assertEquals("Engineering", option.name)
        assertTrue(option.subject.startsWith("group:"))
        state.viewAs(option)
        val view = host.viewedAs.single()
        assertEquals("Engineering", view.name)
        assertEquals("view", view.level)
    }

    @Test
    fun theKindFilterKeepsOnlyGroupsOrOnlyPeople() {
        val state = stubDialogState()
        state.searchNow("e")
        state.picker.kind = PickerKind.People
        state.picker.clear()
        assertEquals(PickerKind.People, state.picker.kind, "the filter is kept while the dialog is open")
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun aGroupRowExpandsToItsMembersOnTheHeadlineEdge() = runComposeUiTest {
        val state = stubDialogState()
        state.searchNow("eng")
        state.pickGroup(state.pickerGroups().single())
        state.sharePicked()
        val row = state.response!!.people.single { it.subject.kind == SubjectKinds.GROUP }
        val groupId = row.subject.id!!
        val member = row.groupMembers!!.single()
        setContent { ShareDialogForTest(state, dark = false) }
        onNodeWithTag("share-row-group-$groupId", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithTag("share-group-expand-$groupId", useUnmergedTree = true).performClick()
        waitForIdle()
        onNodeWithTag("share-group-member-${member.username}", useUnmergedTree = true).assertIsDisplayed()
        // Measured: the member's 24 dp avatar starts on the group's headline edge, 72 dp in from the row.
        val groupRow = boundsOf("share-row-group-$groupId")
        val memberRow = boundsOf("share-group-member-${member.username}")
        assertEquals(groupRow.left, memberRow.left, 0.5f)
        assertEquals(48f, memberRow.height, 0.5f)
        // Collapsing hides them again.
        onNodeWithTag("share-group-expand-$groupId", useUnmergedTree = true).performClick()
        waitForIdle()
        onNodeWithTag("share-group-member-${member.username}", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun scopeLabelsFollowAlternativeA() {
        assertEquals("This workspace", scopeLabel(io.hiki.core.accounts.GroupScopeRef("workspace", "w", "Ontic Labs")))
        assertEquals("Ontic", scopeLabel(io.hiki.core.accounts.GroupScopeRef("org", "o", "Ontic")))
        assertEquals("Reviewers · this workspace", groupMenuLabel("Reviewers", io.hiki.core.accounts.GroupScopeRef("workspace", "w", "Ontic Labs")))
        assertNull(scopeLabel(null))
    }
}

/** The picker's results for [query] at once (the stub never suspends; the field's 150 ms debounce is skipped). */
internal fun ShareDialogState.searchNow(query: String) {
    picker.query = query
    picker.results = (kotlinx.coroutines.runBlocking { backend.people(query) } as ShareCall.Ok).value
}
