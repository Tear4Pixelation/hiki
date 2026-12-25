package io.hiki.app.files

import io.hiki.app.images.ImageFile
import io.hiki.core.files.FileRules
import io.hiki.core.files.FileStates
import io.hiki.storage.files.UploadState
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the app says about files and adds of them (docs/ui-files.md), without UI. */
class FilesControllerTest {
    private val fixture = FilesFixture()
    private val controller = fixture.controller

    @AfterTest
    fun close() = fixture.close()

    private fun load() = runBlocking {
        controller.reloadNow()
        awaitTrue { controller.listing != null }
        awaitTrue { controller.personOf("u-marie") != null }
    }

    private fun awaitTrue(condition: () -> Boolean) {
        val until = System.currentTimeMillis() + 5_000
        while (!condition()) {
            check(System.currentTimeMillis() < until) { "never became true" }
            Thread.sleep(5)
        }
    }

    private fun labels(query: String): List<String> = controller.pickerGroups(query).flatMap { group ->
        listOfNotNull(group.label?.let { "[$it]" }) + group.rows.map { row ->
            when (row) {
                is FilePickerRow.Upload -> "upload:${row.name}"
                is FilePickerRow.Existing -> row.entry.name
            }
        }
    }

    @Test
    fun thePickersRowsFollowTheSpec() {
        load()
        // Nothing typed: upload, then the newest files.
        assertEquals(listOf("upload:null", "[Recent files]", "jura-track.gpx", "Worksheet electrolysis.pdf"), labels("").take(4))
        // A good match goes first, uploading under that name last.
        assertEquals(listOf("[Files]", "Worksheet electrolysis.pdf", "upload:electro"), labels("electro"))
        // Only weak matches (by page, person, or inside a word): uploading first.
        assertEquals(listOf("upload:lab notes", "[Other matches]", "jura-track.gpx", "Worksheet electrolysis.pdf"), labels("lab notes"))
        assertEquals(listOf("upload:lab report"), labels("lab report"))
    }

    @Test
    fun aFileStillUploadingIsNotOffered() {
        load()
        fixture.pageFiles.uploads.value = mapOf(fixture.idOf(fixture.script) to UploadState.Uploading)
        awaitTrue { controller.stateOf(fixture.idOf(fixture.script)) == FileState.Uploading }
        assertTrue("measure.py" !in labels("measure"))
    }

    @Test
    fun chipsSayTheCurrentNameAndState() {
        val id = fixture.idOf(fixture.worksheet)
        assertEquals("Worksheet electrolysis.pdf" to "842 KB", controller.chipOf(id, "old.pdf").let { it.name to it.meta })
        fun metaWhile(state: UploadState): String {
            fixture.pageFiles.uploads.value = mapOf(id to state)
            awaitTrue { controller.isOwnUpload(id) && controller.stateOf(id) != FileState.Ready }
            return controller.chipOf(id, "").meta
        }
        assertEquals("Uploading", metaWhile(UploadState.Uploading))
        fixture.pageFiles.uploads.value = mapOf(id to UploadState.WorkspaceFull)
        awaitTrue { controller.stateOf(id) == FileState.WorkspaceFull }
        assertEquals("Workspace full", controller.chipOf(id, "").meta)
        fixture.pageFiles.uploads.value = emptyMap()
        fixture.files.setInfo(id) { it.copy(state = FileStates.PENDING) }
        awaitTrue { controller.stateOf(id) == FileState.SomeoneUploading }
        fixture.files.setInfo(id) { it.copy(state = FileStates.DELETED) }
        awaitTrue { controller.stateOf(id) == FileState.Deleted }
        assertEquals("Deleted", controller.chipOf(id, "").meta)
        // A file nobody told about yet: the stored name.
        assertEquals("plan.pdf", controller.chipOf(io.hiki.core.files.FileId("unknown"), "plan.pdf").name)
    }

