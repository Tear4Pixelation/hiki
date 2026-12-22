package io.hiki.app.images

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.CaretPlacement
import io.hiki.app.editor.HikiEditorStore
import io.hiki.app.editor.PageEditing
import io.hiki.app.editor.PageEditor
import io.hiki.app.editor.PageEditorState
import io.hiki.app.theme.HikiTheme
import io.hiki.core.files.ImageFormat
import io.hiki.core.markdown.ImageMarkdown
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.operations.UndoManager
import io.hiki.core.ordering.FractionalIndex
import io.hiki.storage.HikiStore
import io.hiki.storage.files.InMemoryPageFiles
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
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Image blocks in a real (headless desktop) editor (approved mockup Protiki/images/images.html): inserting (paste and
 * `/image`), the height handle, the alt text caption and the keys on a selected image.
 */
@OptIn(ExperimentalTestApi::class)
class ImageBlockUiTest {
    private val dataDirectory: File = Files.createTempDirectory("hiki-image-test").toFile()
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var store: HikiStore? = null
    private val files = InMemoryPageFiles()
    private val images = PageImages(files)

    @AfterTest
    fun cleanUp() {
        sessionScope.cancel()
        runBlocking { store?.let { runCatching { it.close() } } }
        dataDirectory.deleteRecursively()
    }

    /** An 800 × 400 PNG (Skia), as a user would paste it. */
    private val png: ByteArray by lazy {
        val bitmap = androidx.compose.ui.graphics.ImageBitmap(800, 400)
        androidx.compose.ui.graphics.Canvas(bitmap).drawRect(0f, 0f, 800f, 400f, androidx.compose.ui.graphics.Paint().apply { color = androidx.compose.ui.graphics.Color.Gray })
        assertNotNull(encodeImage(bitmap, ImageFormat.Png, 100))
    }

    /** The Markdown of [png] kept in [files], with [alt]. */
    private fun storedImage(alt: String = ""): String = runBlocking {
        val info = assertNotNull(io.hiki.core.files.ImageSniffer.sniff(png))
        files.insert(PageId.generate(), png, info, emptyList(), alt).markdown
    }

    private fun openEditor(vararg texts: String): PageEditorState = runBlocking {
        val openedStore = openDesktopStore(dataDirectory).also { store = it }
        val pageId = PageId.generate()
        var position: FractionalIndex? = null
        val blocks = texts.map { text ->
            val next = FractionalIndex.between(position, null)
            position = next
            Change.BlockCreate(BlockId.generate(), pageId, next, text)
        }
        openedStore.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Page")) + blocks)
        val editing = PageEditing(HikiEditorStore(openedStore), UndoManager(), sessionScope, pageTitle = { "Page" })
        editing.images = images
        editing.open(pageId)
    }

    private fun ComposeUiTest.showEditor(editor: PageEditorState) {
        setContent {
            HikiTheme(darkTheme = false) {
                PageEditor(
                    editor = editor,
                    pageTitle = { "Page" },
                    onOpenPage = {},
                    onHistoryShortcut = { false },
                    contentPadding = PaddingValues(16.dp),
                    linkablePages = emptyList(),
                    storedTitle = "Page",
                    modifier = Modifier.size(1000.dp, 900.dp),
                    header = { Text("Header") },
                )
            }
        }
        waitForIdle()
    }

    private fun PageEditorState.imageBlock(): io.hiki.core.model.Block = blocks.first { ImageMarkdown.parse(it.text) != null }

    private fun ComposeUiTest.awaitBlocks(editor: PageEditorState, condition: (List<String>) -> Boolean) {
        waitUntil(timeoutMillis = 10_000) { runOnIdle { condition(editor.blocks.map { it.text }) } }
        waitForIdle()
    }

    // region Inserting

    @Test
    fun aPastedImageTakesTheEmptyParagraphsPlaceAndIsSelected() = runComposeUiTest {
        val editor = openEditor("Notes", "")
        showEditor(editor)
        runOnIdle { editor.activate(editor.blocks[1].id, CaretPlacement.AtOffset(0)) }
        waitForIdle()
        val insertion = ImageInsertion(editor, images, sessionScope) {}
        runOnIdle { insertion.insert(listOf(ImageFile("valley.png", png))) }
        awaitBlocks(editor) { texts -> texts.size == 3 && ImageMarkdown.parse(texts[1]) != null }
        val image = editor.blocks[1]
        assertEquals(listOf("Notes", image.text, ""), editor.blocks.map { it.text }, "an empty paragraph follows the image at the end")
        assertEquals(image.id, runOnIdle { editor.selectedImageId })
        onNodeWithTag("$IMAGE_BLOCK_TAG-${image.id.value}").assertExists()
        assertNull(runOnIdle { editor.activeBlockId }, "no text block is edited while an image is selected")
    }

