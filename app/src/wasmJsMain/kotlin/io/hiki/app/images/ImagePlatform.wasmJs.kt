@file:OptIn(ExperimentalWasmJsInterop::class)

package io.hiki.app.images

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import io.hiki.core.files.ImageFormat
import io.hiki.core.files.SvgRootSize
import kotlinx.coroutines.suspendCancellableCoroutine
import org.jetbrains.compose.resources.decodeToSvgPainter
import org.jetbrains.skia.ColorAlphaType
import org.jetbrains.skia.ColorType
import org.jetbrains.skia.EncodedImageFormat
import org.jetbrains.skia.Image
import org.jetbrains.skia.ImageInfo
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import kotlin.math.sqrt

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

internal actual suspend fun decodeSvg(bytes: ByteArray, density: Density): Painter? {
    // Skia's SVG painter reads a root's `210mm` as 210 px: give it pixels (and the viewBox they imply) first.
    val sized = withPixelSize(bytes)
    val vector = try {
        sized.decodeToSvgPainter(density)
    } catch (failure: Throwable) {
        return null
    }
    if (!hasText(sized)) return vector
    // Skia's SVG renderer draws no <text> (no font manager, no @font-face; docs/images.md §9.1) and the web has no
    // installed fonts to outline it with: the browser's own SVG renderer draws such a drawing instead.
    val (width, height) = svgSize(vector, null)
    val scale = rasterScale(width, height)
    val rasterWidth = (width * scale).roundToInt().coerceAtLeast(1)
    val rasterHeight = (height * scale).roundToInt().coerceAtLeast(1)
    val pixels = suspendCancellableCoroutine<JsAny?> { continuation ->
        drawSvgInBrowser(jsBytesOf(sized), rasterWidth, rasterHeight) { drawn -> if (continuation.isActive) continuation.resume(drawn) }
    } ?: return vector
    val raster = try {
        Image.makeRaster(ImageInfo(rasterWidth, rasterHeight, ColorType.RGBA_8888, ColorAlphaType.UNPREMUL), bytesOf(pixels), rasterWidth * 4)
            .toComposeImageBitmap()
    } catch (failure: Throwable) {
        return vector
    }
    return BrowserSvgPainter(raster, vector.intrinsicSize)
}

/** [bytes] with the root sized in pixels ([SvgRootSize]); unchanged if not UTF-8 or nothing to rewrite. */
private fun withPixelSize(bytes: ByteArray): ByteArray {
    val svg = try {
        bytes.decodeToString(throwOnInvalidSequence = true)
    } catch (failure: Exception) {
        return bytes
    }
    val sized = SvgRootSize.withPixelSize(svg)
    return if (sized === svg) bytes else sized.encodeToByteArray()
}

/** Whether the SVG [bytes] have a `<text>` (or `<svg:text>`) element. */
private fun hasText(bytes: ByteArray): Boolean {
    val svg = bytes.decodeToString()
    return Regex("<(?:[A-Za-z_][\\w.-]*:)?text[\\s>/]").containsMatchIn(svg)
}

/**
 * How much larger than its own size a drawing is rasterised: twice, or more for a small one (so a block wider than the
 * drawing stays sharp), at most [MAX_RASTER_EDGE] on the long edge and [MAX_RASTER_PIXELS] in all.
 */
private fun rasterScale(width: Int, height: Int): Double {
    val longEdge = maxOf(width, height).toDouble()
    val wanted = maxOf(2.0, MIN_RASTER_EDGE / longEdge)
    val edgeLimit = MAX_RASTER_EDGE / longEdge
    val pixelLimit = sqrt(MAX_RASTER_PIXELS / (width.toDouble() * height))
    return minOf(wanted, edgeLimit, pixelLimit)
}

private const val MIN_RASTER_EDGE = 2048.0
private const val MAX_RASTER_EDGE = 4096.0
private const val MAX_RASTER_PIXELS = 8_000_000.0

