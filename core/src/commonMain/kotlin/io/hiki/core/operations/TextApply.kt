package io.hiki.core.operations

import io.hiki.core.model.Block
import io.hiki.core.model.DeviceId
import io.hiki.core.model.Page
import io.hiki.core.text.BlockText
import io.hiki.core.text.Surrogates
import io.hiki.core.text.TextClocks
import io.hiki.core.text.TextCodec
import io.hiki.core.text.TextDecodeResult
import io.hiki.core.text.TextDelta
import io.hiki.core.text.TextDeltaError
import io.hiki.core.text.TextDeltaResult
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi

/**
 * How apply writes block text through the text CRDT (docs/rtc.md §2.3, §2.4, §7), shared by `block.textDelta`, the
 * diff of `block.editText` and every other text write to an existing block (`database.set`, `formula.rewrite`,
 * `view.renameSharedField`), so the stored [Block.textState] always materializes to [Block.text].
 *
 * ## Replicas and the clock-reuse invariant
 * A replica must never reuse a clock (an insert under an existing id is skipped everywhere as a duplicate). Two kinds of
 * writer use a device's name:
 * - **Deltas** (`block.textDelta`) carry ids the device chose. They hold because the device's local optimistic state
 *   contains all of its own pending deltas (the outbox is re-applied on every rebase, storage's `PendingOperations`),
 *   and [BlockText] picks the next clock from that state. Apply requires every inserted id to use the operation's
 *   device as replica, so no one can write under another device's name (nor under [BlockText.SEED_REPLICA]).
 * - **Diff writes** pick their ids where they apply, from the state there. The device's local apply and the server's
 *   may see different states (another device's edit in between), so they may pick different ids; the server's win
 *   (rows replace the local optimistic state). They use the device's [diffReplicaOf] name, never the device's own, so
 *   an id the server picked can never collide with one a later delta of the same device chose locally.
 */
object BlockTexts {
    /**
     * The per-block state size limit (docs/rtc.md §7): `4 × text length + 64 KB` bytes of [TextCodec.encode]. Past it a
     * write is rejected, unless the writer allows it ([ApplyContext.allowsOverLimitText]): the server then resets the
     * block in the same commit (docs/rtc-r5.md §3.2, "Hard, inline").
     */
    fun maxStateBytes(textLength: Int): Long = 4L * textLength + 64 * 1024

    /** The decoded size of [block]'s stored state in bytes (from its base64 length, exact), 0 for a plain block. */
    fun stateBytes(block: Block): Long {
        val stored = block.textState ?: return 0
        val padding = stored.takeLast(2).count { it == '=' }
        return stored.length / 4L * 3 - padding
    }

    /** True when [block]'s stored state is past [maxStateBytes] (written by a lenient apply, to be reset). */
    fun exceedsLimit(block: Block): Boolean = block.textState != null && stateBytes(block) > maxStateBytes(block.text.length)

    /**
     * Where a diff write's clocks start (docs/rtc-r5.md §3.4, §5.3): at least `seedVersion · 2³²` of the state, so a
     * `~diff` id written after an epoch reset can never name a character of an older epoch (`~diff` ids are only unique
     * per state; translation relies on every id being unique across the block's epochs).
     */
    private fun diffClocksOf(state: BlockText): TextClocks =
        TextClocks { _, _, atLeast -> maxOf(atLeast, state.seedVersion shl 32) }

    /**
     * The replica a device's diff writes use (`<deviceId>~diff`): see the class comment. Never a valid device id (a
     * device id is a UUID), so no delta can use it.
     */
    fun diffReplicaOf(deviceId: DeviceId): DeviceId = DeviceId(deviceId.value + DIFF_REPLICA_SUFFIX)

    /**
     * The device that wrote under [replica]: itself, or the device of a `~diff` replica ([diffReplicaOf]), also one
     * qualified by a move (`<device>~diff:<tag>`, docs/rtc-r5.md §5.3).
     */
    fun deviceOfReplica(replica: DeviceId): DeviceId =
        DeviceId(io.hiki.core.text.TextMoves.unqualifiedName(replica).value.removeSuffix(DIFF_REPLICA_SUFFIX))

