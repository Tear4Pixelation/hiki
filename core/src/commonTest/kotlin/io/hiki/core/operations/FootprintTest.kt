package io.hiki.core.operations

import io.hiki.core.access.AccessLevel
import io.hiki.core.access.SchemaLevel
import io.hiki.core.access.WorkspaceCapability
import io.hiki.core.databases.BlockFormulaTarget
import io.hiki.core.databases.DatabaseField
import io.hiki.core.databases.FormulaTarget
import io.hiki.core.databases.SavedViewFormulaTarget
import io.hiki.core.databases.SavedViewId
import io.hiki.core.databases.SharedFieldTarget
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.ViewField
import io.hiki.core.databases.ViewSlotId
import io.hiki.core.databases.savedViewValue
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.EntityKind
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.SavedView
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.TypeId
import io.hiki.core.model.TypeMembership
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.model.descriptionPageIdOf
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.text.BlockText
import io.hiki.core.text.TextDelta
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * docs/accounts.md A20: one case per change kind, enumerated from [ChangeSerializer.knownKinds], so a new kind without
 * a case fails here (accounts.md §11.4).
 */
class FootprintTest {
    private fun id(prefix: String, number: Int) = "00000000-0000-7000-$prefix-" + number.toString(16).padStart(12, '0')

    private val position = FractionalIndex("a0")
    private val typist = io.hiki.core.model.DeviceId(id("d000", 1))
    private val pageA = PageId(id("8000", 1))
    private val pageB = PageId(id("8000", 2))
    private val newPage = PageId(id("8000", 3))
    private val blockOnA = BlockId(id("8000", 10))
    private val newBlock = BlockId(id("8000", 11))
    private val book = TypeId(id("9000", 1))
    private val author = TypeId(id("9000", 2))
    private val newType = TypeId(id("9000", 3))
    private val title = PropertyId(id("9100", 1))
    private val writer = PropertyId(id("9100", 2))
    private val newProperty = PropertyId(id("9100", 3))
    private val savedView = SavedViewId(id("a000", 1))
    private val slot = ViewSlotId(id("a100", 1))
    private val missingBlock = BlockId(id("8000", 99))
    private val bulkMark = "bulk-1"
    private val openThread = io.hiki.core.comments.ThreadId(id("b000", 1))
    private val resolvedThread = io.hiki.core.comments.ThreadId(id("b000", 2))
    private val newThread = io.hiki.core.comments.ThreadId(id("b000", 3))
    private val onOpen = io.hiki.core.comments.CommentId(id("b100", 1))
    private val onResolved = io.hiki.core.comments.CommentId(id("b100", 2))
    private val newComment = io.hiki.core.comments.CommentId(id("b100", 3))
    private val ana = io.hiki.core.comments.CommentAuthorRef.Person("ana")
    private val ben = io.hiki.core.comments.CommentAuthorRef.Person("ben")
    private val pageMark = "bulk-2"
    private val newIteration = io.hiki.core.iterations.IterationId(id("c000", 1))
    private val savedIteration = io.hiki.core.iterations.IterationId(id("c000", 2))
    private val publishedIteration = io.hiki.core.iterations.IterationId(id("c000", 3))
    private val agent = io.hiki.core.comments.CommentAuthorRef.Agent("agent1", "ana")

    private val view = InMemoryStateView(
        pages = listOf(Page(pageA, null, position, "A"), Page(pageB, pageA, position, "B")),
        blocks = listOf(Block(blockOnA, pageA, position, "text")),
        propertyRows = listOf(
            TypeDefinition(book, "Book"),
            TypeDefinition(author, "Author"),
            PropertyDefinition(title, book, "Title", ValueType.Text, position = position),
            PropertyDefinition(writer, book, "Writer", ValueType.TypeRef(author), position = position),
            TypeMembership(pageA, book),
            SavedView(savedView, "{}"),
            io.hiki.core.model.CommentThreadRow(openThread, pageA, io.hiki.core.notifications.CommentLevel.Page, onOpen, ana, 0),
            io.hiki.core.model.CommentThreadRow(resolvedThread, pageA, io.hiki.core.notifications.CommentLevel.Page, onResolved, ana, 0, resolvedBy = ben, resolvedAt = 1),
            io.hiki.core.model.CommentRow(onOpen, openThread, pageA, ana, "Hi", 0),
            io.hiki.core.model.CommentRow(onResolved, resolvedThread, pageA, ana, "Done?", 0),
            io.hiki.core.model.PageIterationRow(savedIteration, pageA, io.hiki.core.iterations.IterationKind.BeforeRestore, "Saved", ana, 0),
            io.hiki.core.model.PageIterationRow(publishedIteration, pageA, io.hiki.core.iterations.IterationKind.Published, "v1", ana, 0),
        ),
    )

