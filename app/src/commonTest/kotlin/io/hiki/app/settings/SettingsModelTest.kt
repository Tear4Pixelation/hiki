package io.hiki.app.settings

import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.editor.SmartQuotes
import io.hiki.app.shell.ShellShortcut
import io.hiki.app.shell.shellShortcutFor
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Settings' model: the search catalog, the preferences and their storage, smart punctuation, the shortcuts. */
class SettingsModelTest {
    private val everything = SettingsAvailability(
        workspaceName = "Acme wiki",
        hasMembers = true,
        serverName = "Hiki at home",
        hasServerList = true,
        isServerAdmin = true,
        hasAccount = true,
        dynamicColor = false,
        hasSidebar = true,
    )

    // region Search

    @Test
    fun yourSettingsHaveTheSpecsGroupsInOrder() {
        val areas = settingsAreas(everything.copy(accountName = "Jan", hasAgents = true), SettingsScope.Personal)
        assertEquals(listOf("Jan · Hiki at home", "Jan · Hiki at home", "Preferences", "Preferences", "This device", "This device"), areas.map { it.group })
        assertEquals(listOf("Account", "Agents", "Appearance", "Editing", "Servers and accounts", "About Hiki"), areas.map { it.label })
        assertEquals("J", areas.single { it.destination == SettingsDestination.Server }.userInitials?.take(1))
    }

    @Test
    fun workspaceSettingsHaveGeneralMembersAndSharing() {
        val areas = settingsAreas(everything, SettingsScope.Workspace)
        assertEquals(listOf("General", "Members & Groups", "Sharing"), areas.map { it.label })
        assertTrue(areas.all { it.group.isBlank() && it.scope == SettingsScope.Workspace })
        assertEquals(listOf("General", "Who has access", "Sharing"), settingsAreas(everything.copy(personalWorkspace = true), SettingsScope.Workspace).map { it.label })
    }

    @Test
    fun aPageGuestHasNoWorkspaceSettings() {
        val guest = everything.copy(hasWorkspaceSettings = false)
        assertTrue(settingsAreas(guest, SettingsScope.Workspace).isEmpty())
        assertTrue(settingEntries(guest).none { it.destination.scope == SettingsScope.Workspace })
    }

    @Test
    fun aLocalWorkspaceHasThisComputerAndGeneralOnly() {
        val local = SettingsAvailability(workspaceName = "My notes", serverName = "On this computer", hasServerList = true, localWorkspace = true, hasAgents = true)
        val personal = settingsAreas(local, SettingsScope.Personal)
        assertEquals(listOf("This computer", "Appearance", "Editing", "Servers and accounts", "About Hiki"), personal.map { it.label })
        assertEquals("On this computer", personal.first().group)
        assertEquals(listOf("General"), settingsAreas(local, SettingsScope.Workspace).map { it.label })
        assertEquals(listOf("Share this workspace"), settingEntries(local).filter { it.settingId == SettingIds.WORKSPACE_SHARE_LOCAL }.map { it.label })
    }

    @Test
    fun theWebAppHasNoServerListAndItsDeviceGroupIsApp() {
        val areas = settingsAreas(SettingsAvailability(serverName = "Ontic cloud", hasServerList = false, isWeb = true), SettingsScope.Personal)
        assertEquals(listOf("Account", "Appearance", "Editing", "About Hiki"), areas.map { it.label })
        assertEquals("App", areas.last().group)
        assertTrue(settingsAreas(SettingsAvailability(serverName = "Ontic cloud"), SettingsScope.Workspace).isEmpty(), "no workspace, no Workspace settings")
    }

