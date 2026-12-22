package io.hiki.core.publish

import io.hiki.core.markdown.CodeTokenKind

/**
 * The app's design tokens as plain data (docs/publish.md §5): the colour schemes (light and dark), the type scale roles
 * the reader uses, the code colours and the layout numbers. The app's `HikiTheme` builds its Material colour schemes
 * from these, and `SiteExport` writes them as CSS custom properties, so a published page and the app share one source.
 *
 * The colours are Material 3's baseline scheme, the light one in its expressive variant (on-container colours one tone
 * darker); an app test checks they equal the Compose Material library's own `expressiveLightColorScheme()` and
 * `darkColorScheme()`.
 */
object DesignTokens {
    /** The colour roles of a Material 3 colour scheme, as `0xRRGGBB`. */
    data class ColorScheme(
        val primary: Int,
        val onPrimary: Int,
        val primaryContainer: Int,
        val onPrimaryContainer: Int,
        val inversePrimary: Int,
        val secondary: Int,
        val onSecondary: Int,
        val secondaryContainer: Int,
        val onSecondaryContainer: Int,
        val tertiary: Int,
        val onTertiary: Int,
        val tertiaryContainer: Int,
        val onTertiaryContainer: Int,
        val background: Int,
        val onBackground: Int,
        val surface: Int,
        val onSurface: Int,
        val surfaceVariant: Int,
        val onSurfaceVariant: Int,
        val inverseSurface: Int,
        val inverseOnSurface: Int,
        val error: Int,
        val onError: Int,
        val errorContainer: Int,
        val onErrorContainer: Int,
        val outline: Int,
        val outlineVariant: Int,
        val scrim: Int,
        val surfaceBright: Int,
        val surfaceContainer: Int,
        val surfaceContainerHigh: Int,
        val surfaceContainerHighest: Int,
        val surfaceContainerLow: Int,
        val surfaceContainerLowest: Int,
        val surfaceDim: Int,
    ) {
        /** Every role by its CSS name (`--md-sys-color-<name>`), in declaration order. */
        fun roles(): List<Pair<String, Int>> = listOf(
            "primary" to primary, "on-primary" to onPrimary, "primary-container" to primaryContainer,
            "on-primary-container" to onPrimaryContainer, "inverse-primary" to inversePrimary,
            "secondary" to secondary, "on-secondary" to onSecondary, "secondary-container" to secondaryContainer,
            "on-secondary-container" to onSecondaryContainer, "tertiary" to tertiary, "on-tertiary" to onTertiary,
            "tertiary-container" to tertiaryContainer, "on-tertiary-container" to onTertiaryContainer,
            "background" to background, "on-background" to onBackground, "surface" to surface, "on-surface" to onSurface,
            "surface-variant" to surfaceVariant, "on-surface-variant" to onSurfaceVariant,
            "inverse-surface" to inverseSurface, "inverse-on-surface" to inverseOnSurface, "error" to error,
            "on-error" to onError, "error-container" to errorContainer, "on-error-container" to onErrorContainer,
            "outline" to outline, "outline-variant" to outlineVariant, "scrim" to scrim, "surface-bright" to surfaceBright,
            "surface-container" to surfaceContainer, "surface-container-high" to surfaceContainerHigh,
            "surface-container-highest" to surfaceContainerHighest, "surface-container-low" to surfaceContainerLow,
            "surface-container-lowest" to surfaceContainerLowest, "surface-dim" to surfaceDim,
        )
    }

    val light: ColorScheme = ColorScheme(
        primary = 0x6750A4, onPrimary = 0xFFFFFF, primaryContainer = 0xEADDFF, onPrimaryContainer = 0x4F378B,
        inversePrimary = 0xD0BCFF, secondary = 0x625B71, onSecondary = 0xFFFFFF, secondaryContainer = 0xE8DEF8,
        onSecondaryContainer = 0x4A4458, tertiary = 0x7D5260, onTertiary = 0xFFFFFF, tertiaryContainer = 0xFFD8E4,
        onTertiaryContainer = 0x633B48, background = 0xFEF7FF, onBackground = 0x1D1B20, surface = 0xFEF7FF,
        onSurface = 0x1D1B20, surfaceVariant = 0xE7E0EC, onSurfaceVariant = 0x49454F, inverseSurface = 0x322F35,
        inverseOnSurface = 0xF5EFF7, error = 0xB3261E, onError = 0xFFFFFF, errorContainer = 0xF9DEDC,
        onErrorContainer = 0x8C1D18, outline = 0x79747E, outlineVariant = 0xCAC4D0, scrim = 0x000000,
        surfaceBright = 0xFEF7FF, surfaceContainer = 0xF3EDF7, surfaceContainerHigh = 0xECE6F0,
        surfaceContainerHighest = 0xE6E0E9, surfaceContainerLow = 0xF7F2FA, surfaceContainerLowest = 0xFFFFFF,
        surfaceDim = 0xDED8E1,
    )

