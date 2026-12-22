package io.hiki.app.embeds

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.hiki.app.editor.CaretPlacement
import io.hiki.app.editor.EditorFocusTarget
import io.hiki.app.editor.EmbedEdge
import io.hiki.app.editor.PageEditorState
import io.hiki.app.editor.VerticalEdge
import io.hiki.app.presence.ShownCaret
import io.hiki.core.embeds.BlockRange
import io.hiki.core.embeds.EmbedConfig
import io.hiki.core.embeds.EmbedPageStatus
import io.hiki.core.embeds.EmbedResolution
import io.hiki.core.embeds.EmbedResolver
import io.hiki.core.embeds.EmbedSource
import io.hiki.core.embeds.EmbedSourceLookup
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch

/**
 * Live updates of embedded source pages (docs/embeds.md §2.3), from the session's sync: a page subscription on the
 * socket per source shown (the server checks View on it as for any subscription), and the others' carets on it.
 */
interface EmbedLiveSources {
    /** Subscribes to [pageId]'s live edits and presence; false when not possible (no socket, too many pages open). */
    suspend fun subscribe(pageId: PageId): Boolean

    /** Ends a [subscribe] that returned true. */
    suspend fun unsubscribe(pageId: PageId)

    /** The other people's carets on [pageId], with their names and colours. */
    fun carets(pageId: PageId): Flow<List<ShownCaret>>
}

/**
 * One source page of a page's embeds (docs/embeds.md §2.3): its status on this device and its editor, whose blocks
 * follow the store (feed rows, rebases, live edits once subscribed), so the embed is a live view over the local
 * replica. [status] is null while loading (the skeleton). The editor is read only unless an embed of it is editable
 * (§5 A: the user may edit the source and the host page).
 */
@Stable
class EmbedSourceState(val pageId: PageId) {
    var status: EmbedPageStatus? by mutableStateOf(null)
        internal set
    var editor: PageEditorState? by mutableStateOf(null)
        internal set

    /** The other people's carets on the source page (empty without a live subscription). */
    var carets: List<ShownCaret> by mutableStateOf(emptyList())
        internal set
    internal var job: Job? = null
    internal var subscribed = false
}

/**
 * One embed on the page while it shows its blocks editable (registered by its composable): which source editor and
 * range it shows, the text blocks it shows in order (where the caret enters), and the focus of its block field.
 */
class EmbedEditView(val hostBlockId: BlockId, val source: PageEditorState) {
    var range: BlockRange = BlockRange.WHOLE_PAGE
    var textBlockIds: List<BlockId> = emptyList()
    var focusTarget: EditorFocusTarget? = null

    /** Passed to the edge while editing ([io.hiki.app.editor.EmbedEdge.createdBlockChanges]); a canvas card sets it. */
    var createdBlockChanges: ((List<BlockId>) -> List<io.hiki.core.operations.Change>)? = null

    /**
     * Where the embed's blocks are laid out (their rows, fields and text layouts): the host page draws the editing tools
     * (slash menu, formatting bar, link picker, popovers) and the comments at them (docs/embeds.md §5 A, §6.1).
     */
    internal var geometry: io.hiki.app.editor.EditorGeometry? = null
}

/**
 * A page's embeds: the sources it shows, opened once each and kept while the page is open ([dispose] closes them).
 * Access needs nothing new (§4.2): a device holds a page's rows iff its user may view it, so a missing page row reads
 * as [EmbedPageStatus.NotVisible] — "no access", "deleted for ever" and "another workspace" look the same here, which
 * is what the doc asks of hidden vs missing (the Moved state needs move forwarding, not wired in v1).
 */