    @Test
    fun searchFindsBothDialogsAndTellsThemApart() {
        val results = searchSettings("publish", settingsAreas(everything), settingEntries(everything))
        assertTrue(results.inScope(SettingsScope.Personal).isEmpty, "nothing of yours is about publishing")
        val workspace = results.inScope(SettingsScope.Workspace)
        assertEquals(listOf(SettingsDestination.WorkspaceSharing), workspace.groups.map { it.area.destination })
        assertTrue(SettingIds.WORKSPACE_ALLOW_PUBLISHING in workspace.matchingIds)
        assertEquals(SettingsDestination.WorkspaceSharing, AllowPublishingEntry.destination)
    }

    @Test
    fun aQueryFindsSettingsUnderTheirCategoryByKeyword() {
        val results = searchSettings("dark", settingsAreas(everything), settingEntries(everything))
        val appearance = results.groups.single { it.area.destination == SettingsDestination.Appearance }
        assertEquals(listOf("Theme"), appearance.settings.map { it.label })
        assertEquals(setOf(SettingIds.THEME), results.matchingIds)
    }

    @Test
    fun aCategoryMatchesByItsOwnLabelEvenWithoutMatchingSettings() {
        val results = searchSettings("appear", settingsAreas(everything), settingEntries(everything))
        assertEquals(listOf(SettingsDestination.Appearance), results.groups.map { it.area.destination })
        assertTrue(results.groups.single().settings.isEmpty())
    }

    @Test
    fun everyWordMustMatchAndAccentsAndCaseDoNotMatter() {
        val areas = settingsAreas(everything)
        val entries = settingEntries(everything)
        assertEquals(listOf("Smart quotes and dashes"), searchSettings("SMART dash", areas, entries).groups.flatMap { it.settings }.map { it.label })
        assertEquals(listOf("Smart quotes and dashes"), searchSettings("smárt", areas, entries).groups.flatMap { it.settings }.map { it.label })
        assertTrue(searchSettings("smart xyzzy", areas, entries).isEmpty)
    }

    @Test
    fun theMatchedCharactersAreFound() {
        assertEquals(listOf(0..4), matchedRanges("Theme", "theme"))
        assertEquals(listOf(6..11, 17..21), matchedRanges("Smart quotes and dashes", "quotes dashe"))
    }

    @Test
    fun choosingAResultOpensItsPageAndAsksForTheHighlight() {
        val controller = SettingsController()
        controller.open()
        val ligatures = settingEntries(everything).single { it.settingId == SettingIds.CODE_LIGATURES }
        controller.reveal(ligatures)
        assertEquals(SettingsDestination.Editing, controller.destination)
        assertTrue(controller.showsPage)
        assertEquals(SettingIds.CODE_LIGATURES, controller.highlight?.settingId)
        controller.reveal(ligatures)
        assertEquals(2, controller.highlight?.serial, "the same result again pulses again")
    }

    // endregion

    // region Controller

    @Test
    fun theTwoDialogsSwapInPlaceAndEachKeepsItsLastPage() {
        val controller = SettingsController()
        controller.open()
        assertEquals(SettingsScope.Personal, controller.scope)
        controller.navigate(SettingsDestination.Editing)
        val opens = controller.openCount
        controller.swap(SettingsScope.Workspace)
        assertEquals(SettingsScope.Workspace, controller.scope)
        assertEquals(SettingsDestination.WorkspaceGeneral, controller.destination)
        assertEquals(opens, controller.openCount, "a swap doesn't open the dialog again")
        controller.navigate(SettingsDestination.WorkspaceSharing)
        controller.swap(SettingsScope.Personal)
        assertEquals(SettingsDestination.Editing, controller.destination)
        controller.close()
        controller.open(SettingsScope.Workspace)
        assertEquals(SettingsDestination.WorkspaceGeneral, controller.destination, "Workspace settings opens at General")
        controller.reveal(settingEntries(everything).single { it.settingId == SettingIds.CODE_LIGATURES })
        assertEquals(SettingsScope.Personal, controller.scope, "a result of the other dialog swaps it in")
    }

