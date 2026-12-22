package io.hiki.app.sync

import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValueType
import io.hiki.core.properties.TypeRegistry
import io.hiki.core.model.descriptionPageIdOf
import io.hiki.core.operations.Change
import io.hiki.core.operations.RejectionReason
import io.hiki.core.ordering.FractionalIndex
import io.hiki.storage.BlockedReason
import io.hiki.storage.SyncCredentials
import io.hiki.storage.SyncOverview
import io.hiki.storage.SyncPhase
import io.hiki.storage.SyncStatus
import io.hiki.storage.overview
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Instant

/** The sync indicator's states and texts (docs/ui-sync.md). */
class SyncPresentationTest {
    private val desktopTarget = SyncTarget("http://127.0.0.1:18741", SyncCredentials.Bearer("token"))
    private val webTarget = SyncTarget("http://127.0.0.1:18741", SyncCredentials.BrowserSession(), signInUrl = "/login")
    private val syncedAt = Instant.fromEpochMilliseconds(1_000_000)

    @Test
    fun indicatorFollowsTheSyncPhase() {
        fun indicator(status: SyncStatus) = SessionSync.detailsFor(status, desktopTarget).indicator
        assertEquals(SyncIndicator.Syncing, indicator(SyncStatus()), "before the first sync")
        assertEquals(SyncIndicator.Synced, indicator(SyncStatus(lastSyncedAt = syncedAt)))
        assertEquals(SyncIndicator.Syncing, indicator(SyncStatus(lastSyncedAt = syncedAt, pendingOperations = 2)))
        assertEquals(SyncIndicator.Syncing, indicator(SyncStatus(phase = SyncPhase.Syncing)))
        assertEquals(SyncIndicator.Offline, indicator(SyncStatus(phase = SyncPhase.Retrying("Connection refused", syncedAt))))
        assertEquals(SyncIndicator.Problem, indicator(SyncStatus(phase = SyncPhase.Blocked(BlockedReason.ServerTooOld))))
    }

    /** A retry while the server can't be reached stays offline; only an attempt that reaches the server shows syncing. */
    @Test
    fun aRetryWhileUnreachableStaysOffline() {
        fun indicator(status: SyncStatus) = SessionSync.detailsFor(status, desktopTarget).indicator
        val failure = SyncPhase.Retrying("Connection refused", syncedAt)
        val retrying = SyncStatus(phase = SyncPhase.Syncing, pendingOperations = 3, lastSyncedAt = syncedAt, unreachable = failure)
        assertEquals(SyncIndicator.Offline, indicator(retrying))
        assertEquals("Can't reach the server: Connection refused", SessionSync.detailsFor(retrying, desktopTarget).problem)
        assertEquals(SyncOverview.Offline(3, syncedAt, syncedAt, "Connection refused"), retrying.overview())
        // The server answered: syncing and synced as usual.
        assertEquals(SyncIndicator.Syncing, indicator(retrying.copy(unreachable = null)))
        assertEquals(SyncIndicator.Synced, indicator(SyncStatus(lastSyncedAt = syncedAt)))
        // A stop (signed out) is shown whatever was offline before.
        assertEquals(SyncIndicator.Problem, indicator(retrying.copy(phase = SyncPhase.Blocked(BlockedReason.Unauthorized))))
    }

    @Test
    fun detailsCarryCountsAndTheProblem() {
        val offline = SessionSync.detailsFor(
            SyncStatus(phase = SyncPhase.Retrying("Connection refused", syncedAt), pendingOperations = 3, rejectedOperations = 1, lastSyncedAt = syncedAt),
            desktopTarget,
        )
        assertEquals(3, offline.pendingChanges)
        assertEquals(1, offline.unsavedChanges)
        assertEquals("http://127.0.0.1:18741", offline.serverUrl)
        assertEquals("Can't reach the server: Connection refused", offline.problem)
        assertNull(SessionSync.detailsFor(SyncStatus(lastSyncedAt = syncedAt), desktopTarget).problem)
    }

