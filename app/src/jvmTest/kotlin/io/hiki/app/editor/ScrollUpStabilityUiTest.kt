package io.hiki.app.editor

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Paint
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.images.PageImages
import io.hiki.app.images.encodeImage
import io.hiki.app.theme.HikiTheme
import io.hiki.core.files.FileId
import io.hiki.core.files.ImageFormat
import io.hiki.core.files.ImageSniffer
import io.hiki.core.markdown.ImageMarkdown
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.operations.UndoManager
import io.hiki.core.ordering.FractionalIndex
import io.hiki.storage.HikiStore
import io.hiki.storage.files.ImageLoad
import io.hiki.storage.files.InMemoryPageFiles
import io.hiki.storage.files.PageFiles
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.CompletableDeferred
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
import kotlin.test.assertTrue

/**
 * Scrolling up through a page like the user's "KA 2" (display math, images with and without a stored height) must not
 * jump: a block that comes back into the list above the viewport has to be laid out at its final height in its first
 * frame. LazyColumn keeps the first visible item's offset, so any block that grows after it appeared at the top pushes
 * everything below it down — the jump the user saw.
 */
@OptIn(ExperimentalTestApi::class)
class ScrollUpStabilityUiTest {
    private val dataDirectory: File = Files.createTempDirectory("hiki-scroll-up-test").toFile()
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

    /** A [width] × [height] PNG in a shade of its own (so every image is a file of its own). */
    private fun png(width: Int, height: Int, shade: Int): ByteArray {
        val bitmap = ImageBitmap(width, height)
        Canvas(bitmap).drawRect(0f, 0f, width.toFloat(), height.toFloat(), Paint().apply { color = Color(shade, 120, 200) })
        return assertNotNull(encodeImage(bitmap, ImageFormat.Png, 100))
    }

    /** The Markdown of a stored image, with [height] as `{height=N}` when given. */
    private fun storedImage(width: Int, height: Int, shade: Int, storedHeight: Int?): String = runBlocking {
        val bytes = png(width, height, shade)
        val info = assertNotNull(ImageSniffer.sniff(bytes))
        val markdown = files.insert(PageId.generate(), bytes, info, emptyList(), "Graph $shade").markdown
        if (storedHeight == null) markdown else assertNotNull(ImageMarkdown.withHeight(markdown, storedHeight))
    }