    @Test
    fun settingsReopensAtTheLastPageAndPhonesShowTheListFirst() {
        val controller = SettingsController()
        assertEquals(SettingsDestination.Server, controller.destination, "Account first (Appearance without an account)")
        controller.open()
        assertFalse(controller.showsPage)
        controller.navigate(SettingsDestination.Editing)
        assertTrue(controller.showsPage)
        controller.query = "x"
        controller.close()
        assertEquals("", controller.query)
        controller.open()
        assertEquals(SettingsDestination.Editing, controller.destination)
        assertFalse(controller.showsPage)
    }

    @Test
    fun workspaceSettingsOpensItsPageAndBackGoesToTheList() {
        val controller = SettingsController()
        controller.open(SettingsDestination.WorkspaceGeneral)
        assertTrue(controller.showsPage)
        controller.back()
        assertFalse(controller.showsPage)
        controller.navigate(SettingsDestination.ServerDetail("server-1"))
        controller.back()
        assertEquals(SettingsDestination.ServersAndAccounts, controller.destination)
        assertTrue(controller.showsPage, "a server's page goes back to Servers and accounts")
    }

    // endregion

    // region Preferences

    @Test
    fun interfaceScaleStepsSnapsAndPersistsPerDevice() {
        val storage = InMemoryKeyValueStorage()
        val preferences = DevicePreferences(storage)
        assertEquals(100, preferences.interfaceScale.value)
        preferences.increaseInterfaceScale()
        assertEquals(110, preferences.interfaceScale.value)
        assertEquals("110", storage.read("ui.interfaceScale"))
        preferences.setInterfaceScale(140) // between steps: the nearest one
        assertEquals(150, preferences.interfaceScale.value)
        preferences.setInterfaceScale(200)
        preferences.increaseInterfaceScale() // the largest stays
        assertEquals(200, preferences.interfaceScale.value)
        assertEquals(200, DevicePreferences(storage).interfaceScale.value)
        preferences.resetInterfaceScale()
        repeat(10) { preferences.decreaseInterfaceScale() }
        assertEquals(75, preferences.interfaceScale.value)
        storage.write("ui.interfaceScale", "137")
        assertEquals(100, DevicePreferences(storage).interfaceScale.value, "a value that isn't a step falls back to the default")
        assertEquals("125 %", InterfaceScale.label(125))
    }

    @Test
    fun appearancePreferencesPersistUnderTheSpecsKeys() {
        val storage = InMemoryKeyValueStorage()
        val preferences = DevicePreferences(storage)
        assertEquals(ThemeMode.System, preferences.theme.value)
        preferences.setTheme(ThemeMode.Dark)
        preferences.setTextSize(TextSize.Larger)
        preferences.setMotion(MotionPreference.Reduced)
        preferences.setDynamicColor(true)
        assertEquals("dark", storage.read("ui.theme"))
        assertEquals("larger", storage.read("ui.textScale"))
        assertEquals("reduced", storage.read("ui.motion"))
        assertEquals("true", storage.read("ui.dynamicColor"))
        val reloaded = DevicePreferences(storage)
        assertEquals(ThemeMode.Dark, reloaded.theme.value)
        assertEquals(1.3f, reloaded.textSize.value.scale)
        assertEquals(MotionPreference.Reduced, reloaded.motion.value)
        assertTrue(reloaded.dynamicColor.value)
    }

    @Test
    fun editorDefaultsAreTheSpecs() {
        val settings = DevicePreferences(InMemoryKeyValueStorage()).editor.settings.value
        assertEquals(PageWidth.Standard, settings.pageWidth)
        assertTrue(settings.smartQuotes)
        assertEquals(CodeTabWidth.Four, settings.codeTabWidth)
        assertEquals("    ", settings.codeTabWidth.text)
    }

