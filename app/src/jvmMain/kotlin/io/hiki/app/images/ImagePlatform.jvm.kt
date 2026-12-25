package io.hiki.app.images

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.awtTransferable
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.unit.Density
import io.hiki.core.files.ImageFormat
import io.hiki.core.files.SvgRootSize
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import io.hiki.app.resources.Res
import org.jetbrains.compose.resources.ExperimentalResourceApi
import org.jetbrains.compose.resources.decodeToSvgPainter
import org.jetbrains.skia.Data
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.FontMgr
import org.jetbrains.skia.Image
import org.jetbrains.skia.Typeface
import java.awt.FileDialog
import java.awt.Frame
import java.awt.Toolkit
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import javax.imageio.ImageIO

internal actual fun encodeImage(image: ImageBitmap, format: ImageFormat, quality: Int): ByteArray? = encodeWithSkia(image, format, quality)

internal actual suspend fun decodeSvg(bytes: ByteArray, density: Density): Painter? = try {
    withTextOutlines(bytes).decodeToSvgPainter(density)
} catch (failure: Throwable) {
    null
}

/** [bytes] sized in pixels ([SvgRootSize]) and with their `<text>` as glyph outlines, which Skia's SVG renderer can draw ([SvgTextOutlines]). */
private suspend fun withTextOutlines(bytes: ByteArray): ByteArray {
    val svg = try {
        bytes.decodeToString(throwOnInvalidSequence = true)
    } catch (failure: Exception) {
        return bytes
    }
    // Skia's SVG painter reads a root's `210mm` as 210 px: give it pixels (and the viewBox they imply) first.
    val sized = SvgRootSize.withPixelSize(svg)
    val outlined = if ("<text" !in sized && ":text" !in sized) sized else SvgTextOutlines(svgFallbackTypeface()).outline(sized)
    return if (outlined === svg) bytes else outlined.encodeToByteArray()
}

private var loadedFallbackTypeface: Typeface? = null

/** Inter (the PDF export's static Regular), for text whose fonts the SVG neither embeds nor names installed ones of. */
@OptIn(ExperimentalResourceApi::class)
private suspend fun svgFallbackTypeface(): Typeface? = loadedFallbackTypeface ?: try {
    FontMgr.default.makeFromData(Data.makeFromBytes(Res.readBytes("files/pdf/inter-400.ttf")))?.also { loadedFallbackTypeface = it }
} catch (failure: Exception) {
    null
}

