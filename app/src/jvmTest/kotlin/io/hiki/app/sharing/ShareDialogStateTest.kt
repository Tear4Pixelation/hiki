package io.hiki.app.sharing

import io.hiki.core.access.AccessLevel
import io.hiki.core.accounts.AccessCommandKinds
import io.hiki.core.accounts.LinkAudiences
import io.hiki.core.accounts.PersonKinds
import io.hiki.core.accounts.PersonSummary
import io.hiki.core.accounts.SubjectKinds
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The share dialog's logic (ui-share.md §1.3–§1.8) over the TEMPORARY stub, which resolves with core's real rules. */
class ShareDialogStateTest {
    @Test
    fun loadsTheMockupRows() {
        val state = stubDialogState()
        val response = assertNotNull(state.response)
        assertTrue(response.canShare)
        assertEquals("orgAdmin", response.you.reason)
        // Members before guests (§1.4): Ben (via Projects), then Anna (guest, set here).
        assertEquals(listOf(StubShareBackend.BEN, StubShareBackend.ANNA), response.people.map { it.subject.id })
        val ben = response.people.first()
        assertTrue(ben.source.inherited)
        assertEquals("via Projects", sourcePhrase(ben.source, ben.changedHere, stubTitles::get))
        assertEquals(listOf("Budget line", "Vendor"), response.typesSharedAlong.map { it.name })
        assertEquals(2, response.links.size)
        assertEquals("Password · Until 1 December", linkSupport(response.links.first { it.linkId == "l1" }, stubTitles::get, ::dayMonth))
        assertEquals("via Projects", linkSupport(response.links.first { it.linkId == "l2" }, stubTitles::get, ::dayMonth))
    }

    @Test
    fun loweringOnePersonAppliesAtOnceWithUndo() {
        val host = RecordingShareHost().apply { useActions = true }
        val backend = StubShareBackend()
        val state = stubDialogState(backend, host = host)
        val ben = state.response!!.people.first { it.subject.id == StubShareBackend.BEN }
        state.setPersonLevel(ben, AccessLevel.View)
        assertEquals("Ben Hartmann can now view" to "Undo", host.snackbars.last())
        // Undo removed the override again: Ben is back to Can edit via Projects.
        val after = state.response!!.people.first { it.subject.id == StubShareBackend.BEN }
        assertEquals(WireLevels.EDIT, after.level)
        assertTrue(after.source.inherited)
    }

    @Test
    fun changingAnInheritedRowWritesChangedHereAndRestoreRemovesIt() {
        val state = stubDialogState()
        state.setPersonLevel(state.response!!.people.first { it.subject.id == StubShareBackend.BEN }, AccessLevel.View)
        val changed = state.response!!.people.first { it.subject.id == StubShareBackend.BEN }
        assertTrue(changed.changedHere)
        assertEquals(WireLevels.EDIT, changed.inheritedLevel)
        state.restore(changed)
        assertTrue(!state.response!!.people.first { it.subject.id == StubShareBackend.BEN }.changedHere)
    }

    @Test
    fun loweringTheCapAsksWhatChangesAndKeepMyAccessSendsOneCallWithTwoCommands() {
        val backend = StubShareBackend(callerId = StubShareBackend.MIRA)
        val state = stubDialogState(backend)
        state.setMembersCap(AccessLevel.None)
        val dialog = assertIs<ShareSmallDialog.WhatChanges>(state.smallDialog)
        val preview = assertNotNull(dialog.preview)
        assertTrue(preview.lowersOwnAccess)
        assertTrue(preview.ownAccessFromRole)
        assertEquals("Restrict Everyone in Ontic Labs?", dialog.title)
        state.confirmWhatChanges(keepMyAccess = true)
        val call = backend.appliedCommands.last()
        assertEquals(2, call.size)
        assertEquals(SubjectKinds.USER, call[0].subject.kind)
        assertEquals(StubShareBackend.MIRA, call[0].subject.id)
        assertEquals(WireLevels.FULL, call[0].level)
        assertEquals(SubjectKinds.WORKSPACE_MEMBERS, call[1].subject.kind)
        assertEquals(WireLevels.NONE, call[1].level)
        // Mira kept full access through her own entry.
        assertEquals(WireLevels.FULL, state.response!!.you.level)
    }

    @Test
    fun pickerDefaultsToCanViewForGuestsAndSharesAsOneCall() {
        val host = RecordingShareHost()
        val backend = StubShareBackend()
        val state = stubDialogState(backend, host = host)
        state.pick(PersonSummary("u-mira", "mira.k", "Mira Kovač", PersonKinds.MEMBER, "Editor"))
        assertEquals(AccessLevel.Edit, state.picker.level)
        state.pick(PersonSummary(StubShareBackend.SAM, "sam.reed", "Sam Reed", PersonKinds.USER))
        assertEquals(AccessLevel.View, state.picker.level)
        state.sharePicked()
        assertEquals(2, backend.appliedCommands.last().size)
        assertTrue(state.picker.picked.isEmpty())
        assertEquals("Shared with Mira Kovač and Sam Reed. They'll see it in Shared with me", host.snackbars.last().first)
    }

