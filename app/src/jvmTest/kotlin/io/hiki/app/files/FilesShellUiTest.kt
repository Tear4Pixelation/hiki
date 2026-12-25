package io.hiki.app.files

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.hiki.app.commands.CommandPaletteTestTags
import io.hiki.app.inbox.InMemoryInboxRepository
import io.hiki.app.inbox.InboxController
import io.hiki.app.inbox.InboxItem
import io.hiki.app.inbox.InboxNavigator
import io.hiki.app.inbox.LocalInbox
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.reminders.FakeRemindersRemote
import io.hiki.app.reminders.LocalReminders
import io.hiki.app.reminders.RemindersController
import io.hiki.app.shell.AppShell
import io.hiki.app.shell.ShellShortcut
import io.hiki.app.shell.ShellShortcuts
import io.hiki.app.sidebar.PageId
import io.hiki.app.theme.HikiTheme
import io.hiki.app.types.TypeNavigation
import io.hiki.app.types.TypesFixture
import io.hiki.core.checks.CheckFacts
import io.hiki.core.checks.CheckNames
import io.hiki.core.notifications.NotificationKind
import io.hiki.core.notifications.NotificationTarget
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Files in the app's shell: the sidebar, back, the palette, "Show in Files" and the Inbox item. */
@OptIn(ExperimentalTestApi::class)
class FilesShellUiTest {
    private val filesFixture = FilesFixture()
    private val controller = filesFixture.controller
    private val shortcuts = ShellShortcuts()
    private val navigation = TypeNavigation()

    @AfterTest
    fun close() {
        ShowInFiles.request = null
        filesFixture.close()
    }

    private fun inShell(inboxItems: List<InboxItem>? = null, test: DesktopComposeUiTest.(TypesFixture) -> Unit) = TypesFixture().open().use { fixture ->
        val session = fixture.session
        session.editing.files = controller
        session.controller.open(PageId(fixture.hobbit.value))
        val inbox = inboxItems?.let { items ->
            val navigator = object : InboxNavigator {
                override fun openPage(workspaceId: String, pageId: String, target: NotificationTarget?) = Unit
                override fun openSessions() = Unit
                override fun joinWorkspace(workspaceId: String) = Unit
            }
            InboxController(InMemoryInboxRepository(items), filesFixture.scope, navigator).apply {
                currentWorkspaceId = InMemoryInboxRepository.ONTIC
                currentWorkspaceName = "Ontic Labs"
            }
        }
        val reminders = RemindersController(FakeRemindersRemote(items = emptyList()), filesFixture.scope)
        runDesktopComposeUiTest(width = 1300, height = 900) {
            setContent {
                HikiTheme(darkTheme = false) {
                    CompositionLocalProvider(LocalReducedMotion provides true, LocalInbox provides inbox, LocalReminders provides reminders) {
                        Box(Modifier.fillMaxSize().onPreviewKeyEvent(shortcuts::dispatch)) {
                            AppShell(
                                store = session.pageTree, settings = session.settings, actions = session.controller, workspaceName = "My workspace",
                                shortcuts = shortcuts, sync = session.sync, editing = session.editing, search = session.search,
                                searchSettings = session.searchSettings, types = session.types, typeNavigation = navigation,
                            )
                        }
                    }
                }
            }
            waitForIdle()
            if (inbox != null) {
                runOnIdle { inbox.open() }
                waitForIdle()
            }
            test(fixture)
        }
    }

    private fun DesktopComposeUiTest.awaitTag(tag: String) {
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty() }
        waitForIdle()
    }

    @Test
    fun theSidebarOpensFilesAndBackReturnsToThePage() = inShell {
        onNodeWithTag(FileTestTags.SIDEBAR_HEADER).performClick()
        awaitTag(FileTestTags.PAGE)
        awaitTag(FileTestTags.row(filesFixture.track.id))
        runOnIdle { shortcuts.dispatch(ShellShortcut.NavigateBack) }
        waitForIdle()
        onNodeWithTag(FileTestTags.PAGE).assertDoesNotExist()
        runOnIdle { shortcuts.dispatch(ShellShortcut.NavigateForward) }
        awaitTag(FileTestTags.PAGE)
    }

    @Test
    fun thePaletteOpensFiles() = inShell {
        runOnIdle { shortcuts.dispatch(ShellShortcut.CommandPalette) }
        waitForIdle()
        onNodeWithTag(CommandPaletteTestTags.FIELD).performTextInput("files open")
        waitForIdle()
        onNodeWithTag(CommandPaletteTestTags.command("files.open")).performClick()
        awaitTag(FileTestTags.PAGE)
    }

    @Test
    fun showInFilesSearchesForTheName() = inShell {
        runOnIdle { controller.openFilesPage!!("measure.py") }
        awaitTag(FileTestTags.row(filesFixture.script.id))
        onNodeWithTag(FileTestTags.row(filesFixture.track.id)).assertDoesNotExist()
        assertEquals("measure.py", controller.pageState.query)
    }

    @Test
    fun anInboxItemAboutAnUnusedFileCanBeKeptShownAndDeleted() {
        val item = InboxItem(
            id = "f1", kind = NotificationKind.LinkCheck, sourceKey = "check:files-unused:f1", at = System.currentTimeMillis() - 3_600_000, readAt = null, archivedAt = null,
            actor = null, workspaceId = InMemoryInboxRepository.ONTIC, workspaceName = "Ontic Labs", pageId = null, pageTitle = null, pageIcon = null,
            target = null, excerpt = null, quote = null,
            check = CheckFacts(CheckNames.FILES_UNUSED, CheckNames.fileSubject(InMemoryInboxRepository.ONTIC, filesFixture.oldTable.id), subjectName = "results-old.xlsx", thresholdDays = 7),
        )
        inShell(listOf(item)) {
            onNodeWithText("results-old.xlsx hasn’t been on any page for a week", substring = true).assertExists()
            onNodeWithText("Account").assertDoesNotExist()
            onNodeWithTag("check-keep").assertExists()
            onNodeWithTag("check-delete-file").performClick()
            waitForIdle()
            onNodeWithText("results-old.xlsx isn’t on any page. You can’t undo this.").assertExists()
            onNodeWithText("Cancel").performClick()
            waitForIdle()
            onNodeWithTag("check-show-file").performClick()
            waitForIdle()
            assertTrue(ShowInFiles.request != null || controller.pageState.query == "results-old.xlsx")
        }
    }
}
