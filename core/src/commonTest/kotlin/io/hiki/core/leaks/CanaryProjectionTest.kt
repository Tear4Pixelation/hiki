package io.hiki.core.leaks

import io.hiki.core.access.AccessFixtures
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.AccessPolicy
import io.hiki.core.access.AccessState
import io.hiki.core.access.PrincipalFacts
import io.hiki.core.access.SchemaLevel
import io.hiki.core.access.StateAccessTree
import io.hiki.core.access.Subject
import io.hiki.core.access.TypeGrant
import io.hiki.core.access.WorkspaceRole
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The leak-suite skeleton (docs/accounts.md A35): the principals of suite 2 over a canary workspace, scanned through
 * the reference projection. Later milestones add the real byte sources (feeds, pushes, sockets, history, APIs) to
 * [byteSourcesOf] and the suite scans them all.
 */
class CanaryProjectionTest {
    private val workspace = CanaryWorkspace.generate()
    private val pages = workspace.pages
    private val restricted = Subject.User(io.hiki.core.access.UserId("restricted"))

    private val access = AccessState.of(
        listOf(
            io.hiki.core.access.AccessEntry(pages[1], Subject.WorkspaceMembers, AccessLevel.None),
            io.hiki.core.access.AccessEntry(pages[2], AccessFixtures.ben, AccessLevel.View),
            io.hiki.core.access.AccessEntry(pages[3], AccessFixtures.cleo, AccessLevel.Edit),
            io.hiki.core.access.AccessEntry(pages[4], AccessFixtures.link, AccessLevel.View),
            io.hiki.core.access.AccessEntry(pages[9], AccessFixtures.link, AccessLevel.None),
        ),
        listOf(TypeGrant(workspace.types[2], AccessFixtures.otherLink, SchemaLevel.View, AccessLevel.None)),
    )
    private val tree = StateAccessTree(workspace.state.snapshot(), access)

    /** Suite 2's principals that M8.1 can model (admins of other organizations and server admins come with M8.6/M8.8). */
    private val principals: Map<String, PrincipalFacts> = mapOf(
        "restricted member" to PrincipalFacts(setOf(restricted, Subject.WorkspaceMembers), WorkspaceRole.Viewer),
        "guest with View" to PrincipalFacts(setOf(AccessFixtures.ben), null),
        "guest with Edit" to PrincipalFacts(setOf(AccessFixtures.cleo), null),
        "link holder" to PrincipalFacts(setOf(AccessFixtures.link), null),
        "signed-in link holder" to PrincipalFacts(setOf(AccessFixtures.ana, AccessFixtures.link), null),
        "type-share holder" to PrincipalFacts(setOf(AccessFixtures.otherLink), null),
        "nobody" to PrincipalFacts(emptySet(), null),
    )

    /** Every byte source a principal can obtain. M8.1: the reference projection only. */
    private fun byteSourcesOf(policy: AccessPolicy): Map<String, String> =
        mapOf("projection" to workspace.encode(workspace.visibleRows(policy)))

    @Test
    fun noPrincipalObtainsACanaryOfAScopeItCantSee() {
        for ((name, facts) in principals) {
            val policy = AccessPolicy(facts, tree)
            for ((source, bytes) in byteSourcesOf(policy)) {
                val leaks = scanForCanaries(bytes, workspace.canaries) { workspace.canSee(policy, it) }
                assertEquals(emptyList(), leaks, "$name via $source")
            }
        }
    }

    @Test
    fun theScannerFindsWhatIsVisible() {
        val guest = AccessPolicy(principals.getValue("guest with View"), tree)
        val bytes = workspace.encode(workspace.visibleRows(guest))
        val visible = workspace.canaries.filterValues { workspace.canSee(guest, it) }.keys
        assertTrue(visible.isNotEmpty(), "the guest sees something")
        assertTrue(visible.all { bytes.contains(it) }, "every visible canary is in the projection")
        val everything = workspace.encode(workspace.visibleRows(AccessPolicy(PrincipalFacts(setOf(AccessFixtures.ana), WorkspaceRole.Admin), tree)))
        assertTrue(scanForCanaries(everything, workspace.canaries) { workspace.canSee(guest, it) }.isNotEmpty(), "a leak is detected")
    }
}