    @Test
    fun aPasteIntoTextGoesAfterTheParagraphAndOtherFilesAreRefused() = runComposeUiTest {
        val editor = openEditor("Notes", "More")
        showEditor(editor)
        runOnIdle { editor.activate(editor.blocks[0].id, CaretPlacement.AtOffset(2)) }
        waitForIdle()
        val messages = mutableListOf<String>()
        val insertion = ImageInsertion(editor, images, sessionScope) { messages += it }
        runOnIdle { insertion.insert(listOf(ImageFile("guide.pdf", "%PDF-1.7".encodeToByteArray()), ImageFile("a.png", png), ImageFile("b.png", png))) }
        awaitBlocks(editor) { texts -> texts.count { ImageMarkdown.parse(it) != null } == 2 }
        val texts = editor.blocks.map { it.text }
        assertEquals("Notes", texts[0])
        assertTrue(ImageMarkdown.parse(texts[1]) != null && ImageMarkdown.parse(texts[2]) != null)
        assertEquals("More", texts[3])
        assertEquals(listOf("“guide.pdf” isn't an image. Add PNG, JPEG, GIF, WebP or SVG files (that was a PDF)"), messages)
        assertEquals(editor.blocks[2].id, runOnIdle { editor.selectedImageId }, "the last image is selected")
    }

    /**
     * 2026-12-01: an Excalidraw export (XML declaration, DOCTYPE, `data:` font in `<style>`, empty `<mask>`) was refused
     * as "isn't an image". It is inserted now (its DOCTYPE dropped before the check, so the stored file passes the
     * server's check), and an SVG that is refused says why.
     */
    @Test
    fun excalidrawSvgsAreInsertedAndRefusedSvgsSayWhy() = runComposeUiTest {
        val editor = openEditor("Notes", "More")
        showEditor(editor)
        runOnIdle { editor.activate(editor.blocks[0].id, CaretPlacement.AtOffset(2)) }
        waitForIdle()
        val messages = mutableListOf<String>()
        val insertion = ImageInsertion(editor, images, sessionScope) { messages += it }
        val excalidraw = "<?xml version=\"1.0\" standalone=\"no\"?>\n" +
            "<!DOCTYPE svg PUBLIC \"-//W3C//DTD SVG 1.1//EN\" \"http://www.w3.org/Graphics/SVG/1.1/DTD/svg11.dtd\">\n" +
            """<svg version="1.1" xmlns="http://www.w3.org/2000/svg" viewBox="0 0 407.13999938964844 436" width="814.2799987792969" height="872">""" +
            """<!-- svg-source:excalidraw --><metadata></metadata><defs><style class="style-fonts">""" +
            "\n      @font-face { font-family: Excalifont; src: url(data:font/woff2;base64,d09GMgABAAAAAA+/); }</style></defs>" +
            """<rect x="0" y="0" width="407.13999938964844" height="436" fill="#ffffff"></rect>""" +
            """<g transform="translate(60 200) rotate(0 85.4 12.5)"><text x="0" y="17.62" font-family="Excalifont, Xiaolai, sans-serif, Segoe UI Emoji" """ +
            """font-size="20px" fill="#1e1e1e" style="white-space: pre;">Positiv geladene </text></g><mask></mask></svg>"""
        val scripted = """<svg xmlns="http://www.w3.org/2000/svg" width="10" height="10"><script>alert(1)</script></svg>"""
        val notSvg = "just some text"
        runOnIdle {
            insertion.insert(
                listOf(
                    ImageFile("Untitled-2026-12-01-1033.svg", excalidraw.encodeToByteArray()),
                    ImageFile("scripted.svg", scripted.encodeToByteArray()),
                    ImageFile("notes.svg", notSvg.encodeToByteArray()),
                ),
            )
        }
        awaitBlocks(editor) { texts -> texts.count { ImageMarkdown.parse(it) != null } == 1 }
        waitUntil(timeoutMillis = 10_000) { runOnIdle { messages.size == 2 } }
        assertEquals(
            listOf(
                "“scripted.svg” can't be added: the SVG has scripts or event handlers (element <script>)",
                "“notes.svg” can't be read as an SVG: no <svg> element where it should start",
            ),
            messages,
        )
        assertTrue(messages.none { "isn't an image" in it })
    }

