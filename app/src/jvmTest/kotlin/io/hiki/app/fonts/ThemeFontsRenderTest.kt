package io.hiki.app.fonts

import androidx.compose.foundation.background
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.sp
import io.hiki.app.theme.HikiTheme
import io.hiki.app.theme.appTitle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Renders headlessly (Skia) to prove the font theme reaches the typography: the M3 type scale is set in the theme's
 * interface font, Classic and Default draw different faces, the variable files draw distinct weights (800 included),
 * and an installed system font loads by name on desktop.
 */
class ThemeFontsRenderTest {
    private val sample = "Hiki Hamburgefonstiv 0123456789"

    private fun measure(setting: FontThemeSetting): Map<String, Any> {
        val results = mutableMapOf<String, Any>()
        val scene = ImageComposeScene(width = 100, height = 100) {
            HikiTheme(darkTheme = false, fontTheme = setting) {
                val fonts = assertNotNull(LocalThemeFonts.current)
                val textMeasurer = rememberTextMeasurer()
                fun width(style: TextStyle) = textMeasurer.measure(sample, style.copy(fontSize = 16.sp)).size.width
                results["typographyFamily"] = MaterialTheme.typography.bodyLarge.fontFamily == fonts.interfaceFamily
                results["labelWeight"] = MaterialTheme.typography.labelLarge.fontWeight!!.weight
                results["interface"] = width(MaterialTheme.typography.bodyLarge)
                // The heading family is declared at its three weights (600, 700, 800 in both themes).
                for (weight in listOf(600, 700, 800)) results["heading$weight"] = width(TextStyle(fontFamily = fonts.heading, fontWeight = FontWeight(weight)))
                results["weights"] = fonts.weights
            }
        }
        try {
            scene.render().close()
        } finally {
            scene.close()
        }
        return results
    }

    @Test
    fun themeReachesTheTypography() {
        val classic = measure(FontThemeSetting.Classic)
        val default = measure(FontThemeSetting.Default)
        assertEquals(true, classic["typographyFamily"], "M3 styles use the interface font")
        assertEquals(500, classic["labelWeight"], "labelLarge stays 500 at interface base 400")
        assertEquals(RoleWeights(750, 700, 600, 400, 400, 400), classic["weights"])
        assertNotEquals(classic["interface"], default["interface"], "Classic (Inter) and Default (Google Sans Flex) are different faces: $classic $default")
        for (results in listOf(classic, default)) {
            val widths = listOf(600, 700, 800).map { results.getValue("heading$it") as Int }
            assertTrue(widths.zipWithNext().all { (lighter, bolder) -> bolder > lighter }, "variable weights are distinct, 800 included: $results")
        }
    }

    @Test
    fun bigTitlesUseTheHeadingFontAndTheRestTheInterfaceFont() {
        // Playful: Playfair Display headings (page title 800) over Inter, so the two families differ.
        val results = mutableMapOf<String, Any?>()
        val scene = ImageComposeScene(width = 100, height = 100) {
            HikiTheme(darkTheme = false, fontTheme = FontThemeSetting.preset("playful")) {
                val fonts = assertNotNull(LocalThemeFonts.current)
                val typography = MaterialTheme.typography
                results["headline"] = listOf(typography.displayLarge, typography.headlineSmall, typography.headlineMediumEmphasized).all { it.fontFamily == fonts.heading }
                results["headlineWeight"] = typography.headlineSmall.fontWeight?.weight
                results["rest"] = listOf(typography.titleLarge, typography.bodyLarge, typography.labelLarge).all { it.fontFamily == fonts.interfaceFamily }
                results["differ"] = fonts.heading != fonts.interfaceFamily
            }
        }
        try {
            scene.render().close()
        } finally {
            scene.close()
        }
        assertEquals(true, results["differ"])
        assertEquals(true, results["headline"], "Display and Headline styles use the heading font")
        assertEquals(500, results["headlineWeight"], "at medium (500), not the page-title weight (750)")
        assertEquals(true, results["rest"], "Title, Body and Label styles use the interface font")
    }