    private const val DIFF_REPLICA_SUFFIX = "~diff"

    /**
     * The seed version of a plain block at [textVersion] (docs/rtc.md §2.4): the version itself, except 0, which seeds
     * as 1. Only a block this device created and the server has not confirmed yet is at version 0 (every confirmed write
     * bumps the version, and a confirmed `block.create` gives 1), so its text is seeded exactly as the server will seed
     * it: typing into a new block before its create is confirmed (Enter, then type) names the ids the server has. With
     * version 0 seeding as 0, every such delta was refused by the server as a stale seed (found by MultiEditorFuzzTest).
     * A pure function of the row, applied the same way everywhere, so replicas still agree on every id.
     */
    fun seedVersionOf(textVersion: Long): Long = if (textVersion == 0L) 1L else textVersion

    /**
     * The block's text CRDT: its stored [Block.textState], or for a plain block the implicit
     * [BlockText.seed] `(text, textVersion)` (§2.4). Null when the stored state can't be decoded, doesn't materialize
     * to the block's text, or the version is out of the seed's range.
     */
    fun stateOf(block: Block): BlockText? = stateOf(block.text, block.textVersion, block.textState)

    /**
     * The text CRDT of a row's [text] at [textVersion] with its stored [textState] (a block's text, or a page's title,
     * docs/rtc-r5.md §6): the decoded state, or for a plain row the implicit seed (§2.4). Null as [stateOf].
     */
    fun stateOf(text: String, textVersion: Long, textState: String?): BlockText? {
        if (textState == null) {
            if (textVersion !in 0..BlockText.MAX_SEED_VERSION) return null
            return BlockText.seed(text, seedVersionOf(textVersion))
        }
        val decoded = (TextCodec.decodeBase64(textState) as? TextDecodeResult.Ok)?.value ?: return null
        return decoded.takeIf { it.text == text }
    }

    /** What a CRDT text write did. */
    sealed interface TextWrite {
        /** Nothing changed (every insert and delete was already there, or the text is the same). */
        data object Unchanged : TextWrite

        /** The new [text] and its encoded [textState]. */
        data class Written(val text: String, val textState: String) : TextWrite

        /** Rejected; nothing changed. [reason] is the rejection detail, [kind] why ([TextWriteFailure]). */
        data class Failed(val reason: String, val kind: TextWriteFailure = TextWriteFailure.Invalid) : TextWrite
    }

    /**
     * Why a text write was rejected. The wire keeps `malformed` with [TextWrite.Failed.reason] as detail (no new
     * rejection reason, so older apps read it); the kind is for the server's logs and tests.
     */
    enum class TextWriteFailure {
        /** The row's stored state can't be read. */
        UnreadableState,

        /** The delta itself is invalid (unknown origin or target, stale seed, bad ranges, …). */
        Invalid,

        /**
         * An insert's origins are crossed (docs/rtc-r5.md §3.4): integrating it would store a state no decoder accepts,
         * so every replica refuses it the same way (a buggy or malicious client can't corrupt a block).
         */
        CrossedOrigins,

        /** The integrated state doesn't decode back to the same text (a backstop: never expected). */
        Undecodable,
        LoneSurrogate,
        TooLong,
        TooManyReplicas,
        StateTooLarge,
    }

    /**
     * Integrates [delta] into [block]'s state and checks the limits on the result (§2.3, §7); [allowOverLimit]: a state
     * past [maxStateBytes] is written anyway. Never throws.
     */
    fun integrate(block: Block, delta: TextDelta, allowOverLimit: Boolean = false): TextWrite {
        val state = stateOf(block) ?: return TextWrite.Failed("block ${block.id} has an unreadable text state", TextWriteFailure.UnreadableState)
        return integrate(state, block.text, delta, OperationLimits.MAX_TEXT_LENGTH, allowOverLimit)
    }

