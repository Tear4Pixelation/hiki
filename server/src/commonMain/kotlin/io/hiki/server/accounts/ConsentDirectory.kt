package io.hiki.server.accounts

import io.hiki.core.access.UserId
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Instant

/** One user's hidden set (§7a GR5): workspaces, and pages per workspace; [version] changes with every change. */
data class HiddenSet(
    val workspaces: Map<String, Instant> = emptyMap(),
    val pages: Map<String, Map<String, Instant>> = emptyMap(),
    val version: Long = 0,
) {
    fun hidesWorkspace(workspaceId: String): Boolean = workspaceId in workspaces

    /** The page ids hidden in [workspaceId]. */
    fun pagesIn(workspaceId: String): Set<String> = pages[workspaceId]?.keys.orEmpty()

    companion object {
        val EMPTY: HiddenSet = HiddenSet()
    }
}

/**
 * The user's own consent state in `accounts.db` (§7a GR5): `user_hidden` (hide, show) and `user_seen` (New). It is the
 * user's private choice: **never audited** (GR-6), never in a workspace file, a feed's content or anyone else's view.
 * The hidden sets live in memory as well, so the sync threads read them without a query (the feed subtraction,
 * `feedVisibility(facts, tree, hidden)`).
 */
@OptIn(ExperimentalAtomicApi::class)
class ConsentDirectory internal constructor(private val accounts: Accounts) {
    private val database get() = accounts.database
    private val clock get() = accounts.clock
    private val hiddenSets = AtomicReference<Map<UserId, HiddenSet>?>(null)

    /** Every user's hidden set from memory (empty before the first [ensureLoaded]). */
    fun hiddenOf(userId: UserId): HiddenSet = hiddenSets.load()?.get(userId) ?: HiddenSet.EMPTY

    suspend fun ensureLoaded(): Map<UserId, HiddenSet> = hiddenSets.load() ?: reload()

    /** Reads every hidden row again (startup, after a restore, A33). */
    suspend fun reload(): Map<UserId, HiddenSet> {
        val loaded = database.transaction {
            val workspaces = HashMap<UserId, MutableMap<String, Instant>>()
            val pages = HashMap<UserId, MutableMap<String, MutableMap<String, Instant>>>()
            query("SELECT user_id, kind, workspace_id, page_id, hidden_at FROM user_hidden") { row ->
                val userId = UserId(row.text(0))
                val at = instantOf(row.long(4))
                when (row.text(1)) {
                    KIND_WORKSPACE -> workspaces.getOrPut(userId) { LinkedHashMap() }[row.text(2)] = at
                    KIND_PAGE -> pages.getOrPut(userId) { LinkedHashMap() }.getOrPut(row.text(2)) { LinkedHashMap() }[row.text(3)] = at
                }
            }
            (workspaces.keys + pages.keys).associateWith { userId ->
                val latest = (workspaces[userId].orEmpty().values + pages[userId].orEmpty().values.flatMap { it.values }).maxOfOrNull { it.millis() } ?: 0L
                HiddenSet(workspaces[userId].orEmpty(), pages[userId].orEmpty(), latest)
            }
        }
        hiddenSets.store(loaded)
        return loaded
    }

    /** Hides or shows workspace [workspaceId] for [userId]; returns the new set (its version raised when it changed). */
    suspend fun setWorkspaceHidden(userId: UserId, workspaceId: String, hidden: Boolean): HiddenSet =
        change(userId, KIND_WORKSPACE, workspaceId, "", hidden)

    /** Hides or shows page [pageId] of [workspaceId] for [userId]. */
    suspend fun setPageHidden(userId: UserId, workspaceId: String, pageId: String, hidden: Boolean): HiddenSet =
        change(userId, KIND_PAGE, workspaceId, pageId, hidden)

    private suspend fun change(userId: UserId, kind: String, workspaceId: String, pageId: String, hidden: Boolean): HiddenSet {
        ensureLoaded()
        val now = clock.now()
        val changed = database.transaction {
            if (hidden) {
                update(
                    "INSERT OR IGNORE INTO user_hidden(user_id, kind, workspace_id, page_id, hidden_at) VALUES (?, ?, ?, ?, ?)",
                    userId.value, kind, workspaceId, pageId, now.millis(),
                ) > 0
            } else {
                update("DELETE FROM user_hidden WHERE user_id = ? AND kind = ? AND workspace_id = ? AND page_id = ?", userId.value, kind, workspaceId, pageId) > 0
            }
        }
        if (!changed) return hiddenOf(userId)
        // Hiding, like opening, answers "New" for good (GR5: "Opening the workspace, Got it or Hide write it").
        if (hidden) markSeen(userId, kind, workspaceId, pageId)
        while (true) {
            val snapshot = hiddenSets.load()
            val current = snapshot.orEmpty()
            val before = current[userId] ?: HiddenSet.EMPTY
            val version = maxOf(before.version + 1, now.millis())
            val after = when (kind) {
                KIND_WORKSPACE -> before.copy(workspaces = if (hidden) before.workspaces + (workspaceId to now) else before.workspaces - workspaceId, version = version)
                else -> {
                    val inWorkspace = before.pages[workspaceId].orEmpty()
                    val updated = if (hidden) inWorkspace + (pageId to now) else inWorkspace - pageId
                    before.copy(pages = if (updated.isEmpty()) before.pages - workspaceId else before.pages + (workspaceId to updated), version = version)
                }
            }
            if (hiddenSets.compareAndSet(snapshot, current + (userId to after))) return after
        }
    }

    /** Writes a `user_seen` row (opening, Got it, Hide, and joins the user made themselves). */
    suspend fun markSeen(userId: UserId, kind: String, workspaceId: String, pageId: String = "") {
        database.transaction {
            execute("INSERT OR IGNORE INTO user_seen(user_id, kind, workspace_id, page_id, seen_at) VALUES (?, ?, ?, ?, ?)", userId.value, kind, workspaceId, pageId, clock.now().millis())
        }
    }

    /** The workspaces [userId] has seen (`user_seen`, kind workspace). */
    suspend fun seenWorkspaces(userId: UserId): Set<String> = database.transaction {
        query("SELECT workspace_id FROM user_seen WHERE user_id = ? AND kind = 'workspace'", userId.value) { it.text(0) }.toSet()
    }

    companion object {
        const val KIND_WORKSPACE: String = "workspace"
        const val KIND_PAGE: String = "page"
    }
}
