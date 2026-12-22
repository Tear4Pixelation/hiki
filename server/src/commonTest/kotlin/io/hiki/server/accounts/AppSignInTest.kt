package io.hiki.server.accounts

import io.hiki.server.crypto.sha256
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** App sign-in through the browser with PKCE (accounts.md A36; RFC 7636, RFC 8252). */
class AppSignInTest {
    private val verifier = "dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"
    private val challenge = base64Url.encode(sha256(verifier.encodeToByteArray()))
    private val loopback = "http://127.0.0.1:43123/callback"

    @Test
    fun theRfc7636ExampleChallengeMatches() {
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", challenge, "RFC 7636 Appendix B")
    }

    private suspend fun AccountsHarness.approvedCode(browser: NewSession, redirect: String = loopback, state: String? = "xyz"): Pair<AppRequest, String> {
        val request = assertIs<AppRequestOpening.Opened>(accounts.appSignIn.open(challenge, redirect, "jan-thinkpad", state, "Admin", freshClient())).request
        val url = assertIs<AppRedirect.To>(accounts.appSignIn.approve(request.id, authenticated(browser))).url
        assertTrue(url.startsWith("$redirect?code="), url)
        if (state != null) assertTrue(url.endsWith("&state=$state"), url)
        return request to url.substringAfter("code=").substringBefore('&')
    }

    @Test
    fun aVerifiedCodeBecomesAnAppSession() = accountsTest {
        val (admin, browser) = firstAdmin()
        val (request, code) = approvedCode(browser)
        assertEquals("admin", request.loginHint, "login_hint is normalized")
        assertEquals(AppCallbackKind.Loopback, request.callbackKind)
        val issued = assertIs<AppTokenResult.Issued>(accounts.appSignIn.exchange(code, verifier, loopback, freshClient()))
        assertEquals(admin.id, issued.user.id)
        assertEquals(SessionKind.App, issued.session.kind)
        val session = assertIs<SessionLookup.Valid>(accounts.sessions.authenticate(issued.session.secret, SessionKind.App, freshClient())).authenticated
        assertEquals("jan-thinkpad", session.session.deviceName)
        assertNull(accounts.appSignIn.request(request.id), "a request is used once")
        assertEquals(
            AppTokenResult.Failed(Refused(AuthRefusal.InvalidGrant)),
            accounts.appSignIn.exchange(code, verifier, loopback, freshClient()),
            "a code is used once",
        )
    }

    @Test
    fun aWrongVerifierOrRedirectBurnsTheCode() = accountsTest {
        val (_, browser) = firstAdmin()
        val invalid = AppTokenResult.Failed(Refused(AuthRefusal.InvalidGrant))
        val (_, first) = approvedCode(browser)
        assertEquals(invalid, accounts.appSignIn.exchange(first, "x".repeat(43), loopback, freshClient()))
        assertEquals(invalid, accounts.appSignIn.exchange(first, verifier, loopback, freshClient()), "the code is gone after one wrong attempt")
        val (_, second) = approvedCode(browser)
        assertEquals(invalid, accounts.appSignIn.exchange(second, verifier, "http://127.0.0.1:43124/callback", freshClient()))
        val (_, third) = approvedCode(browser)
        assertEquals(invalid, accounts.appSignIn.exchange(third, "short", loopback, freshClient()), "not a verifier")
        assertEquals(invalid, accounts.appSignIn.exchange("no such code", verifier, loopback, freshClient()))
    }

    @Test
    fun codesLastSixtySecondsAndRequestsTenMinutes() = accountsTest {
        val (_, browser) = firstAdmin()
        val (_, code) = approvedCode(browser)
        clock.advance(61.seconds)
        assertEquals(AppTokenResult.Failed(Refused(AuthRefusal.InvalidGrant)), accounts.appSignIn.exchange(code, verifier, loopback, freshClient()))
        val request = assertIs<AppRequestOpening.Opened>(accounts.appSignIn.open(challenge, loopback, "jan-thinkpad", null, null, freshClient())).request
        clock.advance(10.minutes + 1.seconds)
        assertNull(accounts.appSignIn.request(request.id))
        assertEquals(AppRedirect.Expired, accounts.appSignIn.approve(request.id, authenticated(browser)))
        assertEquals(AppRedirect.Expired, accounts.appSignIn.cancel(request.id))
    }

