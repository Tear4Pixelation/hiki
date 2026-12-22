package io.hiki.app.sharing

import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.hiki.core.access.AccessLevel
import io.hiki.core.accounts.PersonKinds
import io.hiki.core.accounts.PersonSummary
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The picker's action row on a phone (ui-share.md §1.3, "Phone width"): with a long level label ("Can edit, properties
 * read-only", a guest picked) Share and Cancel keep their full size and wrap to a line of their own, end-aligned, and
 * the label stays whole. At 360 and 402 dp, light and dark; screenshots go to build/share-screenshots.
 */
@OptIn(ExperimentalTestApi::class)
class SharePickerPhoneScreenshotTest {
    private val shots = File(System.getenv("HIKI_SHARE_SHOTS") ?: "build/share-screenshots").apply { mkdirs() }

    private fun ComposeUiTest.save(name: String) {
        waitForIdle()
        ImageIO.write(onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage(), "png", File(shots, "compose-$name.png"))
    }

    @Test
    fun aLongLevelLabelWrapsTheActionsInsteadOfSqueezingShare() {
        val natural = levelNaturalWidth()
        for (width in listOf(360, 402)) {
            for (dark in listOf(false, true)) {
                runDesktopComposeUiTest(width = width, height = 800) {
                    val state = stubDialogState()
                    setContent { ShareDialogForTest(state, dark = dark) }
                    waitForIdle()
                    // A guest (outside the workspace) at Can edit: the button names the property access too.
                    state.pick(PersonSummary(StubShareBackend.SAM, "sam.reed", "Sam Reed", PersonKinds.USER))
                    waitForIdle()
                    state.choosePickerLevel(AccessLevel.Edit)
                    state.openMenu = null
                    waitForIdle()
                    onNodeWithTag("share-picker-level", useUnmergedTree = true).assertExists()
                    val row = boundsOf("share-picker-actions")
                    val level = boundsOf("share-picker-level")
                    val share = boundsOf("share-picker-share")
                    val label = accessSummary(AccessLevel.Edit, PropertyAccessDefaults.guest)
                    assertEquals("Can edit, properties read-only", label)
                    // Share at its natural size: a 40 dp FilledTonal, 24 dp padding each side around "Share" (≥ 70 dp).
                    assertEquals(40f, share.height, 0.5f, "Share height at $width")
                    assertTrue(share.width >= 70f, "Share squeezed to ${share.width} dp at $width")
                    assertEquals(width - 24f, share.right, 0.5f, "Share on the end edge (16 dp margin + 8 dp row padding) at $width")
                    assertTrue(row.right >= share.right - 0.5f)
                    // The level label isn't cut: the button is as wide as at a desktop width (measured below).
                    assertTrue(share.top >= level.bottom + 7.5f, "Cancel and Share wrap below the level button at $width")
                    assertTrue(level.width >= natural - 0.5f, "level label cut to ${level.width} dp at $width")
                    save("phone-picker-${width}-${if (dark) "dark" else "light"}")
                }
            }
        }
    }

    /** The level button's width with "Can edit, properties read-only" where nothing constrains it (1440 dp). */
    private fun levelNaturalWidth(): Float {
        var measured = 0f
        runDesktopComposeUiTest(width = 1440, height = 900) {
            val state = stubDialogState()
            setContent { ShareDialogForTest(state, dark = false) }
            waitForIdle()
            state.pick(PersonSummary(StubShareBackend.SAM, "sam.reed", "Sam Reed", PersonKinds.USER))
            waitForIdle()
            state.choosePickerLevel(AccessLevel.Edit)
            state.openMenu = null
            waitForIdle()
            measured = boundsOf("share-picker-level").width
        }
        return measured
    }
}
