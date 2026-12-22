package io.hiki.app.fonts

// The font catalogue and the font themes (ui-settings.md §2.1.1). Plain data, no Compose: the files themselves are
// mapped in FontResources.kt, and only families with files there are bundled. The pipeline that makes the files is
// hiki/tools/fonts (fonts.json, build-fonts.py).

/** A role a font plays (ui-settings.md §2.1.1 "Rows"); each has its own font and weights. */
enum class FontRole { Heading, Body, Interface, Code }

/** Which rows offer a family: headings only (display faces), every text role, or code. */
enum class FontUse { HeadingsOnly, AllRoles, Code }

/**
 * One family of the catalogue.
 *
 * @property id stable, persisted in the font theme setting; also the licence file's name (`files/licenses/<id>-OFL.txt`).
 * @property variableWeights the wght axis range of a variable file, or null for static files ([staticWeights]).
 * @property staticWeights the weights of a static family's files (a weight between them snaps to the nearest).
 * @property pinnedAxes the other variation axes, fixed by the build step at these values (not adjustable in the app).
 * @property bodyWeight the regular weight for text (Raleway reads best at 500).
 * @property sizeScale headings set in this family are this much larger (Instrument Serif's small x-height).
 * @property titleSizeScale the app's big titles (Display and Headline styles, `Typography.appTitle`) set in this
 *   family are drawn this much larger, line heights unchanged, so they read at least as large as Inter did before font
 *   themes (Google Sans Flex: 1.06 for its x-height, 51.5 % of the em against Inter's 54.5 %; the user's decision
 *   2026-11-25). Defaults to [sizeScale].
 * @property ligatures whether a code font has programming ligatures (the Ligatures row says so otherwise).
 */
data class FontFamilyInfo(
    val id: String,
    val displayName: String,
    val use: FontUse,
    val variableWeights: IntRange?,
    val staticWeights: List<Int> = emptyList(),
    val pinnedAxes: Map<String, Float> = emptyMap(),
    val bodyWeight: Int = 400,
    val sizeScale: Float = 1f,
    val titleSizeScale: Float = sizeScale,
    val ligatures: Boolean = false,
    val version: String,
    val source: String,
    /** The OFL.txt's copyright line; null only for a family whose files aren't downloaded. */
    val copyright: String?,
    val licence: String = OFL,
) {
    /** The lightest and heaviest weight the family has. */
    val weightRange: IntRange get() = variableWeights ?: (staticWeights.min()..staticWeights.max())

    /** A single-weight family (Instrument Serif): weight sliders are off for it. */
    val singleWeight: Boolean get() = variableWeights == null && staticWeights.size == 1

    /** [weight] as the family can draw it: clamped to a variable range, or the nearest static weight. */
    fun nearestWeight(weight: Int): Int = variableWeights?.let { weight.coerceIn(it) } ?: staticWeights.minBy { kotlin.math.abs(it - weight) }

    /** The licence text's resource path (shipped with the fonts, as the OFL requires). */
    val licenceFile: String get() = "files/licenses/$id-OFL.txt"

    companion object {
        const val OFL = "SIL Open Font License 1.1"
    }
}

/**
 * The per-role weights (ui-settings.md §2.1.1 "Weights"; the user's decision 2026-11-25: real settings, themes set the
 * defaults). Interface labels sit at [interfaceBase] +100 and selected items at +200 (today's 400/500/600); bold body
 * text at [body] +300.
 */
data class RoleWeights(
    val pageTitle: Int,
    /** H1 and H2. */
    val headingLarge: Int,
    /** H3 and below. */
    val headingSmall: Int,
    val body: Int,
    val interfaceBase: Int,
    val code: Int,
) {
    /** Every weight snapped to what its family can draw. */
    fun fittedTo(heading: FontFamilyInfo?, body: FontFamilyInfo?, interfaceFamily: FontFamilyInfo?, code: FontFamilyInfo?): RoleWeights = RoleWeights(
        pageTitle = heading?.nearestWeight(pageTitle) ?: pageTitle,
        headingLarge = heading?.nearestWeight(headingLarge) ?: headingLarge,
        headingSmall = heading?.nearestWeight(headingSmall) ?: headingSmall,
        body = body?.nearestWeight(this.body) ?: this.body,
        interfaceBase = interfaceFamily?.nearestWeight(interfaceBase) ?: interfaceBase,
        code = code?.nearestWeight(this.code) ?: this.code,
    )

    fun of(role: WeightRole): Int = when (role) {
        WeightRole.PageTitle -> pageTitle
        WeightRole.HeadingLarge -> headingLarge
        WeightRole.HeadingSmall -> headingSmall
        WeightRole.Body -> body
        WeightRole.Interface -> interfaceBase
        WeightRole.Code -> code
    }

    fun with(role: WeightRole, weight: Int): RoleWeights = when (role) {
        WeightRole.PageTitle -> copy(pageTitle = weight)
        WeightRole.HeadingLarge -> copy(headingLarge = weight)
        WeightRole.HeadingSmall -> copy(headingSmall = weight)
        WeightRole.Body -> copy(body = weight)
        WeightRole.Interface -> copy(interfaceBase = weight)
        WeightRole.Code -> copy(code = weight)
    }
}

