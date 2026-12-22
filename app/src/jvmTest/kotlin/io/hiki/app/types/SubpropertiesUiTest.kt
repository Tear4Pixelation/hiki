package io.hiki.app.types

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.properties.PreviewItem
import io.hiki.app.properties.PropertiesTestTags
import io.hiki.app.properties.PropertyPrimitive
import io.hiki.app.properties.RowDisplay
import io.hiki.app.properties.StorePageProperties
import io.hiki.app.properties.TypeChoiceKey
import io.hiki.app.properties.buildPropertiesView
import io.hiki.app.theme.HikiTheme
import io.hiki.app.ui.TrackInputModality
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.ValueType
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Subproperties of Group properties and preview names in the type editor (VISION.md §3, 2026-11-15, properties.md
 * §1.8), over the real store: Book's Group property `ka` with `num` and `issued` ([NestedTypes]).
 */
@OptIn(ExperimentalTestApi::class)
class SubpropertiesUiTest {
    private var fixture: TypesFixture? = null

    @AfterTest
    fun cleanUp() {
        fixture?.close()
    }

    private fun ComposeUiTest.show(): Pair<NestedTypes, TypeScreenState> {
        val opened = TypesFixture().open().also { fixture = it }
        val nested = NestedTypes(opened).open()
        val state = nested.screen()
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

    /** Fills the open add row with [name] of type [query]'s first match and adds it. */
    private fun ComposeUiTest.addInRow(name: String, query: String) {
        awaitTag(PropertiesTestTags.ADD_NAME)
        onNodeWithTag(PropertiesTestTags.ADD_NAME).performTextInput(name)
        onNodeWithTag(PropertiesTestTags.ADD_NAME).performKeyInput { pressKey(Key.Enter) }
        awaitTag(PropertiesTestTags.TYPE_SEARCH)
        onNodeWithTag(PropertiesTestTags.TYPE_SEARCH).performTextInput(query)
        waitForIdle()
        onNodeWithTag(PropertiesTestTags.TYPE_SEARCH).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        onNodeWithTag(PropertiesTestTags.ADD_CONFIRM).performClick()
    }

    /** The names of `ka`'s live subproperties in the store. */
    private fun NestedTypes.childNames(): List<String> = registry().liveChildren(ka).map { it.name }

    @Test
    fun theSubpropertiesAreListedUnderTheirGroupAsFullRows() = runComposeUiTest {
        val (nested, state) = show()
        // Top level: Book's six properties and ka; num and issued only under ka.
        assertEquals(listOf("author", "series", "genre", "pages", "edition", "due", "ka"), state.properties.map { it.name })
        for (child in listOf("num", "issued")) {
            onNode(hasTestTag(TypesTestTags.property(child)) and hasAnyAncestor(hasTestTag(TypesTestTags.subproperties("ka")))).assertExists()
        }
        // A subproperty expands with every setting, the preview switch included.
        onNodeWithTag(TypesTestTags.property("num")).performScrollTo().performClick()
        awaitTag(TypesTestTags.removeProperty("num"))
        onNodeWithTag(TypesTestTags.switch("num", "preview")).assertExists()
        onNodeWithTag(TypesTestTags.previewName("num")).assertExists()
        assertEquals(nested.num.id, state.openPropertyId)
        assertEquals(1, state.depthOf(nested.num))
    }

    @Test
    fun thePlusOnAGroupRowAddsASubproperty() = runComposeUiTest {
        val (nested, state) = show()
        onNodeWithTag(TypesTestTags.addSubproperty("ka")).performScrollTo().assertIsEnabled().performClick()
        awaitTag(TypesTestTags.subpropertyAddRow("ka"))
        assertEquals(nested.ka, state.addParentId)
        // The row sits among ka's children (indented), not at the foot of the list.
        onNode(hasTestTag(PropertiesTestTags.ADD_NAME) and hasAnyAncestor(hasTestTag(TypesTestTags.subproperties("ka")))).assertExists()
        onNodeWithTag(TypesTestTags.ADD_PROPERTY).assertExists()

        addInRow("expires", "Date")
        // Six pages use Book: the dialog asks, for the subproperty.
        waitUntil(timeoutMillis = 5_000) { state.dialog != null }
        val dialog = state.dialog as TypeDialog.AddProperty
        assertEquals(nested.ka, dialog.parentId)
        assertEquals("expires", dialog.create.name)
        assertEquals(ValueType.Date, dialog.create.valueType)
        runOnIdle { state.confirmAddDialog(FillChoice.LeaveIncomplete, null) }
        // Written as ka's last subproperty, and listed under it.
        waitUntil(timeoutMillis = 5_000) { nested.childNames() == listOf("num", "issued", "expires") }
        val expires = nested.registry().liveChildren(nested.ka).last()
        assertEquals(nested.ka, expires.parentId)
        assertTrue(expires.position > nested.issued.position)
        awaitTag(TypesTestTags.property("expires"))
        onNode(hasTestTag(TypesTestTags.property("expires")) and hasAnyAncestor(hasTestTag(TypesTestTags.subproperties("ka")))).assertExists()
        assertEquals(expires.id, state.openPropertyId)
    }

    @Test
    fun addSubpropertyInTheExpandedGroupRefusesATakenName() = runComposeUiTest {
        val (nested, state) = show()
        onNodeWithTag(TypesTestTags.property("ka")).performScrollTo().performClick()
        awaitTag(TypesTestTags.addSubpropertyAction("ka"))
        onNodeWithTag(TypesTestTags.addSubpropertyAction("ka")).performScrollTo().performClick()
        awaitTag(TypesTestTags.subpropertyAddRow("ka"))
        assertEquals(nested.ka, state.addParentId)
        // A name ka already has is refused, as at the top level.
        addInRow("NUM", "Text")
        waitForIdle()
        assertNull(state.dialog)
        assertEquals(listOf("num", "issued"), nested.childNames())
    }

    @Test
    fun onlyGroupRowsGetThePlus() = runComposeUiTest {
        show()
        onNodeWithTag(TypesTestTags.addSubproperty("ka")).assertExists()
        for (name in listOf("author", "genre", "pages", "due", "num", "issued")) {
            onNodeWithTag(TypesTestTags.addSubproperty(name)).assertDoesNotExist()
        }
        onNodeWithTag(TypesTestTags.property("genre")).performScrollTo().performClick()
        awaitTag(TypesTestTags.removeProperty("genre"))
        onNodeWithTag(TypesTestTags.addSubpropertyAction("genre")).assertDoesNotExist()
    }

    @Test
    fun thePreviewNameFieldShowsWhilePreviewIsOnAndIsEditable() = runComposeUiTest {
        val (nested, state) = show()
        val author = state.properties.first { it.name == "author" }
        // series isn't previewed: no field (its switch's text names it).
        onNodeWithTag(TypesTestTags.property("series")).performScrollTo().performClick()
        awaitTag(TypesTestTags.removeProperty("series"))
        onNodeWithTag(TypesTestTags.previewName("series")).assertDoesNotExist()

        onNodeWithTag(TypesTestTags.property("author")).performScrollTo().performClick()
        awaitTag(TypesTestTags.previewName("author"))
        onNodeWithTag(TypesTestTags.previewName("author")).assertIsEnabled().performClick()
        onNodeWithTag(TypesTestTags.previewName("author")).performTextInput("Written by")
        onNodeWithTag(TypesTestTags.previewName("author")).performKeyInput { pressKey(Key.Enter) }
        waitUntil(timeoutMillis = 5_000) { nested.registry().property(author.id)?.previewName == "Written by" }

        // num's stored name shows in its field.
        onNodeWithTag(TypesTestTags.property("num")).performScrollTo().performClick()
        awaitTag(TypesTestTags.previewName("num"))
        onNode(hasTestTag(TypesTestTags.previewName("num")) and hasText("KA number")).assertExists()
    }

    @Test
    fun aPreviewNameRoundTripsToTheCollapsedPreview() = runComposeUiTest {
        val (nested, state) = show()
        nested.setKa("Dune", num = "K-17")
        fun previewNames(): List<String> = runBlocking {
            val snapshot = StorePageProperties(nested.fixture.store).load(nested.fixture.pageId("Dune"))
            buildPropertiesView(snapshot).preview.flatMap { line ->
                line.items.map { item -> if (item is PreviewItem.Value) "${item.name}=${item.text}" else item.toString() }
            }
        }
        assertTrue("KA number=K-17" in previewNames(), previewNames().toString())

        // Renamed in the type editor: the page's collapsed preview reads the new name.
        onNodeWithTag(TypesTestTags.property("num")).performScrollTo().performClick()
        awaitTag(TypesTestTags.previewName("num"))
        onNodeWithTag(TypesTestTags.previewName("num")).performTextReplacement("Card")
        onNodeWithTag(TypesTestTags.previewName("num")).performKeyInput { pressKey(Key.Enter) }
        waitUntil(timeoutMillis = 5_000) { nested.registry().property(nested.num.id)?.previewName == "Card" }
        assertTrue("Card=K-17" in previewNames(), previewNames().toString())

        // Cleared: the subproperty previews under its dotted name.
        runOnIdle { state.setPreviewName(nested.registry().property(nested.num.id)!!, "") }
        waitUntil(timeoutMillis = 5_000) { nested.registry().property(nested.num.id)?.previewName == null }
        assertTrue("ka.num=K-17" in previewNames(), previewNames().toString())
    }

    @Test
    fun addingASubpropertyFillsTheExistingGroupsAndSurvivesAReload() = runComposeUiTest {
        val (nested, state) = show()
        nested.setKa("Dune", num = "K-17")
        nested.setKa("Neuromancer")
        onNodeWithTag(TypesTestTags.addSubproperty("ka")).performScrollTo().performClick()
        awaitTag(TypesTestTags.subpropertyAddRow("ka"))
        addInRow("shelf", "Text")
        waitUntil(timeoutMillis = 5_000) { state.dialog != null }
        runOnIdle { state.confirmAddDialog(FillChoice.SetValue, PropertyValue.Text("A1")) }
        waitUntil(timeoutMillis = 5_000) { "shelf" in nested.childNames() }

        // Reloaded from the store: both groups got the value; a page without a stored group gets it too (groups are
        // containers, docs/properties.md §1.9: its header is written).
        val shelf = nested.registry().liveChildren(nested.ka).first { it.name == "shelf" }
        for (title in listOf("Dune", "Neuromancer")) {
            val snapshot = runBlocking { StorePageProperties(nested.fixture.store).load(nested.fixture.pageId(title)) }
            val ka = buildPropertiesView(snapshot).types.first { it.typeId == nested.fixture.book }.rows.first { it.name == "ka" }
            assertEquals(listOf("num", "issued", "shelf"), ka.children.map { it.name })
            assertEquals(RowDisplay.Text("A1"), ka.children.first { it.name == "shelf" }.display)
        }
        val sapiens = nested.fixture.pageId("Sapiens")
        assertEquals(
            PropertyValue.Text("A1"),
            nested.fixture.liveValues().firstOrNull { it.pageId == sapiens && it.path == nested.kaPath.child(shelf.slotSegment) }?.value,
        )

        // The type editor, reloaded, lists it under ka.
        runOnIdle { runBlocking { state.editing.reloadRegistry() } }
        val kaNow = state.registry!!.property(nested.ka)!!
        assertEquals(listOf("num", "issued", "shelf"), state.childrenOf(kaNow).map { it.name })
    }

    @Test
    fun retypingAGroupHidesItsSubpropertiesUntilItIsAGroupAgain() = runComposeUiTest {
        val (nested, state) = show()
        nested.setKa("Dune", num = "K-17")
        val ka = state.properties.first { it.name == "ka" }
        runOnIdle { state.requestRetype(ka, TypeChoiceKey.Primitive(PropertyPrimitive.Text)) }
        waitUntil(timeoutMillis = 5_000) { state.dialog != null }
        val dialog = state.dialog as TypeDialog.Retype
        assertEquals("The 2 subproperties (num, issued) of “ka” will be hidden until it’s a Group again. Their values are kept.", dialog.subpropertiesNote)
        awaitTag(TypesTestTags.RETYPE_SUBPROPERTIES)
        onNode(hasTestTag(TypesTestTags.RETYPE_SUBPROPERTIES) and hasText(dialog.subpropertiesNote!!)).assertExists()
        runOnIdle { state.confirmRetype() }
        waitUntil(timeoutMillis = 5_000) { nested.registry().property(nested.ka)?.valueType == ValueType.Text }
        assertEquals(emptyList(), nested.childNames())
        waitUntil(timeoutMillis = 5_000) { state.registry?.property(nested.ka)?.valueType == ValueType.Text }
        onNodeWithTag(TypesTestTags.property("num")).assertDoesNotExist()

        // Back to Group: they apply again (the dialog says so if values convert, else it applies at once).
        val asText = state.properties.first { it.name == "ka" }
        runOnIdle { state.requestRetype(asText, TypeChoiceKey.Primitive(PropertyPrimitive.Group)) }
        waitUntil(timeoutMillis = 5_000) { state.dialog != null || nested.registry().property(nested.ka)?.valueType == ValueType.Group }
        (state.dialog as? TypeDialog.Retype)?.let { back ->
            assertEquals("The 2 subproperties (num, issued) of “ka” come back.", back.subpropertiesNote)
            runOnIdle { state.confirmRetype() }
        }
        waitUntil(timeoutMillis = 5_000) { nested.childNames() == listOf("num", "issued") }
        awaitTag(TypesTestTags.property("num"))
    }

    @Test
    fun duplicatingATypeCopiesItsSubpropertiesAndPreviewNames() = runComposeUiTest {
        val (nested, state) = show()
        val copyId = runBlocking { state.duplicate() }
        assertNotNull(copyId)
        val registry = nested.registry()
        val kaCopy = registry.liveProperties(copyId).first { it.name == "ka" }
        val children = registry.liveChildren(kaCopy.id)
        assertEquals(listOf("num", "issued"), children.map { it.name })
        assertTrue(children.none { it.id == nested.num.id || it.id == nested.issued.id })
        assertEquals("KA number", children.first().previewName)
        assertEquals(ValueType.Date, children.last().valueType)
    }
}
