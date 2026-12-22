package io.hiki.app.editor.find

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.HikiEditorStore
import io.hiki.app.editor.PageEditing
import io.hiki.app.editor.PageEditor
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
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The find highlights in a real page editor (docs/ui-find-replace.md §4): title, paragraphs with formatting, inline
 * math (whole formula), a math block, a table's cells, a code block; the current match filled `tertiary`. Rendered into
 * build/find-bar-screenshots/ for review.
 */
class FindEditorScreenshotTest {
    @Test
    fun highlights() {
        val dataDirectory = Files.createTempDirectory("hiki-find-editor-screenshot").toFile()
        val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val store = runBlocking { openDesktopStore(dataDirectory) }
        try {
            val texts = listOf(
                "The **release** is ready: release notes below.",
                "Inline math \$release + 1\$ in a sentence.",
                "\$\$\n\\text{release}\n\$\$",
                "| Item | Release |\n|---|---|\n| one | release day |",
                "```\nval release = 1\n```",
                "Nothing here.",
            )
            val editor = runBlocking {
                val pageId = PageId.generate()
                val positions = FractionalIndex.nBetween(null, null, texts.size)
                val creates = texts.mapIndexed { index, text -> Change.BlockCreate(BlockId.generate(), pageId, positions[index], text) }
                store.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Release page")) + creates)
                PageEditing(HikiEditorStore(store), UndoManager(), sessionScope, pageTitle = { "Release page" }).open(pageId)
            }
            for (dark in listOf(false, true)) {
                val scale = 2f
                val scene = ImageComposeScene(width = (900 * scale).toInt(), height = (720 * scale).toInt(), density = Density(scale)) {
                    HikiTheme(darkTheme = dark) {
                        PageEditor(
                            editor = editor,
                            pageTitle = { "Release page" },
                            onOpenPage = {},
                            onHistoryShortcut = { false },
                            contentPadding = PaddingValues(16.dp),
                            linkablePages = emptyList(),
                            storedTitle = "Release page",
                            modifier = Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface),
                            header = {},
                        )
                    }
                }
                try {
                    scene.render(0)
                    editor.findBar?.open(replace = true, seed = "release")
                    editor.findBar?.next()
                    var image = scene.render(16_000_000L)
                    for (frame in 2 until 60) image = scene.render(frame * 16_000_000L)
                    val file = File(File("build/find-bar-screenshots").apply { mkdirs() }, "editor-highlights-${if (dark) "dark" else "light"}.png")
                    file.writeBytes(image.encodeToData(EncodedImageFormat.PNG)!!.bytes)
                    assertTrue(file.length() > 0)
                    editor.findBar?.close(restoreFocus = false)
                } finally {
                    scene.close()
                }
            }
        } finally {
            sessionScope.cancel()
            runBlocking { runCatching { store.close() } }
            dataDirectory.deleteRecursively()
        }
    }
}
