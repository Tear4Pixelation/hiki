package io.hiki.app.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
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
 * Screenshots of LaTeX math for visual review (light and dark) into build/editor-screenshots/: inline math and math
 * blocks inactive, an active math block with its preview, invalid LaTeX. Only checks that the images were written.
 */
@OptIn(ExperimentalTestApi::class)
class MathScreenshotTest {
    private val outputDirectory = File("build/editor-screenshots").apply { mkdirs() }

    private val texts = listOf(
        "Euler: \$e^{i\\pi} + 1 = 0\$, and a fraction \$\\frac{a+b}{c}\$ in a line of text that wraps to show the line heights.",
        "$$\n\\int_0^\\infty e^{-x^2}\\,dx = \\frac{\\sqrt{\\pi}}{2}\n$$",
        "Broken inline \$\\frac{a\$ math.",
        "$$\n\\sum_{n=1}^{\\infty} \\frac{1}{n^2} = \\frac{\\pi^2}{6}\n$$",
        "$$\n\\frac{1}{\n$$",
        // A space typed before the closer (offset 12): kept while the caret is there, with the tertiary dot.
        "Typing \$x^2 \$ with a trailing space.",
        "Typing *foo * with a trailing space.",
    )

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
        val dataDirectory = Files.createTempDirectory("hiki-math-shots").toFile()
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
                store.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Math")) + blocks)
                PageEditing(HikiEditorStore(store), UndoManager(), sessionScope, pageTitle = { "Math" }).open(pageId)
            }
            setContent {
                HikiTheme(darkTheme = dark) {
                    Box(Modifier.size(820.dp, 860.dp).background(MaterialTheme.colorScheme.surface)) {
                        PageEditor(
                            editor = editor,
                            pageTitle = { "Math" },
                            onOpenPage = {},
                            onHistoryShortcut = { false },
                            contentPadding = PaddingValues(24.dp),
                            linkablePages = emptyList(),
                            storedTitle = "Math",
                            modifier = Modifier.size(820.dp, 860.dp),
                            header = {},
                        )
                    }
                }
            }
            save("math-inactive-$theme")
            // The math block active: its source box with the preview below.
            runOnIdle { editor.activate(editor.blocks[1].id, CaretPlacement.AtOffset(5)) }
            save("math-block-active-$theme")
            // Invalid, active: the error line under the source box.
            runOnIdle { editor.activate(editor.blocks[4].id, CaretPlacement.AtOffset(4)) }
            save("math-block-invalid-active-$theme")
            // Inline: the caret inside the first formula shows its source and the preview bubble.
            runOnIdle { editor.activate(editor.blocks[0].id, CaretPlacement.AtOffset(12)) }
            save("math-inline-editing-$theme")
            // The caret outside: the formulas stay rendered in the active block.
            runOnIdle { editor.activate(editor.blocks[0].id, CaretPlacement.AtOffset(3)) }
            save("math-inline-active-$theme")
            // Roadmap "Math Trailing Space Handling while Typing": `$x^2 |$` keeps source + preview, like `*foo |*`.
            runOnIdle { editor.activate(editor.blocks[5].id, CaretPlacement.AtOffset(12)) }
            save("math-trailing-space-$theme")
            runOnIdle { editor.activate(editor.blocks[6].id, CaretPlacement.AtOffset(12)) }
            save("italic-trailing-space-$theme")
        } finally {
            sessionScope.cancel()
            runBlocking { runCatching { store.close() } }
            dataDirectory.deleteRecursively()
        }
    }
}
