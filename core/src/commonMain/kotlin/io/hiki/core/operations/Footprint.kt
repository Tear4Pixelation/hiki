package io.hiki.core.operations

import io.hiki.core.access.AccessLevel
import io.hiki.core.access.SchemaLevel
import io.hiki.core.access.WorkspaceCapability
import io.hiki.core.databases.BlockFormulaTarget
import io.hiki.core.databases.ConfigReferences
import io.hiki.core.databases.FormulaTarget
import io.hiki.core.databases.SavedViewFormulaTarget
import io.hiki.core.databases.SavedViewId
import io.hiki.core.databases.SharedFieldTarget
import io.hiki.core.databases.blockTextReferences
import io.hiki.core.databases.fieldValueReferences
import io.hiki.core.databases.savedViewReferences
import io.hiki.core.databases.viewFieldReferences
import io.hiki.core.embeds.EmbedConfigCodec
import io.hiki.core.model.BlockId
import io.hiki.core.model.EntityKind
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.model.embeddedTypeIds

/**
 * What one change needs from its author (docs/accounts.md A19, A20): every [needs] entry must be met, evaluated at the
 * change's place in the order, before it applies, by `io.hiki.core.access.AccessPolicy`.
 *
 * [setBasedReach] (an extension of A19): a set-based change (a bulk change over every container of a type) also writes
 * value rows on pages its author may not see; the row audit accepts those rows when they are on containers of the
 * reached type and the footprint holds the schema need that covers them.
 */
data class Footprint(val needs: List<Need>, val setBasedReach: SetBasedReach? = null) {
    constructor(vararg needs: Need) : this(needs.toList())

    companion object {
        /** Refused for everyone but the system principal (`Change.Unknown`). */
        val SYSTEM_ONLY: Footprint = Footprint(Need.SystemOnly)
    }
}

/** One requirement of a [Footprint] (docs/accounts.md A19). */
sealed interface Need {
    /** At least [level] on the page (a description page: its type's schema level as View or Edit). */
    data class Page(val pageId: PageId, val level: AccessLevel) : Need

    /**
     * Change the page's property values (tags included): Edit on the page and, for a principal without workspace
     * access, property access Edit on it (A16 "Property access per share", 2026-11-21).
     */
    data class PageValues(val pageId: PageId) : Need

    /**
     * Change which types and own (ad-hoc) properties the page has (`page.addType`, `removeType`, `moveType`, a new
     * `n:<name>`): Edit on the page and workspace access. Never met for guests, link holders and organization members
     * outside the workspace (A16, 2026-11-21).
     */
    data class PageShape(val pageId: PageId) : Need

    /** At least [level] on the type's definition (A16). */
    data class Schema(val typeId: TypeId, val level: SchemaLevel) : Need

    /** A workspace-wide capability (A9). */
    data class Workspace(val capability: WorkspaceCapability) : Need

    /**
     * May see the saved view (extension of A19): members see all, others those shown on pages they can see (A16). Asked
     * of changes that make a page show a saved view, so a guest can't pull a saved view they can't see into their
     * schema closure by naming its id.
     */
    data class SavedView(val savedViewId: SavedViewId) : Need

    /**
     * The change names a block, property or other row that doesn't exist (extension of A19). Never met, refused as
     * `notFound`, exactly like a row in a scope the author can't see ("hidden and missing look the same", A23).
     */
    data class Missing(val entityKind: EntityKind, val entityId: String) : Need

    /** Only the server may author it (`Change.Unknown`; server-generated kinds later). */
    data object SystemOnly : Need

    /**
     * The principal is [author] (docs/comments.md §5): a comment's author edits and deletes their own, and a change that
     * names its author (a new comment, a resolve, a reaction) must name the principal. A person is their `User` subject
     * (an agent never is); an agent is its own id. Link authors and the system are never met by a principal.
     */
    data class Author(val author: io.hiki.core.comments.CommentAuthorRef) : Need

    /** The principal is a signed-in person, not an agent (agents never resolve, react or share; comments.md §5, §9). */
    data object Person : Need

    /** Met when every need of at least one alternative is met (comment deletes: the author, or Full on a resolved thread). */
    data class AnyOf(val alternatives: List<List<Need>>) : Need
}

