package io.hiki.app.images

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.hiki.app.editor.PageEditorState
import io.hiki.app.editor.PageEditorState.ImageInsertTarget
import io.hiki.app.identity.fileSizeText
import io.hiki.core.files.ImageCheck
import io.hiki.core.files.ImageFormat
import io.hiki.core.files.ImageInfo
import io.hiki.core.files.ImageRules
import io.hiki.core.files.UnsafeKind
import io.hiki.core.markdown.ImageMarkdown
import io.hiki.core.markdown.ImageTarget
import io.hiki.core.model.BlockId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/** A dialog of the insertion flow (approved mockup "Over 10 MB"). Each one is answered through its [answer]. */
internal sealed interface ImageDialog {
    /**
     * "Scale the image down?": [options] by longest edge, [choice] the selected one; [batchCount] > 1 offers "Use for all
     * N images" ([useForAll]). Answered with the chosen edge, or null (Cancel).
     */
    class Downscale(
        val name: String,
        val byteSize: Long,
        val info: ImageInfo,
        val options: List<DownscaleOption>,
        choice: Int?,
        val batchCount: Int,
        val answer: CompletableDeferred<DownscaleAnswer?>,
    ) : ImageDialog {
        var choice: Int? by mutableStateOf(choice)
        var useForAll: Boolean by mutableStateOf(false)
    }

    /** An animated GIF over 10 MB: scaling it down keeps only its first frame. Answered true (go on) or false. */
    class AnimatedWarning(val name: String, val byteSize: Long, val answer: CompletableDeferred<Boolean>) : ImageDialog

    /** An SVG over 10 MB can't be scaled down. Answered when dismissed. */
    class SvgTooLarge(val name: String, val byteSize: Long, val answer: CompletableDeferred<Unit>) : ImageDialog
}

/** The downscale dialog's answer: the longest edge, and whether it goes for the batch's other large images too. */
internal data class DownscaleAnswer(val edge: Int, val forAll: Boolean)

/**
 * Inserting images into [editor] (docs/images-api.md §4 "Flow"): each file is checked; one over 10 MB goes through the
 * downscale dialog ([dialog]) and is checked again; the device makes the thumbnails, [PageImages.files] keeps the file
 * and queues its upload, and the blocks are written in one undo step. [notify] shows a snackbar message.
 */
