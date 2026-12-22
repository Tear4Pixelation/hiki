package io.hiki.server.notifications

import io.hiki.core.access.UserId
import io.hiki.core.model.PageId
import io.hiki.core.notifications.CommentLevel
import io.hiki.core.notifications.InboxReadRequest
import io.hiki.core.notifications.NotificationActor
import io.hiki.core.notifications.NotificationEvent
import io.hiki.core.notifications.NotificationKeys
import io.hiki.core.notifications.NotificationKind
import io.hiki.core.notifications.NotificationTarget
import io.hiki.core.sync.FeedScope
import io.hiki.server.DeviceGate
import io.hiki.server.accounts.AccountsHarness
import io.hiki.server.accounts.User
import io.hiki.server.accounts.accountsTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days

/** The Inbox's server side (notifications-api.md §3–§8) over a real `accounts.db` and a fake page-access resolver. */
class InboxTest {
    /** Who sees which page: (user, page) → the page as they see it. */
    private class FakePages : InboxPages {
        val visible = HashMap<Pair<String, String>, InboxPage>()

        fun grant(user: User, pageId: String, title: String = "Budget 2027", trashed: Boolean = false) {
            visible[user.id.value to pageId] = InboxPage(title, listOf("Finance"), trashed)
        }

        fun revoke(user: User, pageId: String) {
            visible.remove(user.id.value to pageId)
        }

        /** People by user id; an agent by its recipient key (`agent:<id>`). */
        override suspend fun resolve(viewer: InboxRecipient, workspaceId: String, pageIds: Set<String>): InboxWorkspacePages {
            val pages = pageIds.mapNotNull { pageId -> visible[viewer.key to pageId]?.let { pageId to it } }.toMap()
            val gate = DeviceGate.forScopes(viewer.principalKey, pages.keys.mapTo(HashSet()) { FeedScope.page(PageId(it)) })
            return InboxWorkspacePages(gate, pages)
        }
    }

    private class Setup(val harness: AccountsHarness, val pages: FakePages, val anna: User, val jan: User, val announced: MutableList<Pair<String, Long>>) {
        val notifier get() = harness.accounts.notifier
        val inbox get() = harness.accounts.inbox
        val now: Long get() = harness.clock.now().toEpochMilliseconds()

        fun comment(kind: NotificationKind, commentId: String, actor: User, fresh: Boolean = true, threadId: String = "thread-1", excerpt: String = "Can we cut the travel budget?") =
            NotificationEvent(
                kind = kind, sourceKey = NotificationKeys.comment("w1", commentId), fresh = fresh, at = now,
                actor = NotificationActor.Person(actor.id.value), workspaceId = WORKSPACE, pageId = PAGE,
                target = NotificationTarget(threadId = threadId, commentId = commentId, level = CommentLevel.Text, blockId = "block-1"),
                excerpt = excerpt, quote = "Travel: 12 000 €",
            )
    }

    private fun inboxTest(body: suspend Setup.() -> Unit) = accountsTest {
        val (admin, _) = firstAdmin()
        val (anna, _) = member(admin, "anna")
        val (jan, _) = member(admin, "jan")
        accounts.workspaces.registerPersonal(WORKSPACE, "Studio", admin.id)
        val pages = FakePages()
        val announced = ArrayList<Pair<String, Long>>()
        accounts.inboxHooks.pages = pages
        accounts.inboxHooks.changed = { userId, version -> announced += userId.value to version }
        pages.grant(anna, PAGE)
        pages.grant(jan, PAGE)
        Setup(this, pages, anna, jan, announced).body()
    }

    @Test
    fun aMentionArrivesResolvedAndAnnounced() = inboxTest {
        notifier.notify(jan.id, comment(NotificationKind.MentionInComment, "c1", anna))
        val delta = inbox.delta(jan.id, 0, null)
        assertTrue(delta.full)
        val item = delta.items.single()
        assertEquals("MentionInComment", item.kind)
        assertEquals("Anna", item.actor?.name)
        assertEquals("Budget 2027", item.pageTitle)
        assertEquals(listOf("Finance"), item.pagePath)
        assertEquals("Studio", item.workspaceName)
        assertEquals("Travel: 12 000 €", item.quote)
        assertEquals(1, delta.unread)
        assertEquals(1, delta.unreadMentions)
        assertEquals(listOf(jan.id.value to delta.version), announced)
    }

