package io.hiki.app.inbox

import io.hiki.app.data.KeyValueStorage
import io.hiki.core.notifications.InboxIdsRequest
import io.hiki.core.notifications.InboxReadRequest
import io.hiki.core.notifications.InboxWireItem
import io.hiki.core.notifications.PageFollowRequest
import io.hiki.core.notifications.ThreadMuteRequest
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * What the device keeps of one account's inbox (notifications-api.md §8 "Storage on the device"): the merged set as the
 * server resolved it, the delta position, and the state changes not yet confirmed (replayed in order; all idempotent).
 */
@Serializable
data class StoredInbox(
    val version: Long = 0,
    val accessHash: String? = null,
    val capped: Boolean = false,
    val items: List<InboxWireItem> = emptyList(),
    val pending: List<PendingInboxAction> = emptyList(),
)

/** One queued state change: [path] is the endpoint; exactly one body is set. */
@Serializable
data class PendingInboxAction(
    val path: String,
    val ids: InboxIdsRequest? = null,
    val read: InboxReadRequest? = null,
    val follow: PageFollowRequest? = null,
    val mute: ThreadMuteRequest? = null,
    /** When it was done here: the optimistic read or archive time. */
    val at: Long = 0,
)

/** The per-account local store of the inbox, never inside a workspace database; [clear] runs on sign-out. */
interface InboxLocalStore {
    fun load(accountKey: String): StoredInbox?

    fun save(accountKey: String, inbox: StoredInbox)

    fun clear(accountKey: String)
}

/**
 * [InboxLocalStore] in the app's settings store ([KeyValueStorage]: the desktop's properties file, Android's
 * SharedPreferences, the web's localStorage), one JSON value per account. The set is bounded by retention and the
 * 5,000-item cap; unreadable contents start empty (the next sync is a full snapshot).
 */
class KeyValueInboxStore(private val storage: KeyValueStorage) : InboxLocalStore {
    override fun load(accountKey: String): StoredInbox? {
        val text = storage.read(keyOf(accountKey)) ?: return null
        return try {
            json.decodeFromString(StoredInbox.serializer(), text)
        } catch (failure: SerializationException) {
            null
        } catch (failure: IllegalArgumentException) {
            null
        }
    }

    override fun save(accountKey: String, inbox: StoredInbox) = storage.write(keyOf(accountKey), json.encodeToString(StoredInbox.serializer(), inbox))

    override fun clear(accountKey: String) = storage.write(keyOf(accountKey), null)

    private fun keyOf(accountKey: String): String = "$KEY_PREFIX$accountKey"

    companion object {
        const val KEY_PREFIX = "inbox."
        private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
    }
}

/** An [InboxLocalStore] in memory, for tests and previews. */
class InMemoryInboxStore : InboxLocalStore {
    val stored = HashMap<String, StoredInbox>()

    override fun load(accountKey: String): StoredInbox? = stored[accountKey]

    override fun save(accountKey: String, inbox: StoredInbox) {
        stored[accountKey] = inbox
    }

    override fun clear(accountKey: String) {
        stored.remove(accountKey)
    }
}
