package io.hiki.app.sharing

import io.hiki.app.settings.SettingsShellRequest
import io.hiki.core.accounts.AccessCommandBody
import io.hiki.core.accounts.AccessCommandKinds
import io.hiki.core.accounts.CreateLinkRequest
import io.hiki.core.accounts.LinkAudiences
import io.hiki.core.accounts.LinkStatuses
import io.hiki.core.accounts.LinkTargetKinds
import io.hiki.core.accounts.LinkTargetRef
import io.hiki.core.accounts.SubjectKinds
import io.hiki.core.accounts.SubjectRef
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** A [WorkspaceLinksHost] that records what the Share links page asked for. */
internal class RecordingWorkspaceLinksHost : WorkspaceLinksHost {
    val snackbars = mutableListOf<Pair<String, String?>>()
    val copied = mutableListOf<String>()
    val requests = mutableListOf<SettingsShellRequest>()
    var useActions = false

    override suspend fun showSnackbar(message: String, actionLabel: String?): Boolean {
        snackbars += message to actionLabel
        return useActions && actionLabel != null
    }

    override fun copyText(text: String) {
        copied += text
    }

    override fun request(request: SettingsShellRequest) {
        requests += request
    }
}

/** Mira (an Editor) gets Full on Budget and makes a link there; the stub then answers as Jan (Admin) again. */
internal fun StubShareBackend.withMirasLink(): String = withLinkBy(StubShareBackend.MIRA)

/** [userId] gets Full on Budget and makes a link there; the stub then answers as Jan (Admin) again. */
internal fun StubShareBackend.withLinkBy(userId: String): String = runBlocking {
    apply(listOf(AccessCommandBody(AccessCommandKinds.SET_ENTRY, SubjectRef(SubjectKinds.USER, userId), pageId = StubShareBackend.BUDGET, level = "full")))
    callerId = userId
    val created = createLink(CreateLinkRequest(LinkTargetRef(LinkTargetKinds.PAGE, StubShareBackend.BUDGET), LinkAudiences.SIGNED_IN, "view")) as ShareCall.Ok
    callerId = StubShareBackend.JAN
    created.value.link.linkId
}

internal fun workspaceLinksState(backend: StubShareBackend, host: WorkspaceLinksHost = RecordingWorkspaceLinksHost()): WorkspaceLinksState =
    WorkspaceLinksState(backend, CoroutineScope(Dispatchers.Unconfined), "Ontic Labs", "Ontic", "Ontic cloud", host).also { it.ensureLoaded() }

/**
 * Workspace settings → Sharing → Share links (ui-share.md §7): Admins see their links, then one section per person, and
 * revoked links apart; members only their own, read-only with Revoke once they lost Full; the rows' ⋮ items.
 */
class WorkspaceLinksStateTest {
    @Test
    fun adminsSeeTheirLinksFirstThenOneSectionPerPersonAndRevokedApart() {
        val backend = StubShareBackend()
        val mirasLink = backend.withMirasLink()
        val host = RecordingWorkspaceLinksHost()
        val state = workspaceLinksState(backend, host)
        val response = assertNotNull(state.response)
        assertTrue(response.seesAll)
        val plan = state.plan()
        assertEquals(listOf("Your links", "Mira Kovač"), plan.sections.map { it.name })
        assertEquals(listOf("l1", "l2", "l3"), plan.sections.first().links.map { it.linkId }.sorted())
        assertEquals(listOf(mirasLink), plan.sections[1].links.map { it.linkId })
        assertEquals("Budget", plan.sections[1].links.single().targetTitle)
        assertEquals(4, plan.total)
        assertEquals(3, plan.ownTotal)

        // Revoke moves it to Revoked (with Undo offered); Restore brings it back.
        val budgetLink = plan.sections.first().links.first { it.linkId == "l1" }
        state.revokeLink(budgetLink)
        assertEquals("Link revoked" to "Undo", host.snackbars.last())
        assertEquals(listOf("l1"), state.plan().revoked.map { it.linkId })
        assertEquals(LinkStatuses.REVOKED, state.plan().revoked.single().status)
        state.restoreLink(state.plan().revoked.single())
        assertTrue(state.plan().revoked.isEmpty())
        assertEquals("Link restored", host.snackbars.last().first)

        // Search: people and pages.
        state.query = "mira"
        assertEquals(listOf("Mira Kovač"), state.plan().sections.map { it.name })
        state.query = "projects"
        assertEquals(listOf("l2"), state.plan().sections.flatMap { section -> section.links.map { it.linkId } })
    }

    @Test
    fun membersSeeOnlyTheirOwnAndAfterLosingFullOnlyOpenAndRevoke() {
        // Ben is a Viewer: only his own Full on Budget lets him share it.
        val backend = StubShareBackend()
        val bensLink = backend.withLinkBy(StubShareBackend.BEN)
        backend.callerId = StubShareBackend.BEN
        val state = workspaceLinksState(backend)
        assertFalse(assertNotNull(state.response).seesAll)
        assertEquals(listOf(bensLink), state.plan().sections.flatMap { section -> section.links.map { it.linkId } })
        assertEquals("Your links", state.plan().sections.single().name)
        val link = state.plan().sections.single().links.single()
        assertEquals(listOf("Link settings", "Copy link", "Open page", "Open sharing of Budget", "Reset link", "Revoke"), state.moreActions(link).map { it.text })

        // Jan takes Ben's Full away: his link stays listed, read-only, with Open page, Open sharing and Revoke only.
        backend.callerId = StubShareBackend.JAN
        runBlocking { backend.apply(listOf(AccessCommandBody(AccessCommandKinds.SET_ENTRY, SubjectRef(SubjectKinds.USER, StubShareBackend.BEN), pageId = StubShareBackend.BUDGET, level = null))) }
        backend.callerId = StubShareBackend.BEN
        runBlocking { state.reload() }
        val readOnly = state.plan().sections.single().links.single()
        assertFalse(readOnly.mayManage)
        assertEquals(listOf("Open page", "Open sharing of Budget", "Revoke"), state.moreActions(readOnly).map { it.text })
        state.moreActions(readOnly).first { it.text == "Revoke" }.onClick()
        assertEquals(listOf(bensLink), state.plan().revoked.map { it.linkId }, "the creator may revoke it")

        // Open page and Open sharing leave Settings for the shell.
        val host = state.host as RecordingWorkspaceLinksHost
        state.openPage(readOnly)
        state.openSharing(readOnly)
        assertEquals(listOf<SettingsShellRequest>(SettingsShellRequest.OpenPage(StubShareBackend.BUDGET), SettingsShellRequest.OpenPageSharing(StubShareBackend.BUDGET)), host.requests)
    }

    @Test
    fun theShareDialogsRowMenusHoldLevelsApartFromEverythingElse() {
        val backend = StubShareBackend()
        val state = ShareDialogState(
            backend, SharedPageInfo(StubShareBackend.BUDGET, "Budget", "Ontic Labs › Projects"), RecordingShareHost(),
            CoroutineScope(Dispatchers.Unconfined), { id -> stubTitles[id] },
        ).also { it.load() }
        val own = assertNotNull(state.response).links.first { it.linkId == "l1" }
        assertEquals(listOf("Link settings", "Copy link", "Reset link", "Revoke"), linkMoreActions(state, own).map { it.text })
        assertTrue(linkMoreActions(state, own).last().danger, "Revoke is the danger item, last")
        val inherited = state.response!!.links.firstOrNull { it.inherited }
        if (inherited != null) {
            assertEquals(listOf("Copy link", "Open sharing of Projects"), linkMoreActions(state, inherited).map { it.text })
        }
    }
}
