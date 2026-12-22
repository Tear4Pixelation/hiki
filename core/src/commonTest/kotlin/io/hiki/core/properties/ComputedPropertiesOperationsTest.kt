package io.hiki.core.properties

import io.hiki.core.databases.StoredCode
import io.hiki.core.lang.FormulaPlace
import io.hiki.core.lang.LangContext
import io.hiki.core.lang.LangSchema
import io.hiki.core.lang.hikiLanguage
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.PropertyField
import io.hiki.core.operations.RejectionReason
import io.hiki.core.operations.UndoGrouping
import io.hiki.core.operations.UndoManager
import io.hiki.core.operations.UndoPlan
import io.hiki.core.operations.UndoPrecondition
import io.hiki.core.operations.UndoScope
import io.hiki.core.operations.SubmittedOperation
import io.hiki.core.operations.alreadyInPlaceMirror
import io.hiki.core.operations.logicalState
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Computed properties: the value type, its two change kinds, the planners and the property model (docs/databases.md D5.1, D5.2). */
class ComputedPropertiesOperationsTest {
    private suspend fun PropertyWorld.assertUndoRestores(vararg changes: Change) {
        val before = state.snapshot()
        val applied = apply(*changes)
        assertIs<UndoPlan.Ready>(undo(applied), "undo of ${changes.toList()}")
        assertEquals(logicalState(before, before), logicalState(state.snapshot(), before))
    }

    private suspend fun PropertyWorld.assertUndoRestores(changes: List<Change>) = assertUndoRestores(*changes.toTypedArray())

    @Test
    fun theComputedValueTypeAndAFormulaHaveAStableWireForm() {
        val json = HikiJson.client.encodeToString(ValueType.serializer(), ValueType.Computed)
        assertEquals("""{"kind":"computed"}""", json)
        assertEquals(ValueType.Computed, HikiJson.server.decodeFromString(ValueType.serializer(), json))
        assertEquals("""{"text":"1 + 2","v":1}""", HikiJson.client.encodeToString(StoredCode.serializer(), StoredCode("1 + 2")))
    }

    @Test
    fun aComputedPropertyIsNeverShareableMayBeEmptyNorHasADefault() = runTest {
        val world = PropertyWorld()
        val subject = world.type("Subject")
        fun create(mayBeEmpty: Boolean = false, shareable: Boolean = false, default: PropertyValue? = null) =
            Change.PropertyCreate(world.propertyId(), subject, "grade", ValueType.Computed, mayBeEmpty, shareable, default, world.position())
        assertEquals(RejectionReason.Malformed, world.rejection(create(mayBeEmpty = true)).reason)
        assertEquals(RejectionReason.Malformed, world.rejection(create(shareable = true)).reason)
        assertEquals(RejectionReason.Malformed, world.rejection(create(default = PropertyValue.Number("1"))).reason)
        world.assertUndoRestores(create())
        // In a list it means nothing.
        assertEquals(
            RejectionReason.Malformed,
            world.rejection(Change.PropertyCreate(world.propertyId(), subject, "grades", ValueType.ListOf(ValueType.Computed), position = world.position())).reason,
        )
        // A flag reaching one by a race is kept and ignored.
        val grade = world.property(subject, "grade", ValueType.Computed)
        world.apply(Change.PropertySetShareable(grade, true), Change.PropertySetMayBeEmpty(grade, true))
        val property = world.state.property(grade)!!
        assertTrue(property.shareable && property.mayBeEmpty)
        assertFalse(property.isShareable)
        assertFalse(property.allowsEmpty)
        assertEquals(PathSegment.Property(grade), property.slotSegment, "never a shared slot")
    }

