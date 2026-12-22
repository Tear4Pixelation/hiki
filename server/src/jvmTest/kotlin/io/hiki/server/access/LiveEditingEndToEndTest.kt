package io.hiki.server.access

import io.hiki.core.model.BlockId
import io.hiki.core.operations.BlockTexts
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.sync.SyncApi
import io.hiki.server.LiveSwitchKey
import io.hiki.server.accounts.Browser
import io.hiki.server.accounts.TEST_HOST
import io.hiki.server.accounts.TEST_ORIGIN
import io.hiki.server.sync.commit
import io.hiki.server.sync.openClientStore
import io.hiki.storage.HttpSyncTransport
import io.hiki.storage.KtorSyncSocketConnector
import io.hiki.storage.SqliteHikiStore
import io.hiki.storage.SyncClient
import io.hiki.storage.SyncCredentials
import io.hiki.storage.SyncSocketHub
import io.ktor.client.HttpClient
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.request.header
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * RTC R3 end to end (docs/rtc.md §8 "End to end"): two real client stacks (`SyncClient`, `HttpSyncTransport`, one
 * `SyncSocketHub` each) on the hosted server, both on the same page. One device's typing reaches the other live
 * (latency p50/p95 printed; target < 150 ms locally); concurrent typing in one block merges; a socket dropped mid-typing
 * loses nothing (HTTP and the feed take over); the kill switch at runtime turns both devices back into R2 sync and on
 * again. In every case the devices and the server end with the same text and empty outboxes.
 */
