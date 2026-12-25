package io.hiki.app.inbox

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import io.hiki.app.ui.snackbar.HikiSnackbars
import io.hiki.core.notifications.NotificationKind
import io.hiki.core.notifications.NotificationTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** Where the Inbox leads outside itself; the app implements it (HikiApp). */
interface InboxNavigator {
    /**
     * Opens [pageId] in [workspaceId] (switching workspaces when needed) and asks the page to scroll to [target] and
     * highlight it for 2 s ([InboxPageTargets]).
     */
    fun openPage(workspaceId: String, pageId: String, target: NotificationTarget?)

    /** A new sign-in: Settings › Sessions. */
    fun openSessions()

    /** "Join <workspace>?" → Join. */
    fun joinWorkspace(workspaceId: String)

    /** Opens a workspace that isn't the open one (a file's "Show in Files"). */
    fun openWorkspace(workspaceId: String) = Unit
}

/**
 * The navigation hook between the Inbox and the page (notifications-api.md §7, comments.md): the target an opened item
 * asks for. The page that shows [PageTargetRequest.pageId] scrolls the target to the centre and highlights it for 2 s,
 * then calls [consume]. The comments UI owns the comment highlight; the editor the page-mention one.
 */
object InboxPageTargets {
    private val pendingRequest = MutableStateFlow<PageTargetRequest?>(null)

    /** The latest request not handled yet. */
    val pending: StateFlow<PageTargetRequest?> = pendingRequest.asStateFlow()

    fun request(request: PageTargetRequest) {
        pendingRequest.value = request
    }

    /** Marks [request] handled (a newer one stays). */
    fun consume(request: PageTargetRequest) {
        pendingRequest.compareAndSet(request, null)
    }
}

/** One scroll-and-highlight request: `hiki:page/<pageId>?thread=…&comment=…` or `?block=…&mention=…`. */
data class PageTargetRequest(val workspaceId: String, val pageId: String, val target: NotificationTarget, val serial: Long) {
    /** The app-internal route (never written into page Markdown). */
    val route: String
        get() = buildString {
            append("hiki:page/").append(pageId)
            val parameters = buildList {
                target.threadId?.let { add("thread=$it") }
                target.commentId?.let { add("comment=$it") }
                if (target.threadId == null) target.blockId?.let { add("block=$it") }
                target.mentionId?.let { add("mention=$it") }
            }
            if (parameters.isNotEmpty()) append('?').append(parameters.joinToString("&"))
        }
}

/** The account's Inbox in the composition; null: signed out, local-only, or previews without one (no Inbox row). */
val LocalInbox = staticCompositionLocalOf<InboxController?> { null }

/**
 * The Inbox's UI state over an [InboxRepository] (hiki/docs/ui-inbox.md): open or closed, the panel or Expand (this time
 * only), the filters (the scope is remembered for the session), the search (words and chips), the Archived view, the
 * invitation dialog, and the actions (optimistic in the repository; Mark all as read and Archive offer Undo).
 * Outlives a workspace switch (HikiApp holds it above the shell).
 */
