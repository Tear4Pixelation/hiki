package io.hiki.app.properties

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.SnackbarDuration
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.moveTo
import androidx.compose.ui.test.click
import androidx.compose.ui.test.rightClick
import androidx.compose.ui.test.withKeyDown
import io.hiki.app.ui.FocusIndicatorVisible
import io.hiki.app.ui.TrackInputModality
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.sidebar.HistoryOutcome
import io.hiki.app.theme.HikiTheme
import io.hiki.app.ui.snackbar.HikiSnackbars
import io.hiki.app.ui.snackbar.LocalHikiSnackbars
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The page properties in a real (headless desktop) composition over a real store: the spec's key flows. */
@OptIn(ExperimentalTestApi::class)
class PagePropertiesUiTest {
    private var fixture: PropertiesFixture? = null

    @AfterTest
    fun cleanUp() {
        fixture?.close()
    }

    /** Records the snackbars the section asks for; acts only on those whose action is [actOn] (as if clicked). */
    private class RecordingSnackbars(private val fixture: PropertiesFixture, private val actOn: String?) : HikiSnackbars {
        val messages = CopyOnWriteArrayList<String>()

        override suspend fun show(message: String, actionLabel: String?, duration: SnackbarDuration): Boolean {
            messages += if (actionLabel == null) message else "$message [$actionLabel]"
            return actionLabel != null && actionLabel == actOn
        }

        override fun runHistoryStep(step: suspend () -> HistoryOutcome) {
            fixture.sessionScope.launch { step() }
        }
    }

    private fun ComposeUiTest.show(
        actOn: String? = null,
        content: PropertiesFixture.Content = PropertiesFixture.Content.Full,
    ): Pair<PropertiesFixture, RecordingSnackbars> {
        val opened = PropertiesFixture(content = content).open().also { fixture = it }
        val snackbars = RecordingSnackbars(opened, actOn)
        setContent {
            HikiTheme(darkTheme = false) {
                CompositionLocalProvider(LocalHikiSnackbars provides snackbars, LocalReducedMotion provides false) {
                    TrackInputModality {
                        Column(Modifier.size(760.dp, 700.dp).verticalScroll(rememberScrollState()).padding(16.dp)) { PagePropertiesSection(opened.properties) }
                    }
                }
            }
        }
        waitForIdle()
        return opened to snackbars
    }

    private fun ComposeUiTest.expand() {
        onNodeWithTag(PropertiesTestTags.PROPERTIES_LINE).performClick()
        waitForIdle()
        onNodeWithTag(PropertiesTestTags.BODY).assertExists()
    }

    private fun ComposeUiTest.settle(fixture: PropertiesFixture, condition: () -> Boolean) {
        waitUntil(timeoutMillis = 5_000) {
            fixture.awaitLoaded()
            condition()
        }
        // Once more after the condition holds: a write that landed between the reload above and the condition's read
        // (e.g. a snackbar action run on the session scope) is in the store but not yet in the shown properties.
        fixture.awaitLoaded()
        waitForIdle()
    }

    @Test
    fun opensCollapsedWithThePreviewAndExpandsAndCollapses() = runComposeUiTest {
        val (fixture, _) = show()
        assertFalse(fixture.properties.expanded)
        onNodeWithTag(PropertiesTestTags.BODY).assertDoesNotExist()
        onNodeWithTag(PropertiesTestTags.PREVIEW).assertExists()
        // The type chips are visible while collapsed.
        onNodeWithTag(PropertiesTestTags.typeChip("Book")).assertExists()
        onNodeWithTag(PropertiesTestTags.typeChip("Task")).assertExists()

        expand()
        assertTrue(fixture.properties.expanded)
        onNodeWithTag(PropertiesTestTags.row("author")).assertExists()
        onNodeWithTag(PropertiesTestTags.row("formats")).assertExists()
        onNodeWithText("Own properties").assertExists()
        // Once expanded, the preview is gone (it traded its height with the body).
        onNodeWithTag(PropertiesTestTags.PREVIEW).assertDoesNotExist()

        onNodeWithTag(PropertiesTestTags.PROPERTIES_LINE).performClick()
        waitForIdle()
        assertFalse(fixture.properties.expanded)
        onNodeWithTag(PropertiesTestTags.BODY).assertDoesNotExist()
        onNodeWithTag(PropertiesTestTags.PREVIEW).assertExists()
    }

    private val focusRingShown = SemanticsMatcher.expectValue(FocusIndicatorVisible, true)
    private val focusRingHidden = SemanticsMatcher.expectValue(FocusIndicatorVisible, false)

    private fun hasClickLabel(label: String) = SemanticsMatcher("click label \"$label\"") { node ->
        node.config.getOrNull(SemanticsActions.OnClick)?.label == label
    }