    /**
     * [delta] integrated into [state] (of a row whose text is [textBefore]), checked against the limits with [maxLength];
     * [allowOverLimit] as [integrate]. Titles never allow it (title reseeds are not built, docs/rtc-r5.md §6).
     */
    internal fun integrate(state: BlockText, textBefore: String, delta: TextDelta, maxLength: Int, allowOverLimit: Boolean = false): TextWrite =
        when (val result = state.applyDelta(delta)) {
            is TextDeltaResult.Rejected -> TextWrite.Failed(
                "text delta rejected: ${result.error}",
                if (result.error is TextDeltaError.CrossedOrigins) TextWriteFailure.CrossedOrigins else TextWriteFailure.Invalid,
            )
            is TextDeltaResult.Applied -> if (result.changed) checked(state, textBefore, maxLength, allowOverLimit) else TextWrite.Unchanged
        }

    /**
     * A full-text write as CRDT edits of [replica] (a [diffReplicaOf] name): the deterministic diff from the block's
     * text to [newText] (§2.4), checked against the limits. Never throws.
     */
    fun diff(block: Block, newText: String, replica: DeviceId, allowOverLimit: Boolean = false): TextWrite {
        if (newText == block.text) return TextWrite.Unchanged
        val state = stateOf(block) ?: return TextWrite.Failed("block ${block.id} has an unreadable text state", TextWriteFailure.UnreadableState)
        return diff(state, block.text, newText, replica, OperationLimits.MAX_TEXT_LENGTH, allowOverLimit)
    }

    /**
     * [newText] written into [state] (of a row whose text is [textBefore]) as a diff of [replica], its clocks starting at
     * the state's epoch ([diffClocksOf]; for a title, whose seed version is its title version, that only keeps ids
     * unique for a later title reseed). Never throws.
     */
    internal fun diff(state: BlockText, textBefore: String, newText: String, replica: DeviceId, maxLength: Int, allowOverLimit: Boolean = false): TextWrite {
        if (newText == textBefore) return TextWrite.Unchanged
        return try {
            state.diffToDelta(newText, replica, clocks = diffClocksOf(state))
            checked(state, textBefore, maxLength, allowOverLimit)
        } catch (exception: IllegalStateException) {
            TextWrite.Failed("too many replicas", TextWriteFailure.TooManyReplicas)
        } catch (exception: IllegalArgumentException) {
            TextWrite.Failed(exception.message ?: "invalid text write")
        }
    }

    /**
     * [block] with its text set to [newText] by a diff write of [deviceId] ([diffReplicaOf]); a block whose state can't
     * be read becomes plain again (its text written as is, state dropped: recovery from a damaged state, never expected).
     * Null when the write is rejected by a limit; [block] itself (same object) when nothing changed.
     */
    fun diffOrPlain(block: Block, newText: String, deviceId: DeviceId, allowOverLimit: Boolean = false): Block? {
        if (stateOf(block) == null) {
            if (addsUnpairedSurrogates(block.text, newText)) return null
            return block.copy(text = newText, textState = null)
        }
        return when (val write = diff(block, newText, diffReplicaOf(deviceId), allowOverLimit)) {
            TextWrite.Unchanged -> block
            is TextWrite.Written -> block.copy(text = write.text, textState = write.textState)
            is TextWrite.Failed -> null
        }
    }

    /**
     * True when [after] holds more lone surrogates than [before] (docs/rtc.md §2.3, "Surrogates"): rejected, so the
     * server never stores one (its SQLite would keep `?`). Counting instead of requiring none keeps a block that
     * somehow holds one from older data writable.
     *
     * Why reject and not repair: apply must stay a pure function of the state and the operation, so every replica that
     * integrates the same delta (the server, a rebase, the live relay of R3) gets the same result; moving an insert out
     * of a pair would need ids or origins the author did not send. A correct client never gets here (every local writer
     * edits whole code points), so a rejection is a bug, kept for recovery like any rejected operation.
     */
    fun addsUnpairedSurrogates(before: String, after: String): Boolean =
        Surrogates.unpairedCount(after) > Surrogates.unpairedCount(before)

    /**
     * A block's [state] after a move (`block.split`, `block.merge`, docs/rtc-r5.md §5), checked like every text write: no
     * lone surrogate added to [textBefore], the length and state limits ([allowOverLimit] as [integrate]), a state that
     * decodes back. Never [TextWrite.Unchanged].
     */
    internal fun checkedMove(state: BlockText, textBefore: String, allowOverLimit: Boolean): TextWrite =
        checked(state, textBefore, OperationLimits.MAX_TEXT_LENGTH, allowOverLimit)

