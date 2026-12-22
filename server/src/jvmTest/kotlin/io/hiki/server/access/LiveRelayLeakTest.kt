package io.hiki.server.access

import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.BlockTexts
import io.hiki.core.operations.Change
import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.Operation
import io.hiki.core.sync.SocketServerMessage
import io.hiki.core.sync.SyncApi
import io.hiki.server.LiveSwitchKey
import io.hiki.server.TestDevice
import io.hiki.server.accounts.Browser
import io.hiki.server.accounts.browser
import io.hiki.server.createBlock
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/**
 * RTC R3's live relay on a hosted server (docs/rtc.md §4.1, §6; A29): a socket push is acknowledged like an HTTP push;
 * its operation reaches every **other** socket that has the page open and asked for live operations, through that
 * socket's device gate at the commit's snapshot; never the sender, never a socket that didn't say `hello`, never a page
 * outside a link, and it stops at once for a revoked guest, a blocked member, a removed group and a revoked link.
 */
class LiveRelayLeakTest {
    // A function: a frame is masked in place when sent, so one instance must never go to two sockets.
    private fun hello() = Frame.Text("""{"hello":{"opsVersion":${io.hiki.core.operations.CoreProtocol.OPS_VERSION},"live":true}}""")

    private fun open(workspaceId: String, pageId: PageId) = Frame.Text("""{"open":{"workspaceId":"$workspaceId","pageId":"${pageId.value}"}}""")

    private fun op(workspaceId: String, vararg operations: Operation) = Frame.Text(
        """{"op":{"workspaceId":"$workspaceId","operations":[""" +
            operations.joinToString(",") { HikiJson.client.encodeToString(Operation.serializer(), it) } + "]}}",
    )

    private suspend fun DefaultClientWebSocketSession.lives(window: kotlin.time.Duration = 400.milliseconds): List<String> =
        textsWithin(window).filter { it.startsWith("{\"live\"") }

    /** `block.textDelta` typing [typed] at the end of [blockId] as [device], against the server's current state. */
    private suspend fun HostedCanaryFixture.typing(blockId: BlockId, typed: String, device: TestDevice): Operation {
        val service = open(workspaceA).service
        val block = assertNotNull(service.readState { view, _ -> view.block(blockId) })
        val state = assertNotNull(BlockTexts.stateOf(block))
        return device.operation(Change.BlockTextDelta(blockId, state.insert(device.deviceId, state.length, typed)))
    }