@Stable
class PageEmbeds(
    private val scope: CoroutineScope,
    private val openSource: suspend (PageId) -> PageEditorState?,
    private val closeSource: (PageEditorState) -> Unit,
    private val loadPage: suspend (PageId) -> Page?,
    private val changesOf: (PageId) -> Flow<Unit>,
    /** The current title of a page (null: unknown or in the trash). */
    val pageTitle: (PageId) -> String?,
    /**
     * Whether new embeds may be made here: the server checks View on the source (`/health` features ["embeds"],
     * docs/embeds.md §7). False against an older server: existing embeds still show, nothing creates one.
     */
    private val canCreate: () -> Boolean = { true },
    /** Whether the user may edit page [PageId] (edit in place needs Edit on the source, §4.4). */
    private val canEditSource: (PageId) -> Boolean = { true },
    /** The session's live updates of source pages, once sync is known (null: the feed only). */
    private val live: () -> EmbedLiveSources? = { null },
) {
    /** Read in composition: `/embed`, Embed elsewhere, Copy as embed and Paste as Embed are offered only when true. */
    val canCreateEmbeds: Boolean get() = canCreate()

    /** The editor of the page these embeds are on (set by its opener). */
    var host: PageEditorState? = null

    private val sources = mutableStateMapOf<PageId, EmbedSourceState>()

    /** Opens a fresh read-only editor of [pageId] (the range picker shows the source in select mode); close it with [close]. */
    suspend fun openPicker(pageId: PageId): PageEditorState? = openSource(pageId)

    fun close(editor: PageEditorState) = closeSource(editor)

    /** The source [pageId] as loaded so far; null before [load]. Read in composition. */
    fun source(pageId: PageId): EmbedSourceState? = sources[pageId]

    /**
     * Whether an embed of [pageId] shows its blocks editable: the host page is editable and the user may edit the
     * source (docs/embeds.md §4.4, §5 A). Read in composition.
     */
    fun isEditable(pageId: PageId): Boolean = host?.readOnly == false && canEditSource(pageId)

    /**
     * Starts loading the source [pageId] (once). Call it from an effect, never from composition: the loader writes the
     * state from its own coroutine, which must not race a composition that created it.
     */
    fun load(pageId: PageId): EmbedSourceState = sources.getOrPut(pageId) {
        EmbedSourceState(pageId).also { state ->
            state.job = scope.launch {
                state.status = statusOf(pageId)
                if (state.status == EmbedPageStatus.Visible) {
                    state.editor = openSource(pageId)
                    follow(state)
                }
                // The source moving to the trash (or back) changes the embed's state.
                changesOf(pageId).collect {
                    val status = statusOf(pageId)
                    if (status == EmbedPageStatus.Visible && state.editor == null) {
                        state.editor = openSource(pageId)
                        follow(state)
                    }
                    // Edits on this device by another editor (the source open elsewhere, a move into it): the source
                    // editor follows rebases itself, but not other editors' commits. Its own commits while the caret is
                    // in an embed are in it already.
                    val editor = state.editor
                    if (editor != null && editingIn?.source !== editor) editor.reloadFromStore()
                    state.status = status
                }
            }
        }
    }

    /** Live edits and carets of a visible source (§2.3); without them the embed follows the feed (≈ 0.2–2 s). */
    private fun follow(state: EmbedSourceState) {
        val sources = live() ?: return
        scope.launch {
            state.subscribed = sources.subscribe(state.pageId)
            sources.carets(state.pageId).collect { carets -> state.carets = carets }
        }
    }

    private suspend fun statusOf(pageId: PageId): EmbedPageStatus {
        var page = loadPage(pageId) ?: return EmbedPageStatus.NotVisible
        if (page.isTypeDescription) return EmbedPageStatus.NotVisible
        // In the trash: the page itself or an ancestor (operations.md §6.6).
        repeat(MAX_ANCESTORS) {
            if (page.deleted) return EmbedPageStatus.InTrash
            val parentId = page.parentId ?: return EmbedPageStatus.Visible
            page = loadPage(parentId) ?: return EmbedPageStatus.Visible
        }
        return EmbedPageStatus.Visible
    }

    /** What [config] shows now; nested embeds pass their [stack] (cycles and the depth cap, §6.6). */
    fun resolve(config: EmbedConfig, stack: List<EmbedSource> = emptyList()): EmbedResolution? {
        val state = source(config.source.pageId) ?: return null
        val status = state.status ?: return null
        val editor = state.editor
        if (status == EmbedPageStatus.Visible && editor == null) return null
        val lookup = object : EmbedSourceLookup {
            override fun page(pageId: PageId): EmbedPageStatus = if (pageId == config.source.pageId) status else source(pageId)?.status ?: EmbedPageStatus.NotVisible

            override fun liveBlocks(pageId: PageId): List<Block> = (if (pageId == config.source.pageId) editor else source(pageId)?.editor)?.blocks.orEmpty()
        }
        return EmbedResolver.resolve(config, lookup, stack)
    }

    // region Editing in place (docs/embeds.md §5 A)

    private val views = HashMap<BlockId, EmbedEditView>()

    /** The embed the caret is in (its source editor's active block shows as a field there), or null. */
    var editingIn: EmbedEditView? by mutableStateOf(null)
        private set

    /** [view] shows its blocks editable now (its composable registers it while shown). */
    fun register(view: EmbedEditView) {
        views[view.hostBlockId] = view
    }

    fun unregister(view: EmbedEditView) {
        if (views[view.hostBlockId] === view) views.remove(view.hostBlockId)
        if (editingIn === view) stopEditing()
    }

    /**
     * The caret goes into embed [view] at its block [blockId] ([placement]): the host page's block stops being edited,
     * and the source's editor edits that block within the embed's edge rules ([EmbedEdge]).
     */
    fun beginEditing(view: EmbedEditView, blockId: BlockId, placement: CaretPlacement) {
        val previous = editingIn
        if (previous != null && previous !== view) stopEditing()
        host?.deactivate()
        editingIn = view
        view.source.embedEdge = EmbedEdge(
            range = view.range,
            leave = { up, x -> host?.leaveEmbed(view.hostBlockId, up, x) },
            hostEmbeds = this,
            hostPageId = host?.pageId,
            hostBlockId = view.hostBlockId,
            createdBlockChanges = view.createdBlockChanges,
        )
        view.source.focusTarget = view.focusTarget
        view.source.activate(blockId, placement)
    }

    /**
     * ↑/↓/←/→ from the host page onto the embed block [embedBlockId]: when it shows editable blocks, the caret goes into
     * its first ([fromAbove]) or last block at [x] (null: the block's start or end). False: the caret skips the embed.
     */
    fun enter(embedBlockId: BlockId, fromAbove: Boolean, x: Float?): Boolean {
        val view = views[embedBlockId] ?: return false
        if (view.source.readOnly) return false
        val target = (if (fromAbove) view.textBlockIds.firstOrNull() else view.textBlockIds.lastOrNull()) ?: return false
        val placement = when {
            x != null -> CaretPlacement.AtHorizontalPosition(x, if (fromAbove) VerticalEdge.FirstLine else VerticalEdge.LastLine)
            fromAbove -> CaretPlacement.AtOffset(0)
            else -> CaretPlacement.AtOffset(view.source.blocks.firstOrNull { it.id == target }?.text?.length ?: 0)
        }
        beginEditing(view, target, placement)
        return true
    }

    /** The caret left the embed it was in (back on the host page, or the embed went away). */
    fun stopEditing() {
        val view = editingIn ?: return
        editingIn = null
        view.source.deactivate()
        view.source.embedEdge = null
    }

    // endregion

    fun dispose() {
        stopEditing()
        val liveSources = live()
        for (state in sources.values) {
            state.job?.cancel()
            state.editor?.let(closeSource)
            if (state.subscribed && liveSources != null) scope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { liveSources.unsubscribe(state.pageId) }
        }
        sources.clear()
    }

    private companion object {
        const val MAX_ANCESTORS = 64
    }
}
