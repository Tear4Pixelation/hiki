package io.hiki.app.files

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.unit.IntRect
import io.hiki.app.images.ImageFile
import io.hiki.app.images.MemberNames
import io.hiki.app.settings.HikiDateTime
import io.hiki.app.ui.snackbar.HikiSnackbars
import io.hiki.core.files.FileCheck
import io.hiki.core.files.FileEntry
import io.hiki.core.files.FileId
import io.hiki.core.files.FileInfo
import io.hiki.core.files.FileNames
import io.hiki.core.files.FilePreview
import io.hiki.core.files.FileRules
import io.hiki.core.files.FileSearch
import io.hiki.core.files.FileStates
import io.hiki.core.files.FileMatches
import io.hiki.core.files.FileType
import io.hiki.core.model.PageId
import io.hiki.storage.files.AddedFile
import io.hiki.storage.files.FileListing
import io.hiki.storage.files.FileResult
import io.hiki.storage.files.PageFiles
import io.hiki.storage.files.UploadState
import io.hiki.storage.files.WorkspaceFiles
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The open workspace's files for everything that shows or adds them ([FilesController]); null: no files here. */
val LocalFiles = staticCompositionLocalOf<FilesController?> { null }

/** How a file stands for this person: uploaded, on its way, or not there. */
enum class FileState { Ready, Uploading, SomeoneUploading, Waiting, WorkspaceFull, NotUploaded, Deleted }

/** What a chip shows of a file: its current [name], its [type]'s icon, its [state] and [meta] (the size, or the state's word). */
data class FileChipView(val name: String, val type: FileType, val state: FileState, val meta: String)

/** The dialog open over the app (hosted by [FileOverlays]). */
internal sealed interface FileDialog {
    /** "File is too big"; [onChooseAnother] opens the platform's picker again. */
    data class TooBig(val name: String, val byteSize: Long, val onChooseAnother: (() -> Unit)?) : FileDialog
    data class Rename(val fileId: FileId, val name: String) : FileDialog
    data class Delete(val fileId: FileId, val name: String) : FileDialog
    data class Viewer(val fileId: FileId, val name: String, val pageId: PageId?) : FileDialog
}

/**
 * The open details popover: of [fileId], under [anchor] (window pixels). [pageId]: the page its chip is on, null on
 * Files. [onRemove]: "Remove from this page", null where the chip can't be edited. [chip]: which chip it belongs to.
 */
internal data class FileDetails(
    val fileId: FileId,
    val storedName: String,
    val pageId: PageId?,
    val anchor: IntRect,
    val chip: FileChipKey? = null,
    val onRemove: (() -> Unit)? = null,
)

/** One chip in a text: the block (or other place) and where it starts in its raw text. */
internal data class FileChipKey(val place: String, val sourceStart: Int)

/** A file added on Files that the server doesn't have yet. */
internal data class UnlistedUpload(val fileId: FileId, val name: String)

/** Whether the list of files is there. */
enum class FileListState { Loading, Ready, Offline, Failed }

/**
 * The files of the open workspace as the app shows them (docs/ui-files.md): [files] and the upload states of
 * [pageFiles] as snapshot state, the words for them, and the actions with their dialogs and snackbars. One per session
 * (`HikiSession.files`).
 */
@Stable
class FilesController(val files: WorkspaceFiles, private val pageFiles: PageFiles?, private val scope: CoroutineScope) {
    private var known: Map<FileId, FileInfo> by mutableStateOf(files.known.value)
    private var uploads: Map<FileId, UploadState> by mutableStateOf(pageFiles?.uploads?.value.orEmpty())

    /** Every file the person may see; null until it loaded once. */
    var listing: FileListing? by mutableStateOf(files.list.value)
        private set
    var listState: FileListState by mutableStateOf(if (listing != null) FileListState.Ready else FileListState.Loading)
        private set

    private val personNames = mutableStateMapOf<String, String>()

    /** Set by the shell: who the person is, the workspace's people, page titles, and where things open. */
    var selfUserId: String? by mutableStateOf(null)
    var memberNames: MemberNames by mutableStateOf(MemberNames { null })
    var pageTitle: (PageId) -> String? by mutableStateOf({ _: PageId -> null })
    var workspaceName: String by mutableStateOf("this workspace")
    var openPage: ((PageId) -> Unit)? by mutableStateOf(null)

