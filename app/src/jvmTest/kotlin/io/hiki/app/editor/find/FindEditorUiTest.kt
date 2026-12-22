package io.hiki.app.editor.find

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.HikiEditorStore
import io.hiki.app.editor.PageEditing
import io.hiki.app.editor.PageEditor
import io.hiki.app.editor.PageEditorState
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The find bar inside the page editor (docs/ui-find-replace.md §1, §4): docking, unfolding, Esc, Replace all. */
@OptIn(ExperimentalTestApi::class)
class FindEditorUiTest {
    private val dataDirectory: File = Files.createTempDirectory("hiki-find-editor-ui-test").toFile()
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var store: HikiStore? = null

    @AfterTest
    fun cleanUp() {
        sessionScope.cancel()
        runBlocking { store?.let { runCatching { it.close() } } }
        dataDirectory.deleteRecursively()
    }

    private fun openEditor(vararg texts: String, before: suspend (HikiStore) -> Unit = {}): PageEditorState = runBlocking {
        val openedStore = openDesktopStore(dataDirectory).also { store = it }
        before(openedStore)
        val pageId = PageId.generate()
        val positions = FractionalIndex.nBetween(null, null, texts.size)
        val creates = texts.mapIndexed { index, text -> Change.BlockCreate(BlockId.generate(), pageId, positions[index], text) }
        openedStore.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Page")) + creates)
        val editing = PageEditing(HikiEditorStore(openedStore), UndoManager(), sessionScope, pageTitle = { "Page" })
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
                    modifier = Modifier.size(900.dp, 600.dp),
                    header = {},
                )
            }
        }
        waitForIdle()
    }

    @Test
    fun theEditorPublishesItsBarAndTheCurrentMatchUnfoldsItsCallout() = runComposeUiTest {
        val editor = openEditor("> [!NOTE]- Folded", "> the secret word", "After")
        showEditor(editor)
        onNodeWithText("the secret word").assertDoesNotExist()
        val bar = assertNotNull(editor.findBar)
        bar.open(seed = "secret")
        waitForIdle()
        onNodeWithTag(FIND_BAR_TAG).assertExists()
        assertEquals("1 of 1", bar.find.countLabel)
        onNodeWithText("the secret word").assertExists()
    }

    @Test
    fun typingInThePageRefreshesTheCount() = runComposeUiTest {
        val editor = openEditor("alpha beta", "gamma")
        showEditor(editor)
        val bar = assertNotNull(editor.findBar)
        bar.open(seed = "beta")
        waitForIdle()
        assertEquals("1 of 1", bar.find.countLabel)
        runOnIdle { editor.rewriteForTest(1, "beta gamma beta") }
        // The refresh is debounced (100 ms).
        mainClock.advanceTimeBy(300)
        waitForIdle()
        waitUntil(timeoutMillis = 2_000) { bar.find.countLabel == "1 of 3" }
    }

    @Test
    fun replaceAllFromTheBarWritesThePage() = runComposeUiTest {
        val editor = openEditor("ship it", "ship **it** twice: ship")
        showEditor(editor)
        val bar = assertNotNull(editor.findBar)
        bar.open(replace = true, seed = "ship")
        bar.replaceField.edit { replace(0, length, "launch") }
        waitForIdle()
        val outcome = assertNotNull(bar.find.replaceAll())
        waitForIdle()
        assertEquals(3, outcome.replaced)
        assertEquals(listOf("launch it", "launch **it** twice: launch"), editor.blocks.map { it.text })
    }

    @Test
    fun embedsAttachedAfterTheBarWasMadeAreSearchedOnceTheirSourceResolves() = runComposeUiTest {
        val sourcePage = PageId.generate()
        val embedText = io.hiki.core.embeds.EmbedConfigCodec.render(io.hiki.core.embeds.EmbedConfig(io.hiki.core.embeds.EmbedSource.WholePage(sourcePage)))
        val editor = openEditor("here x", embedText) { opened ->
            opened.writer.submit(
                listOf(
                    Change.PageCreate(sourcePage, null, FractionalIndex.between(null, null), "Deploy guide"),
                    Change.BlockCreate(BlockId.generate(), sourcePage, FractionalIndex.between(null, null), "there x"),
                ),
            )
        }
        // The bar is made while the page has no embeds yet; they attach afterwards.
        val embeds = editor.embeds
        editor.embeds = null
        showEditor(editor)
        val bar = assertNotNull(editor.findBar)
        bar.find.updateScope(io.hiki.core.find.FindScope(embeddedBlocks = true))
        bar.open(seed = "x")
        waitForIdle()
        assertEquals("1 of 1", bar.find.countLabel)
        runOnIdle { editor.embeds = embeds }
        waitUntil(timeoutMillis = 5_000) {
            mainClock.advanceTimeBy(200)
            bar.find.countLabel == "1 of 2"
        }
    }

    @Test
    fun aMatchInAWideTableScrollsItSideways() = runComposeUiTest {
        val header = (1..20).joinToString(" | ", "| ", " |") { "Column number $it" }
        val rule = (1..20).joinToString("|", "|", "|") { "---" }
        val row = (1..20).joinToString(" | ", "| ", " |") { if (it == 20) "needle" else "a rather long cell text $it" }
        val editor = openEditor("Before", "$header\n$rule\n$row")
        showEditor(editor)
        val needle = onNode(androidx.compose.ui.test.hasText("needle") and !androidx.compose.ui.test.hasSetTextAction())
        assertTrue(needle.getUnclippedBoundsInRoot().left > 900.dp, "the last column starts off screen: ${needle.getUnclippedBoundsInRoot()}")
        val bar = assertNotNull(editor.findBar)
        bar.open(seed = "needle")
        waitForIdle()
        mainClock.advanceTimeBy(100)
        waitForIdle()
        val bounds = needle.getUnclippedBoundsInRoot()
        assertTrue(bounds.right <= 900.dp && bounds.left >= 0.dp, "scrolled into view: $bounds")
    }

    @Test
    fun theReplaceAllSnackbarStaysItsFullTenSeconds() = runComposeUiTest {
        val editor = openEditor("ship it", "ship **it** twice: ship")
        val hostState = androidx.compose.material3.SnackbarHostState()
        val editorShown = androidx.compose.runtime.mutableStateOf(true)
        setContent {
            HikiTheme(darkTheme = false) {
                val scope = androidx.compose.runtime.rememberCoroutineScope()
                val snackbars = androidx.compose.runtime.remember { io.hiki.app.ui.snackbar.HostStateSnackbars(hostState, scope) { step -> scope.launch { step() } } }
                androidx.compose.runtime.CompositionLocalProvider(io.hiki.app.ui.snackbar.LocalHikiSnackbars provides snackbars) {
                    androidx.compose.foundation.layout.Box(Modifier.size(900.dp, 600.dp)) {
                        if (editorShown.value) PageEditor(
                            editor = editor,
                            pageTitle = { "Page" },
                            onOpenPage = {},
                            onHistoryShortcut = { false },
                            contentPadding = PaddingValues(16.dp),
                            linkablePages = emptyList(),
                            storedTitle = "Page",
                            modifier = Modifier.size(900.dp, 600.dp),
                            header = {},
                        )
                        io.hiki.app.ui.snackbar.HikiSnackbarHost(hostState, Modifier.align(androidx.compose.ui.Alignment.BottomCenter))
                    }
                }
            }
        }
        waitForIdle()
        val bar = assertNotNull(editor.findBar)
        runOnIdle { bar.open(replace = true, seed = "ship") }
        runOnIdle { bar.replaceField.edit { replace(0, length, "launch") } }
        waitForIdle()
        onNode(androidx.compose.ui.test.hasText("Replace all")).performClick()
        waitUntil(timeoutMillis = 5_000) { hostState.currentSnackbarData != null }
        assertEquals("Replaced 3", hostState.currentSnackbarData?.visuals?.message)
        // ui-snackbar.md: an Undo snackbar is Long (10 s); the find bar's refresh after the edit must not dismiss it.
        for (second in 1..8) {
            mainClock.advanceTimeBy(1_000)
            waitForIdle()
            assertEquals("Replaced 3", hostState.currentSnackbarData?.visuals?.message, "still shown after $second s")
            // The editor going away (and its coroutines with it) doesn't take the snackbar along.
            if (second == 4) runOnIdle { editorShown.value = false }
        }
    }

    @Test
    fun closingRemovesTheBar() = runComposeUiTest {
        val editor = openEditor("one")
        showEditor(editor)
        val bar = assertNotNull(editor.findBar)
        bar.open(seed = "one")
        waitForIdle()
        assertTrue(bar.isOpen)
        bar.close()
        waitForIdle()
        assertFalse(bar.isOpen)
        onNodeWithTag(FIND_BAR_TAG).assertDoesNotExist()
    }
}

/** Replaces block [index]'s text as one command (a stand-in for typing in a test). */
private fun PageEditorState.rewriteForTest(index: Int, text: String) {
    replaceFound("Test") { page ->
        io.hiki.core.find.FindReplacePlan(blockTexts = mapOf(page.blocks[index].id to text), title = null, embeddedEdits = emptyList(), replaced = 1, skipped = 0, replacedInOtherPages = emptyMap())
    }
}