@Stable
internal class ImageInsertion(
    private val editor: PageEditorState,
    private val images: PageImages,
    private val scope: CoroutineScope,
    private val notify: (String) -> Unit,
) {
    /** The open dialog of the flow, or null. */
    var dialog: ImageDialog? by mutableStateOf(null)
        private set

    /** Whether files are being prepared (the dialogs, thumbnails); a second insert waits its turn. */
    var busy: Boolean by mutableStateOf(false)
        private set

    /** Inserts [files] at [target] (images only; anything else is refused with a message). */
    fun insert(files: List<ImageFile>, target: ImageInsertTarget = editor.imageInsertTarget()) {
        if (files.isEmpty()) return
        scope.launch {
            busy = true
            try {
                val markdowns = prepareAll(files).map { prepared ->
                    images.files.insert(editor.pageId, prepared.bytes, prepared.info, prepared.variants).markdown
                }
                if (markdowns.isNotEmpty()) editor.insertImageBlocks(markdowns, target)
            } finally {
                busy = false
            }
        }
    }

    /**
     * Prepares and uploads [files] (the same checks and dialogs as [insert]) without placing them: their image blocks'
     * Markdown with each picture's size in px, for a caller that places them itself (a canvas, docs/canvas.md §2.2).
     */
    suspend fun upload(files: List<ImageFile>): List<Triple<String, Int, Int>> {
        if (files.isEmpty()) return emptyList()
        busy = true
        try {
            return prepareAll(files).map { prepared ->
                Triple(images.files.insert(editor.pageId, prepared.bytes, prepared.info, prepared.variants).markdown, prepared.info.width, prepared.info.height)
            }
        } finally {
            busy = false
        }
    }

    /** "Replace…" on image [blockId] with [file]: the block points at the new file; its alt text and height stay. */
    fun replace(blockId: BlockId, file: ImageFile) {
        scope.launch {
            busy = true
            try {
                val prepared = prepareAll(listOf(file)).firstOrNull() ?: return@launch
                val inserted = images.files.insert(editor.pageId, prepared.bytes, prepared.info, prepared.variants)
                val text = editor.blocks.firstOrNull { it.id == blockId }?.text ?: return@launch
                val replaced = ImageMarkdown.withTarget(text, ImageTarget.File(inserted.fileId)) ?: return@launch
                editor.replaceImage(blockId, replaced)
                editor.selectImage(blockId)
            } finally {
                busy = false
            }
        }
    }

    private class Prepared(val bytes: ByteArray, val info: ImageInfo, val variants: List<io.hiki.storage.files.ImageVariant>)

    private suspend fun prepareAll(files: List<ImageFile>): List<Prepared> {
        // An SVG's DOCTYPE is dropped first (Excalidraw, Illustrator and older Inkscape write one); what is checked is stored.
        val checks = files.map { picked -> ImageFile(picked.name, ImageRules.normalized(picked.bytes)) }.map { file -> file to images.files.check(file.bytes) }
        val largeCount = checks.count { (_, check) -> check is ImageCheck.TooLarge && check.info?.let { it.format != ImageFormat.Svg } == true }
        var edgeForAll: Int? = null
        val prepared = ArrayList<Prepared>()
        for ((file, check) in checks) {
            val (bytes, info) = when (check) {
                is ImageCheck.Ok -> file.bytes to check.info
                is ImageCheck.TooLarge -> {
                    val info = check.info
                    if (info == null) {
                        notify(tooLargeUnknown(file.name, check.bytes))
                        continue
                    }
                    val scaled = downscaled(file, check.bytes, info, largeCount, edgeForAll) { edgeForAll = it } ?: continue
                    when (val again = images.files.check(scaled)) {
                        is ImageCheck.Ok -> scaled to again.info
                        else -> {
                            notify("“${file.name}” is still over 10 MB. Try a smaller size")
                            continue
                        }
                    }
                }
                is ImageCheck.TooManyPixels -> {
                    notify("“${file.name}” has too many pixels (${check.info.width} × ${check.info.height}). Images can have up to 64 megapixels")
                    continue
                }
                is ImageCheck.UnsafeSvg -> {
                    notify(unsafeSvg(file.name, check))
                    continue
                }
                ImageCheck.Unsupported -> {
                    notify(notAnImage(file.name))
                    continue
                }
            }
            val variants = images.codec.makeVariants(bytes, info, ImageRules.variantWidthsFor(info))
            prepared += Prepared(bytes, info, variants)
        }
        return prepared
    }

    /** The downscale dialogs for one file over 10 MB; the scaled bytes, or null (cancelled, impossible). */
    private suspend fun downscaled(
        file: ImageFile,
        byteSize: Long,
        info: ImageInfo,
        batchCount: Int,
        edgeForAll: Int?,
        rememberForAll: (Int) -> Unit,
    ): ByteArray? {
        if (info.format == ImageFormat.Svg) {
            val answer = CompletableDeferred<Unit>()
            dialog = ImageDialog.SvgTooLarge(file.name, byteSize, answer)
            answer.await()
            dialog = null
            return null
        }
        if (info.animated) {
            val answer = CompletableDeferred<Boolean>()
            dialog = ImageDialog.AnimatedWarning(file.name, byteSize, answer)
            val goOn = answer.await()
            dialog = null
            if (!goOn) return null
        }
        val edge = edgeForAll ?: run {
            val options = ImageDownscale.options(info, byteSize)
            val answer = CompletableDeferred<DownscaleAnswer?>()
            dialog = ImageDialog.Downscale(file.name, byteSize, info, options, ImageDownscale.preferred(options), batchCount, answer)
            val chosen = answer.await()
            dialog = null
            chosen ?: return null
            if (chosen.forAll) rememberForAll(chosen.edge)
            chosen.edge
        }
        return images.codec.downscale(file.bytes, info, edge) ?: run {
            notify(unreadable(file.name))
            null
        }
    }

    companion object {
        /** "“x.pdf” isn't an image. Add PNG, JPEG, GIF, WebP or SVG files (that was a PDF)". */
        fun notAnImage(name: String): String {
            val extension = name.substringAfterLast('.', "").uppercase()
            // Named .svg but not recognised: say what is wrong with it rather than that it isn't an image.
            if (extension == "SVG") return "“$name” can't be read as an SVG: no <svg> element where it should start"
            val that = if (extension.isNotEmpty() && extension.length <= 5) " (that was a $extension)" else ""
            return "“$name” isn't an image. Add PNG, JPEG, GIF, WebP or SVG files$that"
        }

        fun unreadable(name: String): String = "Can't read “$name”. Add PNG, JPEG, GIF, WebP or SVG files"

        /** Over 10 MB and not recognised (so it can't be scaled down): says the size, not "isn't an image". */
        fun tooLargeUnknown(name: String, byteSize: Long): String =
            "“$name” is too large (${sizeText(byteSize)}). Images can be up to 10 MB"

        /** An SVG the safety check refused: what kind of part, and which one (shortened). */
        fun unsafeSvg(name: String, check: ImageCheck.UnsafeSvg): String {
            val detail = check.reason.let { if (it.length > 60) it.take(60) + "…" else it }
            val why = when (check.kind) {
                UnsafeKind.Active -> "the SVG has scripts or event handlers"
                UnsafeKind.External -> "the SVG loads content from outside the file"
                UnsafeKind.Markup -> "the SVG's markup can't be checked safely"
            }
            return "“$name” can't be added: $why ($detail)"
        }

        /** "18.4 MB" (decimal units, as the 10 MB limit). */
        fun sizeText(bytes: Long): String = fileSizeText(bytes)
    }
}