    @Test
    fun cancelTellsTheAppAccessWasDenied() = accountsTest {
        firstAdmin()
        val request = assertIs<AppRequestOpening.Opened>(accounts.appSignIn.open(challenge, "io.hiki:/callback", "Pixel 8", "a b", null, freshClient())).request
        assertEquals(AppCallbackKind.CustomScheme, request.callbackKind)
        assertEquals(AppRedirect.To("io.hiki:/callback?error=access_denied&state=a%20b"), accounts.appSignIn.cancel(request.id))
    }

    @Test
    fun onlyTheThreeCallbackKindsAreAccepted() = accountsTest {
        firstAdmin()
        val accepted = listOf(loopback, "http://[::1]:50000/callback", "io.hiki:/callback", "$TEST_ORIGIN/app-callback")
        for (redirect in accepted) {
            assertIs<AppRequestOpening.Opened>(accounts.appSignIn.open(challenge, redirect, "device", null, null, freshClient()), redirect)
        }
        val refused = listOf(
            "http://localhost:43123/callback", "http://127.0.0.1/callback", "http://127.0.0.1:80/callback",
            "http://127.0.0.1:43123/other", "http://127.0.0.1:43123/callback?x=1", "https://127.0.0.1:43123/callback",
            "https://evil.example/app-callback", "$TEST_ORIGIN/app-callback/", "io.hiki:/other", "io.evil:/callback",
            "http://192.168.1.2:43123/callback", "javascript:alert(1)", "",
        )
        for (redirect in refused) {
            assertEquals(AppRequestOpening.Invalid, accounts.appSignIn.open(challenge, redirect, "device", null, null, freshClient()), redirect)
        }
        for (badChallenge in listOf("", "short", challenge + "A", challenge.dropLast(1) + "=", challenge.dropLast(1) + "+")) {
            assertEquals(AppRequestOpening.Invalid, accounts.appSignIn.open(badChallenge, loopback, "device", null, null, freshClient()), badChallenge)
        }
        assertEquals(AppRequestOpening.Invalid, accounts.appSignIn.open(challenge, loopback, "device", "s".repeat(257), null, freshClient()), "state too long")
        val unnamed = assertIs<AppRequestOpening.Opened>(accounts.appSignIn.open(challenge, loopback, "\u0007", null, null, freshClient())).request
        assertEquals("Hiki app", unnamed.deviceName)
    }

    @Test
    fun theConfirmPageAllowsExactlyTheCallbackAsFormAction() = accountsTest {
        firstAdmin()
        fun source(redirect: String) = accounts.appSignIn.formActionSource(
            (kotlinx.coroutines.runBlocking { accounts.appSignIn.open(challenge, redirect, "device", null, null, freshClient()) } as AppRequestOpening.Opened).request,
        )
        assertEquals("http://127.0.0.1:43123", source(loopback))
        assertEquals("http://[::1]:50000", source("http://[::1]:50000/callback"))
        assertEquals("io.hiki:", source("io.hiki:/callback"))
        assertNull(source("$TEST_ORIGIN/app-callback"), "the App Link is same-origin")
    }

    @Test
    fun aDisabledUserCantExchangeACode() = accountsTest {
        val (admin, _) = firstAdmin()
        val (member, memberBrowser) = member(admin, "mira")
        val (_, code) = approvedCode(memberBrowser)
        accounts.admin.setDisabled(member.id, true, Actor.Person(admin.id, null))
        assertEquals(AppTokenResult.Failed(Refused(AuthRefusal.InvalidGrant)), accounts.appSignIn.exchange(code, verifier, loopback, freshClient()))
    }
}
