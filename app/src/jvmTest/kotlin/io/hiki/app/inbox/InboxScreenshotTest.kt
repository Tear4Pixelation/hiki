package io.hiki.app.inbox

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.text.input.TextFieldValue
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.shell.AppShell
import io.hiki.app.shell.ShellShortcuts
import io.hiki.app.sidebar.InMemoryPageTreeStore
import io.hiki.app.sidebar.InMemorySidebarLocalSettings
import io.hiki.app.sidebar.PageId
import io.hiki.app.sidebar.SidebarController
import io.hiki.app.sidebar.SidebarNode
import io.hiki.app.theme.HikiTheme
import io.hiki.app.ui.TrackInputModality
import io.hiki.core.notifications.NotificationTarget
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The Inbox (hiki/docs/ui-inbox.md) rendered headlessly into build/inbox-screenshots/ for review against
 * Protiki/inbox/inbox.html: docked (light, dark), expanded, medium (floating), collapsed rail, phone, a search with a
 * chip and archived matches, the empty state. Not a pixel comparison: it checks that every image was written.
 */
@OptIn(ExperimentalTestApi::class)
class InboxScreenshotTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val outputDirectory = File("build/inbox-screenshots").apply { mkdirs() }

    @AfterTest
    fun cancelScope() = scope.cancel()

    private val navigator = object : InboxNavigator {
        override fun openPage(workspaceId: String, pageId: String, target: NotificationTarget?) = Unit
        override fun openSessions() = Unit
        override fun joinWorkspace(workspaceId: String) = Unit
    }

    private fun DesktopComposeUiTest.render(
        name: String,
        dark: Boolean = false,
        railExpanded: Boolean = true,
        repository: InMemoryInboxRepository = InMemoryInboxRepository(InMemoryInboxRepository.sampleItems(System.currentTimeMillis()), people = InMemoryInboxRepository.otherPeople),
        prepare: InboxController.() -> Unit,
    ) {
        val inbox = InboxController(repository, scope, navigator).apply {
            currentWorkspaceId = InMemoryInboxRepository.ONTIC
            currentWorkspaceName = "Ontic Labs"
            currentUserName = "Jan"
        }
        setContent {
            HikiTheme(darkTheme = dark) {
                CompositionLocalProvider(LocalReducedMotion provides true, LocalInbox provides inbox) {
                    TrackInputModality {
                        val store = remember {
                            InMemoryPageTreeStore(
                                listOf(
                                    SidebarNode(PageId("p-start"), "Start", null),
                                    SidebarNode(PageId("p-roadmap"), "Q4 roadmap", null),
                                    SidebarNode(PageId("p-hiring"), "Hiring plan", null),
                                ),
                            )
                        }
                        val settings = remember { InMemorySidebarLocalSettings(initialRailExpanded = railExpanded) }
                        val sidebar = remember { SidebarController(store, settings, PageId("p-roadmap"), scope) }
                        AppShell(store, settings, sidebar, workspaceName = "Ontic Labs", shortcuts = remember { ShellShortcuts() })
                    }
                }
            }
        }
        waitForIdle()
        inbox.prepare()
        waitForIdle()
        val file = File(outputDirectory, "$name.png")
        ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", file)
        assertTrue(file.length() > 0)
    }

    @Test
    fun dockedLight() = runDesktopComposeUiTest(width = 1400, height = 900) { render("docked-light") { open() } }

    @Test
    fun dockedDark() = runDesktopComposeUiTest(width = 1400, height = 900) { render("docked-dark", dark = true) { open() } }

    @Test
    fun expanded() = runDesktopComposeUiTest(width = 1400, height = 900) {
        render("expanded-light") {
            open()
            expand()
        }
    }

    @Test
    fun mediumFloating() = runDesktopComposeUiTest(width = 760, height = 800) { render("medium-floating-dark", dark = true, railExpanded = false) { open() } }

    @Test
    fun collapsedRailClosed() = runDesktopComposeUiTest(width = 1280, height = 800) { render("collapsed-rail-closed", railExpanded = false) {} }

    @Test
    fun phone() = runDesktopComposeUiTest(width = 412, height = 915) { render("phone-light") { open() } }

    @Test
    fun searchWithChip() = runDesktopComposeUiTest(width = 1400, height = 900) {
        render("search-chip-light") {
            open()
            addChip(InboxChip(InboxChipKind.Person, "u-anna", "Anna Novak"))
            onSearchChange(TextFieldValue("road"))
        }
    }

    @Test
    fun emptyDark() = runDesktopComposeUiTest(width = 1400, height = 900) {
        render("empty-dark", dark = true, repository = InMemoryInboxRepository()) { open() }
    }
}
