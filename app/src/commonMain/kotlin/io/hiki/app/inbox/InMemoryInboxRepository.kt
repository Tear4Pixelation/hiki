package io.hiki.app.inbox

import io.hiki.core.notifications.CommentLevel
import io.hiki.core.notifications.NotificationKind
import io.hiki.core.notifications.NotificationTarget
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/*
 * TEMPORARY (until the inbox backend's HttpInboxRepository is wired): an in-memory [InboxRepository] with the
 * mockup's sample items (Protiki/inbox/inbox.html), for previews, UI tests and the debug entry (desktop:
 * `HIKI_DEBUG_INBOX_STUB=1`; web: `?debugInbox`). Every action changes the set at once, like the real one's optimistic
 * updates. Remove with the debug entry once the real repository is in the app.
 */

/** TEMPORARY: the in-memory inbox. [items] newest first. */
class InMemoryInboxRepository(
    items: List<InboxItem> = emptyList(),
    private val people: List<InboxPerson> = emptyList(),
    private val nowMillis: () -> Long = { kotlin.time.Clock.System.now().toEpochMilliseconds() },
    capped: Boolean = false,
) : InboxRepository {
    private val mutableState = MutableStateFlow(InboxState(items.sortedByDescending { it.at }, loaded = true, capped = capped))
    override val state: StateFlow<InboxState> = mutableState.asStateFlow()

    /** Calls in order, for tests ("markRead:n1,n2"). */
    val calls = mutableListOf<String>()

    /** Pages followed (true) or unfollowed (false), and muted threads, by "workspace/page" and "workspace/page/thread". */
    val follows = mutableMapOf<String, Boolean>()
    val mutedThreads = mutableSetOf<String>()

    private fun change(ids: Collection<String>, transform: (InboxItem) -> InboxItem) {
        val idSet = ids.toSet()
        mutableState.update { state -> state.copy(items = state.items.map { if (it.id in idSet) transform(it) else it }) }
    }

    /** The sample page each item had at construction (for [bindSamplePages], which may run again). */
    private val originalPages: Map<String, String?> = items.associate { it.id to it.pageId }

    /**
     * TEMPORARY (debug entry only): moves the samples of the "Ontic Labs" workspace onto the open workspace's
     * [pages] (id, title; the first pages in tree order, one per sample page), so opening an item opens a real page.
     */
    fun bindSamplePages(workspaceId: String?, workspaceName: String?, pages: List<Pair<String, String>>) {
        if (pages.isEmpty()) return
        val samplePageIds = originalPages.values.filterNotNull().distinct().filter { pageId -> sampleWorkspaceOf(pageId) == ONTIC }
        val binding = samplePageIds.withIndex().associate { (index, pageId) -> pageId to pages[index % pages.size] }
        mutableState.update { state ->
            state.copy(
                items = state.items.map { item ->
                    val bound = originalPages[item.id]?.let(binding::get) ?: return@map item
                    item.copy(
                        workspaceId = workspaceId ?: ONTIC,
                        workspaceName = workspaceName ?: "Ontic Labs",
                        pageId = bound.first,
                        pageTitle = bound.second.ifBlank { "Untitled" },
                    )
                },
            )
        }
    }

    private fun sampleWorkspaceOf(pageId: String): String? = listOf(Roadmap, Hiring, Review, Jura, Budget, Market, Beds).firstOrNull { it.id == pageId }?.workspaceId

    /** Adds [item] at the top (a notification arriving). */
    fun arrive(item: InboxItem) {
        mutableState.update { state -> state.copy(items = (listOf(item) + state.items.filter { it.id != item.id }).sortedByDescending { it.at }) }
    }

    override suspend fun refresh() {
        calls += "refresh"
    }

    override suspend fun markRead(ids: Collection<String>) {
        calls += "markRead:${ids.joinToString(",")}"
        val now = nowMillis()
        change(ids) { if (it.readAt == null) it.copy(readAt = now) else it }
    }

    override suspend fun markUnread(ids: Collection<String>) {
        calls += "markUnread:${ids.joinToString(",")}"
        change(ids) { it.copy(readAt = null, archivedAt = null) }
    }

    override suspend fun markThreadRead(workspaceId: String, pageId: String, threadId: String?) {
        calls += "markThreadRead:$workspaceId/$pageId/$threadId"
        val now = nowMillis()
        val ids = mutableState.value.items.filter { item ->
            item.workspaceId == workspaceId && item.pageId == pageId && item.readAt == null &&
                if (threadId == null) item.kind == NotificationKind.MentionInPage else item.target?.threadId == threadId
        }.map { it.id }
        change(ids) { it.copy(readAt = now) }
    }

    override suspend fun markAllRead(ids: Collection<String>) {
        calls += "markAllRead:${ids.joinToString(",")}"
        val now = nowMillis()
        change(ids) { if (it.readAt == null) it.copy(readAt = now) else it }
    }

    override suspend fun archive(ids: Collection<String>) {
        calls += "archive:${ids.joinToString(",")}"
        val now = nowMillis()
        change(ids) { it.copy(archivedAt = now, readAt = it.readAt ?: now) }
    }

    override suspend fun unarchive(ids: Collection<String>) {
        calls += "unarchive:${ids.joinToString(",")}"
        change(ids) { it.copy(archivedAt = null) }
    }

    override suspend fun muteThread(workspaceId: String, pageId: String, threadId: String) {
        calls += "muteThread:$workspaceId/$pageId/$threadId"
        mutedThreads += "$workspaceId/$pageId/$threadId"
    }

    override suspend fun setPageFollow(workspaceId: String, pageId: String, follow: Boolean) {
        calls += "setPageFollow:$workspaceId/$pageId/$follow"
        follows["$workspaceId/$pageId"] = follow
    }

    override suspend fun queryServer(query: InboxQuery, cursor: String?): InboxQueryResult {
        calls += "queryServer:${query.words}"
        return InboxQueryResult.Page(emptyList(), nextCursor = null)
    }

    override suspend fun people(prefix: String): List<InboxPerson> {
        val folded = io.hiki.core.notifications.InboxMatching.fold(prefix)
        return people.filter { person -> io.hiki.core.notifications.InboxMatching.fold(person.name).split(' ').any { it.startsWith(folded) } }
    }

    companion object {
        const val ONTIC = "w-ontic"
        const val GARDEN = "w-garden"
        private const val MINUTE = 60_000L
        private const val HOUR = 60 * MINUTE
        private const val DAY = 24 * HOUR

        val Anna = InboxActor("u-anna", "Anna Novak", null, isAgent = false, ownerName = null)
        val Ben = InboxActor("u-ben", "Ben Hartmann", null, isAgent = false, ownerName = null)
        val Mira = InboxActor("u-mira", "Mira Okafor", null, isAgent = false, ownerName = null)
        val Lena = InboxActor("u-lena", "Lena Fischer", null, isAgent = false, ownerName = null)
        val Tomas = InboxActor("u-tomas", "Tomás Ruiz", null, isAgent = false, ownerName = null)
        val ResearchAgent = InboxActor("a-research", "Research agent", null, isAgent = true, ownerName = "Anna Novak")

        /** Members without items (the `@` menu lists them after the people in the inbox). */
        val otherPeople = listOf(
            InboxPerson("u-noah", "Noah Fischer", null, isAgent = false, ownerName = null),
            InboxPerson("u-sam", "Sam Reed", null, isAgent = false, ownerName = null),
        )

        /** A page of the samples: id, title, workspace. */
        class SamplePage(val id: String, val title: String, val workspaceId: String = ONTIC)

        val Roadmap = SamplePage("p-roadmap", "Q4 roadmap")
        val Hiring = SamplePage("p-hiring", "Hiring plan")
        val Review = SamplePage("p-review", "Design review notes")
        val Jura = SamplePage("p-jura", "Field trip to the Jura")
        val Budget = SamplePage("p-budget", "Budget 2027")
        val Market = SamplePage("p-market", "Market notes")
        val Beds = SamplePage("p-beds", "Raised beds", GARDEN)

        private fun workspaceName(workspaceId: String?) = when (workspaceId) {
            ONTIC -> "Ontic Labs"
            GARDEN -> "Garden club"
            else -> null
        }

        /** One sample item. */
        fun item(
            id: String,
            kind: NotificationKind,
            actor: InboxActor?,
            page: SamplePage?,
            agoMillis: Long,
            now: Long,
            read: Boolean = false,
            archived: Boolean = false,
            threadId: String? = null,
            level: CommentLevel? = null,
            quote: String? = null,
            excerpt: String? = null,
            blockId: String? = null,
            workspaceId: String? = page?.workspaceId,
        ): InboxItem {
            val at = now - agoMillis
            return InboxItem(
                id = id,
                kind = kind,
                sourceKey = "sample:$id",
                at = at,
                readAt = if (read || archived) at else null,
                archivedAt = if (archived) at else null,
                actor = actor,
                workspaceId = workspaceId,
                workspaceName = workspaceName(workspaceId),
                pageId = page?.id,
                pageTitle = page?.title,
                pageIcon = null,
                target = when {
                    threadId != null -> NotificationTarget(threadId = threadId, commentId = "c-$id", level = level, blockId = blockId)
                    blockId != null -> NotificationTarget(blockId = blockId, mentionId = "$blockId/1@1")
                    kind == NotificationKind.NewSignIn -> NotificationTarget(sessionId = "s-$id")
                    else -> null
                },
                excerpt = excerpt,
                quote = quote,
            )
        }

        /** The mockup's "Some unread" set (`baseItems`), relative to [now]. */
        fun sampleItems(now: Long): List<InboxItem> = listOf(
            item("n1", NotificationKind.MentionInComment, Anna, Roadmap, 5 * MINUTE, now, threadId = "t1", level = CommentLevel.Text,
                quote = "Launch real-time collaboration in December", excerpt = "@Jan can you confirm the soak window before we commit to this date?"),
            item("n2", NotificationKind.CommentReply, Ben, Roadmap, 12 * MINUTE, now, threadId = "t1", level = CommentLevel.Text,
                quote = "Launch real-time collaboration in December", excerpt = "Two weeks in production were enough for R2; I’d plan the same."),
            item("n3", NotificationKind.CommentOnFollowedPage, Mira, Hiring, 58 * MINUTE, now, threadId = "t2", level = CommentLevel.Block,
                quote = "Salary bands", excerpt = "Should the bands for the two senior roles go here, or on a separate page only the leads can see?"),
            item("n4", NotificationKind.MentionInPage, Ben, Review, 3 * HOUR, now, read = true, blockId = "b-actions",
                excerpt = "Action items: @Jan to review the inbox mockup before Friday."),
            item("n5", NotificationKind.MentionInComment, ResearchAgent, Market, 5 * HOUR, now, threadId = "t5", level = CommentLevel.Page,
                excerpt = "Summary of the three competitor launches is ready. @Jan the pricing table needs your numbers."),
            item("n6", NotificationKind.ThreadResolved, Anna, Jura, DAY + 2 * HOUR, now, read = true, threadId = "t3", level = CommentLevel.Text,
                quote = "the road cut at Les Brenets", excerpt = "The road cut photo is too dark to see the fault."),
            item("n7", NotificationKind.PageShared, Mira, Budget, DAY + 5 * HOUR, now, read = true, excerpt = "Can edit"),
            item("n8", NotificationKind.CommentReply, Lena, Beds, 2 * DAY, now, read = true, threadId = "t4", level = CommentLevel.Block,
                quote = "Soil mix", excerpt = "Compost from the municipal site is fine, I asked them."),
            item("n9", NotificationKind.NewSignIn, null, null, 3 * DAY, now, read = true, excerpt = "Firefox on Linux, near Berlin"),
            item("n10", NotificationKind.Invited, Tomas, null, 9 * DAY, now, read = true, workspaceId = GARDEN),
            item("n11", NotificationKind.CommentReply, Lena, Jura, 20 * DAY, now, archived = true, threadId = "t9", level = CommentLevel.Block,
                excerpt = "The launch of the field guide moved to spring."),
        )

        /** TEMPORARY: the debug stub with the samples and the mockup's people. */
        fun sample(now: Long = kotlin.time.Clock.System.now().toEpochMilliseconds()): InMemoryInboxRepository =
            InMemoryInboxRepository(sampleItems(now), people = otherPeople)
    }
}
