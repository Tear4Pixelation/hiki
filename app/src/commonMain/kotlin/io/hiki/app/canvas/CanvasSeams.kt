package io.hiki.app.canvas

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.key.KeyEvent
import io.hiki.app.comments.CardPlace
import io.hiki.app.comments.CommentThread
import io.hiki.app.comments.DraftCard
import io.hiki.app.comments.PageComments
import io.hiki.app.comments.ThreadCard
import io.hiki.app.editor.CaretPlacement
import io.hiki.app.editor.EmbeddedBlocks
import io.hiki.app.editor.EmbeddedEditing
import io.hiki.app.editor.PageEditorState
import io.hiki.app.embeds.EmbedEditView
import io.hiki.app.embeds.PageEmbeds
import io.hiki.core.canvas.CanvasItem
import io.hiki.core.embeds.BlockRange
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.emptyFlow

/*
 * The canvas depends on the app's block, embed and comment components only through these seams (the Select Blocks /
 * Embeds UI is about to change, user 2026-12-04): a new look of those components flows through here, and the canvas's own
 * visuals stay in the canvas files.
 */

/**
 * Editing a card's text in place (docs/canvas.md §6.1: only the active card has real fields): today the embed card's
 * content ([EmbeddedBlocks]) over the canvas page's own editor, kept inside the card by an embed edge whose new blocks
 * become members of the card.
 */
internal interface CanvasCardEditing {
    /** Where the edited card's fields are laid out: the formatting bar and the menus are drawn at them ([CanvasCardTools]). */
    val geometry: io.hiki.app.editor.EditorGeometry

    /** The edited card's blocks as fields; [historyKey] routes Undo/Redo and the other shell keys. */
    @Composable
    fun Content(item: CanvasItem, historyKey: (KeyEvent) -> Boolean?)

    /**
     * Puts the caret into [item] once [Content] shows it, and the keyboard focus into its field (review round 1: a new
     * card is typed into at once): at [at] (a block and a raw offset: where a double-click landed), else its first
     * block's start ([atEnd]: its last block's end).
     */
    fun begin(item: CanvasItem, atEnd: Boolean, at: Pair<BlockId, Int>? = null)

    fun stop()
}

/** [CanvasCardEditing] by the embed card's editable content ([EmbeddedBlocks], [PageEmbeds]). */
internal class EmbedCardEditing(
    private val editor: PageEditorState,
    private val pageTitle: (PageId) -> String?,
    scope: CoroutineScope,
    /** The changes that make blocks created in the edited card members of its head ([CanvasState.memberChanges]). */
    private val memberChanges: (BlockId, List<BlockId>) -> List<io.hiki.core.operations.Change>,
) : CanvasCardEditing {
    private val embeds = PageEmbeds(
        scope = scope,
        openSource = { null },
        closeSource = {},
        loadPage = { null },
        changesOf = { emptyFlow() },
        pageTitle = pageTitle,
    )
    private val views = HashMap<BlockId, EmbedEditView>()
    override val geometry: io.hiki.app.editor.EditorGeometry = io.hiki.app.editor.EditorGeometry()
    private class PendingCaret(val itemId: BlockId, val atEnd: Boolean, val at: Pair<BlockId, Int>?)

    private var pending: PendingCaret? by androidx.compose.runtime.mutableStateOf(null)

    /** The block and raw offset the caret goes to in [item]. */
    private fun caretOf(item: CanvasItem, blocks: List<io.hiki.core.model.Block>, atEnd: Boolean, at: Pair<BlockId, Int>?): Pair<BlockId, Int>? {
        at?.let { (blockId, offset) -> blocks.firstOrNull { it.id == blockId }?.let { return blockId to offset.coerceIn(0, it.text.length) } }
        val target = (if (atEnd) blocks.lastOrNull() else blocks.firstOrNull()) ?: return null
        return target.id to (if (atEnd) target.text.length else 0)
    }

    /** Begins editing and makes sure the field has the keys (on the web the click's own focus could win). */
    private suspend fun beginAndFocus(view: EmbedEditView, caret: Pair<BlockId, Int>) {
        // A card just created: the page's editor gets its block a little after the canvas does.
        kotlinx.coroutines.withTimeoutOrNull(3_000) {
            while (editor.blocks.none { it.id == caret.first }) androidx.compose.runtime.withFrameNanos { }
        }
        embeds.beginEditing(view, caret.first, CaretPlacement.AtOffset(caret.second))
        repeat(30) {
            androidx.compose.runtime.withFrameNanos { }
            if (editor.activeBlockId == caret.first && editor.isBlockFieldFocused) return
            if (editor.activeBlockId != caret.first) {
                embeds.beginEditing(view, caret.first, CaretPlacement.AtOffset(caret.second))
            } else {
                editor.requestFieldFocus()
            }
        }
    }

    private fun viewOf(item: CanvasItem): EmbedEditView = views.getOrPut(item.id) {
        EmbedEditView(item.id, editor).also { view -> view.createdBlockChanges = { created -> memberChanges(item.id, created) } }
    }

    /** The card's stretch of the page's block order: from its head until the block after its last (open at the end). */
    private fun rangeOf(item: CanvasItem): BlockRange {
        val ordered = editor.blocks
        val first = ordered.indexOfFirst { it.id == item.head.id }
        val last = ordered.indexOfLast { block -> item.blocks.any { it.id == block.id } }
        return if (first < 0 || last < first) BlockRange.WHOLE_PAGE else BlockRange.ofSelection(ordered, first, last)
    }

    @Composable
    override fun Content(item: CanvasItem, historyKey: (KeyEvent) -> Boolean?) {
        val view = remember(item.id) { viewOf(item) }
        view.range = rangeOf(item)
        val shown = item.blocks.mapNotNull { block -> editor.blocks.firstOrNull { it.id == block.id } ?: block }
        EmbeddedBlocks(
            source = editor,
            blocks = shown,
            pageTitle = pageTitle,
            nested = {},
            other = { _, _ -> },
            editing = EmbeddedEditing(view, embeds, historyKey),
            geometry = geometry,
        )
        val currentShown by androidx.compose.runtime.rememberUpdatedState(shown)
        LaunchedEffect(item.id) {
            // Collected, not keyed on: clearing [pending] must not cancel the focusing that follows.
            androidx.compose.runtime.snapshotFlow { pending }.collect { wanted ->
                if (wanted == null || wanted.itemId != item.id) return@collect
                pending = null
                caretOf(item, currentShown, wanted.atEnd, wanted.at)?.let { beginAndFocus(view, it) }
            }
        }
    }

    override fun begin(item: CanvasItem, atEnd: Boolean, at: Pair<BlockId, Int>?) {
        pending = PendingCaret(item.id, atEnd, at)
    }

    override fun stop() {
        pending = null
        embeds.stopEditing()
    }
}

