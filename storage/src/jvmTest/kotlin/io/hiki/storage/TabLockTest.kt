package io.hiki.storage

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Tabs of one origin: named Web Locks and one BroadcastChannel, all in memory. */
private class FakeBrowser {
    private val holders = HashMap<String, FakeTab>()
    private val waiting = HashMap<String, ArrayDeque<Pair<FakeTab, CompletableDeferred<HeldLock>>>>()
    val tabs = ArrayList<FakeTab>()

    fun tab(): FakeTab = FakeTab(this).also(tabs::add)

    fun tryAcquire(tab: FakeTab, name: String): HeldLock? {
        if (holders[name] != null) return null
        holders[name] = tab
        return lockFor(tab, name)
    }

    suspend fun acquireWhenFree(tab: FakeTab, name: String): HeldLock {
        tryAcquire(tab, name)?.let { return it }
        val granted = CompletableDeferred<HeldLock>()
        waiting.getOrPut(name) { ArrayDeque() }.addLast(tab to granted)
        return granted.await()
    }

    fun broadcast(sender: FakeTab, message: String) {
        for (tab in tabs) if (tab !== sender) tab.listeners.forEach { it(message) }
    }

    fun holderOf(name: String): FakeTab? = holders[name]

    /** Closing a tab releases its locks, as the browser does. */
    fun close(tab: FakeTab) {
        tabs.remove(tab)
        for ((name, holder) in holders.entries.toList()) if (holder === tab) release(name)
    }

    private fun release(name: String) {
        holders.remove(name)
        val (next, granted) = waiting[name]?.removeFirstOrNull() ?: return
        holders[name] = next
        granted.complete(lockFor(next, name))
    }

    private fun lockFor(tab: FakeTab, name: String): HeldLock {
        var released = false
        return HeldLock {
            if (!released) {
                released = true
                check(holders[name] === tab)
                release(name)
            }
        }
    }
}

private class FakeTab(private val browser: FakeBrowser) : TabLockPlatform {
    val listeners = ArrayList<(String) -> Unit>()
    override suspend fun tryAcquire(name: String): HeldLock? = browser.tryAcquire(this, name)
    override suspend fun acquireWhenFree(name: String): HeldLock = browser.acquireWhenFree(this, name)
    override fun broadcast(message: String) = browser.broadcast(this, message)
    override fun listen(listener: (String) -> Unit) {
        listeners.add(listener)
    }
}

class TabLockTest {
    private val browser = FakeBrowser()

    private fun TestScope.tabLock(platform: FakeTab, events: MutableList<String>, name: String) =
        TabLock(platform, this) { events.add("$name flushed and closed") }

    @Test
    fun slotOneKeepsTheSingleTabNamesTheOthersHaveTheirOwn() {
        assertEquals("hiki-db", TabSlots.lockName(1))
        assertEquals("hiki-sahpool", TabSlots.poolName(1))
        assertEquals(listOf("hiki-db-slot-2", "hiki-db-slot-3", "hiki-db-slot-4"), TabSlots.secondary.map(TabSlots::lockName))
        assertEquals(listOf("hiki-sahpool-slot2", "hiki-sahpool-slot3", "hiki-sahpool-slot4"), TabSlots.secondary.map(TabSlots::poolName))
        assertEquals(TabSlots.COUNT, TabSlots.all.map(TabSlots::poolName).toSet().size)
        assertFailsWith<IllegalArgumentException> { TabSlots.lockName(5) }
        assertFailsWith<IllegalArgumentException> { TabSlots.poolName(0) }
    }

    @Test
    fun eachTabTakesTheFirstFreeSlotAndTheFifthIsTold() = runTest {
        val locks = List(5) { TabLock(browser.tab(), this) {} }
        locks.forEach { it.start() }
        assertEquals((1..4).map { TabLockState.Owner(it) }, locks.take(4).map { it.state.value })
        assertEquals(TabLockState.AllSlotsTaken, locks[4].state.value)
    }

