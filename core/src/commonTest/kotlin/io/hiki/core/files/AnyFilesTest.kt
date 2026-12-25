package io.hiki.core.files

import io.hiki.core.markdown.FileLinkSyntax
import io.hiki.core.markdown.InlineParser
import io.hiki.core.markdown.InlineStyle
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Files of any type (docs/files.md): names, types, previews, search, rights and chip syntax. */
class AnyFilesTest {
    private val fileId = FileId("0123456789abcdef0123456789abcdef")

    @Test
    fun namesAreCleaned() {
        assertEquals("track.gpx", FileNames.clean("/home/someone/track.gpx"))
        assertEquals("track.gpx", FileNames.clean("C:\\Users\\track.gpx"))
        assertEquals("invoicefdp.exe", FileNames.clean("invoice\u202Efdp.exe"))
        assertEquals("a_b.txt", FileNames.clean(" a?b.txt \n"))
        assertNull(FileNames.clean(" .. "))
        assertNull(FileNames.clean("\u0000"))
        val long = FileNames.clean("😀".repeat(200) + ".pdf")!!
        assertTrue(long.length <= FileNames.MAX_LENGTH && long.endsWith("😀.pdf"))
    }

    @Test
    fun uploadAsAndRenameKeepTheEnding() {
        assertEquals("Hike summary.csv", FileNames.uploadAs("Hike summary", "x81.csv"))
        assertEquals("Hike.CSV", FileNames.uploadAs("Hike.CSV", "x81.csv"))
        assertEquals("v1.2.csv", FileNames.uploadAs("v1.2", "x81.csv"))
        assertEquals("x81.csv", FileNames.uploadAs("  ", "x81.csv"))
        assertEquals("New.csv", FileNames.renamed("New", "x81.csv"))
        assertEquals("New.txt", FileNames.renamed("New.txt", "x81.csv"))
        assertNull(FileNames.renamed(" ", "x81.csv"))
    }

    @Test
    fun longNamesAreShortenedInTheMiddle() {
        val shortened = FileNames.shortened("A very long name of a geological report.docx", 24)
        assertTrue(shortened.length <= 24 && shortened.endsWith("ort.docx"))
        assertEquals("short.txt", FileNames.shortened("short.txt", 24))
    }

    @Test
    fun namesSurviveTheHeader() {
        assertEquals("Höhe – 日本.csv", FileApi.decodeName(FileApi.encodeName("Höhe – 日本.csv")))
        assertNull(FileApi.decodeName("zz"))
        assertNull(FileApi.decodeName("ff"))
        assertNull(FileApi.decodeName(""))
    }

    @Test
    fun anyTypeIsAFileButOnlySafePicturesAreImages() {
        assertNull(assertIs<FileCheck.Ok>(FileRules.check(byteArrayOf(0, 1, 2))).image)
        assertNull(assertIs<FileCheck.Ok>(FileRules.check("<svg xmlns=\"http://www.w3.org/2000/svg\"><script/></svg>".encodeToByteArray())).image)
        assertEquals(FileCheck.Empty, FileRules.check(ByteArray(0)))
        assertIs<FileCheck.TooLarge>(FileRules.check(ByteArray(FileRules.MAX_UPLOAD_BYTES.toInt() + 1)))
        assertIs<FileCheck.Ok>(FileRules.check(ByteArray(FileRules.MAX_UPLOAD_BYTES.toInt())))
    }

    @Test
    fun sizesRead() {
        assertEquals(listOf("1 byte", "999 bytes", "340 KB", "999 KB", "1 MB", "1.4 MB", "20 MB"),
            listOf(1L, 999, 340_000, 999_499, 999_500, 1_400_000, 20_000_000).map(FileRules::sizeText))
    }

