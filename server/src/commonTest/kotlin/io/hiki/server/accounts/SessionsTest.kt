package io.hiki.server.accounts

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** Sessions (accounts.md A3): lifetimes, rotation with reuse detection, revocation and its reasons, lists. */
class SessionsTest {
    private suspend fun AccountsHarness.lookup(session: NewSession, kind: SessionKind = session.kind) =
        accounts.sessions.authenticate(session.secret, kind, freshClient())

    private suspend fun AccountsHarness.signInBrowser(username: String): NewSession =
        assertIs<SignInResult.SignedIn>(accounts.signIn.signIn(username, GOOD_PASSWORD, freshClient(), "Firefox on Linux", null)).session

    /** An app session through the real exchange (A36). */
    private suspend fun AccountsHarness.appSession(user: User, browser: NewSession): NewSession {
        val verifier = "v".repeat(43)
        val challenge = base64Url.encode(io.hiki.server.crypto.sha256(verifier.encodeToByteArray()))
        val request = assertIs<AppRequestOpening.Opened>(
            accounts.appSignIn.open(challenge, "http://127.0.0.1:43123/callback", "jan-thinkpad", "s", null, freshClient()),
        ).request
        val redirect = assertIs<AppRedirect.To>(accounts.appSignIn.approve(request.id, authenticated(browser))).url
        val code = redirect.substringAfter("code=").substringBefore('&')
        return assertIs<AppTokenResult.Issued>(accounts.appSignIn.exchange(code, verifier, request.redirect, freshClient())).session.also {
            assertEquals(user.id, assertIs<SessionLookup.Valid>(lookup(it)).authenticated.userId)
        }
    }

    @Test
    fun browserSessionsIdleOutAfterSevenDaysAndEndAfterThirty() = accountsTest {
        val (admin, _) = firstAdmin()
        val (member, _) = member(admin, "mira")
        val session = signInBrowser("mira")
        clock.advance(6.days)
        assertIs<SessionLookup.Valid>(lookup(session), "use pushes the idle end forward")
        clock.advance(6.days)
        assertIs<SessionLookup.Valid>(lookup(session))
        repeat(3) {
            clock.advance(6.days)
            lookup(session)
        }
        val ended = assertIs<SessionLookup.Ended>(lookup(session), "30 days absolute, whatever the use")
        assertEquals(SessionEndReason.Expired, ended.reason)
        val idle = signInBrowser("mira")
        clock.advance(7.days + 1.seconds)
        assertEquals(SessionEndReason.Expired, assertIs<SessionLookup.Ended>(lookup(idle)).reason)
        assertEquals(member.id, accounts.userByUsername("mira")!!.id)
    }

    @Test
    fun adminBrowserSessionsIdleOutAfterTwelveHours() = accountsTest {
        firstAdmin()
        val session = signInBrowser("admin")
        clock.advance(11.hours)
        assertIs<SessionLookup.Valid>(lookup(session))
        clock.advance(12.hours + 1.seconds)
        assertEquals(SessionEndReason.Expired, assertIs<SessionLookup.Ended>(lookup(session)).reason)
    }

    @Test
    fun aSecretOnlyWorksAsItsOwnKind() = accountsTest {
        val (_, browser) = firstAdmin()
        assertEquals(SessionLookup.Unknown, lookup(browser, SessionKind.App), "a cookie secret is no bearer token")
        assertEquals(SessionLookup.Unknown, accounts.sessions.authenticate("not a session", SessionKind.Browser, freshClient()))
        assertEquals(SessionLookup.Unknown, accounts.sessions.authenticate("", SessionKind.Browser, freshClient()))
    }

    @Test
    fun rotationKeepsTheOldTokenForAMinuteThenItsUseRevokesTheSession() = accountsTest {
        val (admin, browser) = firstAdmin()
        val app = appSession(admin, browser)
        assertTrue(app.rotateAfter!! > clock.now() + 6.days)
        val rotated = accounts.sessions.rotate(assertIs<SessionLookup.Valid>(lookup(app)).authenticated)
        assertEquals(app.sessionId, rotated.sessionId)
        assertIs<SessionLookup.Valid>(lookup(app), "the old token works for 60 s (a lost response)")
        assertIs<SessionLookup.Valid>(lookup(rotated))
        clock.advance(61.seconds)
        assertIs<SessionLookup.Valid>(lookup(rotated))
        val theft = assertIs<SessionLookup.Ended>(lookup(app), "a rotated-away token after its grace: possible theft")
        assertEquals(SessionEndReason.PossibleTheft, theft.reason)
        assertEquals(SessionEndReason.PossibleTheft, assertIs<SessionLookup.Ended>(lookup(rotated)).reason, "the whole session ends")
        assertTrue(accounts.admin.auditEvents().any { it.action == "session.possibleTheft" && it.targetId == app.sessionId })
    }

