package io.hiki.server

import io.hiki.core.markdown.BlockKind
import io.hiki.core.markdown.BlockSyntax
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.operations.CONFLICT_COPY_PREFIX
import io.hiki.core.operations.Change
import io.hiki.core.operations.CoreProtocol
import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.RejectionReason
import io.hiki.core.operations.rowKey
import io.hiki.core.sync.PushResult
import io.hiki.core.sync.SyncApi
import io.hiki.core.sync.SyncErrors
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Push and the row feed over HTTP on the Ktor test host (docs/operations.md §6.2, §9, accounts.md A18). */
class SyncRoutesTest {
    @Test
    fun healthReturnsOk() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val response = testClient(server).get(SyncApi.HEALTH_PATH)
        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.contentType()?.match(ContentType.Application.Json) == true)
        assertTrue(response.bodyAsText().startsWith("""{"status":"ok""""))
    }

    @Test
    fun unknownRouteIsNotFound() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        assertEquals(HttpStatusCode.NotFound, testClient(server).get("/api/v1/unknown").status)
    }

    @Test
    fun pushedOperationsAreLoggedInOrderAndDuplicatesDetected() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        val device = TestDevice()
        val pageId = PageId.generate()
        val operations = listOf(
            device.operation(createPage(pageId, "Plan")),
            device.operation(Change.PageRename(pageId, "Plan B")),
            device.operation(createBlock(BlockId.generate(), pageId, "first")),
        )
        val pushed = client.push(*operations.toTypedArray())
        assertEquals(List(3) { PushResult.Accepted }, pushed.results)
        assertEquals(listOf(PushResult.Duplicate), client.push(operations[1]).results)
        val log = serverLog()
        assertEquals(operations, log.operations.map { it.operation })
        assertEquals(3, log.latestSequence)
    }

    @Test
    fun pushResultsCarryNoSequence() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val response = testClient(server).pushRaw(
            HikiJson.client.encodeToString(io.hiki.core.sync.PushRequest.serializer(), io.hiki.core.sync.PushRequest(listOf(TestDevice().operation(createPage())))),
        )
        assertEquals("""{"results":[{"status":"accepted"}]}""", response.bodyAsText(), "A18: no global sequence leaves the server")
    }

    @Test
    fun gapsAreOutOfOrderAndTheDeviceCanContinueAfterResending() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        val device = TestDevice()
        val pageId = PageId.generate()
        val first = device.operation(createPage(pageId))
        val second = device.operation(Change.PageRename(pageId, "two"))
        val third = device.operation(Change.PageRename(pageId, "three"))
        assertEquals(PushResult.Accepted, client.push(first).results.single())
        // The second one got lost: the third is out of order and nothing is applied.
        assertEquals(PushResult.OutOfOrder(expectedDeviceSequence = 2), client.push(third).results.single())
        // Resending from the start of the outbox works.
        assertEquals(listOf(PushResult.Duplicate, PushResult.Accepted, PushResult.Accepted), client.push(first, second, third).results)
    }

    @Test
    fun rejectionsDoNotStopTheBatchAndAreAnsweredAgainWhenResent() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        val device = TestDevice()
        val parent = PageId.generate()
        val child = PageId.generate()
        val create = device.operation(createPage(parent), createPage(child, parentId = parent))
        val cycle = device.operation(Change.PageMove(parent, child, position("a1")))
        val missing = device.operation(Change.PageRename(PageId.generate(), "nobody"))
        val rename = device.operation(Change.PageRename(child, "still fine"))
        val results = client.push(create, cycle, missing, rename).results
        assertEquals(PushResult.Accepted, results[0])
        assertEquals(RejectionReason.Cycle, assertIs<PushResult.Rejected>(results[1]).reason)
        assertEquals(RejectionReason.NotFound, assertIs<PushResult.Rejected>(results[2]).reason)
        assertEquals(PushResult.Accepted, results[3])
        // A lost response: the same operation gets the same answer, and nothing is logged twice.
        assertEquals(results[1], client.push(cycle).results.single())
        assertEquals(listOf(1L, 2L), serverLog().operations.map { it.serverSequence })
        // The device's feed settles all four and names the two rejections (A18 step 3).
        val end = client.feed(device.deviceId).end
        assertEquals(4, end.confirmedDeviceSequence)
        assertEquals(listOf(cycle.operationId, missing.operationId), end.rejected.map { it.operationId })
        assertEquals("cycle", end.rejected.first().reason)
    }

    @Test
    fun clientsCannotUseTheServersDeviceId() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        val device = TestDevice()
        val pageId = PageId.generate()
        val text = BlockId.generate()
        client.push(device.operation(createPage(pageId), createBlock(text, pageId, "a")))
        val other = TestDevice()
        client.push(other.operation(Change.BlockEditText(text, "b", baseTextVersion = 1)))
        client.push(device.operation(Change.BlockEditText(text, "c", baseTextVersion = 1)))
        val serverDevice = serverLog().operations.last().operation.deviceId
        val impostor = TestDevice(serverDevice)
        val result = client.push(impostor.operation(Change.PageRename(pageId, "mine"))).results.single()
        assertEquals(RejectionReason.Malformed, assertIs<PushResult.Rejected>(result).reason)
        assertEquals(HttpStatusCode.BadRequest, client.get(SyncApi.FEED_PATH) { header(SyncApi.DEVICE_HEADER, serverDevice.value) }.status)
    }

    @Test
    fun overwritingAnotherDevicesNewerTextCreatesAConflictCopy() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        val laptop = TestDevice()
        val phone = TestDevice()
        val pageId = PageId.generate()
        val blockId = BlockId.generate()
        val after = BlockId.generate()
        client.push(laptop.operation(createPage(pageId), createBlock(blockId, pageId, "draft"), createBlock(after, pageId, "next", "a5")))
        // Both edit on top of version 1 (row-local: the block's first confirmed write): the phone wins the race, the
        // laptop's edit overwrites it.
        assertEquals(PushResult.Accepted, client.push(phone.operation(Change.BlockEditText(blockId, "phone text", 1))).results.single())
        assertEquals(PushResult.Accepted, client.push(laptop.operation(Change.BlockEditText(blockId, "laptop text", 1))).results.single())

        val log = serverLog()
        assertEquals(4, log.latestSequence)
        val copy = assertIs<Change.BlockCreate>(log.operations.last().operation.changes.single())
        assertEquals(CONFLICT_COPY_PREFIX + "phone text", copy.text)
        assertEquals(pageId, copy.pageId)
        assertTrue(copy.position.key > "a0" && copy.position.key < "a5", "right after the overwritten block")
        // The copy reaches devices as a row of the page (A22), and the text version counts per block.
        val blocks = client.feed().rows.filterIsInstance<Block>().associateBy { it.id }
        assertEquals(copy.text, blocks.getValue(copy.blockId).text)
        assertEquals(3, blocks.getValue(blockId).textVersion, "create, phone, laptop")

        // The laptop's next edit on its own (stale) base is not a conflict: it wrote the current text itself.
        assertEquals(PushResult.Accepted, client.push(laptop.operation(Change.BlockEditText(blockId, "laptop 2", 1))).results.single())
        assertEquals(5, serverLog().latestSequence)
    }

    /** docs/rtc.md §2.3: concurrent deltas to one block merge on the server, no conflict copy, versions count per block. */
    @Test
    fun concurrentTextDeltasMergeWithoutAConflictCopy() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        val laptop = TestDevice()
        val phone = TestDevice()
        val pageId = PageId.generate()
        val blockId = BlockId.generate()
        client.push(laptop.operation(createPage(pageId), createBlock(blockId, pageId, "draft")))
        // Both type against the block as created (plain, version 1).
        val seed = io.hiki.core.text.BlockText.seed("draft", 1)
        val phoneDelta = seed.copy().insert(phone.deviceId, 0, "phone: ")
        val laptopDelta = seed.copy().insert(laptop.deviceId, 5, " (laptop)")
        assertEquals(PushResult.Accepted, client.push(phone.operation(Change.BlockTextDelta(blockId, phoneDelta))).results.single())
        assertEquals(PushResult.Accepted, client.push(laptop.operation(Change.BlockTextDelta(blockId, laptopDelta))).results.single())
        assertEquals(3, serverLog().latestSequence, "no conflict copy")
        val block = client.feed().rows.filterIsInstance<Block>().single { it.id == blockId }
        assertEquals("phone: draft (laptop)", block.text)
        assertEquals(3, block.textVersion)
        assertEquals(block.text, io.hiki.core.operations.BlockTexts.stateOf(block)?.text, "the row carries its state")
        // A delta with someone else's ids is rejected.
        val forged = io.hiki.core.operations.BlockTexts.stateOf(block)!!.insert(laptop.deviceId, 0, "x")
        assertEquals(RejectionReason.Malformed, assertIs<PushResult.Rejected>(client.push(phone.operation(Change.BlockTextDelta(blockId, forged))).results.single()).reason)
    }

    /** docs/rtc.md §2.5: text typed into a block another device deleted gets a conflict copy after it. */
    @Test
    fun typingIntoADeletedBlockCreatesAConflictCopy() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        val laptop = TestDevice()
        val phone = TestDevice()
        val pageId = PageId.generate()
        val blockId = BlockId.generate()
        client.push(laptop.operation(createPage(pageId), createBlock(blockId, pageId, "shared")))
        assertEquals(PushResult.Accepted, client.push(laptop.operation(Change.BlockDelete(blockId))).results.single())
        val typed = io.hiki.core.text.BlockText.seed("shared", 1).insert(phone.deviceId, 6, " notes typed offline")
        assertEquals(PushResult.Accepted, client.push(phone.operation(Change.BlockTextDelta(blockId, typed))).results.single())
        val copy = assertIs<Change.BlockCreate>(serverLog().operations.last().operation.changes.single())
        assertEquals(CONFLICT_COPY_PREFIX + " notes typed offline", copy.text)
        assertEquals(pageId, copy.pageId)
        val rows = client.feed().rows.filterIsInstance<Block>().associateBy { it.id }
        assertFalse(rows.getValue(copy.blockId).deleted, "the copy is live")
        assertTrue(rows.getValue(blockId).deleted)
        // Deleting what you typed into a deleted block leaves nothing to copy.
        val before = serverLog().latestSequence
        val state = io.hiki.core.operations.BlockTexts.stateOf(rows.getValue(blockId))!!
        client.push(phone.operation(Change.BlockTextDelta(blockId, state.delete(0, 6))))
        assertEquals(before + 1, serverLog().latestSequence, "a delete copies nothing")
    }

    @Test
    fun conflictCopyOfACodeBlockIsStillAClosedCodeBlock() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        val laptop = TestDevice()
        val phone = TestDevice()
        val pageId = PageId.generate()
        val blockId = BlockId.generate()
        val phoneCode = "```kotlin\nval fromPhone = 1\n```"
        client.push(laptop.operation(createPage(pageId), createBlock(blockId, pageId, "```kotlin\n```")))
        client.push(phone.operation(Change.BlockEditText(blockId, phoneCode, 1)))
        client.push(laptop.operation(Change.BlockEditText(blockId, "```kotlin\nval fromLaptop = 2\n```", 1)))

        val copies = serverLog().operations.last().operation.changes.map { assertIs<Change.BlockCreate>(it) }
        assertTrue(copies.none { it.text.contains(CONFLICT_COPY_PREFIX + "```") }, "prefix glued to the fence: $copies")
        val copy = copies.single { it.text == phoneCode }
        val syntax = BlockSyntax.of(copy.text)
        assertEquals(BlockKind.CodeBlock, syntax.kind)
        assertTrue(syntax.isClosedCodeBlock)
        val label = copies.single { it.text.startsWith(CONFLICT_COPY_PREFIX.trimEnd()) }
        assertTrue(label.position < copy.position, "the label comes right before the copy")
    }

    @Test
    fun noConflictCopyWhenNothingWouldBeLost() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        val first = TestDevice()
        val second = TestDevice()
        val pageId = PageId.generate()
        val empty = BlockId.generate()
        val same = BlockId.generate()
        client.push(first.operation(createPage(pageId), createBlock(empty, pageId, ""), createBlock(same, pageId, "x", "a1")))
        client.push(second.operation(Change.BlockEditText(same, "same", 1)))
        client.push(first.operation(Change.BlockEditText(same, "same", 1), Change.BlockEditText(empty, "new", 0)))
        assertEquals(3, serverLog().latestSequence, "equal texts are not a loss")
    }

    @Test
    fun badRequestsAreRefusedBeforeAnythingIsApplied() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        assertEquals(HttpStatusCode.BadRequest, client.pushRaw("""{"operations":[{"unexpected":true}]}""").status)
        assertEquals(HttpStatusCode.BadRequest, client.pushRaw("""{"operations":[],"extra":1}""").status, "strict decoding")
        val tooMany = HikiJson.client.encodeToString(
            io.hiki.core.sync.PushRequest.serializer(),
            io.hiki.core.sync.PushRequest(List(SyncApi.MAX_OPERATIONS_PER_PUSH + 1) { TestDevice().operation(createPage()) }),
        )
        assertEquals(HttpStatusCode.BadRequest, client.pushRaw(tooMany).status)
        assertEquals(
            HttpStatusCode.UnsupportedMediaType,
            client.pushRaw("""{"operations":[]}""") { contentType(ContentType.Text.Plain) }.status,
        )
        assertEquals(
            HttpStatusCode.Conflict,
            client.pushRaw("""{"operations":[]}""") { headers.set(CoreProtocol.OPS_VERSION_HEADER, "${CoreProtocol.OPS_VERSION + 1}") }.status,
        )
        assertEquals(HttpStatusCode.BadRequest, client.get(SyncApi.FEED_PATH).status, "a feed needs the device")
        assertEquals(HttpStatusCode.BadRequest, client.get(SyncApi.FEED_PATH) { header(SyncApi.DEVICE_HEADER, "not-a-uuid") }.status)
        assertEquals(0, serverLog().latestSequence)
    }

    @Test
    fun clientsOlderThanTheRowFeedAreToldToUpdate() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        // OPS_VERSION 13 pulled operations and snapshots: both answer 426, and its pushes are refused too.
        for (path in listOf(SyncApi.OPERATIONS_PATH + "?after=0", SyncApi.REMOVED_SNAPSHOT_PATH)) {
            val response = client.get(path)
            assertEquals(HttpStatusCode.UpgradeRequired, response.status, path)
            assertTrue(response.bodyAsText().contains(SyncErrors.UPGRADE_REQUIRED))
        }
        val oldPush = client.pushRaw("""{"operations":[]}""") { headers.set(CoreProtocol.OPS_VERSION_HEADER, "13") }
        assertEquals(HttpStatusCode.UpgradeRequired, oldPush.status)
        // OPS 20 (26.11.2.0) can't read feeds of FEED_COMPATIBLE_SINCE 21 (Block.textState): 426 on feed and push, so
        // it shows "update Hiki" instead of "Can't reach the server: feed of operations version 21" (2026-11-27).
        val ops20Feed = client.get(SyncApi.FEED_PATH) {
            headers.set(CoreProtocol.OPS_VERSION_HEADER, "20")
            header(SyncApi.DEVICE_HEADER, FEED_READER.value)
        }
        assertEquals(HttpStatusCode.UpgradeRequired, ops20Feed.status)
        assertTrue(ops20Feed.bodyAsText().contains(SyncErrors.UPGRADE_REQUIRED))
        val ops20Push = client.pushRaw("""{"operations":[]}""") { headers.set(CoreProtocol.OPS_VERSION_HEADER, "20") }
        assertEquals(HttpStatusCode.UpgradeRequired, ops20Push.status)
        val currentFeed = client.get(SyncApi.FEED_PATH) {
            headers.set(CoreProtocol.OPS_VERSION_HEADER, CoreProtocol.FEED_COMPATIBLE_SINCE.toString())
            header(SyncApi.DEVICE_HEADER, FEED_READER.value)
        }
        assertEquals(HttpStatusCode.OK, currentFeed.status)
    }

    @Test
    fun aFeedOnAnotherWorkspaceIsRefused() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val response = testClient(server).get(SyncApi.FEED_PATH) {
            header(SyncApi.DEVICE_HEADER, FEED_READER.value)
            header(SyncApi.WORKSPACE_HEADER, "another-workspace")
        }
        assertEquals(HttpStatusCode.Conflict, response.status)
        assertTrue(response.bodyAsText().contains(SyncErrors.WORKSPACE_CHANGED))
    }

    @Test
    fun unknownKindsAreRejectedPerOperation() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        val device = TestDevice()
        val known = HikiJson.client.encodeToString(io.hiki.core.operations.Operation.serializer(), device.operation(createPage()))
        val unknown = known.replace("\"page.create\"", "\"type.define\"").replace("\"deviceSequence\":1", "\"deviceSequence\":2")
            .replace(Regex("\"operationId\":\"[^\"]+\""), "\"operationId\":\"${io.hiki.core.model.OperationId.generate()}\"")
        val response = client.pushRaw("""{"operations":[$known,$unknown]}""")
        val results = HikiJson.client.decodeFromString(io.hiki.core.sync.PushResponse.serializer(), response.bodyAsText()).results
        assertEquals(PushResult.Accepted, results[0])
        assertEquals(RejectionReason.UnsupportedKind, assertIs<PushResult.Rejected>(results[1]).reason)
    }

    @Test
    fun oversizedBodyIsRejected() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val response = testClient(server).pushRaw("x".repeat(SyncApi.MAX_BODY_BYTES.toInt() + 1))
        assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
    }

    /** A18: the first feed is the whole state (`replace`), the next ones only what changed; together, the server's state. */
    @Test
    fun aFullFeedThenIncrementalFeedsGiveTheServerState() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        val device = TestDevice()
        val other = TestDevice()
        val pageId = PageId.generate()
        val child = PageId.generate()
        val blockId = BlockId.generate()
        client.push(device.operation(createPage(pageId, "Top"), createPage(child, "Child", pageId), createBlock(blockId, pageId, "one")))
        client.push(device.operation(Change.PageDelete(child)))

        val first = client.feed(device.deviceId)
        assertTrue(first.access.replace && first.access.complete)
        assertEquals(3, first.end.rowCount)
        assertEquals(2, first.end.confirmedDeviceSequence)
        val state = first.rows.associateBy { it.rowKey }.toMutableMap()
        assertTrue(state.values.filterIsInstance<Page>().single { it.id == child }.deleted, "tombstones are included")

        // Changes after it, including a conflict copy, come as rows written after the cursor.
        client.push(other.operation(Change.BlockEditText(blockId, "other", 1)))
        client.push(device.operation(Change.BlockEditText(blockId, "mine", 1), Change.PageRestore(child)))
        val second = client.feed(device.deviceId, first.cursor)
        assertFalse(second.access.replace)
        assertEquals(3, second.end.rowCount, "the block, the restored child and the conflict copy; not the untouched top page")
        for (row in second.rows) state[row.rowKey] = row
        val fresh = client.feed(DeviceId.generate())
        assertEquals(fresh.rows.associateBy { it.rowKey }, state)
        assertTrue(state.values.filterIsInstance<Block>().any { it.text == CONFLICT_COPY_PREFIX + "other" })
        assertEquals("mine", (state.values.filterIsInstance<Block>().single { it.id == blockId }).text)

        // Nothing new: an empty diff, and the cursor moves on.
        val third = client.feed(device.deviceId, second.cursor)
        assertEquals(0, third.end.rowCount)
    }

    @Test
    fun aFeedOfAnEmptyServerHasAccessAndEnd() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val feed = testClient(server).feed()
        assertEquals(2, feed.lines.size)
        assertEquals(0, feed.end.rowCount)
        assertEquals(0, feed.end.confirmedDeviceSequence)
        assertTrue(feed.cursor.isNotEmpty())
    }

    @Test
    fun aCursorOfAnotherDeviceOrATamperedOneGetsTheWholeState() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        val device = TestDevice()
        client.push(device.operation(createPage(PageId.generate())))
        val mine = client.feed(device.deviceId)
        val stolen = client.feed(DeviceId.generate(), mine.cursor)
        assertTrue(stolen.access.replace, "a cursor presented by another device counts as none")
        val tampered = mine.cursor.dropLast(2) + (if (mine.cursor.endsWith("AA")) "BB" else "AA")
        assertTrue(client.feed(device.deviceId, tampered).access.replace)
        assertEquals(1, stolen.end.rowCount)
        assertEquals(mine.cursor.length, stolen.cursor.length, "cursors have a fixed length")
        assertNotEquals(mine.cursor, stolen.cursor)
    }

    @Test
    fun aLostFeedResponseIsSentAgainWhenTheOldCursorComesBack() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        val device = TestDevice()
        val pageId = PageId.generate()
        client.push(device.operation(createPage(pageId)))
        val first = client.feed(device.deviceId)
        client.push(device.operation(createPage(PageId.generate(), key = "a1")))
        val lost = client.feed(device.deviceId, first.cursor)
        // The device never got `lost`: it asks again with the old cursor and receives the same diff.
        val again = client.feed(device.deviceId, first.cursor)
        assertEquals(lost.rows, again.rows)
        assertEquals(1, again.end.rowCount)
        // Acknowledging the newer generation and continuing works as usual.
        assertEquals(0, client.feed(device.deviceId, again.cursor).end.rowCount)
    }

    @Test
    fun syncHealthDescribesReplicasAndDevices() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        val device = TestDevice()
        client.push(device.operation(createPage(PageId.generate())))
        val feed = client.feed(device.deviceId)
        client.push(device.operation(createPage(PageId.generate(), key = "a1")))
        client.push(TestDevice().operation(Change.PageRename(PageId.generate(), "nobody")))
        val response = client.get(SYNC_HEALTH_PATH)
        assertEquals(HttpStatusCode.OK, response.status)
        val health = HikiJson.client.decodeFromString(SyncHealth.serializer(), response.bodyAsText())
        val replica = health.replicas.single()
        assertEquals(device.deviceId.value, replica.deviceId)
        assertEquals(1, replica.lagOperations, "one operation committed after its last feed")
        assertEquals(2, replica.scopeCount, "the page and its values scope (accounts.md A16, pageValues)")
        assertEquals(1, replica.lastFeedRows)
        assertEquals(2, health.devices.size)
        assertEquals(1, health.devices.single { it.deviceId != device.deviceId.value }.rejectedOperations)
        assertEquals(1, health.counters.fullFeeds)
        assertEquals(2, health.counters.operationsAccepted)
        assertEquals(1, health.counters.operationsRejected)
        assertTrue(feed.cursor.isNotEmpty())
    }
}
