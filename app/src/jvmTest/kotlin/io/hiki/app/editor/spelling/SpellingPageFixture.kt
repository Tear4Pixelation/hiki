package io.hiki.app.editor.spelling

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.unit.dp
import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.editor.HikiEditorStore
import io.hiki.app.editor.PageEditing
import io.hiki.app.editor.PageEditor
import io.hiki.app.editor.PageEditorState
import io.hiki.app.settings.EditorPreferences
import io.hiki.app.spelling.LocalSpellChecking
import io.hiki.app.spelling.SpellChecking
import io.hiki.app.spelling.SpellEngine
import io.hiki.app.spelling.SpellLanguages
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

/** A page in a real local store, shown in the page editor with a fake spelling engine. */
@OptIn(ExperimentalTestApi::class)
internal class SpellingPageFixture(private val engine: SpellEngine) : AutoCloseable {
    private val dataDirectory: File = Files.createTempDirectory("hiki-spelling-test").toFile()
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val store: HikiStore = runBlocking { openDesktopStore(dataDirectory) }
    val storage = InMemoryKeyValueStorage()
    val preferences = EditorPreferences(storage)
    lateinit var editor: PageEditorState
    lateinit var checking: SpellChecking

    val spelling: PageSpelling get() = checkNotNull(editor.spelling)

    /** The page's title, for [open] and [show]. */
    var title = "Page"

    fun open(vararg texts: String) {
        editor = runBlocking {
            val pageId = PageId.generate()
            val positions = FractionalIndex.nBetween(null, null, texts.size)
            val creates = texts.mapIndexed { index, text -> Change.BlockCreate(BlockId.generate(), pageId, positions[index], text) }
            store.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), title)))
            // One batch takes only so many changes.
            creates.chunked(200).forEach { store.writer.submit(it) }
            (store as io.hiki.storage.SqliteHikiStore).awaitIdle()
            PageEditing(HikiEditorStore(store), UndoManager(), sessionScope, pageTitle = { title }).open(pageId)
        }
    }

    fun show(test: ComposeUiTest, width: Int = 700, height: Int = 600, isChecked: Boolean = true) {
        test.setContent {
            val scope = rememberCoroutineScope()
            val spellChecking = remember {
                val languages = SpellLanguages(engine, preferences, storage, scope, listOf("de"))
                SpellChecking(engine, preferences, storage, scope, languages = languages, workDispatcher = Dispatchers.Unconfined).also { checking = it }
            }
            HikiTheme(darkTheme = false) {
                CompositionLocalProvider(LocalSpellChecking provides spellChecking.takeIf { isChecked }) {
                    AttachPageSpelling(editor)
                    PageEditor(
                        editor = editor,
                        pageTitle = { title },
                        onOpenPage = {},
                        onHistoryShortcut = { false },
                        contentPadding = PaddingValues(16.dp),
                        linkablePages = emptyList(),
                        storedTitle = title,
                        modifier = Modifier.size(width.dp, height.dp),
                        header = { Text("Header") },
                    )
                }
            }
        }
        settle(test)
    }

    /** Long enough for the pause after typing and the whole page's check. */
    fun settle(test: ComposeUiTest) {
        test.waitForIdle()
        repeat(4) {
            test.mainClock.advanceTimeBy(400)
            test.waitForIdle()
        }
    }

    fun textOf(index: Int): String = editor.blocks[index].text

    override fun close() {
        sessionScope.cancel()
        runBlocking { runCatching { store.close() } }
        dataDirectory.deleteRecursively()
    }
}
