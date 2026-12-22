package io.hiki.core.properties

import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.operations.RejectionReason
import io.hiki.core.operations.UndoPlan
import io.hiki.core.operations.alreadyInPlaceMirror
import io.hiki.core.operations.logicalState
import io.hiki.core.operations.planUndo
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Subproperties of Group properties defined on the type, and preview names (docs/properties.md §1.8, VISION.md §3
 * "Subproperties in the type editor, preview names (2026-11-15)").
 */
class SubpropertiesTest {
    private suspend fun PropertyWorld.assertUndoRestores(vararg changes: Change) {
        val before = state.snapshot()
        val applied = apply(*changes)
        assertIs<UndoPlan.Ready>(undo(applied), "undo of ${changes.toList()}")
        assertEquals(logicalState(before, before), logicalState(state.snapshot(), before))
    }

    /** Book with `ka: group` (default: an empty group) holding `num: Text` (required) and `note` (may be empty). */
    private class Book(val world: PropertyWorld, val typeId: TypeId, val ka: PropertyId, val num: PropertyId, val note: PropertyId) {
        val kaPath: ValuePath get() = byId(ka)
        val numPath: ValuePath get() = byId(ka).property(num)
        val notePath: ValuePath get() = byId(ka).property(note)
    }

    private suspend fun PropertyWorld.book(numDefault: PropertyValue? = null): Book {
        val typeId = type("Book")
        val ka = property(typeId, "ka", ValueType.Group, defaultValue = PropertyValue.Group)
        val num = child(ka, "num", defaultValue = numDefault)
        val note = child(ka, "note", mayBeEmpty = true)
        return Book(this, typeId, ka, num, note)
    }

    private fun PropertyWorld.issues(pageId: PageId, typeId: TypeId): List<CompletenessIssue> =
        pageProperties(pageId).completeness.getValue(typeId).issues

    // ---- The two change kinds ----