    @Test
    fun legacyKeysAreRekeyedOnceWithTheRowsWorkspace() = inboxTest {
        suspend fun insert(id: String, key: String, workspace: String?) = harness.accounts.database.transaction {
            execute(
                """INSERT INTO notifications(id, user_id, kind, payload_json, created_at, read_at, source_key, workspace_id,
                  page_id, thread_id, archived_at, version) VALUES (?, ?, 'MentionInComment', '{}', ?, NULL, ?, ?, ?, NULL, NULL, 0)""",
                id, jan.id.value, now, key, workspace, PAGE,
            )
        }
        insert("n1", "comment:c1", WORKSPACE)
        insert("n2", "pagemention:b1/0", WORKSPACE)
        insert("n3", "resolved:t1", null) // no workspace: left alone
        insert("n4", "comment:c4", WORKSPACE)
        insert("n5", "comment:$WORKSPACE:c4", WORKSPACE) // the new key is taken: both stay
        insert("n6", "comment:w1:c6", WORKSPACE) // already scoped
        notifier.maintenance()
        suspend fun keys() = harness.accounts.database.transaction { query("SELECT source_key FROM notifications ORDER BY id") { it.text(0) } }
        val expected = listOf(
            "comment:$WORKSPACE:c1", "pagemention:$WORKSPACE:b1/0", "resolved:t1", "comment:c4", "comment:$WORKSPACE:c4", "comment:w1:c6",
        )
        assertEquals(expected, keys())
        // The rekeyed items reach the clients' deltas.
        assertTrue(inbox.delta(jan.id, 0, null).items.any { it.sourceKey == "comment:$WORKSPACE:c1" })
        // Second run: nothing moves, even a row that could now be rekeyed.
        insert("n7", "comment:c7", WORKSPACE)
        notifier.maintenance()
        assertEquals(expected + "comment:c7", keys())
    }

    @Test
    fun theDeliveryFilterDropsTheActorNonPersonsNoAccessAndMutes() = inboxTest {
        // The actor, and the owner of an Agent actor.
        notifier.notify(anna.id, comment(NotificationKind.CommentReply, "c1", anna))
        notifier.notify(anna.id, comment(NotificationKind.CommentReply, "c2", jan).copy(actor = NotificationActor.Agent("agent-1", anna.id.value)))
        // Not a person account (an unknown id: an agent or a link holder never has a users row).
        notifier.notify(UserId("agent-1"), comment(NotificationKind.CommentReply, "c3", jan))
        // No View on the page.
        pages.revoke(anna, PAGE)
        notifier.notify(anna.id, comment(NotificationKind.MentionInComment, "c4", jan))
        assertEquals(0, inbox.delta(anna.id, 0, null).items.size)
        // Muted thread: replies are dropped, a direct mention still arrives.
        harness.accounts.subscriptions.setThreadMuted(jan.id, WORKSPACE, "thread-1", true)
        notifier.notify(jan.id, comment(NotificationKind.CommentReply, "c5", anna))
        notifier.notify(jan.id, comment(NotificationKind.MentionInComment, "c6", anna))
        // Muted page: followed-page items are dropped too.
        harness.accounts.subscriptions.setPageState(jan.id, WORKSPACE, PAGE, FollowState.Mute)
        notifier.notify(jan.id, comment(NotificationKind.CommentOnFollowedPage, "c7", anna, threadId = "thread-2"))
        assertEquals(listOf("comment:w1:c6"), inbox.delta(jan.id, 0, null).items.map { it.sourceKey })
    }

