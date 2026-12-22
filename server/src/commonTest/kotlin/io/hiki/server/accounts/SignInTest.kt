package io.hiki.server.accounts

import io.hiki.server.crypto.Argon2Cost
import io.hiki.server.crypto.Base32
import io.hiki.server.crypto.PhcString
import io.hiki.server.crypto.Totp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/** Sign-in, its limits and refusals, the second step, re-authentication and password changes (accounts.md A1–A4, A31). */
class SignInTest {
    private suspend fun AccountsHarness.signIn(username: String, password: String, client: ClientAddress = freshClient()) =
        accounts.signIn.signIn(username, password, client, "Test browser", nextPath = null)

    /** Enrolls TOTP for [user]; returns its secret and the recovery codes. */
    private suspend fun AccountsHarness.enableTotp(user: User): Pair<ByteArray, List<String>> {
        val enrolment = accounts.twoFactor.beginEnrolment(user)
        val secret = assertNotNull(Base32.decode(enrolment.secretBase32))
        val code = Totp.codeAt(secret, Totp.stepAt(clock.now().epochSeconds))
        val confirmed = assertIs<TotpConfirmation.Enabled>(accounts.twoFactor.confirmEnrolment(user, code, Actor.Person(user.id, null), freshClient()))
        clock.advance(Totp.STEP_SECONDS.seconds)
        return secret to confirmed.recoveryCodes
    }

    private fun AccountsHarness.currentCode(secret: ByteArray) = Totp.codeAt(secret, Totp.stepAt(clock.now().epochSeconds))

    @Test
    fun theRightPasswordSignsIn() = accountsTest {
        val (admin, _) = firstAdmin()
        val result = assertIs<SignInResult.SignedIn>(signIn("Admin", GOOD_PASSWORD), "usernames are compared lowercased")
        assertEquals(admin.id, result.user.id)
        assertEquals(SessionKind.Browser, result.session.kind)
        assertNotNull(accounts.user(admin.id)!!.lastLoginAt)
    }

    /**
     * A4: an unknown username, a wrong password, an account without a password and an account in its delay get one
     * answer, and each costs exactly one Argon2id.
     */
    @Test
    fun refusalsDontTellAccountsApartAndCostOneHashEach() = accountsTest {
        val (admin, _) = firstAdmin()
        member(admin, "delayed")
        assertIs<AdminResult.Done<*>>(accounts.admin.createAccount("nopassword", "No Password", ServerRole.User, Actor.Person(admin.id, null)))
        repeat(AccountDelay.FREE_FAILURES) { signIn("delayed", "wrong password $it") }
        val cases: List<Pair<String, suspend () -> SignInResult>> = listOf(
            "unknown user" to { signIn("nobody", GOOD_PASSWORD) },
            "wrong password" to { signIn("admin", "not the password at all") },
            "no password set" to { signIn("nopassword", GOOD_PASSWORD) },
            "account in its delay, right password" to { signIn("delayed", GOOD_PASSWORD) },
            "malformed username" to { signIn("NOT valid!", GOOD_PASSWORD) },
        )
        for ((name, attempt) in cases) {
            val before = accounts.hasher.hashesComputed
            val result = attempt()
            assertEquals(SignInResult.Failed(Refused(AuthRefusal.WrongCredentials)), result, name)
            assertEquals(1, accounts.hasher.hashesComputed - before, "$name: exactly one Argon2id")
        }
    }

    /** The same, measured with the real Argon2id cost: an unknown user and a wrong password take the same time class. */
    @Test
    fun unknownUsersAndWrongPasswordsTakeTheSameTime() = accountsTest {
        firstAdmin()
        val realHasher = PasswordHasher(Argon2Cost.DEFAULT)
        val stored = realHasher.hash(GOOD_PASSWORD)
        suspend fun timeOf(block: suspend () -> Unit): Long {
            val mark = TimeSource.Monotonic.markNow()
            block()
            return mark.elapsedNow().inWholeMicroseconds
        }
        val unknown = List(5) { timeOf { realHasher.burn("some password") } }.sorted()[2]
        val wrong = List(5) { timeOf { realHasher.verify("some password", stored) } }.sorted()[2]
        val ratio = unknown.toDouble() / wrong
        assertTrue(ratio in 0.5..2.0, "median unknown ${unknown}µs vs wrong ${wrong}µs")
    }