    private fun checked(state: BlockText, textBefore: String, maxLength: Int, allowOverLimit: Boolean): TextWrite {
        val text = state.text
        if (addsUnpairedSurrogates(textBefore, text)) return TextWrite.Failed("the text would hold a lone surrogate (a split emoji)", TextWriteFailure.LoneSurrogate)
        if (text.length > maxLength) return TextWrite.Failed("text longer than $maxLength", TextWriteFailure.TooLong)
        if (state.replicaIds.size > BlockText.MAX_REPLICAS) return TextWrite.Failed("more than ${BlockText.MAX_REPLICAS} replicas", TextWriteFailure.TooManyReplicas)
        val bytes = TextCodec.encode(state)
        if (!allowOverLimit && bytes.size > maxStateBytes(text.length)) {
            return TextWrite.Failed("text state larger than ${maxStateBytes(text.length)} bytes", TextWriteFailure.StateTooLarge)
        }
        // Never store what [stateOf] can't read back (pure, so every replica refuses the same write).
        val decoded = (TextCodec.decode(bytes) as? TextDecodeResult.Ok)?.value
        if (decoded == null || decoded.text != text) return TextWrite.Failed("the text state would not decode", TextWriteFailure.Undecodable)
        return TextWrite.Written(text, base64(bytes))
    }

    @OptIn(ExperimentalEncodingApi::class)
    private fun base64(bytes: ByteArray): String = Base64.encode(bytes)
}

/**
 * A page's title as text CRDT (docs/rtc-r5.md §6, OPS_VERSION 24), exactly as a block's text ([BlockTexts]): the stored
 * [Page.titleState], or for a plain title the implicit seed of `(title, titleVersion)` (version 0, existing pages and an
 * unconfirmed create, seeds as 1). Every title write goes through it (`page.titleDelta`, and `page.rename` as a diff of
 * the author's `~diff` replica), so the stored state always materializes to [Page.title]. Title rules: at most
 * [OperationLimits.MAX_TITLE_LENGTH] characters; state limit as blocks ([BlockTexts.maxStateBytes]).
 */
object PageTitles {
    /** The title's text CRDT, or null when the stored state can't be read (as [BlockTexts.stateOf]). */
    fun stateOf(page: Page): BlockText? = BlockTexts.stateOf(page.title, page.titleVersion, page.titleState)

    /** Integrates [delta] into [page]'s title state and checks the limits on the result. Never throws. */
    fun integrate(page: Page, delta: TextDelta): BlockTexts.TextWrite {
        val state = stateOf(page) ?: return BlockTexts.TextWrite.Failed("page ${page.id} has an unreadable title state", BlockTexts.TextWriteFailure.UnreadableState)
        return BlockTexts.integrate(state, page.title, delta, OperationLimits.MAX_TITLE_LENGTH)
    }

    /** [page] with [write]'s title and state. */
    fun written(page: Page, write: BlockTexts.TextWrite.Written): Page = page.copy(title = write.text, titleState = write.textState)

    /**
     * [page] with its title set to [newTitle] by a diff write of [deviceId] (`page.rename`: last write wins, merged with
     * concurrent title typing, docs/rtc-r5.md §6); a title whose state can't be read becomes plain again (never
     * expected). Null when a limit rejects it; [page] itself (same object) when nothing changed.
     */
    fun diffOrPlain(page: Page, newTitle: String, deviceId: DeviceId): Page? {
        if (newTitle == page.title) return page
        val state = stateOf(page)
        if (state == null) {
            if (BlockTexts.addsUnpairedSurrogates(page.title, newTitle)) return null
            return page.copy(title = newTitle, titleState = null)
        }
        return when (val write = BlockTexts.diff(state, page.title, newTitle, BlockTexts.diffReplicaOf(deviceId), OperationLimits.MAX_TITLE_LENGTH)) {
            BlockTexts.TextWrite.Unchanged -> page
            is BlockTexts.TextWrite.Written -> written(page, write)
            is BlockTexts.TextWrite.Failed -> null
        }
    }
}
