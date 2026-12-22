package io.hiki.app.sync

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
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.shell.AppShell
import io.hiki.app.shell.ShellShortcuts
import io.hiki.app.theme.HikiTheme
import io.hiki.app.types.GroupValuesOption
import io.hiki.app.types.TypesTestTags
import io.hiki.app.ui.TrackInputModality
import io.hiki.core.model.ValueType
import io.hiki.storage.SqliteHikiStore
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The sync conflict "subproperty added under a property another device changed away from Group" (VISION §3,
 * 2026-11-15) in the app shell, from a real rejection ([RejectedSubpropertyScenario]: two devices and the embedded
 * server): its dialog with Discard and "Make “ka” a Group again", the latter continuing into the values' choice.
 */
@OptIn(ExperimentalTestApi::class)
class SubpropertyConflictUiTest {
    private val scenario = RejectedSubpropertyScenario()

    @AfterTest
    fun cleanUp() {
        scenario.close()
    }

    private fun ComposeUiTest.show() {
        val session = scenario.first
        setContent {
            HikiTheme(darkTheme = false) {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    Box(Modifier.size(1100.dp, 900.dp)) {
                        TrackInputModality {
                            AppShell(
                                store = session.pageTree,
                                settings = session.settings,
                                actions = session.controller,
                                workspaceName = "My workspace",
                                shortcuts = ShellShortcuts(),
                                sync = session.sync,
                                editing = session.editing,
                                search = session.search,
                                searchSettings = session.searchSettings,
                                types = session.types,
                            )
                        }
                    }
                }
            }
        }
        waitForIdle()
    }

    private fun ComposeUiTest.awaitText(text: String) {
        waitUntil(timeoutMillis = RejectedSubpropertyScenario.WAIT_MILLIS) { onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    private fun rejectedCount(): Int = runBlocking { (scenario.first.store as SqliteHikiStore).syncStorage.rejectedOperations().size }

    @Test
    fun theDialogExplainsAndDiscards() = runComposeUiTest {
        scenario.open(valueMeanwhile = false)
        show()
        awaitText("Couldn’t add “office” to “ka”")
        onNodeWithText("“ka” was changed to Text on another device.").assertExists()
        onNodeWithText("Make “ka” a Group again").assertExists()
        assertEquals(1, rejectedCount())
        onNodeWithTag(SubpropertyConflictTestTags.DISCARD).performClick()
        waitUntil(timeoutMillis = RejectedSubpropertyScenario.WAIT_MILLIS) { scenario.first.sync.subpropertyConflicts.value.isEmpty() }
        waitForIdle()
        onNodeWithTag(SubpropertyConflictTestTags.DIALOG).assertDoesNotExist()
        // The refused operation is gone from the unsaved changes; “ka” stays Text, without “office”.
        assertEquals(0, rejectedCount())
        val registry = scenario.registry(scenario.first)
        assertEquals(ValueType.Text, registry.property(scenario.ka)!!.valueType)
        assertTrue(registry.allProperties.none { it.name == "office" && !it.deleted })
    }

    @Test
    fun makeItAGroupAgainMovesTheValueMeanwhileAndAddsTheSubproperty() = runComposeUiTest {
        scenario.open(valueMeanwhile = true)
        show()
        awaitText("Couldn’t add “office” to “ka”")
        onNodeWithTag(SubpropertyConflictTestTags.REGROUP).performClick()
        awaitText("Make “ka” a Group again?")
        onNodeWithText("1 page got a value for “ka” meanwhile. A group holds subproperties, not a value: what should happen to it?").assertExists()
        // The same three choices as converting to Group, moving preselected under a name that isn't “office”.
        onNodeWithTag(TypesTestTags.groupValuesOption(GroupValuesOption.MoveIntoSubproperty)).assertIsSelected()
        assertEquals(1, onAllNodesWithText("in “ka text”").fetchSemanticsNodes().size)
        // The refused subproperty's own name can't be used: an inline error, the button disabled.
        onNode(hasTestTag(TypesTestTags.GROUP_VALUES_NAME)).performTextReplacement("Office")
        waitForIdle()
        onNodeWithTag(TypesTestTags.GROUP_VALUES_NAME_ERROR, useUnmergedTree = true)
            .assertTextEquals("“office” is being added too. Choose another name.")
        onNodeWithTag(SubpropertyConflictTestTags.VALUES_CONFIRM).assertIsNotEnabled()
        onNode(hasTestTag(TypesTestTags.GROUP_VALUES_NAME)).performTextReplacement("ka text")
        waitForIdle()
        onNodeWithTag(TypesTestTags.GROUP_VALUES_NAME_ERROR, useUnmergedTree = true).assertDoesNotExist()
        onNodeWithTag(SubpropertyConflictTestTags.VALUES_CONFIRM).assertIsEnabled()
        onNode(hasText("Make it a Group") and hasAnyAncestor(hasTestTag(SubpropertyConflictTestTags.VALUES_DIALOG))).performClick()
        waitUntil(timeoutMillis = RejectedSubpropertyScenario.WAIT_MILLIS) { scenario.first.sync.subpropertyConflicts.value.isEmpty() }
        waitForIdle()
        onNodeWithTag(SubpropertyConflictTestTags.VALUES_DIALOG).assertDoesNotExist()
        assertEquals(0, rejectedCount())
        // Applied here, accepted by the server, and the other device gets it: “ka” a Group with “office” and “ka text”.
        for (session in listOf(scenario.first, scenario.second)) {
            scenario.awaitStore(session) { registry ->
                val ka = registry.property(scenario.ka)
                ka != null && ka.isGroup && registry.liveChildren(scenario.ka).map { it.name }.containsAll(listOf("office", "ka text"))
            }
        }
        val kaText = assertNotNull(scenario.registry(scenario.second).liveChildren(scenario.ka).firstOrNull { it.name == "ka text" })
        scenario.awaitValue(scenario.second, kaText, "K-17")
    }
}
