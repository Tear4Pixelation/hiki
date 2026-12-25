package io.hiki.app.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import androidx.compose.ui.test.getBoundsInRoot
import io.hiki.app.spelling.FakeSpellEngine
import io.hiki.app.spelling.SpellLanguageState
import io.hiki.app.spelling.SpellLanguageUpdate
import io.hiki.app.theme.HikiTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Settings → Spelling and the row that leads to it, in every state (docs/ui-spelling.md "Settings"). */
@OptIn(ExperimentalTestApi::class)
class SpellingPageUiTest {
    private fun ComposeUiTest.show(fixture: SpellingFixture) {
        setContent { HikiTheme(darkTheme = false) { fixture.Provide { SettingsOverApp(fixture.host, backend = null) } } }
        waitForIdle()
    }

    private fun page(fixture: SpellingFixture, test: ComposeUiTest.() -> Unit) = runDesktopComposeUiTest(width = 1280, height = 1000) {
        show(fixture)
        test()
    }

    private fun apps() = FakeSpellEngine()

    private fun ComposeUiTest.assertRow(code: String, vararg texts: String) = texts.forEach { text ->
        onNode(hasText(text) and hasAnyAncestor(hasTestTag("settings-language-$code")), useUnmergedTree = true).assertExists("$code: $text")
    }

    @Test
    fun theSwitches() {
        val fixture = SpellingFixture(apps())
        page(fixture) {
            onNodeWithTag("settings-spelling").performClick()
            onNodeWithTag("settings-grammar").performClick()
            onNodeWithTag("settings-detect-languages").performClick()
            val settings = fixture.preferences.settings.value
            assertEquals(listOf(false, false, false), listOf(settings.spellCheck, settings.grammarCheck, settings.detectSpellLanguages))
            onNodeWithText("Adds a language when you write in it").assertIsDisplayed()
        }
    }

    @Test
    fun inTheAppsALanguageHasOnlyItsVariantAndRemove() {
        val fixture = SpellingFixture(apps())
        page(fixture) {
            assertRow("en", "English", "British")
            onAllNodesWithTag("settings-download-en").assertCountEquals(0)
            onNodeWithTag("settings-variant-en").performClick()
            waitForIdle()
            onNodeWithTag("settings-variant-en-option-0", useUnmergedTree = true).performClick()
            waitForIdle()
            assertRow("en", "American")
            assertEquals(mapOf("en" to "en-US"), fixture.preferences.settings.value.spellVariants)
            onNodeWithContentDescription("Remove English").performClick()
            onNodeWithContentDescription("Remove German").performClick()
            waitForIdle()
            onNodeWithTag("settings-language-en").assertDoesNotExist()
            onNodeWithTag("settings-add-language").assertIsDisplayed()
            assertEquals(emptyList(), fixture.languages.mine.value)
        }
    }

    @Test
    fun aDownloadOnTheWebFromTheButtonToTheSize() {
        val fixture = SpellingFixture()
        fixture.engine.setState("de", SpellLanguageState.NotDownloaded(5_600_000))
        page(fixture) {
            onNodeWithText("Asks before it downloads one").assertIsDisplayed()
            assertRow("de", "Not downloaded", "5.6 MB")
            onNodeWithContentDescription("Download German, 5.6 MB").performClick()
            assertEquals(listOf("de"), fixture.engine.downloads)
            fixture.engine.setState("de", SpellLanguageState.Downloading(0.456f))
            waitForIdle()
            assertRow("de", "Downloading, 45 %")
            onNodeWithContentDescription("Downloading German").assertExists()
            onAllNodesWithTag("settings-download-de").assertCountEquals(0)
            fixture.engine.finish("de", isInstalled = false)
            waitForIdle()
            assertRow("de", "The download failed", "Try again")
            onNodeWithTag("settings-download-de").performClick()
            assertEquals(listOf("de", "de"), fixture.engine.downloads)
            fixture.engine.finish("de")
            waitForIdle()
            assertRow("de", "3 MB")
            onNodeWithContentDescription("Remove German").performClick()
            assertEquals(listOf("de"), fixture.engine.removed)
        }
    }

    @Test
    fun anUpdate() {
        val fixture = SpellingFixture(FakeSpellEngine(downloadsLanguages = true))
        fixture.engine.setUpdate("en", SpellLanguageUpdate("2", 4_400_000))
        page(fixture) {
            assertRow("en", "3 MB", "British", "Update 4.4 MB")
            onNodeWithContentDescription("Update English, 4.4 MB").performClick()
            assertEquals(listOf("en"), fixture.engine.updated)
            waitForIdle()
            assertRow("en", "Updating, 0 %", "British")
            fixture.engine.finish("en", isInstalled = false)
            waitForIdle()
            assertRow("en", "The update failed", "Try again")
            onNodeWithTag("settings-download-en").performClick()
            fixture.engine.finish("en")
            waitForIdle()
            assertRow("en", "3 MB")
            onAllNodesWithTag("settings-download-en").assertCountEquals(0)
        }
    }

    @Test
    fun onPhonesAnUpdateHasItsOwnLine() {
        val fixture = SpellingFixture(FakeSpellEngine(downloadsLanguages = true))
        fixture.engine.setUpdate("en", SpellLanguageUpdate("2", 4_400_000))
        runDesktopComposeUiTest(width = 400, height = 1000) {
            show(fixture)
            val button = onNodeWithTag("settings-download-en").getBoundsInRoot()
            val variant = onNodeWithTag("settings-variant-en").getBoundsInRoot()
            assertTrue(button.top >= variant.bottom, "$button below $variant")
        }
    }