    @Test
    fun showingOthersWhereIAmIsOnByDefaultPerAccountAndFoundBySearch() {
        val storage = InMemoryKeyValueStorage()
        val editor = EditorPreferences(storage)
        editor.useAccount("server-1:jan")
        assertTrue(editor.settings.value.showPresence, "on by default (A28)")
        editor.setShowPresence(false)
        assertEquals("false", storage.read("account/server-1:jan/presence.showMe"))
        editor.useAccount("server-1:jan.work")
        assertTrue(editor.settings.value.showPresence, "another account keeps its own")
        editor.useAccount("server-1:jan")
        assertFalse(editor.settings.value.showPresence)

        val found = searchSettings("presence", settingsAreas(everything), settingEntries(everything)).groups.flatMap { it.settings }
        assertEquals(listOf(SettingIds.SHOW_PRESENCE), found.map { it.settingId })
        assertEquals(SettingsDestination.Server, found.single().destination, "Account → Privacy (ui-settings-split.md #17)")
    }

    @Test
    fun editingSettingsArePerAccountAndSpellCheckPerDevice() {
        val storage = InMemoryKeyValueStorage()
        val editor = EditorPreferences(storage)
        editor.useAccount("server-1:jan")
        editor.setSmartQuotes(false)
        editor.setCodeTabWidth(CodeTabWidth.Two)
        editor.setSpellCheck(false)
        assertEquals("false", storage.read("account/server-1:jan/editor.smartQuotes"))
        assertEquals("2", storage.read("account/server-1:jan/code.tabWidth"))
        assertEquals("false", storage.read("editor.spellCheck"))

        editor.useAccount("server-1:jan.work")
        assertTrue(editor.settings.value.smartQuotes, "another account keeps its own (default) value")
        assertEquals(CodeTabWidth.Four, editor.settings.value.codeTabWidth)
        assertFalse(editor.settings.value.spellCheck, "spell check is the device's")

        editor.useAccount("server-1:jan")
        assertFalse(editor.settings.value.smartQuotes)
        assertEquals(CodeTabWidth.Two, editor.settings.value.codeTabWidth)
    }

    @Test
    fun theFormerSpellCheckValueIsTheKeyboardsNow() {
        val storage = InMemoryKeyValueStorage(mapOf("editor.spellCheck" to "false"))
        val editor = EditorPreferences(storage)
        assertFalse(editor.settings.value.keyboardAutocorrect)
        assertTrue(editor.settings.value.spellCheck, "Hiki's own checking starts on")
        editor.setSpellCheck(false)
        editor.setKeyboardAutocorrect(true)
        val reloaded = EditorPreferences(storage).settings.value
        assertFalse(reloaded.spellCheck)
        assertTrue(reloaded.keyboardAutocorrect)

        val fresh = InMemoryKeyValueStorage()
        EditorPreferences(fresh).setSpellCheck(false)
        assertFalse(EditorPreferences(fresh).settings.value.spellCheck, "not taken for a former value")
        assertTrue(EditorPreferences(fresh).settings.value.keyboardAutocorrect)
    }

    @Test
    fun spellingLanguagesArePerAccount() {
        val storage = InMemoryKeyValueStorage()
        val editor = EditorPreferences(storage)
        editor.useAccount("server-1:jan")
        assertNull(editor.settings.value.spellLanguages)
        editor.spelling.removeLanguage("fr", shown = listOf("de", "en", "fr"))
        assertEquals(listOf("de", "en"), editor.settings.value.spellLanguages)
        assertEquals(setOf("fr"), editor.settings.value.removedSpellLanguages)
        editor.setSpellVariant("en", "en-GB")
        editor.setDetectSpellLanguages(false)
        editor.setGrammarCheck(false)
        val saved = editor.settings.value
        assertEquals(saved, EditorPreferences(storage).also { it.useAccount("server-1:jan") }.settings.value)
        editor.useAccount("server-1:mira")
        assertEquals(EditorSettings(grammarCheck = false), editor.settings.value)
    }

    // endregion

    // region Smart quotes and dashes

    private fun curl(textWithQuoteAtEnd: String): Char? = SmartQuotes.replacementFor(textWithQuoteAtEnd, textWithQuoteAtEnd.lastIndex)

