package io.hiki.server.access

import io.hiki.core.access.AccessCommand
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.AccessTree
import io.hiki.core.access.LinkId
import io.hiki.core.access.SchemaLevel
import io.hiki.core.access.StateAccessTree
import io.hiki.core.access.Subject
import io.hiki.core.access.UserId
import io.hiki.core.access.WorkspaceRole
import io.hiki.core.access.WorkspaceSettings
import io.hiki.core.model.TypeId
import io.hiki.core.operations.InMemoryStateView
import io.hiki.core.operations.RandomChanges
import io.hiki.core.sync.feedVisibility
import io.hiki.server.LOCAL_OWNER_PRINCIPAL
import io.hiki.server.LocalPrincipals
import io.hiki.server.sync.replicaState
import kotlinx.coroutines.runBlocking
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Leak suite 5 and the fast paths of M8.3 (docs/accounts.md A35; the gate): every incremental or cached path equals a
 * from-scratch computation, after every step of random histories (random operations, access commands, restarts):
 *
 * - the writer's **access index**, kept current by row writes and access commands, equals core's `StateAccessTree`
 *   built from every row and the access lists (the M8.1 oracle's input), and the index loaded from the tables after a
 *   restart;
 * - the **cached visibility** of each principal equals `feedVisibility` computed from scratch over that oracle tree;
 * - the **fast path** of a complete principal (scopes read from their anchors) gives byte-identical feeds to the
 *   filtered path (scopes from the access snapshot), from an empty and from a current cursor.
 */
class FastPathEquivalenceTest {
    private val principals = listOf(LOCAL_OWNER_PRINCIPAL, "u:guest", "u:member", "u:viewer", "l:link", "u:nobody")

    @Test
    fun incrementalAndCachedPathsEqualFromScratch() = timedTest(seconds = 600) {
        val seeds = System.getProperty("hiki.equivalence.seeds")?.toInt() ?: 8
        for (seed in 1..seeds) runSeed(seed)
    }

    private suspend fun runSeed(seed: Int) {
        AccessTestServer().use { server ->
            val random = Random(seed)
            val generator = RandomChanges(seed)
            val owner = PrincipalDevice(server, LOCAL_OWNER_PRINCIPAL)
            repeat(70) { step ->
                when (random.nextInt(10)) {
                    in 0..6 -> {
                        val state = server.service.replicaState()
                        val view = InMemoryStateView(state.pages, state.blocks, state.types + state.properties + state.memberships + state.values + state.previews + state.savedViews)
                        server.service.push(listOf(server.owner.operation(*generator.operationChanges(view).toTypedArray())))
                    }
                    in 7..8 -> randomCommand(server, random)
                    else -> {
                        val before = describe(server.service.accessSnapshot.tree)
                        val accessBefore = server.service.accessSnapshot.tree.access
                        server.restart()
                        assertEquals(before, describe(server.service.accessSnapshot.tree), "seed $seed step $step: the index loaded from the tables")
                        // Members, group roles, blocks and (M9.3) the "May add agents" flags survive the restart too.
                        assertEquals(accessBefore, server.service.accessSnapshot.tree.access, "seed $seed step $step: the access state loaded from the tables")
                    }
                }
                check(server, owner, "seed $seed step $step")
            }
            assertEquals(0, server.service.health().counters.footprintViolations)
        }
    }

    private suspend fun randomCommand(server: AccessTestServer, random: Random) {
        val state = server.service.replicaState()
        val pages = state.pages.map { it.id }.sortedBy { it.value }
        val types = state.types.map { it.id }.sortedBy { it.value }
        val subjects = listOf(Subject.User(UserId("guest")), Subject.Link(LinkId("link")), Subject.WorkspaceMembers, Subject.User(UserId("member")))
        val subject = subjects[random.nextInt(subjects.size)]
        val command = when (random.nextInt(4)) {
            0, 1 -> if (pages.isEmpty()) null else AccessCommand.SetEntry(pages[random.nextInt(pages.size)], subject, listOf(null, AccessLevel.None, AccessLevel.View, AccessLevel.Edit)[random.nextInt(4)])
            2 -> if (types.isEmpty()) null else AccessCommand.SetTypeGrant(
                types[random.nextInt(types.size)], subject, SchemaLevel.entries[random.nextInt(3)], listOf(AccessLevel.None, AccessLevel.View, AccessLevel.Edit)[random.nextInt(3)],
            )
            else -> when (random.nextInt(3)) {
                0 -> AccessCommand.SetMember(UserId(listOf("member", "viewer")[random.nextInt(2)]), WorkspaceRole.entries[random.nextInt(4)])
                1 -> AccessCommand.RemoveMember(UserId("member"))
                // M9.3: "May add agents" for people and groups (a link is refused, and changes nothing).
                else -> AccessCommand.SetMayAddAgents(
                    listOf(Subject.User(UserId("member")), Subject.User(UserId("guest")), Subject.Group(io.hiki.core.access.GroupId("group")), Subject.Link(LinkId("link")))[random.nextInt(4)],
                    random.nextBoolean(),
                )
            }
        } ?: return
        server.service.applyAccessCommand(LOCAL_OWNER_PRINCIPAL, command)
    }

    private suspend fun check(server: AccessTestServer, owner: PrincipalDevice, label: String) {
        val state = server.service.replicaState()
        val view = InMemoryStateView(state.pages, state.blocks, state.types + state.properties + state.memberships + state.values + state.previews + state.savedViews)
        val snapshot = server.service.accessSnapshot
        val oracle = StateAccessTree(view.snapshot(), snapshot.tree.access)
        assertEquals(describe(oracle), describe(snapshot.tree), "$label: the access index")
        for (principal in principals) {
            val facts = LocalPrincipals().factsOf(principal, snapshot.tree.access, WorkspaceSettings())
            assertEquals(feedVisibility(facts, oracle), server.service.visibilityOf(principal), "$label: the visibility of $principal")
        }
        // The owner is complete: its fast path must equal its filtered path, byte for byte (cursors aside).
        for (cursor in listOf(null, owner.cursor)) {
            server.service.forceFilteredFeeds = false
            val fast = owner.feed(cursor, keepCursor = false)
            server.service.forceFilteredFeeds = true
            val filtered = owner.feed(cursor, keepCursor = false)
            server.service.forceFilteredFeeds = false
            assertEquals(withoutCursor(fast), withoutCursor(filtered), "$label: fast and filtered feeds from cursor ${cursor != null}")
        }
        owner.feed()
    }

    private fun withoutCursor(text: String): String {
        val cursor = PrincipalDevice.lines(text).last().end!!.cursor
        return text.replace(cursor, "<cursor>")
    }

    /** Everything resolution can observe through [AccessTree], in a canonical text. */
    private fun describe(tree: AccessTree): String = buildString {
        for (pageId in tree.pageIds().sortedBy { it.value }) {
            append("page ").append(pageId).append(" exists=").append(tree.exists(pageId)).append(" parent=").append(tree.parent(pageId))
            append(" describes=").append(tree.descriptionOf(pageId)).append(" live=").append(tree.liveTypesOf(pageId).map { it.value }.sorted())
            append(" named=").append(tree.typesNamedOn(pageId).map { it.value }.sorted()).append(" shown=").append(tree.savedViewsShownOn(pageId).map { it.value }.sorted())
            append(" entries=").append(tree.entries(pageId).entries.map { "${it.key}=${it.value}" }.sorted()).append('\n')
        }
        for (typeId in tree.typeIds().sortedBy { it.value }) {
            append("type ").append(typeId).append(" values=").append(tree.valueTypesOf(typeId).map { it.value }.sorted())
            append(" grants=").append(tree.typeGrants(typeId).values.map { "${it.subject}=${it.schema}/${it.pages}" }.sorted()).append('\n')
        }
        append("granted=").append(tree.typesWithGrants().map(TypeId::value).sorted()).append('\n')
        for (savedViewId in tree.savedViewIds().sortedBy { it.value }) {
            append("savedView ").append(savedViewId).append(" types=").append(tree.typesNamedBy(savedViewId).map { it.value }.sorted()).append('\n')
        }
    }
}
