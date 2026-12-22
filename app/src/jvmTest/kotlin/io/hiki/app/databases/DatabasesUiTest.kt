package io.hiki.app.databases

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onChild
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.code.CODE_FIELD_TAG
import io.hiki.app.editor.CaretPlacement
import io.hiki.app.editor.PageEditor
import io.hiki.app.theme.HikiTheme
import io.hiki.app.types.StoreTypeEditorSource
import io.hiki.app.types.TypeEditing
import io.hiki.app.types.TypeEditorHost
import io.hiki.core.databases.BlockHeight
import io.hiki.core.databases.Condition
import io.hiki.core.databases.ConditionOp
import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.GroupKey
import io.hiki.core.databases.fieldKey
import io.hiki.core.databases.Operand
import io.hiki.core.databases.ViewKind
import io.hiki.core.databases.ViewSlot
import io.hiki.core.lang.LangValue
import io.hiki.core.model.OperationId
import io.hiki.core.model.PropertyValue
import io.hiki.core.operations.Change
import io.hiki.core.operations.UndoGrouping
import io.hiki.core.operations.UndoManager
import io.hiki.core.operations.UndoScope
import io.hiki.storage.SubmitResult
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * The databases UI in a real (headless desktop) composition over the store: `/database`, the settings dialog (Done and
 * Cancel), config changes as operations (persisted in the block text, undone by Ctrl+Z), Edit as text, cell edits
 * through the property planners, views (add, delete, rename), the height handle, saved views, and a property rename
 * rewriting a view's query (D12).
 */
@OptIn(ExperimentalTestApi::class)
class DatabasesUiTest {

    /** The snackbars shown (message, action), in order. */
    private class RecordingSnackbars : io.hiki.app.ui.snackbar.HikiSnackbars {
        val shown = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String?>>()

        override suspend fun show(message: String, actionLabel: String?, duration: androidx.compose.material3.SnackbarDuration): Boolean {
            shown += message to actionLabel
            return false
        }

        override fun runHistoryStep(step: suspend () -> io.hiki.app.sidebar.HistoryOutcome) = Unit

        /** The snackbars posted from the shell's scope (message, action) and the action of the latest one. */
        val posted = java.util.concurrent.CopyOnWriteArrayList<Pair<String, String?>>()
        @Volatile var lastAction: () -> Unit = {}

        override fun post(message: String, actionLabel: String?, onAction: () -> Unit) {
            posted += message to actionLabel
            lastAction = onAction
        }
    }

    private fun ComposeUiTest.show(fixture: DatabasesFixture, snackbars: io.hiki.app.ui.snackbar.HikiSnackbars? = null, editorWidth: androidx.compose.ui.unit.Dp = 1200.dp) {
        setContent {
            HikiTheme(darkTheme = false) {
                androidx.compose.runtime.CompositionLocalProvider(io.hiki.app.ui.snackbar.LocalHikiSnackbars provides snackbars) {
                PageEditor(
                    editor = fixture.editor,
                    pageTitle = { "Grades" },
                    onOpenPage = { fixture.opened += it },
                    onHistoryShortcut = { false },
                    contentPadding = PaddingValues(16.dp),
                    linkablePages = emptyList(),
                    storedTitle = "Grades",
                    modifier = Modifier.size(editorWidth, 1000.dp),
                    header = {},
                )
                }
            }
        }
    }

    private fun ComposeUiTest.awaitRows(fixture: DatabasesFixture, count: Int) {
        waitUntil(timeoutMillis = 10_000) { fixture.block.result.rows.size == count }
        waitForIdle()
    }

    /**
     * "Plan holidays" loses its required status and the view shows incomplete pages: the board's "No value" column
     * appears with that card (proposal 62, user decision 2026-11-25: a required select's "No value" only with cards).
     */
    private fun ComposeUiTest.showTaskWithoutStatus(fixture: DatabasesFixture) {
        val page = fixture.pages.getValue("Plan holidays")
        runOnIdle {
            fixture.block.host.submit(listOf(Change.ValueDelete(page, io.hiki.core.model.ValuePath.of(io.hiki.core.model.PathSegment.Property(fixture.status)))), "Clear status")
            fixture.block.updateView { it.copy(showIncomplete = true) }
        }
        waitUntil(timeoutMillis = 10_000) { fixture.block.result.groups.orEmpty().any { group -> group.noValue && group.rows.any { it.pageId == page } } }
        waitForIdle()
    }

    @Test
    fun slashDatabaseInsertsABlockAndCancelRemovesIt() = runComposeUiTest {
        DatabasesFixture(withBlock = false).open().use { fixture ->
            show(fixture)
            runOnIdle { fixture.editor.activate(fixture.firstBlockId, CaretPlacement.AtOffset(0)) }
            waitForIdle()
            val field = onNode(isFocused() and hasSetTextAction())
            field.performTextReplacement("")
            field.performTextInput("/datab")
            waitForIdle()
            onNodeWithText("Database").assertExists()
            onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            // The block became the database block (D1 `newDatabaseBlock`: one Table view); its dialog is open on Source.
            val text = fixture.editor.blocks.first { DatabaseBlockText.matches(it.text) }.text
            assertEquals(listOf("Table"), io.hiki.core.databases.liveSlots(io.hiki.core.databases.parseDatabaseBlock(text)!!).map { (it.second as ViewSlot.Local).view.name })
            onNodeWithTag(SETTINGS_DIALOG_TAG).assertExists()
            onNodeWithText("Source").assertExists()
            onNodeWithText("New database").assertExists()
            // Nothing is written until Create database (decided V9): the block is only shown.
            assertFalse(fixture.blockTexts().any { DatabaseBlockText.matches(it) })
            onNodeWithTag(SETTINGS_CANCEL_TAG).performClick()
            waitForIdle()
            onNodeWithTag(SETTINGS_DIALOG_TAG).assertDoesNotExist()
            assertFalse(fixture.editor.blocks.any { DatabaseBlockText.matches(it.text) })
            assertFalse(fixture.blockTexts().any { DatabaseBlockText.matches(it) })
        }
    }

    @Test
    fun newBlockGetsASourceInTheDialogAndShowsItsRows() = runComposeUiTest {
        DatabasesFixture(withBlock = false).open().use { fixture ->
            show(fixture)
            runOnIdle { fixture.editor.activate(fixture.firstBlockId, CaretPlacement.AtOffset(0)) }
            waitForIdle()
            onNode(isFocused() and hasSetTextAction()).performTextReplacement("")
            onNode(isFocused() and hasSetTextAction()).performTextInput("/database")
            waitForIdle()
            onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            val blockId = fixture.editor.blocks.first { DatabaseBlockText.matches(it.text) }.id
            val state = fixture.editor.databases!!.state(blockId)
            // "+ Type" is focused for a new block; its menu lists the types.
            onNodeWithText("+ Type").performClick()
            waitForIdle()
            waitUntil(timeoutMillis = 5_000) { runCatching { onNodeWithText("Assessment").assertExists() }.isSuccess }
            onNodeWithText("Assessment").performClick()
            waitUntil(timeoutMillis = 5_000) { state.activeQuery.sources == listOf(fixture.assessment) }
            onNodeWithText("Create database").performClick()
            waitForIdle()
            onNodeWithTag(SETTINGS_DIALOG_TAG).assertDoesNotExist()
            // One block.create with the finished configuration.
            assertEquals(1, fixture.blockTexts().count { DatabaseBlockText.matches(it) && "pages(Assessment)" in it })
            waitUntil(timeoutMillis = 10_000) { state.result.rows.size == 5 }
            // The query is code (D2): pages(Assessment); columns are Title plus the preview properties (kind, grade).
            assertEquals("pages(Assessment)", state.activeView.query.text)
            assertEquals(listOf(fixture.field(fixture.assessment, fixture.kind), fixture.field(fixture.assessment, fixture.grade)), state.activeView.shownColumns().map { it.field })
            onNodeWithText("Algebra test").assertExists()
        }
    }

    @Test
    fun cellEditsGoThroughThePlanners() = runComposeUiTest {
        DatabasesFixture().open().use { fixture ->
            show(fixture)
            awaitRows(fixture, 5)
            val algebra = fixture.pages.getValue("Algebra test")
            onNodeWithText("1.7").performClick()
            waitForIdle()
            onNodeWithTag(CELL_EDITOR_TAG).performTextReplacement("2,7")
            onNodeWithTag(CELL_EDITOR_TAG).performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            assertEquals(PropertyValue.Number("2.7"), fixture.value(algebra, fixture.grade))
            waitUntil(timeoutMillis = 10_000) { runCatching { onNodeWithText("2.7").assertExists() }.isSuccess }
            // Not a number: refused, the value stays.
            onNodeWithText("2.7").performClick()
            waitForIdle()
            onNodeWithTag(CELL_EDITOR_TAG).performTextReplacement("abc")
            onNodeWithTag(CELL_EDITOR_TAG).performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            assertEquals(PropertyValue.Number("2.7"), fixture.value(algebra, fixture.grade))
            // Esc reverts.
            onNodeWithText("Essay on Kafka").performClick()
            waitForIdle()
            onNodeWithTag(CELL_EDITOR_TAG).performTextReplacement("Changed")
            onNodeWithTag(CELL_EDITOR_TAG).performKeyInput { pressKey(Key.Escape) }
            waitForIdle()
            assertEquals("Essay on Kafka", fixture.title(fixture.pages.getValue("Essay on Kafka")))
            // The title renames the page.
            onNodeWithText("Essay on Kafka").performClick()
            waitForIdle()
            onNodeWithTag(CELL_EDITOR_TAG).performTextReplacement("Essay on Kafka (draft)")
            onNodeWithTag(CELL_EDITOR_TAG).performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            assertEquals("Essay on Kafka (draft)", fixture.title(fixture.pages.getValue("Essay on Kafka")))
            // The cell edit is one undo step of the host page.
            assertTrue(runOnIdle { fixture.editor.canUndo })
        }
    }