    @Test
    fun everyRotatedAwayTokenIsRemembered() = accountsTest {
        val (admin, browser) = firstAdmin()
        val first = appSession(admin, browser)
        val second = accounts.sessions.rotate(assertIs<SessionLookup.Valid>(lookup(first)).authenticated)
        clock.advance(2.days)
        val third = accounts.sessions.rotate(assertIs<SessionLookup.Valid>(lookup(second)).authenticated)
        clock.advance(2.days)
        assertIs<SessionLookup.Valid>(lookup(third))
        assertEquals(SessionEndReason.PossibleTheft, assertIs<SessionLookup.Ended>(lookup(first)).reason, "two rotations back")
        assertIs<SessionLookup.Ended>(lookup(third))
    }

    @Test
    fun revokingFromAnotherDeviceNamesThatDevice() = accountsTest {
        val (admin, _) = firstAdmin()
        val phone = signInBrowser("admin")
        val laptop = assertIs<SignInResult.SignedIn>(accounts.signIn.signIn("admin", GOOD_PASSWORD, freshClient(), "Chrome on Windows", null)).session
        assertIs<SessionLookup.Valid>(lookup(phone), "cached as valid")
        accounts.sessions.revoke(phone.sessionId, SessionEndReason.RevokedByUser, Actor.Person(admin.id, laptop.sessionId), laptop.sessionId)
        val ended = assertIs<SessionLookup.Ended>(lookup(phone), "revocation evicts the cache at once")
        assertEquals(SessionEndReason.RevokedByUser, ended.reason)
        assertEquals("Chrome on Windows", ended.endedByDevice)
        assertEquals(clock.now(), ended.endedAt)
        accounts.sessions.explainEndedSessions = false
        val bare = assertIs<SessionLookup.Ended>(lookup(phone))
        assertFalse(bare.explained)
        assertNull(bare.endedByDevice)
    }

    @Test
    fun revocationsAreAnnouncedForTheSocketRegistry() = accountsTest {
        val (admin, browser) = firstAdmin()
        coroutineScope {
            val announced = async(start = CoroutineStart.UNDISPATCHED) { accounts.sessions.revocations.first() }
            accounts.sessions.revoke(browser.sessionId, SessionEndReason.RevokedByAdmin, Actor.Person(admin.id, null))
            assertEquals(browser.sessionId, announced.await())
        }
    }

    @Test
    fun listsShowLiveSessionsAndMarkTheCurrentOne() = accountsTest {
        val (admin, setup) = firstAdmin()
        val second = signInBrowser("admin")
        val third = signInBrowser("admin")
        accounts.sessions.revoke(third.sessionId, SessionEndReason.RevokedByUser, Actor.Person(admin.id, setup.sessionId))
        val listed = accounts.sessions.listFor(admin.id, currentSessionId = second.sessionId)
        assertEquals(setOf(setup.sessionId, second.sessionId), listed.map { it.sessionId }.toSet())
        assertEquals(listOf(second.sessionId), listed.filter { it.current }.map { it.sessionId })
        assertNull(accounts.sessions.liveSessionOf(admin.id, third.sessionId), "a revoked session reads as not found")
        val (member, _) = member(admin, "mira")
        assertNull(accounts.sessions.liveSessionOf(member.id, second.sessionId), "another user's session reads as not found")
        assertEquals(2, accounts.sessions.revokeAllOf(admin.id, SessionEndReason.RevokedByUser, Actor.Person(admin.id, null)))
        assertTrue(accounts.sessions.listFor(admin.id, null).isEmpty())
    }

    @Test
    fun maintenanceForgetsLongEndedSessions() = accountsTest {
        val (admin, setup) = firstAdmin()
        accounts.sessions.revoke(setup.sessionId, SessionEndReason.RevokedByUser, Actor.Person(admin.id, null))
        clock.advance(91.days)
        accounts.maintenance()
        assertEquals(SessionLookup.Unknown, lookup(setup))
    }

}
