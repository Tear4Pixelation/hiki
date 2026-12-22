package io.hiki.app.sharing

import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.runDesktopComposeUiTest
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Offline (ui-share.md "Offline"): "You're offline. Sharing needs a connection." sits in the middle of the people
 * zone, vertically and horizontally, on the card and on the phone. Screenshots go to build/share-screenshots.
 */
@OptIn(ExperimentalTestApi::class)
class ShareOfflineUiTest {
    private val shots = File(System.getenv("HIKI_SHARE_SHOTS") ?: "build/share-screenshots").apply { mkdirs() }

    private fun ComposeUiTest.save(name: String) {
        waitForIdle()
        ImageIO.write(onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage(), "png", File(shots, "compose-$name.png"))
    }

    private fun ComposeUiTest.assertCentred(zoneTag: String) {
        val zone = boundsOf(zoneTag)
        val text = boundsOf("share-load-error")
        println("MEASURE | offline zone ${zone.top}-${zone.bottom} | text ${text.top}-${text.bottom}")
        assertTrue(text.top >= zone.top && text.bottom <= zone.bottom, "the message is inside the zone")
        assertTrue(abs(text.center.y - zone.center.y) <= 0.5f, "the message is vertically centred: ${text.center.y} vs ${zone.center.y}")
        assertTrue(abs(text.center.x - zone.center.x) <= 0.5f, "the message is horizontally centred: ${text.center.x} vs ${zone.center.x}")
    }

    @Test
    fun theOfflineMessageIsCentredInThePeopleZone() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val state = stubDialogState(StubShareBackend(offline = true))
        setContent { ShareDialogForTest(state, dark = false) }
        waitForIdle()
        assertTrue(state.load is ShareLoad.Failed, "offline: the dialog failed to load")
        assertCentred("share-people-zone")
        save("offline")
    }

    @Test
    fun theOfflineMessageIsCentredOnThePhone() = runDesktopComposeUiTest(width = 412, height = 900) {
        val state = stubDialogState(StubShareBackend(offline = true))
        setContent { ShareDialogForTest(state, dark = false) }
        waitForIdle()
        assertCentred("share-people-zone")
        save("offline-phone")
    }
}
