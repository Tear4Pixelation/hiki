package io.hiki.app.files

import androidx.compose.ui.graphics.Color
import io.hiki.core.markdown.CodeHighlighting
import io.hiki.core.markdown.CodeToken
import io.hiki.core.markdown.CodeTokenKind
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The rows and colours of the text preview (docs/ui-files.md "The preview"). */
class FileTextTest {
    private fun rowsOf(text: FileText): List<String> = List(text.rowCount) { text.row(it, emptyList(), emptyMap()).text }

    @Test
    fun oneRowPerLineAndTheLastLineBreakIsNotALine() {
        assertEquals(listOf("one", "", "three"), rowsOf(FileText.of("one\n\nthree\n")))
        assertEquals(listOf("one", ""), rowsOf(FileText.of("one\n\n")))
        assertEquals(listOf(""), rowsOf(FileText.of("")))
        assertEquals(3, FileText.of("one\n\nthree\n").lineCount)
        assertEquals(listOf("    x"), rowsOf(FileText.of("\tx")))
    }

    @Test
    fun aVeryLongLineGoesOnInRowsWithoutANumberAndNeverSplitsAnEmoji() {
        val line = "a".repeat(FileText.MAX_ROW - 1) + "😀" + "b".repeat(10)
        val text = FileText.of("$line\nnext")
        assertEquals(2, text.lineCount)
        assertEquals(listOf(1, null, 2), List(text.rowCount) { text.numberOf(it) })
        assertEquals(line, rowsOf(text).take(2).joinToString(""))
        assertTrue(rowsOf(text)[1].startsWith("😀"))
    }

    @Test
    fun aRowIsColouredByTheTokensThatReachIntoIt() {
        val text = FileText.of("val a\n/* long\ncomment */ b")
        val comment = CodeToken(CodeTokenKind.Comment, 6, 24)
        val row = text.row(2, listOf(CodeToken(CodeTokenKind.Keyword, 0, 3), comment), mapOf(CodeTokenKind.Comment to Color.Green))
        assertEquals("comment */ b", row.text)
        assertEquals(0 to 10, row.spanStyles.single().let { it.start to it.end })
    }

    /** A repeated piece that leaves no state behind is coloured the same every time, so the whole is known. */
    private fun assertLongTextColoured(language: String, piece: String) = runBlocking {
        val once = assertNotNull(CodeHighlighting.tokens(language, piece))
        assertTrue(once.isNotEmpty())
        val count = CodeHighlighting.MAX_LENGTH * 5 / 2 / piece.length
        val expected = List(count) { index -> once.map { CodeToken(it.kind, it.start + index * piece.length, it.end + index * piece.length) } }.flatten()
        assertEquals(expected, FileText.highlight(piece.repeat(count), language))
    }

    @Test
    fun textsOverTheHighlightersLimitAreColouredInWindowsLikeInOne() {
        assertLongTextColoured("kotlin", "/* a comment\n over \"lines\" */\nfun main() {\n    val text = \"\"\"raw\n  /* no comment\n\"\"\"\n    println(\"x // y\") // end\n}\n")
        assertLongTextColoured("python", "def read(path):\n    \"\"\"Doc\n    # not a comment\n    \"\"\"\n    return 'a' # yes\n")
        assertLongTextColoured("json", "{ \"name\": \"Jura\",\n  \"points\": [1, 2.5, true] }\n")
        assertLongTextColoured("xml", "<!-- a\n b -->\n<trkpt lat=\"47.1\"\n  lon=\"6.7\">\n  <ele>800</ele>\n</trkpt>\n")
    }

    @Test
    fun longTextsWithoutASafePlaceToCutStayPlain() = runBlocking {
        assertNull(FileText.highlight("a { color: red; }\n".repeat(4_000), "css"))
        assertNull(FileText.highlight("{\"a\": 1}".repeat(8_000), "json"))
    }

    @Test
    fun aFileOfTwoMegabytesIsCutFast() {
        val source = "lat = 47.123; lon = 6.789 # point\n".repeat(60_000)
        val started = System.nanoTime()
        val text = FileText.of(source)
        val tokens = runBlocking { assertNotNull(FileText.highlight(text.text, "python")) }
        val millis = (System.nanoTime() - started) / 1_000_000
        println("MEASURE | 2 MB cut and coloured | $millis ms")
        assertEquals(60_000, text.lineCount)
        assertTrue(tokens.last().start > source.length - 40)
        assertTrue(millis < 10_000, "$millis ms")
    }
}