    @Test
    fun settingsDialogAppliesLiveDoneKeepsCancelRestores() = runComposeUiTest {
        DatabasesFixture().open().use { fixture ->
            show(fixture)
            awaitRows(fixture, 5)
            onNodeWithTag(DATABASE_SUMMARY_TAG).performClick()
            waitForIdle()
            onNodeWithTag(SETTINGS_DIALOG_TAG).assertExists()
            // Show incomplete pages: applies at once behind the dialog (the draft), nothing is written yet.
            runOnIdle { fixture.block.updateView { it.copy(showIncomplete = true) } }
            waitUntil(timeoutMillis = 10_000) { fixture.block.result.rows.size == 6 }
            assertFalse((fixture.storedConfig()!!.views.getValue(fixture.tableSlot) as ViewSlot.Local).view.showIncomplete)
            onNodeWithTag(SETTINGS_CANCEL_TAG).performClick()
            waitUntil(timeoutMillis = 10_000) { fixture.block.result.rows.size == 5 }
            assertFalse(fixture.block.activeView.showIncomplete)
            onNodeWithContentDescription("Edit view").performClick()
            waitForIdle()
            runOnIdle { fixture.block.updateView { it.copy(showIncomplete = true) } }
            onNodeWithTag(SETTINGS_DONE_TAG).performClick()
            waitUntil(timeoutMillis = 10_000) { fixture.block.result.rows.size == 6 }
            assertTrue(fixture.block.activeView.showIncomplete)
            assertTrue((fixture.storedConfig()!!.views.getValue(fixture.tableSlot) as ViewSlot.Local).view.showIncomplete)
        }
    }

    /** The group row's parts, measured in the settings dialog: dialog, row, field, Order button, its two segments, ✕. */
    private class GroupRowBounds(
        val dialog: androidx.compose.ui.unit.DpRect,
        val row: androidx.compose.ui.unit.DpRect,
        val field: androidx.compose.ui.unit.DpRect,
        val button: androidx.compose.ui.unit.DpRect,
        val label: androidx.compose.ui.unit.DpRect,
        val direction: androidx.compose.ui.unit.DpRect,
        val remove: androidx.compose.ui.unit.DpRect,
    )

    private fun ComposeUiTest.measureGroupRow(): GroupRowBounds {
        onNodeWithTag(GROUP_ORDER_BUTTON_TAG).performScrollTo()
        waitForIdle()
        return GroupRowBounds(
            dialog = onNodeWithTag(SETTINGS_DIALOG_TAG).getUnclippedBoundsInRoot(),
            row = onNodeWithTag(GROUP_ROW_TAG).getUnclippedBoundsInRoot(),
            field = onNodeWithTag(GROUP_FIELD_TAG).getUnclippedBoundsInRoot(),
            button = onNodeWithTag(GROUP_ORDER_BUTTON_TAG).getUnclippedBoundsInRoot(),
            label = onNodeWithTag(GROUP_ORDER_TAG).getUnclippedBoundsInRoot(),
            direction = onNodeWithTag(GROUP_ORDER_DIRECTION_TAG).getUnclippedBoundsInRoot(),
            remove = onNodeWithContentDescription("Don’t group").getUnclippedBoundsInRoot(),
        )
    }

    private fun centreY(rect: androidx.compose.ui.unit.DpRect) = (rect.top.value + rect.bottom.value) / 2

    /**
     * The Group section's Order (decided 2026-11-25): a connected button group in the group row, at its end before the
     * ✕, centred on the field, inside the dialog at its narrowest two-column width (901 dp); the label segment opens
     * the order menu (Count), the arrow segment toggles the direction; both write the group sort after `.group(…)` and
     * reorder the groups; the row sort stays before the group.
     */
    @Test
    fun groupOrderButtonSortsTheGroups() = runDesktopComposeUiTest(width = 901, height = 900) {
        DatabasesFixture().open().use { fixture ->
            show(fixture, editorWidth = 901.dp)
            awaitRows(fixture, 5)
            onNodeWithTag(DATABASE_SUMMARY_TAG).performClick()
            waitForIdle()
            val order = onNodeWithTag(GROUP_ORDER_TAG)
            order.assertExists()
            onNodeWithText("Choice order").assertExists()
            val bounds = measureGroupRow()
            // One row, the field's height (40 dp + 6 dp padding above and below).
            assertEquals(52f, bounds.row.bottom.value - bounds.row.top.value, 0.5f)
            assertEquals(40f, bounds.button.bottom.value - bounds.button.top.value, 0.5f)
            // Centred on the field's centre line, as is the ✕.
            assertEquals(centreY(bounds.field), centreY(bounds.button), 0.5f)
            assertEquals(centreY(bounds.field), centreY(bounds.remove), 0.5f)
            // After the field, 8 dp before the ✕; the segments 2 dp apart; the field keeps at least 120 dp.
            assertTrue(bounds.button.left.value >= bounds.field.right.value + 8f - 0.5f, "button ${bounds.button} overlaps field ${bounds.field}")
            assertEquals(bounds.remove.left.value - 8f, bounds.button.right.value, 0.5f)
            assertEquals(2f, bounds.direction.left.value - bounds.label.right.value, 0.5f)
            assertTrue(bounds.field.right.value - bounds.field.left.value >= 120f - 0.5f)
            // Inside the row and the dialog.
            assertTrue(bounds.remove.right.value <= bounds.row.right.value + 0.5f && bounds.row.right.value <= bounds.dialog.right.value + 0.5f, "row ${bounds.row} overflows dialog ${bounds.dialog}")
            // Count, fewest first: oral (2) before written (3).
            order.performClick()
            waitForIdle()
            onNodeWithText("Count").performClick()
            waitUntil(timeoutMillis = 10_000) { fixture.block.result.groups?.map { it.label } == listOf("oral", "written") }
            assertTrue(runOnIdle { fixture.block.activeView.query.text }.endsWith(".group(it.kind)\n  .sort(it.count())"))
            onNodeWithTag(GROUP_ORDER_DIRECTION_TAG).assertContentDescriptionEquals("Ascending")
            onNodeWithTag(GROUP_ORDER_DIRECTION_TAG).performClick()
            waitUntil(timeoutMillis = 10_000) { fixture.block.result.groups?.map { it.label } == listOf("written", "oral") }
            onNodeWithTag(GROUP_ORDER_DIRECTION_TAG).assertContentDescriptionEquals("Descending")
            // The label segment shows the new order, still in one row.
            onNodeWithTag(GROUP_ORDER_TAG).assertTextEquals("Count")
            assertEquals(52f, measureGroupRow().let { it.row.bottom.value - it.row.top.value }, 0.5f)
            onNodeWithTag(SETTINGS_DONE_TAG).performClick()
            waitForIdle()
            val stored = (fixture.storedConfig()!!.views.getValue(fixture.tableSlot) as ViewSlot.Local).view.query.text
            assertEquals("pages(Assessment)\n  .where(\"school\" in it.tags())\n  .sort(desc(it.grade))\n  .group(it.kind)\n  .sort(desc(it.count()))", stored)
            // Rows stay sorted by grade within each group.
            assertEquals(listOf("Physics quiz", "Essay on Kafka", "Algebra test"), titles(fixture.block.result.groups!![0].rows))
        }
    }

    /**
     * The dialog's narrowest width (a 360 dp phone, full screen): next to "Choice order" the field would get less than
     * 120 dp, so the Order button wraps to a second line, 8 dp under the field, at the field's start; nothing overflows.
     */
    @Test
    fun groupOrderButtonWrapsAtTheNarrowestWidth() = runDesktopComposeUiTest(width = 360, height = 800) {
        DatabasesFixture().open().use { fixture ->
            show(fixture, editorWidth = 360.dp)
            awaitRows(fixture, 5)
            runOnIdle { fixture.block.openSettings() }
            waitForIdle()
            onNodeWithText("Choice order").assertExists()
            val bounds = measureGroupRow()
            assertEquals(360f, bounds.dialog.right.value - bounds.dialog.left.value, 0.5f)
            assertEquals(bounds.field.left.value, bounds.button.left.value, 0.5f)
            assertEquals(bounds.field.bottom.value + 8f, bounds.button.top.value, 0.5f)
            assertEquals(centreY(bounds.field), centreY(bounds.remove), 0.5f)
            assertTrue(bounds.field.right.value + 8f <= bounds.remove.left.value + 0.5f)
            assertTrue(bounds.button.right.value <= bounds.row.right.value + 0.5f && bounds.row.right.value <= bounds.dialog.right.value + 0.5f, "row ${bounds.row} overflows dialog ${bounds.dialog}")
            assertTrue(bounds.button.bottom.value <= bounds.row.bottom.value + 0.5f)
        }
    }