    @Test
    fun theStrongerKindWinsAndFreshResetsState() = inboxTest {
        notifier.notify(jan.id, comment(NotificationKind.CommentReply, "c1", anna))
        val id = inbox.delta(jan.id, 0, null).items.single().id
        inbox.archive(jan.id, listOf(id))
        // A fresh upgrade to a mention: same row, unread and back in the inbox.
        notifier.notify(jan.id, comment(NotificationKind.MentionInComment, "c1", anna))
        val upgraded = inbox.delta(jan.id, 0, null).items.single()
        assertEquals(id, upgraded.id)
        assertEquals("MentionInComment", upgraded.kind)
        assertNull(upgraded.readAt)
        assertNull(upgraded.archivedAt)
        // A fresh weaker kind never replaces it.
        notifier.notify(jan.id, comment(NotificationKind.CommentOnFollowedPage, "c1", anna, excerpt = "other"))
        assertEquals("MentionInComment", inbox.delta(jan.id, 0, null).items.single().kind)
        // A non-fresh update (an edit dropping the mention) keeps the state and changes the content and kind.
        inbox.markRead(jan.id, InboxReadRequest(ids = listOf(id)))
        notifier.notify(jan.id, comment(NotificationKind.CommentReply, "c1", anna, fresh = false, excerpt = "edited"))
        val edited = inbox.delta(jan.id, 0, null).items.single()
        assertEquals("CommentReply", edited.kind)
        assertEquals("edited", edited.excerpt)
        assertNotNull(edited.readAt)
    }

    @Test
    fun aRekeyRenamesTheItemAndKeepsItsState() = inboxTest {
        // docs/rtc-r5.md §3.5: an epoch reset (or a retyped block) gives a page mention a new id; same item, new key.
        fun mention(mentionId: String) = NotificationEvent(
            kind = NotificationKind.MentionInPage, sourceKey = NotificationKeys.pageMention(WORKSPACE, mentionId), fresh = true, at = now,
            actor = NotificationActor.Person(anna.id.value), workspaceId = WORKSPACE, pageId = PAGE,
            target = NotificationTarget(blockId = "block-1", mentionId = mentionId), excerpt = "Ask @Jan",
        )
        notifier.notify(jan.id, mention("block-1/seed@4294967300"))
        val before = inbox.delta(jan.id, 0, null)
        val item = before.items.single()
        inbox.markRead(jan.id, InboxReadRequest(ids = listOf(item.id)))
        notifier.rekey(NotificationKeys.pageMention(WORKSPACE, "block-1/seed@4294967300"), NotificationKeys.pageMention(WORKSPACE, "block-1/seed@12884901892"))
        val after = inbox.delta(jan.id, before.version, before.accessHash)
        val renamed = after.items.single()
        assertEquals(item.id, renamed.id, "the same row")
        assertEquals("pagemention:$WORKSPACE:block-1/seed@12884901892", renamed.sourceKey)
        assertNotNull(renamed.readAt, "read stays read")
        // A later removal of the mention retracts the new key, which exists.
        notifier.retract(jan.id, NotificationKeys.pageMention(WORKSPACE, "block-1/seed@12884901892"))
        assertTrue(inbox.delta(jan.id, 0, null).items.isEmpty())
        // A recipient who already holds the new key keeps that item; the old one goes.
        notifier.notify(jan.id, mention("block-1/a@1"))
        notifier.notify(jan.id, mention("block-1/b@1"))
        notifier.rekey(NotificationKeys.pageMention(WORKSPACE, "block-1/a@1"), NotificationKeys.pageMention(WORKSPACE, "block-1/b@1"))
        assertEquals(listOf("pagemention:$WORKSPACE:block-1/b@1"), inbox.delta(jan.id, 0, null).items.map { it.sourceKey })
    }

