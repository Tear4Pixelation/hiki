package io.hiki.app.accounts

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred

/**
 * The workspace a start would reopen for the account this device remembers as signed in (docs/web-load-perf.md P7):
 * the last opened account, still signed in, never retired, and its last opened workspace, shown and not removed.
 * Null whenever any of that doesn't hold: nothing is prepared then.
 */
data class RememberedStart(val accountKey: String, val userId: String, val databaseName: String) {
    /**
     * Whether the start, after its account check (`/me`), opens exactly this: the same account, still signed in as the
     * same user, the same database, with a sync target (a signed-out account opens without one). A `/me` that timed out
     * leaves the remembered account as it was, so this holds then, as today's offline start opens the same database.
     */
    fun confirmedBy(opening: WorkspaceOpening, state: AccountRegistryState): Boolean {
        if (opening.accountKey != accountKey || opening.databaseName != databaseName || opening.syncTarget == null) return false
        if (accountKey in state.retiredAccountKeys || databaseName in state.removedDatabaseNames) return false
        val slot = state.servers.firstNotNullOfOrNull { server -> server.slots.firstOrNull { it.accountKey == accountKey } } ?: return false
        return slot.signedOut == null && slot.account?.userId == userId
    }

    companion object {
        /** The remembered signed-in start on [serverKey], or null (see [RememberedStart]). */
        fun of(state: AccountRegistryState, serverKey: String): RememberedStart? {
            val accountKey = state.lastOpenedAccountKey ?: return null
            if (accountKey in state.retiredAccountKeys) return null
            val server = state.servers.firstOrNull { it.serverKey == serverKey } ?: return null
            val slot = server.slots.firstOrNull { it.accountKey == accountKey } ?: return null
            val account = slot.account ?: return null
            if (slot.signedOut != null) return null
            val workspace = slot.workspaces.firstOrNull { it.id == slot.lastOpenedWorkspaceId && !it.hidden } ?: return null
            if (workspace.databaseName in state.removedDatabaseNames) return null
            return RememberedStart(accountKey, account.userId, workspace.databaseName)
        }
    }
}

/**
 * A [remembered] workspace prepared while the start checks the account (docs/web-load-perf.md P7): [preparing] opens
 * it (worker, migrations, checks) and reads its page tree and first page into memory. Nothing of it is shown anywhere:
 * the prepared value stays in here until [take] hands it to the session opening that `/me` confirmed
 * ([RememberedStart.confirmedBy]); any other outcome closes it with [close] unused. Either way it is handed out or
 * closed exactly once. [preparing] must not throw (a failed preparation is null: the start opens as today).
 */
class StartPreparation<Prepared : Any>(
    val remembered: RememberedStart,
    private val preparing: Deferred<Prepared?>,
    private val close: suspend (Prepared) -> Unit,
) {
    private var finished = false

    /** Whether it was handed out or discarded (nothing is held any more). */
    val isFinished: Boolean get() = finished

    /** Waits until the preparation has finished (opened, or given up), without taking it. */
    suspend fun awaitSettled() {
        resultOrNull()
    }

    /**
     * The prepared value when [opening] is what it was prepared for and [state] (the registry after `/me`) confirms the
     * same signed-in account; otherwise closes it and returns null. Only once: later calls return null.
     */
    suspend fun take(opening: WorkspaceOpening, state: AccountRegistryState): Prepared? {
        if (finished) return null
        finished = true
        val prepared = resultOrNull() ?: return null
        if (remembered.confirmedBy(opening, state)) return prepared
        close(prepared)
        return null
    }

    /** Closes whatever was prepared, unused (another account, signed out, the start failed or changed course). */
    suspend fun discard() {
        if (finished) return
        finished = true
        resultOrNull()?.let { close(it) }
    }

    private suspend fun resultOrNull(): Prepared? = try {
        preparing.await()
    } catch (cancelled: CancellationException) {
        if (preparing.isCancelled) null else throw cancelled
    } catch (failure: Throwable) {
        null
    }
}
