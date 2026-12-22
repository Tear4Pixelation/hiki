package io.hiki.app.accounts

import io.hiki.app.sync.SyncTarget
import io.hiki.storage.SyncCredentials
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * docs/web-load-perf.md P7: the remembered workspace prepared during the account check is handed to the session only
 * when `/me` confirms the same signed-in account; otherwise it is closed unused and never handed out.
 */
class StartPreparationTest {
    private val serverKey = "web"
    private val databaseName = "client-web-w1.db"

    private fun slot(accountKey: String, userId: String, signedOut: Boolean = false) = RegisteredAccountSlot(
        accountKey = accountKey,
        account = RegisteredAccount(userId = userId, username = userId, displayName = userId, serverRole = "member"),
        signedOut = if (signedOut) SignedOutRecord(noticedAt = 1) else null,
        workspaces = listOf(RegisteredWorkspace(id = "w1", name = "Big", relation = "member", databaseName = databaseName)),
        lastOpenedWorkspaceId = "w1",
    )

    private fun state(vararg slots: RegisteredAccountSlot, lastAccount: String = "anna", removed: List<String> = emptyList()) = AccountRegistryState(
        servers = listOf(RegisteredServer(serverKey = serverKey, origin = "http://localhost", kind = ServerKinds.WEB, mode = "hosted", slots = slots.toList())),
        lastOpenedServerKey = serverKey,
        lastOpenedAccountKey = lastAccount,
        removedDatabaseNames = removed,
    )

    private val target = SyncTarget("http://localhost", SyncCredentials.BrowserSession())

    private fun opening(accountKey: String = "anna", database: String = databaseName, synced: Boolean = true) =
        WorkspaceOpening(serverKey, "w1", "Big", database, if (synced) target else null, accountKey)

    /** A prepared "store" that records whether it was closed. */
    private class Prepared {
        var closed = 0
    }

    private fun preparation(remembered: RememberedStart, prepared: Prepared) =
        StartPreparation(remembered, CompletableDeferred(prepared)) { it.closed++ }

    @Test
    fun onlyARememberedSignedInAccountsShownWorkspaceIsPrepared() {
        assertEquals(RememberedStart("anna", "u-anna", databaseName), RememberedStart.of(state(slot("anna", "u-anna")), serverKey))
        assertNull(RememberedStart.of(state(slot("anna", "u-anna", signedOut = true)), serverKey), "signed out")
        assertNull(RememberedStart.of(state(slot("anna", "u-anna"), removed = listOf(databaseName)), serverKey), "a removed database")
        assertNull(RememberedStart.of(state(slot("anna", "u-anna")).copy(retiredAccountKeys = listOf("anna")), serverKey), "a retired account")
        assertNull(RememberedStart.of(state(slot("anna", "u-anna")).copy(lastOpenedAccountKey = null), serverKey), "no remembered account")
        assertNull(RememberedStart.of(state(slot("anna", "u-anna")), "other-server"), "another server")
    }

    @Test
    fun theSameConfirmedAccountGetsThePreparedStore() = runTest {
        val prepared = Prepared()
        val preparation = preparation(RememberedStart("anna", "u-anna", databaseName), prepared)
        assertSame(prepared, preparation.take(opening(), state(slot("anna", "u-anna"))))
        assertEquals(0, prepared.closed)
        // Only once.
        assertNull(preparation.take(opening(), state(slot("anna", "u-anna"))))
    }

    @Test
    fun aDifferentAccountDiscardsItUnused() = runTest {
        val prepared = Prepared()
        val preparation = preparation(RememberedStart("anna", "u-anna", databaseName), prepared)
        // `/me` answered Ben: the start opens Ben's workspace (another account key and database).
        val afterMe = state(slot("anna", "u-anna", signedOut = true), slot("ben", "u-ben"), lastAccount = "ben")
        assertNull(preparation.take(opening(accountKey = "ben", database = "client-web-b1.db"), afterMe))
        assertEquals(1, prepared.closed)
        assertTrue(preparation.isFinished)
        // The same slot now holding another user (the cookie's) is no confirmation either.
        val reused = Prepared()
        val sameKey = preparation(RememberedStart("anna", "u-anna", databaseName), reused)
        assertNull(sameKey.take(opening(), state(slot("anna", "u-ben"))))
        assertEquals(1, reused.closed)
    }

    @Test
    fun signedOutDiscardsItUnused() = runTest {
        val prepared = Prepared()
        val preparation = preparation(RememberedStart("anna", "u-anna", databaseName), prepared)
        // `/me` answered "signed out": the slot is marked, and its workspace opens without a sync target (today's path).
        assertNull(preparation.take(opening(synced = false), state(slot("anna", "u-anna", signedOut = true))))
        assertEquals(1, prepared.closed)
        // Discarding again closes nothing twice.
        preparation.discard()
        assertEquals(1, prepared.closed)
    }

    @Test
    fun aTimedOutCheckKeepsTodaysOfflineStartOnThePreparedStore() = runTest {
        // `/me` didn't answer: the registry is as it was, and the start opens the remembered workspace (offline).
        val prepared = Prepared()
        val preparation = preparation(RememberedStart("anna", "u-anna", databaseName), prepared)
        assertSame(prepared, preparation.take(opening(), state(slot("anna", "u-anna"))))
    }

    @Test
    fun aFailedPreparationOpensTodaysWay() = runTest {
        val failed = StartPreparation<Prepared>(RememberedStart("anna", "u-anna", databaseName), CompletableDeferred<Prepared?>().apply { complete(null) }) { error("nothing to close") }
        assertNull(failed.take(opening(), state(slot("anna", "u-anna"))))
        val thrown = CompletableDeferred<Prepared?>().apply { completeExceptionally(IllegalStateException("worker failed")) }
        assertNull(StartPreparation(RememberedStart("anna", "u-anna", databaseName), thrown) { error("nothing to close") }.take(opening(), state(slot("anna", "u-anna"))))
    }
}
