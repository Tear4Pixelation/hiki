package io.hiki.server.access

import io.hiki.core.access.AccessCommand
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.SchemaLevel
import io.hiki.core.access.Subject
import io.hiki.core.access.UserId
import io.hiki.core.access.WorkspaceRole
import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.server.TestDevice
import io.hiki.server.createBlock
import io.hiki.server.createPage
import kotlinx.coroutines.runBlocking
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Leak suite 4, noninterference (docs/accounts.md A35; the gate of M8.3): two server histories that differ **only** in
 * activity a principal can't see (hidden pages edited, created, moved, deleted; conflict copies there; grants to
 * others; schema changes outside its closure; a busy writer) must give that principal byte-identical feeds and push
 * answers (cursors replaced by a placeholder; they are sealed and of fixed length) and the same feed notifications,
 * after every step. This catches sequence, count, size and ordering leaks no canary can.
 */
class NoninterferenceTest {
    @Test
    fun hiddenActivityChangesNothingAGuestReceives() = check(GUEST, seeds = 12)

    @Test
    fun hiddenActivityChangesNothingARestrictedMemberReceives() = check(MEMBER, seeds = 12)

    @Test
    fun hiddenActivityChangesNothingALinkHolderReceives() = check(LINK, seeds = 12)

    private fun check(principal: String, seeds: Int) = timedTest(seconds = 300) {
        for (seed in 1..seeds) {
            val quiet = History(seed, principal, hiddenActivity = false).run()
            val busy = History(seed, principal, hiddenActivity = true).run()
            assertTrue(quiet.steps.size > 20, "the history did something")
            for (index in quiet.steps.indices) {
                assertEquals(quiet.steps[index], busy.steps[index], "seed $seed step $index differs for $principal")
            }
            assertEquals(quiet.steps.size, busy.steps.size)
            assertTrue(busy.hiddenSteps > 10, "hidden activity happened (${busy.hiddenSteps})")
            assertEquals(0, busy.nudgesFromHiddenSteps, "seed $seed: hidden activity nudged $principal")
        }
    }

    private class Transcript(val steps: List<String>, val hiddenSteps: Int, val nudgesFromHiddenSteps: Int)

    /**
     * One history: the same seeded visible steps, with hidden steps interleaved when [hiddenActivity]. Ids, devices and
     * the clock are fixed, so the only difference between the two runs is the hidden activity.
     */
    private class History(seed: Int, private val principal: String, private val hiddenActivity: Boolean) {
        private val random = Random(seed)
        private val hiddenRandom = Random(seed * 7919L + 1)
        private val fixedClock = object : Clock {
            override fun now(): Instant = Instant.fromEpochMilliseconds(1_800_000_000_000)
        }
        private val server = AccessTestServer(clock = fixedClock, owner = TestDevice(DeviceId(id(0xd0, 1))))
        private val device = PrincipalDevice(server, principal, DeviceId(id(0xd0, 2)))
        private var nextVisible = 1
        private var nextHidden = 1
        private val position = FractionalIndex("a0")
        private val subject: Subject =
            if (principal.startsWith("l:")) Subject.Link(io.hiki.core.access.LinkId(principal.removePrefix("l:"))) else Subject.User(UserId(principal.removePrefix("u:")))
        private val isMember = principal == MEMBER

        // Visible to the principal: a shared root and what grows under it; a few pages granted and revoked over time.
        private val sharedRoot = PageId(id(0x10, 0))
        private val visiblePages = mutableListOf(sharedRoot)
        private val visibleBlocks = mutableListOf<BlockId>()
        private val grantable = List(4) { PageId(id(0x11, it)) }
        private val visibleType = TypeId(id(0x12, 0))
        private val visibleProperty = PropertyId(id(0x12, 1))

        // Hidden from it: a root with its own subtree and type.
        private val hiddenRoot = PageId(id(0x20, 0))
        private val hiddenPages = mutableListOf(hiddenRoot)
        private val hiddenBlocks = mutableListOf<BlockId>()
        private val hiddenType = TypeId(id(0x22, 0))
        private val hiddenProperty = PropertyId(id(0x22, 1))

        private val steps = ArrayList<String>()
        private var hiddenSteps = 0
        private var nudgesFromHiddenSteps = 0

