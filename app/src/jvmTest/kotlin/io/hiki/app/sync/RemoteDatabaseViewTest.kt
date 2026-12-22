package io.hiki.app.sync

import io.hiki.app.data.HikiSession
import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.databases.DatabaseResult
import io.hiki.app.databases.StoreDatabaseBackend
import io.hiki.app.databases.startDatabaseEngine
import io.hiki.core.databases.BoardOptions
import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.StoredCode
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.ViewKind
import io.hiki.core.databases.fieldKey
import io.hiki.core.model.ChoiceId
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.SelectChoice
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.query.ViewRequest
import io.hiki.server.EmbeddedHikiServer
import io.hiki.storage.SqliteHikiStore
import io.hiki.storage.SubmitResult
import io.hiki.storage.SyncCredentials
import io.hiki.storage.SyncPhase
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.time.Duration.Companion.minutes

/**
 * An open database view follows rows changed on another device (user report 2026-11-28: a board kept an agent's
 * `status` changes out until restart). Real sessions against the in-process server: the change is pushed by the other
 * device, pulled by this one's sync, and must reach the view through [StoreDatabaseBackend.observeRows], the flow the
 * database block collects. A local-mode server subscribes each socket to its workspace itself; the hosted subscription
 * race behind the report is covered by `SyncSocketHubTest.aWorkspaceRegisteredWhileTheConnectionStartsIsStillSubscribed`.
 */
class RemoteDatabaseViewTest {
    private val temporaryRoot: File = File("build/test-tmp").apply { mkdirs() }.let { kotlin.io.path.createTempDirectory(it.toPath(), "hiki-remote-view").toFile() }
    private val servers = ArrayList<EmbeddedHikiServer>()
    private val viewScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val workItem = TypeId.generate()
    private val status = PropertyId.generate()
    private val priority = PropertyId.generate()
    private val priorityValue = PropertyId.generate()
    private val todo = SelectChoice(ChoiceId.generate(), "todo")
    private val doing = SelectChoice(ChoiceId.generate(), "doing")
    private val done = SelectChoice(ChoiceId.generate(), "done")
    private val high = SelectChoice(ChoiceId.generate(), "high")
    private val low = SelectChoice(ChoiceId.generate(), "low")
    private val host = PageId.generate()

    @AfterTest
    fun cleanUp() {
        viewScope.cancel()
        servers.forEach { it.stop(0, 500) }
        temporaryRoot.deleteRecursively()
    }

    private fun directory(name: String): File = File(temporaryRoot, name).apply { mkdirs() }

    private suspend fun CoroutineScope.openSession(clientName: String, server: EmbeddedHikiServer): HikiSession = HikiSession.open(
        store = openDesktopStore(directory(clientName)),
        localStorage = InMemoryKeyValueStorage(),
        uiScope = this,
        syncTarget = SyncTarget(server.baseUrl, SyncCredentials.Bearer(server.token)),
    )

    private suspend fun eventually(description: String, condition: suspend () -> Boolean) {
        try {
            withTimeout(2.minutes) { while (!condition()) delay(25) }
        } catch (failure: Exception) {
            throw AssertionError("Timed out waiting for: $description", failure)
        }
    }

    private suspend fun awaitSynced(session: HikiSession) = eventually("${session.store.deviceId} synced") {
        val syncStatus = session.sync.status.value
        syncStatus.lastSyncedAt != null && syncStatus.pendingOperations == 0 && syncStatus.phase == SyncPhase.Idle &&
            session.store.pendingOperationCount() == 0
    }

    private fun slot(property: PropertyId) = ValuePath.of(PathSegment.Property(property))

    private suspend fun HikiSession.write(changes: List<Change>) {
        assertIs<SubmitResult.Committed>((store as SqliteHikiStore).writer.submit(changes))
    }

    private fun itemChanges(page: PageId, title: String, statusChoice: SelectChoice, priorityChoice: SelectChoice) = listOf(
        Change.PageCreate(page, host, FractionalIndex("a1"), title),
        Change.PageAddType(page, workItem),
        Change.ValueSet(page, slot(status), PropertyValue.Select(statusChoice.id)),
        Change.ValueSet(page, slot(priority), PropertyValue.Select(priorityChoice.id)),
    )

