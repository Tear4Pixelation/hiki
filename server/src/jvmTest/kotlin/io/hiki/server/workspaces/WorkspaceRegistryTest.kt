package io.hiki.server.workspaces

import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.model.newUuidV7
import io.hiki.server.PrincipalDirectory
import io.hiki.server.TestDevice
import io.hiki.server.createPage
import io.hiki.server.feedOf
import io.hiki.server.newServerSecret
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** `WorkspaceRegistry` (A11, A37): one file and one service per workspace, leases, the cap, idle closing, isolation. */
class WorkspaceRegistryTest {
    private class Fixture(maxOpen: Int, queueWait: Duration = 100.milliseconds, maxWaiting: Int = 64) : AutoCloseable {
        val directory = Files.createTempDirectory("hiki-registry").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val known = LinkedHashSet<String>()
        val registry = WorkspaceRegistry(
            WorkspaceFiles(directory.absolutePath), scope, newServerSecret(),
            catalog = { workspaceId -> if (workspaceId in known) PrincipalDirectory.LOCAL else null },
            limits = WorkspaceLimits(maxOpen = maxOpen, idleTimeout = 1.hours, sweepInterval = 1.hours, queueWait = queueWait, maxWaiting = maxWaiting),
        )

        suspend fun create(): String = newUuidV7().also {
            registry.createFile(it)
            known += it
        }

        override fun close() {
            registry.close()
            scope.cancel()
            directory.deleteRecursively()
        }
    }

    @Test
    fun eachWorkspaceIsItsOwnFileAndServiceWithItsOwnRows() = runBlocking<Unit> {
        Fixture(maxOpen = 4).use { fixture ->
            val first = fixture.create()
            val second = fixture.create()
            fixture.registry.withWorkspace(first) { it.service.push(listOf(TestDevice().operation(createPage(PageId.generate(), "Only in the first")))) }
            val firstRows = (fixture.registry.withWorkspace(first) { it.service.feedOf().rows } as WorkspaceUse.Done).value
            val secondRows = (fixture.registry.withWorkspace(second) { it.service.feedOf().rows } as WorkspaceUse.Done).value
            assertTrue(firstRows.filterIsInstance<Page>().any { it.title == "Only in the first" })
            assertTrue(secondRows.none { it is Page }, "the second workspace holds nothing of the first: $secondRows")
            assertEquals(first, (fixture.registry.withWorkspace(first) { it.service.workspaceId } as WorkspaceUse.Done).value)
            assertEquals(second, (fixture.registry.withWorkspace(second) { it.service.workspaceId } as WorkspaceUse.Done).value)
        }
    }

    @Test
    fun unknownIdsAndMissingFilesAreNotFound() = runBlocking<Unit> {
        Fixture(maxOpen = 2).use { fixture ->
            assertEquals(WorkspaceOpening.NotFound, fixture.registry.acquire(newUuidV7()), "not in the catalog")
            val registeredWithoutFile = newUuidV7().also { fixture.known += it }
            assertEquals(WorkspaceOpening.NotFound, fixture.registry.acquire(registeredWithoutFile), "never creates a file on open")
            assertTrue(fixture.registry.openWorkspaceIds().isEmpty())
        }
    }

    @Test
    fun theCapEvictsTheLeastRecentlyUsedIdleWorkspaceAndRefusesWhenAllAreInUse() = runBlocking<Unit> {
        Fixture(maxOpen = 2).use { fixture ->
            val (first, second, third) = listOf(fixture.create(), fixture.create(), fixture.create())
            val firstLease = assertIs<WorkspaceOpening.Opened>(fixture.registry.acquire(first)).lease
            val secondLease = assertIs<WorkspaceOpening.Opened>(fixture.registry.acquire(second)).lease
            assertEquals(WorkspaceOpening.Busy, fixture.registry.acquire(third), "two open, both leased")
            firstLease.close()
            val thirdLease = assertIs<WorkspaceOpening.Opened>(fixture.registry.acquire(third)).lease
            assertEquals(setOf(second, third), fixture.registry.openWorkspaceIds(), "the idle one was closed")
            secondLease.close()
            secondLease.close()
            thirdLease.close()
            fixture.registry.closeIdle(idleFor = Duration.ZERO)
            assertTrue(fixture.registry.openWorkspaceIds().isEmpty(), "idle workspaces close")
            // Reopened from its file, the first workspace still serves.
            assertIs<WorkspaceUse.Done<Long>>(fixture.registry.withWorkspace(first) { it.service.latestSequence() })
        }
    }

    @Test
    fun pinnedWorkspacesStayOpen() = runBlocking<Unit> {
        Fixture(maxOpen = 1).use { fixture ->
            val pinned = fixture.create()
            val other = fixture.create()
            fixture.registry.pin(pinned)
            fixture.registry.closeIdle(idleFor = Duration.ZERO)
            assertEquals(setOf(pinned), fixture.registry.openWorkspaceIds())
            assertEquals(WorkspaceOpening.Busy, fixture.registry.acquire(other), "a pinned workspace is never evicted")
        }
    }

    /** M8.10 (G45): at the cap, openings wait in line and get the freed slots in the order they came. */
    @Test
    fun atTheCapOpeningsWaitInLineFirstComeFirstServed() = runBlocking<Unit> {
        Fixture(maxOpen = 1, queueWait = 10.seconds, maxWaiting = 2).use { fixture ->
            val (held, second, third, fourth) = listOf(fixture.create(), fixture.create(), fixture.create(), fixture.create())
            val heldLease = assertIs<WorkspaceOpening.Opened>(fixture.registry.acquire(held)).lease
            val order = java.util.Collections.synchronizedList(ArrayList<String>())
            val secondWaiting = async {
                assertIs<WorkspaceOpening.Opened>(fixture.registry.acquire(second)).lease.also { order += second }
            }
            delay(100)
            val thirdWaiting = async {
                assertIs<WorkspaceOpening.Opened>(fixture.registry.acquire(third)).lease.also { order += third }
            }
            delay(100)
            assertEquals(WorkspaceOpening.Busy, fixture.registry.acquire(fourth), "two wait already: the line is full")
            // The workspace already open needs no slot, even while others wait.
            assertIs<WorkspaceOpening.Opened>(fixture.registry.acquire(held)).lease.close()
            heldLease.close()
            val secondLease = secondWaiting.await()
            delay(100)
            assertEquals(listOf(second), order.toList(), "the third waits for the second's slot")
            secondLease.close()
            thirdWaiting.await().close()
            assertEquals(listOf(second, third), order.toList())
        }
        // Nobody frees a slot: the wait ends with Busy, and the line is empty again.
        Fixture(maxOpen = 1, queueWait = 200.milliseconds).use { fixture ->
            val (held, other) = listOf(fixture.create(), fixture.create())
            val heldLease = assertIs<WorkspaceOpening.Opened>(fixture.registry.acquire(held)).lease
            assertEquals(WorkspaceOpening.Busy, fixture.registry.acquire(other))
            heldLease.close()
            assertIs<WorkspaceOpening.Opened>(fixture.registry.acquire(other)).lease.close()
        }
    }
}
