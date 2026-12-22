package io.hiki.core.operations

import io.hiki.core.model.DeviceId
import io.hiki.core.model.OperationId
import io.hiki.core.serialization.IsoInstantSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Instant

/** Protocol constants shared by clients and server. */
object CoreProtocol {
    /**
     * Bumped whenever change kinds are added or a kind's meaning changes (§1.4). Clients send it in the
     * `Hiki-Ops-Version` header; the feed's access line carries the server's value as `serverOpsVersion`.
     */
    const val OPS_VERSION: Int = 27 // 27: iterations (docs/iterations.md §7, §15, approved 2026-12-11: page.saveIteration, iteration.edit/delete/keep; row kind pageIteration, left out of feeds of OPS < 27; FEED_COMPATIBLE_SINCE stays 21); 26: canvas (docs/canvas.md §2, C1, approved 2026-12-04: Page.layout and page.create's layout; Block.canvas and canvas.set, per-field last writer wins; relayed live only to OPS-26 sockets; cursors of older clients are marked and replaced on upgrade; FEED_COMPATIBLE_SINCE stays 21); 25: block moves (docs/rtc-r5.md §5, R5.4, approved 2026-11-28: block.split and block.merge move characters with their ids between blocks; the server routes late deltas to where the characters went (text_moves); seed and ~diff ids that move are qualified with their source block; relayed live only to OPS-25 sockets; FEED_COMPATIBLE_SINCE stays 21); 24: live titles (docs/rtc-r5.md §6, R5.3, approved 2026-11-28: page.titleDelta; Page.titleState and titleVersion; page.rename applies as a diff of the author's ~diff replica; feed cursors of older clients are marked and replaced on upgrade); 23: epoch reset (docs/rtc-r5.md §3, R5.2: the server-only block.reseed; Block.reseededAt; a delta of an older epoch is translated by the server; a text write past the state-size limit is applied and reset in the same commit instead of rejected; FEED_COMPATIBLE_SINCE stays 21); 22: comments (docs/comments.md §8: comment.create, reply, edit, delete, restore, deleteThread, resolve, react, reanchor; the row kinds commentThread and comment in the page's scope; block.move carries its threads; approved 2026-11-27); 21: block.textDelta and Block.textState (docs/rtc.md R2: character-level text merging; block.editText applies as a diff delta; the feed header gains feedCompatibleSince; block.delete may carry `seen`); 20: group sorts (databases.md D2.1, decided 2026-11-25: a `.sort(…)` right after `.group(…)` sorts the groups, a row sort goes before the group; after `.group(…)` everything is about the groups (2026-11-25: a `.where(…)` after it filters groups); the server rewrites stored `.group(k).sort(s)` row sorts to `.sort(s).group(k)` and `.group(k).where(c)` row wheres to `.where(c).group(k)`, ServerGroupSortRewrites; no new change kinds); 19: moves across workspaces (docs/move-across-workspaces.md: rejection reasons `moving` (retryable, never stored) and `moved`; reserved by the user 2026-11-24, 18 is the database-views work); 18: database views (ui-databases.md "View kinds", approved 2026-11-24: ViewConfig.board (BoardOptions: columns, cardSize, emptyColumns) + ViewField.Board; boards from before 18 are converted by the server, docs "Migration (production)"); 17: select choices (docs/properties.md §1.11: property.moveChoice, property.setChoiceColor, property.setChoiceIcon, property.renameChoice; ViewConfig.boardColumnOrder + ViewField.BoardColumnOrder (ui-select.md); SelectChoice.color/icon; a select retype keeps the styles of choices that stay); 16: property access per share (accounts.md A16, 2026-11-21: the pageValues feed scope; value writes need property access Edit; page.addType/removeType/moveType and new own properties need workspace access); 15: page.purge (Delete forever / Empty trash, accounts.md "Trash purging"); 14: row-local versions (accounts.md A18: a confirmed text or value write counts the row's own version up by one instead of taking the server sequence; the row feed replaces pull and snapshot); 13: view.renameSharedField (databases.md G22); 10: formula.rewrite (databases.md G23); 11: saved views + Tag (D11, merged first); 12: computed properties (D5: value type `computed`, property.setFormula, property.releaseValues); 2: M6 properties and types (docs/properties.md §2); 3: share keys, previews, tags, type deletion; 4: property.renameWithValues; 5: type editor (type.createDescription, page.copyBlocks, Page.descriptionOf); 6: subproperties and preview names (property.createChild, property.setPreviewName); 7: groups are containers (property.nestValues; an explicit empty written to a group is stored as the group; a Group property is never created "may be empty"); 8: databases M7 (database.set); 9: late writes after a conversion to Group (property.setNestedInto; a value.set of the old kind at a converted group goes into its subproperty)

