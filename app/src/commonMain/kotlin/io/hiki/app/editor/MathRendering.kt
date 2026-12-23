package io.hiki.app.editor

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.hrm.latex.parser.LatexParser
import com.hrm.latex.renderer.Latex
import com.hrm.latex.renderer.LatexEditorCanvas
import com.hrm.latex.parser.model.LatexNode
import com.hrm.latex.renderer.measure.rememberLatexMeasurer
import com.hrm.latex.renderer.model.LatexConfig
import com.hrm.latex.renderer.model.LatexFontFamilies
import com.hrm.latex.renderer.model.LatexTheme
import com.hrm.latex.renderer.model.systemLatexFontFamilies
import io.hiki.app.icons.DatabaseSymbols
import io.hiki.app.resources.Res
import io.hiki.app.resources.katex_ams_regular
import io.hiki.app.resources.katex_caligraphic_bold
import io.hiki.app.resources.katex_caligraphic_regular
import io.hiki.app.resources.katex_fraktur_bold
import io.hiki.app.resources.katex_fraktur_regular
import io.hiki.app.resources.katex_main_bold
import io.hiki.app.resources.katex_main_bolditalic
import io.hiki.app.resources.katex_main_italic
import io.hiki.app.resources.katex_main_regular
import io.hiki.app.resources.katex_math_bolditalic
import io.hiki.app.resources.katex_math_italic
import io.hiki.app.resources.katex_sansserif_bold
import io.hiki.app.resources.katex_sansserif_italic
import io.hiki.app.resources.katex_sansserif_regular
import io.hiki.app.resources.katex_script_regular
import io.hiki.app.resources.katex_size1_regular
import io.hiki.app.resources.katex_size2_regular
import io.hiki.app.resources.katex_size3_regular
import io.hiki.app.resources.katex_size4_regular
import io.hiki.app.resources.katex_typewriter_regular
import org.jetbrains.compose.resources.ExperimentalResourceApi
import org.jetbrains.compose.resources.Font
import androidx.compose.runtime.snapshotFlow
import io.hiki.app.fonts.FontFace
import io.hiki.app.fonts.rememberFacesLoaded
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/*
 * LaTeX math (docs/ui-math.md, syntax docs/editor.md §15), drawn with the `latex-renderer` library and its KaTeX fonts.
 * Colours come from the Hiki theme (a fixed LatexTheme), never LatexTheme.auto(), which follows the OS.
 */

/** Math is set at 1.1 × the size of the text around it (ui-math.md "Size"). */
internal const val MATH_SCALE = 1.1f

/** The renderer's settings for math at [fontSize] in [color] on a transparent background, in [MathFonts] once loaded. */
internal fun mathConfig(fontSize: TextUnit, color: Color): LatexConfig =
    LatexConfig(
        fontSize = fontSize,
        theme = LatexTheme.light(color = color, backgroundColor = Color.Transparent),
        fontFamilies = MathFonts.families,
    )

@Composable
internal fun rememberMathConfig(fontSize: TextUnit, color: Color): LatexConfig {
    MathFonts.Load()
    val families = MathFonts.families
    return remember(fontSize, color, families) { mathConfig(fontSize, color) }
}

/**
 * The KaTeX fonts math renders with, from Hiki's own resources (font/katex_*.ttf, built by
 * tools/fonts/build-katex-fonts.py) rather than the latex-fonts-katex package: that package's italics say "Italic" only
 * in their names, so Skia took them for upright fonts and slanted them a second time. Hiki's copies of those five have
 * their italic flags set. Same families, weights and styles as the renderer's own loader.
 *
 * Loaded in two sets (docs/web-load-perf.md P8), each switched in at once when all its files are there, never one font
 * at a time: the core (Main, Math, AMS, Size1–4: 11 files, what nearly every formula uses) when math is first composed
 * (the app shell's export renderer does that at start), and the optional families (sans-serif, typewriter,
 * calligraphic, fraktur, script: 9 files) only when a formula names one of their commands ([requestOptionalFor]), an
 * export asks for them ([awaitAll]), or [OPTIONAL_PREFETCH] after the first math composition. Until then those
 * families are the renderer's system fallbacks.
 */
internal object MathFonts {
    /** The system fonts until the KaTeX fonts have loaded (never null, so the renderer never loads its own). */
    var families: LatexFontFamilies by mutableStateOf(systemLatexFontFamilies())
        private set

