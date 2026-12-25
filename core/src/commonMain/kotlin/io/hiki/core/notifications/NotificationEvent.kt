package io.hiki.core.notifications

import kotlinx.serialization.Serializable

/**
 * What a user is told about (docs/notifications-api.md §2). Wire value = the enum name. `MentionedLater` was removed
 * (it had no call site); a stored row of an unknown kind is skipped when read.
 */
@Serializable
enum class NotificationKind {
    // Comments and @mentions (comments.md §8).
    MentionInComment, MentionInPage, CommentReply, CommentOnFollowedPage, ThreadResolved,

    // Sharing.
    PageShared, Invited,

    // The account.
    NewSignIn, ResetLinkCreated,

    // docs/scheduler.md §2.5: a reminder the recipient set fired.
    Reminder,

    // docs/scheduler.md §4.3: a scheduled check found something of the recipient's (a link, a guest, an agent key), and
    // the weekly quiet-threads digest.
    LinkCheck, GuestCheck, AgentKeyCheck, CommentDigest,

    // docs/files.md §5: a file the recipient uploaded has been on no page for a week.
    FileCheck,
    ;

    /** A scheduled check's item (§4.3). */
    val isCheck: Boolean get() = this == LinkCheck || this == GuestCheck || this == AgentKeyCheck || this == CommentDigest || this == FileCheck

    /** The Inbox's Mentions filter (ui-inbox.md "Filters"). */
    val isMention: Boolean get() = this == MentionInComment || this == MentionInPage

    companion object {
        /** The kind of [name], or null for a removed or newer kind. */
        fun fromWire(name: String): NotificationKind? = entries.firstOrNull { it.name == name }
    }
}

/** Where a comment is anchored (comments.md): the whole page, a block, or a text range in a block. */
@Serializable
enum class CommentLevel { Page, Block, Text }

/**
 * One notification for one recipient (§2), sent through `Notifier.notify` by the server's writer after the commit.
 * Names, avatars and page titles are never stored: the inbox resolves them at read time. [excerpt] and [quote] are the
 * only content copies, both plain text of at most [MAX_TEXT] characters taken at commit time.
 */
@Serializable
data class NotificationEvent(
    val kind: NotificationKind,
    /** Dedup/upsert key per recipient (§3), e.g. `comment:<commentId>`; see [NotificationKeys]. */
    val sourceKey: String,
    /** True: a new occurrence (resets read and archived); false: a content update only (excerpt, quote). */
    val fresh: Boolean,
    /** Commit time, epoch ms. */
    val at: Long,
    /** Null for account events. */
    val actor: NotificationActor?,
    val workspaceId: String? = null,
    val pageId: String? = null,
    val target: NotificationTarget? = null,
    /** The comment's or block's text, mentions rendered as "@Name". */
    val excerpt: String? = null,
    /** The commented text of a [CommentLevel.Text] comment (ui-inbox.md "List"). */
    val quote: String? = null,
    /** A [NotificationKind.Reminder]'s time and lateness (docs/scheduler.md §2.5, §3.2). */
    val reminder: ReminderFacts? = null,
    /** A check's finding (docs/scheduler.md §4.3). */
    val check: io.hiki.core.checks.CheckFacts? = null,
) {
    companion object {
        const val MAX_TEXT: Int = 200

        /** [text] cut to [MAX_TEXT] characters (an ellipsis replaces the cut), or null for blank text. */
        fun clip(text: String?): String? {
            val trimmed = text?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return if (trimmed.length <= MAX_TEXT) trimmed else trimmed.take(MAX_TEXT - 1).trimEnd() + "…"
        }
    }
}

/** Who caused a notification. Link holders and agents never receive any (§4). */
@Serializable
sealed interface NotificationActor {
    @Serializable
    data class Person(val userId: String) : NotificationActor

    @Serializable
    data class Agent(val agentId: String, val ownerUserId: String) : NotificationActor

    @Serializable
    data class LinkHolder(val linkId: String, val displayName: String) : NotificationActor
}

/**
 * A fired reminder (docs/scheduler.md §2.5): [dueAt] is the chip's time (epoch ms), [lateMillis] how late it arrived
 * (0: on time; the Inbox row says "2 hours late" past 15 minutes), [url] the chip's `hiki:date/…` target as it was when it
 * fired (the row renders the time from it in the viewer's zone).
 */
@Serializable
data class ReminderFacts(val dueAt: Long, val lateMillis: Long = 0, val url: String? = null) {
    /** Late enough to say so (§3.2: more than 15 minutes). */
    val isLate: Boolean get() = lateMillis > LATE_AFTER_MILLIS

    companion object {
        const val LATE_AFTER_MILLIS: Long = 15 * 60_000L
    }
}

/** What the item opens: `hiki:page/<pageId>?thread=…&comment=…` or `?block=…&mention=…` (§7). */
@Serializable
data class NotificationTarget(
    val threadId: String? = null,
    val commentId: String? = null,
    val level: CommentLevel? = null,
    val blockId: String? = null,
    /** MentionInPage: `<blockId>/<replica>@<clock>`, the RTC char id of the mention link's `[`. */
    val mentionId: String? = null,
    /** NewSignIn. */
    val sessionId: String? = null,
    /** Reminder: `<blockId>/<replica>@<clock>`, the RTC char id of the chip's `[` (docs/scheduler.md §2.2). */
    val reminderId: String? = null,
)

/**
 * The source keys of §2's table, so producers and the inbox spell them the same way. Keys of ids a client chooses
 * (comments, threads, mentions, pages: unique per workspace only) carry their workspace, so another workspace's item
 * with the same id never replaces or retracts them (security review 2026-11-28 S6).
 */
object NotificationKeys {
    fun comment(workspaceId: String, commentId: String): String = "comment:$workspaceId:$commentId"
    fun resolved(workspaceId: String, threadId: String): String = "resolved:$workspaceId:$threadId"
    fun pageMention(workspaceId: String, mentionId: String): String = "pagemention:$workspaceId:$mentionId"
    fun shared(workspaceId: String, pageId: String): String = "shared:$workspaceId:$pageId"
    fun invited(workspaceId: String): String = "invited:$workspaceId"
    fun signIn(sessionId: String): String = "signin:$sessionId"
    fun reset(at: Long): String = "reset:$at"

    /** docs/scheduler.md §2.5: a reminder's item, the same as its job's id (`reminder:<ws>:<chipId>`). */
    fun reminder(workspaceId: String, chipId: String): String = "reminder:$workspaceId:$chipId"
}
