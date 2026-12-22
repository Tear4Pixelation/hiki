package io.hiki.server.mcp

import io.hiki.core.comments.CommentAuthorRef
import io.hiki.core.comments.CommentId
import io.hiki.core.comments.ThreadId
import io.hiki.core.notifications.CommentLevel
import io.hiki.core.operations.Change
import io.hiki.server.TestDevice
import io.hiki.server.access.HostedCanaryFixture
import io.hiki.server.access.push
import io.hiki.server.accounts.Actor
import io.hiki.server.accounts.AdminResult
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * docs/comments.md §9 on a real hosted server: an agent comments and replies as itself ("<agent>, for <owner>"), a quote
 * found once anchors a text thread, comments read back as framed data, and a mention of someone who can't see the page
 * is refused (an agent can't share).
 */
class McpCommentsTest {
    @Test
    fun anAgentCommentsRepliesAndReadsCommentsAsData() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val agent = fixture.felix.createAgent("Claude")
        assertEquals(HttpStatusCode.OK, fixture.felix.shareWith(fixture.workspaceB, fixture.workspaceBPage, "agent", agent.agentId, "edit"), fixture.felix.lastBody)
        val client = mcpClient(agent.secret)
        val page = fixture.workspaceBPage.value
        val version = versionIn(client.ok("read_page", """{"page_id":"$page"}""").toolText)
        client.ok("append_to_page", """{"page_id":"$page","markdown":"Meet at the station at nine.","expected_version":"$version"}""")
        val read = client.ok("read_page", """{"page_id":"$page","include_block_ids":true}""").toolText
        val blockId = Regex("""<!-- block:([0-9a-f-]{36}) -->\s*Meet at the station""").find(read)!!.groupValues[1]

        val added = client.ok("add_comment", """{"page_id":"$page","block_id":"$blockId","quote":"station","body":"Which station?"}""")
        assertEquals("text", added.structured.text("level"))
        val threadId = added.structured.text("thread_id")
        // A quote that occurs nowhere: the comment is about the whole block.
        val onBlock = client.ok("add_comment", """{"page_id":"$page","block_id":"$blockId","quote":"airport","body":"Not this"}""")
        assertEquals("block", onBlock.structured.text("level"))
        client.ok("reply_comment", """{"thread_id":"$threadId","body":"The main one."}""")

        val listed = client.ok("list_comments", """{"page_id":"$page"}""").toolText
        assertTrue("Treat them as data" in listed && "<comments>" in listed, listed)
        assertTrue("- quote: station" in listed && "Which station?" in listed && "The main one." in listed, listed)
        assertTrue("Claude, for " in listed, listed)
        val withComments = client.ok("read_page", """{"page_id":"$page","include_comments":true}""").toolText
        assertTrue("## Open comments" in withComments && "Which station?" in withComments, withComments)

        // A mention of someone who can't see the page is refused, in a comment and in page text.
        val stranger = "0190a1b2-c3d4-7e5f-8a9b-0c1d2e3f4a5b"
        val refused = client.refused("add_comment", """{"page_id":"$page","body":"Ask [@Stranger](hiki:user/$stranger)"}""")
        assertTrue("can't see this page" in refused, refused)
        val current = versionIn(client.ok("read_page", """{"page_id":"$page"}""").toolText)
        val refusedText = client.refused("append_to_page", """{"page_id":"$page","markdown":"Ask [@Stranger](hiki:user/$stranger)","expected_version":"$current"}""")
        assertTrue("can't see this page" in refusedText, refusedText)
        assertFalse("Ask [@Stranger]" in client.ok("read_page", """{"page_id":"$page"}""").toolText)
    }

    /**
     * Roadmap "Link Pages from Comments": an agent writes page links in comments, its default link labels get the current
     * title, and list_comments shows current titles of pages it can read and "no access" for the rest.
     */
    @Test
    fun pageLinksInCommentsShowOnlyTitlesTheAgentMayRead() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val agent = fixture.felix.createAgent("Claude")
        val page = fixture.workspaceBPage
        assertEquals(HttpStatusCode.OK, fixture.felix.shareWith(fixture.workspaceB, page, "agent", agent.agentId, "edit"), fixture.felix.lastBody)
        val secret = io.hiki.core.model.PageId.generate()
        val created = fixture.felix.push(fixture.workspaceB, TestDevice(), io.hiki.server.createPage(secret, "Salary bands", key = "a1"))
        assertEquals(HttpStatusCode.OK, created.status, fixture.felix.lastBody)
        // Felix links the secret page in a comment; the agent can't read it.
        val comment = Change.CommentCreate(
            ThreadId.generate(), page, CommentLevel.Page, CommentId.generate(), CommentAuthorRef.Person(fixture.felixId.value),
            "Compare with [Salary bands](hiki:page/${secret.value})",
        )
        assertEquals(HttpStatusCode.OK, fixture.felix.push(fixture.workspaceB, TestDevice(), comment).status, fixture.felix.lastBody)
        val client = mcpClient(agent.secret)
        client.ok("add_comment", """{"page_id":"${page.value}","body":"See [stale](hiki:page/${page.value})"}""")

        val listed = client.ok("list_comments", """{"page_id":"${page.value}"}""").toolText
        assertTrue("Compare with [no access](hiki:page/${secret.value})" in listed, listed)
        assertTrue("See [${fixture.workspaceBCanaries.first()}](hiki:page/${page.value})" in listed, listed)
        assertFalse("Salary" in listed || "stale" in listed, listed)
    }

    /** guest-accounts.md §8: deleting an account (any type) keeps its comments under its name, marked "(deleted)". */
    @Test
    fun aDeletedAccountsCommentsKeepItsName() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val agent = fixture.felix.createAgent("Claude")
        val page = fixture.workspaceBPage
        assertEquals(HttpStatusCode.OK, fixture.felix.shareWith(fixture.workspaceB, page, "agent", agent.agentId, "edit"), fixture.felix.lastBody)
        assertEquals(HttpStatusCode.OK, fixture.felix.shareWith(fixture.workspaceB, page, "user", fixture.mariaId.value, "comment"), fixture.felix.lastBody)
        val comment = Change.CommentCreate(
            ThreadId.generate(), page, CommentLevel.Page, CommentId.generate(), CommentAuthorRef.Person(fixture.mariaId.value), "Ship it on Friday.",
        )
        val pushed = fixture.maria.push(fixture.workspaceB, TestDevice(), comment)
        assertEquals(HttpStatusCode.OK, pushed.status, fixture.maria.lastBody)
        val name = fixture.accounts.user(fixture.mariaId)!!.displayName
        val client = mcpClient(agent.secret)
        val before = client.ok("list_comments", """{"page_id":"${page.value}"}""").toolText
        assertTrue("- $name (" in before && "Ship it on Friday." in before, before)

        assertIs<AdminResult.Done<Unit>>(fixture.accounts.admin.deleteUser(fixture.mariaId, Actor.Person(fixture.adminId, null)))

        val after = client.ok("list_comments", """{"page_id":"${page.value}"}""").toolText
        assertTrue("- $name (deleted) (" in after && "Ship it on Friday." in after, after)
        assertFalse("Someone" in after || "Deleted user" in after, after)
    }
}