    /**
     * The lowest [OPS_VERSION] that can store this build's feed rows faithfully (docs/rtc.md §3): the feed header's
     * `feedCompatibleSince`. A client refuses a feed only if this is above its own [OPS_VERSION], so later additive
     * changes (new optional fields, new kinds only newer writers use) need not block older clients again. Raised only
     * when rows change in a way an older client would store wrongly; 21 since `Block.textState` (an OPS-20 client
     * would drop it and corrupt the text CRDT). Comments (OPS 22) did not raise it: the server leaves comment rows out
     * of an older client's feed ([COMMENTS_OPS_VERSION]), since an OPS-21 client ends its sync on a line it doesn't know.
     */
    const val FEED_COMPATIBLE_SINCE: Int = 21

    /** The first [OPS_VERSION] whose clients receive comment rows (docs/comments.md §8). */
    const val COMMENTS_OPS_VERSION: Int = 22

    /**
     * The first [OPS_VERSION] with live titles (docs/rtc-r5.md §6): `page.titleDelta`, `Page.titleState` and
     * `titleVersion`. Older clients store page rows without the title state (harmless: they only write `page.rename`,
     * which the server applies as a diff), so a feed cursor issued to one is marked and a newer client presenting it gets
     * the whole state again; `page.titleDelta` is relayed live only to sockets whose `hello` said at least this.
     */
    const val LIVE_TITLES_OPS_VERSION: Int = 24

    /**
     * The first [OPS_VERSION] with block moves (docs/rtc-r5.md §5): `block.split` and `block.merge`. No row field is new
     * (older clients read moved blocks as ordinary states), so nothing is sealed; an operation with a move is relayed
     * live only to sockets whose `hello` said at least this, older ones get the feed nudge.
     */
    const val MOVES_OPS_VERSION: Int = 25

    /**
     * The first [OPS_VERSION] with canvases (docs/canvas.md §2): `Page.layout`, `Block.canvas` and `canvas.set`. Older
     * clients ignore both fields (they show a canvas as a column of its blocks, §2.6), so a feed cursor issued to one is
     * marked and a newer client presenting it gets the whole state again; `canvas.set` is relayed live only to sockets
     * whose `hello` said at least this.
     */
    const val CANVAS_OPS_VERSION: Int = 26

    /**
     * The first [OPS_VERSION] with iterations (docs/iterations.md §7.7): `page.saveIteration` and friends, and the
     * `pageIteration` row kind. Feeds of older clients leave those rows out (an older client ends its sync on a line it
     * doesn't know), like comments ([COMMENTS_OPS_VERSION]); their own edits are captured normally (server-side).
     */
    const val ITERATIONS_OPS_VERSION: Int = 27

    /** Envelope format of [Operation]; reserved for envelope changes. */
    const val FORMAT_VERSION: Int = 1

    const val OPS_VERSION_HEADER: String = "Hiki-Ops-Version"
}

/**
 * An ordered list of [changes], applied atomically (all or none) with one server sequence (docs/operations.md §1.1).
 */
@Serializable
data class Operation(
    /** Envelope format, see [CoreProtocol.FORMAT_VERSION]. */
    val formatVersion: Int = CoreProtocol.FORMAT_VERSION,
    /** UUIDv7, globally unique, the idempotency key. */
    val operationId: OperationId,
    /** Stable random id per install. */
    val deviceId: DeviceId,
    /** Strictly increasing per device, no gaps, starting at 1. */
    val deviceSequence: Long,
    /** Informational only, never used for ordering. Used as the provisional "deleted at" of a local delete. */
    @Serializable(with = IsoInstantSerializer::class)
    val createdAt: Instant,
    /** 1..[OperationLimits.MAX_CHANGES_PER_OPERATION] changes. */
    val changes: List<Change>,
) {
    /** True if any change is of a kind this build does not know; such an operation is never applied (§1.4). */
    val hasUnknownChanges: Boolean get() = changes.any { it is Change.Unknown }
}

/** An operation as ordered and confirmed by the server. */
@Serializable
data class ConfirmedOperation(
    /** Global, gap-free, assigned by the server. */
    val serverSequence: Long,
    /** Server clock; used for "deleted at" in the trash. */
    @Serializable(with = IsoInstantSerializer::class)
    val receivedAt: Instant,
    /** Set by the server from auth (multi-user later), never by the client. */
    val authorId: String? = null,
    val operation: Operation,
)

/** The JSON configurations of the operation format (§1.4). */
object HikiJson {
    /** Clients decode leniently: fields added by newer versions are ignored. */
    val client: Json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    /** The server decodes strictly: unknown fields are an error. */
    val server: Json = Json {
        ignoreUnknownKeys = false
        encodeDefaults = true
    }
}
