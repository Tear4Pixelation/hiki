package io.hiki.app.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import io.hiki.core.publish.DesignTokens

/*
 * The app's colours come from core's plain-data [DesignTokens] (docs/publish.md §5), the same values the published
 * site's stylesheet writes, so the reader and the app can't drift apart. A test checks they equal the Material
 * library's own `expressiveLightColorScheme()` and `darkColorScheme()`.
 */

private fun color(rgb: Int): Color = Color(0xFF000000.toInt() or rgb)

/** [tokens] as a Material colour scheme ([dark] picks the dark builder's defaults for roles the tokens don't hold). */
fun hikiColorScheme(tokens: DesignTokens.ColorScheme, dark: Boolean): ColorScheme {
    val build = if (dark) ::darkScheme else ::lightScheme
    return build(tokens)
}

private fun lightScheme(tokens: DesignTokens.ColorScheme): ColorScheme = with(tokens) {
    lightColorScheme(
        primary = color(primary), onPrimary = color(onPrimary), primaryContainer = color(primaryContainer),
        onPrimaryContainer = color(onPrimaryContainer), inversePrimary = color(inversePrimary), secondary = color(secondary),
        onSecondary = color(onSecondary), secondaryContainer = color(secondaryContainer), onSecondaryContainer = color(onSecondaryContainer),
        tertiary = color(tertiary), onTertiary = color(onTertiary), tertiaryContainer = color(tertiaryContainer),
        onTertiaryContainer = color(onTertiaryContainer), background = color(background), onBackground = color(onBackground),
        surface = color(surface), onSurface = color(onSurface), surfaceVariant = color(surfaceVariant), onSurfaceVariant = color(onSurfaceVariant),
        surfaceTint = color(primary), inverseSurface = color(inverseSurface), inverseOnSurface = color(inverseOnSurface), error = color(error),
        onError = color(onError), errorContainer = color(errorContainer), onErrorContainer = color(onErrorContainer), outline = color(outline),
        outlineVariant = color(outlineVariant), scrim = color(scrim), surfaceBright = color(surfaceBright), surfaceContainer = color(surfaceContainer),
        surfaceContainerHigh = color(surfaceContainerHigh), surfaceContainerHighest = color(surfaceContainerHighest),
        surfaceContainerLow = color(surfaceContainerLow), surfaceContainerLowest = color(surfaceContainerLowest), surfaceDim = color(surfaceDim),
    )
}

private fun darkScheme(tokens: DesignTokens.ColorScheme): ColorScheme = with(tokens) {
    darkColorScheme(
        primary = color(primary), onPrimary = color(onPrimary), primaryContainer = color(primaryContainer),
        onPrimaryContainer = color(onPrimaryContainer), inversePrimary = color(inversePrimary), secondary = color(secondary),
        onSecondary = color(onSecondary), secondaryContainer = color(secondaryContainer), onSecondaryContainer = color(onSecondaryContainer),
        tertiary = color(tertiary), onTertiary = color(onTertiary), tertiaryContainer = color(tertiaryContainer),
        onTertiaryContainer = color(onTertiaryContainer), background = color(background), onBackground = color(onBackground),
        surface = color(surface), onSurface = color(onSurface), surfaceVariant = color(surfaceVariant), onSurfaceVariant = color(onSurfaceVariant),
        surfaceTint = color(primary), inverseSurface = color(inverseSurface), inverseOnSurface = color(inverseOnSurface), error = color(error),
        onError = color(onError), errorContainer = color(errorContainer), onErrorContainer = color(onErrorContainer), outline = color(outline),
        outlineVariant = color(outlineVariant), scrim = color(scrim), surfaceBright = color(surfaceBright), surfaceContainer = color(surfaceContainer),
        surfaceContainerHigh = color(surfaceContainerHigh), surfaceContainerHighest = color(surfaceContainerHighest),
        surfaceContainerLow = color(surfaceContainerLow), surfaceContainerLowest = color(surfaceContainerLowest), surfaceDim = color(surfaceDim),
    )
}

/** A colour role of [DesignTokens.ColorScheme.roles] by its CSS name, from a Material scheme (code token colours). */
fun ColorScheme.role(name: String): Color = when (name) {
    "primary" -> primary
    "secondary" -> secondary
    "tertiary" -> tertiary
    "on-tertiary-container" -> onTertiaryContainer
    "outline" -> outline
    "on-surface" -> onSurface
    "on-surface-variant" -> onSurfaceVariant
    "error" -> error
    else -> onSurface
}