    @Test
    fun addingALanguage() {
        val fixture = SpellingFixture(locales = listOf("ja"))
        page(fixture) {
            onNodeWithTag("settings-add-language").performClick()
            waitForIdle()
            onNodeWithTag("add-language-en").assertTextContains("English")
            onNodeWithTag("add-language-de").assertTextContains("Deutsch")
            onNodeWithTag("add-language-de").assertTextContains("3.8 MB")
            onNodeWithTag("add-language-search-field").performTextInput("xyz")
            onNodeWithText("No language found").assertIsDisplayed()
            onNodeWithContentDescription("Clear").performClick()
            onNodeWithTag("add-language-search-field").performTextInput("francais")
            waitForIdle()
            onNodeWithTag("add-language-en").assertDoesNotExist()
            onNodeWithTag("add-language-fr").performClick()
            waitForIdle()
            onNodeWithTag("add-language-dialog").assertDoesNotExist()
            assertEquals(listOf("fr"), fixture.languages.mine.value)
            assertEquals(listOf("fr"), fixture.engine.downloads)
        }
    }

    @Test
    fun allLanguagesAddedLeavesNothingToAdd() = page(SpellingFixture(apps(), locales = listOf("en", "de", "fr"))) {
        onNodeWithTag("settings-add-language").assertDoesNotExist()
        onNodeWithTag("settings-language-fr").assertExists()
    }

    @Test
    fun languagesWhichArriveLaterBringThePage() {
        val engine = FakeSpellEngine(languages = emptyList(), downloadsLanguages = true)
        page(SpellingFixture(engine, destination = SettingsDestination.Editing)) {
            onNodeWithTag("settings-area-spelling").assertDoesNotExist()
            onNodeWithTag("settings-spelling-link").assertDoesNotExist()
            engine.languages = FakeSpellEngine().languages
            engine.states.value = engine.languages.associate { it.code to SpellLanguageState.NotDownloaded(1_000_000) }
            waitForIdle()
            onNodeWithTag("settings-area-spelling").assertExists()
            onNodeWithTag("settings-spelling-link").assertExists()
        }
    }

    @Test
    fun yourWords() {
        val fixture = SpellingFixture(apps())
        val dictionary = fixture.checking.dictionary
        page(fixture) {
            onNodeWithTag("settings-words").assertDoesNotExist()
            onNodeWithTag("settings-add-word").performScrollTo().performTextInput("Hiki  Ontic")
            onNodeWithTag("settings-add-word").performImeAction()
            assertEquals(listOf("Hiki", "Ontic"), dictionary.entries.value.words)
            waitForIdle()
            onNodeWithContentDescription("Remove Hiki").performClick()
            assertEquals(listOf("Ontic"), dictionary.entries.value.words)
        }
    }

    @Test
    fun rulesTurnedOff() {
        val fixture = SpellingFixture(apps())
        page(fixture) {
            onNodeWithText("Rules turned off").assertDoesNotExist()
            fixture.checking.dictionary.turnOffRule("REPEATED", "Repeated word")
            waitForIdle()
            onNodeWithText("Repeated word").performScrollTo().assertIsDisplayed()
            onNodeWithText("Turn on").performClick()
            waitForIdle()
            onNodeWithText("Rules turned off").assertDoesNotExist()
        }
    }

    @Test
    fun theRowInEditing() {
        val fixture = SpellingFixture(apps(), destination = SettingsDestination.Editing)
        page(fixture) {
            onNodeWithTag("settings-spelling-link").performScrollTo().assertTextContains("English and German")
            fixture.preferences.setSpellCheck(false)
            fixture.preferences.setGrammarCheck(false)
            waitForIdle()
            onNodeWithTag("settings-spelling-link").assertTextContains("Off")
            fixture.preferences.setGrammarCheck(true)
            fixture.languages.remove("en")
            fixture.languages.remove("de")
            waitForIdle()
            onNodeWithTag("settings-spelling-link").assertTextContains("No languages")
            onNodeWithTag("settings-spelling-link").performClick()
            assertEquals(SettingsDestination.Spelling, fixture.host.controller.destination)
        }
    }

    @Test
    fun theKeyboardsAutocorrectIsOnSpellingOrWithoutACheckerOnEditing() = runDesktopComposeUiTest(width = 800, height = 1400) {
        val fixture = SpellingFixture(apps())
        val switch = hasTestTag("settings-keyboard-autocorrect")
        setContent {
            HikiTheme(darkTheme = false) {
                androidx.compose.foundation.layout.Row {
                    Column(androidx.compose.ui.Modifier.weight(1f)) { fixture.Provide { SpellingPage(fixture.checking, fixture.preferences, compact = true, hasKeyboardAutocorrect = true) } }
                    Column(androidx.compose.ui.Modifier.weight(1f)) { EditingPage(fixture.preferences, compact = true, hasKeyboardAutocorrect = true) }
                }
            }
        }
        onAllNodes(switch).assertCountEquals(2)
        onAllNodes(switch)[1].performScrollToOrStay().performClick()
        assertEquals(false, fixture.preferences.settings.value.keyboardAutocorrect)
        onNode(hasContentDescription("Remove English")).assertExists()
        assertTrue(onAllNodes(switch)[0].getBoundsInRoot().left < 400.dp)
    }

    private fun androidx.compose.ui.test.SemanticsNodeInteraction.performScrollToOrStay() = also { runCatching { it.performScrollTo() } }
}
