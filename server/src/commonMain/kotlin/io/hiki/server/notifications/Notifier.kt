package io.hiki.server.notifications

import io.hiki.core.access.AgentId
import io.hiki.core.access.UserId
import io.hiki.core.notifications.NotificationEvent

/**
 * The notifier seam (accounts.md A6, docs/notifications-api.md §1): the server's writer calls it **after the commit**,
 * once per recipient. `InAppNotifier` is the only implementation (email later behind the same interface, §9).
 *
 * The producer decides candidates; the inbox applies the final filter at delivery (§4: never the actor, person
 * accounts only, View on the page, mutes) and again at read time (§5). Repeating a call is harmless: rows are keyed by
 * `(recipient, sourceKey)` (§3).
 */
interface Notifier {
    suspend fun notify(recipientId: UserId, event: NotificationEvent)

    /** Deletes the item of [sourceKey] in every state; a null [recipientId] means every recipient of that key (agents too). */
    suspend fun retract(recipientId: UserId?, sourceKey: String)

    /**
     * Renames the items of [oldKey] to [newKey] (every recipient), keeping their state (read, archived, time), and the
     * stored target's `mentionId` when [newKey] is a page-mention key (docs/rtc-r5.md §3.5, notifications-api.md §2): a
     * mention whose `[` got a new id (an epoch reset, or a writer that retyped the block) is the same mention. A
     * recipient who already holds [newKey] keeps that item and loses the old one.
     */
    suspend fun rekey(oldKey: String, newKey: String) {}

    /**
     * An MCP agent's own inbox (notifications-api.md §10, 2026-11-28): CommentReply in threads the agent started or
     * replied in, and ThreadResolved of those threads. Never the agent's own events; its owner never gets them either.
     */
    suspend fun notifyAgent(agentId: AgentId, event: NotificationEvent) {}
}

/** Following and muting (§6), stored in `accounts.db` (`page_follows`, `thread_mutes`). */
interface Subscriptions {
    /** The users whose row for the page is `follow`. */
    suspend fun followersOf(workspaceId: String, pageId: String): Set<UserId>

    /** True when the user muted the page or (with [threadId]) the thread. */
    suspend fun isMuted(userId: UserId, workspaceId: String, pageId: String, threadId: String?): Boolean

    /** An automatic follow: a no-op if the user has any row for the page (a mute is never overwritten). */
    suspend fun follow(userId: UserId, workspaceId: String, pageId: String, reason: FollowReason)
}

/** Why a user follows a page (§6). Stored as the lowercase name. */
enum class FollowReason { Author, Commented, Manual }

/** A `page_follows` row's state. Stored as the lowercase name. */
enum class FollowState { Follow, Mute }