/** The weight settings (the mockup's sliders): page title, H1/H2, H3 and below, body text, interface, code. */
enum class WeightRole(val label: String, val font: FontRole) {
    PageTitle("Page title", FontRole.Heading),
    HeadingLarge("Headings 1 and 2", FontRole.Heading),
    HeadingSmall("Headings 3 and below", FontRole.Heading),
    Body("Body text", FontRole.Body),
    Interface("Interface", FontRole.Interface),
    Code("Code", FontRole.Code),
}

/** A preset font theme (ui-settings.md §2.1.1 "Presets"); interface is "same as body" in all of them. */
data class FontThemePreset(
    val id: String,
    val name: String,
    val headingFamily: String,
    val bodyFamily: String,
    val codeFamily: String,
    val weights: RoleWeights,
)

/** The catalogue and the presets (the user's decisions, 2026-11-25). */
object FontRegistry {
    private const val GOOGLE_FONTS = "https://github.com/google/fonts/tree/6ebe737e44fd64ee736bbc6feed6136a6dbfd222/ofl/"

    val families: List<FontFamilyInfo> = listOf(
        // Every text role.
        FontFamilyInfo(
            "google-sans-flex", "Google Sans Flex", FontUse.AllRoles, variableWeights = 1..1000,
            pinnedAxes = mapOf("opsz" to 18f, "wdth" to 100f, "ROND" to 0f, "slnt" to 0f), titleSizeScale = 1.06f,
            version = "5.000", source = GOOGLE_FONTS + "googlesansflex", copyright = "Copyright 2015 The Google Sans Flex Authors (https://github.com/googlefonts/googlesans-flex)",
        ),
        FontFamilyInfo(
            "inter", "Inter", FontUse.AllRoles, variableWeights = 100..900, pinnedAxes = mapOf("opsz" to 14f),
            version = "4.1", source = "https://github.com/rsms/inter/releases/tag/v4.1", copyright = "Copyright (c) 2016 The Inter Project Authors (https://github.com/rsms/inter)",
        ),
        FontFamilyInfo(
            "raleway", "Raleway", FontUse.AllRoles, variableWeights = 100..900, bodyWeight = 500,
            version = "4.026", source = GOOGLE_FONTS + "raleway", copyright = "Copyright 2010 The Raleway Project Authors (impallari@gmail.com), with Reserved Font Name \"Raleway\".",
        ),
        FontFamilyInfo(
            "atkinson-hyperlegible-next", "Atkinson Hyperlegible Next", FontUse.AllRoles, variableWeights = 200..800,
            version = "2.001", source = GOOGLE_FONTS + "atkinsonhyperlegiblenext", copyright = "Copyright 2020-2024 The Atkinson Hyperlegible Next Project Authors (https://github.com/googlefonts/atkinson-hyperlegible-next)",
        ),
        // Headings only.
        FontFamilyInfo(
            "bricolage-grotesque", "Bricolage Grotesque", FontUse.HeadingsOnly, variableWeights = 200..800,
            pinnedAxes = mapOf("wdth" to 100f),
            version = "1.001", source = GOOGLE_FONTS + "bricolagegrotesque", copyright = "Copyright 2022 The Bricolage Grotesque Project Authors (https://github.com/ateliertriay/bricolage)",
        ),
        FontFamilyInfo(
            "playfair-display", "Playfair Display", FontUse.HeadingsOnly, variableWeights = 400..900,
            version = "1.203", source = GOOGLE_FONTS + "playfairdisplay", copyright = "Copyright 2017 The Playfair Display Project Authors (https://github.com/clauseggers/Playfair-Display), with Reserved Font Name \"Playfair Display\"",
        ),
        FontFamilyInfo(
            "instrument-serif", "Instrument Serif", FontUse.HeadingsOnly, variableWeights = null, staticWeights = listOf(400), sizeScale = 1.12f,
            version = "1.000", source = GOOGLE_FONTS + "instrumentserif", copyright = "Copyright 2022 The Instrument Serif Project Authors (https://github.com/Instrument/instrument-serif)",
        ),
        FontFamilyInfo(
            "space-grotesk", "Space Grotesk", FontUse.HeadingsOnly, variableWeights = 300..700,
            version = "2.000", source = GOOGLE_FONTS + "spacegrotesk", copyright = "Copyright 2020 The Space Grotesk Project Authors (https://github.com/floriankarsten/space-grotesk)",
        ),
        FontFamilyInfo(
            "funnel-display", "Funnel Display", FontUse.HeadingsOnly, variableWeights = 300..800,
            version = "1.000", source = GOOGLE_FONTS + "funneldisplay", copyright = "Copyright 2024 The Funnel Project Authors (https://github.com/Dicotype/Funnel)",
        ),
        // Code.
        FontFamilyInfo(
            "jetbrains-mono", "JetBrains Mono", FontUse.Code, variableWeights = null, staticWeights = listOf(400, 700), ligatures = true,
            version = "2.304", source = "https://github.com/JetBrains/JetBrainsMono/releases/tag/v2.304", copyright = "Copyright 2020 The JetBrains Mono Project Authors (https://github.com/JetBrains/JetBrainsMono)",
        ),
        FontFamilyInfo(
            "ibm-plex-mono", "IBM Plex Mono", FontUse.Code, variableWeights = null, staticWeights = listOf(400, 500, 600, 700),
            version = "2.3", source = GOOGLE_FONTS + "ibmplexmono", copyright = "Copyright © 2017 IBM Corp. with Reserved Font Name \"Plex\"",
        ),
        FontFamilyInfo(
            "atkinson-hyperlegible-mono", "Atkinson Hyperlegible Mono", FontUse.Code, variableWeights = 200..800,
            version = "2.001", source = GOOGLE_FONTS + "atkinsonhyperlegiblemono", copyright = "Copyright 2020-2024 The Atkinson Hyperlegible Mono Project Authors (https://github.com/googlefonts/atkinson-hyperlegible-next-mono)",
        ),
    )

