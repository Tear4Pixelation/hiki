package io.hiki.app.canvas

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.unit.dp
import io.hiki.app.comments.Comment
import io.hiki.app.comments.CommentAuthor
import io.hiki.app.comments.CommentRights
import io.hiki.app.comments.LocalShellComments
import io.hiki.app.comments.PageComments
import io.hiki.app.comments.ShellComments
import io.hiki.app.comments.StubCommentsRepository
import io.hiki.app.comments.ThreadPlacement
import io.hiki.app.editor.HikiEditorStore
import io.hiki.app.editor.PageEditing
import io.hiki.app.editor.PageEditorState
import io.hiki.app.theme.HikiTheme
import io.hiki.core.access.UserId
import io.hiki.core.canvas.CanvasAt
import io.hiki.core.canvas.CanvasJson
import io.hiki.core.canvas.CanvasPlacement
import io.hiki.core.canvas.CanvasPlanners
import io.hiki.core.canvas.CanvasSize
import io.hiki.core.canvas.ItemColor
import io.hiki.core.canvas.ItemKind
import io.hiki.core.canvas.PageLayout
import io.hiki.core.comments.CommentId
import io.hiki.core.comments.ThreadId
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.notifications.CommentLevel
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

/**
 * A canvas in a real local store for UI tests and screenshots: a "Research" frame with two cards, free cards (one
 * amber, one of two blocks), a page card, and an unplaced block (as an older app would add it).
 */
class CanvasFixture(name: String) {
    val dataDirectory = File("build/test-tmp/$name-${System.nanoTime()}").apply { mkdirs() }
    private val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    lateinit var store: SqliteHikiStore
    lateinit var editing: PageEditing
    val canvasId: PageId = PageId.generate()
    val linkedId: PageId = PageId.generate()
    val titles = mapOf(canvasId to "Product brainstorm", linkedId to "Onboarding flow")
    val frame = BlockId.generate()
    val interview = BlockId.generate()
    val finding = BlockId.generate()
    val idea = BlockId.generate()
    val ideaMore = BlockId.generate()
    val amber = BlockId.generate()
    val pageCard = BlockId.generate()
    val unplaced = BlockId.generate()
    val repository = StubCommentsRepository(rightsOf = { CommentRights(UserId("u-jan"), "Jan", canComment = true, canEdit = true, fullAccess = true) })
    val mia = CommentAuthor("u-mia", "Mia Lund")

    private fun item(kind: ItemKind, x: Double, y: Double, frame: BlockId? = null, size: CanvasSize? = null, z: String = "a0", color: ItemColor? = null) =
        CanvasPlacement.Item(kind, CanvasAt(frame, x, y), size, FractionalIndex(z), color = color)

    /** C2: an arrow "feeds" from the interview card to the idea card, and a dashed one from the idea to the page card. */
    val arrow = BlockId.generate()
    val dashedArrow = BlockId.generate()

    /** C3: an embed card of the whole "Onboarding flow" page (two blocks), right of the free cards. */
    val embedCard = BlockId.generate()
    val sourceFirst = BlockId.generate()
    val sourceSecond = BlockId.generate()

