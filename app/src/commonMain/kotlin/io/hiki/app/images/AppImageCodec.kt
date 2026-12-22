package io.hiki.app.images

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import io.hiki.app.identity.decodePickedImage
import io.hiki.core.export.RasterImage
import io.hiki.core.files.ImageFormat
import io.hiki.core.files.ImageInfo
import io.hiki.storage.files.ImageCodec
import io.hiki.storage.files.ImageVariant
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Encodes [image] as [format] at [quality] (0–100; PNG ignores it) with the platform's encoder (Skia on the desktop and
 * the web, `Bitmap.compress` on Android); null when the platform can't write that format.
 */
internal expect fun encodeImage(image: ImageBitmap, format: ImageFormat, quality: Int): ByteArray?

/** An SVG drawing as a painter at [density] (Skia's SVG renderer); null where the platform has none (Android). */
internal expect suspend fun decodeSvg(bytes: ByteArray, density: Density): Painter?

/**
 * The app's [ImageCodec] (docs/images-api.md §4): decoding with Compose (a JPEG turned upright by its EXIF orientation),
 * scaling on a canvas, encoding with the platform. Thumbnails are WebP where the platform writes it (JPEG for JPEG
 * sources), else PNG; the downscale dialog writes JPEG at quality 90 and keeps PNG and WebP in their format. An SVG is
 * only ever drawn (never re-encoded).
 */
internal class AppImageCodec : ImageCodec {
    override suspend fun makeVariants(bytes: ByteArray, info: ImageInfo, widths: List<Int>): List<ImageVariant> = withContext(Dispatchers.Default) {
        if (widths.isEmpty() || info.format == ImageFormat.Svg) return@withContext emptyList()
        val decoded = decodeRaster(bytes) ?: return@withContext emptyList()
        widths.filter { it < decoded.width }.mapNotNull { width ->
            val height = ((decoded.height.toLong() * width + decoded.width / 2) / decoded.width).toInt().coerceAtLeast(1)
            val scaled = scaledImage(decoded, width, height)
            encodeVariant(scaled, info.format)?.let { (format, encoded) -> ImageVariant(width, height, format, encoded) }
        }
    }

    override suspend fun downscaleToFit(bytes: ByteArray, info: ImageInfo, maxBytes: Long): ByteArray? {
        for (edge in ImageDownscale.EDGES.filter { it < max(info.width, info.height) }) {
            val scaled = downscale(bytes, info, edge) ?: return null
            if (scaled.size <= maxBytes) return scaled
        }
        return null
    }

    /** [bytes] scaled so its longest edge is [edge] (JPEG at quality 90; PNG and WebP keep their format); null if it doesn't decode. */
    suspend fun downscale(bytes: ByteArray, info: ImageInfo, edge: Int): ByteArray? = withContext(Dispatchers.Default) {
        val decoded = decodeRaster(bytes) ?: return@withContext null
        val scale = minOf(1.0, edge.toDouble() / max(decoded.width, decoded.height))
        val width = (decoded.width * scale).roundToInt().coerceAtLeast(1)
        val height = (decoded.height * scale).roundToInt().coerceAtLeast(1)
        val scaled = scaledImage(decoded, width, height)
        when (val format = ImageDownscale.outputFormat(info.format)) {
            ImageFormat.Jpeg -> encodeImage(onWhite(scaled), ImageFormat.Jpeg, DOWNSCALE_JPEG_QUALITY)
            else -> encodeImage(scaled, format, DOWNSCALE_JPEG_QUALITY) ?: encodeImage(scaled, ImageFormat.Png, 100)
        }
    }

