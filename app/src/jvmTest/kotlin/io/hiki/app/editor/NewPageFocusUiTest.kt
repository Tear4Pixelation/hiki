package io.hiki.app.editor

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.sidebar.NewPageFocus
import io.hiki.app.theme.HikiTheme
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
import kotlin.test.assertFalse

/** Where the caret goes in a page that was just created: search's "Create page “query”" puts it into the body. */
@OptIn(ExperimentalTestApi::class)
class NewPageFocusUiTest {
    private val dataDirectory: File = Files.createTempDirectory("hiki-new-page-test").toFile()
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var store: HikiStore? = null

    @AfterTest
    fun cleanUp() {
        sessionScope.cancel()
        runBlocking { store?.let { runCatching { it.close() } } }
        dataDirectory.deleteRecursively()
    }

    @Test
    fun aPageCreatedFromSearchOpensWithTheCaretInItsBody() = runComposeUiTest {
        val editor = runBlocking {
            val openedStore = openDesktopStore(dataDirectory).also { store = it }
            val pageId = PageId.generate()
            openedStore.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Garden ideas")))
            val editing = PageEditing(HikiEditorStore(openedStore), UndoManager(), sessionScope, pageTitle = { "Garden ideas" })
            editing.onPageCreated(pageId, NewPageFocus.Body)
            editing.open(pageId)
        }
        setContent {
            HikiTheme(darkTheme = false) {
                PageEditor(
                    editor = editor,
                    pageTitle = { "Garden ideas" },
                    onOpenPage = {},
                    onHistoryShortcut = { false },
                    contentPadding = PaddingValues(16.dp),
                    linkablePages = emptyList(),
                    storedTitle = "Garden ideas",
                    modifier = Modifier.size(600.dp, 400.dp),
                    header = { Text("Header") },
                )
            }
        }
        waitForIdle()
        assertEquals(editor.blocks.single().id, runOnIdle { editor.activeBlockId })
        assertFalse(runOnIdle { editor.titleFocused })
        onNode(isFocused() and hasSetTextAction()).performTextInput("Tomatoes")
        waitForIdle()
        assertEquals(listOf("Tomatoes"), editor.blocks.map { it.text })
    }
}