    @Test
    fun theAccountDelayStartsAtTheFifthFailureAndDoubles() = accountsTest {
        firstAdmin()
        repeat(4) { assertEquals(SignInResult.Failed(Refused(AuthRefusal.WrongCredentials)), signIn("admin", "wrong one $it")) }
        assertIs<SignInResult.SignedIn>(signIn("admin", GOOD_PASSWORD), "four failures: no delay yet")
        repeat(5) { signIn("admin", "wrong again $it") }
        assertEquals(SignInResult.Failed(Refused(AuthRefusal.WrongCredentials)), signIn("admin", GOOD_PASSWORD), "in the 1-minute delay")
        clock.advance(61.seconds)
        signIn("admin", "sixth failure")
        clock.advance(61.seconds)
        assertEquals(SignInResult.Failed(Refused(AuthRefusal.WrongCredentials)), signIn("admin", GOOD_PASSWORD), "the delay doubled to 2 minutes")
        clock.advance(60.seconds)
        assertIs<SignInResult.SignedIn>(signIn("admin", GOOD_PASSWORD), "after the delay the right password works and resets it")
        assertIs<SignInResult.SignedIn>(signIn("admin", GOOD_PASSWORD))
        assertEquals(1.minutes, AccountDelay.after(5))
        assertEquals(2.minutes, AccountDelay.after(6))
        assertEquals(32.minutes, AccountDelay.after(10))
        assertEquals(1.hours, AccountDelay.after(11))
        assertEquals(1.hours, AccountDelay.after(500))
        assertNull(AccountDelay.after(4))
    }

    @Test
    fun aKnownDeviceSkipsTheAccountDelayUntilThePasswordChanges() = accountsTest {
        // Security review 2026-11-28 O2: one wrong attempt an hour from elsewhere kept the owner out.
        firstAdmin()
        val signedIn = assertIs<SignInResult.SignedIn>(signIn("admin", GOOD_PASSWORD))
        val proof = accounts.signIn.knownDeviceProof(signedIn.user)
        repeat(6) { signIn("admin", "a stranger's guess $it") }
        assertEquals(SignInResult.Failed(Refused(AuthRefusal.WrongCredentials)), signIn("admin", GOOD_PASSWORD), "in the delay")
        val known = accounts.signIn.signIn("admin", GOOD_PASSWORD, freshClient(), "Test browser", nextPath = null, knownDevice = proof)
        assertIs<SignInResult.SignedIn>(known, "the known device gets in")
        repeat(6) { signIn("admin", "more guesses $it") }
        val forged = accounts.signIn.signIn("admin", GOOD_PASSWORD, freshClient(), "Test browser", nextPath = null, knownDevice = proof.dropLast(2) + "xx")
        assertEquals(SignInResult.Failed(Refused(AuthRefusal.WrongCredentials)), forged, "a forged proof doesn't")
        // A wrong password from the known device still fails.
        val wrong = accounts.signIn.signIn("admin", "not it", freshClient(), "Test browser", nextPath = null, knownDevice = proof)
        assertEquals(SignInResult.Failed(Refused(AuthRefusal.WrongCredentials)), wrong)
    }

    @Test
    fun theNetworkLimitAllowsTenAMinuteAndAHundredAnHour() = accountsTest {
        firstAdmin()
        val network = clientAt("203.0.113.9")
        repeat(10) { assertEquals(SignInResult.Failed(Refused(AuthRefusal.WrongCredentials)), signIn("nobody", "password number $it", network)) }
        val limited = assertIs<SignInResult.Failed>(signIn("admin", GOOD_PASSWORD, network))
        assertEquals(AuthRefusal.RateLimited, limited.refused.refusal, "even the right password waits")
        assertTrue(limited.refused.retryAfter!! in 1.seconds..6.seconds, "${limited.refused.retryAfter}")
        assertIs<SignInResult.SignedIn>(signIn("admin", GOOD_PASSWORD, clientAt("203.0.114.9")), "another network is not affected")
        clock.advance(6.seconds)
        assertIs<SignInResult.SignedIn>(signIn("admin", GOOD_PASSWORD, network), "a token refilled")

        val limiter = AttemptLimiter.forLogins(clock)
        var allowed = 0
        // One attempt every 7 s never trips the minute bucket; the hourly one (100, refilled 1 per 36 s) allows 100 + 1,400 s / 36 s.
        repeat(200) {
            if (limiter.tryAcquire("busy network") == null) allowed++
            clock.advance(7.seconds)
        }
        assertTrue(allowed in 136..140, "$allowed allowed")
        assertNotNull(limiter.tryAcquire("busy network"), "the hourly bucket is the one that waits")
        val ipv6 = clientAt("2001:db8:1:2:aaaa::1")
        assertEquals(ipv6.limitKey, clientAt("2001:db8:1:2:bbbb::2").limitKey, "IPv6 limits by /64")
    }

