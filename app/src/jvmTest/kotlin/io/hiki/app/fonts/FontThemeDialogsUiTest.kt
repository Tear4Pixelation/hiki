package io.hiki.app.fonts

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.settings.DevicePreferences
import io.hiki.app.settings.PreferenceKeys
import io.hiki.app.theme.HikiTheme
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The font theme dialogs in the running UI (headless desktop, 1 px = 1 dp): the theme grid (a pick applies and closes;
 * the cards' inset, corners, check and text clearance; the grid on the 24 dp content edge), phones, and setup.
 */
@OptIn(ExperimentalTestApi::class)
class FontThemeDialogsUiTest {
    /** A new install's backend (Default, nothing chosen yet), or one where a theme was already chosen. */
    private fun backend(chosen: Boolean = false): DeviceFontThemeBackend {
        val storage = InMemoryKeyValueStorage(if (chosen) mapOf(PreferenceKeys.FONT_THEME_CHOSEN to "true") else emptyMap())
        return DeviceFontThemeBackend(DevicePreferences(storage))
    }

    @Composable
    private fun App(dialogs: FontThemeDialogs, content: @Composable () -> Unit = {}) {
        val setting by dialogs.backend.current.collectAsState()
        HikiTheme(darkTheme = false, fontTheme = setting) {
            CompositionLocalProvider(LocalReducedMotion provides true, LocalFontThemeDialogs provides dialogs) {
                content()
                FontThemeDialogHost(dialogs)
            }
        }
    }

    private fun ComposeUiTest.bounds(tag: String): Rect = onNodeWithTag(tag, useUnmergedTree = true).getUnclippedBoundsInRoot().let {
        Rect(it.left.value, it.top.value, it.right.value, it.bottom.value)
    }

    private fun ComposeUiTest.corner(tag: String): Dp =
        onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().config[FontCardCornerKey]

    private fun assertDp(expected: Float, measured: Float, what: String) =
        assertTrue(abs(expected - measured) <= 0.5f, "$what: expected $expected dp, measured $measured dp")

    @Test
    fun theThemeGridAppliesAPickAndCloses() = runDesktopComposeUiTest(width = 1280, height = 800) {
        val dialogs = FontThemeDialogs(backend())
        dialogs.chooseTheme()
        setContent { App(dialogs) }
        waitForIdle()

        onNodeWithTag("font-theme-title", useUnmergedTree = true).assertTextEquals("Font theme")
        onNodeWithTag("font-theme-card-default").assertIsSelected()
        for (preset in FontRegistry.presets) onNodeWithTag("font-theme-card-${preset.id}").assertExists()
        onNodeWithTag("font-theme-card-quantum").assertExists()

        onNodeWithTag("font-theme-card-editorial").performClick()
        waitUntil(timeoutMillis = 5_000) { dialogs.layers.isEmpty() }
        assertEquals("editorial", dialogs.backend.current.value.presetId)
        onNodeWithTag("font-theme-dialog").assertDoesNotExist()
    }

    @Test
    fun cardsKeepOneInsetConcentricCornersAndTheGridEdge() = runDesktopComposeUiTest(width = 1280, height = 800) {
        val dialogs = FontThemeDialogs(backend())
        dialogs.chooseTheme()
        setContent { App(dialogs) }
        waitForIdle()

        val dialog = bounds("font-theme-dialog")
        assertDp(760f, dialog.width, "dialog width")
        val selected = bounds("font-theme-card-default")
        val other = bounds("font-theme-card-classic")
        val check = bounds("font-theme-card-default-check")
        val name = bounds("font-theme-card-default-name")

        assertDp(24f, selected.left - dialog.left, "grid on the 24 dp content edge")
        assertDp(dialog.right - 24f, bounds("font-theme-card-editorial").right, "grid's end on the content edge")
        assertDp(140f, selected.height, "theme card height")
        assertDp((712f - 2 * 8f) / 3, selected.width, "three columns, 8 dp gaps")
        assertDp(8f, other.left - selected.right, "gap")

        assertDp(24f, check.width, "check size")
        assertDp(20f, check.top - selected.top, "check on the top inset")
        assertDp(20f, selected.right - check.right, "check on the end inset")
        assertDp(20f, name.left - selected.left, "text on the start inset")
        assertDp(20f, name.top - selected.top, "text on the top inset")
        assertDp(selected.right - 20f - 32f, name.right, "the name keeps 32 dp clear of the check (24 + 8)")

        assertEquals(32.dp, corner("font-theme-card-default"), "corners concentric with the check: 12 + 20")
        assertEquals(corner("font-theme-card-default"), corner("font-theme-card-classic"), "the same radius selected or not")
        assertFalse(onNodeWithTag("font-theme-card-classic").fetchSemanticsNode().config.getOrElse(SemanticsProperties.Selected) { false })
    }

    @Test
    fun phonesGetAFullScreenDialogTwoColumnsAndTheSmallerInset() = runDesktopComposeUiTest(width = 412, height = 915) {
        val dialogs = FontThemeDialogs(backend())
        dialogs.chooseTheme()
        setContent { App(dialogs) }
        waitForIdle()

        val dialog = bounds("font-theme-dialog")
        assertDp(412f, dialog.width, "full screen")
        val card = bounds("font-theme-card-default")
        val check = bounds("font-theme-card-default-check")
        assertDp(16f, card.left, "grid on the phone's 16 dp edge")
        assertDp((412f - 32f - 8f) / 2, card.width, "two columns")
        assertDp(124f, card.height, "phone theme card height")
        assertDp(16f, check.top - card.top, "check on the 16 dp inset")
        assertDp(16f, card.right - check.right, "check on the 16 dp inset")
        assertEquals(28.dp, corner("font-theme-card-default"), "12 + 16")
        assertTrue(bounds("font-dialog-actions").bottom >= 915f - 12f - 0.5f, "actions pinned at the bottom")
    }

    @Test
    fun setupShowsOnceForANewAccountAndSkipKeepsDefault() = runDesktopComposeUiTest(width = 1280, height = 800) {
        val dialogs = FontThemeDialogs(backend())
        var workspace by mutableStateOf<String?>("local")
        setContent {
            App(dialogs) { FontThemeSetupTrigger(dialogs, workspaceKey = workspace, firstName = "Jan") }
        }
        waitForIdle()

        onNodeWithTag("font-setup-dialog").assertExists()
        onNodeWithTag("font-dialog-step", useUnmergedTree = true).assertTextEquals("Welcome to Hiki, Jan")
        onNodeWithTag("font-setup-title", useUnmergedTree = true).assertTextEquals("Pick a look")
        onNodeWithTag("font-theme-card-default").assertIsSelected()

        // A pick applies live (the app behind changes), Skip goes back to the preselected Default.
        onNodeWithTag("font-theme-card-playful").performClick()
        waitForIdle()
        assertEquals("playful", dialogs.backend.current.value.presetId)
        onNodeWithTag("font-setup-skip").performClick()
        waitUntil(timeoutMillis = 5_000) { dialogs.layers.isEmpty() }
        assertEquals(FontRegistry.DEFAULT, dialogs.backend.current.value.presetId)
        assertFalse(dialogs.backend.needsThemeChoice())

        // Opening another workspace later doesn't ask again.
        workspace = "local-2"
        waitForIdle()
        onNodeWithTag("font-setup-dialog").assertDoesNotExist()
    }

    @Test
    fun setupStaysAwayWhenTheThemeWasChosen() = runDesktopComposeUiTest(width = 1280, height = 800) {
        val dialogs = FontThemeDialogs(backend(chosen = true))
        setContent { App(dialogs) { FontThemeSetupTrigger(dialogs, workspaceKey = "local", firstName = null) } }
        waitForIdle()
        onNodeWithTag("font-setup-dialog").assertDoesNotExist()
    }

    @Test
    fun settingsSectionOpensTheDialogsAndNamesTheCustomTheme() = runDesktopComposeUiTest(width = 1280, height = 800) {
        val dialogs = FontThemeDialogs(backend())
        setContent { App(dialogs) { Column(Modifier.width(720.dp)) { FontThemeSection(dialogs) } } }
        waitForIdle()
        onNodeWithText("Create custom theme").assertExists()
        onNodeWithTag("settings-font-theme-choose").performClick()
        waitForIdle()
        onNodeWithTag("font-theme-dialog").assertExists()
        onNodeWithTag("font-theme-cancel").performClick()
        waitUntil(timeoutMillis = 5_000) { dialogs.layers.isEmpty() }

        dialogs.backend.saveCustomTheme(FontSelection.of(FontRegistry.preset("modern")!!).withFont(FontRole.Code, FontChoice.Catalog("ibm-plex-mono")))
        waitForIdle()
        onNodeWithText("Edit custom theme").assertExists()
        onNodeWithTag("settings-font-theme-custom").performClick()
        waitForIdle()
        onNodeWithTag("font-custom-title", useUnmergedTree = true).assertTextEquals("Summary")
    }
}
