package io.hiki.core.operations

import io.hiki.core.model.DeviceId
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.operations.OperationFixtures.Companion.RECEIVED_AT
import io.hiki.core.operations.OperationFixtures.Companion.page
import io.hiki.core.operations.OperationFixtures.Companion.uuid
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.text.BlockText
import io.hiki.core.text.CharId
import io.hiki.core.text.DeviceTextClocks
import io.hiki.core.text.TextDelta
import io.hiki.core.text.TextDeltaResult
import io.hiki.core.text.TextInsert
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Live titles (docs/rtc-r5.md §6, R5.3): `page.titleDelta`, `page.rename` as a diff, selective title undo, the client rule. */
class PageTitleDeltaTest {
    private val alice = DeviceId(uuid(0xA1))
    private val bob = DeviceId(uuid(0xB0))
    private val carol = DeviceId(uuid(0xC0))
    private val aliceOps = OperationFixtures(alice)
    private val bobOps = OperationFixtures(bob)
    private val plain: Page = page(aliceOps.pageId(), title = "Plan")

    private fun view(vararg pages: Page) = InMemoryStateView(pages.toList())

    private fun confirmed(sequence: Long) = ApplyContext.confirmed(sequence, RECEIVED_AT)

    private suspend fun InMemoryStateView.titleState(pageId: PageId): BlockText = PageTitles.stateOf(page(pageId)!!)!!

    @Test
    fun aDeltaOnAPlainTitleIntegratesIntoItsSeed() = runTest {
        val delta = PageTitles.stateOf(plain)!!.insert(alice, 4, " B")
        assertEquals(1L, delta.seed, "a title from before OPS 24 is at version 0 and seeds as 1")
        val local = view(plain)
        local.applyOrFail(aliceOps.operation(Change.PageTitleDelta(plain.id, delta)))
        assertEquals("Plan B", local.page(plain.id)!!.title)
        assertEquals(0L, local.page(plain.id)!!.titleVersion, "a local apply keeps the version")
        val server = view(plain)
        server.applyOrFail(aliceOps.operation(Change.PageTitleDelta(plain.id, delta)), confirmed(10))
        assertEquals(1L, server.page(plain.id)!!.titleVersion)
        assertEquals(local.page(plain.id)!!.titleState, assertNotNull(server.page(plain.id)!!.titleState), "the same state everywhere")
    }

    @Test
    fun typingIntoAnUnconfirmedPageNamesTheServersIds() = runTest {
        val pageId = aliceOps.pageId()
        val create = Change.PageCreate(pageId, null, FractionalIndex("a0"), "New")
        val device = view()
        device.applyOrFail(aliceOps.operation(create))
        assertEquals(0L, device.page(pageId)!!.titleVersion)
        val delta = device.titleState(pageId).insert(alice, 3, "er")
        val server = view()
        server.applyOrFail(aliceOps.operation(create), confirmed(1))
        assertEquals(1L, server.page(pageId)!!.titleVersion, "a confirmed create is at title version 1")
        server.applyOrFail(aliceOps.operation(Change.PageTitleDelta(pageId, delta)), confirmed(2))
        assertEquals("Newer", server.page(pageId)!!.title)
    }

    @Test
    fun concurrentTitleDeltasMergeInEitherOrder() = runTest {
        val aliceDelta = PageTitles.stateOf(plain)!!.insert(alice, 4, " B")
        val bobDelta = PageTitles.stateOf(plain)!!.insert(bob, 0, "The ")
        val first = view(plain)
        first.applyOrFail(aliceOps.operation(Change.PageTitleDelta(plain.id, aliceDelta)), confirmed(1))
        first.applyOrFail(bobOps.operation(Change.PageTitleDelta(plain.id, bobDelta)), confirmed(2))
        val second = view(plain)
        second.applyOrFail(bobOps.operation(Change.PageTitleDelta(plain.id, bobDelta)), confirmed(1))
        second.applyOrFail(aliceOps.operation(Change.PageTitleDelta(plain.id, aliceDelta)), confirmed(2))
        assertEquals("The Plan B", first.page(plain.id)!!.title)
        assertEquals(first.page(plain.id)!!.title, second.page(plain.id)!!.title)
        assertEquals(2L, first.page(plain.id)!!.titleVersion)
    }

