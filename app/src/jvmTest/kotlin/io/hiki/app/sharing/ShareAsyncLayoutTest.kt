package io.hiki.app.sharing

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import io.hiki.app.theme.HikiTheme
import io.hiki.app.properties.LocalReducedMotion
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.hiki.core.accounts.ShareDialogResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The card's content-driven height (ui-share.md §1.1a) when the dialog's data arrives **after** the dialog opened, with
 * the real motion (the server's answers take a moment; the synchronous stub of the other layout tests hid this): the card
 * grows to its content and the people zone shows its picker and rows.
 */
@OptIn(ExperimentalTestApi::class)
class ShareAsyncLayoutTest {
    /** The stub, answering the dialog after [delayMillis] (as a server does). */
    private class SlowBackend(private val stub: StubShareBackend, private val delayMillis: Long) : ShareBackend by stub {
        override suspend fun shareDialog(pageId: String): ShareCall<ShareDialogResponse> {
            delay(delayMillis)
            return stub.shareDialog(pageId)
        }
    }

    @Test
    fun theCardGrowsToItsContentWhenTheDataArrivesLater() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val state = ShareDialogState(
            backend = SlowBackend(StubShareBackend(), 400),
            page = budgetPage,
            host = RecordingShareHost(),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            titleOf = stubTitles::get,
            now = { StubShareBackend.NOW },
        ).also { it.load() }
        setContent {
            HikiTheme(darkTheme = false) {
                CompositionLocalProvider(LocalReducedMotion provides false) {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainer)) {
                        ShareDialog(state, onClose = {}, snackbars = remember { SnackbarHostState() })
                    }
                }
            }
        }
        waitUntil(timeoutMillis = 10_000) { state.response != null }
        mainClock.advanceTimeBy(3_000)
        waitForIdle()
        val card = boundsOf("share-card")
        val people = boundsOf("share-people-zone")
        val picker = boundsOf("share-picker")
        println("async card ${card.height} people ${people.height} picker ${picker.top}-${picker.bottom}")
        assertTrue(card.height >= 600f, "the card grew to its content (reference 632): ${card.height}")
        assertTrue(picker.top >= people.top && picker.bottom <= people.bottom, "the picker is inside the people zone")
    }

    /** A fresh personal workspace: only "You", no people and no links (the browser run's first dialog). */
    private class MinimalBackend(private val stub: StubShareBackend) : ShareBackend by stub {
        override suspend fun shareDialog(pageId: String): ShareCall<ShareDialogResponse> {
            delay(300)
            val full = (stub.shareDialog(pageId) as ShareCall.Ok).value
            return ShareCall.Ok(full.copy(people = emptyList(), typeShares = emptyList(), links = emptyList(), typesSharedAlong = emptyList()))
        }
    }

    @Test
    fun aDialogWithOnlyYouShowsEveryRow() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val state = ShareDialogState(
            backend = MinimalBackend(StubShareBackend()),
            page = budgetPage,
            host = RecordingShareHost(),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
            titleOf = stubTitles::get,
            now = { StubShareBackend.NOW },
        ).also { it.load() }
        setContent {
            HikiTheme(darkTheme = false) {
                CompositionLocalProvider(LocalReducedMotion provides false) {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainer)) {
                        ShareDialog(state, onClose = {}, snackbars = remember { SnackbarHostState() })
                    }
                }
            }
        }
        waitUntil(timeoutMillis = 10_000) { state.response != null }
        mainClock.advanceTimeBy(3_000)
        waitForIdle()
        val people = boundsOf("share-people-zone")
        val list = boundsOf("share-people-zone-list")
        val you = boundsOf("share-row-you")
        println("minimal people ${people.top}-${people.bottom} list ${list.top}-${list.bottom} you ${you.top}-${you.bottom}")
        assertTrue(you.bottom <= people.bottom - 16f, "the You row isn't clipped: you ${you.bottom}, zone ${people.bottom}")
    }
}
