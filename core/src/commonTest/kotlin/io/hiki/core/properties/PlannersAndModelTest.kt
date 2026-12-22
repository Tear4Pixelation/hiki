package io.hiki.core.properties

import io.hiki.core.model.DeviceId
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.OperationFixtures.Companion.uuid
import io.hiki.core.operations.UndoPlan
import io.hiki.core.operations.detectValueConflict
import io.hiki.core.operations.logicalState
import io.hiki.core.operations.valueConflictCopyChange
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.SerializationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The dialog options as operations (docs/properties.md §2.4), conflicts (§4.2) and the model's encodings. */
class PlannersAndModelTest {
    private val device = DeviceId(uuid(0xD1))
    private val otherDevice = DeviceId(uuid(0xD2))

    @Test
    fun addingATypeAppliesDefaultsOnlyWhereMissing() = runTest {
        val world = PropertyWorld()
        val deadline = world.type("Deadline")
        val owner = world.property(deadline, "owner", defaultValue = text("me"))
        val task = world.type("Task")
        val status = world.property(task, "status", defaultValue = text("open"))
        val review = world.property(task, "review", ValueType.TypeRef(deadline), defaultValue = PropertyValue.Instance(deadline))
        val pageId = world.page()
        world.set(pageId, byId(status), text("done"))

        val changes = planAddType(pageId, task, world.registry(), world.state.valuesOfPage(pageId))
        val applied = world.apply(changes)
        assertEquals(text("done"), world.value(pageId, byId(status))!!.value, "existing values are never overwritten")
        assertEquals(text("me"), world.value(pageId, byId(review).property(owner))!!.value)
        assertTrue(world.pageProperties(pageId).isComplete)
        assertIs<UndoPlan.Ready>(world.undo(applied))
        assertNull(world.state.membership(pageId, task)?.takeIf { !it.deleted })

        val newPage = world.fixtures.pageId()
        world.apply(planNewPageOfTypes(Change.PageCreate(newPage, null, world.position(), "New"), listOf(task, deadline), world.registry()))
        assertEquals(text("open"), world.value(newPage, byId(status))!!.value)
        assertEquals(text("me"), world.value(newPage, byId(owner))!!.value)
    }

    @Test
    fun removingATypeKeepsOrDeletesItsValues() = runTest {
        for (choice in OrphanedValues.entries) {
            val world = PropertyWorld()
            val book = world.type("Book")
            val author = world.property(book, "author")
            val due = world.property(book, "due", shareable = true)
            val task = world.type("Task")
            world.property(task, "due", shareable = true)
            val pageId = world.page()
            world.apply(Change.PageAddType(pageId, book), Change.PageAddType(pageId, task))
            world.set(pageId, byId(author), text("Le Guin"))
            world.set(pageId, byShared("due", ValueType.Text), text("Friday"))
            val before = world.state.snapshot()

            val plan = planRemoveType(pageId, book, choice, world.registry(), world.state.allMemberships, world.state.valuesOfPage(pageId))
            val applied = world.apply(plan)
            assertEquals(choice == OrphanedValues.Delete, world.value(pageId, byId(author))!!.deleted, "$choice")
            assertFalse(world.value(pageId, byShared("due", ValueType.Text))!!.deleted, "Task still reads the shared due")
            assertIs<UndoPlan.Ready>(world.undo(applied))
            assertEquals(logicalState(before, before), logicalState(world.state.snapshot(), before), "undo of $choice")
            assertEquals(byShared("due", ValueType.Text), ValuePath.of(world.state.property(due)!!.slotSegment))
        }
    }

    @Test
    fun addingAndRemovingAPropertyOffersEveryDialogOption() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val pages = List(2) { world.page().also { pageId -> world.apply(Change.PageAddType(pageId, book)) } }

        fun create(mayBeEmpty: Boolean) =
            Change.PropertyCreate(world.propertyId(), book, "isbn", ValueType.Text, mayBeEmpty = mayBeEmpty, position = world.position())

        val setValue = create(mayBeEmpty = false)
        world.apply(planAddProperty(setValue, ExistingInstances.SetValue(text("unknown"))))
        assertEquals(text("unknown"), world.value(pages[1], byId(setValue.propertyId))!!.value)

        val incomplete = create(mayBeEmpty = false)
        world.apply(planAddProperty(incomplete, ExistingInstances.LeaveIncomplete))
        assertNull(world.value(pages[0], byId(incomplete.propertyId)))
        assertFalse(world.pageProperties(pages[0]).isComplete)

        assertFailsWith<IllegalArgumentException> { planAddProperty(create(mayBeEmpty = false), ExistingInstances.LeaveEmpty) }
        val empty = create(mayBeEmpty = true)
        world.apply(planAddProperty(empty, ExistingInstances.LeaveEmpty))
        assertEquals(PropertyValue.Empty, world.value(pages[0], byId(empty.propertyId))!!.value)