    @Test
    fun deltasCarryChangesAndTombstones() = inboxTest {
        notifier.notify(jan.id, comment(NotificationKind.CommentReply, "c1", anna))
        val first = inbox.delta(jan.id, 0, null)
        notifier.notify(jan.id, comment(NotificationKind.CommentReply, "c2", anna))
        notifier.retract(null, NotificationKeys.comment("w1", "c1"))
        val next = inbox.delta(jan.id, first.version, first.accessHash)
        assertFalse(next.full)
        assertEquals(listOf("comment:w1:c2"), next.items.map { it.sourceKey })
        assertEquals(listOf(first.items.single().id), next.removed)
        // Nothing new: an empty delta.
        val idle = inbox.delta(jan.id, next.version, next.accessHash)
        assertTrue(idle.items.isEmpty() && idle.removed.isEmpty() && !idle.full)
        // Lost access changes the hash: a full snapshot without the item; it comes back with access.
        pages.revoke(jan, PAGE)
        val hidden = inbox.delta(jan.id, idle.version, idle.accessHash)
        assertTrue(hidden.full)
        assertTrue(hidden.items.isEmpty())
        assertEquals(0, hidden.unread)
        pages.grant(jan, PAGE)
        assertEquals(1, inbox.delta(jan.id, hidden.version, hidden.accessHash).items.size)
        // A page in the trash is hidden, not retracted.
        pages.grant(jan, PAGE, trashed = true)
        assertTrue(inbox.delta(jan.id, 0, null).items.isEmpty())
    }

    @Test
    fun readingMarksTheThreadAndStateChangesAreIdempotent() = inboxTest {
        notifier.notify(jan.id, comment(NotificationKind.CommentReply, "c1", anna))
        notifier.notify(jan.id, comment(NotificationKind.CommentReply, "c2", anna))
        notifier.notify(jan.id, comment(NotificationKind.CommentReply, "c3", anna, threadId = "thread-2"))
        val items = inbox.delta(jan.id, 0, null).items.associateBy { it.sourceKey }
        val version = inbox.markRead(jan.id, InboxReadRequest(ids = listOf(items.getValue("comment:w1:c1").id)))
        val afterRead = inbox.delta(jan.id, 0, null)
        assertEquals(setOf("comment:w1:c3"), afterRead.items.filter { it.readAt == null }.map { it.sourceKey }.toSet())
        // Repeating changes nothing (no new version).
        assertEquals(version, inbox.markRead(jan.id, InboxReadRequest(ids = listOf(items.getValue("comment:w1:c1").id))))
        // The comments UI's path: a page's thread.
        inbox.markRead(jan.id, InboxReadRequest(workspaceId = WORKSPACE, pageId = PAGE, threadId = "thread-2"))
        assertEquals(0, inbox.delta(jan.id, 0, null).unread)
        inbox.markUnread(jan.id, listOf(items.getValue("comment:w1:c3").id))
        assertEquals(1, inbox.delta(jan.id, 0, null).unread)
        inbox.markAllRead(jan.id, listOf(items.getValue("comment:w1:c3").id))
        assertEquals(0, inbox.delta(jan.id, 0, null).unread)
        // Archive implies read; unarchive keeps it read.
        inbox.markUnread(jan.id, listOf(items.getValue("comment:w1:c3").id))
        inbox.archive(jan.id, listOf(items.getValue("comment:w1:c3").id))
        val archived = inbox.delta(jan.id, 0, null).items.single { it.sourceKey == "comment:w1:c3" }
        assertNotNull(archived.archivedAt)
        assertNotNull(archived.readAt)
        inbox.unarchive(jan.id, listOf(archived.id))
        assertNull(inbox.delta(jan.id, 0, null).items.single { it.sourceKey == "comment:w1:c3" }.archivedAt)
        // Someone else's ids change nothing.
        val annaVersion = inbox.archive(anna.id, listOf(archived.id))
        assertEquals(0, annaVersion)
    }

