package io.hiki.app.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.expressiveLightColorScheme
import androidx.compose.ui.graphics.toArgb
import io.hiki.core.publish.DesignTokens
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * docs/publish.md §5: the app and the published site read one set of tokens. The app's schemes built from core's
 * [DesignTokens] equal the Material library's own (so moving them changed nothing), and the type roles the site uses
 * equal the M3 type scale the app's typography keeps.
 */
class DesignTokensTest {
    private fun ColorScheme.values(): List<Int> = listOf(
        primary, onPrimary, primaryContainer, onPrimaryContainer, inversePrimary, secondary, onSecondary, secondaryContainer,
        onSecondaryContainer, tertiary, onTertiary, tertiaryContainer, onTertiaryContainer, background, onBackground, surface,
        onSurface, surfaceVariant, onSurfaceVariant, surfaceTint, inverseSurface, inverseOnSurface, error, onError, errorContainer,
        onErrorContainer, outline, outlineVariant, scrim, surfaceBright, surfaceContainer, surfaceContainerHigh,
        surfaceContainerHighest, surfaceContainerLow, surfaceContainerLowest, surfaceDim,
    ).map { it.toArgb() }

    @Test
    fun theSchemesEqualTheMaterialOnes() {
        assertEquals(expressiveLightColorScheme().values(), hikiColorScheme(DesignTokens.light, dark = false).values())
        assertEquals(darkColorScheme().values(), hikiColorScheme(DesignTokens.dark, dark = true).values())
    }

    @Test
    fun theTypeRolesEqualTheM3Scale() {
        val scale = Typography()
        val pairs = listOf(
            DesignTokens.headlineLarge to scale.headlineLarge, DesignTokens.headlineSmall to scale.headlineSmall,
            DesignTokens.titleLarge to scale.titleLarge, DesignTokens.titleMedium to scale.titleMedium,
            DesignTokens.bodyLarge to scale.bodyLarge, DesignTokens.bodyMedium to scale.bodyMedium,
            DesignTokens.labelLarge to scale.labelLarge, DesignTokens.labelMedium to scale.labelMedium,
        )
        for ((token, style) in pairs) {
            assertEquals(style.fontSize.value.toInt(), token.sizeSp, token.name)
            assertEquals(style.lineHeight.value.toInt(), token.lineHeightSp, token.name)
            assertEquals(style.fontWeight?.weight, token.weight, token.name)
            assertEquals(style.letterSpacing.value.toDouble(), token.trackingSp, 0.001, token.name)
        }
    }
}
