package io.hiki.app.settings

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.expressiveLightColorScheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.unit.dp
import io.hiki.app.HikiApp
import io.hiki.app.SessionState
import io.hiki.app.accounts.SignInOutcome
import io.hiki.app.accounts.StubAccountBackend
import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.data.PersistedSidebarLocalSettings
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.shell.ShellShortcuts
import io.hiki.app.theme.HikiTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** The Settings dialog in a headless desktop composition: opening, search, theme, phone navigation, Esc, members. */
@OptIn(ExperimentalTestApi::class)
class SettingsUiTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun cleanUp() = scope.cancel()

    private fun ComposeUiTest.waitForTag(tag: String) = waitUntil(timeoutMillis = 5_000) { onAllNodesWithTagCount(tag) > 0 }

    private fun ComposeUiTest.waitForNoTag(tag: String) = waitUntil(timeoutMillis = 5_000) { onAllNodesWithTagCount(tag) == 0 }

    private fun ComposeUiTest.onAllNodesWithTagCount(tag: String): Int = onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().size

    /** The app as the desktop window shows it: the window-level key hook feeding [ShellShortcuts], something focused. */
    private fun ComposeUiTest.showApp(preferences: DevicePreferences, shortcuts: ShellShortcuts) {
        setContent {
            val focus = remember { FocusRequester() }
            Box(Modifier.fillMaxSize().onPreviewKeyEvent(shortcuts::dispatch)) {
                HikiApp(SessionState.Opening, shortcuts, preferences = preferences)
                Box(Modifier.size(10.dp).focusRequester(focus).focusable().testTag("focus-target"))
            }
            LaunchedEffect(Unit) { focus.requestFocus() }
        }
        waitForIdle()
    }

    @Test
    fun ctrlCommaOpensSettingsCtrlFFocusesSearchAndEscClosesInOnePress() = runDesktopComposeUiTest(width = 1280, height = 800) {
        val shortcuts = ShellShortcuts()
        showApp(DevicePreferences(InMemoryKeyValueStorage()), shortcuts)
        onNodeWithTag("settings-dialog").assertDoesNotExist()
        onNodeWithTag("focus-target").performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.Comma) } }
        waitForTag("settings-dialog")
        // Desktop: focus starts in "Search settings".
        waitUntil(timeoutMillis = 5_000) { runCatching { onNodeWithTag("settings-search").assertIsFocused() }.isSuccess }
        // Away from the field, Ctrl+F brings it back.
        onNodeWithTag("settings-area-editing").performClick()
        onNodeWithTag("settings-area-editing").performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.F) } }
        waitForIdle()
        onNodeWithTag("settings-search").assertIsFocused()
        // Esc in the search field closes the whole dialog in one press.
        onNodeWithTag("settings-search").performKeyInput { pressKey(Key.Escape) }
        waitForNoTag("settings-dialog")
    }

    /** ui-settings-split.md §2.1: two dialogs, a cross-link that swaps in place, search that finds the other one's rows. */
    @Test
    fun settingsAndWorkspaceSettingsSwapInPlaceAndSearchFindsBoth() = runDesktopComposeUiTest(width = 1280, height = 800) {
        val host = testSettingsHost(SettingsDestination.Appearance)
        setContent { HikiTheme(darkTheme = false) { SettingsOverApp(host, backend = signedInSettingsStub(scope)) } }
        waitForTag("settings-cross-link")
        onNodeWithTag("settings-title", useUnmergedTree = true).assertTextEquals("Settings")
        onNodeWithTag("settings-area-workspace-general").assertDoesNotExist()
        onNodeWithTag("settings-workspace-chip").assertDoesNotExist()
        val opens = host.controller.openCount

        onNodeWithTag("settings-cross-link").performClick()
        waitForTag("settings-workspace-chip")
        waitForTag("settings-area-sharing")
        assertEquals(SettingsScope.Workspace, host.controller.scope)
        assertEquals(SettingsDestination.WorkspaceGeneral, host.controller.destination)
        assertEquals(opens, host.controller.openCount, "the dialog didn't open again")
        waitForNoTag("settings-area-appearance")

        // Ctrl+, in Workspace settings swaps back to yours, at the page it showed.
        onNodeWithTag("settings-dialog").performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.Comma) } }
        waitForTag("settings-area-appearance")
        assertEquals(SettingsDestination.Appearance, host.controller.destination)

        // "publish" in your Settings: the match is Workspace settings', under its own label; choosing it swaps.
        onNodeWithTag("settings-search").performTextInput("publish")
        waitForTag("settings-group-other")
        onNodeWithTag("settings-result-${SettingIds.WORKSPACE_ALLOW_PUBLISHING}").performClick()
        waitForIdle()
        assertEquals(SettingsScope.Workspace, host.controller.scope)
        assertEquals(SettingsDestination.WorkspaceSharing, host.controller.destination)
    }

    @Test
    fun ctrlShiftCommaOpensWorkspaceSettings() = runDesktopComposeUiTest(width = 1280, height = 800) {
        val host = testSettingsHost()
        host.controller.close()
        setContent { HikiTheme(darkTheme = false) { SettingsOverApp(host, backend = signedInSettingsStub(scope)) } }
        waitUntil(timeoutMillis = 5_000) { host.controller.workspaceSettingsAvailable }
        runOnIdle { host.controller.open(SettingsScope.Workspace) }
        waitForTag("settings-workspace-chip")
        onNodeWithTag("settings-dialog").performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.Comma) } }
        waitForTag("settings-area-editing")
        onNodeWithTag("settings-dialog").performKeyInput { withKeyDown(Key.CtrlLeft) { withKeyDown(Key.ShiftLeft) { pressKey(Key.Comma) } } }
        waitForTag("settings-workspace-chip")
        assertEquals(SettingsScope.Workspace, host.controller.scope)
    }

    @Test
    fun searchListsSettingsUnderTheirCategoryAndOpensTheChosenOne() = runDesktopComposeUiTest(width = 1280, height = 800) {
        val host = testSettingsHost(SettingsDestination.About)
        setContent { HikiTheme(darkTheme = false) { SettingsOverApp(host, backend = signedInSettingsStub(scope)) } }
        waitForTag("settings-search")
        onNodeWithTag("settings-search").performTextInput("dark")
        waitForTag("settings-result-${SettingIds.THEME}")
        // The pane follows the first matching page, and the matching row is highlighted there.
        assertEquals(SettingsDestination.Appearance, host.controller.destination)
        onNodeWithTag("settings-result-${SettingIds.THEME}").performClick()
        waitForIdle()
        onNodeWithTag("setting-${SettingIds.THEME}", useUnmergedTree = true)
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Search result"))
            .assertIsDisplayed()

        // Enter opens the first result: a setting further down another page, scrolled into view.
        onNodeWithTag("settings-search-clear").performClick()
        onNodeWithTag("settings-search").performTextInput("ligatures")
        onNodeWithTag("settings-search").performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        assertEquals(SettingsDestination.Editing, host.controller.destination)
        onNodeWithTag("setting-${SettingIds.CODE_LIGATURES}", useUnmergedTree = true).assertIsDisplayed()

        onNodeWithTag("settings-search-clear").performClick()
        onNodeWithTag("settings-search").performTextInput("xyzzy")
        waitForTag("settings-no-results")
    }

    @Test
    fun choosingDarkAppliesToTheWholeAppAtOnce() = runDesktopComposeUiTest(width = 1280, height = 800) {
        val preferences = DevicePreferences(InMemoryKeyValueStorage())
        val shortcuts = ShellShortcuts()
        showApp(preferences, shortcuts)
        runOnIdle { shortcuts.dispatch(io.hiki.app.shell.ShellShortcut.Settings) }
        waitForTag("settings-theme-dark")
        // The dialog's surface (the sidebar's padding, left of the items) in the theme's surfaceContainer.
        fun sidebarPixel(): Int {
            val image = onNodeWithTag("settings-dialog").captureToImage().toPixelMap()
            return image[6, image.height / 2].toArgb()
        }
        onNodeWithTag("settings-theme-light").performClick()
        waitForIdle()
        assertEquals(expressiveLightColorScheme().surfaceContainer.toArgb(), sidebarPixel())
        onNodeWithTag("settings-theme-dark").performClick()
        waitForIdle()
        assertEquals(ThemeMode.Dark, preferences.theme.value)
        assertEquals(darkColorScheme().surfaceContainer.toArgb(), sidebarPixel())
    }

    @Test
    fun onAPhoneTheListComesFirstThenThePageThenBack() = runDesktopComposeUiTest(width = 412, height = 915) {
        val host = testSettingsHost()
        setContent {
            HikiTheme(darkTheme = false) {
                androidx.compose.runtime.CompositionLocalProvider(LocalReducedMotion provides true) { SettingsOverApp(host, signedInSettingsStub(scope)) }
            }
        }
        waitForTag("settings-list")
        onNodeWithTag("settings-page").assertDoesNotExist()
        onNodeWithTag("settings-area-editing").performClick()
        waitForTag("settings-page")
        waitForNoTag("settings-list")
        onNodeWithTag("settings-smart-quotes").assertIsDisplayed()
        onNodeWithTag("settings-back").performClick()
        waitForTag("settings-list")
        waitForNoTag("settings-page")
        // Close at the start of the list's top bar.
        onNodeWithTag("settings-close").performClick()
        waitForNoTag("settings-dialog")
    }

    /** The user's review (2026-11-17): no Sidebar width on Appearance (the rail is resized by dragging), nor in search. */
    @Test
    fun appearanceHasNoSidebarWidth() = runDesktopComposeUiTest(width = 1280, height = 800) {
        val storage = InMemoryKeyValueStorage()
        val controller = SettingsController().also { it.open(SettingsDestination.Appearance) }
        val host = SettingsHost(controller, DevicePreferences(storage), PersistedSidebarLocalSettings(storage), shortcuts = null)
        setContent { HikiTheme(darkTheme = false) { SettingsOverApp(host, backend = null) } }
        waitForTag("settings-text-size")
        assertEquals(0, onAllNodesWithTagCount("settings-sidebar-width"))
        assertEquals(0, onAllNodes(hasText("Sidebar width"), useUnmergedTree = true).fetchSemanticsNodes().size)
        runOnIdle { controller.query = "sidebar width" }
        waitForIdle()
        assertEquals(0, onAllNodes(hasText("Sidebar width"), useUnmergedTree = true).fetchSemanticsNodes().size)
    }

    /** Editing → Dates and times: the Date format menu lists every format by today's date; a choice applies at once. */
    @Test
    fun theDateFormatMenuChangesHowDatesAreWritten() = runDesktopComposeUiTest(width = 1280, height = 800) {
        val storage = InMemoryKeyValueStorage()
        val controller = SettingsController().also { it.open(SettingsDestination.Editing) }
        val preferences = DevicePreferences(storage)
        val host = SettingsHost(controller, preferences, PersistedSidebarLocalSettings(storage), shortcuts = null)
        try {
            setContent { HikiTheme(darkTheme = false) { SettingsOverApp(host, backend = null) } }
            waitForTag("settings-date-format")
            onNodeWithTag("settings-date-format").performScrollTo().performClick()
            waitForTag("settings-date-format-option-${DateFormat.Iso.ordinal}")
            // Every format is offered, System first with its example.
            assertEquals(DateFormat.entries.size, DateFormat.entries.count { format -> onAllNodesWithTagCount("settings-date-format-option-${format.ordinal}") > 0 })
            onNodeWithTag("settings-date-format-option-${DateFormat.Iso.ordinal}").performClick()
            waitForIdle()
            assertEquals(DateFormat.Iso, preferences.editor.settings.value.dateFormat)
            assertEquals(DateFormat.Iso, HikiDateTime.dateFormat)
            assertEquals("2026-11-21", io.hiki.app.properties.formatDate(io.hiki.app.properties.CalendarDate(2026, 11, 21)))
            assertTrue(onNodeWithTag("settings-date-format-value", useUnmergedTree = true).fetchSemanticsNode().config[SemanticsProperties.Text].single().text.matches(Regex("\\d{4}-\\d{2}-\\d{2}")))
            onNodeWithTag("settings-time-format-12-hour").performScrollTo().performClick()
            waitForIdle()
            assertEquals("2026-11-21 9:00 AM", io.hiki.app.properties.formatDateTime("2026-11-21T09:00:00Z"))
        } finally {
            HikiDateTime.use(DateFormat.System, TimeFormat.System)
        }
    }

    /** The text size preview's segment is one tone up from the rows: `surfaceContainer` on the light pane's rows. */
    @Test
    fun theTextSizePreviewIsOneToneUp() = runDesktopComposeUiTest(width = 600, height = 200) {
        var expected = 0
        var rowTone = 0
        setContent {
            HikiTheme(darkTheme = false) {
                expected = androidx.compose.material3.MaterialTheme.colorScheme.surfaceContainer.toArgb()
                rowTone = io.hiki.app.identity.paneItemTone().toArgb()
                Box(Modifier.size(560.dp, 120.dp)) { TextSizePreview(TextSize.Default, index = 0, count = 2) }
            }
        }
        waitForIdle()
        val image = onNodeWithTag("settings-text-size-preview-segment", useUnmergedTree = true).captureToImage().toPixelMap()
        // Away from the corners and the centred text.
        assertEquals(expected, image[4, image.height / 2].toArgb())
        assertNotEquals(rowTone, image[4, image.height / 2].toArgb())
    }

    /**
     * Two accounts on one server, the second one's workspace open: Settings → Server, Workspace → Members and Servers
     * and accounts address each account by its own key, never the server's first account (which a server key names).
     */
    @Test
    fun withTwoAccountsOnOneServerThePagesUseTheOpenAccount() = runDesktopComposeUiTest(width = 1280, height = 800) {
        val backend = StubAccountBackend(signInDelayMillis = 0, scope = scope)
        val (serverKey, otherKey) = runBlocking {
            val first = (backend.signIn(TestServer) as SignInOutcome.SignedIn).server
            val second = (backend.addAccount(first.serverKey) as SignInOutcome.SignedIn).server
            backend.openWorkspace(second.accountKey, "personal")
            first.serverKey to second.accountKey
        }
        assertNotEquals(serverKey, otherKey)
        assertEquals(otherKey, backend.currentIdentity.value?.accountKey)
        val host = testSettingsHost(SettingsDestination.Server)
        setContent { HikiTheme(darkTheme = false) { SettingsOverApp(host, backend) } }
        waitUntil(timeoutMillis = 5_000) { "devices $otherKey" in backend.settingsCalls.toList() }
        assertTrue("account $otherKey" in backend.settingsCalls.toList())
        assertTrue("serverInfo $otherKey" in backend.settingsCalls.toList())

        runOnIdle { host.controller.navigate(SettingsDestination.WorkspaceMembers) }
        waitForTag("member-mira.k")
        assertTrue("members $otherKey" in backend.settingsCalls.toList())
        assertFalse(backend.settingsCalls.toList().any { it.endsWith(" $serverKey") }, "nothing reached the first account: ${backend.settingsCalls}")

        // Servers and accounts: one row per account; each opens its own account's page.
        runOnIdle { host.controller.navigate(SettingsDestination.ServersAndAccounts) }
        waitForTag("server-row-$otherKey")
        waitForTag("server-row-$serverKey")
        onNodeWithTag("server-row-$serverKey").performClick()
        waitUntil(timeoutMillis = 5_000) { "devices $serverKey" in backend.settingsCalls.toList() }
        assertTrue("account $serverKey" in backend.settingsCalls.toList())
    }

    @Test
    fun membersAddByUsernameAndChangeARoleWithUndo() = runDesktopComposeUiTest(width = 1280, height = 800) {
        val host = testSettingsHost(SettingsDestination.WorkspaceMembers)
        setContent { HikiTheme(darkTheme = false) { SettingsOverApp(host, signedInSettingsStub(scope)) } }
        waitForTag("member-mira.k")
        onNodeWithTag("members-add").performClick()
        waitForTag("add-people-dialog")
        onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag("add-people-dialog"))).performTextInput("nobody")
        onNodeWithTag("confirm-add-people").performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("No account @nobody on Hiki at home", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag("settings-close").assertExists()

        onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag("add-people-dialog"))).performTextInput("x")
        onNodeWithTag("confirm-add-people").performClick()
        waitForNoTag("add-people-dialog")
        waitForTag("member-nobodyx")

        onNodeWithTag("member-role-mira.k").performClick()
        waitForTag("role-viewer")
        onNodeWithTag("role-viewer").performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("Mira Kowalski is now a Viewer")).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(onAllNodes(hasText("Viewer")).fetchSemanticsNodes().isNotEmpty())
    }

    /**
     * Organization workspaces (the user's decision of 2026-11-17): someone outside the organization is added as a guest
     * (tagged "Guest"). One server is one organization, so there is no "Also add to Acme as a member" box (2026-12-01):
     * the note points Owners and Admins to the organization's People page.
     */
    @Test
    fun membersOfAnOrganizationWorkspaceAddOutsidersAsGuests() = runDesktopComposeUiTest(width = 1280, height = 800) {
        val host = testSettingsHost(SettingsDestination.WorkspaceMembers)
        val backend = signedInSettingsStub(scope, workspaceId = "acme-wiki").apply { membersOrganization = "Acme" }
        setContent { HikiTheme(darkTheme = false) { SettingsOverApp(host, backend) } }
        waitForTag("member-mira.k")
        onNodeWithTag("members-add").performClick()
        waitForTag("add-people-dialog")
        assertEquals(0, onAllNodesWithTagCount("add-people-to-organization"), "no organization box")
        assertTrue(onAllNodes(hasText("join this workspace as guests", substring = true)).fetchSemanticsNodes().isNotEmpty())
        assertTrue(onAllNodes(hasText("People page", substring = true)).fetchSemanticsNodes().isNotEmpty())
        onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag("add-people-dialog"))).performTextInput("outsider")
        onNodeWithTag("confirm-add-people").performClick()
        waitForNoTag("add-people-dialog")
        waitForTag("member-outsider")
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasText("@outsider was added as a guest", substring = true)).fetchSemanticsNodes().isNotEmpty() }
        assertTrue(onAllNodes(hasText("Guest", substring = true) and hasAnyAncestor(hasTestTag("member-outsider")), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty())
        assertEquals("outsider", backend.addMemberCalls.single())
    }
}
