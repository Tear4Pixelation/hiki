package io.hiki.server.iterations

import io.hiki.core.access.AccessPolicy
import io.hiki.core.iterations.IterationDiff
import io.hiki.core.iterations.IterationId
import io.hiki.core.iterations.PageDiff
import io.hiki.core.iterations.RemovedReason
import io.hiki.core.iterations.RowDiff
import io.hiki.core.iterations.Snapshot
import io.hiki.core.iterations.SnapshotCapture
import io.hiki.core.model.PageId
import io.hiki.core.model.PageIterationRow
import io.hiki.core.model.ValuePath
import io.hiki.core.sql.SqlStateView
import io.hiki.server.SyncService

/**
 * Reading iterations as one principal (docs/iterations.md §7.4, §13): View on the page **now** sees the list and the
 * snapshots, **redacted for the reader at read time** exactly as the live page would be: property values without
 * property access are left out (tags stay: they are in the page's scope), frozen rows whose page the reader can't view
 * now are left out (counted), and subpages it can't view are not named. Used by the HTTP routes and the MCP tools.
 */
internal class IterationReads(private val service: SyncService) {
    /** The page's live iterations, newest first, or null when the reader can't view the page (reads as missing). */
    suspend fun list(policy: AccessPolicy, pageId: PageId): List<PageIterationRow>? = service.readState { view, _ ->
        if (!readable(view, policy, pageId)) return@readState null
        view.pageIterationsOfPage(pageId).filter { !it.deleted }
            .sortedWith(compareByDescending<PageIterationRow> { it.atSequence }.thenByDescending { it.createdAt })
    }

    /** One iteration's row and redacted snapshot; null: missing, deleted, of another page, or not viewable. */
    suspend fun read(policy: AccessPolicy, pageId: PageId, iterationId: IterationId): Pair<PageIterationRow, Snapshot>? = service.readState { view, executor ->
        if (!readable(view, policy, pageId)) return@readState null
        val row = view.pageIteration(iterationId)?.takeIf { !it.deleted && it.pageId == pageId } ?: return@readState null
        val snapshot = IterationStore(executor).snapshot(row) ?: return@readState null
        row to redact(snapshot, policy)
    }

    /** The page as it is now, captured like an iteration but as the reader (frozen rows from what the reader sees). */
    suspend fun now(policy: AccessPolicy, pageId: PageId, today: String): Snapshot? = service.readState { view, executor ->
        if (!readable(view, policy, pageId)) return@readState null
        val snapshot = SnapshotCapture.capture(view, pageId, rows = ServerFrozenRows(policy, view, executor, today)) ?: return@readState null
        redact(snapshot, policy)
    }

    /** [from] → [to] (null: now), with the reasons of rows removed since when [to] is now. */
    suspend fun diff(policy: AccessPolicy, pageId: PageId, from: IterationId, to: IterationId?, today: String): PageDiff? {
        val old = read(policy, pageId, from)?.second ?: return null
        val new = if (to == null) now(policy, pageId, today) else read(policy, pageId, to)?.second
        new ?: return null
        val diff = IterationDiff.diff(old, new)
        if (to != null) return diff
        return service.readState { view, _ ->
            diff.copy(
                databases = diff.databases.map { database ->
                    database.copy(
                        rows = database.rows.map { row ->
                            if (row !is RowDiff.Removed) return@map row
                            val page = view.page(row.pageId)
                            val reason = when {
                                page == null -> RemovedReason.DeletedForever
                                page.deleted -> RemovedReason.InTrash
                                else -> RemovedReason.NoLongerMatches
                            }
                            row.copy(reason = reason)
                        },
                    )
                },
            )
        }
    }

    private suspend fun readable(view: SqlStateView, policy: AccessPolicy, pageId: PageId): Boolean {
        val page = view.page(pageId) ?: return false
        return !page.isTypeDescription && policy.canView(pageId)
    }

    companion object {
        /** [snapshot] as [policy]'s principal may see it now (§13). */
        fun redact(snapshot: Snapshot, policy: AccessPolicy): Snapshot {
            val valuesVisible = policy.canViewPropertyValues(snapshot.pageId)
            val properties = if (valuesVisible) {
                snapshot.properties
            } else {
                snapshot.properties.filter { io.hiki.core.properties.isTagsPath(ValuePath.fromStorageKey(it.path)) }
            }
            val databases = snapshot.databases.map { table ->
                val visible = table.rows.filter { policy.canView(it.pageId) }
                val rows = visible.map { row ->
                    if (policy.canViewPropertyValues(row.pageId)) row else row.copy(cells = row.cells.filterKeys { it == "tags" })
                }
                table.copy(rows = rows, rowsHidden = table.rowsHidden + (table.rows.size - visible.size))
            }
            return snapshot.copy(
                properties = properties,
                subpages = snapshot.subpages.filter { policy.canView(it.pageId) },
                databases = databases,
            )
        }
    }
}