    @Test
    fun slashImageShowsAPlaceholderThatAFileFills() = runComposeUiTest {
        val editor = openEditor("Plan")
        showEditor(editor)
        runOnIdle { editor.activate(editor.blocks.single().id, CaretPlacement.AtOffset(4)) }
        waitForIdle()
        onNode(isFocused() and hasSetTextAction()).performTextInput(" /image")
        waitForIdle()
        onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        val placeholder = assertNotNull(runOnIdle { editor.pendingImageId })
        onNodeWithTag(IMAGE_PLACEHOLDER_TAG).assertExists()
        onNodeWithText("Add an image").assertExists()
        assertEquals(placeholder, runOnIdle { editor.selectedImageId })
        val written = runBlocking { HikiEditorStore(store!!).loadBlocks(editor.pageId) }
        assertTrue(written.none { it.id == placeholder }, "the placeholder is not written")
        val insertion = ImageInsertion(editor, images, sessionScope) {}
        runOnIdle { insertion.insert(listOf(ImageFile("a.png", png)), PageEditorState.ImageInsertTarget.Replace(placeholder)) }
        awaitBlocks(editor) { texts -> texts.any { ImageMarkdown.parse(it)?.target is io.hiki.core.markdown.ImageTarget.File } }
        assertNull(runOnIdle { editor.pendingImageId })
        onNodeWithTag(IMAGE_PLACEHOLDER_TAG).assertDoesNotExist()
        assertEquals(placeholder, editor.imageBlock().id, "the placeholder became the image")
    }

    // endregion

    // region Height

    @Test
    fun theHandleChangesTheHeightWithKeysAndEnterResetsIt() = runComposeUiTest {
        val editor = openEditor("Before", storedImage(), "After")
        showEditor(editor)
        val imageId = editor.imageBlock().id
        runOnIdle { editor.selectImage(imageId, handle = true) }
        waitForIdle()
        onNodeWithTag(IMAGE_HEIGHT_HANDLE_TAG).assertExists()
        onNode(isFocused()).performKeyInput { pressKey(Key.DirectionUp) }
        waitForIdle()
        val shorter = assertNotNull(ImageMarkdown.parse(editor.imageBlock().text)!!.height)
        assertTrue(shorter in ImageLayout.MIN_HEIGHT until 400, "↑ makes it 40 shorter than shown ($shorter)")
        onNode(isFocused()).performKeyInput { pressKey(Key.DirectionUp) }
        waitForIdle()
        assertEquals(shorter - 40, ImageMarkdown.parse(editor.imageBlock().text)!!.height)
        onNode(isFocused()).performKeyInput { pressKey(Key.DirectionDown) }
        waitForIdle()
        assertEquals(shorter, ImageMarkdown.parse(editor.imageBlock().text)!!.height)
        onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        assertNull(ImageMarkdown.parse(editor.imageBlock().text)!!.height, "Enter removes {height}")
    }

    @Test
    fun draggingTheHandleSetsTheHeight() = runComposeUiTest {
        val editor = openEditor("Before", ImageMarkdown.withHeight(storedImage(), 300)!!, "After")
        showEditor(editor)
        val imageId = editor.imageBlock().id
        runOnIdle { editor.selectImage(imageId) }
        waitForIdle()
        val handle = onNodeWithTag(IMAGE_HEIGHT_HANDLE_TAG, useUnmergedTree = true)
        handle.performMouseInput { moveTo(center); press() }
        waitForIdle()
        repeat(6) {
            handle.performMouseInput { moveBy(androidx.compose.ui.geometry.Offset(0f, -10f * density)) }
            waitForIdle()
        }
        onNodeWithText("240 px").assertExists()
        handle.performMouseInput { release() }
        waitForIdle()
        val height = assertNotNull(ImageMarkdown.parse(editor.imageBlock().text)!!.height)
        assertTrue(height in 236..246, "300 dp less the drag's ~60 dp: $height")
        // A double-click on the handle resets it (the image's own height).
        handle.performMouseInput { doubleClick() }
        waitForIdle()
        assertNull(ImageMarkdown.parse(editor.imageBlock().text)!!.height)
    }

    // endregion

    // region Alt text

    @Test
    fun theAltTextIsTheCaptionAndIsEditedInPlace() = runComposeUiTest {
        val editor = openEditor("Before", storedImage("Valley at dusk"), "After")
        showEditor(editor)
        onNodeWithText("Valley at dusk").assertExists()
        onNodeWithTag(IMAGE_EDIT_ALT_TAG).assertDoesNotExist()
        runOnIdle { editor.selectImage(editor.imageBlock().id) }
        waitForIdle()
        onNodeWithTag(IMAGE_EDIT_ALT_TAG).performClick()
        waitForIdle()
        val field = onNodeWithTag(IMAGE_ALT_FIELD_TAG)
        field.performTextClearance()
        field.performTextInput("The Doubs valley")
        field.performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        assertEquals("The Doubs valley", ImageMarkdown.parse(editor.imageBlock().text)?.alt)
        onNodeWithTag(IMAGE_ALT_FIELD_TAG).assertDoesNotExist()
        onNodeWithText("The Doubs valley").assertExists()
        // Esc cancels.
        onNodeWithTag(IMAGE_EDIT_ALT_TAG).performClick()
        waitForIdle()
        onNodeWithTag(IMAGE_ALT_FIELD_TAG).performTextInput(" (draft)")
        onNodeWithTag(IMAGE_ALT_FIELD_TAG).performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        assertEquals("The Doubs valley", ImageMarkdown.parse(editor.imageBlock().text)?.alt)
    }