    @Test
    fun aSubpropertyIsCreatedUnderAGroupPropertyWithUndo() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val ka = world.property(book, "ka", ValueType.Group)
        world.assertUndoRestores(Change.PropertyCreateChild(world.propertyId(), ka, "undone", ValueType.Text, position = world.position()))
        val num = world.propertyId()
        world.apply(Change.PropertyCreateChild(num, ka, "num", ValueType.Text, position = world.position()))
        val created = world.state.property(num)!!
        assertEquals(ka, created.parentId)
        assertEquals(book, created.typeId, "the parent's type")
        assertEquals(listOf(ka), world.registry().liveProperties(book).map { it.id }, "liveProperties stays top-level")
        assertEquals(listOf(ka, num), world.registry().liveDefinitions(book).map { it.id })
        assertEquals(listOf(ka, num), world.registry().propertyChain(num).map { it.id })
        assertEquals(ValuePath.of(PathSegment.Property(ka), PathSegment.Property(num)), world.registry().slotPathOf(num))
        assertEquals("ka.num", world.registry().dottedName(num))
    }

    @Test
    fun aSubpropertyNeedsAnExistingGroupParentWithinTheNestingLimit() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val title = world.property(book, "title")
        val ka = world.property(book, "ka", ValueType.Group)
        fun create(parent: PropertyId, name: String = "x", valueType: ValueType = ValueType.Text, id: PropertyId = world.propertyId()) =
            Change.PropertyCreateChild(id, parent, name, valueType, position = world.position())

        assertEquals(RejectionReason.Malformed, world.rejection(create(title)).reason, "the parent must be a group")
        assertEquals(RejectionReason.NotFound, world.rejection(create(world.propertyId())).reason)
        assertEquals(RejectionReason.Malformed, world.rejection(create(ka, name = "Tags ")).reason, "reserved name")
        assertEquals(RejectionReason.Malformed, world.rejection(create(ka, name = " ")).reason)
        assertEquals(RejectionReason.Cycle, world.rejection(create(ka, valueType = ValueType.TypeRef(book))).reason, "Book.ka.x: Book")
        assertEquals(RejectionReason.AlreadyExists, world.rejection(create(ka, id = title)).reason)

        // Nesting: levels 2..8 are fine (ka is level 1), level 9 is not.
        var parent = ka
        repeat(PropertyLimits.MAX_PROPERTY_NESTING - 1) { parent = world.child(parent, "level", ValueType.Group) }
        assertEquals(RejectionReason.Malformed, world.rejection(create(parent)).reason, "deeper than the limit")
        assertEquals(PropertyLimits.MAX_PROPERTY_NESTING, world.registry().liveDefinitions(book).count { it.valueType == ValueType.Group })

        // A deleted parent is accepted (the trash never rejects): the child is dormant until the parent comes back.
        world.apply(Change.PropertyDelete(ka))
        val dormant = world.child(ka, "late")
        assertTrue(!world.registry().isApplying(dormant))
        world.apply(Change.PropertyRestore(ka))
        assertTrue(world.registry().isApplying(dormant))
    }

    @Test
    fun thePreviewNameIsSetAndClearedWithUndoValidationAndTheAlreadyInPlaceMirror() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val ka = world.property(book, "ka", ValueType.Group)
        val num = world.child(ka, "num")
        world.assertUndoRestores(Change.PropertySetPreviewName(num, "KA number"))
        world.apply(Change.PropertySetPreviewName(num, "KA number"))
        assertEquals("KA number", world.registry().previewLabel(num))
        for (bad in listOf("", "  ", "a".repeat(PropertyLimits.MAX_NAME_LENGTH + 1), "KA\u0007")) {
            assertEquals(RejectionReason.Malformed, world.rejection(Change.PropertySetPreviewName(num, bad)).reason, bad)
        }
        val cleared = world.apply(Change.PropertySetPreviewName(num, null))
        assertEquals("ka.num", world.registry().previewLabel(num), "without one: the dotted name")

        // Another device puts the same value back: our undo finds it in place, and its redo restores ours.
        world.apply(Change.PropertySetPreviewName(num, "KA number"))
        val plan = assertIs<UndoPlan.Ready>(planUndo(cleared.inverse, world.state, force = true))
        assertEquals(listOf(0), plan.alreadyInPlace)
        assertEquals(Change.PropertySetPreviewName(num, null), alreadyInPlaceMirror(cleared.inverse.single())!!.change)
    }

    // ---- Completeness ----

    @Test
    fun aMissingRequiredSubpropertyMakesThePageIncomplete() = runTest {
        val world = PropertyWorld()
        val book = world.book()
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, book.typeId))
        // The group is never missing (§1.9): with no `ka` row at all, its subproperties are what is missing.
        val missingChildren = listOf(CompletenessIssue.Missing(book.numPath, book.num), CompletenessIssue.Missing(book.notePath, book.note))
        assertEquals(missingChildren, world.issues(pageId, book.typeId))

        world.set(pageId, book.kaPath, PropertyValue.Group)
        assertEquals(missingChildren, world.issues(pageId, book.typeId))

        world.set(pageId, book.numPath, text("17"))
        world.set(pageId, book.notePath, PropertyValue.Empty)
        assertTrue(world.issues(pageId, book.typeId).isEmpty())
        world.set(pageId, book.numPath, PropertyValue.Empty)
        assertEquals(listOf(CompletenessIssue.EmptyNotAllowed(book.numPath, book.num)), world.issues(pageId, book.typeId))

        // An explicit empty written to the group is stored as the group: its subproperties still count. A value of
        // another kind is one mismatch.
        world.set(pageId, book.kaPath, PropertyValue.Empty)
        assertEquals(PropertyValue.Group, world.value(pageId, book.kaPath)!!.value)
        assertEquals(listOf(CompletenessIssue.EmptyNotAllowed(book.numPath, book.num)), world.issues(pageId, book.typeId))
        world.set(pageId, book.kaPath, text("old"))
        assertEquals(1, world.issues(pageId, book.typeId).size)
        assertIs<CompletenessIssue.KindMismatch>(world.issues(pageId, book.typeId).single())
    }

    @Test
    fun nestedGroupsAndEmbeddedInstancesAreCheckedAndQueriedByType() = runTest {
        val world = PropertyWorld()
        val deadline = world.type("Deadline")
        val due = world.property(deadline, "due", ValueType.Date)
        val task = world.type("Task")
        val plan = world.property(task, "plan", ValueType.Group, defaultValue = PropertyValue.Group)
        val review = world.child(plan, "review", ValueType.TypeRef(deadline), defaultValue = PropertyValue.Instance(deadline))
        val inner = world.child(plan, "inner", ValueType.Group, defaultValue = PropertyValue.Group)
        val depth = world.child(inner, "depth", ValueType.Number, defaultValue = PropertyValue.Number("3"))
        val pageId = world.page()
        world.apply(planAddType(pageId, task, world.registry(), emptyList()))

        val reviewPath = byId(plan).property(review)
        assertEquals(PropertyValue.Instance(deadline), world.value(pageId, reviewPath)!!.value, "defaults below the group")
        assertEquals(PropertyValue.Number("3"), world.value(pageId, byId(plan).property(inner).property(depth))!!.value)
        assertEquals(listOf(CompletenessIssue.Missing(reviewPath.property(due), due)), world.issues(pageId, task))
        assertEquals(listOf(false), findInstances(world.state, deadline).map { it.complete })
        assertEquals(listOf(false), findInstances(world.state, task).map { it.complete })

        world.set(pageId, reviewPath.property(due), PropertyValue.Date("2026-12-01"))
        assertEquals(listOf(reviewPath), findInstances(world.state, deadline).filter { it.complete }.map { it.path })
        assertEquals(listOf(true), findInstances(world.state, task).map { it.complete })
    }

    // ---- Defaults and the add planners ----

    @Test
    fun addingTheTypeFillsSubpropertyDefaultsAndAddingASubpropertyFillsExistingGroups() = runTest {
        val world = PropertyWorld()
        val book = world.book(numDefault = text("0"))
        val withGroup = world.page("with")
        val withoutGroup = world.page("without")
        world.apply(planAddType(withGroup, book.typeId, world.registry(), emptyList()))
        assertEquals(PropertyValue.Group, world.value(withGroup, book.kaPath)!!.value)
        assertEquals(text("0"), world.value(withGroup, book.numPath)!!.value)
        assertNull(world.value(withGroup, book.notePath), "no default")
        world.apply(Change.PageAddType(withoutGroup, book.typeId))

        // A new subproperty: fill-missing writes into every group, also where its row is not stored (the header is
        // written first, §1.9); undo is exact.
        val isbn = world.propertyId()
        val create = Change.PropertyCreateChild(isbn, book.ka, "isbn", ValueType.Text, mayBeEmpty = true, position = world.position())
        val before = world.state.snapshot()
        assertNull(world.value(withoutGroup, book.kaPath))
        val added = world.apply(planAddSubproperty(create, ExistingInstances.SetValue(text("unknown"))))
        assertEquals(text("unknown"), world.value(withGroup, book.kaPath.property(isbn))!!.value)
        assertEquals(PropertyValue.Group, world.value(withoutGroup, book.kaPath)!!.value, "the group's header is written")
        assertEquals(text("unknown"), world.value(withoutGroup, book.kaPath.property(isbn))!!.value)
        world.undo(added)
        assertEquals(logicalState(before, before), logicalState(world.state.snapshot(), before))

        val isbn2 = world.propertyId()
        world.apply(planAddSubproperty(create.copy(propertyId = isbn2), ExistingInstances.LeaveEmpty))
        assertEquals(PropertyValue.Empty, world.value(withGroup, book.kaPath.property(isbn2))!!.value)
        assertTrue(world.registry().liveChildren(book.ka).any { it.id == isbn2 })

        // fill-missing of the group itself brings its subproperties' defaults along.
        val anotherPage = world.page()
        world.apply(Change.PageAddType(anotherPage, book.typeId), Change.PropertyFillMissing(book.ka, PropertyValue.Group))
        assertEquals(text("0"), world.value(anotherPage, book.numPath)!!.value)
    }

    @Test
    fun newPagesOfTheTypeGetSubpropertyDefaults() = runTest {
        val world = PropertyWorld()
        val book = world.book(numDefault = text("0"))
        val pageCreate = Change.PageCreate(world.fixtures.pageId(), null, world.position(), "New")
        world.apply(planNewPageOfTypes(pageCreate, listOf(book.typeId), world.registry()))
        assertEquals(text("0"), world.value(pageCreate.pageId, book.numPath)!!.value)
    }

    // ---- Remove, rename, retype, move ----

    @Test
    fun removingASubpropertyKeepsOrDeletesItsValuesInsideTheGroups() = runTest {
        val world = PropertyWorld()
        val book = world.book()
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, book.typeId))
        world.set(pageId, book.kaPath, PropertyValue.Group)
        world.set(pageId, book.numPath, text("17"))

        assertEquals(RemovePropertyPreview(listOf(pageId), 1), previewRemoveProperty(world.state, book.num))
        val kept = world.apply(planRemoveProperty(book.num, OrphanedValues.Keep))
        val group = world.pageProperties(pageId).entries.single { it.path == book.kaPath }
        val detached = group.children.single { it.path == book.numPath }
        assertTrue(detached.isAdHoc)
        assertEquals(book.num, detached.detachedFrom?.id, "kept: shown as the group's own field")
        assertEquals(listOf(CompletenessIssue.Missing(book.notePath, book.note)), world.issues(pageId, book.typeId), "num no longer required")
        world.undo(kept)

        val before = world.state.snapshot()
        val deleted = world.apply(planRemoveProperty(book.num, OrphanedValues.Delete))
        assertTrue(world.value(pageId, book.numPath)!!.deleted)
        assertEquals(PropertyValue.Group, world.value(pageId, book.kaPath)!!.value, "the group stays")
        world.undo(deleted)
        assertEquals(logicalState(before, before), logicalState(world.state.snapshot(), before))
    }

    @Test
    fun renamingAShareableSubpropertyMovesItsValuesAndPreviewOverrides() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val ka = world.property(book, "ka", ValueType.Group)
        val num = world.child(ka, "num", shareable = true)
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, book))
        val oldPath = byId(ka).child(PathSegment.Shared("num", "text"))
        val newPath = byId(ka).child(PathSegment.Shared("number", "text"))
        world.set(pageId, byId(ka), PropertyValue.Group)
        world.set(pageId, oldPath, text("17"))
        world.apply(Change.PageSetPreview(pageId, oldPath, show = true))
        val before = world.state.snapshot()

        val renamed = world.apply(planRenameProperty(num, "number"))
        assertEquals(text("17"), world.value(pageId, newPath)!!.value)
        assertTrue(world.value(pageId, oldPath)!!.deleted)
        assertEquals(true, world.state.previewOverride(pageId, newPath)?.show, "a nested preview choice follows")
        assertNull(world.state.previewOverride(pageId, oldPath)?.show)
        assertTrue(world.issues(pageId, book).isEmpty())
        world.undo(renamed)
        assertEquals(logicalState(before, before), logicalState(world.state.snapshot(), before))
        assertEquals(true, world.state.previewOverride(pageId, oldPath)?.show)

        // A non-shareable subproperty is keyed by id: a plain rename.
        val plain = world.child(ka, "plain")
        world.apply(planRenameProperty(plain, "renamed"))
        assertEquals("ka.renamed", world.registry().dottedName(plain))
    }

    @Test
    fun theRetypeDryRunWorksForSubproperties() = runTest {
        val world = PropertyWorld()
        val book = world.book()
        val pages = List(2) { world.page("Book $it") }
        for (pageId in pages) {
            world.apply(Change.PageAddType(pageId, book.typeId))
            world.set(pageId, book.kaPath, PropertyValue.Group)
        }
        world.set(pages[0], book.numPath, text("17"))
        world.set(pages[1], book.numPath, text("seventeen"))

        val retype = planRetype(world.state, book.num, ValueType.Number)
        assertEquals(listOf(book.numPath), retype.preview.converts.map { it.path })
        assertEquals(listOf(pages[1]), retype.preview.fails.map { it.pageId })
        assertTrue(retype.dormantSubproperties.isEmpty())
        world.apply(retype.changes)
        assertEquals(PropertyValue.Number("17"), world.value(pages[0], book.numPath)!!.value, "the dry run is what happens")
        assertEquals(text("seventeen"), world.value(pages[1], book.numPath)!!.value)
    }

    @Test
    fun retypingTheGroupAwayMakesItsSubpropertiesDormantAndRetypingBackRevivesThem() = runTest {
        val world = PropertyWorld()
        val book = world.book()
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, book.typeId))
        world.set(pageId, book.kaPath, PropertyValue.Group)
        world.set(pageId, book.numPath, text("17"))

        val away = planRetype(world.state, book.ka, ValueType.Text)
        assertEquals(listOf(book.num, book.note), away.dormantSubproperties.map { it.id })
        assertEquals(listOf(book.kaPath), away.preview.fails.map { it.path }, "a group doesn't convert: shown in the dry run")
        val applied = world.apply(away.changes)
        assertEquals(listOf(book.ka), world.registry().liveDefinitions(book.typeId).map { it.id })
        assertEquals(text("17"), world.value(pageId, book.numPath)!!.value, "values stay inside the kept group")
        val issues = world.issues(pageId, book.typeId)
        assertIs<CompletenessIssue.KindMismatch>(issues.single(), "only the group's mismatch; the subproperties are not required")
        assertTrue(world.state.property(book.num)!!.deleted.not(), "definitions are kept")

        val back = planRetype(world.state, book.ka, ValueType.Group)
        assertEquals(listOf(book.num, book.note), back.revivedSubproperties.map { it.id })
        world.apply(back.changes)
        assertEquals(listOf(CompletenessIssue.Missing(book.notePath, book.note)), world.issues(pageId, book.typeId))
        assertIs<UndoPlan.Conflicted>(planUndo(applied.inverse, world.state, force = false), "the type was changed since")
    }

    @Test
    fun subpropertiesAreReorderedWithinTheirParent() = runTest {
        val world = PropertyWorld()
        val book = world.book()
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, book.typeId))
        world.set(pageId, book.kaPath, PropertyValue.Group)
        val first = world.state.property(book.num)!!.position
        val moved = world.apply(Change.PropertyMove(book.note, io.hiki.core.ordering.FractionalIndex.between(null, first)))
        assertEquals(listOf(book.note, book.num), world.registry().liveChildren(book.ka).map { it.id })
        assertEquals(listOf(book.ka, book.note, book.num), world.registry().liveDefinitions(book.typeId).map { it.id })
        val group = world.pageProperties(pageId).entries.single()
        assertEquals(listOf(book.notePath, book.numPath), group.children.map { it.path })
        world.undo(moved)
        assertEquals(listOf(book.num, book.note), world.registry().liveChildren(book.ka).map { it.id })
    }

    @Test
    fun deletingAGroupPropertyTakesItsSubpropertiesAlong() = runTest {
        val world = PropertyWorld()
        val book = world.book()
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, book.typeId))
        world.set(pageId, book.kaPath, PropertyValue.Group)
        world.set(pageId, book.numPath, text("17"))

        val preview = previewRemoveProperty(world.state, book.ka)
        assertEquals(listOf(book.num, book.note), preview.subproperties.map { it.id })
        assertEquals(1, preview.valueCount, "the group is one value")
        val before = world.state.snapshot()
        val removed = world.apply(planRemoveProperty(book.ka, OrphanedValues.Delete))
        assertTrue(world.value(pageId, book.numPath)!!.deleted, "subproperty values go with the group")
        assertTrue(world.registry().liveDefinitions(book.typeId).isEmpty())
        assertTrue(!world.registry().isApplying(book.num))
        assertTrue(world.pageProperties(pageId).isComplete)
        world.undo(removed)
        assertEquals(logicalState(before, before), logicalState(world.state.snapshot(), before))
        assertTrue(world.registry().isApplying(book.num), "undo brings the subproperties back with their parent")
    }

    // ---- Resolved page properties, sharing ----

    @Test
    fun aTypedGroupShowsItsDefinedSubpropertiesPlusExtraFields() = runTest {
        val world = PropertyWorld()
        val book = world.book()
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, book.typeId))
        world.set(pageId, book.kaPath, PropertyValue.Group)
        world.set(pageId, book.numPath, text("17"))
        world.set(pageId, book.kaPath.name("extra"), text("ad hoc"))
        world.set(pageId, byName("address"), PropertyValue.Group)
        world.set(pageId, byName("address").name("city"), text("Berlin"))

        val entries = world.pageProperties(pageId).entries
        val ka = entries.single { it.path == book.kaPath }
        assertEquals(listOf(book.numPath, book.notePath, book.kaPath.name("extra")), ka.children.map { it.path })
        assertEquals(listOf(listOf(book.num), listOf(book.note), emptyList()), ka.children.map { entry -> entry.declaredBy.map { it.id } })
        assertNull(ka.children[1].row, "a defined subproperty without a value: row null")
        assertEquals(text("ad hoc"), ka.children[2].row!!.value)
        val address = entries.single { it.path == byName("address") }
        assertEquals(listOf("city"), address.children.map { it.name }, "own groups list their fields too")
    }

    @Test
    fun shareableGroupsOfTwoTypesMergeTheirSubproperties() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val task = world.type("Task")
        val bookKa = world.property(book, "ka", ValueType.Group, shareable = true)
        val taskKa = world.property(task, "ka", ValueType.Group, shareable = true)
        val bookNum = world.child(bookKa, "num", shareable = true)
        val taskNum = world.child(taskKa, "num", shareable = true)
        val taskOwn = world.child(taskKa, "num") // not shareable: its own value
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, book), Change.PageAddType(pageId, task))
        val kaPath = byShared("ka", ValueType.Group)
        world.set(pageId, kaPath, PropertyValue.Group)
        world.set(pageId, kaPath.child(PathSegment.Shared("num", "text")), text("17"))

        val ka = world.pageProperties(pageId).entries.single()
        assertEquals(listOf(bookKa, taskKa), ka.declaredBy.map { it.id })
        val merged = ka.children.first()
        assertEquals(setOf(bookNum, taskNum), merged.declaredBy.map { it.id }.toSet(), "one value for both")
        assertEquals(listOf(task), ka.children.single { it.declaredBy.any { declared -> declared.id == taskOwn } }.chips, "same name, kept apart")
        assertTrue(world.issues(pageId, book).isEmpty())
        assertEquals(1, world.issues(pageId, task).size, "Task's own num is missing")

        // Removing Book's num with Delete keeps the value Task still reads.
        world.apply(planRemoveProperty(bookNum, OrphanedValues.Delete))
        assertEquals(text("17"), world.value(pageId, kaPath.child(PathSegment.Shared("num", "text")))!!.value)
    }

    // ---- Duplicate, type deletion ----

    @Test
    fun duplicatingATypeCopiesItsSubpropertiesWithTheirSettings() = runTest {
        val world = PropertyWorld()
        val book = world.book(numDefault = text("0"))
        world.apply(Change.PropertySetPreview(book.num, true), Change.PropertySetPreviewName(book.num, "KA number"))
        val duplication = planDuplicateType(world.registry(), book.typeId, "Book copy", null, world.typeId(), world::propertyId)!!
        world.apply(duplication.changes)
        val registry = world.registry()
        val copies = registry.liveDefinitions(duplication.typeId)
        assertEquals(listOf("ka", "ka.num", "ka.note"), copies.map { registry.dottedName(it.id) })
        val numCopy = copies[1]
        assertEquals(copies[0].id, numCopy.parentId)
        assertEquals(text("0"), numCopy.defaultValue)
        assertTrue(numCopy.preview)
        assertEquals("KA number", numCopy.previewName)
    }

    @Test
    fun deletingTheTypeTurnsSubpropertyValuesIntoTheGroupsOwnFields() = runTest {
        val world = PropertyWorld()
        val book = world.book()
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, book.typeId))
        world.set(pageId, book.kaPath, PropertyValue.Group)
        world.set(pageId, book.numPath, text("17"))
        val before = world.state.snapshot()

        val deleted = world.apply(planDeleteType(book.typeId, OrphanedValues.Keep, emptyList()))
        assertEquals(text("17"), world.value(pageId, byName("ka").name("num"))!!.value)
        assertEquals(ValueType.Text, world.value(pageId, byName("ka").name("num"))!!.declaredType, "keeps its type")
        assertTrue(world.value(pageId, book.numPath)!!.deleted)
        world.undo(deleted)
        assertEquals(logicalState(before, before), logicalState(world.state.snapshot(), before))
    }

    // ---- Preview ----

    @Test
    fun subpropertiesArePreviewedInTreeOrderWithTheirLabels() = runTest {
        val world = PropertyWorld()
        val book = world.book()
        val title = world.property(book.typeId, "title")
        world.apply(
            Change.PropertySetPreview(title, true),
            Change.PropertySetPreview(book.num, true),
            Change.PropertySetPreview(book.note, true),
            Change.PropertySetPreviewName(book.num, "KA number"),
            Change.PropertySetPreviewName(title, "Title"),
        )
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, book.typeId))
        fun items() = resolvePreview(world.pageProperties(pageId), world.state.allPreviews, world.registry()).typeLines.single().items

        assertEquals(listOf(book.numPath, book.notePath, byId(title)), items().map { it.path }, "tree order: ka's children, then title")
        assertEquals(listOf("KA number", "ka.note", "Title"), items().map { it.label })
        assertEquals(listOf("num", "note", "title"), items().map { it.name })
        assertEquals(listOf(PreviewValue.Missing, PreviewValue.Missing, PreviewValue.Missing), items().map { it.value }, "no group: missing")

        world.set(pageId, book.kaPath, PropertyValue.Group)
        world.set(pageId, book.numPath, text("17"))
        world.set(pageId, book.notePath, PropertyValue.Empty)
        assertEquals(text("17"), assertIs<PreviewValue.Present>(items()[0].value).row.value)
        assertEquals(PreviewValue.Empty, items()[1].value)

        // Per-page overrides on nested paths (proposed): hide one, show the group itself.
        world.apply(Change.PageSetPreview(pageId, book.notePath, show = false), Change.PageSetPreview(pageId, book.kaPath, show = true))
        assertEquals(listOf(book.kaPath, book.numPath, byId(title)), items().map { it.path })
        assertEquals(
            RejectionReason.Malformed,
            world.rejection(Change.PageSetPreview(pageId, byName("list").element(world.elementId()), show = true)).reason,
            "never a list element",
        )
    }

    @Test
    fun namesClashOnlyAmongSiblings() = runTest {
        val world = PropertyWorld()
        val book = world.book()
        world.property(book.typeId, "num")
        val registry = world.registry()
        assertTrue(registry.nameClashes().isEmpty, "ka.num and num are different")
        assertTrue(!registry.isPropertyNameAvailable(book.typeId, "NUM", parentId = book.ka))
        assertTrue(registry.isPropertyNameAvailable(book.typeId, "isbn", parentId = book.ka))
        world.child(book.ka, "num")
        assertEquals(setOf("ka.num"), world.registry().nameClashes().propertiesByType.getValue(book.typeId).keys)
    }
}
