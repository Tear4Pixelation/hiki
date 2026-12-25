package io.hiki.storage.files

import io.hiki.core.files.FileEntry
import io.hiki.core.files.FileErrors
import io.hiki.core.files.FileId
import io.hiki.core.files.FileIds
import io.hiki.core.files.FileInfo
import io.hiki.core.files.FileNames
import io.hiki.core.files.FileStates
import io.hiki.core.model.PageId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/** A [WorkspaceFiles] in memory (docs/files.md §8), for previews and tests of the UI. */
class InMemoryWorkspaceFiles(entries: List<FileEntry> = emptyList(), private val now: () -> Long = { 0 }) : WorkspaceFiles {
    private val contents = MutableStateFlow<Map<FileId, ByteArray>>(emptyMap())
    override val known = MutableStateFlow(entries.associate { FileId(it.id) to infoOf(it) })
    private val listing = MutableStateFlow<FileListing?>(FileListing(entries, mayUpload = true))
    override val list: StateFlow<FileListing?> get() = listing

    /** Gives a listed file its bytes. */
    fun put(fileId: FileId, bytes: ByteArray) = contents.update { it + (fileId to bytes) }

    override suspend fun add(pageId: PageId?, name: String, bytes: ByteArray): AddedFile {
        val fileId = FileIds.derive(FileIds.newNonce(), bytes)
        val cleanName = FileNames.clean(name) ?: FileNames.FALLBACK
        val entry = FileEntry(
            id = fileId.value, name = cleanName, byteSize = bytes.size.toLong(), mimeType = "application/octet-stream", uploadedAt = now(),
            pageIds = listOfNotNull(pageId?.value), homePageId = pageId?.value, onFilesHome = pageId == null, mayRename = true, mayDelete = true,
        )
        put(fileId, bytes)
        known.update { it + (fileId to infoOf(entry)) }
        listing.update { it?.copy(files = listOf(entry) + it.files) }
        return AddedFile(fileId, cleanName)
    }

    override suspend fun refresh(pageId: PageId, fileIds: Collection<FileId>) = Unit

    override suspend fun reload(): FileResult<FileListing> = listing.value?.let { FileResult.Ok(it) } ?: FileResult.Offline

    override suspend fun bytes(pageId: PageId?, fileId: FileId): FileResult<ByteArray> =
        contents.value[fileId]?.let { FileResult.Ok(it) } ?: FileResult.NotFound

    override suspend fun rename(fileId: FileId, name: String): FileResult<FileEntry> {
        val cleanName = FileNames.clean(name) ?: return FileResult.Failed(FileErrors.FILE_NAME_INVALID)
        return change(fileId) { it.copy(name = cleanName) }
    }

    override suspend fun keep(fileId: FileId): FileResult<FileEntry> = change(fileId) { it.copy(warn = false) }

    override suspend fun delete(fileId: FileId): FileResult<Unit> {
        contents.update { it - fileId }
        known.update { infos -> infos[fileId]?.let { infos + (fileId to it.copy(state = FileStates.DELETED)) } ?: infos }
        listing.update { current -> current?.copy(files = current.files.filterNot { it.id == fileId.value }) }
        return FileResult.Ok(Unit)
    }

    private fun change(fileId: FileId, edit: (FileEntry) -> FileEntry): FileResult<FileEntry> {
        val changed = listing.value?.files?.firstOrNull { it.id == fileId.value }?.let(edit) ?: return FileResult.NotFound
        listing.update { current -> current?.copy(files = current.files.map { if (it.id == changed.id) changed else it }) }
        known.update { it + (fileId to infoOf(changed)) }
        return FileResult.Ok(changed)
    }

    private fun infoOf(entry: FileEntry) =
        FileInfo(entry.id, FileStates.READY, entry.mimeType, byteSize = entry.byteSize, uploaderUserId = entry.uploaderUserId, name = entry.name)
}
