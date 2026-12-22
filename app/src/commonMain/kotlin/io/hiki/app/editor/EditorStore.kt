package io.hiki.app.editor

import io.hiki.core.model.Block
import io.hiki.core.model.DeviceId
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.operations.UndoTransactionRunner
import io.hiki.core.text.TextClocks
import io.hiki.storage.HikiStore
import io.hiki.storage.StoreEvent
import io.hiki.storage.SubmitResult
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map

/**
 * What the page editor needs from the local store: read a page's blocks, queue operations through the single writer
 * (docs/operations.md §5.2), run undo atomically on it, and hear about rebases (remote operations integrated by sync).
 */
interface EditorStore {
    /** This install's device id: the editor's replica id in the text CRDT (docs/rtc.md §2.2). */
    val deviceId: DeviceId

    /**
     * The device's one text clock counter (docs/rtc.md §2.4, "Clock allocation"): every id the editor's replica hands
     * out comes from it, so neither a second editor nor the writer can pick it too.
     */
    val textClocks: TextClocks

    /** The page's visible blocks in display order, including every write queued so far once [awaitIdle] returned. */
    suspend fun loadBlocks(pageId: PageId): List<Block>

    /**
     * The page row as the store holds it (its title and title CRDT state, docs/rtc-r5.md §6), including every write
     * queued so far once [awaitIdle] returned; null when unknown (the title then follows the page tree, as before live
     * titles).
     */
    suspend fun loadPage(pageId: PageId): Page? = null

    /** Queues [changes] as one operation and returns without waiting for the write. */
    fun enqueue(changes: List<Change>): Deferred<SubmitResult>

    /**
     * [enqueue], with [staleTextFallback] written instead when the store refuses [changes] because a block was reset
     * under them (docs/rtc-r5.md §3.5: the editor's text deltas name ids of an older epoch). Default: no fallback.
     */
    fun enqueue(changes: List<Change>, staleTextFallback: List<Change>?): Deferred<SubmitResult> = enqueue(changes)

    /** Waits until every queued write is committed. */
    suspend fun awaitIdle()

    /** Plans and submits an undo in one writer transaction. */
    val undoRunner: UndoTransactionRunner

    /** Emits after sync integrated operations (rebase): any block may have changed. */
    val rebases: Flow<Unit>

    /**
     * The [rebases] that may concern page [pageId] (RTC R3: live operations on other pages integrate several times a
     * second, and must not make every open editor read its page again). Default: all of them.
     */
    fun rebasesOf(pageId: PageId): Flow<Unit> = rebases

    /**
     * Operations committed on this device that wrote [pageId]'s page row or blocks (one of its blocks moved away
     * included). An embed's source editor follows them (docs/embeds.md §2.3), since its page is edited by other editors.
     */
    fun commitsOf(pageId: PageId): Flow<Unit> = kotlinx.coroutines.flow.emptyFlow()

    /** Live embed blocks that may embed [pageId] (the source's "Embedded in" bracket, docs/embeds.md §3.3). */
    suspend fun embedBlocksOf(pageId: PageId): List<Block> = emptyList()

    /** Deleted blocks of [pageId] that had a canvas placement: their last places (docs/canvas.md §2.5). */
    suspend fun deletedCanvasBlocksOf(pageId: PageId): List<Block> = emptyList()
}

/** [EditorStore] over the app's [HikiStore]. */
class HikiEditorStore(private val store: HikiStore) : EditorStore {
    override val deviceId: DeviceId get() = store.deviceId

    override val textClocks: TextClocks get() = store.writer.textClocks

    override suspend fun loadBlocks(pageId: PageId): List<Block> = store.loadBlocks(pageId)

    override suspend fun loadPage(pageId: PageId): Page? = store.stateView.page(pageId)

    // The editor's full-text writes become deltas of this device's ids (docs/rtc.md §2.4, the client rule).
    override fun enqueue(changes: List<Change>): Deferred<SubmitResult> = store.writer.enqueue(changes, fullTextAsDeltas = true)

    override fun enqueue(changes: List<Change>, staleTextFallback: List<Change>?): Deferred<SubmitResult> =
        store.writer.enqueue(changes, fullTextAsDeltas = true, staleTextFallback = staleTextFallback)

    override suspend fun awaitIdle() = store.awaitIdle()

    override val undoRunner: UndoTransactionRunner get() = store.writer

    override val rebases: Flow<Unit> = store.writer.events.filter { it is StoreEvent.Rebased }.map { }

    override fun rebasesOf(pageId: PageId): Flow<Unit> =
        store.writer.events.filter { event -> event is StoreEvent.Rebased && mayConcern(event, pageId) }.map { }

    override suspend fun embedBlocksOf(pageId: PageId): List<Block> = (store as? io.hiki.storage.SqliteHikiStore)?.loadEmbedBlocksOf(pageId).orEmpty()

    override suspend fun deletedCanvasBlocksOf(pageId: PageId): List<Block> =
        store.stateView.blocksOfPage(pageId).filter { it.deleted && it.canvas != null }

    override fun commitsOf(pageId: PageId): Flow<Unit> =
        store.writer.events.filter { event ->
            event is StoreEvent.OperationCommitted && event.rowWrites.any { write ->
                val after = write.after
                (after is io.hiki.core.model.Page && after.id == pageId) || (after as? Block)?.pageId == pageId || (write.before as? Block)?.pageId == pageId
            }
        }.map { }

    companion object {
        /**
         * False only when [event] provably wrote nothing but blocks of other pages (a live operation elsewhere): every
         * touched row is a block whose row afterwards is on another page. Anything else (a large feed, a removal, a
         * page or schema row, a deleted block of unknown page) may concern [pageId].
         */
        fun mayConcern(event: StoreEvent.Rebased, pageId: PageId): Boolean {
            val touched = event.touched ?: return true
            if (event.removedIds.isNotEmpty() || event.removedScopes.isNotEmpty() || event.accessChanged) return true
            // A block that moved away from the page: its before-image is on the page.
            if ((event.pulled + event.reapplied).any { write -> (write.before as? Block)?.pageId == pageId }) return true
            return touched.values.any { row -> row !is Block || row.pageId == pageId }
        }
    }
}
