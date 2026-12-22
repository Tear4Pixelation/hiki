package io.hiki.app.fonts

import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.isSpecified
import org.jetbrains.compose.resources.Font

/**
 * The resolved font theme: a Compose [FontFamily] per role and the weights to use (ui-settings.md §2.1.1). `HikiTheme`
 * provides it ([LocalThemeFonts]); the M3 type scale is set in [interfaceFamily], the editor's blocks in [body] and
 * [heading], code in [code]. Interface scale and Text size stay on top (they scale density and font scale, not this).
 *
 * @property weights the selection's weights, fitted to what each family can draw.
 * @property headingSizeScale headings and the page title are this much larger (Instrument Serif: 1.12).
 * @property titleWeight the app's big titles' weight: medium (500) fitted to the heading family (Instrument Serif:
 *   400). Not the page-title weight, which only the editor's page title uses.
 * @property titleSizeScale the app's big titles are drawn this much larger, line heights unchanged
 *   ([FontFamilyInfo.titleSizeScale]; Google Sans Flex 1.06, Instrument Serif 1.12).
 */
@Immutable
class ThemeFonts(
    val heading: FontFamily,
    val body: FontFamily,
    val interfaceFamily: FontFamily,
    val code: FontFamily,
    val weights: RoleWeights,
    val headingSizeScale: Float,
    val titleWeight: Int = CHROME_TITLE_WEIGHT,
    val titleSizeScale: Float = 1f,
) {
    /** Bold body text: the body weight +300 (today's 700 on 400). */
    val bodyBold: FontWeight get() = FontWeight((weights.body + BOLD_STEP).coerceAtMost(1000))

    /** Bold code: the code weight +300. */
    val codeBold: FontWeight get() = FontWeight((weights.code + BOLD_STEP).coerceAtMost(1000))

    /**
     * An interface style's weight shifted by the interface base: M3's 400/500/600 become base, +100, +200 (the spec's
     * "labels at the base +100, the selected item at +200").
     */
    fun interfaceWeight(requested: FontWeight?): FontWeight =
        FontWeight(((requested ?: FontWeight.Normal).weight + weights.interfaceBase - FontWeight.Normal.weight).coerceIn(1, 1000))

    /** [style] (an M3 headline or title size) as a heading at [weight], in the heading family and scale. */
    fun headingStyle(style: TextStyle, weight: Int): TextStyle = style.copy(
        fontFamily = heading,
        fontWeight = FontWeight(weight),
        fontSize = style.fontSize.scaled(headingSizeScale),
        lineHeight = style.lineHeight.scaled(headingSizeScale),
    )

    /** [style] as body text: the body family at the body weight. */
    fun bodyStyle(style: TextStyle): TextStyle = style.copy(fontFamily = body, fontWeight = FontWeight(weights.body))

    /** [style] as code: the code family at the code weight. */
    fun codeStyle(style: TextStyle): TextStyle = style.copy(fontFamily = code, fontWeight = FontWeight(weights.code))

    /**
     * The M3 type scale (line heights and tracking unchanged). Display and Headline styles (24 sp and up: dialog titles,
     * "Pick a look", empty-state headlines) are big titles ([titleStyle]). Title, Body and Label stay in the interface
     * family, weights shifted.
     */
    fun typography(base: Typography = Typography()): Typography = base.mapStyles(
        headline = { style -> titleStyle(style) },
        other = { style -> style.copy(fontFamily = interfaceFamily, fontWeight = interfaceWeight(style.fontWeight)) },
    )

    /**
     * [style] as a big title in the app (ui-settings.md §2.1.1 "Big titles"; the user's decisions, 2026-11-25): the
     * heading family at medium weight ([titleWeight], not the page-title weight), the size times [titleSizeScale] so a
     * small-x-height family reads as large as Inter did, the line height unchanged so layouts hold.
     */
    fun titleStyle(style: TextStyle): TextStyle = style.copy(
        fontFamily = heading,
        fontWeight = FontWeight(titleWeight),
        fontSize = style.fontSize.scaled(titleSizeScale),
    )

    companion object {
        internal const val BOLD_STEP = 300

        /** The app's big titles: medium (500), whatever the page-title weight (the user's decision, 2026-11-25: 700 was too bold). */
        const val CHROME_TITLE_WEIGHT = 500
    }
}