    val dark: ColorScheme = ColorScheme(
        primary = 0xD0BCFF, onPrimary = 0x381E72, primaryContainer = 0x4F378B, onPrimaryContainer = 0xEADDFF,
        inversePrimary = 0x6750A4, secondary = 0xCCC2DC, onSecondary = 0x332D41, secondaryContainer = 0x4A4458,
        onSecondaryContainer = 0xE8DEF8, tertiary = 0xEFB8C8, onTertiary = 0x492532, tertiaryContainer = 0x633B48,
        onTertiaryContainer = 0xFFD8E4, background = 0x141218, onBackground = 0xE6E0E9, surface = 0x141218,
        onSurface = 0xE6E0E9, surfaceVariant = 0x49454F, onSurfaceVariant = 0xCAC4D0, inverseSurface = 0xE6E0E9,
        inverseOnSurface = 0x322F35, error = 0xF2B8B5, onError = 0x601410, errorContainer = 0x8C1D18,
        onErrorContainer = 0xF9DEDC, outline = 0x938F99, outlineVariant = 0x49454F, scrim = 0x000000,
        surfaceBright = 0x3B383E, surfaceContainer = 0x211F26, surfaceContainerHigh = 0x2B2930,
        surfaceContainerHighest = 0x36343B, surfaceContainerLow = 0x1D1B20, surfaceContainerLowest = 0x0F0D13,
        surfaceDim = 0x141218,
    )

    /** The colour role (a [ColorScheme.roles] name) each code token kind is drawn in, in the editor and on the site. */
    val codeTokenRoles: Map<CodeTokenKind, String> = mapOf(
        CodeTokenKind.Keyword to "primary",
        CodeTokenKind.Tag to "primary",
        CodeTokenKind.String to "tertiary",
        CodeTokenKind.Number to "secondary",
        CodeTokenKind.Type to "on-tertiary-container",
        CodeTokenKind.Property to "on-tertiary-container",
        CodeTokenKind.Comment to "outline",
    )

    /** One type scale role: size and line height in sp (CSS px), weight, tracking in sp. */
    data class TypeRole(val name: String, val sizeSp: Int, val lineHeightSp: Int, val weight: Int, val trackingSp: Double)

    /** The M3 type scale roles the reader uses (the Material defaults the app's typography keeps). */
    val headlineLarge: TypeRole = TypeRole("headline-large", 32, 40, 400, 0.0)
    val headlineSmall: TypeRole = TypeRole("headline-small", 24, 32, 400, 0.0)
    val titleLarge: TypeRole = TypeRole("title-large", 22, 28, 400, 0.0)
    val titleMedium: TypeRole = TypeRole("title-medium", 16, 24, 500, 0.2)
    val bodyLarge: TypeRole = TypeRole("body-large", 16, 24, 400, 0.5)
    val bodyMedium: TypeRole = TypeRole("body-medium", 14, 20, 400, 0.2)
    val labelLarge: TypeRole = TypeRole("label-large", 14, 20, 500, 0.1)
    val labelMedium: TypeRole = TypeRole("label-medium", 12, 16, 500, 0.5)

    val typeRoles: List<TypeRole> = listOf(headlineLarge, headlineSmall, titleLarge, titleMedium, bodyLarge, bodyMedium, labelLarge, labelMedium)

    /** Layout numbers of the reading view, in dp (CSS px). */
    object Layout {
        const val CONTENT_WIDTH: Int = 800
        const val SIDE_PADDING: Int = 40
        const val TREE_ROW_HEIGHT: Int = 40
        const val TREE_INDENT: Int = 20
        const val IMAGE_CORNER: Int = 12
        const val TREE_WIDTH: Int = 280

        /** The page title's weight (SemiBold), the app's title treatment. */
        const val TITLE_WEIGHT: Int = 600
    }

    /** `#rrggbb`. */
    fun hex(color: Int): String = "#" + (color and 0xFFFFFF).toString(16).padStart(6, '0')
}
