package io.hiki.core.operations

import io.hiki.core.databases.DatabaseField
import io.hiki.core.databases.StoredCode
import io.hiki.core.databases.SavedViewId
import io.hiki.core.databases.ViewField
import io.hiki.core.model.BlockId
import io.hiki.core.model.ChoiceId
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.ordering.FractionalIndex
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * One change inside an [Operation] (docs/operations.md §1.2). Serialized as a JSON object whose `"kind"` field
 * names the subclass. Kind names are stable and must never be renamed; anything that changes meaning is a new kind.
 *
 * Adding a kind: a new subclass with `@SerialName(KIND)`, an entry in [ChangeSerializer.knownKinds], one apply
 * branch, one inverse branch and one validation branch, and a [CoreProtocol.OPS_VERSION] bump; a [footprint], its row
 * in docs/accounts.md A20's table, and its case in `FootprintTest`.
 */
@Serializable(with = ChangeSerializer::class)
sealed interface Change {
    /** The serialized `kind` discriminator. */
    val kind: String

    /**
     * What this change needs from its author (docs/accounts.md A19, A20): pages, types and workspace rights, evaluated
     * against [view] at the change's place in the order, before it applies. Abstract, so a kind can't compile without
     * one. The implementations are in `Footprints` (Footprint.kt).
     */
    suspend fun footprint(view: FootprintView): Footprint

    @Serializable
    @SerialName(PageCreate.KIND)
    data class PageCreate(
        val pageId: PageId,
        val parentId: PageId? = null,
        val position: FractionalIndex,
        val title: String,
        /**
         * The page's body layout (docs/canvas.md §2.1, OPS_VERSION 26); absent = a document. Left out of the JSON when
         * null, so a document's `page.create` reads as before.
         */
        @OptIn(ExperimentalSerializationApi::class)
        @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
        val layout: io.hiki.core.canvas.PageLayout? = null,
    ) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.pageCreate(this)

