package io.hiki.app.shell

import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.hiki.app.sync.SyncIndicator
import io.hiki.app.theme.HikiTheme
import kotlin.test.Test

/**
 * The sync icon through a workspace switch (user, 2026-12-01): it keeps the last shell's state while the new session
 * passes through short-lived states (no blink timed with the animation), but a state that lasts (offline, a problem)
 * shows within a second, and after the first seconds every change shows at once.
 */
@OptIn(ExperimentalTestApi::class)
class SwitchSyncIndicatorTest {
    @Test
    fun shortLivedStatesAfterASwitchDontShowButLastingOnesDo() = runDesktopComposeUiTest {
        val motion = WorkspaceSwitchMotion().apply { memory.syncIndicator = SyncIndicator.Synced }
        var live by mutableStateOf(SyncIndicator.Synced)
        var switched by mutableStateOf(false)
        mainClock.autoAdvance = false
        setContent {
            HikiTheme {
                motion.Bind(reduced = true)
                // As the platforms do: the exit before the next workspace's shell composes.
                LaunchedEffect(Unit) {
                    // After the first frame, as in the app: the motion is bound by then.
                    androidx.compose.runtime.withFrameNanos { }
                    motion.exit()
                    switched = true
                }
                if (switched) {
                    val shown = rememberSwitchSettledIndicator(live, motion)
                    Text(shown?.name.orEmpty(), Modifier.testTag("shown"))
                }
            }
        }
        mainClock.advanceTimeBy(500)
        onNodeWithTag("shown").assertTextEquals("Synced")

        // The first sync runs for a moment: the icon stays.
        live = SyncIndicator.Syncing
        repeat(20) {
            mainClock.advanceTimeBy(20)
            onNodeWithTag("shown").assertTextEquals("Synced")
        }
        live = SyncIndicator.Synced
        mainClock.advanceTimeBy(1_200)
        onNodeWithTag("shown").assertTextEquals("Synced")

        // Offline that lasts shows within a second, even right after the switch.
        live = SyncIndicator.Offline
        mainClock.advanceTimeBy(300)
        onNodeWithTag("shown").assertTextEquals("Synced")
        mainClock.advanceTimeBy(900)
        onNodeWithTag("shown").assertTextEquals("Offline")

        // After the first seconds, every change shows at once.
        mainClock.advanceTimeBy(SYNC_SETTLE_WINDOW_MILLIS)
        live = SyncIndicator.Syncing
        mainClock.advanceTimeByFrame()
        onNodeWithTag("shown").assertTextEquals("Syncing")
    }
}