    @Test
    fun setFormulaAppliesInvertsAndHasAnAlreadyInPlaceMirror() = runTest {
        val world = PropertyWorld()
        val subject = world.type("Subject")
        val grade = world.property(subject, "grade", ValueType.Computed)
        world.assertUndoRestores(Change.PropertySetFormula(grade, StoredCode("1 + 2")))
        val applied = world.apply(Change.PropertySetFormula(grade, StoredCode("1 + 2")))
        assertEquals(StoredCode("1 + 2"), world.state.property(grade)!!.formula)
        val inverse = applied.inverse.single()
        assertEquals(Change.PropertySetFormula(grade, null), inverse.change)
        assertEquals(PropertyField.Formula, (inverse.precondition as UndoPrecondition.PropertyFieldIs).field)
        assertEquals(Change.PropertySetFormula(grade, StoredCode("1 + 2")), alreadyInPlaceMirror(inverse)!!.change)
        // Writing what is there is no change, and so no undo.
        assertTrue(world.apply(Change.PropertySetFormula(grade, StoredCode("1 + 2"))).inverse.isEmpty())
        // Only the form is checked: size and control characters; the meaning is the client's.
        assertEquals(RejectionReason.Malformed, world.rejection(Change.PropertySetFormula(grade, StoredCode("x".repeat(10_001)))).reason)
        assertEquals(RejectionReason.Malformed, world.rejection(Change.PropertySetFormula(grade, StoredCode("1\u0000"))).reason)
        world.apply(Change.PropertySetFormula(grade, StoredCode("this.nothing.at(all)")))
        // Accepted and kept on a property that isn't computed (proposed 25).
        val title = world.property(subject, "title")
        world.apply(Change.PropertySetFormula(title, StoredCode("1")))
        assertEquals(StoredCode("1"), world.state.property(title)!!.formula)
    }

    @Test
    fun aRenameRewritesAComputedFormulaAsACompareAndSet() = runTest {
        // D12.4 (G23): formula.rewrite on FormulaTarget.Computed writes only over the text it was planned from.
        val world = PropertyWorld()
        val subject = world.type("Subject")
        val grade = world.property(subject, "grade", ValueType.Computed)
        world.apply(Change.PropertySetFormula(grade, StoredCode("this.weight")))
        val target = io.hiki.core.databases.FormulaTarget.Computed(grade)
        val json = HikiJson.client.encodeToString(Change.serializer(), Change.RewriteFormula(target, "a", "b"))
        assertEquals("""{"kind":"formula.rewrite","target":{"type":"computed","propertyId":"${grade.value}"},"from":"a","to":"b"}""", json)
        assertTrue(world.apply(Change.RewriteFormula(target, "this.other", "x")).rowWrites.isEmpty(), "another text: a no-op")
        world.assertUndoRestores(Change.RewriteFormula(target, "this.weight", "this.writtenWeight"))
        val applied = world.apply(Change.RewriteFormula(target, "this.weight", "this.writtenWeight"))
        assertEquals("this.writtenWeight", world.state.property(grade)!!.formula!!.text)
        val inverse = applied.inverse.single()
        assertEquals(Change.RewriteFormula(target, "this.writtenWeight", "this.weight"), inverse.change)
        assertEquals(Change.RewriteFormula(target, "this.weight", "this.writtenWeight"), alreadyInPlaceMirror(inverse)!!.change)
        assertEquals(RejectionReason.Malformed, world.rejection(Change.RewriteFormula(target, "this.writtenWeight", "x".repeat(10_001))).reason)
    }

    @Test
    fun retypingToComputedKeepsTheValuesAsOwnPropertiesWithUndo() = runTest {
        val world = PropertyWorld()
        val subject = world.type("Subject")
        val grade = world.property(subject, "grade", ValueType.Number, defaultValue = PropertyValue.Number("1"))
        val physics = world.page("Physics")
        val maths = world.page("Maths")
        world.apply(Change.PageAddType(physics, subject), Change.PageAddType(maths, subject))
        world.set(physics, byId(grade), PropertyValue.Number("2.5"))
        world.set(maths, byName("grade"), text("taken"))
        world.set(maths, byId(grade), PropertyValue.Number("1.5"))
        assertEquals(ComputedRetypeValues(2, 2), previewRetypeToComputed(world.state, world.state.property(grade)!!))
        val plan = planRetype(world.state, grade, ValueType.Computed, toComputed = ToComputed.Keep)
        assertEquals(
            listOf(
                Change.PropertyReleaseValues(grade, keepValues = true),
                Change.PropertySetDefault(grade, null),
                Change.PropertySetValueType(grade, ValueType.Computed),
            ),
            plan.changes,
        )
        world.assertUndoRestores(plan.changes)
        world.apply(plan.changes)
        assertNull(world.value(physics, byId(grade))?.takeIf { !it.deleted })
        val kept = world.value(physics, byName("grade"))!!
        assertEquals(PropertyValue.Number("2.5"), kept.value)
        assertEquals(ValueType.Number, kept.declaredType, "declared with its former type")
        assertEquals(PropertyValue.Number("1.5"), world.value(maths, byName("grade (2)"))!!.value, "the name was taken")
        // The pages are complete: a computed property is never missing.
        assertTrue(world.pageProperties(physics).isComplete)
        assertEquals(ComputedRetypeValues(0, 0), previewRetypeToComputed(world.state, world.state.property(grade)!!))
    }