    @Test
    fun aClosedTabsSlotIsReusedByTheNextTab() = runTest {
        val tabs = List(3) { browser.tab() }
        tabs.forEach { TabLock(it, this) {}.start() }
        browser.close(tabs[1])
        val reopened = TabLock(browser.tab(), this) {}
        reopened.start()
        assertEquals(TabLockState.Owner(2), reopened.state.value, "the lowest free slot: the one the closed tab had")
        val next = TabLock(browser.tab(), this) {}
        next.start()
        assertEquals(TabLockState.Owner(4), next.state.value)
    }

    @Test
    fun aTabStillRunningTheSingleTabBuildHoldsSlotOne() = runTest {
        // An older build takes "hiki-db" (slot 1's lock) directly.
        val oldBuild = browser.tab()
        assertTrue(browser.tryAcquire(oldBuild, "hiki-db") != null)
        val newBuild = TabLock(browser.tab(), this) {}
        newBuild.start()
        assertEquals(TabLockState.Owner(2), newBuild.state.value)
    }

    @Test
    fun useHereWhenAllAreTakenTakesOverSlotOneOnly() = runTest {
        val events = ArrayList<String>()
        val owners = (1..4).map { slot -> tabLock(browser.tab(), events, "slot $slot").also { it.start() } }
        val fifthTab = browser.tab()
        val fifth = tabLock(fifthTab, events, "fifth")
        fifth.start()
        assertEquals(TabLockState.AllSlotsTaken, fifth.state.value)

        launch { fifth.useHere() }
        advanceUntilIdle()
        assertEquals(TabLockState.Owner(1), fifth.state.value)
        assertEquals(TabLockState.TakenOver(), owners[0].state.value)
        assertEquals((2..4).map { TabLockState.Owner(it) }, owners.drop(1).map { it.state.value }, "the other slots ignore the request")
        assertEquals(listOf("slot 1 flushed and closed"), events, "the old owner flushes before the new one opens")
        assertTrue(browser.holderOf("hiki-db") === fifthTab)
    }

    @Test
    fun useHereTakesASlotThatBecameFreeInsteadOfTakingOver() = runTest {
        val events = ArrayList<String>()
        val tabs = List(4) { browser.tab() }
        val owners = tabs.mapIndexed { index, tab -> tabLock(tab, events, "slot ${index + 1}").also { it.start() } }
        val fifth = tabLock(browser.tab(), events, "fifth")
        fifth.start()
        browser.close(tabs[2])
        fifth.useHere()
        assertEquals(TabLockState.Owner(3), fifth.state.value)
        assertEquals(TabLockState.Owner(1), owners[0].state.value)
        assertEquals(emptyList(), events)
    }

    @Test
    fun aTakenOverTabCanTakeSlotOneBack() = runTest {
        val events = ArrayList<String>()
        val firstTab = browser.tab()
        val first = tabLock(firstTab, events, "first")
        first.start()
        repeat(3) { TabLock(browser.tab(), this) {}.start() }
        val fifth = tabLock(browser.tab(), events, "fifth")
        fifth.start()
        launch { fifth.useHere() }
        advanceUntilIdle()
        launch { first.useHere() }
        advanceUntilIdle()
        assertEquals(TabLockState.Owner(1), first.state.value)
        assertEquals(TabLockState.TakenOver(), fifth.state.value)
        assertEquals(listOf("first flushed and closed", "fifth flushed and closed"), events)
    }

    @Test
    fun theLockIsReleasedEvenIfClosingFails() = runTest {
        val failing = TabLock(browser.tab(), this) { error("flush failed") }
        failing.start()
        repeat(3) { TabLock(browser.tab(), this) {}.start() }
        val fifth = TabLock(browser.tab(), this) {}
        fifth.start()
        launch { fifth.useHere() }
        advanceUntilIdle()
        assertEquals(TabLockState.Owner(1), fifth.state.value)
        val takenOver = failing.state.value
        assertTrue(takenOver is TabLockState.TakenOver)
        assertEquals("flush failed", takenOver.closeFailure?.message)
    }

