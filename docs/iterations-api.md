# Iterations: the app-facing seam

> Status: **seam, 2026-12-11** (backend agent). The UI builds against this with a TEMPORARY stub; the backend
> implements it. Design: [iterations.md](iterations.md) (all ★ decisions approved, except decision 3: the message is
> **required**). Progress: [iterations-progress.md](iterations-progress.md).
>
> **Changes after the first commit** are listed here, newest first:
>
> - 2026-12-11 (user decision): a deleted published version keeps its iteration as **"Unpublished"**:
>   `IterationEntry.unpublished` (default false) → show "Unpublished" instead of "Published"; it then behaves like an
>   automatic one (Keep / Don't keep, `expiresAt` 90 days from unpublishing, deletable). The row has
>   `PageIterationRow.unpublishedAt` (optional) and `published` / `automatic` / `retentionFrom` helpers; the kind
>   stays `published` (no new enum value, so older decoders keep working). Restoring the version makes it Published
>   again (system operation `iteration.setPublished`).
> - 2026-12-11: `SnapshotProperty.position` (a list element's order key, optional) added for restore.

Two layers:

1. **Core models** (`io.hiki.core.iterations`, `core/src/commonMain/kotlin/io/hiki/core/iterations/`): the snapshot an
   old iteration renders from, and the diff. Pure data, `@Serializable`, shared by app, server and MCP.
2. **The app seam** `IterationsBackend` (`io.hiki.app.iterations`,
   `app/src/commonMain/kotlin/io/hiki/app/iterations/IterationsBackend.kt`): what the UI calls. One per open workspace
   (next to its `CommentsRepository`), provided as `LocalIterationsBackend`; null = no iterations UI (local-only
   stores, previews). Implemented by `StoreIterationsBackend` (same package).

The UI stub copies both files verbatim (the core file into its own `core/.../iterations/` or, if it prefers to keep
the stub in the app, into the same package names) and replaces them with the real ones on merge.

Timestamps are epoch milliseconds (`Long`), as in the comments seam.

## 1. Core models (`io.hiki.core.iterations`)

File `IterationModel.kt`:

```kotlin
package io.hiki.core.iterations

import io.hiki.core.canvas.PageLayout
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import kotlinx.serialization.Serializable
import kotlin.jvm.JvmInline

/** An iteration's id: a UUIDv7 made by the device that saves it (like other ids). */
@Serializable
@JvmInline
value class IterationId(val value: String) {
    override fun toString(): String = value
}

/** What made an iteration (§3). Only [Manual] has a message the person typed; the others get a generated one. */
@Serializable
enum class IterationKind {
    Manual,
    /** Publishing saved it (§12); message = the version label, body = the publish note. Kept until deleted. */
    Published,
    /** Saved automatically before a restore (§9). Removed after 90 days unless kept. */
    BeforeRestore,
    /** Saved automatically before an agent's `update_page` that replaces or deletes > 10 blocks (§17 Q6). 90 days. */
    Agent,
    ;

    /** Automatic kinds expire after 90 days unless kept (§14); the row menu shows Keep / Don't keep only for these. */
    val automatic: Boolean get() = this == BeforeRestore || this == Agent
}

/** Limits the UI enforces too (the server refuses beyond them). */
object IterationLimits {
    /** The message: required (not blank after trim), one line, at most this many characters. */
    const val MAX_MESSAGE_LENGTH: Int = 500
    const val MAX_ITERATIONS_PER_PAGE: Int = 1_000
    const val AUTOMATIC_RETENTION_DAYS: Int = 90
    const val MAX_ROWS_PER_DATABASE: Int = 2_000
    const val MAX_ROWS_PER_ITERATION: Int = 10_000

    /** The message as stored: trimmed, line breaks turned into spaces; null when it is blank (Save stays disabled). */
    fun normalizeMessage(message: String): String?
}

/** Change counts shown on a row ("4 changes") and in the Now row ("5 changes since …"). */
@Serializable
data class ChangeCounts(val changed: Int = 0, val added: Int = 0, val removed: Int = 0) {
    val total: Int get() = changed + added + removed
}

// ------------------------------------------------------------------------------------------------ the snapshot

/**
 * A page as an iteration saved it (§2.2): materialized values only, never CRDT state. Already redacted for the reader
 * when it comes from [io.hiki.app.iterations.IterationsBackend.read]. [format] lets later builds add fields; readers
 * ignore unknown ones.
 */
@Serializable
data class Snapshot(
    val format: Int = FORMAT,
    val pageId: PageId,
    val title: String,
    val layout: PageLayout = PageLayout.Document,
    /** The page's types at that time (name as it was). */
    val types: List<SnapshotType> = emptyList(),
    /** The page's own property values (top-level and nested), in display order. */
    val properties: List<SnapshotProperty> = emptyList(),
    /** Every block, in page order. */
    val blocks: List<SnapshotBlock> = emptyList(),
    /** Subpages at that time: ids and titles only (content only with a later scope). */
    val subpages: List<SnapshotSubpage> = emptyList(),
    /** One frozen row table per database block (§8.2), keyed by the database block's id. */
    val databases: List<SnapshotDatabase> = emptyList(),
    /** The server sequence the snapshot reflects ("Includes changes up to …" uses [capturedAt]). */
    val atSequence: Long = 0,
    val capturedAt: Long = 0,
) {
    companion object { const val FORMAT: Int = 1 }
}

@Serializable
data class SnapshotType(val typeId: String, val name: String)

/**
 * One property value of the page. [path] is the value's path in `ValuePath` text form (what `value.set` takes);
 * [raw] is the stored `PropertyValue` as JSON (null: empty), [display] what the live page would show then.
 * [computed]: a formula or rollup result (shown with ƒ, never restored).
 */
@Serializable
data class SnapshotProperty(
    val path: String,
    val propertyId: String?,
    val name: String,
    /** The property's kind name at that time ("text", "select", "date", "formula", …). */
    val kind: String,
    val raw: String?,
    val display: String,
    val computed: Boolean = false,
    /** A list element's order key (`FractionalIndex` text); null for other values. */
    val position: String? = null,
)

/** One block: id (kept for life, diff and restore match by it), Markdown text, canvas placement on canvas pages. */
@Serializable
data class SnapshotBlock(
    val id: BlockId,
    val text: String,
    /** `Block.canvas` as it was: a `CanvasPlacement` as canonical JSON (`CanvasPlacement` decodes it); null = none. */
    val canvas: String? = null,
)

@Serializable
data class SnapshotSubpage(val pageId: PageId, val title: String)

/** A database block's frozen rows (§8.2): every row of its query before view filters, capped. */
@Serializable
data class SnapshotDatabase(
    val blockId: BlockId,
    val columns: List<SnapshotColumn>,
    val rows: List<SnapshotRow>,
    /** Rows the query had beyond the caps ("Rows not captured: 12,431 rows"). */
    val rowsNotCaptured: Int = 0,
    /** Rows left out for this reader (they can't view the row page now, §13). Only set on redacted snapshots. */
    val rowsHidden: Int = 0,
)

@Serializable
data class SnapshotColumn(val key: String, val name: String, val kind: String, val computed: Boolean = false)

@Serializable
data class SnapshotRow(
    val pageId: PageId,
    val title: String,
    /** By [SnapshotColumn.key]. */
    val cells: Map<String, SnapshotCell> = emptyMap(),
)

/** One frozen cell: [raw] = the stored `PropertyValue` JSON (null: empty), [display] = its text then. */
@Serializable
data class SnapshotCell(val raw: String?, val display: String, val computed: Boolean = false)

// ------------------------------------------------------------------------------------------------ the diff

/** `IterationDiff.diff(old, new)` (core, pure): everything the inline diff view and the summary line need (§6). */
@Serializable
data class PageDiff(
    val title: TextDiff?,
    /** In the new state's order; removed blocks sit where they were (after their old predecessor). */
    val blocks: List<BlockDiff>,
    val properties: List<PropertyDiff>,
    val typesAdded: List<SnapshotType> = emptyList(),
    val typesRemoved: List<SnapshotType> = emptyList(),
    val subpagesAdded: List<SnapshotSubpage> = emptyList(),
    val subpagesRemoved: List<SnapshotSubpage> = emptyList(),
    val databases: List<DatabaseDiff> = emptyList(),
    val summary: DiffSummary,
) {
    val isEmpty: Boolean get() = summary.isEmpty
}

/** "4 blocks changed · 1 added · 2 removed · 2 properties · 3 rows". */
@Serializable
data class DiffSummary(
    val blocksChanged: Int = 0,
    val blocksAdded: Int = 0,
    val blocksRemoved: Int = 0,
    val blocksMoved: Int = 0,
    val properties: Int = 0,
    val rows: Int = 0,
    val titleChanged: Boolean = false,
) {
    val isEmpty: Boolean get() = !titleChanged && blocksChanged + blocksAdded + blocksRemoved + blocksMoved + properties + rows == 0
    /** The counts an iteration row shows ("4 changes"). */
    val counts: ChangeCounts get() = ChangeCounts(
        changed = blocksChanged + blocksMoved + properties + rows + (if (titleChanged) 1 else 0),
        added = blocksAdded,
        removed = blocksRemoved,
    )
}

/** A word-level text diff: the spans in reading order; [WordSpan.Kind.Same] runs are unchanged. */
@Serializable
data class TextDiff(val spans: List<WordSpan>)

@Serializable
data class WordSpan(val text: String, val kind: Kind) {
    enum class Kind { Same, Inserted, Deleted }
}

@Serializable
sealed interface BlockDiff {
    val blockId: BlockId

    @Serializable
    data class Unchanged(val block: SnapshotBlock) : BlockDiff { override val blockId: BlockId get() = block.id }

    @Serializable
    data class Added(val block: SnapshotBlock) : BlockDiff { override val blockId: BlockId get() = block.id }

    /** [after]: the block it followed in the old state (null: it was first); where to put it back. */
    @Serializable
    data class Removed(val block: SnapshotBlock, val after: BlockId?) : BlockDiff { override val blockId: BlockId get() = block.id }

    /**
     * Matched by id and different. [text] null when only kind/canvas/position changed. [oldKind]/[newKind] are
     * `BlockKind` names when the kind changed ("Paragraph → Heading 2"). [moved]: its place among the other blocks
     * changed beyond what inserts explain. [canvas]: "Moved", "Resized", "Restyled" labels on canvas pages.
     */
    @Serializable
    data class Changed(
        val old: SnapshotBlock,
        val new: SnapshotBlock,
        val text: TextDiff?,
        val oldKind: String? = null,
        val newKind: String? = null,
        val moved: Boolean = false,
        val canvas: Set<CanvasChange> = emptySet(),
    ) : BlockDiff { override val blockId: BlockId get() = new.id }
}

@Serializable
enum class CanvasChange { Moved, Resized, Restyled }

/** "Status: Draft → In review"; [old] null = added, [new] null = removed. */
@Serializable
data class PropertyDiff(val path: String, val name: String, val old: SnapshotProperty?, val new: SnapshotProperty?) {
    val computed: Boolean get() = (new ?: old)?.computed == true
}

/** A database block's changes (§8.4): its setup as readable lines and its changed rows only. */
@Serializable
data class DatabaseDiff(
    val blockId: BlockId,
    /** "View *Board*: grouped by Status → by Owner", "Column *Due* added", "Filter changed: … → …". */
    val setup: List<String>,
    val rows: List<RowDiff>,
) {
    val rowsChanged: Int get() = rows.count { it is RowDiff.Changed }
    val rowsAdded: Int get() = rows.count { it is RowDiff.Added }
    val rowsRemoved: Int get() = rows.count { it is RowDiff.Removed }
}

@Serializable
sealed interface RowDiff {
    val pageId: PageId

    @Serializable
    data class Added(val row: SnapshotRow) : RowDiff { override val pageId: PageId get() = row.pageId }

    /** [reason] when known (filled in by the backend when the newer side is "now"). */
    @Serializable
    data class Removed(val row: SnapshotRow, val reason: RemovedReason? = null) : RowDiff { override val pageId: PageId get() = row.pageId }

    @Serializable
    data class Changed(val old: SnapshotRow, val new: SnapshotRow, val cells: List<CellDiff>) : RowDiff { override val pageId: PageId get() = new.pageId }
}

@Serializable
enum class RemovedReason { InTrash, NoLongerMatches, DeletedForever }

@Serializable
data class CellDiff(val column: SnapshotColumn, val old: SnapshotCell?, val new: SnapshotCell?)
```

## 2. The app seam (`io.hiki.app.iterations`)

File `IterationsBackend.kt`:

```kotlin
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
    /** Automatic kinds not kept: when the retention job removes it. */
    val expiresAt: Long? = null,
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
```

## 3. What the UI does with it (notes)

- **Save dialog:** `now(pageId)` gives the counts and "Review changes" (`NowState.Changes.diff`); Save disabled while
  `IterationLimits.normalizeMessage(text) == null`; when `diff.isEmpty`, Save reads "Save anyway" (it still saves).
- **Now row:** `NowState.Changes` → "5 changes since *message*" (`diff.summary.counts.total`); Compare =
  `diff(pageId, Of(since.id), Now)`.
- **Read-only view:** render `IterationView.snapshot.blocks` with the editor in read-only mode; database blocks show
  `snapshot.databases[blockId]` frozen rows ("As of …" = `snapshot.capturedAt`); embeds stay live (labelled).
- **Restore dialog** for a page with database rows: the count for "Also restore values of N changed rows" is
  `diff(pageId, Of(id), Now)` → `databases.sumOf { it.rowsChanged }` (the backend has it from the same diff).
- **Offline:** `IterationEntry.availableOffline == false` and `IterationList.online == false` → dimmed row, "Not
  available offline"; `read` answers `Refused(…, Offline)`.
- **Old server:** `IterationList.availability == NeedsNewerServer` → the ⋮ items disabled with "Needs a newer server".

## 4. Server routes (for MCP and thin clients; the app uses the seam above)

- `GET  /api/v1/w/{workspaceId}/pages/{pageId}/iterations` → list (JSON rows as the feed has them)
- `GET  /api/v1/w/{workspaceId}/pages/{pageId}/iterations/{iterationId}` → the redacted `Snapshot` (gzip, ETag = manifest hash)
- `GET  /api/v1/w/{workspaceId}/pages/{pageId}/iterations/{a}/diff?to={b|now}` → `PageDiff`
- `POST /api/v1/w/{workspaceId}/pages/{pageId}/iterations/{iterationId}/restore` → MCP; saves "Before restoring" first

Older servers answer 404 → `IterationsAvailability.NeedsNewerServer`.
## UI notes (UI agent, 2026-12-11)

Mismatches and choices found while building the UI against this seam; none blocks it.

- **Delete has no undo**: the UI asks first (confirm dialog) and its snackbar has no Undo.
- **`SnapshotDatabase` has no name**: frozen tables and database changes are headed "Database".
- **`DatabaseDiff` has no columns or unchanged count**: the UI takes the columns from the older snapshot's table (or
  the changed cells) and counts unchanged rows as old rows − changed/removed ones.
- **`TextDiff` spans are over raw Markdown**: the UI drops block syntax (`# `, `- `, `> `) per side and inline marks
  before showing words (`DiffText.shownSpans`); a word diff over shown text would be simpler for clients.
- **`copyToNewPage`**: the TEMPORARY fake refuses it; the UI shows the snackbar "Copied to a new page" · Open on Ok.
- **Restore of a block needs the open page's editor** in the fake; `StoreIterationsBackend` should keep "one undo step"
  through the editor when the page is open (docs/iterations.md §9), otherwise the editor's undo won't see it.
