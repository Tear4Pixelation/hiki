package io.hiki.app.fonts

import androidx.compose.runtime.Composable
import androidx.compose.ui.text.font.FontFamily

/** Android: no installed fonts yet (no public API lists families by name; ui-settings.md §2.1.1). */
actual object SystemFonts {
    actual val supported: Boolean = false

    actual fun families(): List<String> = emptyList()

    actual fun isInstalled(familyName: String): Boolean = false

    actual fun family(familyName: String, weights: List<Int>): FontFamily? = null
}

@Composable
actual fun rememberFacesLoaded(faces: List<FontFace>): Boolean = true
