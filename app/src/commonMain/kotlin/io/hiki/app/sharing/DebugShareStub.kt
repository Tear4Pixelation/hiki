package io.hiki.app.sharing

import io.hiki.app.sidebar.SidebarNode
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.PageCapabilities

/*
 * TEMPORARY (M8.5, until HttpShareBackend exists): the debug entry point of the share UI. With it, the app's Share
 * button opens the real dialog over a StubShareBackend that mirrors the open workspace's page tree (the mockup's people
 * and links are seeded onto its first pages), so the dialog can be tried in the running app. Desktop: start the app
 * with `HIKI_DEBUG_SHARE_STUB=1`; web: add `?debugShare` to the address. Remove with StubShareBackend.
 */

/** TEMPORARY: the debug [ShellSharing] over [StubShareBackend], mirroring [tree] (called again as the tree changes). */
class DebugStubSharing(
    override val workspaceName: String,
    private val tree: () -> List<SidebarNode>,
    private val copy: (String) -> Unit = {},
) : ShellSharing {
    // An organization member outside the workspace to pick (debug stub only): the "From Ontic" tag and the Properties
    // panel (ui-share.md §1.10).
    private val stub = StubShareBackend(
        workspaceName = workspaceName,
        people = StubShareBackend.defaultPeople() + StubPerson("u-nina", "Nina Berg", "nina.b", io.hiki.core.accounts.PersonKinds.ORG_MEMBER),
        // A server with a longest link lifetime: the date picker's bound and the "Links expire on this server" prompt.
        maxLifetimeDays = 365,
    )
    override val backend: ShareBackend get() = stub.also { syncPages() }

    /** TEMPORARY: the Publish tab over the in-memory publish stub (the mockup's site on the first page opened). */
    override val publishBackend: io.hiki.app.publish.PublishBackend = io.hiki.app.publish.StubPublishBackend()
    override val serverName: String = "Ontic cloud"

    private fun syncPages() {
        val pages = mutableListOf<StubPage>()
        fun walk(nodes: List<SidebarNode>, parent: String?) {
            nodes.forEach { node ->
                pages += StubPage(node.id.value, node.title, parent)
                walk(node.children, node.id.value)
            }
        }
        walk(tree(), null)
        stub.putPages(pages)
    }

    override suspend fun capabilities(pageId: String): PageCapabilities {
        syncPages()
        // The stub's caller (Jan) is an organization admin: Full everywhere.
        return PageCapabilities(AccessLevel.Full, view = true, comment = true, edit = true, share = true, createSubpages = true)
    }

    override fun copyText(text: String) = copy(text)

    /** The stub's caller may invite guests ("Share: Invite a guest"); no admin area, so no "People: Invite someone". */
    override fun inviteCommands(): InviteCommands = InviteCommands()
}
