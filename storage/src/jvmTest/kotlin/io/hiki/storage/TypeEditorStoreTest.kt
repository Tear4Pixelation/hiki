package io.hiki.storage

import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.model.descriptionPageIdOf
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.properties.RemovePropertyPreview
import io.hiki.core.properties.planDescriptionPage
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** The store's reads for the type editor (ui-types.md T1–T5) on SQLite. */
class TypeEditorStoreTest {
    private val directory = newTestDirectory()

    @AfterTest
    fun deleteDirectory() {
        directory.deleteRecursively()
    }

    private fun slot(propertyId: PropertyId): ValuePath = ValuePath.of(PathSegment.Property(propertyId))

    private class Workspace(
        val store: SqliteHikiStore,
        val book: TypeId,
        val task: TypeId,
        val author: PropertyId,
        val complete: PageId,
        val incomplete: PageId,
        val trashed: PageId,
        val underTrash: PageId,
    )

    /**
     * Book(author, pages) with a description; pages "b complete", "a incomplete" (no author), one in the trash and one
     * under a trashed parent; Task with no pages and no description; a deleted type.
     */
    private suspend fun workspace(): Workspace {
        val store = openTestStore(directory)
        val book = TypeId.generate()
        val task = TypeId.generate()
        val gone = TypeId.generate()
        val author = PropertyId.generate()
        val pages = PropertyId.generate()
        val complete = PageId.generate()
        val incomplete = PageId.generate()
        val trashed = PageId.generate()
        val parent = PageId.generate()
        val underTrash = PageId.generate()
        val descriptionPage = descriptionPageIdOf(book)
        store.commit(
            listOf(
                Change.TypeCreate(book, "Book"),
                Change.TypeSetIcon(book, "menu_book"),
                Change.PropertyCreate(author, book, "author", ValueType.Text, position = FractionalIndex("a0")),
                Change.PropertyCreate(pages, book, "pages", ValueType.Number, mayBeEmpty = true, position = FractionalIndex("a1")),
                Change.TypeCreate(task, "task"),
                Change.TypeCreate(gone, "Gone"),
                Change.TypeDelete(gone),
                Change.PageCreate(complete, null, FractionalIndex("a0"), "b complete"),
                Change.PageCreate(incomplete, null, FractionalIndex("a1"), "A incomplete"),
                Change.PageCreate(trashed, null, FractionalIndex("a2"), "Trashed"),
                Change.PageCreate(parent, null, FractionalIndex("a3"), "Parent"),
                Change.PageCreate(underTrash, parent, FractionalIndex("a0"), "Under trash"),
                Change.PageDelete(trashed),
                Change.PageDelete(parent),
            ) + listOf(complete, incomplete, trashed, underTrash).map { Change.PageAddType(it, book) } + listOf(
                Change.ValueSet(complete, slot(author), PropertyValue.Text("Le Guin")),
                Change.ValueSet(complete, slot(pages), PropertyValue.Empty),
                Change.ValueSet(incomplete, slot(pages), PropertyValue.Number("300")),
            ) + planDescriptionPage(book, null) + listOf(
                Change.BlockCreate(BlockId.generate(), descriptionPage, FractionalIndex("a0"), "  "),
                Change.BlockCreate(BlockId.generate(), descriptionPage, FractionalIndex("a1"), "# A **book**: pages\nsecond line"),
                Change.BlockCreate(BlockId.generate(), descriptionPage, FractionalIndex("a2"), "find me in the description"),
            ),
        )
        return Workspace(store, book, task, author, complete, incomplete, trashed, underTrash)
    }

    @Test
    fun descriptionPagesAreInNoListOfPages() = runTest {
        val workspace = workspace()
        val store = workspace.store
        val descriptionPage = descriptionPageIdOf(workspace.book)
        assertEquals(workspace.book, assertNotNull(store.loadTypeDescriptionPage(workspace.book)).descriptionOf)
        assertNull(store.loadTypeDescriptionPage(workspace.task))
        assertEquals(3, store.loadBlocks(descriptionPage).size)
        assertEquals(false, store.loadAllPages().any { it.id == descriptionPage }, "not in the tree or the trash")
        assertEquals(true, store.loadEveryPage().any { it.id == descriptionPage })
        assertEquals(PageSearchHits.None, store.searchPages("find me", inTitles = true, inContent = true), "not in search")
        // Its title is empty, but an empty-titled ordinary page would still be found by content; the description is not.
        store.commit(listOf(Change.PageDelete(descriptionPage)))
        assertEquals(false, store.loadAllPages().any { it.id == descriptionPage }, "not in the trash either")
        store.close()
    }

    @Test
    fun typeSummariesInOneRead() = runTest {
        val workspace = workspace()
        val summaries = workspace.store.loadTypeSummaries()
        assertEquals(listOf("Book", "task"), summaries.map { it.name }, "live types, alphabetical")
        assertEquals(
            TypeSummary(workspace.book, "Book", "menu_book", propertyCount = 2, pageCount = 2, incompletePageCount = 1, descriptionFirstLine = "A book: pages"),
            summaries[0],
        )
        assertEquals(TypeSummary(workspace.task, "task", null, 0, 0, 0, null), summaries[1])
        workspace.store.close()
    }

    @Test
    fun aTypesPagesWithCompleteness() = runTest {
        val workspace = workspace()
        assertEquals(
            listOf(TypePage(workspace.incomplete, "A incomplete", incomplete = true), TypePage(workspace.complete, "b complete", incomplete = false)),
            workspace.store.pagesOfType(workspace.book),
            "live pages only, by title ignoring case",
        )
        assertEquals(emptyList(), workspace.store.pagesOfType(workspace.task))
        assertEquals(emptyList(), workspace.store.pagesOfType(TypeId.generate()))
        workspace.store.close()
    }

    @Test
    fun removeDryRunAndDuplicateFromSqlite() = runTest {
        val workspace = workspace()
        val store = workspace.store
        // The deletion also reaches pages in the trash (the dry run says what Delete does).
        assertEquals(RemovePropertyPreview(listOf(workspace.complete), 1), store.previewRemoveProperty(workspace.author))

        val duplication = assertNotNull(store.planDuplicateType(workspace.book))
        store.commit(duplication.changes)
        val copy = store.loadTypeSummaries().single { it.typeId == duplication.typeId }
        assertEquals(TypeSummary(duplication.typeId, "Book copy", "menu_book", 2, 0, 0, "A book: pages"), copy)
        assertEquals(3, store.loadBlocks(descriptionPageIdOf(duplication.typeId)).size)
        assertEquals("Book copy 2", store.planDuplicateType(workspace.book)!!.changes.filterIsInstance<Change.TypeCreate>().single().name)
        store.close()
    }
}