private fun TextUnit.scaled(factor: Float): TextUnit = if (isSpecified && factor != 1f) this * factor else this

/** The active theme's fonts; null outside `HikiTheme` (callers fall back to the M3 typography's family). */
val LocalThemeFonts = staticCompositionLocalOf<ThemeFonts?> { null }

/**
 * Which weights each role's family is declared at, for a selection: the same list builds the [FontFamily]s and the web
 * preload, so preloaded faces are exactly the ones drawn. Interface: base to +300; body: base and bold; headings: their
 * three weights and the big titles' 500; code: base and bold. A weight not declared draws at the nearest declared one.
 */
internal fun declaredWeights(selection: FontSelection, role: FontRole): List<Int> {
    val weights = selection.weights
    return when (role) {
        FontRole.Heading -> listOf(weights.pageTitle, weights.headingLarge, weights.headingSmall, ThemeFonts.CHROME_TITLE_WEIGHT)
        FontRole.Body -> listOf(weights.body, weights.body + ThemeFonts.BOLD_STEP)
        FontRole.Interface -> (0..3).map { step -> weights.interfaceBase + step * 100 }
        FontRole.Code -> listOf(weights.code, weights.code + ThemeFonts.BOLD_STEP)
    }.map { it.coerceIn(1, 1000) }.distinct()
}

/**
 * The font a role really uses: the chosen one if it can be drawn here, else the fallback (ui-settings.md §2.1.1): a
 * missing heading or interface font falls back to the body font, a missing body font to Google Sans Flex (the bundled
 * default), a missing code font to JetBrains Mono. "Missing": not bundled (not approved yet), or a system font that
 * isn't installed (any more) or a system font on a platform without them.
 */
fun resolvedChoice(selection: FontSelection, role: FontRole, isAvailable: (FontChoice) -> Boolean = ::isFontAvailable): FontChoice {
    val chosen = selection.choiceFor(role)
    if (isAvailable(chosen)) return chosen
    val defaultText = FontChoice.Catalog(FontRegistry.preset(FontRegistry.DEFAULT)!!.bodyFamily)
    return when (role) {
        FontRole.Heading, FontRole.Interface -> selection.body.takeIf(isAvailable) ?: defaultText
        FontRole.Body -> defaultText
        FontRole.Code -> FontChoice.Catalog("jetbrains-mono")
    }
}

/** Whether [choice] can be drawn on this device now: a bundled family, or an installed system font (desktop). */
fun isFontAvailable(choice: FontChoice): Boolean = when (choice) {
    is FontChoice.Catalog -> FontResources.isBundled(choice.id)
    is FontChoice.System -> SystemFonts.isInstalled(choice.familyName)
}

/** The bundled faces a selection draws with (after fallbacks): what the web loads before showing it. */
fun facesOf(selection: FontSelection): List<FontFace> = FontRole.entries.flatMap { role ->
    val family = resolvedChoice(selection, role).family ?: return@flatMap emptyList()
    FontResources.faces(family, declaredWeights(selection, role))
}.distinct()

/** The bundled faces [previewFontFamily] draws [choice] at [weights] with (none for an installed font). */
fun previewFaces(choice: FontChoice, weights: List<Int>): List<FontFace> =
    (choice as? FontChoice.Catalog)?.family?.let { FontResources.faces(it, weights.map { weight -> weight.coerceIn(1, 1000) }.distinct()) }.orEmpty()

