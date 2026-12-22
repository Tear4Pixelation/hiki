package io.hiki.core.notifications

import kotlinx.serialization.Serializable

/**
 * The Inbox's HTTP bodies (docs/notifications-api.md §8), shared by the server and the device. Items arrive resolved
 * (names, titles) for the current access snapshot; the device stores them as they are and filters them locally.
 */
object InboxApi {
    const val PATH: String = "/api/v1/me/inbox"
    const val QUERY_PATH: String = "/api/v1/me/inbox/query"
    const val READ_PATH: String = "/api/v1/me/inbox/read"
    const val UNREAD_PATH: String = "/api/v1/me/inbox/unread"
    const val READ_ALL_PATH: String = "/api/v1/me/inbox/read-all"
    const val ARCHIVE_PATH: String = "/api/v1/me/inbox/archive"
    const val UNARCHIVE_PATH: String = "/api/v1/me/inbox/unarchive"
    const val FOLLOWS_PATH: String = "/api/v1/me/follows"
    const val THREAD_MUTES_PATH: String = "/api/v1/me/thread-mutes"

    /** The newest items a response holds at most (unread always included); the device keeps at most as many. */
    const val CAP: Int = 5_000

    /** `/query`'s default and largest page. */
    const val QUERY_LIMIT: Int = 50
    const val MAX_QUERY_LIMIT: Int = 200

    /** The most ids one state change may name. */
    const val MAX_IDS: Int = 5_000
}

/** One resolved item. [kind] is the wire name: a device skips kinds it doesn't know (a newer server). */
@Serializable
data class InboxWireItem(
    val id: String,
    val kind: String,
    val sourceKey: String,
    val at: Long,
    val readAt: Long? = null,
    val archivedAt: Long? = null,
    val actor: InboxWireActor? = null,
    val workspaceId: String? = null,
    val workspaceName: String? = null,
    val pageId: String? = null,
    val pageTitle: String? = null,
    val pageIcon: String? = null,
    /** The titles of the page's visible ancestors, root first. */
    val pagePath: List<String> = emptyList(),
    val target: NotificationTarget? = null,
    val excerpt: String? = null,
    val quote: String? = null,
    /** The user's change counter at the item's last write. */
    val version: Long = 0,
    /** A Reminder's time and lateness (docs/scheduler.md §2.5). */
    val reminder: ReminderFacts? = null,
    /** A check's finding (docs/scheduler.md §4.3). */
    val check: io.hiki.core.checks.CheckFacts? = null,
)

/** [kind]: `person` | `agent` | `link`. [id]: the user, agent or link id. */
@Serializable
data class InboxWireActor(
    val kind: String,
    val id: String,
    val name: String,
    val avatarUrl: String? = null,
    val ownerName: String? = null,
) {
    companion object {
        const val PERSON = "person"
        const val AGENT = "agent"
        const val LINK = "link"
    }
}

/**
 * `GET /api/v1/me/inbox?since=&accessHash=`. [full]: [items] is the whole set (replace the stored one); otherwise
 * upsert [items] and drop [removed]. [capped]: the full set was cut at [InboxApi.CAP].
 */
@Serializable
data class InboxDelta(
    val items: List<InboxWireItem> = emptyList(),
    val removed: List<String> = emptyList(),
    val version: Long,
    val accessHash: String,
    val full: Boolean,
    val capped: Boolean = false,
    val unread: Int = 0,
    val unreadMentions: Int = 0,
)

/** `GET /api/v1/me/inbox/query`: one page, newest first; [nextCursor] null at the end. */
@Serializable
data class InboxQueryPage(val items: List<InboxWireItem>, val nextCursor: String? = null)

/** The body of `read` (either [ids], or a page's thread: [threadId] null = the page's MentionInPage items). */
@Serializable
data class InboxReadRequest(
    val ids: List<String> = emptyList(),
    val workspaceId: String? = null,
    val pageId: String? = null,
    val threadId: String? = null,
)

/** The body of `unread`, `read-all`, `archive`, `unarchive`. */
@Serializable
data class InboxIdsRequest(val ids: List<String>)

/** `POST /api/v1/me/follows`; [state]: `follow` | `mute` | `none` (remove the row: automatic follows may come back). */
@Serializable
data class PageFollowRequest(val workspaceId: String, val pageId: String, val state: String)

/** `POST /api/v1/me/thread-mutes`. */
@Serializable
data class ThreadMuteRequest(val workspaceId: String, val threadId: String, val muted: Boolean = true)

/** The answer of every state change: the user's new version (the socket sends it too). */
@Serializable
data class InboxChanged(val version: Long)
