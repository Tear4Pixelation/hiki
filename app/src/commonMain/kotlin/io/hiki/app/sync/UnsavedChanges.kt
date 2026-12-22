package io.hiki.app.sync

import io.hiki.core.model.OperationId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.operations.RejectionReason
import io.hiki.core.properties.TypeRegistry
import io.hiki.storage.RejectedOperation
import kotlin.time.Instant

/**
 * A local operation the server refused (docs/operations.md §6.4), described for the user: what it would have done
 * ([changes], one line per change) and why it was refused ([reason]). Its content stays in `rejected_operations`.
 */
data class UnsavedOperation(
    val changes: List<String>,
    val reason: String,
    val rejectedAt: Instant,
    /** Refused because the page is gone for this user (hidden or missing): ui-share.md §5's refused-after-reconnect. */
    val accessRefused: Boolean = false,
    /** The refused operation, for acknowledging it when the list is closed ([SessionSync.acknowledgeRefused]). */
    val operationId: OperationId? = null,
)

/** Turns rejected operations into [UnsavedOperation]s. [titleOf] gives a page's current title, null if unknown. */
object UnsavedChanges {
    /** Longest text excerpt shown for a block change. */
    private const val EXCERPT_LENGTH = 120

    /**
     * [typeOfDescription] gives the name of the type whose hidden description page (ui-types.md T1) a page id is, null
     * for any other page: block changes there are about the type's description, not a page of the tree. [registry]
     * names the properties and types of property changes (null: unknown).
     */
    fun describe(
        rejected: RejectedOperation,
        titleOf: (PageId) -> String?,
        typeOfDescription: (PageId) -> String? = { null },
        registry: TypeRegistry? = null,
    ): UnsavedOperation = UnsavedOperation(
        changes = rejected.operation.changes.map { change -> describe(change, titleOf, typeOfDescription, registry) },
        reason = reasonText(rejected.reason, rejected.reasonName),
        rejectedAt = rejected.rejectedAt,
        // Only a page that is gone for this user: a view-only refusal has its own banner (§5) and its own words.
        accessRefused = rejected.reason == RejectionReason.NotFound,
        operationId = rejected.operation.operationId,
    )

    fun describe(
        change: Change,
        titleOf: (PageId) -> String?,
        typeOfDescription: (PageId) -> String? = { null },
        registry: TypeRegistry? = null,
    ): String {
        fun page(pageId: PageId): String = "“${titleOf(pageId) ?: "Untitled"}”"
        fun description(pageId: PageId): String? = typeOfDescription(pageId)?.let(::descriptionChanged)
        return when (change) {
            is Change.PageCreate -> "New page “${change.title}”"
            is Change.PageRename -> "${page(change.pageId)} renamed to “${change.title}”"
            is Change.PageTitleDelta -> "Title of ${page(change.pageId)} edited: “${excerpt(change.delta.inserts.joinToString("") { it.text })}”"
            is Change.PageMove -> "${page(change.pageId)} moved"
            is Change.PageDelete -> "${page(change.pageId)} moved to the trash"
            is Change.PageRestore -> "${page(change.pageId)} restored from the trash"
            is Change.PagePurge -> "${page(change.pageId)} deleted forever"
            is Change.BlockCreate -> description(change.pageId) ?: "New text on ${page(change.pageId)}: “${excerpt(change.text)}”"
            is Change.BlockEditText -> "Text edited: “${excerpt(change.text)}”"
            is Change.BlockTextDelta -> "Text edited: “${excerpt(change.delta.inserts.joinToString("") { it.text })}”"
            is Change.BlockReseed -> "Text housekeeping"
            is Change.BlockSplit -> "A paragraph split in two"
            is Change.BlockMerge -> "Two paragraphs joined"
            is Change.BlockMove -> description(change.pageId) ?: "A paragraph moved to ${page(change.pageId)}"
            // A type's description (T1), and the copy of one by ⋮ → Duplicate (T5; the copy's type is then unknown).
            is Change.TypeCreateDescription -> description(change.pageId) ?: ANY_DESCRIPTION_CHANGED
            is Change.PageCopyBlocks -> description(change.toPageId)
                ?: typeOfDescription(change.fromPageId)?.let { typeName -> "The description of type “$typeName” was copied" }
                ?: ANY_DESCRIPTION_CHANGED
            is Change.BlockDelete -> "A paragraph deleted"
            is Change.BlockRestore -> "A paragraph restored"
            // TEMPORARY: plain wording for the M7 database kinds until their UI wording is designed.
            is Change.DatabaseSet -> "A database view changed"
            is Change.CanvasSet -> "An item on a canvas moved or changed"
            // TEMPORARY: plain wording for the saved-view kinds (D11) until their UI wording is designed.
            is Change.SavedViewCreate -> "A saved view was created"
            is Change.SavedViewSet -> "A saved view changed"
            is Change.SavedViewDelete -> "A saved view was deleted"
            is Change.SavedViewRestore -> "A saved view was restored"
            is Change.RewriteFormula -> "A formula changed"
            is Change.RenameSharedField -> "A view’s columns changed"
            // TEMPORARY: plain wording for the M6 property kinds until their UI is designed (no mockup yet).
            is Change.PageAddType, is Change.PageRemoveType -> "${page(changePageId(change))}: types changed"
            is Change.PageSetPreview -> "${page(changePageId(change))}: preview changed"
            is Change.PageMoveType -> "${page(changePageId(change))}: types reordered"
            is Change.ValueDeclare -> "${page(changePageId(change))}: a property changed"
            is Change.ValueSet, is Change.ValueMove, is Change.ValueDelete, is Change.ValueRestore, is Change.ValueRekey ->
                "${page(changePageId(change))}: a property changed"
            is Change.TypeCreate, is Change.TypeRename, is Change.TypeDelete, is Change.TypeRestore,
            is Change.PropertyCreate, is Change.PropertyRename, is Change.PropertySetValueType, is Change.PropertySetMayBeEmpty,
            is Change.PropertyMoveChoice, is Change.PropertySetChoiceColor, is Change.PropertySetChoiceIcon, is Change.PropertyRenameChoice,
            is Change.PropertySetShareable, is Change.PropertySetDefault, is Change.PropertyMove, is Change.PropertyDelete,
            is Change.PropertyRestore, is Change.PropertyFillMissing, is Change.PropertyDeleteValues,
            is Change.PropertyConvertValues, is Change.PropertyNestValues, is Change.PropertySetNestedInto, is Change.PropertyRelocateValues,
            is Change.ValueRevertBulk,
            is Change.PropertyAdoptValues, is Change.PropertySetPreview, is Change.TypeReleaseValues, is Change.TypeSetIcon,
            is Change.PropertyRenameWithValues, is Change.PropertySetFormula, is Change.PropertyReleaseValues,
            -> "A type was changed"
            // "Subproperty “num” added to “Book”"
            is Change.PropertyCreateChild -> {
                val typeName = registry?.property(change.parentId)?.let { parent -> registry.type(parent.typeId)?.name }
                "Subproperty “${change.name}” added" + (typeName?.let { " to “$it”" } ?: "")
            }
            // "Preview name of “ka.num” changed"
            is Change.PropertySetPreviewName -> registry?.takeIf { it.property(change.propertyId) != null }
                ?.let { "Preview name of “${it.dottedName(change.propertyId)}” changed" }
                ?: "A preview name was changed"
            // Comments (docs/comments.md §8): plain wording, never the comment's text.
            is Change.CommentCreate -> "A comment on ${page(change.pageId)}"
            is Change.CommentReply -> "A reply to a comment"
            is Change.CommentEdit -> "A comment edited"
            is Change.CommentDelete, is Change.CommentDeleteThread -> "A comment deleted"
            is Change.CommentRestore -> "A comment restored"
            is Change.CommentResolve -> if (change.resolved) "A comment thread resolved" else "A comment thread reopened"
            is Change.CommentReact -> "A reaction to a comment"
            is Change.CommentReanchor -> "A comment moved with its text"
            // Iterations (docs/iterations.md §7.5).
            is Change.PageSaveIteration -> "Iteration “${change.message}” of ${page(change.pageId)}"
            is Change.IterationEdit -> "An iteration's message edited"
            is Change.IterationDelete -> "An iteration deleted"
            is Change.IterationKeep -> if (change.keep) "An iteration kept" else "An iteration no longer kept"
            is Change.IterationSetPublished -> if (change.published) "An iteration published again" else "An iteration unpublished"
            is Change.Unknown -> "A change this version of Hiki can't show (${change.kind})"
        }
    }

