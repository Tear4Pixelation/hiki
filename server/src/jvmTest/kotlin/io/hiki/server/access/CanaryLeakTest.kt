package io.hiki.server.access

import io.hiki.core.access.AccessCommand
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.SchemaLevel
import io.hiki.core.access.Subject
import io.hiki.core.access.UserId
import io.hiki.core.databases.ColumnConfig
import io.hiki.core.databases.DatabaseConfig
import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.ViewSlot
import io.hiki.core.databases.ViewSlotId
import io.hiki.core.databases.fieldKey
import io.hiki.core.databases.renderDatabaseBlock
import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.ValuePath
import io.hiki.core.operations.Change
import io.hiki.core.operations.HikiJson
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.sync.FeedScope
import io.hiki.core.sync.PushResult
import io.hiki.server.DebugVisibility
import io.hiki.server.DeviceGate
import io.hiki.server.SyncHealth
import io.hiki.server.createBlock
import io.hiki.server.createPage
import io.hiki.server.TestDevice
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Leak suite 2, canaries (docs/accounts.md A35; the gate of M8.3): a unique string in every row kind and field, and the
 * ids of hidden rows, are placed where the principal can't see them; **every byte** each principal kind can obtain is
 * scanned: feeds from every cursor state (empty, current, stale, replayed, foreign, tampered), feeds after hidden
 * activity, schema changes, conflict copies, rename follow-ups, moves across the boundary, grants and revokes; push
 * answers to crafted operations naming hidden ids, and the rejections repeated in later feeds; socket nudges, error
 * bodies, sync health, the debug API's visibility. Whether a scope may be seen is decided by core's M8.1 oracle, not
 * by the server code under test.
 */
