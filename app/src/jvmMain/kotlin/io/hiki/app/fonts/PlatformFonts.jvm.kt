package io.hiki.app.fonts

import androidx.compose.runtime.Composable
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.platform.SystemFont
import org.jetbrains.skia.FontMgr

/** Desktop: the families Skia's font manager knows (fontconfig, DirectWrite, Core Text), loaded by name. */
actual object SystemFonts {
    actual val supported: Boolean = true

    private val installed: List<String> by lazy {
        val manager = FontMgr.default
        (0 until manager.familiesCount).mapNotNull { index -> manager.getFamilyName(index).takeIf { it.isNotBlank() && !it.startsWith(".") } }
            .distinct()
            .sortedWith(String.CASE_INSENSITIVE_ORDER)
    }

    actual fun families(): List<String> = installed

    actual fun isInstalled(familyName: String): Boolean = installed.any { it.equals(familyName, ignoreCase = true) }

    @OptIn(androidx.compose.ui.text.ExperimentalTextApi::class)
    actual fun family(familyName: String, weights: List<Int>): FontFamily? {
        if (!isInstalled(familyName)) return null
        return FontFamily(weights.distinct().map { weight -> SystemFont(familyName, FontWeight(weight.coerceIn(1, 1000))) })
    }
}

@Composable
actual fun rememberFacesLoaded(faces: List<FontFace>): Boolean = true