/** How far a set-based change reaches beyond the pages its author can edit (see [Footprint.setBasedReach]). */
sealed interface SetBasedReach {
    /** Value and preview rows on containers of [typeId]: pages with a membership of it, and embedded instances of it. */
    data class ContainersOf(val typeId: TypeId) : SetBasedReach

    /** Value rows on any container: `value.revertBulk` of a mark whose origin isn't known (needs `EditSchema`). */
    data object AllContainers : SetBasedReach
}

/**
 * Where a bulk change's marks came from (docs/accounts.md A22's `bulk_marks`): the type it changed, and the one page
 * when the change was limited to a page (`property.adoptValues` with a page, planned by `page.addType`). The writer
 * records it with [bulkMarkOriginOf] when the bulk change applies; `value.revertBulk` asks for it.
 */
data class BulkMarkOrigin(val typeId: TypeId, val pageId: PageId? = null)

/** The state a footprint reads: point lookups at the change's place in the order, and the origins of bulk marks. */
interface FootprintView : RowReader {
    /** The origin recorded for [mark], or null if none is known. */
    suspend fun bulkMarkOrigin(mark: String): BulkMarkOrigin?

    /**
     * Every page below [pageId], trashed ones included (`page.purge` needs Full on each), or null when this view can't
     * walk the page tree: the purge's footprint then can't be met.
     */
    suspend fun subpagesOf(pageId: PageId): List<PageId>? = null
}

/** A [FootprintView] over any [RowReader] (an apply overlay, a client's database), with bulk mark origins from [marks]. */
class ReaderFootprintView(
    private val reader: RowReader,
    private val marks: suspend (String) -> BulkMarkOrigin? = { null },
) : FootprintView, RowReader by reader {
    override suspend fun bulkMarkOrigin(mark: String): BulkMarkOrigin? = marks(mark)

    override suspend fun subpagesOf(pageId: PageId): List<PageId>? =
        (reader as? TreeReader)?.let { tree -> Purge.subtreeOf(tree, pageId).drop(1).map { it.id } }
}

/** The origin of the marks [change] sets when it applies against [view]; null for changes that set no new mark. */
suspend fun bulkMarkOriginOf(change: Change, view: RowReader): BulkMarkOrigin? {
    if (!change.isBulk) return null
    suspend fun ofProperty(propertyId: PropertyId, pageId: PageId? = null) =
        view.property(propertyId)?.let { BulkMarkOrigin(it.typeId, pageId) }
    return when (change) {
        is Change.TypeReleaseValues -> BulkMarkOrigin(change.typeId)
        is Change.PropertyAdoptValues -> ofProperty(change.propertyId, change.pageId)
        is Change.PropertyFillMissing -> ofProperty(change.propertyId)
        is Change.PropertyDeleteValues -> ofProperty(change.propertyId)
        is Change.PropertyConvertValues -> ofProperty(change.propertyId)
        is Change.PropertyRelocateValues -> ofProperty(change.propertyId)
        is Change.PropertyRenameWithValues -> ofProperty(change.propertyId)
        is Change.PropertyNestValues -> ofProperty(change.propertyId)
        is Change.PropertyReleaseValues -> ofProperty(change.propertyId)
        else -> null // value.revertBulk swaps existing marks; it sets no new one
    }
}

/**
 * The footprint of every change kind (docs/accounts.md A20), one function per kind; [Change.footprint] delegates
 * here so `Change.kt` stays a list of kinds. "Page of b" is the block's page at the change's place in the order.
 */
internal object Footprints {
    private fun edit(pageId: PageId) = Need.Page(pageId, AccessLevel.Edit)

    private fun placement(parentId: PageId?): Need =
        if (parentId == null) Need.Workspace(WorkspaceCapability.CreateTopLevel) else edit(parentId)

    private suspend fun blockPage(view: FootprintView, blockId: BlockId, level: AccessLevel = AccessLevel.Edit): Need =
        view.block(blockId)?.let { Need.Page(it.pageId, level) } ?: Need.Missing(EntityKind.Block, blockId.value)

    private suspend fun propertySchema(view: FootprintView, propertyId: PropertyId, level: SchemaLevel): Need =
        view.property(propertyId)?.let { Need.Schema(it.typeId, level) } ?: Need.Missing(EntityKind.Property, propertyId.value)

    private fun viewSchema(typeIds: Collection<TypeId>): List<Need> = typeIds.distinct().map { Need.Schema(it, SchemaLevel.View) }

