package io.hiki.server.notifications

import io.hiki.core.notifications.NotificationEvent
import io.hiki.core.notifications.NotificationKind
import io.hiki.core.notifications.NotificationTarget
import io.hiki.core.sql.SqlRow
import io.hiki.server.accounts.AccountsSql
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * The SQL of the Inbox in `accounts.db` (notifications-api.md §7, §8), shared by [InAppNotifier] and [InboxService].
 * Every function runs inside the caller's `database.transaction`.
 *
 * Versions: each user has one counter in `inbox_versions` that only grows. A transaction that changes the user's
 * items takes the next value once ([nextVersion]) and stamps it on every row it writes and every tombstone it leaves,
 * so a device that has seen version `v` gets exactly what changed after it.
 */
internal object InboxStore {
    const val COLUMNS = "id, user_id, kind, payload_json, created_at, read_at, source_key, workspace_id, page_id, thread_id, archived_at, version"

    /** How long a tombstone is kept (§8): a device away longer gets a full snapshot. */
    const val TOMBSTONE_DAYS = 30

    /** The largest number of SQL parameters one `IN (…)` list takes here (SQLite's limit is far above it). */
    const val CHUNK = 400

    val json = Json { ignoreUnknownKeys = true; encodeDefaults = false; explicitNulls = false }

    fun readRow(row: SqlRow): StoredNotification = StoredNotification(
        id = row.text(0), userId = row.text(1), kind = row.text(2), payloadJson = row.text(3), createdAt = row.long(4),
        readAt = if (row.isNull(5)) null else row.long(5), sourceKey = row.textOrNull(6), workspaceId = row.textOrNull(7),
        pageId = row.textOrNull(8), threadId = row.textOrNull(9), archivedAt = if (row.isNull(10)) null else row.long(10),
        version = row.long(11),
    )

    /** The user's counter, plus one, stored. */
    fun AccountsSql.nextVersion(userId: String): Long {
        execute("INSERT OR IGNORE INTO inbox_versions(user_id, version, floor) VALUES (?, 0, 0)", userId)
        execute("UPDATE inbox_versions SET version = version + 1 WHERE user_id = ?", userId)
        return currentVersion(userId).first
    }

    /** The user's counter and floor (the newest version whose tombstones were pruned); (0, 0) before any write. */
    fun AccountsSql.currentVersion(userId: String): Pair<Long, Long> =
        queryOne("SELECT version, floor FROM inbox_versions WHERE user_id = ?", userId) { it.long(0) to it.long(1) } ?: (0L to 0L)

    /**
     * Deletes the rows [where] selects (with [arguments]) and leaves a tombstone per row, one new version per user.
     * Returns each touched user's new version.
     */
    fun AccountsSql.deleteWithTombstones(where: String, now: Long, vararg arguments: Any?): Map<String, Long> {
        val doomed = query("SELECT id, user_id FROM notifications WHERE $where", *arguments) { it.text(0) to it.text(1) }
        if (doomed.isEmpty()) return emptyMap()
        val versions = HashMap<String, Long>()
        for ((id, userId) in doomed) {
            val version = versions.getOrPut(userId) { nextVersion(userId) }
            execute("DELETE FROM notifications WHERE id = ?", id)
            execute("INSERT OR REPLACE INTO notification_tombstones(user_id, id, version, at) VALUES (?, ?, ?, ?)", userId, id, version, now)
        }
        return versions
    }

    /** "?, ?, ?" for [count] parameters. */
    fun placeholders(count: Int): String = List(count) { "?" }.joinToString(", ")
}

/** One `notifications` row. [kind] is the wire name (a removed kind reads as null in [event]). */
internal class StoredNotification(
    val id: String,
    val userId: String,
    val kind: String,
    val payloadJson: String,
    val createdAt: Long,
    val readAt: Long?,
    val sourceKey: String?,
    val workspaceId: String?,
    val pageId: String?,
    val threadId: String?,
    val archivedAt: Long?,
    val version: Long,
) {
    val unread: Boolean get() = readAt == null && archivedAt == null

    /**
     * The stored event, or null for a kind this server no longer knows. Rows written before schema 11 hold a flat map
     * of strings (`{"sessionId": …}`): they read as an account event.
     */
    val event: NotificationEvent? by lazy {
        val kind = NotificationKind.fromWire(kind) ?: return@lazy null
        runCatching { InboxStore.json.decodeFromString(NotificationEvent.serializer(), payloadJson) }.getOrNull()
            ?.copy(kind = kind)
            ?: run {
                val legacy = runCatching { InboxStore.json.parseToJsonElement(payloadJson) as? JsonObject }.getOrNull()
                val sessionId = legacy?.get("sessionId")?.jsonPrimitive?.content
                NotificationEvent(
                    kind = kind, sourceKey = sourceKey ?: "legacy:$id", fresh = true, at = createdAt, actor = null,
                    target = sessionId?.let { NotificationTarget(sessionId = it) },
                )
            }
    }
}

/** The account events' shape (no actor, no page): NewSignIn and ResetLinkCreated. */
fun accountEvent(kind: NotificationKind, sourceKey: String, at: Long, sessionId: String? = null): NotificationEvent =
    NotificationEvent(kind = kind, sourceKey = sourceKey, fresh = true, at = at, actor = null, target = sessionId?.let { NotificationTarget(sessionId = it) })
