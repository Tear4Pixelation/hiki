package io.hiki.app.fonts

import androidx.compose.runtime.Composable
import androidx.compose.ui.text.font.FontFamily

/**
 * Fonts installed on this device, for a custom heading, body or interface font (ui-settings.md §2.1.1 "Custom system
 * fonts"). Desktop lists them through Skia's font manager and loads one by name; web and Android don't support them
 * yet ([supported] false, an empty list, nothing installed).
 */
expect object SystemFonts {
    /** Whether this platform offers installed fonts at all ("On this device" in the font menus). */
    val supported: Boolean

    /** The installed families' names, sorted, without duplicates. */
    fun families(): List<String>

    /** Whether [familyName] is installed (a chosen one may be gone on a later start: the role then falls back). */
    fun isInstalled(familyName: String): Boolean

    /** [familyName] at [weights] (the system picks the nearest face per weight), or null if not installed or unsupported. */
    fun family(familyName: String, weights: List<Int>): FontFamily?
}

/**
 * True once every face in [faces] is loaded. Web loads Compose resources asynchronously, so this preloads them and the
 * theme waits for it before switching fonts; desktop and Android read resources synchronously (always true).
 */
@Composable
expect fun rememberFacesLoaded(faces: List<FontFace>): Boolean
