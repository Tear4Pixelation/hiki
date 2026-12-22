package io.hiki.app.inbox

import io.hiki.app.inbox.InMemoryInboxRepository.Companion.Anna
import io.hiki.app.inbox.InMemoryInboxRepository.Companion.Ben
import io.hiki.app.inbox.InMemoryInboxRepository.Companion.Roadmap
import io.hiki.app.inbox.InMemoryInboxRepository.Companion.item
import io.hiki.core.notifications.CommentLevel
import io.hiki.core.notifications.NotificationKind
import io.hiki.core.notifications.NotificationTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class InboxListModelTest {
    private val now = 1_800_000_000_000L
    private val minute = 60_000L
    private val samples = InMemoryInboxRepository.sampleItems(now)

    @Test
    fun groupsByPageThenThreadNewestFirst() {
        val groups = InboxList.group(samples.filter { !it.archived })
        assertEquals(
            listOf("Q4 roadmap", "Hiring plan", "Design review notes", "Market notes", "Field trip to the Jura", "Budget 2027", "Raised beds", null, null),
            groups.map { it.pageTitle },
        )
        assertEquals(InboxGroupKind.Account, groups[7].kind)
        assertEquals(InboxGroupKind.Invitations, groups[8].kind)
        val roadmap = groups.first()
        assertEquals(1, roadmap.rows.size, "two items of thread t1 make one row")
        assertEquals(listOf("n1", "n2"), roadmap.rows.single().ids)
    }

    @Test
    fun thisWorkspaceKeepsAccountItemsAndInvitations() {
        val shown = InboxSearch.apply(samples, InboxQuery(workspaceId = InMemoryInboxRepository.ONTIC)).items.map { it.id }
        assertTrue("n8" !in shown, "Raised beds is in Garden club")
        assertTrue("n9" in shown, "a new sign-in has no workspace: kept")
        assertTrue("n10" in shown, "an invitation (to Garden club) has no page: kept")
        assertTrue("n1" in shown)
        val unread = samples.map { if (it.id == "n9") it.copy(readAt = null) else it }
        assertEquals(
            unread.count { it.unread && it.id != "n8" },
            InboxSearch.unreadCount(unread, InMemoryInboxRepository.ONTIC),
            "the Unread chip counts the same scope",
        )
    }

    @Test
    fun aMentionLeadsItsThreadRow() {
        val reply = item("r", NotificationKind.CommentReply, Ben, Roadmap, 1 * minute, now, threadId = "t", level = CommentLevel.Block, excerpt = "newer reply")
        val mention = item("m", NotificationKind.MentionInComment, Anna, Roadmap, 5 * minute, now, threadId = "t", level = CommentLevel.Block, excerpt = "@Jan look")
        val row = InboxList.group(listOf(reply, mention)).single().rows.single()
        assertEquals("m", row.lead.id)
        assertEquals("Anna Novak mentioned you · 1 reply", InboxText.plain(InboxText.what(row)))
        assertTrue(row.unreadMention)
        assertEquals(listOf("Anna" to "@Jan look", "Ben" to "newer reply"), InboxText.excerpts(row))
    }

    @Test
    fun sentencesPerKind() {
        fun sentence(id: String) = InboxText.plain(InboxText.what(InboxRow(listOf(samples.first { it.id == id }))))
        assertEquals("Mira Okafor commented on a page you follow", sentence("n3"))
        assertEquals("Ben Hartmann mentioned you on the page", sentence("n4"))
        assertEquals("Research agent (Anna Novak’s agent) mentioned you in a page comment", sentence("n5"))
        assertEquals("Mira Okafor shared this page with you · Can edit", sentence("n7"))
        assertEquals("New sign-in · Firefox on Linux, near Berlin", sentence("n9"))
        assertEquals("Tomás Ruiz invited you to Garden club", sentence("n10"))
    }

    @Test
    fun quoteOnlyForTextLevelComments() {
        assertEquals("Launch real-time collaboration in December", InboxText.quote(InboxRow(listOf(samples.first { it.id == "n1" }))))
        assertNull(InboxText.quote(InboxRow(listOf(samples.first { it.id == "n3" }))), "block-level: no quote")
    }

    @Test
    fun relativeTime() {
        assertEquals("Now", InboxText.time(now - 20_000, now))
        assertEquals("5 min", InboxText.time(now - 5 * minute, now))
        assertEquals("3 h", InboxText.time(now - 180 * minute, now))
        assertEquals("Yesterday", InboxText.time(now - 26 * 60 * minute, now))
        assertEquals("4 d", InboxText.time(now - 4 * 24 * 60 * minute, now))
        assertTrue(InboxText.time(now - 9 * 24 * 60 * minute, now).matches(Regex("\\d{1,2} [A-Z][a-z]{2}")))
    }

    @Test
    fun countLabel() {
        assertNull(InboxText.count(0))
        assertEquals("7", InboxText.count(7))
        assertEquals("99+", InboxText.count(120))
    }

    @Test
    fun emptyStates() {
        assertEquals(InboxEmptyState.CaughtUp, inboxEmptyState(InboxQuery(), hasAnyItems = false))
        assertEquals(InboxEmptyState.NoUnread, inboxEmptyState(InboxQuery(unread = true), hasAnyItems = true))
        assertEquals(InboxEmptyState.NoMentions, inboxEmptyState(InboxQuery(mentions = true), hasAnyItems = true))
        assertEquals(InboxEmptyState.NoUnreadMentions, inboxEmptyState(InboxQuery(unread = true, mentions = true), hasAnyItems = true))
        assertEquals(InboxEmptyState.NothingArchived, inboxEmptyState(InboxQuery(archived = true), hasAnyItems = true))
        assertEquals(InboxEmptyState.NoMatches, inboxEmptyState(InboxQuery(words = "zebra"), hasAnyItems = true))
    }

    @Test
    fun searchTokens() {
        assertEquals(InboxSuggestToken(InboxChipKind.Person, "an", 7), InboxSearchText.token("budget @an"))
        assertEquals(InboxChipKind.Page, InboxSearchText.token("in:bud")?.kind)
        assertNull(InboxSearchText.token("mail@example"))
        assertEquals("budget", InboxSearchText.withoutToken("budget @an"))
        assertEquals("launch", InboxSearchText.words("launch in:"))
    }

    @Test
    fun peopleWithItemsComeFirst() {
        val suggestions = inboxPeopleSuggestions("", samples, InMemoryInboxRepository.otherPeople, taken = setOf("u-ben"))
        assertEquals("Anna Novak", suggestions.first().name)
        assertFalse(suggestions.any { it.userId == "u-ben" }, "a chosen person isn't offered again")
        assertEquals(listOf("u-noah", "u-sam"), suggestions.takeLast(2).map { it.userId })
        assertEquals(listOf("Tomás Ruiz"), inboxPeopleSuggestions("tom", samples, emptyList(), emptySet()).map { it.name })
    }

    @Test
    fun pageSuggestionsMatchTitles() {
        assertEquals(listOf("Budget 2027"), inboxPageSuggestions("bud", samples, emptySet()).map { it.title })
    }

    @Test
    fun routeOfATarget() {
        val comment = PageTargetRequest("w", "p1", NotificationTarget(threadId = "t1", commentId = "c1", blockId = "b1"), 1)
        assertEquals("hiki:page/p1?thread=t1&comment=c1", comment.route)
        val mention = PageTargetRequest("w", "p1", NotificationTarget(blockId = "b1", mentionId = "b1/2@3"), 2)
        assertEquals("hiki:page/p1?block=b1&mention=b1/2@3", mention.route)
    }
}

