package io.hiki.app.export

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import io.hiki.app.fonts.FontChoice
import io.hiki.app.fonts.previewFontFamily
import io.hiki.app.images.decodeRaster
import io.hiki.core.export.PdfRendering
import io.hiki.core.export.PdfSheet
import io.hiki.core.export.PdfSheetOp
import io.hiki.core.export.RasterImage
import io.hiki.core.export.encodePng
import io.hiki.core.export.scaledToFit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// The PDF preview from the real layout (docs/pdf-export-options.md "As decided" 11): every sheet of the export drawn
// from its display list ([PdfSheet.ops]) at [width], one under the other, so page breaks, the table of contents, the
// header and footer and the fonts look as in the file. Text is drawn word by word at the layout's positions, in the
// same family and weight ([ExportFonts.key]).

/** The sheets of [rendering], [width] wide (A4's proportions; one long page as tall as it is). */
@Composable
internal fun PdfSheetsPreview(rendering: PdfRendering, width: Dp) {
    val fonts = previewFonts(rendering)
    val bitmaps = previewBitmaps(rendering)
    val measurer = rememberTextMeasurer(cacheSize = 256)
    val density = LocalDensity.current
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp), modifier = Modifier.testTag("export-preview-sheets")) {
        rendering.sheets.forEachIndexed { index, sheet ->
            val height = width * (sheet.height / sheet.width)
            Canvas(
                Modifier
                    .width(width)
                    .height(height)
                    .shadow(1.dp, RoundedCornerShape(0.dp))
                    .background(Color.White)
                    .clipToBounds()
                    .testTag("export-preview-sheet-$index"),
            ) {
                val scale = size.width / sheet.width
                val place = SheetPlacement(sheet, scale)
                for (op in sheet.ops) {
                    when (op) {
                        is PdfSheetOp.Text -> {
                            val (family, weight) = fonts[op.fontKey] ?: (FontFamily.Default to FontWeight.Normal)
                            val style = TextStyle(
                                color = Color(op.color),
                                fontFamily = family,
                                fontWeight = weight,
                                fontStyle = if (op.skew != 0f) FontStyle.Italic else FontStyle.Normal,
                                fontSize = with(density) { (op.size * scale).toSp() },
                            )
                            val layout = measurer.measure(op.text, style, softWrap = false)
                            drawText(layout, topLeft = Offset(place.x(op.x), place.y(op.baseline) - layout.firstBaseline))
                        }
                        is PdfSheetOp.Rect -> {
                            val topLeft = Offset(place.x(op.x), place.y(op.y + op.height))
                            val rectSize = Size(op.width * scale, op.height * scale)
                            val radius = CornerRadius(op.radius * scale)
                            if (op.stroke > 0f) {
                                drawRoundRect(Color(op.color), topLeft, rectSize, radius, style = Stroke(width = op.stroke * scale))
                            } else {
                                drawRoundRect(Color(op.color), topLeft, rectSize, radius)
                            }
                        }
                        is PdfSheetOp.Line -> drawLine(
                            Color(op.color),
                            Offset(place.x(op.x1), place.y(op.y1)),
                            Offset(place.x(op.x2), place.y(op.y2)),
                            strokeWidth = (op.width * scale).coerceAtLeast(0.5f),
                            cap = if (op.dotted) StrokeCap.Round else StrokeCap.Butt,
                            pathEffect = if (op.dotted) PathEffect.dashPathEffect(floatArrayOf(0.01f, 3f * scale)) else null,
                        )
                        is PdfSheetOp.Polyline -> {
                            val path = Path()
                            for (point in 0 until op.points.size / 2) {
                                val px = place.x(op.points[2 * point])
                                val py = place.y(op.points[2 * point + 1])
                                if (point == 0) path.moveTo(px, py) else path.lineTo(px, py)
                            }
                            drawPath(path, Color(op.color), style = Stroke(width = op.width * scale, cap = StrokeCap.Round))
                        }
                        is PdfSheetOp.Image -> {
                            val bitmap = bitmaps[op.image]
                            if (bitmap != null) drawSheetImage(bitmap, Offset(place.x(op.x), place.y(op.y + op.height)), Size(op.width * scale, op.height * scale), op.radius * scale)
                        }
                    }
                }
            }
        }
    }
}