    @Test
    fun aClickShowsNoFocusRingButKeyboardFocusDoes() = runComposeUiTest {
        val (fixture, _) = show()
        val line = onNodeWithTag(PropertiesTestTags.PROPERTIES_LINE)
        // A mouse click focuses the line (desktop) but draws no ring.
        line.performMouseInput { click() }
        waitForIdle()
        line.assertIsFocused()
        line.assert(focusRingHidden)

        // Tab moves on (into the body the click expanded); Shift+Tab comes back to the line, now with the ring.
        line.performKeyInput { pressKey(Key.Tab) }
        waitForIdle()
        onNode(isFocused()).performKeyInput { withKeyDown(Key.ShiftLeft) { pressKey(Key.Tab) } }
        waitForIdle()
        line.assertIsFocused()
        line.assert(focusRingShown)

        // The chevron of an instance row and "+ Add type": a click hides the ring again.
        assertTrue(fixture.properties.expanded)
        onNode(hasClickLabel("Open") and hasAnyAncestor(hasTestTag(PropertiesTestTags.row("review")))).performMouseInput { click() }
        waitForIdle()
        // Opened: the same chevron now offers "Close".
        val chevron = onNode(hasClickLabel("Close") and hasAnyAncestor(hasTestTag(PropertiesTestTags.row("review"))))
        chevron.assertIsFocused()
        chevron.assert(focusRingHidden)
        val addType = onNodeWithTag(PropertiesTestTags.ADD_TYPE)
        addType.performMouseInput { click() }
        waitForIdle()
        addType.assert(focusRingHidden)
    }

