package io.hiki.server.accounts

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/** The setup link and first run (A12), account setup links, invites and sign-up (A5), reset links (A6). */
class EnrolmentTest {
    private fun failed(field: String, refusal: AuthRefusal) = EnrolmentResult.Failed(FieldRefusals(mapOf(field to refusal)))

    /** M9.7 (accounts.md item 19): the setup link creates the admin account; the first person's own account is step 2. */
    @Test
    fun aSetupLinkCreatesTheAdminAccountOnce() = accountsTest {
        var firstAdminCallbacks = 0
        accounts.onFirstAdmin = { firstAdminCallbacks++ }
        accounts.migratedWorkspaceId = "0190f0f0-0000-7000-8000-000000000001"
        assertTrue(accounts.isSetupRequired())
        val link = assertNotNull(accounts.enrolment.newFirstAdminSetupLink(Actor.System))
        assertTrue(link.path.startsWith("/setup/") && link.token().length == 43)
        assertNull(link.expiresAt, "setup links last until used")
        val view = assertNotNull(accounts.enrolment.setupView(link.token()))
        assertTrue(view.firstAdmin)
        assertFalse(view.transition, "a new server: three steps")
        val created = assertIs<EnrolmentResult.Created>(
            accounts.enrolment.completeSetup(link.token(), "Root", "", GOOD_PASSWORD, GOOD_PASSWORD, freshClient(), "Firefox on Linux"),
        )
        assertEquals("root", created.user.username)
        assertEquals(ServerRole.Admin, created.user.serverRole)
        assertTrue(created.user.isAdminAccount && created.session.adminAccount, "the admin account, its session for the /admin cookie")
        assertEquals(EnrolmentService.ADMIN_ACCOUNT_NAME, created.user.displayName)
        assertFalse(accounts.isSetupRequired())
        assertEquals(1, firstAdminCallbacks)
        assertFalse(accounts.workspaces.isListed(created.user.id, "0190f0f0-0000-7000-8000-000000000001"), "the admin account has no workspace")
        assertNull(accounts.organizations.serverOrganization(), "no organization without its Owner")
        assertTrue(accounts.enrolment.needsFirstOwner())
        assertNull(accounts.enrolment.setupView(link.token()), "used")
        // Step 2: the first person's own account becomes the Owner and gets the migrated workspace (A12 (21)).
        val admin = authenticated(created.session)
        val owner = assertIs<EnrolmentResult.Created>(
            accounts.enrolment.createFirstOwner(admin, "Jan", "Jan", GOOD_PASSWORD, GOOD_PASSWORD, freshClient(), "Firefox on Linux"),
        )
        assertEquals(ServerRole.User, owner.user.serverRole)
        assertFalse(owner.session.adminAccount)
        assertTrue(accounts.workspaces.isListed(owner.user.id, "0190f0f0-0000-7000-8000-000000000001"), "A12: the workspace keeps its id and becomes the Owner's")
        val organization = assertNotNull(accounts.organizations.serverOrganization())
        assertEquals(io.hiki.core.access.OrgRole.Owner, accounts.organizations.roleOf(organization.id, owner.user.id))
        assertNull(accounts.organizations.roleOf(organization.id, created.user.id), "the admin account is no member")
        assertFalse(accounts.enrolment.needsFirstOwner())
        assertIs<EnrolmentResult.Failed>(
            accounts.enrolment.createFirstOwner(admin, "second", "Second", GOOD_PASSWORD, GOOD_PASSWORD, freshClient(), "Browser"),
            "step 2 happens once",
        )
        assertEquals(
            failed("form", AuthRefusal.LinkInvalid),
            accounts.enrolment.completeSetup(link.token(), "other", "Other", GOOD_PASSWORD, GOOD_PASSWORD, freshClient(), "Browser"),
        )
        assertNull(accounts.enrolment.newFirstAdminSetupLink(Actor.System), "no more setup links once the admin account exists")
    }

