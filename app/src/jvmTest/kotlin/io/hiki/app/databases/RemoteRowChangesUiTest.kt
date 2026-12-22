package io.hiki.app.databases

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.filter
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.PageEditor
import io.hiki.app.theme.HikiTheme
import io.hiki.core.model.DeviceId
import io.hiki.core.model.OperationId
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.ValuePath
import io.hiki.core.operations.ApplyContext
import io.hiki.core.operations.ApplyResult
import io.hiki.core.operations.Change
import io.hiki.core.operations.Operation
import io.hiki.core.operations.applyOperation
import io.hiki.core.ordering.FractionalIndex
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.time.Instant

/**
 * An open board follows rows changed on another device or by an agent (user report 2026-11-28: an agent's MCP
 * `set_properties` of `status` stayed out of the open board until restart). Each change arrives as a pulled feed does
 * (`SyncClient.integrateFeed`): the server's rows, integrated with `writer.rebase { applyFeedRows(…) }`, never a local
 * operation. The device-to-device path over a real server is `io.hiki.app.sync.RemoteDatabaseViewTest`.
 */
@OptIn(ExperimentalTestApi::class)
class RemoteRowChangesUiTest {
    private val otherDevice = DeviceId.generate()
    private var nextSequence = 1L

    /** [changes] as another device's operation, confirmed by the server and pulled: only its rows reach this device. */
    private fun DatabasesFixture.pull(vararg changes: Change) = runBlocking {
        val sequence = nextSequence++
        val receivedAt = Instant.parse("2026-11-28T10:00:00Z")
        val operation = Operation(operationId = OperationId.generate(), deviceId = otherDevice, deviceSequence = sequence, createdAt = receivedAt, changes = changes.toList())
        store.writer.rebase {
            val applied = applyOperation(confirmedView, operation, ApplyContext.confirmed(1_000 + sequence, receivedAt))
            assertIs<ApplyResult.Applied>(applied, "the server applies the remote change")
            applyFeedRows(applied.rowWrites.map { it.after })
        }
    }

    /**
     * The fixture's setup as the server confirmed it (its own rows back in a feed, its operations confirmed), so a
     * rebase keeps it: the state of a synced device.
     */
    private fun DatabasesFixture.confirmSetup() = runBlocking {
        store.awaitIdle()
        val registry = store.loadTypeRegistry()
        val rows: List<io.hiki.core.model.Row> = store.loadEveryPage() + store.loadAllBlocks() + registry.allTypes + registry.allProperties +
            store.loadAllMemberships() + store.loadAllValues() + store.loadAllPreviews() + store.loadAllSavedViews()
        store.writer.rebase {
            applyFeedRows(rows)
            confirmThrough(Long.MAX_VALUE, emptyList(), Instant.parse("2026-11-28T09:00:00Z"))
        }
    }

    /** The stored version of [pageId]'s value at [path] (a value.set's base version). */
    private fun DatabasesFixture.versionOf(pageId: PageId, path: ValuePath): Long = runBlocking {
        store.stateView.valuesOfPage(pageId).first { it.path == path }.version
    }

    private fun ComposeUiTest.show(fixture: DatabasesFixture) {
        setContent {
            HikiTheme(darkTheme = false) {
                PageEditor(
                    editor = fixture.editor,
                    pageTitle = { "Grades" },
                    onOpenPage = { fixture.opened += it },
                    onHistoryShortcut = { false },
                    contentPadding = PaddingValues(16.dp),
                    linkablePages = emptyList(),
                    storedTitle = "Grades",
                    modifier = Modifier.size(1200.dp, 1000.dp),
                    header = {},
                )
            }
        }
    }

    /** The board's cards per column, from the engine's result: `Todo=[…] | Doing=[…] | Done=[…]`. */
    private fun DatabasesFixture.columns(): String =
        block.result.groups.orEmpty().joinToString(" | ") { group -> group.label + "=" + group.rows.map { it.title }.sorted() }