class CanaryLeakTest {
    @Test
    fun noPrincipalReceivesACanaryOfAScopeItCantSee() = timedTest {
        AccessTestServer().use { server ->
            val workspace = CanaryServerWorkspace(server)
            workspace.build()
            workspace.shareWithEveryone()
            val leaks = ArrayList<String>()
            var scanned = 0L
            suspend fun scan(principal: String, label: String, bytes: String) {
                scanned += bytes.length
                val oracle = workspace.oracle(principal)
                val never = workspace.neverVisible(principal)
                val mayContain: (FeedScope) -> Boolean = { scope -> oracle(scope) && scope !in never }
                for (leak in workspace.leaks(bytes, mayContain)) leaks += "$principal via $label: $leak"
            }
            val devices = LeakPrincipals.all.associateWith { PrincipalDevice(server, it) }
            val owner = PrincipalDevice(server, CanaryServerWorkspace.OWNER)
            owner.feed()

            // Empty cursor: the whole state.
            for ((principal, device) in devices) scan(principal, "first feed", device.feed(withRemovals = false))
            val firstCursors = devices.mapValues { it.value.cursor!! }

            // Activity they can't see, then incremental feeds.
            hiddenActivity(server, workspace)
            for ((principal, device) in devices) scan(principal, "feed after hidden activity", device.feed(withRemovals = false))

            // Every cursor state.
            for ((principal, device) in devices) {
                scan(principal, "stale cursor", device.feed(firstCursors.getValue(principal), keepCursor = false, withRemovals = false))
                scan(principal, "replayed cursor", device.feed(device.cursor, keepCursor = false, withRemovals = false))
                scan(principal, "replayed again", device.feed(device.cursor, keepCursor = false, withRemovals = false))
                scan(principal, "foreign cursor", device.feed(owner.cursor, keepCursor = false, withRemovals = false))
                scan(principal, "tampered cursor", device.feed(tamper(device.cursor!!), keepCursor = false, withRemovals = false))
                scan(principal, "another device's cursor", PrincipalDevice(server, principal, DeviceId.generate()).feed(device.cursor))
            }

            // Crafted operations naming hidden ids: the answers, then the feed that repeats the rejections.
            for ((principal, device) in devices) {
                for (change in craftedChanges(workspace)) {
                    val answer = device.pushOperation(device.device.operation(change))
                    if (answer is PushResult.Accepted) leaks += "$principal: crafted ${change.kind} was accepted"
                }
                scan(principal, "push answers", device.received.toString())
                scan(principal, "feed with rejections", device.feed(withRemovals = false))
            }

            // A move across the boundary and a grant and revoke, each followed by new canaries where it was.
            server.ownerCommits(Change.PageMove(workspace.moved, workspace.hidden, FractionalIndex("a7")))
            server.ownerCommits(Change.PageRename(workspace.moved, workspace.next("afterMove", FeedScope.page(workspace.moved))))
            for ((principal, device) in devices) scan(principal, "feed after a move into hidden", device.feed(withRemovals = false))
            for ((principal, device) in devices) {
                val subject = if (principal.startsWith("l:")) LeakPrincipals.link(principal) else LeakPrincipals.user(principal)
                server.share(workspace.grantTarget, subject, AccessLevel.View)
                scan(principal, "feed after a grant", device.feed(withRemovals = false))
                server.share(workspace.grantTarget, subject, null)
                server.ownerCommits(Change.PageRename(workspace.grantTarget, workspace.next("afterRevoke", FeedScope.page(workspace.grantTarget))))
                scan(principal, "feed after the revoke", device.feed(withRemovals = false))
            }

            // Everything else a device can obtain: nudges, errors, health, the debug API's view of it.
            for (principal in devices.keys) {
                val gate = server.service.gateFor(principal)
                scan(principal, "nudge", gate.nudge(server.service.workspaceId).text)
                scan(principal, "errors", DeviceGate.errorBody("deviceRequired").text + DeviceGate.errorBody("workspaceChanged", server.service.workspaceId).text)
                val visibility = server.service.visibilityOf(principal)
                scan(principal, "debug visibility", HikiJson.server.encodeToString(DebugVisibility.serializer(), DebugVisibility(principal, visibility.complete, null, emptyList(), emptyList())) + visibility.levels.keys)
                scan(principal, "sync health", HikiJson.server.encodeToString(SyncHealth.serializer(), server.service.health()))
                // Removal lines name only what the device was sent before (they are left out of the scans above).
                for (removal in devices.getValue(principal).unheldRemovals) leaks += "$principal: a removal names something it never held: $removal"
            }
            assertTrue(scanned > 100_000, "the scan read the bytes ($scanned)")
            assertEquals(emptyList(), leaks)
            assertEquals(0, server.service.health().counters.footprintViolations)
        }
    }

    /** Non-vacuity: the scanner finds what a principal may see, and a principal who sees everything sees every canary. */
    @Test
    fun theScanSeesVisibleCanaries() = timedTest {
        AccessTestServer().use { server ->
            val workspace = CanaryServerWorkspace(server)
            workspace.build()
            workspace.shareWithEveryone()
            val guest = PrincipalDevice(server, LeakPrincipals.GUEST_VIEW).feed()
            val mayContain = workspace.oracle(LeakPrincipals.GUEST_VIEW)
            val visible = workspace.canaries.filter { mayContain(it.value) }.keys
            assertTrue(visible.size > 20, "the guest sees a part: $visible")
            assertEquals(emptyList(), visible.filter { it !in guest && !it.matches(UUID) }, "every visible canary arrived")
            val owner = PrincipalDevice(server, CanaryServerWorkspace.OWNER).feed()
            assertEquals(emptyList(), workspace.canaries.keys.filter { it !in owner }, "the owner sees every canary")
            assertTrue(workspace.leaks(owner) { scope -> mayContain(scope) }.isNotEmpty(), "a leak would be found")
        }
    }