/** A drawing the browser rasterised, shown at the vector drawing's [intrinsicSize] (so sizes stay as for any SVG). */
private class BrowserSvgPainter(private val raster: ImageBitmap, override val intrinsicSize: Size) : Painter() {
    override fun DrawScope.onDraw() {
        drawImage(
            raster,
            srcOffset = IntOffset.Zero,
            srcSize = IntSize(raster.width, raster.height),
            dstSize = IntSize(size.width.roundToInt().coerceAtLeast(1), size.height.roundToInt().coerceAtLeast(1)),
            filterQuality = FilterQuality.High,
        )
    }
}

/**
 * Draws the SVG [bytes] (a `Uint8Array`) with the browser's renderer (an `<img>` of a Blob: no scripts, nothing loaded
 * from elsewhere, `@font-face` data fonts honoured) into a [width] × [height] canvas and calls [onDone] with its RGBA
 * pixels (an `Int8Array`), or null when it can't. Drawn once more after a short wait: WebKit can draw an SVG image's
 * embedded fonts only from its second paint on.
 */
private fun drawSvgInBrowser(bytes: JsAny, width: Int, height: Int, onDone: (JsAny?) -> Unit): Unit = js(
    """{
        let url = null;
        const finish = (value) => { if (url) URL.revokeObjectURL(url); url = null; onDone(value); };
        try {
            url = URL.createObjectURL(new Blob([bytes], { type: 'image/svg+xml' }));
            const image = new Image();
            const draw = () => {
                const canvas = document.createElement('canvas');
                canvas.width = width;
                canvas.height = height;
                const context = canvas.getContext('2d');
                context.drawImage(image, 0, 0, width, height);
                return context.getImageData(0, 0, width, height).data;
            };
            image.onload = () => {
                try {
                    draw();
                    setTimeout(() => {
                        try {
                            const data = draw();
                            finish(new Int8Array(data.buffer, data.byteOffset, data.length));
                        } catch (error) {
                            finish(null);
                        }
                    }, 120);
                } catch (error) {
                    finish(null);
                }
            };
            image.onerror = () => finish(null);
            image.src = url;
        } catch (error) {
            finish(null);
        }
    }""",
)

@Composable
internal actual fun rememberImagePlatform(): ImagePlatform = remember { WebImagePlatform }

/** The web: the browser's file picker; pastes and drops arrive as DOM events ([installImageEventListeners]). */
private object WebImagePlatform : ImagePlatform {
    override suspend fun pickImages(multiple: Boolean): List<ImageFile> = suspendCancellableCoroutine { continuation ->
        openFilePicker(multiple, IMAGE_TYPES, MAX_READ) { picked ->
            if (continuation.isActive) continuation.resume(picked?.let(::imageFilesOf).orEmpty())
        }
    }

    override suspend fun pickFiles(multiple: Boolean): List<ImageFile> = suspendCancellableCoroutine { continuation ->
        openFilePicker(multiple, accept = "", MAX_READ) { picked ->
            if (continuation.isActive) continuation.resume(picked?.let(::imageFilesOf).orEmpty())
        }
    }

    // Pastes arrive as `paste` events with their files (installImageEventListeners).
    override fun clipboardImages(): List<ImageFile>? = null

    override suspend fun copyPng(png: ByteArray): Boolean = suspendCancellableCoroutine { continuation ->
        writeClipboardPng(jsBytesOf(png)) { written -> if (continuation.isActive) continuation.resume(written) }
    }
}

private const val IMAGE_TYPES =
    "image/png,image/jpeg,image/gif,image/webp,image/avif,image/bmp,image/svg+xml,.png,.jpg,.jpeg,.gif,.webp,.avif,.bmp,.svg"
private const val MAX_READ: Double = ImageFile.MAX_READ_BYTES.toDouble()

