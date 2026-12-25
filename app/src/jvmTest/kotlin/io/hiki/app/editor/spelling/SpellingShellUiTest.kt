package io.hiki.app.editor.spelling

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.hiki.app.commands.CommandPaletteTestTags
import io.hiki.app.shell.PHONE_PAGE_MENU_TAG
import io.hiki.app.shell.SPELLING_BUTTON_TAG
import io.hiki.app.shell.ShellShortcut
import io.hiki.app.spelling.FakeSpellEngine
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The Spelling sidebar in the app's shell, its button, F7, the palette and the phone's sheet (docs/ui-spelling.md). */
@OptIn(ExperimentalTestApi::class)
class SpellingShellUiTest {
    private var shell: SpellingShellFixture? = null

    @AfterTest
    fun cleanUp() {
        shell?.close()
    }

    private fun opened(engine: FakeSpellEngine, vararg texts: String) = SpellingShellFixture(engine).also {
        shell = it
        it.open(*texts)
    }

    private fun ComposeUiTest.count(tag: String) = onAllNodesWithTag(tag).fetchSemanticsNodes().size

    private fun ComposeUiTest.press(app: SpellingShellFixture, key: Key) {
        onNode(isFocused()).performKeyInput { pressKey(key) }
        app.settle(this)
    }

    @Test
    fun theSidebarIsWorkedThroughWithTheKeys() = runDesktopComposeUiTest(width = 1280, height = 800) {
        val app = opened(FakeSpellEngine(), "eins wrng", "zwei wcihtig", "drei the the", "vier hiki")
        app.show(this, firstText = "eins")
        onNodeWithTag(SPELLING_BUTTON_TAG).assertContentDescriptionEquals("Spelling, 4 mistakes")
        runOnIdle { app.shortcuts.dispatch(ShellShortcut.Spelling) }
        app.settle(this)
        assertEquals(1, count(SpellingPanelTestTags.PANEL))
        assertEquals(1, count(SpellingPanelTestTags.open("wrng")), "the first one is open")
        press(app, Key.DirectionDown)
        assertEquals(1, count(SpellingPanelTestTags.open("wcihtig")))
        press(app, Key.DirectionUp)
        press(app, Key.Enter)
        assertEquals("eins wrong", app.texts()[0])
        assertEquals(1, count(SpellingPanelTestTags.open("wcihtig")), "the next one is open")
        // The check in a closed row corrects without opening it.
        onNodeWithTag(SpellingPanelTestTags.take("hiki")).performClick()
        app.settle(this)
        assertEquals("vier hike", app.texts()[3])
        onNodeWithTag(SPELLING_BUTTON_TAG).assertContentDescriptionEquals("Spelling, 2 mistakes")
        press(app, Key.Escape)
        assertEquals(0, count(SpellingPanelTestTags.PANEL))
        // The button opens and closes it too.
        onNodeWithTag(SPELLING_BUTTON_TAG).performClick()
        app.settle(this)
        assertEquals(1, count(SpellingPanelTestTags.PANEL))
        onNodeWithTag(SPELLING_BUTTON_TAG).performClick()
        app.settle(this)
        assertEquals(0, count(SpellingPanelTestTags.PANEL))
    }

    @Test
    fun thePaletteOpensItAndTheLastMistakeLeavesNoMistakes() = runDesktopComposeUiTest(width = 1280, height = 800) {
        val app = opened(FakeSpellEngine(), "eins wrng", "zwei")
        app.show(this, firstText = "eins")
        runOnIdle { app.shortcuts.dispatch(ShellShortcut.CommandPalette) }
        waitForIdle()
        onNodeWithTag(CommandPaletteTestTags.FIELD).performTextInput("spelling")
        waitForIdle()
        onNodeWithTag(CommandPaletteTestTags.command("page.spelling")).performClick()
        app.settle(this)
        assertEquals(1, count(SpellingPanelTestTags.open("wrng")))
        press(app, Key.Enter)
        onNodeWithText("No mistakes").assertExists()
    }

    @Test
    fun aMissingLanguageIsDownloadedFromTheSidebar() = runDesktopComposeUiTest(width = 1280, height = 800) {
        val engine = FakeSpellEngine(notDownloaded = setOf("de"))
        val app = opened(engine, "eins wrng")
        app.show(this, firstText = "eins")
        onNodeWithTag(SPELLING_BUTTON_TAG).performClick()
        app.settle(this)
        assertTrue(engine.downloads.isEmpty())
        onNodeWithTag(SpellingPanelTestTags.DOWNLOAD).performClick()
        // Closing the sidebar doesn't stop the download.
        onNodeWithTag(SPELLING_BUTTON_TAG).performClick()
        app.settle(this)
        onNodeWithTag(SPELLING_BUTTON_TAG).performClick()
        app.settle(this)
        assertEquals(listOf("de"), engine.downloads)
        assertEquals(0, count(SpellingPanelTestTags.DOWNLOAD))
        assertEquals(1, count(SpellingPanelTestTags.row("wrng")) + count(SpellingPanelTestTags.open("wrng")))
    }

    @Test
    fun aNarrowWindowGetsItOverThePage() = runDesktopComposeUiTest(width = 900, height = 700) {
        val app = opened(FakeSpellEngine(), "eins wrng")
        app.show(this, width = 900, height = 700, firstText = "eins")
        val before = onNodeWithText("eins", substring = true).getUnclippedBoundsInRoot()
        onNodeWithTag(SPELLING_BUTTON_TAG).performClick()
        app.settle(this)
        assertEquals(1, count(SpellingPanelTestTags.PANEL))
        assertEquals(before, onNodeWithText("eins", substring = true).getUnclippedBoundsInRoot(), "the page keeps its place")
    }

    @Test
    fun thePhoneGetsASheetFromItsMenu() = runDesktopComposeUiTest(width = 390, height = 780) {
        val app = opened(FakeSpellEngine(), "eins wrng", "zwei wcihtig")
        app.show(this, width = 390, height = 780, firstText = "eins")
        assertEquals(0, count(SPELLING_BUTTON_TAG))
        onNodeWithTag(PHONE_PAGE_MENU_TAG).performClick()
        waitForIdle()
        onNodeWithText("Spelling").performClick()
        app.settle(this)
        assertEquals(1, count(SpellingPanelTestTags.SHEET))
        onNodeWithTag(SpellingPanelTestTags.take("wcihtig")).performClick()
        app.settle(this)
        assertEquals("zwei wichtig", app.texts()[1])
        onNodeWithContentDescription("Close").performClick()
        app.settle(this)
        assertEquals(0, count(SpellingPanelTestTags.SHEET))
    }

    @Test
    fun withoutLanguagesOrSwitchesNothingShows() = runDesktopComposeUiTest(width = 1280, height = 800) {
        val app = opened(FakeSpellEngine(), "eins wrng")
        app.show(this, firstText = "eins")
        assertEquals(1, count(SPELLING_BUTTON_TAG))
        runOnIdle {
            app.preferences.setSpellCheck(false)
            app.preferences.setGrammarCheck(false)
        }
        app.settle(this)
        assertEquals(0, count(SPELLING_BUTTON_TAG))
        runOnIdle { app.shortcuts.dispatch(ShellShortcut.Spelling) }
        app.settle(this)
        assertEquals(0, count(SpellingPanelTestTags.PANEL))
    }
}
