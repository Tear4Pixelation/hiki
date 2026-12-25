package io.hiki.app.spelling

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.settings.SpellingFixture
import io.hiki.app.theme.HikiTheme
import io.hiki.app.ui.snackbar.HikiSnackbarHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The question and its progress in the app's snackbar (docs/ui-spelling.md "The question (web)"). */
@OptIn(ExperimentalTestApi::class)
class SpellDownloadSnackbarUiTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val hostState = SnackbarHostState()

    @AfterTest
    fun cleanUp() = scope.cancel()

    private fun ComposeUiTest.show(fixture: SpellingFixture, compact: Boolean = false) {
        setContent {
            HikiTheme(darkTheme = false) {
                fixture.Provide {
                    Box(Modifier.size(600.dp, 300.dp)) {
                        HikiSnackbarHost(hostState, Modifier.align(Alignment.BottomCenter), standing = spellDownloadSnackbar(compact))
                    }
                }
            }
        }
        waitForIdle()
    }

    private fun ComposeUiTest.isShown(text: String) = runCatching { onNodeWithText(text).assertIsDisplayed() }.isSuccess

    private fun ComposeUiTest.waitFor(text: String) = waitUntil(text, timeoutMillis = 5_000) { isShown(text) }

    @Test
    fun askedDownloadedAndGone() = runComposeUiTest {
        val fixture = SpellingFixture()
        show(fixture)
        onNodeWithText("Not now").assertDoesNotExist()
        fixture.languages.userTyped()
        waitFor("Check spelling in English and German?")
        waitFor("6.8 MB")
        onNodeWithText("Download").performClick()
        fixture.engine.setState("en", SpellLanguageState.Downloading(1f))
        fixture.engine.setState("de", SpellLanguageState.Downloading(0f))
        waitFor("Downloading English and German")
        waitFor("55 %")
        fixture.engine.finish("en")
        fixture.engine.finish("de")
        waitForIdle()
        waitUntil(timeoutMillis = 5_000) { !isShown("Cancel") }
        onNodeWithText("Downloading English and German").assertDoesNotExist()
    }

    @Test
    fun cancelStopsTheTransfer() = runComposeUiTest {
        val fixture = SpellingFixture()
        show(fixture, compact = true)
        fixture.languages.userTyped()
        waitFor("Check spelling?")
        onNodeWithText("Download").performClick()
        waitFor("Cancel")
        onNodeWithText("Cancel").performClick()
        waitForIdle()
        assertEquals(listOf("en", "de"), fixture.engine.cancelled)
        onNodeWithText("Cancel").assertDoesNotExist()
    }

    @Test
    fun aFailureOffersToTryAgain() = runComposeUiTest {
        val fixture = SpellingFixture()
        show(fixture)
        fixture.languages.userTyped()
        waitFor("Download")
        onNodeWithText("Download").performClick()
        fixture.engine.finish("en")
        fixture.engine.finish("de", isInstalled = false)
        waitFor("Couldn’t download German")
        onNodeWithText("Try again").performClick()
        waitFor("Downloading German")
        assertEquals(listOf("en", "de", "de"), fixture.engine.downloads)
        fixture.engine.finish("de", isInstalled = false)
        waitFor("Later")
        onNodeWithText("Later").performClick()
        waitForIdle()
        onNodeWithText("Later").assertDoesNotExist()
        assertNull(fixture.languages.question.value)
    }

    @Test
    fun waitsForUndoAndGivesWayToIt() = runComposeUiTest {
        val fixture = SpellingFixture()
        scope.launch { hostState.showSnackbar("Moved to trash", "Undo", duration = SnackbarDuration.Indefinite) }
        waitUntil { hostState.currentSnackbarData != null }
        show(fixture)
        fixture.languages.userTyped()
        mainClock.advanceTimeBy(2_000)
        onNodeWithText("Undo").assertIsDisplayed()
        onNodeWithText("Not now").assertDoesNotExist()
        assertNull(fixture.languages.answerFor("en"))
        val nextDevice = fixture.languages.question.value
        assertNotNull(nextDevice)

        hostState.currentSnackbarData?.dismiss()
        waitFor("Not now")

        // Another one comes while it asks: at once, and the question returns afterwards.
        scope.launch { hostState.showSnackbar("Page deleted", "Undo", duration = SnackbarDuration.Indefinite) }
        waitFor("Undo")
        waitUntil(timeoutMillis = 5_000) { !isShown("Not now") }
        assertEquals("Page deleted", hostState.currentSnackbarData?.visuals?.message)
        hostState.currentSnackbarData?.dismiss()
        waitFor("Not now")
        onNodeWithText("Not now").performClick()
        waitForIdle()
        onNodeWithText("Not now").assertDoesNotExist()
        assertEquals(SpellLanguageAnswer.NotNow, fixture.languages.answerFor("en"))
    }

    @Test
    fun aFoundLanguageAndAnUpdate() = runComposeUiTest {
        val fixture = SpellingFixture(FakeSpellEngine(notDownloaded = setOf("fr")), locales = listOf("de"))
        fixture.engine.offerUpdate("de")
        show(fixture)
        fixture.languages.pageWrittenIn("page", listOf("fr"))
        fixture.languages.userTyped()
        waitFor("Check French too?")
        onNodeWithText("Not now").performClick()
        waitFor("Update spelling for German?")
        waitFor("2.7 MB")
        onNodeWithText("Update").performClick()
        waitForIdle()
        assertEquals(listOf("de"), fixture.engine.updated)
        assertEquals(emptyList(), fixture.engine.downloads)
    }
}