        private fun visibleId(kind: Int) = id(0x30 + kind, nextVisible++)
        private fun hiddenId(kind: Int) = id(0x40 + kind, nextHidden++)

        suspend fun run(): Transcript {
            server.use {
                setUp()
                val nudges = server.service.subscribeNudges(principal)
                nudges.poll()
                steps += "first: " + placeholders(device.feed())
                repeat(40) { index ->
                    if (hiddenActivity) repeat(hiddenRandom.nextInt(0, 3)) {
                        hiddenStep()
                        hiddenSteps++
                        if (nudges.poll()) nudgesFromHiddenSteps++
                    }
                    val answer = visibleStep()
                    steps += "step $index: nudged=${nudges.poll()} answer=$answer feed=" + placeholders(device.feed())
                }
                nudges.close()
            }
            return Transcript(steps, hiddenSteps, nudgesFromHiddenSteps)
        }

        private suspend fun setUp() {
            server.ownerCommits(
                createPage(sharedRoot, "Shared root"),
                createPage(hiddenRoot, "Hidden root"),
                Change.TypeCreate(visibleType, "Visible type"),
                Change.PropertyCreate(visibleProperty, visibleType, "note", ValueType.Text, position = position),
                Change.TypeCreate(hiddenType, "Hidden type"),
                Change.PropertyCreate(hiddenProperty, hiddenType, "secret", ValueType.Text, position = position),
                Change.PageAddType(sharedRoot, visibleType),
                Change.PageAddType(hiddenRoot, hiddenType),
            )
            server.ownerCommits(*grantable.map { createPage(it, "Grantable $it") }.toTypedArray())
            if (isMember) {
                server.grant(AccessCommand.SetMember(UserId("member"), WorkspaceRole.Editor))
                server.share(hiddenRoot, Subject.WorkspaceMembers, AccessLevel.None)
                for (page in grantable) server.share(page, Subject.WorkspaceMembers, AccessLevel.None)
            } else {
                server.share(sharedRoot, subject, AccessLevel.Edit)
            }
        }

        /** One step the principal can see (or does itself); returns its push answer, if any. */
        private suspend fun visibleStep(): String {
            when (random.nextInt(9)) {
                0 -> {
                    val pageId = PageId(visibleId(1))
                    visiblePages += pageId
                    server.ownerCommits(createPage(pageId, "Visible ${pageId.value.takeLast(4)}", parentId = visiblePages[random.nextInt(visiblePages.size - 1)]))
                }
                1 -> {
                    val blockId = BlockId(visibleId(2))
                    visibleBlocks += blockId
                    server.ownerCommits(createBlock(blockId, visiblePages[random.nextInt(visiblePages.size)], "text ${random.nextInt(1000)}"))
                }
                2 -> if (visibleBlocks.isNotEmpty()) server.ownerCommits(Change.BlockEditText(visibleBlocks[random.nextInt(visibleBlocks.size)], "edit ${random.nextInt(1000)}", 1))
                3 -> server.ownerCommits(Change.PageRename(visiblePages[random.nextInt(visiblePages.size)], "renamed ${random.nextInt(1000)}"))
                4 -> {
                    val page = grantable[random.nextInt(grantable.size)]
                    val level = listOf(AccessLevel.View, AccessLevel.Edit, null)[random.nextInt(3)]
                    if (isMember) server.share(page, Subject.WorkspaceMembers, if (level == null) AccessLevel.None else null) else server.share(page, subject, level)
                }
                5 -> server.ownerCommits(Change.ValueSet(visiblePages[random.nextInt(visiblePages.size)], ValuePath.of(PathSegment.Property(visibleProperty)), PropertyValue.Text("v${random.nextInt(100)}")))
                6 -> if (!isMember || random.nextBoolean()) server.ownerCommits(Change.PropertyRename(visibleProperty, "note ${random.nextInt(100)}"))
                7 -> {
                    // The principal's own edit: accepted where it may edit, refused (without detail) elsewhere.
                    val target = if (random.nextBoolean()) visiblePages[random.nextInt(visiblePages.size)] else hiddenRoot
                    return device.push(Change.PageRename(target, "mine ${random.nextInt(100)}")).toString()
                }
                else -> {
                    if (visiblePages.size > 2) {
                        val moved = visiblePages[1 + random.nextInt(visiblePages.size - 1)]
                        val newParent = visiblePages[random.nextInt(visiblePages.size)]
                        if (newParent != moved) server.service.push(listOf(server.owner.operation(Change.PageMove(moved, newParent, position))))
                    }
                }
            }
            return "-"
        }

