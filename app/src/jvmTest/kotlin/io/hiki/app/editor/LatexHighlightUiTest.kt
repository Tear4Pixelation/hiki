package io.hiki.app.editor

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.dp
import io.hiki.app.code.HikiCodeFieldColors
import io.hiki.app.code.HikiCodeFieldDefaults
import io.hiki.app.code.styleBrackets
import io.hiki.app.theme.HikiTheme
import io.hiki.core.lang.SourceRange
import io.hiki.core.lang.Token
import io.hiki.core.lang.TokenKind
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.operations.UndoManager
import io.hiki.core.ordering.FractionalIndex
import io.hiki.storage.HikiStore
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * LaTeX source highlighting (docs/ui-math.md "Highlighting"): a math block's source and open inline math get the code
 * field's token colours, brackets coloured by depth; the code field colours its brackets the same way.
 */
@OptIn(ExperimentalTestApi::class)
class LatexHighlightUiTest {
    private val dataDirectory: File = File("build/test-tmp").apply { mkdirs() }.let { Files.createTempDirectory(it.toPath(), "hiki-latex-test").toFile() }
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var store: HikiStore? = null

    @AfterTest
    fun cleanUp() {
        sessionScope.cancel()
        runBlocking { store?.let { runCatching { it.close() } } }
        dataDirectory.deleteRecursively()
    }

    private fun openEditor(text: String): PageEditorState = runBlocking {
        val openedStore = openDesktopStore(dataDirectory).also { store = it }
        val pageId = PageId.generate()
        openedStore.writer.submit(
            listOf(
                Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Page"),
                Change.BlockCreate(BlockId.generate(), pageId, FractionalIndex.between(null, null), text),
            ),
        )
        PageEditing(HikiEditorStore(openedStore), UndoManager(), sessionScope, pageTitle = { "Page" }).open(pageId)
    }

    /** The editor with [text] active, caret at [caret]; returns the code field colours of the theme. */
    private fun ComposeUiTest.edit(text: String, caret: Int): HikiCodeFieldColors {
        val editor = openEditor(text)
        var colors: HikiCodeFieldColors? = null
        setContent {
            HikiTheme(darkTheme = false) {
                colors = HikiCodeFieldDefaults.colors()
                PageEditor(
                    editor = editor,
                    pageTitle = { "Page" },
                    onOpenPage = {},
                    onHistoryShortcut = { false },
                    contentPadding = PaddingValues(16.dp),
                    linkablePages = emptyList(),
                    storedTitle = "Page",
                    modifier = Modifier.size(700.dp, 600.dp),
                    header = { Text("Header") },
                )
            }
        }
        waitForIdle()
        onNodeWithText("Header").performClick()
        runOnIdle { editor.activate(editor.blocks.single().id, CaretPlacement.AtOffset(caret)) }
        waitForIdle()
        return assertNotNull(colors)
    }

    /** The text the focused field lays out, with its span styles. */
    private fun ComposeUiTest.shownText(): AnnotatedString {
        val layouts = mutableListOf<TextLayoutResult>()
        onNode(isFocused() and hasSetTextAction()).fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(layouts)
        return layouts.single().layoutInput.text
    }

    /** The colour the last coloured span covering all of [part] (its first appearance) gives it. */
    private fun AnnotatedString.colorOf(part: String): Color {
        val start = text.indexOf(part)
        check(start >= 0) { "\"$part\" not in \"$text\"" }
        return colorOfRange(start, start + part.length)
    }

    /** The colour of the character at [offset]. */
    private fun AnnotatedString.colorAt(offset: Int): Color = colorOfRange(offset, offset + 1)

    private fun AnnotatedString.colorOfRange(start: Int, end: Int): Color =
        spanStyles.lastOrNull { it.start <= start && it.end >= end && it.item.color != Color.Unspecified }?.item?.color ?: Color.Unspecified

