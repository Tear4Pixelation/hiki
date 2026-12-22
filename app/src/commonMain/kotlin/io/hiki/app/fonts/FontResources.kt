package io.hiki.app.fonts

import io.hiki.app.resources.Res
import io.hiki.app.resources.atkinson_hyperlegible_mono
import io.hiki.app.resources.atkinson_hyperlegible_next
import io.hiki.app.resources.bricolage_grotesque
import io.hiki.app.resources.funnel_display
import io.hiki.app.resources.google_sans_flex
import io.hiki.app.resources.ibm_plex_mono_bold
import io.hiki.app.resources.ibm_plex_mono_medium
import io.hiki.app.resources.ibm_plex_mono_regular
import io.hiki.app.resources.ibm_plex_mono_semibold
import io.hiki.app.resources.instrument_serif
import io.hiki.app.resources.inter_variable
import io.hiki.app.resources.jetbrains_mono_bold
import io.hiki.app.resources.jetbrains_mono_regular
import io.hiki.app.resources.noto_sans_symbols
import io.hiki.app.resources.noto_sans_symbols_2
import io.hiki.app.resources.playfair_display
import io.hiki.app.resources.raleway
import io.hiki.app.resources.space_grotesk
import androidx.compose.ui.text.font.FontStyle
import org.jetbrains.compose.resources.FontResource

/** One file at one weight: what a `Font(resource, weight)` call loads (and what the web preloads, the same pairs). */
data class FontFace(val resource: FontResource, val weight: Int, val style: FontStyle = FontStyle.Normal)

/**
 * The bundled files of the catalogue's families (built by hiki/tools/fonts/build-fonts.py). A family with no entry
 * here isn't bundled yet (not approved for download): choosing it falls back ([ThemeFonts]). Bundling one is its
 * line here, after the pipeline wrote the file.
 */
internal object FontResources {
    /** Per family: its files, each with its static weight, or null for a variable file (any weight in its range). */
    private val files: Map<String, List<Pair<FontResource, Int?>>> = mapOf(
        "google-sans-flex" to listOf(Res.font.google_sans_flex to null),
        "inter" to listOf(Res.font.inter_variable to null),
        "jetbrains-mono" to listOf(Res.font.jetbrains_mono_regular to 400, Res.font.jetbrains_mono_bold to 700),
        // Approved by the user on 2026-11-25 (ui-settings.md §2.1.1).
        "raleway" to listOf(Res.font.raleway to null),
        "atkinson-hyperlegible-next" to listOf(Res.font.atkinson_hyperlegible_next to null),
        "bricolage-grotesque" to listOf(Res.font.bricolage_grotesque to null),
        "playfair-display" to listOf(Res.font.playfair_display to null),
        "instrument-serif" to listOf(Res.font.instrument_serif to 400),
        "space-grotesk" to listOf(Res.font.space_grotesk to null),
        "funnel-display" to listOf(Res.font.funnel_display to null),
        "atkinson-hyperlegible-mono" to listOf(Res.font.atkinson_hyperlegible_mono to null),
        "ibm-plex-mono" to listOf(
            Res.font.ibm_plex_mono_regular to 400,
            Res.font.ibm_plex_mono_medium to 500,
            Res.font.ibm_plex_mono_semibold to 600,
            Res.font.ibm_plex_mono_bold to 700,
        ),
    )

    /**
     * The symbol fallbacks (Noto Sans Symbols and Symbols 2, subset to arrows, technical and geometric symbols, ⚠, dingbats;
     * hiki/tools/fonts/fonts.json): no theme uses them. The web registers each as a family of its own at startup, so a
     * symbol the theme's fonts lack ("⚠ Conflict copy", "→", "▾") draws instead of an empty box; desktop and Android
     * fall back to the system's fonts.
     */
    val symbolFallbacks: List<FontFace> = listOf(FontFace(Res.font.noto_sans_symbols, 400), FontFace(Res.font.noto_sans_symbols_2, 400))

    fun isBundled(familyId: String): Boolean = familyId in files

    /**
     * The faces that draw [family] at [weights]: a variable file once per weight (its wght set to it, clamped to the
     * axis); a static family's files, each at its own weight (Compose picks the nearest).
     */
    fun faces(family: FontFamilyInfo, weights: Collection<Int>): List<FontFace> {
        val familyFiles = files[family.id] ?: return emptyList()
        return familyFiles.flatMap { (resource, staticWeight) ->
            if (staticWeight != null) listOf(FontFace(resource, staticWeight)) else weights.map { FontFace(resource, family.nearestWeight(it)) }
        }.distinct()
    }
}
