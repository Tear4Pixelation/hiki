package io.hiki.server

import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.operations.BlockTexts
import io.hiki.core.sql.SharedSchema
import io.hiki.core.text.TextCodec
import io.hiki.core.text.TextDecodeResult
import io.hiki.core.text.TextDelta
import io.hiki.core.text.TextEpoch
import kotlinx.serialization.Serializable
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes

/**
 * RTC R5.2, the epoch reset (docs/rtc-r5.md §3, workspace schema 21):
 *
 * - `blocks.reseeded_at` ([SharedSchema.ADD_BLOCK_RESEEDED_AT]): the version a reset gave the block (`Block.reseededAt`).
 * - `text_epochs(target, seed_version, reseeded_at, old_state, at_sequence, at_time)`: the translation archive (§3.3),
 *   server-only, never in the feed. One row per reset: the state at the moment of the reset (what stale deltas name)
 *   and the version it became. Kept 90 days (the feed's and replicas' retention: a device away longer gets a full
 *   `replace`), pruned by the hourly job. `target` is `b:<blockId>` (titles, R5.3, will use `t:<pageId>`).
 */
internal object EpochSchema {
    /** What schema 21 adds to an existing file (a new file gets `reseeded_at` from [SharedSchema.createBlocks]). */
    val migration: List<String> = listOf(SharedSchema.ADD_BLOCK_RESEEDED_AT) + listOf(
        """CREATE TABLE IF NOT EXISTS text_epochs(
            target TEXT NOT NULL,
            seed_version INTEGER NOT NULL,
            reseeded_at INTEGER NOT NULL,
            old_state TEXT NOT NULL,
            at_sequence INTEGER NOT NULL,
            at_time INTEGER NOT NULL,
            PRIMARY KEY(target, seed_version))""",
        "CREATE INDEX IF NOT EXISTS text_epochs_time ON text_epochs(at_time)",
    )

    /** The archive table alone (part of a new database; `blocks` already has the column there). */
    val tables: List<String> = migration.drop(1)

    const val INSERT_EPOCH =
        "INSERT OR REPLACE INTO text_epochs(target, seed_version, reseeded_at, old_state, at_sequence, at_time) VALUES (?, ?, ?, ?, ?, ?)"
    const val SELECT_EPOCH = "SELECT reseeded_at, old_state FROM text_epochs WHERE target = ? AND seed_version = ?"
    const val SELECT_EPOCHS_OF = "SELECT seed_version, reseeded_at, old_state FROM text_epochs WHERE target = ? ORDER BY seed_version"
    const val PRUNE_EPOCHS = "DELETE FROM text_epochs WHERE at_time < ?"
    const val COUNT_EPOCHS = "SELECT COUNT(*), COALESCE(SUM(length(old_state)), 0) FROM text_epochs"

    fun blockTarget(blockId: BlockId): String = "b:" + blockId.value

    /**
     * Idle blocks over the soft threshold (§3.2): a state, not deleted, decoded state bytes (from the base64 length)
     * over `factor × UTF-8 bytes of the text + bytes`, no text write since sequence `?` (row_versions.changed_at).
     */
    const val SELECT_SOFT_CANDIDATES = """SELECT b.id, b.page_id FROM blocks b
        LEFT JOIN row_versions v ON v.entity_kind = 'block' AND v.entity_id = b.id
        WHERE b.text_state IS NOT NULL AND b.deleted = 0
          AND length(b.text_state) * 3 / 4 > ? * length(CAST(b.text AS BLOB)) + ?
          AND COALESCE(v.changed_at, 0) < ?
        ORDER BY length(b.text_state) DESC, b.id LIMIT ?"""

    /** The longest chain of resets followed for one stale delta (a guard; a real chain is a handful). */
    const val MAX_CHAIN = 64
}

/**
 * The reset's settings (docs/rtc-r5.md §3.2, §10; deploy.md "Epoch reset"), read once from the environment:
 *
 * - `HIKI_RTC_RESEED`: `off` stops new resets (the kill switch). Translation of stale deltas stays on: it is needed
 *   for resets already made. With resets off a write past the state limit is rejected again (as before R5.2).
 * - `HIKI_RTC_RESEED_SOFT_FACTOR`, `HIKI_RTC_RESEED_SOFT_BYTES`: the soft threshold `factor × text UTF-8 bytes + bytes`.
 *   The approved target is 8 and 16 KB; this release starts **high** (factor 8, 48 KB: in practice only the hard path
 *   resets) for the soak, then the default moves down. `HIKI_RTC_RESEED_SOFT_FACTOR=0 HIKI_RTC_RESEED_SOFT_BYTES=1` on a
 *   dev server resets every idle block with a state.
 * - `HIKI_RTC_RESEED_IDLE`: how long a block must go without a text write before a soft reset (default 30 minutes).
 *
 * [hardBytes]: a lower hard limit than the core's `4 × text + 64 KB` (tests and the simulation only).
 */
