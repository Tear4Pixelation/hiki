package io.hiki.app.files

import androidx.compose.runtime.Stable
import io.hiki.app.editor.PageEditorState
import io.hiki.app.editor.PageEditorState.ImageInsertTarget
import io.hiki.app.images.ImageFile
import io.hiki.app.images.ImageInsertion
import io.hiki.app.images.ImagePlatform
import io.hiki.core.editing.Caret
import io.hiki.core.files.FileEntry
import io.hiki.core.files.FileId
import io.hiki.core.files.ImageCheck
import io.hiki.core.files.ImageFormat
import io.hiki.core.files.ImageRules
import io.hiki.core.markdown.FileLinkSyntax
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

/**
 * Whether [file] goes into a page as a picture: an image Hiki draws safely, or one over 10 MB that can be scaled down.
 * Everything else (an unsafe SVG, too many pixels, any other type) becomes a file chip.
 */
internal fun isPicture(file: ImageFile): Boolean = when (val check = ImageRules.check(ImageRules.normalized(file.bytes))) {
    is ImageCheck.Ok -> true
    is ImageCheck.TooLarge -> check.info?.let { it.format != ImageFormat.Svg } == true
    else -> false
}

/**
 * Puts pasted, dropped and picked files into pages (docs/ui-files.md "Adding"): pictures through [pictures] as image
 * blocks (null where the page takes none), everything else as chips.
 */
@Stable
internal class FileInsertion(
    private val controller: FilesController,
    private val pictures: ImageInsertion?,
    private val platform: ImagePlatform,
    private val scope: CoroutineScope,
) {
    /**
     * Files pasted into [editor], at its caret. [takesPictures]: false in a table cell and in an embed being edited,
     * where a picture is a chip too.
     */
    fun paste(files: List<ImageFile>, editor: PageEditorState, takesPictures: Boolean) {
        val (images, others) = split(files, takesPictures)
        val at = editor.caret
        scope.launch {
            // Chips first: a picture would take the place of an empty block the chips go into.
            insertChips(editor, others) { markdowns -> editor.insertFileChips(markdowns, at) }
            if (images.isNotEmpty()) pictures?.insert(images)
        }
    }

    /** Files dropped into [editor] before the block at [slot], or on the image placeholder [placeholder]. */
    fun drop(files: List<ImageFile>, editor: PageEditorState, slot: Int, placeholder: ImageInsertTarget.Replace?) {
        val (images, others) = split(files, takesPictures = true)
        scope.launch {
            var imageSlot = slot
            insertChips(editor, others) { markdowns ->
                editor.insertFileParagraph(markdowns, slot)
                imageSlot = slot + 1
            }
            if (images.isNotEmpty()) pictures?.insert(images, placeholder ?: ImageInsertTarget.AtSlot(imageSlot))
        }
    }

    /**
     * "Upload from this device…" or "Upload as “[name]”…" of the `/file` menu at [at]: the platform's picker, then chips.
     * Starts undispatched, inside the click or key press: the browser opens its file chooser only then.
     */
    fun pick(editor: PageEditorState, at: Caret, name: String?) {
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val picked = platform.pickFiles(multiple = name == null)
            insertChips(editor, picked, name, onChooseAnother = { pick(editor, at, name) }) { markdowns -> editor.insertFileChips(markdowns, at) }
        }
    }

    /** An existing file of the `/file` menu. */
    fun insert(editor: PageEditorState, at: Caret, entry: FileEntry) =
        editor.insertFileChips(listOf(FileLinkSyntax.write(FileId(entry.id), entry.name)), at)

    private fun split(files: List<ImageFile>, takesPictures: Boolean): Pair<List<ImageFile>, List<ImageFile>> =
        if (pictures == null || !takesPictures) emptyList<ImageFile>() to files else files.partition(::isPicture)

    private suspend fun insertChips(
        editor: PageEditorState,
        files: List<ImageFile>,
        name: String? = null,
        onChooseAnother: (() -> Unit)? = null,
        place: (List<String>) -> Unit,
    ) {
        if (files.isEmpty()) return
        val added = controller.add(files, editor.pageId, onChooseAnother) { file -> if (name == null) file.name else io.hiki.core.files.FileNames.uploadAs(name, file.name) }
        if (added.isNotEmpty()) place(added.map { FileLinkSyntax.write(it.fileId, it.name) })
    }
}
