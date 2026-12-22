package io.hiki.core.access

import io.hiki.core.model.OperationId
import io.hiki.core.operations.Change
import io.hiki.core.operations.SubmittedOperation
import io.hiki.core.operations.UndoChange
import io.hiki.core.operations.UndoGrouping
import io.hiki.core.operations.UndoManager
import io.hiki.core.operations.UndoPrecondition
import io.hiki.core.operations.UndoScope
import io.hiki.core.sync.FeedScope
import io.hiki.core.sync.ScopeLevel
import io.hiki.core.sync.feedVisibility
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * A device's replica of its own access (M8.3, UI-facing API "offline is first-class"): the policy it builds from the
 * delivered levels answers like the server's for every page it holds, and new pages inherit as on the server.
 */
class ReplicaAccessTest {
    private val parent = AccessFixtures.page(1)
    private val child = AccessFixtures.page(2)
    private val viewOnly = AccessFixtures.page(3)
    private val hidden = AccessFixtures.page(4)
    private val created = AccessFixtures.page(5)
    private val book = AccessFixtures.type(1)
    private val tree = FixtureAccessTree(
        parents = mapOf(parent to null, child to parent, viewOnly to null, hidden to null),
        entryMap = mapOf(
            parent to mapOf(AccessFixtures.ben to AccessLevel.Edit),
            viewOnly to mapOf(AccessFixtures.ben to AccessLevel.View, Subject.WorkspaceMembers to AccessLevel.View),
            hidden to mapOf(Subject.WorkspaceMembers to AccessLevel.None),
        ),
        liveTypes = mapOf(child to setOf(book)),
    )

    /** What the device gets from the feed for [facts]: exactly the server's visibility as levels. */
    private fun replicaOf(facts: PrincipalFacts): ReplicaAccessState {
        val visibility = feedVisibility(facts, tree)
        return ReplicaAccessState(visibility.complete, visibility.role, visibility.capabilities, visibility.levels)
    }

    private val devicePages = mapOf(
        parent to PageReplicaNode(null, null), child to PageReplicaNode(parent, null), viewOnly to PageReplicaNode(null, null),
        created to PageReplicaNode(child, null),
    )

    @Test
    fun theDevicesPolicyAnswersLikeTheServersOnEveryPageItHolds() {
        for (facts in listOf(
            PrincipalFacts(setOf(AccessFixtures.ben), null),
            AccessFixtures.member(WorkspaceRole.Viewer),
            AccessFixtures.member(WorkspaceRole.Editor),
            AccessFixtures.member(WorkspaceRole.Editor, settings = WorkspaceSettings(editorsMayEditSchema = false)),
            AccessFixtures.member(WorkspaceRole.Admin),
        )) {
            val server = AccessPolicy(facts, tree)
            val device = replicaOf(facts).policy(devicePages.filterKeys { server.canView(it) || it == created }, connected = true)
            for (pageId in listOf(parent, child, viewOnly)) {
                assertEquals(server.level(pageId), device.level(pageId), "$facts on $pageId")
            }
            assertEquals(AccessLevel.None, device.level(hidden), "never held")
            for (capability in WorkspaceCapability.entries) assertEquals(server.has(capability), device.has(capability), "$facts $capability")
            assertEquals(server.schemaLevel(book), device.schemaLevel(book), "$facts schema")
        }
    }

    @Test
    fun aPageCreatedOnTheDeviceInheritsItsParentsLevel() {
        val device = replicaOf(PrincipalFacts(setOf(AccessFixtures.ben), null)).policy(devicePages, connected = false)
        assertEquals(AccessLevel.Edit, device.level(created))
        assertTrue(device.isPossiblyStale, "offline: the answer may be behind the server")
        assertFalse(device.canShare(created))
        assertEquals(ScopeLevel.Edit, replicaOf(PrincipalFacts(setOf(AccessFixtures.ben), null)).pageLevel(parent))
        assertEquals(null, replicaOf(PrincipalFacts(setOf(AccessFixtures.ben), null)).levels[FeedScope.page(hidden)])
    }

    @Test
    fun undoGroupsNamingRemovedRowsAreDropped() {
        val undo = UndoManager()
        val kept = SubmittedOperation(OperationId.generate(), listOf(UndoChange(Change.PageRename(parent, "Old"), UndoPrecondition.Always)))
        val lost = SubmittedOperation(OperationId.generate(), listOf(UndoChange(Change.PageRename(hidden, "Secret old title"), UndoPrecondition.Always)))
        undo.recordLocal(UndoScope.Workspace, kept, UndoGrouping.Separate)
        undo.recordLocal(UndoScope.Workspace, lost, UndoGrouping.Separate)
        assertEquals(1, undo.dropGroupsMentioning(setOf(hidden.value)))
        assertEquals(listOf(kept.operationId), undo.undoGroups(UndoScope.Workspace).flatMap { group -> group.entries.map { it.sourceOperationId } })
    }
}
