package io.hiki.app.properties

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.click
import androidx.compose.ui.test.performMouseInput
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.SnackbarDuration
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isPopup
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.sidebar.HistoryOutcome
import io.hiki.app.theme.HikiTheme
import io.hiki.app.ui.TrackInputModality
import io.hiki.app.ui.snackbar.HikiSnackbars
import io.hiki.app.ui.snackbar.LocalHikiSnackbars
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The tag picker on a page (G30): Book gets `subject: Tag` (may be empty) and `topics: [Tag]`; the page's tags
 * (fantasy, reread, bookclub) are the workspace's tags it offers.
 */
@OptIn(ExperimentalTestApi::class)
class TagPickerUiTest {
    private var fixture: PropertiesFixture? = null
    private val subject = PropertyId.generate()
    private val topics = PropertyId.generate()

    @AfterTest
    fun cleanUp() {
        fixture?.close()
    }

    private class NoSnackbars(private val fixture: PropertiesFixture) : HikiSnackbars {
        override suspend fun show(message: String, actionLabel: String?, duration: SnackbarDuration): Boolean = false

        override fun runHistoryStep(step: suspend () -> HistoryOutcome) {
            fixture.sessionScope.launch { step() }
        }
    }

    private fun ComposeUiTest.show(): PropertiesFixture {
        val opened = PropertiesFixture(extraChanges = { page ->
            val last = FractionalIndex.between(FractionalIndex.between(null, null), null)
            listOf(
                Change.PropertyCreate(subject, page.book, "subject", ValueType.Tag, mayBeEmpty = true, position = FractionalIndex.between(last, null)),
                Change.PropertyCreate(topics, page.book, "topics", ValueType.ListOf(ValueType.Tag), mayBeEmpty = true, position = FractionalIndex.between(FractionalIndex.between(last, null), null)),
            )
        }).open().also { fixture = it }
        setContent {
            HikiTheme(darkTheme = false) {
                CompositionLocalProvider(LocalHikiSnackbars provides NoSnackbars(opened), LocalReducedMotion provides false) {
                    TrackInputModality {
                        Column(Modifier.size(760.dp, 900.dp).verticalScroll(rememberScrollState()).padding(16.dp)) { PagePropertiesSection(opened.properties) }
                    }
                }
            }
        }
        waitForIdle()
        onNodeWithTag(PropertiesTestTags.PROPERTIES_LINE).performClick()
        waitForIdle()
        return opened
    }

    private fun ComposeUiTest.settle(fixture: PropertiesFixture, condition: () -> Boolean) {
        waitUntil(timeoutMillis = 5_000) {
            fixture.awaitLoaded()
            condition()
        }
        waitForIdle()
    }

    private fun ComposeUiTest.awaitText(text: String) = waitUntil(timeoutMillis = 5_000) { onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    /** An entry of the open menu (the page's tags line shows the same `#names`). */
    private fun item(text: String) = hasText(text) and hasAnyAncestor(isPopup())

    private fun ComposeUiTest.awaitItem(text: String) = waitUntil(timeoutMillis = 5_000) { onAllNodes(item(text)).fetchSemanticsNodes().isNotEmpty() }

    @Test
    fun setToEmptyNextToMissingEmptiesTheValue() = runComposeUiTest {
        val fixture = show()
        val path = fixture.path(subject)
        val setEmpty = hasTestTag(PropertiesTestTags.SET_EMPTY) and hasAnyAncestor(hasTestTag(PropertiesTestTags.TAG_VALUE))
        onNode(setEmpty).performClick()
        settle(fixture) { fixture.value(path) == PropertyValue.Empty }
        onNode(setEmpty).assertDoesNotExist()
    }

    @Test
    fun aTagIsPickedFromTheWorkspacesTagsOrCreatedAndUndone() = runComposeUiTest {
        val fixture = show()
        val path = fixture.path(subject)
        // On "Missing" itself (the middle may be its "Set to empty" button).
        onNodeWithTag(PropertiesTestTags.TAG_VALUE).performMouseInput { click(Offset(8f, centerY)) }
        awaitItem("#fantasy")
        onNode(item("#reread")).assertExists()
        onNode(item("Empty")).assertExists()
        onNode(item("#fantasy")).performClick()
        settle(fixture) { fixture.value(path) == PropertyValue.Tag("fantasy") }
        onNode(hasTestTag(PropertiesTestTags.TAG_VALUE) and hasText("#fantasy")).assertExists()

        // A new tag: typed with `#` and spaces, normalized like the tags line.
        onNodeWithTag(PropertiesTestTags.TAG_VALUE).performClick()
        waitForIdle()
        onNodeWithTag(PropertiesTestTags.TAG_SEARCH).performTextInput("#Physics ")
        awaitItem("Create “#Physics”")
        onNodeWithTag(PropertiesTestTags.TAG_SEARCH).performKeyInput { pressKey(Key.Enter) }
        settle(fixture) { fixture.value(path) == PropertyValue.Tag("Physics") }

        // One undo step per pick.
        runBlocking { fixture.editor.undo() }
        settle(fixture) { fixture.value(path) == PropertyValue.Tag("fantasy") }

        // Empty (the property may be empty).
        onNodeWithTag(PropertiesTestTags.TAG_VALUE).performClick()
        awaitItem("Empty")
        onNode(item("Empty")).performClick()
        settle(fixture) { fixture.value(path) == PropertyValue.Empty }
    }

    @Test
    fun aListOfTagsAddsChipsWithThePicker() = runComposeUiTest {
        val fixture = show()
        val listPath = fixture.path(subject).let { fixture.path(topics) }
        fun elements(): List<PropertyValue> = runBlocking {
            fixture.store.awaitIdle()
            fixture.store.loadAllValues().filter { it.pageId == fixture.pageId && !it.deleted && it.path.parent == listPath && it.path.last is PathSegment.Element }
                .sortedBy { it.position }.map { it.value }
        }
        val addTag = hasContentDescription("Add tag") and hasAnyAncestor(hasTestTag(PropertiesTestTags.value("topics")))
        onNode(addTag).performClick()
        awaitItem("#bookclub")
        onNode(item("#bookclub")).performClick()
        settle(fixture) { elements() == listOf(PropertyValue.Tag("bookclub")) }
        val chip = hasText("#bookclub") and hasAnyAncestor(hasTestTag(PropertiesTestTags.value("topics")))
        waitUntil(timeoutMillis = 5_000) { onAllNodes(chip).fetchSemanticsNodes().isNotEmpty() }

        // The list's own tags aren't offered again; a new one is created.
        onNode(addTag).performClick()
        awaitItem("#fantasy")
        assertTrue(onAllNodes(item("#bookclub")).fetchSemanticsNodes().isEmpty(), "the list's own tag isn't offered")
        onNodeWithTag(PropertiesTestTags.TAG_SEARCH).performTextInput("dragons")
        awaitItem("Create “#dragons”")
        onNode(item("Create “#dragons”")).performClick()
        settle(fixture) { elements() == listOf(PropertyValue.Tag("bookclub"), PropertyValue.Tag("dragons")) }
        assertEquals(2, elements().size)
    }
}