    /** A config change is a `database.set` in the block text: it survives a reload, and Ctrl+Z (undo) takes it back. */
    @Test
    fun configChangePersistsAcrossAReloadAndUndoTakesItBack() = runComposeUiTest {
        DatabasesFixture().open().use { fixture ->
            show(fixture)
            awaitRows(fixture, 5)
            fun storedHeight() = fixture.storedConfig()!!.height
            runOnIdle { fixture.block.setHeight(BlockHeight.Fixed(320)) }
            waitForIdle()
            assertEquals(BlockHeight.Fixed(320), fixture.block.config.height)
            assertEquals(BlockHeight.Fixed(320), storedHeight())
            // Ctrl+Z: the page's newest undo step is the height change.
            runBlocking { fixture.editor.undo() }
            waitUntil(timeoutMillis = 10_000) { fixture.block.config.height == BlockHeight.Fit }
            assertEquals(BlockHeight.Fit, storedHeight())
            runBlocking { fixture.editor.redo() }
            waitUntil(timeoutMillis = 10_000) { fixture.block.config.height == BlockHeight.Fixed(320) }
            // A rename through the view's state, then a reload: a new editor and backend read both from the store.
            runOnIdle { fixture.block.renameView(fixture.tableSlot, "Class tests") }
            waitForIdle()
            assertEquals("Class tests", (fixture.storedConfig()!!.views.getValue(fixture.tableSlot) as ViewSlot.Local).view.name)
            runOnIdle { fixture.openEditor() }
            val reloaded = fixture.block
            assertEquals(BlockHeight.Fixed(320), reloaded.config.height)
            assertEquals("Class tests", reloaded.activeView.name)
        }
    }

    /** Edit as text: the builder's code shows, text that checks applies, the builder reads it back; `||` is text-only. */
    @Test
    fun editAsTextRoundTrip() = runComposeUiTest {
        DatabasesFixture().open().use { fixture ->
            show(fixture)
            awaitRows(fixture, 5)
            val generated = fixture.block.activeView.query.text
            assertEquals("pages(Assessment)\n  .where(\"school\" in it.tags())\n  .sort(desc(it.grade))\n  .group(it.kind)", generated)
            runOnIdle { fixture.block.openSettings(SettingsSection.EditAsText) }
            waitForIdle()
            onNodeWithTag(CODE_FIELD_TAG).assertExists()
            onNodeWithText("Same query as the builder: changes apply as you type").assertExists()
            // Text the builder can show: applies as typed; the builder reads it back.
            onNodeWithTag(CODE_FIELD_TAG).performTextReplacement("pages(Assessment)\n  .where(it.grade < 2 && \"school\" in it.tags())")
            waitForIdle()
            val grade = fixture.field(fixture.assessment, fixture.grade)
            assertEquals(
                listOf(Condition(grade, ConditionOp.Less, Operand.Literal(LangValue.Number(2.0))), Condition(io.hiki.core.databases.FieldRef.Tags, ConditionOp.Has, Operand.Literal(LangValue.Text("school")))),
                fixture.block.activeQuery.conditions,
            )
            assertFalse(fixture.block.activeQuery.isTextOnly)
            // Broken text: not applied, the view keeps the last working query.
            onNodeWithTag(CODE_FIELD_TAG).performTextReplacement("pages(Assessment).where(it.grade <")
            waitForIdle()
            assertTrue(fixture.block.activeView.query.text.endsWith("\"school\" in it.tags())"))
            onNodeWithText("Not applied yet.", substring = true).assertExists()
            // `||`: the builder can't show it, the query is text-only (the switch locks).
            onNodeWithTag(CODE_FIELD_TAG).performTextReplacement("pages(Assessment).where(it.grade < 2 || it.kind == \"oral\")")
            waitForIdle()
            assertTrue(fixture.block.activeQuery.isTextOnly)
            onNodeWithText("This query can only be edited as text").assertExists()
            onNodeWithTag(SETTINGS_DONE_TAG).performClick()
            waitForIdle()
            assertEquals("pages(Assessment).where(it.grade < 2 || it.kind == \"oral\")", (fixture.storedConfig()!!.views.getValue(fixture.tableSlot) as ViewSlot.Local).view.query.text)
            // The builder prints back to the same text it read (the round trip of the generated query).
            val builder = io.hiki.core.databases.BuilderQuery.fromAst(fixture.analyze(generated).program!!, fixture.registry)!!
            assertEquals(generated, builder.toCode(fixture.registry))
        }
    }

    @Test
    fun viewsAreAddedRenamedAndDeleted() = runComposeUiTest {
        DatabasesFixture().open().use { fixture ->
            show(fixture)
            awaitRows(fixture, 5)
            // `+` → Board opens the editor as "New view" (decided V4); Cancel adds nothing.
            onNodeWithContentDescription("Add view").performClick()
            waitForIdle()
            onNodeWithText("Board").performClick()
            waitForIdle()
            onNodeWithText("New view").assertExists()
            assertEquals(3, fixture.storedConfig()!!.views.size)
            onNodeWithTag(SETTINGS_CANCEL_TAG).performClick()
            waitForIdle()
            assertEquals(3, fixture.block.slots.size)
            assertEquals(3, fixture.storedConfig()!!.views.size)
            onNodeWithContentDescription("Add view").performClick()
            waitForIdle()
            onNodeWithText("Board").performClick()
            waitForIdle()
            assertEquals("Board", fixture.block.activeView.name)
            assertEquals(ViewKind.Board, fixture.block.activeView.kind)
            // The source types only (decided V5): no group; the board's columns are the first select of the sources.
            assertEquals(null, fixture.block.activeQuery.group)
            assertEquals(io.hiki.core.databases.BoardOptions(columns = fixture.field(fixture.assessment, fixture.kind).fieldKey), fixture.block.activeView.board)
            onNodeWithText("Add view").performClick()
            waitForIdle()
            assertEquals(4, fixture.block.slots.size)
            assertEquals(4, fixture.storedConfig()!!.views.size)
            // The selected view's button opens its menu: rename in place.
            onNodeWithContentDescription("Board").performClick()
            waitForIdle()
            onNodeWithText("Rename view").performClick()
            waitForIdle()
            onNodeWithTag("database-rename-view").performTextReplacement("Kinds")
            onNodeWithTag("database-rename-view").performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            assertEquals("Kinds", fixture.block.activeView.name)
            onNodeWithContentDescription("Kinds").performClick()
            waitForIdle()
            onNodeWithText("Delete view").performClick()
            waitForIdle()
            assertEquals(3, fixture.block.slots.size)
            assertEquals(0, onAllNodesWithText("Kinds").fetchSemanticsNodes().size)
            // Deleting is a tombstone (undo brings it back).
            assertTrue(fixture.storedConfig()!!.views.values.any { it.deleted })
        }
    }

    /**
     * ui-databases.md "View kinds": a board from before 18 opens in the editor with board options (its group became its
     * columns); the view row shows the kind dropdown and the board's chips; a group is swimlanes across the columns.
     */
    @Test
    fun boardEditorHasKindChipsAndAGroupMakesSwimlanes() = runComposeUiTest {
        DatabasesFixture().open().use { fixture ->
            show(fixture)
            awaitRows(fixture, 5)
            onNodeWithContentDescription("Tasks").performClick()
            waitUntil(timeoutMillis = 10_000) { fixture.block.result.rows.size == 4 }
            onNodeWithContentDescription("Edit view").performClick()
            waitForIdle()
            onNodeWithText("Edit view").assertExists()
            onNodeWithTag(KIND_DROPDOWN_TAG).assertExists()
            val statusKey = fixture.field(fixture.task, fixture.status).fieldKey
            assertEquals(statusKey, fixture.block.activeView.board?.columns)
            assertEquals(null, fixture.block.activeQuery.group)
            onNodeWithTag("$KIND_OPTION_TAG-Columns").assertExists()
            runOnIdle { fixture.block.updateQuery { it.copy(group = GroupKey.Tags) } }
            onNodeWithTag(SETTINGS_DONE_TAG).performClick()
            waitUntil(timeoutMillis = 10_000) { fixture.block.result.lanes.isNotEmpty() }
            waitForIdle()
            onNodeWithTag("$BOARD_LANE_TAG-No tags").assertExists()
            for (label in listOf("Todo", "Doing", "Done")) onNodeWithTag("$BOARD_COLUMN_TAG-$label").assertExists()
            // status may not be empty and every card has one: no "No value" column (proposal 62, 2026-11-25).
            onNodeWithTag("$BOARD_COLUMN_TAG-No value").assertDoesNotExist()
            // The summary line: "by" the columns' property, "grouped by" the swimlanes' (user, 2026-11-25).
            assertTrue(onAllNodesWithText("by status").fetchSemanticsNodes().isNotEmpty(), "summary names the columns")
            assertTrue(onAllNodesWithText("grouped by tags").fetchSemanticsNodes().isNotEmpty(), "summary names the swimlanes")
            assertTrue(onAllNodesWithText("by tags").fetchSemanticsNodes().isEmpty(), "the swimlanes aren't named as the columns")
            val stored = (fixture.storedConfig()!!.views.values.first { (it as? ViewSlot.Local)?.view?.name == "Tasks" } as ViewSlot.Local).view
            assertEquals(statusKey, stored.board?.columns)
            assertTrue(".group(" in stored.query.text)
        }
    }

