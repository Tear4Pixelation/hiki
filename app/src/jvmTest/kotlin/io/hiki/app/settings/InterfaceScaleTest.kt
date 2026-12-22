package io.hiki.app.settings

import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.data.PersistedSidebarLocalSettings
import io.hiki.app.theme.HikiTheme
import kotlin.test.Test
import kotlin.test.assertEquals

/** Settings → Appearance → Interface scale (ui-settings.md §2.1): the whole app's density, Text size on top. */
@OptIn(ExperimentalTestApi::class)
class InterfaceScaleTest {
    private fun ComposeUiTest.waitForTag(tag: String) =
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }

    @Test
    fun theScaleMultipliesTheDensityAndTextSizeStillMultipliesTheFontScale() = runDesktopComposeUiTest(width = 400, height = 300) {
        var platform: Density? = null
        var scaled: Density? = null
        var page: Density? = null
        setContent {
            platform = LocalDensity.current
            HikiTheme(darkTheme = false, interfaceScale = 150) {
                scaled = LocalDensity.current
                ProvideTextSize(TextSize.Larger.scale) { page = LocalDensity.current }
            }
        }
        waitForIdle()
        val base = platform!!
        assertEquals(base.density * 1.5f, scaled!!.density, 0.0001f)
        assertEquals(base.fontScale, scaled!!.fontScale, 0.0001f, "the interface scale leaves the font scale to Text size")
        assertEquals(base.density * 1.5f, page!!.density, 0.0001f)
        assertEquals(base.fontScale * 1.3f, page!!.fontScale, 0.0001f)
        // A page's 16 sp: the platform's size × 1.5 (interface) × 1.3 (text size).
        val pagePixels = with(page!!) { 16.sp.toPx() }
        val platformPixels = with(base) { 16.sp.toPx() }
        assertEquals(platformPixels * 1.5f * 1.3f, pagePixels, 0.01f)
    }

    @Test
    fun choosingAScaleInSettingsAppliesAtOnce() = runDesktopComposeUiTest(width = 1280, height = 800) {
        val storage = InMemoryKeyValueStorage()
        val controller = SettingsController().also { it.open(SettingsDestination.Appearance) }
        val preferences = DevicePreferences(storage)
        val host = SettingsHost(controller, preferences, PersistedSidebarLocalSettings(storage), shortcuts = null)
        var platform: Density? = null
        var applied: Density? = null
        setContent {
            platform = LocalDensity.current
            val scale by preferences.interfaceScale.collectAsState()
            HikiTheme(darkTheme = false, interfaceScale = scale) {
                applied = LocalDensity.current
                SettingsOverApp(host, backend = null)
            }
        }
        waitForTag("settings-interface-scale")
        waitForTag("settings-interface-scale-preview-segment")
        onNodeWithTag("settings-interface-scale").performScrollTo().performClick()
        val option = "settings-interface-scale-option-${InterfaceScale.steps.indexOf(125)}"
        waitForTag(option)
        onNodeWithTag(option).performClick()
        waitForIdle()
        assertEquals(125, preferences.interfaceScale.value)
        assertEquals("125", storage.read("ui.interfaceScale"))
        assertEquals(platform!!.density * 1.25f, applied!!.density, 0.0001f)
    }
}