    private val footprintView = ReaderFootprintView(view) { mark ->
        when (mark) {
            bulkMark -> BulkMarkOrigin(book)
            pageMark -> BulkMarkOrigin(book, pageA)
            else -> null
        }
    }

    private fun edit(pageId: PageId) = Need.Page(pageId, AccessLevel.Edit)
    private fun schemaEdit(typeId: TypeId) = Need.Schema(typeId, SchemaLevel.Edit)
    private fun schemaView(typeId: TypeId) = Need.Schema(typeId, SchemaLevel.View)
    private val topLevel = Need.Workspace(WorkspaceCapability.CreateTopLevel)
    private val savedViews = Need.Workspace(WorkspaceCapability.EditSavedViews)
    private fun bulkOn(typeId: TypeId, vararg extra: Need) = Footprint(listOf(schemaEdit(typeId)) + extra, SetBasedReach.ContainersOf(typeId))

    private val titlePath = ValuePath.of(PathSegment.Property(title))
    private val writerPath = ValuePath.of(PathSegment.Property(writer))
    private val ownPath = ValuePath.of(PathSegment.Name("note"))
    private val bookColumn = "p:${book.value}:${title.value}"

    /** kind → (change, expected footprint); several cases per kind where the kind has variants. */
    private val cases: Map<String, List<Pair<Change, Footprint>>> = listOf(
        Change.PageCreate(newPage, pageA, position, "N") to Footprint(edit(pageA)),
        Change.PageCreate(newPage, null, position, "N") to Footprint(topLevel),
        Change.PageRename(pageA, "A2") to Footprint(edit(pageA)),
        // Titles (docs/rtc-r5.md §6): as page.rename.
        Change.PageTitleDelta(pageA, seedAtVersionZero("A").insert(typist, 1, "2")) to Footprint(edit(pageA)),
        Change.PageMove(pageB, null, position) to Footprint(edit(pageB), topLevel),
        Change.PageMove(pageA, pageB, position) to Footprint(edit(pageA), edit(pageB)),
        Change.PageDelete(pageB) to Footprint(edit(pageB)),
        Change.PageRestore(pageB) to Footprint(edit(pageB)),
        Change.PageRestore(pageB, pageA, position) to Footprint(edit(pageB), edit(pageA)),
        // Full on the page and on every page below it.
        Change.PagePurge(pageA) to Footprint(Need.Page(pageA, AccessLevel.Full), Need.Page(pageB, AccessLevel.Full)),
        Change.PagePurge(pageB) to Footprint(Need.Page(pageB, AccessLevel.Full)),
        Change.BlockCreate(newBlock, pageB, position, "x") to Footprint(edit(pageB)),
        Change.BlockEditText(blockOnA, "y", 0) to Footprint(edit(pageA)),
        Change.BlockEditText(missingBlock, "y", 0) to Footprint(Need.Missing(EntityKind.Block, missingBlock.value)),
        Change.BlockTextDelta(blockOnA, textDeltaOnA()) to Footprint(edit(pageA)),
        Change.BlockTextDelta(missingBlock, textDeltaOnA()) to Footprint(Need.Missing(EntityKind.Block, missingBlock.value)),
        // docs/rtc-r5.md §3.1: the epoch reset is the server's own; every device is refused.
        Change.BlockReseed(blockOnA, 3) to Footprint.SYSTEM_ONLY,
        // docs/rtc-r5.md §5.1: moves need Edit on the pages of the blocks they touch.
        Change.BlockSplit(blockOnA, newBlock, position, after = "seed@4294967296") to Footprint(edit(pageA)),
        Change.BlockSplit(missingBlock, newBlock, position) to Footprint(Need.Missing(EntityKind.Block, missingBlock.value)),
        Change.BlockMerge(newBlock, into = blockOnA) to Footprint(Need.Missing(EntityKind.Block, newBlock.value), edit(pageA)),
        Change.BlockMerge(blockOnA, into = missingBlock) to Footprint(edit(pageA), Need.Missing(EntityKind.Block, missingBlock.value)),
        Change.BlockMove(blockOnA, pageB, position) to Footprint(edit(pageA), edit(pageB)),
        Change.BlockDelete(blockOnA) to Footprint(edit(pageA)),
        // The seen ranges (docs/rtc.md §2.5) changes nothing about what a delete needs.
        Change.BlockDelete(blockOnA, listOf(io.hiki.core.text.TextSeenRanges(io.hiki.core.model.DeviceId("seed"), listOf(0, 4)))) to Footprint(edit(pageA)),
        Change.BlockRestore(blockOnA) to Footprint(edit(pageA)),
        Change.PageCopyBlocks(pageA, pageB) to Footprint(Need.Page(pageA, AccessLevel.View), edit(pageB)),
        Change.CanvasSet(blockOnA, io.hiki.core.canvas.CanvasField.Color, JsonPrimitive("blue")) to Footprint(edit(pageA)),
        Change.DatabaseSet(blockOnA, DatabaseField.Height, JsonPrimitive("fit")) to Footprint(edit(pageA)),
        Change.DatabaseSet(blockOnA, DatabaseField.View(slot, ViewField.Column(bookColumn)), null) to
            Footprint(edit(pageA), schemaView(book)),
        Change.SavedViewCreate(savedView, savedViewValue(ViewConfig("V", columns = emptyMap()))) to Footprint(savedViews),
        Change.SavedViewSet(savedView, ViewField.Column(bookColumn), null) to Footprint(savedViews, schemaView(book)),
        Change.SavedViewDelete(savedView) to Footprint(savedViews),
        Change.SavedViewRestore(savedView) to Footprint(savedViews),
        Change.RewriteFormula(FormulaTarget.Computed(title), "a", "b") to Footprint(schemaEdit(book)),
        Change.RewriteFormula(BlockFormulaTarget.Inline(blockOnA), "a", "b") to Footprint(edit(pageA)),
        Change.RewriteFormula(SavedViewFormulaTarget.Query(savedView), "a", "b") to Footprint(savedViews),
        Change.RenameSharedField(SharedFieldTarget.Block(blockOnA), "k", "a", "b") to Footprint(edit(pageA)),
        Change.RenameSharedField(SharedFieldTarget.SavedView(savedView), "k", "a", "b") to Footprint(savedViews),
        Change.TypeCreate(newType, "New") to Footprint(Need.Workspace(WorkspaceCapability.EditSchema)),
        Change.TypeCreateDescription(book, descriptionPageIdOf(book)) to Footprint(schemaEdit(book)),
        Change.TypeRename(book, "Books") to Footprint(schemaEdit(book)),
        Change.TypeDelete(book) to Footprint(schemaEdit(book)),
        Change.TypeRestore(book) to Footprint(schemaEdit(book)),
        Change.TypeSetIcon(book, "menu_book") to Footprint(schemaEdit(book)),
        Change.TypeReleaseValues(book, true) to bulkOn(book),
        Change.PropertyCreate(newProperty, book, "P", ValueType.TypeRef(author), position = position) to
            Footprint(schemaEdit(book), schemaView(author)),
        Change.PropertyCreateChild(newProperty, title, "C", ValueType.Text, position = position) to Footprint(schemaEdit(book)),
        Change.PropertySetPreviewName(title, "T") to Footprint(schemaEdit(book)),
        Change.PropertyRename(title, "T") to Footprint(schemaEdit(book)),
        Change.PropertyRename(newProperty, "T") to Footprint(Need.Missing(EntityKind.Property, newProperty.value)),
        Change.PropertyRenameWithValues(title, "T") to bulkOn(book),
        Change.PropertySetValueType(title, ValueType.TypeRef(author)) to Footprint(schemaEdit(book), schemaView(author)),
        Change.PropertySetMayBeEmpty(title, true) to Footprint(schemaEdit(book)),
        Change.PropertyMoveChoice(title, io.hiki.core.model.ChoiceId(id("b000", 1)), null) to Footprint(schemaEdit(book)),
        Change.PropertySetChoiceColor(title, io.hiki.core.model.ChoiceId(id("b000", 1)), "red") to Footprint(schemaEdit(book)),
        Change.PropertySetChoiceIcon(title, io.hiki.core.model.ChoiceId(id("b000", 1)), "flag") to Footprint(schemaEdit(book)),
        Change.PropertyRenameChoice(title, io.hiki.core.model.ChoiceId(id("b000", 1)), "Doing") to Footprint(schemaEdit(book)),
        Change.PropertySetShareable(title, true) to Footprint(schemaEdit(book)),
        Change.PropertySetDefault(title, PropertyValue.Text("x")) to Footprint(schemaEdit(book)),
        Change.PropertySetPreview(title, true) to Footprint(schemaEdit(book)),
        Change.PropertyMove(title, position) to Footprint(schemaEdit(book)),
        Change.PropertyDelete(title) to Footprint(schemaEdit(book)),
        Change.PropertyRestore(title) to Footprint(schemaEdit(book)),
        Change.PropertyFillMissing(title, PropertyValue.Text("x")) to bulkOn(book),
        Change.PropertyDeleteValues(title) to bulkOn(book),
        Change.PropertyConvertValues(title, ValueType.Text, ValueType.Number) to bulkOn(book),
        Change.PropertyNestValues(title, ValueType.Text) to bulkOn(book),
        Change.PropertySetNestedInto(title, null) to Footprint(schemaEdit(book)),
        Change.PropertySetFormula(title, null) to Footprint(schemaEdit(book)),
        Change.PropertyReleaseValues(title, true) to bulkOn(book),
        Change.PropertyRelocateValues(title, true) to bulkOn(book),
        Change.PropertyAdoptValues(title) to bulkOn(book),
        Change.PropertyAdoptValues(title, pageA) to Footprint(edit(pageA), Need.PageShape(pageA), Need.PageValues(pageA), schemaView(book)),
        Change.ValueRevertBulk(bulkMark) to bulkOn(book),
        Change.ValueRevertBulk(pageMark) to Footprint(edit(pageA), Need.PageValues(pageA), schemaView(book)),
        Change.ValueRevertBulk("unknown") to
            Footprint(listOf(Need.Workspace(WorkspaceCapability.EditSchema)), SetBasedReach.AllContainers),
        Change.PageAddType(pageB, book) to Footprint(edit(pageB), Need.PageShape(pageB), schemaView(book)),
        Change.PageMoveType(pageA, book, null) to Footprint(edit(pageA), Need.PageShape(pageA), schemaView(book)),
        Change.PageRemoveType(pageA, book) to Footprint(edit(pageA), Need.PageShape(pageA), schemaView(book)),
        Change.PageSetPreview(pageA, titlePath, true) to Footprint(edit(pageA), Need.PageValues(pageA)),
        Change.ValueSet(pageA, titlePath, PropertyValue.Text("x")) to Footprint(edit(pageA), Need.PageValues(pageA), schemaView(book)),
        // A new own property (no live `n:note` row yet) needs workspace access too (A16, 2026-11-21).
        Change.ValueSet(pageA, ownPath, PropertyValue.Instance(author)) to Footprint(edit(pageA), Need.PageValues(pageA), Need.PageShape(pageA), schemaView(author)),
        Change.ValueSet(pageA, io.hiki.core.properties.ReservedProperties.TAGS_PATH, PropertyValue.ListValue) to Footprint(edit(pageA), Need.PageValues(pageA)),
        Change.ValueDeclare(pageA, ownPath, ValueType.TypeRef(author)) to Footprint(edit(pageA), Need.PageValues(pageA), schemaView(author), Need.PageShape(pageA)),
        Change.ValueMove(pageA, titlePath, position) to Footprint(edit(pageA), Need.PageValues(pageA), schemaView(book)),
        Change.ValueDelete(pageA, ownPath) to Footprint(edit(pageA), Need.PageValues(pageA)),
        Change.ValueRestore(pageA, titlePath) to Footprint(edit(pageA), Need.PageValues(pageA), schemaView(book)),
        Change.ValueRekey(pageA, titlePath, writerPath) to Footprint(edit(pageA), Need.PageValues(pageA), schemaView(book)),
        Change.ValueRekey(pageA, ownPath, ValuePath.of(PathSegment.Name("remark"))) to Footprint(edit(pageA), Need.PageValues(pageA), Need.PageShape(pageA)),
        // Comments (docs/comments.md §5, §8): Comment on the page, the principal as author, deletes of others' comments
        // only by Full access on a resolved thread, no resolving or reacting for agents.
        Change.CommentCreate(newThread, pageA, io.hiki.core.notifications.CommentLevel.Page, newComment, ana, "x") to
            Footprint(commentOn(pageA), Need.Author(ana)),
        Change.CommentCreate(newThread, pageA, io.hiki.core.notifications.CommentLevel.Page, newComment, ana, "x", importedAt = 5) to
            Footprint(commentOn(pageA), Need.Author(ana), Need.SystemOnly),
        Change.CommentReply(openThread, newComment, ben, "x") to Footprint(commentOn(pageA), Need.Author(ben)),
        Change.CommentEdit(onOpen, "y") to Footprint(commentOn(pageA), Need.Author(ana)),
        Change.CommentDelete(onOpen, ben) to
            Footprint(Need.Page(pageA, AccessLevel.View), Need.Author(ben), Need.AnyOf(listOf(listOf(commentOn(pageA), Need.Author(ana))))),
        Change.CommentDelete(onResolved, ben) to Footprint(
            Need.Page(pageA, AccessLevel.View), Need.Author(ben),
            Need.AnyOf(listOf(listOf(commentOn(pageA), Need.Author(ana)), listOf(Need.Page(pageA, AccessLevel.Full)))),
        ),
        Change.CommentRestore(onOpen, "Hi", ana) to Footprint(commentOn(pageA), Need.Author(ana)),
        Change.CommentDeleteThread(resolvedThread, ben) to Footprint(
            Need.Page(pageA, AccessLevel.View), Need.Author(ben),
            Need.AnyOf(listOf(listOf(Need.Page(pageA, AccessLevel.Full)), listOf(commentOn(pageA), Need.Author(ana)))),
        ),
        Change.CommentResolve(openThread, true, ana) to Footprint(commentOn(pageA), Need.Author(ana), Need.Person),
        Change.CommentReact(onOpen, "+1", "ben", on = true) to Footprint(commentOn(pageA), Need.Author(ben), Need.Person),
        Change.CommentReanchor(openThread, io.hiki.core.notifications.CommentLevel.Block, blockId = blockOnA) to Footprint(edit(pageA)),
        // Iterations (docs/iterations.md §13): Edit to save and keep; the author or Full access to edit and delete;
        // Published only from the system, Agent only by an agent.
        Change.PageSaveIteration(pageA, newIteration, "Draft", ana) to Footprint(edit(pageA), Need.Author(ana)),
        Change.PageSaveIteration(pageA, newIteration, "v1", ana, io.hiki.core.iterations.IterationKind.Published) to
            Footprint(edit(pageA), Need.Author(ana), Need.SystemOnly),
        Change.PageSaveIteration(pageA, newIteration, "Before", agent, io.hiki.core.iterations.IterationKind.Agent) to
            Footprint(edit(pageA), Need.Author(agent)),
        Change.IterationEdit(savedIteration, "New", ben) to Footprint(
            Need.Page(pageA, AccessLevel.View), Need.Author(ben),
            Need.AnyOf(listOf(listOf(edit(pageA), Need.Author(ana)), listOf(Need.Page(pageA, AccessLevel.Full)))),
        ),
        Change.IterationDelete(savedIteration, ben) to Footprint(
            Need.Page(pageA, AccessLevel.View), Need.Author(ben),
            Need.AnyOf(listOf(listOf(edit(pageA), Need.Author(ana)), listOf(Need.Page(pageA, AccessLevel.Full)))),
        ),
        Change.IterationDelete(publishedIteration, ben) to Footprint(Need.SystemOnly),
        Change.IterationKeep(savedIteration, true) to Footprint(edit(pageA)),
        Change.IterationSetPublished(publishedIteration, false) to Footprint(Need.SystemOnly),
    ).groupBy({ it.first.kind })

