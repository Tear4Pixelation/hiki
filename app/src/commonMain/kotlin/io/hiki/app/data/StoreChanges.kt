package io.hiki.app.data

import io.hiki.storage.StoreEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onSubscription

/**
 * A signal for "load (again)" from the store's [events]: one as soon as the subscription is in place, then one per
 * event that [touches] what the collector shows (a rebase always does).
 *
 * The first signal is the first load. It comes after subscribing, never before: a load started first (`onStart`, or a
 * load before `collect`) could read the store just before a commit whose event was then emitted before the
 * subscription existed, and that change was never shown (the type editor kept a registry without a property written
 * right after the session opened; UI tests timed out waiting for it).
 */
fun storeChanges(events: SharedFlow<StoreEvent>, touches: (StoreEvent.OperationCommitted) -> Boolean): Flow<Unit> {
    val withStart: SharedFlow<StoreEvent?> = events
    return withStart
        .onSubscription { emit(null) }
        .filter { event ->
            when (event) {
                null, is StoreEvent.Rebased -> true
                is StoreEvent.OperationCommitted -> touches(event)
            }
        }
        .map { }
}
