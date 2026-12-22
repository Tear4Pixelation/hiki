package io.hiki.app.iterations

import androidx.compose.runtime.staticCompositionLocalOf
import io.hiki.core.iterations.ChangeCounts
import io.hiki.core.iterations.IterationId
import io.hiki.core.iterations.IterationKind
import io.hiki.core.iterations.PageDiff
import io.hiki.core.iterations.Snapshot
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import kotlinx.coroutines.flow.Flow

/** Who saved an iteration; an agent shows as "Claude (agent) · Jan's agent" ([ownerName]). */
data class IterationAuthor(val id: String, val displayName: String, val isAgent: Boolean = false, val ownerName: String? = null) {
    val shownName: String get() = if (isAgent && ownerName != null) "$displayName · $ownerName's agent" else displayName
}

/** Where a row is in its life (§7.5). */
sealed interface IterationState {
    /** Confirmed by the server. */
    data object Saved : IterationState

    /** Saved on this device, in the outbox: "Waiting to sync" (`schedule` icon). Edit message and Cancel only. */
    data object Waiting : IterationState

    /** The server refused it ("Couldn't save: *reason*", Dismiss = [IterationsBackend.dismissFailed]). */
    data class Failed(val reason: String) : IterationState
}

/** One row of the Iterations list. */
data class IterationEntry(
    val id: IterationId,
    val pageId: PageId,
    /** Never blank: typed by the person (Manual) or generated (automatic kinds, "v2.3" for Published). */
    val message: String,
    /** The publish note (Published only). */
    val body: String? = null,
    val kind: IterationKind,
    val author: IterationAuthor,
    /** Server time once saved; the device's time while [IterationState.Waiting]. */
    val createdAt: Long,
    /** Changes against the previous iteration ("4 changes"); zero while waiting. */
    val counts: ChangeCounts,
    /** Its own size (all its objects), for the footer "12 iterations · 84 KB" use [IterationList.totalBytes]. */
    val byteSize: Long,
    /** Automatic kinds only: Keep is on (never expires). */
    val kept: Boolean = false,
    /** Automatic kinds (and unpublished ones) not kept: when the retention job removes it. */
    val expiresAt: Long? = null,
    /**
     * A [IterationKind.Published] iteration whose published version was deleted: show the label "Unpublished" instead
     * of "Published"; it behaves like an automatic one (Keep / Don't keep, expires, deletable). Added 2026-12-11.
     */
    val unpublished: Boolean = false,
    /** "Restored from *Draft for review*": the iteration a restore brought back, on the restore's next save. */
    val restoredFrom: IterationId? = null,
    val restoredFromMessage: String? = null,
    /** "Moved from *workspace*" after a move across workspaces. */
    val movedFrom: String? = null,
    val state: IterationState = IterationState.Saved,
    /** Its snapshot is cached on this device: View/Compare/Restore/Copy work offline. */
    val availableOffline: Boolean,
    val canEditMessage: Boolean,
    /** False for Published ("Delete the published version first") and without author / Full access. */
    val canDelete: Boolean,
)

/** The caller's rights on one page's iterations (§13). */
data class IterationRights(
    /** View on the page: see the list, view, compare, copy to new page. */
    val canView: Boolean,
    /** Edit: save, restore, keep/unkeep. */
    val canEdit: Boolean,
    /** Full access: edit message and delete anyone's. */
    val fullAccess: Boolean,
)

/** The server's support (§7.5 "Needs a newer server"). */
enum class IterationsAvailability { Available, NeedsNewerServer, Unknown }

/** Everything the Iterations panel shows, live. */
data class IterationList(
    val pageId: PageId,
    /** Newest first; pending ([IterationState.Waiting]) ones on top. */
    val entries: List<IterationEntry>,
    /** Sum of the page's iterations' unique bytes ("12 iterations · 84 KB"). */
    val totalBytes: Long,
    val rights: IterationRights,
    val availability: IterationsAvailability,
    /** False while offline (the footer's sync line; rows without [IterationEntry.availableOffline] dim). */
    val online: Boolean,
)

/** The Now row (§4) and the Save dialog's "what changed since the last iteration" (§3). */
sealed interface NowState {
    /** Not computed yet (the latest snapshot is being fetched). */
    data object Loading : NowState

    /** No iteration yet: everything is new; Compare disabled. */
    data object NoIterations : NowState

    /** [since] = the latest saved iteration; [diff] = latest → now ([PageDiff.isEmpty]: "No changes since …"). */
    data class Changes(val since: IterationEntry, val diff: PageDiff) : NowState

    /** The latest snapshot isn't cached and we're offline: counts unknown, Compare disabled. */
    data class Unavailable(val since: IterationEntry) : NowState
}

/** An old iteration, ready for the read-only view (§5). Already redacted for the caller. */
data class IterationView(
    val entry: IterationEntry,
    val snapshot: Snapshot,
    /** Frozen rows / property values left out for this reader (shown as a count, §13). */
    val hiddenCount: Int = 0,
)

/** One side of a comparison. */
sealed interface IterationRef {
    data object Now : IterationRef

    data class Of(val id: IterationId) : IterationRef
}

/** What [IterationsBackend.diff] answers: [diff] from [from] to [to]. */
data class IterationComparison(val from: IterationRef, val to: IterationRef, val diff: PageDiff)

/** What can be restored (§9). */
sealed interface RestoreTarget {
    /** The whole page; [rowValues]: also restore values of changed rows ("Also restore values of 3 changed rows"). */
    data class Page(val rowValues: Boolean = false) : RestoreTarget

    /** One block: its old text and kind, at its old place if it was removed. */
    data class Block(val blockId: BlockId) : RestoreTarget

