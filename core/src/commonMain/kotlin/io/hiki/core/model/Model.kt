package io.hiki.core.model

import io.hiki.core.canvas.PageLayout
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.serialization.IsoInstantSerializer
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.time.Instant

/** The kinds of stored rows; [storageName] is persisted (before-images) and must never change. */
enum class EntityKind(val storageName: String) {
    Page("page"),
    Block("block"),

    /** [TypeDefinition] (docs/properties.md §1.1). */
    Type("type"),

    /** [PropertyDefinition]. */
    Property("property"),

    /** [TypeMembership]: a page implements a type. */
    Membership("membership"),

    /** [PropertyValueRow]: one node of a page's property tree. */
    Value("value"),

    /** [PagePreviewOverride]: a page's own preview choice for one property (ui-properties.md B2). */
    Preview("preview"),

    /** [SavedView]: a shared, named view definition that database blocks refer to (docs/databases.md D11). */
    SavedView("savedView"),

    /** [CommentThreadRow] (docs/comments.md §7), in its page's scope. OPS_VERSION 22. */
    CommentThread("commentThread"),

    /** [CommentRow], in its page's scope. OPS_VERSION 22. */
    Comment("comment"),

    /** [PageIterationRow] (docs/iterations.md §7.4), in its page's scope. OPS_VERSION 27. */
    PageIteration("pageIteration"),
    ;

    companion object {
        fun fromStorageName(name: String): EntityKind =
            entries.firstOrNull { it.storageName == name } ?: throw IllegalArgumentException("Unknown entity kind: $name")
    }
}

/** One stored row (a page or a block). Operations produce [io.hiki.core.operations.RowWrite]s of rows. */
sealed interface Row {
    val entityKind: EntityKind

    /** The row's id as text (the primary key). */
    val entityId: String

    val deleted: Boolean
}

@OptIn(ExperimentalSerializationApi::class)
@Serializable
@SerialName("page")
data class Page(
    val id: PageId,
    val parentId: PageId?,
    val position: FractionalIndex,
    val title: String,
    /**
     * Set on this page only by `page.delete`. Subpages and blocks of a deleted page stay unmarked; they are
     * hidden because an ancestor is deleted (docs/operations.md §6.6).
     */
    override val deleted: Boolean = false,
    /** When the page went to the trash: the server's receive time once confirmed. Null if not deleted. */
    @Serializable(with = IsoInstantSerializer::class)
    val deletedAt: Instant? = null,
    /**
     * Set on a type's hidden description page (a page of kind "type description", ui-types.md T1): the type it
     * describes. Written only by `type.createDescription`, never changed afterwards. Such a page is never in the
     * tree, the trash, search, backlinks or link autocomplete, has no parent and no subpages, and its id is
     * [descriptionPageIdOf] the type. Left out of the JSON when null, so ordinary pages serialize as before.
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val descriptionOf: TypeId? = null,
    /**
     * The title's own count of accepted title writes (create, rename, title delta; row-local like a block's text
     * version), 0 for a page from before OPS_VERSION 24 or a create not confirmed yet (both seed as 1, docs/rtc-r5.md
     * §6). Left out of the JSON when 0, so an older client reads the row as before.
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val titleVersion: Long = 0,
    /**
     * The title's text CRDT state (docs/rtc-r5.md §6, OPS_VERSION 24): base64 of [io.hiki.core.text.TextCodec.encode],
     * materializing to [title]; null for a plain title, whose implicit state is the seed of `(title, titleVersion)`.
     * Left out of the JSON when null.
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val titleState: String? = null,
    /**
     * How the body is laid out (docs/canvas.md §2.1, OPS_VERSION 26): a column of blocks or a canvas. Set only by
     * `page.create`. Left out of the JSON when [PageLayout.Document], so ordinary pages serialize as before and an older
     * client shows a canvas page as a column of its blocks.
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val layout: PageLayout = PageLayout.Document,
) : Row {
    override val entityKind: EntityKind get() = EntityKind.Page
    override val entityId: String get() = id.value

    val isCanvas: Boolean get() = layout == PageLayout.Canvas

    /** True for a type's hidden description page (ui-types.md T1). */
    val isTypeDescription: Boolean get() = descriptionOf != null
}

@Serializable
@SerialName("block")
data class Block(
    val id: BlockId,
    val pageId: PageId,
    val position: FractionalIndex,
    /** Markdown source; the single source of truth for formatting. */
    val text: String,
    /**
     * The block's own count of accepted text writes (create or edit; row-local since OPS_VERSION 14, accounts.md A18;
     * a block confirmed before that counts on from the server sequence it had); 0 if never confirmed.
     */
    val textVersion: Long = 0,
    /** Device that made the last accepted text write; null if never confirmed. Used by the conflict rule (§6.5). */
    val textDeviceId: DeviceId? = null,
    override val deleted: Boolean = false,
    /**
     * The block's text CRDT state (docs/rtc.md §2.2, §3): base64 of [io.hiki.core.text.TextCodec.encode], whose
     * materialized text equals [text]. Null for a plain block, whose implicit state is
     * [io.hiki.core.text.BlockText.seed] `(text, textVersion)` (§2.4). Written by every text write to an existing block
     * since OPS_VERSION 21; left out of the JSON when null, so an older client reads the row as before.
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val textState: String? = null,
    /**
     * The text version an epoch reset gave this block (docs/rtc-r5.md §3.1, OPS_VERSION 23): `block.reseed` dropped the
     * text CRDT state at version `reseededAt − 1` and made it plain at `reseededAt`, so everyone derives the same fresh
     * seed. The stale-base rule ([io.hiki.core.operations.detectTextConflict]) treats a full-text write based on
     * `reseededAt − 1` as current while the block is still at `reseededAt` (the reset changed no text). Null when never
     * reset; left out of the JSON when null, so an older client reads the row as before.
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val reseededAt: Long? = null,
    /**
     * Where the block sits on its canvas page (docs/canvas.md §2.3, OPS_VERSION 26): a [io.hiki.core.canvas.CanvasPlacement]
     * as canonical JSON, written only by `canvas.set`; null for a block without a placement (every block of a document,
     * the "Unplaced" lane of a canvas, §2.6). Left out of the JSON when null.
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val canvas: String? = null,
) : Row {
    override val entityKind: EntityKind get() = EntityKind.Block
    override val entityId: String get() = id.value
}

/** Sibling order: by fractional index, ties broken by id. */
val pageOrder: Comparator<Page> = compareBy<Page> { it.position }.thenBy { it.id.value }
val blockOrder: Comparator<Block> = compareBy<Block> { it.position }.thenBy { it.id.value }