    /** Each board column (a status) with its cards' titles per lane (a priority): `todo: high[A] low[]`. */
    private fun DatabaseResult.boardText(): String {
        val columns = groups.orEmpty()
        return columns.withIndex().joinToString(" | ") { (columnIndex, column) ->
            column.label + ": " + lanes.joinToString(" ") { lane -> lane.label + lane.cells[columnIndex].map { it.title }.sorted() }
        }
    }

    @Test
    fun remotePropertyTitleAddAndRemoveReachAnOpenBoard() = runBlocking {
        withTimeout(5.minutes) {
            val sessions = ArrayList<HikiSession>()
            try {
                val server = EmbeddedHikiServer.start(directory("server").absolutePath, port = 0).also(servers::add)
                val viewer = openSession("viewer", server).also(sessions::add)
                awaitSynced(viewer)
                val agent = openSession("agent", server).also(sessions::add)
                awaitSynced(agent)

                val first = PageId.generate()
                val second = PageId.generate()
                agent.write(
                    listOf(
                        Change.TypeCreate(workItem, "Work Item"),
                        Change.PropertyCreate(status, workItem, "status", ValueType.Select(listOf(todo, doing, done)), position = FractionalIndex("a0")),
                        Change.PropertyCreate(priority, workItem, "priority", ValueType.Select(listOf(high, low)), position = FractionalIndex("a1")),
                        // Like the reported board's type: a computed property reading the lane's select.
                        Change.PropertyCreate(priorityValue, workItem, "priority value", ValueType.Computed, position = FractionalIndex("a2")),
                        Change.PropertySetFormula(priorityValue, StoredCode("if (this.priority == \"high\") 2 else 1")),
                        Change.PageCreate(host, null, FractionalIndex("a5"), "Board host"),
                    ) + itemChanges(first, "First", todo, high) + itemChanges(second, "Second", todo, low),
                )
                awaitSynced(agent)

                // The viewer's open board: columns by status, lanes by priority.
                val viewerStore = viewer.store as SqliteHikiStore
                val backend = StoreDatabaseBackend(viewerStore, startDatabaseEngine(viewerStore, viewScope))
                val statusKey = FieldRef.Property(workItem, listOf(status)).fieldKey
                val board = ViewConfig(
                    name = "Board",
                    kind = ViewKind.Board,
                    query = StoredCode("pages(`Work Item`).group(it.priority)"),
                    board = BoardOptions(columns = statusKey),
                )
                val latest = MutableStateFlow<DatabaseResult?>(null)
                viewScope.launch { backend.observeRows(ViewRequest(null, host, board)).collect { latest.value = it } }
                suspend fun expectBoard(description: String, expected: String) = eventually("$description: $expected (was ${latest.value?.boardText()})") {
                    latest.value?.boardText() == expected
                }
                expectBoard("pulled rows", "todo: high[First] low[Second] | doing: high[] low[] | done: high[] low[]")

                // An agent sets status (MCP set_properties is a value.set like this one, pushed to the server).
                agent.write(
                    listOf(
                        Change.ValueSet(first, slot(status), PropertyValue.Select(doing.id)),
                        Change.ValueSet(second, slot(status), PropertyValue.Select(done.id)),
                    ),
                )
                expectBoard("remote status change", "todo: high[] low[] | doing: high[First] low[] | done: high[] low[Second]")

                // A remote lane change (the swimlane's select).
                agent.write(listOf(Change.ValueSet(second, slot(priority), PropertyValue.Select(high.id))))
                expectBoard("remote priority change", "todo: high[] | doing: high[First] | done: high[Second]")

                // A remote title change.
                agent.write(listOf(Change.PageRename(first, "First renamed")))
                expectBoard("remote rename", "todo: high[] | doing: high[First renamed] | done: high[Second]")

                // A row added and a row removed remotely.
                val third = PageId.generate()
                agent.write(itemChanges(third, "Third", todo, low))
                expectBoard("remote add", "todo: high[] low[Third] | doing: high[First renamed] low[] | done: high[Second] low[]")
                agent.write(listOf(Change.PageDelete(second)))
                expectBoard("remote delete", "todo: high[] low[Third] | doing: high[First renamed] low[] | done: high[] low[]")
            } finally {
                viewScope.cancel()
                sessions.forEach { it.close() }
            }
        }
    }
}
