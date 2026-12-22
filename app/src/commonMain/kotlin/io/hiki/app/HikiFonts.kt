package io.hiki.app

import androidx.compose.runtime.Composable
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import io.hiki.app.fonts.LocalThemeFonts
import io.hiki.app.resources.Res
import io.hiki.app.resources.inter_variable
import io.hiki.app.resources.jetbrains_mono_bold
import io.hiki.app.resources.jetbrains_mono_regular
import org.jetbrains.compose.resources.Font

/**
 * Fonts bundled with the app. Compose on web has no system fonts, so every font must ship as a resource. The catalogue,
 * the font themes and their files are in `io.hiki.app.fonts` (ui-settings.md §2.1.1); the theme's fonts reach the UI
 * through `HikiTheme` ([LocalThemeFonts]).
 *
 * - Inter 4.1, variable (wght 100–900, opsz pinned at 14), subset by hiki/tools/fonts; SIL Open Font License 1.1,
 *   `composeResources/files/licenses/inter-OFL.txt`.
 * - Google Sans Flex 5.000, variable (wght), subset likewise; SIL OFL 1.1, `files/licenses/google-sans-flex-OFL.txt`.
 * - JetBrains Mono 2.304 (static Regular and Bold), SIL OFL 1.1, `composeResources/font/JetBrainsMono-OFL.txt`.
 */
object HikiFonts {
    /** Inter (the Classic theme's text font) at today's four weights plus 800, from the variable file. */
    val inter: FontFamily
        @Composable get() = FontFamily(listOf(400, 500, 600, 700, 800).map { weight -> Font(Res.font.inter_variable, FontWeight(weight)) })

    /**
     * The code font (regular and bold): the font theme's code font inside `HikiTheme`, else JetBrains Mono. Inline code,
     * code blocks, formulas and every other monospace text.
     */
    val monospace: FontFamily
        @Composable get() = LocalThemeFonts.current?.code
            ?: FontFamily(Font(Res.font.jetbrains_mono_regular, FontWeight.Normal), Font(Res.font.jetbrains_mono_bold, FontWeight.Bold))
}