    /** Opens Files searching for a text; null where there is no Files page (link sessions, tests). */
    var openFilesPage: ((query: String) -> Unit)? by mutableStateOf(null)
    var snackbars: HikiSnackbars? = null

    /** What the Files page searches and filters by. */
    internal val pageState = FilesPageState()

    /** Files uploaded on Files from here, until the list has them ([unlistedUploads]). */
    private var uploadedHere: List<UnlistedUpload> by mutableStateOf(emptyList())

    internal var dialog: FileDialog? by mutableStateOf(null)
    internal var details: FileDetails? by mutableStateOf(null)

    /** The chips on screen by who shows them (an editor, an embed), for [refreshShown]. */
    private val shownChips = HashMap<Any, Pair<PageId, Set<FileId>>>()

    init {
        scope.launch { files.known.collect { known = it } }
        scope.launch {
            files.list.collect { loaded ->
                listing = loaded
                if (loaded != null) {
                    listState = FileListState.Ready
                    loadPeople(loaded.files)
                }
            }
        }
        if (pageFiles != null) {
            scope.launch {
                pageFiles.uploads.collect { states ->
                    val finished = uploadedHere.any { it.fileId in uploads && it.fileId !in states }
                    uploads = states
                    if (finished) reloadNow()
                }
            }
        }
    }

    // ---- What is known ----

    fun entryOf(fileId: FileId): FileEntry? = listing?.files?.firstOrNull { it.id == fileId.value }

    fun stateOf(fileId: FileId): FileState {
        val info = known[fileId]
        if (info?.state == FileStates.DELETED) return FileState.Deleted
        return when (uploads[fileId]) {
            UploadState.Uploading -> FileState.Uploading
            UploadState.Waiting -> FileState.Waiting
            UploadState.WorkspaceFull -> FileState.WorkspaceFull
            UploadState.Failed -> FileState.NotUploaded
            null -> when (info?.state) {
                FileStates.PENDING -> FileState.SomeoneUploading
                FileStates.STALLED -> FileState.NotUploaded
                else -> FileState.Ready
            }
        }
    }

    /** Whether this device still has to upload the file (so it can try again). */
    fun isOwnUpload(fileId: FileId): Boolean = fileId in uploads

    /** The file's current name; [stored] (a chip's snapshot) while it isn't known. */
    fun nameOf(fileId: FileId, stored: String): String =
        currentNameOf(fileId) ?: stored.ifBlank { FileNames.FALLBACK }

    fun currentNameOf(fileId: FileId): String? =
        known[fileId]?.name?.ifEmpty { null } ?: entryOf(fileId)?.name?.ifEmpty { null }

    fun byteSizeOf(fileId: FileId): Long? = (known[fileId]?.byteSize ?: entryOf(fileId)?.byteSize)?.takeIf { it > 0 }

    /** The chip of [fileId] with the stored label [stored]. */
    fun chipOf(fileId: FileId, stored: String): FileChipView {
        val name = nameOf(fileId, stored)
        val state = stateOf(fileId)
        val meta = when (state) {
            FileState.Ready -> byteSizeOf(fileId)?.let(FileRules::sizeText).orEmpty()
            FileState.Uploading, FileState.SomeoneUploading -> "Uploading"
            FileState.Waiting -> "Waiting"
            FileState.WorkspaceFull -> "Workspace full"
            FileState.NotUploaded -> "Not uploaded"
            FileState.Deleted -> "Deleted"
        }
        return FileChipView(name, FileType.of(name), state, meta)
    }

    fun uploaderIdOf(fileId: FileId): String? = known[fileId]?.uploaderUserId ?: entryOf(fileId)?.uploaderUserId

    /** "You", a member's name, or null when it isn't known. */
    fun personOf(userId: String?): String? = when {
        userId == null -> null
        userId == selfUserId -> "You"
        else -> personNames[userId]
    }

    private suspend fun loadPeople(entries: List<FileEntry>) = entries.mapNotNull { it.uploaderUserId }.toSet().forEach { loadPerson(it) }

