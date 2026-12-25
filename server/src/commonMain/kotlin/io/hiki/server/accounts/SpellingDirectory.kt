package io.hiki.server.accounts

import io.hiki.core.access.UserId
import io.hiki.core.accounts.SpellingAccountData
import io.hiki.core.accounts.SpellingEntry
import io.hiki.core.accounts.SpellingPatch
import io.hiki.core.accounts.SpellingResponse

/**
 * The user's words, turned-off rules and languages (ui-settings.md §8.2a), one row each in `user_preferences`: the key
 * is [KEY_PREFIX] and the entry's kind and name, the value a `+` (or `-` when removed) and the entry's value,
 * `updated_at` its [SpellingEntry.changedAt]. The keys are not on the preferences' allowlist, so [PreferenceDirectory]
 * neither serves nor changes them. Every query is keyed by the caller's own user id. Never audited, never logged.
 *
 * **The latest change wins**, per entry: a change that is not later than the stored one does nothing. What
 * [SpellingAccountData.isValid] refuses and additions beyond the limits are left out, and the rest is stored.
 */
class SpellingDirectory internal constructor(private val accounts: Accounts) {
    private val database get() = accounts.database

    /** `GET /api/v1/me/spelling`. */
    suspend fun read(userId: UserId): SpellingResponse = database.transaction { SpellingResponse(readEntries(userId)) }

    /** `PATCH /api/v1/me/spelling`: the new set, or null when there are too many changes at once. */
    suspend fun change(userId: UserId, patch: SpellingPatch): SpellingResponse? {
        if (patch.changes.size > SpellingAccountData.MAX_CHANGES) return null
        return database.transaction {
            val entries = readEntries(userId).associateByTo(LinkedHashMap()) { it.key }
            val counts = entries.values.filterNot { it.removed }.groupingBy { it.kind }.eachCount().toMutableMap()
            for (change in patch.changes) {
                if (!SpellingAccountData.isValid(change)) continue
                val previous = entries[change.key]
                if (previous != null && previous.changedAt >= change.changedAt) continue
                val count = counts[change.kind] ?: 0
                val difference = (if (change.removed) 0 else 1) - (if (previous == null || previous.removed) 0 else 1)
                if (difference > 0 && count >= SpellingAccountData.MAX_ENTRIES.getValue(change.kind)) continue
                counts[change.kind] = count + difference
                entries[change.key] = change
                execute(
                    "INSERT INTO user_preferences(user_id, key, value, updated_at) VALUES (?, ?, ?, ?) " +
                        "ON CONFLICT(user_id, key) DO UPDATE SET value = excluded.value, updated_at = excluded.updated_at",
                    userId.value, KEY_PREFIX + change.key, (if (change.removed) "-" else "+") + change.value, change.changedAt,
                )
            }
            for (removed in entries.values.filter { it.removed }.groupBy { it.kind }.values) {
                for (forgotten in removed.sortedByDescending { it.changedAt }.drop(SpellingAccountData.MAX_REMOVED)) {
                    entries.remove(forgotten.key)
                    execute("DELETE FROM user_preferences WHERE user_id = ? AND key = ?", userId.value, KEY_PREFIX + forgotten.key)
                }
            }
            SpellingResponse(entries.values.toList())
        }
    }

    /** A deleted account's words go with it. */
    internal fun AccountsSql.deleteSpelling(userId: UserId) =
        execute("DELETE FROM user_preferences WHERE user_id = ? AND key LIKE '$KEY_PREFIX%'", userId.value)

    private fun AccountsSql.readEntries(userId: UserId): List<SpellingEntry> =
        query("SELECT key, value, updated_at FROM user_preferences WHERE user_id = ? AND key LIKE '$KEY_PREFIX%' ORDER BY key", userId.value) { row ->
            val key = row.text(0).removePrefix(KEY_PREFIX)
            val value = row.text(1)
            SpellingEntry(key.substringBefore('/'), key.substringAfter('/'), value.drop(1), removed = value.startsWith('-'), changedAt = row.long(2))
        }

    internal companion object {
        const val KEY_PREFIX = "spelling/"
    }
}