    @Test
    fun aPurgedPageLeavesEveryInboxAndRetentionDeletesOldItems() = inboxTest {
        notifier.notify(jan.id, comment(NotificationKind.CommentReply, "c1", anna))
        notifier.notify(anna.id, comment(NotificationKind.CommentReply, "c2", jan))
        harness.accounts.subscriptions.follow(jan.id, WORKSPACE, PAGE, FollowReason.Author)
        val before = inbox.delta(jan.id, 0, null)
        notifier.pagesPurged(WORKSPACE, listOf(PAGE))
        val after = inbox.delta(jan.id, before.version, before.accessHash)
        // The page's last item went, so the access hash changed too: a full (empty) snapshot replaces the device's set.
        assertTrue(after.items.isEmpty() && (after.full || after.removed == before.items.map { it.id }), "$after")
        assertTrue(inbox.delta(anna.id, 0, null).items.isEmpty())
        assertTrue(harness.accounts.subscriptions.followersOf(WORKSPACE, PAGE).isEmpty())

        // Retention: unread 365 days, read 180, archived 90 (after archiving).
        notifier.notify(jan.id, comment(NotificationKind.CommentReply, "unread", anna))
        notifier.notify(jan.id, comment(NotificationKind.CommentReply, "read", anna, threadId = "t-read"))
        notifier.notify(jan.id, comment(NotificationKind.CommentReply, "archived", anna, threadId = "t-archived"))
        val keyed = inbox.delta(jan.id, 0, null).items.associateBy { it.sourceKey }
        inbox.markRead(jan.id, InboxReadRequest(ids = listOf(keyed.getValue("comment:w1:read").id)))
        inbox.archive(jan.id, listOf(keyed.getValue("comment:w1:archived").id))
        harness.clock.advance(91.days)
        notifier.maintenance()
        assertEquals(setOf("comment:w1:unread", "comment:w1:read"), inbox.delta(jan.id, 0, null).items.map { it.sourceKey }.toSet())
        harness.clock.advance(90.days)
        notifier.maintenance()
        assertEquals(setOf("comment:w1:unread"), inbox.delta(jan.id, 0, null).items.map { it.sourceKey }.toSet())
        harness.clock.advance(185.days)
        notifier.maintenance()
        val empty = inbox.delta(jan.id, 0, null)
        assertTrue(empty.items.isEmpty())
        // Tombstones older than 30 days are gone and raised the floor: an old device gets a full snapshot.
        assertTrue(inbox.delta(jan.id, before.version, empty.accessHash).full)
    }

    @Test
    fun queryFiltersAndPagesLikeTheDevice() = inboxTest {
        for (i in 1..5) {
            notifier.notify(jan.id, comment(NotificationKind.CommentReply, "c$i", anna, threadId = "t$i", excerpt = "Überweisung number $i"))
            harness.clock.advance(1.days)
        }
        notifier.notify(jan.id, comment(NotificationKind.MentionInComment, "m1", anna, threadId = "tm", excerpt = "@Jan please check"))
        val words = inbox.query(jan.id, InboxServerQuery(words = "uberweisung"), null, 2)
        assertEquals(listOf("comment:w1:c5", "comment:w1:c4"), words.items.map { it.sourceKey })
        val second = inbox.query(jan.id, InboxServerQuery(words = "UBERWEISUNG"), words.nextCursor, 2)
        assertEquals(listOf("comment:w1:c3", "comment:w1:c2"), second.items.map { it.sourceKey })
        val last = inbox.query(jan.id, InboxServerQuery(words = "uberweisung"), second.nextCursor, 2)
        assertEquals(listOf("comment:w1:c1"), last.items.map { it.sourceKey })
        assertNull(last.nextCursor)
        assertEquals(listOf("comment:w1:m1"), inbox.query(jan.id, InboxServerQuery(mentions = true), null, 50).items.map { it.sourceKey })
        assertEquals(6, inbox.query(jan.id, InboxServerQuery(actorIds = setOf(anna.id.value), words = "budget"), null, 50).items.size)
        assertTrue(inbox.query(jan.id, InboxServerQuery(actorIds = setOf(jan.id.value)), null, 50).items.isEmpty())
        assertTrue(inbox.query(jan.id, InboxServerQuery(archived = true), null, 50).items.isEmpty())
    }

