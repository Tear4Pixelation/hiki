package io.hiki.app.presence

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.expressiveLightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import io.hiki.core.sync.PresenceColors
import kotlin.math.max
import kotlin.math.min
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Every presence avatar stands out (>= 3:1, WCAG non-text contrast) from every surface it sits on: the top bar
 * (`surface`), the vibrant menu (`tertiaryContainer`), the phone sheet (`surfaceContainerLow`, rows on
 * `surfaceContainer`), light and dark; its letter stays legible on its fill (ui-presence.md, the 2026-11-18 fix).
 */
class PresenceContrastTest {
    private fun contrast(first: Color, second: Color): Float {
        val lighter = max(first.luminance(), second.luminance())
        val darker = min(first.luminance(), second.luminance())
        return (lighter + 0.05f) / (darker + 0.05f)
    }

    private fun backgrounds(scheme: ColorScheme): Map<String, Color> = mapOf(
        "top bar" to scheme.surface,
        "menu" to scheme.tertiaryContainer,
        "sheet" to scheme.surfaceContainerLow,
        "sheet row" to scheme.surfaceContainer,
    )

    private fun check(dark: Boolean) {
        val scheme = if (dark) darkColorScheme() else expressiveLightColorScheme()
        val failures = mutableListOf<String>()
        val fills = (0 until PresenceColors.COUNT).map { index -> "colour $index" to PresencePalette.colors(index, dark) } +
            ("guest" to (scheme.onSurfaceVariant to scheme.surface))
        for ((name, pair) in fills) {
            val (fill, letter) = pair
            for ((surfaceName, background) in backgrounds(scheme)) {
                val ratio = contrast(fill, background)
                if (ratio < 3f) failures += "$name on $surfaceName: %.2f".format(ratio)
            }
            val letterRatio = contrast(fill, letter)
            if (letterRatio < 4.5f) failures += "$name letter: %.2f".format(letterRatio)
        }
        assertTrue(failures.isEmpty(), (if (dark) "dark: " else "light: ") + failures.joinToString("; "))
    }

    @Test
    fun light() = check(dark = false)

    @Test
    fun dark() = check(dark = true)
}
