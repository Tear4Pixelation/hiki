package io.hiki.storage

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The web client's tab slots (docs/operations.md §5.4, multi-tab since 2026-11-27): up to [COUNT] tabs of one origin
 * use Hiki at once, each in its own slot. A slot is a Web Lock plus its own OPFS SAH pool (a directory of databases),
 * so each slot is simply another device of the user (its own device id, outbox and cursor per database) and real-time
 * collaboration merges the tabs' edits live (docs/rtc.md "Multiple tabs").
 *
 * Slot 1 keeps the names of the single-tab app ([lockName] `hiki-db`, [poolName] `hiki-sahpool`), so nothing moves and
 * a tab still running an older build shares slot 1 correctly.
 */
object TabSlots {
    /** How many tabs may use Hiki at once; a further tab shows "Hiki is open in 4 tabs". */
    const val COUNT: Int = 4

    /** The slot of the single-tab app; the only one "Use here" takes over and the only one never cleaned up. */
    const val PRIMARY: Int = 1

    val all: IntRange = PRIMARY..COUNT

    /** Slots 2..[COUNT] (own databases, cleaned up when unused for [STALE_AFTER_MILLIS]). */
    val secondary: IntRange = (PRIMARY + 1)..COUNT

    /** Slots unused this long are deleted at the next start in another slot (if nothing in them is unsynced). */
    const val STALE_AFTER_MILLIS: Long = 30L * 24 * 60 * 60 * 1000

    /** The Web Lock of [slot]: `hiki-db` (slot 1, as before multi-tab), `hiki-db-slot-<k>` otherwise. */
    fun lockName(slot: Int): String {
        require(slot in all) { "no tab slot $slot" }
        return if (slot == PRIMARY) TabLock.LOCK_NAME else "${TabLock.LOCK_NAME}-slot-$slot"
    }

    /**
     * The OPFS SAH pool of [slot] (storage/web-worker/worker.js): `hiki-sahpool` (slot 1), `hiki-sahpool-slot<k>`. The
     * pool, not just the file name, must differ: a pool holds access handles to every file in its directory, so two
     * tabs can never share one.
     */
    fun poolName(slot: Int): String {
        require(slot in all) { "no tab slot $slot" }
        return if (slot == PRIMARY) PRIMARY_POOL_NAME else "$PRIMARY_POOL_NAME-slot$slot"
    }

    /** The settings key (localStorage, shared by the origin's tabs) of when [slot] was last used, in epoch millis. */
    fun lastUsedKey(slot: Int): String = "tabs.slot$slot.lastUsed"

    /**
     * The secondary slots other than [ownSlot] whose last use ([lastUsedMillis]) is at least [STALE_AFTER_MILLIS] before
     * [nowMillis]. A slot without a recorded use is never a candidate (nothing says how old it is).
     */
    fun staleCandidates(ownSlot: Int, nowMillis: Long, lastUsedMillis: (Int) -> Long?): List<Int> =
        secondary.filter { slot ->
            if (slot == ownSlot) return@filter false
            val lastUsed = lastUsedMillis(slot) ?: return@filter false
            nowMillis - lastUsed >= STALE_AFTER_MILLIS
        }

    private const val PRIMARY_POOL_NAME = "hiki-sahpool"
}

/** Who may use the database in this browser tab (docs/operations.md §5.4). The UI shows a message per state. */
sealed interface TabLockState {
    /** Asking for a slot; nothing may open the database yet. */
    data object Acquiring : TabLockState

    /** This tab holds [slot] and may open that slot's databases ([TabSlots.poolName]). */
    data class Owner(val slot: Int) : TabLockState

    /** Every slot is held by another tab: "Hiki is open in 4 tabs", with a **Use here** button ([TabLock.useHere]). */
    data object AllSlotsTaken : TabLockState

    /** Another tab asked to take over slot 1; this tab is flushing and closing its database. */
    data object Releasing : TabLockState

    /**
     * This tab handed slot 1 to another one: "Opened in another tab", with **Use here** again.
     * [closeFailure] is set if flushing or closing failed; the lock was released anyway, so the other tab is not stuck.
     */
    data class TakenOver(val closeFailure: Throwable? = null) : TabLockState
}

/** A held lock; [release] gives it up (idempotent). */
fun interface HeldLock {
    fun release()
}

/** The browser primitives behind [TabLock]: Web Locks and a BroadcastChannel. Implemented per platform; faked in tests. */
interface TabLockPlatform {
    /** Takes the lock [name] if it is free right now (`ifAvailable: true`), else returns null. */
    suspend fun tryAcquire(name: String): HeldLock?