/** Skia's encoders (shared with the web's copy of this function). */
internal fun encodeWithSkia(image: ImageBitmap, format: ImageFormat, quality: Int): ByteArray? {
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

@Composable
internal actual fun rememberImagePlatform(): ImagePlatform = remember { DesktopImagePlatform }

/** The desktop: AWT's file dialog and clipboard. */
private object DesktopImagePlatform : ImagePlatform {
    private val IMAGE_EXTENSIONS = setOf("png", "jpg", "jpeg", "gif", "webp", "avif", "bmp", "svg")

    override suspend fun pickImages(multiple: Boolean): List<ImageFile> {
        val files = withContext(Dispatchers.Main) {
            val dialog = FileDialog(null as Frame?, "Choose images", FileDialog.LOAD).apply {
                isMultipleMode = multiple
                setFilenameFilter { _, name -> name.substringAfterLast('.', "").lowercase() in IMAGE_EXTENSIONS }
                // Windows ignores the filename filter; the pattern narrows its list instead.
                file = "*.png;*.jpg;*.jpeg;*.gif;*.webp;*.avif;*.bmp;*.svg"
            }
            dialog.isVisible = true
            val chosen = dialog.files.toList()
            dialog.dispose()
            chosen
        }
        return withContext(Dispatchers.IO) { files.mapNotNull(::readFile) }
    }

    override suspend fun pickFiles(multiple: Boolean): List<ImageFile> {
        val files = withContext(Dispatchers.Main) {
            val dialog = FileDialog(null as Frame?, if (multiple) "Choose files" else "Choose a file", FileDialog.LOAD).apply { isMultipleMode = multiple }
            dialog.isVisible = true
            val chosen = dialog.files.toList()
            dialog.dispose()
            chosen
        }
        return withContext(Dispatchers.IO) { files.mapNotNull(::readFile) }
    }

    override fun clipboardImages(): List<ImageFile>? = try {
        filesOf(Toolkit.getDefaultToolkit().systemClipboard.getContents(null))
    } catch (failure: IllegalStateException) {
        null // The clipboard is busy (another application has it open).
    }

    override suspend fun copyPng(png: ByteArray): Boolean = withContext(Dispatchers.IO) {
        val picture = try {
            ImageIO.read(ByteArrayInputStream(png))
        } catch (failure: IOException) {
            null
        } ?: return@withContext false
        try {
            Toolkit.getDefaultToolkit().systemClipboard.setContents(PictureTransferable(picture), null)
            true
        } catch (failure: IllegalStateException) {
            false
        }
    }
}

private class PictureTransferable(private val picture: BufferedImage) : Transferable {
    override fun getTransferDataFlavors(): Array<DataFlavor> = arrayOf(DataFlavor.imageFlavor)

    override fun isDataFlavorSupported(flavor: DataFlavor): Boolean = flavor == DataFlavor.imageFlavor

    override fun getTransferData(flavor: DataFlavor): Any {
        if (flavor != DataFlavor.imageFlavor) throw UnsupportedFlavorException(flavor)
        return picture
    }
}

private fun readFile(file: File): ImageFile? = try {
    val size = file.length()
    if (size > ImageFile.MAX_READ_BYTES) ImageFile(file.name, ByteArray(0), size) else ImageFile(file.name, file.readBytes())
} catch (failure: IOException) {
    println("Hiki: could not read ${file.path}: $failure")
    null
}

/** Copied or dragged files, or a copied picture (as PNG); null when [contents] has neither. */
private fun filesOf(contents: Transferable?): List<ImageFile>? {
    contents ?: return null
    try {
        if (contents.isDataFlavorSupported(DataFlavor.javaFileListFlavor)) {
            val files = (contents.getTransferData(DataFlavor.javaFileListFlavor) as? List<*>)?.filterIsInstance<File>().orEmpty()
            return files.filter { it.isFile }.mapNotNull(::readFile).ifEmpty { null }
        }
        if (contents.isDataFlavorSupported(DataFlavor.imageFlavor)) {
            val picture = contents.getTransferData(DataFlavor.imageFlavor) as? java.awt.Image ?: return null
            val buffered = if (picture is BufferedImage) {
                picture
            } else {
                BufferedImage(picture.getWidth(null), picture.getHeight(null), BufferedImage.TYPE_INT_ARGB).also { target ->
                    val graphics = target.createGraphics()
                    graphics.drawImage(picture, 0, 0, null)
                    graphics.dispose()
                }
            }
            val output = ByteArrayOutputStream()
            if (!ImageIO.write(buffered, "png", output)) return null
            return listOf(ImageFile("pasted-image.png", output.toByteArray()))
        }
    } catch (failure: UnsupportedFlavorException) {
        return null
    } catch (failure: IOException) {
        return null
    }
    return null
}

internal actual fun installImageEventListeners(listener: ImageEventListener): () -> Unit = {}

@OptIn(ExperimentalComposeUiApi::class)
internal actual fun dragCarriesFiles(event: DragAndDropEvent): Boolean =
    runCatching { event.awtTransferable.isDataFlavorSupported(DataFlavor.javaFileListFlavor) }.getOrDefault(false)

@OptIn(ExperimentalComposeUiApi::class)
internal actual fun droppedFiles(event: DragAndDropEvent): List<ImageFile> = filesOf(runCatching { event.awtTransferable }.getOrNull()).orEmpty()

@OptIn(ExperimentalComposeUiApi::class)
internal actual fun dragPosition(event: DragAndDropEvent, density: Float): androidx.compose.ui.geometry.Offset? {
    val location = when (val native = event.nativeEvent) {
        is java.awt.dnd.DropTargetDragEvent -> native.location
        is java.awt.dnd.DropTargetDropEvent -> native.location
        else -> null
    } ?: return null
    return androidx.compose.ui.geometry.Offset(location.x * density, location.y * density)
}
