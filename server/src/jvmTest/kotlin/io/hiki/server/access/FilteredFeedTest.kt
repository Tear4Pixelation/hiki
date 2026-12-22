package io.hiki.server.access

import io.hiki.core.access.AccessCommand
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.CommandRefusalReason
import io.hiki.core.access.Subject
import io.hiki.core.access.UserId
import io.hiki.core.access.WorkspaceRole
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.operations.RejectionReason
import io.hiki.core.sync.FeedScope
import io.hiki.core.sync.PushResult
import io.hiki.server.AccessCommandResult
import io.hiki.server.LOCAL_OWNER_PRINCIPAL
import io.hiki.server.createBlock
import io.hiki.server.createPage
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The filtered row feed (docs/accounts.md A15, A18, A19, A21, G28), one behaviour per test. */
class FilteredFeedTest {
    private val root = PageId.generate()
    private val hidden = PageId.generate()
    private val shared = PageId.generate()
    private val sharedBlock = BlockId.generate()
    private val hiddenBlock = BlockId.generate()
    private val guest = "u:guest"
    private val guestSubject = Subject.User(UserId("guest"))

    private suspend fun AccessTestServer.workspace() {
        ownerCommits(
            createPage(root, "Root SECRET-ROOT"),
            createPage(hidden, "Hidden SECRET-HIDDEN", parentId = root),
            createPage(shared, "Shared page", parentId = hidden),
            createBlock(sharedBlock, shared, "shared text"),
            createBlock(hiddenBlock, hidden, "SECRET-BLOCK"),
        )
    }

    @Test
    fun aGuestReceivesExactlyTheSharedPageProjectedToTheTop() = timedTest {
        AccessTestServer().use { server ->
            server.workspace()
            server.share(shared, guestSubject, AccessLevel.View)
            val device = PrincipalDevice(server, guest)
            val text = device.feed()
            val lines = PrincipalDevice.lines(text)
            assertEquals(listOf(shared), lines.mapNotNull { it.page?.id })
            assertNull(lines.single { it.page != null }.page!!.parentId, "the hidden parent is projected away (A15)")
            assertEquals(listOf(sharedBlock), lines.mapNotNull { it.block?.id })
            for (secret in listOf("SECRET", root.value, hidden.value, hiddenBlock.value)) assertFalse(secret in text, "$secret leaked: $text")
            // The page and its values scope (A16 "Property access per share": a guest's default is Read).
            assertEquals(listOf("view", "view"), lines.mapNotNull { it.level }.map { it.level })
            assertFalse(lines.first().access!!.complete)
        }
    }

    @Test
    fun aGrantBackfillsAndARevokePurgesWithTheProjectionFollowing() = timedTest {
        AccessTestServer().use { server ->
            server.workspace()
            server.share(shared, guestSubject, AccessLevel.Edit)
            val device = PrincipalDevice(server, guest)
            device.feed()
            server.share(hidden, guestSubject, AccessLevel.View)
            val granted = PrincipalDevice.lines(device.feed())
            assertEquals(setOf(hidden, shared), granted.mapNotNull { it.page?.id }.toSet(), "backfill, and the shared page re-sent")
            assertEquals(hidden, granted.single { it.page?.id == shared }.page!!.parentId, "its parent is visible now")
            assertTrue(granted.any { it.block?.id == hiddenBlock })
            server.share(hidden, guestSubject, null)
            val revoked = PrincipalDevice.lines(device.feed())
            assertEquals(setOf(FeedScope.page(hidden), FeedScope.pageValues(hidden)), revoked.mapNotNull { it.remove?.scope }.toSet())
            assertNull(revoked.single { it.page?.id == shared }.page!!.parentId, "projected again")
            assertFalse(revoked.any { it.block != null })
        }
    }

    @Test
    fun aLevelChangeAloneReachesTheDevice() = timedTest {
        AccessTestServer().use { server ->
            server.workspace()
            server.share(shared, guestSubject, AccessLevel.View)
            val device = PrincipalDevice(server, guest)
            device.feed()
            server.share(shared, guestSubject, AccessLevel.Edit)
            val lines = PrincipalDevice.lines(device.feed())
            assertEquals(listOf("edit"), lines.mapNotNull { it.level?.level })
            assertTrue(lines.none { it.page != null || it.block != null }, "no rows: only the level changed")
            assertTrue(PrincipalDevice.lines(device.feed()).none { it.level != null }, "told once")
        }
    }

