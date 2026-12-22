package io.hiki.app.types

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.properties.PropertyPrimitive
import io.hiki.app.properties.TypeChoiceKey
import io.hiki.app.sidebar.HistoryOutcome
import io.hiki.app.theme.HikiTheme
import io.hiki.app.ui.TrackInputModality
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.ValueType
import io.hiki.core.model.shareKey
import io.hiki.core.operations.Change
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Groups are containers in the type editor (VISION.md §3, 2026-11-15): Group properties have no "Can be empty", and
 * converting a property with values to Group asks what happens to them: each of the three choices applies through the
 * real store and the workspace's Undo restores the property and its values.
 */
@OptIn(ExperimentalTestApi::class)
class GroupConversionUiTest {
    private var fixture: TypesFixture? = null

    @AfterTest
    fun cleanUp() {
        fixture?.close()
    }

    /**
     * Book's screen. [sessionEditing]: through the session's type editor (the workspace's undo history, as the app
     * does), for the conversions that are undone; else [NestedTypes]' own.
     */
    private fun ComposeUiTest.show(sessionEditing: Boolean = false): Pair<NestedTypes, TypeScreenState> {
        val opened = TypesFixture().open().also { fixture = it }
        val nested = NestedTypes(opened).open()
        val state = if (sessionEditing) {
            val editing = opened.types
            runBlocking {
                withTimeout(5_000) { while (editing.registry?.property(nested.num.id) == null) delay(5) }
                val screen = editing.screen(opened.book, opened.scope)
                withTimeout(5_000) { while (screen.pages == null || screen.type == null) delay(5) }
                screen
            }
        } else {
            nested.screen()
        }
        setContent {
            HikiTheme(darkTheme = false) {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    TrackInputModality {
                        Box(Modifier.size(900.dp, 1400.dp)) {
                            TypeScreen(
                                state = state,
                                focusName = false,
                                onOpenPage = {},
                                onOpenType = {},
                                onGone = {},
                                horizontalPadding = 40.dp,
                                topPadding = 8.dp,
                                compact = false,
                                touch = false,
                            )
                        }
                    }
                }
            }
        }
        waitForIdle()
        return nested to state
    }

    private fun ComposeUiTest.awaitTag(tag: String) {
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun ComposeUiTest.retypeEditionToGroup(state: TypeScreenState) {
        val edition = state.properties.first { it.name == "edition" }
        runOnIdle { state.requestRetype(edition, TypeChoiceKey.Primitive(PropertyPrimitive.Group)) }
        waitUntil(timeoutMillis = 5_000) { state.dialog != null }
        awaitTag(TypesTestTags.CONVERT_GROUP_DIALOG)
    }

    @Test
    fun groupPropertiesHaveNoCanBeEmpty() = runComposeUiTest {
        val (nested, _) = show()
        // Even a Group stored with mayBeEmpty (from before) shows no marker.
        runBlocking { nested.fixture.store.writer.submit(listOf(Change.PropertySetMayBeEmpty(nested.ka, true))) }
        waitUntil(timeoutMillis = 5_000) { nested.registry().property(nested.ka)?.mayBeEmpty == true }
        waitForIdle()
        onNodeWithTag(TypesTestTags.marker("ka", "empty"), useUnmergedTree = true).assertDoesNotExist()
        // A child that may be empty keeps its marker.
        onNodeWithTag(TypesTestTags.marker("issued", "empty"), useUnmergedTree = true).assertExists()
        // Expanded: a top-level group has no switch, a child leaf has it.
        onNodeWithTag(TypesTestTags.property("ka")).performScrollTo().performClick()
        awaitTag(TypesTestTags.removeProperty("ka"))
        onNodeWithTag(TypesTestTags.switch("ka", "preview")).assertExists()
        onNodeWithTag(TypesTestTags.switch("ka", "empty")).assertDoesNotExist()
        onNodeWithTag(TypesTestTags.property("issued")).performScrollTo().performClick()
        awaitTag(TypesTestTags.removeProperty("issued"))
        onNodeWithTag(TypesTestTags.switch("issued", "empty")).assertExists()
    }

    @Test
    fun aChildGroupHasNoCanBeEmptyEither() = runComposeUiTest {
        val (nested, state) = show()
        runBlocking {
            val first = nested.registry().liveChildren(nested.ka).maxOf { it.position }
            // A Group is never created "may be empty" (apply rejects it), but the flag can still be stored afterwards
            // (a race with a retype, or an older client): it must not show either.
            val office = PropertyId.generate()
            nested.fixture.store.writer.submit(
                listOf(
                    Change.PropertyCreateChild(office, nested.ka, "office", ValueType.Group, position = io.hiki.core.ordering.FractionalIndex.between(first, null)),
                    Change.PropertySetMayBeEmpty(office, true),
                ),
            )
        }
        waitUntil(timeoutMillis = 5_000) { state.registry?.liveChildren(nested.ka)?.any { it.name == "office" } == true }
        waitForIdle()
        onNodeWithTag(TypesTestTags.marker("office", "empty"), useUnmergedTree = true).assertDoesNotExist()
        onNodeWithTag(TypesTestTags.property("office")).performScrollTo().performClick()
        awaitTag(TypesTestTags.removeProperty("office"))
        onNodeWithTag(TypesTestTags.switch("office", "preview")).assertExists()
        onNodeWithTag(TypesTestTags.switch("office", "empty")).assertDoesNotExist()
    }

    @Test
    fun convertingToGroupOffersThreeChoicesMovesAndUndoes() = runComposeUiTest {
        val (nested, state) = show(sessionEditing = true)
        retypeEditionToGroup(state)
        val dialog = state.dialog as TypeDialog.ConvertToGroup
        assertEquals("edition text", dialog.defaultSubpropertyName)
        // The four texts and the explicit empties (Ficciones, The Odyssey), shown as "Empty" (not quoted).
        assertEquals(6, dialog.rows.size)
        assertEquals(2, dialog.rows.count { it.isEmpty })
        onNodeWithText("Change “edition” to Group?").assertExists()
        onNodeWithText("6 pages have a value for “edition”. A group holds subproperties, not a value: what should happen to them?").assertExists()
        assertEquals(2, onAllNodes(inConvertDialog("Empty"), useUnmergedTree = true).fetchSemanticsNodes().size)
        onNode(inConvertDialog("“Empty”"), useUnmergedTree = true).assertDoesNotExist()
        // Moving is preselected, its name proposed; every page's value says where it goes, the empties too.
        onNodeWithTag(TypesTestTags.groupValuesOption(GroupValuesOption.MoveIntoSubproperty)).assertIsSelected()
        onNode(hasTestTag(TypesTestTags.GROUP_VALUES_NAME) and hasText("edition text", substring = true), useUnmergedTree = true).assertExists()
        assertEquals(6, onAllNodesWithText("in “edition text”").fetchSemanticsNodes().size)
        // The other two choices change the dry run, for the empties too.
        onNodeWithTag(TypesTestTags.groupValuesOption(GroupValuesOption.KeepAside)).performScrollTo().performClick()
        assertEquals(6, onAllNodesWithText("kept aside").fetchSemanticsNodes().size)
        onNodeWithTag(TypesTestTags.groupValuesOption(GroupValuesOption.Delete)).performScrollTo().performClick()
        assertEquals(6, onAllNodesWithText("deleted").fetchSemanticsNodes().size)
        // Back to moving, under another name: the conversion moves every value into it.
        onNodeWithTag(TypesTestTags.groupValuesOption(GroupValuesOption.MoveIntoSubproperty)).performScrollTo().performClick()
        onNode(hasTestTag(TypesTestTags.GROUP_VALUES_NAME)).performTextReplacement("shelf mark")
        waitForIdle()
        confirm()
        assertNull(state.dialog)
        val fixture = nested.fixture
        val edition = fixture.seeded("Book.edition")
        fixture.awaitStore { fixture.registry().property(edition)?.valueType == ValueType.Group }
        val shelfMark = fixture.registry().liveChildren(edition).single()
        assertEquals("shelf mark" to ValueType.Text, shelfMark.name to shelfMark.valueType)
        fixture.awaitStore { nestedEditionValue(fixture, "Dune") == PropertyValue.Text("2nd") && topLevelEditionValue(fixture, "Dune") == null }
        // The empties moved too.
        val ficciones = fixture.pageId("Ficciones")
        fixture.awaitStore {
            fixture.liveValues().any { it.pageId == ficciones && it.path.parent?.isRoot == false && it.value == PropertyValue.Empty }
        }
        undoAndAwaitRestored(fixture)
    }

    @Test
    fun keepingAsideAppliesAndUndoes() = runComposeUiTest {
        val (nested, state) = show(sessionEditing = true)
        retypeEditionToGroup(state)
        onNodeWithTag(TypesTestTags.groupValuesOption(GroupValuesOption.KeepAside)).performScrollTo().performClick()
        confirm()
        val fixture = nested.fixture
        val edition = fixture.seeded("Book.edition")
        fixture.awaitStore { fixture.registry().property(edition)?.valueType == ValueType.Group }
        assertEquals(emptyList(), fixture.registry().liveChildren(edition))
        // Unconverted, where it was: Dune is incomplete until someone looks at it.
        assertEquals(PropertyValue.Text("2nd"), topLevelEditionValue(fixture, "Dune"))
        undoAndAwaitRestored(fixture)
    }

    @Test
    fun deletingAppliesAndUndoes() = runComposeUiTest {
        val (nested, state) = show(sessionEditing = true)
        retypeEditionToGroup(state)
        onNodeWithTag(TypesTestTags.groupValuesOption(GroupValuesOption.Delete)).performScrollTo().performClick()
        confirm()
        val fixture = nested.fixture
        val edition = fixture.seeded("Book.edition")
        fixture.awaitStore { fixture.registry().property(edition)?.valueType == ValueType.Group }
        fixture.awaitStore { fixture.liveValues().none { it.value == PropertyValue.Text("2nd") } }
        undoAndAwaitRestored(fixture)
    }

    @Test
    fun aPropertyHoldingOnlyEmptiesAsksToo() = runComposeUiTest {
        val (nested, state) = show(sessionEditing = true)
        val fixture = nested.fixture
        val edition = fixture.registry().property(fixture.seeded("Book.edition"))!!
        runBlocking {
            fixture.store.writer.submit(
                EDITIONS.keys.map { title ->
                    val path = io.hiki.core.model.ValuePath.of(edition.slotSegment)
                    val version = fixture.liveValues().first { it.pageId == fixture.pageId(title) && it.path == path }.version
                    Change.ValueSet(fixture.pageId(title), path, PropertyValue.Empty, baseVersion = version)
                },
            )
        }
        fixture.awaitStore { fixture.liveValues().count { it.value == PropertyValue.Empty } >= 6 }
        retypeEditionToGroup(state)
        val dialog = state.dialog as TypeDialog.ConvertToGroup
        assertEquals(6, dialog.rows.size)
        assertTrue(dialog.rows.all { it.isEmpty })
        assertEquals(6, onAllNodes(inConvertDialog("Empty"), useUnmergedTree = true).fetchSemanticsNodes().size)
        assertEquals(ValueType.Text, fixture.registry().property(edition.id)?.valueType, "nothing applied yet")
    }

    @Test
    fun aBlankNameShowsAnInlineErrorAndDisablesTheConfirmButton() = runComposeUiTest {
        val (_, state) = show(sessionEditing = true)
        retypeEditionToGroup(state)
        onNodeWithTag(TypesTestTags.GROUP_VALUES_NAME_ERROR, useUnmergedTree = true).assertDoesNotExist()
        onNodeWithTag(TypesTestTags.GROUP_VALUES_CONFIRM).assertIsEnabled()
        onNode(hasTestTag(TypesTestTags.GROUP_VALUES_NAME)).performTextReplacement("  ")
        waitForIdle()
        onNodeWithTag(TypesTestTags.GROUP_VALUES_NAME_ERROR, useUnmergedTree = true).assertTextEquals("Enter a name for the subproperty.")
        onNodeWithTag(TypesTestTags.GROUP_VALUES_CONFIRM).assertIsNotEnabled()
        // Another option doesn't need the name: no error, confirmable.
        onNodeWithTag(TypesTestTags.groupValuesOption(GroupValuesOption.KeepAside)).performScrollTo().performClick()
        onNodeWithTag(TypesTestTags.GROUP_VALUES_NAME_ERROR, useUnmergedTree = true).assertDoesNotExist()
        onNodeWithTag(TypesTestTags.GROUP_VALUES_CONFIRM).assertIsEnabled()
    }

    @Test
    fun aTakenNameShowsAnInlineErrorAndDisablesTheConfirmButton() = runComposeUiTest {
        // The group's subproperties (here "num", one that comes back) and, in the sync conflict, the refused one.
        val choice = GroupValuesChoiceState("edition text", GroupValuesOption.entries.toSet(), takenNames = setOf("num"), refusedName = "code")
        setContent {
            HikiTheme(darkTheme = false) {
                androidx.compose.material3.AlertDialog(
                    onDismissRequest = {},
                    text = { GroupValuesContent(choice, groupValuesIntro("edition", 1), listOf(GroupValuesRow("Dune", "2nd"))) },
                    confirmButton = {
                        DialogActions({}, "Change type" to {}, confirmEnabled = choice.choice != null, confirmTag = TypesTestTags.GROUP_VALUES_CONFIRM)
                    },
                )
            }
        }
        onNodeWithTag(TypesTestTags.GROUP_VALUES_CONFIRM).assertIsEnabled()
        for ((name, error) in listOf(
            "Num" to "There’s already a subproperty called “Num”.",
            "code" to "“code” is being added too. Choose another name.",
            "" to "Enter a name for the subproperty.",
        )) {
            onNode(hasTestTag(TypesTestTags.GROUP_VALUES_NAME)).performTextReplacement(name)
            waitForIdle()
            onNodeWithTag(TypesTestTags.GROUP_VALUES_NAME_ERROR, useUnmergedTree = true).assertTextEquals(error)
            onNodeWithTag(TypesTestTags.GROUP_VALUES_CONFIRM).assertIsNotEnabled()
            assertNull(choice.choice, name)
        }
        onNode(hasTestTag(TypesTestTags.GROUP_VALUES_NAME)).performTextReplacement("shelf mark")
        waitForIdle()
        onNodeWithTag(TypesTestTags.GROUP_VALUES_NAME_ERROR, useUnmergedTree = true).assertDoesNotExist()
        onNodeWithTag(TypesTestTags.GROUP_VALUES_CONFIRM).assertIsEnabled()
        assertEquals(GroupValuesChoice.MoveIntoSubproperty("shelf mark"), choice.choice)
    }

    @Test
    fun theSnackbarCountsOnlyTheValuesThatMoved() = runComposeUiTest {
        val (nested, state) = show(sessionEditing = true)
        val fixture = nested.fixture
        val edition = fixture.seeded("Book.edition")
        // Shareable, and Dune's shared group key holds a text already: Dune's value can't move there, it stays aside.
        runBlocking {
            fixture.store.writer.submit(io.hiki.core.properties.planSetShareable(edition, true))
            fixture.store.awaitIdle()
            fixture.store.writer.submit(
                listOf(
                    Change.ValueSet(
                        fixture.pageId("Dune"),
                        io.hiki.core.model.ValuePath.of(io.hiki.core.model.PathSegment.Shared("edition", ValueType.Group.shareKey)),
                        PropertyValue.Text("taken"),
                    ),
                ),
            )
            fixture.store.awaitIdle()
        }
        waitUntil(timeoutMillis = 5_000) { state.properties.firstOrNull { it.name == "edition" }?.shareable == true }
        retypeEditionToGroup(state)
        val dialog = state.dialog as TypeDialog.ConvertToGroup
        assertEquals(listOf("Dune"), dialog.rows.filter { !it.canMove }.map { it.pageTitle })
        onNode(inConvertDialog("kept aside"), useUnmergedTree = true).assertExists()
        confirm()
        val message = runBlocking { withTimeout(5_000) { fixture.types.messages.first() } }
        assertEquals("“edition” is now a Group. Its 5 values moved into “edition text”, 1 kept aside.", message.text)
    }

    /** [text] inside the conversion dialog. */
    private fun inConvertDialog(text: String) = hasText(text) and hasAnyAncestor(hasTestTag(TypesTestTags.CONVERT_GROUP_DIALOG))

    private fun ComposeUiTest.confirm() {
        onNode(hasText("Change type") and hasAnyAncestor(hasTestTag(TypesTestTags.CONVERT_GROUP_DIALOG))).performClick()
        waitForIdle()
    }

    /** `edition`'s value on [title] at the top level (where it is as Text, or kept aside), or null. */
    private fun topLevelEditionValue(fixture: TypesFixture, title: String): PropertyValue? {
        val pageId = fixture.pageId(title)
        return fixture.liveValues().firstOrNull {
            it.pageId == pageId && it.path.parent?.isRoot == true && it.value == PropertyValue.Text(EDITIONS.getValue(title))
        }?.value
    }

    /** `edition`'s old value on [title] one level down (moved into the new subproperty), or null. */
    private fun nestedEditionValue(fixture: TypesFixture, title: String): PropertyValue? {
        val pageId = fixture.pageId(title)
        return fixture.liveValues().firstOrNull {
            it.pageId == pageId && it.path.parent?.isRoot == false && it.value == PropertyValue.Text(EDITIONS.getValue(title))
        }?.value
    }

    /** The workspace's Undo (as Ctrl+Z on the type screen): `edition` is Text again with its values where they were. */
    private fun undoAndAwaitRestored(fixture: TypesFixture) {
        val edition = fixture.seeded("Book.edition")
        runBlocking { fixture.store.awaitIdle() }
        assertIs<HistoryOutcome.Applied>(runBlocking { fixture.session.controller.undo() })
        fixture.awaitStore {
            fixture.registry().property(edition)?.valueType == ValueType.Text &&
                EDITIONS.all { (title, value) -> fixture.value(fixture.pageId(title), fixture.registry().property(edition)!!) == PropertyValue.Text(value) }
        }
        assertEquals(emptyList(), fixture.registry().liveChildren(edition).map { it.name })
    }

    private companion object {
        /** The seeded editions ([TypesFixture]). */
        val EDITIONS = mapOf("The Hobbit" to "2", "Dune" to "2nd", "Neuromancer" to "1", "Sapiens" to "first")
    }
}