@Stable
class InboxController(
    val repository: InboxRepository,
    private val scope: CoroutineScope,
    private val navigator: InboxNavigator,
) {
    /** The open workspace (scope chip "This workspace · <name>", group headings name other workspaces). */
    var currentWorkspaceId by mutableStateOf<String?>(null)
    var currentWorkspaceName by mutableStateOf<String?>(null)

    /** The signed-in user's name: their own mention in an excerpt gets the tinted mention chip. */
    var currentUserName by mutableStateOf<String?>(null)

    var isOpen by mutableStateOf(false)
        private set

    /** Expand: the inbox fills the content area, this time only (never persisted). */
    var isExpanded by mutableStateOf(false)
        private set

    /** The scope chip: false = All workspaces (default). Remembered for the session. */
    var thisWorkspaceOnly by mutableStateOf(false)
    var unreadOnly by mutableStateOf(false)
    var mentionsOnly by mutableStateOf(false)

    /** docs/scheduler.md Q3: the Reminders chip (Upcoming from the reminders list, Fired from the Inbox). */
    var remindersOnly by mutableStateOf(false)

    /** The Archived view (⋯ → Archived). */
    var archivedView by mutableStateOf(false)
        private set

    var searchField by mutableStateOf(TextFieldValue(""))
        private set
    var chips by mutableStateOf<List<InboxChip>>(emptyList())
        private set

    /** Esc closed the suggestion menu for the token being typed; typing again reopens it. */
    var suggestionsDismissed by mutableStateOf(false)
        private set
    var suggestionHighlight by mutableIntStateOf(0)

    /** The invitation whose "Join <workspace>?" dialog is open. */
    var invitation by mutableStateOf<InboxItem?>(null)
        private set

    /** The row keyboard focus is on (↑/↓, E, U), by [InboxRow.key]. */
    var focusedRowKey by mutableStateOf<String?>(null)

    /** The search field (Ctrl/Cmd+F) and the sidebar row (focus returns there on close). */
    val searchFocusRequester = FocusRequester()
    var entryFocusRequester: FocusRequester? = null

    /** The shell's snackbars (Undo); set by the panel while it is shown. */
    var snackbars: HikiSnackbars? = null

    /** Opens a page of the open workspace the way the sidebar does; set by the shell. Null: [navigator] does it. */
    var openInCurrentWorkspace: ((String) -> Unit)? = null

    private fun navigate(workspaceId: String, pageId: String, target: NotificationTarget?) {
        val inShell = openInCurrentWorkspace
        // No current workspace id (a workspace without an account): everything is in the open workspace.
        if (inShell != null && (currentWorkspaceId == null || workspaceId == currentWorkspaceId)) inShell(pageId) else navigator.openPage(workspaceId, pageId, target)
    }

    /** An item leads to something else than a page of [workspaceId] (Files): switches there when it isn't open. */
    fun showWorkspace(workspaceId: String) {
        if (currentWorkspaceId != null && workspaceId != currentWorkspaceId) navigator.openWorkspace(workspaceId)
        onPageOpenedElsewhere()
    }

    private var targetSerial = 0L

    /** A page link in an item's excerpt (a comment's `[[` link): opens [pageId] of [workspaceId], nothing marked read. */
    fun openLinkedPage(workspaceId: String, pageId: String, closeAfter: Boolean = false) {
        navigate(workspaceId, pageId, null)
        if (closeAfter) close()
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Open, Expand, Esc.

    fun toggle() = if (isOpen) close() else open()

    fun open() {
        isOpen = true
        isExpanded = false
        // The socket keeps the set current; opening fetches once more in case a push was missed.
        scope.launch { runCatching { repository.refresh() } }
    }

    fun close() {
        isOpen = false
        isExpanded = false
        archivedView = false
        clearSearch()
        runCatching { entryFocusRequester?.requestFocus() }
    }

    fun expand() {
        if (isOpen) isExpanded = true
    }

    fun collapse() {
        isExpanded = false
    }

    /**
     * Esc, one layer per press (ui-inbox.md): the suggestion menu, then the search text and chips, then Expand, then
     * the panel. Returns false when there was nothing to step back from.
     */
    fun escape(): Boolean = when {
        !isOpen -> false
        suggestionToken != null && !suggestionsDismissed -> {
            suggestionsDismissed = true
            true
        }
        isSearching -> {
            clearSearch()
            true
        }
        isExpanded -> {
            isExpanded = false
            true
        }
        archivedView -> {
            archivedView = false
            true
        }
        else -> {
            close()
            true
        }
    }

    /** Opening a page some other way (the sidebar) while expanded closes the inbox (ui-inbox.md "Leaving expanded"). */
    fun onPageOpenedElsewhere() {
        if (isOpen && isExpanded) close()
    }

    fun showArchived(show: Boolean) {
        archivedView = show
        focusedRowKey = null
    }

    // ---------------------------------------------------------------------------------------------------------------
    // Search.

    val isSearching: Boolean get() = searchField.text.isNotBlank() || chips.isNotEmpty()

    /** The `@` / `in:` being typed, or null. */
    val suggestionToken: InboxSuggestToken? get() = InboxSearchText.token(searchField.text)

    val suggestionsOpen: Boolean get() = suggestionToken != null && !suggestionsDismissed

    fun onSearchChange(value: TextFieldValue) {
        if (value.text != searchField.text) {
            suggestionsDismissed = false
            suggestionHighlight = 0
        }
        searchField = value
    }

    /** Turns the token being typed into a chip. */
    fun addChip(chip: InboxChip) {
        val text = InboxSearchText.withoutToken(searchField.text).let { if (it.isEmpty()) it else "$it " }
        searchField = TextFieldValue(text, TextRange(text.length))
        if (chips.none { it.kind == chip.kind && it.id == chip.id }) chips = chips + chip
        suggestionHighlight = 0
    }

    fun removeChip(chip: InboxChip) {
        chips = chips - chip
    }

    /** Backspace in an empty field removes the last chip; true when it did. */
    fun removeLastChip(): Boolean {
        if (searchField.text.isNotEmpty() || chips.isEmpty()) return false
        chips = chips.dropLast(1)
        return true
    }

    fun clearSearch() {
        searchField = TextFieldValue("")
        chips = emptyList()
        suggestionsDismissed = false
    }

    fun clearFilters() {
        unreadOnly = false
        mentionsOnly = false
        remindersOnly = false
    }

    /** The query of the panel's current filters and search ([InboxSearch], `/query`). */
    fun query(): InboxQuery = InboxQuery(
        words = InboxSearchText.words(searchField.text),
        actorIds = chips.filter { it.kind == InboxChipKind.Person }.map { it.id }.toSet(),
        pageIds = chips.filter { it.kind == InboxChipKind.Page }.map { it.id }.toSet(),
        workspaceId = if (thisWorkspaceOnly) currentWorkspaceId else null,
        unread = unreadOnly && !archivedView,
        mentions = mentionsOnly,
        reminders = remindersOnly,
        archived = archivedView,
    )

    // ---------------------------------------------------------------------------------------------------------------
    // Rows.

    /**
     * A row click or Enter: marks it and its thread read and opens its target. From Expand, the inbox drops back to
     * the panel so the list and the page are side by side; [closeAfter] (phone) closes it.
     */
    fun openRow(row: InboxRow, closeAfter: Boolean = false) {
        val lead = row.lead
        focusedRowKey = row.key
        val unreadIds = row.items.filter { it.unread }.map { it.id }
        scope.launch {
            if (unreadIds.isNotEmpty()) repository.markRead(unreadIds)
            val workspaceId = lead.workspaceId
            val pageId = lead.pageId
            val threadId = row.threadId
            if (workspaceId != null && pageId != null && threadId != null) repository.markThreadRead(workspaceId, pageId, threadId)
        }
        when (lead.kind) {
            NotificationKind.NewSignIn, NotificationKind.ResetLinkCreated -> {
                navigator.openSessions()
                if (closeAfter) close()
            }
            NotificationKind.Invited -> invitation = lead
            else -> {
                val workspaceId = lead.workspaceId ?: return
                val pageId = lead.pageId ?: return
                val target = row.newest.target ?: lead.target
                if (target != null) {
                    InboxPageTargets.request(PageTargetRequest(workspaceId, pageId, target, ++targetSerial))
                }
                // Collapse first, so the shell's "a page opened elsewhere" doesn't close the inbox.
                isExpanded = false
                navigate(workspaceId, pageId, target)
                if (closeAfter) close()
            }
        }
    }

    /** An upcoming reminder of the Reminders filter: opens its page at the chip's block. */
    fun openReminder(reminder: io.hiki.core.reminders.ReminderItem, closeAfter: Boolean = false) {
        val target = NotificationTarget(blockId = reminder.blockId.ifEmpty { null }, reminderId = reminder.id.substringAfter(':').substringAfter(':'))
        InboxPageTargets.request(PageTargetRequest(reminder.workspaceId, reminder.pageId, target, ++targetSerial))
        isExpanded = false
        navigate(reminder.workspaceId, reminder.pageId, target)
        if (closeAfter) close()
    }

    /** A fired reminder's snackbar or OS notification: marks it read and opens its page at the chip. */
    fun openReminderItem(item: InboxItem) {
        scope.launch { if (item.unread) repository.markRead(listOf(item.id)) }
        val workspaceId = item.workspaceId ?: return
        val pageId = item.pageId ?: return
        item.target?.let { InboxPageTargets.request(PageTargetRequest(workspaceId, pageId, it, ++targetSerial)) }
        navigate(workspaceId, pageId, item.target)
    }

    /** A group heading: opens the page itself (no target). */
    fun openGroupPage(group: InboxGroup, closeAfter: Boolean = false) {
        val workspaceId = group.workspaceId ?: return
        val pageId = group.pageId ?: return
        isExpanded = false
        navigate(workspaceId, pageId, null)
        if (closeAfter) close()
    }

    fun dismissInvitation() {
        invitation = null
    }

    fun joinInvitation() {
        val workspaceId = invitation?.workspaceId
        invitation = null
        if (workspaceId != null) navigator.joinWorkspace(workspaceId)
    }

    /** U, and the menu's Mark as read / Mark as unread. */
    fun toggleRead(row: InboxRow) {
        scope.launch {
            if (row.unread) repository.markRead(row.ids) else repository.markUnread(row.ids)
        }
    }

    /** E and the hover Archive (or "Move to inbox" for an archived row); Archive shows Undo. */
    fun toggleArchived(row: InboxRow) {
        val ids = row.ids
        if (row.archived) {
            scope.launch { repository.unarchive(ids) }
            return
        }
        scope.launch { repository.archive(ids) }
        snackbars?.post("Archived", "Undo") { scope.launch { repository.unarchive(ids) } }
    }

    /** Mark all as read: the unread items shown under the current filters and search; Undo marks them unread again. */
    fun markAllRead(visible: List<InboxItem>) {
        val ids = visible.filter { it.unread }.map { it.id }
        if (ids.isEmpty()) return
        scope.launch { repository.markAllRead(ids) }
        snackbars?.post(if (ids.size == 1) "Marked as read" else "${ids.size} marked as read", "Undo") {
            scope.launch { repository.markUnread(ids) }
        }
    }

    /** ⋯ → Archive all read: the read items shown; Undo moves them back. */
    fun archiveAllRead(visible: List<InboxItem>) {
        val ids = visible.filter { !it.unread && !it.archived }.map { it.id }
        if (ids.isEmpty()) return
        scope.launch { repository.archive(ids) }
        snackbars?.post(if (ids.size == 1) "Archived" else "${ids.size} archived", "Undo") { scope.launch { repository.unarchive(ids) } }
    }

    fun muteThread(row: InboxRow) {
        val lead = row.lead
        val workspaceId = lead.workspaceId ?: return
        val pageId = lead.pageId ?: return
        val threadId = row.threadId ?: return
        scope.launch { repository.muteThread(workspaceId, pageId, threadId) }
        snackbars?.post("You won’t hear about this thread unless you’re mentioned", null)
    }

    /**
     * "Mute replies" in a comment thread of the open workspace (comments.md §3): the same `thread_mutes` row as "Mute
     * this thread" here. False when no workspace is open (nothing was sent).
     */
    suspend fun setThreadMuted(pageId: String, threadId: String, muted: Boolean): Boolean {
        val workspaceId = currentWorkspaceId ?: return false
        repository.setThreadMuted(workspaceId, pageId, threadId, muted)
        return true
    }

    fun unfollowPage(row: InboxRow) {
        val lead = row.lead
        val workspaceId = lead.workspaceId ?: return
        val pageId = lead.pageId ?: return
        scope.launch { repository.setPageFollow(workspaceId, pageId, follow = false) }
        snackbars?.post("Unfollowed. New comments on this page won’t reach you", "Undo") {
            scope.launch { repository.setPageFollow(workspaceId, pageId, follow = true) }
        }
    }
}