    @Test
    fun automaticFollowsNeverOverwriteAChoice() = inboxTest {
        val subscriptions = harness.accounts.subscriptions
        subscriptions.setPageState(jan.id, WORKSPACE, PAGE, FollowState.Mute)
        subscriptions.follow(jan.id, WORKSPACE, PAGE, FollowReason.Commented)
        assertEquals(FollowState.Mute, subscriptions.stateOf(jan.id, WORKSPACE, PAGE))
        assertTrue(subscriptions.isMuted(jan.id, WORKSPACE, PAGE, null))
        subscriptions.follow(anna.id, WORKSPACE, PAGE, FollowReason.Author)
        assertEquals(setOf(anna.id), subscriptions.followersOf(WORKSPACE, PAGE))
        subscriptions.setPageState(jan.id, WORKSPACE, PAGE, null)
        subscriptions.follow(jan.id, WORKSPACE, PAGE, FollowReason.Commented)
        assertEquals(setOf(anna.id, jan.id), subscriptions.followersOf(WORKSPACE, PAGE))
    }

    @Test
    fun accountEventsNeedNoPage() = inboxTest {
        notifier.notify(jan.id, accountEvent(NotificationKind.NewSignIn, NotificationKeys.signIn("s1"), now, sessionId = "s1"))
        notifier.notify(jan.id, accountEvent(NotificationKind.NewSignIn, NotificationKeys.signIn("s1"), now, sessionId = "s1"))
        val item = inbox.delta(jan.id, 0, null).items.single()
        assertEquals("s1", item.target?.sessionId)
        assertNull(item.actor)
    }

    @Test
    fun anAgentHasItsOwnInboxAndSeesItsOwnersThroughItsOwnAccess() = inboxTest {
        val accounts = harness.accounts
        val created = accounts.agents.create(jan.id, "Claude", null, io.hiki.core.accounts.AgentKeyExpiries.NEVER, io.hiki.server.accounts.Actor.Person(jan.id, null))
        val agent = (created as io.hiki.server.accounts.AgentChange.Done).value.first
        val recipient = InboxRecipient.Agent(agent.id, jan.id)
        pages.visible[recipient.key to PAGE] = InboxPage("Budget 2027")
        notifier.notifyAgent(agent.id, comment(NotificationKind.CommentReply, "c1", anna))
        notifier.notifyAgent(agent.id, comment(NotificationKind.MentionInComment, "c2", anna))
        assertEquals(listOf("comment:w1:c1"), inbox.query(recipient, InboxServerQuery(), null, 50).items.map { it.sourceKey })
        assertEquals(mapOf(NotificationKind.CommentReply to 1), inbox.unreadByKind(recipient))
        // Agents have no sockets: nothing announced for them.
        assertTrue(announced.none { it.first.startsWith(InboxRecipient.AGENT_KEY_PREFIX) })

        // The owner's inbox as the agent sees it: only pages it can reach, never account items.
        notifier.notify(jan.id, comment(NotificationKind.CommentReply, "o1", anna))
        notifier.notify(jan.id, comment(NotificationKind.CommentReply, "o2", anna).copy(pageId = OTHER_PAGE))
        notifier.notify(jan.id, accountEvent(NotificationKind.NewSignIn, NotificationKeys.signIn("s1"), now, sessionId = "s1"))
        val throughAgent = inbox.query(InboxRecipient.Person(jan.id), InboxServerQuery(), null, 50, viewer = recipient, accountItems = false)
        assertEquals(listOf("comment:w1:o1"), throughAgent.items.map { it.sourceKey })

        // A deleted agent's inbox goes with the next maintenance.
        accounts.agents.delete(jan.id, agent.id, io.hiki.server.accounts.Actor.Person(jan.id, null))
        notifier.maintenance()
        assertEquals(0L, accounts.database.transaction { count("SELECT COUNT(*) FROM notifications WHERE user_id = ?", recipient.key) })
    }

    private companion object {
        const val OTHER_PAGE = "01a2a000-0000-7000-8000-0000000000bb"
        const val WORKSPACE = "01a2a000-0000-7000-8000-000000000001"
        const val PAGE = "01a2a000-0000-7000-8000-0000000000aa"
    }
}
