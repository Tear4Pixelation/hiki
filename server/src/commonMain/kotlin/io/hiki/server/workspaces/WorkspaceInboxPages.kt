package io.hiki.server.workspaces

import io.hiki.core.model.PageId
import io.hiki.core.sync.FeedScope
import io.hiki.server.DeviceGate
import io.hiki.server.notifications.InboxPage
import io.hiki.server.notifications.InboxRecipient
import io.hiki.server.notifications.InboxPages
import io.hiki.server.notifications.InboxWorkspacePages

/**
 * The Inbox's access checks (notifications-api.md §4, §5, §10) over the workspace files: a page is visible to a person
 * or an agent (capped at its owner) when their feed visibility in the workspace's current access snapshot admits it, the same answer the row feed gives.
 * Ancestors in the path are only those the user can see as well (a hidden parent's title never shows).
 *
 * Opens the workspace through the registry without the listing check of [Workspaces.open]: the file's snapshot is the
 * authority, and a page shared a moment ago (Share and mention, one commit) must count before `workspace_index` follows.
 * A workspace that can't be opened now (missing, or busy at the open cap) shows none of its pages.
 */
class WorkspaceInboxPages(private val workspaces: Workspaces) : InboxPages {
    override suspend fun resolve(viewer: InboxRecipient, workspaceId: String, pageIds: Set<String>): InboxWorkspacePages? {
        if (pageIds.isEmpty() || workspaces.isBlockedIn(workspaceId, viewer.personId)) return null
        val opening = workspaces.registry.acquire(workspaceId)
        if (opening !is WorkspaceOpening.Opened) return null
        return opening.lease.use { lease ->
            val service = lease.workspace.service
            val gate = DeviceGate.forVisibility(viewer.principalKey, service.visibilityOf(viewer.principalKey))
            val visible = pageIds.map(::PageId).filter { gate.admits(FeedScope.page(it)) }
            val pages = service.inboxPageFacts(visible).entries.associate { (pageId, facts) ->
                val path = facts.ancestors.filter { (ancestorId, _) -> gate.admits(FeedScope.page(ancestorId)) }.map { (_, title) -> title.ifBlank { "Untitled" } }
                pageId.value to InboxPage(facts.title, path, facts.trashed)
            }
            InboxWorkspacePages(gate, pages)
        }
    }
}
