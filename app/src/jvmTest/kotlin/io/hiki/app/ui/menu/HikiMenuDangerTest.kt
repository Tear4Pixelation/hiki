package io.hiki.app.ui.menu

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.MaterialSymbols
import io.hiki.app.theme.HikiTheme
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The menu's danger items (`danger = true`): the label is drawn in `error`, `error` keeps WCAG AA contrast on every
 * style's container, and a screenshot of normal and danger items (light/dark × vibrant/standard) for visual review in
 * build/menu-screenshots/.
 */
@OptIn(ExperimentalTestApi::class)
class HikiMenuDangerTest {
    private val outputDirectory = File("build/menu-screenshots").apply { mkdirs() }

    @Test
    fun dangerLabelUsesError() = runComposeUiTest {
        var errorColor = Color.Unspecified
        var normalTextColor = Color.Unspecified
        setContent {
            HikiTheme(darkTheme = false) {
                errorColor = MaterialTheme.colorScheme.error
                normalTextColor = HikiMenuDefaults.colors(HikiColorStyle.Vibrant).itemText
                HikiMenuContent(style = HikiColorStyle.Vibrant) {
                    group { item("Rename", onClick = {}) }
                    group { item("Move to trash", onClick = {}, danger = true, selected = true) }
                }
            }
        }
        assertEquals(errorColor, labelColor("Move to trash"))
        assertEquals(normalTextColor, labelColor("Rename"))
    }

    @Test
    fun errorContrastOnEveryContainer() = runComposeUiTest {
        val ratios = mutableMapOf<String, Double>()
        setContent {
            for (dark in listOf(false, true)) {
                HikiTheme(darkTheme = dark) {
                    for (style in HikiColorStyle.entries) {
                        val colors = HikiMenuDefaults.colors(style)
                        ratios["$style ${themeName(dark)}"] = contrast(colors.danger, colors.groupContainer)
                    }
                }
            }
        }
        waitForIdle()
        ratios.forEach { (combination, ratio) -> println("danger contrast $combination: ${"%.2f".format(ratio)}:1") }
        assertEquals(4, ratios.size)
        ratios.forEach { (combination, ratio) -> assertTrue(ratio >= 4.5, "$combination: $ratio < 4.5") }
    }

    /** Both styles side by side per theme; the last danger item is highlighted to show its focus state layer. */
    @Test
    fun screenshots() {
        for (dark in listOf(false, true)) {
            render("danger-${themeName(dark)}", widthDp = 640, heightDp = 300, dark = dark) {
                Row(Modifier.fillMaxSize().padding(24.dp), horizontalArrangement = Arrangement.spacedBy(32.dp)) {
                    for (style in listOf(HikiColorStyle.Vibrant, HikiColorStyle.Standard)) {
                        HikiMenuContent(style = style) {
                            group {
                                item("Rename", onClick = {}, leadingIcon = { MenuIcon(MaterialSymbols.Edit) }, trailingText = "F2")
                                item("Pin", onClick = {}, leadingIcon = { MenuIcon(MaterialSymbols.Keep) }, highlighted = true)
                            }
                            group {
                                item("Move to trash", onClick = {}, leadingIcon = { MenuIcon(MaterialSymbols.Delete) }, trailingText = "Del", danger = true)
                                item("Delete type…", onClick = {}, leadingIcon = { MenuIcon(MaterialSymbols.Delete) }, danger = true, highlighted = true)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun androidx.compose.ui.test.ComposeUiTest.labelColor(text: String): Color {
        val node = onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode()
        val layouts = mutableListOf<TextLayoutResult>()
        node.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
        return layouts.single().layoutInput.style.color
    }

    @Composable
    private fun MenuIcon(icon: androidx.compose.ui.graphics.vector.ImageVector) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(HikiMenuDefaults.IconSize))
    }

    private fun contrast(foreground: Color, background: Color): Double {
        val lighter = maxOf(foreground.luminance(), background.luminance())
        val darker = minOf(foreground.luminance(), background.luminance())
        return (lighter + 0.05) / (darker + 0.05)
    }

    private fun render(name: String, widthDp: Int, heightDp: Int, dark: Boolean, content: @Composable () -> Unit) {
        val scale = 2f
        val scene = ImageComposeScene(width = (widthDp * scale).toInt(), height = (heightDp * scale).toInt(), density = Density(scale)) {
            HikiTheme(darkTheme = dark) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) { content() }
            }
        }
        try {
            scene.render(0).use { image ->
                val file = File(outputDirectory, "$name.png")
                file.writeBytes(image.encodeToData(EncodedImageFormat.PNG)!!.bytes)
                assertTrue(file.length() > 0)
            }
        } finally {
            scene.close()
        }
    }

    private fun themeName(dark: Boolean) = if (dark) "dark" else "light"
}
