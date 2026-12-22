package io.hiki.app.inbox

import io.hiki.core.notifications.InboxApi
import io.hiki.core.notifications.InboxDelta
import io.hiki.core.notifications.InboxQueryPage
import io.hiki.core.notifications.InboxWireActor
import io.hiki.core.notifications.InboxWireItem
import io.hiki.core.notifications.NotificationKind
import io.hiki.core.notifications.NotificationTarget
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The device side of the Inbox (notifications-api.md §8): merge, offline queue, cap, wipe, and the device's search. */
class InboxRepositoryTest {
    private class FakeRemote : InboxRemote {
        var online = true
        val deltas = ArrayDeque<InboxDelta>()
        val sent = ArrayList<PendingInboxAction>()
        val asked = ArrayList<Pair<Long, String?>>()
        var lastQuery: String? = null

        override suspend fun delta(since: Long, accessHash: String?): InboxAnswer<InboxDelta> {
            if (!online) return InboxAnswer.Unavailable
            asked += since to accessHash
            return deltas.removeFirstOrNull()?.let { InboxAnswer.Done(it) } ?: InboxAnswer.Done(InboxDelta(version = since, accessHash = accessHash ?: "h", full = false))
        }

        override suspend fun query(query: String): InboxAnswer<InboxQueryPage> {
            lastQuery = query
            return if (online) InboxAnswer.Done(InboxQueryPage(emptyList())) else InboxAnswer.Unavailable
        }

        override suspend fun send(action: PendingInboxAction): InboxAnswer<Unit> {
            if (!online) return InboxAnswer.Unavailable
            sent += action
            return InboxAnswer.Done(Unit)
        }
    }

    private fun wire(
        id: String,
        at: Long,
        kind: NotificationKind = NotificationKind.CommentReply,
        thread: String? = "t-$id",
        readAt: Long? = null,
        excerpt: String = "Can we cut the travel budget?",
        actorName: String = "Anna Novák",
        workspaceId: String = "w1",
        pageId: String = "p1",
    ) = InboxWireItem(
        id = id, kind = kind.name, sourceKey = "comment:$id", at = at, readAt = readAt,
        actor = InboxWireActor(InboxWireActor.PERSON, "u-${actorName.substringBefore(' ').lowercase()}", actorName),
        workspaceId = workspaceId, workspaceName = "Studio", pageId = pageId, pageTitle = "Budget 2027",
        target = NotificationTarget(threadId = thread, commentId = id), excerpt = excerpt,
    )

    @Test
    fun mergesDeltasAndKeepsQueuedChangesOverThem() = runBlocking {
        val remote = FakeRemote()
        val store = InMemoryInboxStore()
        val repository = HttpInboxRepository("acc", remote, store, this)
        remote.deltas += InboxDelta(listOf(wire("a", 1), wire("b", 2), wire("c", 3, thread = "t-b")), version = 3, accessHash = "h1", full = true)
        repository.refresh()
        assertTrue(repository.state.value.loaded)
        assertEquals(listOf("c", "b", "a"), repository.state.value.items.map { it.id })
        // Offline: reading "b" marks its thread ("c") read at once and queues the change.
        remote.online = false
        repository.markRead(listOf("b"))
        assertEquals(setOf("a"), repository.state.value.items.filter { it.unread }.map { it.id }.toSet())
        assertEquals(1, store.stored.getValue("acc").pending.size)
        // A delta that still has "b" unread (sent before the change reached the server) doesn't undo it on screen.
        remote.online = true
        remote.deltas += InboxDelta(listOf(wire("b", 2), wire("d", 4)), removed = listOf("a"), version = 5, accessHash = "h1", full = false)
        val queued = store.stored.getValue("acc").pending.single()
        remote.online = false
        repository.refresh() // offline: nothing sent, nothing fetched
        remote.online = true
        repository.refresh()
        assertEquals(listOf(queued), remote.sent)
        assertEquals(listOf(3L to "h1"), remote.asked.drop(1))
        assertEquals(listOf("d", "c", "b"), repository.state.value.items.map { it.id })
        assertTrue(store.stored.getValue("acc").pending.isEmpty())
        // The store survives a restart; sign-out wipes it.
        val again = HttpInboxRepository("acc", remote, store, this)
        assertEquals(listOf("d", "c", "b"), again.state.value.items.map { it.id })
        again.forget()
        assertNull(store.load("acc"))
        assertTrue(again.state.value.items.isEmpty())
    }