    @Test
    fun editingATextValueWritesItAndUndoRestoresIt() = runComposeUiTest {
        val (fixture, _) = show()
        expand()
        val field = onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag(PropertiesTestTags.value("author"))))
        field.performClick()
        field.performTextReplacement("Bilbo Baggins")
        field.performKeyInput { pressKey(Key.Enter) }
        settle(fixture) { fixture.value(fixture.path(fixture.author)) == PropertyValue.Text("Bilbo Baggins") }

        val outcome = runBlocking { fixture.editor.undo() }
        assertTrue(outcome is HistoryOutcome.Applied)
        settle(fixture) { fixture.value(fixture.path(fixture.author)) == PropertyValue.Text("J. R. R. Tolkien") }
        onNode(hasSetTextAction() and hasText("J. R. R. Tolkien")).assertExists()
    }

    @Test
    fun aNonNumberIsRejectedWithASnackbar() = runComposeUiTest {
        val (fixture, snackbars) = show()
        expand()
        val field = onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag(PropertiesTestTags.value("pages"))))
        field.performClick()
        field.performTextReplacement("many")
        field.performKeyInput { pressKey(Key.Enter) }
        waitUntil(timeoutMillis = 5_000) { snackbars.messages.isNotEmpty() }
        assertEquals("“many” isn’t a number.", snackbars.messages.single())
        assertEquals(PropertyValue.Number("310"), fixture.value(fixture.path(fixture.pages)))
    }

    @Test
    fun theCheckboxToggles() = runComposeUiTest {
        val (fixture, _) = show()
        expand()
        onNode(isToggleable() and hasAnyAncestor(hasTestTag(PropertiesTestTags.value("done")))).performClick()
        settle(fixture) { fixture.value(fixture.path(fixture.done)) == PropertyValue.Checkbox(true) }
    }

    @Test
    fun addingAPropertyNeedsANameAndATypeThenFocusesItsValue() = runComposeUiTest {
        val (fixture, _) = show()
        expand()
        onNodeWithTag(PropertiesTestTags.ADD_PROPERTY).performScrollTo().performClick()
        waitForIdle()
        assertNotNull(fixture.properties.addDraft, "the add row stays open once composed")
        onNodeWithTag(PropertiesTestTags.ADD_CONFIRM).assertExists()
        onNodeWithTag(PropertiesTestTags.ADD_NAME).performTextInput("rating")
        waitForIdle()
        // Enter with no type yet opens the type dropdown (spec "Order of steps").
        onNodeWithTag(PropertiesTestTags.ADD_NAME).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        onNodeWithTag(PropertiesTestTags.TYPE_DROPDOWN).assertExists()
        onNode(hasText("Number") and hasAnyAncestor(hasTestTag(PropertiesTestTags.TYPE_DROPDOWN))).performClick()
        waitForIdle()
        onNodeWithTag(PropertiesTestTags.TYPE_DROPDOWN).assertDoesNotExist()
        val draft = assertNotNull(fixture.properties.addDraft, "picking a type keeps the add row open")
        assertEquals(TypeChoiceKey.Primitive(PropertyPrimitive.Number), draft.choice)
        assertTrue(draft.isReady)
        onNodeWithTag(PropertiesTestTags.ADD_CONFIRM).performClick()
        waitForIdle()
        assertNull(fixture.properties.addDraft, "Add closes the add row")
        val rating = ValuePath.of(PathSegment.Name("rating"))
        settle(fixture) { fixture.value(rating) == PropertyValue.Empty }
        onNodeWithTag(PropertiesTestTags.row("rating")).assertExists()
        assertNull(fixture.properties.addDraft)
        // The new property's value takes the chosen type: typing a number stores a number.
        val field = onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag(PropertiesTestTags.value("rating"))))
        field.performTextInput("4")
        field.performKeyInput { pressKey(Key.Enter) }
        settle(fixture) { fixture.value(rating) == PropertyValue.Number("4") }
    }

    /** A row anywhere in the own properties' tree (subproperties included). */
    private fun PropertiesFixture.ownRow(path: ValuePath): PropertyRow? {
        fun find(rows: List<PropertyRow>): PropertyRow? = rows.firstNotNullOfOrNull { row -> if (row.path == path) row else find(row.children) }
        return find(properties.view?.own.orEmpty())
    }

    @Test
    fun aRightClickOnARowOpensTheSameMenuAsMore() = runComposeUiTest {
        show()
        expand()
        onNodeWithTag(PropertiesTestTags.row("loan")).performScrollTo().performMouseInput { rightClick(center) }
        waitForIdle()
        onNodeWithText("Add subproperty").assertExists()
    }

    @Test
    fun aSubpropertyNeedsANameAndATypeInTheGroupsAddRow() = runComposeUiTest {
        val (fixture, _) = show()
        expand()
        val loan = ValuePath.of(PathSegment.Name("loan"))
        onNodeWithTag(PropertiesTestTags.more("loan")).performScrollTo().performClick()
        waitForIdle()
        onNodeWithText("Add subproperty").performClick()
        waitForIdle()
        // The own properties' add row, inside the group's surface, not a renamed text child.
        assertEquals(loan, fixture.properties.addDraft?.parent)
        assertNull(fixture.properties.renamingPath)
        val inGroup = hasAnyAncestor(hasTestTag(PropertiesTestTags.children("loan")))
        onNode(hasTestTag(PropertiesTestTags.ADD_NAME) and inGroup).assertExists()
        onNode(hasTestTag(PropertiesTestTags.ADD_TYPE_FIELD) and inGroup).assertExists()
        onNodeWithTag(PropertiesTestTags.ADD_CONFIRM).assertIsNotEnabled()
        onNodeWithTag(PropertiesTestTags.ADD_NAME).performTextInput("returned")
        waitForIdle()
        // A name alone is not enough: Add waits for the type.
        onNodeWithTag(PropertiesTestTags.ADD_CONFIRM).assertIsNotEnabled()
        onNodeWithTag(PropertiesTestTags.ADD_NAME).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        onNode(hasText("Date") and hasAnyAncestor(hasTestTag(PropertiesTestTags.TYPE_DROPDOWN))).performClick()
        waitForIdle()
        onNodeWithTag(PropertiesTestTags.ADD_CONFIRM).assertIsEnabled().performClick()
        waitForIdle()
        assertNull(fixture.properties.addDraft)
        val returned = loan.child(PathSegment.Name("returned"))
        settle(fixture) { fixture.ownRow(returned) != null }
        assertEquals(PropertyValue.Empty, fixture.value(returned))
        assertEquals(ValueType.Date, fixture.ownRow(returned)!!.valueType)
        onNodeWithTag(PropertiesTestTags.row("returned")).assertExists()

        // Any type works below a group: a select, a list, a group, and a child of that group.
        val contact = loan.child(PathSegment.Name("contact"))
        val additions = listOf(
            Triple(loan, "status", PropertyPrimitive.Select),
            Triple(loan, "notes", PropertyPrimitive.List),
            Triple(loan, "contact", PropertyPrimitive.Group),
        )
        for ((parent, name, primitive) in additions) {
            runOnIdle {
                fixture.properties.startAdding(parent)
                val draft = fixture.properties.addDraft!!
                draft.name.edit { append(name) }
                draft.choice = TypeChoiceKey.Primitive(primitive)
                fixture.properties.confirmAdding()
            }
            settle(fixture) { fixture.ownRow(parent.child(PathSegment.Name(name))) != null }
        }
        runOnIdle {
            fixture.properties.startAdding(contact)
            val draft = fixture.properties.addDraft!!
            draft.name.edit { append("phone") }
            draft.choice = TypeChoiceKey.Primitive(PropertyPrimitive.Text)
            fixture.properties.confirmAdding()
        }
        val phone = contact.child(PathSegment.Name("phone"))
        settle(fixture) { fixture.ownRow(phone) != null }
        assertEquals(ValueType.Select(emptyList()), fixture.ownRow(loan.child(PathSegment.Name("status")))!!.valueType)
        assertEquals(PropertyValue.ListValue, fixture.value(loan.child(PathSegment.Name("notes"))))
        assertEquals(PropertyValue.Group, fixture.value(contact))
        assertEquals(ValueType.Text, fixture.ownRow(phone)!!.valueType)
        assertEquals(PropertyValue.Empty, fixture.value(phone))
        // A taken name in the same group is refused.
        runOnIdle {
            fixture.properties.startAdding(loan)
            val draft = fixture.properties.addDraft!!
            draft.name.edit { append("from") }
            draft.choice = TypeChoiceKey.Primitive(PropertyPrimitive.Text)
            fixture.properties.confirmAdding()
            assertNotNull(fixture.properties.addDraft, "a taken name keeps the add row open")
        }
    }

    @Test
    fun removingATypeWithValuesAsksAndKeepKeepsThem() = runComposeUiTest {
        val (fixture, snackbars) = show()
        onNodeWithTag(PropertiesTestTags.removeType("Task")).performClick()
        waitForIdle()
        onNodeWithTag(PropertiesTestTags.REMOVE_TYPE_DIALOG).assertExists()
        onNodeWithText("Remove “Task” from this page?").assertExists()
        onNodeWithText("Keep values").performClick()
        settle(fixture) { !fixture.isMember(fixture.task) }
        onNodeWithTag(PropertiesTestTags.REMOVE_TYPE_DIALOG).assertDoesNotExist()
        // Kept: the values are still there, now the page's own.
        assertEquals(PropertyValue.Checkbox(false), fixture.value(fixture.path(fixture.done)))
        assertNotNull(fixture.properties.view?.own?.firstOrNull { it.name == "priority" })
        waitUntil(timeoutMillis = 5_000) { snackbars.messages.isNotEmpty() }
        assertEquals("Removed Task. Kept 3 values as own properties. [Undo]", snackbars.messages.single())
        onNodeWithTag(PropertiesTestTags.typeChip("Task")).assertDoesNotExist()
    }

    @Test
    fun removingATypeWithoutValuesNeedsNoDialog() = runComposeUiTest {
        val (fixture, snackbars) = show()
        runBlocking { fixture.store.writer.submit(listOf(io.hiki.core.operations.Change.PageAddType(fixture.pageId, fixture.person))) }
        settle(fixture) { fixture.properties.view?.chips?.any { it.name == "Person" } == true }
        onNodeWithTag(PropertiesTestTags.removeType("Person")).performClick()
        waitForIdle()
        onNodeWithTag(PropertiesTestTags.REMOVE_TYPE_DIALOG).assertDoesNotExist()
        settle(fixture) { !fixture.isMember(fixture.person) }
        waitUntil(timeoutMillis = 5_000) { snackbars.messages.isNotEmpty() }
        assertEquals("Removed Person. [Undo]", snackbars.messages.single())
    }

    @Test
    fun anIncompletePageShowsTheBadgeAndTheChipWarning() = runComposeUiTest {
        val (fixture, _) = show()
        onNodeWithTag(PropertiesTestTags.BADGE, useUnmergedTree = true).assertExists()
        onNodeWithTag(PropertiesTestTags.typeChipWarning("Task")).assertExists()
        onNodeWithTag(PropertiesTestTags.typeChipWarning("Book")).assertDoesNotExist()
        expand()
        onNodeWithText("1 missing").assertExists()

        // Setting Task.due completes the page: badge and warning go away.
        runBlocking {
            fixture.store.writer.submit(
                listOf(io.hiki.core.operations.Change.ValueSet(fixture.pageId, fixture.path(fixture.taskDue), PropertyValue.Date("2026-11-30"))),
            )
        }
        settle(fixture) { fixture.properties.view?.issueCount == 0 }
        onNodeWithTag(PropertiesTestTags.BADGE, useUnmergedTree = true).assertDoesNotExist()
        onNodeWithTag(PropertiesTestTags.typeChipWarning("Task")).assertDoesNotExist()
    }

    private fun PropertiesFixture.tags(): List<String> = runBlocking {
        store.awaitIdle()
        store.loadPageProperties(pageId).tags
    }

    private fun PropertiesFixture.previewLines(): List<String> =
        properties.view!!.preview.map { line -> line.label + ": " + line.items.joinToString(", ") { previewText(it) } }

    private fun previewText(item: PreviewItem): String = when (item) {
        is PreviewItem.Value -> "${item.name} ${item.text}"
        is PreviewItem.Checkbox -> item.text
        is PreviewItem.Missing -> "${item.name} missing"
        is PreviewItem.Empty -> "${item.name} empty"
        is PreviewItem.Computed -> "${item.name} fx ${item.text}"
    }

    private fun PropertiesFixture.row(name: String): PropertyRow =
        properties.view!!.let { view -> view.types.flatMap { it.rows } + view.own }.first { it.name == name }

    /** Waits on the test thread (not the compose clock) until [condition] holds after the store has settled. */
    private fun pollUntil(fixture: PropertiesFixture, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 5_000
        while (true) {
            fixture.awaitLoaded()
            if (condition()) return
            check(System.currentTimeMillis() < deadline) { "timed out" }
            Thread.sleep(10)
        }
    }

    @Test
    fun aPageWithoutPropertiesShowsTheLightRowThenTheContainerAfterAdding() = runComposeUiTest {
        val (fixture, _) = show(content = PropertiesFixture.Content.Bare)
        assertTrue(fixture.properties.view!!.isBare)
        // No container, no tags line, no type chips: only the empty header's gap with its chips.
        onNodeWithTag(PropertiesTestTags.EMPTY_ACTIONS).assertExists()
        onNodeWithTag(PropertiesTestTags.CHIPS_AND_CONTAINER).assertDoesNotExist()
        onNodeWithTag(PropertiesTestTags.PROPERTIES_LINE).assertDoesNotExist()
        onNodeWithTag(PropertiesTestTags.TAGS_LINE).assertDoesNotExist()
        onNodeWithTag(PropertiesTestTags.ADD_TYPE).assertExists()
        onNodeWithTag(PropertiesTestTags.ADD_TAGS).assertExists()
        // Hovering reveals it in place: the section keeps its height.
        val section = onNodeWithTag(PropertiesTestTags.SECTION)
        val before = section.getBoundsInRoot()
        onNodeWithTag(PropertiesTestTags.EMPTY_ACTIONS).performMouseInput { moveTo(center) }
        waitForIdle()
        assertEquals(before, section.getBoundsInRoot())

        // "+ Add property" turns the gap into the add row (still no container).
        onNodeWithTag(PropertiesTestTags.EMPTY_ADD_PROPERTY).performMouseInput { click(center) }
        waitForIdle()
        onNode(hasTestTag(PropertiesTestTags.ADD_NAME) and hasAnyAncestor(hasTestTag(PropertiesTestTags.EMPTY_ACTIONS))).assertExists()
        onNodeWithTag(PropertiesTestTags.CHIPS_AND_CONTAINER).assertDoesNotExist()
        onNodeWithTag(PropertiesTestTags.ADD_NAME).performTextInput("note")
        runOnIdle { fixture.properties.addDraft!!.choice = TypeChoiceKey.Primitive(PropertyPrimitive.Text) }
        waitForIdle()

        // Adding brings the container in one motion: midway both are there (the row leaving, the container entering).
        mainClock.autoAdvance = false
        onNodeWithTag(PropertiesTestTags.ADD_CONFIRM).performClick()
        pollUntil(fixture) { fixture.properties.view?.isBare == false }
        mainClock.advanceTimeBy(120)
        onNodeWithTag(PropertiesTestTags.CHIPS_AND_CONTAINER).assertExists()
        onNodeWithTag(PropertiesTestTags.EMPTY_ACTIONS).assertExists()
        mainClock.autoAdvance = true
        waitForIdle()
        onNodeWithTag(PropertiesTestTags.EMPTY_ACTIONS).assertDoesNotExist()
        // Expanded, with the new property in it.
        assertTrue(fixture.properties.expanded)
        onNodeWithTag(PropertiesTestTags.row("note")).assertExists()
        assertEquals(PropertyValue.Empty, fixture.value(ValuePath.of(PathSegment.Name("note"))))
    }

    @Test
    fun noTagsTakeNoSpaceAndAddTagsOpensTheField() = runComposeUiTest {
        val (fixture, _) = show(content = PropertiesFixture.Content.NoTags)
        assertEquals(emptyList(), fixture.properties.view!!.tags)
        onNodeWithTag(PropertiesTestTags.TAGS_LINE).assertDoesNotExist()
        // The chips start right under the title's 2 dp: the empty tags line has zero height.
        val sectionTop = onNodeWithTag(PropertiesTestTags.SECTION).getBoundsInRoot().top
        val chipsTop = onNodeWithTag(PropertiesTestTags.typeChip("Book")).getBoundsInRoot().top
        assertEquals(PropertiesMetrics.TitleBottom, chipsTop - sectionTop)

        // "# Add tags" sits after "+ Add type" and opens the field in the tags line's place.
        val addType = onNodeWithTag(PropertiesTestTags.ADD_TYPE).getBoundsInRoot()
        val addTags = onNodeWithTag(PropertiesTestTags.ADD_TAGS).getBoundsInRoot()
        assertTrue(addTags.left >= addType.right, "after + Add type")
        onNodeWithTag(PropertiesTestTags.ADD_TAGS).performClick()
        waitForIdle()
        assertTrue(fixture.properties.editingTags)
        val field = onNode(hasSetTextAction())
        assertTrue(field.getBoundsInRoot().bottom <= onNodeWithTag(PropertiesTestTags.typeChip("Book")).getBoundsInRoot().top, "above the chips")
        field.performTextInput("#one two")
        field.performKeyInput { pressKey(Key.Enter) }
        settle(fixture) { fixture.tags() == listOf("one", "two") }
        onNodeWithTag(PropertiesTestTags.TAGS_LINE).assertExists()
        onNodeWithTag(PropertiesTestTags.ADD_TAGS).assertDoesNotExist()
    }

    @Test
    fun addTagsOnABarePageOpensTheFieldAndTheContainerFollows() = runComposeUiTest {
        val (fixture, _) = show(content = PropertiesFixture.Content.Bare)
        // Hidden (not clickable) until hovered or the title is focused.
        onNodeWithTag(PropertiesTestTags.ADD_TAGS).assertIsNotEnabled()
        onNodeWithTag(PropertiesTestTags.ADD_TAGS).performMouseInput { moveTo(center) }
        waitForIdle()
        onNodeWithTag(PropertiesTestTags.ADD_TAGS).assertIsEnabled()
        onNodeWithTag(PropertiesTestTags.ADD_TAGS).performMouseInput { click(center) }
        waitForIdle()
        val field = onNode(hasSetTextAction())
        field.performTextInput("idea")
        field.performKeyInput { pressKey(Key.Enter) }
        settle(fixture) { fixture.tags() == listOf("idea") }
        onNodeWithTag(PropertiesTestTags.TAGS_LINE).assertExists()
        onNodeWithTag(PropertiesTestTags.CHIPS_AND_CONTAINER).assertExists()
        onNodeWithTag(PropertiesTestTags.EMPTY_ACTIONS).assertDoesNotExist()
    }

    @Test
    fun tagsRoundTripThroughTheStoreAndUndo() = runComposeUiTest {
        val (fixture, _) = show()
        assertEquals(listOf("fantasy", "reread", "bookclub"), fixture.properties.view?.tags)
        onNodeWithTag(PropertiesTestTags.TAGS_LINE).performClick()
        waitForIdle()
        // While collapsed the tags field is the only text field.
        onNode(hasSetTextAction() and hasText("#fantasy #reread #bookclub")).assertExists()
        val field = onNode(hasSetTextAction())
        field.performTextReplacement("#fantasy, classic #fantasy  tolkien")
        field.performKeyInput { pressKey(Key.Enter) }
        settle(fixture) { fixture.tags() == listOf("fantasy", "classic", "tolkien") }
        onNodeWithText("#classic", substring = true).assertExists()

        val outcome = runBlocking { fixture.editor.undo() }
        assertTrue(outcome is HistoryOutcome.Applied)
        settle(fixture) { fixture.tags() == listOf("fantasy", "reread", "bookclub") }
        assertEquals(listOf("fantasy", "reread", "bookclub"), fixture.properties.view?.tags)
    }

    @Test
    fun previewTogglesChangeTheCollapsedPreview() = runComposeUiTest {
        val (fixture, _) = show()
        assertEquals(listOf("Book: author J. R. R. Tolkien, pages 310", "Task: not done, due missing"), fixture.previewLines())

        // Only this page: series joins Book's line here (an override, B2).
        runOnIdle { fixture.properties.togglePagePreview(fixture.row("series")) }
        settle(fixture) { fixture.previewLines().first() == "Book: author J. R. R. Tolkien, series empty, pages 310" }
        onNode(hasAnyAncestor(hasTestTag(PropertiesTestTags.PREVIEW)) and hasText("series", substring = true)).assertExists()

        // All Book pages: genre is previewed by the type (B1).
        runOnIdle { fixture.properties.toggleTypePreview(fixture.row("genre")) }
        settle(fixture) { fixture.previewLines().first() == "Book: author J. R. R. Tolkien, series empty, genre Fantasy, pages 310" }
        assertTrue(fixture.row("genre").definition!!.preview)

        // Only this page again on a previewed property hides it here, the type keeps previewing it.
        runOnIdle { fixture.properties.togglePagePreview(fixture.row("author")) }
        settle(fixture) { fixture.previewLines().first() == "Book: series empty, genre Fantasy, pages 310" }
        assertEquals(mapOf(fixture.path(fixture.series) to true, fixture.path(fixture.author) to false), fixture.properties.snapshot!!.pageOverrides)

        // All Book pages on a property this page overrides: the type's flag flips and the page follows it again.
        runOnIdle { fixture.properties.toggleTypePreview(fixture.row("author")) }
        settle(fixture) { fixture.properties.snapshot!!.pageOverrides.keys == setOf(fixture.path(fixture.series)) }
        assertFalse(fixture.row("author").definition!!.preview)
        assertEquals("Book: series empty, genre Fantasy, pages 310", fixture.previewLines().first())
    }

    @Test
    fun reAddingATypeReattachesItsValuesAndKeepSeparateMovesThemBack() = runComposeUiTest {
        val (fixture, snackbars) = show(actOn = "Keep separate")
        runOnIdle { fixture.properties.requestRemoveType(fixture.task) }
        runOnIdle { fixture.properties.confirmRemoveType(io.hiki.core.properties.OrphanedValues.Keep) }
        settle(fixture) { !fixture.isMember(fixture.task) }

        runOnIdle { fixture.properties.addType(fixture.task) }
        waitUntil(timeoutMillis = 5_000) { snackbars.messages.any { it.startsWith("Re-attached") } }
        assertEquals("Re-attached 3 values from Task [Keep separate]", snackbars.messages.last())
        // Keep separate: the values are own properties again, Task's slots have its defaults.
        val ownPriority = ValuePath.of(PathSegment.Name("priority"))
        settle(fixture) { fixture.value(ownPriority) is PropertyValue.Select }
        assertEquals(PropertyValue.Checkbox(false), fixture.value(ValuePath.of(PathSegment.Name("done"))))
        assertEquals(PropertyValue.Instance(fixture.deadline), fixture.value(ValuePath.of(PathSegment.Name("review"))))
        assertEquals(PropertyValue.Checkbox(false), fixture.value(fixture.path(fixture.done)))
        assertNull(fixture.value(fixture.path(fixture.priority)))
        assertTrue(fixture.isMember(fixture.task))
        val own = fixture.properties.view!!.own.map { it.name }
        assertTrue(own.containsAll(listOf("done", "priority", "review")), "own: $own")
        // The own priority keeps its declared select, so it still shows its label.
        assertEquals(RowDisplay.Select("High"), fixture.properties.view!!.own.first { it.name == "priority" }.display)
        // Task comes after Book again (the order the types were added).
        assertEquals(listOf("Book", "Task"), fixture.properties.view!!.chips.map { it.name })
    }

    @Test
    fun nameSuggestionsComeFromOtherPagesWithTheirUsualType() = runComposeUiTest {
        val (fixture, _) = show()
        val other = io.hiki.core.model.PageId.generate()
        runBlocking {
            fixture.store.writer.submit(
                listOf(
                    io.hiki.core.operations.Change.PageCreate(other, null, io.hiki.core.ordering.FractionalIndex.between(null, null), "Other"),
                    io.hiki.core.operations.Change.ValueSet(other, ValuePath.of(PathSegment.Name("rating")), PropertyValue.Number("5")),
                ),
            )
        }
        settle(fixture) { true }
        expand()
        onNodeWithTag(PropertiesTestTags.ADD_PROPERTY).performScrollTo().performClick()
        waitForIdle()
        onNodeWithTag(PropertiesTestTags.ADD_NAME).performTextInput("rat")
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("rating")).fetchSemanticsNodes().isNotEmpty() }
        onNode(hasText("rating")).performClick()
        waitForIdle()
        val draft = assertNotNull(fixture.properties.addDraft)
        assertEquals("rating", draft.name.text.toString())
        assertEquals(TypeChoiceKey.Primitive(PropertyPrimitive.Number), draft.choice)
        // The dropdown is ranked by use (B5): Number (used once across the collection) is not last any more.
        val ranked = fixture.properties.view!!.typeChoices.map { it.label }
        assertTrue(ranked.indexOf("Number") < ranked.indexOf("Checkbox"), "ranked: $ranked")
    }

    @Test
    fun aReservedNameIsRejected() = runComposeUiTest {
        val (fixture, snackbars) = show()
        runOnIdle {
            fixture.properties.startAdding()
            val draft = fixture.properties.addDraft!!
            draft.name.edit { append("Tags") }
            draft.choice = TypeChoiceKey.Primitive(PropertyPrimitive.Text)
            fixture.properties.confirmAdding()
        }
        waitUntil(timeoutMillis = 5_000) { snackbars.messages.isNotEmpty() }
        assertEquals("“Tags” is reserved for the page’s tags.", snackbars.messages.single())
        assertNotNull(fixture.properties.addDraft, "the add row stays open")
    }

    @Test
    fun anOwnSelectCreatesItsChoicesFromItsMenu() = runComposeUiTest {
        val (fixture, _) = show()
        expand()
        runOnIdle {
            fixture.properties.startAdding()
            val draft = fixture.properties.addDraft!!
            draft.name.edit { append("mood") }
            draft.choice = TypeChoiceKey.Primitive(PropertyPrimitive.Select)
            fixture.properties.confirmAdding()
        }
        val mood = ValuePath.of(PathSegment.Name("mood"))
        settle(fixture) { fixture.properties.view?.own?.any { it.name == "mood" } == true }
        assertEquals(ValueType.Select(emptyList()), fixture.row("mood").valueType)

        onNode(hasClickAction() and hasAnyAncestor(hasTestTag(PropertiesTestTags.value("mood")))).performScrollTo().performClick()
        waitForIdle()
        onNodeWithTag(PropertiesTestTags.CHOICE_SEARCH).performTextInput("calm")
        waitForIdle()
        onNodeWithText("Create “calm”").assertExists()
        onNodeWithTag(PropertiesTestTags.CHOICE_SEARCH).performKeyInput { pressKey(Key.Enter) }
        settle(fixture) { fixture.value(mood) is PropertyValue.Select }
        val select = fixture.row("mood").valueType as ValueType.Select
        assertEquals(listOf("calm"), select.choices.map { it.label })
        assertEquals(PropertyValue.Select(select.choices.single().id), fixture.value(mood))
        assertEquals(RowDisplay.Select("calm"), fixture.row("mood").display)
    }

    @Test
    fun anEmptyOwnNumberKeepsItsTypeAcrossAStoreReload() {
        PropertiesFixture().open().use { fixture ->
            fixture.properties.startAdding()
            val draft = fixture.properties.addDraft!!
            draft.name.edit { append("rating") }
            draft.choice = TypeChoiceKey.Primitive(PropertyPrimitive.Number)
            fixture.properties.confirmAdding()
            val rating = ValuePath.of(PathSegment.Name("rating"))
            runBlocking { withTimeout(5_000) { while (fixture.value(rating) == null) delay(10) } }

            fixture.reopen()
            assertEquals(PropertyValue.Empty, fixture.value(rating))
            val row = fixture.row("rating")
            assertEquals(ValueType.Number, row.valueType)
            assertEquals(RowDisplay.Empty, row.display)
            // Typing a number stores a number, not text.
            assertTrue(fixture.properties.commitText(row, "4"))
            fixture.awaitLoaded()
            assertEquals(PropertyValue.Number("4"), fixture.value(rating))
        }
    }

    @Test
    fun aNumberThatMayBeEmptyIsEmptiedByClearingItsTextAndBySetToEmpty() {
        PropertiesFixture().open().use { fixture ->
            val pages = fixture.path(fixture.pages)
            assertEquals(PropertyValue.Number("310"), fixture.value(pages))
            assertTrue(fixture.properties.commitText(fixture.row("pages"), ""))
            runBlocking { withTimeout(5_000) { while (fixture.value(pages) != PropertyValue.Empty) delay(10) } }
            fixture.awaitLoaded()
            assertEquals(RowDisplay.Empty, fixture.row("pages").display)

            assertTrue(fixture.properties.commitText(fixture.row("pages"), "12"))
            runBlocking { withTimeout(5_000) { while (fixture.value(pages) != PropertyValue.Number("12")) delay(10) } }
            fixture.awaitLoaded()
            fixture.properties.setEmpty(fixture.row("pages"))
            runBlocking { withTimeout(5_000) { while (fixture.value(pages) != PropertyValue.Empty) delay(10) } }
            fixture.awaitLoaded()
            // Already Empty: no "Set to empty"; missing (never filled in) offers it, like a value does.
            assertFalse(fixture.row("pages").offersSetToEmpty)
            assertTrue(fixture.row("pages").copy(row = null).offersSetToEmpty)
        }
    }

    @Test
    fun setToEmptyFromTheMenuEmptiesANumber() = runComposeUiTest {
        val (fixture, _) = show()
        expand()
        onNodeWithTag(PropertiesTestTags.more("pages")).performScrollTo().performClick()
        waitForIdle()
        onNodeWithText("Set to empty").performClick()
        waitForIdle()
        settle(fixture) { fixture.value(fixture.path(fixture.pages)) == PropertyValue.Empty }
    }

    @Test
    fun theExpandedStateIsRememberedOnThisDevice() {
        PropertiesFixture().open().use { fixture ->
            assertFalse(fixture.properties.expanded)
            fixture.properties.toggleExpanded()
            runBlocking { withTimeout(5_000) { while (!fixture.store.isPropertiesExpanded(fixture.pageId)) delay(10) } }

            fixture.reopen()
            assertTrue(fixture.properties.expanded, "a page left expanded opens expanded")
            fixture.properties.toggleExpanded()
            runBlocking { withTimeout(5_000) { while (fixture.store.isPropertiesExpanded(fixture.pageId)) delay(10) } }
            fixture.reopen()
            assertFalse(fixture.properties.expanded)
        }
    }
}
