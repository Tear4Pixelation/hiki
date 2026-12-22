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
    @kotlinx.serialization.SerialName("manual")
    Manual,
    /** Publishing saved it (§12); message = the version label, body = the publish note. Kept until deleted. */
    @kotlinx.serialization.SerialName("published")
    Published,
    /** Saved automatically before a restore (§9). Removed after 90 days unless kept. */
    @kotlinx.serialization.SerialName("beforeRestore")
    BeforeRestore,
    /** Saved automatically before an agent's `update_page` that replaces or deletes > 10 blocks (§17 Q6). 90 days. */
    @kotlinx.serialization.SerialName("agent")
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
    fun normalizeMessage(message: String): String? {
        val oneLine = message.replace("\r\n", " ").replace('\n', ' ').replace('\r', ' ').trim()
        return oneLine.takeIf { it.isNotEmpty() && it.length <= MAX_MESSAGE_LENGTH }
    }

    /** The generated message of a "Before restoring" iteration. */
    fun beforeRestoringMessage(restoredMessage: String): String = clip("Before restoring “$restoredMessage”")

    /** The generated message of an automatic iteration before an agent's bulk edit. */
    fun agentMessage(agentName: String): String = clip("Before $agentName's edit")

    /** Cuts a generated message to [MAX_MESSAGE_LENGTH] (an ellipsis at the end). */
    fun clip(message: String): String {
        val oneLine = message.replace('\n', ' ').replace('\r', ' ').trim()
        return if (oneLine.length <= MAX_MESSAGE_LENGTH) oneLine else oneLine.take(MAX_MESSAGE_LENGTH - 1) + "…"
    }

    /** An agent's `update_page` replacing or deleting more blocks than this saves an Agent iteration first (§17 Q6). */
    const val AGENT_BULK_EDIT_BLOCKS: Int = 10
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
