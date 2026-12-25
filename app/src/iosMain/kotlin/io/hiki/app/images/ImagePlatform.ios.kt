package io.hiki.app.images

import androidx.compose.runtime.Composable
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.unit.Density
import io.hiki.app.toByteArray
import io.hiki.app.toNSData
import io.hiki.core.files.ImageFormat
import io.hiki.core.files.SvgRootSize
import org.jetbrains.compose.resources.decodeToSvgPainter
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import platform.UIKit.UIImagePNGRepresentation
import platform.UIKit.UIPasteboard

internal actual fun encodeImage(image: ImageBitmap, format: ImageFormat, quality: Int): ByteArray? {
    val skiaFormat = when (format) {
        ImageFormat.Png -> EncodedImageFormat.PNG
        ImageFormat.Jpeg -> EncodedImageFormat.JPEG
        ImageFormat.WebP -> EncodedImageFormat.WEBP
        else -> return null
    }
    return try {
        Image.makeFromBitmap(image.asSkiaBitmap()).encodeToData(skiaFormat, quality)?.bytes
    } catch (failure: Throwable) {
        null
    }
}

/** Skia's SVG renderer. TEMPORARY: it draws no `<text>` (docs/images.md §9.1); the desktop's outlines are JVM code. */
internal actual suspend fun decodeSvg(bytes: ByteArray, density: Density): Painter? = try {
    SvgRootSize.withPixelSize(bytes.decodeToString(throwOnInvalidSequence = true)).encodeToByteArray().decodeToSvgPainter(density)
} catch (failure: Throwable) {
    null
}

@Composable
internal actual fun rememberImagePlatform(): ImagePlatform = IosImagePlatform

private object IosImagePlatform : ImagePlatform {
    override suspend fun pickImages(multiple: Boolean): List<ImageFile> = IosPhotoPicker.pick(multiple)

    override suspend fun pickFiles(multiple: Boolean): List<ImageFile> = IosDocumentPicker.pick(multiple)

    override fun clipboardImages(): List<ImageFile>? {
        val pasteboard = UIPasteboard.generalPasteboard
        if (!pasteboard.hasImages) return null
        val png = pasteboard.image?.let(::UIImagePNGRepresentation)?.toByteArray() ?: return null
        return listOf(ImageFile("pasted-image.png", png))
    }

    override suspend fun copyPng(png: ByteArray): Boolean {
        UIPasteboard.generalPasteboard.setData(png.toNSData(), forPasteboardType = "public.png")
        return true
    }
}

internal actual fun installImageEventListeners(listener: ImageEventListener): () -> Unit = {}

internal actual fun dragCarriesFiles(event: DragAndDropEvent): Boolean = false

internal actual fun droppedFiles(event: DragAndDropEvent): List<ImageFile> = emptyList()

internal actual fun dragPosition(event: DragAndDropEvent, density: Float): Offset? = null
