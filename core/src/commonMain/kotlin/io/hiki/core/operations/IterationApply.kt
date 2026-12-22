package io.hiki.core.operations

import io.hiki.core.comments.CommentAuthorRef
import io.hiki.core.iterations.IterationId
import io.hiki.core.iterations.IterationKind
import io.hiki.core.iterations.IterationLimits
import io.hiki.core.model.PageIterationRow
import io.hiki.core.model.isValidUuid

/**
 * Applies the iteration kinds (docs/iterations.md §7.2, §15, OPS_VERSION 27) to the [overlay]. Who may do what is the
 * footprint's; apply checks shape and existence, the same on every replica. The snapshot is not captured here (apply is
 * pure): the server fills in the capture fields of the row in the same commit (`IterationCapture`). Writes to a deleted
 * iteration are accepted no-ops, so concurrent actions never reject.
 */
internal class IterationChangeApplier(
    private val overlay: OverlayView,
    private val operation: Operation,
    private val context: ApplyContext,
) {
    private val now: Long get() = (context.receivedAt ?: operation.createdAt).toEpochMilliseconds()

    suspend fun apply(change: Change) {
        when (change) {
            is Change.PageSaveIteration -> save(change)
            is Change.IterationEdit -> edit(change)
            is Change.IterationDelete -> delete(change)
            is Change.IterationKeep -> keep(change)
            is Change.IterationSetPublished -> setPublished(change)
            else -> throw IllegalArgumentException("not an iteration change: ${change.kind}")
        }
    }

    private suspend fun save(change: Change.PageSaveIteration) {
        // An operation saving an iteration holds nothing else: the snapshot is the page after everything ordered before.
        if (operation.changes.any { it !is Change.PageSaveIteration }) {
            reject(RejectionReason.Malformed, "page.saveIteration must be alone in its operation")
        }
        requireIterationId(change.iterationId)
        requirePageId(change.pageId, "pageId")
        requireAuthor(change.author)
        val message = requireMessage(change.message)
        change.body?.let { if (it.length > MAX_BODY_LENGTH) reject(RejectionReason.Malformed, "body too long") }
        change.restoredFrom?.let { requireIterationId(it) }
        if (overlay.pageIteration(change.iterationId) != null) reject(RejectionReason.AlreadyExists, "iteration ${change.iterationId}")
        val page = overlay.page(change.pageId) ?: reject(RejectionReason.NotFound, "page ${change.pageId}")
        if (page.isTypeDescription) reject(RejectionReason.Malformed, "a type's description page has no iterations")
        overlay.write(
            null,
            PageIterationRow(
                id = change.iterationId,
                pageId = change.pageId,
                kind = change.iterationKind,
                message = message,
                author = change.author,
                createdAt = change.importedAt ?: now,
                body = change.body,
                restoredFrom = change.restoredFrom,
                keep = change.keep && change.iterationKind.automatic,
                movedFrom = change.movedFrom?.take(MAX_MOVED_FROM_LENGTH),
            ),
        )
    }

    private suspend fun edit(change: Change.IterationEdit) {
        val message = requireMessage(change.message)
        val iteration = existing(change.iterationId)
        if (iteration.deleted || iteration.message == message) return
        overlay.write(iteration, iteration.copy(message = message, editedAt = now))
    }

    private suspend fun delete(change: Change.IterationDelete) {
        val iteration = existing(change.iterationId)
        if (iteration.deleted) return
        overlay.write(iteration, iteration.copy(deleted = true))
    }

    private suspend fun keep(change: Change.IterationKeep) {
        val iteration = existing(change.iterationId)
        if (iteration.deleted || iteration.keep == change.keep) return
        if (!iteration.automatic) reject(RejectionReason.Malformed, "only automatic iterations are kept")
        overlay.write(iteration, iteration.copy(keep = change.keep))
    }

    private suspend fun setPublished(change: Change.IterationSetPublished) {
        val iteration = existing(change.iterationId)
        if (iteration.kind != IterationKind.Published) reject(RejectionReason.Malformed, "not a published iteration")
        if (iteration.deleted || iteration.published == change.published) return
        val updated = if (change.published) iteration.copy(unpublishedAt = null, keep = false) else iteration.copy(unpublishedAt = now, keep = false)
        overlay.write(iteration, updated)
    }

    private suspend fun existing(iterationId: IterationId): PageIterationRow {
        requireIterationId(iterationId)
        return overlay.pageIteration(iterationId) ?: reject(RejectionReason.NotFound, "iteration $iterationId")
    }

    private fun requireIterationId(iterationId: IterationId) {
        if (!isValidUuid(iterationId.value)) reject(RejectionReason.Malformed, "iterationId")
    }

    private fun requireMessage(message: String): String =
        IterationLimits.normalizeMessage(message)?.takeIf { it == message } ?: reject(RejectionReason.Malformed, "message")

    private fun requireAuthor(author: CommentAuthorRef) {
        val valid = when (author) {
            is CommentAuthorRef.Person -> isPrincipalId(author.userId)
            is CommentAuthorRef.Agent -> isPrincipalId(author.agentId) && isPrincipalId(author.ownerUserId)
            is CommentAuthorRef.Link -> isPrincipalId(author.linkId) && author.displayName.length <= OperationLimits.MAX_TITLE_LENGTH
            CommentAuthorRef.System -> true
        }
        if (!valid) reject(RejectionReason.Malformed, "bad author")
    }

    private fun isPrincipalId(value: String): Boolean =
        value.isNotEmpty() && value.length <= 64 && value.all { it.isLetterOrDigit() || it == '-' || it == '_' }

    private companion object {
        const val MAX_BODY_LENGTH: Int = 10_000
        const val MAX_MOVED_FROM_LENGTH: Int = 200
    }
}

/** True for the kinds an iteration's apply handles. */
internal val Change.isIterationChange: Boolean
    get() = this is Change.PageSaveIteration || this is Change.IterationEdit || this is Change.IterationDelete || this is Change.IterationKeep ||
        this is Change.IterationSetPublished
