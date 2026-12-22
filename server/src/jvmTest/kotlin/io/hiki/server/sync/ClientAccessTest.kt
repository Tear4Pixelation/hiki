package io.hiki.server.sync

import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.Refusal
import io.hiki.core.access.RefusedChangeCause
import io.hiki.core.access.explainRefusedChange
import io.hiki.core.databases.ViewSlotId
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.operations.ReaderFootprintView
import io.hiki.core.operations.RejectionReason
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.sync.FeedScope
import io.hiki.core.sync.ScopeLevel
import io.hiki.core.sync.recoverableChangesMarkdown
import io.hiki.server.access.AccessTestServer
import io.hiki.server.access.CanaryServerWorkspace
import io.hiki.server.access.LeakPrincipals
import io.hiki.server.access.timedTest
import io.hiki.storage.CLIENT_TABLE_PURGE_RULES
import io.hiki.storage.StoreEvent
import io.hiki.storage.SyncClient
import io.hiki.storage.SyncCycleOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The client side of M8.3 (docs/accounts.md A21, G29, G31): purge on revoke leaves no byte of the scope on the device,
 * every client table has a purge rule, the device knows its own levels, and offline work on a page whose access was
 * revoked meanwhile is kept, exportable and explained.
 */
class ClientAccessTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private class Guest(val file: File, server: AccessTestServer, principalKey: String, scope: CoroutineScope) {
        val transport = InProcessTransport({ server.service }, principalKey = principalKey)
        val store = runBlocking { openClientStore(file) }
        val sync = SyncClient(store, transport, scope)
    }

    @Test
    fun aRevokedScopeLeavesNoByteOnTheDevice() = timedTest {
        AccessTestServer().use { server ->
            val workspace = CanaryServerWorkspace(server)
            workspace.build()
            workspace.shareWithEveryone()
            val directory = Files.createTempDirectory("hiki-purge").toFile()
            try {
                val guest = Guest(File(directory, "guest.db"), server, LeakPrincipals.GUEST_EDIT, scope)
                assertIs<SyncCycleOutcome.Synced>(guest.sync.syncOnce())
                val sharedCanaries = workspace.canaries.filterValues { it == FeedScope.page(workspace.shared) }.keys
                assertTrue(sharedCanaries.isNotEmpty())
                assertTrue(guest.store.loadEveryPage().any { it.id == workspace.shared }, "the guest holds the shared page")
                assertEquals(ScopeLevel.Edit, guest.store.syncStorage.replicaAccess()!!.pageLevel(workspace.shared))

                // Derived state on the shared page: per-device UI state, an own confirmed operation, a refused one quoting it.
                val sharedBlock = guest.store.loadAllBlocks().first { it.pageId == workspace.shared && it.text.startsWith("CANARY") }
                guest.store.setPropertiesExpanded(workspace.shared, true)
                val databaseBlock = guest.store.loadAllBlocks().first { it.pageId == workspace.shared && it.text.startsWith("```hiki-database") }
                guest.store.setActiveSlot(databaseBlock.id, ViewSlotId.generate())
                guest.store.commit(Change.BlockEditText(sharedBlock.id, sharedBlock.text + " and mine", sharedBlock.textVersion))
                assertIs<SyncCycleOutcome.Synced>(guest.sync.syncOnce())

                // Revoke: the next feed removes the scope, and with it everything derived from it.
                val removal = launch {
                    val event = guest.store.writer.events.filterIsInstance<StoreEvent.Rebased>().first { it.removedScopes.isNotEmpty() }
                    // The page, its subpages, and the schema its closure no longer reaches (types, the saved view).
                    assertTrue(FeedScope.page(workspace.shared) in event.removedScopes)
                    assertTrue(FeedScope.type(workspace.visibleType) in event.removedScopes)
                    assertTrue(workspace.shared.value in event.removedIds && sharedBlock.id.value in event.removedIds)
                    assertTrue(event.accessChanged)
                }
                server.share(workspace.shared, LeakPrincipals.user(LeakPrincipals.GUEST_EDIT), null)
                assertIs<SyncCycleOutcome.Synced>(guest.sync.syncOnce())
                kotlinx.coroutines.withTimeout(15_000) { removal.join() }
                assertNull(guest.store.syncStorage.replicaAccess()!!.pageLevel(workspace.shared))
                guest.store.close()

                val tables = BundledSQLiteDriver().open(File(directory, "guest.db").absolutePath).use { connection ->
                    connection.execSQL("PRAGMA wal_checkpoint(TRUNCATE)")
                    connection.execSQL("VACUUM")
                    val names = ArrayList<String>()
                    connection.prepare("SELECT name FROM sqlite_master WHERE type = 'table' AND name NOT LIKE 'sqlite_%'").use { statement ->
                        while (statement.step()) names += statement.getText(0)
                    }
                    names
                }
                assertEquals(emptyList(), tables.filter { it !in CLIENT_TABLE_PURGE_RULES }, "every client table needs a purge rule (A21)")
                val bytes = directory.listFiles()!!.filter { it.name.startsWith("guest.db") }.joinToString("") { String(it.readBytes(), Charsets.ISO_8859_1) }
                val survivors = workspace.canaries.filter { (canary, scope) -> scope == FeedScope.page(workspace.shared) && canary in bytes }.keys
                assertEquals(emptySet(), survivors, "no byte of the revoked scope survives on the device")
            } finally {
                scope.cancel()
                directory.deleteRecursively()
            }
        }
    }

    /** G31: revoked while offline; the work is kept, exported and explained, both for lost access and view-only. */
    @Test
    fun offlineWorkOnARevokedPageIsKeptExportableAndExplained() = timedTest {
        for (newLevel in listOf(null, AccessLevel.View)) {
            AccessTestServer().use { server ->
                val shared = PageId.generate()
                val block = BlockId.generate()
                server.ownerCommits(io.hiki.server.createPage(shared, "Plan"), io.hiki.server.createBlock(block, shared, "first draft"))
                val guestSubject = LeakPrincipals.user(LeakPrincipals.GUEST_EDIT)
                server.share(shared, guestSubject, AccessLevel.Edit)
                val directory = Files.createTempDirectory("hiki-offline").toFile()
                try {
                    val guest = Guest(File(directory, "guest.db"), server, LeakPrincipals.GUEST_EDIT, scope)
                    assertIs<SyncCycleOutcome.Synced>(guest.sync.syncOnce())
                    val before = guest.store.syncStorage.replicaAccess()!!
                    val policyBefore = before.policy(guest.store.syncStorage.pageNodes(), connected = true)
                    assertTrue(policyBefore.canEdit(shared))

                    // Offline: the editor never waits; the change is committed locally.
                    val edit = Change.BlockEditText(block, "MY OFFLINE WORDS", 1)
                    guest.store.commit(edit)
                    guest.store.commit(io.hiki.server.createPage(PageId.generate(), "MY OFFLINE PAGE", parentId = shared, key = "a1"))
                    server.share(shared, guestSubject, newLevel)

                    // Reconnect: refused, kept, the scope purged (or the level lowered), the user's text recoverable.
                    assertIs<SyncCycleOutcome.Synced>(guest.sync.syncOnce())
                    val rejected = guest.store.syncStorage.rejectedOperations()
                    assertEquals(2, rejected.size)
                    val expectedReason = if (newLevel == null) RejectionReason.NotFound else RejectionReason.ReadOnly
                    assertEquals(listOf(expectedReason, expectedReason), rejected.map { it.reason })
                    assertTrue(rejected.all { it.detail.isEmpty() })
                    assertEquals(0, guest.store.pendingOperationCount())
                    val markdown = recoverableChangesMarkdown(rejected.map { it.operation }, titleOf = { null })
                    assertTrue("MY OFFLINE WORDS" in markdown && "MY OFFLINE PAGE" in markdown, markdown)

                    val after = guest.store.syncStorage.replicaAccess()!!
                    val policyNow = after.policy(guest.store.syncStorage.pageNodes(), connected = true)
                    val why = explainRefusedChange(edit, ReaderFootprintView(guest.store.stateView), Refusal.NotFound, policyBefore, policyNow)
                    if (newLevel == null) {
                        assertNull(after.pageLevel(shared))
                        assertTrue(guest.store.loadEveryPage().none { it.id == shared }, "purged")
                        // The device no longer holds the block: the server's refusal decides.
                        assertEquals(RefusedChangeCause.AccessLost, why.cause)
                    } else {
                        assertEquals(ScopeLevel.View, after.pageLevel(shared))
                        assertEquals(RefusedChangeCause.BecameViewOnly, why.cause)
                        assertEquals(shared, why.pageId)
                        assertEquals(AccessLevel.Edit, why.levelWhenMade)
                        assertEquals(AccessLevel.View, why.levelNow)
                        assertTrue(!policyNow.canEdit(shared) && policyNow.canView(shared))
                        assertEquals("first draft", guest.store.loadAllBlocks().single { it.id == block }.text, "the server's text again")
                    }
                    // Export my changes, then Discard.
                    for (operation in rejected) guest.store.syncStorage.discardRejected(operation.operation.operationId)
                    assertEquals(emptyList(), guest.store.syncStorage.rejectedOperations())
                    guest.store.close()
                } finally {
                    directory.deleteRecursively()
                }
            }
        }
        scope.cancel()
    }

    @Test
    fun aNewPageCreatedOfflineInheritsItsParentsLevelOnTheDevice() = timedTest {
        AccessTestServer().use { server ->
            val shared = PageId.generate()
            server.ownerCommits(io.hiki.server.createPage(shared, "Plan"))
            server.share(shared, LeakPrincipals.user(LeakPrincipals.GUEST_EDIT), AccessLevel.Edit)
            val directory = Files.createTempDirectory("hiki-levels").toFile()
            try {
                val guest = Guest(File(directory, "guest.db"), server, LeakPrincipals.GUEST_EDIT, scope)
                guest.sync.syncOnce()
                val child = PageId.generate()
                guest.store.commit(io.hiki.server.createPage(child, "Notes", parentId = shared, key = "a1"))
                val policy = guest.store.syncStorage.replicaAccess()!!.policy(guest.store.syncStorage.pageNodes(), connected = false)
                assertTrue(policy.canEdit(child), "offline-first: the new subpage is editable at once")
                assertTrue(policy.isPossiblyStale)
                assertTrue(!policy.canCreateTopLevel && !policy.canShare(shared))
                assertEquals(FractionalIndex("a1"), guest.store.loadEveryPage().single { it.id == child }.position)
                guest.store.close()
            } finally {
                scope.cancel()
                directory.deleteRecursively()
            }
        }
    }
}
