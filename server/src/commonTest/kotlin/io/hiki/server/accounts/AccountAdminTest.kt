package io.hiki.server.accounts

import io.hiki.core.access.UserId
import io.hiki.server.ServerConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The admin panel's queries and actions (A31, ui-admin.md) and the server CLI (A6). */
class AccountAdminTest {
    @Test
    fun theLastAdminCantBeDemotedDisabledOrDeleted() = accountsTest {
        val (admin, _) = firstAdmin()
        val (other, _) = member(admin, "second")
        val actor = Actor.Person(other.id, null)
        assertEquals(AdminResult.Failed(AuthRefusal.LastAdmin), accounts.admin.setServerRole(admin.id, ServerRole.User, actor))
        assertEquals(AdminResult.Failed(AuthRefusal.LastAdmin), accounts.admin.setDisabled(admin.id, true, actor))
        assertEquals(AdminResult.Failed(AuthRefusal.LastAdmin), accounts.admin.deleteUser(admin.id, actor))
        assertTrue(accounts.admin.listUsers().single { it.user.id == admin.id }.isLastAdmin)
        assertIs<AdminResult.Done<User>>(accounts.admin.setServerRole(other.id, ServerRole.Admin, Actor.Person(admin.id, null)))
        assertFalse(accounts.admin.listUsers().single { it.user.id == admin.id }.isLastAdmin)
        assertIs<AdminResult.Done<User>>(accounts.admin.setServerRole(admin.id, ServerRole.User, actor), "with two admins, one can go")
        assertEquals(AdminResult.Failed(AuthRefusal.LastAdmin), accounts.admin.setServerRole(other.id, ServerRole.User, Actor.Person(admin.id, null)))
    }

    @Test
    fun nobodyDisablesOrDeletesThemselves() = accountsTest {
        val (admin, _) = firstAdmin()
        member(admin, "second", role = ServerRole.Admin)
        assertEquals(AdminResult.Failed(AuthRefusal.NotYourself), accounts.admin.setDisabled(admin.id, true, Actor.Person(admin.id, null)))
        assertEquals(AdminResult.Failed(AuthRefusal.NotYourself), accounts.admin.deleteUser(admin.id, Actor.Person(admin.id, null)))
    }

    @Test
    fun disablingSignsOutAndDeletingLeavesATombstone() = accountsTest {
        val (admin, _) = firstAdmin()
        val actor = Actor.Person(admin.id, null)
        val (member, session) = member(admin, "mira")
        assertIs<AdminResult.Done<User>>(accounts.admin.setDisabled(member.id, true, actor))
        assertEquals(SessionEndReason.Disabled, assertIs<SessionLookup.Ended>(accounts.sessions.authenticate(session.secret, SessionKind.Browser, freshClient())).reason)
        assertEquals(listOf("mira"), accounts.admin.listUsers(UserFilter.Disabled).map { it.user.username })
        assertIs<AdminResult.Done<User>>(accounts.admin.setDisabled(member.id, false, actor))
        assertIs<SignInResult.SignedIn>(accounts.signIn.signIn("mira", GOOD_PASSWORD, freshClient(), "Browser", null))
        val nameBefore = accounts.user(member.id)!!.displayName
        assertEquals(nameBefore, accounts.user(member.id)!!.shownName)
        assertIs<AdminResult.Done<Unit>>(accounts.admin.deleteUser(member.id, actor))
        assertEquals(UserStatus.Deleted, accounts.user(member.id)!!.status)
        // The tombstone keeps the display name: what the account wrote stays under it, marked (guest-accounts.md §8).
        assertEquals(nameBefore, accounts.user(member.id)!!.displayName)
        assertEquals("$nameBefore (deleted)", accounts.user(member.id)!!.shownName)
        assertEquals("$nameBefore (deleted)", ShownNames.of(nameBefore, UserStatus.Deleted.name))
        assertEquals(nameBefore, ShownNames.of(nameBefore, UserStatus.Disabled.name), "only deletion marks the name")
        assertNull(accounts.admin.userDetail(member.id))
        assertEquals(SignInResult.Failed(Refused(AuthRefusal.WrongCredentials)), accounts.signIn.signIn("mira", GOOD_PASSWORD, freshClient(), "Browser", null))
        assertEquals(
            AdminResult.Failed(FieldRefusals(mapOf("username" to AuthRefusal.UsernameTaken))),
            accounts.admin.createAccount("mira", "Another Mira", ServerRole.User, actor),
            "the tombstone keeps the username reserved",
        )
        assertFalse(accounts.admin.listUsers().any { it.user.id == member.id })
    }

    @Test
    fun resettingTwoFactorRemovesItAndSignsOut() = accountsTest {
        val (admin, _) = firstAdmin()
        val (member, session) = member(admin, "mira")
        accounts.twoFactor.beginEnrolment(member)
        val secret = io.hiki.server.crypto.Base32.decode(accounts.twoFactor.beginEnrolment(member).secretBase32)!!
        accounts.twoFactor.confirmEnrolment(member, io.hiki.server.crypto.Totp.codeAt(secret, io.hiki.server.crypto.Totp.stepAt(clock.now().epochSeconds)), Actor.Person(member.id, null), freshClient())
        assertEquals(listOf("admin"), accounts.admin.listUsers(UserFilter.NoTwoFactor).map { it.user.username })
        assertEquals(listOf("admin"), accounts.admin.adminsWithoutTwoFactor().map { it.username })
        assertIs<AdminResult.Done<Unit>>(accounts.admin.resetTwoFactor(member.id, Actor.Person(admin.id, null)))
        assertFalse(accounts.twoFactor.status(member.id).enabled)
        assertEquals(0, accounts.twoFactor.status(member.id).recoveryCodesLeft)
        assertEquals(SessionEndReason.RevokedByAdmin, assertIs<SessionLookup.Ended>(accounts.sessions.authenticate(session.secret, SessionKind.Browser, freshClient())).reason)
        assertIs<SignInResult.SignedIn>(accounts.signIn.signIn("mira", GOOD_PASSWORD, freshClient(), "Browser", null), "signs in with the password alone")
    }

