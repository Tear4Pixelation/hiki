package io.hiki.server

import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.EntityKind
import io.hiki.core.model.OperationId
import io.hiki.core.model.PageId
import io.hiki.core.operations.RejectionReason
import io.hiki.core.operations.RowKey
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.sync.FeedEnd
import io.hiki.core.sync.FeedRejection
import io.hiki.core.sync.FeedScope
import io.hiki.core.sync.toFeedScope
import io.hiki.core.sync.PushResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The choke point (A18, A35): what a gate lets through for a principal that sees only some scopes (M8.3's case). */
class DeviceGateTest {
    private val visiblePage = PageId.generate()
    private val hiddenPage = PageId.generate()
    private val gate = DeviceGate.forScopes("u:guest", setOf(FeedScope.page(visiblePage)))

    private fun block(pageId: PageId) = Block(BlockId.generate(), pageId, FractionalIndex("a0"), "secret text")

    @Test
    fun rowsOfScopesThePrincipalCantViewNeverPass() {
        assertNotNull(gate.rowLine(FeedScope.page(visiblePage), block(visiblePage)))
        assertNull(gate.rowLine(FeedScope.page(hiddenPage), block(hiddenPage)), "dropped at the gate, whatever the caller planned")
        assertFalse(gate.isComplete)
        assertTrue(DeviceGate.forScopes("u:local", emptySet(), complete = true).isComplete)
    }

    /** M8.3: every row kind, on its own: the gate is a second layer behind the feed's plan, so each kind must be checked. */
    @Test
    fun noRowKindOfAHiddenScopePasses() {
        val position = FractionalIndex("a0")
        val typeId = io.hiki.core.model.TypeId.generate()
        val propertyId = io.hiki.core.model.PropertyId.generate()
        val path = io.hiki.core.model.ValuePath.of(io.hiki.core.model.PathSegment.Name("secret"))
        val rows: List<io.hiki.core.model.Row> = listOf(
            io.hiki.core.model.Page(hiddenPage, null, position, "secret"),
            block(hiddenPage),
            io.hiki.core.model.TypeDefinition(typeId, "secret"),
            io.hiki.core.model.PropertyDefinition(propertyId, typeId, "secret", io.hiki.core.model.ValueType.Text, position = position),
            io.hiki.core.model.TypeMembership(hiddenPage, typeId),
            io.hiki.core.model.PropertyValueRow(hiddenPage, path, io.hiki.core.model.PropertyValue.Text("secret")),
            io.hiki.core.model.PagePreviewOverride(hiddenPage, path, show = true),
            io.hiki.core.model.SavedView(io.hiki.core.databases.SavedViewId.generate(), "{}"),
        )
        for (row in rows) {
            val scope = io.hiki.core.access.scopeOf(row) { null }.toFeedScope()
            assertNull(gate.rowLine(scope, row), "${row.entityKind} of a hidden scope passed")
        }
        // A visible page under a hidden parent is projected: the parent's id never passes (A15).
        val child = io.hiki.core.model.Page(visiblePage, hiddenPage, position, "child")
        assertFalse(hiddenPage.value in gate.rowLine(FeedScope.page(visiblePage), child)!!.text)
    }

    @Test
    fun removalsNameOnlyWhatTheReplicaHeld() {
        val held = setOf(FeedScope.page(visiblePage))
        assertNotNull(gate.removalLine(FeedScope.page(visiblePage), held))
        assertNull(gate.removalLine(FeedScope.page(hiddenPage), held), "a removal must not reveal a scope's id")
        val key = RowKey(EntityKind.Block, BlockId.generate().value)
        assertNull(gate.rowRemovalLine(key, FeedScope.page(hiddenPage), held))
        assertNotNull(gate.rowRemovalLine(key, FeedScope.page(visiblePage), held))
    }

    @Test
    fun rejectionDetailsAreWithheldFromPrincipalsWhoDontSeeEverything() {
        val text = gate.pushResponse(listOf(PushResult.Rejected(RejectionReason.NotFound, "page $hiddenPage"))).text
        assertFalse(hiddenPage.value in text, text)
        val end = FeedEnd("cursor", 3, listOf(FeedRejection(OperationId.generate(), 3, "notFound", "page $hiddenPage")), 0, 0)
        assertFalse(hiddenPage.value in gate.endLine(end).text)
        // A complete principal sees every row: the detail stays.
        assertTrue(hiddenPage.value in DeviceGate.forScopes("u:local", emptySet(), complete = true).pushResponse(listOf(PushResult.Rejected(RejectionReason.NotFound, "page $hiddenPage"))).text)
    }

    @Test
    fun errorsAndNudgesCarryNoRowData() {
        assertEquals("""{"error":"deviceRequired","serverOpsVersion":${io.hiki.core.operations.CoreProtocol.OPS_VERSION}}""", DeviceGate.errorBody("deviceRequired").text)
        assertEquals("""{"feed":{"workspaceId":"w"}}""", gate.nudge("w").text)
    }

    /**
     * The Inbox (notifications-api.md §8): an item of a page passes only when the user's gate in its workspace admits
     * the page, whatever the caller resolved; a dropped item of an incremental delta is named in `removed`.
     */
    @Test
    fun inboxItemsOfPagesThePrincipalCantViewNeverPass() {
        fun item(id: String, workspaceId: String?, pageId: PageId?) = io.hiki.core.notifications.InboxWireItem(
            id = id, kind = "mentionInComment", sourceKey = "comment:$id", at = 1L, workspaceId = workspaceId,
            pageId = pageId?.value, pageTitle = "CANARYxTITLE$id", excerpt = "CANARYxEXCERPT$id",
        )
        val items = listOf(
            item("visible", "w", visiblePage), item("hidden", "w", hiddenPage), item("otherWorkspace", "elsewhere", visiblePage),
            item("account", null, null),
        )
        val gates = mapOf("w" to gate)
        val delta = DeviceGate.inboxDelta(io.hiki.core.notifications.InboxDelta(items, version = 3, accessHash = "h", full = false), gates).text
        for (passed in listOf("visible", "account")) assertTrue("CANARYxTITLE$passed" in delta, delta)
        for (dropped in listOf("hidden", "otherWorkspace")) assertFalse("CANARYxTITLE$dropped" in delta || "CANARYxEXCERPT$dropped" in delta, delta)
        assertTrue(""""removed":["hidden","otherWorkspace"]""" in delta, delta)
        val page = DeviceGate.inboxQueryPage(io.hiki.core.notifications.InboxQueryPage(items), gates).text
        assertTrue("CANARYxTITLEvisible" in page && "CANARYxTITLEhidden" !in page && "CANARYxTITLEotherWorkspace" !in page, page)
        assertEquals("""{"version":7}""", DeviceGate.inboxChanged(7).text)
    }
}
