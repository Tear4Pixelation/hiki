package io.hiki.server.accounts

import io.hiki.core.access.OrgRole
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * docs/accounts.md item 14 (M9.1): one server is one organization. Setup creates it with the first admin as its Owner,
 * it goes by the server's name, every account that joins is a member, and a server set up before gets it at startup.
 */
class ServerOrganizationTest {
    @Test
    fun setupCreatesTheOrganizationWithTheFirstAdminAsItsOwner() = accountsTest {
        assertNull(accounts.organizations.serverOrganization(), "no organization before setup")
        val (admin, _) = firstAdmin()
        val organization = assertNotNull(accounts.organizations.serverOrganization())
        assertEquals(accounts.config.serverName, organization.name, "named after the server until setup step 3 names it")
        assertEquals(organization.id, accounts.organizations.serverOrganizationId())
        assertEquals(OrgRole.Owner, accounts.organizations.roleOf(organization.id, admin.id))
        // Setup step 3 (and the admin panel later) names the server, and the organization with it.
        accounts.admin.updateSettings(Actor.Person(admin.id, null), serverName = "Ontic")
        assertEquals("Ontic", accounts.organizations.serverOrganization()?.name)
        assertEquals("Ontic", accounts.organizations.current().nameOf(organization.id))
        assertEquals(listOf(organization.id), accounts.organizations.all().map { it.id })
    }

    @Test
    fun aServerNamedBeforeItsFirstAdminNamesItsOrganizationSo() = accountsTest {
        accounts.database.transaction { setSetting(AccountAdmin.SERVER_NAME, "Family") }
        firstAdmin()
        assertEquals("Family", accounts.organizations.serverOrganization()?.name)
    }

    @Test
    fun everyAccountThatJoinsIsAMember() = accountsTest {
        val (admin, _) = firstAdmin()
        val actor = Actor.Person(admin.id, null)
        val orgId = assertNotNull(accounts.organizations.serverOrganizationId())
        // Created by an admin (a user and another server admin: both Members, only setup makes an Owner).
        val created = assertIs<AdminResult.Done<Pair<User, IssuedLink>>>(accounts.admin.createAccount("carla", "Carla", ServerRole.User, actor)).value.first
        val secondAdmin = assertIs<AdminResult.Done<Pair<User, IssuedLink>>>(accounts.admin.createAccount("root2", "Root", ServerRole.Admin, actor)).value.first
        // An invite.
        val invite = assertIs<AdminResult.Done<IssuedLink>>(accounts.admin.createInvite(InvitePayload(), actor = actor)).value
        val invited = assertIs<EnrolmentResult.Created>(accounts.enrolment.acceptInvite(invite.token(), "felix", "Felix", GOOD_PASSWORD, GOOD_PASSWORD, freshClient(), "Browser")).user
        // Open sign-up, and an invite link that lets new accounts in.
        accounts.admin.updateSettings(actor, signupOpen = true)
        val signedUp = assertIs<EnrolmentResult.Created>(accounts.enrolment.signUp("eve", "Eve", GOOD_PASSWORD, GOOD_PASSWORD, freshClient(), "Browser")).user
        // Security review L2: the sign-up spends a use of a real link in the same transaction.
        val link = assertIs<InviteLinkDirectory.CreateResult.Done>(
            accounts.inviteLinks.create(
                io.hiki.core.access.GroupScope.Org(orgId), InvitePayloadOfLink(), maxUses = 5,
                expiresAt = accounts.clock.now() + kotlin.time.Duration.parse("7d"), allowNewAccounts = true, actor = actor, orgId = orgId,
            ),
        ).link
        val throughLink = assertIs<EnrolmentResult.Created>(
            accounts.enrolment.signUpThroughInviteLink(link.id, "lina", "Lina", GOOD_PASSWORD, GOOD_PASSWORD, freshClient(), "Browser"),
        ).user
        for (user in listOf(created, secondAdmin, invited, signedUp, throughLink)) {
            assertEquals(OrgRole.Member, accounts.organizations.roleOf(orgId, user.id), user.username)
        }
        // A sign-up waiting for approval is a member once approved; a rejected one leaves no row behind.
        accounts.admin.updateSettings(actor, signupApproval = true)
        val pending = assertIs<EnrolmentResult.PendingApproval>(accounts.enrolment.signUp("nina", "Nina", GOOD_PASSWORD, GOOD_PASSWORD, freshClient(), "Browser")).user
        val rejected = assertIs<EnrolmentResult.PendingApproval>(accounts.enrolment.signUp("spam", "Spam", GOOD_PASSWORD, GOOD_PASSWORD, freshClient(), "Browser")).user
        assertNull(accounts.organizations.roleOf(orgId, pending.id), "pending accounts count for nothing yet")
        accounts.admin.approveSignup(pending.id, actor)
        assertEquals(OrgRole.Member, accounts.organizations.roleOf(orgId, pending.id))
        accounts.admin.rejectSignup(rejected.id, actor)
        assertEquals(0L, accounts.database.transaction { count("SELECT COUNT(*) FROM org_members WHERE user_id = ?", rejected.id.value) })
    }

    @Test
    fun startupGivesAServerSetUpBeforeItsOrganizationWithEveryAccountInIt() = accountsTest {
        val (admin, _) = firstAdmin()
        val actor = Actor.Person(admin.id, null)
        val felix = assertIs<AdminResult.Done<Pair<User, IssuedLink>>>(accounts.admin.createAccount("felix", "Felix", ServerRole.User, actor)).value.first
        // A server from before M9.1: no organization at all.
        accounts.database.transaction {
            execute("DELETE FROM org_members")
            execute("DELETE FROM organizations")
        }
        accounts.organizations.reloadRoster()
        assertNull(accounts.organizations.serverOrganization())
        assertEquals(1, accounts.organizations.ensureServerOrganization("hronopik.de"))
        val organization = assertNotNull(accounts.organizations.serverOrganization())
        assertEquals("hronopik.de", organization.name)
        assertEquals(OrgRole.Owner, accounts.organizations.roleOf(organization.id, admin.id), "server admins become its Owners")
        assertEquals(OrgRole.Member, accounts.organizations.roleOf(organization.id, felix.id), "every other account a Member")
        // The next start changes nothing.
        assertEquals(1, accounts.organizations.ensureServerOrganization("Other name"))
        assertEquals(organization, accounts.organizations.serverOrganization())
        assertEquals(listOf(organization.id), accounts.organizations.all().map { it.id })
    }

    @Test
    fun withSeveralOrganizationsTheOldestIsTheServers() = accountsTest {
        firstAdmin()
        val oldest = assertNotNull(accounts.organizations.serverOrganization())
        // Only development data has more than one (they were creatable before M9.1).
        clock.advance(kotlin.time.Duration.parse("1h"))
        accounts.database.transaction { createServerOrganization("Dev leftover", clock.now()) }
        assertEquals(2, accounts.organizations.ensureServerOrganization("Ignored"), "startup warns about it")
        assertEquals(oldest.id, accounts.organizations.serverOrganization()?.id)
        assertEquals(oldest.id, accounts.organizations.serverOrganizationId())
    }

    @Test
    fun aServerWithoutAccountsGetsNoOrganizationAtStartup() = accountsTest {
        assertEquals(0, accounts.organizations.ensureServerOrganization("Empty"))
        assertNull(accounts.organizations.serverOrganization(), "setup creates it with its first admin")
    }
}