    @Test
    fun unknownUsernameShowsTheFieldError() {
        // Someone who may not invite guests here (guest-accounts.md Q2; otherwise ShareGuestInviteTest's invite offer).
        val state = stubDialogState(StubShareBackend().also { it.guestInviteRefusal = io.hiki.core.accounts.GuestRefusals.MAY_NOT_INVITE })
        state.onQueryChange("sam.r")
        state.submitQuery()
        assertEquals("No account @sam.r on Ontic cloud. You can't invite guests", state.picker.error)
        state.onQueryChange("sam.re")
        assertNull(state.picker.error)
    }

    @Test
    fun createLinkShowsLinkCreatedAndTheEleventhIsRefused() {
        val host = RecordingShareHost()
        val backend = StubShareBackend()
        val state = stubDialogState(backend, host = host)
        state.openNewLink()
        assertEquals(LinkAudiences.ORG_MEMBERS, state.linkEditor!!.audience)
        state.togglePassword(true)
        state.linkEditor!!.password = "short"
        state.createLink()
        assertEquals("Use at least 8 characters", state.linkEditor!!.passwordError)
        state.linkEditor!!.password = "long enough"
        state.linkEditor!!.repeat = "long enough"
        state.createLink()
        assertEquals("Link created", state.linkEditor!!.title("Ontic"))
        assertTrue(state.linkEditor!!.createdUrl!!.startsWith("https://example.invalid/s/"))
        state.closeLinkEditor()
        repeat(8) {
            state.openNewLink()
            state.createLink()
            state.closeLinkEditor()
        }
        // 10 own links now (l1 + 9 created): the 11th shows the banner.
        state.openNewLink()
        assertEquals("A page can have at most 10 links", state.linksError)
        assertNull(state.linkEditor)
    }

    @Test
    fun revokeAppliesAtOnceWithUndo() {
        val host = RecordingShareHost().apply { useActions = true }
        val state = stubDialogState(host = host)
        state.revokeLink(state.response!!.links.first { it.linkId == "l1" })
        assertEquals("Link revoked" to "Undo", host.snackbars.last())
        assertTrue(state.response!!.links.any { it.linkId == "l1" })
    }

    @Test
    fun excludingAnInheritedLinkWritesNoneHere() {
        val backend = StubShareBackend()
        val state = stubDialogState(backend)
        state.setLinkExcluded(state.response!!.links.first { it.linkId == "l2" }, excluded = true)
        val command = backend.appliedCommands.last().single()
        assertEquals(AccessCommandKinds.SET_ENTRY, command.kind)
        assertEquals(SubjectKinds.LINK, command.subject.kind)
        assertEquals(WireLevels.NONE, command.level)
        assertTrue(state.response!!.links.first { it.linkId == "l2" }.excludedHere)
        assertEquals("Excluded from this page", linkSupport(state.response!!.links.first { it.linkId == "l2" }, stubTitles::get, ::dayMonth))
    }

    @Test
    fun viewAsAnnaSeesHerTreeWithinTheCallersView() {
        val host = RecordingShareHost()
        val state = stubDialogState(host = host)
        val anna = state.viewAsOptions().first { it.subject == "user:${StubShareBackend.ANNA}" }
        assertEquals("Guest · can view", anna.description)
        state.viewAs(anna)
        val view = host.viewedAs.single()
        assertEquals(setOf(StubShareBackend.BUDGET, StubShareBackend.Q3_FORECAST, StubShareBackend.VENDORS), view.visiblePages)
        assertEquals("Viewing as **Anna Novak** · can view · 3 pages", view.bannerText)
        assertEquals("Shared with Anna", view.railSection)
    }

    @Test
    fun readOnlyForAGuest() {
        val state = stubDialogState(StubShareBackend(callerId = StubShareBackend.ANNA))
        assertTrue(state.readOnly)
        assertTrue(state.response!!.links.isEmpty())
    }

