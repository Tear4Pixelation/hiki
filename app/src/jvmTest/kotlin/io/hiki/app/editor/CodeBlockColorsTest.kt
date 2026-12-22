package io.hiki.app.editor

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import io.hiki.app.theme.HikiTheme
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * A code block's colours (docs/editor.md §1, "Code block header"): the highlighting and the muted comments stay
 * readable on the code segment (`surfaceContainer`), the language on the header (`surfaceContainerHigh`), light and dark.
 */
@OptIn(ExperimentalTestApi::class)
class CodeBlockColorsTest {
    private fun contrast(foreground: Color, background: Color): Float {
        val lighter = maxOf(foreground.luminance(), background.luminance())
        val darker = minOf(foreground.luminance(), background.luminance())
        return (lighter + 0.05f) / (darker + 0.05f)
    }

    private fun schemeOf(dark: Boolean): ColorScheme {
        var scheme: ColorScheme? = null
        runComposeUiTest {
            setContent { HikiTheme(darkTheme = dark) { scheme = MaterialTheme.colorScheme } }
            waitForIdle()
        }
        return scheme!!
    }

    @Test
    fun highlightingAndCommentsStayReadableOnTheCodeSegment() {
        for (dark in listOf(false, true)) {
            val colors = schemeOf(dark)
            val body = colors.surfaceContainer.compositeOver(colors.surface)
            val header = colors.surfaceContainerHigh.compositeOver(colors.surface)
            val tokens = mapOf(
                "text" to colors.onSurface,
                "keyword" to colors.primary,
                "string" to colors.tertiary,
                "number" to colors.secondary,
                "type" to colors.onTertiaryContainer,
            )
            val theme = if (dark) "dark" else "light"
            for ((name, color) in tokens) {
                val ratio = contrast(color, body)
                println("$theme $name on surfaceContainer: $ratio")
                assertTrue(ratio >= 4.5f, "$theme $name: $ratio")
            }
            // Comments are muted on purpose (`outline`): at least the 3:1 of large text and UI parts.
            val comment = contrast(colors.outline, body)
            println("$theme comment on surfaceContainer: $comment (was ${contrast(colors.outline, colors.surfaceContainerHighest)} on surfaceContainerHighest)")
            assertTrue(comment >= 3f, "$theme comment: $comment")
            val language = contrast(colors.onSurfaceVariant, header)
            println("$theme language on surfaceContainerHigh: $language")
            assertTrue(language >= 4.5f, "$theme language: $language")
        }
    }
}