    @Test
    fun aDuplicateTitleDeltaWritesNothing() = runTest {
        val view = view(plain)
        val delta = PageTitles.stateOf(plain)!!.insert(alice, 4, "!")
        view.applyOrFail(aliceOps.operation(Change.PageTitleDelta(plain.id, delta)), confirmed(1))
        val again = applyOperation(view, aliceOps.operation(Change.PageTitleDelta(plain.id, delta)), confirmed(2))
        assertIs<ApplyResult.Applied>(again)
        assertTrue(again.rowWrites.isEmpty())
    }

    @Test
    fun titleRulesApplyToInsertsAndTheResult() = runTest {
        val bobsIds = PageTitles.stateOf(plain)!!.insert(bob, 0, "x")
        assertRejected(view(plain), aliceOps.operation(Change.PageTitleDelta(plain.id, bobsIds)))
        val placeholder = TextDelta(1, listOf(TextInsert(CharId(TextUndo.PLACEHOLDER_REPLICA, 0), text = "x")))
        assertRejected(view(plain), aliceOps.operation(Change.PageTitleDelta(plain.id, placeholder)))
        val control = PageTitles.stateOf(plain)!!.insert(alice, 0, "\u0007")
        assertRejected(view(plain), aliceOps.operation(Change.PageTitleDelta(plain.id, control)))
        val long = page(aliceOps.pageId(), title = "x".repeat(OperationLimits.MAX_TITLE_LENGTH))
        val tooLong = PageTitles.stateOf(long)!!.insert(alice, 0, "y")
        assertRejected(view(long), aliceOps.operation(Change.PageTitleDelta(long.id, tooLong)))
        val stale = BlockText.seed("Plan", 5).insert(alice, 0, "x")
        assertRejected(view(plain), aliceOps.operation(Change.PageTitleDelta(plain.id, stale)))
        val missing = PageTitles.stateOf(plain)!!.insert(alice, 0, "x")
        assertRejected(view(), aliceOps.operation(Change.PageTitleDelta(plain.id, missing)))
    }

    @Test
    fun aRenameAppliesAsADiffThatMergesWithConcurrentTyping() = runTest {
        // Bob types into the title; Alice renames it from the sidebar at the same time (her rename comes first).
        val bobDelta = PageTitles.stateOf(plain)!!.insert(bob, 4, "s")
        val server = view(plain)
        server.applyOrFail(aliceOps.operation(Change.PageRename(plain.id, "My Plan")), confirmed(1))
        val renamed = server.page(plain.id)!!
        assertEquals("My Plan", renamed.title)
        val state = PageTitles.stateOf(renamed)!!
        assertTrue(state.replicaIds.contains(BlockTexts.diffReplicaOf(alice)), "the rename's ids are Alice's ~diff replica")
        assertTrue(state.contains(CharId(BlockText.SEED_REPLICA, 1L shl 32)), "the kept characters keep their seed ids")
        server.applyOrFail(bobOps.operation(Change.PageTitleDelta(plain.id, bobDelta)), confirmed(2))
        assertEquals("My Plans", server.page(plain.id)!!.title, "Bob's typing lands where he typed it")
    }

    @Test
    fun aRenameToTheSameTitleWritesNothingNew() = runTest {
        val server = view(plain)
        val result = server.applyOrFail(aliceOps.operation(Change.PageRename(plain.id, "Plan")), confirmed(1))
        assertEquals(plain, server.page(plain.id), "no version bump, no state")
        assertTrue(result.inverse.isEmpty())
    }

    @Test
    fun aRenameKeepsItsTitlePrecondition() = runTest {
        val view = view(plain)
        val applied = view.applyOrFail(aliceOps.operation(Change.PageRename(plain.id, "Other")))
        assertEquals(UndoPrecondition.PageTitleIs(plain.id, "Other"), applied.inverse.single().precondition)
    }

    @Test
    fun undoRevertsOnlyMyOwnTitleTyping() = runTest {
        val view = view(plain)
        val mine = view.applyOrFail(aliceOps.operation(Change.PageTitleDelta(plain.id, view.titleState(plain.id).insert(alice, 4, " B"))))
        view.applyOrFail(bobOps.operation(Change.PageTitleDelta(plain.id, view.titleState(plain.id).insert(bob, 0, "The "))))
        assertEquals("The Plan B", view.page(plain.id)!!.title)
        assertEquals(UndoPrecondition.Always, mine.inverse.single().precondition, "no 'Undo anyway' for title typing")
        assertTrue(TextUndo.isTemplate(mine.inverse.single().change) || mine.inverse.single().change is Change.PageTitleDelta)
        val plan = planUndo(mine.inverse, view, force = false)
        assertIs<UndoPlan.Ready>(plan)
        val undone = view.applyOrFail(aliceOps.operation(TextUndo.resolve(plan.changes, view, alice)))
        assertEquals("The Plan", view.page(plain.id)!!.title, "Bob's typing stays")
        val redo = planUndo(undone.inverse, view, force = false)
        assertIs<UndoPlan.Ready>(redo)
        view.applyOrFail(aliceOps.operation(TextUndo.resolve(redo.changes, view, alice)))
        assertEquals("The Plan B", view.page(plain.id)!!.title)
    }