    private fun openEditor(texts: List<String>, pageImages: PageImages = images): PageEditorState = runBlocking {
        val openedStore = openDesktopStore(dataDirectory).also { store = it }
        val pageId = PageId.generate()
        var position: FractionalIndex? = null
        val blocks = texts.map { text ->
            val next = FractionalIndex.between(position, null)
            position = next
            Change.BlockCreate(BlockId.generate(), pageId, next, text)
        }
        openedStore.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "KA 2")) + blocks)
        val editing = PageEditing(HikiEditorStore(openedStore), UndoManager(), sessionScope, pageTitle = { "KA 2" })
        editing.images = pageImages
        editing.open(pageId)
    }

    /** The shape of "KA 2": headings, short paragraphs with inline math, display math (some multi-line), images. */
    private fun ka2Like(): List<String> {
        val aligned = "$$\n\\begin{aligned}\ns =& \\frac{1}{2} a t^2 \\\\\nv =& a \\cdot t \\\\ \\\\\nE_{el} =& E_{kin} \\\\ \\\\\nv =& \\sqrt{\\frac{2Uq}{m}}\n\\end{aligned}\n$$"
        val texts = mutableListOf<String>()
        for (section in 0 until 5) {
            texts += "## Abschnitt $section"
            texts += "Für die Stromstärke während des Aufladens, mit \$e^{-\\frac{1}{RC}t}\$:"
            texts += "$$\nI(t) = \\frac{U_0}{R} \\cdot e^{-\\frac{1}{RC}t}\n$$"
            texts += storedImage(800, 500 + section * 20, 40 * section + 20, storedHeight = 300 + section * 30)
            texts += "Und die Spannung, die sich \$y = U_0\$ annähert."
            texts += aligned
            texts += ""
            // Like "Braunsche Röhre": an image without a stored height (its own height, fitted to the column).
            if (section % 2 == 0) texts += storedImage(900, 450, 40 * section + 30, storedHeight = null)
            texts += "Da das Feld homogen ist, ist auch die Kraft \$F_{el}\$ konstant."
        }
        return texts
    }

    private fun ComposeUiTest.showEditor(editor: PageEditorState, listState: LazyListState) {
        setContent {
            HikiTheme(darkTheme = false) {
                PageEditor(
                    editor = editor,
                    pageTitle = { "KA 2" },
                    onOpenPage = {},
                    onHistoryShortcut = { false },
                    contentPadding = PaddingValues(16.dp),
                    linkablePages = emptyList(),
                    storedTitle = "KA 2",
                    modifier = Modifier.size(1000.dp, 800.dp),
                    header = { Text("Header") },
                    listState = listState,
                )
            }
        }
        waitForIdle()
    }

    /** Frames for a while (real time too: image loads and LaTeX parsing run off the UI thread), so the list settles. */
    private fun ComposeUiTest.settle() {
        repeat(SETTLE_FRAMES) {
            mainClock.advanceTimeByFrame()
            Thread.sleep(SETTLE_SLEEP_MILLIS)
        }
        waitForIdle()
    }

    private fun LazyListState.blockSizes(blockIds: Set<String>): Map<String, Int> =
        layoutInfo.visibleItemsInfo.filter { item -> item.key in blockIds }.associate { item -> item.key as String to item.size }

    @Test
    fun blocksComingBackAboveTheViewportKeepTheirHeightWhileScrollingUp() = runComposeUiTest {
        val editor = openEditor(ka2Like())
        val listState = LazyListState()
        showEditor(editor, listState)
        mainClock.autoAdvance = false
        settle()
        // Read the page top to bottom first, as the user did: every block was shown once.
        var guard = 0
        while (listState.canScrollForward && guard++ < MAX_STEPS) {
            runOnIdle { listState.dispatchRawDelta(STEP_PX) }
            settle()
        }
        assertStableScrollingUp(editor, listState)
    }

    /** [files] whose pictures load only once [gate] opens (a slow network); their sizes are known at once. */
    private class GatedFiles(private val inner: PageFiles) : PageFiles by inner {
        val gate = CompletableDeferred<Unit>()

        override suspend fun load(pageId: PageId, fileId: FileId, displayWidthPx: Int): ImageLoad {
            gate.await()
            return inner.load(pageId, fileId, displayWidthPx)
        }
    }

    /**
     * Images without a stored height (like "Braunsche Röhre"), never shown before: while their pictures are still
     * loading the blocks already have their final size, from the sizes asked for when the page opened (the server's
     * file info), fitted to the column — so a picture arriving above the viewport doesn't push the page.
     */
    @Test
    fun anImageBlockHasItsFinalSizeBeforeItsPictureLoads() = runComposeUiTest {
        val gated = GatedFiles(files)
        val wide = storedImage(1600, 800, 30, storedHeight = null)
        val narrow = storedImage(500, 300, 70, storedHeight = null)
        val editor = openEditor(listOf("Der Draht auf der linken Seite", wide, "Lenksfeld", narrow, "Ende"), PageImages(gated))
        val imageIds = editor.blocks.filter { ImageMarkdown.parse(it.text) != null }.map { it.id.value }.toSet()
        val listState = LazyListState()
        showEditor(editor, listState)
        mainClock.autoAdvance = false
        settle()
        val loading = runOnIdle { listState.blockSizes(imageIds) }
        assertEquals(2, loading.size, "both images are on screen")
        gated.gate.complete(Unit)
        settle()
        val loaded = runOnIdle { listState.blockSizes(imageIds) }
        println("ScrollUpStability: image blocks loading $loading, loaded $loaded")
        assertEquals(loaded, loading, "an image block keeps its height when its picture arrives")
    }

    /** Scrolls up a step at a time: every block entering at the top has, in its first frame, the height it settles at. */
    private fun ComposeUiTest.assertStableScrollingUp(editor: PageEditorState, listState: LazyListState) {
        val blockIds = editor.blocks.map { it.id.value }.toSet()
        val changes = mutableListOf<String>()
        val firstFrame = mutableMapOf<String, Int>()
        var guard = 0
        while (listState.canScrollBackward && guard++ < MAX_STEPS) {
            val before = runOnIdle { listState.blockSizes(blockIds).keys }
            // The scroll remeasures the list at once: that layout (the first one of the blocks coming in) is the one drawn.
            val entered = runOnIdle {
                listState.dispatchRawDelta(-STEP_PX)
                listState.blockSizes(blockIds)
            }.filterKeys { key -> key !in before && key !in firstFrame }
            firstFrame += entered
            settle()
            val settled = runOnIdle { listState.blockSizes(blockIds) }
            for ((key, height) in entered) {
                val after = settled[key] ?: continue
                if (after != height) {
                    val text = editor.blocks.first { it.id.value == key }.text.lineSequence().first().take(40)
                    changes += "\"$text\": $height px in its first frame, $after px settled"
                }
            }
        }
        val mathHeights = firstFrame.filterKeys { key -> editor.blocks.first { it.id.value == key }.text.startsWith("$$") }.values.toSortedSet()
        println("ScrollUpStability: ${firstFrame.size} blocks entered while scrolling up, ${changes.size} changed height; math blocks $mathHeights px")
        changes.forEach { println("  $it") }
        assertTrue(firstFrame.size > 20, "the page was scrolled through (${firstFrame.size} blocks entered)")
        assertTrue(changes.isEmpty(), "blocks changed height after entering above the viewport:\n" + changes.joinToString("\n"))
    }

    private companion object {
        const val STEP_PX = 350f
        const val MAX_STEPS = 200
        const val SETTLE_FRAMES = 12
        const val SETTLE_SLEEP_MILLIS = 15L
    }
}