    /** What a theme gives the chrome titles and the editor's page title. */
    private fun titleWeights(setting: FontThemeSetting): Map<String, Any?> {
        val results = mutableMapOf<String, Any?>()
        val scene = ImageComposeScene(width = 100, height = 100) {
            HikiTheme(darkTheme = false, fontTheme = setting) {
                val typography = MaterialTheme.typography
                results["headlineSmall"] = typography.headlineSmall.fontWeight?.weight
                results["displayLarge"] = typography.displayLarge.fontWeight?.weight
                results["headlineSmallSize"] = typography.headlineSmall.fontSize.value
                results["headlineSmallLineHeight"] = typography.headlineSmall.lineHeight.value
                val appTitle = typography.appTitle
                results["appTitleIsHeadlineLarge"] = appTitle == typography.headlineLarge
                results["appTitleHeading"] = appTitle.fontFamily == assertNotNull(LocalThemeFonts.current).heading
                results["share"] = appTitle.fontWeight?.weight
                results["shareSize"] = appTitle.fontSize.value
                results["shareLineHeight"] = appTitle.lineHeight.value
                results["shareTracking"] = appTitle.letterSpacing.value
                results["shareTrim"] = appTitle.lineHeightStyle
                results["identity"] = io.hiki.app.identity.IdentityText.title(compact = false).fontWeight?.weight
                results["identityIsAppTitle"] = io.hiki.app.identity.IdentityText.title(compact = true) == appTitle
                results["pageTitle"] = io.hiki.app.editor.pageTitleTextStyle().fontWeight?.weight
            }
        }
        try {
            scene.render().close()
        } finally {
            scene.close()
        }
        return results
    }

    @Test
    fun chromeTitlesAreNormalBoldAndThePageTitleKeepsItsWeight() {
        val classic = titleWeights(FontThemeSetting.Classic)
        val default = titleWeights(FontThemeSetting.Default)
        for ((name, results) in listOf("Classic" to classic, "Default" to default)) {
            for (key in listOf("headlineSmall", "displayLarge", "share", "identity")) assertEquals(500, results[key], "$name $key: $results")
            assertEquals(750, results["pageTitle"], "$name: the page title keeps the page-title weight")
            // The app title is M3 headlineLarge (the user's choice, 2026-11-25), in the heading family at 500, spec
            // metrics: 40 sp line height, tracking 0, full line box (centred, untrimmed).
            assertEquals(true, results["appTitleIsHeadlineLarge"], "$name: the app title is headlineLarge")
            assertEquals(true, results["appTitleHeading"], "$name: the app title uses the heading family")
            assertEquals(true, results["identityIsAppTitle"], "$name: the account cards' title is the app title, phones too")
            assertEquals(40f, results["shareLineHeight"], "$name: line heights unchanged, layouts hold")
            assertEquals(0f, results["shareTracking"], "$name: M3 headlineLarge tracking")
            assertEquals(
                androidx.compose.ui.text.style.LineHeightStyle(androidx.compose.ui.text.style.LineHeightStyle.Alignment.Center, androidx.compose.ui.text.style.LineHeightStyle.Trim.None),
                results["shareTrim"],
            )
            assertEquals(32f, results["headlineSmallLineHeight"])
        }
        assertEquals(32f, classic["shareSize"], "Inter: headlineLarge 32 sp")
        assertEquals(32f * 1.06f, default["shareSize"] as Float, 0.01f, "Google Sans Flex: x-height compensated")
        // A custom page-title weight doesn't move the chrome titles.
        val heavyTitle = FontThemeSetting.custom(FontSelection.of(FontRegistry.preset("default")!!).let { it.copy(weights = it.weights.copy(pageTitle = 950)) })
        val heavy = titleWeights(heavyTitle)
        assertEquals(950, heavy["pageTitle"])
        assertEquals(500, heavy["share"])
        // Instrument Serif has one weight: its titles stay 400.
        assertEquals(400, titleWeights(FontThemeSetting.preset("editorial"))["share"])
    }

