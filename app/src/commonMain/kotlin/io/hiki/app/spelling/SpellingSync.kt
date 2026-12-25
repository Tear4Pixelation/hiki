package io.hiki.app.spelling

import io.hiki.app.accounts.AccountBackend
import io.hiki.app.accounts.AccountCallResult
import io.hiki.core.accounts.SpellingAccountData
import io.hiki.core.accounts.SpellingPatch
import io.hiki.core.accounts.SpellingResponse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The account's words, rules and languages on its server (`GET`/`PATCH /api/v1/me/spelling`), by the account's key in
 * [AccountBackend]. Null: offline, signed out, or an older server without them; the app keeps its own and tries later.
 */
interface SpellingRemote {
    suspend fun fetch(accountKey: String): SpellingResponse?

    suspend fun change(accountKey: String, patch: SpellingPatch): SpellingResponse?
}

fun AccountBackend.spellingRemote(): SpellingRemote = object : SpellingRemote {
    override suspend fun fetch(accountKey: String): SpellingResponse? = (spelling(accountKey) as? AccountCallResult.Done)?.value

    override suspend fun change(accountKey: String, patch: SpellingPatch): SpellingResponse? =
        (changeSpelling(accountKey, patch) as? AccountCallResult.Done)?.value
}

/**
 * **Words, rules and languages follow the account** (ui-settings.md §8.2a). Changes apply on this device at once and
 * stay pending in [entries] until the server has them; everything else is the server's. The server decides per entry by
 * the time of the change, so sending something twice, or late, does no harm. One instance per [entries].
 */
class SpellingSync(private val entries: SpellingEntries, private val remote: SpellingRemote, private val scope: CoroutineScope) {
    /** [entriesKey] is the account in [SpellingEntries], [remoteKey] the same one in [SpellingRemote]. */
    private data class SyncedAccount(val entriesKey: String, val remoteKey: String)

    private var account: SyncedAccount? = null
    private val syncLock = Mutex()

    init {
        entries.onUserChange = { account?.let { current -> scope.launch { sync(current, fetches = false) } } }
    }

    /** Follows an account from now on (null: none), and syncs it. Call it again when the server may be back. */
    fun useAccount(entriesKey: String?, remoteKey: String?) {
        val next = if (entriesKey == null || remoteKey == null) null else SyncedAccount(entriesKey, remoteKey)
        account = next
        if (next != null) scope.launch { sync(next, fetches = true) }
    }

    /** Sends what is pending; [fetches]: asks the server also when nothing is. */
    private suspend fun sync(synced: SyncedAccount, fetches: Boolean) = syncLock.withLock {
        val pending = entries.pendingOf(synced.entriesKey)
        if (pending.isEmpty() && fetches) {
            entries.adopt(synced.entriesKey, remote.fetch(synced.remoteKey)?.entries ?: return@withLock)
        }
        for (changes in pending.chunked(SpellingAccountData.MAX_CHANGES)) {
            val answer = remote.change(synced.remoteKey, SpellingPatch(changes)) ?: return@withLock
            entries.adopt(synced.entriesKey, answer.entries, sent = changes)
        }
    }
}