        companion object {
            const val KIND = "page.create"
        }
    }

    /**
     * Last write wins by server order; no conflict copy for titles. Since OPS_VERSION 24 it applies as a diff of the
     * author's `~diff` replica into the title's text CRDT ([PageTitles], docs/rtc-r5.md §6): the title ends up as
     * written, and concurrent title typing keeps merging.
     */
    @Serializable
    @SerialName(PageRename.KIND)
    data class PageRename(val pageId: PageId, val title: String) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.pageEdit(pageId)

        companion object {
            const val KIND = "page.rename"
        }
    }

    /**
     * Character-level edit of a page's title (docs/rtc-r5.md §6, OPS_VERSION 24): [delta] is integrated into the title's
     * text CRDT ([PageTitles]) exactly as `block.textDelta` into a block's, so two people typing in one title merge.
     * Every inserted character id must use the operation's device as replica; the title rules of `page.rename` apply
     * to the inserted text and to the result (at most [OperationLimits.MAX_TITLE_LENGTH] characters, no lone
     * surrogates added); the state limit as blocks. A confirmed apply bumps the page's title version. Footprint: as
     * `page.rename`.
     */
    @Serializable
    @SerialName(PageTitleDelta.KIND)
    data class PageTitleDelta(val pageId: PageId, val delta: io.hiki.core.text.TextDelta) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.pageEdit(pageId)

        companion object {
            const val KIND = "page.titleDelta"
        }
    }

    /** Moves a page under [parentId] (null = top level) at [position]. Rejected if it would create a cycle. */
    @Serializable
    @SerialName(PageMove.KIND)
    data class PageMove(val pageId: PageId, val parentId: PageId? = null, val position: FractionalIndex) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.pageMove(this)

        companion object {
            const val KIND = "page.move"
        }
    }

    /** Sends the page, and with it its subtree, to the trash (§6.6). Only this page is marked. */
    @Serializable
    @SerialName(PageDelete.KIND)
    data class PageDelete(val pageId: PageId) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.pageEdit(pageId)

        companion object {
            const val KIND = "page.delete"
        }
    }

    /**
     * Takes the page out of the trash. With [position] set, the page is also moved under [parentId]
     * (null = top level), which is needed when an ancestor is still in the trash. Without [position] it stays where
     * it is, and [parentId] must be null.
     */
    @Serializable
    @SerialName(PageRestore.KIND)
    data class PageRestore(
        val pageId: PageId,
        val parentId: PageId? = null,
        val position: FractionalIndex? = null,
    ) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.pageRestore(this)

        companion object {
            const val KIND = "page.restore"
        }
    }

    /**
     * Deletes a page in the trash forever, with its whole subtree (subpages trashed separately included), their blocks,
     * type memberships, values and preview overrides, and the pages' access entries (docs/operations.md §6.6 "Delete
     * forever", docs/accounts.md "Trash purging"). Needs Full access on the page and on every page of its subtree. The
     * page must be in the trash (itself or an ancestor deleted); description pages can't be purged. Not undoable; an
     * operation with a purge holds only purges. Apply validates and writes no rows: the server's writer and the device's
     * local writer delete [Purge.purgedRows], and other replicas lose them with the page scope in their next feed.
     */
    @Serializable
    @SerialName(PagePurge.KIND)
    data class PagePurge(val pageId: PageId) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.pagePurge(pageId, view)

        companion object {
            const val KIND = "page.purge"
        }
    }

    @Serializable
    @SerialName(BlockCreate.KIND)
    data class BlockCreate(
        val blockId: BlockId,
        val pageId: PageId,
        val position: FractionalIndex,
        val text: String,
    ) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.blockCreate(this, view)

        companion object {
            const val KIND = "block.create"
        }
    }

    /** Full-text replace (§3). [baseTextVersion] is the last confirmed text version the edit was made on. */
    @Serializable
    @SerialName(BlockEditText.KIND)
    data class BlockEditText(val blockId: BlockId, val text: String, val baseTextVersion: Long) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.blockEditText(this, view)

        companion object {
            const val KIND = "block.editText"
        }
    }

    /**
     * Character-level text edit of one block (docs/rtc.md §2.3, OPS_VERSION 21): [delta] is integrated into the block's
     * text CRDT ([io.hiki.core.text.BlockText.applyDelta]), so concurrent edits merge instead of producing conflict
     * copies. Every inserted character id must use the operation's device as replica. Apply validates the text rules,
     * the 100,000-character limit on the result, the state-size limit (4 × text + 64 KB) and at most 256 replicas;
     * a confirmed apply bumps the block's text version like `block.editText`. Text inserted into a block that is
     * deleted by then gets a server conflict copy (§2.5). Footprint: Edit on the block's page plus the references the
     * insertion adds.
     */
    @Serializable
    @SerialName(BlockTextDelta.KIND)
    data class BlockTextDelta(val blockId: BlockId, val delta: io.hiki.core.text.TextDelta) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.blockTextDelta(this, view)

        companion object {
            const val KIND = "block.textDelta"
        }
    }

    /**
     * Epoch reset (docs/rtc-r5.md §3.1, OPS_VERSION 23), written only by the server: drops [blockId]'s text CRDT state
     * when the block is at [atTextVersion] and has one, leaving the text as it is, `textState = null`, the text version
     * `atTextVersion + 1` and `reseededAt` that version; everyone then derives the same fresh seed from the row. Anything
     * else (another version, a plain block, a missing block) is a no-op, so a replay or a duplicate is harmless.
     * Footprint: system only (refused from every device).
     */
    @Serializable
    @SerialName(BlockReseed.KIND)
    data class BlockReseed(val blockId: BlockId, val atTextVersion: Long) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprint.SYSTEM_ONLY

        companion object {
            const val KIND = "block.reseed"
        }
    }

    /**
     * Enter as a move (docs/rtc-r5.md §5.1, OPS_VERSION 25): every item of [blockId]'s text CRDT after the character
     * [after] (`<replica>@<clock>`; null: all of them), visible and deleted, moves **with its id** into block [newBlockId]
     * at [position] on the same page: a new block, or a deleted block that is restored (the undo of a merge), whose
     * tombstones of those ids take them back in place. The moved items stay in [blockId] as tombstones. Seed and `~diff`
     * ids are qualified with their source block ([io.hiki.core.text.TextMoves]). Markup the blocks need is an ordinary
     * `block.textDelta` in the same operation. The server routes a split whose [after] moved meanwhile to the block that
     * holds it and places the new block right after that block. Comment threads whose start moved go along. Footprint:
     * Edit on the block's page (and on the restored block's page).
     */
    @Serializable
    @SerialName(BlockSplit.KIND)
    data class BlockSplit(
        val blockId: BlockId,
        val newBlockId: BlockId,
        val position: FractionalIndex,
        @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
        @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
        val after: String? = null,
        /**
         * The seed version of the block's text state [after] was named in (docs/rtc-r5.md §3.4): when the block was reset
         * since, the server translates [after], and the ids of [blockId] that the operation's deltas of [newBlockId] name,
         * onto the current epoch. Null: not known (the split applies as it is).
         */
        @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
        @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
        val seed: Long? = null,
    ) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.blockSplit(this, view)

        /** [after] as a character id; null when absent or malformed (apply rejects a malformed one). */
        val afterId: io.hiki.core.text.CharId? get() = after?.let(::parseCharId)

        companion object {
            const val KIND = "block.split"

            /** `<replica>@<clock>` as a [io.hiki.core.text.CharId], or null. */
            fun parseCharId(text: String): io.hiki.core.text.CharId? {
                val at = text.lastIndexOf('@')
                if (at <= 0 || at == text.length - 1) return null
                val clock = text.substring(at + 1).toLongOrNull()?.takeIf { it >= 0 } ?: return null
                return io.hiki.core.text.CharId(io.hiki.core.model.DeviceId(text.substring(0, at)), clock)
            }
        }
    }

    /**
     * Backspace or Delete across a block boundary as a move (docs/rtc-r5.md §5.1, OPS_VERSION 25): every item of
     * [blockId]'s text CRDT moves **with its id** to the end of [into] (or back into its tombstones there: revive in place,
     * the undo of a split), and [blockId] goes to the trash; its items stay there as tombstones. Markup (a dropped `- `)
     * is an ordinary `block.textDelta` in the same operation. A second merge of the same block finds no live items and
     * changes nothing. Comment threads go along (a block thread becomes a text thread on the merged-in text). Footprint:
     * Edit on both blocks' pages.
     */
    @Serializable
    @SerialName(BlockMerge.KIND)
    data class BlockMerge(val blockId: BlockId, val into: BlockId) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.blockMerge(this, view)

        companion object {
            const val KIND = "block.merge"
        }
    }

    /** Moves a block to [position] on [pageId], also between pages. */
    @Serializable
    @SerialName(BlockMove.KIND)
    data class BlockMove(val blockId: BlockId, val pageId: PageId, val position: FractionalIndex) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.blockMove(this, view)

        companion object {
            const val KIND = "block.move"
        }
    }

    /**
     * Soft delete.
     *
     * [seen] (OPS 21, docs/rtc.md §2.5 "Deleting text you haven't seen"): the character ids the block's text state held
     * at the deleter, per replica as clock ranges ([io.hiki.core.text.BlockText.seenRanges]). When present, the server
     * appends a conflict copy of the visible characters outside them (typed by someone else, not received yet), see
     * [unseenTextCopyOf]. Absent: the block just goes to the trash, as before (and the JSON reads as before).
     */
    @Serializable
    @SerialName(BlockDelete.KIND)
    data class BlockDelete(
        val blockId: BlockId,
        @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
        @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
        val seen: List<io.hiki.core.text.TextSeenRanges>? = null,
    ) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.blockOnItsPage(blockId, view)

        companion object {
            const val KIND = "block.delete"
        }
    }

    @Serializable
    @SerialName(BlockRestore.KIND)
    data class BlockRestore(val blockId: BlockId) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.blockOnItsPage(blockId, view)

        companion object {
            const val KIND = "block.restore"
        }
    }

    /**
     * Copies every non-deleted block of [fromPageId] onto [toPageId] (ui-types.md T5, duplicating a type's
     * description), set-based: the blocks are the ones live when the change applies, so a description of any length
     * is one change (the 500-change limit, docs/properties.md "Implementation notes (type editor)"). Each copy keeps
     * its source's position and text and gets the id [io.hiki.core.model.copiedBlockIdOf] (`toPageId`, source), so
     * every replica writes the same rows. Rejected with `alreadyExists` if a copy's id is taken. Undo deletes the copies.
     */
    @Serializable
    @SerialName(PageCopyBlocks.KIND)
    data class PageCopyBlocks(val fromPageId: PageId, val toPageId: PageId) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.pageCopyBlocks(this)

        companion object {
            const val KIND = "page.copyBlocks"
        }
    }

    /**
     * Sets one field of a database block's config (docs/databases.md D1.3): field-level last writer wins, no conflict
     * copy. [value] null removes a map entry (a column, a footer cell, a slot). A block that isn't (or no longer is) a readable
     * database block takes it as an accepted no-op, as does a field of a missing slot or a view field of a saved slot.
     * A confirmed set records the text version like a text write, so a later stale `block.editText` still gets a copy.
     */
    @Serializable
    @SerialName(DatabaseSet.KIND)
    data class DatabaseSet(val blockId: BlockId, val field: DatabaseField, val value: JsonElement? = null) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.databaseSet(this, view)

        companion object {
            const val KIND = "database.set"
        }
    }

    /**
     * Sets one field of a block's canvas placement (docs/canvas.md §2.4, OPS_VERSION 26): per-field last writer wins
     * by server order, like `database.set`. [value] null removes the placement ([io.hiki.core.canvas.CanvasField.Placement])
     * or clears an optional field. A block that is not on a canvas page, or a field the placement doesn't have (`at` on a
     * member), takes it as an accepted no-op. Footprint: Edit on the block's page.
     */
    @Serializable
    @SerialName(CanvasSet.KIND)
    data class CanvasSet(val blockId: BlockId, val field: io.hiki.core.canvas.CanvasField, val value: JsonElement? = null) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.canvasSet(this, view)

        companion object {
            const val KIND = "canvas.set"
        }
    }

    // ---- Saved views (docs/databases.md D11) ----

    /**
     * Creates the saved view [savedViewId] with [view], a `ViewConfig` as canonical JSON (strict: an unknown field is
     * `malformed`, like a `database.set`). Undo deletes it (a tombstone).
     */
    @Serializable
    @SerialName(SavedViewCreate.KIND)
    data class SavedViewCreate(val savedViewId: SavedViewId, val view: JsonElement) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.savedViewCreate(this, view)

        companion object {
            const val KIND = "savedView.create"
        }
    }

    /**
     * Sets one field of a saved view (field-level last writer wins, no conflict copy; D11.5). [value] null removes a
     * map entry (a column, a footer cell). Lands on a deleted saved view too (restore brings it back edited); a config
     * this build can't read takes it as an accepted no-op.
     */
    @Serializable
    @SerialName(SavedViewSet.KIND)
    data class SavedViewSet(val savedViewId: SavedViewId, val field: ViewField, val value: JsonElement? = null) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.savedViewSet(this, view)

        companion object {
            const val KIND = "savedView.set"
        }
    }

    /** "Delete everywhere" (G2): a tombstone; blocks keep their references and show a placeholder (D11.4). */
    @Serializable
    @SerialName(SavedViewDelete.KIND)
    data class SavedViewDelete(val savedViewId: SavedViewId) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.savedViewTombstone()

        companion object {
            const val KIND = "savedView.delete"
        }
    }

    @Serializable
    @SerialName(SavedViewRestore.KIND)
    data class SavedViewRestore(val savedViewId: SavedViewId) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.savedViewTombstone()

        companion object {
            const val KIND = "savedView.restore"
        }
    }

    /**
     * A rename's rewrite of one formula (docs/databases.md G23, decided 2026-11-15: "the rename is re-applied to the
     * edited text"): a compare-and-set on the formula's text at [target]. If it is [from] now, it becomes [to];
     * otherwise (an edit the server ordered first, a removed view or cell) it is an accepted no-op, and the rename
     * follow-up re-applies the rename to the current text. So a rename never overwrites a concurrent edit, and every
     * device converges (the follow-ups of several devices are the same compare-and-set; only the first writes).
     * A database target writes the canonical config and records the text version like `database.set`; an inline
     * target replaces every `{= from }` of the block's text in place and keeps the text version (a fix-up, not a text
     * edit: a concurrent `block.editText` overwrites it without a conflict copy and the follow-up fixes its names).
     */
    @Serializable
    @SerialName(RewriteFormula.KIND)
    data class RewriteFormula(val target: io.hiki.core.databases.FormulaTarget, val from: String, val to: String) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.rewriteFormula(this, view)

        companion object {
            const val KIND = "formula.rewrite"
        }
    }

    /**
     * G22: a shareable property's rename seen by view configs. Shared columns are keyed by name
     * (`s:<shareKey>:<name>`, like the values `property.renameWithValues` moves), so the rename moves the views' keys
     * at [target] (a database block's local views, or a saved view) from `s:<shareKey>:<from>` to
     * `s:<shareKey>:<to>`: columns and footer cells, and unless [keep] every footer split and group header field
     * ([io.hiki.core.databases.renameSharedField]). A compare-and-set on the old key at apply time: a view that
     * doesn't name it writes nothing (accepted no-op), and an edit of the old column ordered before the rename moves
     * with it. [keep] (another shareable property still reads the old key when planned): columns and footer cells are
     * copied, not moved. Undo sets each written field back (`database.set` / `savedView.set`).
     */
    @Serializable
    @SerialName(RenameSharedField.KIND)
    data class RenameSharedField(
        val target: io.hiki.core.databases.SharedFieldTarget,
        val shareKey: String,
        val from: String,
        val to: String,
        val keep: Boolean = false,
    ) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.renameSharedField(this, view)

        companion object {
            const val KIND = "view.renameSharedField"
        }
    }

    // ---- Types and properties (docs/properties.md §2.1) ----

    @Serializable
    @SerialName(TypeCreate.KIND)
    data class TypeCreate(val typeId: TypeId, val name: String) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.typeCreate()

        companion object {
            const val KIND = "type.create"
        }
    }

    /** Last write wins; duplicate names are allowed (reported, not rejected). */
    @Serializable
    @SerialName(TypeRename.KIND)
    data class TypeRename(val typeId: TypeId, val name: String) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.typeSchema(typeId)

        companion object {
            const val KIND = "type.rename"
        }
    }

    /**
     * Soft delete. Planned after [TypeReleaseValues] (`planDeleteType`), so no page or instance still holds the type's
     * values; a page that gains the type concurrently keeps an inert membership and its values show as its own.
     */
    @Serializable
    @SerialName(TypeDelete.KIND)
    data class TypeDelete(val typeId: TypeId) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.typeSchema(typeId)

        companion object {
            const val KIND = "type.delete"
        }
    }

    /**
     * Releases [typeId]'s values before the type is deleted (user decision 2026-11-14, docs/properties.md §2.5), on
     * every container the type claims when this applies: on pages implementing it, the values of its properties become
     * the pages' own properties ([keepValues]) or are deleted; embedded instances of it become untyped groups whose
     * fields are own properties (always kept). A bulk change (undone through its marks). No-op on a deleted type.
     */
    @Serializable
    @SerialName(TypeReleaseValues.KIND)
    data class TypeReleaseValues(val typeId: TypeId, val keepValues: Boolean) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.typeReleaseValues(this)

        companion object {
            const val KIND = "type.releaseValues"
        }
    }

    /** The type's icon, a Material Symbols name (`[a-z0-9_]`, 1–64 chars); null = the default icon. */
    @Serializable
    @SerialName(TypeSetIcon.KIND)
    data class TypeSetIcon(val typeId: TypeId, val icon: String? = null) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.typeSchema(typeId)

        companion object {
            const val KIND = "type.setIcon"
        }
    }

    @Serializable
    @SerialName(TypeRestore.KIND)
    data class TypeRestore(val typeId: TypeId) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.typeSchema(typeId)

        companion object {
            const val KIND = "type.restore"
        }
    }

    /**
     * Creates [typeId]'s hidden description page (ui-types.md T1): a page with `descriptionOf = typeId`, no parent, an
     * empty title, never in the tree, the trash, search or link autocomplete. Its blocks are ordinary blocks, so block
     * operations, sync, undo and conflict copies work unchanged. [pageId] must be
     * [io.hiki.core.model.descriptionPageIdOf] the type (`malformed` otherwise), so two devices creating it offline
     * create the same page. Idempotent: a live description page is left as it is; one whose creation was undone is
     * brought back. Emitted lazily with the first block of a description (`planDescriptionPage`).
     */
    @Serializable
    @SerialName(TypeCreateDescription.KIND)
    data class TypeCreateDescription(val typeId: TypeId, val pageId: PageId) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.typeSchema(typeId)

        companion object {
            const val KIND = "type.createDescription"
        }
    }

    /** Adds a property to [typeId]. Rejected if [valueType] would close an embedding cycle. */
    @Serializable
    @SerialName(PropertyCreate.KIND)
    data class PropertyCreate(
        val propertyId: PropertyId,
        val typeId: TypeId,
        val name: String,
        val valueType: ValueType,
        val mayBeEmpty: Boolean = false,
        val shareable: Boolean = false,
        val defaultValue: PropertyValue? = null,
        val position: FractionalIndex,
    ) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.propertyCreate(this)

        companion object {
            const val KIND = "property.create"
        }
    }

    /**
     * Adds a **subproperty** to the Group property [parentId] (docs/properties.md §1.8): a property of the parent's
     * type, with every setting of a top-level property, whose value lives inside the parent's value. Rejected
     * (`malformed`) if the parent does not declare `group` or the nesting would exceed `PropertyLimits.MAX_PROPERTY_NESTING`;
     * `notFound` if the parent does not exist (a deleted parent is accepted: the child is dormant until it is restored).
     */
    @Serializable
    @SerialName(PropertyCreateChild.KIND)
    data class PropertyCreateChild(
        val propertyId: PropertyId,
        val parentId: PropertyId,
        val name: String,
        val valueType: ValueType,
        val mayBeEmpty: Boolean = false,
        val shareable: Boolean = false,
        val defaultValue: PropertyValue? = null,
        val position: FractionalIndex,
    ) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.propertyCreateChild(this, view)

        companion object {
            const val KIND = "property.createChild"
        }
    }

    /** The name the collapsed preview shows for the property ("KA number"); null clears it (the name is shown). */
    @Serializable
    @SerialName(PropertySetPreviewName.KIND)
    data class PropertySetPreviewName(val propertyId: PropertyId, val previewName: String? = null) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.propertySchemaOnly(propertyId, view)

        companion object {
            const val KIND = "property.setPreviewName"
        }
    }

    @Serializable
    @SerialName(PropertyRename.KIND)
    data class PropertyRename(val propertyId: PropertyId, val name: String) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.propertySchemaOnly(propertyId, view)

        companion object {
            const val KIND = "property.rename"
        }
    }

    /**
     * Renames the property and, if it is shareable, moves its values from `s:<key>:<old name>` to `s:<key>:<name>` on
     * every container of its type, with the page preview overrides on those paths (docs/properties.md §2.3, planned
     * by `planRenameProperty`). Set-based: the old name is the property's name when the change applies, so it also
     * moves values written concurrently before it in server order. Copies where another property still reads the
     * old key; leaves a container alone where the new key already holds a value. A plain rename if not shareable.
     */
    @Serializable
    @SerialName(PropertyRenameWithValues.KIND)
    data class PropertyRenameWithValues(val propertyId: PropertyId, val name: String) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.propertyBulk(propertyId, view)

        companion object {
            const val KIND = "property.renameWithValues"
        }
    }

    /** Schema only: values are converted by [PropertyConvertValues] in the same operation (planned by `planRetype`). */
    @Serializable
    @SerialName(PropertySetValueType.KIND)
    data class PropertySetValueType(val propertyId: PropertyId, val valueType: ValueType) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.propertySchemaOnly(propertyId, view, valueType)

        companion object {
            const val KIND = "property.setValueType"
        }
    }

    /**
     * Moves one choice of the property's select (its own, or its lists' element: a "multi-select") right after
     * [afterChoiceId], null for first (docs/properties.md §1.11). Relative to a neighbour, not a whole list, so moves of
     * different choices and a concurrent "Add choice" all survive. No effect (not rejected) when the property is no
     * longer a select or the choice or the anchor is gone: a concurrent removal wins.
     */
    @Serializable
    @SerialName(PropertyMoveChoice.KIND)
    data class PropertyMoveChoice(val propertyId: PropertyId, val choiceId: ChoiceId, val afterChoiceId: ChoiceId? = null) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.propertySchemaOnly(propertyId, view)

        companion object {
            const val KIND = "property.moveChoice"
        }
    }

    /**
     * One choice's colour (a preset name or `#rrggbb`; null: the neutral default), last writer wins per choice and
     * field (§1.11). No effect when the choice is gone or the property is no longer a select.
     */
    @Serializable
    @SerialName(PropertySetChoiceColor.KIND)
    data class PropertySetChoiceColor(val propertyId: PropertyId, val choiceId: ChoiceId, val color: String? = null) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.propertySchemaOnly(propertyId, view)

        companion object {
            const val KIND = "property.setChoiceColor"
        }
    }

    /**
     * One choice's label (1–200 chars, as a choice label in a value type), last writer wins per choice (§1.11), so
     * concurrent renames of different choices both survive. No effect when the choice is gone or the property is no
     * longer a select. Values store choice ids, so no value changes.
     */
    @Serializable
    @SerialName(PropertyRenameChoice.KIND)
    data class PropertyRenameChoice(val propertyId: PropertyId, val choiceId: ChoiceId, val label: String) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.propertySchemaOnly(propertyId, view)

        companion object {
            const val KIND = "property.renameChoice"
        }
    }

    /** One choice's icon (an emoji or a Material Symbols name; null: none), like [PropertySetChoiceColor]. */
    @Serializable
    @SerialName(PropertySetChoiceIcon.KIND)
    data class PropertySetChoiceIcon(val propertyId: PropertyId, val choiceId: ChoiceId, val icon: String? = null) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.propertySchemaOnly(propertyId, view)

        companion object {
            const val KIND = "property.setChoiceIcon"
        }
    }

    @Serializable
    @SerialName(PropertySetMayBeEmpty.KIND)
    data class PropertySetMayBeEmpty(val propertyId: PropertyId, val mayBeEmpty: Boolean) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.propertySchemaOnly(propertyId, view)

        companion object {
            const val KIND = "property.setMayBeEmpty"
        }
    }

    /** Schema only: values move with [PropertyRelocateValues] in the same operation (planned by `planSetShareable`). */
    @Serializable
    @SerialName(PropertySetShareable.KIND)
    data class PropertySetShareable(val propertyId: PropertyId, val shareable: Boolean) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.propertySchemaOnly(propertyId, view)

        companion object {
            const val KIND = "property.setShareable"
        }
    }

    /** [defaultValue] null removes the default. */
    @Serializable
    @SerialName(PropertySetDefault.KIND)
    data class PropertySetDefault(val propertyId: PropertyId, val defaultValue: PropertyValue? = null) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.propertySchemaOnly(propertyId, view, value = defaultValue)

        companion object {
            const val KIND = "property.setDefault"
        }
    }

    /** Reorders a property within its type. */
    /** Whether the property is a preview property of its type ("All “Book” pages", ui-properties.md B1). */
    @Serializable
    @SerialName(PropertySetPreview.KIND)
    data class PropertySetPreview(val propertyId: PropertyId, val preview: Boolean) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.propertySchemaOnly(propertyId, view)

        companion object {
            const val KIND = "property.setPreview"
        }
    }

    @Serializable
    @SerialName(PropertyMove.KIND)
    data class PropertyMove(val propertyId: PropertyId, val position: FractionalIndex) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.propertySchemaOnly(propertyId, view)

        companion object {
            const val KIND = "property.move"
        }
    }

    /** Soft delete. The values stay ("keep" in the dialog); [PropertyDeleteValues] deletes them ("delete"). */
    @Serializable
    @SerialName(PropertyDelete.KIND)
    data class PropertyDelete(val propertyId: PropertyId) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.propertySchemaOnly(propertyId, view)

        companion object {
            const val KIND = "property.delete"
        }
    }

    /** Rejected if restoring the property would close an embedding cycle. */
    @Serializable
    @SerialName(PropertyRestore.KIND)
    data class PropertyRestore(val propertyId: PropertyId) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.propertySchemaOnly(propertyId, view)

        companion object {
            const val KIND = "property.restore"
        }
    }

    // ---- Bulk changes over every container of a property's type (docs/properties.md §2.3) ----

    /** Writes [value] where the property's slot has no live row ("set a value" / "leave unset" with `empty`). */
    @Serializable
    @SerialName(PropertyFillMissing.KIND)
    data class PropertyFillMissing(val propertyId: PropertyId, val value: PropertyValue) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.propertyBulk(propertyId, view, Footprints.namedTypes(null, value))

        companion object {
            const val KIND = "property.fillMissing"
        }
    }

    /** Tombstones the property's values and their subtrees ("delete" in the orphaned-values dialog). */
    @Serializable
    @SerialName(PropertyDeleteValues.KIND)
    data class PropertyDeleteValues(val propertyId: PropertyId) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.propertyBulk(propertyId, view)

        companion object {
            const val KIND = "property.deleteValues"
        }
    }

    /** Converts the property's values from [fromType] to [toType]; values that don't convert stay as they are. */
    @Serializable
    @SerialName(PropertyConvertValues.KIND)
    data class PropertyConvertValues(val propertyId: PropertyId, val fromType: ValueType, val toType: ValueType) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.propertyBulk(propertyId, view, Footprints.namedTypes(toType))

        companion object {
            const val KIND = "property.convertValues"
        }
    }

    /**
     * Converting a property to Group (docs/properties.md §1.9, VISION.md §3 "Groups are containers"): set-based, on
     * every container of the property, each live value of its old type [fromType] that is not already a group (at the
     * slot the property read as [fromType]) is **moved into the subproperty [childId]** (`ka` → `ka.<child>`, the
     * group header written in its place), or **deleted** when [childId] is null. Planned by `planRetype` after
     * `property.setValueType(propertyId, group)` (and `property.createChild(childId)`); a no-op unless the property
     * declares `group` when it applies. Undone through its bulk mark.
     */
    @Serializable
    @SerialName(PropertyNestValues.KIND)
    data class PropertyNestValues(val propertyId: PropertyId, val fromType: ValueType, val childId: PropertyId? = null) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.propertyBulk(propertyId, view)

        companion object {
            const val KIND = "property.nestValues"
        }
    }

    /**
     * Records [childId] as the subproperty that received the Group property [propertyId]'s values when it was converted
     * with "Move them into a subproperty" (docs/properties.md §1.9); null clears it. Planned by `planRetype` with the
     * conversion. While it is set, the child is live and of the written value's kind, a `value.set` of that kind at
     * the group's slot (a device that had not seen the conversion) is written into the child instead. Undone by
     * setting the previous child back.
     */
    @Serializable
    @SerialName(PropertySetNestedInto.KIND)
    data class PropertySetNestedInto(val propertyId: PropertyId, val childId: PropertyId? = null) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.propertySchemaOnly(propertyId, view)

        companion object {
            const val KIND = "property.setNestedInto"
        }
    }

    /**
     * A computed property's formula (docs/databases.md D5.2): the text as written ([StoredCode], D12); null clears it.
     * Field-level last writer wins, like the other schema fields. Accepted (and kept) on a property that doesn't
     * declare `computed` (proposed 25): it applies once the property is retyped. Only its form is checked (size,
     * language version); its meaning is the client's (VISION: a thin server).
     */
    @Serializable
    @SerialName(PropertySetFormula.KIND)
    data class PropertySetFormula(val propertyId: PropertyId, val formula: StoredCode? = null) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.propertySchemaOnly(propertyId, view)

        companion object {
            const val KIND = "property.setFormula"
        }
    }

    /**
     * Retyping a property to Computed (docs/databases.md D5.2): set-based, on every container of the property's type
     * when it applies, the live value at the property's slot becomes an own property `n:<name>` (`name (2)` if taken;
     * declared with the property's value type at that moment, so the planner puts it before `property.setValueType`)
     * when [keepValues], or is deleted. Subproperties' values inside a group become the group's own fields first; a
     * shared value another type of the page still reads stays. A bulk change (undone through its marks). Values
     * written at the slot later in server order are detached own values of the computed property.
     */
    @Serializable
    @SerialName(PropertyReleaseValues.KIND)
    data class PropertyReleaseValues(val propertyId: PropertyId, val keepValues: Boolean) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.propertyBulk(propertyId, view)

        companion object {
            const val KIND = "property.releaseValues"
        }
    }

    /** Moves (to shareable) or copies (to not shareable) the property's values between its id and name slots. */
    @Serializable
    @SerialName(PropertyRelocateValues.KIND)
    data class PropertyRelocateValues(val propertyId: PropertyId, val toShareable: Boolean) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.propertyBulk(propertyId, view)

        companion object {
            const val KIND = "property.relocateValues"
        }
    }

    /**
     * Shares the page's own values with the shareable property [propertyId] (docs/properties.md §1.4): where its slot
     * is empty and an own property of the same name has the declared kind, that value moves into the slot. Only on
     * [pageId] if set (adding a type to a page), else on every container of the property's type.
     */
    @Serializable
    @SerialName(PropertyAdoptValues.KIND)
    data class PropertyAdoptValues(val propertyId: PropertyId, val pageId: PageId? = null) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.propertyAdoptValues(this, view)

        companion object {
            const val KIND = "property.adoptValues"
        }
    }

    /**
     * Swaps current and remembered state of every row carrying [mark]: undo and redo of a bulk change (its own inverse).
     *
     * [intact] (M8.3, docs/accounts.md A22 `BulkIntact` on the server): refuse with `undoConflict` if any row the bulk
     * change marked was changed since. A device that doesn't see every marked row can't check that itself, so the undo
     * planner sets it for a normal undo; "Undo anyway" leaves it false and reverts the rows still marked, as before.
     * Left out of the JSON when false, so earlier operations read the same.
     */
    @Serializable
    @SerialName(ValueRevertBulk.KIND)
    data class ValueRevertBulk(
        val mark: String,
        @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
        @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
        val intact: Boolean = false,
    ) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.valueRevertBulk(this, view)

        companion object {
            const val KIND = "value.revertBulk"
        }
    }

    // ---- Memberships and values (docs/properties.md §2.1, §2.2) ----

    @Serializable
    @SerialName(PageAddType.KIND)
    data class PageAddType(val pageId: PageId, val typeId: TypeId) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.pageType(pageId, typeId)

        companion object {
            const val KIND = "page.addType"
        }
    }

    /**
     * Places [typeId] among [pageId]'s types ([position] null = before all positioned ones, ordered by name). Planned
     * with `page.addType` so types appear in the order they were added; also reorders. The membership must exist.
     */
    @Serializable
    @SerialName(PageMoveType.KIND)
    data class PageMoveType(val pageId: PageId, val typeId: TypeId, val position: FractionalIndex? = null) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.pageType(pageId, typeId)

        companion object {
            const val KIND = "page.moveType"
        }
    }

    /** Values stay (shown as the page's own) unless the same operation deletes them (planned by `planRemoveType`). */
    @Serializable
    @SerialName(PageRemoveType.KIND)
    data class PageRemoveType(val pageId: PageId, val typeId: TypeId) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.pageType(pageId, typeId)

        companion object {
            const val KIND = "page.removeType"
        }
    }

    /**
     * One page's preview choice for the property at [path] (top-level, or a subproperty's nested path; never a list element) ("Only this page", ui-properties.md B2): [show]
     * true shows it, false hides it, null removes the override. Follows renames (`value.rekey` moves it along).
     */
    @Serializable
    @SerialName(PageSetPreview.KIND)
    data class PageSetPreview(val pageId: PageId, val path: ValuePath, val show: Boolean? = null) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.pagePreview(pageId)

        companion object {
            const val KIND = "page.setPreview"
        }
    }

    /**
     * Creates, overwrites or revives the value at [path]. [position] is required when this creates a list element and
     * must be null on any other path. [baseVersion] is the last confirmed version the edit was made on (conflicts).
     */
    @Serializable
    @SerialName(ValueSet.KIND)
    data class ValueSet(
        val pageId: PageId,
        val path: ValuePath,
        val value: PropertyValue,
        val position: FractionalIndex? = null,
        val baseVersion: Long = 0,
    ) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.valueSet(this, view)

        companion object {
            const val KIND = "value.set"
        }
    }

    /**
     * Declares the value type of the own property at [path] (its last segment a name, not the tags): an empty own
     * property keeps the kind the user chose, an own select its choices. Null removes the declaration. The row must
     * exist (`planAddOwnProperty` writes it in the same operation).
     */
    @Serializable
    @SerialName(ValueDeclare.KIND)
    data class ValueDeclare(val pageId: PageId, val path: ValuePath, val valueType: ValueType? = null) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.valueDeclare(this, view)

        companion object {
            const val KIND = "value.declare"
        }
    }

    /** Reorders a list element. */
    @Serializable
    @SerialName(ValueMove.KIND)
    data class ValueMove(val pageId: PageId, val path: ValuePath, val position: FractionalIndex) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.valueAt(pageId, listOf(path), view)

        companion object {
            const val KIND = "value.move"
        }
    }

    /** Tombstones one row (a container's subtree is deleted row by row, see `deleteSubtreeChanges`). */
    @Serializable
    @SerialName(ValueDelete.KIND)
    data class ValueDelete(val pageId: PageId, val path: ValuePath) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.valueAt(pageId, listOf(path), view)

        companion object {
            const val KIND = "value.delete"
        }
    }

    @Serializable
    @SerialName(ValueRestore.KIND)
    data class ValueRestore(val pageId: PageId, val path: ValuePath) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.valueRestore(this, view)

        companion object {
            const val KIND = "value.restore"
        }
    }

    /** Moves the subtree at [fromPath] to [toPath] (renaming an ad-hoc property). Not for list elements. */
    @Serializable
    @SerialName(ValueRekey.KIND)
    data class ValueRekey(val pageId: PageId, val fromPath: ValuePath, val toPath: ValuePath) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.valueRekey(this, view)

        companion object {
            const val KIND = "value.rekey"
        }
    }

    // ---------------------------------------------------------------- comments (docs/comments.md §8, OPS_VERSION 22)

    /**
     * Starts thread [threadId] on page [pageId] with its first comment [commentId] by [author] (the principal itself,
     * `Need.Author`). [level] Page needs neither [blockId] nor [anchor]; Block needs [blockId]; Text needs [blockId] and
     * either [anchor] (character ids from the author's device, §4.1) or [range] (raw offsets in the block's text,
     * turned into an anchor against the block's state where it applies). Footprint: Comment on the page.
     */
    @OptIn(ExperimentalSerializationApi::class)
    @Serializable
    @SerialName(CommentCreate.KIND)
    data class CommentCreate(
        val threadId: io.hiki.core.comments.ThreadId,
        val pageId: PageId,
        val level: io.hiki.core.notifications.CommentLevel,
        val commentId: io.hiki.core.comments.CommentId,
        val author: io.hiki.core.comments.CommentAuthorRef,
        val body: String,
        @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val blockId: BlockId? = null,
        @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val anchor: io.hiki.core.comments.TextAnchor? = null,
        @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val range: io.hiki.core.comments.TextRange? = null,
        /** The original time of a thread a move across workspaces brings along (epoch ms); only the server writes it. */
        @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val importedAt: Long? = null,
    ) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.commentCreate(this)

        companion object {
            const val KIND = "comment.create"
        }
    }

    /** Appends comment [commentId] by [author] to thread [threadId]: append-only, concurrent replies never conflict. */
    @Serializable
    @SerialName(CommentReply.KIND)
    data class CommentReply(
        val threadId: io.hiki.core.comments.ThreadId,
        val commentId: io.hiki.core.comments.CommentId,
        val author: io.hiki.core.comments.CommentAuthorRef,
        val body: String,
        /** The original time of a reply a move across workspaces brings along (epoch ms); only the server writes it. */
        @OptIn(ExperimentalSerializationApi::class)
        @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val importedAt: Long? = null,
    ) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.commentReply(this, view)

        companion object {
            const val KIND = "comment.reply"
        }
    }

    /** The author replaces their comment's body: last commit wins; an edit of a deleted comment is ignored. */
    @Serializable
    @SerialName(CommentEdit.KIND)
    data class CommentEdit(val commentId: io.hiki.core.comments.CommentId, val body: String) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.commentEdit(this, view)

        companion object {
            const val KIND = "comment.edit"
        }
    }

    /**
     * Deletes comment [commentId] ([deletedBy] is the principal). Allowed to its author, or to Full access once the
     * thread is resolved (§5); a delete by Full access on an open thread is refused. A thread left without a live
     * comment is deleted with it.
     */
    @Serializable
    @SerialName(CommentDelete.KIND)
    data class CommentDelete(val commentId: io.hiki.core.comments.CommentId, val deletedBy: io.hiki.core.comments.CommentAuthorRef) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.commentDelete(this, view)

        companion object {
            const val KIND = "comment.delete"
        }
    }

    /**
     * Undo of a [CommentDelete] (the snackbar's Undo), by whoever deleted it ([restoredBy]), with the [body] that device
     * still holds. Someone other than the author must bring back exactly the deleted words
     * ([io.hiki.core.model.CommentRow.deletedBodyCheck]). Restores the thread if the delete removed it.
     */
    @Serializable
    @SerialName(CommentRestore.KIND)
    data class CommentRestore(
        val commentId: io.hiki.core.comments.CommentId,
        val body: String,
        val restoredBy: io.hiki.core.comments.CommentAuthorRef,
    ) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.commentRestore(this, view)

        companion object {
            const val KIND = "comment.restore"
        }
    }

    /**
     * Deletes thread [threadId] with all its comments: Full access on a resolved thread, or the author of every comment
     * in it (§8).
     */
    @Serializable
    @SerialName(CommentDeleteThread.KIND)
    data class CommentDeleteThread(val threadId: io.hiki.core.comments.ThreadId, val deletedBy: io.hiki.core.comments.CommentAuthorRef) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.commentDeleteThread(this, view)

        companion object {
            const val KIND = "comment.deleteThread"
        }
    }

    /**
     * Resolves ([resolved] true) or reopens thread [threadId], by [by]: Comment on the page, a person (agents never
     * resolve, user decision 2026-11-27). Last commit wins.
     */
    @Serializable
    @SerialName(CommentResolve.KIND)
    data class CommentResolve(
        val threadId: io.hiki.core.comments.ThreadId,
        val resolved: Boolean,
        val by: io.hiki.core.comments.CommentAuthorRef,
    ) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.commentResolve(this, view)

        companion object {
            const val KIND = "comment.resolve"
        }
    }

    /** Adds ([on]) or removes the reaction [emoji] of person [userId] (the principal) on comment [commentId]: set semantics. */
    @Serializable
    @SerialName(CommentReact.KIND)
    data class CommentReact(
        val commentId: io.hiki.core.comments.CommentId,
        val emoji: String,
        val userId: String,
        val on: Boolean,
    ) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.commentReact(this, view)

        companion object {
            const val KIND = "comment.react"
        }
    }

    /**
     * Moves thread [threadId] to [level] on [blockId] (§4.2: Enter, Backspace merge, paste of a cut, the server's
     * healing pass): a Text level takes [anchor] (character ids) or [range] (raw offsets in the block's text where this
     * change applies, turned into an anchor there); [quote] replaces the anchor's quote when set (a healed range keeps
     * the original quote otherwise). [note] is the healing pass's fallback note. Footprint: Edit on the thread's page and
     * the block's page.
     */
    @OptIn(ExperimentalSerializationApi::class)
    @Serializable
    @SerialName(CommentReanchor.KIND)
    data class CommentReanchor(
        val threadId: io.hiki.core.comments.ThreadId,
        val level: io.hiki.core.notifications.CommentLevel,
        @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val blockId: BlockId? = null,
        @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val anchor: io.hiki.core.comments.TextAnchor? = null,
        @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val range: io.hiki.core.comments.TextRange? = null,
        @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val quote: String? = null,
        @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val note: io.hiki.core.comments.ThreadNote? = null,
    ) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.commentReanchor(this, view)

        companion object {
            const val KIND = "comment.reanchor"
        }
    }

    // ---------------------------------------------------------------- iterations (docs/iterations.md §7.2, §15, OPS_VERSION 27)

    /**
     * Saves an iteration of [pageId] (docs/iterations.md §7.2): writes the [io.hiki.core.model.PageIterationRow]; the
     * server captures the snapshot from its confirmed state in the same commit. An operation holding one holds nothing
     * else (so the snapshot is "the page after every operation ordered before it"). [message] is required (Manual) or
     * generated. Footprint: Edit on the page and [author] is the principal; [IterationKind.Published] only from the
     * system (publishing), [IterationKind.Agent] only with an agent author.
     */
    @OptIn(ExperimentalSerializationApi::class)
    @Serializable
    @SerialName(PageSaveIteration.KIND)
    data class PageSaveIteration(
        val pageId: PageId,
        val iterationId: io.hiki.core.iterations.IterationId,
        val message: String,
        val author: io.hiki.core.comments.CommentAuthorRef,
        val iterationKind: io.hiki.core.iterations.IterationKind = io.hiki.core.iterations.IterationKind.Manual,
        @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val body: String? = null,
        @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val restoredFrom: io.hiki.core.iterations.IterationId? = null,
        /**
         * A move across workspaces (docs/iterations.md §14): the iteration's original time, its source workspace's name
         * and Keep. The server's own operations only; the server stores the moved snapshot instead of capturing.
         */
        @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val importedAt: Long? = null,
        @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val movedFrom: String? = null,
        @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER) val keep: Boolean = false,
    ) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.pageSaveIteration(this)

        companion object {
            const val KIND = "page.saveIteration"
        }
    }

    /** Edits an iteration's message. Footprint: View on the page and either its author or Full access. */
    @Serializable
    @SerialName(IterationEdit.KIND)
    data class IterationEdit(
        val iterationId: io.hiki.core.iterations.IterationId,
        val message: String,
        val by: io.hiki.core.comments.CommentAuthorRef,
    ) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.iterationAuthorOrFull(iterationId, by, view)

        companion object {
            const val KIND = "iteration.edit"
        }
    }

    /**
     * Deletes an iteration (its row; the server drops the objects no other iteration names). Its author or Full access;
     * a Published one only by the system (deleting the published version first, §13).
     */
    @Serializable
    @SerialName(IterationDelete.KIND)
    data class IterationDelete(
        val iterationId: io.hiki.core.iterations.IterationId,
        val deletedBy: io.hiki.core.comments.CommentAuthorRef,
    ) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.iterationAuthorOrFull(iterationId, deletedBy, view, deleting = true)

        companion object {
            const val KIND = "iteration.delete"
        }
    }

    /** Keep / Don't keep on an automatic iteration (never expires while kept, §14). Footprint: Edit on the page. */
    @Serializable
    @SerialName(IterationKeep.KIND)
    data class IterationKeep(val iterationId: io.hiki.core.iterations.IterationId, val keep: Boolean) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprints.iterationKeep(iterationId, view)

        companion object {
            const val KIND = "iteration.keep"
        }
    }

    /**
     * The server's own (docs/iterations.md §12): a published version was deleted ([published] false: the iteration
     * becomes "Unpublished", automatic) or restored ([published] true: Published again).
     */
    @Serializable
    @SerialName(IterationSetPublished.KIND)
    data class IterationSetPublished(val iterationId: io.hiki.core.iterations.IterationId, val published: Boolean) : Change {
        override val kind: String get() = KIND
        override suspend fun footprint(view: FootprintView): Footprint = Footprint(Need.SystemOnly)

        companion object {
            const val KIND = "iteration.setPublished"
        }
    }

    /**
     * A change of a kind this build does not know (§1.4), with its raw JSON (including `"kind"`) preserved so it can be
     * re-encoded unchanged. [applyOperation] rejects it with [RejectionReason.UnsupportedKind]; a client that pulls one
     * stops applying at that sequence.
     */
    data class Unknown(override val kind: String, val rawJson: JsonObject) : Change {
        /** Nobody but the system may author a kind this build doesn't know. */
        override suspend fun footprint(view: FootprintView): Footprint = Footprint.SYSTEM_ONLY
    }
}

