package io.hiki.app.images

import io.hiki.core.files.ImageFormat
import io.hiki.core.files.ImageInfo
import io.hiki.core.files.ImageRules
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** One choice of the "Scale the image down?" dialog: the longest edge, the size it gives and the estimated file size. */
internal data class DownscaleOption(val edge: Int, val width: Int, val height: Int, val estimatedBytes: Long, val fits: Boolean)

/**
 * The downscale dialog's choices (approved mockup: a radio list of longest edges 3840 / 2560 / 1920 / 1280, each with
 * its size and estimated file size; the ones still over 10 MB disabled). Encoding: JPEG at quality 90, PNG and WebP
 * keep their format (images-api.md §4).
 */
internal object ImageDownscale {
    val EDGES = listOf(3840, 2560, 1920, 1280)

    /** A JPEG at quality 90 rarely needs more than this per pixel; PNG keeps its own rate. */
    private const val LOSSY_BYTES_PER_PIXEL = 0.45

    /** The choices for an image of [info] that is [byteSize] bytes. */
    fun options(info: ImageInfo, byteSize: Long, limit: Long = ImageRules.MAX_UPLOAD_BYTES): List<DownscaleOption> {
        val longest = max(info.width, info.height)
        if (longest <= 0) return emptyList()
        val edges = EDGES.filter { it < longest }.ifEmpty { listOf((longest * 0.7).roundToInt(), (longest * 0.5).roundToInt()) }
        return edges.map { edge ->
            val scale = edge.toDouble() / longest
            val estimated = estimateBytes(info, byteSize, edge)
            DownscaleOption(edge, (info.width * scale).roundToInt().coerceAtLeast(1), (info.height * scale).roundToInt().coerceAtLeast(1), estimated, estimated <= limit)
        }
    }

    /** The edge chosen when the dialog opens: the largest that fits and is at most 2560, else the largest that fits. */
    fun preferred(options: List<DownscaleOption>): Int? =
        (options.firstOrNull { it.fits && it.edge <= 2560 } ?: options.firstOrNull { it.fits })?.edge

    /** The format a downscaled [format] is written in. */
    fun outputFormat(format: ImageFormat): ImageFormat = when (format) {
        ImageFormat.Png -> ImageFormat.Png
        ImageFormat.WebP -> ImageFormat.WebP
        else -> ImageFormat.Jpeg
    }

    /** The estimated size of [info] ([byteSize] bytes) scaled to [edge]. */
    fun estimateBytes(info: ImageInfo, byteSize: Long, edge: Int): Long {
        val pixels = info.width.toDouble() * info.height
        if (pixels <= 0) return byteSize
        val scale = minOf(1.0, edge.toDouble() / max(info.width, info.height))
        val bytesPerPixel = byteSize / pixels
        val rate = if (outputFormat(info.format) == ImageFormat.Png) bytesPerPixel else minOf(bytesPerPixel, LOSSY_BYTES_PER_PIXEL)
        return (pixels * scale * scale * rate).roundToLong()
    }

    /** The scaled size of [info] for [edge] (never larger than the image). */
    fun scaledSize(info: ImageInfo, edge: Int): Pair<Int, Int> {
        val scale = minOf(1.0, edge.toDouble() / max(info.width, info.height))
        return (info.width * scale).roundToInt().coerceAtLeast(1) to (info.height * scale).roundToInt().coerceAtLeast(1)
    }
}