class InboxControllerTest {
    private class RecordingNavigator : InboxNavigator {
        val opened = mutableListOf<String>()
        override fun openPage(workspaceId: String, pageId: String, target: NotificationTarget?) {
            opened += "$workspaceId/$pageId"
        }
        override fun openSessions() {
            opened += "sessions"
        }
        override fun joinWorkspace(workspaceId: String) {
            opened += "join:$workspaceId"
        }
    }

    private val now = 1_800_000_000_000L

    private fun controller(repository: InMemoryInboxRepository, navigator: InboxNavigator = RecordingNavigator(), scope: CoroutineScope) =
        InboxController(repository, scope, navigator).apply {
            currentWorkspaceId = InMemoryInboxRepository.ONTIC
            currentWorkspaceName = "Ontic Labs"
        }

    @Test
    fun escapeStepsBackOneLayerAtATime() = runTest {
        val inbox = controller(InMemoryInboxRepository(InMemoryInboxRepository.sampleItems(now)), scope = this)
        inbox.open()
        inbox.expand()
        inbox.onSearchChange(androidx.compose.ui.text.input.TextFieldValue("budget @an"))
        assertTrue(inbox.suggestionsOpen)
        assertTrue(inbox.escape())
        assertFalse(inbox.suggestionsOpen, "1: the suggestion menu")
        assertTrue(inbox.isSearching)
        assertTrue(inbox.escape())
        assertFalse(inbox.isSearching, "2: the search text and chips")
        assertTrue(inbox.isExpanded)
        assertTrue(inbox.escape())
        assertFalse(inbox.isExpanded, "3: expanded → panel")
        assertTrue(inbox.escape())
        assertFalse(inbox.isOpen, "4: panel → closed")
        assertFalse(inbox.escape())
    }

