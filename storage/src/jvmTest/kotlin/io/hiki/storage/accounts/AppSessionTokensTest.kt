package io.hiki.storage.accounts

import io.hiki.core.accounts.RotateResponse
import io.hiki.core.accounts.SessionEndReasons
import io.hiki.core.accounts.SessionEndedBody
import io.hiki.storage.SyncTransportException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** Rotation and reuse detection of app session tokens (A3, M8.4b). */
class AppSessionTokensTest {
    private class ManualClock(var now: Instant) : Clock {
        override fun now(): Instant = now
    }

    /** Records every save and clear, and what was stored when. */
    private class RecordingPersistence : AppSessionPersistence {
        val events = ArrayList<String>()
        var stored: AppSessionRecord? = null

        override suspend fun save(record: AppSessionRecord) {
            events += "save:${record.token}"
            stored = record
        }

        override suspend fun clear() {
            events += "clear"
            stored = null
        }
    }

    private val start = Instant.fromEpochMilliseconds(1_000_000)

    private fun record(token: String, rotateAfter: Instant) =
        AppSessionRecord(token, "session-1", rotateAfter.toEpochMilliseconds(), (rotateAfter + (90 * 86_400).seconds).toEpochMilliseconds(), "user-1", "jan")

    @Test
    fun tokenIsUsedAsIsBeforeRotateAfter() = runTest {
        val clock = ManualClock(start)
        var rotations = 0
        val tokens = AppSessionTokens({ rotations++; error("must not rotate") }, RecordingPersistence(), record("old", start + 10.seconds), clock)
        assertEquals("old", tokens.currentToken())
        assertEquals(0, rotations)
    }

    @Test
    fun rotatedTokenIsPersistedBeforeItIsUsedAndTheOldOneIsNeverHandedOutAgain() = runTest {
        val clock = ManualClock(start + 20.seconds)
        val persistence = RecordingPersistence()
        val usedTokens = ArrayList<String>()
        val tokens = AppSessionTokens(
            rotate = { presented ->
                usedTokens += "rotate-with:$presented"
                AccountApiResult.Success(RotateResponse("new", (clock.now + (7 * 86_400).seconds).toEpochMilliseconds(), 0))
            },
            persistence = persistence,
            initial = record("old", start),
            clock = clock,
        )
        val token = tokens.currentToken()
        assertEquals("new", token)
        // The new token was durable before currentToken returned it.
        assertEquals(listOf("save:new"), persistence.events)
        assertEquals("new", persistence.stored?.token)
        assertEquals(listOf("rotate-with:old"), usedTokens)
        // Seconds and days later: still the new one, never "old" again, and no second rotation before its rotateAfter.
        clock.now += 61.seconds
        assertEquals("new", tokens.currentToken())
        assertEquals(1, usedTokens.size)
    }

    @Test
    fun concurrentRequestsDuringARotationShareOneRotation() = runTest {
        val clock = ManualClock(start + 1.seconds)
        val gate = CompletableDeferred<Unit>()
        var rotations = 0
        val tokens = AppSessionTokens(
            rotate = {
                rotations++
                gate.await()
                AccountApiResult.Success(RotateResponse("new", (clock.now + (7 * 86_400).seconds).toEpochMilliseconds(), 0))
            },
            persistence = RecordingPersistence(),
            initial = record("old", start),
            clock = clock,
        )
        val requests = (1..5).map { async { tokens.currentToken() } }
        gate.complete(Unit)
        assertEquals(List(5) { "new" }, requests.awaitAll())
        assertEquals(1, rotations)
    }

    @Test
    fun aLostRotateResponseKeepsTheOldTokenAndRetriesWithinTheGrace() = runTest {
        val clock = ManualClock(start + 1.seconds)
        val answers = ArrayDeque<AccountApiResult<RotateResponse>>(
            listOf(
                AccountApiResult.Unreachable("connection reset"),
                AccountApiResult.Success(RotateResponse("new", (start + (7 * 86_400).seconds).toEpochMilliseconds(), 0)),
            ),
        )
        val presented = ArrayList<String>()
        val tokens = AppSessionTokens(
            rotate = { token -> presented += token; answers.removeFirst() },
            persistence = RecordingPersistence(),
            initial = record("old", start),
            clock = clock,
            rotationRetryDelay = 15.seconds,
        )
        assertEquals("old", tokens.currentToken())
        // Before the retry delay: no new attempt.
        clock.now += 5.seconds
        assertEquals("old", tokens.currentToken())
        assertEquals(1, presented.size)
        // 16 s after the lost response, well inside the server's 60 s grace: rotated with the old token.
        clock.now += 11.seconds
        assertEquals("new", tokens.currentToken())
        assertEquals(listOf("old", "old"), presented)
    }

    @Test
    fun reuseDetectedByTheServerSignsOutWithPossibleTheft() = runTest {
        val clock = ManualClock(start)
        val persistence = RecordingPersistence()
        val tokens = AppSessionTokens({ error("no rotation") }, persistence, record("current", start + 1000.seconds), clock)
        persistence.stored = record("current", start + 1000.seconds)
        tokens.onUnauthorized("current", SessionEndedBody(reason = SessionEndReasons.POSSIBLE_THEFT, endedAt = 123))
        val state = assertIs<AppSessionState.SignedOut>(tokens.state.value)
        assertEquals(SessionEndReasons.POSSIBLE_THEFT, state.ended?.reason)
        assertNull(persistence.stored)
        val ended = assertFailsWith<SyncTransportException.SessionEnded> { tokens.currentToken() }
        assertEquals(SessionEndReasons.POSSIBLE_THEFT, ended.reason)
    }

    @Test
    fun rotationAnsweredSessionRevokedSignsOut() = runTest {
        val clock = ManualClock(start + 1.seconds)
        val tokens = AppSessionTokens(
            rotate = { AccountApiResult.SessionEnded(SessionEndedBody(reason = SessionEndReasons.REVOKED_BY_USER, endedByDevice = "Firefox on Linux")) },
            persistence = RecordingPersistence(),
            initial = record("old", start),
            clock = clock,
        )
        val ended = assertFailsWith<SyncTransportException.SessionEnded> { tokens.currentToken() }
        assertEquals(SessionEndReasons.REVOKED_BY_USER, ended.reason)
        assertEquals("Firefox on Linux", ended.endedByDevice)
    }

    @Test
    fun aBare401ForAStaleTokenDoesNotEndTheCurrentSession() = runTest {
        val tokens = AppSessionTokens({ error("no rotation") }, RecordingPersistence(), record("current", start + 1000.seconds), ManualClock(start))
        tokens.onUnauthorized("an-older-token", ended = null)
        assertIs<AppSessionState.SignedIn>(tokens.state.value)
        tokens.onUnauthorized("current", ended = null)
        val state = assertIs<AppSessionState.SignedOut>(tokens.state.value)
        assertNull(state.ended?.reason)
    }

    @Test
    fun signingInAgainStoresFirstThenUses() = runTest {
        val persistence = RecordingPersistence()
        val tokens = AppSessionTokens({ error("no rotation") }, persistence, initial = null, ManualClock(start))
        assertFailsWith<SyncTransportException.SessionEnded> { tokens.currentToken() }
        tokens.signIn(record("fresh", start + 1000.seconds))
        assertEquals(listOf("save:fresh"), persistence.events)
        assertEquals("fresh", tokens.currentToken())
        assertTrue(tokens.state.value is AppSessionState.SignedIn)
        assertTrue("fresh" !in tokens.state.value.toString())
    }
}