data class ReseedSettings(
    val enabled: Boolean = true,
    val softFactor: Long = DEFAULT_SOFT_FACTOR,
    val softBytes: Long = DEFAULT_SOFT_BYTES,
    val idle: Duration = DEFAULT_IDLE,
    val hardBytes: Long? = null,
    val maxSoftPerRun: Int = MAX_SOFT_PER_RUN,
) {
    /** True when [block]'s stored state is past the hard limit: reset in the same commit as the write. */
    fun exceedsHard(block: Block): Boolean {
        if (block.textState == null) return false
        if (BlockTexts.exceedsLimit(block)) return true
        return hardBytes != null && BlockTexts.stateBytes(block) > hardBytes
    }

    /** True when [block]'s stored state is past the soft threshold. */
    fun exceedsSoft(block: Block): Boolean =
        block.textState != null && BlockTexts.stateBytes(block) > softFactor * block.text.encodeToByteArray().size + softBytes

    companion object {
        const val DEFAULT_SOFT_FACTOR: Long = 8
        const val DEFAULT_SOFT_BYTES: Long = 48 * 1024
        val DEFAULT_IDLE: Duration = 30.minutes
        const val MAX_SOFT_PER_RUN: Int = 1_000
        const val SOFT_COMMIT: Int = 100

        /** How long the archive keeps a reset's old state (§3.3). */
        val ARCHIVE_RETENTION: Duration = 90.days

        /** Resets off (tests that don't look at them, and `HIKI_RTC_RESEED=off`). */
        val OFF: ReseedSettings = ReseedSettings(enabled = false)

        fun fromEnvironment(read: (String) -> String? = ::environmentVariable, warn: (String) -> Unit = {}): ReseedSettings {
            val enabledText = read("HIKI_RTC_RESEED")?.trim()?.lowercase()
            val enabled = enabledText.isNullOrEmpty() || enabledText !in setOf("off", "false", "0", "no")
            fun number(name: String, default: Long): Long {
                val text = read(name)?.trim() ?: return default
                return text.toLongOrNull()?.takeIf { it >= 0 } ?: default.also { warn("$name=$text is not a whole number ≥ 0; using $default") }
            }
            val idleText = read("HIKI_RTC_RESEED_IDLE")?.trim()?.lowercase()
            val idle = if (idleText.isNullOrEmpty()) {
                DEFAULT_IDLE
            } else {
                Duration.parseOrNull(idleText)?.takeIf { !it.isNegative() } ?: DEFAULT_IDLE.also { warn("HIKI_RTC_RESEED_IDLE=$idleText is not a duration (e.g. 30m); using 30m") }
            }
            return ReseedSettings(enabled, number("HIKI_RTC_RESEED_SOFT_FACTOR", DEFAULT_SOFT_FACTOR), number("HIKI_RTC_RESEED_SOFT_BYTES", DEFAULT_SOFT_BYTES), idle)
        }
    }
}

/** The settings of this process (read once from the environment; warnings go to standard error). */
val configuredReseedSettings: ReseedSettings by lazy {
    ReseedSettings.fromEnvironment(warn = { message -> println("hiki: $message") })
}

/**
 * What the reset did since the server started, and the archive now (docs/rtc-r5.md §4.3; `SyncHealth.epochs`, the
 * server log). Soak signals: resets per day, translations and their fallbacks.
 */
@Serializable
data class EpochResetMetrics(
    val enabled: Boolean,
    val softResets: Long,
    val hardResets: Long,
    val translatedOperations: Long,
    val fallbackCopies: Long,
    val archiveRows: Long,
    val archiveBytes: Long,
    /** docs/rtc-r5.md §5 (R5.4): `block.split` / `block.merge` that moved characters since the start. */
    val textMoves: Long = 0,
    /** Operations whose deltas or split were routed to where characters went (§5.2) since the start. */
    val routedOperations: Long = 0,
    /** Rows of the routing table `text_moves` now. */
    val moveRows: Long = 0,
)

/** One archive row read back: the old state decoded. Null when it can't be decoded (a bug; the delta then falls back). */
internal fun archivedEpoch(reseededAt: Long, oldState: String): TextEpoch? {
    val limits = TextCodec.Limits(maxReplicas = io.hiki.core.text.BlockText.MAX_REPLICAS * 2)
    val decoded = (TextCodec.decodeBase64(oldState, limits) as? TextDecodeResult.Ok)?.value ?: return null
    return TextEpoch(decoded, reseededAt)
}

/**
 * docs/rtc-r5.md §3.4 "Fallback": what a stale delta whose archive is gone still typed, for a conflict copy: its
 * inserted characters that the same delta doesn't delete, in its order. Empty when nothing is left.
 */
internal fun fallbackTextOf(delta: TextDelta): String = buildString {
    for (insert in delta.inserts) {
        for (offset in insert.text.indices) {
            val clock = insert.id.clock + offset
            val deletedBySelf = delta.deletes.any { it.replica == insert.id.replica && clock >= it.clock && clock - it.clock < it.length }
            if (!deletedBySelf) append(insert.text[offset])
        }
    }
}