    @Test
    fun twoConcurrentSetupsCreateOneAdmin() = accountsTest {
        val link = assertNotNull(accounts.enrolment.newFirstAdminSetupLink(Actor.System))
        val results = coroutineScope {
            (1..4).map { index ->
                async { accounts.enrolment.completeSetup(link.token(), "admin$index", "Admin $index", GOOD_PASSWORD, GOOD_PASSWORD, freshClient(), "Browser") }
            }.awaitAll()
        }
        assertEquals(1, results.count { it is EnrolmentResult.Created }, "$results")
        assertEquals(1, accounts.admin.listUsers(UserFilter.Admins).size)
    }

    @Test
    fun aNewSetupLinkReplacesTheOldOne() = accountsTest {
        val old = assertNotNull(accounts.enrolment.newFirstAdminSetupLink(Actor.System))
        val new = assertNotNull(accounts.enrolment.newFirstAdminSetupLink(Actor.Cli))
        assertNull(accounts.enrolment.setupView(old.token()))
        assertNotNull(accounts.enrolment.setupView(new.token()))
    }

    @Test
    fun setupFieldsAreCheckedBeforeTheLinkIsUsed() = accountsTest {
        val link = assertNotNull(accounts.enrolment.newFirstAdminSetupLink(Actor.System))
        val refusals = assertIs<EnrolmentResult.Failed>(
            accounts.enrolment.completeSetup(link.token(), "x", "", "short", "other", freshClient(), "Browser"),
        ).refusals.byField
        // M9.7: the admin account's form has no display name ("Admin").
        assertEquals(
            mapOf("username" to AuthRefusal.UsernameInvalid, "password" to AuthRefusal.PasswordTooShort, "confirm" to AuthRefusal.PasswordsDiffer),
            refusals,
        )
        assertEquals(
            failed("password", AuthRefusal.PasswordTooCommon),
            accounts.enrolment.completeSetup(link.token(), "jan", "Jan", "Password1234", "Password1234", freshClient(), "Browser"),
        )
        assertEquals(
            failed("password", AuthRefusal.PasswordIsUsername),
            accounts.enrolment.completeSetup(link.token(), "verylongusername", "Jan", "VeryLongUsername", "VeryLongUsername", freshClient(), "Browser"),
        )
        assertNotNull(accounts.enrolment.setupView(link.token()), "refused forms don't use the link")
    }

    @Test
    fun anAccountAnAdminCreatedSetsItsPasswordThroughItsLink() = accountsTest {
        val (admin, _) = firstAdmin()
        val (user, link) = assertIs<AdminResult.Done<Pair<User, IssuedLink>>>(
            accounts.admin.createAccount("Mira.K", "Mira", ServerRole.User, Actor.Person(admin.id, null)),
        ).value
        assertEquals("mira.k", user.username)
        assertEquals(
            SignInResult.Failed(Refused(AuthRefusal.WrongCredentials)),
            accounts.signIn.signIn("mira.k", GOOD_PASSWORD, freshClient(), "Browser", null),
            "no password yet",
        )
        val view = assertNotNull(accounts.enrolment.setupView(link.token()))
        assertFalse(view.firstAdmin)
        assertEquals(user.id, view.account?.id)
        val created = assertIs<EnrolmentResult.Created>(
            accounts.enrolment.completeSetup(link.token(), "ignored", "Mira Kowalski", GOOD_PASSWORD, GOOD_PASSWORD, freshClient(), "Browser"),
        )
        assertEquals("mira.k", created.user.username, "the username is fixed")
        assertEquals("Mira Kowalski", created.user.displayName)
        assertIs<SignInResult.SignedIn>(accounts.signIn.signIn("mira.k", GOOD_PASSWORD, freshClient(), "Browser", null))
    }