    @Test
    fun chipsBuildTheQuery() = runTest {
        val inbox = controller(InMemoryInboxRepository(), scope = this)
        inbox.onSearchChange(androidx.compose.ui.text.input.TextFieldValue("launch @an"))
        inbox.addChip(InboxChip(InboxChipKind.Person, "u-anna", "Anna Novak"))
        assertEquals("launch ", inbox.searchField.text)
        inbox.thisWorkspaceOnly = true
        inbox.unreadOnly = true
        val query = inbox.query()
        assertEquals("launch", query.words.trim())
        assertEquals(setOf("u-anna"), query.actorIds)
        assertEquals(InMemoryInboxRepository.ONTIC, query.workspaceId)
        assertTrue(query.unread)
        inbox.onSearchChange(androidx.compose.ui.text.input.TextFieldValue(""))
        assertTrue(inbox.removeLastChip(), "Backspace in an empty field removes the last chip")
        assertTrue(inbox.chips.isEmpty())
    }

    @Test
    fun openingARowMarksItsThreadReadAndCollapsesExpand() = runTest {
        val repository = InMemoryInboxRepository(InMemoryInboxRepository.sampleItems(now))
        val navigator = RecordingNavigator()
        val inbox = controller(repository, navigator, scope = this)
        val opened = mutableListOf<String>()
        inbox.openInCurrentWorkspace = { pageId -> opened += pageId }
        inbox.open()
        inbox.expand()
        val row = InboxList.group(repository.state.value.items).first().rows.first()
        inbox.openRow(row)
        testScheduler.advanceUntilIdle()
        assertEquals(listOf("p-roadmap"), opened, "a page of the open workspace opens in the shell")
        assertTrue(inbox.isOpen)
        assertFalse(inbox.isExpanded, "opening an item drops back to the panel")
        assertTrue(repository.state.value.items.filter { it.id in setOf("n1", "n2") }.none { it.unread })
        assertTrue("markThreadRead:${InMemoryInboxRepository.ONTIC}/p-roadmap/t1" in repository.calls)
        assertEquals("p-roadmap", InboxPageTargets.pending.value?.pageId)

        // Another workspace goes through the navigator.
        val garden = InboxList.group(repository.state.value.items).first { it.pageTitle == "Raised beds" }.rows.first()
        inbox.openRow(garden)
        assertEquals(listOf("${InMemoryInboxRepository.GARDEN}/p-beds"), navigator.opened)
    }

    @Test
    fun invitationAndSignIn() = runTest {
        val repository = InMemoryInboxRepository(InMemoryInboxRepository.sampleItems(now))
        val navigator = RecordingNavigator()
        val inbox = controller(repository, navigator, scope = this)
        val rows = InboxList.rows(InboxList.group(repository.state.value.items))
        inbox.openRow(rows.first { it.lead.kind == NotificationKind.Invited })
        assertEquals("n10", inbox.invitation?.id)
        inbox.joinInvitation()
        inbox.openRow(rows.first { it.lead.kind == NotificationKind.NewSignIn })
        assertEquals(listOf("join:${InMemoryInboxRepository.GARDEN}", "sessions"), navigator.opened)
    }

    @Test
    fun toggleReadAndArchive() = runTest {
        val repository = InMemoryInboxRepository(InMemoryInboxRepository.sampleItems(now))
        val inbox = controller(repository, scope = this)
        val row = InboxList.rows(InboxList.group(repository.state.value.items)).first { it.lead.id == "n3" }
        inbox.toggleRead(row)
        testScheduler.advanceUntilIdle()
        assertFalse(repository.state.value.items.first { it.id == "n3" }.unread)
        inbox.toggleArchived(row)
        testScheduler.advanceUntilIdle()
        assertTrue(repository.state.value.items.first { it.id == "n3" }.archived)
        inbox.markAllRead(repository.state.value.items)
        testScheduler.advanceUntilIdle()
        assertTrue(repository.state.value.items.none { it.unread })
    }
}
