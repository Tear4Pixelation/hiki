package io.hiki.app.accounts

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * M9.1 (ui-agents.md §5): the switcher without an organization level. The personal workspace first (tagged Personal),
 * then the server's shared workspaces under the server's name with Browse, then Shared with me (pure).
 */
class OrganizationSwitcherTest {
    private val server = ServerSummary(
        serverKey = "s1", kind = ServerKind.Hosted, origin = "https://hiki.test", host = "hiki.test", displayName = "Ontic",
        account = AccountSummary("u1", "jan", "Jan", isServerAdmin = false), signedOut = null, workspaceCount = 0,
    )

    private fun entry(id: String, name: String, organizationId: String? = null, guest: Boolean = false, ownedByMe: Boolean = organizationId == null && !guest) = WorkspaceEntry(
        "s1", id, name, isGuest = guest, role = if (guest) null else "editor", ownedByMe = ownedByMe,
        ownerKind = if (organizationId != null || guest) "org" else "user", isOpen = false,
        organizationId = organizationId.takeIf { !guest }, organizationName = if (organizationId != null && !guest) "Ontic Labs Inc." else null,
    )

    @Test
    fun personalFirstWithItsTagThenTheSharedWorkspacesUnderTheServersName() {
        val section = SwitcherSection.of(
            server,
            listOf(
                entry("w1", "Research", "ontic"),
                entry("other", "Anna's notes", ownedByMe = false),
                entry("p", "Jan's notes"),
                entry("w0", "Engineering", "ontic"),
                entry("g", "Shared page", guest = true),
            ),
            organizations = listOf(OrganizationInfo("ontic", "Ontic Labs Inc.", "member", canCreateWorkspaces = true, administers = false)),
            directory = listOf(
                DirectoryEntry("s1", "w2", "Handbook", "ontic", joinable = true),
                DirectoryEntry("s1", "w3", "Board", "ontic", joinable = false),
            ),
        )
        // The account's own personal workspace leads (tagged), even where another name sorts first.
        assertEquals(listOf("Jan's notes", "Anna's notes"), section.personal.map { it.name })
        assertEquals(listOf(true, false), section.personal.map { it.isMyPersonal })
        // One group of shared workspaces, labelled with the server's name, not the organization's.
        assertEquals("Ontic", section.sharedLabel)
        assertTrue(section.hasAccounts, "a hosted server tags the personal workspace")
        assertEquals(listOf("Engineering", "Research"), section.sharedWorkspaces.map { it.name })
        assertFalse(section.sharedWorkspaces.any { it.isMyPersonal }, "shared workspaces carry no Personal tag")
        val shared = section.shared!!
        assertEquals("ontic", shared.organizationId, "the organization stays the anchor (sent with New workspace, tolerated)")
        assertEquals(listOf("Handbook"), shared.joinable.map { it.name })
        assertEquals(listOf("Board"), shared.closed.map { it.name })
        assertEquals(1, shared.browseCount)
        assertEquals(listOf("Shared page"), section.sharedWithMe.map { it.name }, "a guest's workspace stays under Shared with me")
        assertEquals(
            listOf("Jan's notes", "Anna's notes", "Engineering", "Research", "Shared page"),
            section.listedWorkspaces.map { it.name },
            "the switcher's order: personal, shared, Shared with me",
        )
    }

    @Test
    fun severalOrganizationsFromAnOlderServerMergeIntoOneGroup() {
        val section = SwitcherSection.of(
            server,
            listOf(entry("w1", "Engineering", "ontic"), entry("w2", "Ops", "rival")),
            organizations = listOf(
                OrganizationInfo("rival", "Rival", "admin", canCreateWorkspaces = false, administers = true),
                OrganizationInfo("ontic", "Ontic", "member", canCreateWorkspaces = true, administers = false),
            ),
        )
        assertEquals(listOf("Engineering", "Ops"), section.sharedWorkspaces.map { it.name })
        assertEquals("ontic", section.shared?.organizationId)
        assertTrue(section.shared!!.administers && section.shared!!.canCreateWorkspaces)
    }

    @Test
    fun noOrganizationNoSharedGroup() {
        val section = SwitcherSection.of(server, listOf(entry("p", "Jan's notes"), entry("g", "Shared page", guest = true)))
        assertNull(section.shared)
        assertTrue(section.sharedWorkspaces.isEmpty())
        assertEquals(listOf("Jan's notes", "Shared page"), section.listedWorkspaces.map { it.name })
    }
}
