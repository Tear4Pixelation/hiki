package io.hiki.app.update

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The too-old dialog's states and texts (docs/update-flow.md §4.4, mockups/update-flow.html). */
class UpdateDialogModelTest {
    private val oldApp = Release("26.11.1.1", "2026-11-27")
    private val server = ServerUpdateInfo("https://hronopik.de", Release("26.12.4.0", "2026-12-02"))
    private val serverWithDownloads = server.copy(downloads = mapOf("android" to "/download/android", "desktopLinux" to "/download/desktop-linux"))

    private fun outOfDate(platform: UpdatePlatform?, info: ServerUpdateInfo = server, kind: DesktopInstallKind? = null) =
        updateDialogState(UpdateNeed.AppTooOld, platform, info, app = oldApp, desktopInstallKind = kind) as UpdateDialogState.OutOfDate

    @Test
    fun outOfDateSaysHowManyDaysAndWhatTheButtonDoesPerPlatform() {
        val web = outOfDate(UpdatePlatform.Web)
        assertEquals(5, web.daysBehind)
        assertEquals(UpdateAction.UpdateNow, web.action)
        assertEquals("Update Hiki to keep syncing", UpdateTexts.title(web))
        assertEquals(
            "This version of Hiki is 5 days older than the one on hronopik.de. Sync is paused until you update. " +
                "Your changes stay on this device and sync after the update.",
            UpdateTexts.body(web),
        )
        assertEquals("Hiki 26.11.1.1 · 27 Nov 2026", UpdateTexts.releaseLine(web.app))
        assertEquals("Hiki 26.12.4.0 · 2 Dec 2026", UpdateTexts.releaseLine(web.server.release))
        assertEquals(UpdateAction.DownloadAndroid("https://hronopik.de/download/android"), outOfDate(UpdatePlatform.Android, serverWithDownloads).action)
        assertEquals(
            UpdateAction.DesktopSteps("https://hronopik.de/download/desktop-linux", DesktopInstallKind.Script),
            outOfDate(UpdatePlatform.Desktop, serverWithDownloads, DesktopInstallKind.Script).action,
        )
    }

    @Test
    fun androidWithoutTheApkOnTheServerHasNoDownloadButton() {
        val android = outOfDate(UpdatePlatform.Android)
        assertEquals(UpdateAction.AskServerAdmin, android.action)
        assertEquals("Ask whoever runs hronopik.de for the new version of Hiki.", UpdateTexts.note(android))
        assertEquals(UpdateAction.DesktopSteps(null, DesktopInstallKind.Unknown), outOfDate(UpdatePlatform.Desktop).action)
    }

    @Test
    fun anOlderServerWithoutDatesStillExplains() {
        val unknown = outOfDate(UpdatePlatform.Web, ServerUpdateInfo("https://hronopik.de", Release(null, null)))
        assertNull(unknown.daysBehind)
        assertTrue(UpdateTexts.body(unknown).startsWith("This version of Hiki is older than the one on hronopik.de."))
        assertEquals("Version unknown", UpdateTexts.releaseLine(unknown.server.release))
    }

    @Test
    fun theWebFollowsItsDownloadOnceStarted() {
        fun web(update: WebBuildUpdate, declined: Boolean = false) =
            updateDialogState(UpdateNeed.AppTooOld, UpdatePlatform.Web, server, app = oldApp, webUpdate = update, webUpdateStarted = true, webUpdateDeclined = declined)
        val starting = assertIs<UpdateDialogState.Updating>(web(WebBuildUpdate.Idle))
        assertEquals("Updating Hiki", UpdateTexts.title(starting))
        assertNull(UpdateTexts.progress(starting.loadedBytes, starting.totalBytes))
        val halfway = assertIs<UpdateDialogState.Updating>(web(WebBuildUpdate.Downloading(2_600_000, 4_900_000)))
        assertEquals("2.6 of 4.9 MB", UpdateTexts.progress(halfway.loadedBytes, halfway.totalBytes))
        val done = assertIs<UpdateDialogState.Updating>(web(WebBuildUpdate.Downloading(4_900_000, 4_900_000)))
        assertTrue(done.restarting)
        assertEquals("Restarting Hiki…", UpdateTexts.title(done))
        assertIs<UpdateDialogState.Failed>(web(WebBuildUpdate.Failed))
        assertIs<UpdateDialogState.Failed>(web(WebBuildUpdate.Idle, declined = true))
    }

    @Test
    fun theServerTooOldTellsAdminsWhereToGoAndMembersWhomToTell() {
        val olderServer = ServerUpdateInfo("https://hronopik.de", Release("26.11.3.1", "2026-11-28"))
        val thisApp = Release("26.12.4.0", "2026-12-02")
        val member = updateDialogState(UpdateNeed.ServerTooOld, UpdatePlatform.Web, olderServer, app = thisApp) as UpdateDialogState.ServerOutOfDate
        assertEquals(4, member.daysBehind)
        assertEquals("The server needs an update", UpdateTexts.title(member))
        assertEquals("Let whoever runs hronopik.de know.", UpdateTexts.note(member))
        val admin = updateDialogState(UpdateNeed.ServerTooOld, UpdatePlatform.Web, olderServer, app = thisApp, adminPanelUrl = "https://hronopik.de/admin")
            as UpdateDialogState.ServerOutOfDate
        assertEquals("https://hronopik.de/admin", admin.adminPanelUrl)
        assertNull(UpdateTexts.note(admin))
    }

    @Test
    fun theDesktopStepsNameThisReleasesArchive() {
        assertEquals("hiki-desktop-26.12.4.0-linux-x64.tar.gz", UpdateTexts.desktopArchiveName("26.12.4.0"))
        assertEquals(
            "tar xzf hiki-desktop-26.12.4.0-linux-x64.tar.gz && hiki-desktop-26.12.4.0/install-desktop.sh --from hiki-desktop-26.12.4.0/Hiki",
            UpdateTexts.desktopInstallCommand("26.12.4.0"),
        )
    }

    @Test
    fun theLoadersPhasesMap() {
        assertEquals(WebBuildUpdate.Downloading(10, 20), WebBuildUpdate.of("downloading", 10.0, 20.0))
        assertEquals(WebBuildUpdate.Ready, WebBuildUpdate.of("ready", 0.0, 0.0))
        assertEquals(WebBuildUpdate.Failed, WebBuildUpdate.of("failed", 0.0, 0.0))
        assertEquals(WebBuildUpdate.Idle, WebBuildUpdate.of("anything", 0.0, 0.0))
    }
}
