package io.hiki.core.properties

import io.hiki.core.model.PageId
import io.hiki.core.model.PagePreviewOverride
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.ApplyResult
import io.hiki.core.operations.Change
import io.hiki.core.operations.RejectionReason
import io.hiki.core.operations.UndoPlan
import io.hiki.core.operations.applyOperation
import io.hiki.core.operations.ApplyContext
import io.hiki.core.operations.logicalState
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Groups are containers (VISION.md §3 "Groups are containers (2026-11-15)", docs/properties.md §1.9): a group is never
 * missing or empty, only its subproperties are; converting a property to Group; the "subproperty under a property that
 * is no longer a Group" sync conflict.
 */
class GroupsAreContainersTest {
    /** Book with `ka: group` (no default) holding `num: Text` (required). */
    private class Book(val typeId: TypeId, val ka: PropertyId, val num: PropertyId) {
        val kaPath: ValuePath get() = byId(ka)
        val numPath: ValuePath get() = byId(ka).property(num)
    }

    private suspend fun PropertyWorld.book(): Book {
        val typeId = type("Book")
        val ka = property(typeId, "ka", ValueType.Group)
        val num = child(ka, "num")
        return Book(typeId, ka, num)
    }

    private fun PropertyWorld.issues(pageId: PageId, typeId: TypeId): List<CompletenessIssue> =
        pageProperties(pageId).completeness.getValue(typeId).issues

    private suspend fun PropertyWorld.assertUndoRestores(changes: List<Change>) {
        applyCheckingUndo(changes) {}
    }

    /** Applies [changes], runs [checks] on the result, then undoes them and checks that everything is restored. */
    private suspend fun PropertyWorld.applyCheckingUndo(changes: List<Change>, checks: suspend () -> Unit) {
        val before = state.snapshot()
        val applied = apply(changes)
        checks()
        assertIs<UndoPlan.Ready>(undo(applied), "undo of $changes")
        assertEquals(logicalState(before, before), logicalState(state.snapshot(), before))
    }

    // ---- A group is never missing ----