    /**
     * ui-databases.md "Board: columns and swimlanes" (user decision 2026-11-25): every lane shows each cell's card count,
     * expanded (at the cell's top) and collapsed (one line under the columns), starting where the column's cards' content
     * starts (column + 4 dp padding + 12 dp), so collapsed counts line up with the column headers.
     */
    @Test
    fun swimlanesShowEachCellsCountExpandedAndCollapsed() = runComposeUiTest {
        DatabasesFixture().open().use { fixture ->
            show(fixture)
            awaitRows(fixture, 5)
            onNodeWithContentDescription("Tasks").performClick()
            waitUntil(timeoutMillis = 10_000) { fixture.block.result.rows.size == 4 }
            onNodeWithContentDescription("Edit view").performClick()
            waitForIdle()
            runOnIdle { fixture.block.updateQuery { it.copy(group = GroupKey.Tags) } }
            onNodeWithTag(SETTINGS_DONE_TAG).performClick()
            waitUntil(timeoutMillis = 10_000) { fixture.block.result.lanes.isNotEmpty() }
            waitForIdle()
            val result = fixture.block.result
            val columnLabels = result.groups.orEmpty().map { group -> if (group.noValue) "No value" else group.label }
            val inset = (4 + 12).dp

            fun assertCounts() {
                for (lane in result.lanes) {
                    assertEquals(lane.count, lane.cells.sumOf { it.size }, "the lane header's total is the sum of its cells")
                    columnLabels.forEachIndexed { index, column ->
                        val count = lane.cells.getOrNull(index).orEmpty().size
                        val text = onNodeWithTag("$BOARD_LANE_COUNT_TAG-${lane.label}-$column", useUnmergedTree = true).onChild()
                        text.assertTextEquals(count.toString())
                        val columnLeft = onNodeWithTag("$BOARD_COLUMN_TAG-$column").getUnclippedBoundsInRoot().left
                        assertEquals(columnLeft + inset, text.getUnclippedBoundsInRoot().left, "${lane.label} × $column starts at the column's content")
                    }
                }
            }

            assertCounts()
            // The cards' content starts at the same x as the counts.
            val firstCard = result.lanes.flatMap { it.cells }.flatten().first()
            val cardColumn = columnLabels[result.lanes.first { lane -> lane.cells.flatten().contains(firstCard) }.cells.indexOfFirst { firstCard in it }]
            assertEquals(
                onNodeWithTag("$BOARD_COLUMN_TAG-$cardColumn").getUnclippedBoundsInRoot().left + 4.dp,
                onNodeWithTag("database-card-${firstCard.key}").getUnclippedBoundsInRoot().left,
            )
            // Collapsing every lane keeps the counts, at the same x, and hides the cards.
            runOnIdle { for (lane in result.lanes) fixture.block.collapsedLanes["${fixture.block.activeSlotId.value}/${lane.key}"] = true }
            waitForIdle()
            onNodeWithTag("database-card-${firstCard.key}").assertDoesNotExist()
            assertCounts()
            // A collapsed lane's count line: 4 + 20 + 4 dp, 2 dp under the lane header.
            val lane = result.lanes.first()
            val countBox = onNodeWithTag("$BOARD_LANE_COUNT_TAG-${lane.label}-${columnLabels.first()}").getUnclippedBoundsInRoot()
            assertEquals(20.dp, countBox.bottom - countBox.top)
            val header = onNodeWithTag("$BOARD_LANE_TAG-${lane.label}").getUnclippedBoundsInRoot()
            assertEquals(header.bottom + 2.dp + 4.dp, countBox.top)
        }
    }

    @Test
    fun boardShowsColumnsPerChoiceAndPlainClickSwitchesViews() = runComposeUiTest {
        DatabasesFixture().open().use { fixture ->
            show(fixture)
            awaitRows(fixture, 5)
            onNodeWithContentDescription("Tasks").performClick()
            waitUntil(timeoutMillis = 10_000) { fixture.block.result.rows.size == 4 }
            for (label in listOf("Todo", "Doing", "Done")) onNodeWithTag("$BOARD_COLUMN_TAG-$label").assertExists()
            onNodeWithTag("$BOARD_COLUMN_TAG-No value").assertDoesNotExist()
            onNodeWithText("Write Q4 report").performClick()
            waitForIdle()
            assertEquals(listOf(fixture.pages.getValue("Write Q4 report")), fixture.opened)
            // The active view is remembered on this device (D1 local_block_state).
            waitUntil(timeoutMillis = 5_000) { runBlocking { fixture.store.activeSlot(fixture.blockId) } == fixture.boardSlot }
            // The engine's board (proposed 62): one group per choice, empty ones included; "No value" of the required
            // status only while a card lacks it (user decision 2026-11-25).
            val groups = fixture.block.result.groups!!
            assertEquals(listOf("Todo", "Doing", "Done"), groups.map { if (it.noValue) "No value" else it.label })
            assertEquals(listOf(listOf("Book dentist", "Tax return"), listOf("Write Q4 report"), listOf("Plan holidays")), groups.map { group -> group.rows.map { it.title }.sorted() })
            showTaskWithoutStatus(fixture)
            onNodeWithTag("$BOARD_COLUMN_TAG-No value").assertExists()
            assertEquals(listOf("Todo", "Doing", "Done", "No value"), fixture.block.result.groups!!.map { if (it.noValue) "No value" else it.label })
        }
    }

    private fun titles(rows: List<DatabaseRow>) = rows.map { it.title }

    /** D4 + D6 from the engine: the "By kind" view's filter, sort, groups, footer, group footers and Custom footer. */
    @Test
    fun engineRowsAreFilteredSortedGroupedWithFooters() = runComposeUiTest {
        DatabasesFixture().open().use { fixture ->
            show(fixture)
            awaitRows(fixture, 5)
            val result = fixture.block.result
            // Grouped by kind in choice order, sorted by grade descending inside each group.
            val groups = result.groups!!
            assertEquals(listOf("written", "oral"), groups.map { it.label })
            assertEquals(listOf("Physics quiz", "Essay on Kafka", "Algebra test"), titles(groups[0].rows))
            assertEquals(listOf("Oral exam", "Presentation"), titles(groups[1].rows))
            // The incomplete page is left out and named in the note.
            assertEquals(listOf("Snow Crash report"), result.hiddenIncomplete.map { it.title })
            onNodeWithText("1 incomplete page hidden (Snow Crash report)").assertExists()
            // Footer (D6): Title counts the rows, grade averages them (2 decimals: the column shows decimals).
            val gradeKey = fixture.field(fixture.assessment, fixture.grade).fieldKey
            val average = result.footer!!.cells.getValue(gradeKey) as io.hiki.core.databases.FooterValue.Single
            assertEquals(1.96, (average.value as LangValue.Number).value, 1e-9)
            onNodeWithText("Average 1.96").assertExists()
            onNodeWithText("5 pages").assertExists()
            // Group footers and a Custom footer, evaluated by the engine.
            runOnIdle {
                fixture.block.updateView { view ->
                    view.copy(groupFooter = true).withFooterCell(FieldRef.Title, io.hiki.core.databases.FooterCell.Custom("graded", io.hiki.core.databases.StoredCode("rows.count()")))
                }
            }
            waitUntil(timeoutMillis = 10_000) { fixture.block.result.groups?.firstOrNull()?.footer != null }
            val written = fixture.block.result.groups!![0].footer!!.cells.getValue(gradeKey) as io.hiki.core.databases.FooterValue.Single
            assertEquals(6.5 / 3, (written.value as LangValue.Number).value, 1e-9)
            onNodeWithText("Average 2.17").assertExists()
            waitUntil(timeoutMillis = 10_000) { fixture.block.result.footer?.cells?.get(FieldRef.Title.fieldKey) is io.hiki.core.databases.FooterValue.Custom }
            val custom = fixture.block.result.footer!!.cells.getValue(FieldRef.Title.fieldKey) as io.hiki.core.databases.FooterValue.Custom
            assertEquals(io.hiki.core.databases.ComputedResult.Value(LangValue.Number(5.0)), custom.result)
            // A condition filters (the builder writes it as code; the engine applies it).
            runOnIdle {
                fixture.block.updateQuery { it.copy(conditions = it.conditions + Condition(fixture.field(fixture.assessment, fixture.grade), ConditionOp.Less, Operand.Literal(LangValue.Number(2.0)))) }
            }
            waitUntil(timeoutMillis = 10_000) { fixture.block.result.rows.size == 2 }
            assertEquals(listOf("Algebra test", "Presentation"), titles(fixture.block.result.rows))
        }
    }

    /** A cell edit updates the view live: order inside the group and the footer follow the new value. */
    @Test
    fun cellEditUpdatesTheViewLive() = runComposeUiTest {
        DatabasesFixture().open().use { fixture ->
            show(fixture)
            awaitRows(fixture, 5)
            onNodeWithText("2.5").performClick()
            waitForIdle()
            onNodeWithTag(CELL_EDITOR_TAG).performTextReplacement("1.0")
            onNodeWithTag(CELL_EDITOR_TAG).performKeyInput { pressKey(Key.Enter) }
            waitUntil(timeoutMillis = 10_000) { titles(fixture.block.result.groups!![0].rows) == listOf("Essay on Kafka", "Algebra test", "Physics quiz") }
            val gradeKey = fixture.field(fixture.assessment, fixture.grade).fieldKey
            val average = fixture.block.result.footer!!.cells.getValue(gradeKey) as io.hiki.core.databases.FooterValue.Single
            assertEquals(1.66, (average.value as LangValue.Number).value, 1e-9)
            onNodeWithText("Average 1.66").assertExists()
        }
    }

