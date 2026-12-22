package io.hiki.server

import io.hiki.core.model.DeviceId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.operations.CoreProtocol
import io.hiki.core.operations.PageTitles
import io.hiki.core.sync.PushResult
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Live titles on the server (docs/rtc-r5.md §6, §7): title deltas and renames merge in the log's order; older apps keep
 * syncing (feedCompatibleSince stays 21) and an app updated to live titles gets the whole state again once.
 */
class LiveTitleSyncTest {
    private val pageId = PageId.generate()

    @Test
    fun titleTypingAndARenameMergeAndTheFeedCarriesTheTitleState() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        val typist = TestDevice()
        val renamer = TestDevice()
        client.push(typist.operation(createPage(pageId, title = "Plan")))
        val created = client.feed().rows.filterIsInstance<io.hiki.core.model.Page>().single { it.id == pageId }
        assertEquals(1L, created.titleVersion, "a confirmed create is at title version 1")
        // The typist's delta is made on the plain title; a rename (an old app, MCP, the sidebar) lands first.
        val typed = PageTitles.stateOf(created)!!.insert(typist.deviceId, 4, "s")
        assertEquals(listOf<PushResult>(PushResult.Accepted), client.push(renamer.operation(Change.PageRename(pageId, "My Plan"))).results)
        assertEquals(listOf<PushResult>(PushResult.Accepted), client.push(typist.operation(Change.PageTitleDelta(pageId, typed))).results)
        val page = client.feed().rows.filterIsInstance<io.hiki.core.model.Page>().single { it.id == pageId }
        assertEquals("My Plans", page.title)
        assertEquals(3L, page.titleVersion)
        assertEquals("My Plans", PageTitles.stateOf(page)?.text, "the row's state materializes to its title")
        assertEquals(CoreProtocol.FEED_COMPATIBLE_SINCE, client.feed().access.feedCompatibleSince)
    }

    @Test
    fun anOlderAppKeepsSyncingAndAnUpdateStartsOver() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        val device = TestDevice()
        client.push(device.operation(createPage(pageId, title = "Plan")))
        val service = application.attributes[SyncServiceKey]
        val reader = DeviceId.generate()
        suspend fun feed(cursor: String?, ops: Int): TestFeed {
            val bytes = ArrayList<ByteArray>()
            service.streamFeed(FeedRequest(cursor, reader, opsVersion = ops)) { bytes += it }
            return parseFeed(bytes.joinToString("") { it.decodeToString() })
        }
        val older = CoreProtocol.LIVE_TITLES_OPS_VERSION - 1
        // An OPS-23 app: a feed it accepts, incrementally.
        val first = feed(null, ops = older)
        assertTrue(first.access.requiredOpsVersion <= older)
        val state = PageTitles.stateOf(first.rows.filterIsInstance<io.hiki.core.model.Page>().single { it.id == pageId })!!
        client.push(device.operation(Change.PageTitleDelta(pageId, state.insert(device.deviceId, 4, " B"))))
        val next = feed(first.cursor, ops = older)
        assertTrue(!next.access.replace)
        assertEquals("Plan B", next.rows.filterIsInstance<io.hiki.core.model.Page>().single { it.id == pageId }.title, "the title as text, which it reads")
        // The same device after an update presents that cursor: it gets the whole state again, title states included.
        val upgraded = feed(next.cursor, ops = CoreProtocol.OPS_VERSION)
        assertTrue(upgraded.access.replace)
        assertNotNull(upgraded.rows.filterIsInstance<io.hiki.core.model.Page>().single { it.id == pageId }.titleState)
        // And from then on it continues incrementally; an older cursor of a current app is never replaced again.
        assertTrue(!feed(upgraded.cursor, ops = CoreProtocol.OPS_VERSION).access.replace)
        assertNull(feed(upgraded.cursor, ops = CoreProtocol.OPS_VERSION).rows.firstOrNull())
    }
}
