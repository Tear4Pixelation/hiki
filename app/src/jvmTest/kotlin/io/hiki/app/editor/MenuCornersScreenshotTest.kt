package io.hiki.app.editor

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.theme.HikiTheme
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
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Screenshots for review (light and dark) into build/menu-corners-screenshots/ (roadmap bug "Scrolling Context Menus
 * Corners"): the slash menu scrolled to the top (its bottom cut by the scroll), in the middle (cut at both ends) and
 * after ↑ on the first entry (wrapped to the last, scrolled to the end). Each as the editor and as the menu alone.
 */
@OptIn(ExperimentalTestApi::class)
class MenuCornersScreenshotTest {
    private val outputDirectory = File("build/menu-corners-screenshots").apply { mkdirs() }
    private val dataDirectory: File = Files.createTempDirectory("hiki-menu-corners-shots").toFile()
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var store: HikiStore? = null

    @AfterTest
    fun cleanUp() {
        sessionScope.cancel()
        runBlocking { store?.let { runCatching { it.close() } } }
        dataDirectory.deleteRecursively()
    }

    @Test
    fun slashMenuLight() = slashMenu(dark = false)

    @Test
    fun slashMenuDark() = slashMenu(dark = true)

    private fun slashMenu(dark: Boolean) = runComposeUiTest {
        val theme = if (dark) "dark" else "light"
        openSlashMenu(dark)
        save("slash-top-$theme")
        repeat(8) { onNode(isFocused()).performKeyInput { pressKey(Key.DirectionDown) } }
        save("slash-middle-$theme")
        repeat(8) { onNode(isFocused()).performKeyInput { pressKey(Key.DirectionUp) } }
        onNode(isFocused()).performKeyInput { pressKey(Key.DirectionUp) }
        save("slash-wrapped-to-last-$theme")
    }

    private fun ComposeUiTest.save(name: String) {
        waitForIdle()
        val page = File(outputDirectory, "$name.png")
        ImageIO.write(onRoot().captureToImage().toAwtImage(), "png", page)
        val menu = File(outputDirectory, "$name-menu.png")
        ImageIO.write(onNodeWithTag(INLINE_MENU_LIST_TAG).captureToImage().toAwtImage(), "png", menu)
        assertTrue(page.length() > 0 && menu.length() > 0)
    }

    private fun ComposeUiTest.openSlashMenu(dark: Boolean) {
        val editor = runBlocking {
            val openedStore = openDesktopStore(dataDirectory).also { store = it }
            val pageId = PageId.generate()
            val block = Change.BlockCreate(BlockId.generate(), pageId, FractionalIndex.between(null, null), "Plan")
            openedStore.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Page"), block))
            PageEditing(HikiEditorStore(openedStore), UndoManager(), sessionScope, pageTitle = { "Page" }).open(pageId)
        }
        setContent {
            HikiTheme(darkTheme = dark) {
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
        onNodeWithText("Plan").performClick()
        waitForIdle()
        runOnIdle { editor.activate(editor.blocks.single().id, CaretPlacement.AtOffset(4)) }
        waitForIdle()
        onNode(isFocused() and hasSetTextAction()).performTextInput(" /")
        waitForIdle()
    }
}