    @Test
    fun invitesWorkOnceUntilTheyExpireOrAreRevoked() = accountsTest {
        val (admin, _) = firstAdmin()
        val actor = Actor.Person(admin.id, null)
        val invite = assertIs<AdminResult.Done<IssuedLink>>(accounts.admin.createInvite(InvitePayload(), actor = actor)).value
        assertEquals(clock.now() + 7.days, invite.expiresAt)
        val view = assertNotNull(accounts.enrolment.inviteView(invite.token()))
        assertEquals(admin.id, view.invitedBy?.id)
        assertEquals(failed("username", AuthRefusal.UsernameTaken), accounts.enrolment.acceptInvite(invite.token(), "admin", "Someone", GOOD_PASSWORD, GOOD_PASSWORD, freshClient(), "Browser"))
        assertNotNull(accounts.enrolment.inviteView(invite.token()), "a taken username doesn't use the invite")
        val created = assertIs<EnrolmentResult.Created>(accounts.enrolment.acceptInvite(invite.token(), "felix", "Felix", GOOD_PASSWORD, GOOD_PASSWORD, freshClient(), "Browser"))
        assertEquals(ServerRole.User, created.user.serverRole)
        assertEquals(failed("form", AuthRefusal.LinkInvalid), accounts.enrolment.acceptInvite(invite.token(), "felix2", "Felix", GOOD_PASSWORD, GOOD_PASSWORD, freshClient(), "Browser"))

        val fixed = assertIs<AdminResult.Done<IssuedLink>>(accounts.admin.createInvite(InvitePayload(username = "Tomas"), 60.days, actor)).value
        assertEquals(clock.now() + 30.days, fixed.expiresAt, "at most 30 days")
        assertEquals("tomas", accounts.enrolment.inviteView(fixed.token())!!.fixedUsername)
        assertEquals("tomas", assertIs<EnrolmentResult.Created>(accounts.enrolment.acceptInvite(fixed.token(), "other", "Tomas", GOOD_PASSWORD, GOOD_PASSWORD, freshClient(), "Browser")).user.username)

        val revoked = assertIs<AdminResult.Done<IssuedLink>>(accounts.admin.createInvite(InvitePayload(), actor = actor)).value
        assertEquals(listOf(revoked.id), accounts.admin.listInvites().map { it.id })
        assertTrue(accounts.admin.revokeInvite(revoked.id, actor))
        assertFalse(accounts.admin.revokeInvite(revoked.id, actor))
        assertNull(accounts.enrolment.inviteView(revoked.token()))

        val expiring = assertIs<AdminResult.Done<IssuedLink>>(accounts.admin.createInvite(InvitePayload(), 1.days, actor)).value
        clock.advance(1.days + 1.seconds)
        assertNull(accounts.enrolment.inviteView(expiring.token()))
        assertEquals(failed("form", AuthRefusal.LinkInvalid), accounts.enrolment.acceptInvite(expiring.token(), "late", "Late", GOOD_PASSWORD, GOOD_PASSWORD, freshClient(), "Browser"))
    }

    @Test
    fun openSignupIsOffByDefaultAndLimitedPerNetwork() = accountsTest {
        val (admin, _) = firstAdmin()
        assertFalse(accounts.enrolment.isSignupOpen())
        assertEquals(failed("form", AuthRefusal.SignupClosed), accounts.enrolment.signUp("eve", "Eve", GOOD_PASSWORD, GOOD_PASSWORD, freshClient(), "Browser"))
        accounts.admin.updateSettings(Actor.Person(admin.id, null), signupOpen = true)
        val network = clientAt("203.0.113.50")
        repeat(5) { index ->
            assertIs<EnrolmentResult.Created>(accounts.enrolment.signUp("user$index", "User $index", GOOD_PASSWORD, GOOD_PASSWORD, network, "Browser"))
        }
        val limited = assertIs<EnrolmentResult.Failed>(accounts.enrolment.signUp("user5", "User 5", GOOD_PASSWORD, GOOD_PASSWORD, network, "Browser"))
        assertEquals(AuthRefusal.SignupLimit, limited.refusals.byField["form"])
        assertNotNull(limited.retryAfter)
        assertEquals(failed("username", AuthRefusal.UsernameTaken), accounts.enrolment.signUp("user1", "Again", GOOD_PASSWORD, GOOD_PASSWORD, freshClient(), "Browser"))
        clock.advance(1.hours)
        assertIs<EnrolmentResult.Created>(accounts.enrolment.signUp("user5", "User 5", GOOD_PASSWORD, GOOD_PASSWORD, network, "Browser"))
    }