    @Test
    fun onlyTheWebCanSignInAgain() {
        val signedOut = SyncStatus(phase = SyncPhase.Blocked(BlockedReason.Unauthorized))
        val web = SessionSync.detailsFor(signedOut, webTarget)
        assertTrue(web.canSignIn)
        assertEquals("You were signed out of the server. Sign in again to keep syncing.", web.problem)
        val desktop = SessionSync.detailsFor(signedOut, desktopTarget)
        assertFalse(desktop.canSignIn)
        assertEquals("The server did not accept this device's access token.", desktop.problem)
    }

    @Test
    fun unsavedChangesAreDescribedWithTitles() {
        val pageId = PageId.generate()
        val titleOf: (PageId) -> String? = { id -> if (id == pageId) "Design" else null }
        assertEquals("“Design” renamed to “Design v2”", UnsavedChanges.describe(Change.PageRename(pageId, "Design v2"), titleOf))
        assertEquals("“Design” moved to the trash", UnsavedChanges.describe(Change.PageDelete(pageId), titleOf))
        assertEquals(
            "New page “Notes”",
            UnsavedChanges.describe(Change.PageCreate(PageId.generate(), null, FractionalIndex.between(null, null), "Notes"), titleOf),
        )
        assertEquals("“Untitled” moved", UnsavedChanges.describe(Change.PageMove(PageId.generate(), null, FractionalIndex.between(null, null)), titleOf))
        // A type's description (ui-types.md T1): named by its type, not as an "Untitled" page.
        val book = TypeId.generate()
        val bookDescription = descriptionPageIdOf(book)
        val typeOf: (PageId) -> String? = { id -> if (id == bookDescription) "Book" else null }
        val first = FractionalIndex.between(null, null)
        assertEquals(
            "The description of type “Book” was changed",
            UnsavedChanges.describe(Change.BlockCreate(BlockId.generate(), bookDescription, first, "A book I own"), titleOf, typeOf),
        )
        assertEquals(
            "The description of type “Book” was changed",
            UnsavedChanges.describe(Change.TypeCreateDescription(book, bookDescription), titleOf, typeOf),
        )
        assertEquals(
            "The description of type “Book” was copied",
            UnsavedChanges.describe(Change.PageCopyBlocks(bookDescription, PageId.generate()), titleOf, typeOf),
        )
        assertEquals("you no longer have access to the page, or it no longer exists", UnsavedChanges.reasonText(RejectionReason.NotFound, "notFound"))
        assertEquals("the server refused it (somethingNew)", UnsavedChanges.reasonText(null, "somethingNew"))
    }

    @Test
    fun subpropertyAndPreviewNameChangesAreNamed() {
        val titleOf: (PageId) -> String? = { null }
        val book = TypeId.generate()
        val ka = PropertyDefinition(PropertyId.generate(), book, "ka", ValueType.Group, position = FractionalIndex.between(null, null))
        val num = PropertyDefinition(PropertyId.generate(), book, "num", ValueType.Text, position = FractionalIndex.between(null, null), parentId = ka.id)
        val registry = TypeRegistry(listOf(TypeDefinition(book, "Book")), listOf(ka, num))
        val create = Change.PropertyCreateChild(PropertyId.generate(), ka.id, "issued", ValueType.Date, position = FractionalIndex.between(null, null))
        assertEquals("Subproperty “issued” added to “Book”", UnsavedChanges.describe(create, titleOf, registry = registry))
        assertEquals("Subproperty “issued” added", UnsavedChanges.describe(create, titleOf))
        val rename = Change.PropertySetPreviewName(num.id, "KA number")
        assertEquals("Preview name of “ka.num” changed", UnsavedChanges.describe(rename, titleOf, registry = registry))
        assertEquals("A preview name was changed", UnsavedChanges.describe(rename, titleOf))
    }
}
