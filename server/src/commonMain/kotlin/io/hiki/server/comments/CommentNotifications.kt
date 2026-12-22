package io.hiki.server.comments

import io.hiki.core.access.AgentId
import io.hiki.core.access.PrincipalFacts
import io.hiki.core.access.Subject
import io.hiki.core.access.UserId
import io.hiki.core.comments.CommentAuthorRef
import io.hiki.core.comments.CommentLinks
import io.hiki.core.comments.Mentions
import io.hiki.core.comments.ThreadId
import io.hiki.core.model.Block
import io.hiki.core.model.CommentRow
import io.hiki.core.model.CommentThreadRow
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.notifications.CommentLevel
import io.hiki.core.notifications.NotificationActor
import io.hiki.core.notifications.NotificationEvent
import io.hiki.core.notifications.NotificationKeys
import io.hiki.core.notifications.NotificationKind
import io.hiki.core.notifications.NotificationTarget
import io.hiki.core.operations.RowWrite
import io.hiki.core.operations.TreeReader
import io.hiki.server.notifications.FollowReason
import io.hiki.server.notifications.Notifier
import io.hiki.server.notifications.Subscriptions
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** One thing the comments side asks of the inbox after a commit (docs/notifications-api.md §1). */
sealed interface PlannedNotification {
    data class Notify(val recipient: UserId, val event: NotificationEvent) : PlannedNotification

    /** To an MCP agent's own inbox (CommentReply and ThreadResolved in threads it wrote in, 2026-11-28). */
    data class NotifyAgent(val agentId: AgentId, val event: NotificationEvent) : PlannedNotification

    /** [event] to the page's followers (read after the commit), minus [excluded]. */
    data class NotifyFollowers(val pageId: PageId, val event: NotificationEvent, val excluded: Set<UserId>) : PlannedNotification

    /** A null [recipient]: every recipient of [sourceKey]. */
    data class Retract(val recipient: UserId?, val sourceKey: String) : PlannedNotification

    /** Every item of [oldKey] becomes [newKey] ([Notifier.rekey]; docs/rtc-r5.md §3.5). */
    data class Rekey(val oldKey: String, val newKey: String) : PlannedNotification

    data class Follow(val user: UserId, val pageId: PageId, val reason: FollowReason) : PlannedNotification

    /** docs/scheduler.md §2.3: a block's date chips changed; the reminder side schedules, re-times or cancels. */
    data class Reminders(val change: io.hiki.server.scheduler.ReminderChange) : PlannedNotification

    /** docs/scheduler.md §2.3: a reminder chip's `[` got a new id (an epoch reset). */
    data class ReminderRekey(val oldChipId: String, val newChipId: String) : PlannedNotification

    /** Review round 1: a date property's value changed (or was removed: [value] null); its reminders follow it. */
    data class ValueReminders(val pageId: String, val valueId: String, val value: io.hiki.core.model.PropertyValue?) : PlannedNotification
}

/**
 * The comments side's producer (docs/notifications-api.md §1–§3, comments.md §6): [plan] turns what one committed
 * operation wrote into candidates, inside the writer's transaction (it reads threads and blocks as committed); the
 * writer hands them to [deliver] after the commit, outside its lock. The inbox applies the final filter (actor, person
 * accounts, View on the page, mutes) at delivery; this side only removes the actor.
 */
