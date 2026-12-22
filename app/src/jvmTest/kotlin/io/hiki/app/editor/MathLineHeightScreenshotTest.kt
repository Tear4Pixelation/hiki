package io.hiki.app.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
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
 * The roadmap's example paragraph ("Lines with Math have more Height") wrapped over several lines, with the same text
 * without math beside it, into build/math-line-height-screenshots/: lines with `$v_0$`, `$x^2$` and `$\alpha$` should
 * be spaced like plain lines, a fraction may make its line taller.
 */
@OptIn(ExperimentalTestApi::class)
class MathLineHeightScreenshotTest {
    private val outputDirectory = File("build/math-line-height-screenshots").apply { mkdirs() }

    private val texts = listOf(
        "Nun kommen sie also mit einer Geschwindigkeit \$v_0\$ in x-Richtung in dem zweiten Kondensator an. " +
            "Dort werden sie mit der Kraft \$F\$ abgelenkt, die Energie wächst mit \$x^2\$ und der Winkel \$\\alpha\$ " +
            "ändert sich. Wieder ein Satz ohne Formel, damit man die normalen Zeilenabstände sieht.",
        "Nun kommen sie also mit einer Geschwindigkeit v0 in x-Richtung in dem zweiten Kondensator an. " +
            "Dort werden sie mit der Kraft F abgelenkt, die Energie wächst mit x2 und der Winkel a " +
            "ändert sich. Wieder ein Satz ohne Formel, damit man die normalen Zeilenabstände sieht.",
        "Ein Bruch \$\\frac{a+b}{c}\$ darf seine Zeile höher machen, die Zeilen danach haben wieder den normalen Abstand " +
            "wie alle anderen Zeilen dieses Absatzes.",
    )

    @Test
    fun light() = runComposeUiTest {
        val dataDirectory = Files.createTempDirectory(File("build/test-tmp").apply { mkdirs() }.toPath(), "hiki-math-line").toFile()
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
                HikiTheme(darkTheme = false) {
                    Box(Modifier.size(560.dp, 520.dp).background(MaterialTheme.colorScheme.surface)) {
                        PageEditor(
                            editor = editor,
                            pageTitle = { "Math" },
                            onOpenPage = {},
                            onHistoryShortcut = { false },
                            contentPadding = PaddingValues(24.dp),
                            linkablePages = emptyList(),
                            storedTitle = "Math",
                            modifier = Modifier.size(560.dp, 520.dp),
                            header = {},
                        )
                    }
                }
            }
            fun save(name: String) {
                // The LaTeX fonts load asynchronously.
                Thread.sleep(500)
                waitForIdle()
                val file = File(outputDirectory, "$name.png")
                ImageIO.write(onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage(), "png", file)
                assertTrue(file.length() > 0)
            }
            save("math-line-height-inactive")
            // Active, the caret outside the formulas: they stay rendered in the field.
            runOnIdle { editor.activate(editor.blocks[0].id, CaretPlacement.AtOffset(3)) }
            save("math-line-height-active")
        } finally {
            sessionScope.cancel()
            runBlocking { runCatching { store.close() } }
            dataDirectory.deleteRecursively()
        }
    }
}