    internal suspend fun loadPerson(userId: String) {
        if (userId == selfUserId || userId in personNames) return
        memberNames.nameOf(userId)?.let { personNames[userId] = it }
    }

    /** The titles of the pages [entry] is on that this person can open. */
    fun pageTitlesOf(entry: FileEntry): List<Pair<PageId, String>> = entry.pageIds.mapNotNull { id ->
        val pageId = PageId(id)
        pageTitle(pageId)?.let { title -> pageId to title.ifBlank { "Untitled" } }
    }

    /** "Jura excursion", "Jura excursion and 2 more", "Not on any page". */
    fun usageText(entry: FileEntry): String {
        val titles = pageTitlesOf(entry).map { it.second }
        val more = entry.pageIds.size - titles.size + if (entry.onOtherPages) 1 else 0
        return when {
            titles.isEmpty() && more == 0 -> "Not on any page"
            titles.isEmpty() -> "On other pages"
            titles.size == 1 && more == 0 -> titles[0]
            // Pages the person can't open aren't counted for them (the server only says that there are some).
            titles.size == 1 -> "${titles[0]} and others"
            else -> "${titles[0]} and ${titles.size - 1} more"
        }
    }

    /** "22 Dec", with the year when it isn't this one. */
    fun dayText(epochMillis: Long): String = dayFormat(epochMillis)

    // ---- Loading ----

    /** [holder] shows the chips [fileIds] of page [pageId]: asks for the names and states of those it didn't show before. */
    fun showChips(holder: Any, pageId: PageId, fileIds: Set<FileId>) {
        val before = shownChips[holder]?.takeIf { it.first == pageId }?.second.orEmpty()
        if (fileIds.isEmpty()) shownChips.remove(holder) else shownChips[holder] = pageId to fileIds
        val added = fileIds - before
        if (added.isNotEmpty()) scope.launch { files.refresh(pageId, added) }
    }

    fun hideChips(holder: Any) {
        shownChips.remove(holder)
    }

    /** Names or states changed elsewhere (the server's "files changed" nudge): asks again for what is on screen. */
    fun refreshShown() {
        shownChips.values.forEach { (pageId, fileIds) -> scope.launch { files.refresh(pageId, fileIds) } }
        if (listing != null) reload()
    }

    /** Loads the list again (Files, the picker or a details popover opened). */
    fun reload() {
        scope.launch { reloadNow() }
    }

    internal suspend fun reloadNow() {
        if (listing == null) listState = FileListState.Loading
        listState = when (files.reload()) {
            is FileResult.Ok -> FileListState.Ready
            FileResult.Offline -> FileListState.Offline
            else -> FileListState.Failed
        }
    }

    // ---- Adding ----

    /**
     * Adds [picked] to [pageId] (null: to Files), each under [nameOf] its own name, and gives what was added. A file
     * over the limit opens "File is too big" ([onChooseAnother]), an empty one is said in a snackbar; the others go in.
     */
    internal suspend fun add(
        picked: List<ImageFile>,
        pageId: PageId?,
        onChooseAnother: (() -> Unit)? = null,
        nameOf: (ImageFile) -> String = { it.name },
    ): List<AddedFile> {
        val added = ArrayList<AddedFile>()
        for (file in picked) {
            val name = FileNames.clean(nameOf(file)) ?: FileNames.FALLBACK
            // A file far over the limit isn't read at all: only its size is known.
            val check = if (file.byteSize > FileRules.MAX_UPLOAD_BYTES) FileCheck.TooLarge(file.byteSize.toLong()) else FileRules.check(file.bytes)
            when (check) {
                is FileCheck.TooLarge -> dialog = FileDialog.TooBig(name, check.bytes, onChooseAnother)
                FileCheck.Empty -> say("“$name” is empty, so it wasn’t added.")
                is FileCheck.Ok -> added += files.add(pageId, name, file.bytes)
            }
        }
        return added
    }

    /** Uploads [picked] to Files. */
    internal fun uploadToFiles(picked: List<ImageFile>, onChooseAnother: (() -> Unit)? = null) {
        if (picked.isEmpty()) return
        scope.launch {
            val added = add(picked, pageId = null, onChooseAnother)
            if (added.isEmpty()) return@launch
            uploadedHere = added.map { UnlistedUpload(it.fileId, it.name) } + uploadedHere
            reloadNow()
        }
    }