/**
 * JSON-only serializer for [Change]: writes the subclass's fields with a leading `"kind"` field, and decodes unknown
 * kinds to [Change.Unknown] instead of failing. The [kotlinx.serialization.json.Json] instance of the caller decides
 * how strict decoding is (unknown fields), see [HikiJson].
 */
@OptIn(ExperimentalSerializationApi::class)
object ChangeSerializer : KSerializer<Change> {
    private const val DISCRIMINATOR = "kind"

    /** Serializers of all known kinds, by kind name. */
    internal val knownKinds: Map<String, KSerializer<out Change>> = listOf(
        Change.PageCreate.serializer(),
        Change.PageRename.serializer(),
        Change.PageTitleDelta.serializer(),
        Change.PageMove.serializer(),
        Change.PageDelete.serializer(),
        Change.PageRestore.serializer(),
        Change.PagePurge.serializer(),
        Change.BlockCreate.serializer(),
        Change.BlockEditText.serializer(),
        Change.BlockTextDelta.serializer(),
        Change.BlockReseed.serializer(),
        Change.BlockSplit.serializer(),
        Change.BlockMerge.serializer(),
        Change.BlockMove.serializer(),
        Change.BlockDelete.serializer(),
        Change.BlockRestore.serializer(),
        Change.PageCopyBlocks.serializer(),
        Change.DatabaseSet.serializer(),
        Change.CanvasSet.serializer(),
        Change.SavedViewCreate.serializer(),
        Change.SavedViewSet.serializer(),
        Change.SavedViewDelete.serializer(),
        Change.SavedViewRestore.serializer(),
        Change.RewriteFormula.serializer(),
        Change.RenameSharedField.serializer(),
        Change.TypeCreate.serializer(),
        Change.TypeCreateDescription.serializer(),
        Change.TypeRename.serializer(),
        Change.TypeDelete.serializer(),
        Change.TypeRestore.serializer(),
        Change.PropertyCreate.serializer(),
        Change.PropertyRename.serializer(),
        Change.PropertyRenameWithValues.serializer(),
        Change.PropertySetValueType.serializer(),
        Change.PropertySetMayBeEmpty.serializer(),
        Change.PropertyMoveChoice.serializer(),
        Change.PropertySetChoiceColor.serializer(),
        Change.PropertyRenameChoice.serializer(),
        Change.PropertySetChoiceIcon.serializer(),
        Change.PropertySetShareable.serializer(),
        Change.PropertySetDefault.serializer(),
        Change.PropertyMove.serializer(),
        Change.PropertyDelete.serializer(),
        Change.PropertyRestore.serializer(),
        Change.PropertyFillMissing.serializer(),
        Change.PropertyDeleteValues.serializer(),
        Change.PropertyConvertValues.serializer(),
        Change.PropertyNestValues.serializer(),
        Change.PropertySetNestedInto.serializer(),
        Change.PropertySetFormula.serializer(),
        Change.PropertyReleaseValues.serializer(),
        Change.PropertyRelocateValues.serializer(),
        Change.ValueRevertBulk.serializer(),
        Change.PropertyAdoptValues.serializer(),
        Change.PropertySetPreview.serializer(),
        Change.PageSetPreview.serializer(),
        Change.TypeReleaseValues.serializer(),
        Change.TypeSetIcon.serializer(),
        Change.PageMoveType.serializer(),
        Change.ValueDeclare.serializer(),
        Change.PropertyCreateChild.serializer(),
        Change.PropertySetPreviewName.serializer(),
        Change.PageAddType.serializer(),
        Change.PageRemoveType.serializer(),
        Change.ValueSet.serializer(),
        Change.ValueMove.serializer(),
        Change.ValueDelete.serializer(),
        Change.ValueRestore.serializer(),
        Change.ValueRekey.serializer(),
        Change.CommentCreate.serializer(),
        Change.CommentReply.serializer(),
        Change.CommentEdit.serializer(),
        Change.CommentDelete.serializer(),
        Change.CommentRestore.serializer(),
        Change.CommentDeleteThread.serializer(),
        Change.CommentResolve.serializer(),
        Change.CommentReact.serializer(),
        Change.CommentReanchor.serializer(),
        Change.PageSaveIteration.serializer(),
        Change.IterationEdit.serializer(),
        Change.IterationDelete.serializer(),
        Change.IterationKeep.serializer(),
        Change.IterationSetPublished.serializer(),
    ).associateBy { it.descriptor.serialName }

