package io.hiki.app.images

import androidx.compose.runtime.Composable
import androidx.compose.ui.draganddrop.DragAndDropEvent

/**
 * A picked, pasted or dropped file: its name and all its bytes. A file over [MAX_READ_BYTES] isn't read: [byteSize] says
 * how large it is, [bytes] is empty.
 */
internal class ImageFile(val name: String, val bytes: ByteArray, val byteSize: Long = bytes.size.toLong()) {
    companion object {
        /** Far over what can be uploaded (`FileRules`, `ImageRules`) or scaled down: such a file is only refused, never loaded. */
        const val MAX_READ_BYTES: Long = 100_000_000
    }
}

/** Whether [file] is an image Hiki knows (by its header, or an SVG by its name): a paste of other files stays text. */
internal fun looksLikeImage(file: ImageFile): Boolean =
    io.hiki.core.files.ImageSniffer.sniff(file.bytes) != null || file.name.lowercase().endsWith(".svg")

/** What the image block needs from the platform (desktop, web, Android). */
internal interface ImagePlatform {
    /** The platform's file picker for images ([multiple]: several at once where it can); empty when cancelled. */
    suspend fun pickImages(multiple: Boolean): List<ImageFile>

    /**
     * The platform's file picker for files of any type (docs/ui-files.md). Called undispatched from a click: the browser
     * opens its picker only then.
     */
    suspend fun pickFiles(multiple: Boolean): List<ImageFile>

    /**
     * The image files on the clipboard right now, read synchronously for Ctrl+V (the desktop's AWT clipboard: copied
     * files, or a copied picture as PNG); null when there are none or the platform delivers pastes as events (the web).
     */
    fun clipboardImages(): List<ImageFile>?

    /** Puts [png] on the clipboard as a picture; false where the platform can't (Android). */
    suspend fun copyPng(png: ByteArray): Boolean
}

/** The platform's [ImagePlatform] for this composition. */
@Composable
internal expect fun rememberImagePlatform(): ImagePlatform

/**
 * The browser delivers pasted and dropped files as DOM events, outside Compose; [installImageEventListeners] forwards
 * them here. Positions are in the window's pixels (Compose's window coordinates).
 */
internal interface ImageEventListener {
    /** Whether a paste of files now goes to the editor (asked before the files are read; the browser's paste is then cancelled). */
    fun acceptsPaste(): Boolean

    /** Files pasted (Ctrl+V) after [acceptsPaste] said yes; true when the editor took them. */
    fun onPasteFiles(files: List<ImageFile>): Boolean

    /** Files dragged over the window at ([windowX], [windowY]); true when they could drop there. */
    fun onDragOver(windowX: Float, windowY: Float): Boolean

    /** The drag left the window or ended. */
    fun onDragEnd()

    /** Files dropped at ([windowX], [windowY]). */
    fun onDrop(windowX: Float, windowY: Float, files: List<ImageFile>)
}

/** Web: listens to the document's `paste`, `dragover` and `drop` of files; elsewhere nothing. Returns the remover. */
internal expect fun installImageEventListeners(listener: ImageEventListener): () -> Unit

/** Whether a Compose drag carries files (the desktop's AWT drag; false where drops arrive as DOM events or not at all). */
internal expect fun dragCarriesFiles(event: DragAndDropEvent): Boolean

/** The files of a Compose drop (desktop); empty elsewhere. */
internal expect fun droppedFiles(event: DragAndDropEvent): List<ImageFile>

/** Where a Compose drag is, in window pixels ([density]: the window's scale); null where it isn't known. */
internal expect fun dragPosition(event: DragAndDropEvent, density: Float): androidx.compose.ui.geometry.Offset?
