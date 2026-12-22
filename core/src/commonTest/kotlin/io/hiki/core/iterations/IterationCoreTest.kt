package io.hiki.core.iterations

import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.ValuePath
import io.hiki.core.operations.ApplyContext
import io.hiki.core.operations.ApplyResult
import io.hiki.core.operations.Change
import io.hiki.core.operations.InMemoryStateView
import io.hiki.core.operations.OperationFixtures
import io.hiki.core.operations.applyOperation
import io.hiki.core.text.WordDiff
import kotlinx.coroutines.test.runTest
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IterationCoreTest {
    private val fixtures = OperationFixtures()

    // ---------------------------------------------------------------------------------------------- WordDiff

    @Test
    fun tokenizeRoundTrips() {
        val text = "Hello, world!  It's 2026 — über_cool."
        assertEquals(text, WordDiff.tokenize(text).joinToString(""))
    }

    @Test
    fun wordDiffMarksWholeWords() {
        val spans = WordDiff.words("The quick brown fox", "The slow brown fox jumps")
        assertEquals(
            listOf(
                WordDiff.Span("The ", WordDiff.Op.Same),
                WordDiff.Span("quick", WordDiff.Op.Deleted),
                WordDiff.Span("slow", WordDiff.Op.Inserted),
                WordDiff.Span(" brown fox", WordDiff.Op.Same),
                WordDiff.Span(" jumps", WordDiff.Op.Inserted),
            ),
            spans,
        )
    }

    @Test
    fun wordDiffRebuildsBothSides() {
        val random = Random(7)
        val words = listOf("a", "b", "c", "dd", " ", "  ", ",", "x")
        repeat(200) {
            val old = (0 until random.nextInt(0, 20)).joinToString("") { words.random(random) }
            val new = (0 until random.nextInt(0, 20)).joinToString("") { words.random(random) }
            val spans = WordDiff.words(old, new)
            assertEquals(old, spans.filter { it.op != WordDiff.Op.Inserted }.joinToString("") { it.text })
            assertEquals(new, spans.filter { it.op != WordDiff.Op.Deleted }.joinToString("") { it.text })
        }
    }

    @Test
    fun hugeMiddleFallsBackToReplace() {
        val old = (0 until 3000).map { "o$it" }
        val new = (0 until 3000).map { "n$it" }
        val edits = WordDiff.diff(old, new)
        assertEquals(6000, edits.size)
        assertTrue(edits.take(3000).all { it.op == WordDiff.Op.Deleted })
    }

    @Test
    fun messageIsRequiredAndOneLine() {
        assertNull(IterationLimits.normalizeMessage("   "))
        assertNull(IterationLimits.normalizeMessage(""))
        assertEquals("a b", IterationLimits.normalizeMessage(" a\nb "))
        assertNull(IterationLimits.normalizeMessage("x".repeat(501)))
        assertEquals(500, IterationLimits.clip("y".repeat(900)).length)
        assertEquals("Before restoring “Draft”", IterationLimits.beforeRestoringMessage("Draft"))
    }

    // ---------------------------------------------------------------------------------------------- IterationDiff

    private val page = PageId(OperationFixtures.uuid(0x100))
    private fun id(number: Long) = BlockId(OperationFixtures.uuid(number))
    private fun block(number: Long, text: String) = SnapshotBlock(id(number), text)
    private fun snapshot(vararg blocks: SnapshotBlock, title: String = "Page", properties: List<SnapshotProperty> = emptyList()) =
        Snapshot(pageId = page, title = title, blocks = blocks.toList(), properties = properties)

    @Test
    fun diffMatchesBlocksById() {
        val old = snapshot(block(1, "One"), block(2, "Two"), block(3, "Three"))
        val new = snapshot(block(1, "One"), block(3, "Three changed"), block(4, "Four"))
        val diff = IterationDiff.diff(old, new)
        assertEquals(listOf(id(1), id(2), id(3), id(4)), diff.blocks.map { it.blockId })
        assertIs<BlockDiff.Unchanged>(diff.blocks[0])
        val removed = assertIs<BlockDiff.Removed>(diff.blocks[1])
        assertEquals(id(1), removed.after)
        val changed = assertIs<BlockDiff.Changed>(diff.blocks[2])
        assertEquals(listOf(WordSpan("Three", WordSpan.Kind.Same), WordSpan(" changed", WordSpan.Kind.Inserted)), changed.text!!.spans)
        assertIs<BlockDiff.Added>(diff.blocks[3])
        assertEquals(DiffSummary(blocksChanged = 1, blocksAdded = 1, blocksRemoved = 1), diff.summary)
        assertEquals(ChangeCounts(changed = 1, added = 1, removed = 1), diff.summary.counts)
    }

    @Test
    fun diffReportsKindChangeAndMoves() {
        val old = snapshot(block(1, "Title"), block(2, "a"), block(3, "b"))
        val new = snapshot(block(3, "b"), block(1, "## Title"), block(2, "a"))
        val diff = IterationDiff.diff(old, new)
        val moved = diff.blocks.filterIsInstance<BlockDiff.Changed>().single { it.blockId == id(3) }
        assertTrue(moved.moved)
        val heading = diff.blocks.filterIsInstance<BlockDiff.Changed>().single { it.blockId == id(1) }
        assertEquals("Paragraph", heading.oldKind)
        assertEquals(1, diff.summary.blocksMoved)
    }

    @Test
    fun identicalSnapshotsHaveAnEmptyDiff() {
        val old = snapshot(block(1, "x"), title = "T")
        assertTrue(IterationDiff.diff(old, old).isEmpty)
    }

    @Test
    fun diffCoversTitleAndProperties() {
        val status = SnapshotProperty("p:1", "1", "Status", "select", "\"x\"", "Draft")
        val due = SnapshotProperty("p:2", "2", "Due", "date", null, "—")
        val old = snapshot(title = "Old", properties = listOf(status))
        val new = snapshot(title = "New", properties = listOf(status.copy(raw = "\"y\"", display = "In review"), due))
        val diff = IterationDiff.diff(old, new)
        assertNotNull(diff.title)
        assertEquals(2, diff.properties.size)
        assertEquals("Draft", diff.properties[0].old!!.display)
        assertNull(diff.properties[1].old)
        assertTrue(diff.summary.titleChanged)
    }

    @Test
    fun diffComparesFrozenRows() {
        val column = SnapshotColumn("p:t:1", "Status", "select")
        val databaseText = "```hiki-database\n{}\n```"
        fun row(number: Long, title: String, status: String) =
            SnapshotRow(PageId(OperationFixtures.uuid(number)), title, mapOf(column.key to SnapshotCell("\"$status\"", status)))
        val old = snapshot(block(1, databaseText)).copy(
            databases = listOf(SnapshotDatabase(id(1), listOf(column), listOf(row(10, "A", "todo"), row(11, "B", "todo")))),
        )
        val new = snapshot(block(1, databaseText)).copy(
            databases = listOf(SnapshotDatabase(id(1), listOf(column), listOf(row(10, "A", "done"), row(12, "C", "todo")))),
        )
        val database = IterationDiff.diff(old, new).databases.single()
        assertEquals(1, database.rowsChanged)
        assertEquals(1, database.rowsAdded)
        assertEquals(1, database.rowsRemoved)
        val changed = database.rows.filterIsInstance<RowDiff.Changed>().single()
        assertEquals("todo", changed.cells.single().old!!.display)
    }

    // ---------------------------------------------------------------------------------------------- objects

    @Test
    fun objectsAreContentAddressedAndRoundTrip() {
        val first = snapshot(block(1, "same"), block(2, "old"), title = "T")
        val second = snapshot(block(1, "same"), block(2, "new"), title = "T")
        val splitFirst = SnapshotObjects.split(first)
        val splitSecond = SnapshotObjects.split(second)
        // The unchanged block is the same object in both.
        assertEquals(1, splitFirst.objects.keys.intersect(splitSecond.objects.keys).size)
        assertEquals(first, SnapshotObjects.join(splitFirst.manifest) { splitFirst.objects[it] })
        assertNull(SnapshotObjects.join(splitFirst.manifest) { null })
        assertEquals(splitFirst.manifestHash, SnapshotObjects.split(first).manifestHash)
        assertEquals(first, SnapshotObjects.decodeSnapshot(SnapshotObjects.encodeSnapshot(first)))
    }

    @Test
    fun rowTablesAreChunked() {
        val column = SnapshotColumn("k", "K", "text")
        val rows = (0 until 600).map { SnapshotRow(PageId(OperationFixtures.uuid(1000L + it)), "r$it", mapOf("k" to SnapshotCell("\"$it\"", "$it"))) }
        val snapshot = snapshot(block(1, "x")).copy(databases = listOf(SnapshotDatabase(id(1), listOf(column), rows)))
        val split = SnapshotObjects.split(snapshot)
        assertEquals(3, SnapshotObjects.decodeManifest(split.manifest)!!.databases.single().chunks.size)
        assertEquals(snapshot, SnapshotObjects.join(split.manifest) { split.objects[it] })
    }

    // ---------------------------------------------------------------------------------------------- capture + restore

    private suspend fun apply(state: InMemoryStateView, changes: List<Change>) {
        if (changes.isEmpty()) return
        val result = applyOperation(state, fixtures.operation(changes), ApplyContext.Local)
        val applied = assertIs<ApplyResult.Applied>(result, "rejected: $result")
        state.write(applied.rowWrites)
    }

    private suspend fun newPage(state: InMemoryStateView, texts: List<String>): Pair<PageId, List<BlockId>> {
        val pageId = fixtures.pageId()
        val ids = texts.map { fixtures.blockId() }
        val positions = io.hiki.core.ordering.FractionalIndex.nBetween(null, null, texts.size)
        apply(
            state,
            listOf(Change.PageCreate(pageId, null, OperationFixtures.position("a0"), "Title")) +
                texts.mapIndexed { index, text -> Change.BlockCreate(ids[index], pageId, positions[index], text) },
        )
        return pageId to ids
    }

    @Test
    fun restoreBringsBackTheSnapshot() = runTest {
        val state = InMemoryStateView()
        val (pageId, ids) = newPage(state, listOf("one", "two", "three", "four"))
        val saved = assertNotNull(SnapshotCapture.capture(state, pageId))

        // Edit, delete, add, reorder and rename.
        val extra = fixtures.blockId()
        val positions = state.blocksOfPage(pageId).sortedWith(io.hiki.core.model.blockOrder).map { it.position }
        apply(
            state,
            listOf(
                Change.PageRename(pageId, "Renamed"),
                Change.BlockEditText(ids[0], "one edited", state.block(ids[0])!!.textVersion),
                Change.BlockDelete(ids[1]),
                Change.BlockCreate(extra, pageId, io.hiki.core.ordering.FractionalIndex.between(positions[2], positions[3]), "new"),
                Change.BlockMove(ids[3], pageId, io.hiki.core.ordering.FractionalIndex.between(null, positions[0])),
            ),
        )
        assertTrue(!IterationDiff.diff(saved, SnapshotCapture.capture(state, pageId)!!).isEmpty)

        val plan = IterationRestore.plan(saved, state) { fixtures.blockId() }
        apply(state, plan.changes)
        val after = SnapshotCapture.capture(state, pageId)!!
        assertEquals(saved.copy(capturedAt = 0), after.copy(capturedAt = 0))
        assertTrue(IterationDiff.diff(saved, after).isEmpty)
        // Restoring again changes nothing.
        assertTrue(IterationRestore.plan(saved, state).isEmpty)
    }

    @Test
    fun restoreRoundTripsRandomPages() = runTest {
        repeat(30) { seed ->
            val random = Random(seed)
            val state = InMemoryStateView()
            val (pageId, _) = newPage(state, (0 until random.nextInt(1, 8)).map { "b$it ${random.nextInt(100)}" })
            val saved = SnapshotCapture.capture(state, pageId)!!
            repeat(random.nextInt(1, 6)) {
                val live = state.blocksOfPage(pageId).filter { !it.deleted }.sortedWith(io.hiki.core.model.blockOrder)
                val change: Change = when (random.nextInt(4)) {
                    0 -> if (live.isEmpty()) Change.PageRename(pageId, "x$seed") else live.random(random).let { Change.BlockEditText(it.id, it.text + " +$seed", it.textVersion) }
                    1 -> if (live.size < 2) Change.PageRename(pageId, "y$seed") else Change.BlockDelete(live.random(random).id)
                    2 -> Change.BlockCreate(fixtures.blockId(), pageId, io.hiki.core.ordering.FractionalIndex.between(null, live.firstOrNull()?.position), "new $it")
                    else -> if (live.size < 2) Change.PageRename(pageId, "z") else Change.BlockMove(live.last().id, pageId, io.hiki.core.ordering.FractionalIndex.between(null, live.first().position))
                }
                apply(state, listOf(change))
            }
            apply(state, IterationRestore.plan(saved, state) { fixtures.blockId() }.changes)
            assertEquals(saved, SnapshotCapture.capture(state, pageId)!!, "seed $seed")
        }
    }

    @Test
    fun restoreOneBlockPutsItBackInPlace() = runTest {
        val state = InMemoryStateView()
        val (pageId, ids) = newPage(state, listOf("one", "two", "three"))
        val saved = SnapshotCapture.capture(state, pageId)!!
        apply(state, listOf(Change.BlockDelete(ids[1]), Change.BlockEditText(ids[2], "three!", state.block(ids[2])!!.textVersion)))
        apply(state, IterationRestore.planBlock(saved, ids[1], state).changes)
        val live = state.blocksOfPage(pageId).filter { !it.deleted }.sortedWith(io.hiki.core.model.blockOrder)
        assertEquals(listOf("one", "two", "three!"), live.map { it.text })
    }

    @Test
    fun capturedValuesRestore() = runTest {
        val state = InMemoryStateView()
        val (pageId, _) = newPage(state, listOf("x"))
        val path = ValuePath.of(PathSegment.Name("city"))
        apply(state, listOf(Change.ValueSet(pageId, path, PropertyValue.Text("Berlin"))))
        val saved = SnapshotCapture.capture(state, pageId)!!
        assertEquals("Berlin", saved.properties.single().display)
        apply(state, listOf(Change.ValueSet(pageId, path, PropertyValue.Text("Paris"), baseVersion = state.value(pageId, path)!!.version)))
        val diff = IterationDiff.diff(saved, SnapshotCapture.capture(state, pageId)!!)
        assertEquals("Paris", diff.properties.single().new!!.display)
        apply(state, IterationRestore.planProperty(saved, path.storageKey, state).changes)
        assertEquals(PropertyValue.Text("Berlin"), state.value(pageId, path)!!.value)
    }

    // ---------------------------------------------------------------------------------------------- operations

    private val ana = io.hiki.core.comments.CommentAuthorRef.Person("ana")

    @Test
    fun saveIterationWritesAPendingRowAndMustBeAlone() = runTest {
        val state = InMemoryStateView()
        val (pageId, ids) = newPage(state, listOf("x"))
        val iterationId = IterationId(OperationFixtures.uuid(0x900))
        apply(state, listOf(Change.PageSaveIteration(pageId, iterationId, "Draft", ana)))
        val row = assertNotNull(state.pageIteration(iterationId))
        assertEquals("Draft", row.message)
        assertTrue(!row.captured)
        assertEquals(listOf(row), state.pageIterationsOfPage(pageId))
        // Not alone, blank, not one line, twice: refused.
        val other = IterationId(OperationFixtures.uuid(0x901))
        suspend fun rejected(vararg changes: Change) =
            assertIs<ApplyResult.Rejected>(applyOperation(state, fixtures.operation(changes.toList()), ApplyContext.Local))
        rejected(Change.PageSaveIteration(pageId, other, "Draft", ana), Change.BlockEditText(ids[0], "y", 0))
        rejected(Change.PageSaveIteration(pageId, other, "  ", ana))
        rejected(Change.PageSaveIteration(pageId, other, "a\nb", ana))
        rejected(Change.PageSaveIteration(pageId, iterationId, "Again", ana))
        // Edit, keep (automatic only), delete.
        apply(state, listOf(Change.IterationEdit(iterationId, "Draft 2", ana)))
        assertEquals("Draft 2", state.pageIteration(iterationId)!!.message)
        rejected(Change.IterationKeep(iterationId, true))
        apply(state, listOf(Change.IterationDelete(iterationId, ana)))
        assertTrue(state.pageIteration(iterationId)!!.deleted)
        // A second delete or edit of a deleted one is a no-op, not a rejection.
        apply(state, listOf(Change.IterationDelete(iterationId, ana)))
        apply(state, listOf(Change.IterationEdit(iterationId, "Late", ana)))
        assertEquals("Draft 2", state.pageIteration(iterationId)!!.message)
    }

    @Test
    fun iterationChangesRoundTripAsJson() {
        val change: Change = Change.PageSaveIteration(page, IterationId(OperationFixtures.uuid(0x902)), "v2", ana, IterationKind.Published, body = "note")
        val json = io.hiki.core.operations.HikiJson.server.encodeToString(Change.serializer(), change)
        assertTrue("\"kind\":\"page.saveIteration\"" in json)
        assertTrue("\"iterationKind\":\"published\"" in json)
        assertEquals(change, io.hiki.core.operations.HikiJson.server.decodeFromString(Change.serializer(), json))
    }

    @Test
    fun copyMakesANewPageWithNewIds() = runTest {
        val state = InMemoryStateView()
        val (pageId, ids) = newPage(state, listOf("one", "two"))
        val saved = SnapshotCapture.capture(state, pageId)!!
        val copyId = fixtures.pageId()
        apply(state, IterationRestore.planCopy(saved, state, copyId, null, OperationFixtures.position("a1"), "Title (Draft)") { fixtures.blockId() }.changes)
        val copy = SnapshotCapture.capture(state, copyId)!!
        assertEquals(listOf("one", "two"), copy.blocks.map { it.text })
        assertTrue(copy.blocks.none { it.id in ids })
        assertEquals("Title (Draft)", copy.title)
    }

    @Test
    fun objectsArePackedAndOldUnpackedOnesStillRead() {
        val random = Random(7)
        val words = listOf("alpha", "beta", "gamma", "{", "}", "\\\"", "é", "日本", "  ")
        for (seed in 0 until 40) {
            val text = buildString { repeat(random.nextInt(0, 4000)) { append(words[random.nextInt(words.size)]) } }
            val json = "{\"text\":\"$text\"}".encodeToByteArray()
            val packed = SnapshotObjects.pack(json)
            assertTrue(packed.size <= json.size)
            assertEquals(json.decodeToString(), SnapshotObjects.unpack(packed)!!.decodeToString(), "seed $seed")
        }
        // Random bytes (incompressible) and an object stored before packing read back as they are.
        val noise = ByteArray(3000).also { random.nextBytes(it) }.also { it[0] = '{'.code.toByte() }
        assertTrue(SnapshotObjects.unpack(SnapshotObjects.pack(noise))!!.contentEquals(noise))
        val raw = "{\"title\":\"plain\"}".encodeToByteArray()
        assertTrue(SnapshotObjects.unpack(raw)!!.contentEquals(raw))
        // A damaged packed object is null, never garbage.
        assertNull(SnapshotObjects.unpack(byteArrayOf(0, 0x7f)))
    }

    @Test
    fun aMovedSnapshotNamesTheTargetsIds() {
        val page = PageId(OperationFixtures.uuid(0x700))
        val copy = PageId(OperationFixtures.uuid(0x701))
        val block = BlockId(OperationFixtures.uuid(0x702))
        val newBlock = BlockId(OperationFixtures.uuid(0x703))
        val snapshot = Snapshot(pageId = page, title = "T", blocks = listOf(SnapshotBlock(block, "x", canvas = "{\"group\":\"${block.value}\"}")))
        val moved = IterationMove.remap(snapshot, mapOf(page to copy), mapOf(block to newBlock))
        assertEquals(copy, moved.pageId)
        assertEquals(newBlock, moved.blocks.single().id)
        assertTrue(newBlock.value in moved.blocks.single().canvas!!)
        assertEquals(snapshot, IterationMove.remap(snapshot, mapOf(page to page), mapOf(block to block)))
    }
}
