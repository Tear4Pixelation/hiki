package io.hiki.server.notifications

import io.hiki.core.comments.CommentAuthorRef
import io.hiki.core.comments.CommentId
import io.hiki.core.comments.ThreadId
import io.hiki.core.model.PageId
import io.hiki.core.notifications.CommentLevel
import io.hiki.core.notifications.InboxApi
import io.hiki.core.notifications.InboxDelta
import io.hiki.core.notifications.NotificationKind
import io.hiki.core.operations.Change
import io.hiki.core.sync.SyncApi
import io.hiki.server.TestDevice
import io.hiki.server.access.HostedCanaryFixture
import io.hiki.server.access.json
import io.hiki.server.access.push
import io.hiki.server.createPage
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * Roadmap "Link Pages from Comments": a comment's page links reach the Inbox titled for each reader, the current title
 * of a page they can see and no text at all (shown as "No access") for one they can't; the stored excerpt keeps no title.
 */
class CommentPageLinksInboxTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun excerptLinksCarryOnlyTitlesTheReaderMaySee() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspace = fixture.workspaceB
        val shared = fixture.workspaceBPage
        val secret = PageId.generate()
        val created = fixture.felix.push(workspace, TestDevice(), createPage(secret, "Salary bands", key = "a1"))
        assertEquals(HttpStatusCode.OK, created.status, fixture.felix.lastBody)
        val granted = fixture.felix.json(
            HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/$workspace/access/commands",
            """{"commands":[{"kind":"setEntry","pageId":"${shared.value}","subject":{"kind":"user","id":"${fixture.mariaId.value}"},"level":"comment"}]}""",
        )
        assertEquals(HttpStatusCode.OK, granted.status, fixture.felix.lastBody)

        val body = "[@Maria](hiki:user/${fixture.mariaId.value}) compare [Old title](hiki:page/${shared.value}) with [Salary bands](hiki:page/${secret.value})"
        val comment = Change.CommentCreate(ThreadId.generate(), shared, CommentLevel.Page, CommentId.generate(), CommentAuthorRef.Person(fixture.felixId.value), body)
        assertEquals(HttpStatusCode.OK, fixture.felix.push(workspace, TestDevice(), comment).status, fixture.felix.lastBody)

        // Comment notifications are planned after the commit: wait for the item.
        var item: io.hiki.core.notifications.InboxWireItem? = null
        for (attempt in 0 until 50) {
            assertEquals(HttpStatusCode.OK, fixture.maria.get(InboxApi.PATH + "?since=0").status, fixture.maria.lastBody)
            item = json.decodeFromString(InboxDelta.serializer(), fixture.maria.lastBody).items.firstOrNull { it.kind == NotificationKind.MentionInComment.name }
            if (item != null) break
            kotlinx.coroutines.delay(100)
        }
        item!!
        assertEquals(
            "@Maria compare [${fixture.workspaceBCanaries.first()}](hiki:page/${shared.value}) with [](hiki:page/${secret.value})",
            item.excerpt,
        )
        assertFalse("Salary" in fixture.maria.lastBody, fixture.maria.lastBody)
    }
}
