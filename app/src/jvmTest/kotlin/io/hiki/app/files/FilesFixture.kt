package io.hiki.app.files

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.HikiEditorStore
import io.hiki.app.editor.PageEditing
import io.hiki.app.editor.PageEditor
import io.hiki.app.editor.PageEditorState
import io.hiki.app.export.FileSaver
import io.hiki.app.export.LocalFileSaver
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.sidebar.HistoryOutcome
import io.hiki.app.theme.HikiTheme
import io.hiki.app.ui.snackbar.HikiSnackbars
import io.hiki.core.files.FileEntry
import io.hiki.core.files.FileId
import io.hiki.core.files.FileIds
import io.hiki.core.files.FileInfo
import io.hiki.core.markdown.FileLinkSyntax
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.operations.UndoManager
import io.hiki.core.ordering.FractionalIndex
import io.hiki.storage.HikiStore
import io.hiki.storage.files.AddedFile
import io.hiki.storage.files.FileListing
import io.hiki.storage.files.FileResult
import io.hiki.storage.files.InMemoryPageFiles
import io.hiki.storage.files.InMemoryWorkspaceFiles
import io.hiki.storage.files.PageFiles
import io.hiki.storage.files.UploadState
import io.hiki.storage.files.WorkspaceFiles
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import java.time.LocalDate
import java.time.ZoneId

/** The stub's files, with what the server decides made settable: who may upload, being offline, names from elsewhere. */
internal class TestWorkspaceFiles(entries: List<FileEntry>, private val stub: InMemoryWorkspaceFiles = InMemoryWorkspaceFiles(entries)) : WorkspaceFiles by stub {
    var mayUpload = true
    var isOffline = false
    val refreshed = ArrayList<Pair<PageId, Set<FileId>>>()

    override val list = MutableStateFlow<FileListing?>(null)

    override suspend fun refresh(pageId: PageId, fileIds: Collection<FileId>) {
        refreshed += pageId to fileIds.toSet()
    }

    override suspend fun reload(): FileResult<FileListing> {
        if (isOffline) return FileResult.Offline
        val listing = FileListing(stub.list.value!!.files, mayUpload)
        list.value = listing
        return FileResult.Ok(listing)
    }

    override suspend fun add(pageId: PageId?, name: String, bytes: ByteArray): AddedFile = stub.add(pageId, name, bytes)

    override suspend fun rename(fileId: FileId, name: String) = stub.rename(fileId, name).also { reload() }

    override suspend fun keep(fileId: FileId) = stub.keep(fileId).also { reload() }

    override suspend fun delete(fileId: FileId) = stub.delete(fileId).also { reload() }

    fun put(fileId: FileId, bytes: ByteArray) = stub.put(fileId, bytes)

    /** What the server says of [fileId] from now on. */
    fun setInfo(fileId: FileId, change: (FileInfo) -> FileInfo) {
        stub.known.value = stub.known.value + (fileId to change(stub.known.value[fileId] ?: FileInfo(fileId.value)))
    }
}

internal class TestPageFiles(private val stub: InMemoryPageFiles = InMemoryPageFiles()) : PageFiles by stub {
    override val uploads = MutableStateFlow<Map<FileId, UploadState>>(emptyMap())
    var retries = 0
    val discarded = ArrayList<FileId>()

    override suspend fun retryUploads() {
        retries++
    }

    override suspend fun discard(fileId: FileId) {
        discarded += fileId
        uploads.value = uploads.value - fileId
    }
}

/** The mockup's files (Protiki/files/files.html) with their pages, a [FilesController] over them, and an editor. */
internal class FilesFixture : AutoCloseable {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val dataDirectory: File = Files.createTempDirectory("hiki-files-test").toFile()
    private var store: HikiStore? = null

    val juraPage = PageId.generate()
    val labPage = PageId.generate()
    val pageTitles = mapOf(juraPage to "Jura excursion", labPage to "Lab notes")

    val track = entry("jura-track.gpx", 1_400_000, day(12, 22), "u-marie", pages = listOf(juraPage, labPage), mine = false)
    val worksheet = entry("Worksheet electrolysis.pdf", 842_000, day(12, 21), "u-jan", pages = listOf(labPage))
    val script = entry("measure.py", 2_100, day(12, 20), "u-jan", pages = listOf(juraPage))
    val photo = entry("valley.jpg", 3_600_000, day(12, 18), "u-marie", pages = listOf(juraPage), mine = false)
    val oldTable = entry("results-old.xlsx", 58_000, day(11, 2), "u-jan", unusedSince = day(12, 3), warn = true)
    val archive = entry("Holiday homework 2026.zip", 12_800_000, day(10, 9), "u-jan", unusedSince = day(12, 10), warn = true, onFilesHome = true)
    val entries = listOf(track, worksheet, script, photo, oldTable, archive)