    /** The files uploaded on Files from here that are still on their way: the list only has what the server has. */
    internal val unlistedUploads: List<UnlistedUpload>
        get() = uploadedHere.filter { upload -> upload.fileId in uploads && entryOf(upload.fileId) == null }

    /** "Remove" on an upload that didn't finish. */
    internal fun dropUpload(fileId: FileId) {
        uploadedHere = uploadedHere.filter { it.fileId != fileId }
        discard(fileId)
    }

    // ---- Actions ----

    fun retry() {
        scope.launch { pageFiles?.retryUploads() }
    }

    /** Drops an upload that didn't finish (its chip was removed). */
    fun discard(fileId: FileId) {
        scope.launch { pageFiles?.discard(fileId) }
    }

    fun rename(fileId: FileId, name: String) {
        scope.launch { sayFailure(files.rename(fileId, name)) }
    }

    fun keep(fileId: FileId, name: String) {
        scope.launch {
            val result = files.keep(fileId)
            if (result is FileResult.Ok) say("$name is kept. No reminder for ${FileRules.KEEP_DAYS} days.") else sayFailure(result)
        }
    }

    fun delete(fileId: FileId) {
        scope.launch {
            val result = files.delete(fileId)
            if (result is FileResult.Ok) say("File deleted") else sayFailure(result)
        }
    }

    /** Saves the file where the person chooses ([save]: the platform's file saver), under its current name. */
    fun download(fileId: FileId, name: String, pageId: PageId?, save: suspend (name: String, bytes: ByteArray) -> Boolean) {
        scope.launch {
            when (val result = files.bytes(pageId, fileId)) {
                is FileResult.Ok -> save(nameOf(fileId, name), result.value)
                FileResult.Offline -> say("You’re offline, and this file isn’t on this device.")
                else -> sayFailure(result)
            }
        }
    }

    /** The preview of a file, decoded off the UI thread; null when its bytes can't be had, [FilePreview.None]: no text. */
    internal suspend fun preview(fileId: FileId, name: String, pageId: PageId?, maxCharacters: Int = Int.MAX_VALUE): FilePreview? {
        val bytes = (files.bytes(pageId, fileId) as? FileResult.Ok)?.value ?: return null
        return withContext(Dispatchers.Default) { FilePreview.of(name, bytes, maxCharacters) }
    }

    internal fun say(message: String) {
        snackbars?.post(message, null)
    }

    private fun sayFailure(result: FileResult<*>) {
        when (result) {
            is FileResult.Ok -> Unit
            FileResult.Offline -> say("You’re offline. Try again when you’re back.")
            FileResult.NotAllowed -> say("You can’t change this file.")
            FileResult.NotFound -> say("This file isn’t available.")
            FileResult.Deleted -> say("This file was deleted.")
            is FileResult.Failed -> say("That didn’t work. Try again.")
        }
    }

    /** The picker's and Files' search (docs/files.md §7): by name, also in the type, the uploader and the page titles. */
    fun search(query: String, entries: List<FileEntry>): FileMatches<FileEntry> = FileSearch.match(
        query, entries, nameOf = { it.name },
        alsoIn = { entry -> listOfNotNull(FileType.of(entry.name).label, personOf(entry.uploaderUserId)) + pageTitlesOf(entry).map { it.second } },
    )
}

private fun dayFormat(epochMillis: Long): String {
    val times = io.hiki.app.reminders.ReminderTimes()
    val date = times.wallAt(epochMillis).date
    val thisYear = times.wallAt(kotlin.time.Clock.System.now().toEpochMilliseconds()).date.year
    return when (HikiDateTime.dateFormat) {
        io.hiki.app.settings.DateFormat.System, io.hiki.app.settings.DateFormat.Long, io.hiki.app.settings.DateFormat.Short ->
            "${date.day} ${io.hiki.app.reminders.ReminderTimes.month(date).take(3)}" + if (date.year == thisYear) "" else " ${date.year}"
        else -> HikiDateTime.date(date)
    }
}