private fun imageFilesOf(list: JsAny): List<ImageFile> = (0 until arrayLength(list)).map { index ->
    val file = arrayItem(list, index)
    ImageFile(fileName(file), bytesOf(fileBytes(file)), fileSize(file).toLong())
}

/** [array] (an `Int8Array`) as a [ByteArray]: four bytes per call through an `Int32Array` view, the rest one by one. */
internal fun bytesOf(array: JsAny): ByteArray {
    val length = arrayLength(array)
    val bytes = ByteArray(length)
    val words = length / 4
    val view = int32View(array, words)
    for (word in 0 until words) {
        val value = intAt(view, word)
        val offset = word * 4
        bytes[offset] = value.toByte()
        bytes[offset + 1] = (value shr 8).toByte()
        bytes[offset + 2] = (value shr 16).toByte()
        bytes[offset + 3] = (value shr 24).toByte()
    }
    for (index in words * 4 until length) bytes[index] = byteAt(array, index)
    return bytes
}

/** [bytes] as a `Uint8Array`. */
private fun jsBytesOf(bytes: ByteArray): JsAny {
    val array = newBytes(bytes.size)
    val words = bytes.size / 4
    val view = int32View(array, words)
    for (word in 0 until words) {
        val offset = word * 4
        val value = (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
        setInt(view, word, value)
    }
    for (index in words * 4 until bytes.size) setByte(array, index, bytes[index].toInt() and 0xFF)
    return array
}

private fun arrayLength(array: JsAny): Int = js("array.length")

private fun arrayItem(array: JsAny, index: Int): JsAny = js("array[index]")

private fun fileName(file: JsAny): String = js("file.name")

private fun fileSize(file: JsAny): Double = js("file.size")

private fun fileBytes(file: JsAny): JsAny = js("file.bytes")

private fun byteAt(array: JsAny, index: Int): Byte = js("array[index]")

private fun intAt(view: JsAny, index: Int): Int = js("view[index]")

private fun newBytes(length: Int): JsAny = js("new Uint8Array(length)")

private fun int32View(array: JsAny, words: Int): JsAny = js("new Int32Array(array.buffer, array.byteOffset, words)")

private fun setInt(view: JsAny, index: Int, value: Int): Unit = js("(() => { view[index] = value; })()")

private fun setByte(array: JsAny, index: Int, value: Int): Unit = js("(() => { array[index] = value; })()")

/**
 * Opens the browser's file picker for the types [accept] ("": any) and calls [onPicked] with
 * `[{name, size, bytes: Int8Array}]` (no bytes over [maxRead]), or null when the user cancelled (the `cancel` event, where
 * the browser has it).
 */
private fun openFilePicker(multiple: Boolean, accept: String, maxRead: Double, onPicked: (JsAny?) -> Unit): Unit = js(
    """{
        const input = document.createElement('input');
        input.type = 'file';
        input.multiple = multiple;
        if (accept) input.accept = accept;
        let settled = false;
        const settle = (value) => { if (!settled) { settled = true; onPicked(value); } };
        input.addEventListener('cancel', () => settle(null));
        input.addEventListener('change', () => {
            const files = Array.from(input.files || []);
            if (!files.length) { settle(null); return; }
            Promise.all(files.map((file) => (file.size > maxRead ? Promise.resolve(new ArrayBuffer(0)) : file.arrayBuffer())
                .then((buffer) => ({ name: file.name, size: file.size, bytes: new Int8Array(buffer) }))))
                .then((list) => settle(list))
                .catch(() => settle(null));
        });
        input.click();
    }""",
)

private fun writeClipboardPng(bytes: JsAny, onDone: (Boolean) -> Unit): Unit = js(
    """{
        try {
            const item = new ClipboardItem({ 'image/png': new Blob([bytes], { type: 'image/png' }) });
            navigator.clipboard.write([item]).then(() => onDone(true)).catch(() => onDone(false));
        } catch (error) {
            onDone(false);
        }
    }""",
)

/**
 * Listens to the document's file pastes and drags (capture phase, before Compose's own handling): a paste with files
 * the editor accepts ([acceptsPaste]) goes to [onPaste] (the browser's own paste cancelled); a drag of files reports its position in device pixels (Compose's
 * window coordinates) to [onOver] (true: it can drop there, the cursor says copy), [onEnd] when it leaves or ends, and
 * the dropped files with their position to [onDrop]. Returns a function that removes the listeners.
 */
private fun listenToFiles(
    maxRead: Double,
    acceptsPaste: () -> Boolean,
    onPaste: (JsAny) -> Boolean,
    onOver: (Double, Double) -> Boolean,
    onEnd: () -> Unit,
    onDrop: (Double, Double, JsAny) -> Unit,
): JsAny = js(
    """(() => {
        const ratio = () => window.devicePixelRatio || 1;
        const read = (files) => Promise.all(files.map((file) => (file.size > maxRead ? Promise.resolve(new ArrayBuffer(0)) : file.arrayBuffer())
            .then((buffer) => ({ name: file.name, size: file.size, bytes: new Int8Array(buffer) }))));
        const hasFiles = (event) => !!event.dataTransfer && Array.from(event.dataTransfer.types || []).includes('Files');
        const paste = (event) => {
            const data = event.clipboardData;
            if (!data) return;
            let files = Array.from(data.files || []).filter((file) => file.size || file.type);
            if (!files.length) files = Array.from(data.items || []).filter((item) => item.kind === 'file').map((item) => item.getAsFile()).filter((file) => !!file);
            if (!files.length || !acceptsPaste()) return;
            event.preventDefault();
            event.stopImmediatePropagation();
            read(files).then((list) => onPaste(list)).catch(() => {});
        };
        const over = (event) => {
            if (!hasFiles(event)) return;
            event.preventDefault();
            const accepted = onOver(event.clientX * ratio(), event.clientY * ratio());
            event.dataTransfer.dropEffect = accepted ? 'copy' : 'none';
        };
        const leave = (event) => { if (!event.relatedTarget) onEnd(); };
        const drop = (event) => {
            if (!hasFiles(event)) return;
            event.preventDefault();
            event.stopImmediatePropagation();
            const x = event.clientX * ratio();
            const y = event.clientY * ratio();
            const files = Array.from(event.dataTransfer.files || []);
            onEnd();
            read(files).then((list) => onDrop(x, y, list)).catch(() => {});
        };
        document.addEventListener('paste', paste, true);
        window.addEventListener('dragover', over, true);
        window.addEventListener('dragleave', leave, true);
        window.addEventListener('drop', drop, true);
        return () => {
            document.removeEventListener('paste', paste, true);
            window.removeEventListener('dragover', over, true);
            window.removeEventListener('dragleave', leave, true);
            window.removeEventListener('drop', drop, true);
        };
    })()""",
)

private fun callRemover(remover: JsAny): Unit = js("remover()")

internal actual fun installImageEventListeners(listener: ImageEventListener): () -> Unit {
    val remover = listenToFiles(
        MAX_READ,
        acceptsPaste = { listener.acceptsPaste() },
        onPaste = { list -> listener.onPasteFiles(imageFilesOf(list)) },
        onOver = { x, y -> listener.onDragOver(x.toFloat(), y.toFloat()) },
        onEnd = { listener.onDragEnd() },
        onDrop = { x, y, list -> listener.onDrop(x.toFloat(), y.toFloat(), imageFilesOf(list)) },
    )
    return { callRemover(remover) }
}

internal actual fun dragCarriesFiles(event: DragAndDropEvent): Boolean = false

internal actual fun droppedFiles(event: DragAndDropEvent): List<ImageFile> = emptyList()

internal actual fun dragPosition(event: DragAndDropEvent, density: Float): androidx.compose.ui.geometry.Offset? = null