    @Test
    fun aMathBlockSourceIsHighlighted() = runComposeUiTest {
        val latex = "\\begin{aligned} F &= m a \\\\ v_0 &= \\frac{s}{\\sqrt{2}} \\quad \\text{(Umformung)} \\end{aligned}"
        val text = "$$\n$latex\n$$"
        val colors = edit(text, caret = text.length - 3)
        val shown = shownText()
        assertEquals(latex, shown.text, "the fences stay hidden")
        assertEquals(colors.keyword, shown.colorOf("\\begin"))
        assertEquals(colors.keyword, shown.colorOf("\\frac"))
        assertEquals(colors.keyword, shown.colorOf("\\\\"))
        assertEquals(colors.type, shown.colorOf("aligned"))
        assertEquals(colors.operator, shown.colorOf("&"))
        assertEquals(colors.operator, shown.colorOf("_"))
        assertEquals(colors.number, shown.colorOf("0"))
        assertEquals(colors.number, shown.colorOf("2"))
        assertEquals(colors.string, shown.colorOf("(Umformung)"))
        // Brackets by depth: \frac's braces at 0, \sqrt's inside at 1.
        val sqrtArgument = latex.indexOf("{2}")
        assertEquals(colors.bracket(0), shown.colorAt(latex.indexOf("{s}")))
        assertEquals(colors.bracket(0), shown.colorAt(sqrtArgument - "{\\sqrt".length))
        assertEquals(colors.bracket(1), shown.colorAt(sqrtArgument))
        assertEquals(colors.bracket(1), shown.colorAt(sqrtArgument + 2))
        assertEquals(colors.bracket(0), shown.colorAt(sqrtArgument + 3))
        // Plain identifiers keep the text colour (no span colour).
        assertEquals(Color.Unspecified, shown.colorOf("F"))
    }

    @Test
    fun anUnmatchedBraceIsInError() = runComposeUiTest {
        val text = "$$\n\\frac{a\n$$"
        val colors = edit(text, caret = text.length - 3)
        assertEquals(colors.error, shownText().colorOf("{"))
    }

    @Test
    fun openInlineMathIsHighlighted() = runComposeUiTest {
        val text = "Kraft \$\\alpha^{2}\$ hier"
        val colors = edit(text, caret = text.indexOf("^"))
        val shown = shownText()
        assertEquals(text, shown.text, "the source shows while the caret is inside")
        assertEquals(colors.keyword, shown.colorOf("\\alpha"))
        assertEquals(colors.operator, shown.colorOf("^"))
        assertEquals(colors.bracket(0), shown.colorOf("{"))
        assertEquals(colors.number, shown.colorOf("2"))
        assertEquals(Color.Unspecified, shown.colorOf("Kraft"))
    }

    @Test
    fun codeFieldBracketsAreColouredByDepth() = runComposeUiTest {
        var colors: HikiCodeFieldColors? = null
        setContent { HikiTheme(darkTheme = false) { colors = HikiCodeFieldDefaults.colors() } }
        waitForIdle()
        val fieldColors = assertNotNull(colors)
        val source = "f({x)) }"
        val tokens = source.indices.filter { source[it] in "(){}" }.map { Token(SourceRange(it, it + 1), TokenKind.Punctuation) } +
            Token(SourceRange(0, 1), TokenKind.Function)
        val styled = mutableMapOf<Int, Color>()
        styleBrackets(source, tokens, fieldColors) { style, start, _ -> styled[start] = style.color }
        // The ) cannot close over the open {, so both ) are unmatched; the } closes the { (depth 1, inside the
        // never-closed ( at 1, which ends unmatched).
        assertEquals(
            mapOf(
                1 to fieldColors.error,
                2 to fieldColors.bracket(1),
                4 to fieldColors.error,
                5 to fieldColors.error,
                7 to fieldColors.bracket(1),
            ),
            styled,
        )
        assertEquals(listOf(fieldColors.bracket(0), fieldColors.bracket(1), fieldColors.bracket(2), fieldColors.bracket(0)), (0..3).map(fieldColors::bracket))
    }
}