    /** Waits until the board shows [expected], and checks that the card [title] is drawn in column [column]. */
    private fun ComposeUiTest.awaitBoard(fixture: DatabasesFixture, expected: String, title: String? = null, column: String? = null) {
        try {
            waitUntil(timeoutMillis = 10_000) { fixture.columns() == expected }
        } catch (failure: Throwable) {
            throw AssertionError("board: expected $expected, was ${fixture.columns()}", failure)
        }
        waitForIdle()
        if (title != null && column != null) {
            onAllNodesWithText(title).filter(hasAnyAncestor(hasTestTag("$BOARD_COLUMN_TAG-$column"))).assertCountEquals(1)
        }
    }

    private fun androidx.compose.ui.test.SemanticsNodeInteractionCollection.assertCountEquals(count: Int) {
        val nodes = fetchSemanticsNodes()
        if (nodes.size != count) throw AssertionError("expected $count node(s), found ${nodes.size}")
    }

    @Test
    fun pulledStatusTitleAddAndDeleteUpdateTheOpenBoard() = runComposeUiTest { pulledChangesUpdateTheBoard(savedView = false) }

    /** The reported board was a saved view (D11): the block re-reads saved views after every rebase. */
    @Test
    fun pulledChangesUpdateAnOpenSavedViewBoard() = runComposeUiTest { pulledChangesUpdateTheBoard(savedView = true) }

    private fun ComposeUiTest.pulledChangesUpdateTheBoard(savedView: Boolean) {
        DatabasesFixture().open().use { fixture ->
            show(fixture)
            waitUntil(timeoutMillis = 10_000) { fixture.block.result.rows.isNotEmpty() }
            onNodeWithContentDescription("Tasks").performClick()
            awaitBoard(fixture, "Todo=[Book dentist, Tax return] | Doing=[Write Q4 report] | Done=[Plan holidays]")
            if (savedView) {
                runOnIdle { fixture.block.saveActiveAsReusable("Work Items") }
                waitUntil(timeoutMillis = 10_000) { fixture.block.activeSlot is io.hiki.core.databases.ViewSlot.Saved }
                fixture.awaitWrites()
            }
            fixture.confirmSetup()
            waitForIdle()
            awaitBoard(fixture, "Todo=[Book dentist, Tax return] | Doing=[Write Q4 report] | Done=[Plan holidays]")
            val status = ValuePath.of(PathSegment.Property(fixture.status))
            val report = fixture.pages.getValue("Write Q4 report")

            // An agent's set_properties: a value.set of the status, pulled.
            fixture.pull(Change.ValueSet(report, status, PropertyValue.Select(fixture.done), baseVersion = fixture.versionOf(report, status)))
            awaitBoard(fixture, "Todo=[Book dentist, Tax return] | Doing=[] | Done=[Plan holidays, Write Q4 report]", "Write Q4 report", "Done")

            // A title changed elsewhere.
            fixture.pull(Change.PageRename(report, "Write Q4 summary"))
            awaitBoard(fixture, "Todo=[Book dentist, Tax return] | Doing=[] | Done=[Plan holidays, Write Q4 summary]", "Write Q4 summary", "Done")

            // A row added elsewhere (a Task under the host page, with its status and empty optional values).
            val added = PageId.generate()
            fixture.pull(
                Change.PageCreate(added, fixture.hostPageId, FractionalIndex("a9"), "Call plumber"),
                Change.PageAddType(added, fixture.task),
                Change.ValueSet(added, status, PropertyValue.Select(fixture.doing)),
                Change.ValueSet(added, ValuePath.of(PathSegment.Property(fixture.due)), PropertyValue.Empty),
                Change.ValueSet(added, ValuePath.of(PathSegment.Property(fixture.review)), PropertyValue.Empty),
            )
            awaitBoard(fixture, "Todo=[Book dentist, Tax return] | Doing=[Call plumber] | Done=[Plan holidays, Write Q4 summary]", "Call plumber", "Doing")

            // A row trashed elsewhere.
            fixture.pull(Change.PageDelete(fixture.pages.getValue("Book dentist")))
            awaitBoard(fixture, "Todo=[Tax return] | Doing=[Call plumber] | Done=[Plan holidays, Write Q4 summary]")
            onAllNodesWithText("Book dentist").assertCountEquals(0)
        }
    }
}