    @Test
    fun archiveAndUnreadApplyLocallyAndAccessLossDropsItems() = runBlocking {
        val remote = FakeRemote()
        val repository = HttpInboxRepository("acc", remote, InMemoryInboxStore(), this)
        remote.deltas += InboxDelta(listOf(wire("a", 1), wire("b", 2, pageId = "p2"), wire("c", 3, workspaceId = "w2")), version = 1, accessHash = "h", full = true)
        repository.refresh()
        repository.archive(listOf("a"))
        val archived = repository.state.value.items.single { it.id == "a" }
        assertTrue(archived.archived)
        assertNotNull(archived.readAt)
        repository.markUnread(listOf("b"))
        repository.markAllRead(listOf("b"))
        assertFalse(repository.state.value.items.single { it.id == "b" }.unread)
        assertEquals(listOf(InboxApi.ARCHIVE_PATH, InboxApi.UNREAD_PATH, InboxApi.READ_ALL_PATH), remote.sent.map { it.path })
        repository.dropAccess("w1", "p2")
        assertEquals(setOf("a", "c"), repository.state.value.items.map { it.id }.toSet())
        repository.dropAccess("w2", null)
        assertEquals(setOf("a"), repository.state.value.items.map { it.id }.toSet())
        repository.queryServer(InboxQuery(words = "über budget", actorIds = setOf("u-anna"), unread = true), "9:x")
        assertEquals("unread&actor=u-anna&q=%C3%BCber%20budget&before=9%3Ax", remote.lastQuery)
    }

    @Test
    fun theDeviceCapKeepsEveryUnreadItem() {
        val items = (1..InboxApi.CAP + 10).map { index -> wire("i$index", index.toLong(), readAt = if (index > 5) index.toLong() else null) }
        val kept = HttpInboxRepository.capped(items)
        assertEquals(InboxApi.CAP, kept.size)
        assertTrue((1..5).all { index -> kept.any { it.id == "i$index" } }, "the oldest unread stay")
    }

    @Test
    fun theDeviceSearchMatchesWordsChipsAndToggles() {
        val items = listOf(
            wire("a", 5, kind = NotificationKind.MentionInComment, excerpt = "@Jan Überweisung prüfen"),
            wire("b", 4, excerpt = "Budget is fine", actorName = "Lukas Berg"),
            wire("c", 3, kind = NotificationKind.MentionInPage, readAt = 3, workspaceId = "w2"),
            wire("d", 2, excerpt = "old überweisung").copy(archivedAt = 2, readAt = 2),
        ).mapNotNull(HttpInboxRepository::itemOf)
        fun ids(query: InboxQuery) = InboxSearch.apply(items, query).let { result -> result.items.map { it.id } to result.archivedMatches.map { it.id } }
        assertEquals(listOf("a", "b", "c") to emptyList<String>(), ids(InboxQuery()))
        assertEquals(listOf("a") to listOf("d"), ids(InboxQuery(words = "UBERWEISUNG")))
        assertEquals(listOf("a", "c") to emptyList<String>(), ids(InboxQuery(mentions = true)))
        assertEquals(listOf("a") to emptyList<String>(), ids(InboxQuery(mentions = true, unread = true)))
        assertEquals(listOf("b") to emptyList<String>(), ids(InboxQuery(actorIds = setOf("u-lukas"))))
        assertEquals(listOf("c") to emptyList<String>(), ids(InboxQuery(workspaceId = "w2")))
        assertEquals(listOf("a", "b") to listOf("d"), ids(InboxQuery(words = "studio budget", workspaceId = "w1")))
        assertEquals(listOf("d") to emptyList<String>(), ids(InboxQuery(archived = true)))
        assertEquals(2, InboxSearch.unreadCount(items, null))
        assertEquals(0, InboxSearch.unreadCount(items, "w2"))
    }
}