    @Test
    fun previewsAreTextOnly() {
        val code = assertIs<FilePreview.Text>(FilePreview.of("track.gpx", "\uFEFF<gpx>\r\n</gpx>".encodeToByteArray()))
        assertEquals("<gpx>\n</gpx>", code.text)
        assertEquals("xml", code.language)
        assertNull(assertIs<FilePreview.Text>(FilePreview.of("notes.txt", "a".encodeToByteArray())).language)
        assertEquals(FilePreview.None, FilePreview.of("tool.bin", byteArrayOf(0x7f, 0, 1)))
        assertEquals(FilePreview.None, FilePreview.of("latin.txt", byteArrayOf(0xE9.toByte(), 0x20)))
        val start = assertIs<FilePreview.Text>(FilePreview.of("log.txt", "one\ntwo\nthree".encodeToByteArray(), maxCharacters = 8))
        assertEquals("one\ntwo", start.text)
        assertTrue(start.endsEarly)
        assertFalse(FilePreview.mayHave("report.pdf", 100))
        assertFalse(FilePreview.mayHave("log.txt", FilePreview.MAX_BYTES + 1))
        assertTrue(FilePreview.mayHave("Makefile", 100) && FilePreview.mayHave("data.csv", 100))
        assertEquals(FileType.Archive, FileType.of("backup.tar.GZ"))
    }

    @Test
    fun searchPutsNamesFirst() {
        val names = listOf("Track Les Brenets.gpx", "backtrack.txt", "layer-measurements.csv", "report.pdf")
        fun match(query: String) = FileSearch.match(query, names, { it }, { listOf(FileType.of(it).label) })
        assertEquals(listOf("Track Les Brenets.gpx"), match("tra").good)
        assertEquals(listOf("backtrack.txt"), match("tra").weak)
        assertEquals(listOf("Track Les Brenets.gpx"), match("bren track").good)
        assertEquals(listOf("layer-measurements.csv"), match("spreadsheet").weak)
        assertTrue(match("spreadsheet").uploadFirst && match("nothing like it").uploadFirst)
        assertFalse(match("").uploadFirst)
        assertEquals(names, match(" ").good)
    }

    @Test
    fun rightsFollowThePages() {
        val stranger = FileUse(onPages = true, viewOnSomePage = false, editOnEveryPage = false, fullOnEveryPage = false, viewOnHome = false, isUploader = true, workspaceFull = false)
        assertFalse(FileAccess.maySee(stranger) || FileAccess.mayRename(stranger) || FileAccess.mayDelete(stranger))
        val editor = stranger.copy(viewOnSomePage = true, editOnEveryPage = true, isUploader = false)
        assertTrue(FileAccess.maySee(editor) && FileAccess.mayRename(editor))
        assertFalse(FileAccess.mayDelete(editor))
        assertTrue(FileAccess.mayDelete(editor.copy(fullOnEveryPage = true)))
        val leftover = stranger.copy(onPages = false)
        assertTrue(FileAccess.maySee(leftover) && FileAccess.mayDelete(leftover))
        val seenAtHome = leftover.copy(isUploader = false, viewOnHome = true)
        assertTrue(FileAccess.maySee(seenAtHome))
        assertFalse(FileAccess.mayDelete(seenAtHome) || FileAccess.mayRename(seenAtHome))
        assertTrue(FileAccess.mayDelete(seenAtHome.copy(workspaceFull = true)))
    }

    @Test
    fun chipsParse() {
        val markdown = FileLinkSyntax.write(fileId, "a [b].csv")
        val text = "See $markdown and **more**"
        val link = FileLinkSyntax.linksIn(text).single()
        assertEquals("a [b].csv", link.name)
        assertEquals(fileId, link.fileId)
        assertEquals(markdown, text.substring(link.raw.start, link.raw.end))
        assertContentEquals(listOf(InlineStyle.File, InlineStyle.Bold), InlineParser.parse(text).spans.map { it.style })
        assertEquals(setOf(fileId), FileReferences.idsIn(text))
        assertEquals("See ${FileLinkSyntax.write(fileId, "new.csv")} and **more**", FileLinkSyntax.refreshSnapshots(text) { "new.csv" })
        for (other in listOf("x ![cat](hiki:file/$fileId)", "[](hiki:file/$fileId)", "[a](hiki:file/${fileId}0)", "[a](hiki:file/abc)", "`$markdown`")) {
            assertTrue(FileLinkSyntax.linksIn(other).isEmpty(), other)
        }
    }
}