    @Test
    fun disabledAndPendingAreOnlyToldToThoseWithThePassword() = accountsTest {
        val (admin, _) = firstAdmin()
        val (member, _) = member(admin, "mira")
        accounts.admin.setDisabled(member.id, true, Actor.Person(admin.id, null))
        assertEquals(AuthRefusal.WrongCredentials, assertIs<SignInResult.Failed>(signIn("mira", "wrong password here")).refused.refusal)
        assertEquals(AuthRefusal.AccountDisabled, assertIs<SignInResult.Failed>(signIn("mira", GOOD_PASSWORD)).refused.refusal)
        accounts.admin.updateSettings(Actor.Person(admin.id, null), signupOpen = true, signupApproval = true)
        assertIs<EnrolmentResult.PendingApproval>(accounts.enrolment.signUp("newbie", "Newbie", GOOD_PASSWORD, GOOD_PASSWORD, freshClient(), "Browser"))
        assertEquals(AuthRefusal.WrongCredentials, assertIs<SignInResult.Failed>(signIn("newbie", "wrong password here")).refused.refusal)
        assertEquals(AuthRefusal.AccountPending, assertIs<SignInResult.Failed>(signIn("newbie", GOOD_PASSWORD)).refused.refusal)
    }

    @Test
    fun weakerStoredHashesAreUpgradedOnSignIn() = accountsTest {
        val (admin, _) = firstAdmin()
        val weak = PasswordHasher(Argon2Cost(memoryKiB = 16, iterations = 1)).hash(GOOD_PASSWORD)
        accounts.database.transaction { setPassword(admin.id, weak, clock.now()) }
        assertIs<SignInResult.SignedIn>(signIn("admin", GOOD_PASSWORD))
        val stored = accounts.database.transaction { passwordHashOf(admin.id) }!!
        assertEquals(CHEAP_COST, PhcString.parse(stored)!!.cost)
        assertIs<SignInResult.SignedIn>(signIn("admin", GOOD_PASSWORD), "the new hash verifies")
    }

    @Test
    fun twoFactorSignInNeedsACodeAndRefusesReplays() = accountsTest {
        val (admin, _) = firstAdmin()
        val (secret, _) = enableTotp(admin)
        val challenge = assertIs<SignInResult.SecondFactorRequired>(signIn("admin", GOOD_PASSWORD))
        assertEquals(admin.id, accounts.signIn.challengeUser(challenge.challengeToken)!!.id)
        val code = currentCode(secret)
        assertIs<SignInResult.SignedIn>(accounts.signIn.completeSecondFactor(challenge.challengeToken, code, freshClient(), "Browser"))
        assertNull(accounts.signIn.challengeUser(challenge.challengeToken), "a challenge is used once")
        val again = assertIs<SignInResult.SecondFactorRequired>(signIn("admin", GOOD_PASSWORD))
        assertEquals(
            SignInResult.Failed(Refused(AuthRefusal.WrongCode)),
            accounts.signIn.completeSecondFactor(again.challengeToken, code, freshClient(), "Browser"),
            "the same code again is a replay",
        )
        clock.advance(Totp.STEP_SECONDS.seconds)
        assertIs<SignInResult.SignedIn>(accounts.signIn.completeSecondFactor(again.challengeToken, currentCode(secret), freshClient(), "Browser"))
    }

