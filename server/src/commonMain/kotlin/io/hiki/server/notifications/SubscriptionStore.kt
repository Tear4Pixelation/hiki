package io.hiki.server.notifications

import io.hiki.core.access.UserId
import io.hiki.server.accounts.AccountsDatabase
import kotlin.time.Clock

/**
 * Following and muting in `accounts.db` (notifications-api.md §6). Automatic follows ([follow]: the author, a
 * commenter) never overwrite a row; the user's own choices ([setPageState], [setThreadMuted]) always do.
 */
class SubscriptionStore internal constructor(private val database: AccountsDatabase, private val clock: Clock) : Subscriptions {
    override suspend fun followersOf(workspaceId: String, pageId: String): Set<UserId> = database.transaction {
        query(
            "SELECT user_id FROM page_follows WHERE workspace_id = ? AND page_id = ? AND state = ?",
            workspaceId, pageId, FollowState.Follow.wire,
        ) { UserId(it.text(0)) }.toSet()
    }

    override suspend fun isMuted(userId: UserId, workspaceId: String, pageId: String, threadId: String?): Boolean = database.transaction {
        val pageMuted = count(
            "SELECT COUNT(*) FROM page_follows WHERE user_id = ? AND workspace_id = ? AND page_id = ? AND state = ?",
            userId.value, workspaceId, pageId, FollowState.Mute.wire,
        ) > 0
        pageMuted || (threadId != null && count(
            "SELECT COUNT(*) FROM thread_mutes WHERE user_id = ? AND workspace_id = ? AND thread_id = ?", userId.value, workspaceId, threadId,
        ) > 0)
    }

    override suspend fun follow(userId: UserId, workspaceId: String, pageId: String, reason: FollowReason) {
        database.transaction {
            execute(
                "INSERT OR IGNORE INTO page_follows(user_id, workspace_id, page_id, state, reason, at) VALUES (?, ?, ?, ?, ?, ?)",
                userId.value, workspaceId, pageId, FollowState.Follow.wire, reason.wire, clock.now().toEpochMilliseconds(),
            )
        }
    }

    /**
     * "Follow page" / "Unfollow" / mute (§6 `manual`); null removes the row, so automatic follows may apply again.
     * False (nothing stored) when the user already has [MAX_ROWS_PER_USER] rows and this would add one (security review
     * 2026-11-28 S5).
     */
    suspend fun setPageState(userId: UserId, workspaceId: String, pageId: String, state: FollowState?): Boolean = database.transaction {
        if (state == null) {
            execute("DELETE FROM page_follows WHERE user_id = ? AND workspace_id = ? AND page_id = ?", userId.value, workspaceId, pageId)
            return@transaction true
        }
        val exists = count("SELECT COUNT(*) FROM page_follows WHERE user_id = ? AND workspace_id = ? AND page_id = ?", userId.value, workspaceId, pageId) > 0
        if (!exists && count("SELECT COUNT(*) FROM page_follows WHERE user_id = ?", userId.value) >= MAX_ROWS_PER_USER) return@transaction false
        execute(
            "INSERT OR REPLACE INTO page_follows(user_id, workspace_id, page_id, state, reason, at) VALUES (?, ?, ?, ?, ?, ?)",
            userId.value, workspaceId, pageId, state.wire, FollowReason.Manual.wire, clock.now().toEpochMilliseconds(),
        )
        true
    }

    /** "Mute replies" / "Mute this thread" and their undo; false (nothing stored) past [MAX_ROWS_PER_USER] mutes. */
    suspend fun setThreadMuted(userId: UserId, workspaceId: String, threadId: String, muted: Boolean): Boolean = database.transaction {
        if (!muted) {
            execute("DELETE FROM thread_mutes WHERE user_id = ? AND workspace_id = ? AND thread_id = ?", userId.value, workspaceId, threadId)
            return@transaction true
        }
        val exists = count("SELECT COUNT(*) FROM thread_mutes WHERE user_id = ? AND workspace_id = ? AND thread_id = ?", userId.value, workspaceId, threadId) > 0
        if (!exists && count("SELECT COUNT(*) FROM thread_mutes WHERE user_id = ?", userId.value) >= MAX_ROWS_PER_USER) return@transaction false
        execute(
            "INSERT OR IGNORE INTO thread_mutes(user_id, workspace_id, thread_id, at) VALUES (?, ?, ?, ?)",
            userId.value, workspaceId, threadId, clock.now().toEpochMilliseconds(),
        )
        true
    }

    companion object {
        /** Page follows and thread mutes a user may store, each (far above real use; security review 2026-11-28 S5). */
        const val MAX_ROWS_PER_USER = 10_000
    }

    /** The user's row for a page: its state, or null when there is none. */
    suspend fun stateOf(userId: UserId, workspaceId: String, pageId: String): FollowState? = database.transaction {
        queryOne(
            "SELECT state FROM page_follows WHERE user_id = ? AND workspace_id = ? AND page_id = ?", userId.value, workspaceId, pageId,
        ) { row -> FollowState.entries.firstOrNull { it.wire == row.text(0) } }
    }
}

/** The stored spelling: the lowercase name. */
val FollowReason.wire: String get() = name.lowercase()

/** The stored spelling: the lowercase name. */
val FollowState.wire: String get() = name.lowercase()