class CommentNotifications(
    private val notifier: Notifier,
    private val subscriptions: Subscriptions,
    private val scope: CoroutineScope,
    /** docs/scheduler.md §2.3: reminders ride the same after-commit hook (null: no reminders, as in local mode). */
    private val reminders: io.hiki.server.scheduler.Reminders? = null,
) {
    /** Sends [planned] for workspace [workspaceId] in order, on [scope]; a failure is reported to [onFailure], never thrown. */
    fun deliver(workspaceId: String, planned: List<PlannedNotification>, onFailure: (Throwable) -> Unit = {}) {
        if (planned.isEmpty()) return
        scope.launch {
            try {
                for (item in planned) {
                    when (item) {
                        is PlannedNotification.Notify -> notifier.notify(item.recipient, item.event)
                        is PlannedNotification.NotifyAgent -> notifier.notifyAgent(item.agentId, item.event)
                        is PlannedNotification.NotifyFollowers -> {
                            val followers = subscriptions.followersOf(workspaceId, item.pageId.value) - item.excluded
                            for (follower in followers) notifier.notify(follower, item.event)
                        }
                        is PlannedNotification.Retract -> notifier.retract(item.recipient, item.sourceKey)
                        is PlannedNotification.Rekey -> notifier.rekey(item.oldKey, item.newKey)
                        is PlannedNotification.Follow -> subscriptions.follow(item.user, workspaceId, item.pageId.value, item.reason)
                        is PlannedNotification.Reminders -> reminders?.apply(item.change)
                        is PlannedNotification.ReminderRekey -> reminders?.rekey(workspaceId, item.oldChipId, item.newChipId)
                        is PlannedNotification.ValueReminders -> reminders?.valueChanged(workspaceId, item.pageId, item.valueId, item.value)
                    }
                }
            } catch (failure: Exception) {
                onFailure(failure)
            }
        }
    }

    companion object {
        /**
         * docs/rtc-r5.md §3.5: an epoch reset gave every mention in the block a new `[` id; the reset keeps the text, so
         * the mentions pair up in order. One rename per changed key, never a retract and a new notification.
         */
        fun rekeysOf(workspaceId: String, before: Block, after: Block): List<PlannedNotification> {
            if (after.text.length > MAX_MENTION_SCAN_CHARS || before.text.length > MAX_MENTION_SCAN_CHARS) return emptyList()
            val old = Mentions.inBlock(before)
            val new = Mentions.inBlock(after)
            if (old.size != new.size) return emptyList()
            return old.zip(new).filter { (was, now) -> was.userId == now.userId && was.mentionId != now.mentionId }
                .map { (was, now) -> PlannedNotification.Rekey(NotificationKeys.pageMention(workspaceId, was.mentionId), NotificationKeys.pageMention(workspaceId, now.mentionId)) } +
                reminderRekeysOf(before, after)
        }

        /** docs/scheduler.md §2.3: the epoch reset's new `[` ids of a block's date chips, paired in order. */
        private fun reminderRekeysOf(before: Block, after: Block): List<PlannedNotification> {
            val old = io.hiki.server.scheduler.reminderDatesOf(before)
            val new = io.hiki.server.scheduler.reminderDatesOf(after)
            if (old.size != new.size) return emptyList()
            return old.zip(new).filter { (was, now) -> was.link == now.link && was.chipId != now.chipId && was.link.isReminder }
                .map { (was, now) -> PlannedNotification.ReminderRekey(was.chipId, now.chipId) }
        }

        /** People one comment or one block write may notify by mention (security review 2026-11-28 S7). */
        const val MAX_MENTIONS_PER_ITEM = 20

        private const val DATE_TARGET = "hiki:date/"

        /** Texts longer than this aren't scanned for mentions (security review 2026-11-28 F3: quadratic inline parse). */
        const val MAX_MENTION_SCAN_CHARS = 20_000

        /** The actor of an operation by the principal [facts] (null for the system: the server's own operations). */
        fun actorOf(facts: PrincipalFacts?): NotificationActor? {
            if (facts == null) return null
            facts.agent?.let { return NotificationActor.Agent(it.agentId.value, it.ownerUserId.value) }
            facts.subjects.firstNotNullOfOrNull { (it as? Subject.User)?.userId }?.let { return NotificationActor.Person(it.value) }
            facts.subjects.firstNotNullOfOrNull { (it as? Subject.Link)?.linkId }?.let { return NotificationActor.LinkHolder(it.value, "") }
            return null
        }

        /**
         * The candidates of one committed operation that wrote [rowWrites], by [actor], at [at] (epoch ms). [view] reads
         * the state after the operation.
         */
        suspend fun plan(
            workspaceId: String,
            actor: NotificationActor?,
            rowWrites: List<RowWrite>,
            view: TreeReader,
            at: Long,
        ): List<PlannedNotification> {
            val planner = Planner(workspaceId, actor, view, at)
            for (write in rowWrites) {
                when (val after = write.after) {
                    is CommentRow -> planner.comment(write.before as CommentRow?, after)
                    is CommentThreadRow -> planner.thread(write.before as CommentThreadRow?, after)
                    is Block -> planner.block(write.before as Block?, after)
                    is Page -> if (write.before == null) planner.pageCreated(after)
                    is io.hiki.core.model.PropertyValueRow -> planner.value(write.before as io.hiki.core.model.PropertyValueRow?, after)
                    else -> Unit
                }
            }
            return planner.result
        }
    }

    private class Planner(val workspaceId: String, val actor: NotificationActor?, val view: TreeReader, val at: Long) {
        val result = ArrayList<PlannedNotification>()
        private val actorUser: UserId? = (actor as? NotificationActor.Person)?.userId?.let(::UserId)
        private val actorAgent: String? = (actor as? NotificationActor.Agent)?.agentId

        /** People never notified of their own action: the person, or an agent's owner (the inbox drops them too). */
        private val excludedPeople: Set<UserId> = setOfNotNull(actorUser, (actor as? NotificationActor.Agent)?.ownerUserId?.let(::UserId))

        private fun event(kind: NotificationKind, key: String, fresh: Boolean, pageId: PageId, target: NotificationTarget, excerpt: String?, quote: String? = null) =
            NotificationEvent(kind, key, fresh, at, actor, workspaceId, pageId.value, target, NotificationEvent.clip(excerpt), NotificationEvent.clip(quote))

        private fun threadTarget(thread: CommentThreadRow, comment: CommentRow?) =
            NotificationTarget(threadId = thread.id.value, commentId = comment?.id?.value, level = thread.level, blockId = thread.blockId?.value)

        private fun quoteOf(thread: CommentThreadRow): String? = thread.anchor?.quote?.takeIf { thread.level == CommentLevel.Text }

        /**
         * The people [body] mentions, at most [MAX_MENTIONS_PER_ITEM] (security review 2026-11-28 S7: hundreds of
         * mentions per comment fanned out into thousands of inbox writes a second). Huge bodies aren't scanned (F3).
         */
        private fun mentionedIn(body: String): List<UserId> =
            if (body.length > MAX_MENTION_SCAN_CHARS) emptyList() else Mentions.peopleIn(body).take(MAX_MENTIONS_PER_ITEM)

        /** People who wrote in [threadId] or were mentioned there, and agents who wrote there (participants, §2). */
        private suspend fun participants(threadId: ThreadId, without: CommentRow?): Pair<Set<UserId>, Set<String>> {
            val people = LinkedHashSet<UserId>()
            val agents = LinkedHashSet<String>()
            for (comment in view.commentsOfThread(threadId).sortedBy { it.createdAt }) {
                if (comment.deleted || comment.id == without?.id) continue
                when (val author = comment.author) {
                    is CommentAuthorRef.Person -> people += UserId(author.userId)
                    is CommentAuthorRef.Agent -> agents += author.agentId
                    else -> Unit
                }
                people += mentionedIn(comment.body)
            }
            return people to agents
        }

        suspend fun comment(before: CommentRow?, after: CommentRow) {
            val thread = view.commentThread(after.threadId) ?: return
            val key = NotificationKeys.comment(workspaceId, after.id.value)
            when {
                before == null && !after.deleted -> created(thread, after, key)
                before != null && !before.deleted && after.deleted -> result += PlannedNotification.Retract(null, key)
                before != null && !before.deleted && !after.deleted && before.body != after.body -> edited(thread, before, after, key)
            }
        }

        private suspend fun created(thread: CommentThreadRow, comment: CommentRow, key: String) {
            val excerpt = CommentLinks.excerpt(comment.body)
            val target = threadTarget(thread, comment)
            val mentioned = mentionedIn(comment.body).toSet() - excludedPeople
            for (person in mentioned) {
                result += PlannedNotification.Notify(person, event(NotificationKind.MentionInComment, key, true, comment.pageId, target, excerpt, quoteOf(thread)))
            }
            if (thread.firstCommentId == comment.id) {
                val followed = event(NotificationKind.CommentOnFollowedPage, key, true, comment.pageId, target, excerpt, quoteOf(thread))
                result += PlannedNotification.NotifyFollowers(comment.pageId, followed, mentioned + excludedPeople)
            } else {
                val (people, agents) = participants(thread.id, without = comment)
                for (person in people - mentioned - excludedPeople) {
                    result += PlannedNotification.Notify(person, event(NotificationKind.CommentReply, key, true, comment.pageId, target, excerpt, quoteOf(thread)))
                }
                for (agentId in agents - setOfNotNull(actorAgent)) {
                    result += PlannedNotification.NotifyAgent(AgentId(agentId), event(NotificationKind.CommentReply, key, true, comment.pageId, target, excerpt, quoteOf(thread)))
                }
            }
            actorUser?.let { result += PlannedNotification.Follow(it, comment.pageId, FollowReason.Commented) }
        }

        private suspend fun edited(thread: CommentThreadRow, before: CommentRow, after: CommentRow, key: String) {
            val excerpt = CommentLinks.excerpt(after.body)
            val target = threadTarget(thread, after)
            val old = mentionedIn(before.body).toSet()
            val new = mentionedIn(after.body).toSet()
            for (person in new - excludedPeople) {
                // A newly added mention is a new occurrence; one kept only gets the new excerpt.
                result += PlannedNotification.Notify(person, event(NotificationKind.MentionInComment, key, person !in old, after.pageId, target, excerpt, quoteOf(thread)))
            }
            val dropped = old - new - excludedPeople
            if (dropped.isEmpty()) return
            val (people, _) = participants(thread.id, without = null)
            for (person in dropped) {
                result += if (person in people) {
                    PlannedNotification.Notify(person, event(NotificationKind.CommentReply, key, false, after.pageId, target, excerpt, quoteOf(thread)))
                } else {
                    PlannedNotification.Retract(person, key)
                }
            }
        }

        suspend fun thread(before: CommentThreadRow?, after: CommentThreadRow) {
            if (before == null) return
            if (!before.deleted && after.deleted) {
                for (comment in view.commentsOfThread(after.id)) result += PlannedNotification.Retract(null, NotificationKeys.comment(workspaceId, comment.id.value))
                result += PlannedNotification.Retract(null, NotificationKeys.resolved(workspaceId, after.id.value))
                return
            }
            if (before.resolvedAt == null && after.resolvedAt != null && !after.deleted) {
                val (people, agents) = participants(after.id, without = null)
                val resolved = event(NotificationKind.ThreadResolved, NotificationKeys.resolved(workspaceId, after.id.value), true, after.pageId, threadTarget(after, null), null, quoteOf(after))
                for (person in people - excludedPeople) result += PlannedNotification.Notify(person, resolved)
                // An agent never resolves (comments.md §5), so the resolver is a person; its agents still hear of it.
                for (agentId in agents - setOfNotNull(actorAgent)) result += PlannedNotification.NotifyAgent(AgentId(agentId), resolved)
            }
        }

        /**
         * Mentions in page text (notifications-api.md §2, §3): added ones notify, removed ones retract; the same person
         * removed and added in one block by one commit (a writer that retyped the block) is the same item: its key is
         * renamed to the new mention's ([PlannedNotification.Rekey], docs/rtc-r5.md §3.5), then updated non-fresh, so a
         * later removal of the new mention retracts a key that exists.
         */
        fun block(before: Block?, after: Block) {
            reminderDates(before, after)
            // Security review 2026-11-28 F3: the inline parse runs on the writer thread; a huge block isn't scanned
            // (neither side, so nothing is retracted by growing past the limit either).
            if (after.text.length > MAX_MENTION_SCAN_CHARS || (before?.text?.length ?: 0) > MAX_MENTION_SCAN_CHARS) return
            val old = before?.takeIf { !it.deleted }?.let(Mentions::inBlock).orEmpty().take(MAX_MENTIONS_PER_ITEM)
            val new = (if (after.deleted) emptyList() else Mentions.inBlock(after)).take(MAX_MENTIONS_PER_ITEM)
            if (old.isEmpty() && new.isEmpty()) return
            val oldIds = old.mapTo(HashSet()) { it.mentionId }
            val newIds = new.mapTo(HashSet()) { it.mentionId }
            val removed = old.filter { it.mentionId !in newIds }.toMutableList()
            val added = new.filter { it.mentionId !in oldIds }
            val excerpt = CommentLinks.excerpt(after.text)
            for (mention in added) {
                if (mention.userId in excludedPeople) continue
                val paired = removed.firstOrNull { it.userId == mention.userId }
                val key = NotificationKeys.pageMention(workspaceId, mention.mentionId)
                if (paired != null) {
                    removed.remove(paired)
                    result += PlannedNotification.Rekey(NotificationKeys.pageMention(workspaceId, paired.mentionId), key)
                }
                val target = NotificationTarget(blockId = after.id.value, mentionId = mention.mentionId)
                result += PlannedNotification.Notify(mention.userId, event(NotificationKind.MentionInPage, key, paired == null, after.pageId, target, excerpt))
            }
            for (mention in removed) result += PlannedNotification.Retract(mention.userId, NotificationKeys.pageMention(workspaceId, mention.mentionId))
        }

        /**
         * docs/scheduler.md §2.3: the block's date chips before and after the write, when they differ (ids or links);
         * the reminder side decides (it needs `accounts.db`). Only reminder chips matter, so plain dates never plan.
         */
        private fun reminderDates(before: Block?, after: Block) {
            if (!after.text.contains(DATE_TARGET) && before?.text?.contains(DATE_TARGET) != true) return
            val old = io.hiki.server.scheduler.reminderDatesOf(before).filter { it.link.isReminder }
            val new = io.hiki.server.scheduler.reminderDatesOf(after).filter { it.link.isReminder }
            if (old == new) return
            val excerpt = if (after.deleted) null else io.hiki.server.scheduler.Reminders.excerptOf(after.text)
            result += PlannedNotification.Reminders(
                io.hiki.server.scheduler.ReminderChange(workspaceId, after.pageId.value, after.id.value, old, new, actorUser, excerpt),
            )
        }

        /**
         * Review round 1: a date value rewritten (or no longer a date, or deleted): the reminders on it follow. Only
         * date values plan, and only when the value changed.
         */
        fun value(before: io.hiki.core.model.PropertyValueRow?, after: io.hiki.core.model.PropertyValueRow) {
            if (before == null) return
            val wasDate = !before.deleted && before.value.isDateValue()
            val isDate = !after.deleted && after.value.isDateValue()
            if (!wasDate) return
            if (isDate && before.value == after.value) return
            result += PlannedNotification.ValueReminders(after.pageId.value, after.entityId, if (isDate) after.value else null)
        }

        private fun io.hiki.core.model.PropertyValue.isDateValue(): Boolean =
            this is io.hiki.core.model.PropertyValue.Date || this is io.hiki.core.model.PropertyValue.DateTime

        /** The creator of a page follows it (`author`; pages have no `created_by`, the operation's author is it). */
        fun pageCreated(page: Page) {
            actorUser?.let { result += PlannedNotification.Follow(it, page.id, FollowReason.Author) }
        }
    }
}
