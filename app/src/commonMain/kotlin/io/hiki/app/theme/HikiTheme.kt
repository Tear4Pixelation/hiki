package io.hiki.app.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.text.TextStyle
import io.hiki.app.fonts.FontThemeSetting
import io.hiki.app.fonts.LocalThemeFonts
import io.hiki.app.fonts.facesOf
import io.hiki.app.fonts.rememberFacesLoaded
import io.hiki.app.fonts.rememberThemeFonts
import io.hiki.app.settings.dynamicColorSchemeOrNull

/**
 * Material 3 Expressive theme with the expressive motion scheme (springs; required by the sidebar's
 * motion spec). Colours are the M3 baseline scheme, which is what the approved mockup uses; light uses
 * the expressive variant (on-container colours one tone darker, e.g. onSecondaryContainer #4A4458).
 * Typography is the M3 type scale (sizes, line heights, tracking unchanged) set in the font theme's interface font,
 * weights shifted by its interface weight; the editor takes its body, heading and code fonts from [LocalThemeFonts].
 */
@Composable
fun HikiTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    /** Settings → Appearance → Dynamic colour: the platform's wallpaper colours where it has them (Android 12+). */
    dynamicColor: Boolean = false,
    /** Settings → Appearance → Interface scale, in per cent: the density of everything inside (ui-settings.md §2.1). */
    interfaceScale: Int = io.hiki.app.settings.InterfaceScale.DEFAULT,
    /**
     * Settings → Appearance → Fonts (ui-settings.md §2.1.1). Classic (Inter, JetBrains Mono) when not given, so tests
     * and previews keep their look; the app passes the device's setting.
     */
    fontTheme: FontThemeSetting = FontThemeSetting.Classic,
    content: @Composable () -> Unit,
) {
    // Web loads font files asynchronously: keep drawing the previous fonts until the new theme's faces are all there,
    // so a switch never shows the fallback font. Desktop and Android are ready at once.
    val target = fontTheme.selection
    val lastReady = remember { LastReadySelection(target) }
    if (rememberFacesLoaded(remember(target) { facesOf(target) })) lastReady.selection = target
    val fonts = rememberThemeFonts(lastReady.selection)
    val typography = remember(fonts) { fonts.typography() }
    val dynamicScheme = if (dynamicColor) dynamicColorSchemeOrNull(darkTheme) else null
    io.hiki.app.settings.ProvideInterfaceScale(interfaceScale) {
        CompositionLocalProvider(LocalThemeFonts provides fonts) {
            MaterialExpressiveTheme(
                colorScheme = dynamicScheme ?: if (darkTheme) DARK_SCHEME else LIGHT_SCHEME,
                motionScheme = MotionScheme.expressive(),
                typography = typography,
                content = content,
            )
        }
    }
}

/** The colour schemes from core's design tokens (docs/publish.md §5): the M3 baseline, light in its expressive variant. */
private val LIGHT_SCHEME = hikiColorScheme(io.hiki.core.publish.DesignTokens.light, dark = false)
private val DARK_SCHEME = hikiColorScheme(io.hiki.core.publish.DesignTokens.dark, dark = true)

/** The newest font selection whose faces are loaded (a plain holder: the load state already recomposes). */
private class LastReadySelection(var selection: io.hiki.app.fonts.FontSelection)

/**
 * Gives a hand-written [TextStyle] (one that is not an M3 type style) the theme's interface font, its weight shifted
 * like the type scale's. Without it, `Text(style = …)` would fall back to the platform default font, since an explicit
 * style is not merged with the theme's typography.
 */
@Composable
internal fun TextStyle.withThemeFontFamily(): TextStyle {
    val fonts = LocalThemeFonts.current ?: return copy(fontFamily = MaterialTheme.typography.bodyLarge.fontFamily)
    return copy(fontFamily = fonts.interfaceFamily, fontWeight = fonts.interfaceWeight(fontWeight))
}

/**
 * The app's dialog and screen title (ui-settings.md §2.1.1 "Big titles"): the M3 type scale's **headlineLarge**, 32/40 sp,
 * tracking 0, the user's choice of 2026-11-25 ("Let's try headline large for all of them"). Phones use the same level.
 * Through [io.hiki.app.fonts.ThemeFonts.typography] it is set in the theme's heading font at medium weight (500, fitted;
 * Instrument Serif 400) with the family's title size scale (Google Sans Flex 1.06), line height unchanged.
 *
 * Every big title reads it (Share, Export, Move/Copy, the font theme dialogs, small dialogs, the notices, the account
 * cards, Settings' own title, "Choose a type", …): to try another level, change this one line (e.g. `headlineMedium`).
 * Phone top-bar titles stay `titleLarge` (an M3 top app bar's title), Settings' page titles stay in the interface font.
 */
val Typography.appTitle: TextStyle get() = headlineLarge

/**
 * The app's **small** title: M3 `headlineMedium` (28/36 sp), the companion of [appTitle] (the user, 2026-11-25: "we should
 * have small and big headlines"). Same treatment through the theme: heading font, medium weight, title size scale. Used
 * where a title heads a compact surface rather than a dialog's content (Settings' own title above its sidebar).
 */
val Typography.appTitleSmall: TextStyle get() = headlineMedium