    /** Schema View on every type and property [references] name, and visibility of every saved view it shows. */
    private suspend fun referenceNeeds(view: FootprintView, references: ConfigReferences): List<Need> {
        if (references.isEmpty) return emptyList()
        val needs = ArrayList<Need>()
        needs += viewSchema(references.typeIds)
        for (propertyId in references.propertyIds) needs += propertySchema(view, propertyId, SchemaLevel.View)
        references.savedViewIds.mapTo(needs) { Need.SavedView(it) }
        return needs.distinct()
    }

    /** Schema View on the types a value path (`p:<property>` segments) names. */
    private suspend fun pathNeeds(view: FootprintView, path: ValuePath): List<Need> =
        path.segments.filterIsInstance<PathSegment.Property>().map { propertySchema(view, it.propertyId, SchemaLevel.View) }

    private fun valueTypes(value: PropertyValue?): List<TypeId> = listOfNotNull((value as? PropertyValue.Instance)?.typeId)

    private fun typeRefs(valueType: ValueType?): List<TypeId> = valueType?.embeddedTypeIds()?.toList().orEmpty()

    private fun footprint(needs: List<Need>, reach: SetBasedReach? = null) = Footprint(needs.distinct(), reach)

    // ---- Pages and blocks ----

    fun pageCreate(change: Change.PageCreate) = Footprint(placement(change.parentId))

    fun pageEdit(pageId: PageId) = Footprint(edit(pageId))

    /** A page's preview choices belong to its property values (A16, 2026-11-21): like a value change. */
    fun pagePreview(pageId: PageId) = Footprint(edit(pageId), Need.PageValues(pageId))

    /** Full on the page and on every page of its subtree (a hidden or view-only subpage refuses the whole purge). */
    suspend fun pagePurge(pageId: PageId, view: FootprintView): Footprint {
        val subpages = view.subpagesOf(pageId) ?: return Footprint.SYSTEM_ONLY
        return footprint((listOf(pageId) + subpages).map { Need.Page(it, AccessLevel.Full) })
    }

    fun pageMove(change: Change.PageMove) = footprint(listOf(edit(change.pageId), placement(change.parentId)))

    fun pageRestore(change: Change.PageRestore) =
        if (change.position == null) Footprint(edit(change.pageId)) else footprint(listOf(edit(change.pageId), placement(change.parentId)))

    /**
     * View on the source page an embed block's [text] names (docs/embeds.md §4.2): nobody probes a hidden page by id, a
     * hidden page and a missing one (or one of another workspace, which doesn't exist here) refuse alike (A23).
     */
    private fun embedNeeds(text: String): List<Need> =
        listOfNotNull(EmbedConfigCodec.sourcePageOf(text)?.let { Need.Page(it, AccessLevel.View) })

    suspend fun blockCreate(change: Change.BlockCreate, view: FootprintView) =
        footprint(listOf(edit(change.pageId)) + referenceNeeds(view, blockTextReferences(change.text)) + embedNeeds(change.text))

    suspend fun blockEditText(change: Change.BlockEditText, view: FootprintView) =
        footprint(listOf(blockPage(view, change.blockId)) + referenceNeeds(view, blockTextReferences(change.text)) + embedNeeds(change.text))

    /**
     * `block.textDelta` (docs/rtc.md §2.3): Edit on the block's page plus the references the insertion adds, those of the
     * text after the delta that the text before it didn't have (a database block's config; a reference completed by
     * the inserted characters counts), and View on an embed source it adds or changes. A delta that can't apply needs
     * the references of its inserted text alone (apply rejects it anyway).
     */
    suspend fun blockTextDelta(change: Change.BlockTextDelta, view: FootprintView): Footprint {
        val block = view.block(change.blockId) ?: return Footprint(Need.Missing(EntityKind.Block, change.blockId.value))
        var embedSource: List<Need> = emptyList()
        val added = when (val write = BlockTexts.integrate(block, change.delta)) {
            is BlockTexts.TextWrite.Written -> {
                val before = blockTextReferences(block.text)
                val after = blockTextReferences(write.text)
                // An embed's source (page or range) the delta adds or changes needs View on that page (embeds.md §4.2).
                val sourceAfter = EmbedConfigCodec.parse(write.text)?.source
                if (sourceAfter != null && sourceAfter != EmbedConfigCodec.parse(block.text)?.source) embedSource = embedNeeds(write.text)
                ConfigReferences(after.typeIds - before.typeIds, after.propertyIds - before.propertyIds, after.savedViewIds - before.savedViewIds)
            }
            BlockTexts.TextWrite.Unchanged -> ConfigReferences.NONE
            is BlockTexts.TextWrite.Failed -> {
                val inserted = change.delta.inserts.joinToString("") { it.text }
                embedSource = embedNeeds(inserted)
                blockTextReferences(inserted)
            }
        }
        return footprint(listOf(Need.Page(block.pageId, AccessLevel.Edit)) + referenceNeeds(view, added) + embedSource)
    }