    @Test
    fun refusalsSayNotFoundOrReadOnlyAndNothingMore() = timedTest {
        AccessTestServer().use { server ->
            server.workspace()
            server.share(shared, guestSubject, AccessLevel.View)
            val device = PrincipalDevice(server, guest)
            val viewOnly = assertIs<PushResult.Rejected>(device.push(Change.BlockEditText(sharedBlock, "mine", 1)))
            assertEquals(RejectionReason.ReadOnly to "", viewOnly.reason to viewOnly.detail)
            val hiddenEdit = assertIs<PushResult.Rejected>(device.push(Change.BlockEditText(hiddenBlock, "mine", 1)))
            assertEquals(RejectionReason.NotFound to "", hiddenEdit.reason to hiddenEdit.detail)
            val missing = assertIs<PushResult.Rejected>(device.push(Change.BlockEditText(BlockId.generate(), "mine", 1)))
            assertEquals(hiddenEdit, missing, "hidden and missing read the same (A23)")
            server.share(shared, guestSubject, AccessLevel.Edit)
            // A page id that exists in a hidden scope reads like any impossible change (A19 (35)).
            val collision = assertIs<PushResult.Rejected>(device.push(createPage(hidden, "mine", parentId = shared)))
            assertEquals(RejectionReason.NotPossible to "", collision.reason to collision.detail)
            assertEquals(PushResult.Accepted, device.push(Change.BlockEditText(sharedBlock, "mine", 1)))
            assertFalse(hidden.value in device.received.toString() || "SECRET" in device.received)
            assertEquals(0, server.service.health().counters.footprintViolations)
        }
    }

    @Test
    fun accessCommandsAreAuthorized() = timedTest {
        AccessTestServer().use { server ->
            server.workspace()
            server.share(shared, guestSubject, AccessLevel.Edit)
            val onHidden = server.service.applyAccessCommand(guest, AccessCommand.SetEntry(hidden, guestSubject, AccessLevel.Full))
            assertEquals(AccessCommandResult.Refused(CommandRefusalReason.NotVisible), onHidden)
            val notFull = server.service.applyAccessCommand(guest, AccessCommand.SetEntry(shared, Subject.User(UserId("friend")), AccessLevel.View))
            assertEquals(AccessCommandResult.Refused(CommandRefusalReason.NeedsFullAccess), notFull)
            val member = server.service.applyAccessCommand(guest, AccessCommand.SetMember(UserId("guest"), WorkspaceRole.Admin))
            assertEquals(AccessCommandResult.Refused(CommandRefusalReason.NeedsWorkspaceAdmin), member)
            // Access survives a restart: the in-memory state is rebuilt from the tables.
            server.restart()
            assertEquals(setOf(FeedScope.page(shared)), server.service.visibilityOf(guest).scopes.filter { it.kind.storageName == "page" }.toSet())
        }
    }

    @Test
    fun nudgesGoOnlyToPrincipalsWhoSeeTheChange() = timedTest {
        AccessTestServer().use { server ->
            server.workspace()
            server.share(shared, guestSubject, AccessLevel.View)
            val guestNudges = server.service.subscribeNudges(guest)
            val ownerNudges = server.service.subscribeNudges(LOCAL_OWNER_PRINCIPAL)
            server.ownerCommits(Change.BlockEditText(hiddenBlock, "SECRET-2", 1))
            assertFalse(guestNudges.poll(), "a hidden edit nudges nobody who can't see it")
            assertTrue(ownerNudges.poll())
            server.ownerCommits(Change.BlockEditText(sharedBlock, "visible edit", 1))
            assertTrue(guestNudges.poll())
            server.share(hidden, guestSubject, AccessLevel.View)
            assertTrue(guestNudges.poll(), "a grant nudges")
            server.share(root, Subject.User(UserId("someone-else")), AccessLevel.View)
            assertFalse(guestNudges.poll(), "someone else's grant doesn't")
            guestNudges.close()
            ownerNudges.close()
        }
    }

    /** G28: a revoke and a new text landing between the snapshot and the statement's read are never sent. */
    @Test
    fun aFeedNeverUsesAnAccessSnapshotOtherThanTheStateItRead() = timedTest {
        AccessTestServer().use { server ->
            server.workspace()
            server.share(shared, guestSubject, AccessLevel.Edit)
            val device = PrincipalDevice(server, guest)
            device.feed()
            var injected = false
            server.service.beforeFeedRead = {
                if (!injected) {
                    injected = true
                    server.share(shared, guestSubject, null)
                    server.ownerCommits(Change.BlockEditText(sharedBlock, "WRITTEN-AFTER-REVOKE", 1))
                }
            }
            val text = device.feed()
            assertFalse("WRITTEN-AFTER-REVOKE" in text, text)
            assertEquals(setOf(FeedScope.page(shared), FeedScope.pageValues(shared)), PrincipalDevice.lines(text).mapNotNull { it.remove?.scope }.toSet())
            assertEquals(1, server.service.health().counters.staleAccessSnapshots)
        }
    }
}
