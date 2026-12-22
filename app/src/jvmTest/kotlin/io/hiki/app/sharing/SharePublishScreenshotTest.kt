package io.hiki.app.sharing

import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.hiki.app.publish.PublishAvailability
import io.hiki.app.publish.PublishRole
import io.hiki.app.publish.StubPublishBackend
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test

/**
 * Review screenshots of the Publish tab (docs/publish.md §1) for comparison with Protiki/publish/publish.html:
 * split, stacked and phone; published, the update form, a first publish, versions, read-only and off; light and dark.
 * Written to build/share-screenshots (or HIKI_SHARE_SHOTS) as compose-publish-*.png.
 */
@OptIn(ExperimentalTestApi::class)
class SharePublishScreenshotTest {
    private val shots = File(System.getenv("HIKI_SHARE_SHOTS") ?: "build/share-screenshots").apply { mkdirs() }

    private fun ComposeUiTest.save(name: String) {
        waitForIdle()
        ImageIO.write(onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage(), "png", File(shots, "compose-publish-$name.png"))
    }

    private fun stateFor(backend: StubPublishBackend): ShareDialogState = ShareDialogState(
        backend = StubShareBackend(),
        page = SharedPageInfo("p-docs", "Hiki docs", "Ontic Labs"),
        host = RecordingShareHost(),
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
        titleOf = stubTitles::get,
        now = { StubShareBackend.NOW },
        publishBackend = backend,
    ).also { it.load() }

    private fun shoot(width: Int, height: Int, name: String, backend: () -> StubPublishBackend = { StubPublishBackend(now = { StubShareBackend.NOW }) }, prepare: (ShareDialogState) -> Unit = {}) {
        for (dark in listOf(false, true)) runDesktopComposeUiTest(width = width, height = height) {
            val state = stateFor(backend())
            state.selectTab(ShareTab.Publish)
            prepare(state)
            setContent { ShareDialogForTest(state, dark) }
            save("$name-${width}x$height-${if (dark) "dark" else "light"}")
        }
    }

    @Test
    fun published() {
        shoot(1440, 900, "split-published")
        shoot(760, 900, "stacked-published")
        shoot(400, 860, "phone-published")
    }

    @Test
    fun versions() = shoot(1440, 900, "split-versions") { it.publish!!.side = PublishSide.Versions }

    @Test
    fun updateForm() {
        shoot(1440, 900, "split-form") { it.publish!!.startForm() }
        shoot(400, 860, "phone-form") { it.publish!!.startForm() }
    }

    @Test
    fun siteDialog() = shoot(1440, 900, "split-site-dialog") { it.publish!!.editSite() }

    @Test
    fun firstPublish() = shoot(1440, 900, "split-first", backend = { StubPublishBackend(seedPublished = false, now = { StubShareBackend.NOW }) })

    @Test
    fun readOnlyAndOff() {
        shoot(1440, 900, "split-readonly", backend = { StubPublishBackend(role = PublishRole.ReadOnly, now = { StubShareBackend.NOW }) })
        shoot(1440, 900, "split-off", backend = { StubPublishBackend(availability = PublishAvailability.Off("workspaceOff"), seedPublished = false, now = { StubShareBackend.NOW }) })
    }

    @Test
    fun linksZoneRow() {
        for (dark in listOf(false, true)) runDesktopComposeUiTest(width = 1440, height = 900) {
            val state = stateFor(StubPublishBackend(now = { StubShareBackend.NOW }))
            setContent { ShareDialogForTest(state, dark) }
            save("split-links-row-1440x900-${if (dark) "dark" else "light"}")
        }
    }
}
