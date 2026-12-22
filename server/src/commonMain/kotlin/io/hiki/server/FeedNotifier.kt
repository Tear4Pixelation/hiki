package io.hiki.server

import io.hiki.core.sync.FeedScope
import io.hiki.core.sync.FeedVisibility
import kotlinx.coroutines.channels.Channel
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/**
 * Per-replica feed notifications (docs/accounts.md A18 "Notifications", A21): a device is nudged only when something
 * it may see changed. After every commit the writer hands over the scopes the commit touched (each written row's scope
 * before and after) and the new access snapshot ([committed]); each subscription decides for its principal:
 *
 * - the principal's visibility changed (a grant, a revoke, a move across a permission boundary, a level change), or
 * - a touched scope is visible to it now.
 *
 * Nothing else nudges, so the nudges a principal receives depend only on what it can see (noninterference, A35 suite 4:
 * busy hidden pages produce no extra `feed` messages). Commits that arrive while a subscriber is busy are merged (their
 * touched scopes accumulate), never dropped. The writer only appends to each subscription; the decisions (which resolve
 * access) run on the subscriber's side.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class FeedNotifier(
    private val latest: () -> AccessSnapshot,
    private val visibilityOf: (AccessSnapshot, String) -> FeedVisibility,
) {
    private val subscriptions = AtomicReference<List<Subscription>>(emptyList())

    /**
     * What happened since a subscription last decided: the scopes touched, the newest snapshot, and whether a scope was
     * left out because this socket got all of its rows live ([liveOnly], RTC R3).
     */
    private class Pending(val touched: Set<FeedScope>, val snapshot: AccessSnapshot, val liveOnly: Boolean = false)

    /** What a subscription must do now (RTC R3 adds [Lazy]). */
    enum class Decision {
        /** Nothing this principal can see changed. */
        None,

        /** Fetch the feed now. */
        Now,

        /** Only rows this socket already got live changed: fetch the feed after a quiet moment (cursor, confirmations). */
        Lazy,
    }

    /**
     * A subscription of [principalKey]; [socketId] (RTC R3) identifies the socket, so commits it received live in full
     * ([committed]'s `delivered`) nudge it lazily.
     */
    inner class Subscription internal constructor(val principalKey: String, val socketId: Long? = null) : AutoCloseable {
        private var visibility: FeedVisibility = visibilityOf(latest(), principalKey)
        private val pending = AtomicReference<Pending?>(null)
        private val signal = Channel<Unit>(Channel.CONFLATED)

        internal fun offer(touched: Set<FeedScope>, snapshot: AccessSnapshot, delivered: Map<FeedScope, Set<Long>> = emptyMap()) {
            val socket = socketId
            val mine = if (socket == null || delivered.isEmpty()) touched else touched.filterTo(LinkedHashSet()) { delivered[it]?.contains(socket) != true }
            val liveOnly = mine.size != touched.size
            while (true) {
                val current = pending.load()
                val merged = if (current == null) {
                    Pending(mine, snapshot, liveOnly)
                } else {
                    Pending(current.touched + mine, snapshot, current.liveOnly || liveOnly)
                }
                if (pending.compareAndSet(current, merged)) break
            }
            signal.trySend(Unit)
        }

        /**
         * Takes everything that happened since the last call and says whether this principal must fetch its feed.
         * Deterministic for a given sequence of commits (the noninterference test calls it after every step).
         */
        fun poll(): Boolean = decide() == Decision.Now

        /** [poll] with the lazy case (RTC R3): [Decision.Lazy] when only rows this socket got live changed. */
        fun decide(): Decision {
            val taken = pending.exchange(null) ?: return Decision.None
            val after = visibilityOf(taken.snapshot, principalKey)
            val nudge = after != visibility || taken.touched.any(after::admits)
            visibility = after
            return when {
                nudge -> Decision.Now
                taken.liveOnly -> Decision.Lazy
                else -> Decision.None
            }
        }

        /** Suspends until this principal must fetch its feed. */
        suspend fun awaitNudge() {
            while (true) {
                signal.receive()
                if (poll()) return
            }
        }

        /** Suspends until this principal must fetch its feed now or lazily (RTC R3); never returns [Decision.None]. */
        suspend fun awaitDecision(): Decision {
            while (true) {
                signal.receive()
                val decision = decide()
                if (decision != Decision.None) return decision
            }
        }

        override fun close() {
            while (true) {
                val current = subscriptions.load()
                if (subscriptions.compareAndSet(current, current - this)) break
            }
            signal.close()
        }
    }

    /** Starts watching for [principalKey] from the current state on. */
    fun subscribe(principalKey: String, socketId: Long? = null): Subscription {
        val subscription = Subscription(principalKey, socketId)
        while (true) {
            val current = subscriptions.load()
            if (subscriptions.compareAndSet(current, current + subscription)) break
        }
        return subscription
    }

    /**
     * A commit (or an access command) took effect: [touched] scopes changed, [snapshot] is the access state after it.
     * [delivered] (RTC R3): per scope that only live-relayed operations touched, the sockets that hold all of them.
     */
    fun committed(touched: Set<FeedScope>, snapshot: AccessSnapshot, delivered: Map<FeedScope, Set<Long>> = emptyMap()) {
        for (subscription in subscriptions.load()) subscription.offer(touched, snapshot, delivered)
    }
}