    suspend fun blockOnItsPage(blockId: BlockId, view: FootprintView) = Footprint(blockPage(view, blockId))

    /**
     * `block.split` (docs/rtc-r5.md §5.1): Edit on the block's page, where the new block goes; a deleted block it restores
     * (the undo of a merge) needs Edit on its page too. The moved text was on that page already, so its references
     * need nothing new.
     */
    suspend fun blockSplit(change: Change.BlockSplit, view: FootprintView): Footprint =
        if (view.block(change.newBlockId) == null) {
            Footprint(blockPage(view, change.blockId))
        } else {
            footprint(listOf(blockPage(view, change.blockId), blockPage(view, change.newBlockId)))
        }

    /**
     * `block.merge` (docs/rtc-r5.md §5.1): Edit on both blocks' pages (one page as the editor writes it); a block without
     * live text only goes to the trash, which needs its own page alone.
     */
    suspend fun blockMerge(change: Change.BlockMerge, view: FootprintView): Footprint {
        val block = view.block(change.blockId)
        val into = view.block(change.into)
        if (block != null && into != null && BlockTexts.stateOf(block)?.length == 0) return Footprint(blockPage(view, change.blockId))
        return footprint(listOf(blockPage(view, change.blockId), blockPage(view, change.into)))
    }

    suspend fun blockMove(change: Change.BlockMove, view: FootprintView) =
        footprint(listOf(blockPage(view, change.blockId), edit(change.pageId)))

    /**
     * View on the source, Edit on the target. Embed blocks among the copied ones need nothing more (docs/embeds.md
     * §6.8): their source ids are already in text the copier can read, so the copy probes nothing, and each viewer of
     * the target still sees the embedded content only with their own View on its source.
     */
    fun pageCopyBlocks(change: Change.PageCopyBlocks) =
        footprint(listOf(Need.Page(change.fromPageId, AccessLevel.View), edit(change.toPageId)))

    suspend fun databaseSet(change: Change.DatabaseSet, view: FootprintView) =
        footprint(listOf(blockPage(view, change.blockId)) + referenceNeeds(view, fieldValueReferences(change.field, change.value)))

    /** docs/canvas.md §2.4: Edit on the block's page (a frame or head it names is a block of the same page). */
    suspend fun canvasSet(change: Change.CanvasSet, view: FootprintView) = footprint(listOf(blockPage(view, change.blockId)))

    // ---- Comments (docs/comments.md §5, §8) ----

    private fun commentOn(pageId: PageId) = Need.Page(pageId, AccessLevel.Comment)

    private fun missingThread(threadId: io.hiki.core.comments.ThreadId) = Footprint(Need.Missing(EntityKind.CommentThread, threadId.value))

    private fun missingComment(commentId: io.hiki.core.comments.CommentId) = Footprint(Need.Missing(EntityKind.Comment, commentId.value))

    fun commentCreate(change: Change.CommentCreate) =
        footprint(listOfNotNull(commentOn(change.pageId), Need.Author(change.author), Need.SystemOnly.takeIf { change.importedAt != null }))

    suspend fun commentReply(change: Change.CommentReply, view: FootprintView): Footprint {
        val thread = view.commentThread(change.threadId) ?: return missingThread(change.threadId)
        return footprint(listOfNotNull(commentOn(thread.pageId), Need.Author(change.author), Need.SystemOnly.takeIf { change.importedAt != null }))
    }

    suspend fun commentEdit(change: Change.CommentEdit, view: FootprintView): Footprint {
        val comment = view.comment(change.commentId) ?: return missingComment(change.commentId)
        return footprint(listOf(commentOn(comment.pageId), Need.Author(comment.author)))
    }

