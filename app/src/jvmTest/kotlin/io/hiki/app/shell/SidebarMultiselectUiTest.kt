package io.hiki.app.shell

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.click
import androidx.compose.ui.test.rightClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.sidebar.InMemoryPageTreeStore
import io.hiki.app.sidebar.InMemorySidebarLocalSettings
import io.hiki.app.sidebar.PageId
import io.hiki.app.sidebar.SidebarController
import io.hiki.app.sidebar.SidebarNode
import io.hiki.app.theme.HikiTheme
import io.hiki.app.ui.TrackInputModality
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The sidebar's multiselect in the shell (ui-sidebar.md "Multiselect"): "Select" in More, the toolbar, the B dialog. */
@OptIn(ExperimentalTestApi::class)
class SidebarMultiselectUiTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun cancelScope() = scope.cancel()

    private val store = InMemoryPageTreeStore(
        listOf(
            SidebarNode(PageId("inbox"), "Inbox", "inbox"),
            SidebarNode(PageId("projects"), "Projects", "folder", listOf(SidebarNode(PageId("budget"), "Budget", null))),
            SidebarNode(PageId("reading"), "Reading", null),
        ),
    )

    private fun DesktopComposeUiTest.shell() {
        setContent {
            HikiTheme(darkTheme = false) {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    TrackInputModality {
                        val settings = androidx.compose.runtime.remember { InMemorySidebarLocalSettings() }
                        val controller = androidx.compose.runtime.remember { SidebarController(store, settings, initialPageId = null, scope = scope) }
                        AppShell(store, settings, controller, workspaceName = "Acme", shortcuts = androidx.compose.runtime.remember { ShellShortcuts() })
                    }
                }
            }
        }
        waitForIdle()
    }

    /** "Select" in a row's More menu (opened here with a right-click) picks the page. */
    private fun DesktopComposeUiTest.select(title: String) {
        onNodeWithText(title).performMouseInput { rightClick() }
        waitForIdle()
        onNodeWithText("Select").performMouseInput { click() }
        waitForIdle()
    }

    /** The row's "Select" accessibility action (the same as the menu entry, without opening a menu). */
    private fun DesktopComposeUiTest.selectByAction(title: String) {
        val action = onNodeWithText(title).fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsActions.CustomActions]
            .first { it.label == "Select" }
        runOnIdle { action.action() }
        waitForIdle()
    }

    private fun titles(): List<String> = store.tree.value.map { node ->
        if (node.children.isEmpty()) node.title else "${node.title}[${node.children.joinToString(", ") { it.title }}]"
    }

    @Test
    fun selectFromMoreThenTrashFromTheToolbar() = runDesktopComposeUiTest(width = 1000, height = 700) {
        shell()
        select("Inbox")
        onNodeWithText("1 selected").assertExists()
        selectByAction("Reading")
        onNodeWithText("2 selected").assertExists()
        onNodeWithContentDescription("Move 2 pages to trash (Del)").performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.OnClick)
        waitForIdle()
        waitUntil(timeoutMillis = 5_000) { store.tree.value.size == 1 }
        assertEquals(listOf("Projects[Budget]"), titles())
        onNodeWithText("2 pages moved to trash", substring = true).assertExists()
    }

    @Test
    fun pagesWithSubpagesAskOnceWithAChoicePerPage() = runDesktopComposeUiTest(width = 1000, height = 700) {
        shell()
        selectByAction("Projects")
        selectByAction("Inbox")
        onNodeWithText("2 selected").assertExists()
        onNodeWithContentDescription("Move 2 pages to trash (Del)").performMouseInput { click() }
        waitForIdle()
        onNodeWithText("Delete 2 pages?").assertExists()
        onNodeWithText("Flatten").performClick()
        onNodeWithText("Move to trash").performClick()
        waitForIdle()
        waitUntil(timeoutMillis = 5_000) { store.tree.value.size == 2 }
        assertEquals(listOf("Budget", "Reading"), titles())
    }

}