    /** Ink bounds (dp) of [text] drawn in [style], at density 4 for quarter-dp precision. */
    private fun inkSize(setting: FontThemeSetting, text: String, style: @androidx.compose.runtime.Composable () -> TextStyle): Pair<Float, Float> {
        val density = 4f
        val scene = ImageComposeScene(width = 1600, height = 1000, density = androidx.compose.ui.unit.Density(density)) {
            HikiTheme(darkTheme = false, fontTheme = setting) {
                androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.background(androidx.compose.ui.graphics.Color.White)) {
                    androidx.compose.material3.Text(text, style = style().copy(color = androidx.compose.ui.graphics.Color.Black))
                }
            }
        }
        try {
            val image = scene.render()
            val bitmap = org.jetbrains.skia.Bitmap.makeFromImage(image)
            var top = Int.MAX_VALUE
            var bottom = -1
            var left = Int.MAX_VALUE
            var right = -1
            for (y in 0 until bitmap.height) for (x in 0 until bitmap.width) {
                val color = bitmap.getColor(x, y)
                if ((color ushr 24) > 0 && ((color shr 16) and 0xFF) < 128) {
                    top = minOf(top, y); bottom = maxOf(bottom, y); left = minOf(left, x); right = maxOf(right, x)
                }
            }
            image.close()
            return Pair((right - left + 1) / density, (bottom - top + 1) / density)
        } finally {
            scene.close()
        }
    }

    @Test
    fun chromeTitlesAreAtLeastAsLargeAsInterWas() {
        // 0.9.2: Inter regular, "Share" 24 sp and "Settings" 22 sp. x-height: "x" at 100 sp.
        val interStyle = { size: Int -> @androidx.compose.runtime.Composable { TextStyle(fontFamily = assertNotNull(LocalThemeFonts.current).interfaceFamily, fontWeight = FontWeight.Normal, fontSize = size.sp) } }
        val before = mapOf(
            "Share" to inkSize(FontThemeSetting.Classic, "Share", interStyle(24)),
            "Settings" to inkSize(FontThemeSetting.Classic, "Settings", interStyle(22)),
            "x" to inkSize(FontThemeSetting.Classic, "x", interStyle(100)),
        )
        for (setting in listOf(FontThemeSetting.Classic, FontThemeSetting.Default)) {
            val titleStyle = { size: Int -> @androidx.compose.runtime.Composable { assertNotNull(LocalThemeFonts.current).titleStyle(TextStyle(fontSize = size.sp)) } }
            val after = mapOf(
                "Share" to inkSize(setting, "Share", titleStyle(24)),
                "Settings" to inkSize(setting, "Settings", titleStyle(22)),
                "x" to inkSize(setting, "x", titleStyle(100)),
            )
            println("chrome title ink (w, h) dp, ${setting.presetId}: 0.9.2 Inter 400 $before; now $after")
            for ((text, size) in after) {
                val (beforeWidth, beforeHeight) = before.getValue(text)
                val pixel = 0.25f // one device pixel of antialiasing slack
                assertTrue(size.first >= beforeWidth - pixel && size.second >= beforeHeight - pixel,"$text in ${setting.presetId} is at least as large as Inter in 0.9.2: $size vs ${before.getValue(text)}")
            }
        }
    }

    @Test
    fun interfaceWeightShiftsTheTypeScale() {
        val heavier = FontThemeSetting.custom(FontSelection.of(FontRegistry.preset("classic")!!).let { it.copy(weights = it.weights.copy(interfaceBase = 500)) })
        assertEquals(600, measure(heavier)["labelWeight"], "labels sit at the interface base +100")
    }

    @Test
    fun desktopLoadsAnInstalledFontByName() {
        val families = SystemFonts.families()
        assertTrue(SystemFonts.supported)
        if (families.isEmpty()) return // a machine without fontconfig fonts: nothing to load
        val name = families.first()
        assertTrue(SystemFonts.isInstalled(name))
        assertNotNull(SystemFonts.family(name, listOf(400, 700)))
        assertEquals(null, SystemFonts.family("No Such Font Family 1234", listOf(400)))
    }
}