    /** One property value of the page ([path] = `SnapshotProperty.path`). Computed ones can't be restored. */
    data class Property(val path: String) : RestoreTarget

    /**
     * One database row: changed → its stored values ("Restore values"); removed → out of the trash, else (deleted
     * forever) a new page with the title and values ("Restore row").
     */
    data class Row(val databaseBlockId: BlockId, val rowPageId: PageId) : RestoreTarget
}

/**
 * A restore's answer, for the snackbar "Restored *Draft for review*" · Undo. The restore is ONE undo group labelled
 * "Restore iteration" in the page's undo scope (`UndoScope.OnPage(pageId)`), so the editor's Ctrl+Z undoes it too;
 * the snackbar's Undo calls [IterationsBackend.undoRestore] with this.
 */
data class RestoreResult(
    val pageId: PageId,
    val restored: IterationId,
    /** The message of [restored], for the snackbar. */
    val message: String,
    /** The automatic "Before restoring" iteration saved first (null for one block / one value / one row restores). */
    val beforeRestore: IterationId?,
    /** False when the snapshot already matched the page: nothing was written (snackbar "Already the same"). */
    val changed: Boolean,
    /** Rows skipped because the caller can't edit them ("2 rows skipped: you can't edit them"). */
    val rowsSkipped: Int = 0,
    /** Saved views that changed since and are never restored (§8.1): their names, for the dialog's/snackbar's note. */
    val savedViewsNotRestored: List<String> = emptyList(),
    /** Opaque to the UI: what [IterationsBackend.undoRestore] needs. */
    val undoToken: String,
)

/** Every call's answer: never throws for a refusal or a missing connection. */
sealed interface IterationCall<out T> {
    data class Ok<T>(val value: T) : IterationCall<T>

    /** [message] is UI-ready ("You can't edit this page.", "Connect to view this iteration."). */
    data class Refused(val message: String, val reason: RefusalReason = RefusalReason.Other) : IterationCall<Nothing>
}

enum class RefusalReason { NoAccess, Offline, NeedsNewerServer, NotFound, InvalidMessage, TooMany, Other }

/** Change notifications: the panel and the read-only view react (e.g. a row turned from Waiting into Saved). */
sealed interface IterationEvent {
    val pageId: PageId

    data class Saved(override val pageId: PageId, val id: IterationId) : IterationEvent

    data class SaveFailed(override val pageId: PageId, val id: IterationId, val reason: String) : IterationEvent

    data class Changed(override val pageId: PageId, val id: IterationId) : IterationEvent

    data class Deleted(override val pageId: PageId, val id: IterationId) : IterationEvent

    data class Restored(override val pageId: PageId, val result: RestoreResult) : IterationEvent
}

/** The iterations of the pages of one workspace, as the signed-in caller. */
interface IterationsBackend {
    /** The page's list, live: feed rows + pending outbox saves + offline availability + rights. */
    fun iterations(pageId: PageId): Flow<IterationList>

    /** The Now row / Save dialog state, live (recomputed as the page or the list changes; debounced). */
    fun now(pageId: PageId): Flow<NowState>

    /** Every change to any page's iterations in this workspace. */
    val events: Flow<IterationEvent>

    /**
     * Saves an iteration (`page.saveIteration`, queued in the outbox after the page's pending edits; works offline).
     * [message] is required: blank → Refused(InvalidMessage). Ok as soon as it is queued; the row shows Waiting until
     * the server confirms ([IterationEvent.Saved]).
     */
    suspend fun save(pageId: PageId, message: String): IterationCall<IterationId>

    /** The snapshot for the read-only view: from the cache, else fetched (Refused(Offline) when not cached). */
    suspend fun read(pageId: PageId, id: IterationId): IterationCall<IterationView>

    /** Any two, or one against now ([IterationRef.Now] = this device's current state of the page). */
    suspend fun diff(pageId: PageId, from: IterationRef, to: IterationRef): IterationCall<IterationComparison>

    /**
     * Restores (§9). For [RestoreTarget.Page] an automatic "Before restoring" iteration is saved first (same outbox
     * batch), then one undo group. Works offline when the snapshot is cached (ordinary operations, queued).
     */
    suspend fun restore(pageId: PageId, id: IterationId, target: RestoreTarget): IterationCall<RestoreResult>

    /** The snackbar's Undo of [restore] (the same as Ctrl+Z on that page right after it). */
    suspend fun undoRestore(result: RestoreResult): IterationCall<Unit>

    /** A sibling page "*Title* (*message*)" with the snapshot's blocks (new ids), title and own values. */
    suspend fun copyToNewPage(pageId: PageId, id: IterationId): IterationCall<PageId>

    /** The author or Full access; also on a Waiting row (rewrites the queued operation). */
    suspend fun editMessage(id: IterationId, message: String): IterationCall<Unit>

    /** The author or Full access; never a Published one. */
    suspend fun delete(id: IterationId): IterationCall<Unit>

    /** Automatic kinds only, Edit. */
    suspend fun setKept(id: IterationId, kept: Boolean): IterationCall<Unit>

    /** A Waiting row's "Don't save": removes the operation from the outbox (Refused once it was sent). */
    suspend fun cancelPending(id: IterationId): IterationCall<Unit>

    /** A Failed row's Dismiss. */
    suspend fun dismissFailed(id: IterationId)

    /** A shareable link to the read-only view (`?iteration=<id>`). */
    fun link(pageId: PageId, id: IterationId): String
}

/** The open workspace's iterations; null: no iterations UI. */
val LocalIterationsBackend = staticCompositionLocalOf<IterationsBackend?> { null }
