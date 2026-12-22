package io.hiki.core.operations

import io.hiki.core.model.EntityKind
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.TypeId
import io.hiki.core.model.TypeMembership
import io.hiki.core.model.ValuePath
import io.hiki.core.operations.OperationFixtures.Companion.block
import io.hiki.core.operations.OperationFixtures.Companion.page
import io.hiki.core.sync.FullWorkspaceRules
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** `page.purge` ("Delete forever", "Empty trash"): what apply accepts, what a purge removes, how a full workspace takes it. */
class PurgeTest {
    private val fixtures = OperationFixtures()
    private val trashedId = fixtures.pageId()
    private val childId = fixtures.pageId()
    private val grandchildId = fixtures.pageId()
    private val liveId = fixtures.pageId()
    private val trashedBlockId = fixtures.blockId()
    private val grandchildBlockId = fixtures.blockId()
    private val liveBlockId = fixtures.blockId()
    private val typeId = TypeId(fixtures.pageId().value)
    private val notePath = ValuePath.of(PathSegment.Name("note"))

    private fun state() = InMemoryStateView(
        pages = listOf(
            page(trashedId, title = "Trashed", deleted = true),
            page(childId, parentId = trashedId, title = "Child"),
            // Trashed separately before its ancestor: purged with it.
            page(grandchildId, parentId = childId, title = "Grandchild", deleted = true),
            page(liveId, key = "a1", title = "Live"),
        ),
        blocks = listOf(
            block(trashedBlockId, trashedId),
            block(grandchildBlockId, grandchildId),
            block(liveBlockId, liveId),
        ),
        propertyRows = listOf(
            TypeMembership(childId, typeId),
            PropertyValueRow(childId, notePath, PropertyValue.Text("x")),
            PropertyValueRow(liveId, notePath, PropertyValue.Text("y")),
        ),
    )

    @Test
    fun aPurgeOfATrashedPageAppliesWithoutRowsAndCannotBeUndone() = runTest {
        val applied = assertIs<ApplyResult.Applied>(
            applyOperation(state(), fixtures.operation(Change.PagePurge(trashedId)), ApplyContext.Local),
        )
        assertTrue(applied.rowWrites.isEmpty(), "the writers delete the rows, apply writes none")
        assertTrue(applied.inverse.isEmpty(), "not undoable")
        // A page under a trashed page is in the trash too.
        assertIs<ApplyResult.Applied>(applyOperation(state(), fixtures.operation(Change.PagePurge(childId)), ApplyContext.Local))
    }

    @Test
    fun onlyPagesInTheTrashAndOnlyPurgesAlone() = runTest {
        val live = assertIs<ApplyResult.Rejected>(applyOperation(state(), fixtures.operation(Change.PagePurge(liveId)), ApplyContext.Local))
        assertEquals(RejectionReason.NotPossible, live.reason)
        val missing = assertIs<ApplyResult.Rejected>(
            applyOperation(state(), fixtures.operation(Change.PagePurge(fixtures.pageId())), ApplyContext.Local),
        )
        assertEquals(RejectionReason.NotFound, missing.reason)
        val mixed = assertIs<ApplyResult.Rejected>(
            applyOperation(state(), fixtures.operation(Change.PagePurge(trashedId), Change.PageRename(liveId, "x")), ApplyContext.Local),
        )
        assertEquals(RejectionReason.Malformed, mixed.reason)
    }

    @Test
    fun aPurgeRemovesTheWholeSubtreeAndNothingElse() = runTest {
        val rows = Purge.purgedRows(state(), listOf(trashedId))
        val keys = rows.map { it.entityKind to it.entityId }.toSet()
        val expected = setOf(
            EntityKind.Page to trashedId.value,
            EntityKind.Page to childId.value,
            EntityKind.Page to grandchildId.value,
            EntityKind.Block to trashedBlockId.value,
            EntityKind.Block to grandchildBlockId.value,
            EntityKind.Membership to TypeMembership.entityIdOf(childId, typeId),
            EntityKind.Value to PropertyValueRow.entityIdOf(childId, notePath),
        )
        assertEquals(expected, keys)
        assertEquals(rows.size, keys.size, "each row once")
        // Content before the pages, subpages before their parents.
        assertEquals(listOf(grandchildId.value, childId.value, trashedId.value), rows.filter { it.entityKind == EntityKind.Page }.map { it.entityId })
        assertTrue(rows.takeLast(3).all { it.entityKind == EntityKind.Page })
    }

    @Test
    fun aFullWorkspaceTakesPurgesEvenPastItsGrace() {
        val purge = fixtures.operation(Change.PagePurge(trashedId))
        assertTrue(FullWorkspaceRules.mayPushWhenFull(purge))
        assertTrue(FullWorkspaceRules.shrinksStorage(purge))
        assertTrue(FullWorkspaceRules.mayMoveAheadWhenFull(Change.PagePurge(trashedId)))
        assertFalse(FullWorkspaceRules.shrinksStorage(fixtures.operation(Change.PageDelete(liveId))), "a soft delete frees nothing")
        assertFalse(FullWorkspaceRules.mayPushWhenFull(fixtures.operation(Change.PageRestore(trashedId))))
    }
}