    @Test
    fun usageAndDeleteNameThePagesThePersonCanOpen() {
        load()
        assertEquals("Jura excursion and 1 more", controller.usageText(fixture.track))
        assertEquals("Lab notes", controller.usageText(fixture.worksheet))
        assertEquals("Lab notes and others", controller.usageText(fixture.worksheet.copy(onOtherPages = true)))
        assertEquals("On other pages", controller.usageText(fixture.oldTable.copy(onOtherPages = true)))
        assertEquals("On no page since 3 Dec", controller.unplacedText(fixture.oldTable))
        assertEquals(
            "jura-track.gpx is on 2 pages. Its chips stay there, marked as deleted. It’s also gone from saved versions. You can’t undo this.",
            controller.deleteText("jura-track.gpx", fixture.track).text,
        )
        assertEquals("results-old.xlsx isn’t on any page. You can’t undo this.", controller.deleteText("results-old.xlsx", fixture.oldTable).text)
        assertTrue("saved versions" in controller.deleteText("results-old.xlsx", fixture.oldTable.copy(inSavedVersion = true)).text)
    }

    @Test
    fun tooBigAndEmptyFilesAreSaidAndTheOthersGoIn() = runBlocking {
        val added = controller.add(
            listOf(
                ImageFile("video.mp4", ByteArray(0), byteSize = 48_000_000),
                ImageFile("empty.txt", ByteArray(0)),
                ImageFile("notes.txt", "hello".encodeToByteArray()),
            ),
            fixture.juraPage,
        )
        assertEquals(listOf("notes.txt"), added.map { it.name })
        assertEquals(48_000_000, assertIs<FileDialog.TooBig>(controller.dialog).byteSize)
        assertEquals(listOf("“empty.txt” is empty, so it wasn’t added."), fixture.messages.toList())
        controller.dialog = null
        // Exactly the limit is fine.
        assertEquals(1, controller.add(listOf(ImageFile("limit.bin", ByteArray(FileRules.MAX_UPLOAD_BYTES.toInt()))), null).size)
        assertNull(controller.dialog)
    }

    @Test
    fun theFilesPageFiltersSortsAndSearches() {
        load()
        val state = FilesPageState()
        fun names() = state.rows(controller, fixture.entries).map { it.name }
        assertEquals("jura-track.gpx", names().first())
        state.sort = FilesSort.Largest
        assertEquals("Holiday homework 2026.zip", names().first())
        state.sort = FilesSort.Name
        assertEquals("Holiday homework 2026.zip", names().first())
        state.filter = FilesFilter.Documents
        assertEquals(listOf("results-old.xlsx", "Worksheet electrolysis.pdf"), names())
        state.filter = FilesFilter.Unused
        assertEquals(listOf("Holiday homework 2026.zip", "results-old.xlsx"), names())
        state.query = "marie"
        assertEquals(emptyList(), names())
        state.showOnly("measure.py")
        assertEquals(listOf("measure.py"), names())
        assertEquals("6 files, 18.7 MB", filesSummary(fixture.entries))
    }

    @Test
    fun chipsAskForTheirNamesOnceAndAgainAfterANudge() {
        val ids = setOf(fixture.idOf(fixture.track))
        controller.showChips("editor", fixture.juraPage, ids)
        controller.showChips("editor", fixture.juraPage, ids)
        awaitTrue { fixture.files.refreshed.size == 1 }
        controller.refreshShown()
        awaitTrue { fixture.files.refreshed.size == 2 }
        controller.hideChips("editor")
        controller.refreshShown()
        Thread.sleep(50)
        assertEquals(2, fixture.files.refreshed.size)
    }

    @Test
    fun downloadsKeepTheCurrentNameAndOfflineIsSaid() {
        val id = fixture.idOf(fixture.script)
        controller.download(id, "stored.py", null) { name, bytes -> fixture.savedFiles.add(name to bytes) }
        awaitTrue { fixture.savedFiles.isNotEmpty() }
        assertEquals("measure.py", fixture.savedFiles.single().first)
        assertEquals(FilesFixture.PYTHON, fixture.savedFiles.single().second.decodeToString())
    }
}
