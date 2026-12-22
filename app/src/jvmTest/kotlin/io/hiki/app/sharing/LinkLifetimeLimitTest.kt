package io.hiki.app.sharing

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import io.hiki.app.settings.DateFormat
import io.hiki.app.settings.HikiDateTime
import io.hiki.app.settings.TimeFormat
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The server's longest link lifetime (ui-share.md §1.7, the user 2026-11-30): a link without an expiry, or with a later
 * one, opens "Links expire on this server"; "Expire on <date>" saves it expiring on the latest allowed day, Cancel
 * saves nothing.
 */
class LinkLifetimeLimitTest {
    private val day = 86_400_000L
    private val latest = StubShareBackend.NOW + 30 * day

    @AfterTest
    fun resetFormats() = HikiDateTime.use(DateFormat.System, TimeFormat.System)

    private fun budgetLinks(backend: StubShareBackend) = (backend.let { kotlinx.coroutines.runBlocking { it.shareDialog(StubShareBackend.BUDGET) } } as ShareCall.Ok).value.links

    @Test
    fun aNewLinkWithoutExpiryPromptsAndConfirmSavesItExpiringOnTheLatestDay() {
        val backend = StubShareBackend(maxLifetimeDays = 30)
        val state = stubDialogState(backend)
        val before = budgetLinks(backend).size
        state.openNewLink()
        state.createLink()
        assertEquals(ShareSmallDialog.LinkLifetimeLimit(30, latest), state.smallDialog)
        assertNull(state.linkEditor!!.createdUrl, "nothing saved while the prompt is open")
        assertEquals(before, budgetLinks(backend).size)

        state.confirmLifetimeLimit()
        assertNull(state.smallDialog)
        assertTrue(state.linkEditor!!.createdUrl != null)
        val created = budgetLinks(backend).single { it.linkId == state.linkEditor!!.linkId }
        assertEquals(latest, created.expiresAt)
    }

    @Test
    fun aTooLateChoiceOnANewLinkPromptsAndCancelSavesNothing() {
        val backend = StubShareBackend(maxLifetimeDays = 5)
        val state = stubDialogState(backend)
        val before = budgetLinks(backend).size
        state.openNewLink()
        state.toggleExpiry(true)
        state.chooseExpiry(ExpiryChoice.Week)
        state.createLink()
        assertIs<ShareSmallDialog.LinkLifetimeLimit>(state.smallDialog)
        state.closeSmallDialog()
        assertNull(state.smallDialog)
        assertNull(state.linkEditor!!.createdUrl)
        assertEquals(before, budgetLinks(backend).size)
    }

    @Test
    fun switchingOffAnExistingLinksExpiryPromptsAndKeepsItUntilConfirmed() {
        val backend = StubShareBackend(maxLifetimeDays = 30)
        val state = stubDialogState(backend)
        val link = state.response!!.links.single { it.linkId == "l1" }
        val expiry = link.expiresAt
        state.openLinkSettings(link)
        state.toggleExpiry(false)
        assertIs<ShareSmallDialog.LinkLifetimeLimit>(state.smallDialog)
        assertTrue(state.linkEditor!!.expiresOn, "Cancel leaves the link unchanged")
        state.closeSmallDialog()
        assertEquals(expiry, budgetLinks(backend).single { it.linkId == "l1" }.expiresAt)

        state.toggleExpiry(false)
        state.confirmLifetimeLimit()
        assertEquals(latest, budgetLinks(backend).single { it.linkId == "l1" }.expiresAt)
        assertEquals(latest, state.linkEditor!!.expiresAt)
    }

    @Test
    fun aLimitSetAfterTheDialogLoadedPromptsOnTheServersRefusal() {
        val backend = StubShareBackend()
        val host = RecordingShareHost()
        val state = stubDialogState(backend, host = host)
        assertNull(state.response!!.linkRules!!.maxLifetimeDays)
        backend.maxLifetimeDays = 30
        state.openNewLink()
        state.createLink()
        assertEquals(ShareSmallDialog.LinkLifetimeLimit(30, latest), state.smallDialog)
        assertTrue(host.snackbars.isEmpty(), "${host.snackbars}")
        state.confirmLifetimeLimit()
        assertEquals(latest, budgetLinks(backend).single { it.linkId == state.linkEditor!!.linkId }.expiresAt)
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun theDialogNamesTheLimitAndTheDateInTheAccountsFormat() = runComposeUiTest {
        HikiDateTime.use(DateFormat.Iso, TimeFormat.TwentyFourHour)
        val backend = StubShareBackend(maxLifetimeDays = 30)
        val state = stubDialogState(backend)
        state.openNewLink()
        state.createLink()
        setContent { ShareDialogForTest(state, dark = false) }
        onNodeWithTag("share-lifetime-title", useUnmergedTree = true).assertTextEquals("Links expire on this server")
        onNodeWithText("This server lets links last at most 30 days.", useUnmergedTree = true).assertIsDisplayed()
        val date = HikiDateTime.dayOf(latest).iso
        onNodeWithText("Expire on $date", useUnmergedTree = true).assertIsDisplayed()
        onNodeWithTag("share-lifetime-confirm").performClick()
        waitForIdle()
        assertNull(state.smallDialog)
        assertEquals(latest, budgetLinks(backend).single { it.linkId == state.linkEditor!!.linkId }.expiresAt)
    }
}
