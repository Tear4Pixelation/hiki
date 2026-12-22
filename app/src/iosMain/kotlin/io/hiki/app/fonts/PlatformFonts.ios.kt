package io.hiki.app.fonts

import androidx.compose.runtime.Composable
import androidx.compose.ui.text.font.FontFamily

/** iOS: no installed fonts offered yet (docs/ios.md). */
actual object SystemFonts {
    actual val supported: Boolean = false

    actual fun families(): List<String> = emptyList()

    actual fun isInstalled(familyName: String): Boolean = false

    actual fun family(familyName: String, weights: List<Int>): FontFamily? = null
}

@Composable
actual fun rememberFacesLoaded(faces: List<FontFace>): Boolean = true
