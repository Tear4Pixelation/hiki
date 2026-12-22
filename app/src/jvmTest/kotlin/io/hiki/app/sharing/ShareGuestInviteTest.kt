package io.hiki.app.sharing

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.PropertyAccess
import io.hiki.core.accounts.GuestRefusals
import io.hiki.core.accounts.SubjectKinds
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Guest invites and page-level "May add agents" in the share dialog (guest-accounts.md Q2, accounts.md 17, decided
 * 2026-11-30) over the TEMPORARY stub: an unknown name offers "Invite as guest" to someone who may invite; the invite
 * carries this page's share with the chosen level, property access and agents choice and shows its link once; the picker's and the rows'
 * agents dropdowns send `mayAddAgents`; and Agent always matches the people field's height (the user's bug).
 */
@OptIn(ExperimentalTestApi::class)
class ShareGuestInviteTest {
    private fun typeAndSubmit(state: ShareDialogState, text: String) {
        state.onQueryChange(text)
        state.submitQuery()
    }

    @Test
    fun anUnknownNameOffersAGuestInviteCarryingThePageShare() {
        val backend = StubShareBackend()
        val state = stubDialogState(backend)
        assertEquals(true, state.response?.mayInviteGuests)
        typeAndSubmit(state, "lukas.g")
        assertEquals("lukas.g", state.picker.unknownName)
        assertNull(state.picker.error, "no error: the invite is offered instead")

        state.guestInvites.open("lukas.g")
        val editor = assertNotNull(state.guestInvites.editor)
        assertEquals("lukas.g", editor.username, "a typed username is fixed")
        assertEquals(AccessLevel.View, editor.level)
        state.guestInvites.chooseLevel(AccessLevel.Edit)
        state.guestInvites.chooseAgents(true)
        editor.expiresInDays = 30
        editor.removeAfterDays = null
        state.guestInvites.create()

        val created = assertNotNull(editor.created)
        assertTrue(created.url.contains("/invite/"))
        val request = backend.guestInvites.single()
        assertEquals("lukas.g", request.username)
        assertEquals(30, request.expiresInDays)
        assertNull(request.removeAfter)
        val share = assertNotNull(request.share)
        assertEquals(StubShareBackend.BUDGET, share.pageId)
        assertEquals("edit", share.level)
        assertTrue(share.mayAddAgents)
        assertEquals("read", share.propertyAccess, "the guest default is sent")

        state.guestInvites.copy()
        assertEquals(created.url, (state.host as RecordingShareHost).copied.single())
        state.guestInvites.close()
        assertNull(state.guestInvites.editor)
        assertNull(state.picker.unknownName, "the picker is cleared once the link was shown")
    }

    @Test
    fun theInvitesPropertyAccessStartsAtTheGuestDefaultAndTheChoiceIsSent() {
        val backend = StubShareBackend()
        val state = stubDialogState(backend)
        state.guestInvites.open("lukas.g")
        val editor = assertNotNull(state.guestInvites.editor)
        assertEquals(PropertyAccessDefaults.guest, editor.propertyAccess)
        assertEquals(PropertyAccess.Read, editor.propertyAccess)
        // §1.10: a level pick keeps the menu open (the Properties panel follows), as in the picker.
        state.openMenu = OpenMenu.InviteLevel
        state.guestInvites.chooseLevel(AccessLevel.Edit)
        assertEquals(OpenMenu.InviteLevel, state.openMenu)
        state.guestInvites.choosePropertyAccess(PropertyAccess.Edit)
        assertEquals("Can edit", accessSummary(editor.level, editor.propertyAccess))
        state.guestInvites.choosePropertyAccess(PropertyAccess.Hidden)
        assertEquals("Can edit, properties hidden", accessSummary(editor.level, editor.propertyAccess))
        state.guestInvites.create()
        val share = assertNotNull(backend.guestInvites.single().share)
        assertEquals("edit", share.level)
        assertEquals("hidden", share.propertyAccess)
    }