    /** Kind names this build understands. */
    val knownKindNames: Set<String> get() = knownKinds.keys

    override val descriptor: SerialDescriptor =
        SerialDescriptor("io.hiki.core.operations.Change", JsonObject.serializer().descriptor)

    override fun serialize(encoder: Encoder, value: Change) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw SerializationException("Change can only be encoded as JSON")
        val encoded = when (value) {
            is Change.Unknown -> value.rawJson
            else -> {
                val fields = jsonEncoder.json.encodeToJsonElement(serializerOf(value), value) as JsonObject
                JsonObject(linkedMapOf<String, JsonElement>(DISCRIMINATOR to JsonPrimitive(value.kind)) + fields)
            }
        }
        jsonEncoder.encodeJsonElement(encoded)
    }

    override fun deserialize(decoder: Decoder): Change {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException("Change can only be decoded from JSON")
        val element = jsonDecoder.decodeJsonElement() as? JsonObject
            ?: throw SerializationException("A change must be a JSON object")
        val kind = element[DISCRIMINATOR]?.jsonPrimitive?.contentOrNull
            ?: throw SerializationException("A change needs a string \"$DISCRIMINATOR\" field")
        val serializer = knownKinds[kind] ?: return Change.Unknown(kind, element)
        return jsonDecoder.json.decodeFromJsonElement(serializer, JsonObject(element - DISCRIMINATOR))
    }

    @Suppress("UNCHECKED_CAST")
    private fun serializerOf(change: Change): KSerializer<Change> =
        (knownKinds[change.kind] ?: throw SerializationException("No serializer for kind ${change.kind}")) as KSerializer<Change>
}
