package io.hiki.app.images

import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.provider.OpenableColumns
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Density
import io.hiki.app.accounts.AndroidImagePicker
import io.hiki.core.files.ImageFormat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException

internal actual fun encodeImage(image: ImageBitmap, format: ImageFormat, quality: Int): ByteArray? {
    val compressFormat = when (format) {
        ImageFormat.Png -> Bitmap.CompressFormat.PNG
        ImageFormat.Jpeg -> Bitmap.CompressFormat.JPEG
        ImageFormat.WebP -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Bitmap.CompressFormat.WEBP_LOSSY
        } else {
            @Suppress("DEPRECATION")
            Bitmap.CompressFormat.WEBP
        }
        else -> return null
    }
    return try {
        val output = ByteArrayOutputStream()
        if (image.asAndroidBitmap().compress(compressFormat, quality, output)) output.toByteArray() else null
    } catch (failure: Exception) {
        null
    }
}

/**
 * Android has no SVG renderer here (Compose's `decodeToSvgPainter` is Skia only, and AndroidSVG is not a dependency):
 * the block shows an "Open" card for an SVG instead (docs/images.md).
 */
internal actual suspend fun decodeSvg(bytes: ByteArray, density: Density): Painter? = null

@Composable
internal actual fun rememberImagePlatform(): ImagePlatform {
    val context = LocalContext.current.applicationContext
    return remember(context) { AndroidImagePlatform(context) }
}

/** Android: the system picker (one image at a time); pastes and drops of images aren't supported yet. */
private class AndroidImagePlatform(private val context: Context) : ImagePlatform {
    override suspend fun pickImages(multiple: Boolean): List<ImageFile> = pick("image/*", fallbackName = "image")

    override suspend fun pickFiles(multiple: Boolean): List<ImageFile> = pick("*/*", fallbackName = "File")

    private suspend fun pick(mimeType: String, fallbackName: String): List<ImageFile> {
        val uri = AndroidImagePicker.pick(mimeType) ?: return emptyList()
        return withContext(Dispatchers.IO) {
            try {
                val resolver = context.contentResolver
                val (name, size) = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) (cursor.getString(0) ?: fallbackName) to (if (cursor.isNull(1)) 0L else cursor.getLong(1)) else null
                } ?: (fallbackName to 0L)
                if (size > ImageFile.MAX_READ_BYTES) return@withContext listOf(ImageFile(name, ByteArray(0), size))
                val bytes = resolver.openInputStream(uri)?.use { input -> input.readBytes() } ?: return@withContext emptyList()
                listOf(ImageFile(name, bytes))
            } catch (failure: IOException) {
                println("Hiki: could not read the picked file: $failure")
                emptyList()
            } catch (failure: SecurityException) {
                println("Hiki: no permission for the picked file: $failure")
                emptyList()
            }
        }
    }

    override fun clipboardImages(): List<ImageFile>? = null

    override suspend fun copyPng(png: ByteArray): Boolean = false
}

internal actual fun installImageEventListeners(listener: ImageEventListener): () -> Unit = {}

internal actual fun dragCarriesFiles(event: DragAndDropEvent): Boolean = false

internal actual fun droppedFiles(event: DragAndDropEvent): List<ImageFile> = emptyList()

internal actual fun dragPosition(event: DragAndDropEvent, density: Float): androidx.compose.ui.geometry.Offset? = null