        val kept = world.apply(planRemoveProperty(setValue.propertyId, OrphanedValues.Keep))
        assertFalse(world.value(pages[0], byId(setValue.propertyId))!!.deleted)
        assertTrue(world.pageProperties(pages[0]).entries.any { it.detachedFrom?.id == setValue.propertyId })
        assertIs<UndoPlan.Ready>(world.undo(kept))

        val deleted = world.apply(planRemoveProperty(setValue.propertyId, OrphanedValues.Delete))
        assertTrue(world.value(pages[0], byId(setValue.propertyId))!!.deleted)
        assertIs<UndoPlan.Ready>(world.undo(deleted))
        assertFalse(world.value(pages[0], byId(setValue.propertyId))!!.deleted)
        assertFalse(world.state.property(setValue.propertyId)!!.deleted)
    }

    @Test
    fun deleteSubtreeIsDeepestFirst() = runTest {
        val world = PropertyWorld()
        val pageId = world.page()
        world.set(pageId, byName("address"), PropertyValue.Group)
        world.set(pageId, byName("address").name("city"), text("Berlin"))
        val changes = deleteSubtreeChanges(pageId, byName("address"), world.state.valuesOfPage(pageId))
        assertEquals(listOf(byName("address").name("city"), byName("address")), changes.map { it.path })
        val applied = world.apply(changes)
        assertIs<UndoPlan.Ready>(world.undo(applied))
        assertFalse(world.value(pageId, byName("address").name("city"))!!.deleted)
        world.apply(planRenameAdHocProperty(pageId, "address", "home"))
        assertEquals(text("Berlin"), world.value(pageId, byName("home").name("city"))!!.value)
    }

    @Test
    fun valueConflictRule() = runTest {
        val world = PropertyWorld()
        val pageId = world.page()
        val row = PropertyValueRow(pageId, byName("note"), text("theirs"), version = 5, deviceId = otherDevice)
        val set = Change.ValueSet(pageId, byName("note"), text("ours"), baseVersion = 4)
        assertTrue(detectValueConflict(row, set, device))
        assertFalse(detectValueConflict(row, set, otherDevice), "a device's own successive edits")
        assertFalse(detectValueConflict(row, set.copy(baseVersion = 5), device), "informed")
        assertFalse(detectValueConflict(row.copy(value = text("")), set, device), "nothing to lose")
        assertFalse(detectValueConflict(row.copy(value = PropertyValue.Number("1")), set, device), "only text is copied")
        assertFalse(detectValueConflict(row.copy(bulkMark = "x#0"), set, device), "a bulk-written value is not someone's text")
        assertFalse(detectValueConflict(row, set.copy(value = text("theirs")), device), "same value")

        world.set(pageId, byName("⚠ Conflict copy from Anna: note"), text("older copy"))
        val taken = HashSet<String>()
        val first = valueConflictCopyChange(world.state, row, "Anna", taken)
        val second = valueConflictCopyChange(world.state, row, "Anna", taken)
        assertEquals(byName("⚠ Conflict copy from Anna: note (2)"), first.path)
        assertEquals(byName("⚠ Conflict copy from Anna: note (3)"), second.path)
        assertEquals(text("theirs"), first.value)
        // No name known: the unnamed form of before.
        assertEquals(byName("⚠ Conflict copy: note"), valueConflictCopyChange(world.state, row, null, HashSet()).path)
    }

    @Test
    fun pathsAndValuesHaveStableEncodings() {
        val path = ValuePath.of(PathSegment.Name("a:b/c"), PathSegment.Name("città"))
        assertEquals(path, ValuePath.fromStorageKey(path.storageKey))
        assertEquals("""["n:a:b/c","n:città"]""", HikiJson.client.encodeToString(ValuePath.serializer(), path))
        assertFailsWith<SerializationException> { HikiJson.server.decodeFromString(ValuePath.serializer(), """["x:oops"]""") }
        assertTrue(path.parent!!.isPrefixOf(path))
        assertFalse(path.isPrefixOf(path.parent!!))
        val row = PropertyValueRow(PageId(uuid(0x77)), path, PropertyValue.Checkbox(true))
        assertEquals(row, HikiJson.server.decodeFromString(PropertyValueRow.serializer(), HikiJson.server.encodeToString(PropertyValueRow.serializer(), row)))
        assertEquals("""{"kind":"checkbox","checked":true}""", HikiJson.client.encodeToString(PropertyValue.serializer(), PropertyValue.Checkbox(true)))
        assertTrue(isDateText("2024-02-29"))
        assertFalse(isDateText("2023-02-29"))
        assertTrue(isNumberText("-0.5e10"))
        assertFalse(isNumberText("1e"))
        assertTrue(isCanonicalDateTime("2026-11-14T10:00:00Z"))
        assertFalse(isCanonicalDateTime("2026-11-14T10:00Z"))
    }
}