/**
 * Embed cards (C3, docs/canvas.md §2.2, §3, §5): the app's embed card and `/embed` pickers, shown on the plane. The
 * embed UI is about to change (user, 2026-12-04): a new look flows through here; the canvas only places the card.
 */
internal interface CanvasEmbedCards {
    /**
     * The card for an embed item's block text [embedText] (the card look of embeds in pages, decided). [editing]: its
     * source's blocks take the pointer and are edited in place ([historyKey] routes Undo/Redo); otherwise the canvas has
     * the pointer (select, move).
     */
    @Composable
    fun Card(hostBlockId: BlockId, embedText: String, editing: Boolean, inFrame: Boolean, historyKey: (KeyEvent) -> Boolean?, actions: CanvasEmbedActions)

    /** The page search, then the range picker; [onEmbed] gets the embed's text ([editing]: Edit range of that source). */
    @Composable
    fun Pickers(editing: io.hiki.core.embeds.EmbedSource?, line: io.hiki.app.editor.select.PagePickerLine, onEmbed: (String) -> Unit, onDismiss: () -> Unit)

    /** The source page's title for the card's Compact chip ("From <title>"); null when the viewer can't see it. */
    fun sourceTitle(embedText: String): String?
}

/** What an embed card's own actions do on the canvas. */
internal class CanvasEmbedActions(
    val openSource: (PageId, BlockId?) -> Unit,
    val editRange: (() -> Unit)?,
    val remove: (() -> Unit)?,
)

