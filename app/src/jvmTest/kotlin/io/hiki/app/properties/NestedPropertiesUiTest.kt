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
import kotlin.test.assertTrue

/**
 * Typed Group subproperties, preview names and nested previews on a page (VISION.md §3, 2026-11-15, properties.md
 * §1.8), in the real store: Book gets `ka` (Group) with `num` (required, missing here; preview name "KA number",
 * previewed) and `issued` (set); the page's `ka` also has an own `note`; author previews as "Written by".
 */
@OptIn(ExperimentalTestApi::class)
class NestedPropertiesUiTest {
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
            Change.PropertyCreateChild(num, ka, "num", ValueType.Text, position = first),
            Change.PropertySetPreview(num, true),
            Change.PropertySetPreviewName(num, "KA number"),
            Change.PropertyCreateChild(issued, ka, "issued", ValueType.Text, position = FractionalIndex.between(first, null)),
            Change.PropertySetPreviewName(fixture.author, "Written by"),
            Change.ValueSet(fixture.pageId, kaPath(), PropertyValue.Group),
            Change.ValueSet(fixture.pageId, kaPath().child(PathSegment.Property(issued)), PropertyValue.Text("2024")),
            Change.ValueSet(fixture.pageId, kaPath().child(PathSegment.Name("note")), PropertyValue.Text("renewed")),
        )
    }

    private fun ComposeUiTest.show(): PropertiesFixture {
        val opened = PropertiesFixture(extraChanges = ::subproperties).open().also { fixture = it }
        setContent {
            HikiTheme(darkTheme = false) {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    TrackInputModality {
                        Column(Modifier.size(760.dp, 700.dp).verticalScroll(rememberScrollState()).padding(16.dp)) { PagePropertiesSection(opened.properties) }
                    }
                }
            }
        }
        waitForIdle()
        return opened
    }

    private fun previewText(item: PreviewItem): String = when (item) {
        is PreviewItem.Value -> "${item.name} ${item.text}"
        is PreviewItem.Checkbox -> item.text
        is PreviewItem.Missing -> "${item.name} missing"
        is PreviewItem.Empty -> "${item.name} empty"
        is PreviewItem.Computed -> "${item.name} fx ${item.text}"
    }

    private fun PropertiesFixture.previewLines(): List<String> =
        properties.view!!.preview.map { line -> line.label + ": " + line.items.joinToString(", ") { previewText(it) } }

    @Test
    fun theCollapsedPreviewUsesPreviewNamesAndIncludesNestedProperties() = runComposeUiTest {
        val opened = show()
        assertEquals("Book: Written by J. R. R. Tolkien, pages 310, KA number missing", opened.previewLines().first())
        onNode(hasAnyAncestor(hasTestTag(PropertiesTestTags.PREVIEW)) and hasText("Written by", substring = true)).assertExists()
        onNode(hasAnyAncestor(hasTestTag(PropertiesTestTags.PREVIEW)) and hasText("KA number", substring = true)).assertExists()
    }

    @Test
    fun aTypedGroupShowsItsDefinedChildrenMissingOnesIncludedThenItsOwnOnes() = runComposeUiTest {
        val opened = show()
        val group = opened.properties.view!!.types.first { it.name == "Book" }.rows.first { it.name == "ka" }
        assertEquals(listOf("num", "issued", "note"), group.children.map { it.name })
        val (numRow, issuedRow, noteRow) = group.children
        assertEquals(RowDisplay.Missing, numRow.display)
        assertEquals(RowDisplay.Text("2024"), issuedRow.display)
        assertTrue(noteRow.isOwn)
        assertEquals(listOf(1, 1, 1), group.children.map { it.depth })
        // ka.num is previewed (nested previews), and keeps its own name in the rows.
        assertTrue(numRow.isPreview)
        assertEquals(num, numRow.definition?.id)
        // Subproperties are not top-level rows of Book.
        assertEquals(listOf("author", "series", "genre", "pages", "due", "ka"), opened.properties.view!!.types.first { it.name == "Book" }.rows.map { it.name })
    }

    @Test
    fun aNestedRowTakesAPageOverride() = runComposeUiTest {
        val opened = show()
        fun issuedRow() = opened.properties.view!!.types.first { it.name == "Book" }.rows.first { it.name == "ka" }.children.first { it.name == "issued" }
        runOnIdle { opened.properties.togglePagePreview(issuedRow()) }
        opened.awaitLoaded()
        // Only on this page: ka.issued joins Book's line under its dotted name, and the override keeps its nested path.
        assertEquals("Book: Written by J. R. R. Tolkien, pages 310, KA number missing, ka.issued 2024", opened.previewLines().first())
        assertEquals(true, opened.properties.snapshot!!.pageOverrides[kaPath().child(PathSegment.Property(issued))])
        assertTrue(issuedRow().isPreview)
    }
}