        /** One step the principal can't see. */
        private suspend fun hiddenStep() {
            when (hiddenRandom.nextInt(11)) {
                // M8.7 (accounts.md §7a GR3): a group's entry and role, and a block and unblock of someone else, are
                // invisible to a principal outside that group.
                8 -> server.share(hiddenPages[hiddenRandom.nextInt(hiddenPages.size)], Subject.Group(io.hiki.core.access.GroupId("group-elsewhere")), AccessLevel.Edit)
                9 -> server.grant(AccessCommand.SetGroupRole(io.hiki.core.access.GroupId("group-elsewhere"), WorkspaceRole.entries[hiddenRandom.nextInt(4)]))
                10 -> server.grant(if (hiddenRandom.nextBoolean()) AccessCommand.Block(UserId("someone-else")) else AccessCommand.Unblock(UserId("someone-else")))
                0 -> {
                    val pageId = PageId(hiddenId(1))
                    val parent = hiddenPages[hiddenRandom.nextInt(hiddenPages.size)]
                    hiddenPages += pageId
                    server.ownerCommits(createPage(pageId, "SECRET ${hiddenRandom.nextInt()}", parentId = parent))
                }
                1 -> {
                    val blockId = BlockId(hiddenId(2))
                    hiddenBlocks += blockId
                    server.ownerCommits(createBlock(blockId, hiddenPages[hiddenRandom.nextInt(hiddenPages.size)], "SECRET ${hiddenRandom.nextInt()}"))
                }
                2 -> if (hiddenBlocks.isNotEmpty()) {
                    // A conflict copy: two devices of the owner overwrite each other on a hidden page.
                    val block = hiddenBlocks[hiddenRandom.nextInt(hiddenBlocks.size)]
                    server.service.push(listOf(TestDevice().operation(Change.BlockEditText(block, "SECRET A ${hiddenRandom.nextInt()}", 0))))
                    server.service.push(listOf(TestDevice().operation(Change.BlockEditText(block, "SECRET B ${hiddenRandom.nextInt()}", 0))))
                }
                3 -> if (hiddenPages.size > 1) server.ownerCommits(Change.PageDelete(hiddenPages[1 + hiddenRandom.nextInt(hiddenPages.size - 1)]))
                4 -> server.share(hiddenPages[hiddenRandom.nextInt(hiddenPages.size)], Subject.User(UserId("someone-else")), AccessLevel.View)
                5 -> if (!isMember) {
                    server.ownerCommits(Change.PropertyRename(hiddenProperty, "SECRET ${hiddenRandom.nextInt(100)}"))
                    server.grant(AccessCommand.SetTypeGrant(hiddenType, Subject.User(UserId("someone-else")), SchemaLevel.Edit, AccessLevel.None))
                }
                6 -> repeat(20) { server.ownerCommits(Change.PageRename(hiddenRoot, "SECRET busy $it")) }
                else -> server.ownerCommits(Change.ValueSet(hiddenRoot, ValuePath.of(PathSegment.Property(hiddenProperty)), PropertyValue.Text("SECRET ${hiddenRandom.nextInt()}")))
            }
        }

        /** The feed's text with its sealed cursor replaced (fixed length, checked). */
        private fun placeholders(text: String): String {
            val lines = PrincipalDevice.lines(text)
            val cursor = lines.last().end!!.cursor
            check(cursor.length == 108) { "a cursor of another length: ${cursor.length}" }
            // The two runs are two servers: their workspace ids differ by construction, and so do the ids of the
            // principal's own operations (random in TestDevice; the feed repeats its own rejections by id).
            return text.replace(cursor, "<cursor>").replace(server.service.workspaceId, "<workspace>")
                .replace(Regex("\"operationId\":\"[0-9a-f-]{36}\""), "\"operationId\":\"<own operation>\"")
        }
    }

    private companion object {
        const val GUEST = "u:guest"
        const val MEMBER = "u:member"
        const val LINK = "l:link"

        fun id(group: Int, number: Int): String = "00000000-%04x-7000-8000-%012x".format(group, number)
    }
}