/** The [ThemeFonts] for [selection], fallbacks applied. Composable: bundled fonts load through Compose resources. */
@Composable
fun rememberThemeFonts(selection: FontSelection): ThemeFonts {
    val heading = familyFor(resolvedChoice(selection, FontRole.Heading), declaredWeights(selection, FontRole.Heading))
    val body = familyFor(resolvedChoice(selection, FontRole.Body), declaredWeights(selection, FontRole.Body))
    val interfaceFamily = familyFor(resolvedChoice(selection, FontRole.Interface), declaredWeights(selection, FontRole.Interface))
    val code = familyFor(resolvedChoice(selection, FontRole.Code), declaredWeights(selection, FontRole.Code))
    return remember(selection, heading, body, interfaceFamily, code) {
        val headingChoice = resolvedChoice(selection, FontRole.Heading)
        ThemeFonts(
            heading = heading,
            body = body,
            interfaceFamily = interfaceFamily,
            code = code,
            weights = selection.weights.fittedTo(
                headingChoice.family,
                resolvedChoice(selection, FontRole.Body).family,
                resolvedChoice(selection, FontRole.Interface).family,
                resolvedChoice(selection, FontRole.Code).family,
            ),
            headingSizeScale = headingChoice.family?.sizeScale ?: 1f,
            titleWeight = headingChoice.family?.nearestWeight(ThemeFonts.CHROME_TITLE_WEIGHT) ?: ThemeFonts.CHROME_TITLE_WEIGHT,
            titleSizeScale = headingChoice.family?.titleSizeScale ?: 1f,
        )
    }
}

/** One font at [weights], for a card or a list item set in its own font (no fallback: what the card shows is that font). */
@Composable
internal fun previewFontFamily(choice: FontChoice, weights: List<Int>): FontFamily = familyFor(choice, weights.map { it.coerceIn(1, 1000) }.distinct())

@Composable
private fun familyFor(choice: FontChoice, weights: List<Int>): FontFamily = when (choice) {
    is FontChoice.System -> remember(choice, weights) { SystemFonts.family(choice.familyName, weights) ?: FontFamily.Default }
    is FontChoice.Catalog -> {
        val faces = choice.family?.let { FontResources.faces(it, weights) }.orEmpty()
        // Font(resource, weight) sets a variable file's wght to the weight; on web it loads asynchronously (preloaded).
        val fonts = faces.map { face -> Font(face.resource, FontWeight(face.weight)) }
        remember(fonts) { if (fonts.isEmpty()) FontFamily.Default else FontFamily(fonts) }
    }
}

/** Every style of the M3 type scale, the emphasized ones included, through [transform]. */
internal fun Typography.mapStyles(transform: (TextStyle) -> TextStyle): Typography = mapStyles(transform, transform)

/** Every style of the M3 type scale: Display and Headline (emphasized included) through [headline], the rest through [other]. */
internal fun Typography.mapStyles(headline: (TextStyle) -> TextStyle, other: (TextStyle) -> TextStyle): Typography = Typography(
    displayLarge = headline(displayLarge),
    displayMedium = headline(displayMedium),
    displaySmall = headline(displaySmall),
    headlineLarge = headline(headlineLarge),
    headlineMedium = headline(headlineMedium),
    headlineSmall = headline(headlineSmall),
    titleLarge = other(titleLarge),
    titleMedium = other(titleMedium),
    titleSmall = other(titleSmall),
    bodyLarge = other(bodyLarge),
    bodyMedium = other(bodyMedium),
    bodySmall = other(bodySmall),
    labelLarge = other(labelLarge),
    labelMedium = other(labelMedium),
    labelSmall = other(labelSmall),
    displayLargeEmphasized = headline(displayLargeEmphasized),
    displayMediumEmphasized = headline(displayMediumEmphasized),
    displaySmallEmphasized = headline(displaySmallEmphasized),
    headlineLargeEmphasized = headline(headlineLargeEmphasized),
    headlineMediumEmphasized = headline(headlineMediumEmphasized),
    headlineSmallEmphasized = headline(headlineSmallEmphasized),
    titleLargeEmphasized = other(titleLargeEmphasized),
    titleMediumEmphasized = other(titleMediumEmphasized),
    titleSmallEmphasized = other(titleSmallEmphasized),
    bodyLargeEmphasized = other(bodyLargeEmphasized),
    bodyMediumEmphasized = other(bodyMediumEmphasized),
    bodySmallEmphasized = other(bodySmallEmphasized),
    labelLargeEmphasized = other(labelLargeEmphasized),
    labelMediumEmphasized = other(labelMediumEmphasized),
    labelSmallEmphasized = other(labelSmallEmphasized),
)