/** [CanvasEmbedCards] by the app's [io.hiki.app.embeds.EmbedBlock] and [io.hiki.app.embeds.EmbedPickers] over the canvas page's embeds. */
internal class AppCanvasEmbedCards(
    private val editor: PageEditorState,
    private val comments: PageComments?,
    private val pages: () -> List<io.hiki.app.editor.LinkablePage>,
) : CanvasEmbedCards {
    @Composable
    override fun Card(hostBlockId: BlockId, embedText: String, editing: Boolean, inFrame: Boolean, historyKey: (KeyEvent) -> Boolean?, actions: CanvasEmbedActions) {
        val embeds = editor.embeds ?: return
        // The page card rests "one surface above the pane" (embeds.md §3.1). On a canvas the light plane is already
        // surfaceContainer, so its body takes the canvas card's own surface (§6.5: Lowest on the plane, Low in a frame)
        // and the header one step up; dark keeps the page look (it already stands off the darker plane).
        val scheme = androidx.compose.material3.MaterialTheme.colorScheme
        val dark = scheme.surface.luminance() < 0.5f
        val canvasScheme = when {
            dark -> scheme
            inFrame -> scheme.copy(surfaceContainer = scheme.surfaceContainerLow, surfaceContainerHigh = scheme.surfaceContainer)
            else -> scheme.copy(surfaceContainer = scheme.surfaceContainerLowest, surfaceContainerHigh = scheme.surfaceContainerLow)
        }
        androidx.compose.material3.MaterialTheme(colorScheme = canvasScheme, typography = androidx.compose.material3.MaterialTheme.typography, shapes = androidx.compose.material3.MaterialTheme.shapes) {
            io.hiki.app.embeds.EmbedBlock(
                blockText = embedText,
                embeds = embeds,
                actions = io.hiki.app.embeds.EmbedActions(openSource = actions.openSource, editRange = actions.editRange, remove = actions.remove),
                hostBlockId = hostBlockId,
                historyKey = if (editing) historyKey else null,
                comments = comments,
            )
        }
    }

    @Composable
    override fun Pickers(editing: io.hiki.core.embeds.EmbedSource?, line: io.hiki.app.editor.select.PagePickerLine, onEmbed: (String) -> Unit, onDismiss: () -> Unit) {
        val embeds = editor.embeds ?: return
        val request = remember(editing) { io.hiki.app.editor.EmbedRequest(BlockId.generate(), editing) }
        io.hiki.app.embeds.EmbedPickers(
            request = request,
            host = editor,
            embeds = embeds,
            pages = pages(),
            onEmbed = onEmbed,
            onDismiss = onDismiss,
            recentPageIds = editor.recentPageIds,
            caretLine = { line },
        )
    }

    override fun sourceTitle(embedText: String): String? {
        val config = io.hiki.core.embeds.EmbedConfigCodec.parse(embedText) ?: return null
        return editor.embeds?.pageTitle?.invoke(config.source.pageId)
    }
}

/**
 * The embed range picker's canvas (C3, §5): a canvas source is shown as its plane in pick mode; a click picks one card
 * (frames, arrows and a card of the canvas the embed goes into are refused with a reason).
 */
internal class AppCanvasSourcePicker(
    private val store: io.hiki.app.editor.EditorStore,
    private val canvasPage: (PageId) -> Boolean,
    private val pageTitle: (PageId) -> String?,
    /** Tests: the picker's canvas state. */
    private val onState: (CanvasState) -> Unit = {},
) : io.hiki.app.embeds.CanvasSourcePicker {
    override fun isCanvas(pageId: PageId): Boolean = canvasPage(pageId)

    @Composable
    override fun Picker(source: PageEditorState, embedsHost: PageId, onPick: (List<BlockId>) -> Unit, onCancel: () -> Unit) {
        val host = remember(source, embedsHost) {
            CanvasHost(
                editor = source,
                store = store,
                comments = null,
                pageTitle = pageTitle,
                onOpenPage = {},
                onHistoryShortcut = { false },
                onState = onState,
                pick = CanvasPick(
                    refusal = { item ->
                        when {
                            source.pageId == embedsHost -> "A card can't be embedded on its own canvas"
                            item.type == io.hiki.core.canvas.CanvasItemType.Frame -> "Pick a card, not a frame"
                            item.type == io.hiki.core.canvas.CanvasItemType.Connector -> "Pick a card, not an arrow"
                            else -> null
                        }
                    },
                    onPick = { item -> onPick(item.blocks.map { it.id }) },
                    onCancel = onCancel,
                ),
            )
        }
        // Picking never edits the source.
        androidx.compose.runtime.SideEffect { source.readOnly = true }
        CanvasScreen(host, Modifier.fillMaxSize())
    }
}

/** The comment components the canvas shows (pins, popover, panel and sheets are the canvas's own, §4.3). */
interface CanvasCommentsUi {
    @Composable
    fun Thread(thread: CommentThread, comments: PageComments, inSheet: Boolean, blockText: String?, modifier: Modifier)

    @Composable
    fun Draft(comments: PageComments, inSheet: Boolean, modifier: Modifier)
}

/** [CanvasCommentsUi] by the app's thread and draft cards (docs/comments.md §3). */
internal object AppCanvasCommentsUi : CanvasCommentsUi {
    @Composable
    override fun Thread(thread: CommentThread, comments: PageComments, inSheet: Boolean, blockText: String?, modifier: Modifier) {
        ThreadCard(thread, comments, if (inSheet) CardPlace.Sheet else CardPlace.Popover, modifier, blockText = blockText)
    }

    @Composable
    override fun Draft(comments: PageComments, inSheet: Boolean, modifier: Modifier) {
        DraftCard(comments, if (inSheet) CardPlace.Sheet else CardPlace.Popover, modifier)
    }
}