    @Test
    fun severalTabsPressingUseHereAtOnceOneWinsTheOthersShowTheBlockedScreenAgain() = runTest {
        val events = ArrayList<String>()
        val owners = (1..4).map { slot -> tabLock(browser.tab(), events, "slot $slot").also { it.start() } }
        val waiting = List(2) { index -> tabLock(browser.tab(), events, "waiting $index").also { it.start() } }
        waiting.forEach { launch { it.useHere() } }
        advanceUntilIdle()
        val states = waiting.map { it.state.value }
        assertEquals(1, states.count { it == TabLockState.Owner(1) }, "one of them got slot 1: $states")
        assertEquals(1, states.count { it == TabLockState.AllSlotsTaken }, "the other is told again, not left waiting: $states")
        assertEquals(TabLockState.TakenOver(), owners[0].state.value)
        assertEquals(listOf("slot 1 flushed and closed"), events, "slot 1 is handed over once")
    }

    @Test
    fun aTabThatLostTheRaceTakesASlotFreedWhileItRetries() = runTest {
        val tabs = List(4) { browser.tab() }
        tabs.forEach { TabLock(it, this) {}.start() }
        val first = TabLock(browser.tab(), this) {}
        val second = TabLock(browser.tab(), this) {}
        first.start()
        second.start()
        launch { first.useHere() }
        launch { second.useHere() }
        // A tab closes while the loser is still trying.
        advanceTimeBy(TabLock.USE_HERE_RETRY_MILLIS * 3)
        browser.close(tabs[3])
        advanceUntilIdle()
        assertEquals(setOf(TabLockState.Owner(1), TabLockState.Owner(4)), setOf(first.state.value, second.state.value))
    }

    @Test
    fun useHereIsIgnoredByAnOwner() = runTest {
        val only = TabLock(browser.tab(), this) {}
        only.start()
        only.useHere()
        assertEquals(TabLockState.Owner(1), only.state.value)
    }
}

class StaleSlotCleanupTest {
    private val browser = FakeBrowser()
    private val day = 24L * 60 * 60 * 1000
    private val now = 1_000 * day

    @Test
    fun staleCandidatesAreSecondaryOtherSlotsUnusedFor30Days() {
        val lastUsed = mapOf(1 to now - 400 * day, 2 to now - 30 * day, 3 to now - 29 * day)
        assertEquals(listOf(2), TabSlots.staleCandidates(ownSlot = 1, nowMillis = now, lastUsedMillis = lastUsed::get), "slot 1 never; slot 4 has no record")
        assertEquals(emptyList(), TabSlots.staleCandidates(ownSlot = 2, nowMillis = now, lastUsedMillis = lastUsed::get), "never the own slot")
    }

    private inner class Recorder(val unsynced: Map<Int, Int?>, val lastUsed: MutableMap<Int, Long>) {
        val deleted = ArrayList<Int>()
        val cleanup = StaleSlotCleanup(
            platform = browser.tab(),
            lastUsedMillis = { lastUsed[it] },
            forgetLastUse = { lastUsed.remove(it) },
            unsyncedIn = { unsynced[it] },
            deleteSlot = { slot -> deleted.add(slot); true },
        )
    }

    @Test
    fun deletesOnlyStaleSlotsWithNothingUnsynced() = runTest {
        val lastUsed = mutableMapOf(2 to now - 31 * day, 3 to now - 60 * day, 4 to now - 90 * day)
        val recorder = Recorder(unsynced = mapOf(2 to 0, 3 to 5, 4 to null), lastUsed = lastUsed)
        assertEquals(listOf(2), recorder.cleanup.run(ownSlot = 1, nowMillis = now))
        assertEquals(listOf(2), recorder.deleted, "slot 3 has unsynced edits, slot 4 couldn't be read")
        assertNull(lastUsed[2])
        assertEquals(setOf(3, 4), lastUsed.keys)
        assertNull(browser.holderOf(TabSlots.lockName(2)), "the slot's lock is released afterwards")
        assertNull(browser.holderOf(TabSlots.lockName(3)))
    }

    @Test
    fun aSlotInUseIsNeverTouched() = runTest {
        val user = browser.tab()
        assertTrue(browser.tryAcquire(user, TabSlots.lockName(3)) != null)
        val recorder = Recorder(unsynced = mapOf(3 to 0), lastUsed = mutableMapOf(3 to now - 90 * day))
        assertEquals(emptyList(), recorder.cleanup.run(ownSlot = 1, nowMillis = now))
        assertEquals(emptyList(), recorder.deleted)
    }