    private fun commentOn(pageId: PageId) = Need.Page(pageId, AccessLevel.Comment)

    @Test
    fun everyKnownKindHasACase() {
        val missing = ChangeSerializer.knownKindNames - cases.keys
        assertTrue(missing.isEmpty(), "kinds without a FootprintTest case (add one, and a row to accounts.md A20): $missing")
    }

    @Test
    fun everyKindHasItsDocumentedFootprint() = runTest {
        for ((kind, kindCases) in cases) {
            for ((change, expected) in kindCases) {
                assertEquals(expected, change.footprint(footprintView), "$kind: $change")
            }
        }
    }

    @Test
    fun anUnknownKindIsSystemOnly() = runTest {
        val unknown = Change.Unknown("future.kind", kotlinx.serialization.json.JsonObject(emptyMap()))
        assertEquals(Footprint.SYSTEM_ONLY, unknown.footprint(footprintView))
    }

    /** Typing "!" at the end of [blockOnA] ("text", plain at version 0), as its author's device would. */
    private fun textDeltaOnA(): TextDelta = seedAtVersionZero("text").insert(typist, 4, "!")

    /** The implicit state of a plain block at version 0 (it seeds as version 1, [BlockTexts.seedVersionOf]). */
    private fun seedAtVersionZero(text: String): BlockText = BlockText.seed(text, BlockTexts.seedVersionOf(0))

