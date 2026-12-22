package io.hiki.core.model

import io.hiki.core.comments.CommentAuthorRef
import io.hiki.core.iterations.IterationId
import io.hiki.core.iterations.IterationKind
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * One iteration of a page (docs/iterations.md §7.4, §15): the metadata row the feed delivers to everyone who can view
 * the page (OPS_VERSION 27; feeds of older clients leave it out). The snapshot itself is stored on the server as
 * content-addressed objects ([manifestHash]) and fetched on demand.
 *
 * `page.saveIteration` writes it with [capturedAt] 0 and no [manifestHash]: a device's own pending row ("Waiting to
 * sync"). The server's commit fills in the capture fields (counts, sizes, the manifest, [atSequence]) in the same
 * transaction, so a confirmed row always has them. Times are epoch milliseconds.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@SerialName("pageIteration")
data class PageIterationRow(
    val id: IterationId,
    val pageId: PageId,
    val kind: IterationKind,
    /** Never blank (required for Manual, generated for the automatic kinds). */
    val message: String,
    val author: CommentAuthorRef,
    /** The device's time in a pending row, the server's receive time once confirmed. */
    val createdAt: Long,
    /** The publish note (Published only). */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val body: String? = null,
    /** The iteration a restore brought back ("Restored from …"); set on Before-restoring iterations. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val restoredFrom: IterationId? = null,
    /** The server sequence the snapshot reflects; 0 until captured. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val atSequence: Long = 0,
    /** The server's capture time; 0 = not captured yet (pending on a device). */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val capturedAt: Long = 0,
    /** SHA-256 of the manifest object; null until captured. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val manifestHash: String? = null,
    /** Every object the snapshot names (shared ones counted). */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val byteSize: Long = 0,
    /** Objects no earlier iteration of the workspace had when it was saved (the quota counts these). */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val uniqueBytes: Long = 0,
    /** Changes against the previous iteration of the page. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val changed: Int = 0,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val added: Int = 0,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val removed: Int = 0,
    /** Automatic kinds: Keep is on (never expires). */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val keep: Boolean = false,
    /** "Moved from *workspace*": the source workspace's name after a move across workspaces. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val movedFrom: String? = null,
    /** The message's last edit (epoch ms), if edited. */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val editedAt: Long? = null,
    /**
     * A [IterationKind.Published] iteration whose published version was deleted (epoch ms): shown as "Unpublished",
     * an ordinary automatic iteration from then on (90 days from this time unless kept). Null: still published.
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER) val unpublishedAt: Long? = null,
    override val deleted: Boolean = false,
) : Row {
    /** Published and its version still there: only the server deletes it (with the version). */
    val published: Boolean get() = kind == io.hiki.core.iterations.IterationKind.Published && unpublishedAt == null

    /** Expires 90 days after [retentionFrom] unless kept: the automatic kinds and unpublished ones. */
    val automatic: Boolean get() = kind.automatic || unpublishedAt != null

    /** When retention counts from: unpublishing, else saving. */
    val retentionFrom: Long get() = unpublishedAt ?: createdAt

    override val entityKind: EntityKind get() = EntityKind.PageIteration
    override val entityId: String get() = id.value

    /** The server captured it (a confirmed row); false for a device's pending row. */
    val captured: Boolean get() = manifestHash != null
}
