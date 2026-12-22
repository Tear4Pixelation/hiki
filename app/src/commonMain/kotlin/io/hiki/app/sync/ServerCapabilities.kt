package io.hiki.app.sync

import io.hiki.app.data.KeyValueStorage
import io.hiki.core.sync.ServerFeatures
import io.hiki.storage.accounts.AccountApiResult
import io.hiki.storage.accounts.AccountHttpApi
import kotlinx.coroutines.delay
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * What the session's server can do (`GET /health` `features`, [ServerFeatures]): features whose safety rests on a
 * server check are offered only against a server that lists them (docs/embeds.md §7: `/embed` needs the server's
 * View check on the source). A local-only session has no server and supports everything; the desktop's embedded
 * server is this build ([SyncTarget.knownFeatures]); any other server is asked, and its last answer is kept on the
 * device so an offline start offers what the server offered last time.
 */
object ServerCapabilities {
    /** Every feature this build knows: a session without a server, or a server of this build. */
    val ALL: Set<String> = ServerFeatures.ALL.toSet()

    internal fun cacheKey(baseUrl: String): String = "serverFeatures:" + baseUrl.trimEnd('/')

    /** The features to start with: known, or the last answer kept for [target]'s server (none before the first). */
    fun initial(target: SyncTarget?, storage: KeyValueStorage): Set<String> = when {
        target == null -> ALL
        target.knownFeatures != null -> target.knownFeatures
        else -> storage.read(cacheKey(target.baseUrl))?.let(::decode).orEmpty()
    }

    /**
     * Asks [target]'s server until it answers (retrying with backoff while it can't be reached), keeps the answer and
     * hands it to [onFeatures]. Nothing to ask for a known or absent server. [fetch] returns null when unreachable.
     */
    suspend fun refresh(
        target: SyncTarget?,
        storage: KeyValueStorage,
        onFeatures: (Set<String>) -> Unit,
        fetch: suspend (baseUrl: String) -> List<String>? = ::fetchFeatures,
        firstRetry: Duration = 2.seconds,
    ) {
        if (target == null || target.knownFeatures != null) return
        var wait = firstRetry
        while (true) {
            val features = fetch(target.baseUrl)
            if (features != null) {
                storage.write(cacheKey(target.baseUrl), features.joinToString(","))
                onFeatures(features.toSet())
                return
            }
            delay(wait)
            wait = (wait * 2).coerceAtMost(MAX_RETRY)
        }
    }

    /** The server's `features` (empty from a server older than the field), or null when it can't be reached. */
    suspend fun fetchFeatures(baseUrl: String): List<String>? =
        (AccountHttpApi(baseUrl).health() as? AccountApiResult.Success)?.value?.features

    private fun decode(stored: String): Set<String> = stored.split(',').filter { it.isNotBlank() }.toSet()

    private val MAX_RETRY = 5.minutes
}