    /** Whether the optional families are wanted (a formula or an export asked, or the prefetch time came). */
    private var optionalWanted by mutableStateOf(false)

    /** Whether [families] has the optional families (not the system fallbacks). */
    private var optionalReady by mutableStateOf(false)

    /** After this long since math was first composed, the optional families load anyway (idle, for later formulas). */
    private val OPTIONAL_PREFETCH = 8.seconds

    private class Bytes(val main: ByteArray, val math: ByteArray, val ams: ByteArray, val sizes: List<ByteArray>)

    private var bytes: Bytes? by mutableStateOf(null)
    private var loadingBytes = false

    private val coreFaces = listOf(
        FontFace(Res.font.katex_main_regular, 400),
        FontFace(Res.font.katex_main_bold, 700),
        FontFace(Res.font.katex_main_italic, 400, FontStyle.Italic),
        FontFace(Res.font.katex_main_bolditalic, 700, FontStyle.Italic),
        FontFace(Res.font.katex_math_italic, 400, FontStyle.Italic),
        FontFace(Res.font.katex_math_bolditalic, 700, FontStyle.Italic),
        FontFace(Res.font.katex_ams_regular, 400),
        FontFace(Res.font.katex_size1_regular, 400),
        FontFace(Res.font.katex_size2_regular, 400),
        FontFace(Res.font.katex_size3_regular, 400),
        FontFace(Res.font.katex_size4_regular, 400),
    )

    private val optionalFaces = listOf(
        FontFace(Res.font.katex_sansserif_regular, 400),
        FontFace(Res.font.katex_sansserif_bold, 700),
        FontFace(Res.font.katex_sansserif_italic, 400, FontStyle.Italic),
        FontFace(Res.font.katex_typewriter_regular, 400),
        FontFace(Res.font.katex_caligraphic_regular, 400),
        FontFace(Res.font.katex_caligraphic_bold, 700),
        FontFace(Res.font.katex_fraktur_regular, 400),
        FontFace(Res.font.katex_fraktur_bold, 700),
        FontFace(Res.font.katex_script_regular, 400),
    )

    /**
     * The commands that switch to an optional family in latex-parser 1.7.5 (\mathsf \textsf \sf \sffamily, \mathtt
     * \texttt \tt \ttfamily, \mathcal \cal, \mathfrak \frak, \mathscr \scr): any command name containing sf, tt, cal,
     * frak or scr, so a few others (\scriptstyle) load them too, never too few.
     */
    private val optionalCommand = Regex("""\\[A-Za-z]*(sf|tt|cal|frak|scr)""")

    /** Asks for the optional families when [source] uses one (call for every formula drawn). */
    fun requestOptionalFor(source: String) {
        if (!optionalWanted && optionalCommand.containsMatchIn(source)) optionalWanted = true
    }

    /**
     * Waits (at most [timeout]) until every family has loaded, for an export. The fonts load in the composition that
     * calls [Load] (the app shell's export renderer), so this only asks and waits.
     */
    suspend fun awaitAll(timeout: Duration = 10.seconds) {
        optionalWanted = true
        withTimeoutOrNull(timeout) { snapshotFlow { optionalReady }.first { it } }
    }

