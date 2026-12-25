package io.hiki.storage.files

import io.hiki.core.files.FileEntry
import io.hiki.core.files.FileId
import io.hiki.core.files.FileInfo
import io.hiki.core.model.PageId
import kotlinx.coroutines.flow.StateFlow

/**
 * **The app-facing seam for files of any type** (docs/files.md §8): one per open workspace, next to its [PageFiles]
 * (which keeps drawing pictures). Implemented by [ClientFiles]; [InMemoryWorkspaceFiles] stands in for it in previews
 * and tests of the UI.
 *
 * Uploads work offline and show up in [PageFiles.uploads] like pictures; everything else needs the server and says
 * [FileResult.Offline] without it.
 */
interface WorkspaceFiles {
    /**
     * Keeps [bytes] (checked with `FileRules.check`: Ok) under [name] and queues the upload. [pageId]: the page it goes
     * into, its home; null: uploaded on Files. The caller writes the chip with `FileLinkSyntax.write(fileId, name)`.
     */
    suspend fun add(pageId: PageId?, name: String, bytes: ByteArray): AddedFile

    /** What is known of the files seen so far, by id: names, sizes and states for the chips. Kept on the device. */
    val known: StateFlow<Map<FileId, FileInfo>>

    /** Asks for the current [FileInfo] of [fileIds] on [pageId] (a page was opened, a chip appeared, a nudge came). */
    suspend fun refresh(pageId: PageId, fileIds: Collection<FileId>)

    /** Every file the person may see, newest first, from memory; null until [reload] succeeded once. */
    val list: StateFlow<FileListing?>

    /** Loads [list] again (Files opened, the picker opened, after a nudge). */
    suspend fun reload(): FileResult<FileListing>

    /** The file's bytes, from the device or the server. [pageId]: the page it is opened from; null: from Files. */
    suspend fun bytes(pageId: PageId?, fileId: FileId): FileResult<ByteArray>

    suspend fun rename(fileId: FileId, name: String): FileResult<FileEntry>

    /** Silences the unused warning for everyone for `FileRules.KEEP_DAYS`. */
    suspend fun keep(fileId: FileId): FileResult<FileEntry>

    /** Deletes the file for everyone; a file whose upload hasn't finished is just dropped. */
    suspend fun delete(fileId: FileId): FileResult<Unit>
}

data class AddedFile(val fileId: FileId, val name: String)

/** [WorkspaceFiles.list]. [mayUpload]: the person may upload on Files. */
data class FileListing(val files: List<FileEntry>, val mayUpload: Boolean)

sealed interface FileResult<out Value> {
    data class Ok<Value>(val value: Value) : FileResult<Value>

    /** The server can't be reached (and the device has no copy). */
    data object Offline : FileResult<Nothing>

    /** Seen, but not allowed. */
    data object NotAllowed : FileResult<Nothing>

    /** Hidden, unknown or not uploaded yet. */
    data object NotFound : FileResult<Nothing>

    data object Deleted : FileResult<Nothing>

    /** The server refused it: a blank name, or an error the UI has no words for. */
    data class Failed(val code: String) : FileResult<Nothing>
}
