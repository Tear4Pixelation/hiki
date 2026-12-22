package io.hiki.storage

import io.hiki.core.model.ElementId
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.properties.AdHocNameUsage
import io.hiki.core.properties.PreviewValue
import io.hiki.core.properties.ReservedProperties
import io.hiki.core.properties.planAddOwnProperty
import io.hiki.core.properties.planAddType
import io.hiki.core.properties.planSetTags
import kotlinx.coroutines.test.runTest
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The store's reads for the page-properties UI (ui-properties.md B3–B6) on SQLite. */
class PagePropertiesStoreTest {
    private val directory = newTestDirectory()

    @AfterTest
    fun deleteDirectory() {
        directory.deleteRecursively()
    }

    private fun name(name: String): ValuePath = ValuePath.of(PathSegment.Name(name))

    @Test
    fun usagePreviewAndTagsAreReadFromSqlite() = runTest {
        val store = openTestStore(directory)
        val live = PageId.generate()
        val trashed = PageId.generate()
        val book = TypeId.generate()
        val author = PropertyId.generate()
        store.commit(
            listOf(
                Change.PageCreate(live, null, FractionalIndex("a0"), "Live"),
                Change.PageCreate(trashed, null, FractionalIndex("a1"), "Trashed"),
                Change.ValueSet(live, name("mood"), PropertyValue.Text("calm")),
                Change.ValueSet(trashed, name("mood"), PropertyValue.Text("calm")),
                Change.ValueSet(trashed, name("secret"), PropertyValue.Text("in the trash")),
                Change.PageDelete(trashed),
                Change.TypeCreate(book, "Book"),
                Change.PropertyCreate(author, book, "author", ValueType.Text, position = FractionalIndex("a0")),
                Change.PropertySetPreview(author, true),
                Change.PageAddType(live, book),
                Change.PageSetPreview(live, name("mood"), show = true),
            ),
        )
        store.commit(planSetTags(live, listOf("sea", "war"), store.stateView.valuesOfPage(live)) { ElementId.generate() })

        assertEquals(listOf(AdHocNameUsage("mood", 1, ValueType.Text)), store.loadPropertyUsage().adHocNames, "trash and tags left out")
        val preview = store.loadPagePreview(live)
        assertEquals(PreviewValue.Missing, preview.typeLines.single().items.single().value)
        assertEquals(PropertyValue.Text("calm"), assertIs<PreviewValue.Present>(preview.ownItems.single().value).row.value)
        val properties = store.loadPageProperties(live)
        assertEquals(listOf("sea", "war"), properties.tags)
        assertTrue(properties.entries.none { it.path == ReservedProperties.TAGS_PATH })
        store.close()
    }

    @Test
    fun iconsTypeOrderAndOwnDeclarationsAreStoredAndSurviveReopen() = runTest {
        val store = openTestStore(directory)
        val pageId = PageId.generate()
        val zeta = TypeId.generate()
        val alpha = TypeId.generate()
        store.commit(
            listOf(
                Change.PageCreate(pageId, null, FractionalIndex("a0"), "Page"),
                Change.TypeCreate(zeta, "Zeta"),
                Change.TypeCreate(alpha, "Alpha"),
                Change.TypeSetIcon(zeta, "menu_book"),
            ),
        )
        for (typeId in listOf(zeta, alpha)) {
            store.commit(planAddType(pageId, typeId, store.loadTypeRegistry(), store.stateView.valuesOfPage(pageId), memberships = store.loadAllMemberships()))
        }
        store.commit(planAddOwnProperty(pageId, "pages", ValueType.Number, store.stateView.valuesOfPage(pageId)))
        store.close()

        val reopened = openTestStore(directory)
        assertEquals("menu_book", reopened.loadTypeRegistry().type(zeta)!!.icon)
        val properties = reopened.loadPageProperties(pageId)
        assertEquals(listOf(zeta, alpha), properties.activeTypes, "in the order added, not by name")
        assertEquals(ValueType.Number, properties.entries.single { it.name == "pages" }.valueType)
        reopened.close()
    }

    @Test
    fun theExpandedStateIsPerDeviceAndNotAnOperation() = runTest {
        val store = openTestStore(directory)
        val pageId = PageId.generate()
        assertFalse(store.isPropertiesExpanded(pageId), "collapsed by default")
        store.setPropertiesExpanded(pageId, true)
        assertTrue(store.isPropertiesExpanded(pageId))
        assertEquals(setOf(pageId), store.expandedPropertiesPages())
        assertEquals(0, store.pendingOperationCount(), "not an operation")
        store.close()

        val reopened = openTestStore(directory)
        assertTrue(reopened.isPropertiesExpanded(pageId))
        reopened.setPropertiesExpanded(pageId, false)
        assertFalse(reopened.isPropertiesExpanded(pageId))
        assertEquals(emptySet(), reopened.expandedPropertiesPages())
        reopened.close()
    }

    @Test
    fun subpropertiesAndPreviewNamesAreReadFromSqlite() = runTest {
        val store = openTestStore(directory)
        val pageId = PageId.generate()
        val book = TypeId.generate()
        val ka = PropertyId.generate()
        val num = PropertyId.generate()
        store.commit(
            listOf(
                Change.PageCreate(pageId, null, FractionalIndex("a0"), "Page"),
                Change.TypeCreate(book, "Book"),
                Change.PropertyCreate(ka, book, "ka", ValueType.Group, defaultValue = PropertyValue.Group, position = FractionalIndex("a0")),
                Change.PropertyCreateChild(num, ka, "num", ValueType.Text, position = FractionalIndex("a0")),
                Change.PropertySetPreview(num, true),
                Change.PropertySetPreviewName(num, "KA number"),
            ),
        )
        store.commit(planAddType(pageId, book, store.loadTypeRegistry(), store.stateView.valuesOfPage(pageId)))
        val numPath = ValuePath.of(PathSegment.Property(ka), PathSegment.Property(num))

        // A required subproperty without a value: the page is incomplete for the type (T2, T3 read the nested rows).
        assertEquals(listOf(true), store.pagesOfType(book).map { it.incomplete })
        assertEquals(1, store.loadTypeSummaries().single().incompletePageCount)
        val item = store.loadPagePreview(pageId).typeLines.single().items.single()
        assertEquals("KA number", item.label)
        assertEquals(PreviewValue.Missing, item.value)

        store.commit(listOf(Change.ValueSet(pageId, numPath, PropertyValue.Text("17"))))
        assertEquals(listOf(false), store.pagesOfType(book).map { it.incomplete })
        val group = store.loadPageProperties(pageId).entries.single()
        assertEquals(listOf(numPath), group.children.map { it.path })
        assertEquals(PropertyValue.Text("17"), assertIs<PreviewValue.Present>(store.loadPagePreview(pageId).typeLines.single().items.single().value).row.value)

        // Duplicate copies the subproperty under the copy's group, with its preview name.
        val duplication = store.planDuplicateType(book)!!
        store.commit(duplication.changes)
        val registry = store.loadTypeRegistry()
        assertEquals(listOf("ka", "ka.num"), registry.liveDefinitions(duplication.typeId).map { registry.dottedName(it.id) })
        assertEquals("KA number", registry.liveDefinitions(duplication.typeId).last().previewName)
        store.close()
    }
}