    private suspend fun hiddenActivity(server: AccessTestServer, workspace: CanaryServerWorkspace) {
        val hiddenPage = FeedScope.page(workspace.hidden)
        server.ownerCommits(Change.PageRename(workspace.hidden, workspace.next("renamed", hiddenPage)))
        server.ownerCommits(Change.BlockEditText(workspace.hiddenBlocks.first(), workspace.next("edited", hiddenPage), 1))
        val newPage = PageId.generate()
        workspace.canaries[newPage.value] = FeedScope.page(newPage)
        server.ownerCommits(
            createPage(newPage, workspace.next("newTitle", FeedScope.page(newPage)), parentId = workspace.hidden2),
            createBlock(BlockId.generate(), newPage, workspace.next("newBlock", FeedScope.page(newPage))),
        )
        // A conflict copy on a hidden page (A22): two devices of the owner edit the same text.
        val laptop = TestDevice()
        val phone = TestDevice()
        val contested = workspace.hiddenBlocks.first()
        server.service.push(listOf(laptop.operation(Change.BlockEditText(contested, workspace.next("laptop", hiddenPage), 2))))
        server.service.push(listOf(phone.operation(Change.BlockEditText(contested, workspace.next("phone", hiddenPage), 2))))
        // Schema changes outside the guests' closure, a rename with server follow-ups, others' grants.
        val hiddenType = FeedScope.type(workspace.hiddenType)
        server.ownerCommits(Change.TypeRename(workspace.hiddenType, workspace.next("typeRenamed", hiddenType)))
        server.grant(AccessCommand.SetTypeGrant(workspace.hiddenType, Subject.User(UserId("someone")), SchemaLevel.Edit, AccessLevel.View))
        server.share(workspace.hidden, Subject.User(UserId("someone")), AccessLevel.Edit)
    }

    /** Operations a collaborator might craft to probe or write hidden things (A35). */
    private fun craftedChanges(workspace: CanaryServerWorkspace): List<Change> {
        val hiddenBlock = workspace.hiddenBlocks.first()
        val hiddenColumn = FieldRef.Property(workspace.hiddenType, listOf(workspace.propertiesOf.getValue(workspace.hiddenType))).fieldKey
        val probe = DatabaseConfig(
            views = mapOf(
                ViewSlotId.generate() to ViewSlot.Saved(FractionalIndex("a0"), savedViewId = workspace.hiddenView),
                ViewSlotId.generate() to ViewSlot.Local(FractionalIndex("a1"), view = ViewConfig("probe", columns = mapOf(hiddenColumn to ColumnConfig(FractionalIndex("a0"), 100)))),
            ),
        )
        return listOf(
            Change.BlockEditText(hiddenBlock, "overwrite", 1),
            Change.PageRename(workspace.hidden, "probe"),
            createPage(workspace.hidden, "probe", parentId = workspace.shared),
            createPage(PageId.generate(), "probe", parentId = workspace.hidden),
            Change.PageMove(workspace.hidden2, workspace.shared, FractionalIndex("a8")),
            Change.PageMove(workspace.shared, workspace.hidden2, FractionalIndex("a8")),
            Change.ValueSet(workspace.hidden, ValuePath.of(PathSegment.Name("probe")), PropertyValue.Text("probe")),
            Change.TypeRename(workspace.hiddenType, "probe"),
            Change.SavedViewDelete(workspace.hiddenView),
            createBlock(BlockId.generate(), workspace.shared, renderDatabaseBlock(probe), key = "a9"),
            Change.PageCopyBlocks(workspace.hidden, workspace.shared),
            Change.BlockMove(hiddenBlock, workspace.shared, FractionalIndex("a6")),
            Change.PageAddType(workspace.shared, workspace.hiddenType),
            Change.PageDelete(workspace.hidden),
        )
    }

    private fun tamper(cursor: String): String = cursor.substring(0, 10) + (if (cursor[10] == 'A') 'B' else 'A') + cursor.substring(11)

    private companion object {
        val UUID = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
    }
}