    /** Waits until the lock [name] is free and takes it. */
    suspend fun acquireWhenFree(name: String): HeldLock

    /** Sends [message] to the other tabs (not to this one). */
    fun broadcast(message: String)

    /** Calls [listener] for every message from other tabs. */
    fun listen(listener: (String) -> Unit)
}

/**
 * The tab-slot lock of the web client (docs/operations.md §5.4).
 *
 * 1. [start] takes the first free slot ([TabSlots]); if all are held the state is [TabLockState.AllSlotsTaken].
 * 2. [useHere] takes a slot that became free meanwhile; otherwise it broadcasts a takeover request for slot 1 and tries
 *    for a free slot for a while (another tab may win slot 1), then shows [TabLockState.AllSlotsTaken] again.
 * 3. The tab owning slot 1 receives it, runs [beforeRelease] (flush, close the database worker), releases the lock and
 *    moves to [TabLockState.TakenOver] (also if that fails, so the other tab is never stuck). Tabs in other slots
 *    ignore the request.
 * 4. The requesting tab gets slot 1 and becomes its owner.
 */
class TabLock(
    private val platform: TabLockPlatform,
    private val scope: CoroutineScope,
    /** Flushes pending edits and closes the database; the lock is released afterwards even if this fails. */
    private val beforeRelease: suspend () -> Unit,
) {
    private val mutableState = MutableStateFlow<TabLockState>(TabLockState.Acquiring)
    private val transitions = Mutex()
    private var heldLock: HeldLock? = null

    val state: StateFlow<TabLockState> = mutableState.asStateFlow()

    init {
        platform.listen { message ->
            if (message == TAKEOVER_REQUEST) scope.launch { handOver() }
        }
    }

    /** Takes the first free slot. Call once at startup. */
    suspend fun start() = transitions.withLock {
        if (mutableState.value != TabLockState.Acquiring) return@withLock
        mutableState.value = takeFreeSlot() ?: TabLockState.AllSlotsTaken
    }

    /**
     * "Use here": a slot that became free, else asks the tab in slot 1 to let go and takes the first slot that is free
     * within [USE_HERE_ATTEMPTS] tries ([USE_HERE_RETRY_MILLIS] apart). Several tabs pressing it at once: one gets slot
     * 1, the others keep trying for a free slot and then show "Hiki is open in 4 tabs" again ([TabLockState.AllSlotsTaken])
     * instead of waiting for slot 1 forever. Never takes a slot over a second time on its own (no ping-pong).
     */
    suspend fun useHere() {
        transitions.withLock {
            val current = mutableState.value
            if (current != TabLockState.AllSlotsTaken && current !is TabLockState.TakenOver) return
            mutableState.value = TabLockState.Acquiring
            takeFreeSlot()?.let { owner ->
                mutableState.value = owner
                return
            }
        }
        platform.broadcast(TAKEOVER_REQUEST)
        // Polled with `ifAvailable` rather than queued on slot 1's lock: a queued request can't be withdrawn, so a tab
        // that lost the race would wait until the winner closes. No timeout around the lock call either: cancelling it
        // after the browser granted the lock would leak the lock.
        repeat(USE_HERE_ATTEMPTS) {
            delay(USE_HERE_RETRY_MILLIS)
            transitions.withLock {
                takeFreeSlot()?.let { owner ->
                    mutableState.value = owner
                    return
                }
            }
        }
        transitions.withLock { mutableState.value = TabLockState.AllSlotsTaken }
    }

    /** Tries the slots in order; the first free one becomes this tab's ([heldLock]). */
    private suspend fun takeFreeSlot(): TabLockState.Owner? {
        for (slot in TabSlots.all) {
            val lock = platform.tryAcquire(TabSlots.lockName(slot)) ?: continue
            heldLock = lock
            return TabLockState.Owner(slot)
        }
        return null
    }

    private suspend fun handOver() = transitions.withLock {
        if (mutableState.value != TabLockState.Owner(TabSlots.PRIMARY)) return@withLock
        mutableState.value = TabLockState.Releasing
        var closeFailure: Throwable? = null
        try {
            beforeRelease()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            closeFailure = failure
        } finally {
            heldLock?.release()
            heldLock = null
            mutableState.value = TabLockState.TakenOver(closeFailure)
        }
    }

    companion object {
        /** The Web Lock of slot 1 (unchanged from the single-tab app) and the BroadcastChannel name. */
        const val LOCK_NAME: String = "hiki-db"

        internal const val TAKEOVER_REQUEST: String = "hiki-db/use-here"

        /** How often "Use here" looks for a free slot after asking slot 1 to let go. */
        const val USE_HERE_RETRY_MILLIS: Long = 250

        /** How many times (~15 s in all: slot 1's tab flushes and closes, the storage worker waits up to ~5 s). */
        const val USE_HERE_ATTEMPTS: Int = 60
    }
}

