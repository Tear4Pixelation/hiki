package io.hiki.app.inbox

import io.hiki.core.notifications.NotificationKind
import io.hiki.core.notifications.NotificationTarget
import kotlinx.coroutines.flow.StateFlow

/**
 * The Inbox's data seam (docs/notifications-api.md §8, ui-inbox.md): one per signed-in account, over all its
 * workspaces. The device holds the user's whole retained set (archived included) in a per-account local store, merges
 * the server's deltas into it and filters and searches it locally ([InboxSearch]). Every action is optimistic on the
 * device, queued while offline and replayed (all are idempotent on the server).
 */
interface InboxRepository {
    /** The device's whole retained set (archived included), newest first; updates on every merge and local change. */
    val state: StateFlow<InboxState>

    /** Fetches the delta now (the socket's `inboxChanged` does this by itself). */
    suspend fun refresh()

    /** `POST /read {ids}`. */
    suspend fun markRead(ids: Collection<String>)

    /** `POST /unread {ids}` (the U key toggles). */
    suspend fun markUnread(ids: Collection<String>)

    /** Marks a page's thread (or, with a null [threadId], the page's MentionInPage items) read: the comments UI path (§7). */
    suspend fun markThreadRead(workspaceId: String, pageId: String, threadId: String?)

    /** "Mark all as read": the ids the device shows under its current filters (`POST /read-all {ids}`). */
    suspend fun markAllRead(ids: Collection<String>)

    suspend fun archive(ids: Collection<String>)

    suspend fun unarchive(ids: Collection<String>)

    suspend fun muteThread(workspaceId: String, pageId: String, threadId: String)

    /**
     * The comments UI's "Mute replies" and its undo (comments.md §3, notifications-api.md §6: `thread_mutes`). A
     * repository without unmuting only mutes.
     */
    suspend fun setThreadMuted(workspaceId: String, pageId: String, threadId: String, muted: Boolean) {
        if (muted) muteThread(workspaceId, pageId, threadId)
    }

    /** "Follow page" / "Unfollow “<page>”" (a manual follow, or a mute of the page's followed-page items). */
    suspend fun setPageFollow(workspaceId: String, pageId: String, follow: Boolean)

    /** `/query` paging for "Search older on the server"; a null [cursor] is the first page. */
    suspend fun queryServer(query: InboxQuery, cursor: String?): InboxQueryResult

    /** `@` suggestions: people of the account's workspaces whose name matches [prefix] (the UI puts actors with items first). */
    suspend fun people(prefix: String): List<InboxPerson>
}

data class InboxState(
    val items: List<InboxItem> = emptyList(),
    /** False until the first local read or sync: the UI shows nothing yet, no empty state. */
    val loaded: Boolean = false,
    /** The server cut the set at its cap (5,000): search results end with "Search older on the server". */
    val capped: Boolean = false,
)

/** One notification as the list shows and search matches it (resolved by the server at read time, §5). */
data class InboxItem(
    val id: String,
    val kind: NotificationKind,
    val sourceKey: String,
    val at: Long,
    val readAt: Long?,
    val archivedAt: Long?,
    /** Null for account events. */
    val actor: InboxActor?,
    val workspaceId: String?,
    val workspaceName: String?,
    val pageId: String?,
    val pageTitle: String?,
    /** The page's icon as the sidebar stores it; null = the default page icon. */
    val pageIcon: String?,
    val target: NotificationTarget?,
    /** Plain text, mentions as "@Name". */
    val excerpt: String?,
    /** The commented text of a text-level comment. */
    val quote: String?,
    /** A Reminder's time and lateness (docs/scheduler.md §2.5). */
    val reminder: io.hiki.core.notifications.ReminderFacts? = null,
    /** A check's finding (docs/scheduler.md §4.3). */
    val check: io.hiki.core.checks.CheckFacts? = null,
) {
    val archived: Boolean get() = archivedAt != null
    val unread: Boolean get() = readAt == null && archivedAt == null
}

/** [id] is the user id of a person, the agent id of an agent, the link id of a link holder. */
data class InboxActor(val id: String, val name: String, val avatarUrl: String?, val isAgent: Boolean, val ownerName: String?)

data class InboxPerson(val userId: String, val name: String, val avatarUrl: String?, val isAgent: Boolean, val ownerName: String?)

/**
 * The filters and search of the panel (ui-inbox.md "Search", "Filters"), the same on the device ([InboxSearch]) and
 * on `/query`. [words]: plain text, every word must match (any order, case and accents ignored) the excerpt, quote,
 * page title, actor name or workspace name. [actorIds]: `@` chips (any of them). [pageIds]: `in:` chips (any of them).
 * [workspaceId]: the scope chip, null = all workspaces. [unread] and [mentions] are independent toggles. [archived]:
 * the Archive view (only archived items); otherwise archived items are left out, except as a search's archived matches.
 */
data class InboxQuery(
    val words: String = "",
    val actorIds: Set<String> = emptySet(),
    val pageIds: Set<String> = emptySet(),
    val workspaceId: String? = null,
    val unread: Boolean = false,
    val mentions: Boolean = false,
    /** docs/scheduler.md Q3: the Reminders filter (fired reminders here; upcoming ones come from the reminders list). */
    val reminders: Boolean = false,
    val archived: Boolean = false,
) {
    /** True when words or chips are entered (a search, which also looks through the archive). */
    val isSearch: Boolean get() = words.isNotBlank() || actorIds.isNotEmpty() || pageIds.isNotEmpty()
}

sealed interface InboxQueryResult {
    data class Page(val items: List<InboxItem>, val nextCursor: String?) : InboxQueryResult

    data object Offline : InboxQueryResult
}