    @Test
    fun recoveryCodesWorkOnceAndCountDown() = accountsTest {
        val (admin, _) = firstAdmin()
        val (_, codes) = enableTotp(admin)
        assertEquals(AccountLimits.RECOVERY_CODES, codes.size)
        assertTrue(codes.all { Regex("[A-Z2-7]{4}-[A-Z2-7]{4}-[A-Z2-7]{4}-[A-Z2-7]{4}").matches(it) }, "$codes")
        val challenge = assertIs<SignInResult.SecondFactorRequired>(signIn("admin", GOOD_PASSWORD))
        val signedIn = assertIs<SignInResult.SignedIn>(
            accounts.signIn.completeSecondFactor(challenge.challengeToken, codes[0].lowercase().replace("-", " "), freshClient(), "Browser"),
            "case, spaces and dashes don't matter",
        )
        assertEquals(9, signedIn.recoveryCodesLeft)
        val reused = assertIs<SignInResult.SecondFactorRequired>(signIn("admin", GOOD_PASSWORD))
        assertEquals(SignInResult.Failed(Refused(AuthRefusal.WrongCode)), accounts.signIn.completeSecondFactor(reused.challengeToken, codes[0], freshClient(), "Browser"))
        assertEquals(9, accounts.twoFactor.status(admin.id).recoveryCodesLeft)
        val fresh = assertNotNull(accounts.twoFactor.regenerateRecoveryCodes(admin.id, Actor.Person(admin.id, null)))
        assertEquals(SignInResult.Failed(Refused(AuthRefusal.WrongCode)), accounts.signIn.completeSecondFactor(reused.challengeToken, codes[1], freshClient(), "Browser"), "old codes stop working")
        assertIs<SignInResult.SignedIn>(accounts.signIn.completeSecondFactor(reused.challengeToken, fresh[0], freshClient(), "Browser"))
    }

    @Test
    fun fiveWrongCodesOrFiveMinutesEndTheChallenge() = accountsTest {
        val (admin, _) = firstAdmin()
        val (secret, _) = enableTotp(admin)
        val challenge = assertIs<SignInResult.SecondFactorRequired>(signIn("admin", GOOD_PASSWORD))
        repeat(4) {
            assertEquals(SignInResult.Failed(Refused(AuthRefusal.WrongCode)), accounts.signIn.completeSecondFactor(challenge.challengeToken, "000000", freshClient(), "Browser"))
        }
        assertEquals(SignInResult.Failed(Refused(AuthRefusal.ChallengeExpired)), accounts.signIn.completeSecondFactor(challenge.challengeToken, "000000", freshClient(), "Browser"))
        assertEquals(
            SignInResult.Failed(Refused(AuthRefusal.ChallengeExpired)),
            accounts.signIn.completeSecondFactor(challenge.challengeToken, currentCode(secret), freshClient(), "Browser"),
            "a dead challenge stays dead, even with the right code",
        )
        // Five failures also started the account's delay: the password step waits now.
        assertEquals(SignInResult.Failed(Refused(AuthRefusal.WrongCredentials)), signIn("admin", GOOD_PASSWORD))
        clock.advance(2.minutes)
        val late = assertIs<SignInResult.SecondFactorRequired>(signIn("admin", GOOD_PASSWORD))
        clock.advance(AccountLimits.CHALLENGE_LIFETIME + 1.seconds)
        assertEquals(SignInResult.Failed(Refused(AuthRefusal.ChallengeExpired)), accounts.signIn.completeSecondFactor(late.challengeToken, currentCode(secret), freshClient(), "Browser"))
    }

    @Test
    fun reauthenticationOpensATenMinuteWindow() = accountsTest {
        val (admin, session) = firstAdmin()
        clock.advance(11.minutes)
        assertFalse(accounts.sessions.hasRecentAuth(authenticated(session)), "setup's password entry is 11 minutes old")
        assertEquals(Refused(AuthRefusal.WrongPassword), accounts.signIn.reauthenticate(authenticated(session), "wrong password!", null, freshClient()))
        assertNull(accounts.signIn.reauthenticate(authenticated(session), GOOD_PASSWORD, GOOD_PASSWORD, freshClient()))
        assertTrue(accounts.sessions.hasRecentAuth(authenticated(session)))
        clock.advance(10.minutes + 1.seconds)
        assertFalse(accounts.sessions.hasRecentAuth(authenticated(session)))
        val (secret, _) = enableTotp(admin)
        assertEquals(Refused(AuthRefusal.WrongCode), accounts.signIn.reauthenticate(authenticated(session), GOOD_PASSWORD, GOOD_PASSWORD, freshClient()), "with 2FA a code is needed")
        assertNull(accounts.signIn.reauthenticate(authenticated(session), GOOD_PASSWORD, currentCode(secret), freshClient()))
    }