    @Test
    fun retypingToComputedCanDeleteTheValuesAndSharedOnesStopSharing() = runTest {
        val world = PropertyWorld()
        val subject = world.type("Subject")
        val grade = world.property(subject, "grade", ValueType.Number, shareable = true)
        val physics = world.page("Physics")
        world.apply(Change.PageAddType(physics, subject))
        val shared = byShared("grade", ValueType.Number)
        world.set(physics, shared, PropertyValue.Number("2"))
        val plan = planRetype(world.state, grade, ValueType.Computed, toComputed = ToComputed.Delete)
        assertEquals(
            listOf(
                Change.PropertyReleaseValues(grade, keepValues = false),
                Change.PropertySetShareable(grade, false),
                Change.PropertySetValueType(grade, ValueType.Computed),
            ),
            plan.changes,
        )
        world.assertUndoRestores(plan.changes)
        world.apply(plan.changes)
        assertEquals(true, world.value(physics, shared)?.deleted)
        assertNull(world.value(physics, byName("grade")))
    }

    @Test
    fun aGroupBecomingComputedReleasesItsSubpropertiesValuesInsideTheGroup() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val ka = world.property(book, "ka", ValueType.Group)
        val num = world.child(ka, "num")
        val page = world.page()
        world.apply(Change.PageAddType(page, book))
        world.set(page, byId(ka), PropertyValue.Group)
        world.set(page, byId(ka).property(num), text("A-1"))
        val plan = planRetype(world.state, ka, ValueType.Computed)
        assertEquals(listOf(num), plan.dormantSubproperties.map { it.id })
        world.apply(plan.changes)
        assertEquals(PropertyValue.Group, world.value(page, byName("ka"))!!.value)
        assertEquals(text("A-1"), world.value(page, byName("ka").name("num"))!!.value)
    }

    @Test
    fun retypingAwayFromComputedClearsTheFormulaAndCanFill() = runTest {
        val world = PropertyWorld()
        val subject = world.type("Subject")
        val grade = world.property(subject, "grade", ValueType.Computed)
        world.apply(Change.PropertySetFormula(grade, StoredCode("1 + 2")))
        val page = world.page()
        world.apply(Change.PageAddType(page, subject))
        val plan = planRetype(world.state, grade, ValueType.Number, fromComputed = ExistingInstances.SetValue(PropertyValue.Number("3")))
        assertEquals(
            listOf(
                Change.PropertySetValueType(grade, ValueType.Number),
                Change.PropertySetFormula(grade, null),
                Change.PropertyFillMissing(grade, PropertyValue.Number("3")),
            ),
            plan.changes,
        )
        world.assertUndoRestores(plan.changes)
        world.apply(plan.changes)
        assertNull(world.state.property(grade)!!.formula)
        assertEquals(PropertyValue.Number("3"), world.value(page, byId(grade))!!.value)
    }

    @Test
    fun completenessDefaultsAndFillsSkipComputedPropertiesAndAStoredValueIsDetached() = runTest {
        val world = PropertyWorld()
        val subject = world.type("Subject")
        val grade = world.property(subject, "grade", ValueType.Computed)
        world.apply(Change.PropertySetPreview(grade, true))
        val page = world.page()
        world.apply(planAddType(page, subject, world.registry(), emptyList()))
        assertTrue(world.pageProperties(page).isComplete)
        assertTrue(world.apply(Change.PropertyFillMissing(grade, PropertyValue.Number("1"))).rowWrites.isEmpty(), "a fill writes nothing")
        val entry = world.pageProperties(page).entries.single()
        assertTrue(entry.computed)
        assertNull(entry.row)
        // A value written at its slot by a device that hadn't seen the retype: kept on the computed entry, not a
        // second entry with the same path (G50).
        world.set(page, byId(grade), PropertyValue.Number("2"))
        val entries = world.pageProperties(page).entries
        val computedEntry = entries.single()
        assertTrue(computedEntry.computed)
        assertNull(computedEntry.row)
        assertEquals(PropertyValue.Number("2"), computedEntry.storedAtSlot?.value)
        assertTrue(world.pageProperties(page).strays.isEmpty())
        assertTrue(world.pageProperties(page).isComplete)
        val preview = resolvePreview(world.pageProperties(page), emptyList(), world.registry())
        assertEquals(PreviewValue.Computed, preview.typeLines.single().items.single().value)
        // Retyped away from Computed, the property reads the stored value again.
        world.apply(Change.PropertySetValueType(grade, ValueType.Number))
        val retyped = world.pageProperties(page).entries.single()
        assertEquals(PropertyValue.Number("2"), retyped.row?.value)
        assertNull(retyped.storedAtSlot)
    }

    @Test
    fun cellEditsNeverWriteAComputedProperty() = runTest {
        val world = PropertyWorld()
        val subject = world.type("Subject")
        val grade = world.property(subject, "grade", ValueType.Computed)
        val page = world.page()
        val cell = io.hiki.core.query.CellValue(
            io.hiki.core.query.ValueRef(page, byId(grade)), null, null, io.hiki.core.query.CellState.Computed(io.hiki.core.lang.LangValue.Empty), grade,
        )
        assertTrue(io.hiki.core.databases.planCellEdit(cell, PropertyValue.Number("2"), world.registry(), emptyList()).isEmpty())
    }

    @Test
    fun addingAComputedPropertyAsksNothing() {
        val world = PropertyWorld()
        val create = Change.PropertyCreate(world.propertyId(), world.typeId(), "grade", ValueType.Computed, position = world.position())
        assertEquals(listOf<Change>(create), planAddProperty(create, ExistingInstances.LeaveIncomplete))
        kotlin.test.assertFailsWith<IllegalArgumentException> { planAddProperty(create, ExistingInstances.SetValue(PropertyValue.Number("1"))) }
    }

    @Test
    fun theFormulaFieldSavesOnlyWhileTheFormulaChecks() = runTest {
        val world = PropertyWorld()
        val subject = world.type("Subject")
        val weight = world.property(subject, "writtenWeight", ValueType.Number)
        val grade = world.property(subject, "grade", ValueType.Computed)
        val property = world.state.property(grade)!!
        val context = LangContext(LangSchema(world.registry()), setOf(subject), editing = grade, place = FormulaPlace.Computed)
        val language = hikiLanguage()
        fun plan(text: String, current: io.hiki.core.model.PropertyDefinition = property) = planSetFormula(current, text, language.analyze(text, context))
        assertEquals(Change.PropertySetFormula(grade, StoredCode("this.writtenWeight * 2")), plan("this.writtenWeight * 2"))
        assertNull(plan("this.writenWeight * 2"), "an error: pages keep the last working formula")
        assertNull(plan("this.grade"), "it can't use itself")
        assertNull(plan("   "), "nothing to clear")
        val saved = property.copy(formula = StoredCode("this.writtenWeight"))
        assertNull(plan("this.writtenWeight", saved), "unchanged")
        assertEquals(Change.PropertySetFormula(grade, null), plan("", saved), "cleared")
        assertNotNull(weight)
        assertEquals("formula:${grade.value}", formulaEditingKey(property))
    }

    @Test
    fun formulaSavesWhileTypingAreOneUndoStepPerFocusSession() = runTest {
        // D10.1: the type editor records each save with Editing(untilBroken = true) and breaks the group on blur.
        val world = PropertyWorld()
        val subject = world.type("Subject")
        val grade = world.property(subject, "grade", ValueType.Computed)
        val property = world.state.property(grade)!!
        val undo = UndoManager()
        val scope = UndoScope.Workspace
        for ((index, text) in listOf("1", "1 + 2", "1 + 2 + 3").withIndex()) {
            val applied = world.apply(Change.PropertySetFormula(grade, StoredCode(text)))
            undo.recordLocal(
                scope, SubmittedOperation(io.hiki.core.model.OperationId(io.hiki.core.operations.OperationFixtures.uuid(900L + index)), applied.inverse),
                UndoGrouping.Editing(formulaEditingKey(property), atMillis = index * 5_000L, untilBroken = true),
            )
        }
        undo.breakTypingGroup(scope)
        assertEquals(1, undo.undoGroups(scope).size, "three saves, one step")
    }
}
