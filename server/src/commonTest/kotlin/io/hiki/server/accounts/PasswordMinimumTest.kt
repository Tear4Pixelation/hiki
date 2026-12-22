package io.hiki.server.accounts

import io.hiki.server.admin.AdminPages
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The minimum password length (user decision of 2026-12-01): people's accounts need 8 characters unless an admin
 * picks 10, 12, 14 or 16; the admin account always needs at least 12; existing passwords keep signing in.
 */
class PasswordMinimumTest {
    private suspend fun AccountsHarness.signIn(username: String, password: String) =
        accounts.signIn.signIn(username, password, freshClient(), "Test browser", nextPath = null)

    private fun AccountsHarness.refusedPassword(result: EnrolmentResult): Pair<AuthRefusal?, Int?> {
        val refusals = assertIs<EnrolmentResult.Failed>(result, "$result").refusals
        return refusals.byField["password"] to refusals.passwordMinLength
    }

    @Test
    fun thePolicyKnowsPeoplesAndTheAdminAccountsMinimum() {
        assertEquals(8, PasswordPolicy.minLengthOf(null))
        assertEquals(8, PasswordPolicy.minLengthOf("9"), "only the offered choices")
        assertEquals(8, PasswordPolicy.minLengthOf("nonsense"))
        assertEquals(14, PasswordPolicy.minLengthOf("14"))
        assertEquals(8, PasswordPolicy.minLengthFor(adminAccount = false, peopleMinLength = 8))
        assertEquals(12, PasswordPolicy.minLengthFor(adminAccount = true, peopleMinLength = 8), "the admin account never goes below 12")
        assertEquals(16, PasswordPolicy.minLengthFor(adminAccount = true, peopleMinLength = 16), "nor below people's")
        assertNull(PasswordPolicy.check("tulipbox", "jan", 8))
        assertEquals(AuthRefusal.PasswordTooShort, PasswordPolicy.check("tulipbx", "jan", 8))
    }

    @Test
    fun membersNeedEightCharactersByDefaultAndTheAdminAccountTwelve() = accountsTest {
        // The admin account: 10 characters are refused, with 12 as the minimum named.
        val link = accounts.enrolment.newFirstAdminSetupLink(Actor.System)!!
        assertEquals(
            AuthRefusal.PasswordTooShort to 12,
            refusedPassword(accounts.enrolment.completeSetup(link.token(), ADMIN_ACCOUNT, "", "tulipboxes", "tulipboxes", freshClient(), "Browser")),
        )
        val (admin, adminSession) = adminAccount()
        assertEquals(PasswordPolicy.DEFAULT_MIN_LENGTH, accounts.admin.identitySettings().passwordMinLength)

        // A member: 7 refused, 8 accepted (setup link of an admin-created account).
        val (_, setupLink) = assertIs<AdminResult.Done<Pair<User, IssuedLink>>>(
            accounts.admin.createAccount("mira", "Mira", ServerRole.User, Actor.Person(admin.id, null)),
        ).value
        assertEquals(
            AuthRefusal.PasswordTooShort to 8,
            refusedPassword(accounts.enrolment.completeSetup(setupLink.token(), null, "Mira", "tulipbx", "tulipbx", freshClient(), "Browser")),
        )
        assertIs<EnrolmentResult.Created>(accounts.enrolment.completeSetup(setupLink.token(), null, "Mira", "tulipbox", "tulipbox", freshClient(), "Browser"))

        // Open sign-up follows the same rule.
        accounts.admin.updateSettings(Actor.Person(admin.id, null), signupOpen = true)
        assertEquals(AuthRefusal.PasswordTooShort to 8, refusedPassword(accounts.enrolment.signUp("ben", "Ben", "tulipbx", "tulipbx", freshClient(), "Browser")))
        assertIs<EnrolmentResult.Created>(accounts.enrolment.signUp("ben", "Ben", "tulipbox", "tulipbox", freshClient(), "Browser"))

        // The admin account's own password change still needs 12.
        val adminChange = assertIs<PasswordChangeResult.Failed>(
            accounts.signIn.changePassword(authenticated(adminSession), GOOD_PASSWORD, "tulipboxes", "tulipboxes", freshClient()),
        )
        assertEquals(AuthRefusal.PasswordTooShort, adminChange.refusals.byField["password"])
        assertEquals(12, adminChange.refusals.passwordMinLength)
    }

