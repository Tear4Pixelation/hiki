package io.hiki.core.properties

import io.hiki.core.model.PropertyValue
import io.hiki.core.model.SelectChoice
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.operations.RejectionReason
import io.hiki.core.operations.UndoPlan
import io.hiki.core.operations.logicalState
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

/**
 * The gaps the page-properties UI found (type icons, the order of a page's types, the declared type of own
 * properties including an own select's choices), docs/properties.md §1.6b.
 */
class UiGapsTest {
    private suspend fun PropertyWorld.assertUndoRestores(vararg changes: Change) {
        val before = state.snapshot()
        val applied = apply(*changes)
        assertIs<UndoPlan.Ready>(undo(applied), "undo of ${changes.toList()}")
        assertEquals(logicalState(before, before), logicalState(state.snapshot(), before))
    }

    @Test
    fun aTypeHasAnIconWithUndo() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        assertNull(world.state.type(book)!!.icon)
        world.assertUndoRestores(Change.TypeSetIcon(book, "menu_book"))
        world.apply(Change.TypeSetIcon(book, "menu_book"))
        assertEquals("menu_book", world.state.type(book)!!.icon)
        for (icon in listOf("", "Menu Book", "a".repeat(65))) {
            assertEquals(RejectionReason.Malformed, world.rejection(Change.TypeSetIcon(book, icon)).reason, icon)
        }
        world.assertUndoRestores(Change.TypeSetIcon(book, null))
    }

    @Test
    fun typesShowInTheOrderTheyWereAdded() = runTest {
        val world = PropertyWorld()
        val zeta = world.type("Zeta")
        val alpha = world.type("Alpha")
        val legacy = world.type("Legacy")
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, legacy)) // written before positions existed: no position
        for (typeId in listOf(zeta, alpha)) {
            world.apply(planAddType(pageId, typeId, world.registry(), world.state.valuesOfPage(pageId), memberships = world.state.allMemberships))
        }
        assertEquals(listOf(legacy, zeta, alpha), world.pageProperties(pageId).activeTypes)

        val zetaPosition = world.state.membership(pageId, zeta)!!.position
        world.assertUndoRestores(Change.PageMoveType(pageId, zeta, positionAfterTypesOf(pageId, zeta, world.state.allMemberships)))
        world.apply(Change.PageMoveType(pageId, zeta, positionAfterTypesOf(pageId, zeta, world.state.allMemberships)))
        assertEquals(listOf(legacy, alpha, zeta), world.pageProperties(pageId).activeTypes)
        assertEquals(true, zetaPosition!! < world.state.membership(pageId, zeta)!!.position!!)

        // Removed and added again: at the end.
        world.apply(Change.PageRemoveType(pageId, alpha))
        world.apply(planAddType(pageId, alpha, world.registry(), world.state.valuesOfPage(pageId), memberships = world.state.allMemberships))
        assertEquals(listOf(legacy, zeta, alpha), world.pageProperties(pageId).activeTypes)
        val other = world.page()
        assertEquals(RejectionReason.NotFound, world.rejection(Change.PageMoveType(other, zeta, world.position())).reason)
    }

    @Test
    fun anEmptyOwnPropertyKeepsItsDeclaredType() = runTest {
        val world = PropertyWorld()
        val pageId = world.page()
        val before = world.state.snapshot()
        val added = world.apply(planAddOwnProperty(pageId, "pages", ValueType.Number, world.state.valuesOfPage(pageId)))
        val entry = world.pageProperties(pageId).entries.single()
        assertEquals(PropertyValue.Empty, entry.row!!.value)
        assertEquals(ValueType.Number, entry.valueType)
        world.set(pageId, byName("pages"), PropertyValue.Number("310"))
        world.apply(planRenameAdHocProperty(pageId, "pages", "page count"))
        assertEquals(ValueType.Number, world.value(pageId, byName("page count"))!!.declaredType, "kept through edits and renames")
        world.apply(Change.ValueDelete(pageId, byName("page count")), Change.ValueRestore(pageId, byName("page count")))
        assertEquals(ValueType.Number, world.value(pageId, byName("page count"))!!.declaredType)

        val other = world.page()
        val list = world.apply(planAddOwnProperty(other, "topics", ValueType.ListOf(ValueType.Text), world.state.valuesOfPage(other)))
        assertEquals(PropertyValue.ListValue, world.value(other, byName("topics"))!!.value)
        assertIs<UndoPlan.Ready>(world.undo(list))
        assertNull(world.pageProperties(other).entries.singleOrNull())
        assertIs<UndoPlan.Conflicted>(world.undo(added), "renamed since: the undo asks")
        assertFailsWith<IllegalArgumentException> { planAddOwnProperty(pageId, "Tags", ValueType.Text, emptyList()) }
        assertFailsWith<IllegalArgumentException> { planAddOwnProperty(pageId, "page count", ValueType.Text, world.state.valuesOfPage(pageId)) }
        assertEquals(emptyMap(), before.values)
    }

    @Test
    fun anOwnSelectKeepsItsChoices() = runTest {
        val world = PropertyWorld()
        val pageId = world.page()
        val low = SelectChoice(world.choiceId(), "Low")
        val high = SelectChoice(world.choiceId(), "High")
        world.apply(planAddOwnProperty(pageId, "priority", ValueType.Select(listOf(low)), world.state.valuesOfPage(pageId)))
        world.assertUndoRestores(Change.ValueDeclare(pageId, byName("priority"), ValueType.Select(listOf(low, high))))
        world.apply(Change.ValueDeclare(pageId, byName("priority"), ValueType.Select(listOf(low, high))))
        world.set(pageId, byName("priority"), PropertyValue.Select(high.id))
        val entry = world.pageProperties(pageId).entries.single()
        assertEquals(ValueType.Select(listOf(low, high)), entry.valueType)
        assertEquals(PropertyValue.Select(high.id), entry.row!!.value)
    }

    @Test
    fun declarationsAreOnlyForOwnProperties() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val author = world.property(book, "author")
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, book))
        world.set(pageId, byId(author), text("Le Guin"))
        world.set(pageId, ReservedProperties.TAGS_PATH, PropertyValue.ListValue)
        for (path in listOf(byId(author), ReservedProperties.TAGS_PATH)) {
            assertEquals(RejectionReason.Malformed, world.rejection(Change.ValueDeclare(pageId, path, ValueType.Text)).reason, "$path")
        }
        assertEquals(RejectionReason.NotFound, world.rejection(Change.ValueDeclare(pageId, byName("nothing"), ValueType.Text)).reason)
    }

    @Test
    fun anEmptyOwnValueDeclaredWithTheSameTypeIsShared() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        world.property(book, "pages", ValueType.Number, shareable = true)
        world.property(book, "series", ValueType.Text, shareable = true)
        val pageId = world.page()
        world.apply(planAddOwnProperty(pageId, "pages", ValueType.Number, world.state.valuesOfPage(pageId)))
        world.apply(planAddOwnProperty(pageId, "series", ValueType.Number, world.state.valuesOfPage(pageId)))
        val report = previewAddType(pageId, book, world.registry(), world.state.allMemberships, world.state.valuesOfPage(pageId))
        assertEquals(listOf("pages"), report.adopted.map { it.name })
        world.apply(planAddType(pageId, book, world.registry(), world.state.valuesOfPage(pageId), memberships = world.state.allMemberships))
        assertEquals(PropertyValue.Empty, world.value(pageId, byShared("pages", ValueType.Number))!!.value)
        assertEquals(PropertyValue.Empty, world.value(pageId, byName("series"))!!.value, "declared Number, not Text: stays own")
    }

    @Test
    fun valuesTurnedIntoOwnPropertiesKeepTheirType() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val pages = world.property(book, "pages", ValueType.Number, mayBeEmpty = true)
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, book))
        world.set(pageId, byId(pages), PropertyValue.Empty)
        world.apply(Change.PageRemoveType(pageId, book))
        val report = previewAddType(pageId, book, world.registry(), world.state.allMemberships, world.state.valuesOfPage(pageId))
        world.apply(planAddType(pageId, book, world.registry(), world.state.valuesOfPage(pageId), memberships = world.state.allMemberships))
        world.apply(planKeepSeparate(pageId, book, report.reattached, world.registry(), world.state.valuesOfPage(pageId)))
        assertEquals(ValueType.Number, world.value(pageId, byName("pages"))!!.declaredType, "Keep separate")

        val other = world.page()
        world.apply(Change.PageAddType(other, book))
        world.set(other, byId(pages), PropertyValue.Empty)
        world.apply(planDeleteType(book, OrphanedValues.Keep, emptyList()))
        assertEquals(ValueType.Number, world.value(other, byName("pages"))!!.declaredType, "type deleted, values kept")
    }
}
