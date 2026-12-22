package io.hiki.server.sync

import io.hiki.core.access.AccessCommand
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.AccessState
import io.hiki.core.access.Subject
import io.hiki.core.access.UserId
import io.hiki.core.access.WorkspaceRole
import io.hiki.core.access.WorkspaceSettings
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.server.AccessCommandResult
import io.hiki.server.LOCAL_OWNER_PRINCIPAL
import io.hiki.server.LocalPrincipals
import io.hiki.server.PrincipalDirectory
import io.hiki.storage.SyncClient
import io.hiki.storage.SyncCycleOutcome
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * §7a GR5 hidden pages, end to end through the feed, on devices that already hold the page (the device that created
 * it, here). FilteredSyncSimulation seed 693: a user whose hidden set named a page of a workspace where they were an
 * Admin. Core subtracted the page from their visibility, but an Admin is `complete`, and the complete feed reads every
 * scope and so sends no removal: the device that had created (and so held) the page kept it, while the user's other
 * devices never received it. Hidden pages are guests' only (members' pages are in their tree), so a member's hidden
 * set is ignored; a guest's still leaves every device.
 */
class HiddenPageSyncTest {
    private val position = FractionalIndex.nBetween(null, null, 1).single()

    private class Fixture : AutoCloseable {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val directory: File = Files.createTempDirectory("hiki-hidden").toFile()
        val hiddenPages = ConcurrentHashMap<String, Set<PageId>>()
        private val local = LocalPrincipals()
        private val principals = object : PrincipalDirectory {
            override fun factsOf(principalKey: String, access: AccessState, settings: WorkspaceSettings) = local.factsOf(principalKey, access, settings)
            override fun hiddenPagesOf(principalKey: String): Set<PageId> = hiddenPages[principalKey].orEmpty()
        }
        val server = RestartableServer(File(directory, "server").apply { mkdirs() }, principals)
        private var deviceCount = 0

        inner class Device(principalKey: String) {
            val store = runBlocking { openClientStore(File(directory, "device-${deviceCount++}.db")) }
            val sync = SyncClient(store, InProcessTransport({ server.service }, principalKey = principalKey), scope)

            suspend fun synced() = assertIs<SyncCycleOutcome.Synced>(sync.syncOnce())
            suspend fun pageIds(): Set<PageId> = store.loadEveryPage().mapTo(HashSet()) { it.id }
        }

        suspend fun hide(principalKey: String, pages: Set<PageId>) {
            hiddenPages[principalKey] = pages
            server.service.refreshPrincipals()
        }

        suspend fun command(command: AccessCommand) =
            assertEquals(AccessCommandResult.Applied, server.service.applyAccessCommand(LOCAL_OWNER_PRINCIPAL, command))

        override fun close() {
            server.close()
            scope.cancel()
            directory.deleteRecursively()
        }
    }

    @Test
    fun anAdminsHiddenSetLeavesNoDeviceBehind() = runBlocking {
        withTimeout(60_000) {
            Fixture().use { fixture ->
                val adminKey = "u:returning"
                fixture.command(AccessCommand.SetMember(UserId("returning"), WorkspaceRole.Admin))
                val creator = fixture.Device(adminKey)
                val ownPage = PageId.generate()
                creator.store.commit(Change.PageCreate(ownPage, null, position, "own page"))
                creator.synced()
                creator.synced()

                // The page lands in the user's hidden set (kept from when they were a guest, say), then a sync.
                fixture.hide(adminKey, setOf(ownPage))
                creator.synced()
                val other = fixture.Device(adminKey)
                other.synced()

                // Seed 693 failed here: the creator kept the page, the other device never got it. Both must hold what
                // the user may see, which for an Admin is everything.
                val everything = fixture.server.service.replicaState()
                assertEquals(everything, creator.store.replicaState(), "the device that created the page")
                assertEquals(everything, other.store.replicaState(), "another device of the same Admin")
                assertTrue(ownPage in creator.pageIds())
            }
        }
    }

    @Test
    fun aGuestsHiddenPageLeavesTheDeviceThatCreatedItAndComesBack() = runBlocking {
        withTimeout(60_000) {
            Fixture().use { fixture ->
                val guestKey = "u:guest"
                val owner = fixture.Device(LOCAL_OWNER_PRINCIPAL)
                val shared = PageId.generate()
                owner.store.commit(Change.PageCreate(shared, null, position, "shared"))
                owner.synced()
                fixture.command(AccessCommand.SetEntry(shared, Subject.User(UserId("guest")), AccessLevel.Edit))

                val guest = fixture.Device(guestKey)
                guest.synced()
                val subpage = PageId.generate()
                guest.store.commit(Change.PageCreate(subpage, shared, position, "the guest's own subpage"))
                guest.synced()
                assertEquals(setOf(shared, subpage), guest.pageIds())

                fixture.hide(guestKey, setOf(shared))
                guest.synced()
                assertEquals(emptySet(), guest.pageIds(), "the hidden page and the subpage the guest created there are purged")

                fixture.hide(guestKey, emptySet())
                guest.synced()
                assertEquals(setOf(shared, subpage), guest.pageIds(), "Show brings both back")
            }
        }
    }
}
