package io.hiki.app.sync

import io.hiki.app.data.HikiSession
import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.data.toCore
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.properties.TypeRegistry
import io.hiki.core.properties.planRetype
import io.hiki.server.EmbeddedHikiServer
import io.hiki.storage.HttpSyncTransport
import io.hiki.storage.SqliteHikiStore
import io.hiki.storage.SubmitResult
import io.hiki.storage.SyncCredentials
import io.hiki.storage.SyncPhase
import io.hiki.storage.SyncTransport
import io.hiki.storage.openDesktopStore
import io.hiki.core.sync.PushResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.milliseconds

/**
 * A real "subproperty added under a property another device changed away from Group" rejection (VISION §3): two
 * devices on the embedded server. [first] (the one under test) has Book with `ka` (Group: `num`) and the page Dune; it
 * adds `office` to `ka` while its sync is held back, meanwhile [second] changes `ka` to Text (and, with
 * `valueMeanwhile`, gives Dune the value `K-17`); then [first] pushes and the server refuses its subproperty.
 */
class RejectedSubpropertyScenario : AutoCloseable {
    companion object {
        /** Hang guard only: every wait polls and returns as soon as its condition holds (real server, real threads). */
        const val WAIT_MILLIS: Long = 60_000
    }

    private val root: File = Files.createTempDirectory("hiki-subproperty-conflict").toFile()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var server: EmbeddedHikiServer? = null
    private val sessions = ArrayList<HikiSession>()

    /** Whether [first] may reach the server. */
    private val gate = MutableStateFlow(true)

    lateinit var first: HikiSession
    lateinit var second: HikiSession
    private var dunePageId: PageId? = null
    val dune: PageId get() = dunePageId!!

    val book: TypeId = TypeId.generate()
    val ka: PropertyId = PropertyId.generate()
    val num: PropertyId = PropertyId.generate()
    val office: PropertyId = PropertyId.generate()

    private fun directory(name: String): File = File(root, name).apply { mkdirs() }

    fun open(valueMeanwhile: Boolean): RejectedSubpropertyScenario = runBlocking {
        withTimeout(WAIT_MILLIS * 2) {
            val started = EmbeddedHikiServer.start(directory("server").absolutePath, port = 0).also { server = it }
            val target = SyncTarget(started.baseUrl, SyncCredentials.Bearer(started.token))
            val gated = GatedTransport(HttpSyncTransport(target.baseUrl, target.credentials), gate)
            first = HikiSession.open(openDesktopStore(directory("first")), InMemoryKeyValueStorage(), scope, target, gated).also(sessions::add)
            awaitSynced(first)
            second = HikiSession.open(openDesktopStore(directory("second")), InMemoryKeyValueStorage(), scope, target).also(sessions::add)
            awaitSynced(second)

            dunePageId = first.pageTree.createPage(null, null, "Dune")!!.toCore()
            val start = FractionalIndex.between(null, null)
            submit(
                first,
                listOf(
                    Change.TypeCreate(book, "Book"),
                    Change.PropertyCreate(ka, book, "ka", ValueType.Group, position = start),
                    Change.PropertyCreateChild(num, ka, "num", ValueType.Text, position = start),
                    Change.PageAddType(dune, book),
                ),
            )
            awaitSynced(first)
            awaitStore(second) { registry -> registry.property(num) != null }

            // Offline on the first device: “office” added to “ka” (one step of its undo history, as in the app).
            gate.value = false
            val added = first.pageTree.submitWorkspaceChanges(
                listOf(Change.PropertyCreateChild(office, ka, "office", ValueType.Text, position = FractionalIndex.between(start, null))),
            )
            assertIs<SubmitResult.Committed>(added)

            // Meanwhile on the second: “ka” becomes Text (and Dune gets a value for it).
            submit(second, planRetype(sqlite(second).stateView, ka, ValueType.Text).changes)
            if (valueMeanwhile) {
                val textKa = registry(second).property(ka)!!
                submit(second, listOf(Change.ValueSet(dune, ValuePath.of(textKa.slotSegment), PropertyValue.Text("K-17"))))
            }
            awaitSynced(second)

            gate.value = true
            first.sync.syncNow()
            eventually { first.sync.subpropertyConflicts.value.isNotEmpty() }
            this@RejectedSubpropertyScenario
        }
    }

    fun sqlite(session: HikiSession): SqliteHikiStore = session.store as SqliteHikiStore

    fun registry(session: HikiSession): TypeRegistry = runBlocking {
        sqlite(session).awaitIdle()
        sqlite(session).loadTypeRegistry()
    }

    /** Waits until [session]'s registry satisfies [condition]. */
    fun awaitStore(session: HikiSession, condition: (TypeRegistry) -> Boolean) = runBlocking {
        withTimeout(WAIT_MILLIS) { eventually { condition(registry(session)) } }
    }

    /** Waits until Dune holds [text] as the value of [property] (anywhere below the page). */
    fun awaitValue(session: HikiSession, property: PropertyDefinition, text: String) = runBlocking {
        withTimeout(WAIT_MILLIS) {
            eventually {
                sqlite(session).loadAllValues().any {
                    !it.deleted && it.pageId == dune && it.path.last == property.slotSegment && it.value == PropertyValue.Text(text)
                }
            }
        }
    }

    private suspend fun submit(session: HikiSession, changes: List<Change>) {
        assertIs<SubmitResult.Committed>(sqlite(session).writer.submit(changes))
    }

    private suspend fun awaitSynced(session: HikiSession) = eventually {
        val status = session.sync.status.value
        status.lastSyncedAt != null && status.pendingOperations == 0 && status.phase == SyncPhase.Idle &&
            session.store.pendingOperationCount() == 0
    }

    private suspend fun eventually(condition: suspend () -> Boolean) {
        withTimeout(WAIT_MILLIS) { while (!condition()) delay(25.milliseconds) }
    }

    override fun close() {
        runBlocking { sessions.forEach { it.close() } }
        server?.stop(0, 500)
        scope.cancel()
        root.deleteRecursively()
    }

    /** Lets [first] reach the server only while [open] is true. */
    private class GatedTransport(private val delegate: SyncTransport, private val open: MutableStateFlow<Boolean>) : SyncTransport {
        override suspend fun push(operationJsons: List<String>, expectedWorkspaceId: String?): List<PushResult> {
            open.first { it }
            return delegate.push(operationJsons, expectedWorkspaceId)
        }

        override suspend fun feed(
            cursor: String?,
            deviceId: io.hiki.core.model.DeviceId,
            expectedWorkspaceId: String?,
            consume: suspend (io.hiki.core.sync.FeedLine) -> Unit,
        ) {
            open.first { it }
            delegate.feed(cursor, deviceId, expectedWorkspaceId, consume)
        }

        override fun notifications(): Flow<Unit> = delegate.notifications()
    }
}