    val files = TestWorkspaceFiles(entries)
    val pageFiles = TestPageFiles()
    val messages = ArrayList<String>()
    val savedFiles = ArrayList<Pair<String, ByteArray>>()
    val openedPages = ArrayList<PageId>()
    val saver = FileSaver { name, _, bytes -> savedFiles.add(name to bytes) }

    val controller = FilesController(files, pageFiles, scope).apply {
        selfUserId = "u-jan"
        memberNames = io.hiki.app.images.MemberNames { userId -> if (userId == "u-marie") "Marie" else null }
        pageTitle = pageTitles::get
        workspaceName = "School"
        openPage = { openedPages += it }
        snackbars = object : HikiSnackbars {
            override suspend fun show(message: String, actionLabel: String?, duration: SnackbarDuration): Boolean {
                messages += message
                return false
            }

            override fun post(message: String, actionLabel: String?, onAction: () -> Unit) {
                messages += message
            }

            override fun runHistoryStep(step: suspend () -> HistoryOutcome) = Unit
        }
    }

    init {
        files.put(idOf(script), PYTHON.encodeToByteArray())
        files.put(idOf(track), "<gpx>\n  <name>Jura</name>\n</gpx>".encodeToByteArray())
        files.put(idOf(worksheet), byteArrayOf(0x25, 0x50, 0x44, 0x46, 0, 1))
    }

    fun idOf(entry: FileEntry) = FileId(entry.id)

    fun chip(entry: FileEntry): String = FileLinkSyntax.write(idOf(entry), entry.name)

    private fun entry(
        name: String,
        byteSize: Long,
        uploadedAt: Long,
        uploader: String,
        pages: List<PageId> = emptyList(),
        mine: Boolean = true,
        unusedSince: Long? = null,
        warn: Boolean = false,
        onFilesHome: Boolean = false,
    ) = FileEntry(
        id = FileIds.derive(FileIds.newNonce(), name.encodeToByteArray()).value, name = name, byteSize = byteSize, mimeType = "application/octet-stream",
        uploaderUserId = uploader, uploadedAt = uploadedAt, pageIds = pages.map { it.value }, homePageId = pages.firstOrNull()?.value,
        onFilesHome = onFilesHome, unusedSince = unusedSince, warn = warn, mayRename = mine, mayDelete = mine,
    )

    /** An editor on the page "Jura excursion" with [texts]. */
    fun openEditor(vararg texts: String): PageEditorState = runBlocking {
        val openedStore = openDesktopStore(dataDirectory).also { store = it }
        var position: FractionalIndex? = null
        val blocks = texts.map { text ->
            val next = FractionalIndex.between(position, null)
            position = next
            Change.BlockCreate(BlockId.generate(), juraPage, next, text)
        }
        openedStore.writer.submit(listOf(Change.PageCreate(juraPage, null, FractionalIndex.between(null, null), "Jura excursion")) + blocks)
        val editing = PageEditing(HikiEditorStore(openedStore), UndoManager(), scope, pageTitle = { "Jura excursion" })
        editing.files = controller
        editing.open(juraPage)
    }

    /** The page with [editor], and over it what the shell puts there: details, preview and dialogs. */
    @Composable
    fun Page(editor: PageEditorState, dark: Boolean = false) = Themed(dark) {
        PageEditor(
            editor = editor,
            pageTitle = pageTitles::get,
            onOpenPage = { openedPages += it },
            onHistoryShortcut = { false },
            contentPadding = PaddingValues(24.dp),
            linkablePages = emptyList(),
            storedTitle = "Jura excursion",
            modifier = Modifier.fillMaxSize(),
            header = {},
        )
    }

    @Composable
    fun Themed(dark: Boolean, content: @Composable () -> Unit) = HikiTheme(darkTheme = dark) {
        CompositionLocalProvider(LocalReducedMotion provides true, LocalFileSaver provides saver, LocalFiles provides controller) {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
                content()
                FileOverlays(controller)
            }
        }
    }

    override fun close() {
        scope.cancel()
        runBlocking { store?.let { runCatching { it.close() } } }
        dataDirectory.deleteRecursively()
    }

    companion object {
        val PYTHON = """
            |import csv
            |from statistics import mean
            |
            |# Voltage over time, one run per row
            |def read_runs(path):
            |    with open(path) as source:
            |        return [float(row["voltage"]) for row in csv.DictReader(source)]
            |
            |runs = read_runs("results.csv")
            |print(f"mean {mean(runs):.2f} V")
        """.trimMargin()

        fun day(month: Int, day: Int): Long = LocalDate.of(2026, month, day).atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    }
}