    @Test
    fun undoOfATitleDeleteTypesTheTextAgainAtItsPlace() = runTest {
        val pageId = aliceOps.pageId()
        val view = view(page(pageId, title = "Roadmap"))
        val mine = view.applyOrFail(aliceOps.operation(Change.PageTitleDelta(pageId, view.titleState(pageId).delete(4, 3))))
        assertEquals("Road", view.page(pageId)!!.title)
        view.applyOrFail(bobOps.operation(Change.PageTitleDelta(pageId, view.titleState(pageId).insert(bob, 0, "X"))))
        view.applyOrFail(bobOps.operation(Change.PageTitleDelta(pageId, view.titleState(pageId).insert(bob, 5, "Y"))))
        assertEquals("XRoadY", view.page(pageId)!!.title)
        val plan = planUndo(mine.inverse, view, force = false)
        assertIs<UndoPlan.Ready>(plan)
        val resolved = TextUndo.resolve(plan.changes, view, alice)
        val reinserted = assertIs<Change.PageTitleDelta>(resolved.single()).delta.inserts
        assertTrue(reinserted.all { it.id.replica == alice }, "re-inserts use my device's fresh ids")
        view.applyOrFail(aliceOps.operation(resolved))
        assertEquals("XRoadmapY", view.page(pageId)!!.title)
    }

    @Test
    fun theEditorsRenameBecomesATitleDeltaOfTheDevicesOwnIds() = runTest {
        val view = view(plain)
        val rename = Change.PageRename(plain.id, "Plan B")
        val prepared = assertIs<Change.PageTitleDelta>(LocalTextWrites.prepare(listOf(rename), view, alice, fullTextAsDeltas = true).single())
        assertTrue(prepared.delta.inserts.all { it.id.replica == alice })
        assertEquals(listOf(" B"), prepared.delta.inserts.map { it.text })
        view.applyOrFail(aliceOps.operation(prepared))
        assertEquals("Plan B", view.page(plain.id)!!.title)
        // Other writers (the sidebar's rename dialog) keep page.rename; an unchanged or missing title too.
        assertEquals(listOf<Change>(rename), LocalTextWrites.prepare(listOf(rename), view(plain), alice, fullTextAsDeltas = false))
        val same = Change.PageRename(plain.id, "Plan")
        assertEquals(listOf<Change>(same), LocalTextWrites.prepare(listOf(same), view(plain), alice, fullTextAsDeltas = true))
        val missing = Change.PageRename(PageId(uuid(0x999)), "X")
        assertEquals(listOf<Change>(missing), LocalTextWrites.prepare(listOf(missing), view(plain), alice, fullTextAsDeltas = true))
    }

    @Test
    fun titleKeystrokesLeaveAsOneInsertAndNeverReuseAClock() = runTest {
        val view = view(plain)
        val clocks = DeviceTextClocks(alice)
        val typing = view.titleState(plain.id).copy()
        var batch = TextDelta(typing.seedVersion)
        for ((index, character) in " B!".withIndex()) batch += typing.insert(alice, 4 + index, character.toString(), clocks)
        assertEquals(3, batch.inserts.size)
        val prepared = assertIs<Change.PageTitleDelta>(LocalTextWrites.prepare(listOf(Change.PageTitleDelta(plain.id, batch)), view, alice, false, clocks).single())
        assertEquals(1, prepared.delta.inserts.size, "coalesced")
        view.applyOrFail(aliceOps.operation(prepared))
        // The same ids again (a bug): moved to fresh ones, never skipped as a duplicate.
        val reused = LocalTextWrites.prepare(listOf(Change.PageTitleDelta(plain.id, batch)), view, alice, false, clocks).single()
        val reusedInserts = assertIs<Change.PageTitleDelta>(reused).delta.inserts
        assertTrue(reusedInserts.none { insert -> view.titleState(plain.id).contains(insert.id) })
    }