    /**
     * D7.2: a page edited in the view that no longer matches stays with "Doesn't match this view" and the engine's
     * explanation; leaving the view drops it.
     */
    @Test
    fun keptRowShowsDoesntMatchWithItsExplanation() = runComposeUiTest {
        DatabasesFixture().open().use { fixture ->
            show(fixture)
            awaitRows(fixture, 5)
            val kindField = fixture.field(fixture.assessment, fixture.kind)
            runOnIdle {
                fixture.block.updateQuery { it.copy(conditions = it.conditions + Condition(kindField, ConditionOp.Is, Operand.Literal(LangValue.Choice(fixture.written, "written")))) }
            }
            waitUntil(timeoutMillis = 10_000) { fixture.block.result.rows.size == 3 }
            val algebra = fixture.pages.getValue("Algebra test")
            runOnIdle {
                val row = fixture.block.row(algebra.value)!!
                fixture.block.setValue(row, fixture.block.catalogue.field(kindField)!!, row.cells.getValue(kindField).first(), PropertyValue.Select(fixture.oral))
            }
            waitUntil(timeoutMillis = 10_000) { fixture.block.result.rows.any { it.pageId == algebra && !it.matches } }
            assertEquals(PropertyValue.Select(fixture.oral), fixture.value(algebra, fixture.kind))
            val kept = fixture.block.result.rows.single { it.pageId == algebra }
            val reason = kept.mismatch!!.reasons.single()
            assertIs<io.hiki.core.query.MismatchReason.ConditionFails>(reason)
            assertEquals(kindField, reason.condition?.field)
            // It joins the group its key gives now (proposed 56), with the chip.
            assertEquals("oral", fixture.block.result.groups!!.single { group -> group.rows.any { it.pageId == algebra } }.label)
            onNodeWithTag("$MISMATCH_CHIP_TAG-${algebra.value}", useUnmergedTree = true).assertExists()
            // The kept row isn't counted: the footer averages the 2 matching rows.
            onNodeWithText("2 pages").assertExists()
            // Leaving the view drops it.
            runOnIdle { fixture.block.selectView(fixture.allSlot) }
            waitForIdle()
            runOnIdle { fixture.block.selectView(fixture.tableSlot) }
            waitUntil(timeoutMillis = 10_000) { fixture.block.result.rows.none { it.pageId == algebra } && fixture.block.result.rows.size == 2 }
            onNodeWithTag("$MISMATCH_CHIP_TAG-${algebra.value}", useUnmergedTree = true).assertDoesNotExist()
        }
    }

    /** The settings dialog's draft previews in the table (D4.3: the request carries the draft); Cancel restores. */
    @Test
    fun settingsDraftPreviewsItsQuery() = runComposeUiTest {
        DatabasesFixture().open().use { fixture ->
            show(fixture)
            awaitRows(fixture, 5)
            onNodeWithContentDescription("Edit view").performClick()
            waitForIdle()
            runOnIdle {
                fixture.block.updateQuery { it.copy(conditions = it.conditions + Condition(fixture.field(fixture.assessment, fixture.kind), ConditionOp.Is, Operand.Literal(LangValue.Choice(fixture.oral, "oral")))) }
            }
            waitUntil(timeoutMillis = 10_000) { fixture.block.result.rows.size == 2 }
            assertEquals(listOf("Oral exam", "Presentation"), titles(fixture.block.result.rows))
            // Nothing is stored while the dialog is open.
            assertFalse((fixture.storedConfig()!!.views.getValue(fixture.tableSlot) as ViewSlot.Local).view.query.text.contains("oral"))
            onNodeWithTag(SETTINGS_CANCEL_TAG).performClick()
            waitUntil(timeoutMillis = 10_000) { fixture.block.result.rows.size == 5 }
        }
    }

    @Test
    fun heightHandleResetsOnDoubleClick() = runComposeUiTest {
        DatabasesFixture().open().use { fixture ->
            show(fixture)
            awaitRows(fixture, 5)
            runOnIdle { fixture.block.setHeight(BlockHeight.Fixed(300)) }
            waitForIdle()
            onNodeWithTag(DATABASE_HEIGHT_HANDLE_TAG, useUnmergedTree = true).performMouseInput { doubleClick() }
            waitForIdle()
            assertIs<BlockHeight.Fit>(fixture.block.config.height)
        }
    }

