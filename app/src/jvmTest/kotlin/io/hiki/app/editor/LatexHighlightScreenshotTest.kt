package io.hiki.app.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.code.AppLanguage
import io.hiki.app.code.CodeTestSchema
import io.hiki.app.code.HikiCode
import io.hiki.app.theme.HikiTheme
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.operations.UndoManager
import io.hiki.core.ordering.FractionalIndex
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Review screenshots of LaTeX source highlighting (docs/ui-math.md "Highlighting"), light and dark, into
 * hiki/build/latex-highlight-screenshots/: a math block being edited, inline math with the caret inside, a ```latex
 * code block, and the Hiki code field's depth-coloured brackets underneath. Only checks that the images were written.
 */
@OptIn(ExperimentalTestApi::class)
class LatexHighlightScreenshotTest {
    private val outputDirectory = File("../build/latex-highlight-screenshots").apply { mkdirs() }

    private val texts = listOf(
        "Kraft \$F = \\frac{m}{(a+b)^{2}}\$ im Text, und \$\\sqrt{x\$ unvollständig.",
        "$$\n\\begin{aligned} F &= m a \\\\ v_0 &= \\frac{s}{t} \\quad \\text{(Umformung)} \\\\\n" +
            "E &= \\left( \\frac{1}{2} m \\left[ v^{2} \\right] \\right) % Energie\n\\end{aligned}\n$$",
        "```latex\n\\sum_{n=1}^{\\infty} \\frac{1}{n^{2}} = \\frac{\\pi^{2}}{6} % Basel\n\\left\\{ x \\in [0, 1) \\right\\}\n```",
    )

    private val formula = "pages.where(it.grade > avg(list(1, 2).map { it * (3 + 4) }))"

    private fun ComposeUiTest.save(name: String) {
        waitForIdle()
        val file = File(outputDirectory, "$name.png")
        ImageIO.write(onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage(), "png", file)
        assertTrue(file.length() > 0)
    }

    @Test
    fun light() = shots(dark = false)

    @Test
    fun dark() = shots(dark = true)

    private fun shots(dark: Boolean) = runComposeUiTest {
        val theme = if (dark) "dark" else "light"
        val dataDirectory = File("build/test-tmp").apply { mkdirs() }.let { Files.createTempDirectory(it.toPath(), "hiki-latex-shots").toFile() }
        val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val store = runBlocking { openDesktopStore(dataDirectory) }
        try {
            val editor = runBlocking {
                val pageId = PageId.generate()
                var previous: FractionalIndex? = null
                val blocks = texts.map { text ->
                    val position = FractionalIndex.between(previous, null).also { previous = it }
                    Change.BlockCreate(BlockId.generate(), pageId, position, text)
                }
                store.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "LaTeX")) + blocks)
                PageEditing(HikiEditorStore(store), UndoManager(), sessionScope, pageTitle = { "LaTeX" }).open(pageId)
            }
            setContent {
                HikiTheme(darkTheme = dark) {
                    Column(Modifier.size(820.dp, 700.dp).background(MaterialTheme.colorScheme.surface)) {
                        PageEditor(
                            editor = editor,
                            pageTitle = { "LaTeX" },
                            onOpenPage = {},
                            onHistoryShortcut = { false },
                            contentPadding = PaddingValues(24.dp),
                            linkablePages = emptyList(),
                            storedTitle = "LaTeX",
                            modifier = Modifier.size(820.dp, 620.dp),
                            header = {},
                        )
                        HikiCode(formula, AppLanguage, CodeTestSchema.context(), Modifier.padding(horizontal = 36.dp))
                    }
                }
            }
            // The math block being edited: its highlighted source with the preview below.
            runOnIdle { editor.activate(editor.blocks[1].id, CaretPlacement.AtOffset(texts[1].length - 3)) }
            save("latex-math-block-$theme")
            // Inline: the caret inside the first formula shows its highlighted source.
            runOnIdle { editor.activate(editor.blocks[0].id, CaretPlacement.AtOffset(texts[0].indexOf("^"))) }
            save("latex-inline-$theme")
        } finally {
            sessionScope.cancel()
            runBlocking { runCatching { store.close() } }
            dataDirectory.deleteRecursively()
        }
    }
}
