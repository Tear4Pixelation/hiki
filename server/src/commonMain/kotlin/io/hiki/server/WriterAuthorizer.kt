package io.hiki.server

import io.hiki.core.access.AccessPolicy
import io.hiki.core.access.FootprintVerdict
import io.hiki.core.access.PrincipalFacts
import io.hiki.core.access.Refusal
import io.hiki.core.operations.ApplyResult
import io.hiki.core.operations.BulkMarkOrigin
import io.hiki.core.operations.Change
import io.hiki.core.operations.ChangeAuthorizer
import io.hiki.core.operations.Footprint
import io.hiki.core.operations.ReaderFootprintView
import io.hiki.core.operations.RejectionReason
import io.hiki.core.operations.RowReader
import io.hiki.core.operations.RowWrite
import io.hiki.core.operations.TreeReader
import io.hiki.core.operations.auditRowWrites
import io.hiki.core.operations.bulkMarkOf
import io.hiki.core.operations.bulkMarkOriginOf
import io.hiki.core.operations.isBulk

/**
 * The writer's authorization of one pushed operation (docs/accounts.md A19), change by change at its place in the
 * order:
 *
 * 1. **Footprint check** before a change applies: every need, evaluated with [AccessPolicy] over the [index] as it is
 *    at that point (earlier changes of the operation and earlier operations of the commit included). A need on
 *    something the principal can't view → `notFound`; one it can view but not meet → `readOnly`; never a detail.
 * 2. **`BulkIntact` on the server** (A22): a `value.revertBulk` with `intact` is refused with `undoConflict` when the
 *    rows the bulk change marked were changed since (fewer rows carry the mark than it recorded).
 * 3. **Row audit** after it applied: every row it wrote must be writable by the principal ([auditRowWrites]). A
 *    violation means a footprint is too weak: the operation is refused (`notPossible` to the author, who learns
 *    nothing), [onViolation] logs `footprintViolation(kind)` and counts it (tests fail on any).
 * 4. The change's rows go into the [index] (so the next change sees them), journaled: the writer rolls the index back
 *    if the operation is refused later.
 *
 * Also records the bulk mark origins of the bulk changes it lets through ([bulkMarks]), for the writer to store.
 */
internal class WriterAuthorizer(
    private val facts: PrincipalFacts,
    private val index: AccessIndex,
    private val storedBulkMark: (String) -> StoredBulkMark?,
    private val operationId: io.hiki.core.model.OperationId,
    private val onViolation: (kind: String) -> Unit,
) : ChangeAuthorizer {
    private var policy: AccessPolicy? = null
    private var policyVersion = -1L
    private var footprint: Footprint? = null
    private var policyBefore: AccessPolicy? = null

    /** The bulk changes' marks and origins, in change order (stored by the writer when the operation commits). */
    val bulkMarks = LinkedHashMap<String, BulkMarkOrigin>()

    /** Every change's footprint, in change order (RTC R3: the live relay rule needs "touches only page P", A29). */
    val footprints = ArrayList<Footprint>()

    private fun currentPolicy(): AccessPolicy {
        val cached = policy
        if (cached != null && policyVersion == index.version) return cached
        return AccessPolicy(facts, index).also {
            policy = it
            policyVersion = index.version
        }
    }

    override suspend fun beforeChange(index: Int, change: Change, view: TreeReader): ApplyResult.Rejected? {
        val footprintView = ReaderFootprintView(view) { mark -> storedBulkMark(mark)?.origin ?: bulkMarks[mark] }
        val changeFootprint = change.footprint(footprintView)
        val policy = currentPolicy()
        val verdict = policy.check(changeFootprint)
        if (verdict is FootprintVerdict.Refused) {
            // A purge of a page the author can see, refused for a page below it: readOnly whether that subpage is hidden
            // or only not Full, so the refusal doesn't tell a hidden subpage from a view-only one.
            if (change is Change.PagePurge && policy.canView(change.pageId)) return rejected(RejectionReason.ReadOnly)
            // A kind this build doesn't know says so (it names nothing in the workspace); apply would answer the same.
            return rejected(if (change is Change.Unknown) RejectionReason.UnsupportedKind else reasonOf(verdict.refusal))
        }
        if (change is Change.ValueRevertBulk && change.intact) {
            val recorded = storedBulkMark(change.mark)
            if (recorded != null && view.valuesMarked(change.mark).size.toLong() != recorded.rowCount) {
                return rejected(RejectionReason.UndoConflict)
            }
        }
        if (change.isBulk) bulkMarkOriginOf(change, view)?.let { bulkMarks[bulkMarkOf(operationId, index)] = it }
        footprint = changeFootprint
        footprints += changeFootprint
        policyBefore = policy
        return null
    }

    override suspend fun afterChange(index: Int, change: Change, writes: List<RowWrite>, before: RowReader): ApplyResult.Rejected? {
        val violations = auditRowWrites(checkNotNull(footprint), writes, checkNotNull(policyBefore), before)
        if (violations.isNotEmpty()) {
            onViolation(change.kind)
            return rejected(RejectionReason.NotPossible)
        }
        for (write in writes) this.index.applyRow(write.after)
        return null
    }

    private fun rejected(reason: RejectionReason) = ApplyResult.Rejected(reason, detail = "", changeIndex = null)

    companion object {
        /** How a footprint refusal reads (A19 (35)): hidden or missing → notFound, visible but not editable → readOnly. */
        fun reasonOf(refusal: Refusal): RejectionReason = when (refusal) {
            Refusal.NotFound -> RejectionReason.NotFound
            Refusal.ReadOnly -> RejectionReason.ReadOnly
            Refusal.SystemOnly, Refusal.Invalid -> RejectionReason.NotPossible
        }

        /**
         * What apply's own validation says, as an author who isn't complete may hear it (A19 (35)): anything that could
         * be about a row they can't see (an id that exists, a cycle through a hidden ancestor, a depth counted through
         * hidden pages, a missing row) becomes `notPossible` or `notFound` without detail; envelope problems keep their
         * reason. Complete authors (who see every row) get the full answer.
         */
        fun redact(reason: RejectionReason, detail: String, complete: Boolean): Pair<RejectionReason, String> {
            if (complete) return reason to detail
            val redacted = when (reason) {
                RejectionReason.AlreadyExists, RejectionReason.Cycle, RejectionReason.TreeTooDeep -> RejectionReason.NotPossible
                else -> reason
            }
            return redacted to ""
        }
    }
}