    private suspend fun linkGuest(fixture: HostedCanaryFixture, pageId: PageId): Pair<Browser, String> {
        val response = fixture.admin.json(
            HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}/links",
            """{"target":{"kind":"page","id":"${pageId.value}"},"audience":"anyone","level":"view"}""",
        )
        assertEquals(HttpStatusCode.Created, response.status, fixture.admin.lastBody)
        val body = Json.parseToJsonElement(fixture.admin.lastBody).jsonObject
        val linkId = body["link"]!!.jsonObject["linkId"]!!.jsonPrimitive.content
        val token = body["url"]!!.jsonPrimitive.content.substringAfterLast("/s/")
        val visitor = fixture.builder.browser("198.51.100.9")
        assertEquals(HttpStatusCode.SeeOther, visitor.get("/s/$token").status, visitor.lastBody)
        return visitor to linkId
    }

    @Test
    fun liveOperationsReachOnlyOtherViewersThatMayViewThePageNow() = testApplication {
        val builder = this
        val fixture = HostedCanaryFixture.build(this)
        val workspaceId = fixture.workspaceA
        val shared = fixture.canaryWorkspace.shared
        val hidden = fixture.canaryWorkspace.hidden
        val ownerDevice = TestDevice()
        val sharedBlock = BlockId.generate()
        val hiddenBlock = BlockId.generate()
        assertEquals(HttpStatusCode.OK, fixture.admin.push(workspaceId, ownerDevice, createBlock(sharedBlock, shared, "Live ", key = "a8")).status, fixture.admin.lastBody)
        assertEquals(HttpStatusCode.OK, fixture.admin.push(workspaceId, ownerDevice, createBlock(hiddenBlock, hidden, "Secret ", key = "a8")).status, fixture.admin.lastBody)
        // `shared` sits below a page members can't see: Maria gets her own grant on it.
        assertEquals(HttpStatusCode.OK, fixture.admin.shareWith(workspaceId, shared, "user", fixture.mariaId.value, "view"), fixture.admin.lastBody)
        val (visitor, linkId) = linkGuest(fixture, shared)
        // Felix sees `shared` through the organization's group only (M8.7): removing the group's entry stops his relay.
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Post, "/api/v1/groups/${fixture.orgGroupId}/members", """{"username":"felix"}""").status, fixture.admin.lastBody)
        assertEquals(HttpStatusCode.OK, fixture.admin.shareWith(workspaceId, shared, "group", fixture.orgGroupId, "view"), fixture.admin.lastBody)

        socketAs(fixture.admin) {
            val owner = this
            builder.socketAs(fixture.maria) {
                val maria = this
                builder.socketAs(fixture.maria) {
                    val mariaWithoutHello = this
                    builder.socketAs(fixture.gina) {
                        val gina = this
                        builder.socketAs(visitor) {
                            val guest = this
                            builder.socketAs(fixture.felix) {
                                val felix = this
                                for (socket in listOf(owner, maria, gina, guest, felix)) {
                                    socket.send(hello())
                                    socket.send(open(workspaceId, shared))
                                }
                                mariaWithoutHello.send(open(workspaceId, shared))
                                // Others try the hidden page: it reads as missing for the guests.
                                gina.send(open(workspaceId, hidden))
                                guest.send(open(workspaceId, hidden))
                                assertTrue(owner.textsWithin(500.milliseconds).any { it == """{"hello":{"live":true}}""" })
                                for (socket in listOf(maria, mariaWithoutHello, gina, guest, felix)) socket.textsWithin(300.milliseconds)

                                // A socket push: acknowledged like an HTTP push, relayed to the other live viewers only.
                                owner.send(op(workspaceId, fixture.typing(sharedBlock, "one", ownerDevice)))
                                val ack = owner.textsWithin(500.milliseconds)
                                assertTrue(ack.any { it.startsWith("{\"ack\"") && "\"accepted\"" in it }, "$ack")
                                assertTrue(ack.none { it.startsWith("{\"live\"") }, "never back to the sender: $ack")
                                for ((name, socket) in listOf("maria" to maria, "gina" to gina, "guest" to guest, "felix" to felix)) {
                                    val received = socket.lives()
                                    assertEquals(1, received.size, "$name: $received")
                                    val live = Json.decodeFromString(SocketServerMessage.serializer(), received.single()).live!!
                                    assertEquals(shared.value, live.pageId)
                                }
                                assertEquals(emptyList(), mariaWithoutHello.lives(), "no hello, no live operations")

                                // Typing on the hidden page reaches nobody who can't view it (no one here has it open).
                                owner.send(op(workspaceId, fixture.typing(hiddenBlock, "two", ownerDevice)))
                                assertTrue(owner.textsWithin(400.milliseconds).any { it.startsWith("{\"ack\"") })
                                for (socket in listOf(gina, guest, felix, maria)) {
                                    val texts = socket.textsWithin(300.milliseconds)
                                    assertTrue(texts.none { it.startsWith("{\"live\"") || "Secret" in it }, "$texts")
                                }

                                // Revocation mid-typing: Gina's grant goes; the next keystroke doesn't reach her.
                                assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Delete, pageAccessPath(workspaceId, shared, fixture.ginaId)).status, fixture.admin.lastBody)
                                // A blocked member, and a removed group's entry.
                                assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Put, "${SyncApi.WORKSPACE_PREFIX}/$workspaceId/blocks/${fixture.mariaId.value}", "{}").status, fixture.admin.lastBody)
                                assertEquals(HttpStatusCode.OK, fixture.admin.shareWith(workspaceId, shared, "group", fixture.orgGroupId, null), fixture.admin.lastBody)
                                owner.send(op(workspaceId, fixture.typing(sharedBlock, "three", ownerDevice)))
                                assertTrue(owner.textsWithin(400.milliseconds).any { it.startsWith("{\"ack\"") })
                                assertEquals(emptyList(), gina.lives(), "revoked")
                                assertEquals(emptyList(), maria.lives(), "blocked")
                                assertEquals(emptyList(), felix.lives(), "group removed")
                                assertEquals(1, guest.lives().size, "the link still works")

                                // The link is revoked: the guest's socket closes before any further keystroke reaches it.
                                assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Delete, "${SyncApi.WORKSPACE_PREFIX}/$workspaceId/links/$linkId").status, fixture.admin.lastBody)
                                guest.textsWithin(300.milliseconds)
                                owner.send(op(workspaceId, fixture.typing(sharedBlock, "four", ownerDevice)))
                                owner.textsWithin(300.milliseconds)
                                assertEquals(emptyList(), guest.lives(), "link revoked")

                                // Nothing any of them received names a canary they may not see.
                                val ginaMaySee = fixture.oracleFor(fixture.ginaId)
                                assertEquals(emptyList(), fixture.leaks(gina.textsWithin(100.milliseconds).joinToString("\n"), ginaMaySee))
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Block moves (docs/rtc-r5.md §5.1, §7): an Enter as `block.split` reaches only other OPS-25 live viewers that may
     * view the page; an OPS-24 app's socket gets no move (a nudge instead); a split on a page someone can't view never
     * reaches them, nor its text.
     */
    @Test
    fun liveSplitsReachOnlyViewersThatMayViewThePageAndKnowTheKind() = testApplication {
        val builder = this
        val fixture = HostedCanaryFixture.build(this)
        val workspaceId = fixture.workspaceA
        val shared = fixture.canaryWorkspace.shared
        val hidden = fixture.canaryWorkspace.hidden
        val ownerDevice = TestDevice()
        assertEquals(HttpStatusCode.OK, fixture.admin.shareWith(workspaceId, shared, "user", fixture.mariaId.value, "view"), fixture.admin.lastBody)
        val sharedBlock = BlockId.generate()
        val hiddenBlock = BlockId.generate()
        val service = fixture.open(workspaceId).service
        suspend fun split(blockId: BlockId, at: Int): Operation {
            val state = assertNotNull(io.hiki.core.operations.BlockTexts.stateOf(assertNotNull(service.readState { view, _ -> view.block(blockId) })))
            return ownerDevice.operation(Change.BlockSplit(blockId, BlockId.generate(), io.hiki.core.ordering.FractionalIndex("a9"), state.idAt(at).toString()))
        }
        socketAs(fixture.admin) {
            val owner = this
            builder.socketAs(fixture.maria) {
                val maria = this
                builder.socketAs(fixture.maria) {
                    val olderApp = this
                    builder.socketAs(fixture.gina) {
                        val gina = this
                        for (socket in listOf(owner, maria)) {
                            socket.send(hello())
                            socket.send(open(workspaceId, shared))
                        }
                        gina.send(hello())
                        gina.send(open(workspaceId, hidden))
                        // An OPS-24 app: live, but before block moves.
                        olderApp.send(Frame.Text("""{"hello":{"opsVersion":${io.hiki.core.operations.CoreProtocol.MOVES_OPS_VERSION - 1},"live":true}}"""))
                        olderApp.send(open(workspaceId, shared))
                        owner.send(op(workspaceId, ownerDevice.operation(createBlock(sharedBlock, shared, "Shared words", key = "a8"))))
                        owner.send(op(workspaceId, ownerDevice.operation(createBlock(hiddenBlock, hidden, "SECRET-TAIL words", key = "a8"))))
                        for (socket in listOf(owner, maria, olderApp, gina)) socket.textsWithin(600.milliseconds)

                        owner.send(op(workspaceId, split(sharedBlock, 5)))
                        assertTrue(owner.textsWithin(500.milliseconds).any { it.startsWith("{\"ack\"") && "\"accepted\"" in it })
                        val received = maria.lives()
                        assertEquals(1, received.size, "$received")
                        assertIs<Change.BlockSplit>(Json.decodeFromString(SocketServerMessage.serializer(), received.single()).live!!.operation.changes.single())
                        val older = olderApp.textsWithin(500.milliseconds)
                        assertTrue(older.none { it.startsWith("{\"live\"") || "block.split" in it }, "an older app gets no move: $older")

                        // A split on the hidden page: nobody without access gets it.
                        owner.send(op(workspaceId, split(hiddenBlock, 10)))
                        assertTrue(owner.textsWithin(400.milliseconds).any { it.startsWith("{\"ack\"") })
                        for (socket in listOf(maria, olderApp, gina)) {
                            val texts = socket.textsWithin(300.milliseconds)
                            assertTrue(texts.none { it.startsWith("{\"live\"") || "SECRET-TAIL" in it }, "$texts")
                        }
                        assertEquals(emptyList(), fixture.leaks(gina.textsWithin(100.milliseconds).joinToString("\n"), fixture.oracleFor(fixture.ginaId)))
                    }
                }
            }
        }
    }

    /** `page.titleDelta` typing [typed] at the end of [pageId]'s title as [device] (docs/rtc-r5.md §6). */
    private suspend fun HostedCanaryFixture.titleTyping(pageId: PageId, typed: String, device: TestDevice): Operation {
        val page = assertNotNull(open(workspaceA).service.readState { view, _ -> view.page(pageId) })
        val state = assertNotNull(io.hiki.core.operations.PageTitles.stateOf(page))
        return device.operation(Change.PageTitleDelta(pageId, state.insert(device.deviceId, state.length, typed)))
    }

    /**
     * Live titles (docs/rtc-r5.md §6, §7): title typing reaches only other OPS-24 live viewers that may view the page now;
     * a viewer without access to the page never gets it (nor its title), an older app's socket gets a nudge instead,
     * and a revocation mid-typing stops it at once.
     */
    @Test
    fun liveTitleTypingReachesOnlyViewersThatMayViewThePageAndKnowTheKind() = testApplication {
        val builder = this
        val fixture = HostedCanaryFixture.build(this)
        val workspaceId = fixture.workspaceA
        val shared = fixture.canaryWorkspace.shared
        val hidden = fixture.canaryWorkspace.hidden
        val ownerDevice = TestDevice()
        assertEquals(HttpStatusCode.OK, fixture.admin.shareWith(workspaceId, shared, "user", fixture.mariaId.value, "view"), fixture.admin.lastBody)
        socketAs(fixture.admin) {
            val owner = this
            builder.socketAs(fixture.maria) {
                val maria = this
                builder.socketAs(fixture.maria) {
                    val olderApp = this
                    builder.socketAs(fixture.gina) {
                        val gina = this
                        for (socket in listOf(owner, maria, gina)) {
                            socket.send(hello())
                            socket.send(open(workspaceId, shared))
                        }
                        // An OPS-23 app: live, but before live titles.
                        olderApp.send(Frame.Text("""{"hello":{"opsVersion":${io.hiki.core.operations.CoreProtocol.LIVE_TITLES_OPS_VERSION - 1},"live":true}}"""))
                        olderApp.send(open(workspaceId, shared))
                        gina.send(open(workspaceId, hidden))
                        for (socket in listOf(owner, maria, olderApp, gina)) socket.textsWithin(400.milliseconds)

                        owner.send(op(workspaceId, fixture.titleTyping(shared, " (live)", ownerDevice)))
                        val ack = owner.textsWithin(500.milliseconds)
                        assertTrue(ack.any { it.startsWith("{\"ack\"") && "\"accepted\"" in it }, "$ack")
                        assertTrue(ack.none { it.startsWith("{\"live\"") }, "never back to the sender: $ack")
                        for ((name, socket) in listOf("maria" to maria, "gina" to gina)) {
                            val received = socket.lives()
                            assertEquals(1, received.size, "$name: $received")
                            val live = Json.decodeFromString(SocketServerMessage.serializer(), received.single()).live!!
                            assertEquals(shared.value, live.pageId)
                            assertIs<Change.PageTitleDelta>(live.operation.changes.single())
                        }
                        val older = olderApp.textsWithin(500.milliseconds)
                        assertTrue(older.none { it.startsWith("{\"live\"") || "page.titleDelta" in it }, "an older app gets no title delta: $older")

                        // The hidden page's title: nobody without access gets it, live or otherwise.
                        owner.send(op(workspaceId, fixture.titleTyping(hidden, " SECRET-TITLE", ownerDevice)))
                        assertTrue(owner.textsWithin(400.milliseconds).any { it.startsWith("{\"ack\"") })
                        for (socket in listOf(maria, gina, olderApp)) {
                            val texts = socket.textsWithin(300.milliseconds)
                            assertTrue(texts.none { it.startsWith("{\"live\"") || "SECRET-TITLE" in it }, "$texts")
                        }

                        // Revocation mid-typing: Gina's grant goes; the next title keystroke doesn't reach her.
                        assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Delete, pageAccessPath(workspaceId, shared, fixture.ginaId)).status, fixture.admin.lastBody)
                        owner.send(op(workspaceId, fixture.titleTyping(shared, "!", ownerDevice)))
                        assertTrue(owner.textsWithin(400.milliseconds).any { it.startsWith("{\"ack\"") })
                        assertEquals(emptyList(), gina.lives(), "revoked")
                        assertEquals(1, maria.lives().size, "Maria may still view it")
                        assertEquals(emptyList(), fixture.leaks(gina.textsWithin(100.milliseconds).joinToString("\n"), fixture.oracleFor(fixture.ginaId)))
                    }
                }
            }
        }
    }

    @Test
    fun theKillSwitchStopsTheRelayAtRuntimeAndCommitsGotLiveNudgeLazily() = testApplication {
        val builder = this
        val fixture = HostedCanaryFixture.build(this)
        val workspaceId = fixture.workspaceA
        val shared = fixture.canaryWorkspace.shared
        val ownerDevice = TestDevice()
        val block = BlockId.generate()
        assertEquals(HttpStatusCode.OK, fixture.admin.push(workspaceId, ownerDevice, createBlock(block, shared, "Switch ", key = "a9")).status, fixture.admin.lastBody)
        assertEquals(HttpStatusCode.OK, fixture.admin.shareWith(workspaceId, shared, "user", fixture.mariaId.value, "view"), fixture.admin.lastBody)
        val switch = application.attributes[LiveSwitchKey]
        socketAs(fixture.admin) {
            val owner = this
            builder.socketAs(fixture.maria) {
                val maria = this
                for (socket in listOf(owner, maria)) {
                    socket.send(hello())
                    socket.send(Frame.Text("""{"subscribe":{"workspaces":["$workspaceId"]}}"""))
                    socket.send(open(workspaceId, shared))
                }
                owner.textsWithin(500.milliseconds)
                val mariaSetup = maria.textsWithin(500.milliseconds)

                // Live: Maria gets the operation, and no immediate feed nudge for it, but a lazy one after the quiet time.
                owner.send(op(workspaceId, fixture.typing(block, "a", ownerDevice)))
                val first = maria.textsWithin(1_000.milliseconds)
                assertEquals(1, first.count { it.startsWith("{\"live\"") }, "$mariaSetup $first")
                assertTrue(first.none { it.startsWith("{\"feed\"") }, "no immediate nudge: $first")
                val later = maria.textsWithin(2_500.milliseconds)
                assertTrue(later.any { it.startsWith("{\"feed\"") }, "the lazy nudge: $later")
                owner.textsWithin(100.milliseconds)

                // Off at runtime: live sockets hear it; socket pushes still work as pushes, nothing is relayed, nudges are immediate.
                switch.setSetting(false)
                assertTrue(maria.textsWithin(500.milliseconds).any { it == """{"liveOff":{}}""" })
                owner.textsWithin(200.milliseconds)
                owner.send(op(workspaceId, fixture.typing(block, "b", ownerDevice)))
                assertTrue(owner.textsWithin(500.milliseconds).any { it.startsWith("{\"ack\"") && "\"accepted\"" in it })
                val whileOff = maria.textsWithin(800.milliseconds)
                assertTrue(whileOff.none { it.startsWith("{\"live\"") }, "$whileOff")
                assertTrue(whileOff.any { it.startsWith("{\"feed\"") }, "an immediate nudge instead: $whileOff")

                // Back on: sockets that asked for live hear it and get operations again.
                switch.setSetting(true)
                assertTrue(maria.textsWithin(500.milliseconds).any { it == """{"hello":{"live":true}}""" })
                owner.textsWithin(200.milliseconds)
                owner.send(op(workspaceId, fixture.typing(block, "c", ownerDevice)))
                assertEquals(1, maria.lives(600.milliseconds).size)
            }
        }
    }

    @Test
    fun tooManyOperationMessagesCloseTheSocketAndControlMessagesKeepTheirBudget() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspaceId = fixture.workspaceA
        socketAs(fixture.admin) {
            send(hello())
            send(open(fixture.workspaceA, fixture.canaryWorkspace.shared))
            textsWithin(300.milliseconds)
            // 25 empty op messages in a burst: within their own budget (30 a second), beyond the control budget (20/10 s).
            repeat(25) { send(Frame.Text("""{"op":{"workspaceId":"$workspaceId","operations":[]}}""")) }
            val acks = textsWithin(1_000.milliseconds).filter { it.startsWith("{\"ack\"") }
            assertEquals(25, acks.size)
            // Beyond 30 a second the socket closes.
            repeat(40) { runCatching { send(Frame.Text("""{"op":{"workspaceId":"$workspaceId","operations":[]}}""")) } }
            textsWithin(1_500.milliseconds)
            assertTrue(closeReason.await() != null, "closed")
        }
    }

    private suspend fun Browser.shareWith(workspace: String, pageId: PageId, kind: String, id: String, level: String?): HttpStatusCode {
        val levelJson = if (level == null) "null" else "\"$level\""
        return json(
            HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/$workspace/access/commands",
            """{"commands":[{"kind":"setEntry","pageId":"${pageId.value}","subject":{"kind":"$kind","id":"$id"},"level":$levelJson}]}""",
        ).status
    }
}
