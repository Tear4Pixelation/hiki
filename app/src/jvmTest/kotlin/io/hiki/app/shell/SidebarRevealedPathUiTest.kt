package io.hiki.app.shell

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performSemanticsAction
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
import kotlin.test.assertTrue

/** Shared by the UI test and the screenshots: a "Roadmap" with many subpages, one of them two levels deep. */
internal fun revealedPathTree() = listOf(
    SidebarNode(PageId("inbox"), "Inbox", "inbox"),
    SidebarNode(
        PageId("roadmap"), "Roadmap", "map",
        listOf(
            SidebarNode(PageId("search"), "Better search", null),
            SidebarNode(PageId("palette"), "Command palette", null),
            SidebarNode(
                PageId("editor"), "Editor", null,
                listOf(
                    SidebarNode(PageId("tables"), "Tables", null, listOf(SidebarNode(PageId("formulas"), "Cell formulas", null))),
                    SidebarNode(PageId("callouts"), "Callouts", null),
                    SidebarNode(PageId("math"), "Math blocks", null),
                ),
            ),
            SidebarNode(PageId("export"), "Page export", null),
            SidebarNode(PageId("rtc"), "Real-time collaboration", null),
        ),
    ),
    SidebarNode(PageId("handbook"), "Team handbook", "auto_stories"),
)

/** The revealed path in the shell (roadmap "Dont Force Expand on Subpage Open"). */
@OptIn(ExperimentalTestApi::class)
class SidebarRevealedPathUiTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun cancelScope() = scope.cancel()

    private val store = InMemoryPageTreeStore(revealedPathTree())
    private val settings = InMemorySidebarLocalSettings()
    private lateinit var controller: SidebarController

    private fun DesktopComposeUiTest.shell(initialPageId: PageId) {
        controller = SidebarController(store, settings, initialPageId = initialPageId, scope = scope)
        setContent {
            HikiTheme(darkTheme = false) {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    TrackInputModality {
                        AppShell(store, settings, controller, workspaceName = "Acme", shortcuts = remember { ShellShortcuts() })
                    }
                }
            }
        }
        waitForIdle()
    }

    /** A sidebar tree row (it has the "Add subpage" action; the content pane's breadcrumbs do not). */
    private val isTreeRow = SemanticsMatcher("is a sidebar tree row") { node ->
        node.config.getOrNull(SemanticsActions.CustomActions)?.any { it.label == "Add subpage" } == true
    }

    private fun DesktopComposeUiTest.isShown(title: String) =
        onAllNodes(hasText(title) and isTreeRow).fetchSemanticsNodes().isNotEmpty()

    /** The tree row of [title]: the node with the title that has an expand or collapse action. */
    private fun DesktopComposeUiTest.chevronRow(title: String) = onNode(
        hasText(title) and (SemanticsMatcher.keyIsDefined(SemanticsActions.Expand) or SemanticsMatcher.keyIsDefined(SemanticsActions.Collapse)),
    )

    private fun DesktopComposeUiTest.toggle(title: String, expand: Boolean) {
        chevronRow(title).performSemanticsAction(if (expand) SemanticsActions.Expand else SemanticsActions.Collapse)
        waitForIdle()
    }

    private val roadmapChildren = listOf("Better search", "Command palette", "Editor", "Page export", "Real-time collaboration")

    @Test
    fun creatingASubpageUnderACollapsedParentShowsOnlyTheNewPage() = runDesktopComposeUiTest(width = 1000, height = 700) {
        shell(PageId("inbox"))
        assertTrue(roadmapChildren.none { isShown(it) })
        val addSubpage = chevronRow("Roadmap").fetchSemanticsNode().config[SemanticsActions.CustomActions].first { it.label == "Add subpage" }
        runOnIdle { addSubpage.action() }
        waitUntil(timeoutMillis = 5_000) { store.tree.value[1].children.size == 6 }
        waitForIdle()
        val created = store.tree.value[1].children.last()
        assertEquals(created.id, controller.currentPageId.value)
        assertTrue(isShown(created.title))
        assertTrue(roadmapChildren.none { isShown(it) }, "the siblings stay hidden")
        assertEquals(emptySet(), settings.expandedPageIds.value, "the parent was not expanded")
        // The parent says how many subpages it hides ("+5" on screen).
        val roadmapState = chevronRow("Roadmap").fetchSemanticsNode().config[SemanticsProperties.StateDescription]
        assertTrue(roadmapState.startsWith("collapsed, 5 subpages hidden"), roadmapState)
    }

    @Test
    fun deepPageShowsItsLineAndCollapsingAnAncestorKeepsIt() = runDesktopComposeUiTest(width = 1000, height = 700) {
        shell(PageId("formulas"))
        // Two levels of collapsed ancestors: just the line Roadmap › Editor › Tables › Cell formulas.
        assertTrue(listOf("Editor", "Tables", "Cell formulas").all { isShown(it) })
        assertTrue(listOf("Better search", "Callouts", "Math blocks").none { isShown(it) })
        // Explicit expansion still shows every child.
        toggle("Roadmap", expand = true)
        assertTrue(roadmapChildren.all { isShown(it) })
        assertEquals(setOf(PageId("roadmap")), settings.expandedPageIds.value)
        // Collapsing the open page's ancestor goes back to the line, not to hiding it.
        toggle("Roadmap", expand = false)
        assertTrue(listOf("Editor", "Tables", "Cell formulas").all { isShown(it) })
        assertTrue(listOf("Better search", "Page export").none { isShown(it) })
        assertEquals(emptySet(), settings.expandedPageIds.value)
    }

    @Test
    fun switchingTheOpenPageDropsThePreviousLine() = runDesktopComposeUiTest(width = 1000, height = 700) {
        shell(PageId("formulas"))
        assertTrue(isShown("Cell formulas"))
        runOnIdle { controller.open(PageId("export")) }
        waitForIdle()
        assertTrue(isShown("Page export"))
        assertTrue(listOf("Editor", "Tables", "Cell formulas").none { isShown(it) })
        runOnIdle { controller.open(PageId("handbook")) }
        waitForIdle()
        assertTrue(roadmapChildren.none { isShown(it) })
    }
}