    /** Its author (with Comment), or Full access once the thread is resolved; a delete names its principal. */
    suspend fun commentDelete(change: Change.CommentDelete, view: FootprintView): Footprint {
        val comment = view.comment(change.commentId) ?: return missingComment(change.commentId)
        val thread = view.commentThread(comment.threadId) ?: return missingThread(comment.threadId)
        val alternatives = listOfNotNull(
            listOf(commentOn(comment.pageId), Need.Author(comment.author)),
            listOf(Need.Page(comment.pageId, AccessLevel.Full)).takeIf { thread.isResolved },
        )
        return footprint(listOf(Need.Page(comment.pageId, AccessLevel.View), Need.Author(change.deletedBy), Need.AnyOf(alternatives)))
    }

    /** Only whoever deleted it, with Comment on the page. */
    suspend fun commentRestore(change: Change.CommentRestore, view: FootprintView): Footprint {
        val comment = view.comment(change.commentId) ?: return missingComment(change.commentId)
        val deleter = comment.deletedBy?.let { Need.Author(it) }
        return footprint(listOfNotNull(commentOn(comment.pageId), Need.Author(change.restoredBy), deleter))
    }

    /** Full access on a resolved thread, or the author of every live comment in it. */
    suspend fun commentDeleteThread(change: Change.CommentDeleteThread, view: FootprintView): Footprint {
        val thread = view.commentThread(change.threadId) ?: return missingThread(change.threadId)
        val authors = view.commentsOfThread(change.threadId).filterNot { it.deleted }.map { it.author }.distinct()
        val alternatives = listOfNotNull(
            listOf(Need.Page(thread.pageId, AccessLevel.Full)).takeIf { thread.isResolved },
            listOf(commentOn(thread.pageId)) + authors.map { Need.Author(it) },
        )
        return footprint(listOf(Need.Page(thread.pageId, AccessLevel.View), Need.Author(change.deletedBy), Need.AnyOf(alternatives)))
    }

    /** A person with Comment: agents never resolve or reopen (user decision 2026-11-27). */
    suspend fun commentResolve(change: Change.CommentResolve, view: FootprintView): Footprint {
        val thread = view.commentThread(change.threadId) ?: return missingThread(change.threadId)
        return footprint(listOf(commentOn(thread.pageId), Need.Author(change.by), Need.Person))
    }

    suspend fun commentReact(change: Change.CommentReact, view: FootprintView): Footprint {
        val comment = view.comment(change.commentId) ?: return missingComment(change.commentId)
        val reactor = io.hiki.core.comments.CommentAuthorRef.Person(change.userId)
        return footprint(listOf(commentOn(comment.pageId), Need.Author(reactor), Need.Person))
    }

    /** An editor's re-anchoring (split, merge, paste of a cut): Edit on the thread's page and on the target block's. */
    suspend fun commentReanchor(change: Change.CommentReanchor, view: FootprintView): Footprint {
        val thread = view.commentThread(change.threadId) ?: return missingThread(change.threadId)
        val target = change.blockId?.let { blockPage(view, it) }
        return footprint(listOfNotNull(edit(thread.pageId), target))
    }

    // ---- Iterations (docs/iterations.md §13) ----

    private fun missingIteration(iterationId: io.hiki.core.iterations.IterationId) =
        Footprint(Need.Missing(EntityKind.PageIteration, iterationId.value))

    /** Edit on the page, the author is the principal; Published only from the system, Agent only by an agent. */
    fun pageSaveIteration(change: Change.PageSaveIteration): Footprint {
        val kindNeed = when (change.iterationKind) {
            io.hiki.core.iterations.IterationKind.Published -> Need.SystemOnly
            io.hiki.core.iterations.IterationKind.Agent ->
                if (change.author is io.hiki.core.comments.CommentAuthorRef.Agent) null else Need.SystemOnly
            else -> null
        }
        val importNeed = if (change.importedAt != null || change.movedFrom != null || change.keep) Need.SystemOnly else null
        return footprint(listOfNotNull(edit(change.pageId), Need.Author(change.author), kindNeed, importNeed))
    }

