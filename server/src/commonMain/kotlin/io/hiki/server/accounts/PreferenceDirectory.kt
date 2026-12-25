package io.hiki.server.accounts

import io.hiki.core.access.UserId
import io.hiki.core.accounts.AccountPreferences
import io.hiki.core.accounts.PreferenceRefusals
import io.hiki.core.accounts.PreferencesPatch
import io.hiki.core.accounts.PreferencesResponse

/** The answer to a change: the new set, or why nothing was stored. */
sealed interface PreferenceChange {
    data class Done(val response: PreferencesResponse) : PreferenceChange

    data class Refused(val error: String) : PreferenceChange
}

/**
 * The user's own preferences in `accounts.db` (`user_preferences`, ui-settings.md §8.2): only allowlisted keys
 * ([AccountPreferences.ALLOWED_KEYS], fewer than [AccountPreferences.MAX_KEYS]), values of at most
 * [AccountPreferences.MAX_VALUE_BYTES] bytes without control characters. Every query is keyed by the caller's own user
 * id: there is no parameter that names another user. Never audited (like the consent state), never in a workspace file.
 *
 * **Last write wins** per key by the server's receive time: changes apply in the order they arrive, each in one
 * transaction. A write's `updated_at` is the clock, or the user's previous maximum + 1, so the version (the maximum
 * `updated_at` of the stored keys; 0 for none) moves with every write. The rows of [SpellingDirectory] don't count.
 */
class PreferenceDirectory internal constructor(private val accounts: Accounts) {
    private val database get() = accounts.database
    private val clock get() = accounts.clock

    /** `GET /api/v1/me/preferences`. */
    suspend fun read(userId: UserId): PreferencesResponse = database.transaction { readSet(userId) }

    /** `PATCH /api/v1/me/preferences`: validates every key and value first, then applies all of it in one transaction. */
    suspend fun change(userId: UserId, patch: PreferencesPatch): PreferenceChange {
        if (patch.set.size + patch.remove.size > AccountPreferences.MAX_KEYS) return PreferenceChange.Refused(PreferenceRefusals.TOO_MANY)
        for (key in patch.remove) AccountPreferences.refusalOf(key, null)?.let { return PreferenceChange.Refused(it) }
        for ((key, value) in patch.set) AccountPreferences.refusalOf(key, value)?.let { return PreferenceChange.Refused(it) }
        val removed = patch.remove.toSet()
        val now = clock.now().millis()
        return database.transaction {
            val previous = queryOne("SELECT COALESCE(MAX(updated_at), 0) FROM user_preferences WHERE user_id = ? AND key NOT LIKE '${SpellingDirectory.KEY_PREFIX}%'", userId.value) { row -> row.long(0) } ?: 0L
            val stamp = maxOf(now, previous + 1)
            for ((key, value) in patch.set) {
                if (key in removed) continue
                execute(
                    "INSERT INTO user_preferences(user_id, key, value, updated_at) VALUES (?, ?, ?, ?) " +
                        "ON CONFLICT(user_id, key) DO UPDATE SET value = excluded.value, updated_at = excluded.updated_at",
                    userId.value, key, value, stamp,
                )
            }
            for (key in removed) execute("DELETE FROM user_preferences WHERE user_id = ? AND key = ?", userId.value, key)
            PreferenceChange.Done(readSet(userId))
        }
    }

    /**
     * The user's opaque reminder tag (docs/scheduler.md §2.2, [AccountPreferences.REMINDER_TAG]): created on first use,
     * 16 random URL-safe characters, never served by [read] and never writable by a client.
     */
    suspend fun reminderTag(userId: UserId): String = database.transaction {
        queryOne("SELECT value FROM user_preferences WHERE user_id = ? AND key = ?", userId.value, AccountPreferences.REMINDER_TAG) { it.text(0) }
            ?: newReminderTag().also { tag ->
                execute(
                    "INSERT INTO user_preferences(user_id, key, value, updated_at) VALUES (?, ?, ?, 0)",
                    userId.value, AccountPreferences.REMINDER_TAG, tag,
                )
            }
    }

    /** The user whose reminder tag is [tag], or null (a chip copied from someone else's text, a made-up tag). */
    suspend fun ownerOfReminderTag(tag: String): UserId? = database.transaction {
        queryOne("SELECT user_id FROM user_preferences WHERE key = ? AND value = ?", AccountPreferences.REMINDER_TAG, tag) { UserId(it.text(0)) }
    }

    /** The user's time zone preference ([AccountPreferences.TIME_ZONE]), or null. */
    suspend fun timeZone(userId: UserId): String? = database.transaction {
        queryOne("SELECT value FROM user_preferences WHERE user_id = ? AND key = ?", userId.value, AccountPreferences.TIME_ZONE) { it.text(0) }
    }

    private fun newReminderTag(): String {
        val alphabet = "abcdefghijkmnpqrstuvwxyz23456789"
        return io.hiki.server.crypto.secureRandomBytes(16).joinToString("") { byte -> alphabet[(byte.toInt() and 0xFF) % alphabet.length].toString() }
    }

    private fun AccountsSql.readSet(userId: UserId): PreferencesResponse {
        val values = LinkedHashMap<String, String>()
        var latest = 0L
        query("SELECT key, value, updated_at FROM user_preferences WHERE user_id = ? AND key NOT LIKE '${SpellingDirectory.KEY_PREFIX}%' ORDER BY key", userId.value) { row ->
            // A key a later version takes off the allowlist stays stored but is never served.
            if (row.text(0) in AccountPreferences.ALLOWED_KEYS) values[row.text(0)] = row.text(1)
            latest = maxOf(latest, row.long(2))
        }
        return PreferencesResponse(values, latest)
    }
}