    /** "The description of type “Book” was changed". */
    fun descriptionChanged(typeName: String): String = "The description of type “$typeName” was changed"

    private const val ANY_DESCRIPTION_CHANGED = "A type’s description was changed"

    private fun changePageId(change: Change): PageId = when (change) {
        is Change.PageAddType -> change.pageId
        is Change.PageRemoveType -> change.pageId
        is Change.PageSetPreview -> change.pageId
        is Change.PageMoveType -> change.pageId
        is Change.ValueDeclare -> change.pageId
        is Change.ValueSet -> change.pageId
        is Change.ValueMove -> change.pageId
        is Change.ValueDelete -> change.pageId
        is Change.ValueRestore -> change.pageId
        is Change.ValueRekey -> change.pageId
        else -> throw IllegalArgumentException("${change.kind} names no page")
    }

    /** Why the server refused it, as the end of "Couldn't be saved because …". */
    fun reasonText(reason: RejectionReason?, reasonName: String): String = when (reason) {
        // Hidden and missing read the same (docs/accounts.md A23): never "doesn't exist" alone.
        RejectionReason.NotFound -> "you no longer have access to the page, or it no longer exists"
        RejectionReason.ReadOnly -> "you can only view this now"
        RejectionReason.NotPossible -> "it can no longer be applied"
        RejectionReason.UndoConflict -> "the values were changed since"
        // TEMPORARY wording until U4 forwards moved edits (move-across-workspaces.md §2.6).
        RejectionReason.Moving -> "the page is being moved right now"
        RejectionReason.Moved -> "the page was moved to another workspace"
        RejectionReason.AlreadyExists -> "it already exists on the server"
        RejectionReason.Cycle -> "it would have put a page inside its own subpage"
        RejectionReason.TreeTooDeep -> "the page tree would have become too deep"
        RejectionReason.UnsupportedKind, RejectionReason.UnsupportedFormatVersion ->
            "the server does not support this kind of change yet"
        RejectionReason.Malformed, RejectionReason.TooManyChanges, null -> "the server refused it ($reasonName)"
    }

    private fun excerpt(text: String): String {
        val singleLine = text.replace('\n', ' ').trim()
        return if (singleLine.length <= EXCERPT_LENGTH) singleLine else singleLine.take(EXCERPT_LENGTH - 1) + "…"
    }
}
