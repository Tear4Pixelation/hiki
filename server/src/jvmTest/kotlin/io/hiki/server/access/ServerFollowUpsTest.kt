package io.hiki.server.access

import io.hiki.core.access.AccessCommand
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.SchemaLevel
import io.hiki.core.databases.DatabaseConfig
import io.hiki.core.databases.StoredCode
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.ViewSlot
import io.hiki.core.databases.ViewSlotId
import io.hiki.core.databases.parseDatabaseBlock
import io.hiki.core.databases.renderDatabaseBlock
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.operations.RejectionReason
import io.hiki.core.operations.bulkMarkOf
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.sync.PushResult
import io.hiki.server.createBlock
import io.hiki.server.createPage
import io.hiki.server.sync.replicaState
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Server-side rename follow-ups (A22, proposed (39)) and `BulkIntact` on the server (A22, proposed (38)). */
class ServerFollowUpsTest {
    private val assessment = TypeId.generate()
    private val grade = PropertyId.generate()
    private val visible = PageId.generate()
    private val hidden = PageId.generate()
    private val visibleFormula = BlockId.generate()
    private val hiddenFormula = BlockId.generate()
    private val hiddenDatabase = BlockId.generate()
    private val slot = ViewSlotId.generate()
    private val editor = "u:editor"
    private val editorSubject = LeakPrincipals.user(editor)

    private suspend fun AccessTestServer.setUp() {
        val config = DatabaseConfig(views = mapOf(slot to ViewSlot.Local(FractionalIndex("a0"), view = ViewConfig("Table", query = StoredCode("pages(Assessment).where(it.grade < 3)")))))
        ownerCommits(
            Change.TypeCreate(assessment, "Assessment"),
            Change.PropertyCreate(grade, assessment, "grade", ValueType.Number, position = FractionalIndex("a0")),
            createPage(visible, "Visible"),
            createPage(hidden, "Hidden"),
            createBlock(visibleFormula, visible, "Mean {= pages(Assessment).avg(it.grade) } here"),
            createBlock(hiddenFormula, hidden, "Max {= pages(Assessment).max(it.grade) } there"),
            createBlock(hiddenDatabase, hidden, renderDatabaseBlock(config), key = "a1"),
            Change.PageAddType(visible, assessment),
            Change.PageAddType(hidden, assessment),
        )
        share(visible, editorSubject, AccessLevel.Edit)
        grant(AccessCommand.SetTypeGrant(assessment, editorSubject, SchemaLevel.Edit, AccessLevel.None))
    }

    @Test
    fun aRenameByAnAuthorWhoCantSeeEveryTargetIsFollowedUpByTheServer() = timedTest {
        AccessTestServer().use { server ->
            server.setUp()
            val device = PrincipalDevice(server, editor)
            device.feed()
            // The editor renames with its own rewrite of the target it sees (the device's step 1, D12.4).
            assertEquals(
                PushResult.Accepted,
                device.push(Change.PropertyRename(grade, "score"), Change.BlockEditText(visibleFormula, "Mean {= pages(Assessment).avg(it.score) } here", 1)),
            )
            val state = server.service.replicaState()
            assertEquals("Max {= pages(Assessment).max(it.score) } there", state.blocks.single { it.id == hiddenFormula }.text)
            val query = (parseDatabaseBlock(state.blocks.single { it.id == hiddenDatabase }.text)!!.views.getValue(slot) as ViewSlot.Local).view.query.text
            assertEquals("pages(Assessment).where(it.score < 3)", query)
            assertEquals("Mean {= pages(Assessment).avg(it.score) } here", state.blocks.single { it.id == visibleFormula }.text, "the author's own rewrite is left alone")
            val followUps = server.service.operationLog(0, 1_000).filter { it.operation.deviceId == server.service.serverDeviceId }
            assertEquals(1, followUps.size, "one server operation, in the same commit")
            assertTrue(server.service.health().counters.renameFollowUps >= 2)
            // The author receives nothing of the hidden targets.
            val text = device.feed()
            assertFalse(hiddenFormula.value in text || hiddenDatabase.value in text || "there" in text, text)
        }
    }

    @Test
    fun bulkIntactIsCheckedOnTheServerOverRowsTheAuthorCantSee() = timedTest {
        AccessTestServer().use { server ->
            server.setUp()
            val device = PrincipalDevice(server, editor)
            device.feed()
            // A bulk change by the schema editor reaches the hidden page's value too (A16).
            val fill = device.device.operation(Change.PropertyFillMissing(grade, PropertyValue.Number("2")))
            assertEquals(PushResult.Accepted, device.pushOperation(fill))
            val mark = bulkMarkOf(fill.operationId, 0)
            val gradePath = ValuePath.of(PathSegment.Property(grade))
            assertEquals(2, server.service.replicaState().values.count { it.bulkMark == mark })
            // Someone edits the hidden row since: a normal undo is refused; the device couldn't have known.
            server.ownerCommits(Change.ValueSet(hidden, gradePath, PropertyValue.Number("5"), baseVersion = 1))
            val refused = assertIs<PushResult.Rejected>(device.push(Change.ValueRevertBulk(mark, intact = true)))
            assertEquals(RejectionReason.UndoConflict to "", refused.reason to refused.detail)
            // "Undo anyway" reverts the rows still marked: the visible page's value, not the edited hidden one.
            assertEquals(PushResult.Accepted, device.push(Change.ValueRevertBulk(mark)))
            val values = server.service.replicaState().values.filter { it.path == gradePath }
            assertEquals(PropertyValue.Number("5"), values.single { it.pageId == hidden }.value)
            assertTrue(values.none { it.pageId == visible && !it.deleted && it.value == PropertyValue.Number("2") })
        }
    }

    @Test
    fun anIntactBulkChangeIsUndoneNormally() = timedTest {
        AccessTestServer().use { server ->
            server.setUp()
            val device = PrincipalDevice(server, editor)
            val fill = device.device.operation(Change.PropertyFillMissing(grade, PropertyValue.Number("2")))
            assertEquals(PushResult.Accepted, device.pushOperation(fill))
            assertEquals(PushResult.Accepted, device.push(Change.ValueRevertBulk(bulkMarkOf(fill.operationId, 0), intact = true)))
        }
    }
}