    @Test
    fun quotesOpenAfterSpaceAndCloseAfterText() {
        assertEquals('“', curl("\""))
        assertEquals('“', curl("Say \""))
        assertEquals('”', curl("Say “Hi\""))
        assertEquals('’', curl("don'"))
        assertEquals('‘', curl("(\'"))
    }

    @Test
    fun quotesStayStraightInCodeFormulasLinksAndAfterABackslash() {
        assertNull(curl("`code \""))
        assertNull(curl("a `x` and `still code '"))
        assertNull(curl("{= \"text"))
        assertNull(curl("[label](hiki:page/1234 \""))
        assertNull(curl("a \\\""))
        assertEquals('“', curl("a `x` then \""), "after a closed code span")
    }

    @Test
    fun twoHyphensAfterTextBecomeAnEnDashButNotAtTheStartOfALine() {
        assertTrue(SmartQuotes.isDash("a--", 2))
        assertFalse(SmartQuotes.isDash("--", 1), "--- is a divider")
        assertFalse(SmartQuotes.isDash("  --", 3), "- is a list item")
        assertFalse(SmartQuotes.isDash("`a--", 3), "in code")
        assertFalse(SmartQuotes.isDash("a-", 1))
    }

    // endregion

    @Test
    fun ctrlCommaIsSettingsAndCtrlFIsFind() {
        assertEquals(ShellShortcut.Settings, shellShortcutFor(',', isPrimaryModifierPressed = true, isShiftPressed = false, isAltPressed = false))
        assertEquals(ShellShortcut.WorkspaceSettings, shellShortcutFor(',', isPrimaryModifierPressed = true, isShiftPressed = true, isAltPressed = false))
        assertEquals(ShellShortcut.Find, shellShortcutFor('f', isPrimaryModifierPressed = true, isShiftPressed = false, isAltPressed = false))
        assertNull(shellShortcutFor(',', isPrimaryModifierPressed = false, isShiftPressed = false, isAltPressed = false))
    }

    @Test
    fun spellingIsAPageAndItsSettingsAreFound() {
        val withSpelling = everything.copy(hasSpelling = true)
        val labels = settingsAreas(withSpelling, SettingsScope.Personal).map { it.label }
        assertEquals(labels.indexOf("Editing") + 1, labels.indexOf("Spelling"))
        fun found(query: String) = searchSettings(query, settingsAreas(withSpelling), settingEntries(withSpelling)).groups.associate { group -> group.area.label to group.settings.map { it.label } }
        assertEquals(mapOf("Spelling" to listOf("Grammar")), found("grammar"))
        assertEquals(setOf("Spelling"), found("spell check").keys)
        assertEquals(mapOf("Spelling" to listOf("Your words")), found("dictionary"))
        assertEquals(mapOf("Spelling" to listOf("Add language")), found("add language"))
        assertEquals(emptyMap(), found("autocorrect"), "no keyboard that corrects")
    }

    @Test
    fun withoutACheckerOnlyTheKeyboardsAutocorrectIsLeft() {
        val withKeyboard = everything.copy(hasKeyboardAutocorrect = true)
        assertFalse(settingsAreas(withKeyboard).any { it.destination == SettingsDestination.Spelling })
        assertEquals(SettingsDestination.Editing, settingEntries(withKeyboard).single { it.settingId == SettingIds.KEYBOARD_AUTOCORRECT }.destination)
        val withBoth = withKeyboard.copy(hasSpelling = true)
        assertEquals(SettingsDestination.Spelling, settingEntries(withBoth).single { it.settingId == SettingIds.KEYBOARD_AUTOCORRECT }.destination)
        assertEquals(emptyList(), settingEntries(everything).filter { it.destination == SettingsDestination.Spelling || it.settingId == SettingIds.KEYBOARD_AUTOCORRECT })
    }
}
