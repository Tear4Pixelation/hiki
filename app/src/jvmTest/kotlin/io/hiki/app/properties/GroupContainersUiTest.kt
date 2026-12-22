package io.hiki.app.properties

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.theme.HikiTheme
import io.hiki.app.ui.TrackInputModality
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Groups are containers (VISION.md §3, 2026-11-15) on a page: Book's Group property `ka` (`num` required and previewed
 * as "KA number", `issued`) with **no group row on the page**, and the fixture's own group `loan` (from, since).
 */
@OptIn(ExperimentalTestApi::class)
class GroupContainersUiTest {
    private var fixture: PropertiesFixture? = null

    @AfterTest
    fun cleanUp() {
        fixture?.close()
    }

    private val ka = PropertyId.generate()
    private val num = PropertyId.generate()
    private val issued = PropertyId.generate()

    private fun kaPath() = ValuePath.of(PathSegment.Property(ka))

    private suspend fun subproperties(fixture: PropertiesFixture): List<Change> {
        val last = fixture.store.loadTypeRegistry().liveProperties(fixture.book).maxOf { it.position }
        val first = FractionalIndex.between(null, null)
        return listOf(
            Change.PropertyCreate(ka, fixture.book, "ka", ValueType.Group, position = FractionalIndex.between(last, null)),
            Change.PropertySetPreview(ka, true),
            Change.PropertyCreateChild(num, ka, "num", ValueType.Text, position = first),
            Change.PropertySetPreview(num, true),
            Change.PropertySetPreviewName(num, "KA number"),
            Change.PropertyCreateChild(issued, ka, "issued", ValueType.Text, position = FractionalIndex.between(first, null)),
        )
    }

    private fun ComposeUiTest.show(): PropertiesFixture {
        val opened = PropertiesFixture(extraChanges = ::subproperties).open().also { fixture = it }
        setContent {
            HikiTheme(darkTheme = false) {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    TrackInputModality {
                        Column(Modifier.size(760.dp, 900.dp).verticalScroll(rememberScrollState()).padding(16.dp)) { PagePropertiesSection(opened.properties) }
                    }
                }
            }
        }
        waitForIdle()
        return opened
    }

    private fun ComposeUiTest.expand() {
        onNodeWithTag(PropertiesTestTags.PROPERTIES_LINE).performClick()
        waitForIdle()
        onNodeWithTag(PropertiesTestTags.BODY).assertExists()
    }

    private fun PropertiesFixture.kaRow(): PropertyRow = properties.view!!.types.first { it.name == "Book" }.rows.first { it.name == "ka" }

    private fun previewText(item: PreviewItem): String = when (item) {
        is PreviewItem.Value -> "${item.name} ${item.text}"
        is PreviewItem.Checkbox -> item.text
        is PreviewItem.Missing -> "${item.name} missing"
        is PreviewItem.Empty -> "${item.name} empty"
        is PreviewItem.Computed -> "${item.name} fx ${item.text}"
    }

    @Test
    fun aTypedGroupWithoutARowShowsItsSubpropertiesMissingOnesIncluded() = runComposeUiTest {
        val opened = show()
        val group = opened.kaRow()
        // Never "Missing" itself: a container with its fields, two of them missing.
        assertEquals(null, group.row)
        assertEquals(RowDisplay.Container(null, "", 2), group.display)
        assertFalse(group.mayBeEmpty)
        assertTrue(group.canOpen)
        assertEquals(listOf("num", "issued"), group.children.map { it.name })
        assertEquals(listOf(RowDisplay.Missing, RowDisplay.Missing), group.children.map { it.display })

        // On screen: "2 missing", no "Missing" of its own; it opens to its subproperties.
        expand()
        onNode(hasText("2 missing") and hasAnyAncestor(hasTestTag(PropertiesTestTags.value("ka")))).assertExists()
        onNode(hasText("2 missing") and hasAnyAncestor(hasTestTag(PropertiesTestTags.value("ka")))).performScrollTo().performClick()
        waitForIdle()
        onNode(hasTestTag(PropertiesTestTags.row("num")) and hasAnyAncestor(hasTestTag(PropertiesTestTags.children("ka")))).assertExists()
        onNode(hasTestTag(PropertiesTestTags.row("issued")) and hasAnyAncestor(hasTestTag(PropertiesTestTags.children("ka")))).assertExists()

        // Filling a field writes the group too, in the same operation.
        runOnIdle { opened.properties.commitText(opened.kaRow().children.first { it.name == "num" }, "K-17") }
        waitUntil(timeoutMillis = 5_000) { opened.value(kaPath().child(PathSegment.Property(num))) == PropertyValue.Text("K-17") }
        assertEquals(PropertyValue.Group, opened.value(kaPath()))
    }

    @Test
    fun theCollapsedPreviewShowsANestedItemsStateWithoutTheGroupsRow() = runComposeUiTest {
        val opened = show()
        val book = opened.properties.view!!.preview.first { it.label == "Book" }
        val texts = book.items.map(::previewText)
        assertTrue("KA number missing" in texts, texts.toString())
        // The group (previewed too) shows neither missing nor empty.
        assertFalse(texts.any { it.startsWith("ka ") }, texts.toString())
    }

    @Test
    fun groupsGetNoSetToEmpty() = runComposeUiTest {
        show()
        expand()
        // A leaf that may be empty has it ...
        onNodeWithTag(PropertiesTestTags.more("author")).performScrollTo().performClick()
        waitForIdle()
        onNodeWithText("Set to empty").assertExists()
        onNodeWithText("Set to empty").performClick()
        waitForIdle()
        // ... a typed group and an own group don't.
        for (group in listOf("ka", "loan")) {
            onNodeWithTag(PropertiesTestTags.more(group)).performScrollTo().performClick()
            waitForIdle()
            onNodeWithText("Preview").assertExists()
            onNodeWithText("Set to empty").assertDoesNotExist()
            // Closes the menu ("Only this page" in the Preview submenu).
            onNodeWithText("Preview").performClick()
            waitForIdle()
            onNodeWithText("Only this page").performClick()
            waitForIdle()
        }
    }

    @Test
    fun removingAnOwnGroupRemovesItWithItsFieldsAndSaysSo() = runComposeUiTest {
        val opened = show()
        val loan = ValuePath.of(PathSegment.Name("loan"))
        val loanRow = opened.properties.view!!.own.first { it.name == "loan" }
        assertIs<RowDisplay.Container>(loanRow.display)
        assertFalse(loanRow.mayBeEmpty)
        assertEquals("Removed “loan” and its 2 fields", removedPropertyText(loanRow))
        assertEquals("Removed “author”", removedPropertyText(opened.properties.view!!.types.first { it.name == "Book" }.rows.first { it.name == "author" }))
        runOnIdle { opened.properties.removeProperty(loanRow) }
        waitUntil(timeoutMillis = 5_000) { opened.value(loan) == null && opened.value(loan.child(PathSegment.Name("from"))) == null }
    }
}
