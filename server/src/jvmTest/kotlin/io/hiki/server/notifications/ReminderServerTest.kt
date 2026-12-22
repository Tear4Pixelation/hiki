package io.hiki.server.notifications

import io.hiki.core.model.BlockId
import io.hiki.core.notifications.InboxApi
import io.hiki.core.notifications.InboxDelta
import io.hiki.core.notifications.NotificationKind
import io.hiki.core.operations.Change
import io.hiki.core.reminders.DateLink
import io.hiki.core.reminders.RemindersApi
import io.hiki.core.reminders.RemindersResponse
import io.hiki.server.TestDevice
import io.hiki.server.access.HostedCanaryFixture
import io.hiki.server.access.json
import io.hiki.server.access.push
import io.hiki.server.accounts.Browser
import io.hiki.server.createBlock
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Reminders end to end on a real hosted server (docs/scheduler.md §2.3, §2.5): a chip pushed in a block is scheduled
 * after the commit for its writer when the tag is theirs, fires into their Inbox (late when its time passed before the
 * sync), Done ends it, and deleting the block cancels a pending one. Another person's copy of the chip schedules nothing.
 */
class ReminderServerTest {
    private val json = Json { ignoreUnknownKeys = true }

    private suspend fun Browser.reminders(): RemindersResponse {
        assertEquals(HttpStatusCode.OK, get(RemindersApi.PATH).status, lastBody)
        return json.decodeFromString(RemindersResponse.serializer(), lastBody)
    }

    private suspend fun Browser.inbox(): InboxDelta {
        assertEquals(HttpStatusCode.OK, get(InboxApi.PATH).status, lastBody)
        return json.decodeFromString(InboxDelta.serializer(), lastBody)
    }

    private fun chip(tag: String, at: kotlin.time.Instant): String {
        val text = at.toString()
        val link = DateLink(text.substring(0, 4).toInt(), text.substring(5, 7).toInt(), text.substring(8, 10).toInt(), text.substring(11, 13).toInt(), text.substring(14, 16).toInt(), 0, "UTC", tag)
        return DateLink.markdown("${link.isoDate} ${text.substring(11, 16)}", link)
    }

    @Test
    fun aPushedChipIsScheduledFiresAndCancels() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspace = fixture.workspaceB
        val page = fixture.workspaceBPage
        val felixTag = fixture.felix.reminders().tag
        assertTrue(felixTag.length == 16)
        assertEquals(felixTag, fixture.felix.reminders().tag, "stable")
        val device = TestDevice()

        // A pending reminder an hour ahead; deleting its block cancels it.
        val pending = BlockId.generate()
        assertEquals(HttpStatusCode.OK, fixture.felix.push(workspace, device, createBlock(pending, page, "Call the venue ${chip(felixTag, fixture.accounts.clock.now() + 1.hours)}")).status, fixture.felix.lastBody)
        withTimeout(5.seconds) { while (fixture.felix.reminders().items.isEmpty()) delay(20) }
        assertEquals("upcoming", fixture.felix.reminders().items.single().state)
        assertEquals(HttpStatusCode.OK, fixture.felix.push(workspace, device, Change.BlockDelete(pending)).status, fixture.felix.lastBody)
        withTimeout(5.seconds) { while (fixture.felix.reminders().items.isNotEmpty()) delay(20) }

        // Written offline 30 minutes ago and synced now: delivered at once, late.
        val late = BlockId.generate()
        assertEquals(HttpStatusCode.OK, fixture.felix.push(workspace, device, createBlock(late, page, "Send the numbers ${chip(felixTag, fixture.accounts.clock.now() - 30.minutes)}")).status)
        withTimeout(10.seconds) { while (fixture.felix.inbox().items.none { it.kind == NotificationKind.Reminder.name }) delay(50) }
        val item = fixture.felix.inbox().items.single { it.kind == NotificationKind.Reminder.name }
        assertTrue(item.reminder!!.isLate, "$item")
        val id = item.sourceKey
        assertEquals(HttpStatusCode.OK, fixture.felix.json(HttpMethod.Post, RemindersApi.DONE_PATH, """{"id":"$id"}""").status, fixture.felix.lastBody)
        assertTrue(fixture.felix.inbox().items.single { it.kind == NotificationKind.Reminder.name }.archivedAt != null)
        assertEquals(HttpStatusCode.NotFound, fixture.maria.json(HttpMethod.Post, RemindersApi.DONE_PATH, """{"id":"$id"}""").status)
        // Review round 1: Mark as not done brings it back (fired, in the inbox); only for its recipient.
        assertEquals(HttpStatusCode.NotFound, fixture.maria.json(HttpMethod.Post, RemindersApi.UNDONE_PATH, """{"id":"$id"}""").status)
        assertEquals(HttpStatusCode.OK, fixture.felix.json(HttpMethod.Post, RemindersApi.UNDONE_PATH, """{"id":"$id"}""").status, fixture.felix.lastBody)
        assertTrue(fixture.felix.inbox().items.single { it.kind == NotificationKind.Reminder.name }.archivedAt == null)
        assertEquals("fired", fixture.felix.reminders().items.single { it.id == id }.state)

        // Maria writes Felix's chip (a copy): no reminder for anyone.
        assertEquals(HttpStatusCode.OK, fixture.felix.share(workspace, page, fixture.mariaId.value), fixture.felix.lastBody)
        val copied = BlockId.generate()
        val pushed = fixture.maria.push(workspace, TestDevice(), createBlock(copied, page, "Copy ${chip(felixTag, fixture.accounts.clock.now() + 2.hours)}"))
        assertEquals(HttpStatusCode.OK, pushed.status, fixture.maria.lastBody)
        delay(300)
        assertTrue(fixture.maria.reminders().items.isEmpty())
        assertNull(fixture.felix.reminders().items.firstOrNull { it.blockId == copied.value })
    }

    private suspend fun Browser.share(workspace: String, pageId: io.hiki.core.model.PageId, userId: String): HttpStatusCode = json(
        HttpMethod.Post, "${io.hiki.core.sync.SyncApi.WORKSPACE_PREFIX}/$workspace/access/commands",
        """{"commands":[{"kind":"setEntry","pageId":"${pageId.value}","subject":{"kind":"user","id":"$userId"},"level":"edit"}]}""",
    ).status
}
