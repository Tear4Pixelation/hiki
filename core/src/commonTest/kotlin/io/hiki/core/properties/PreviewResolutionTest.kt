package io.hiki.core.properties

import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** `resolvePreview` (ui-properties.md B3), with the type flag (B1) and the page's overrides (B2). */
class PreviewResolutionTest {
    private fun PropertyWorld.preview(pageId: PageId): PagePreview =
        resolvePreview(pageProperties(pageId), state.allPreviews, registry())

    private fun PagePreview.names(typeId: TypeId): List<String> = typeLines.single { it.typeId == typeId }.items.map { it.name }

    @Test
    fun aTypeLineListsItsPreviewPropertiesInOrderWithTheirValueStates() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val author = world.property(book, "author")
        val pages = world.property(book, "pages", ValueType.Number)
        val series = world.property(book, "series", mayBeEmpty = true)
        world.property(book, "isbn")
        val task = world.type("Task")
        world.property(task, "done", ValueType.Checkbox)
        for (propertyId in listOf(author, pages, series)) world.apply(Change.PropertySetPreview(propertyId, true))
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, book), Change.PageAddType(pageId, task))
        world.set(pageId, byId(author), text("Tolkien"))
        world.set(pageId, byId(series), PropertyValue.Empty)

        val preview = world.preview(pageId)
        assertEquals(listOf(book), preview.typeLines.map { it.typeId }, "a type with nothing to preview gets no line")
        val items = preview.typeLines.single().items
        assertEquals(listOf("author", "pages", "series"), items.map { it.name })
        assertEquals(text("Tolkien"), assertIs<PreviewValue.Present>(items[0].value).row.value)
        assertEquals(PreviewValue.Missing, items[1].value)
        assertEquals(PreviewValue.Empty, items[2].value)
        assertTrue(preview.ownItems.isEmpty())
    }

    @Test
    fun aPageOverridesItsTypeAndPreviewsOwnProperties() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val author = world.property(book, "author")
        val pages = world.property(book, "pages", ValueType.Number)
        world.apply(Change.PropertySetPreview(author, true))
        val pageId = world.page()
        val other = world.page()
        for (page in listOf(pageId, other)) world.apply(Change.PageAddType(page, book))
        world.set(pageId, byName("mood"), text("cosy"))
        world.set(pageId, byName("shelf"), text("B3"))
        world.apply(
            Change.PageSetPreview(pageId, byId(author), show = false),
            Change.PageSetPreview(pageId, byId(pages), show = true),
            Change.PageSetPreview(pageId, byName("mood"), show = true),
            Change.PageSetPreview(pageId, byName("gone"), show = true),
            Change.PageSetPreview(pageId, ReservedProperties.TAGS_PATH, show = true),
        )
        assertEquals(listOf("pages"), world.preview(pageId).names(book))
        assertEquals(listOf("mood"), world.preview(pageId).ownItems.map { it.name }, "an override on a missing path is ignored")
        assertEquals(listOf("author"), world.preview(other).names(book), "the other page follows the type")
    }

    @Test
    fun anOwnPropertysPreviewFollowsItsRename() = runTest {
        val world = PropertyWorld()
        val pageId = world.page()
        world.set(pageId, byName("adress"), text("Main St 1"))
        world.apply(Change.PageSetPreview(pageId, byName("adress"), show = true))
        world.apply(planRenameAdHocProperty(pageId, "adress", "address"))
        assertEquals(listOf("address"), world.preview(pageId).ownItems.map { it.name })
    }

    @Test
    fun valuesKeptFromARemovedTypeKeepTheirPagesPreview() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val author = world.property(book, "author")
        val pages = world.property(book, "pages", ValueType.Number)
        world.apply(Change.PropertySetPreview(pages, true))
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, book))
        world.set(pageId, byId(author), text("Le Guin"))
        world.set(pageId, byId(pages), PropertyValue.Number("310"))
        world.apply(Change.PageSetPreview(pageId, byId(author), show = true))

        world.apply(planRemoveType(pageId, book, OrphanedValues.Keep, world.registry(), world.state.allMemberships, world.state.valuesOfPage(pageId)))
        val preview = world.preview(pageId)
        assertTrue(preview.typeLines.isEmpty())
        assertEquals(listOf("author"), preview.ownItems.map { it.name }, "shown on this page, now as an own value")

        world.apply(planAddType(pageId, book, world.registry(), world.state.valuesOfPage(pageId)))
        assertEquals(listOf("author", "pages"), world.preview(pageId).names(book), "re-attached with its override")
    }
}