/**
 * The sheets' images as bitmaps, made off the UI thread and at most [PREVIEW_IMAGE_PIXELS] wide: encoding and decoding a
 * full-size photo on the UI thread for every new preview froze the app for seconds per image. Bitmaps stay cached while
 * the preview is shown and the same pixels come back (the exporter keeps decoded images); an image not ready yet is
 * left out until it is.
 */
@Composable
private fun previewBitmaps(rendering: PdfRendering): Map<RasterImage, ImageBitmap?> {
    val cache = remember { HashMap<RasterImage, ImageBitmap?>() }
    val bitmaps by produceState<Map<RasterImage, ImageBitmap?>>(emptyMap(), rendering) {
        val wanted = rendering.sheets.flatMap { it.ops }.filterIsInstance<PdfSheetOp.Image>().map { it.image }.distinct()
        val missing = wanted.filter { it !in cache }
        if (missing.isNotEmpty()) {
            val made = withContext(Dispatchers.Default) {
                missing.associateWith { raster -> runCatching { decodeRaster(raster.scaledToFit(PREVIEW_IMAGE_PIXELS).encodePng()) }.getOrNull() }
            }
            cache.putAll(made)
        }
        cache.keys.retainAll(wanted.toSet())
        value = wanted.associateWith { cache[it] }
    }
    return bitmaps
}

/** A preview image is decoded at most this wide (a preview sheet is a few hundred dp). */
private const val PREVIEW_IMAGE_PIXELS = 1000

/** PDF points (origin bottom left) to the canvas' pixels (origin top left) for [sheet] drawn [scale] px per point. */
private class SheetPlacement(private val sheet: PdfSheet, private val scale: Float) {
    fun x(value: Float): Float = value * scale

    fun y(value: Float): Float = (sheet.originY + sheet.height - value) * scale
}

/** [bitmap] scaled into the box at [topLeft], clipped to [radius] corners. */
private fun DrawScope.drawSheetImage(bitmap: ImageBitmap, topLeft: Offset, box: Size, radius: Float) {
    val draw = {
        drawImage(
            bitmap,
            srcOffset = IntOffset.Zero,
            srcSize = IntSize(bitmap.width, bitmap.height),
            dstOffset = IntOffset(topLeft.x.toInt(), topLeft.y.toInt()),
            dstSize = IntSize(box.width.toInt().coerceAtLeast(1), box.height.toInt().coerceAtLeast(1)),
        )
    }
    if (radius <= 0f) {
        draw()
        return
    }
    val clip = Path().apply { addRoundRect(RoundRect(topLeft.x, topLeft.y, topLeft.x + box.width, topLeft.y + box.height, CornerRadius(radius))) }
    clipPath(clip) { draw() }
}

/** Each font key of [rendering] ([ExportFonts.key]) as the family and weight the preview draws it with. */
@Composable
private fun previewFonts(rendering: PdfRendering): Map<String, Pair<FontFamily, FontWeight>> {
    val keys = remember(rendering) { rendering.sheets.flatMap { it.ops }.filterIsInstance<PdfSheetOp.Text>().map { it.fontKey }.distinct() }
    val families = HashMap<String, Pair<FontFamily, FontWeight>>()
    for (fontKey in keys) {
        val parsed = ExportFonts.parseKey(fontKey)
        if (parsed != null) {
            key(fontKey) {
                families[fontKey] = previewFontFamily(FontChoice.Catalog(parsed.first), listOf(parsed.second)) to FontWeight(parsed.second.coerceIn(1, 1000))
            }
        }
    }
    return families
}

/** The sheets' count line for the preview bar: "3 pages", "One long page". */
internal fun sheetsLabel(rendering: PdfRendering, onePage: Boolean): String = when {
    onePage && rendering.sheets.size == 1 -> "One long page"
    rendering.sheets.size == 1 -> "1 page"
    else -> "${rendering.sheets.size} pages"
}