class LiveEditingEndToEndTest {
    private fun ApplicationTestBuilder.clientOf(browser: Browser): HttpClient = createClient {
        install(WebSockets)
        install(HttpTimeout)
        defaultRequest {
            header(HttpHeaders.Host, TEST_HOST)
            header(HttpHeaders.Origin, TEST_ORIGIN)
            header("X-Forwarded-For", browser.address)
            header(HttpHeaders.Cookie, browser.cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
        }
    }

    private class Device(val sync: SyncClient, val store: SqliteHikiStore, val hub: SyncSocketHub)

    /** Types [typed] at the end of [blockId] as this device's editor does: a delta of its own ids on its local state. */
    private suspend fun SqliteHikiStore.type(blockId: BlockId, typed: String) {
        val state = BlockTexts.stateOf(stateView.block(blockId)!!)!!
        commit(Change.BlockTextDelta(blockId, state.insert(deviceId, state.length, typed)))
    }

    private suspend fun SqliteHikiStore.text(blockId: BlockId): String? = stateView.block(blockId)?.text

    @Test
    fun typingReachesTheOtherDeviceLiveMergesAndSurvivesDropsAndTheKillSwitch() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspaceId = fixture.workspaceA
        val shared = fixture.canaryWorkspace.shared
        // Maria edits `shared` through her own grant (it sits below a page members can't see).
        val granted = fixture.admin.json(
            HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/$workspaceId/access/commands",
            """{"commands":[{"kind":"setEntry","pageId":"${shared.value}","subject":{"kind":"user","id":"${fixture.mariaId.value}"},"level":"edit"}]}""",
        )
        assertEquals(HttpStatusCode.OK, granted.status, fixture.admin.lastBody)
        val directory = Files.createTempDirectory("hiki-live-e2e").toFile()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val baseUrl = "http://localhost"
            suspend fun device(browser: Browser, file: String): Device {
                val http = clientOf(browser)
                val hub = SyncSocketHub(KtorSyncSocketConnector(baseUrl, SyncCredentials.BrowserSession(), http), scope)
                val store = openClientStore(File(directory, file))
                val transport = HttpSyncTransport(baseUrl, SyncCredentials.BrowserSession(), http, workspaceId = workspaceId, socketHub = hub)
                return Device(SyncClient(store, transport, scope), store, hub)
            }
            val owner = device(fixture.admin, "owner.db")
            val maria = device(fixture.maria, "maria.db")
            val block = BlockId.generate()
            val serverService = fixture.open(workspaceId).service
            suspend fun serverText(): String? = serverService.readState { view, _ -> view.block(block)?.text }
            /** Both devices and the server hold the same text, and both outboxes are confirmed (the lazy nudge's feed). */
            suspend fun converged(): String {
                while (true) {
                    val texts = listOf(owner.store.text(block), maria.store.text(block), serverText())
                    val pending = owner.sync.status.value.pendingOperations + maria.sync.status.value.pendingOperations +
                        owner.store.pendingOperationCount() + maria.store.pendingOperationCount()
                    if (texts.distinct().size == 1 && texts[0] != null && pending == 0) return texts[0]!!
                    delay(50)
                }
            }
            withTimeout(60.seconds) {
                for (each in listOf(owner, maria)) {
                    each.sync.start()
                    each.hub.openPage(workspaceId, shared.value)
                }
                owner.sync.status.first { it.lastSyncedAt != null }
                maria.sync.status.first { it.lastSyncedAt != null }
                owner.hub.live.first { it }
                maria.hub.live.first { it }
                owner.store.commit(Change.BlockCreate(block, shared, FractionalIndex("a8"), "Live: "))
                while (maria.store.text(block) == null) delay(5)

                // Latency: one character at a time, as the editor's 100 ms batches send them.
                val latencies = ArrayList<Long>()
                var typedSoFar = maria.store.text(block)!!
                repeat(40) { i ->
                    val character = ('a' + i % 26).toString()
                    val started = TimeSource.Monotonic.markNow()
                    owner.store.type(block, character)
                    typedSoFar += character
                    while (maria.store.text(block) != typedSoFar) delay(1)
                    latencies += started.elapsedNow().inWholeMilliseconds
                    delay(30)
                }
                val sorted = latencies.sorted()
                val p50 = sorted[sorted.size / 2]
                val p95 = sorted[(sorted.size * 95 / 100).coerceAtMost(sorted.size - 1)]
                println("RTC R3 live latency over the hosted server: p50 = $p50 ms, p95 = $p95 ms (n = ${sorted.size}; target < 150 ms)")
                assertTrue(p95 < 1_000, "live typing should arrive well within a second: p50 $p50 ms, p95 $p95 ms")
                assertEquals(typedSoFar, converged())

                // Both type into the same block at once: everything merges, nothing is lost, no conflict copy.
                repeat(15) { i ->
                    owner.store.type(block, "O$i")
                    maria.store.type(block, "M$i")
                }
                val merged = converged()
                for (i in 0 until 15) assertTrue("O$i" in merged && "M$i" in merged, "both runs merged: $merged")
                assertTrue(owner.store.loadBlocks(shared).none { "Conflict" in it.text }, "no conflict copy")

                // The owner's socket drops mid-typing: the rest goes over HTTP; the feed brings it to Maria.
                repeat(5) { owner.store.type(block, "d") }
                owner.hub.dropConnection()
                repeat(5) { owner.store.type(block, "e") }
                val afterDrop = converged()
                assertTrue(afterDrop.endsWith("dddddeeeee"), afterDrop)

                // Kill switch at runtime: both devices fall back to R2 sync (still converging), then live again.
                val switch = application.attributes[LiveSwitchKey]
                owner.hub.live.first { it }
                switch.setSetting(false)
                owner.hub.live.first { !it }
                maria.hub.live.first { !it }
                owner.store.type(block, "[off]")
                assertTrue(converged().endsWith("[off]"))
                switch.setSetting(true)
                owner.hub.live.first { it }
                maria.hub.live.first { it }
                owner.store.type(block, "[on]")
                while (maria.store.text(block)?.endsWith("[on]") != true) delay(5)
                assertTrue(converged().endsWith("[on]"))
            }
            owner.sync.stop()
            maria.sync.stop()
            owner.store.close()
            maria.store.close()
        } finally {
            scope.cancel()
            directory.deleteRecursively()
        }
    }
}
