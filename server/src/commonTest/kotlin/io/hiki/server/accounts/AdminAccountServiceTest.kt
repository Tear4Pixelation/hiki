package io.hiki.server.accounts

import io.hiki.core.access.OrgRole
import io.hiki.server.crypto.Base32
import io.hiki.server.crypto.Totp
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** M9.7 (accounts.md item 19): the admin account and the transition at the service level; "Confirm it's you". */
class AdminAccountServiceTest {
    /** A server set up before M9.7: its admin keeps the role until the admin account exists (here: the CLI's link). */
    @Test
    fun theSetupLinkOfTheTransitionMovesTheRoleOffPeople() = accountsTest {
        val (person, personSession) = firstAdmin()
        val (other, _) = member(person, "olga", role = ServerRole.Admin)
        assertTrue(person.isTransitionalServerAdmin && other.isTransitionalServerAdmin)
        assertFalse(accounts.isSetupRequired())
        val link = assertNotNull(accounts.enrolment.newFirstAdminSetupLink(Actor.Cli), "the CLI's setup link creates the admin account")
        assertTrue(assertNotNull(accounts.enrolment.setupView(link.token())).transition, "two steps: no own-account step")
        val (admin, adminSession) = adminAccount()
        assertTrue(admin.isAdminAccount && adminSession.adminAccount)
        assertNull(accounts.enrolment.setupView(link.token()), "the link is spent")
        // People keep everything but the server role; the organization keeps its Owner.
        val after = assertNotNull(accounts.user(person.id))
        assertEquals(ServerRole.User, after.serverRole)
        assertEquals(ServerRole.User, accounts.user(other.id)!!.serverRole)
        val orgId = assertNotNull(accounts.organizations.serverOrganization()).id
        assertEquals(OrgRole.Owner, accounts.organizations.roleOf(orgId, person.id))
        assertNull(accounts.organizations.roleOf(orgId, admin.id), "the admin account is no member")
        // The person's live session reads its role fresh.
        assertEquals(ServerRole.User, authenticated(personSession).user.serverRole)
        // One admin account; people never get the role again.
        assertNull(accounts.enrolment.newFirstAdminSetupLink(Actor.Cli))
        assertEquals(AdminResult.Failed(AuthRefusal.NotPossible), accounts.admin.createAccount("third", "Third", ServerRole.Admin, Actor.Cli))
        // Lookups for sharing never find it; the CLI does.
        assertNull(accounts.userByUsername(ADMIN_ACCOUNT))
        assertEquals(admin.id, accounts.accountByUsername(ADMIN_ACCOUNT)?.id)
        assertEquals(admin.id, accounts.adminAccount()?.id)
    }

    /** The transition on /admin: only a person holding the server role, once. */
    @Test
    fun onlyAPersonHoldingTheRoleCreatesTheAdminAccount() = accountsTest {
        val (person, personSession) = firstAdmin()
        val (member, memberSession) = member(person, "bob")
        assertEquals(
            EnrolmentResult.Failed(FieldRefusals(mapOf("form" to AuthRefusal.NotFound))),
            accounts.enrolment.createAdminAccount(authenticated(memberSession), "root", GOOD_PASSWORD, GOOD_PASSWORD, freshClient(), "Browser"),
        )
        assertEquals(ServerRole.User, member.serverRole)
        val refused = assertIs<EnrolmentResult.Failed>(
            accounts.enrolment.createAdminAccount(authenticated(personSession), "bob", GOOD_PASSWORD, "different", freshClient(), "Browser"),
        )
        assertEquals(mapOf("confirm" to AuthRefusal.PasswordsDiffer), refused.refusals.byField)
        val created = assertIs<EnrolmentResult.Created>(
            accounts.enrolment.createAdminAccount(authenticated(personSession), "root", GOOD_PASSWORD, GOOD_PASSWORD, freshClient(), "Browser"),
        )
        assertTrue(created.user.isAdminAccount && created.session.adminAccount)
        assertTrue(accounts.sessions.hasRecentAuth(authenticated(created.session)), "a fresh password entry")
        assertIs<EnrolmentResult.Failed>(
            accounts.enrolment.createAdminAccount(authenticated(personSession), "root2", GOOD_PASSWORD, GOOD_PASSWORD, freshClient(), "Browser"),
            "the person holds no role any more",
        )
    }

    /** "Confirm it's you" asks for the password, plus the code only if the account has 2FA (ui-admin-merged.md). */
    @Test
    fun confirmItsYouAsksForACodeOnlyWithTwoFactor() = accountsTest {
        val (admin, adminSession) = adminAccount()
        val session = authenticated(adminSession)
        assertFalse(accounts.signIn.reauthAsksForCode(admin.id))
        assertNull(accounts.signIn.reauthenticate(session, GOOD_PASSWORD, null, freshClient()), "no code without 2FA")
        assertEquals(AuthRefusal.WrongPassword, accounts.signIn.reauthenticate(session, "not the password", null, freshClient())?.refusal)
        // With 2FA: the code too.
        val enrolment = accounts.twoFactor.beginEnrolment(admin)
        val secret = Base32.decode(enrolment.secretBase32)!!
        assertIs<TotpConfirmation.Enabled>(
            accounts.twoFactor.confirmEnrolment(admin, Totp.codeAt(secret, Totp.stepAt(clock.now().epochSeconds)), Actor.Person(admin.id, session.sessionId), freshClient()),
        )
        assertTrue(accounts.signIn.reauthAsksForCode(admin.id))
        assertEquals(AuthRefusal.WrongCode, accounts.signIn.reauthenticate(session, GOOD_PASSWORD, null, freshClient())?.refusal)
    }

    /** No app session for the admin account, and the app's code exchange never issues one. */
    @Test
    fun theAdminAccountHasBrowserSessionsOnly() = accountsTest {
        val (admin, adminSession) = adminAccount()
        val signedIn = assertIs<SignInResult.SignedIn>(accounts.signIn.signIn(ADMIN_ACCOUNT, GOOD_PASSWORD, freshClient(), "Firefox", "/admin"))
        assertTrue(signedIn.session.adminAccount)
        val failure = runCatching {
            accounts.database.transaction { with(accounts.sessions) { insertSession(SessionKind.App, admin, "Phone", freshClient(), recentAuth = false) } }
        }
        assertTrue(failure.isFailure, "never an app session")
        assertEquals(SessionKind.Browser, authenticated(adminSession).session.kind)
    }
}