    @Test
    fun approvalModeKeepsNewAccountsWaiting() = accountsTest {
        val (admin, _) = firstAdmin()
        val actor = Actor.Person(admin.id, null)
        accounts.admin.updateSettings(actor, signupOpen = true, signupApproval = true)
        val pending = assertIs<EnrolmentResult.PendingApproval>(accounts.enrolment.signUp("nina", "Nina", GOOD_PASSWORD, GOOD_PASSWORD, freshClient(), "Browser")).user
        val rejected = assertIs<EnrolmentResult.PendingApproval>(accounts.enrolment.signUp("spam", "Spam", GOOD_PASSWORD, GOOD_PASSWORD, freshClient(), "Browser")).user
        assertEquals(listOf("nina", "spam"), accounts.admin.pendingSignups().map { it.username })
        assertIs<AdminResult.Done<User>>(accounts.admin.approveSignup(pending.id, actor))
        assertIs<SignInResult.SignedIn>(accounts.signIn.signIn("nina", GOOD_PASSWORD, freshClient(), "Browser", null))
        assertIs<AdminResult.Done<Unit>>(accounts.admin.rejectSignup(rejected.id, actor))
        assertNull(accounts.userByUsername("spam"), "a rejected sign-up frees its username")
        assertEquals(AdminResult.Failed(AuthRefusal.NotFound), accounts.admin.approveSignup(rejected.id, actor))
    }

    @Test
    fun resetLinksSetAPasswordOnceAndSignOutEverywhere() = accountsTest {
        val (admin, _) = firstAdmin()
        val (member, memberSession) = member(admin, "mira")
        val enrolment = accounts.twoFactor.beginEnrolment(member)
        val secret = io.hiki.server.crypto.Base32.decode(enrolment.secretBase32)!!
        accounts.twoFactor.confirmEnrolment(member, io.hiki.server.crypto.Totp.codeAt(secret, io.hiki.server.crypto.Totp.stepAt(clock.now().epochSeconds)), Actor.Person(member.id, null), freshClient())
        val actor = Actor.Person(admin.id, null)
        val first = assertIs<AdminResult.Done<IssuedLink>>(accounts.admin.createResetLink(member.id, actor)).value
        val second = assertIs<AdminResult.Done<IssuedLink>>(accounts.admin.createResetLink(member.id, actor)).value
        assertEquals(clock.now() + 24.hours, second.expiresAt)
        assertNull(accounts.enrolment.resetView(first.token()), "a newer link replaces the older one")
        assertEquals(member.id, accounts.enrolment.resetView(second.token())!!.account.id)
        val newPassword = "a brand new long passphrase"
        assertEquals(
            ResetResult.Failed(FieldRefusals(mapOf("password" to AuthRefusal.PasswordTooShort, "confirm" to AuthRefusal.PasswordsDiffer), passwordMinLength = 8)),
            accounts.enrolment.completeReset(second.token(), "MIRA", "", freshClient()),
        )
        assertEquals(
            ResetResult.Failed(FieldRefusals(mapOf("confirm" to AuthRefusal.PasswordsDiffer))),
            accounts.enrolment.completeReset(second.token(), newPassword, newPassword + "x", freshClient()),
            "the repeat field is required and must match",
        )
        assertIs<ResetResult.Done>(accounts.enrolment.completeReset(second.token(), newPassword, newPassword, freshClient()))
        assertEquals(SessionEndReason.PasswordChanged, assertIs<SessionLookup.Ended>(accounts.sessions.authenticate(memberSession.secret, SessionKind.Browser, freshClient())).reason)
        assertIs<ResetResult.Failed>(accounts.enrolment.completeReset(second.token(), newPassword, newPassword, freshClient()), "single use")
        assertTrue(accounts.twoFactor.status(member.id).enabled, "2FA stays as it is")
        assertIs<SignInResult.SecondFactorRequired>(accounts.signIn.signIn("mira", newPassword, freshClient(), "Browser", null))
        val expiring = assertIs<AdminResult.Done<IssuedLink>>(accounts.admin.createResetLink(member.id, actor)).value
        clock.advance(24.hours + 1.seconds)
        assertNull(accounts.enrolment.resetView(expiring.token()))
        assertTrue(accounts.database.transaction { count("SELECT COUNT(*) FROM notifications WHERE user_id = ? AND kind = 'ResetLinkCreated'", member.id.value) } >= 1)
    }
}