    /**
     * ui-databases.md "Height": the handle is centred on the block's bottom edge (its 20 dp hit area overlaps the edge
     * by 10 dp), never at the top over the view bar or the header row. In every state: grouped and flat table, board,
     * an empty view, a fixed height taller than the content, and the phone width.
     */
    @Test
    fun heightHandleSitsOnTheBlocksBottomEdge() {
        fun ComposeUiTest.assertHandleOnBottomEdge(state: String) {
            waitForIdle()
            // Unclipped layout bounds: `boundsInRoot` is cut by the editor's viewport.
            fun androidx.compose.ui.semantics.SemanticsNode.bounds() = layoutInfo.coordinates.let { coordinates ->
                androidx.compose.ui.geometry.Rect(coordinates.positionInRoot(), coordinates.size.let { androidx.compose.ui.geometry.Size(it.width.toFloat(), it.height.toFloat()) })
            }
            val block = onNodeWithTag(DATABASE_BLOCK_TAG).fetchSemanticsNode().bounds()
            val handle = onNodeWithTag(DATABASE_HEIGHT_HANDLE_TAG, useUnmergedTree = true).fetchSemanticsNode().bounds()
            val summary = onNodeWithTag(DATABASE_SUMMARY_TAG, useUnmergedTree = true).fetchSemanticsNode().bounds()
            val header = onAllNodesWithTag(DATABASE_HEADER_TAG, useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()?.bounds()
            val px = density.density
            // The layout node's inner bounds: inside the spacing above and below, i.e. the block's container.
            val blockBottom = block.bottom
            val tolerance = 2f * px
            assertTrue(kotlin.math.abs(handle.center.y - blockBottom) <= tolerance, "$state: handle centre ${handle.center.y / px} dp, block bottom ${blockBottom / px} dp")
            assertTrue(kotlin.math.abs(handle.center.x - block.center.x) <= tolerance, "$state: handle not centred (${handle.center.x / px} vs ${block.center.x / px} dp)")
            assertTrue(kotlin.math.abs(handle.height - DatabaseMetrics.HandleHitHeight.value * px) <= 1f, "$state: handle height ${handle.height / px} dp")
            assertTrue(handle.top >= summary.bottom, "$state: handle overlaps the summary line")
            if (header != null) assertTrue(handle.top >= header.bottom, "$state: handle overlaps the header row")
        }
        runComposeUiTest {
            DatabasesFixture().open().use { fixture ->
                show(fixture)
                awaitRows(fixture, 5)
                assertHandleOnBottomEdge("grouped table")
                runOnIdle { fixture.block.selectView(fixture.allSlot) }
                assertHandleOnBottomEdge("table")
                runOnIdle { fixture.block.setHeight(BlockHeight.Fixed(400)) }
                assertHandleOnBottomEdge("fixed height taller than the rows")
                runOnIdle { fixture.block.setHeight(BlockHeight.Fit) }
                val gradeField = fixture.field(fixture.assessment, fixture.grade)
                runOnIdle {
                    fixture.block.updateQuery { it.copy(conditions = listOf(Condition(gradeField, ConditionOp.Less, Operand.Literal(LangValue.Number(-1.0))))) }
                }
                waitUntil(timeoutMillis = 10_000) { fixture.block.result.rows.isEmpty() }
                assertHandleOnBottomEdge("empty view")
                runOnIdle { fixture.block.selectView(fixture.boardSlot) }
                assertHandleOnBottomEdge("board")
            }
        }
        runComposeUiTest {
            DatabasesFixture().open().use { fixture ->
                setContent {
                    HikiTheme(darkTheme = false) {
                        PageEditor(
                            editor = fixture.editor,
                            pageTitle = { "Grades" },
                            onOpenPage = {},
                            onHistoryShortcut = { false },
                            contentPadding = PaddingValues(16.dp),
                            linkablePages = emptyList(),
                            storedTitle = "Grades",
                            modifier = Modifier.size(380.dp, 1000.dp),
                            header = {},
                        )
                    }
                }
                awaitRows(fixture, 5)
                assertHandleOnBottomEdge("phone table")
                runOnIdle { fixture.block.selectView(fixture.boardSlot) }
                assertHandleOnBottomEdge("phone board")
            }
        }
    }

    @Test
    fun saveAsReusableViewAndManageIt() = runComposeUiTest {
        DatabasesFixture().open().use { fixture ->
            show(fixture)
            awaitRows(fixture, 5)
            onNodeWithContentDescription("By kind").performClick()
            waitForIdle()
            onNodeWithText("Save as reusable view…").performClick()
            waitForIdle()
            onNodeWithTag(SAVE_VIEW_DIALOG_TAG).assertExists()
            onNodeWithTag("$SAVE_VIEW_DIALOG_TAG-name").performTextReplacement("Class tests")
            onNodeWithText("Save").performClick()
            waitForIdle()
            assertIs<ViewSlot.Saved>(fixture.block.activeSlot)
            assertEquals("Class tests", fixture.block.activeView.name)
            assertEquals(listOf("Class tests"), runBlocking { fixture.store.awaitIdle(); fixture.store.loadSavedViews() }.map { it.name })
            // A saved view's menu: Manage saved views… lists it with the pages using it.
            onNodeWithContentDescription("Class tests").performClick()
            waitForIdle()
            onNodeWithText("Manage saved views…").performClick()
            waitForIdle()
            onNodeWithTag(MANAGE_SAVED_TAG).assertExists()
            onNodeWithText("Used on 1 page").assertExists()
        }
    }

    @Test
    fun deleteEverywhereFromTheManageDialogShowsThePlaceholderAndRestoreBringsItBack() = runComposeUiTest {
        DatabasesFixture().open().use { fixture ->
            show(fixture)
            awaitRows(fixture, 5)
            runOnIdle { fixture.block.saveActiveAsReusable("Class tests") }
            waitUntil(timeoutMillis = 5_000) { fixture.block.activeSavedState is io.hiki.core.databases.SavedViewState.Live }
            onNodeWithContentDescription("Class tests").performClick()
            waitForIdle()
            onNodeWithText("Manage saved views…").performClick()
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("Used on 1 page").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithContentDescription("Delete everywhere").performClick()
            waitForIdle()
            onNodeWithText("Delete “Class tests” everywhere?").assertExists()
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("It is used on 1 page: Grades. Their blocks keep a placeholder with Restore and Remove.").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithText("Delete everywhere").performClick()
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("Deleted: blocks show a placeholder").fetchSemanticsNodes().isNotEmpty() }
            onNodeWithText("Close").performClick()
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag(SAVED_PLACEHOLDER_TAG).fetchSemanticsNodes().isNotEmpty() }
            onNodeWithText("Saved view “Class tests” was deleted").assertExists()
            onNodeWithText("Restore").performClick()
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag(SAVED_PLACEHOLDER_TAG).fetchSemanticsNodes().isEmpty() }
            awaitRows(fixture, 5)
            assertEquals(false, runBlocking { fixture.store.awaitIdle(); fixture.store.loadSavedViews(includeDeleted = true) }.single().deleted)
        }
    }

    @Test
    fun aTagCellShowsHashTagAndPicksAWorkspaceTag() = runComposeUiTest {
        DatabasesFixture().open().use { fixture ->
            val subject = fixture.addTagColumn()
            fixture.block.selectView(fixture.allSlot)
            show(fixture)
            // Only Algebra test has a subject: the others are incomplete and hidden, so wait for the cell, not a count.
            waitUntil(timeoutMillis = 10_000) { onAllNodesWithText("#maths").fetchSemanticsNodes().isNotEmpty() }
            // Shown as `#maths`; a click opens the tag picker (the workspace's tags), not a text field.
            onNodeWithText("#maths").performClick()
            val physics = androidx.compose.ui.test.hasText("#physics") and androidx.compose.ui.test.hasAnyAncestor(androidx.compose.ui.test.isPopup())
            waitUntil(timeoutMillis = 5_000) { onAllNodes(physics).fetchSemanticsNodes().isNotEmpty() }
            onNode(physics).performClick()
            val algebra = fixture.pages.getValue("Algebra test")
            waitUntil(timeoutMillis = 5_000) { fixture.value(algebra, subject) == PropertyValue.Tag("physics") }
            waitUntil(timeoutMillis = 5_000) { onAllNodesWithText("#physics").fetchSemanticsNodes().isNotEmpty() }
        }
    }

    @Test
    fun unreadableConfigShowsUpdateHiki() = runComposeUiTest {
        DatabasesFixture().open().use { fixture ->
            // A newer Hiki added a field this version doesn't know: strict parsing makes the config unreadable.
            runBlocking {
                fixture.store.writer.submit(listOf(Change.BlockEditText(fixture.blockId, "```hiki-database\n{\"views\":{},\"zoom\":2}\n```", baseTextVersion = fixture.store.loadBlocks(fixture.hostPageId).first { it.id == fixture.blockId }.textVersion)))
            }
            fixture.openEditor()
            show(fixture)
            waitForIdle()
            onNodeWithTag(DATABASE_UNREADABLE_TAG).assertExists()
            onNodeWithText("Update Hiki to see and change this database.").assertExists()
        }
    }

    /**
     * D12: renaming a property in the type editor rewrites the view queries that name it, in the same operation as
     * the rename: one undo step takes back both.
     */
    @Test
    fun propertyRenameRewritesAViewsQueryInTheSameUndoStep() = runComposeUiTest {
        DatabasesFixture().open().use { fixture ->
            val undoManager = UndoManager()
            val submitted = ArrayList<List<Change>>()
            val host = object : TypeEditorHost {
                override fun submit(changes: List<Change>): Deferred<SubmitResult>? {
                    submitted += changes
                    return fixture.sessionScope.async {
                        fixture.store.writer.submit(changes).also { result ->
                            if (result is SubmitResult.Committed) undoManager.recordLocal(UndoScope.Workspace, result.asSubmitted(), UndoGrouping.Separate)
                        }
                    }
                }

                override suspend fun undoIfNewest(operationId: OperationId) = io.hiki.app.sidebar.HistoryOutcome.Nothing
            }
            val typeEditing = TypeEditing(StoreTypeEditorSource(fixture.store) { null }, host, fixture.sessionScope)
            waitUntil(timeoutMillis = 5_000) { typeEditing.registry != null }
            val result = runBlocking { typeEditing.submit(listOf(Change.PropertyRename(fixture.grade, "mark")))!!.await() }
            assertIs<SubmitResult.Committed>(result)
            // One operation: the rename and the rewrite of the "By kind" query (it sorts by grade).
            assertEquals(1, submitted.size)
            assertTrue(submitted.single().any { it is Change.PropertyRename })
            assertTrue(submitted.single().any { it is Change.RewriteFormula }, "G23: the rewrite is a formula.rewrite compare-and-set")
            fun query(slot: io.hiki.core.databases.ViewSlotId) = runBlocking {
                fixture.store.loadBlocks(fixture.hostPageId).first { it.id == fixture.blockId }.text
                    .let { io.hiki.core.databases.parseDatabaseBlock(it) }!!.views.getValue(slot).let { (it as ViewSlot.Local).view.query.text }
            }
            assertTrue(query(fixture.tableSlot).contains("desc(it.mark)"), query(fixture.tableSlot))
            // Undo: one step takes back the rename and the rewrite.
            assertEquals(1, undoManager.undoGroups(UndoScope.Workspace).size)
            runBlocking { undoManager.undo(UndoScope.Workspace, fixture.store.writer) }
            assertEquals("grade", runBlocking { fixture.store.loadTypeRegistry() }.property(fixture.grade)!!.name)
            assertTrue(query(fixture.tableSlot).contains("desc(it.grade)"), query(fixture.tableSlot))
        }
    }

    /**
     * G22: renaming a shareable property in the type editor moves its shared column key `s:<key>:<name>` in a database
     * block's view and in a saved view, in the rename's operation: one undo step takes back all three.
     */
    @Test
    fun shareablePropertyRenameMovesTheColumnKeysOfABlockAndASavedViewInOneUndoStep() = runComposeUiTest {
        DatabasesFixture().open().use { fixture ->
            val points = io.hiki.core.model.PropertyId.generate()
            val savedViewId = io.hiki.core.databases.SavedViewId.generate()
            runBlocking {
                val last = fixture.store.loadTypeRegistry().liveProperties(fixture.assessment).maxOf { it.position }
                fixture.store.writer.submit(
                    listOf(
                        Change.PropertyCreate(
                            points, fixture.assessment, "points", io.hiki.core.model.ValueType.Number,
                            mayBeEmpty = true, shareable = true, position = io.hiki.core.ordering.FractionalIndex.between(last, null),
                        ),
                    ),
                )
            }
            val shareKey = runBlocking { fixture.store.loadTypeRegistry() }.property(points)!!
                .slotSegment.let { it as io.hiki.core.model.PathSegment.Shared }.shareKey
            val oldKey = FieldRef.Shared(shareKey, "points").fieldKey
            val newKey = FieldRef.Shared(shareKey, "score").fieldKey
            // The "All" view gets the shared column; a saved view (not shown anywhere) names it too.
            runBlocking {
                val stored = fixture.store.loadBlocks(fixture.hostPageId).first { it.id == fixture.blockId }
                val config = io.hiki.core.databases.parseDatabaseBlock(stored.text)!!
                val all = config.views.getValue(fixture.allSlot) as ViewSlot.Local
                val last = all.view.columns.values.maxOf { it.position }
                val column = io.hiki.core.databases.ColumnConfig(io.hiki.core.ordering.FractionalIndex.between(last, null), 120)
                val withColumn = all.view.copy(columns = all.view.columns + (oldKey to column))
                val updated = config.copy(views = config.views + (fixture.allSlot to all.copy(view = withColumn)))
                fixture.store.writer.submit(
                    listOf(
                        Change.BlockEditText(fixture.blockId, io.hiki.core.databases.renderDatabaseBlock(updated), baseTextVersion = stored.textVersion),
                        Change.SavedViewCreate(savedViewId, io.hiki.core.databases.savedViewValue(withColumn.copy(name = "Points"))),
                    ),
                )
            }
            fixture.openEditor()
            fun blockColumns() = runBlocking {
                fixture.store.awaitIdle()
                val text = fixture.store.loadBlocks(fixture.hostPageId).first { it.id == fixture.blockId }.text
                (io.hiki.core.databases.parseDatabaseBlock(text)!!.views.getValue(fixture.allSlot) as ViewSlot.Local).view.columns.keys
            }
            fun savedColumns() = runBlocking {
                fixture.store.awaitIdle()
                io.hiki.core.databases.parseSavedViewConfig(fixture.store.stateView.savedView(savedViewId)!!.config)!!.columns.keys
            }
            assertTrue(oldKey in blockColumns() && oldKey in savedColumns())

            val undoManager = UndoManager()
            val submitted = ArrayList<List<Change>>()
            val host = object : TypeEditorHost {
                override fun submit(changes: List<Change>): Deferred<SubmitResult>? {
                    submitted += changes
                    return fixture.sessionScope.async {
                        fixture.store.writer.submit(changes).also { result ->
                            if (result is SubmitResult.Committed) undoManager.recordLocal(UndoScope.Workspace, result.asSubmitted(), UndoGrouping.Separate)
                        }
                    }
                }

                override suspend fun undoIfNewest(operationId: OperationId) = io.hiki.app.sidebar.HistoryOutcome.Nothing
            }
            val typeEditing = TypeEditing(StoreTypeEditorSource(fixture.store) { null }, host, fixture.sessionScope)
            waitUntil(timeoutMillis = 5_000) { typeEditing.registry?.property(points) != null }
            val result = runBlocking { typeEditing.submit(listOf(Change.PropertyRename(points, "score")))!!.await() }
            assertIs<SubmitResult.Committed>(result)
            // One operation: the rename, the block's and the saved view's `view.renameSharedField`.
            assertEquals(1, submitted.size)
            val targets = submitted.single().filterIsInstance<Change.RenameSharedField>().map { it.target }
            assertTrue(io.hiki.core.databases.SharedFieldTarget.Block(fixture.blockId) in targets, targets.toString())
            assertTrue(io.hiki.core.databases.SharedFieldTarget.SavedView(savedViewId) in targets, targets.toString())
            assertTrue(newKey in blockColumns() && oldKey !in blockColumns(), blockColumns().toString())
            assertTrue(newKey in savedColumns() && oldKey !in savedColumns(), savedColumns().toString())
            // Undo: one step takes back the rename and both column moves.
            assertEquals(1, undoManager.undoGroups(UndoScope.Workspace).size)
            runBlocking { undoManager.undo(UndoScope.Workspace, fixture.store.writer) }
            assertEquals("points", runBlocking { fixture.store.loadTypeRegistry() }.property(points)!!.name)
            assertTrue(oldKey in blockColumns() && newKey !in blockColumns(), blockColumns().toString())
            assertTrue(oldKey in savedColumns() && newKey !in savedColumns(), savedColumns().toString())
        }
    }

    private fun typesOf(fixture: DatabasesFixture, pageId: io.hiki.core.model.PageId) = runBlocking {
        fixture.store.awaitIdle()
        fixture.store.stateView.membershipsOfPage(pageId).filter { !it.deleted }.map { it.typeId }
    }

    /** The page "+ New" just created through the block (the kept page that isn't one of the fixture's). */
    private fun newPage(fixture: DatabasesFixture): io.hiki.core.model.PageId? = fixture.block.keptPages.firstOrNull { it !in fixture.pages.values }

    /**
     * D7.3 "+ New" in a filtered view: the engine's plan fills the condition's value (kind = oral) under the host page, as
     * one undo step "New Assessment"; the page stays visible (kept: it has no grade yet, so it is incomplete) and its
     * title opens for editing.
     */
    @Test
    fun newInAFilteredViewCreatesAMatchingPageThatStaysVisible() = runComposeUiTest {
        DatabasesFixture().open().use { fixture ->
            show(fixture)
            awaitRows(fixture, 5)
            val kindField = fixture.field(fixture.assessment, fixture.kind)
            runOnIdle {
                fixture.block.updateQuery { it.copy(conditions = it.conditions + Condition(kindField, ConditionOp.Is, Operand.Literal(LangValue.Choice(fixture.oral, "oral")))) }
            }
            waitUntil(timeoutMillis = 10_000) { fixture.block.result.rows.size == 2 && fixture.block.result.newTypes == listOf(fixture.assessment) }
            // The view change above is its own step; it lands once the store is idle (alone, the test can be faster than it).
            val stepsBefore = runBlocking {
                fixture.editor.flush()
                fixture.store.awaitIdle()
                fixture.undoManager.undoGroups(UndoScope.OnPage(fixture.hostPageId)).size
            }
            onNodeWithText("New").performClick()
            waitUntil(timeoutMillis = 10_000) { newPage(fixture)?.let { created -> fixture.block.result.rows.any { it.pageId == created } } == true }
            val created = newPage(fixture)!!
            // Filled from the query: the type, kind = oral, the tag the view's `tags has school` asks for.
            assertEquals(listOf(fixture.assessment), typesOf(fixture, created))
            assertEquals(PropertyValue.Select(fixture.oral), fixture.value(created, fixture.kind))
            assertEquals(fixture.hostPageId, runBlocking { fixture.store.stateView.page(created) }?.parentId)
            // It shows in the oral group; it misses its grade, so it is kept with the mismatch (incomplete).
            val row = fixture.block.result.rows.single { it.pageId == created }
            assertEquals("oral", fixture.block.result.groups!!.single { group -> group.rows.any { it.pageId == created } }.label)
            assertIs<io.hiki.core.query.MismatchReason.Incomplete>(row.mismatch!!.reasons.single())
            assertEquals(created, fixture.block.editTitleOf)
            // One undo step, named.
            val steps = runBlocking {
                fixture.editor.flush()
                fixture.store.awaitIdle()
                fixture.undoManager.undoGroups(UndoScope.OnPage(fixture.hostPageId))
            }
            assertEquals(stepsBefore + 1, steps.size, steps.map { it.label }.toString())
            assertEquals("New Assessment", steps.last().label)
        }
    }

    /** Two source types: "+ New" opens the menu "New Assessment" / "New Task" (D7.3 `newPageTypes`); the pick is created. */
    @Test
    fun newWithTwoSourcesShowsTheTypeMenu() = runComposeUiTest {
        DatabasesFixture().open().use { fixture ->
            show(fixture)
            awaitRows(fixture, 5)
            runOnIdle { fixture.block.selectView(fixture.allSlot) }
            runOnIdle { fixture.block.updateQuery { it.copy(sources = listOf(fixture.assessment, fixture.task)) } }
            waitUntil(timeoutMillis = 10_000) { fixture.block.result.newTypes == listOf(fixture.assessment, fixture.task) }
            onNodeWithText("New").performClick()
            waitForIdle()
            onNodeWithText("New subpage of “Grades”").assertExists()
            onNodeWithText("New Assessment").assertExists()
            onNodeWithText("New Task").performClick()
            waitUntil(timeoutMillis = 10_000) { newPage(fixture) != null && typesOf(fixture, newPage(fixture)!!).isNotEmpty() }
            assertEquals(listOf(fixture.task), typesOf(fixture, newPage(fixture)!!))
        }
    }

    /** A board column's "+ New" presets the column's value (D7.3); "No value" of a required select writes none (proposed 64). */
    @Test
    fun boardColumnNewSetsTheColumnsValue() = runComposeUiTest {
        DatabasesFixture().open().use { fixture ->
            val snackbars = RecordingSnackbars()
            show(fixture, snackbars)
            awaitRows(fixture, 5)
            onNodeWithContentDescription("Tasks").performClick()
            waitUntil(timeoutMillis = 10_000) { fixture.block.result.rows.size == 4 }
            showTaskWithoutStatus(fixture)
            // Columns: Todo, Doing, Done, No value (it has "Plan holidays").
            onAllNodesWithText("+ New")[2].performClick()
            waitUntil(timeoutMillis = 10_000) { newPage(fixture)?.let { created -> fixture.block.result.groups.orEmpty().any { group -> group.rows.any { it.pageId == created } } } == true }
            val done = newPage(fixture)!!
            assertEquals(PropertyValue.Select(fixture.done), fixture.value(done, fixture.status))
            assertEquals("Done", fixture.block.result.groups!!.single { group -> group.rows.any { it.pageId == done } }.label)
            waitUntil(timeoutMillis = 5_000) { snackbars.posted.isNotEmpty() }
            // A plain click opens the page, with a "Go back" snackbar (ui-databases.md "+ New opens the page").
            assertEquals(listOf(done), fixture.opened)
            assertEquals("Added “Untitled” to ${fixture.block.activeView.name}" to "Go back", snackbars.posted.last())
            onAllNodesWithText("+ New")[3].performClick()
            waitUntil(timeoutMillis = 10_000) { fixture.block.keptPages.count { it !in fixture.pages.values } == 2 }
            val noValue = fixture.block.keptPages.first { it !in fixture.pages.values && it != done }
            assertEquals(listOf(fixture.task), typesOf(fixture, noValue))
            // status is required: no value at all, not the type's default; the page is incomplete and kept.
            assertEquals(null, fixture.value(noValue, fixture.status))
        }
    }

    /** Plain "+ New" opens the page; Go back returns to the host page and shows the Shift+click tip. */
    @Test
    fun newOpensThePageAndGoBackShowsTheTip() = runComposeUiTest {
        NewPageOpening.reset()
        DatabasesFixture().open().use { fixture ->
            val snackbars = RecordingSnackbars()
            show(fixture, snackbars)
            awaitRows(fixture, 5)
            onNodeWithContentDescription("Tasks").performClick()
            waitUntil(timeoutMillis = 10_000) { fixture.block.result.rows.size == 4 }
            showTaskWithoutStatus(fixture)
            onAllNodesWithText("+ New")[2].performClick()
            waitUntil(timeoutMillis = 10_000) { fixture.opened.isNotEmpty() && snackbars.posted.isNotEmpty() }
            assertEquals(newPage(fixture), fixture.opened.single())
            assertEquals("Go back", snackbars.posted.single().second)
            // Go back: the host page opens again and the tip follows.
            snackbars.lastAction()
            assertEquals(fixture.hostPageId, fixture.opened.last())
            // The tip waits for the check of the new page's body (a title alone is minimal), so it follows a moment later.
            waitUntil(timeoutMillis = 5_000) { snackbars.posted.size == 2 }
            assertEquals(DatabaseTips.TIP to DatabaseTips.HIDE_ACTION, snackbars.posted.last())
        }
    }

    /** Coming back from a new page that got body content shows no tip; the title alone is minimal (the test above). */
    @Test
    fun noTipWhenTheNewPageGotBodyContent() = runComposeUiTest {
        NewPageOpening.reset()
        DatabasesFixture().open().use { fixture ->
            val snackbars = RecordingSnackbars()
            show(fixture, snackbars)
            awaitRows(fixture, 5)
            onNodeWithContentDescription("Tasks").performClick()
            waitUntil(timeoutMillis = 10_000) { fixture.block.result.rows.size == 4 }
            showTaskWithoutStatus(fixture)
            onAllNodesWithText("+ New")[2].performClick()
            waitUntil(timeoutMillis = 10_000) { fixture.opened.isNotEmpty() && snackbars.posted.isNotEmpty() }
            val created = newPage(fixture)!!
            kotlinx.coroutines.runBlocking {
                fixture.store.writer.submit(
                    listOf(io.hiki.core.operations.Change.BlockCreate(io.hiki.core.model.BlockId.generate(), created, io.hiki.core.ordering.FractionalIndex.between(null, null), "Some notes")),
                )
            }
            fixture.awaitWrites()
            val postedBefore = snackbars.posted.size
            kotlinx.coroutines.runBlocking { fixture.block.showShiftNewTipIfDue(snackbars) }
            assertEquals(postedBefore, snackbars.posted.size)
        }
    }

    /** Shift+click "+ New" creates the page and stays on the database: no page opens, the old snackbar with Undo. */
    @Test
    fun shiftNewStaysOnTheDatabase() = runComposeUiTest {
        NewPageOpening.reset()
        DatabasesFixture().open().use { fixture ->
            val snackbars = RecordingSnackbars()
            show(fixture, snackbars)
            awaitRows(fixture, 5)
            onNodeWithContentDescription("Tasks").performClick()
            waitUntil(timeoutMillis = 10_000) { fixture.block.result.rows.size == 4 }
            showTaskWithoutStatus(fixture)
            onAllNodesWithText("+ New")[2].performKeyInput { keyDown(Key.ShiftLeft) }
            onAllNodesWithText("+ New")[2].performClick()
            onAllNodesWithText("+ New")[2].performKeyInput { keyUp(Key.ShiftLeft) }
            waitUntil(timeoutMillis = 5_000) { snackbars.shown.isNotEmpty() }
            assertEquals("Created a Task page in Grades" to "Undo", snackbars.shown.last())
            assertEquals(emptyList(), fixture.opened)
            assertEquals(emptyList(), snackbars.posted)
        }
    }

    /** Dragging a card onto "No value" of a required select is refused by `planBoardMove`: snackbar, nothing written. */
    @Test
    fun boardDragOntoNoValueIsRefusedWithASnackbar() = runComposeUiTest {
        DatabasesFixture().open().use { fixture ->
            val snackbars = RecordingSnackbars()
            show(fixture, snackbars)
            awaitRows(fixture, 5)
            onNodeWithContentDescription("Tasks").performClick()
            waitUntil(timeoutMillis = 10_000) { fixture.block.result.rows.size == 4 }
            showTaskWithoutStatus(fixture)
            val report = fixture.pages.getValue("Write Q4 report")
            val card = onNodeWithTag("database-card-${report.value}")
            val from = card.fetchSemanticsNode().boundsInRoot
            val to = onNodeWithTag("$BOARD_COLUMN_TAG-No value").fetchSemanticsNode().boundsInRoot
            card.performMouseInput {
                moveTo(center)
                press()
                val start = center
                val target = androidx.compose.ui.geometry.Offset(to.center.x - from.left, to.center.y - from.top)
                for (step in 1..10) moveTo(start + (target - start) * (step / 10f))
                release()
            }
            waitUntil(timeoutMillis = 10_000) { snackbars.shown.isNotEmpty() }
            assertEquals("status can’t be empty" to null, snackbars.shown.single())
            assertEquals(PropertyValue.Select(fixture.doing), fixture.value(report, fixture.status))
            // A drop on another column moves it (one step, its snackbar with Undo).
            val doneColumn = onNodeWithTag("$BOARD_COLUMN_TAG-Done").fetchSemanticsNode().boundsInRoot
            val fromNow = card.fetchSemanticsNode().boundsInRoot
            card.performMouseInput {
                moveTo(center)
                press()
                val start = center
                val target = androidx.compose.ui.geometry.Offset(doneColumn.center.x - fromNow.left, doneColumn.center.y - fromNow.top)
                for (step in 1..10) moveTo(start + (target - start) * (step / 10f))
                release()
            }
            waitUntil(timeoutMillis = 10_000) { fixture.value(report, fixture.status) == PropertyValue.Select(fixture.done) }
            waitUntil(timeoutMillis = 5_000) { snackbars.shown.size == 2 }
            assertEquals("“Write Q4 report”: status → Done" to "Undo", snackbars.shown.last())
        }
    }

    /**
     * D10.1: the settings dialog's Done writes `diffViewConfig + diffBlockHeight` as one operation, one undo step named
     * "Edit view (By kind)"; Ctrl+Z takes back both and its snackbar reads "Undone: Edit view (By kind)".
     */
    @Test
    fun settingsDoneIsOneNamedUndoStep() = runComposeUiTest {
        DatabasesFixture().open().use { fixture ->
            show(fixture)
            awaitRows(fixture, 5)
            val scope = UndoScope.OnPage(fixture.hostPageId)
            val stepsBefore = fixture.undoManager.undoGroups(scope).size
            onNodeWithContentDescription("Edit view").performClick()
            waitForIdle()
            runOnIdle {
                fixture.block.updateQuery { it.copy(conditions = it.conditions + Condition(fixture.field(fixture.assessment, fixture.kind), ConditionOp.Is, Operand.Literal(LangValue.Choice(fixture.oral, "oral")))) }
                fixture.block.setHeight(BlockHeight.Fixed(480))
            }
            waitForIdle()
            onNodeWithTag(SETTINGS_DONE_TAG).performClick()
            waitForIdle()
            val stored = fixture.storedConfig()!!
            assertEquals(BlockHeight.Fixed(480), stored.height)
            assertTrue((stored.views.getValue(fixture.tableSlot) as ViewSlot.Local).view.query.text.contains("oral"))
            val steps = fixture.undoManager.undoGroups(scope)
            assertEquals(stepsBefore + 1, steps.size)
            assertEquals("Edit view (By kind)", steps.last().label)
            val outcome = runBlocking { fixture.editor.undo() }
            assertEquals("Undone: Edit view (By kind)" to "Redo", io.hiki.app.ui.snackbar.labelledHistorySnackbar(outcome))
            val undone = fixture.storedConfig()!!
            assertIs<BlockHeight.Fit>(undone.height)
            assertFalse((undone.views.getValue(fixture.tableSlot) as ViewSlot.Local).view.query.text.contains("oral"))
            val redone = runBlocking { fixture.editor.redo() }
            assertEquals("Redone: Edit view (By kind)" to "Undo", io.hiki.app.ui.snackbar.labelledHistorySnackbar(redone))
            // Cancel submits nothing.
            onNodeWithContentDescription("Edit view").performClick()
            waitForIdle()
            runOnIdle { fixture.block.setHeight(BlockHeight.Fixed(300)) }
            onNodeWithTag(SETTINGS_CANCEL_TAG).performClick()
            waitForIdle()
            assertEquals(stepsBefore + 1, runBlocking { fixture.editor.flush(); fixture.undoManager.undoGroups(scope).size })
        }
    }

    /** A number cell shows its value as entered ("2.0"), like the page's properties; the edit plans with `planCellEdit`. */
    @Test
    fun numberCellKeepsItsText() = runComposeUiTest {
        DatabasesFixture().open().use { fixture ->
            show(fixture)
            awaitRows(fixture, 5)
            onNodeWithText("2.0").assertExists()
            onNodeWithText("2.0").performClick()
            waitForIdle()
            onNodeWithTag(CELL_EDITOR_TAG).performTextReplacement("3.50")
            onNodeWithTag(CELL_EDITOR_TAG).performKeyInput { pressKey(Key.Enter) }
            val oral = fixture.pages.getValue("Oral exam")
            waitUntil(timeoutMillis = 10_000) { fixture.value(oral, fixture.grade) == PropertyValue.Number("3.50") }
            waitUntil(timeoutMillis = 10_000) { runCatching { onNodeWithText("3.50").assertExists() }.isSuccess }
            assertEquals("Edit grade", fixture.undoManager.undoGroups(UndoScope.OnPage(fixture.hostPageId)).last().label)
        }
    }
}
