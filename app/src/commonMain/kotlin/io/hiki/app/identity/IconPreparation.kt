package io.hiki.app.identity

import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Matrix
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import io.hiki.app.accounts.IconCrop
import io.hiki.core.accounts.IconUploadFormat
import io.hiki.core.accounts.SourceImages

// Icons are decoded and scaled on the device (deploy.md D1): the server never decodes image files. The app checks the
// picked file's header first ([SourceImages.refusalOf]: size, type, pixel budget), decodes it with the platform's
// decoder (Skia on the desktop and the web, Android's own on Android; the same `decodeToImageBitmap` the preview uses),
// turns a JPEG upright by its EXIF orientation, and uploads the square's 256 × 256 pixels as `HIKIRGBA`.

/**
 * True where the platform decoder already applies a JPEG's EXIF orientation: Skia does (desktop, web), Android's
 * `BitmapFactory` doesn't.
 */
internal expect val decoderAppliesExifOrientation: Boolean

/**
 * The picked image decoded and turned upright (a JPEG's EXIF orientation, where the decoder didn't), or null when it
 * doesn't decode. Call only after [SourceImages.refusalOf] said yes: it keeps a decompression bomb from the decoder.
 */
internal fun decodePickedImage(bytes: ByteArray): ImageBitmap? {
    val decoded = decodeImage(bytes) ?: return null
    val orientation = SourceImages.orientationOf(bytes)
    if (orientation !in 2..8) return decoded
    val (storedWidth, storedHeight) = SourceImages.dimensionsOf(bytes) ?: return decoded
    val alreadyUpright = if (orientation >= 5 && storedWidth != storedHeight) {
        // A quarter turn swaps the sides: the decoded size tells whether the decoder turned it.
        decoded.width == storedHeight && decoded.height == storedWidth
    } else {
        decoderAppliesExifOrientation
    }
    return if (alreadyUpright) decoded else uprightImage(decoded, orientation)
}

/** [image] turned upright for EXIF [orientation] (2–8 mirror and/or rotate; anything else leaves it as it is). */
internal fun uprightImage(image: ImageBitmap, orientation: Int): ImageBitmap {
    if (orientation !in 2..8) return image
    val width = image.width.toFloat()
    val height = image.height.toFloat()
    val swaps = orientation >= 5
    val result = if (swaps) ImageBitmap(image.height, image.width) else ImageBitmap(image.width, image.height)
    // Where a stored pixel (x, y) lands upright: x' = scaleX·x + skewX·y + translateX, y' = skewY·x + scaleY·y + translateY.
    val (scaleX, skewX, translateX) = when (orientation) {
        2, 3 -> Triple(-1f, 0f, width)
        4 -> Triple(1f, 0f, 0f)
        5, 8 -> Triple(0f, 1f, 0f)
        else -> Triple(0f, -1f, height) // 6, 7
    }
    val (skewY, scaleY, translateY) = when (orientation) {
        2 -> Triple(0f, 1f, 0f)
        3, 4 -> Triple(0f, -1f, height)
        5, 6 -> Triple(1f, 0f, 0f)
        else -> Triple(-1f, 0f, width) // 7, 8
    }
    val transform = Matrix()
    transform.values[Matrix.ScaleX] = scaleX
    transform.values[Matrix.SkewX] = skewX
    transform.values[Matrix.TranslateX] = translateX
    transform.values[Matrix.SkewY] = skewY
    transform.values[Matrix.ScaleY] = scaleY
    transform.values[Matrix.TranslateY] = translateY
    val canvas = Canvas(result)
    canvas.concat(transform)
    canvas.drawImage(image, androidx.compose.ui.geometry.Offset.Zero, Paint())
    return result
}

/**
 * The upload for [crop] of [image] ([IconUploadFormat]): the square scaled to 256 × 256 (halved first while it is at
 * least twice as large, so a big photo is averaged, not sampled), its non-premultiplied pixels after the header.
 */
internal fun prepareIconUpload(image: ImageBitmap, crop: IconCrop): ByteArray {
    val size = IconUploadFormat.SIZE
    var source = image
    var left = crop.x
    var top = crop.y
    var side = crop.size
    while (side / 2 >= size) {
        val half = side / 2
        val step = ImageBitmap(half, half)
        Canvas(step).drawImageRect(source, IntOffset(left, top), IntSize(side, side), IntOffset.Zero, IntSize(half, half), Paint().apply { filterQuality = FilterQuality.Low })
        source = step
        left = 0
        top = 0
        side = half
    }
    val target = ImageBitmap(size, size)
    Canvas(target).drawImageRect(source, IntOffset(left, top), IntSize(side, side), IntOffset.Zero, IntSize(size, size), Paint().apply { filterQuality = FilterQuality.High })
    val argb = IntArray(size * size)
    target.readPixels(argb)
    return IconUploadFormat.encode(argb)
}