    @Test
    fun aTitleStateUnreadableBecomesPlainOnRename() = runTest {
        val broken = plain.copy(titleState = "not base64!")
        assertNull(PageTitles.stateOf(broken))
        val renamed = assertNotNull(PageTitles.diffOrPlain(broken, "Fixed", alice))
        assertEquals("Fixed", renamed.title)
        assertNull(renamed.titleState)
        assertSame(plain, PageTitles.diffOrPlain(plain, "Plan", alice))
    }

    /**
     * Convergence and idempotence (docs/rtc-r5.md §9): three devices type into one title, each on its own replica of
     * the page row, and exchange their title deltas in random causal orders with duplicates; every replica ends with
     * the same title and the same character ids, also when the deltas are replayed once more.
     */
    @Test
    fun titleDeltasConvergeInAnyCausalOrder() = runTest {
        val devices = listOf(alice, bob, carol)
        val fixtures = devices.map(::OperationFixtures)
        repeat(SEEDS) { seed ->
            val random = Random(seed)
            val start = page(PageId(uuid(0x500L + seed)), title = listOf("", "Plan", "Ideas ✨ 😀")[seed % 3])
            val replicas = devices.map { view(start) }
            val received = devices.map { HashSet<Int>() }
            val deltas = ArrayList<Pair<Int, Operation>>() // (author index, operation)
            val dependencies = ArrayList<Set<Int>>()
            repeat(random.nextInt(10, 40)) {
                val author = random.nextInt(devices.size)
                if (deltas.isNotEmpty() && random.nextInt(3) == 0) {
                    deliverOne(random, author, replicas, received, deltas, dependencies)
                    return@repeat
                }
                val replica = replicas[author]
                val state = replica.titleState(start.id)
                val delta = randomEdit(random, state, devices[author])
                if (delta.isEmpty) return@repeat
                val operation = fixtures[author].operation(Change.PageTitleDelta(start.id, delta))
                dependencies += HashSet(received[author])
                deltas += author to operation
                replica.applyOrFail(operation)
                received[author] += deltas.lastIndex
            }
            // Deliver everything, in random causal orders, with duplicates.
            for (index in devices.indices) {
                while (received[index].size < deltas.size) deliverOne(random, index, replicas, received, deltas, dependencies)
                repeat(3) { replicas[index].applyOrFail(deltas[random.nextInt(deltas.size)].second) }
            }
            val reference = replicas.first().titleState(start.id)
            for (replica in replicas) {
                val state = replica.titleState(start.id)
                assertEquals(reference.text, state.text, "seed $seed")
                assertEquals((0 until reference.length).map(reference::idAt), (0 until state.length).map(state::idAt), "seed $seed: the same ids")
                assertTrue(state.text.length <= OperationLimits.MAX_TITLE_LENGTH)
            }
        }
    }

    private suspend fun deliverOne(
        random: Random,
        target: Int,
        replicas: List<InMemoryStateView>,
        received: List<MutableSet<Int>>,
        deltas: List<Pair<Int, Operation>>,
        dependencies: List<Set<Int>>,
    ) {
        val ready = deltas.indices.filter { it !in received[target] && dependencies[it].all { dependency -> dependency in received[target] } }
        if (ready.isEmpty()) return
        val index = ready[random.nextInt(ready.size)]
        replicas[target].applyOrFail(deltas[index].second)
        received[target] += index
    }

    private fun randomEdit(random: Random, state: BlockText, device: DeviceId): TextDelta {
        val working = state.copy()
        val start = codePointBoundary(working.text, random.nextInt(working.length + 1))
        val deleteEnd = if (start == working.length || random.nextInt(3) == 0) start else codePointBoundary(working.text, minOf(working.length, start + random.nextInt(1, 4)))
        var delta = if (deleteEnd > start) working.delete(start, deleteEnd - start) else TextDelta(working.seedVersion)
        if (deleteEnd == start || random.nextBoolean()) {
            val inserted = listOf("a", "bc", " ", "😀", "é", "x y")[random.nextInt(6)]
            delta += working.insert(device, start, inserted)
        }
        check(state.copy().applyDelta(delta) is TextDeltaResult.Applied)
        return delta
    }

    /** [offset] moved off the inside of a surrogate pair. */
    private fun codePointBoundary(text: String, offset: Int): Int =
        if (offset in 1 until text.length && text[offset].isLowSurrogate() && text[offset - 1].isHighSurrogate()) offset - 1 else offset

    private suspend fun assertRejected(view: InMemoryStateView, operation: Operation) {
        assertIs<ApplyResult.Rejected>(applyOperation(view, operation, ApplyContext.Local), "expected a rejection")
    }

    private companion object {
        const val SEEDS = 200
    }
}
