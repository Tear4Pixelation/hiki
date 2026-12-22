package io.hiki.app.accounts

import io.hiki.app.identity.hiddenSupportText
import io.hiki.app.identity.hiddenWhenText
import io.hiki.app.identity.hiddenWorkspaceText
import io.hiki.app.identity.newWorkspaceNoticeText
import io.hiki.core.accounts.GroupRef
import io.hiki.core.accounts.GroupScopeRef
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** ui-groups.md §5: hidden workspaces leave the switcher and land in Browse; the New notice's words. */
class ConsentSwitcherTest {
    private val server = ServerSummary("k", ServerKind.Hosted, "https://h", "h", "Hiki", null, null, 4)
    private val engineering = GroupRef("g-eng", "Engineering", GroupScopeRef("org", "o-ontic", "Ontic"))
    private val reviewers = GroupRef("g-rev", "Reviewers", GroupScopeRef("workspace", "w-labs", "Ontic Labs"))

    private fun workspace(id: String, name: String, organization: Boolean = true, guest: Boolean = false, hidden: Boolean = false, isNew: Boolean = false) = WorkspaceEntry(
        "k", id, name, isGuest = guest, role = if (guest) null else "viewer", ownedByMe = false, ownerKind = if (organization) "org" else "user", isOpen = false,
        organizationId = if (organization) "o-ontic" else null, organizationName = if (organization) "Ontic" else null,
        isNew = isNew, hidden = hidden, hiddenAt = if (hidden) 1_700_000_000_000 else null, reachedVia = if (isNew || hidden) listOf(engineering) else emptyList(),
    )

    @Test
    fun hiddenWorkspacesLeaveTheSwitcherAndCountInBrowse() {
        val section = SwitcherSection.of(
            server,
            listOf(
                workspace("w-labs", "Ontic Labs"),
                workspace("w-research", "Research", hidden = true),
                workspace("w-new", "Design", isNew = true),
                workspace("w-holidays", "Holidays", organization = false, guest = true, hidden = true),
                workspace("w-groceries", "Groceries", organization = false, guest = true),
            ),
            organizations = listOf(OrganizationInfo("o-ontic", "Ontic", "member", canCreateWorkspaces = false, administers = false)),
            directory = listOf(DirectoryEntry("k", "w-ds", "Design system", "o-ontic", joinable = true)),
        )
        val ontic = section.shared!!
        assertEquals(listOf("Design", "Ontic Labs"), ontic.workspaces.map { it.name })
        assertEquals(listOf("Research"), ontic.hidden.map { it.name })
        // "Browse Ontic workspaces" counts hidden plus joinable ones (§5.3).
        assertEquals(2, ontic.browseCount)
        assertEquals(listOf("Groceries"), section.sharedWithMe.map { it.name })
        assertEquals(listOf("Holidays"), section.hidden.map { it.name })
        assertTrue(ontic.workspaces.single { it.name == "Design" }.isNew)
    }

    @Test
    fun anOrganizationWithOnlyAHiddenWorkspaceStillOffersBrowse() {
        val section = SwitcherSection.of(server, listOf(workspace("w-research", "Research", hidden = true)))
        val ontic = section.shared!!
        assertEquals("Ontic", ontic.organizationName)
        assertEquals(1, ontic.browseCount)
        assertTrue(ontic.workspaces.isEmpty())
    }

    @Test
    fun theNoticeNamesTheGroupsThatBroughtIt() {
        assertEquals(
            "You can see **Research** because you’re in **Engineering**, an Ontic group. It now syncs to this device.",
            newWorkspaceNoticeText("Research", listOf(engineering), isGuest = false),
        )
        assertEquals(
            "You can see **Ontic Labs** because you’re in **Reviewers**, a group in Ontic Labs. It now syncs to this device.",
            newWorkspaceNoticeText("Ontic Labs", listOf(reviewers), isGuest = false),
        )
        assertEquals(
            "You can see **Research** because you’re in **Engineering** and **Reviewers**. It now syncs to this device.",
            newWorkspaceNoticeText("Research", listOf(engineering, reviewers), isGuest = false),
        )
        assertEquals("You can see **Research** because an admin added you. It now syncs to this device.", newWorkspaceNoticeText("Research", emptyList(), isGuest = false))
        assertEquals(
            "Research is hidden on all your devices. Bring it back from Browse Ontic workspaces.",
            hiddenWorkspaceText("Research", "Ontic"),
        )
    }

    @Test
    fun hiddenRowsSayWhenAndThatTheyDontSync() {
        val day = 86_400_000L
        val now = 1_700_000_000_000L
        assertEquals("hidden today", hiddenWhenText(now, now))
        assertEquals("hidden yesterday", hiddenWhenText(now - day, now))
        assertEquals("Through Engineering · hidden today · not synced", hiddenSupportText(workspace("w-research", "Research", hidden = true).copy(hiddenAt = now), now))
    }
}