    @Test
    fun usersSessionsAndSettingsForThePanel() = accountsTest {
        val (admin, adminSession) = firstAdmin()
        val actor = Actor.Person(admin.id, adminSession.sessionId)
        clock.advance(1.seconds)
        member(admin, "mira.k")
        clock.advance(1.seconds)
        member(admin, "tomas")
        assertEquals(listOf("tomas", "mira.k", "admin"), accounts.admin.listUsers().map { it.user.username })
        assertEquals(listOf("mira.k"), accounts.admin.listUsers(search = "MIRA").map { it.user.username })
        assertEquals(listOf("admin"), accounts.admin.listUsers(UserFilter.Admins).map { it.user.username })
        val detail = assertNotNull(accounts.admin.userDetail(admin.id))
        assertTrue(detail.hasPassword)
        assertEquals(1, detail.summary.sessions)
        val all = accounts.admin.listSessions()
        assertEquals(3, all.size)
        assertEquals(listOf("admin", "mira.k", "tomas"), all.map { it.username })
        assertTrue(accounts.admin.listSessions(SessionKind.App).isEmpty())
        accounts.admin.revokeSession(all.last().sessionId, actor)
        assertEquals(2, accounts.admin.listSessions().size)
        assertEquals(1, accounts.admin.revokeAllSessionsOf(UserId(all[1].userId!!), actor))

        val defaults = accounts.admin.identitySettings()
        assertEquals(IdentitySettings("hiki.test", SignupSettings(open = false, approval = false), true, TwoFactorRequirement.Nobody, true), defaults)
        val changed = assertIs<AdminResult.Done<IdentitySettings>>(
            accounts.admin.updateSettings(actor, serverName = "Hiki at home", requireTwoFactor = TwoFactorRequirement.Admins, dailyBackups = false),
        ).value
        assertEquals("Hiki at home", changed.serverName)
        assertEquals("Hiki at home", accounts.admin.serverName())
        assertEquals(TwoFactorRequirement.Admins, changed.requireTwoFactor)
        assertFalse(changed.dailyBackups)
        assertIs<AdminResult.Failed>(accounts.admin.updateSettings(actor, serverName = "  "))
        val actions = accounts.admin.auditEvents().map { it.action }
        for (expected in listOf("account.setupCompleted", "account.created", "session.revoked", "session.revokedAll", "settings.changed")) {
            assertTrue(expected in actions, "$expected in $actions")
        }
        assertTrue(accounts.admin.auditEvents(actionPrefix = "settings.").all { it.action == "settings.changed" && it.actorUserId == admin.id.value })
    }

    /** The CLI works on the data directory of a running server (another `Accounts` on the same file, A6). */
    @Test
    fun theCliCreatesLinksAndResetsTwoFactorOnALiveDirectory() = accountsTest {
        val config = ServerConfig(dataDirectory = directory, publicOrigin = TEST_ORIGIN)
        val output = ArrayList<String>()
        assertEquals(0, runAdminCli(listOf("setup-link"), config) { output += it })
        val setupPath = assertNotNull(Regex("$TEST_ORIGIN(/setup/[A-Za-z0-9_-]+)").find(output.last())).groupValues[1]
        assertTrue(assertNotNull(accounts.enrolment.setupView(setupPath.substringAfterLast('/'))).firstAdmin, "the running server sees the CLI's link")
        val created = accounts.enrolment.completeSetup(setupPath.substringAfterLast('/'), "root", "Root", GOOD_PASSWORD, GOOD_PASSWORD, freshClient(), "Browser")
        val admin = assertIs<EnrolmentResult.Created>(created).user
        assertTrue(admin.isAdminAccount)
        assertEquals(1, runAdminCli(listOf("setup-link"), config) { output += it }, "no setup link once the admin account exists")
        // M9.7: people's accounts don't get the server role; create-admin points to setup-link.
        assertEquals(1, runAdminCli(listOf("create-admin", "Second", "Second", "Admin"), config) { output += it })
        assertNull(accounts.userByUsername("second"))
        assertEquals(0, runAdminCli(listOf("reset-link", "root"), config) { output += it })
        val resetToken = assertNotNull(Regex("/reset/([A-Za-z0-9_-]+)").find(output.last())).groupValues[1]
        assertEquals(admin.id, accounts.enrolment.resetView(resetToken)!!.account.id)
        assertEquals(0, runAdminCli(listOf("reset-2fa", "root"), config) { output += it })
        assertEquals(1, runAdminCli(listOf("reset-link", "nobody"), config) { output += it })
        assertEquals(2, runAdminCli(listOf("frobnicate"), config) { output += it })
        assertEquals(2, runAdminCli(emptyList(), config) { output += it })
        val cliEvents = accounts.admin.auditEvents().filter { it.actorKind == "cli" }.map { it.action }
        assertTrue(listOf("setupLink.created", "resetLink.created", "twoFactor.reset").all { it in cliEvents }, "$cliEvents")
    }
}
