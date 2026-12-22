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
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.theme.HikiTheme
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

/** The page's properties for viewers outside the workspace (ui-properties.md "Restricted viewers"), per capability state. */
@OptIn(ExperimentalTestApi::class)
class RestrictedPropertiesUiTest {
    private var fixture: PropertiesFixture? = null

    @AfterTest
    fun cleanUp() {
        fixture?.close()
    }

    private fun ComposeUiTest.show(state: String): PropertiesFixture {
        val capabilities = DebugPropertyAccess.of(state)!!
        val opened = PropertiesFixture().open().also { fixture = it }
        setContent {
            HikiTheme(darkTheme = false) {
                CompositionLocalProvider(LocalReducedMotion provides true, LocalPropertyCapabilities provides capabilities) {
                    Column(Modifier.size(760.dp, 900.dp).verticalScroll(rememberScrollState()).padding(16.dp)) { PagePropertiesSection(opened.properties) }
                }
            }
        }
        waitUntil(timeoutMillis = 5_000) { opened.awaitLoaded(); opened.properties.view != null }
        waitForIdle()
        return opened
    }

    private fun ComposeUiTest.expand() {
        onNodeWithTag(PropertiesTestTags.PROPERTIES_LINE).performClick()
        waitForIdle()
    }

    @Test
    fun hiddenValuesShowTypesAndTagsButNoRows() = runComposeUiTest {
        show("editNone")
        onNodeWithTag(PropertiesTestTags.typeChip("Book")).assertExists()
        onNodeWithTag(PropertiesTestTags.TAGS_LINE, useUnmergedTree = true).assertExists()
        onNodeWithTag(RestrictedPropertiesTags.HIDDEN).assertExists()
        onNodeWithText("Properties are hidden").assertExists()
        onNodeWithTag(PropertiesTestTags.PROPERTIES_LINE).assertDoesNotExist()
        onNodeWithTag(PropertiesTestTags.ADD_TYPE).assertDoesNotExist()
        onNodeWithTag(PropertiesTestTags.removeType("Book")).assertDoesNotExist()
    }

    @Test
    fun readOnlyValuesOnAnEditablePageCarryLocks() = runComposeUiTest {
        show("editView")
        expand()
        onNodeWithTag(PropertiesTestTags.row("author")).assertExists()
        onNodeWithTag(RestrictedPropertiesTags.lock("author"), useUnmergedTree = true).assertExists()
        onNodeWithTag(RestrictedPropertiesTags.TAGS_LOCK, useUnmergedTree = true).assertExists()
        // Nothing to change the schema or open a row menu with.
        onNodeWithTag(PropertiesTestTags.ADD_PROPERTY).assertDoesNotExist()
        onNodeWithTag(PropertiesTestTags.more("author")).assertDoesNotExist()
        onNodeWithTag(PropertiesTestTags.ADD_TYPE).assertDoesNotExist()
        // Read-only: no text field to type into.
        onNodeWithTag(PropertiesTestTags.TAGS_LINE, useUnmergedTree = true).performClick()
        waitForIdle()
        onNodeWithTag(PropertiesTestTags.TAG_SEARCH).assertDoesNotExist()
    }

    @Test
    fun aViewOnlyPageHasNoLocks() = runComposeUiTest {
        show("viewView")
        expand()
        onNodeWithTag(PropertiesTestTags.row("author")).assertExists()
        assertTrue(onAllNodesWithTag(RestrictedPropertiesTags.lock("author"), useUnmergedTree = true).fetchSemanticsNodes().isEmpty())
        onNodeWithTag(RestrictedPropertiesTags.TAGS_LOCK, useUnmergedTree = true).assertDoesNotExist()
    }

    @Test
    fun canEditPropertiesKeepsValuesEditableButNotTheSchema() = runComposeUiTest {
        show("editAll")
        expand()
        onNodeWithTag(PropertiesTestTags.more("author")).assertExists()
        onNodeWithTag(RestrictedPropertiesTags.lock("author"), useUnmergedTree = true).assertDoesNotExist()
        onNodeWithTag(PropertiesTestTags.ADD_PROPERTY).assertDoesNotExist()
        onNodeWithTag(PropertiesTestTags.removeType("Book")).assertDoesNotExist()
    }
}
