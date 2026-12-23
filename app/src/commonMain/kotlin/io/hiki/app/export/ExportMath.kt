package io.hiki.app.export

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.sp
import com.hrm.latex.renderer.export.ExportConfig
import com.hrm.latex.renderer.export.ImageFormat
import com.hrm.latex.renderer.export.LatexExporterState
import com.hrm.latex.renderer.export.rememberLatexExporter
import com.hrm.latex.renderer.measure.LatexMeasurerState
import com.hrm.latex.renderer.measure.rememberLatexMeasurer
import io.hiki.app.editor.MATH_SCALE
import io.hiki.app.editor.MathCheck
import io.hiki.app.editor.MathLineSpacing
import io.hiki.app.editor.MathFonts
import io.hiki.app.editor.mathConfig
import io.hiki.core.export.MathImage
import io.hiki.core.export.MathKey
import io.hiki.core.export.RasterImage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.yield

/**
 * Renders formulas for an export (HTML and PDF embed them as images) with the editor's LaTeX renderer and KaTeX fonts:
 * black ink on transparent, at [PIXELS_PER_POINT] pixels per point. The renderer works at a density of 1, so one
 * layout pixel is one point: math is set at [MATH_SCALE] × [BODY_TEXT_PT] (the export's body text), like the editor
 * sets it at 1.1 × the text around it.
 *
 * Created in a composition ([rememberExportMathRenderer]): the renderer needs the composition's font loading. Call it
 * on the UI thread (it measures text).
 */
class ExportMathRenderer internal constructor(
    private val exporter: LatexExporterState,
    private val measurer: LatexMeasurerState,
) {
    /**
     * [key] rendered, or null when it can't be (invalid or blank LaTeX, a renderer failure): the export then shows the
     * LaTeX source. Inline math gets the depth below its baseline; display math is centred (depth 0).
     */
    fun render(key: MathKey): MathImage? {
        val source = key.latex.trim()
        if (source.isBlank() || MathCheck.errorOf(source) != null) return null
        val latex = if (key.display) "\\displaystyle ${MathLineSpacing.apply(source)}" else source
        return try {
            val result = exporter.export(latex, InkConfig, ExportConfig(PIXELS_PER_POINT, ImageFormat.PNG, true, 100), false) ?: return null
            val bitmap = result.imageBitmap
            if (bitmap.width <= 0 || bitmap.height <= 0) return null
            val pixels = IntArray(bitmap.width * bitmap.height)
            bitmap.readPixels(pixels)
            val widthPt = bitmap.width / PIXELS_PER_POINT
            val heightPt = bitmap.height / PIXELS_PER_POINT
            val depthPt = if (key.display) {
                0f
            } else {
                // The measurer lays out the same box (padding included) at density 1: px are points.
                val dimensions = measurer.measure(latex, InkConfig, false) ?: return null
                (dimensions.heightPx - dimensions.baselinePx).coerceIn(0f, heightPt)
            }
            MathImage(RasterImage(bitmap.width, bitmap.height, pixels), widthPt, heightPt, depthPt)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failed: Throwable) {
            println("Hiki: could not render math for export: $failed")
            null
        }
    }

    /** Every key of [keys] that renders (see [render]), yielding between formulas so the UI stays responsive. */
    suspend fun renderAll(keys: Set<MathKey>): Map<MathKey, MathImage> {
        if (keys.isNotEmpty()) MathFonts.awaitAll()
        val images = LinkedHashMap<MathKey, MathImage>()
        for (key in keys) {
            render(key)?.let { images[key] = it }
            yield()
        }
        return images
    }

    companion object {
        /** The export's body text size (core's PDF and HTML layout). */
        const val BODY_TEXT_PT: Float = 11f

        /** Image density: 3 px per point (216 dpi), sharp in print and on high-density screens. */
        const val PIXELS_PER_POINT: Float = 3f

        // A getter: picks up MathFonts once they have loaded.
        private val InkConfig get() = mathConfig((BODY_TEXT_PT * MATH_SCALE).sp, Color.Black)
    }
}

/**
 * The [ExportMathRenderer] of this composition. Keep it in a long-lived composition (the app shell or the export UI)
 * so the KaTeX fonts have loaded by the time it is used.
 */
@Composable
fun rememberExportMathRenderer(): ExportMathRenderer {
    var renderer: ExportMathRenderer? = null
    MathFonts.Load()
    // One layout pixel = one point (fontScale 1: the configured sizes are taken as they are).
    CompositionLocalProvider(LocalDensity provides UnitDensity) {
        val exporter = rememberLatexExporter(mathConfig((ExportMathRenderer.BODY_TEXT_PT * MATH_SCALE).sp, Color.Black))
        val measurer = rememberLatexMeasurer(mathConfig((ExportMathRenderer.BODY_TEXT_PT * MATH_SCALE).sp, Color.Black))
        renderer = remember(exporter, measurer) { ExportMathRenderer(exporter, measurer) }
    }
    return checkNotNull(renderer)
}

private val UnitDensity = Density(1f, 1f)