    /** View on the page, [by] is the principal, and either the iteration's author (with Edit) or Full access. */
    suspend fun iterationAuthorOrFull(
        iterationId: io.hiki.core.iterations.IterationId,
        by: io.hiki.core.comments.CommentAuthorRef,
        view: FootprintView,
        deleting: Boolean = false,
    ): Footprint {
        val iteration = view.pageIteration(iterationId) ?: return missingIteration(iterationId)
        if (deleting && iteration.published) return Footprint(Need.SystemOnly)
        val alternatives = listOf(
            listOf(edit(iteration.pageId), Need.Author(iteration.author)),
            listOf(Need.Page(iteration.pageId, AccessLevel.Full)),
        )
        return footprint(listOf(Need.Page(iteration.pageId, AccessLevel.View), Need.Author(by), Need.AnyOf(alternatives)))
    }

    suspend fun iterationKeep(iterationId: io.hiki.core.iterations.IterationId, view: FootprintView): Footprint {
        val iteration = view.pageIteration(iterationId) ?: return missingIteration(iterationId)
        return footprint(listOf(edit(iteration.pageId)))
    }

    // ---- Saved views ----

    private val editSavedViews = Need.Workspace(WorkspaceCapability.EditSavedViews)

    suspend fun savedViewCreate(change: Change.SavedViewCreate, view: FootprintView) =
        footprint(listOf(editSavedViews) + referenceNeeds(view, savedViewReferences(change.view.toString())))

    suspend fun savedViewSet(change: Change.SavedViewSet, view: FootprintView) =
        footprint(listOf(editSavedViews) + referenceNeeds(view, viewFieldReferences(change.field, change.value)))

    fun savedViewTombstone() = Footprint(editSavedViews)

    // ---- Rename follow-ups ----

    suspend fun rewriteFormula(change: Change.RewriteFormula, view: FootprintView): Footprint = when (val target: FormulaTarget = change.target) {
        is FormulaTarget.Computed -> Footprint(propertySchema(view, target.propertyId, SchemaLevel.Edit))
        is BlockFormulaTarget -> Footprint(blockPage(view, target.blockId))
        is SavedViewFormulaTarget -> Footprint(editSavedViews)
    }

    suspend fun renameSharedField(change: Change.RenameSharedField, view: FootprintView): Footprint = when (val target = change.target) {
        is SharedFieldTarget.Block -> Footprint(blockPage(view, target.blockId))
        is SharedFieldTarget.SavedView -> Footprint(editSavedViews)
    }

    // ---- Types and properties ----

    fun typeCreate() = Footprint(Need.Workspace(WorkspaceCapability.EditSchema))

    fun typeSchema(typeId: TypeId) = Footprint(Need.Schema(typeId, SchemaLevel.Edit))

    fun typeReleaseValues(change: Change.TypeReleaseValues) =
        Footprint(listOf(Need.Schema(change.typeId, SchemaLevel.Edit)), SetBasedReach.ContainersOf(change.typeId))

    /** A schema-only property change: Schema Edit on the property's type, plus View on the types [valueType] names. */
    suspend fun propertySchemaOnly(propertyId: PropertyId, view: FootprintView, valueType: ValueType? = null, value: PropertyValue? = null) =
        footprint(listOf(propertySchema(view, propertyId, SchemaLevel.Edit)) + viewSchema(typeRefs(valueType) + valueTypes(value)))

    fun propertyCreate(change: Change.PropertyCreate) = footprint(
        listOf(Need.Schema(change.typeId, SchemaLevel.Edit)) + viewSchema(typeRefs(change.valueType) + valueTypes(change.defaultValue)),
    )

    /** A subproperty is a property of its parent's type. */
    suspend fun propertyCreateChild(change: Change.PropertyCreateChild, view: FootprintView) = footprint(
        listOf(propertySchema(view, change.parentId, SchemaLevel.Edit)) + viewSchema(typeRefs(change.valueType) + valueTypes(change.defaultValue)),
    )

    /** A bulk change over every container of the property's type: Schema Edit on it covers the hidden containers (A16). */
    suspend fun propertyBulk(propertyId: PropertyId, view: FootprintView, valueTypes: List<TypeId> = emptyList()): Footprint {
        val property = view.property(propertyId) ?: return Footprint(Need.Missing(EntityKind.Property, propertyId.value))
        return footprint(listOf(Need.Schema(property.typeId, SchemaLevel.Edit)) + viewSchema(valueTypes), SetBasedReach.ContainersOf(property.typeId))
    }

