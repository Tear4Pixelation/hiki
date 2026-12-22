package io.hiki.core.access

import io.hiki.core.databases.ColumnConfig
import io.hiki.core.databases.DatabaseConfig
import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.ViewSlot
import io.hiki.core.databases.ViewSlotId
import io.hiki.core.databases.fieldKey
import io.hiki.core.databases.renderDatabaseBlock
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.Page
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.InMemoryStateView
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.sync.feedVisibility
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/**
 * The switches for the unconfirmed questions (M8.3, [AccessDisclosure]): each set to what reveals less. A test per
 * switch says what it decides; flipping a switch must flip exactly its test.
 */
class AccessDisclosureTest {
    private val position = FractionalIndex("a0")
    private val shared = AccessFixtures.page(1)
    private val instanceType = AccessFixtures.type(1)
    private val deletedSlotType = AccessFixtures.type(2)
    private val deletedType = AccessFixtures.type(3)
    private val linkGranted = AccessFixtures.type(4)
    private val property = PropertyId("00000000-0000-7000-9100-000000000001")
    private val guest = PrincipalFacts(setOf(AccessFixtures.ben), null)
    private val linkHolder = PrincipalFacts(setOf(AccessFixtures.link), null)

    private val tree: StateAccessTree = run {
        val deletedSlot = ViewSlot.Local(
            position, deleted = true,
            view = ViewConfig("Old", columns = mapOf(FieldRef.Property(deletedSlotType, listOf(property)).fieldKey to ColumnConfig(position, 100))),
        )
        val state = InMemoryStateView(
            listOf(Page(shared, null, position, "Shared")),
            listOf(Block(BlockId("00000000-0000-7000-8100-000000000001"), shared, position, renderDatabaseBlock(DatabaseConfig(views = mapOf(ViewSlotId.generate() to deletedSlot))))),
            listOf(
                TypeDefinition(instanceType, "Embedded"), TypeDefinition(deletedSlotType, "Old slot"),
                TypeDefinition(deletedType, "Deleted", deleted = true), TypeDefinition(linkGranted, "Granted"),
                PropertyDefinition(property, deletedSlotType, "p", ValueType.Text, position = position),
                PropertyValueRow(shared, ValuePath.of(PathSegment.Name("thing")), PropertyValue.Instance(instanceType)),
            ),
        )
        StateAccessTree(
            state.snapshot(),
            AccessState.of(
                listOf(AccessEntry(shared, AccessFixtures.ben, AccessLevel.View)),
                listOf(
                    TypeGrant(deletedType, AccessFixtures.ben, SchemaLevel.View, AccessLevel.View),
                    TypeGrant(linkGranted, AccessFixtures.link, SchemaLevel.Edit, AccessLevel.None),
                ),
            ),
        )
    }

    @Test
    fun g22EmbeddedInstanceTypesStayOutOfTheClosure() {
        assertEquals(AccessDisclosure.CLOSURE_INCLUDES_EMBEDDED_INSTANCE_TYPES, AccessPolicy(guest, tree).canViewSchema(instanceType))
    }

    @Test
    fun g23ADeletedTypesGrantGivesNothing() {
        assertEquals(AccessDisclosure.DELETED_TYPES_COUNT, AccessPolicy(guest, tree).canViewSchema(deletedType))
    }

    @Test
    fun g24ALinkNeverEditsADefinition() {
        val policy = AccessPolicy(linkHolder, tree)
        assertEquals(if (AccessDisclosure.LINKS_MAY_EDIT_SCHEMA) SchemaLevel.Edit else SchemaLevel.View, policy.schemaLevel(linkGranted))
    }

    @Test
    fun g25DeletedSlotsDontCountForTheClosure() {
        assertEquals(AccessDisclosure.CLOSURE_COUNTS_DELETED_SLOTS, AccessPolicy(guest, tree).canViewSchema(deletedSlotType))
    }

    @Test
    fun onlyAdminsAreComplete() {
        // An Editor who happens to see every page and type is still not complete: the flag never tells what is cut.
        val editor = PrincipalFacts(setOf(AccessFixtures.ana, Subject.WorkspaceMembers), WorkspaceRole.Editor)
        assertEquals(!AccessDisclosure.COMPLETE_MEANS_ADMIN, feedVisibility(editor, tree).complete)
        assertFalse(!feedVisibility(PrincipalFacts(setOf(AccessFixtures.ana), WorkspaceRole.Admin), tree).complete)
    }

    @Test
    fun aDetachedRootReadsLikeATopLevelPage() {
        assertFalse(AccessDisclosure.SEND_DETACHED_ROOT_FLAG)
        val child = AccessFixtures.page(2)
        val visibility = feedVisibility(guest, tree)
        assertEquals(null, visibility.project(Page(child, AccessFixtures.page(9), position, "Child")).parentId)
    }
}