/**
 * Deletes the databases of tab slots that no account or workspace uses any more (docs/operations.md §5.4): Hide, Sign
 * out and remove and a lost workspace delete only the acting tab's copy, so the other slots' copies are swept at their
 * next start (the own slot, before it opens a database) and by other tabs (a free slot, while holding its lock).
 * [isUnused] decides by name (the accounts registry no longer names it, or names it hidden); a database is only
 * deleted when nothing in it is unsynced ([unsyncedIn] is 0; null: couldn't read, kept), except one [isRemoved] names:
 * a database of an account whose local data was removed ("Sign out and remove", remove account), deleted whatever it
 * holds. Failures keep the database: the next start tries again.
 */
class UnusedDatabaseSweep(
    private val platform: TabLockPlatform,
    /** The files of [slot]'s pool ([WebDatabaseFiles.fileNames]). */
    private val fileNames: suspend (slot: Int) -> List<String>,
    /** The outbox plus refused operations of one database. */
    private val unsyncedIn: suspend (slot: Int, fileName: String) -> Int?,
    /** Deletes the database and its journals; true if it is gone. */
    private val delete: suspend (slot: Int, fileName: String) -> Boolean,
) {
    /** Sweeps [slot], whose lock this tab holds, before anything in it is open. Returns the databases deleted. */
    suspend fun sweepOwn(slot: Int, isUnused: (fileName: String) -> Boolean, isRemoved: (fileName: String) -> Boolean = { false }): List<String> =
        sweep(slot, isUnused, isRemoved)

    /** Sweeps each of [slots] that no tab holds right now (its lock is taken for the sweep). Returns what went. */
    suspend fun sweepOthers(
        slots: List<Int>,
        isUnused: (fileName: String) -> Boolean,
        isRemoved: (fileName: String) -> Boolean = { false },
    ): Map<Int, List<String>> {
        val deleted = LinkedHashMap<Int, List<String>>()
        for (slot in slots) {
            val lock = platform.tryAcquire(TabSlots.lockName(slot)) ?: continue
            try {
                sweep(slot, isUnused, isRemoved).takeIf { it.isNotEmpty() }?.let { deleted[slot] = it }
            } finally {
                lock.release()
            }
        }
        return deleted
    }

    private suspend fun sweep(slot: Int, isUnused: (String) -> Boolean, isRemoved: (String) -> Boolean): List<String> {
        val deleted = ArrayList<String>()
        val candidates = try {
            fileNames(slot).filter(isUnused)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            return deleted
        }
        for (fileName in candidates) {
            try {
                if ((isRemoved(fileName) || unsyncedIn(slot, fileName) == 0) && delete(slot, fileName)) deleted.add(fileName)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                // Kept: the next start tries again.
            }
        }
        return deleted
    }
}

/**
 * Deletes the storage of secondary slots unused for [TabSlots.STALE_AFTER_MILLIS] (docs/operations.md §5.4), at a
 * start that took another slot. A slot is only touched while this tab holds its lock (so no tab can start in it
 * meanwhile), and only deleted when nothing in it is unsynced: [unsyncedIn] counts the outbox and the refused
 * operations of every database in the slot; null (couldn't read, e.g. a database that doesn't open) keeps it.
 */
class StaleSlotCleanup(
    private val platform: TabLockPlatform,
    private val lastUsedMillis: (slot: Int) -> Long?,
    /** Forgets the slot's last use once its storage is gone. */
    private val forgetLastUse: (slot: Int) -> Unit,
    private val unsyncedIn: suspend (slot: Int) -> Int?,
    /** Deletes the slot's storage (its SAH pool); true if it is gone. */
    private val deleteSlot: suspend (slot: Int) -> Boolean,
) {
    /** Cleans up for a tab in [ownSlot]; returns the slots deleted. */
    suspend fun run(ownSlot: Int, nowMillis: Long): List<Int> {
        val deleted = ArrayList<Int>()
        for (slot in TabSlots.staleCandidates(ownSlot, nowMillis, lastUsedMillis)) {
            // In use by another tab right now: not stale after all.
            val lock = platform.tryAcquire(TabSlots.lockName(slot)) ?: continue
            try {
                if (unsyncedIn(slot) != 0) continue
                if (deleteSlot(slot)) {
                    forgetLastUse(slot)
                    deleted.add(slot)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Throwable) {
                // Kept: the next start tries again.
            } finally {
                lock.release()
            }
        }
        return deleted
    }
}