    override suspend fun decode(bytes: ByteArray, info: ImageInfo, maxWidth: Int): RasterImage? = withContext(Dispatchers.Default) {
        val image = if (info.format == ImageFormat.Svg) {
            val painter = decodeSvg(bytes, Density(1f)) ?: return@withContext null
            val (width, height) = svgSize(painter, info)
            val scale = if (maxWidth > 0 && width > maxWidth) maxWidth.toDouble() / width else 1.0
            rasterize(painter, (width * scale).roundToInt().coerceAtLeast(1), (height * scale).roundToInt().coerceAtLeast(1))
        } else {
            val decoded = decodeRaster(bytes) ?: return@withContext null
            if (maxWidth > 0 && decoded.width > maxWidth) {
                scaledImage(decoded, maxWidth, (decoded.height.toLong() * maxWidth / decoded.width).toInt().coerceAtLeast(1))
            } else {
                decoded
            }
        }
        val pixels = IntArray(image.width * image.height)
        image.readPixels(pixels)
        RasterImage(image.width, image.height, pixels)
    }

    private fun encodeVariant(image: ImageBitmap, sourceFormat: ImageFormat): Pair<ImageFormat, ByteArray>? {
        if (sourceFormat == ImageFormat.Jpeg) return encodeImage(image, ImageFormat.Jpeg, VARIANT_QUALITY)?.let { ImageFormat.Jpeg to it }
        encodeImage(image, ImageFormat.WebP, VARIANT_QUALITY)?.let { return ImageFormat.WebP to it }
        return encodeImage(image, ImageFormat.Png, 100)?.let { ImageFormat.Png to it }
    }

    private companion object {
        const val VARIANT_QUALITY = 85
        const val DOWNSCALE_JPEG_QUALITY = 90
    }
}

/** A raster image's pixels (a JPEG turned upright), or null when it doesn't decode. */
internal fun decodeRaster(bytes: ByteArray): ImageBitmap? = try {
    decodePickedImage(bytes)
} catch (failure: Throwable) {
    null
}

/** [source] scaled to [width] × [height]: halved first while at least twice as large, so a big photo is averaged. */
internal fun scaledImage(source: ImageBitmap, width: Int, height: Int): ImageBitmap {
    var current = source
    while (current.width / 2 >= width && current.height / 2 >= height && current.width > 1 && current.height > 1) {
        current = drawn(current, current.width / 2, current.height / 2)
    }
    return if (current.width == width && current.height == height) current else drawn(current, width, height)
}

private fun drawn(source: ImageBitmap, width: Int, height: Int, background: Color? = null): ImageBitmap {
    val target = ImageBitmap(width, height)
    val canvas = Canvas(target)
    if (background != null) canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), Paint().apply { color = background })
    canvas.drawImageRect(
        source,
        IntOffset.Zero,
        IntSize(source.width, source.height),
        IntOffset.Zero,
        IntSize(width, height),
        Paint().apply { filterQuality = FilterQuality.High },
    )
    return target
}

/** [image] over white: a JPEG has no transparency (a transparent GIF would turn black). */
private fun onWhite(image: ImageBitmap): ImageBitmap = drawn(image, image.width, image.height, Color.White)

/** An SVG painter's size in pixels: its own, else the sniffed one, else 1024 × 768. */
internal fun svgSize(painter: Painter, info: ImageInfo?): Pair<Int, Int> {
    val intrinsic = painter.intrinsicSize
    if (intrinsic.isSpecified() && intrinsic.width >= 1f && intrinsic.height >= 1f) return intrinsic.width.roundToInt() to intrinsic.height.roundToInt()
    if (info != null && info.width > 0 && info.height > 0) return info.width to info.height
    return 1024 to 768
}

private fun Size.isSpecified(): Boolean = this != Size.Unspecified && !width.isNaN() && !height.isNaN() && width.isFinite() && height.isFinite()

/** [painter] drawn into a [width] × [height] bitmap (an SVG for the PDF export). */
internal fun rasterize(painter: Painter, width: Int, height: Int): ImageBitmap {
    val target = ImageBitmap(width, height)
    CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(target), Size(width.toFloat(), height.toFloat())) {
        with(painter) { draw(size) }
    }
    return target
}