    private val byId: Map<String, FontFamilyInfo> = families.associateBy { it.id }

    fun family(id: String): FontFamilyInfo? = byId[id]

    /** The families a row offers: headings get display faces first, then the text families ("Also for text"). */
    fun familiesFor(role: FontRole): List<FontFamilyInfo> = when (role) {
        FontRole.Heading -> families.filter { it.use == FontUse.HeadingsOnly } + families.filter { it.use == FontUse.AllRoles }
        FontRole.Body, FontRole.Interface -> families.filter { it.use == FontUse.AllRoles }
        FontRole.Code -> families.filter { it.use == FontUse.Code }
    }

    /**
     * The default weights for a combination (ui-settings.md §2.1.1 "Weights"): headings 750/700/600 where the family
     * goes that far (the page title was 800 until the user's call of 2026-11-25; 700/700/600 for one that stops at 700, its one weight for a single-weight face), body at the
     * family's [FontFamilyInfo.bodyWeight], interface the same as body, code 400. Choosing a font resets to these.
     */
    fun defaultWeights(heading: FontFamilyInfo?, body: FontFamilyInfo?, interfaceFamily: FontFamilyInfo? = body, code: FontFamilyInfo? = null): RoleWeights {
        val bodyWeight = body?.bodyWeight ?: 400
        return RoleWeights(
            pageTitle = 750,
            headingLarge = 700,
            headingSmall = 600,
            body = bodyWeight,
            interfaceBase = interfaceFamily?.bodyWeight ?: bodyWeight,
            code = 400,
        ).fittedTo(heading, body, interfaceFamily, code)
    }

    private fun preset(id: String, name: String, heading: String, body: String, code: String = "jetbrains-mono") =
        FontThemePreset(id, name, heading, body, code, defaultWeights(byId.getValue(heading), byId.getValue(body), byId.getValue(body), byId.getValue(code)))

    /** The presets, in the picker's order (the user's list, 2026-11-25); code fonts per ui-settings.md §2.1.1 "Themes and their code fonts". */
    val presets: List<FontThemePreset> = listOf(
        preset(DEFAULT, "Default", "google-sans-flex", "google-sans-flex"),
        preset(CLASSIC, "Classic", "inter", "inter"),
        preset("editorial", "Editorial", "instrument-serif", "raleway", code = "ibm-plex-mono"),
        preset("playful", "Playful", "playfair-display", "inter"),
        preset("modern", "Modern", "space-grotesk", "inter"),
        preset("quantum", "Quantum", "funnel-display", "inter"),
        preset("readable", "Readable", "atkinson-hyperlegible-next", "atkinson-hyperlegible-next", code = "atkinson-hyperlegible-mono"),
        preset("expressive", "Expressive", "bricolage-grotesque", "google-sans-flex"),
    )

    fun preset(id: String): FontThemePreset? = (RENAMED[id] ?: id).let { current -> presets.firstOrNull { it.id == current } }

    /** Presets renamed since a build could have stored them: the old id reads as the new one ("techy", 2026-11-25). */
    private val RENAMED: Map<String, String> = mapOf("techy" to "quantum")

    /** The theme of new installs: Google Sans Flex for headings and text, JetBrains Mono for code. */
    const val DEFAULT = "default"

    /** Today's look (Inter, JetBrains Mono), which existing installs keep (ui-settings.md §2.1.1 "Migration"). */
    const val CLASSIC = "classic"
}