    @Test
    fun typeModeWritesTypeGrants() {
        val backend = StubShareBackend()
        val state = ShareDialogState(
            backend, SharedPageInfo(StubShareBackend.BUDGET_LINE, "Budget line", "Type · 24 pages"), RecordingShareHost(),
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined), { null }, typeId = StubShareBackend.BUDGET_LINE,
        ).also { it.load() }
        val ben = state.typeResponse!!.grants.first { it.subject.id == StubShareBackend.BEN }
        assertTrue(ben.canChangeType)
        state.toggleCanChangeType(ben)
        assertTrue(!state.typeResponse!!.grants.first { it.subject.id == StubShareBackend.BEN }.canChangeType)
        val command = backend.appliedCommands.last().single()
        assertEquals(AccessCommandKinds.SET_TYPE_GRANT, command.kind)
        assertEquals("view", command.schema)
    }

    /**
     * As a template: it opens on the links list, not in a new link's editor (the user, 2026-12-02); Create link opens the
     * editor and Cancel leaves it again (2026-11-24), and Add to workspace copies the type into the chosen workspace
     * (another one than this by default) with the chosen dependencies.
     */
    @Test
    fun templateOpensOnTheListAndAddToWorkspaceImports() {
        val backend = StubShareBackend()
        val host = RecordingShareHost()
        val state = ShareDialogState(
            backend, SharedPageInfo(StubShareBackend.BUDGET_LINE, "Budget line", "Type · 24 pages"), host,
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined), { null }, typeId = StubShareBackend.BUDGET_LINE,
        ).also { it.load() }
        state.chooseTypeShare(TypeShareChoice.Template)
        assertNull(state.linkEditor, "As a template opens on its links list")
        state.openTemplateLinkEditor()
        val editor = assertNotNull(state.linkEditor)
        assertTrue(editor.creating)
        assertEquals(LinkAudiences.SIGNED_IN, editor.audience, "Create link opens the template editor")
        state.closeLinkEditor()
        assertNull(state.linkEditor)
        state.chooseTypeShare(TypeShareChoice.Pages)
        state.openNewLink()
        state.chooseTypeShare(TypeShareChoice.Template)
        assertNull(state.linkEditor, "switching to As a template closes an open editor")

        val targets = assertNotNull(state.templateTargets)
        assertEquals(2, targets.size)
        assertEquals("personal", state.templateTarget?.workspaceId, "another workspace than this one by default")
        state.addTemplateToWorkspace()
        assertEquals("Added Budget line to Personal", host.snackbars.last().first)
        state.templateTarget = targets.first { it.workspaceId == backend.workspaceId }
        state.addTemplateToWorkspace()
        assertEquals("Added Budget line 2 to Ontic Labs", host.snackbars.last().first)
    }

    /**
     * As a template (the user, 2026-11-24): the description page and the self-contained saved views are on by default
     * and go with the import; a view travels only while the Types it uses are chosen, the rest are counted.
     */
    @Test
    fun templateCarriesTheDescriptionAndSelfContainedSavedViews() {
        val backend = StubShareBackend()
        val state = ShareDialogState(
            backend, SharedPageInfo(StubShareBackend.BUDGET_LINE, "Budget line", "Type · 24 pages"), RecordingShareHost(),
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined), { null }, typeId = StubShareBackend.BUDGET_LINE,
        ).also { it.load() }
        val response = assertNotNull(state.typeResponse)
        assertTrue(state.templateDescription && state.templateSavedViews)
        val dependency = response.dependsOn.firstOrNull()?.typeId
        if (dependency != null) {
            assertEquals(listOf("Table", "By category"), state.templateViewsIncluded)
            assertEquals(1, state.templateViewsLeftOut)
            state.templateDependencies.remove(dependency)
        }
        assertEquals(listOf("Table"), state.templateViewsIncluded)
        assertEquals(2, state.templateViewsLeftOut)
        assertEquals("Table · 2 views use other types", templateSavedViewsText(state.templateViewsIncluded, state.templateViewsLeftOut))
        assertEquals("1 view uses other types", templateSavedViewsText(emptyList(), 1))
        assertEquals("This type has no saved views", templateSavedViewsText(emptyList(), 0))
    }

    @Test
    fun wordsAndPaths() {
        assertEquals(LinkPath.Token("k7Qm2xV9pLwR"), linkPathOf("/s/k7Qm2xV9pLwR"))
        assertEquals(LinkPath.Opened("l1"), linkPathOf("/s/l/l1"))
        assertNull(linkPathOf("/w/ontic"))
        assertEquals("Hiki-Expect-User" to "l:l1", expectUserHeader("l1"))
        assertEquals("Why Ben can edit", whyTitle("Ben Hartmann", "edit"))
        assertEquals("Why you have full access", whyTitle(null, "full"))
        assertEquals("Budget and its 2 subpages", pageWithSubpages("Budget", 3))
        assertEquals("You no longer have access to 3 pages", lostAccessTitle(listOf("A", "B", "C")))
        assertEquals("1 December", dayMonth(1_796_119_200_000L))
        assertEquals(listOf("Budget"), treeAsSeenBy(listOf(io.hiki.app.sidebar.SidebarNode(io.hiki.app.sidebar.PageId("p"), "Projects", null, listOf(io.hiki.app.sidebar.SidebarNode(io.hiki.app.sidebar.PageId("b"), "Budget", null)))), setOf("b")).map { it.title })
    }
}
