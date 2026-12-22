package io.hiki.app.shell

import io.hiki.app.accounts.IconProblem
import io.hiki.app.accounts.IdentityStatus
import io.hiki.app.identity.footerStatusOf
import io.hiki.app.sidebar.FooterStatus
import io.hiki.core.accounts.WorkspaceStorage
import io.hiki.storage.SyncOverview
import io.hiki.storage.overview
import io.hiki.app.icons.MaterialSymbols
import io.hiki.app.sync.SessionSync
import io.hiki.app.sync.SyncIndicator
import io.hiki.storage.SyncCredentials
import io.hiki.storage.SyncPhase
import io.hiki.storage.SyncStatus
import io.hiki.app.sync.SyncTarget
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Instant

/** The full workspace's state (ui-storage.md, approved 2026-11-18): which notice and actions each role gets, and the texts. */
class StorageFullStateTest {
    private val target = SyncTarget("https://hiki.onticlabs.io", SyncCredentials.Bearer("token"))
    private val syncedAt = Instant.fromEpochMilliseconds(1_700_000_000_000)

    @Test
    fun actionsPerRoleWithTrashPurge() {
        // Trash purging exists: Free up space (opens the trash) for members and server admins, guests only Details.
        assertTrue(FREE_UP_SPACE_AVAILABLE)
        assertEquals(listOf(StorageFullAction.FreeUpSpace, StorageFullAction.AskAdmin), storageFullActions(StorageFullRole.Member))
        assertEquals(listOf(StorageFullAction.FreeUpSpace, StorageFullAction.MakeRoom), storageFullActions(StorageFullRole.ServerAdmin))
        assertEquals(listOf(StorageFullAction.Details), storageFullActions(StorageFullRole.Guest))
    }

    @Test
    fun actionsPerRoleWithoutTrashPurge() {
        assertEquals(listOf(StorageFullAction.AskAdmin), storageFullActions(StorageFullRole.Member, freeUpSpaceAvailable = false))
        assertEquals(listOf(StorageFullAction.MakeRoom), storageFullActions(StorageFullRole.ServerAdmin, freeUpSpaceAvailable = false))
    }

    @Test
    fun actionsPerRoleOnceFreeUpSpaceShips() {
        assertEquals(
            listOf(StorageFullAction.FreeUpSpace, StorageFullAction.AskAdmin),
            storageFullActions(StorageFullRole.Member, freeUpSpaceAvailable = true),
        )
        assertEquals(
            listOf(StorageFullAction.FreeUpSpace, StorageFullAction.MakeRoom),
            storageFullActions(StorageFullRole.ServerAdmin, freeUpSpaceAvailable = true),
        )
        assertEquals(listOf(StorageFullAction.Details), storageFullActions(StorageFullRole.Guest, freeUpSpaceAvailable = true))
    }

    @Test
    fun noticeTexts() {
        assertEquals("Ontic Labs is full", storageFullTitle("Ontic Labs"))
        assertEquals(
            "Your 4 changes stay on this device and sync once there’s room. Deleting still syncs.",
            storageFullBody(4, StorageFullRole.Member),
        )
        assertEquals("Your 4 changes stay on this device and sync once there’s room.", storageFullBody(4, StorageFullRole.Guest))
        assertEquals("Your 1 change stays on this device and syncs once there’s room. Deleting still syncs.", storageFullBody(1, StorageFullRole.ServerAdmin))
        assertEquals("Ontic Labs is full: changes are kept on this device", syncTooltip(SyncIndicator.StorageFull, "Ontic Labs"))
        assertEquals("Workspace full", syncTitle(SyncIndicator.StorageFull))
        assertEquals(MaterialSymbols.CloudOffSize24, syncIcon(SyncIndicator.StorageFull))
        assertTrue(syncIconIsError(SyncIndicator.StorageFull))
    }

    @Test
    fun askAnAdminCopiesAMessageAndSaysNobodyWasNotified() {
        assertEquals("hiki.onticlabs.io", serverHostOf("https://hiki.onticlabs.io/"))
        assertEquals(
            "Ontic Labs on hiki.onticlabs.io is full; could you raise its storage limit?",
            askAdminMessage("Ontic Labs", serverHostOf(target.baseUrl)),
        )
        assertTrue(ASK_ADMIN_COPIED_TEXT.startsWith("Message for an admin copied."))
        assertTrue("No admin has been notified" in ASK_ADMIN_COPIED_TEXT)
    }

    @Test
    fun indicatorShowsFullUnlessOfflineOrStopped() {
        fun indicator(status: SyncStatus) = SessionSync.detailsFor(status, target).indicator
        assertEquals(SyncIndicator.StorageFull, indicator(SyncStatus(lastSyncedAt = syncedAt, pendingOperations = 4, storageFull = true)))
        assertEquals(SyncIndicator.StorageFull, indicator(SyncStatus(phase = SyncPhase.Syncing, lastSyncedAt = syncedAt, storageFull = true)))
        assertEquals(
            SyncIndicator.Offline,
            indicator(SyncStatus(phase = SyncPhase.Retrying("timeout", syncedAt), lastSyncedAt = syncedAt, storageFull = true)),
        )
        assertEquals(SyncIndicator.Synced, indicator(SyncStatus(lastSyncedAt = syncedAt)))
    }

    @Test
    fun theStorageFigureAsTheMockupWritesIt() {
        assertEquals("1.02 GB of 1 GB", storageUsageText(WorkspaceStorage(1_020_000_000, 1_000_000_000, limitsOn = true)))
        assertEquals("88 MB · No limit", storageUsageText(WorkspaceStorage(88_000_000, 0, limitsOn = true)))
        assertEquals("1.02 GB", storageUsageText(WorkspaceStorage(1_020_000_000, 0, limitsOn = false)), "limits off: usage only")
        assertEquals("1.5 GB", formatStorageBytes(1_500_000_000))
        assertEquals("250 MB", formatStorageBytes(250_000_000))
        assertEquals("512 KB", formatStorageBytes(512_000))
        assertEquals("0 B", formatStorageBytes(0))
    }

    @Test
    fun theFullStateReachesTheAccountRowAndMenu() {
        // storage's overview: full outranks syncing and refused changes, not offline or blocked.
        assertEquals(SyncOverview.WorkspaceFull(4, syncedAt), SyncStatus(lastSyncedAt = syncedAt, pendingOperations = 4, storageFull = true).overview())
        assertEquals(SyncOverview.WorkspaceFull(0, syncedAt), SyncStatus(phase = SyncPhase.Syncing, lastSyncedAt = syncedAt, storageFull = true).overview())
        assertTrue(SyncStatus(phase = SyncPhase.Retrying("timeout", syncedAt), lastSyncedAt = syncedAt, storageFull = true).overview() is SyncOverview.Offline)
        assertEquals(FooterStatus.WorkspaceFull, footerStatusOf(IdentityStatus.WorkspaceFull(4)))
        assertEquals("4 changes waiting on this device", workspaceFullMenuText(4))
        assertEquals("1 change waiting on this device", workspaceFullMenuText(1))
        assertEquals(null, workspaceFullMenuText(0))
    }

    @Test
    fun iconUploadRefusals() {
        assertEquals(IconProblem.QuotaExceeded, IconProblem.of("quotaExceeded"))
        assertEquals("Ontic Labs is full, so the image can’t be uploaded.", iconQuotaText("Ontic Labs", serverAdmin = true))
        assertEquals(
            "Ontic Labs is full, so the image can’t be uploaded. Ask a server admin to make room.",
            iconQuotaText("Ontic Labs", serverAdmin = false),
        )
    }
}