    @Test
    fun aGroupIsNeverMissingAndShowsAsAnExistingContainer() = runTest {
        val world = PropertyWorld()
        val typeId = world.type("Book")
        val ka = world.property(typeId, "ka", ValueType.Group)
        val inner = world.child(ka, "inner", ValueType.Group)
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, typeId))
        assertNull(world.value(pageId, byId(ka)), "no row is stored")
        assertTrue(world.issues(pageId, typeId).isEmpty(), "a group without required subproperties is complete")

        val properties = world.pageProperties(pageId)
        val entry = properties.entries.single()
        assertTrue(entry.virtualGroup)
        assertEquals(PropertyValue.Group, entry.row!!.value)
        val innerEntry = entry.children.single()
        assertEquals(byId(ka).property(inner), innerEntry.path)
        assertTrue(innerEntry.virtualGroup, "nested groups too")
        assertTrue(properties.strays.isEmpty())

        // Deleted or a legacy explicit empty: still the group.
        world.set(pageId, byId(ka), PropertyValue.Group)
        assertFalse(world.pageProperties(pageId).entries.single().virtualGroup)
        world.apply(Change.ValueDelete(pageId, byId(ka)))
        assertTrue(world.pageProperties(pageId).entries.single().virtualGroup)
        assertTrue(world.issues(pageId, typeId).isEmpty())
    }

    @Test
    fun requiredChildrenOfAnAbsentGroupAreMissingAndPreviewedAsMissing() = runTest {
        val world = PropertyWorld()
        val book = world.book()
        world.apply(Change.PropertySetPreview(book.num, true), Change.PropertySetPreviewName(book.num, "KA number"))
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, book.typeId))
        assertEquals(listOf(CompletenessIssue.Missing(book.numPath, book.num)), world.issues(pageId, book.typeId))
        assertEquals(listOf(false), findInstances(world.state, book.typeId).map { it.complete })

        val entry = world.pageProperties(pageId).entries.single()
        assertEquals(listOf(book.numPath), entry.children.map { it.path })
        assertNull(entry.children.single().row, "num has no value")

        val preview = resolvePreview(world.pageProperties(pageId), emptyList<PagePreviewOverride>(), world.registry())
        val item = preview.typeLines.single().items.single()
        assertEquals("KA number", item.label)
        assertEquals(PreviewValue.Missing, item.value, "“KA number missing”, whether or not ka's row is stored")

        // A child value written next to a header that is not stored is the group's field, not a stray.
        world.apply(planSetValue(pageId, book.numPath, text("A-1"), world.state.allValues))
        assertEquals(PropertyValue.Group, world.value(pageId, book.kaPath)!!.value, "planSetValue writes the header")
        assertTrue(world.issues(pageId, book.typeId).isEmpty())
        world.apply(Change.ValueDelete(pageId, book.kaPath))
        val properties = world.pageProperties(pageId)
        assertTrue(properties.strays.isEmpty(), "under a deleted header: still the group's field")
        assertEquals(text("A-1"), properties.entries.single().children.single().row!!.value)
        assertTrue(world.issues(pageId, book.typeId).isEmpty())
    }

    @Test
    fun aGroupHoldingAnotherKindIsOneMismatch() = runTest {
        val world = PropertyWorld()
        val book = world.book()
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, book.typeId), Change.ValueSet(pageId, book.kaPath, text("old")))
        val issue = assertIs<CompletenessIssue.KindMismatch>(world.issues(pageId, book.typeId).single())
        assertEquals(book.kaPath, issue.path)
        assertFalse(world.pageProperties(pageId).entries.single().virtualGroup, "kept aside, not a group")
    }

    @Test
    fun subpropertyDefaultsFillInWithoutAGroupDefault() = runTest {
        val world = PropertyWorld()
        val typeId = world.type("Book")
        val ka = world.property(typeId, "ka", ValueType.Group)
        val num = world.child(ka, "num", defaultValue = text("0"))
        val empty = world.property(typeId, "empty", ValueType.Group)
        world.child(empty, "x")
        val pageId = world.page()
        world.apply(planAddType(pageId, typeId, world.registry(), emptyList()))
        assertEquals(PropertyValue.Group, world.value(pageId, byId(ka))!!.value, "the header comes with the child's default")
        assertEquals(text("0"), world.value(pageId, byId(ka).property(num))!!.value)
        assertNull(world.value(pageId, byId(empty)), "no default below: nothing stored, the group is there anyway")

        val newPage = world.fixtures.pageId()
        world.apply(planNewPageOfTypes(Change.PageCreate(newPage, null, world.position(), "New"), listOf(typeId), world.registry()))
        assertEquals(text("0"), world.value(newPage, byId(ka).property(num))!!.value)
    }

    // ---- "May be empty" and explicit empties ----

    @Test
    fun mayBeEmptyIsRejectedOnAGroupAndIgnoredWhereItCannotBeRejected() = runTest {
        val world = PropertyWorld()
        val typeId = world.type("Book")
        val title = world.property(typeId, "title")
        val parent = world.property(typeId, "parent", ValueType.Group)
        val create = Change.PropertyCreate(world.propertyId(), typeId, "ka", ValueType.Group, mayBeEmpty = true, position = world.position())
        assertEquals(RejectionReason.Malformed, world.rejection(create).reason)
        assertEquals(RejectionReason.Malformed, world.rejection(create.copy(mayBeEmpty = false, defaultValue = PropertyValue.Empty)).reason)
        val createChild = Change.PropertyCreateChild(world.propertyId(), parent, "ka", ValueType.Group, mayBeEmpty = true, position = world.position())
        assertEquals(RejectionReason.Malformed, world.rejection(createChild).reason)
        assertEquals(RejectionReason.Malformed, world.rejection(createChild.copy(mayBeEmpty = false, defaultValue = PropertyValue.Empty)).reason)

        // The planners refuse it.
        assertFailsWith<IllegalArgumentException> { planAddProperty(create, ExistingInstances.LeaveIncomplete) }
        assertFailsWith<IllegalArgumentException> { planAddProperty(create.copy(mayBeEmpty = false), ExistingInstances.LeaveEmpty) }
        assertFailsWith<IllegalArgumentException> {
            planAddSubproperty(createChild.copy(mayBeEmpty = false), ExistingInstances.SetValue(PropertyValue.Empty))
        }

        // Set on a Group (a race, or a retype to Group of a "may be empty" property): accepted, kept, ignored.
        world.apply(Change.PropertySetMayBeEmpty(parent, true))
        assertTrue(world.state.property(parent)!!.mayBeEmpty)
        assertFalse(world.state.property(parent)!!.allowsEmpty)
        world.apply(Change.PropertySetMayBeEmpty(title, true), Change.PropertySetValueType(title, ValueType.Group))
        assertFalse(world.state.property(title)!!.allowsEmpty)
        world.apply(Change.PropertySetValueType(title, ValueType.Text))
        assertTrue(world.state.property(title)!!.allowsEmpty, "back to Text: the flag counts again")

        // The duplicate of a type does not copy the ignored flag (its creation would be rejected).
        val copy = planDuplicateType(world.registry(), typeId, "Copy", null, world.typeId(), world::propertyId)!!
        world.apply(copy.changes)
        val copiedParent = world.registry().liveProperties(copy.typeId).single { it.name == "parent" }
        assertFalse(copiedParent.mayBeEmpty)
    }

    @Test
    fun anExplicitEmptyWrittenToAGroupIsStoredAsTheGroupWithUndo() = runTest {
        val world = PropertyWorld()
        val book = world.book()
        val shared = world.property(book.typeId, "box", ValueType.Group, shareable = true)
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, book.typeId))
        // Where no header is stored, the empty writes the group header; undo removes it again.
        world.applyCheckingUndo(listOf(Change.ValueSet(pageId, book.kaPath, PropertyValue.Empty))) {
            assertEquals(PropertyValue.Group, world.value(pageId, book.kaPath)!!.value)
        }
        world.apply(planSetValue(pageId, book.numPath, text("A-1"), world.state.allValues))

        // A typed group: the empty is the group, its contents untouched (nothing changes, nothing to undo).
        assertTrue(world.set(pageId, book.kaPath, PropertyValue.Empty).inverse.isEmpty())
        assertEquals(PropertyValue.Group, world.value(pageId, book.kaPath)!!.value)
        assertEquals(text("A-1"), world.value(pageId, book.numPath)!!.value)

        // A shared group key, and an own group (declared or holding a group).
        val boxPath = byShared("box", ValueType.Group)
        assertNotNull(world.state.property(shared))
        world.set(pageId, boxPath, PropertyValue.Empty)
        assertEquals(PropertyValue.Group, world.value(pageId, boxPath)!!.value)
        world.apply(planAddOwnProperty(pageId, "address", ValueType.Group, world.state.allValues))
        world.set(pageId, byName("address").name("city"), text("Berlin"))
        world.set(pageId, byName("address"), PropertyValue.Empty)
        assertEquals(PropertyValue.Group, world.value(pageId, byName("address"))!!.value)
        assertEquals(text("Berlin"), world.value(pageId, byName("address").name("city"))!!.value)

        // Elsewhere an empty stays an empty (an own text, an undeclared own property).
        world.set(pageId, byName("note"), PropertyValue.Empty)
        assertEquals(PropertyValue.Empty, world.value(pageId, byName("note"))!!.value)

        // Removing an own group removes it with its fields (the existing planner).
        world.apply(deleteSubtreeChanges(pageId, byName("address"), world.state.allValues))
        assertTrue(world.pageProperties(pageId).entries.none { it.name == "address" })
        assertTrue(world.pageProperties(pageId).strays.isEmpty())
    }

    @Test
    fun anOldClientsLeaveUnsetOfAGroupFillsTheGroups() = runTest {
        val world = PropertyWorld()
        val book = world.book()
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, book.typeId))
        world.apply(Change.PropertyFillMissing(book.ka, PropertyValue.Empty))
        assertEquals(PropertyValue.Group, world.value(pageId, book.kaPath)!!.value)
    }

    // ---- Converting a property to Group ----

    private class Converted(val typeId: TypeId, val ka: PropertyId, val withText: PageId, val withList: PageId, val withNothing: PageId)

    /** `ka: Text` (previewed, may be empty) on three pages: a text, a list kept from an earlier retype, nothing. */
    private suspend fun PropertyWorld.textKa(): Converted {
        val typeId = type("Book")
        val ka = property(typeId, "ka", ValueType.Text, mayBeEmpty = true)
        apply(Change.PropertySetPreview(ka, true))
        val withText = page("text")
        val withList = page("list")
        val withNothing = page("nothing")
        for (pageId in listOf(withText, withList, withNothing)) apply(Change.PageAddType(pageId, typeId))
        set(withText, byId(ka), text("A-1"))
        set(withList, byId(ka), PropertyValue.ListValue)
        set(withList, byId(ka).element(elementId()), text("x"), position())
        return Converted(typeId, ka, withText, withList, withNothing)
    }

    @Test
    fun theDryRunListsTheValuesForEveryOption() = runTest {
        val world = PropertyWorld()
        val converted = world.textKa()
        val plan = planRetype(world.state, converted.ka, ValueType.Group)
        val toGroup = assertNotNull(plan.toGroup)
        assertEquals(setOf(converted.withText, converted.withList), toGroup.pages)
        assertEquals(listOf(text("A-1")), toGroup.values.filter { it.pageId == converted.withText }.map { it.oldValue })
        assertTrue(toGroup.values.all { it.canMove && !it.shared && it.groupPath == byId(converted.ka) })
        assertNull(planRetype(world.state, converted.ka, ValueType.Number).toGroup, "only for a retype to Group")
    }

    @Test
    fun movingIntoASubpropertyIsOneOperationAndUndoRestoresEverything() = runTest {
        val world = PropertyWorld()
        val converted = world.textKa()
        val childId = world.propertyId()
        val plan = planRetype(world.state, converted.ka, ValueType.Group, ToGroupValues.MoveIntoSubproperty(childId, "num"))
        assertEquals(
            listOf(
                Change.PropertySetValueType.KIND, Change.PropertyCreateChild.KIND, Change.PropertySetPreview.KIND,
                Change.PropertySetNestedInto.KIND, Change.PropertyNestValues.KIND,
            ),
            plan.changes.map { it.kind },
        )
        world.applyCheckingUndo(plan.changes) {
            val child = world.state.property(childId)!!
            assertEquals(converted.ka, child.parentId)
            assertEquals(ValueType.Text, child.valueType, "the old value type")
            assertTrue(child.mayBeEmpty && child.preview, "takes over may be empty and the preview")
            val numPath = byId(converted.ka).property(childId)
            assertEquals(PropertyValue.Group, world.value(converted.withText, byId(converted.ka))!!.value)
            assertEquals(text("A-1"), world.value(converted.withText, numPath)!!.value)
            assertEquals(PropertyValue.ListValue, world.value(converted.withList, numPath)!!.value, "a list moves with its elements")
            val elements = world.state.allValues.filter { !it.deleted && numPath.isPrefixOf(it.path) && it.path != numPath }
            assertEquals(listOf(text("x")), elements.map { it.value })
            assertTrue(world.issues(converted.withText, converted.typeId).isEmpty())
            // ka.num is Text: the kept list is a mismatch of the subproperty now, its old content is there.
            assertIs<CompletenessIssue.KindMismatch>(world.issues(converted.withList, converted.typeId).single())
            assertEquals(listOf(CompletenessIssue.Missing(numPath, childId)), world.issues(converted.withNothing, converted.typeId))
        }
        assertEquals(text("A-1"), world.value(converted.withText, byId(converted.ka))!!.value, "undone")
    }

    @Test
    fun keepingAsideLeavesTheValuesAndDeletingDeletesThem() = runTest {
        val world = PropertyWorld()
        val converted = world.textKa()
        val keep = planRetype(world.state, converted.ka, ValueType.Group, ToGroupValues.KeepAside)
        assertEquals(listOf(Change.PropertySetValueType.KIND, Change.PropertyConvertValues.KIND), keep.changes.map { it.kind })
        world.assertUndoRestores(keep.changes)
        val delete = planRetype(world.state, converted.ka, ValueType.Group, ToGroupValues.Delete)
        assertEquals(listOf(Change.PropertySetValueType.KIND, Change.PropertyNestValues.KIND), delete.changes.map { it.kind })
        world.assertUndoRestores(delete.changes)

        world.apply(keep.changes)
        assertEquals(text("A-1"), world.value(converted.withText, byId(converted.ka))!!.value, "kept aside, unconverted")
        assertIs<CompletenessIssue.KindMismatch>(world.issues(converted.withText, converted.typeId).single())
        world.apply(Change.PropertySetValueType(converted.ka, ValueType.Text))

        world.apply(planRetype(world.state, converted.ka, ValueType.Group, ToGroupValues.Delete).changes)
        assertTrue(world.value(converted.withText, byId(converted.ka))!!.deleted)
        assertTrue(world.state.allValues.filter { it.pageId == converted.withList }.all { it.deleted })
        for (pageId in listOf(converted.withText, converted.withList, converted.withNothing)) {
            assertTrue(world.issues(pageId, converted.typeId).isEmpty(), "an empty group, nothing required in it")
        }
    }

    @Test
    fun aGroupKeptFromAnEarlierRetypeIsTheGroupAgain() = runTest {
        val world = PropertyWorld()
        val book = world.book()
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, book.typeId))
        world.apply(planSetValue(pageId, book.numPath, text("A-1"), world.state.allValues))
        world.apply(planRetype(world.state, book.ka, ValueType.Text).changes)
        val otherPage = world.page()
        world.apply(Change.PageAddType(otherPage, book.typeId), Change.ValueSet(otherPage, book.kaPath, text("B-2")))

        val childId = world.propertyId()
        val plan = planRetype(world.state, book.ka, ValueType.Group, ToGroupValues.MoveIntoSubproperty(childId, "code"))
        assertEquals(listOf(otherPage), plan.toGroup!!.values.map { it.pageId }, "the group value is not asked about")
        assertEquals(listOf(book.num), plan.revivedSubproperties.map { it.id })
        world.apply(plan.changes)
        assertEquals(text("A-1"), world.value(pageId, book.numPath)!!.value)
        assertNull(world.value(pageId, book.kaPath.property(childId)))
        assertEquals(text("B-2"), world.value(otherPage, book.kaPath.property(childId))!!.value)
        assertEquals(listOf(childId, book.num), world.registry().liveChildren(book.ka).map { it.id }, "the new subproperty comes first")
    }

    @Test
    fun aSharedValueIsCopiedIntoTheSubpropertyAndKeptForTheOtherProperty() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val task = world.type("Task")
        val bookKa = world.property(book, "ka", ValueType.Text, shareable = true)
        world.property(task, "ka", ValueType.Text, shareable = true)
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, book), Change.PageAddType(pageId, task))
        world.set(pageId, byShared("ka", ValueType.Text), text("shared"))

        val childId = world.propertyId()
        val plan = planRetype(world.state, bookKa, ValueType.Group, ToGroupValues.MoveIntoSubproperty(childId, "num"))
        assertTrue(plan.toGroup!!.values.single().shared)
        world.applyCheckingUndo(plan.changes) {
            val groupPath = byShared("ka", ValueType.Group)
            assertEquals(PropertyValue.Group, world.value(pageId, groupPath)!!.value)
            assertEquals(text("shared"), world.value(pageId, groupPath.property(childId))!!.value)
            assertEquals(text("shared"), world.value(pageId, byShared("ka", ValueType.Text))!!.value, "Task keeps its value")
        }

        // Delete leaves a shared value to the other property.
        val world2 = PropertyWorld()
        val book2 = world2.type("Book")
        val task2 = world2.type("Task")
        val ka2 = world2.property(book2, "ka", ValueType.Text, shareable = true)
        world2.property(task2, "ka", ValueType.Text, shareable = true)
        val page2 = world2.page()
        world2.apply(Change.PageAddType(page2, book2), Change.PageAddType(page2, task2))
        world2.set(page2, byShared("ka", ValueType.Text), text("shared"))
        world2.apply(planRetype(world2.state, ka2, ValueType.Group, ToGroupValues.Delete).changes)
        assertEquals(text("shared"), world2.value(page2, byShared("ka", ValueType.Text))!!.value)
    }

    @Test
    fun valuesWrittenBeforeTheConversionInServerOrderMoveToo() = runTest {
        val world = PropertyWorld()
        val converted = world.textKa()
        val childId = world.propertyId()
        // Planned on a state without the third page's value; another device's value lands before it applies.
        val plan = planRetype(world.state, converted.ka, ValueType.Group, ToGroupValues.MoveIntoSubproperty(childId, "num"))
        world.set(converted.withNothing, byId(converted.ka), text("late"))
        world.apply(plan.changes)
        assertEquals(text("late"), world.value(converted.withNothing, byId(converted.ka).property(childId))!!.value)

        // Written after it (an offline old-kind edit): it goes into the subproperty too (LateWritesTest).
        world.set(converted.withText, byId(converted.ka), text("edited offline"))
        assertTrue(world.issues(converted.withText, converted.typeId).isEmpty())
        assertEquals(PropertyValue.Group, world.value(converted.withText, byId(converted.ka))!!.value)
        assertEquals(text("edited offline"), world.value(converted.withText, byId(converted.ka).property(childId))!!.value)
    }

    @Test
    fun nestValuesIsANoOpUnlessThePropertyIsAGroupAndChecksTheChild() = runTest {
        val world = PropertyWorld()
        val converted = world.textKa()
        val other = world.type("Other")
        val otherGroup = world.property(other, "g", ValueType.Group)
        val stranger = world.child(otherGroup, "s")
        val applied = world.apply(Change.PropertyNestValues(converted.ka, ValueType.Text, childId = null))
        assertTrue(applied.rowWrites.isEmpty(), "ka is still Text")
        assertEquals(RejectionReason.Malformed, world.rejection(Change.PropertyNestValues(converted.ka, ValueType.Text, stranger)).reason)
    }

    // ---- The sync conflict: a subproperty under a property changed away from Group ----

    @Test
    fun theRejectionIsClassifiedAndMakeItAGroupAgainRestoresTheSubproperty() = runTest {
        val world = PropertyWorld()
        val typeId = world.type("Book")
        val ka = world.property(typeId, "ka", ValueType.Group)
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, typeId))
        // This device adds ka.num offline; another device changed ka to Text, and a page got a Text value meanwhile.
        val numId = world.propertyId()
        val create = Change.PropertyCreateChild(numId, ka, "num", ValueType.Text, position = world.position())
        val operation = world.fixtures.operation(planAddSubproperty(create, ExistingInstances.SetValue(text("?"))))
        world.apply(planRetype(world.state, ka, ValueType.Text).changes)
        world.set(pageId, byId(ka), text("K-9"))
        val rejected = assertIs<ApplyResult.Rejected>(applyOperation(world.state, operation, ApplyContext.Local))
        assertEquals(PARENT_NOT_GROUP_DETAIL, rejected.detail)

        val cause = assertIs<RejectionCause.RejectedSubproperty>(classifyRejection(operation, rejected.reason, rejected.detail, world.registry()))
        assertEquals(ka, cause.parentId)
        assertEquals("ka", cause.parentName)
        assertEquals(ValueType.Text, cause.parentValueType)
        assertEquals(create, cause.childCreate)
        assertFalse(cause.parentIsGroupAgain)
        assertNull(classifyRejection(operation, RejectionReason.NotFound, rejected.detail, world.registry()))
        assertNull(classifyRejection(operation, RejectionReason.Malformed, "name is blank", world.registry()))

        // Make “ka” a Group again, moving the value the page got meanwhile into “code”: one operation, undoable.
        val codeId = world.propertyId()
        val regroup = planRegroup(world.state, cause, ToGroupValues.MoveIntoSubproperty(codeId, "code"))
        world.applyCheckingUndo(regroup) {
            assertEquals(ValueType.Group, world.state.property(ka)!!.valueType)
            assertEquals(listOf(codeId, numId), world.registry().liveChildren(ka).map { it.id })
            assertEquals(text("K-9"), world.value(pageId, byId(ka).property(codeId))!!.value)
            assertEquals(text("?"), world.value(pageId, byId(ka).property(numId))!!.value, "the rejected operation's fill applies too")
        }
        assertEquals(text("K-9"), world.value(pageId, byId(ka))!!.value, "undone")

        // If someone made it a Group again meanwhile, resubmitting is enough.
        world.apply(Change.PropertySetValueType(ka, ValueType.Group))
        val again = assertIs<RejectionCause.RejectedSubproperty>(classifyRejection(operation, rejected.reason, rejected.detail, world.registry()))
        assertTrue(again.parentIsGroupAgain)
        assertEquals(operation.changes, planRegroup(world.state, again))
    }
}