    @Test
    fun changingThePasswordSignsOutOtherSessions() = accountsTest {
        val (admin, setupSession) = firstAdmin()
        val other = assertIs<SignInResult.SignedIn>(signIn("admin", GOOD_PASSWORD)).session
        val newPassword = "another quite long passphrase"
        val failures = assertIs<PasswordChangeResult.Failed>(
            accounts.signIn.changePassword(authenticated(setupSession), "wrong current pw", "short", "different", freshClient()),
        )
        assertEquals(
            mapOf("current" to AuthRefusal.WrongPassword, "password" to AuthRefusal.PasswordTooShort, "confirm" to AuthRefusal.PasswordsDiffer),
            failures.refusals.byField,
        )
        val changed = assertIs<PasswordChangeResult.Changed>(accounts.signIn.changePassword(authenticated(setupSession), GOOD_PASSWORD, newPassword, newPassword, freshClient()))
        assertEquals(1, changed.otherSessionsSignedOut)
        val ended = assertIs<SessionLookup.Ended>(accounts.sessions.authenticate(other.secret, SessionKind.Browser, freshClient()))
        assertEquals(SessionEndReason.PasswordChanged, ended.reason)
        assertIs<SessionLookup.Valid>(accounts.sessions.authenticate(setupSession.secret, SessionKind.Browser, freshClient()), "this session stays")
        assertIs<SignInResult.Failed>(signIn("admin", GOOD_PASSWORD))
        assertIs<SignInResult.SignedIn>(signIn("admin", newPassword))
        assertNotNull(accounts.user(admin.id)!!.passwordChangedAt)
    }

    @Test
    fun totpSecretsAreEncryptedAtRest() = accountsTest {
        val (admin, _) = firstAdmin()
        val enrolment = accounts.twoFactor.beginEnrolment(admin)
        assertEquals(enrolment.secretBase32, accounts.twoFactor.beginEnrolment(admin).secretBase32, "a reload shows the same pending secret")
        val secret = Base32.decode(enrolment.secretBase32)!!
        accounts.twoFactor.confirmEnrolment(admin, Totp.codeAt(secret, Totp.stepAt(clock.now().epochSeconds)), Actor.Person(admin.id, null), freshClient())
        val stored = accounts.database.transaction { query("SELECT data FROM credentials WHERE kind = 'totp'") { it.text(0) } }.single()
        assertFalse(enrolment.secretBase32 in stored, "the base32 secret is not stored")
        assertFalse(base64Url.encode(secret) in stored, "nor its raw bytes as base64")
        assertTrue("\"sealed\"" in stored)
    }

    @Test
    fun confirmingWithAWrongCodeKeepsTwoFactorOff() = accountsTest {
        val (admin, _) = firstAdmin()
        accounts.twoFactor.beginEnrolment(admin)
        assertEquals(
            TotpConfirmation.Failed(Refused(AuthRefusal.WrongCode)),
            accounts.twoFactor.confirmEnrolment(admin, "000000", Actor.Person(admin.id, null), freshClient()),
        )
        assertFalse(accounts.twoFactor.status(admin.id).enabled)
        assertIs<SignInResult.SignedIn>(signIn("admin", GOOD_PASSWORD), "no second step while 2FA is off")
        accounts.twoFactor.disable(admin.id, Actor.Person(admin.id, null))
        assertEquals(
            TotpConfirmation.Failed(Refused(AuthRefusal.NotPossible)),
            accounts.twoFactor.confirmEnrolment(admin, "000000", Actor.Person(admin.id, null), freshClient()),
            "disable also drops a pending enrolment",
        )
    }
}