    @Test
    fun withoutAltTextOnlyASelectedImageOffersToAddIt() = runComposeUiTest {
        val editor = openEditor("Before", storedImage(), "After")
        showEditor(editor)
        onNodeWithTag(IMAGE_ADD_ALT_TAG).assertDoesNotExist()
        runOnIdle { editor.selectImage(editor.imageBlock().id) }
        waitForIdle()
        onNodeWithTag(IMAGE_ADD_ALT_TAG).performClick()
        waitForIdle()
        onNodeWithTag(IMAGE_ALT_FIELD_TAG).performTextInput("A grey test card")
        onNodeWithTag(IMAGE_ALT_FIELD_TAG).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        assertEquals("A grey test card", ImageMarkdown.parse(editor.imageBlock().text)?.alt)
    }

    // endregion

    // region Keys

    @Test
    fun arrowsMoveThroughASelectedImage() = runComposeUiTest {
        val editor = openEditor("Before", storedImage(), "After")
        showEditor(editor)
        val (before, image, after) = editor.blocks.map { it.id }
        runOnIdle { editor.activate(before, CaretPlacement.AtOffset(6)) }
        waitForIdle()
        onNode(isFocused()).performKeyInput { pressKey(Key.DirectionDown) }
        waitForIdle()
        assertEquals(image, runOnIdle { editor.selectedImageId })
        assertNull(runOnIdle { editor.activeBlockId })
        onNode(isFocused()).performKeyInput { pressKey(Key.DirectionDown) }
        waitForIdle()
        assertEquals(after, runOnIdle { editor.activeBlockId })
        assertNull(runOnIdle { editor.selectedImageId })
        onNode(isFocused()).performKeyInput { pressKey(Key.DirectionUp) }
        waitForIdle()
        assertEquals(image, runOnIdle { editor.selectedImageId })
        onNode(isFocused()).performKeyInput { pressKey(Key.DirectionLeft) }
        waitForIdle()
        assertEquals(before, runOnIdle { editor.activeBlockId })
    }

    @Test
    fun enterAndTypingAddAParagraphAfterTheImage() = runComposeUiTest {
        val editor = openEditor("Before", storedImage(), "After")
        showEditor(editor)
        val image = editor.blocks[1].id
        runOnIdle { editor.selectImage(image) }
        waitForIdle()
        onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        assertEquals(listOf("Before", editor.blocks[1].text, "", "After"), editor.blocks.map { it.text })
        assertEquals(editor.blocks[2].id, runOnIdle { editor.activeBlockId })
        runOnIdle { editor.selectImage(image) }
        waitForIdle()
        onNode(isFocused()).performKeyInput { pressKey(Key.K) }
        waitForIdle()
        assertEquals("k", editor.blocks[2].text, "typing on a selected image starts a new paragraph with that character")
        assertEquals(editor.blocks[2].id, runOnIdle { editor.activeBlockId })
    }

    @Test
    fun backspaceAndDeleteRemoveTheImage() = runComposeUiTest {
        val editor = openEditor("Before", storedImage(), storedImage(), "After")
        showEditor(editor)
        val (before, first, second, after) = editor.blocks.map { it.id }
        runOnIdle { editor.selectImage(first) }
        waitForIdle()
        onNode(isFocused()).performKeyInput { pressKey(Key.Backspace) }
        waitForIdle()
        assertEquals(listOf(before, second, after), editor.blocks.map { it.id })
        assertEquals(before, runOnIdle { editor.activeBlockId }, "Backspace goes on at the end of the block above")
        runOnIdle { editor.selectImage(second) }
        waitForIdle()
        onNode(isFocused()).performKeyInput { pressKey(Key.Delete) }
        waitForIdle()
        assertEquals(listOf(before, after), editor.blocks.map { it.id })
        assertEquals(after, runOnIdle { editor.activeBlockId }, "Delete goes on at the start of the block below")
    }

    @Test
    fun backspaceAtTheStartOfAParagraphSelectsTheImageAbove() = runComposeUiTest {
        val editor = openEditor(storedImage(), "After")
        showEditor(editor)
        val (image, after) = editor.blocks.map { it.id }
        runOnIdle { editor.activate(after, CaretPlacement.AtOffset(0)) }
        waitForIdle()
        onNode(isFocused()).performKeyInput { pressKey(Key.Backspace) }
        waitForIdle()
        assertEquals(image, runOnIdle { editor.selectedImageId })
        assertEquals(2, editor.blocks.size, "never merged into the image")
    }

    // endregion
}