    @Test
    fun aFailingDeletionKeepsTheRecordAndReleasesTheLock() = runTest {
        val lastUsed = mutableMapOf(2 to now - 90 * day)
        val cleanup = StaleSlotCleanup(browser.tab(), { lastUsed[it] }, { lastUsed.remove(it) }, { 0 }, { error("OPFS busy") })
        assertEquals(emptyList(), cleanup.run(ownSlot = 3, nowMillis = now))
        assertEquals(setOf(2), lastUsed.keys)
        assertNull(browser.holderOf(TabSlots.lockName(2)))
    }
}

class UnusedDatabaseSweepTest {
    private val browser = FakeBrowser()

    /** Pools per slot: file name to its unsynced count (null: can't be read). */
    private val pools = mutableMapOf(
        1 to mutableMapOf<String, Int?>(
            "hiki-client.db" to 0,
            "client-web-kept.db" to 0,
            "client-web-gone.db" to 0,
            "client-web-gone.db-journal" to 0,
            "client-web-pending.db" to 3,
            "client-web-broken.db" to null,
        ),
        2 to mutableMapOf<String, Int?>("client-web-gone.db" to 0, "client-web-kept.db" to 0),
        3 to mutableMapOf<String, Int?>("client-web-gone.db" to 0),
    )
    private val unused: (String) -> Boolean = { it.startsWith("client-") && it.endsWith(".db") && it != "client-web-kept.db" }

    private fun sweep(failDelete: Boolean = false) = UnusedDatabaseSweep(
        platform = browser.tab(),
        fileNames = { slot -> pools.getValue(slot).keys.toList() },
        unsyncedIn = { slot, name -> pools.getValue(slot)[name] },
        delete = { slot, name ->
            if (failDelete) error("OPFS busy")
            pools.getValue(slot).keys.removeAll { it == name || it.startsWith("$name-") }
            true
        },
    )

    @Test
    fun theOwnSlotLosesOnlyUnusedDatabasesWithNothingUnsynced() = runTest {
        assertEquals(listOf("client-web-gone.db"), sweep().sweepOwn(1, unused))
        assertEquals(
            setOf("hiki-client.db", "client-web-kept.db", "client-web-pending.db", "client-web-broken.db"),
            pools.getValue(1).keys,
            "named, legacy, with an outbox, unreadable: all kept; the journal went with its database",
        )
    }

    @Test
    fun otherSlotsAreSweptOnlyWhileNoTabHoldsThem() = runTest {
        val user = browser.tab()
        assertTrue(browser.tryAcquire(user, TabSlots.lockName(3)) != null)
        assertEquals(mapOf(2 to listOf("client-web-gone.db")), sweep().sweepOthers(listOf(2, 3), unused))
        assertEquals(setOf("client-web-kept.db"), pools.getValue(2).keys)
        assertEquals(setOf("client-web-gone.db"), pools.getValue(3).keys, "slot 3 is in use by another tab")
        assertNull(browser.holderOf(TabSlots.lockName(2)), "the swept slot's lock is released")
        assertTrue(browser.holderOf(TabSlots.lockName(3)) === user)
    }

    /** Security review S1 follow-up: a removed account's copy goes even with unsynced work; other unsynced ones stay. */
    @Test
    fun aRemovedAccountsCopyGoesEvenWithUnsyncedWork() = runTest {
        val removed: (String) -> Boolean = { it == "client-web-pending.db" }
        assertEquals(listOf("client-web-gone.db", "client-web-pending.db"), sweep().sweepOwn(1, unused, removed))
        assertEquals(setOf("hiki-client.db", "client-web-kept.db", "client-web-broken.db"), pools.getValue(1).keys)
    }

    @Test
    fun aFailingDeletionKeepsTheDatabaseAndReleasesTheLock() = runTest {
        assertEquals(emptyMap(), sweep(failDelete = true).sweepOthers(listOf(2), unused))
        assertEquals(setOf("client-web-gone.db", "client-web-kept.db"), pools.getValue(2).keys)
        assertNull(browser.holderOf(TabSlots.lockName(2)))
    }
}
