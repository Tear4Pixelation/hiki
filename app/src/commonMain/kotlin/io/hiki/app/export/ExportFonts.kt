package io.hiki.app.export

import io.hiki.app.fonts.FontChoice
import io.hiki.app.fonts.FontFamilyInfo
import io.hiki.app.fonts.FontRegistry
import io.hiki.app.fonts.FontSelection
import io.hiki.app.resources.Res
import io.hiki.core.export.PdfFontFile
import io.hiki.core.export.PdfFonts
import org.jetbrains.compose.resources.ExperimentalResourceApi

/**
 * The fonts a PDF export embeds, read from the app's own resources on first use (on web they're fetched then, never
 * at startup) and kept.
 *
 * - **Default** ([pdfFonts] with no selection): Inter as static instances (the files hiki/tools/fonts builds for PDF:
 *   Regular, SemiBold, Bold) and JetBrains Mono, as before font themes.
 * - **A font theme** ([pdfFonts] with its selection, docs/pdf-export-options.md "As decided"): the theme's heading, body
 *   and code families at the theme's weights. Variable files are instanced at export time ([PdfFontFile.weight]);
 *   static families use their nearest file. A system font (desktop custom themes) can't be embedded: Inter stands in.
 *   Characters the body font lacks fall back to Inter.
 *
 * Every file carries a key `family-id@weight` (the preview draws the PDF's text with the same family and weight).
 */
object ExportFonts {
    private val bytes = HashMap<String, ByteArray>()

    /** The fonts of [selection], or the default set (Inter and JetBrains Mono) when null. */
    suspend fun pdfFonts(selection: FontSelection? = null): PdfFonts {
        if (selection == null) {
            return PdfFonts(
                regular = PdfFontFile(read("files/pdf/inter-400.ttf"), key = key(INTER, 400)),
                semibold = PdfFontFile(read("files/pdf/inter-600.ttf"), key = key(INTER, 600)),
                bold = PdfFontFile(read("files/pdf/inter-700.ttf"), key = key(INTER, 700)),
                mono = file(MONO, 400),
                monoBold = file(MONO, 700),
            )
        }
        val weights = selection.weights
        val heading = embeddable(selection.heading)
        val body = embeddable(selection.body)
        val code = embeddable(selection.code, fallback = MONO)
        return PdfFonts(
            regular = file(body, weights.body),
            semibold = file(body, weights.body + 200),
            bold = file(body, weights.body + 300),
            mono = file(code, weights.code),
            monoBold = file(code, weights.code + 300),
            heading = file(heading, weights.headingLarge),
            fallback = if (body == INTER) null else file(INTER, 400),
        )
    }

    /** The bundled families' files: `font/<name>.ttf`, each with its static weight or null for a variable file. */
    internal val FILES: Map<String, List<Pair<String, Int?>>> = mapOf(
        "google-sans-flex" to listOf("google_sans_flex" to null),
        INTER to listOf("inter_variable" to null),
        MONO to listOf("jetbrains_mono_regular" to 400, "jetbrains_mono_bold" to 700),
        "raleway" to listOf("raleway" to null),
        "atkinson-hyperlegible-next" to listOf("atkinson_hyperlegible_next" to null),
        "bricolage-grotesque" to listOf("bricolage_grotesque" to null),
        "playfair-display" to listOf("playfair_display" to null),
        "instrument-serif" to listOf("instrument_serif" to 400),
        "space-grotesk" to listOf("space_grotesk" to null),
        "funnel-display" to listOf("funnel_display" to null),
        "atkinson-hyperlegible-mono" to listOf("atkinson_hyperlegible_mono" to null),
        "ibm-plex-mono" to listOf("ibm_plex_mono_regular" to 400, "ibm_plex_mono_medium" to 500, "ibm_plex_mono_semibold" to 600, "ibm_plex_mono_bold" to 700),
    )

    /** `inter@600`: the key of [familyId] drawn at [weight] (what [PdfFontFile.key] and the preview use). */
    fun key(familyId: String, weight: Int): String = "$familyId@$weight"

    /** The family and weight of a [key]; null for a key that isn't one. */
    fun parseKey(key: String): Pair<String, Int>? {
        val familyId = key.substringBefore('@', missingDelimiterValue = "").ifEmpty { return null }
        val weight = key.substringAfter('@').toIntOrNull() ?: return null
        return familyId to weight
    }

    /** True when [choice] can be embedded (a bundled catalogue family); a system font can't. */
    fun isEmbeddable(choice: FontChoice): Boolean = choice is FontChoice.Catalog && choice.id in FILES

    private fun embeddable(choice: FontChoice, fallback: String = INTER): String =
        (choice as? FontChoice.Catalog)?.id?.takeIf { it in FILES } ?: fallback

    /** [familyId] at [weight]: a variable file instanced there (clamped to its axis), or the nearest static file. */
    private suspend fun file(familyId: String, weight: Int): PdfFontFile {
        val family: FontFamilyInfo? = FontRegistry.family(familyId)
        val files = FILES.getValue(familyId)
        val variable = files.firstOrNull { it.second == null }
        if (variable != null) {
            val drawn = family?.nearestWeight(weight) ?: weight.coerceIn(100, 900)
            return PdfFontFile(read("font/${variable.first}.ttf"), drawn.toFloat(), sizeScale(family), key(familyId, drawn))
        }
        val (name, staticWeight) = files.minBy { kotlin.math.abs((it.second ?: 400) - weight) }
        return PdfFontFile(read("font/$name.ttf"), null, sizeScale(family), key(familyId, staticWeight ?: 400))
    }

    private fun sizeScale(family: FontFamilyInfo?): Float = family?.sizeScale ?: 1f

    @OptIn(ExperimentalResourceApi::class)
    private suspend fun read(path: String): ByteArray = bytes[path] ?: Res.readBytes(path).also { bytes[path] = it }

    private const val INTER = "inter"
    private const val MONO = "jetbrains-mono"
}
