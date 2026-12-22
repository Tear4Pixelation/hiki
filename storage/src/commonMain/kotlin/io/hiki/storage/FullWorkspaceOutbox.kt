package io.hiki.storage

import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.Operation
import io.hiki.core.operations.RowReader
import io.hiki.core.operations.isBulk
import io.hiki.core.sql.SqlExecutor
import io.hiki.core.sql.SqlValue
import io.hiki.core.sync.FullWorkspaceRules

/**
 * The client half of deploy.md D2 "When a workspace is full": a full workspace takes only deletes
 * ([FullWorkspaceRules]), and the server takes a device's operations strictly in device-sequence order. Deletes queued
 * behind refused operations would never get through, so the outbox moves them ahead, but only where that can't change
 * any outcome:
 *
 * - a delete moves ahead only of operations that name nothing it names (every id anywhere in either operation: ids,
 *   value paths, text references), where a refused operation also "names" the ancestors of the pages it touches and
 *   the page of each block it touches, so a page's delete never passes work inside its subtree;
 * - a bulk or unknown change among the refused operations stops all moving behind it (it reaches rows it doesn't name);
 * - only content deletes move ([FullWorkspaceRules.mayMoveAheadWhenFull]); schema deletes wait their turn.
 *
 * Two operations that touch disjoint rows commute, so the server ends in the same state either way and every operation
 * applies (or is refused) as it would have in the original order. The order among the moved deletes, and among the
 * operations left behind, is kept. The rewrite runs inside a rebase (unwind, reorder, re-apply), reusing the outbox's
 * device sequences, after a feed confirmed everything the server had taken: what is reordered was never accepted.
 */
internal object FullWorkspaceOutbox {
    private val ID_PATTERN = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")

    /** A tree deeper than this is cut short when collecting ancestors (pages are far shallower, see Apply's depth rule). */
    private const val MAX_ANCESTORS = 1_000

    /** One outbox row as stored. */
    class Entry(val deviceSequence: Long, val operationId: String, val operationJson: String, val createdAt: String) {
        val operation: Operation by lazy { HikiJson.client.decodeFromString(Operation.serializer(), operationJson) }
    }

    /** Every id [entry] names anywhere in its changes, lower case (its own operation and device ids left out). */
    private fun namedIds(entry: Entry): Set<String> {
        val ids = ID_PATTERN.findAll(entry.operationJson).mapTo(HashSet()) { it.value.lowercase() }
        ids -= entry.operation.operationId.value.lowercase()
        ids -= entry.operation.deviceId.value.lowercase()
        return ids
    }

    /** What a moving delete touches: the ids it names and the page of each block among them. */
    private suspend fun directScope(entry: Entry, reader: RowReader): Set<String> {
        val scope = HashSet(namedIds(entry))
        for (id in scope.toList()) reader.block(BlockId(id))?.let { scope += it.pageId.value.lowercase() }
        return scope
    }

    /** What a refused operation touches: the ids it names, the page of each block, and every ancestor of those pages. */
    private suspend fun expandedScope(entry: Entry, reader: RowReader): Set<String> {
        val scope = HashSet<String>()
        for (id in namedIds(entry)) {
            scope += id
            val pageId = reader.block(BlockId(id))?.pageId ?: PageId(id)
            var current = reader.page(pageId)
            var steps = 0
            while (current != null && steps++ < MAX_ANCESTORS) {
                scope += current.id.value.lowercase()
                current = current.parentId?.let { reader.page(it) }
            }
        }
        return scope
    }

    /**
     * True if [operations] (the outbox in order) hold a content delete behind an operation a full workspace refuses: a
     * cheap check before [plan], which needs a rebase.
     */
    fun mayPromote(operations: List<Operation>): Boolean {
        val firstRefused = operations.indexOfFirst { !FullWorkspaceRules.mayPushWhenFull(it) }
        if (firstRefused < 0) return false
        return operations.drop(firstRefused + 1).any { operation -> operation.changes.all(FullWorkspaceRules::mayMoveAheadWhenFull) }
    }

    /**
     * The outbox order to push while the workspace is full: the leading deletes, then the deletes that may move ahead
     * (see the class), then the rest, each group in its own order. Null if nothing moves. [reader] is the confirmed
     * state (inside a rebase, before re-applying).
     */
    suspend fun plan(entries: List<Entry>, reader: RowReader): List<Entry>? {
        val leading = ArrayList<Entry>()
        val moved = ArrayList<Entry>()
        val refused = ArrayList<Entry>()
        val refusedScope = HashSet<String>()
        var barrier = false
        for (entry in entries) {
            val operation = entry.operation
            if (refused.isEmpty() && FullWorkspaceRules.mayPushWhenFull(operation)) {
                leading += entry
                continue
            }
            val moves = refused.isNotEmpty() && !barrier && operation.changes.isNotEmpty() &&
                operation.changes.all(FullWorkspaceRules::mayMoveAheadWhenFull) &&
                directScope(entry, reader).none { it in refusedScope }
            if (moves) {
                moved += entry
                continue
            }
            refused += entry
            if (operation.changes.any { it.isBulk || it is Change.Unknown }) barrier = true
            if (!barrier) refusedScope += expandedScope(entry, reader)
        }
        if (moved.isEmpty()) return null
        return leading + moved + refused
    }

    /**
     * Rewrites the outbox as [order] on the same device sequences ([entries] in their old order), re-encoding only the
     * operations whose sequence changes. Returns how many moved.
     */
    suspend fun rewrite(executor: SqlExecutor, entries: List<Entry>, order: List<Entry>): Int {
        require(entries.size == order.size)
        val sequences = entries.map { it.deviceSequence }
        var changed = 0
        for (entry in entries) executor.execute(ClientSql.DELETE_OUTBOX, listOf(SqlValue.Integer(entry.deviceSequence)))
        for ((i, entry) in order.withIndex()) {
            val sequence = sequences[i]
            val json = if (sequence == entry.deviceSequence) {
                entry.operationJson
            } else {
                changed++
                HikiJson.client.encodeToString(Operation.serializer(), entry.operation.copy(deviceSequence = sequence))
            }
            executor.execute(
                ClientSql.INSERT_OUTBOX,
                listOf(SqlValue.Integer(sequence), SqlValue.Text(entry.operationId), SqlValue.Text(json), SqlValue.Text(entry.createdAt)),
            )
        }
        return changed
    }

    /** Reads the whole outbox in order. */
    suspend fun read(executor: SqlExecutor): List<Entry> =
        executor.query(ClientSql.SELECT_OUTBOX_ROWS) { row -> Entry(row.long(0), row.text(1), row.text(2), row.text(3)) }
}