    /** rtc.md §2.3: a delta needs the references it adds, not those the block already had. */
    @Test
    fun aTextDeltaNeedsTheReferencesItAdds() = runTest {
        val text = io.hiki.core.databases.renderDatabaseBlock(
            io.hiki.core.databases.DatabaseConfig(
                views = mapOf(slot to io.hiki.core.databases.ViewSlot.Saved(position, savedViewId = savedView)),
            ),
        )
        val plainToDatabase = seedAtVersionZero("text").diffToDelta(text, typist)
        assertEquals(Footprint(edit(pageA), Need.SavedView(savedView)), Change.BlockTextDelta(blockOnA, plainToDatabase).footprint(footprintView))
        // Typing into a block that already names the saved view adds nothing.
        val databaseView = InMemoryStateView(pages = listOf(Page(pageA, null, position, "A")), blocks = listOf(Block(blockOnA, pageA, position, text)))
        val typing = seedAtVersionZero(text).insert(typist, text.length, "\n")
        assertEquals(Footprint(edit(pageA)), Change.BlockTextDelta(blockOnA, typing).footprint(ReaderFootprintView(databaseView)))
    }

    @Test
    fun aDatabaseBlockNamingASavedViewNeedsToSeeIt() = runTest {
        val text = io.hiki.core.databases.renderDatabaseBlock(
            io.hiki.core.databases.DatabaseConfig(
                views = mapOf(slot to io.hiki.core.databases.ViewSlot.Saved(position, savedViewId = savedView)),
            ),
        )
        val footprint = Change.BlockCreate(newBlock, pageA, position, text).footprint(footprintView)
        assertEquals(Footprint(edit(pageA), Need.SavedView(savedView)), footprint)
    }

    @Test
    fun bulkMarkOriginsNameTheTypeAndThePage() = runTest {
        assertEquals(BulkMarkOrigin(book), bulkMarkOriginOf(Change.PropertyFillMissing(title, PropertyValue.Text("x")), view))
        assertEquals(BulkMarkOrigin(book, pageA), bulkMarkOriginOf(Change.PropertyAdoptValues(title, pageA), view))
        assertEquals(BulkMarkOrigin(book), bulkMarkOriginOf(Change.TypeReleaseValues(book, false), view))
        assertEquals(null, bulkMarkOriginOf(Change.ValueRevertBulk(bulkMark), view))
        assertEquals(null, bulkMarkOriginOf(Change.PageRename(pageA, "x"), view))
        for ((kind, kindCases) in cases) {
            val change = kindCases.first().first
            if (change.isBulk && change !is Change.ValueRevertBulk && bulkMarkOriginOf(change, view) == null) {
                fail("$kind: a bulk change must record its mark's origin")
            }
        }
    }
}
