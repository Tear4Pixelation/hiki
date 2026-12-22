package io.hiki.core.properties

import io.hiki.core.model.PagePreviewOverride
import io.hiki.core.model.PathSegment
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.operations.ConflictAspect
import io.hiki.core.operations.RejectionReason
import io.hiki.core.operations.UndoPlan
import io.hiki.core.operations.logicalState
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Preview properties: the type's flag (B1) and one page's overrides (B2), ui-properties.md. */
class PreviewTest {
    private suspend fun PropertyWorld.assertUndoRestores(vararg changes: Change) {
        val before = state.snapshot()
        val applied = apply(*changes)
        assertIs<UndoPlan.Ready>(undo(applied), "undo of ${changes.toList()}")
        assertEquals(logicalState(before, before), logicalState(state.snapshot(), before))
    }

    private suspend fun PropertyWorld.override(pageId: io.hiki.core.model.PageId, path: ValuePath): Boolean? =
        state.previewOverride(pageId, path)?.show

    @Test
    fun theTypesPreviewFlagIsSetWithUndoAndRedo() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val author = world.property(book, "author")
        assertEquals(false, world.state.property(author)!!.preview, "not a preview property by default")
        world.assertUndoRestores(Change.PropertySetPreview(author, true))

        val applied = world.apply(Change.PropertySetPreview(author, true))
        assertTrue(world.state.property(author)!!.preview)
        val undone = assertIs<UndoPlan.Ready>(world.undo(applied))
        assertEquals(false, world.state.property(author)!!.preview)
        assertEquals(listOf<Change>(Change.PropertySetPreview(author, false)), undone.changes)

        // Changed on another device since: the undo asks.
        val mine = world.apply(Change.PropertySetPreview(author, true))
        world.apply(Change.PropertySetPreview(author, false))
        world.apply(Change.PropertySetPreview(author, true))
        assertIs<UndoPlan.Ready>(world.undo(mine), "back to the same value: nothing changed for the precondition")
        world.apply(Change.PropertySetPreview(author, true))
        val second = world.apply(Change.PropertyRename(author, "writer"), Change.PropertySetPreview(author, false))
        world.apply(Change.PropertySetPreview(author, true))
        val conflict = assertIs<UndoPlan.Conflicted>(world.undo(second))
        assertEquals(listOf(ConflictAspect.Definition), conflict.conflicts.map { it.aspect })
    }

    @Test
    fun pageOverridesAreSetRemovedAndUndone() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val author = world.property(book, "author")
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, book))
        world.assertUndoRestores(Change.PageSetPreview(pageId, byId(author), show = false))
        world.assertUndoRestores(Change.PageSetPreview(pageId, byName("note"), show = true))

        world.apply(Change.PageSetPreview(pageId, byId(author), show = false))
        assertEquals(false, world.override(pageId, byId(author)))
        world.assertUndoRestores(Change.PageSetPreview(pageId, byId(author), show = null))
        val removed = world.apply(Change.PageSetPreview(pageId, byId(author), show = null))
        assertNull(world.override(pageId, byId(author)))
        assertTrue(world.state.previewOverride(pageId, byId(author))!!.deleted, "a removed override is a tombstone")
        assertIs<UndoPlan.Ready>(world.undo(removed))
        assertEquals(false, world.override(pageId, byId(author)))

        assertTrue(world.apply(Change.PageSetPreview(pageId, byId(author), show = false)).rowWrites.isEmpty(), "no-op")
    }

    @Test
    fun onlyPropertyPathsOfExistingPagesTakeAnOverride() = runTest {
        val world = PropertyWorld()
        val pageId = world.page()
        // A nested path (a subproperty inside a group) is accepted since docs/properties.md §1.8; a list element never.
        world.apply(Change.PageSetPreview(pageId, byName("address").name("city"), show = true))
        assertEquals(RejectionReason.Malformed, world.rejection(Change.PageSetPreview(pageId, byName("list").element(world.elementId()), show = true)).reason)
        val element = ValuePath.of(PathSegment.Element(world.elementId()))
        assertEquals(RejectionReason.Malformed, world.rejection(Change.PageSetPreview(pageId, element, show = true)).reason)
        assertEquals(RejectionReason.NotFound, world.rejection(Change.PageSetPreview(world.fixtures.pageId(), byName("x"), show = true)).reason)
        // A path that names no property (yet) is accepted and simply ignored by the preview.
        world.apply(Change.PageSetPreview(pageId, byName("not there"), show = true))
    }

    @Test
    fun anOverrideFollowsARenameOfItsOwnProperty() = runTest {
        val world = PropertyWorld()
        val pageId = world.page()
        world.set(pageId, byName("adress"), text("Main St 1"))
        world.apply(Change.PageSetPreview(pageId, byName("adress"), show = true))
        val before = world.state.snapshot()

        val renamed = world.apply(planRenameAdHocProperty(pageId, "adress", "address"))
        assertEquals(true, world.override(pageId, byName("address")))
        assertNull(world.override(pageId, byName("adress")))
        assertIs<UndoPlan.Ready>(world.undo(renamed))
        assertEquals(true, world.override(pageId, byName("adress")))
        assertNull(world.override(pageId, byName("address")))
        assertEquals(logicalState(before, before), logicalState(world.state.snapshot(), before))
    }

    @Test
    fun anOverrideStaysWithValuesKeptWhenTheTypeIsRemoved() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val author = world.property(book, "author")
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, book))
        world.set(pageId, byId(author), text("Le Guin"))
        world.apply(Change.PageSetPreview(pageId, byId(author), show = true))
        world.apply(planRemoveType(pageId, book, OrphanedValues.Keep, world.registry(), world.state.allMemberships, world.state.valuesOfPage(pageId)))
        assertEquals(listOf(PagePreviewOverride(pageId, byId(author), true)), world.state.previewOverridesOfPage(pageId))
    }

    @Test
    fun keepSeparateCarriesAPageOverrideToTheOwnProperty() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val due = world.property(book, "due", ValueType.Date, shareable = true)
        val pageId = world.page()
        world.apply(Change.PageAddType(pageId, book))
        world.set(pageId, byShared("due", ValueType.Date), io.hiki.core.model.PropertyValue.Date("2026-01-01"))
        world.apply(Change.PageSetPreview(pageId, byShared("due", ValueType.Date), show = true))
        world.apply(Change.PageRemoveType(pageId, book))
        val report = previewAddType(pageId, book, world.registry(), world.state.allMemberships, world.state.valuesOfPage(pageId))
        world.apply(planAddType(pageId, book, world.registry(), world.state.valuesOfPage(pageId)))
        world.apply(planKeepSeparate(pageId, book, report.reattached, world.registry(), world.state.valuesOfPage(pageId)))
        assertEquals(due, report.reattached.single().property.id)
        assertEquals(true, world.override(pageId, byName("due")))
        assertNull(world.override(pageId, byShared("due", ValueType.Date)))
    }
}