    @Test
    fun theInviteLevelMenuShowsThePropertiesPanel() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val backend = StubShareBackend()
        val state = stubDialogState(backend)
        setContent { ShareDialogForTest(state, dark = false) }
        waitForIdle()
        state.guestInvites.open("lukas.g")
        waitForIdle()
        onNodeWithTag("share-invite-level").assertTextContains("Can view")
        onNodeWithTag("share-invite-level").performClick()
        waitForIdle()
        // Default Read: Can view properties checked; no Can edit properties below Can edit.
        onNodeWithTag(SharePropertiesTags.VIEW).assertIsDisplayed().assertIsOn()
        onNodeWithTag(SharePropertiesTags.EDIT).assertDoesNotExist()
        onNodeWithTag("share-level-edit").performClick()
        waitForIdle()
        onNodeWithTag(SharePropertiesTags.EDIT).assertIsDisplayed().assertIsOff()
        onNodeWithTag("share-invite-level").assertTextContains("Can edit, properties read-only")
        onNodeWithTag(SharePropertiesTags.EDIT).performClick()
        waitForIdle()
        onNodeWithTag("share-invite-level").assertTextContains("Can edit")
        state.openMenu = null
        waitForIdle()
        onNodeWithTag("share-invite-create").performClick()
        waitForIdle()
        val share = assertNotNull(backend.guestInvites.single().share)
        assertEquals("edit", share.level)
        assertEquals("edit", share.propertyAccess)
    }

    @Test
    fun anEmailLeavesTheUsernameToTheGuestAndATakenOneIsRefusedOnTheField() {
        val state = stubDialogState()
        state.guestInvites.open("lukas@example.org")
        val editor = assertNotNull(state.guestInvites.editor)
        assertEquals("", editor.username)
        editor.username = "anna.n"
        state.guestInvites.create()
        assertEquals("That username is taken", editor.usernameError)
        assertNull(editor.created)
    }

    @Test
    fun someoneWhoMayNotInviteSeesWhyInTheError() {
        val backend = StubShareBackend().also { it.guestInviteRefusal = GuestRefusals.GUEST_LIMIT_REACHED }
        val state = stubDialogState(backend)
        assertEquals(false, state.response?.mayInviteGuests)
        typeAndSubmit(state, "lukas.g")
        assertNull(state.picker.unknownName)
        assertEquals("No account @lukas.g on Ontic cloud. You've reached the limit of 20 guests", state.picker.error)
        // guest-accounts.md §13 ★D4: the entries still show, disabled with the reason; opening does nothing.
        assertTrue(state.inviteEntryShown)
        assertEquals("You've reached the limit of 20 guests", state.inviteDisabledReason)
        state.openGuestInvite("lukas.g")
        assertNull(state.guestInvites.editor)

        backend.guestInviteRefusal = GuestRefusals.MEMBERS_MAY_NOT_INVITE
        state.load()
        typeAndSubmit(state, "lukas.g")
        assertTrue(state.picker.error!!.endsWith("Your organization doesn't let members invite guests"), state.picker.error)
        assertEquals("Your organization doesn't let members invite guests", state.inviteDisabledReason)
    }

    @Test
    fun theInviteEntriesOpenTheInviteViewWithWhatWasTyped() {
        val state = stubDialogState()
        assertTrue(state.inviteEntryShown)
        assertNull(state.inviteDisabledReason)
        // The joined Invite button and the palette: nothing typed, the lede names nobody.
        state.openGuestInvite()
        assertEquals("", assertNotNull(state.guestInvites.editor).username)
        assertEquals("", state.guestInvites.editor!!.typed)
        state.guestInvites.close()
        // ★D5: text that isn't a valid username leaves the username empty, and the lede names it.
        state.openGuestInvite("to")
        assertEquals("", state.guestInvites.editor!!.username)
        assertEquals("to", state.guestInvites.editor!!.typed)
        state.guestInvites.close()
        state.openGuestInvite("@Lukas.G")
        assertEquals("lukas.g", state.guestInvites.editor!!.username)
    }

    @Test
    fun anEmailShowsTheInviteRowAtOnceWithoutSearching() {
        val backend = StubShareBackend()
        val state = stubDialogState(backend)
        state.onQueryChange("lukas@example.org")
        assertTrue(state.picker.resultsOpen, "the invite row shows at once")
        assertNull(state.picker.results, "no search: an email isn't a username")
        assertTrue(isEmailAddress(" a.b@c.de "))
        assertFalse(isEmailAddress("lukas.g"))
    }

    @Test
    fun theDialogOpensStraightOnTheInviteViewFromThePalette() {
        val state = ShareDialogState(
            backend = StubShareBackend(),
            page = budgetPage,
            host = RecordingShareHost(),
            scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Unconfined),
            titleOf = { null },
            now = { StubShareBackend.NOW },
        ).also {
            it.opensOnGuestInvite = true
            it.load()
        }
        assertEquals("", assertNotNull(state.guestInvites.editor).username)
        assertFalse(state.opensOnGuestInvite, "only once")
    }

    @Test
    fun invitesAreNotOfferedOnATypeShareOrWithoutGuests() {
        val state = stubDialogState(StubShareBackend().also { it.guestsAllowed = false })
        assertFalse(state.inviteEntryShown, "guests off: no reason from the server, no entry")
    }

    @Test
    fun theInviteButtonIsJoinedAfterAgentAndTheRowEndsTheSuggestions() {
        for ((width, height) in listOf(1440 to 900, 390 to 844)) {
            runDesktopComposeUiTest(width = width, height = height) {
                val state = stubDialogState()
                setContent { ShareDialogForTest(state, dark = false) }
                waitForIdle()
                val field = boundsOf("share-picker-field")
                val agent = boundsOf("share-agent-button")
                val invite = boundsOf("share-invite-button")
                assertTrue(abs(field.height - invite.height) < 0.5f, "at $width: field ${field.height}, Invite ${invite.height}")
                assertTrue(invite.left > agent.right, "at $width: Invite after Agent")
                assertTrue(abs(invite.width - 56f) < 0.5f, "at $width: Invite is a 56 dp icon button, was ${invite.width}")
                if (width < 600) assertTrue(abs(agent.width - 56f) < 0.5f, "on a phone Agent is a 56 dp icon button, was ${agent.width}")
                onNodeWithText("Add people, or invite someone new", useUnmergedTree = true).assertExists()

                // The suggestions end with the invite row, with matches too; it opens the view with the username.
                state.onQueryChange("mira")
                waitUntil(timeoutMillis = 3_000) { state.picker.resultsOpen }
                waitForIdle()
                onNodeWithTag("share-picker-result-mira.k").assertIsDisplayed()
                onNodeWithTag("share-picker-invite-row").assertTextContains("Invite “mira” as a guest…", substring = true)
                onNodeWithTag("share-picker-invite-row").assertIsEnabled().performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
                waitForIdle()
                assertEquals("mira", assertNotNull(state.guestInvites.editor, "at $width").username)
                state.guestInvites.close()
                state.onQueryChange("")
                waitForIdle()

                onNodeWithTag("share-invite-button", useUnmergedTree = true).performClick()
                waitForIdle()
                onNodeWithTag("share-invite-lede", useUnmergedTree = true).assertTextContains("For someone who isn't on", substring = true)
            }
        }
    }

    @Test
    fun disabledEntriesSayWhy() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val state = stubDialogState(StubShareBackend().also { it.guestInviteRefusal = GuestRefusals.MEMBERS_MAY_NOT_INVITE })
        setContent { ShareDialogForTest(state, dark = false) }
        waitForIdle()
        onNodeWithTag("share-invite-button", useUnmergedTree = true).performClick()
        waitForIdle()
        assertNull(state.guestInvites.editor, "disabled")
        state.onQueryChange("lukas@example.org")
        waitForIdle()
        onNodeWithTag("share-picker-invite-row").assertTextContains("Your organization doesn't let members invite guests", substring = true)
        onNodeWithTag("share-picker-invite-row").assertTextContains("Invite lukas@example.org as a guest…", substring = true)
    }

    @Test
    fun thePickersAgentsChoiceIsSentWithTheShare() {
        val backend = StubShareBackend()
        val state = stubDialogState(backend)
        typeAndSubmit(state, "mira")
        assertTrue(state.pickerAgentsShown)
        state.choosePickerAgents(true)
        state.sharePicked()
        val command = backend.appliedCommands.last().single()
        assertEquals(true, command.mayAddAgents)
        val mira = state.response!!.people.first { it.subject.id == StubShareBackend.MIRA }
        assertEquals(true, mira.mayAddAgents)
    }

    @Test
    fun aRowsAgentsDropdownSetsTheFlagWithItsLevelAndUndoTakesItBack() {
        val host = RecordingShareHost().also { it.useActions = true }
        val backend = StubShareBackend()
        val state = stubDialogState(backend, host = host)
        val anna = state.response!!.people.first { it.subject.id == StubShareBackend.ANNA }
        assertEquals(false, anna.mayAddAgents)
        state.setPersonAgents(anna, true)
        val sent = backend.appliedCommands.first().single()
        assertEquals(SubjectKinds.USER, sent.subject.kind)
        assertEquals(anna.level, sent.level, "the row's level is kept")
        assertEquals(true, sent.mayAddAgents)
        assertEquals("Anna can add their agents here" to null, host.snackbars.first())

        state.setPersonAgents(state.response!!.people.first { it.subject.id == StubShareBackend.ANNA }, false)
        assertEquals("Anna can no longer add agents here" to "Undo", host.snackbars[1])
        assertEquals(true, state.response!!.people.first { it.subject.id == StubShareBackend.ANNA }.mayAddAgents, "Undo gave it back")
    }

    @Test
    fun theAgentButtonAlwaysMatchesThePeopleFieldsHeight() {
        for ((width, height) in listOf(1440 to 900, 390 to 844)) {
            runDesktopComposeUiTest(width = width, height = height) {
                val state = stubDialogState()
                setContent { ShareDialogForTest(state, dark = false) }
                waitForIdle()
                fun check(label: String) {
                    val field = boundsOf("share-picker-field")
                    val button = boundsOf("share-agent-button")
                    assertTrue(abs(field.height - button.height) < 0.5f, "$label at $width: field ${field.height}, Agent ${button.height}")
                    assertTrue(abs(field.top - button.top) < 0.5f, "$label at $width: tops ${field.top}, ${button.top}")
                    assertTrue(button.left >= field.right, "$label at $width: Agent after the field")
                }
                check("empty")
                // A chip makes the field taller; Agent follows.
                typeAndSubmit(state, "mira")
                waitForIdle()
                check("with a chip")
                // The add flow's action row: the level, then the agents dropdown, then Cancel and Share.
                onNodeWithTag("share-picker-agents", useUnmergedTree = true).assertIsDisplayed()
                val level = boundsOf("share-picker-level")
                val agents = boundsOf("share-picker-agents")
                assertTrue(agents.left > level.left, "agents right of the level at $width")
            }
        }
    }

    @Test
    fun theInviteFlowInTheDialog() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val backend = StubShareBackend()
        val state = stubDialogState(backend)
        setContent { ShareDialogForTest(state, dark = false) }
        waitForIdle()
        // Anna (a guest) has her own agents dropdown beside her level.
        onNodeWithTag("share-agents-${StubShareBackend.ANNA}").assertTextContains("No agents")
        typeAndSubmit(state, "lukas.g")
        waitForIdle()
        onNodeWithTag("share-picker-invite").assertIsDisplayed()
        onNodeWithTag("share-picker-invite-guest").performClick()
        waitForIdle()
        onNodeWithTag("share-invite-zone").assertIsDisplayed()
        onNodeWithTag("share-invite-lede", useUnmergedTree = true).assertTextContains("isn't on", substring = true)
        onNodeWithTag("share-invite-level").assertTextContains("Can view")
        onNodeWithTag("share-invite-agents").assertTextContains("No agents")
        onNodeWithTag("share-invite-create").performClick()
        waitForIdle()
        onNodeWithTag("share-invite-url").assertIsDisplayed()
        onNodeWithTag("share-invite-once").assertIsDisplayed()
        onNodeWithTag("share-invite-done").performClick()
        waitForIdle()
        assertNull(state.guestInvites.editor)
        assertFalse(backend.guestInvites.isEmpty())
        onNodeWithTag("share-people-zone").assertIsDisplayed()
    }
}
