package io.hiki.app.inbox

import io.hiki.core.notifications.InboxMatching

/** What the list shows for a query: [items] first, then [archivedMatches] under "Archived · N" (a search only). */
data class InboxSearchResult(val items: List<InboxItem>, val archivedMatches: List<InboxItem>)

/**
 * The device's filters and search over the local set (docs/notifications-api.md §8, ui-inbox.md "Search" and
 * "Filters"); `/query` on the server applies the same rules. Pure; keeps the order of the input (newest first).
 */
object InboxSearch {
    fun apply(items: List<InboxItem>, query: InboxQuery): InboxSearchResult {
        val words = InboxMatching.words(query.words)
        if (query.archived) {
            // The Archive view: only archived items; Unread is hidden there, so it never applies.
            return InboxSearchResult(items.filter { it.archived && matches(it, query.copy(unread = false), words) }, emptyList())
        }
        val active = items.filter { !it.archived && matches(it, query, words) }
        val archived = if (query.isSearch && !query.unread) items.filter { it.archived && matches(it, query, words) } else emptyList()
        return InboxSearchResult(active, archived)
    }

    /** True if [item] passes the scope, the toggles, the chips and [words] (folded, see [InboxMatching.words]); ignores archive state. */
    fun matches(item: InboxItem, query: InboxQuery, words: List<String> = InboxMatching.words(query.words)): Boolean {
        if (!inScope(item, query.workspaceId)) return false
        if (query.unread && !item.unread) return false
        if (query.mentions && !item.kind.isMention) return false
        if (query.reminders && item.kind != io.hiki.core.notifications.NotificationKind.Reminder) return false
        if (query.actorIds.isNotEmpty() && item.actor?.id !in query.actorIds) return false
        if (query.pageIds.isNotEmpty() && item.pageId !in query.pageIds) return false
        return InboxMatching.matches(words, listOf(item.excerpt, item.quote, item.pageTitle, item.actor?.name, item.workspaceName))
    }

    /** The unread count of the Unread chip: unread items in [workspaceId]'s scope (null = all workspaces). */
    fun unreadCount(items: List<InboxItem>, workspaceId: String?): Int =
        items.count { it.unread && inScope(it, workspaceId) }

    /**
     * The scope chip: null = all workspaces; "This workspace" keeps the items on its pages and every item without a page
     * (account items and invitations: they belong to no workspace's pages, as in the mockup).
     */
    fun inScope(item: InboxItem, workspaceId: String?): Boolean =
        workspaceId == null || item.pageId == null || item.workspaceId == workspaceId
}