    @Test
    fun anAdminRaisesTheMinimumForNewPasswordsOnlyAndTheChangeIsAudited() = accountsTest {
        val (admin, _) = adminAccount()
        val actor = Actor.Person(admin.id, null)
        val (_, shortSession) = member(admin, "mira", password = "tulipbox")
        member(admin, "ben", password = "a rather long passphrase")

        assertIs<AdminResult.Failed>(accounts.admin.updateSettings(actor, passwordMinLength = 9), "only 8, 10, 12, 14 or 16")
        val changed = assertIs<AdminResult.Done<IdentitySettings>>(accounts.admin.updateSettings(actor, passwordMinLength = 12)).value
        assertEquals(12, changed.passwordMinLength)
        assertEquals(12, accounts.admin.passwordMinLength())
        val audited = accounts.admin.auditEvents(actionPrefix = "settings.changed").first { it.targetId == AccountSettings.PASSWORD_MIN_LENGTH }
        assertEquals(admin.id.value, audited.actorUserId)
        assertTrue("\"12\"" in audited.detailJson, audited.detailJson)

        // 10 characters are refused now, for a change and a new account alike; 12 are accepted.
        val refused = assertIs<PasswordChangeResult.Failed>(
            accounts.signIn.changePassword(authenticated(shortSession), "tulipbox", "tulipboxes", "tulipboxes", freshClient()),
        )
        assertEquals(AuthRefusal.PasswordTooShort, refused.refusals.byField["password"])
        assertEquals(12, refused.refusals.passwordMinLength)
        val (_, setupLink) = assertIs<AdminResult.Done<Pair<User, IssuedLink>>>(accounts.admin.createAccount("cleo", "Cleo", ServerRole.User, actor)).value
        assertEquals(
            AuthRefusal.PasswordTooShort to 12,
            refusedPassword(accounts.enrolment.completeSetup(setupLink.token(), null, "Cleo", "tulipboxes", "tulipboxes", freshClient(), "Browser")),
        )

        // Existing passwords, shorter or longer than the new minimum, keep signing in.
        assertIs<SignInResult.SignedIn>(signIn("mira", "tulipbox"), "an 8-character password set before the change")
        assertIs<SignInResult.SignedIn>(signIn("ben", "a rather long passphrase"))
    }

    @Test
    fun pagesAndTheAdminSettingShowTheCurrentMinimum() {
        val context = AuthPages.Context("Hiki", named = true, host = TEST_HOST, iconUrl = null, passwordMinLength = 10)
        val view = InviteView(invitedBy = null, fixedUsername = null, payload = InvitePayload(), expiresAt = null)
        val invite = AuthPages.invite(context, "csrf", "token", view, null, null, emptyMap(), null).html
        assertTrue("At least 10 characters" in invite, "the hint names the server's minimum")
        assertTrue("minlength=\"10\"" in invite, "and the field checks it")
        assertEquals("Use at least 10 characters", AuthPages.fieldMessage(AuthRefusal.PasswordTooShort, 10))
        assertEquals(12, context.passwordMinLengthFor(adminAccount = true))

        val security = AdminPages.security(
            AdminPages.Context("csrf", kotlin.time.Clock.System.now(), TEST_HOST, "self"),
            TwoFactorRequirement.Nobody to 14, AdminPages.AgentKeyTotals(0, 0, 0, null), TEST_HOST,
        ).toString()
        assertTrue("Minimum password length" in security, security)
        assertTrue(Regex("<option value=\"14\" selected[^>]*>14 characters</option>").containsMatchIn(security), "the current choice is selected")
        assertTrue("8 characters (default)" in security)
        assertTrue("passwordMinLength" in security)
    }
}