    fun open(withPlacements: Boolean = true, withArrows: Boolean = false, withEmbed: Boolean = false): PageEditorState = runBlocking {
        store = openDesktopStore(dataDirectory) as SqliteHikiStore
        val positions = FractionalIndex.nBetween(null, null, 8)
        fun create(id: BlockId, index: Int, text: String) = Change.BlockCreate(id, canvasId, positions[index], text)
        store.writer.submit(
            listOf(
                Change.PageCreate(canvasId, null, FractionalIndex("a0"), titles.getValue(canvasId), layout = PageLayout.Canvas),
                Change.PageCreate(linkedId, null, FractionalIndex("a1"), titles.getValue(linkedId)),
                create(frame, 0, "Research"),
                create(interview, 1, "**Interviews**: people keep their boards open all day."),
                create(finding, 2, "- Boards are where ideas start\n"),
                create(idea, 3, "Idea: a canvas page"),
                create(ideaMore, 4, "- [ ] sketch the toolbar"),
                create(amber, 5, "Ship C1 before the holidays"),
                create(pageCard, 6, "[Onboarding flow](hiki:page/${linkedId.value})"),
                create(unplaced, 7, "Added by an older app"),
            ),
        )
        if (withPlacements) {
            store.writer.submit(
                listOf(
                    CanvasPlanners.placementChange(frame, item(ItemKind.Frame, 0.0, 0.0, size = CanvasSize(640.0, 420.0))),
                    CanvasPlanners.placementChange(interview, item(ItemKind.Text, 24.0, 64.0, frame = frame, size = CanvasSize(296.0), z = "a1")),
                    CanvasPlanners.placementChange(finding, item(ItemKind.Text, 336.0, 64.0, frame = frame, size = CanvasSize(280.0), z = "a2")),
                    CanvasPlanners.placementChange(idea, item(ItemKind.Text, 720.0, 40.0, z = "a3")),
                    CanvasPlanners.placementChange(ideaMore, CanvasPlacement.Member(idea)),
                    CanvasPlanners.placementChange(amber, item(ItemKind.Text, 720.0, 240.0, size = CanvasSize(240.0), z = "a4", color = ItemColor.Amber)),
                    CanvasPlanners.placementChange(pageCard, item(ItemKind.Text, 1100.0, 40.0, z = "a5")),
                ),
            )
        }
        if (withArrows) {
            val last = FractionalIndex.between(positions.last(), null)
            fun arrowItem(from: BlockId, to: BlockId, dash: Boolean, heads: io.hiki.core.canvas.ConnectorHeads) = CanvasPlacement.Item(
                ItemKind.Connector, CanvasAt(null, 0.0, 0.0), null, FractionalIndex("a6"),
                connector = io.hiki.core.canvas.CanvasConnector(io.hiki.core.canvas.ConnectorEnd.OnItem(from), io.hiki.core.canvas.ConnectorEnd.OnItem(to), heads = heads, dash = dash),
            )
            store.writer.submit(
                listOf(
                    Change.BlockCreate(arrow, canvasId, last, "feeds"),
                    Change.BlockCreate(dashedArrow, canvasId, FractionalIndex.between(last, null), ""),
                    CanvasPlanners.placementChange(arrow, arrowItem(interview, idea, dash = false, heads = io.hiki.core.canvas.ConnectorHeads.End)),
                    CanvasPlanners.placementChange(dashedArrow, arrowItem(idea, pageCard, dash = true, heads = io.hiki.core.canvas.ConnectorHeads.Both)),
                ),
            )
        }
        if (withEmbed) {
            val embedText = io.hiki.core.embeds.EmbedConfigCodec.render(io.hiki.core.embeds.EmbedConfig(io.hiki.core.embeds.EmbedSource.of(linkedId, io.hiki.core.embeds.BlockRange.WHOLE_PAGE)))
            store.writer.submit(
                listOf(
                    Change.BlockCreate(sourceFirst, linkedId, FractionalIndex("a0"), "Welcome: three steps to a first page"),
                    Change.BlockCreate(sourceSecond, linkedId, FractionalIndex("a1"), "- Pick a template"),
                    Change.BlockCreate(embedCard, canvasId, FractionalIndex.between(positions.last(), null), embedText),
                    CanvasPlanners.placementChange(embedCard, item(ItemKind.Text, 720.0, 400.0, size = CanvasSize(400.0), z = "a7")),
                ),
            )
        }
        editing = PageEditing(HikiEditorStore(store), UndoManager(), sessionScope, pageTitle = { titles[it] })
        val editor = editing.open(canvasId)
        withTimeout(5_000) { while (editor.blocks.size < 8 + (if (withArrows) 2 else 0) + (if (withEmbed) 1 else 0)) delay(5) }
        editor
    }

    fun seedComments() {
        repository.seed(
            listOf(
                StubCommentsRepository.stubThread(ThreadId("t-1"), canvasId, CommentLevel.Block, ThreadPlacement.OnBlock(interview), mia, 1L,
                    listOf(Comment(CommentId("c-1"), mia, "Which teams did we talk to?", 1L))),
                StubCommentsRepository.stubThread(ThreadId("t-2"), canvasId, CommentLevel.Block, ThreadPlacement.OnBlock(idea), mia, 2L,
                    listOf(Comment(CommentId("c-2"), mia, "Love this", 2L))),
                StubCommentsRepository.stubThread(ThreadId("t-3"), canvasId, CommentLevel.Page, ThreadPlacement.OnPage, mia, 3L,
                    listOf(Comment(CommentId("c-3"), mia, "Let's review on Friday", 3L))),
            ),
        )
    }

    fun placementOf(blockId: BlockId): CanvasPlacement? = runBlocking { CanvasJson.parse(store.stateView.block(blockId)?.canvas) }

    fun block(blockId: BlockId): Block? = runBlocking { store.stateView.block(blockId) }

    fun liveBlocks(): List<Block> = runBlocking { store.loadBlocks(canvasId).filter { !it.deleted } }

    fun close() {
        sessionScope.cancel()
        runBlocking { runCatching { store.close() } }
        dataDirectory.deleteRecursively()
    }
}

/** Shows the fixture's canvas, [width] × [height] dp, with comments and the shell's panel state. */
@OptIn(ExperimentalTestApi::class)
fun ComposeUiTest.showCanvas(
    fixture: CanvasFixture,
    editor: PageEditorState,
    dark: Boolean = false,
    width: Int = 1000,
    height: Int = 740,
    shell: ShellComments = ShellComments(),
    onState: (PageComments) -> Unit = {},
    onCanvas: (CanvasState) -> Unit = {},
) {
    setContent {
        HikiTheme(darkTheme = dark) {
            val scope = rememberCoroutineScope()
            val comments = remember {
                PageComments(fixture.canvasId, fixture.repository, scope, messages = { _, _, _ -> }, copyText = {}, pageTitle = { "Product brainstorm" }).also(onState)
            }
            LaunchedEffect(comments) { comments.collect() }
            CompositionLocalProvider(LocalShellComments provides shell) {
                val host = remember(editor) {
                    CanvasHost(
                        editor = editor,
                        store = fixture.editing.editorStore,
                        comments = comments,
                        pageTitle = { fixture.titles[it] },
                        onOpenPage = {},
                        onHistoryShortcut = { false },
                        onState = onCanvas,
                        linkablePages = fixture.titles.map { (id, title) -> io.hiki.app.editor.LinkablePage(id, title) },
                    )
                }
                CanvasScreen(host, Modifier.size(width.dp, height.dp))
            }
        }
    }
    waitForIdle()
}
