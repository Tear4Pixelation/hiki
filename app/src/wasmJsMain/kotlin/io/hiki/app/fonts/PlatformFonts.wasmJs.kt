package io.hiki.app.fonts

import androidx.compose.runtime.Composable
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import org.jetbrains.compose.resources.ExperimentalResourceApi
import org.jetbrains.compose.resources.preloadFont

/**
 * Web: no installed fonts yet. Compose draws on a canvas, so CSS fonts don't apply; Chromium's Local Font Access API
 * could give the bytes later (ui-settings.md §2.1.1).
 */
actual object SystemFonts {
    actual val supported: Boolean = false

    actual fun families(): List<String> = emptyList()

    actual fun isInstalled(familyName: String): Boolean = false

    actual fun family(familyName: String, weights: List<Int>): FontFamily? = null
}

/**
 * Preloads [faces] (the same resource and weight as the theme's `Font(...)` calls, so they land in the same cache entry)
 * and is true once all are there. The files are the web app's own static files; each loads the first time a theme or a
 * preview needs it, not at startup.
 */
@OptIn(ExperimentalResourceApi::class)
@Composable
actual fun rememberFacesLoaded(faces: List<FontFace>): Boolean {
    val loaded = faces.map { face -> preloadFont(face.resource, FontWeight(face.weight), face.style) }
    return loaded.all { it.value != null }
}
