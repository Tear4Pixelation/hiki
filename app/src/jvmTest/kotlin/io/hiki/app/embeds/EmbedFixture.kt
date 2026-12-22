package io.hiki.app.embeds

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.foundation.background
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.HikiEditorStore
import io.hiki.app.editor.LinkablePage
import io.hiki.app.editor.PageEditing
import io.hiki.app.editor.PageEditor
import io.hiki.app.editor.PageEditorState
import io.hiki.app.properties.StorePageProperties
import io.hiki.app.theme.HikiTheme
import io.hiki.core.embeds.BlockRange
import io.hiki.core.embeds.EmbedConfig
import io.hiki.core.embeds.EmbedConfigCodec
import io.hiki.core.embeds.EmbedSource
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.model.blockOrder
import io.hiki.core.operations.Change
import io.hiki.core.operations.UndoManager
import io.hiki.core.ordering.FractionalIndex
import io.hiki.storage.SqliteHikiStore
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File

/** Two pages in a desktop store: "Weekly sync" (the host) and "Release notes" (the source, five blocks). */
class EmbedFixture(name: String) {
    val dataDirectory = File("build/test-tmp/$name-${System.nanoTime()}").apply { mkdirs() }
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    lateinit var store: SqliteHikiStore
    lateinit var editing: PageEditing
    val hostId: PageId = PageId.generate()
    val sourceId: PageId = PageId.generate()
    val titles = mapOf(hostId to "Weekly sync", sourceId to "Release notes")
    /** Runs on the session's [PageEditing] before the host page opens (access, server features). */
    var onOpen: (PageEditing) -> Unit = {}
    val sourceTexts = listOf("## Release 2.4", "Faster sync on **slow** networks", "- Offline search", "- Dark mode for embeds", "Thanks to everyone")

    fun open(hostTexts: (List<Block>) -> List<String>): PageEditorState = runBlocking {
        store = openDesktopStore(dataDirectory) as SqliteHikiStore
        val sourceBlocks = blocksOf(sourceId, sourceTexts)
        store.writer.submit(
            listOf(
                Change.PageCreate(hostId, null, FractionalIndex.between(null, null), titles.getValue(hostId)),
                Change.PageCreate(sourceId, null, FractionalIndex.between(FractionalIndex.between(null, null), null), titles.getValue(sourceId)),
            ) + sourceBlocks.map { Change.BlockCreate(it.id, sourceId, it.position, it.text) },
        )
        val hostBlocks = blocksOf(hostId, hostTexts(sourceBlocks))
        store.writer.submit(hostBlocks.map { Change.BlockCreate(it.id, hostId, it.position, it.text) })
        editing = PageEditing(HikiEditorStore(store), UndoManager(), sessionScope, pageTitle = { titles[it] }, propertiesBackend = StorePageProperties(store))
        onOpen(editing)
        val editor = editing.open(hostId)
        withTimeout(5_000) { while (editor.blocks.size < hostBlocks.size) delay(5) }
        editor
    }

    fun close() {
        sessionScope.cancel()
        runBlocking { runCatching { store.close() } }
        dataDirectory.deleteRecursively()
    }

    fun sourceBlocks(): List<Block> = runBlocking { store.loadBlocks(sourceId).filter { !it.deleted }.sortedWith(blockOrder) }

    fun hostTexts(): List<String> = runBlocking {
        delay(150)
        store.loadBlocks(hostId).filter { !it.deleted }.sortedWith(blockOrder).map { it.text }
    }

    fun submit(changes: List<Change>) = runBlocking { store.writer.submit(changes) }

    private fun blocksOf(pageId: PageId, texts: List<String>): List<Block> {
        val positions = FractionalIndex.nBetween(null, null, texts.size)
        return texts.mapIndexed { i, text -> Block(BlockId.generate(), pageId, positions[i], text) }
    }

    companion object {
        fun embedText(pageId: PageId, blocks: List<Block>, first: Int, last: Int): String =
            EmbedConfigCodec.render(EmbedConfig(EmbedSource.of(pageId, BlockRange.ofSelection(blocks, first, last))))

        fun wholePageText(pageId: PageId): String = EmbedConfigCodec.render(EmbedConfig(EmbedSource.WholePage(pageId)))
    }
}

@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.showPage(fixture: EmbedFixture, editor: PageEditorState, dark: Boolean = false, width: Int = 900, height: Int = 700, onOpenPage: (PageId) -> Unit = {}) {
    setContent {
        HikiTheme(darkTheme = dark) {
            PageEditor(
                editor = editor,
                pageTitle = { fixture.titles[it] },
                onOpenPage = onOpenPage,
                onHistoryShortcut = { false },
                contentPadding = PaddingValues(start = 96.dp, top = 16.dp, end = 64.dp, bottom = 16.dp),
                linkablePages = fixture.titles.map { (id, title) -> LinkablePage(id, title) },
                storedTitle = fixture.titles.getValue(editor.pageId),
                modifier = Modifier.size(width.dp, height.dp).background(if (dark) MaterialTheme.colorScheme.surfaceContainerLow else MaterialTheme.colorScheme.surface),
                // As the app's breadcrumb (PageContent.PageBreadcrumbs): an explicit colour, readable in both themes.
                header = { Text("Team / ${fixture.titles.getValue(editor.pageId)}", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant) },
            )
        }
    }
    waitForIdle()
}