    /** Loads the fonts (once, shared) into [families]; call from every composition that renders math. */
    @Composable
    fun Load() {
        LaunchedEffect(Unit) { loadBytes() }
        LaunchedEffect(Unit) {
            delay(OPTIONAL_PREFETCH)
            optionalWanted = true
        }
        val main = family(
            Font(Res.font.katex_main_regular),
            Font(Res.font.katex_main_bold, FontWeight.Bold),
            Font(Res.font.katex_main_italic, style = FontStyle.Italic),
            Font(Res.font.katex_main_bolditalic, FontWeight.Bold, FontStyle.Italic),
        )
        val math = family(
            Font(Res.font.katex_math_italic, style = FontStyle.Italic),
            Font(Res.font.katex_math_bolditalic, FontWeight.Bold, FontStyle.Italic),
        )
        val ams = family(Font(Res.font.katex_ams_regular))
        val size1 = family(Font(Res.font.katex_size1_regular))
        val size2 = family(Font(Res.font.katex_size2_regular))
        val size3 = family(Font(Res.font.katex_size3_regular))
        val size4 = family(Font(Res.font.katex_size4_regular))
        val coreLoaded = rememberFacesLoaded(coreFaces)
        val optional = if (optionalWanted) optionalFamilies() else null
        val loadedBytes = bytes ?: return
        if (!coreLoaded) return
        // Another composition's Load already switched the optional families in: never back to the fallbacks.
        if (optional == null && optionalReady) return
        val fallback = systemFamilies
        val loaded = LatexFontFamilies(
            main = main, math = math, ams = ams,
            sansSerif = optional?.sansSerif ?: fallback.sansSerif,
            monospace = optional?.monospace ?: fallback.monospace,
            caligraphic = optional?.caligraphic ?: fallback.caligraphic,
            fraktur = optional?.fraktur ?: fallback.fraktur,
            script = optional?.script ?: fallback.script,
            size1 = size1, size2 = size2, size3 = size3, size4 = size4,
            mainBytes = loadedBytes.main, mathBytes = loadedBytes.math, amsBytes = loadedBytes.ams,
            size1Bytes = loadedBytes.sizes[0], size2Bytes = loadedBytes.sizes[1], size3Bytes = loadedBytes.sizes[2],
            size4Bytes = loadedBytes.sizes[3],
        )
        SideEffect {
            if (loaded != families) families = loaded
            if (optional != null) optionalReady = true
        }
    }

    private val systemFamilies by lazy { systemLatexFontFamilies() }

    private class OptionalFamilies(
        val sansSerif: FontFamily,
        val monospace: FontFamily,
        val caligraphic: FontFamily,
        val fraktur: FontFamily,
        val script: FontFamily,
    )

    /** The optional families once all their files are there (null until then: they switch in together). */
    @Composable
    private fun optionalFamilies(): OptionalFamilies? {
        val sansSerif = family(
            Font(Res.font.katex_sansserif_regular),
            Font(Res.font.katex_sansserif_bold, FontWeight.Bold),
            Font(Res.font.katex_sansserif_italic, style = FontStyle.Italic),
        )
        val monospace = family(Font(Res.font.katex_typewriter_regular))
        val caligraphic = family(Font(Res.font.katex_caligraphic_regular), Font(Res.font.katex_caligraphic_bold, FontWeight.Bold))
        val fraktur = family(Font(Res.font.katex_fraktur_regular), Font(Res.font.katex_fraktur_bold, FontWeight.Bold))
        val script = family(Font(Res.font.katex_script_regular))
        if (!rememberFacesLoaded(optionalFaces)) return null
        return OptionalFamilies(sansSerif, monospace, caligraphic, fraktur, script)
    }

    /** A family of [fonts], kept while they stay the same (on web they arrive one by one). */
    @Composable
    private fun family(vararg fonts: Font): FontFamily = remember(*fonts) { FontFamily(*fonts) }

    /** The bytes the renderer measures ink bounds with (as its own loader: Main Regular, Math Italic, AMS, Size1–4). */
    @OptIn(ExperimentalResourceApi::class)
    private suspend fun loadBytes() {
        if (bytes != null || loadingBytes) return
        loadingBytes = true
        try {
            bytes = Bytes(
                main = Res.readBytes("font/katex_main_regular.ttf"),
                math = Res.readBytes("font/katex_math_italic.ttf"),
                ams = Res.readBytes("font/katex_ams_regular.ttf"),
                sizes = (1..4).map { size -> Res.readBytes("font/katex_size${size}_regular.ttf") },
            )
        } finally {
            loadingBytes = false
        }
    }
}

/** Whether LaTeX parses cleanly; the parser's first error message otherwise (cached: asked on every frame). */
internal object MathCheck {
    private const val CACHE_SIZE = 256
    private const val INVALID = "Invalid LaTeX"
    private val errors = LinkedHashMap<String, String?>()

    /** The first error of [source], or null when it is valid (blank counts as valid: nothing to show). */
    fun errorOf(source: String): String? {
        if (source.isBlank()) return null
        if (errors.containsKey(source)) return errors[source]
        val message = runCatching { LatexParser().parseWithDiagnostics(source).errors.firstOrNull()?.let { error -> error.message.ifBlank { INVALID } } }
            .getOrElse { failure -> failure.message?.ifBlank { null } ?: INVALID }
        if (errors.size >= CACHE_SIZE) errors.remove(errors.keys.first())
        errors[source] = message
        return message
    }
}

