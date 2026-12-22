package io.hiki.app.editor

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.theme.HikiTheme
import io.hiki.app.ui.menu.HikiMenuDefaults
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
import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Roadmap bug "Scrolling Context Menus Corners": a scrolled menu keeps its rounded end like search's results. The
 * slash menu is long enough to scroll; ↑ on its first entry wraps to the last and must scroll all the way, showing the
 * last group's padding and the shadow room below it, and a group cut by the scroll has rounded corners at the cut.
 */
@OptIn(ExperimentalTestApi::class)
class MenuScrollCornersUiTest {
    private val dataDirectory: File = Files.createTempDirectory("hiki-menu-corners-test").toFile()
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var store: HikiStore? = null

    @AfterTest
    fun cleanUp() {
        sessionScope.cancel()
        runBlocking { store?.let { runCatching { it.close() } } }
        dataDirectory.deleteRecursively()
    }

    @Test
    fun arrowUpOnTheFirstEntryScrollsTheLastFullyIntoViewWithTheMenusEnd() = runComposeUiTest {
        val editor = openSlashMenu(darkTheme = false)
        val list = onNodeWithTag(INLINE_MENU_LIST_TAG).fetchSemanticsNode().boundsInRoot
        onNode(isFocused()).performKeyInput { pressKey(Key.DirectionUp) }
        waitForIdle()
        assertEquals(editor.inlineMenuEntries.lastIndex, editor.inlineMenu?.highlighted)
        val last = onNode(SemanticsMatcher.expectValue(SemanticsProperties.Selected, true)).fetchSemanticsNode().boundsInRoot
        val endInset = with(density) { (HikiMenuDefaults.ScrollShadowRoom + HikiMenuDefaults.GroupVerticalPadding).toPx() }
        val tolerance = with(density) { 1.dp.toPx() }
        // Scrolled to the very end: below the last item only the group's padding and the shadow room.
        assertTrue(
            abs(list.bottom - endInset - last.bottom) <= tolerance,
            "last item's bottom ${last.bottom} should sit ${endInset}px above the menu's bottom ${list.bottom}",
        )
        assertTrue(last.top >= list.top && last.bottom <= list.bottom - endInset + tolerance, "last item fully inside the menu's padding")
        // The menu's end is drawn finished: its bottom corners are rounded (not the group's colour at the corner).
        assertBottomCornersRounded(onNodeWithTag(INLINE_MENU_LIST_TAG).captureToImage().toAwtImage())
    }

    @Test
    fun arrowUpWrapsAndScrollsToTheEndWithThePointerRestingOnTheMenu() = runComposeUiTest {
        val editor = openSlashMenu(darkTheme = false)
        val list = onNodeWithTag(INLINE_MENU_LIST_TAG).fetchSemanticsNode().boundsInRoot
        // The pointer rests on the first entry (as after hovering it): entries scrolling under it must not take the
        // highlight and stop the scroll halfway (search: only a real pointer move selects a row).
        onNodeWithTag(INLINE_MENU_LIST_TAG).performMouseInput { moveTo(Offset(width / 2f, with(density) { 40.dp.toPx() })) }
        waitForIdle()
        assertEquals(0, editor.inlineMenu?.highlighted)
        onNode(isFocused()).performKeyInput { pressKey(Key.DirectionUp) }
        waitForIdle()
        assertEquals(editor.inlineMenuEntries.lastIndex, editor.inlineMenu?.highlighted)
        val last = onNode(SemanticsMatcher.expectValue(SemanticsProperties.Selected, true)).fetchSemanticsNode().boundsInRoot
        val endInset = with(density) { (HikiMenuDefaults.ScrollShadowRoom + HikiMenuDefaults.GroupVerticalPadding).toPx() }
        assertTrue(abs(list.bottom - endInset - last.bottom) <= with(density) { 1.dp.toPx() }, "scrolled to the end: ${last.bottom} vs ${list.bottom}")
        // A real move still highlights the entry under the pointer.
        onNodeWithTag(INLINE_MENU_LIST_TAG).performMouseInput { moveTo(Offset(width / 2f, with(density) { 100.dp.toPx() })) }
        waitForIdle()
        assertTrue(editor.inlineMenu?.highlighted != editor.inlineMenuEntries.lastIndex, "a real pointer move highlights")
    }

    @Test
    fun aGroupCutByTheScrollKeepsRoundedCorners() = runComposeUiTest {
        openSlashMenu(darkTheme = false)
        // Freshly opened, the menu is scrolled to the top and the viewport's bottom cuts through a group.
        assertBottomCornersRounded(onNodeWithTag(INLINE_MENU_LIST_TAG).captureToImage().toAwtImage())
        // ↓ to the middle: cut at both ends, both ends rounded.
        repeat(8) { onNode(isFocused()).performKeyInput { pressKey(Key.DirectionDown) } }
        waitForIdle()
        val image = onNodeWithTag(INLINE_MENU_LIST_TAG).captureToImage().toAwtImage()
        assertBottomCornersRounded(image)
        assertTopCornersRounded(image)
    }

    /** The corner pixels (just inside the shadow room) differ from the group container a few pixels further in. */
    private fun ComposeUiTest.assertBottomCornersRounded(image: BufferedImage) {
        val room = with(density) { HikiMenuDefaults.ScrollShadowRoom.roundToPx() }
        val edge = with(density) { 1.dp.roundToPx() }
        val cornerY = image.height - room - edge
        assertCornersRounded(image, cornerY, "bottom")
    }

    private fun ComposeUiTest.assertTopCornersRounded(image: BufferedImage) {
        val room = with(density) { HikiMenuDefaults.ScrollShadowRoom.roundToPx() }
        val edge = with(density) { 1.dp.roundToPx() }
        assertCornersRounded(image, room + edge - 1, "top")
    }

    private fun ComposeUiTest.assertCornersRounded(image: BufferedImage, cornerY: Int, end: String) {
        val edge = with(density) { 1.dp.roundToPx() }
        // The group's padding row at the cut, in the middle: the container's colour.
        val container = image.getRGB(image.width / 2, cornerY)
        val left = image.getRGB(edge, cornerY)
        val right = image.getRGB(image.width - 1 - edge, cornerY)
        assertTrue(colorDistance(container, left) > 8, "$end-left corner is square: ${hex(left)} = container ${hex(container)}")
        assertTrue(colorDistance(container, right) > 8, "$end-right corner is square: ${hex(right)} = container ${hex(container)}")
    }

    private fun colorDistance(first: Int, second: Int): Int =
        listOf(16, 8, 0).sumOf { shift -> abs((first shr shift and 0xFF) - (second shr shift and 0xFF)) }

    private fun hex(color: Int) = "#%08x".format(color)

    private fun ComposeUiTest.openSlashMenu(darkTheme: Boolean): PageEditorState {
        val editor = openEditor("Plan")
        setContent {
            HikiTheme(darkTheme = darkTheme) {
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
        onNodeWithTag(INLINE_MENU_LIST_TAG).assertExists()
        return editor
    }

    private fun openEditor(text: String): PageEditorState = runBlocking {
        val openedStore = openDesktopStore(dataDirectory).also { store = it }
        val pageId = PageId.generate()
        val block = Change.BlockCreate(BlockId.generate(), pageId, FractionalIndex.between(null, null), text)
        openedStore.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Page"), block))
        val editing = PageEditing(HikiEditorStore(openedStore), UndoManager(), sessionScope, pageTitle = { "Page" })
        editing.open(pageId)
    }
}
