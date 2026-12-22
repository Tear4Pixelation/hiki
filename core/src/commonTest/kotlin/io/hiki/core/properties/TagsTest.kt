package io.hiki.core.properties

import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.operations.RejectionReason
import io.hiki.core.operations.UndoPlan
import io.hiki.core.operations.logicalState
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** The built-in tags (ui-properties.md B4). */
class TagsTest {
    private val tags = ReservedProperties.TAGS_PATH

    @Test
    fun validationKeepsTheTagsAFlatListOfText() = runTest {
        val world = PropertyWorld()
        val pageId = world.page()
        assertEquals(RejectionReason.Malformed, world.rejection(Change.ValueSet(pageId, tags, text("fantasy"))).reason)
        world.set(pageId, tags, PropertyValue.ListValue)
        val element = tags.element(world.elementId())
        assertEquals(RejectionReason.Malformed, world.rejection(Change.ValueSet(pageId, element, PropertyValue.Number("1"), world.position())).reason)
        assertEquals(RejectionReason.Malformed, world.rejection(Change.ValueSet(pageId, tags.name("x"), text("x"))).reason)
        world.set(pageId, element, text("fantasy"), world.position())
        assertEquals(RejectionReason.Malformed, world.rejection(Change.ValueSet(pageId, element.name("deeper"), text("x"))).reason)
        world.set(pageId, byName("topics"), text("x"))
        assertEquals(RejectionReason.Malformed, world.rejection(Change.ValueRekey(pageId, byName("topics"), tags)).reason)
        assertEquals(RejectionReason.Malformed, world.rejection(Change.ValueRekey(pageId, tags, byName("labels"))).reason)

        val book = world.type("Book")
        for (name in listOf("tags", " Tags ")) {
            val create = Change.PropertyCreate(world.propertyId(), book, name, ValueType.ListOf(ValueType.Text), position = world.position())
            assertEquals(RejectionReason.Malformed, world.rejection(create).reason, name)
        }
        val labels = world.property(book, "labels")
        assertEquals(RejectionReason.Malformed, world.rejection(Change.PropertyRename(labels, "TAGS")).reason)
    }

    @Test
    fun planSetTagsDeduplicatesKeepsOrderAndUndoes() = runTest {
        val world = PropertyWorld()
        val pageId = world.page()
        val first = world.apply(planSetTags(pageId, listOf("#fantasy", " reread", "Fantasy", "", "#bookclub"), world.state.valuesOfPage(pageId), world::elementId))
        assertEquals(listOf("fantasy", "reread", "bookclub"), world.pageProperties(pageId).tags)
        assertTrue(world.pageProperties(pageId).entries.none { it.name == ReservedProperties.TAGS }, "never a property row")

        val before = world.state.snapshot()
        val elementsBefore = world.state.valuesOfPage(pageId).filter { it.path.parent == tags }.map { it.path }.toSet()
        val reordered = world.apply(planSetTags(pageId, listOf("bookclub", "fantasy", "sea"), world.state.valuesOfPage(pageId), world::elementId))
        assertEquals(listOf("bookclub", "fantasy", "sea"), world.pageProperties(pageId).tags)
        val live = world.state.valuesOfPage(pageId).filter { !it.deleted && it.path.parent == tags }.map { it.path }.toSet()
        assertEquals(2, live.intersect(elementsBefore).size, "kept tags keep their element (and anything attached to it)")
        assertIs<UndoPlan.Ready>(world.undo(reordered))
        assertEquals(logicalState(before, before), logicalState(world.state.snapshot(), before))

        assertTrue(planSetTags(pageId, listOf("fantasy", "reread", "bookclub"), world.state.valuesOfPage(pageId), world::elementId).isEmpty())
        world.apply(planSetTags(pageId, emptyList(), world.state.valuesOfPage(pageId), world::elementId))
        assertEquals(emptyList(), world.pageProperties(pageId).tags)
        assertTrue(first.rowWrites.isNotEmpty())
    }

    @Test
    fun theSameTagAddedOnTwoDevicesShowsOnce() = runTest {
        val world = PropertyWorld()
        val pageId = world.page()
        val laptop = planSetTags(pageId, listOf("sea"), world.state.valuesOfPage(pageId), world::elementId)
        val phone = planSetTags(pageId, listOf("Sea", "war"), world.state.valuesOfPage(pageId), world::elementId)
        world.apply(laptop)
        world.apply(phone.filter { it !is Change.ValueSet || it.path != tags })
        assertEquals(setOf("sea", "war"), world.pageProperties(pageId).tags.map { it.lowercase() }.toSet())
        assertEquals(2, world.pageProperties(pageId).tags.size)
        // The next edit cleans the duplicate up.
        world.apply(planSetTags(pageId, world.pageProperties(pageId).tags, world.state.valuesOfPage(pageId), world::elementId))
        assertEquals(2, world.state.valuesOfPage(pageId).count { !it.deleted && it.path.parent == tags && it.path.last is PathSegment.Element })
    }
}