/**
 * A rendered formula; [config] from [rememberMathConfig]. Drawn in its first frame: the renderer's `Latex` parses on a
 * background thread and is empty until then, and the read view and the active block are different composables, so
 * every formula of a block blanked when the block was entered or left (the math flicker). The parse is shared
 * ([ParsedFormulas]) and drawn by the renderer's own canvas; LaTeX that does not parse falls back to `Latex`.
 */
@OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class)
@Composable
internal fun MathFormula(source: String, config: LatexConfig, modifier: Modifier = Modifier) {
    SideEffect { MathFonts.requestOptionalFor(source) }
    val nodes = remember(source) { ParsedFormulas.nodesOf(source) }
    if (nodes == null) {
        Latex(latex = MathLineSpacing.apply(source), modifier = modifier, config = config)
    } else {
        LatexEditorCanvas(children = nodes, modifier = modifier, config = config, isDarkTheme = isSystemInDarkTheme())
    }
}

/** Parsed formulas by LaTeX, shared by every [MathFormula] (UI thread only); null when the parser fails. */
internal object ParsedFormulas {
    private const val CACHE_SIZE = 512
    private val parsed = LinkedHashMap<String, List<LatexNode>?>()

    fun nodesOf(source: String): List<LatexNode>? {
        if (parsed.containsKey(source)) return parsed[source]
        val nodes = runCatching { LatexParser().parse(MathLineSpacing.apply(source)).children }.getOrNull()
        if (parsed.size >= CACHE_SIZE) parsed.remove(parsed.keys.first())
        parsed[source] = nodes
        return nodes
    }
}

/**
 * A display formula centred in the available width; wider than that, it scrolls horizontally (ui-math.md, math
 * blocks).
 */
@Composable
internal fun CenteredMathFormula(source: String, config: LatexConfig, modifier: Modifier = Modifier) {
    val reservedHeight = rememberFormulaHeight(source, config)
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val available = maxWidth
        Box(Modifier.horizontalScroll(rememberScrollState())) {
            Box(Modifier.widthIn(min = available).heightIn(min = reservedHeight), contentAlignment = Alignment.Center) {
                MathFormula(source, config)
            }
        }
    }
}

/**
 * The height [source] takes, measured now: the renderer's `Latex` parses on a background thread and is empty (0 high) in
 * its first frames, so a math block coming back into the editor's list (scrolling up) grew a frame later and pushed the
 * page down. Reserving the measured height keeps the block at its final size from its first frame.
 */
@Composable
private fun rememberFormulaHeight(source: String, config: LatexConfig): Dp {
    val measurer = rememberLatexMeasurer(config)
    val density = LocalDensity.current
    val heightPx = remember(source, config, measurer, density) {
        FormulaHeights.heightPx(source, config, density.density) {
            runCatching { measurer.measure(source, config, false)?.heightPx }.getOrNull()
        }
    }
    return with(density) { (heightPx ?: 0f).toDp() }
}

/** Measured formula heights (pixels), shared: a block scrolled back into the list doesn't measure again. */
private object FormulaHeights {
    private const val CACHE_SIZE = 512
    private val heights = LinkedHashMap<Triple<String, LatexConfig, Float>, Float?>()

    fun heightPx(source: String, config: LatexConfig, density: Float, measure: () -> Float?): Float? {
        val key = Triple(source, config, density)
        if (heights.containsKey(key)) return heights[key]
        val height = measure()
        if (heights.size >= CACHE_SIZE) heights.remove(heights.keys.first())
        heights[key] = height
        return height
    }
}

/**
 * The error line under invalid math (as the code field's): 16 dp `error` icon, 6 dp gap, 12 / 16 sp `error` text on one
 * line with an ellipsis.
 */
@Composable
internal fun MathErrorLine(message: String, startPadding: Dp, modifier: Modifier = Modifier) {
    val color = MaterialTheme.colorScheme.error
    Row(modifier.fillMaxWidth().padding(start = startPadding), verticalAlignment = Alignment.CenterVertically) {
        Icon(DatabaseSymbols.Error, contentDescription = null, tint = color, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(
            message,
            style = MaterialTheme.typography.bodySmall.copy(fontSize = 12.sp, lineHeight = 16.sp),
            color = color,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