    /**
     * Deviation from A20: with a page, `property.adoptValues` is limited to that page and planned by `page.addType`,
     * which a page-only editor may do (A16), so it needs Edit on the page and Schema View on the type, like
     * `page.addType`. Without a page it is a bulk change like the other `property.*` kinds.
     */
    suspend fun propertyAdoptValues(change: Change.PropertyAdoptValues, view: FootprintView): Footprint {
        val pageId = change.pageId ?: return propertyBulk(change.propertyId, view)
        return footprint(listOf(edit(pageId), Need.PageShape(pageId), Need.PageValues(pageId), propertySchema(view, change.propertyId, SchemaLevel.View)))
    }

    /**
     * Schema Edit on the type whose bulk change set [Change.ValueRevertBulk.mark]; Edit on the page (and Schema View)
     * if that change was limited to one page. An unknown origin: `EditSchema` over every container, a need that
     * covers any recorded origin, so it is never too weak.
     */
    suspend fun valueRevertBulk(change: Change.ValueRevertBulk, view: FootprintView): Footprint {
        val origin = view.bulkMarkOrigin(change.mark)
            ?: return Footprint(listOf(Need.Workspace(WorkspaceCapability.EditSchema)), SetBasedReach.AllContainers)
        val pageId = origin.pageId
        return if (pageId != null) {
            footprint(listOf(edit(pageId), Need.PageValues(pageId), Need.Schema(origin.typeId, SchemaLevel.View)))
        } else {
            Footprint(listOf(Need.Schema(origin.typeId, SchemaLevel.Edit)), SetBasedReach.ContainersOf(origin.typeId))
        }
    }

    // ---- Memberships and values ----

    fun pageType(pageId: PageId, typeId: TypeId) =
        footprint(listOf(edit(pageId), Need.PageShape(pageId), Need.Schema(typeId, SchemaLevel.View)))

    /**
     * A value change on [pageId] (A16, 2026-11-21): [Need.PageValues] on it, plus [Need.PageShape] when one of [creating]
     * makes a new own property: its top-level segment is a name (not the tags) without a live row yet.
     */
    suspend fun valueAt(
        pageId: PageId,
        paths: List<ValuePath>,
        view: FootprintView,
        typeIds: List<TypeId> = emptyList(),
        creating: List<ValuePath> = emptyList(),
    ): Footprint {
        val shape = creating.any { createsOwnProperty(pageId, it, view) }
        return footprint(listOf(edit(pageId), Need.PageValues(pageId)) + listOfNotNull(if (shape) Need.PageShape(pageId) else null) +
            paths.flatMap { pathNeeds(view, it) } + viewSchema(typeIds))
    }

    /** True if writing at [path] creates an own property: a top-level `n:<name>` (not the tags) with no live row. */
    private suspend fun createsOwnProperty(pageId: PageId, path: ValuePath, view: FootprintView): Boolean {
        val top = path.segments.firstOrNull() as? PathSegment.Name ?: return false
        if (top.name == io.hiki.core.properties.ReservedProperties.TAGS) return false
        val row = view.value(pageId, ValuePath.of(top)) ?: return true
        return row.deleted
    }

    suspend fun valueSet(change: Change.ValueSet, view: FootprintView) =
        valueAt(change.pageId, listOf(change.path), view, valueTypes(change.value), creating = listOf(change.path))

    /** Declaring an own property's kind shapes the page's own properties: always [Need.PageShape]. */
    suspend fun valueDeclare(change: Change.ValueDeclare, view: FootprintView) = footprint(
        valueAt(change.pageId, listOf(change.path), view, typeRefs(change.valueType)).needs + Need.PageShape(change.pageId),
    )

    suspend fun valueRestore(change: Change.ValueRestore, view: FootprintView) =
        valueAt(change.pageId, listOf(change.path), view, creating = listOf(change.path))

    suspend fun valueRekey(change: Change.ValueRekey, view: FootprintView) =
        valueAt(change.pageId, listOf(change.fromPath, change.toPath), view, creating = listOf(change.toPath))

    fun namedTypes(valueType: ValueType?, value: PropertyValue? = null): List<TypeId> = typeRefs(valueType) + valueTypes(value)
}
