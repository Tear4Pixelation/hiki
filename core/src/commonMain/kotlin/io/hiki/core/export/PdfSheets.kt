package io.hiki.core.export

/**
 * A PDF export together with its sheets as a display list ([PageExport.renderPdf]): the Export dialog's preview draws
 * the real layout (page breaks, table of contents, header and footer, fonts) instead of an approximation.
 */
class PdfRendering(val file: ExportFile, val sheets: List<PdfSheet>)

/**
 * One sheet: [width] × [height] points, its visible area starting [originY] above the PDF origin (a long sheet is
 * cropped from below). [ops] are in PDF coordinates: points, origin at the bottom left, y up.
 */
class PdfSheet(val width: Float, val height: Float, val originY: Float, val ops: List<PdfSheetOp>) {
    /** Every text drawn on the sheet, in drawing order (tests and previews). */
    val texts: List<String> get() = ops.filterIsInstance<PdfSheetOp.Text>().map { it.text }
}

/** One drawing operation of a [PdfSheet]. Colours are 0xAARRGGBB. */
sealed interface PdfSheetOp {
    /**
     * [text] set in the font [fontKey] ([PdfFontFile.key]) at [size] points, starting at ([x], [baseline]); [skew]
     * slants it (synthetic italic).
     */
    class Text(val fontKey: String, val size: Float, val x: Float, val baseline: Float, val text: String, val color: Int, val skew: Float) : PdfSheetOp

    /** A rectangle from its bottom left ([x], [y]); [stroke] 0 fills it, else outlines it with that line width. */
    class Rect(val x: Float, val y: Float, val width: Float, val height: Float, val color: Int, val radius: Float, val stroke: Float) : PdfSheetOp

    class Line(val x1: Float, val y1: Float, val x2: Float, val y2: Float, val color: Int, val width: Float, val dotted: Boolean = false) : PdfSheetOp

    /** Points as x, y pairs. */
    class Polyline(val points: FloatArray, val color: Int, val width: Float) : PdfSheetOp

    /** [image] in the box from its bottom left ([x], [y]), corners rounded by [radius]. */
    class Image(val image: RasterImage, val x: Float, val y: Float, val width: Float, val height: Float, val radius: Float) : PdfSheetOp
}

/** [this] as PNG bytes (a preview turns a sheet's images into bitmaps with the platform decoder). */
fun RasterImage.encodePng(): ByteArray = io.hiki.core.export.codec.PngWriter.encode(this)

/**
 * [this] at most [maxWidth] pixels wide (ratio kept, each pixel the average of the box it covers), or [this] itself when
 * it already fits. A preview draws a few hundred pixels wide: encoding a 2,400 px photo for it took seconds.
 */
fun RasterImage.scaledToFit(maxWidth: Int): RasterImage {
    if (width <= maxWidth || maxWidth <= 0) return this
    val targetWidth = maxWidth
    val targetHeight = maxOf(1, (height.toLong() * targetWidth / width).toInt())
    val result = IntArray(targetWidth * targetHeight)
    for (targetY in 0 until targetHeight) {
        val sourceTop = targetY * height / targetHeight
        val sourceBottom = maxOf(sourceTop + 1, (targetY + 1) * height / targetHeight)
        for (targetX in 0 until targetWidth) {
            val sourceLeft = targetX * width / targetWidth
            val sourceRight = maxOf(sourceLeft + 1, (targetX + 1) * width / targetWidth)
            var alpha = 0L
            var red = 0L
            var green = 0L
            var blue = 0L
            for (sourceY in sourceTop until sourceBottom) {
                val row = sourceY * width
                for (sourceX in sourceLeft until sourceRight) {
                    val pixel = argb[row + sourceX]
                    alpha += pixel ushr 24
                    red += (pixel shr 16) and 0xFF
                    green += (pixel shr 8) and 0xFF
                    blue += pixel and 0xFF
                }
            }
            val count = (sourceBottom - sourceTop).toLong() * (sourceRight - sourceLeft)
            result[targetY * targetWidth + targetX] =
                ((alpha / count).toInt() shl 24) or ((red / count).toInt() shl 16) or ((green / count).toInt() shl 8) or (blue / count).toInt()
        }
    }
    return RasterImage(targetWidth, targetHeight, result)
}
