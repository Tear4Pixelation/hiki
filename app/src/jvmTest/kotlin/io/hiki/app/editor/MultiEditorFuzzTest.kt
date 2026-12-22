package io.hiki.app.editor

import io.hiki.app.sidebar.HistoryOutcome
import io.hiki.core.editing.Caret
import io.hiki.core.editing.InlineFormat
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.operations.ConfirmedOperation
import io.hiki.core.operations.OperationLimits
import io.hiki.core.operations.UndoManager
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.text.CaretSide
import io.hiki.core.text.CharId
import io.hiki.core.text.Surrogates
import io.hiki.storage.RejectedOperation
import io.hiki.storage.SqliteHikiStore
import io.hiki.storage.StoreEvent
import io.hiki.storage.SubmitResult
import io.hiki.storage.SyncClient
import io.hiki.storage.SyncTransportException
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.flow.filterIsInstance
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import androidx.compose.ui.text.TextRange as FieldRange

/**
 * Many people editing one page (docs/rtc.md §8, "Editor"; the R2 soak the single-user production server can't give):
 * 3–6 participants, each a real [PageEditorState] on its own client store and device, syncing through a real
 * in-process server ([FuzzServer]) with real [SyncClient]s. Each round every participant does random things to its
 * editor, mostly in the same few blocks: places the caret or selects, types (emoji, combining marks, CJK, line breaks in
 * code blocks), toggles bold/italic, splits with Enter, merges with Backspace at the start, pastes several blocks,
 * deletes a selection (in a block and across blocks), indents, undoes and redoes, deletes a block, goes offline for a
 * few rounds, and composes with a simulated IME while remote edits arrive. Debounces run on virtual time.
 *
 * Invariants after every round: no exception and no rejected operation (locally or by the server); each editor's caret
 * is inside its block; without an IME composition the field shows exactly the replica's text and the block's text,
 * nothing is held back; a sync keeps a collapsed caret right after the same character (by id) it was after. At the end,
 * after everyone flushed and synced: every store holds exactly the server's pages and blocks (text and text state), every
 * editor shows its store, and the server's log passes the CRDT-aware lost-text check ([checkServerLog]).
 *
 * Seeds: `-Phiki.editorFuzz.seeds=N` (default 100) from `-Phiki.editorFuzz.firstSeed=S` (default 1);
 * `:app:editorFuzz` runs 2,000. Every id (devices, blocks, operations) comes from the seed ([seededUuid] through
 * [io.hiki.core.model.IdSource]), so a seed repeats exactly, also its CRDT tie-breaks (they compare device ids): a
 * failure replays alone. Each seed prints its fingerprint (the server's final blocks) to check that.
 *
 * **Live mode** (`-Phiki.editorFuzz.live=true`, docs/rtc.md R3/R4): 3–10 participants, most of them live: a real
 * `SyncSocketHub` per participant on an in-process socket server ([FuzzSocketServer]: what is real and what is simulated
 * is listed there) and a started [SyncClient] (live pusher, live operations, the feed join), editors batching every
 * 100 ms, carets reported as character references. The rest stay HTTP-only (mixed). On top of the same rounds: some
 * runs have everyone in the same block, sockets drop mid-typing (server or client side), the kill switch goes off and
 * on mid-run, and the feed runs less often so the live path carries the text. Extra invariants: every remote caret a
 * participant holds resolves inside its block (not inside a surrogate pair) once its character exists, and at the end
 * every one resolves; the lost-text check accepts a deleted block's unseen character covered by the delete's vector
 * only if the deleter received it live first.
 */
class MultiEditorFuzzTest {
    @Test
    fun manyPeopleEditingOnePageConvergeAndLoseNothing() {
        val seedCount = System.getProperty("hiki.editorFuzz.seeds")?.toInt() ?: 100
        val firstSeed = System.getProperty("hiki.editorFuzz.firstSeed")?.toInt() ?: 1
        val live = System.getProperty("hiki.editorFuzz.live").toBoolean()
        val statistics = FuzzStatistics()
        val started = System.nanoTime()
        // The clock-reuse backstop (LocalTextWrites) logs when it fires; with the device's counter it never may.
        val originalOut = System.out
        val backstopLines = java.util.concurrent.CopyOnWriteArrayList<String>()
        System.setOut(object : java.io.PrintStream(originalOut, true) {
            override fun println(line: String?) {
                if (line != null && line.contains("reused clocks")) backstopLines += line
                super.println(line)
            }
        })
        try {
            for (seed in firstSeed until firstSeed + seedCount) {
                val ids = java.util.concurrent.atomic.AtomicLong()
                io.hiki.core.model.IdSource.override = { seededUuid(seed, ids.incrementAndGet()) }
                try {
                    runTest(timeout = 10.minutes) { FuzzRun(this, seed, live, statistics).run() }
                    assertTrue(backstopLines.isEmpty(), "the clock-reuse backstop fired: $backstopLines")
                } catch (failure: Throwable) {
                    throw AssertionError(
                        "seed $seed failed (rerun alone: -Phiki.editorFuzz.seeds=1 -Phiki.editorFuzz.firstSeed=$seed): ${failure.message}",
                        failure,
                    )
                } finally {
                    io.hiki.core.model.IdSource.override = null
                }
            }
        } finally {
            System.setOut(originalOut)
        }
        val seconds = (System.nanoTime() - started) / 1_000_000_000.0
        println("Multi-editor fuzz: $seedCount seeds from $firstSeed in ${"%.1f".format(seconds)} s; $statistics")
    }

    /**
     * The [counter]th id of [seed]'s run: a UUIDv7 whose time is the counter (ids sort in generation order, as real
     * ones do) and whose random bits come from the seed and the counter.
     */
    private fun seededUuid(seed: Int, counter: Long): String {
        val time = 0x0190_0000_0000L + counter
        val bits = java.util.SplittableRandom(seed * 1_000_003L + counter)
        val randomA = bits.nextInt(0x1000)
        val randomB = (bits.nextLong() and 0x3fff_ffff_ffff_ffffL) or Long.MIN_VALUE
        return "%08x-%04x-7%03x-%04x-%012x".format(time ushr 16, time and 0xffff, randomA, (randomB ushr 48) and 0xffff, randomB and 0xffff_ffff_ffffL)
    }

    private class FuzzStatistics {
        val actions = HashMap<String, Int>()
        var rounds = 0
        var participants = 0
        var heldBackDuringComposition = 0
        var caretChecks = 0
        var undoConflicts = 0
        var liveParticipants = 0
        var sameBlockRuns = 0
        var socketDrops = 0
        var killSwitchFlips = 0
        var forcedResets = 0
        var hardResets = 0L
        var liveDelivered = 0L
        var remoteCaretChecks = 0
        var remoteCaretsPending = 0
        var typingDeltasChecked = 0
        var platformInputParticipants = 0
        var typingDeltaSkips = 0

        /** R5.4: commands the editors wrote as moves (split, merge). */
        var moveWrites = 0
        var titleDeltasChecked = 0
        var titleDeltaSkips = 0
        val replay = ReplayStatistics()

        var last: String? = null

        fun count(action: String) {
            actions[action] = (actions[action] ?: 0) + 1
            last = action
        }

        override fun toString(): String =
            "rounds=$rounds participants=$participants liveParticipants=$liveParticipants sameBlockRuns=$sameBlockRuns " +
                "socketDrops=$socketDrops killSwitchFlips=$killSwitchFlips forcedResets=$forcedResets hardResets=$hardResets liveDelivered=$liveDelivered " +
                "remoteCaretChecks=$remoteCaretChecks remoteCaretsPending=$remoteCaretsPending caretChecks=$caretChecks " +
                "typingDeltasChecked=$typingDeltasChecked typingDeltaSkips=$typingDeltaSkips moveWrites=$moveWrites platformInputParticipants=$platformInputParticipants " +
                "titleDeltasChecked=$titleDeltasChecked titleDeltaSkips=$titleDeltaSkips " +
                "heldBackDuringComposition=$heldBackDuringComposition undoConflicts=$undoConflicts $replay actions=${actions.toSortedMap()}"
    }

    /** [EditorStore] that records every operation the store refused (a bug: the editor runs the same rules first). */
    private class CheckingEditorStore(private val delegate: EditorStore, private val refused: MutableList<String>) : EditorStore by delegate {
        /** Sees every write of the editor before the store's writer does (the typing-delta invariant). */
        var inspector: (List<Change>) -> Unit = {}

        override fun enqueue(changes: List<Change>): Deferred<SubmitResult> = enqueue(changes, null)

        override fun enqueue(changes: List<Change>, staleTextFallback: List<Change>?): Deferred<SubmitResult> {
            inspector(changes)
            val result = delegate.enqueue(changes, staleTextFallback)
            result.invokeOnCompletion { failure ->
                if (failure != null) {
                    refused += "failed: $failure for $changes"
                } else {
                    val outcome = result.getCompleted()
                    if (outcome is SubmitResult.Rejected) refused += "rejected locally: ${outcome.rejection} for ${outcome.changes}"
                }
            }
            return result
        }
    }

    private class Participant(
        val index: Int,
        var store: SqliteHikiStore,
        val transport: FuzzTransport,
        var sync: SyncClient,
        var editor: PageEditorState,
        val rejected: MutableList<RejectedOperation>,
        val refused: MutableList<String>,
        /** Live mode: this participant has a socket hub and a started [SyncClient] (else HTTP only, synced by the fuzz). */
        val live: Boolean,
        /** Types as the web (and a desktop IME) delivers keystrokes: whole-text replaces ([typeAsPlatformInput]). */
        val platformInput: Boolean,
    ) {
        var offlineUntilRound = -1
        val deviceId: io.hiki.core.model.DeviceId get() = store.writer.deviceId

        /**
         * The typing-delta invariant (the web bug where every keystroke became a whole-block replacement): the ids the
         * user removed from the active field so far, and how many characters they typed and the editor hasn't emitted.
         */
        val removable = HashSet<CharId>()

        /** R5.2: the epochs (seed versions) the [removable] ids were read in; a reset in between renames them. */
        val removableEpochs = HashSet<Long>()
        var typedBudget = 0L
        var untracked = false

        /** The same invariant for title typing (docs/rtc-r5.md §6): title ids the user removed, characters typed. */
        val titleRemovable = HashSet<CharId>()
        var titleTypedBudget = 0L
        var titleUntracked = false

        /** The fuzz's field edits since the editor last wrote a delta (diagnostics). */
        val editLog = ArrayList<String>()

        /** True while an undo, redo or "Undo anyway" of this participant runs (its commits are tagged). */
        var inHistoryAction = false

        /** The editor's last writes with the action that made them (diagnostics). */
        val writeLog = ArrayDeque<String>()

        /** The last server sequence this participant pulled (what it has seen), by any feed. */
        val seenSequence: Long get() = transport.pulledThrough
    }

    private class FuzzRun(private val test: TestScope, private val seed: Int, private val live: Boolean, private val statistics: FuzzStatistics) {
        private val random = Random(seed)
        private val directory: File = Files.createTempDirectory("hiki-editor-fuzz").toFile()
        private val server = FuzzServer(File(directory, "server").apply { mkdirs() })
        private val pageId = PageId.generate()
        private val participants = ArrayList<Participant>()

        /** Live mode: the socket end of the server ([FuzzSocketServer]). */
        private val sockets: FuzzSocketServer? = if (live) FuzzSocketServer(server) else null
        private val page = io.hiki.core.sync.SocketPage(server.service.workspaceId, pageId.value)

        /** Live mode, some runs: everyone works in the same block (the first), all the time. */
        private val sameBlock = live && random.nextInt(4) == 0

        /** Per operation id, the server sequence its device had pulled when it wrote it. */
        private val seenWhenWritten = HashMap<io.hiki.core.model.OperationId, Long>()

        private var pasteCount = 0

        /** Operations written by undo, redo or "Undo anyway" (the duplicated-text check counts theirs apart). */
        private val historyOperations = HashSet<io.hiki.core.model.OperationId>()

        /** The participant whose editor writes to a store (for [inspectEditorWrite]). */
        private val inspectorTarget = HashMap<SqliteHikiStore, Participant>()

        /** Live mode: per operation id, [FuzzSocketServer.clock] when it was committed (after the device wrote it). */
        private val committedAt = HashMap<io.hiki.core.model.OperationId, Long>()

        suspend fun run() {
            if (sameBlock) statistics.sameBlockRuns++
            try {
                setUp()
                val rounds = 20 + random.nextInt(21)
                for (round in 0 until rounds) {
                    playRound(round)
                    checkRound()
                    statistics.rounds++
                }
                finish()
            } finally {
                for (participant in participants) {
                    runCatching { participant.sync.stop() }
                    participant.transport.hub?.close()
                }
                for (participant in participants) runCatching { participant.store.close() }
                sockets?.let { statistics.liveDelivered += it.delivered.get() }
                runCatching { runBlocking { server.service.health() }.epochs?.hardResets }.getOrNull()?.let { statistics.hardResets += it }
                server.close()
                directory.deleteRecursively()
            }
        }

        // region Setup

        private suspend fun setUp() {
            val count = if (live) 3 + random.nextInt(8) else 3 + random.nextInt(4)
            statistics.participants += count
            for (index in 0 until count) {
                val store = openStore(index)
                if (index == 0) {
                    val texts = listOf("Hello world 😀", "- first item", "- second 👍🏽 item", "```kotlin\nval x = 1\n```", "Café é 你好", "")
                    val positions = FractionalIndex.nBetween(null, null, texts.size)
                    val creates = texts.mapIndexed { i, text -> Change.BlockCreate(BlockId.generate(), pageId, positions[i], text) }
                    val created = store.writer.submit(listOf(Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "Fuzz")) + creates)
                    check(created is SubmitResult.Committed) { "setup: $created" }
                }
                val transport = FuzzTransport(server)
                val rejected = ArrayList<RejectedOperation>()
                val sync = SyncClient(store, transport, test.backgroundScope, onOperationsRejected = { rejected += it }, retryPolicy = seededRetries())
                val refused = ArrayList<String>()
                // Index 0 syncs first, so everyone else starts from the page it created.
                syncNow(store, sync, transport)
                val participantLive = live && (index < 2 || random.nextInt(4) != 0)
                val platformInput = random.nextBoolean()
                if (platformInput) statistics.platformInputParticipants++
                val participant = Participant(index, store, transport, sync, openEditor(store, refused, participantLive), rejected, refused, participantLive, platformInput)
                watchCommits(participant, store)
                participants += participant
                if (participantLive) {
                    statistics.liveParticipants++
                    goLive(participant)
                }
            }
            settle()
        }

        /**
         * Live mode: a real [io.hiki.storage.SyncSocketHub] on the in-process socket server (on virtual time), the page
         * open and announced, and the [SyncClient] started: commits go out over the socket, live operations come in.
         */
        private suspend fun goLive(participant: Participant) {
            val socketServer = checkNotNull(sockets)
            val transport = participant.transport
            val hub = io.hiki.storage.SyncSocketHub(
                socketServer.connector(participant.deviceId, "participant-${participant.index}") { transport.online },
                test.backgroundScope,
                retryPolicy = io.hiki.storage.RetryPolicy(100.milliseconds, 2.seconds, Random(seed * 31 + participant.index)),
                timeSource = test.testScheduler.timeSource,
            )
            transport.hub = hub
            hub.openPage(page.workspaceId, page.pageId)
            hub.announce(page)
            participant.sync = SyncClient(participant.store, transport, test.backgroundScope, onOperationsRejected = { participant.rejected += it }, retryPolicy = seededRetries())
            participant.sync.start()
            settle()
        }

        private suspend fun openStore(index: Int): SqliteHikiStore =
            openDesktopStore(directory, "participant$index.db", writerContext = StandardTestDispatcher(test.testScheduler)) as SqliteHikiStore

        private suspend fun openEditor(store: SqliteHikiStore, refused: MutableList<String>, participantLive: Boolean): PageEditorState {
            val checking = CheckingEditorStore(HikiEditorStore(store), refused)
            checking.inspector = { changes -> inspectorTarget[store]?.let { participant -> inspectEditorWrite(participant, changes) } }
            val editing = PageEditing(checking, UndoManager(), test.backgroundScope, pageTitle = { "Fuzz" }, nowMillis = { test.testScheduler.currentTime })
            // Live: others are on the page, so typing is written every 100 ms while it goes on (docs/rtc.md §4.2).
            if (participantLive) editing.othersPresentSource.value = { kotlinx.coroutines.flow.flowOf(true) }
            return editing.open(pageId)
        }

        private fun watchCommits(participant: Participant, store: SqliteHikiStore) {
            inspectorTarget[store] = participant
            test.backgroundScope.launch {
                store.writer.events.filterIsInstance<StoreEvent.OperationCommitted>().collect { event ->
                    val rows = event.rowWrites.mapNotNull { write -> (write.after as? Block)?.let { block -> "${block.id.value.takeLast(4)} v${block.textVersion} \"${block.text}\"" } }
                    participant.writeLog.addLast("committed: ${event.operation.changes.joinToString("; ") { describe(it) }} -> $rows")
                    seenWhenWritten.putIfAbsent(event.operation.operationId, participant.seenSequence)
                    if (participant.inHistoryAction) historyOperations += event.operation.operationId
                    sockets?.let { committedAt.putIfAbsent(event.operation.operationId, it.clock.incrementAndGet()) }
                }
            }
        }

        /** The app quits (after flushing, as it does on close) and starts again on the same database. */
        private suspend fun restart(participant: Participant) {
            participant.editor.flush()
            participant.editor.deactivate()
            if (participant.live) {
                participant.sync.stop()
                participant.transport.hub?.close()
                participant.transport.hub = null
                settle()
            }
            participant.store.close()
            val store = openStore(participant.index)
            participant.store = store
            participant.sync = SyncClient(store, participant.transport, test.backgroundScope, onOperationsRejected = { participant.rejected += it }, retryPolicy = seededRetries())
            participant.editor = openEditor(store, participant.refused, participant.live)
            watchCommits(participant, store)
            if (participant.live) goLive(participant)
        }

        private suspend fun syncNow(store: SqliteHikiStore, sync: SyncClient, transport: FuzzTransport) {
            check(transport.online)
            sync.syncOnce()
            store.awaitIdle()
        }

        // endregion

        // region Rounds

        private suspend fun playRound(round: Int) {
            for (participant in participants) {
                if (participant.offlineUntilRound == round) {
                    participant.transport.online = true
                    participant.transport.hub?.reconnectNow()
                }
            }
            // The block most people work in this round.
            val hotIndex = if (sameBlock) 0 else random.nextInt(3)
            // Live mode: the admin flips the kill switch now and then (live sockets get liveOff / hello).
            val socketServer = sockets
            if (socketServer != null && random.nextInt(12) == 0) {
                socketServer.setLive(!socketServer.liveEnabled)
                statistics.killSwitchFlips++
            }
            // R5.2: an epoch reset of every block with a state while people type (some may be composing).
            // Blocking, like every other call into the server: suspending here let the test scheduler run the clients'
            // coroutines while the server's writer thread worked, so the interleaving (and the ids drawn) depended on
            // the machine's load; seeds then failed inside parallel batch runs and passed alone.
            if (random.nextInt(6) == 0) statistics.forcedResets += runBlocking { server.service.reseedIdleBlocks(FuzzServer.FUZZ_RESEED) }
            for (participant in participants.shuffled(random)) {
                repeat(1 + random.nextInt(2)) {
                    act(participant, round, hotIndex)
                    participant.editLog += "after ${statistics.last}: field \"${participant.editor.blockField.text}\" replica \"${participant.editor.replicaShownForTests?.text}\""
                    checkCaretOnCodePoints(participant, "after ${statistics.last ?: "nothing"}")
                    reportCaret(participant)
                }
                settle()
                checkCaretOnCodePoints(participant, "after its writes settled")
            }
            if (random.nextInt(3) == 0) {
                test.testScheduler.advanceTimeBy(random.nextLong(700))
                test.testScheduler.runCurrent()
            }
            for (participant in participants.shuffled(random)) {
                // Live participants get the feed less often: the live path carries the text between feeds.
                if (random.nextInt(100) < (if (participant.live) 20 else 55)) {
                    syncWithCaretCheck(participant)
                    checkCaretOnCodePoints(participant, "after a sync")
                }
            }
        }

        private fun pickBlock(editor: PageEditorState, hotIndex: Int): Block? {
            val blocks = editor.blocks
            if (blocks.isEmpty()) return null
            if (sameBlock) return blocks[hotIndex.coerceAtMost(blocks.lastIndex)]
            return if (random.nextInt(100) < 65) blocks[hotIndex.coerceAtMost(blocks.lastIndex)] else blocks[random.nextInt(blocks.size)]
        }

        /** A random offset of [text] that is not inside a surrogate pair. */
        private fun offsetIn(text: String): Int {
            var offset = random.nextInt(text.length + 1)
            if (Surrogates.splitsPair(text, offset)) offset--
            return offset
        }

        private val pieces = listOf(
            "a", "the ", "x", "Hello", " ", "😀", "👍🏽", "🇩🇪", "👨‍👩‍👧", "é", "ñ", "你好", "日本", "ü", "**", "`", "!", "1. ",
        )

        private fun piece(): String = buildString { repeat(1 + random.nextInt(2)) { append(pieces[random.nextInt(pieces.size)]) } }

        /** A caret or selection end inside a surrogate pair would let a split or typing cut an emoji in half. */
        private fun checkCaretOnCodePoints(participant: Participant, context: String) {
            val editor = participant.editor
            if (editor.activeBlockId == null || editor.blockField.composition != null) return
            val text = editor.blockField.text.toString()
            val selection = editor.blockField.selection
            assertTrue(
                !Surrogates.splitsPair(text, selection.start) && !Surrogates.splitsPair(text, selection.end),
                "seed $seed: participant ${participant.index}'s selection $selection is inside a surrogate pair $context: ${text.take(80)}",
            )
        }

        private suspend fun act(participant: Participant, round: Int, hotIndex: Int) {
            statistics.last = null
            participant.editLog += "act r$round: active ${participant.editor.activeBlockId?.value?.takeLast(4)} field \"${participant.editor.blockField.text}\" " +
                "sel ${participant.editor.blockField.selection} replica \"${participant.editor.replicaShownForTests?.text}\" comp ${participant.editor.blockField.composition}"
            while (participant.editLog.size > 16) participant.editLog.removeAt(0)
            val editor = participant.editor
            val composition = editor.blockField.composition
            if (composition != null && editor.activeBlockId != null) {
                composeMore(participant, composition)
                return
            }
            val hub = participant.transport.hub
            if (hub != null && random.nextInt(100) < 5) {
                // The connection drops mid-typing: closed by the server, or the app notices the network is gone.
                if (random.nextBoolean()) sockets!!.drop(participant.deviceId) else hub.dropConnection()
                statistics.socketDrops++
                statistics.count("socketDrop")
                return
            }
            // Live titles (docs/rtc-r5.md §6): everyone types into the one title now and then; anything else leaves it.
            if (random.nextInt(100) < TITLE_SHARE) {
                typeTitle(participant)
                return
            }
            if (editor.titleFocused) blurTitle(participant)
            when (random.nextInt(100)) {
                in 0 until 14 -> {
                    val block = pickBlock(editor, hotIndex) ?: return
                    val start = offsetIn(block.text)
                    val end = if (random.nextInt(4) == 0) offsetIn(block.text) else start
                    editor.activate(block.id, CaretPlacement.AtOffset(start, end))
                    statistics.count("activate")
                }
                in 14 until 40 -> type(participant)
                in 40 until 44 -> {
                    val active = editor.activeBlockId ?: return
                    expectFieldEdit(participant, editor.blockField.selection.min, editor.blockField.selection.max, 1)
                    if (isCodeBlock(editor, active)) inputAsUser(participant, "\n") else editor.insertLineBreak()
                    editor.syncFromField(fieldChanged = true)
                    statistics.count("lineBreak")
                }
                in 44 until 50 -> {
                    if (editor.activeBlockId == null) return
                    selectInField(editor)
                    expectCommand(participant)
                    editor.toggleFormat(if (random.nextBoolean()) InlineFormat.Bold else InlineFormat.Italic)
                    statistics.count("format")
                }
                in 50 until 56 -> {
                    if (editor.activeBlockId == null) return
                    editor.enter()
                    statistics.count("enter")
                }
                in 56 until 61 -> {
                    val active = editor.activeBlockId ?: return
                    val text = editor.blockField.text.toString()
                    editor.blockField.edit { selection = FieldRange(0) }
                    editor.syncFromField()
                    if (editor.activeBlockId == active && editor.backspaceAtStart()) statistics.count("mergeBackspace")
                    if (text.isEmpty()) statistics.count("mergeEmpty")
                }
                in 61 until 64 -> {
                    if (editor.activeBlockId == null) return
                    // Numbered: two pastes never carry the same text (the duplicated-text check tells copies apart).
                    val number = ++pasteCount
                    val pasted = listOf("pasted 😀 line $number", "", "- pasted item $number", "second ${piece()}").take(2 + random.nextInt(3)).joinToString("\n")
                    expectFieldEdit(participant, editor.blockField.selection.min, editor.blockField.selection.max, pasted.length)
                    editor.paste(pasted)
                    statistics.count("paste")
                }
                in 64 until 70 -> {
                    if (editor.activeBlockId == null) return
                    selectInField(editor)
                    if (editor.blockField.selection.collapsed) return
                    expectFieldEdit(participant, editor.blockField.selection.min, editor.blockField.selection.max, 0)
                    if (random.nextBoolean()) editor.deleteSelection() else inputAsUser(participant, "")
                    editor.syncFromField(fieldChanged = true)
                    statistics.count("deleteSelection")
                }
                in 70 until 73 -> {
                    val active = editor.activeBlockId ?: return
                    val target = editor.blocks.getOrNull(random.nextInt(editor.blocks.size)) ?: return
                    if (target.id == active) return
                    editor.extendSelectionTo(Caret(target.id, offsetIn(target.text)))
                    if (random.nextBoolean()) editor.deleteSelection() else editor.replaceSelection(piece())
                    statistics.count("deleteAcrossBlocks")
                }
                in 73 until 77 -> {
                    if (editor.activeBlockId == null) return
                    expectCommand(participant)
                    editor.indent(outdent = random.nextInt(3) == 0)
                    statistics.count("indent")
                }
                in 77 until 85 -> {
                    participant.inHistoryAction = true
                    val outcome = if (random.nextInt(3) == 0) editor.redo() else editor.undo()
                    if (outcome is HistoryOutcome.Conflict) {
                        statistics.undoConflicts++
                        if (random.nextBoolean()) editor.applyAnyway(outcome.conflict)
                    }
                    settle() // its commits are seen (and tagged) while the flag is set
                    participant.inHistoryAction = false
                    statistics.count("undoRedo")
                }
                in 85 until 88 -> {
                    if (editor.blocks.size < 2) return
                    val block = pickBlock(editor, hotIndex) ?: return
                    editor.deleteBlock(block.id)
                    statistics.count("deleteBlock")
                }
                in 88 until 91 -> {
                    if (!participant.transport.online) return
                    editor.flush()
                    participant.transport.online = false
                    sockets?.drop(participant.deviceId)
                    participant.offlineUntilRound = round + 2 + random.nextInt(5)
                    statistics.count("goOffline")
                }
                in 91 until 96 -> startComposition(participant)
                in 96 until 98 -> {
                    restart(participant)
                    statistics.count("restartApp")
                }
                else -> {
                    editor.deactivate()
                    statistics.count("deactivate")
                }
            }
        }

        /** [text] replaces the field's selection as user input: as the field's change list, or as the platform delivers it. */
        private fun inputAsUser(participant: Participant, text: String) {
            val editor = participant.editor
            if (participant.platformInput) {
                editor.blockField.typeAsPlatformInput(editor.blockInputTransformation, text) { editor.syncFromField(fieldChanged = true) }
            } else {
                editor.blockField.typeAsUser(editor.blockInputTransformation, text)
            }
        }

        private fun isCodeBlock(editor: PageEditorState, blockId: BlockId): Boolean =
            editor.blocks.firstOrNull { it.id == blockId }?.text?.startsWith("```") == true

        private fun type(participant: Participant) {
            val editor = participant.editor
            if (editor.activeBlockId == null) return
            if (random.nextInt(4) == 0) {
                val text = editor.blockField.text.toString()
                editor.blockField.edit { selection = FieldRange(offsetIn(text)) }
                editor.syncFromField()
            }
            repeat(1 + random.nextInt(3)) {
                val typed = piece()
                expectFieldEdit(participant, editor.blockField.selection.min, editor.blockField.selection.max, typed.length)
                inputAsUser(participant, typed)
                editor.syncFromField(fieldChanged = true)
            }
            statistics.count("type")
        }

        // region Title typing (docs/rtc-r5.md §6, live titles)

        /**
         * The participant types into the page title (focusing it ends block editing): a caret or selection, then typing
         * or a deletion, as the field's change list or as the platform delivers it (a replace of the whole title per
         * keystroke); half of the time the title then loses focus (commit, spaces at the ends trimmed).
         */
        private fun typeTitle(participant: Participant) {
            val editor = participant.editor
            if (!editor.titleFocused) editor.onTitleFocusChanged(true)
            val field = editor.titleField
            val text = field.text.toString()
            val first = offsetIn(text)
            val second = if (random.nextInt(3) == 0) offsetIn(text) else first
            field.edit { selection = FieldRange(minOf(first, second), maxOf(first, second)) }
            editor.syncFromTitleField()
            val typed = if (!field.selection.collapsed && random.nextBoolean()) "" else piece()
            expectTitleEdit(participant, field.selection.min, field.selection.max, typed.length)
            if (participant.platformInput) {
                field.typeAsPlatformInput(editor.titleInputTransformation, typed) { editor.syncFromTitleField() }
            } else {
                field.typeAsUser(editor.titleInputTransformation, typed)
            }
            editor.syncFromTitleField()
            statistics.count(if (typed.isEmpty()) "titleDelete" else "titleType")
            if (random.nextBoolean()) blurTitle(participant)
        }

        /** The title loses focus: its typing is written, spaces at its ends trimmed (removals the user caused). */
        private fun blurTitle(participant: Participant) {
            val editor = participant.editor
            val text = editor.titleField.text.toString()
            val trailing = text.length - text.trimEnd().length
            if (trailing > 0) expectTitleEdit(participant, text.length - trailing, text.length, 0)
            val leading = if (text.isBlank()) 0 else text.length - text.trimStart().length
            if (leading > 0) expectTitleEdit(participant, 0, leading, 0)
            editor.onTitleFocusChanged(false)
            statistics.count("titleBlur")
        }

        /** Title counterpart of [expectFieldEdit]: the characters `[start, end)` of the title field are the user's to remove. */
        private fun expectTitleEdit(participant: Participant, start: Int, end: Int, insertedLength: Int) {
            val editor = participant.editor
            val field = editor.titleField.text.toString()
            val replica = editor.titleReplicaShownForTests
            // An emptied title is stored as "Untitled" (8 characters the user didn't type); typing into it removes them.
            val empties = insertedLength == 0 && start == 0 && end == field.length
            participant.titleTypedBudget += insertedLength + if (empties) PageTitleText.UNTITLED.length else 0
            if (replica == null || TitleReplica.fieldTextOf(replica.text) != field) {
                participant.titleUntracked = true
                return
            }
            if (replica.text == PageTitleText.UNTITLED && field.isEmpty()) {
                for (i in 0 until replica.length) participant.titleRemovable += replica.idAt(i)
                return
            }
            for (i in start until end) participant.titleRemovable += replica.idAt(i)
        }

        // endregion

        private fun selectInField(editor: PageEditorState) {
            val text = editor.blockField.text.toString()
            if (text.isEmpty()) return
            val first = offsetIn(text)
            val second = offsetIn(text)
            editor.blockField.edit { selection = FieldRange(minOf(first, second), maxOf(first, second)) }
            editor.syncFromField()
        }

        // region Simulated IME composition (docs/rtc.md §4.3, spike R0)

        private fun startComposition(participant: Participant) {
            val editor = participant.editor
            if (editor.activeBlockId == null || editor.multiSelection != null) return
            val selection = editor.blockField.selection
            expectFieldEdit(participant, selection.min, selection.max, 1)
            val caret = selection.min
            editor.blockField.imeEdit { buffer ->
                buffer.replace(selection.min, selection.max, "n")
                buffer.selection = FieldRange(caret + 1)
                buffer.imeSetComposition(caret, caret + 1)
            }
            editor.syncFromField(fieldChanged = true)
            statistics.count("imeStart")
        }

        private fun composeMore(participant: Participant, composition: FieldRange) {
            val editor = participant.editor
            if (editor.replicaHoldsBackForTests) statistics.heldBackDuringComposition++
            val field = editor.blockField
            if (composition.max > field.text.length) fail("seed $seed: composition $composition outside the field (${field.text.length})")
            if (random.nextInt(3) == 0) {
                val committed = listOf("你", "你好", "日本語", "ñ")[random.nextInt(4)]
                expectFieldEdit(participant, composition.min, composition.max, committed.length)
                field.imeEdit { buffer ->
                    buffer.replace(composition.min, composition.max, committed)
                    buffer.selection = FieldRange(composition.min + committed.length)
                    buffer.imeCommitComposition()
                }
                statistics.count("imeCommit")
            } else {
                val composing = field.text.substring(composition.min, composition.max) + "i"
                expectFieldEdit(participant, composition.min, composition.max, composing.length)
                field.imeEdit { buffer ->
                    buffer.replace(composition.min, composition.max, composing)
                    buffer.selection = FieldRange(composition.min + composing.length)
                    buffer.imeSetComposition(composition.min, composition.min + composing.length)
                }
                statistics.count("imeContinue")
            }
            editor.syncFromField(fieldChanged = true)
        }

        // endregion

        /** The sync clients' backoff with jitter from the seed (the default draws from Random.Default). */
        private fun seededRetries(): io.hiki.storage.RetryPolicy = io.hiki.storage.RetryPolicy(random = Random(random.nextLong()))

        /** Writers idle, editors' reloads done (all on the test scheduler, without advancing virtual time). */
        private suspend fun settle() {
            repeat(3) {
                test.testScheduler.runCurrent()
                for (participant in participants) participant.store.awaitIdle()
                test.testScheduler.runCurrent()
            }
        }

        /** One sync cycle of [participant]; a collapsed caret must stay right after the same character (by id). */
        private suspend fun syncWithCaretCheck(participant: Participant) {
            val editor = participant.editor
            val activeBefore = editor.activeBlockId
            val replicaBefore = editor.replicaShownForTests
            val selectionBefore = editor.blockField.selection
            val composingBefore = editor.blockField.composition != null
            val leftId: CharId? = if (replicaBefore != null && selectionBefore.collapsed && selectionBefore.start > 0 && !composingBefore &&
                replicaBefore.text == editor.blockField.text.toString()
            ) {
                replicaBefore.idAt(selectionBefore.start - 1)
            } else {
                null
            }
            syncOnce(participant)
            settle()
            val replicaAfter = editor.replicaShownForTests ?: return
            if (leftId == null || editor.activeBlockId != activeBefore || editor.blockField.composition != null) return
            if (leftId !in replicaAfter.visibleIds()) return
            val expected = replicaAfter.indexOf(leftId, CaretSide.After)
            val selection = editor.blockField.selection
            if (!selection.collapsed) return
            // A code block's caret is kept between its hidden fences (the editor's own rule).
            if (isCodeBlock(editor, activeBefore!!)) return
            assertEquals(expected, selection.start, "seed $seed: participant ${participant.index}'s caret left its character $leftId after a sync")
            statistics.caretChecks++
        }

        private suspend fun syncOnce(participant: Participant) {
            try {
                participant.sync.syncOnce()
            } catch (offline: SyncTransportException) {
                check(!participant.transport.online) { "seed $seed: sync failed while online: $offline" }
            }
        }

        // endregion

        // region The typing-delta invariant (a keystroke never becomes a whole-block replacement)

        /**
         * The user is about to replace [start] until [end] of the active field with [insertedLength] characters: those ids
         * may be deleted by the editor's next deltas, and that many characters inserted. A field the fuzz can't map to
         * ids (no replica: the block was just written as a full text and isn't loaded again) skips the next check.
         */
        private fun expectFieldEdit(participant: Participant, start: Int, end: Int, insertedLength: Int) {
            val editor = participant.editor
            participant.typedBudget += insertedLength
            // Typing into an empty code block also gets its own line (the fence guard adds the line break).
            if (editor.blockField.text.startsWith("```")) participant.typedBudget++
            val replica = editor.replicaShownForTests
            val field = editor.blockField.text.toString()
            if (replica == null || replica.text != field || end > replica.length) {
                participant.untracked = true
                participant.editLog += "untracked [$start,$end)+$insertedLength in ${editor.activeBlockId} (replica ${replica?.text?.take(40)} field ${field.take(40)})"
                return
            }
            participant.editLog += "[$start,$end)+$insertedLength in ${editor.activeBlockId}: ${(start until end).map { replica.idAt(it) }} of \"${field.take(60)}\""
            for (i in start until end) participant.removable += replica.idAt(i)
            participant.removableEpochs += replica.seedVersion
        }

        /**
         * A command that edits the active field in place may remove its markup (indent and outdent: leading spaces; bold
         * and italic: `*`/`_` markers around the selection) and the selection (Tab in a code block replaces it with two
         * spaces), and add up to four characters.
         */
        private fun expectCommand(participant: Participant) {
            val editor = participant.editor
            participant.typedBudget += 4
            val replica = editor.replicaShownForTests
            val text = editor.blockField.text.toString()
            if (replica == null || replica.text != text) {
                participant.untracked = true
                return
            }
            val selection = editor.blockField.selection
            for (i in text.indices) {
                val leading = text.substring(text.lastIndexOf('\n', i - 1) + 1, i + 1).isBlank()
                val marker = (text[i] == '*' || text[i] == '_') && i >= selection.min - 3 && i < selection.max + 3
                val selected = i >= selection.min && i < selection.max
                if ((leading && text[i] == ' ') || marker || selected) participant.removable += replica.idAt(i)
            }
            participant.removableEpochs += replica.seedVersion
        }

        /**
         * Every `block.textDelta` the editor writes for the user's typing deletes only characters the user removed and
         * inserts no more than they typed: a whole-block replacement (delete every old id, insert the whole text) for a
         * one-character edit fails here (docs/rtc.md §4.3; the web build did this, duplicating blocks with three typists).
         * Undo templates (selective undo) are the backend's, not typing.
         */
        /**
         * Title typing (docs/rtc-r5.md §6): every `page.titleDelta` the editor writes for typing deletes only title
         * characters the user removed and inserts no more than they typed (a whole-title replacement per keystroke, the
         * web's input shape, fails here). Undo templates are the backend's.
         */
        private fun inspectTitleWrite(participant: Participant, changes: List<Change>) {
            val deltas = changes.filterIsInstance<Change.PageTitleDelta>()
            if (deltas.isEmpty() || deltas.any { io.hiki.core.operations.TextUndo.isTemplate(it) }) return
            if (participant.titleUntracked || participant.inHistoryAction) {
                participant.titleUntracked = false
                statistics.titleDeltaSkips++
                return
            }
            for (change in deltas) {
                val unexpected = change.delta.deletes.flatMap { range -> (0 until range.length).map { CharId(range.replica, range.clock + it) } }
                    .filter { it !in participant.titleRemovable }
                if (unexpected.isNotEmpty()) {
                    participant.refused += "editor deleted ${unexpected.size} title characters the user never removed after ${statistics.last}: " +
                        "${unexpected.take(5)}: ${change.delta}; title field \"${participant.editor.titleField.text}\""
                }
                val inserted = change.delta.inserts.sumOf { it.text.length }
                participant.titleTypedBudget -= inserted
                if (participant.titleTypedBudget < 0) {
                    participant.refused += "editor inserted $inserted title characters, more than the user typed, after ${statistics.last}: " +
                        "${change.delta}; title field \"${participant.editor.titleField.text}\""
                    participant.titleTypedBudget = 0
                }
                statistics.titleDeltasChecked++
            }
        }

        private fun inspectEditorWrite(participant: Participant, changes: List<Change>) {
            participant.writeLog.addLast("${statistics.last} (field \"${participant.editor.blockField.text}\"): ${changes.joinToString("; ") { describe(it) }}")
            inspectTitleWrite(participant, changes)
            val deltas = changes.filterIsInstance<Change.BlockTextDelta>()
            if (deltas.isEmpty() || deltas.any { io.hiki.core.operations.TextUndo.isTemplate(it) }) return
            val log = participant.editLog.joinToString("; ")
            participant.editLog.clear()
            // R5.4 (docs/rtc-r5.md §5.5): a command written as a move (Enter, Backspace or Delete across blocks, a delete
            // across blocks) carries its markup and the deleted selection as deltas: not typing, checked by the replay.
            if (changes.any { it is Change.BlockSplit || it is Change.BlockMerge }) {
                statistics.moveWrites++
                return
            }
            // R5.2: a block reset between the user's edit and this write renamed the ids the user removed (same
            // characters, seed ids of the new epoch): the ids can't be compared.
            val renamed = deltas.any { change -> change.delta.seed.let { seed -> seed != null && participant.removableEpochs.any { it != seed } } }
            if (participant.untracked || renamed) {
                participant.untracked = false
                participant.removableEpochs.clear()
                statistics.typingDeltaSkips++
                return
            }
            for (change in deltas) {
                // Recorded, not thrown: this runs inside the editor's write path (checkRound reports it).
                // R5.4: a move renames seed and `~diff` ids (qualified with their source block, §5.3): the same character.
                fun plain(id: CharId) = CharId(io.hiki.core.text.TextMoves.unqualifiedName(id.replica), id.clock)
                val removablePlain = participant.removable.mapTo(HashSet(), ::plain)
                val unexpected = change.delta.deletes.flatMap { range -> (0 until range.length).map { CharId(range.replica, range.clock + it) } }
                    .filter { it !in participant.removable && plain(it) !in removablePlain }
                if (unexpected.isNotEmpty()) {
                    participant.refused += "editor deleted ${unexpected.size} characters the user never removed (a whole-block replacement?) " +
                        "after ${statistics.last}: ${unexpected.take(5)} in ${change.blockId}: ${change.delta}; field \"${participant.editor.blockField.text.toString().take(80)}\" " +
                        "active ${participant.editor.activeBlockId}; edits since the last write: $log"
                }
                val inserted = change.delta.inserts.sumOf { it.text.length }
                participant.typedBudget -= inserted
                if (participant.typedBudget < 0) {
                    participant.refused += "editor inserted $inserted characters, more than the user typed, after ${statistics.last} in ${change.blockId}: ${change.delta}; " +
                        "field \"${participant.editor.blockField.text}\"; edits since the last write: $log"
                    participant.typedBudget = 0
                }
                statistics.typingDeltasChecked++
            }
        }

        // endregion

        // region Carets (RTC R4)

        /** Live: the participant's caret or selection as character references, as the editor reports it (localCaretOf). */
        private fun reportCaret(participant: Participant) {
            val hub = participant.transport.hub ?: return
            hub.reportCaret(page, localCaret(participant.editor))
        }

        private fun localCaret(editor: PageEditorState): io.hiki.core.sync.SocketCaret? {
            val multi = editor.multiSelection
            if (multi != null) {
                fun ref(blockId: BlockId, offset: Int): io.hiki.app.presence.CharRef? {
                    val text = editor.blocks.firstOrNull { it.id == blockId }?.text ?: return null
                    return editor.caretRefOf(blockId, text, offset, preferBefore = false)
                }
                val anchor = ref(multi.anchor.blockId, multi.anchor.offset) ?: return null
                val focus = ref(multi.focus.blockId, multi.focus.offset) ?: return null
                return io.hiki.app.presence.socketCaretOf(multi.focus.blockId, anchor, focus, multi.anchor.blockId, typing = false)
            }
            val active = editor.activeBlockId ?: return null
            val text = editor.blockField.text.toString()
            val selection = editor.blockField.selection
            val anchor = editor.caretRefOf(active, text, selection.start, preferBefore = false) ?: return null
            val focus = editor.caretRefOf(active, text, selection.end, preferBefore = false) ?: return null
            return io.hiki.app.presence.socketCaretOf(active, anchor, focus, null, typing = true)
        }

        /**
         * Every remote caret [participant] holds resolves, through the editor's own mapping, to an offset inside its block
         * and never inside a surrogate pair; one whose character hasn't arrived yet resolves to nothing ([mustResolve]: at
         * the end, when everything has arrived, every one must resolve).
         */
        private fun checkRemoteCarets(participant: Participant, mustResolve: Boolean) {
            val hub = participant.transport.hub ?: return
            val editor = participant.editor
            for (caret in hub.carets.value[page].orEmpty()) {
                val ends = listOf((caret.anchorBlockId ?: caret.blockId) to caret.anchor, caret.blockId to caret.focus)
                for ((blockIdText, wire) in ends) {
                    val blockId = BlockId(blockIdText)
                    // A block deleted here, or not here yet: nothing to draw.
                    val block = editor.blocks.firstOrNull { it.id == blockId } ?: continue
                    val composing = editor.activeBlockId == blockId && editor.blockField.composition != null
                    val shown = if (editor.activeBlockId == blockId) editor.blockField.text.toString() else block.text
                    val ref = io.hiki.app.presence.CharRef.fromWire(wire) ?: fail("seed $seed: malformed caret $wire from ${caret.viewerId}")
                    val offset = editor.caretOffsetOf(blockId, shown, ref)
                    if (offset == null) {
                        if (mustResolve) {
                            val sender = participants.firstOrNull { "participant-${it.index}" == caret.viewerId }
                            fun describe(of: Participant?): String {
                                if (of == null) return "unknown"
                                val row = of.editor.blocks.firstOrNull { it.id == blockId }
                                val replica = of.editor.replicaShownForTests
                                return "active=${of.editor.activeBlockId} replicaBlock=${replica?.let { of.editor.activeBlockId }} " +
                                    "replicaSeed=${replica?.seedVersion} row=(v${row?.textVersion} reseededAt=${row?.reseededAt} " +
                                    "seed=${row?.let { io.hiki.core.operations.BlockTexts.stateOf(it)?.seedVersion }}) composing=${of.editor.blockField.composition != null}"
                            }
                            fail(
                                "seed $seed: participant ${participant.index}: ${caret.viewerId}'s caret $wire in $blockId doesn't resolve at the end; " +
                                    "receiver: ${describe(participant)}; sender: ${describe(sender)} now reports ${sender?.let { localCaret(it.editor) }}; " +
                                    "carets held: ${hub.carets.value[page].orEmpty()}; sender hub connected=${sender?.transport?.hub?.connected?.value} " +
                                    "online=${sender?.transport?.online} server sockets: ${sockets?.describe(caret.viewerId)}; receiver hub connected=${hub.connected.value}",
                            )
                        }
                        statistics.remoteCaretsPending++
                        continue
                    }
                    assertTrue(offset in 0..shown.length, "seed $seed: participant ${participant.index}: ${caret.viewerId}'s caret $wire resolves to $offset outside its block (${shown.length})")
                    if (!composing) {
                        assertTrue(!Surrogates.splitsPair(shown, offset), "seed $seed: participant ${participant.index}: ${caret.viewerId}'s caret $wire resolves inside a surrogate pair at $offset: ${shown.take(80)}")
                    }
                    statistics.remoteCaretChecks++
                }
            }
        }

        // endregion

        // region Invariants

        private fun checkRound() {
            for (participant in participants) {
                val editor = participant.editor
                assertTrue(participant.rejected.isEmpty(), "seed $seed: the server rejected operations of participant ${participant.index}: ${participant.rejected.map { "${it.reason}: ${it.detail} for ${it.operation.changes}" }}; its writes: ${participant.writeLog.toList().takeLast(12)}")
                assertTrue(participant.refused.isEmpty(), "seed $seed: participant ${participant.index}: ${participant.refused}; its writes: ${participant.writeLog.toList().takeLast(12)}")
                // Live titles (docs/rtc-r5.md §6): the title field shows its replica, nothing held back without a composition.
                if (editor.titleField.composition == null) {
                    assertTrue(!editor.titleHoldsBackForTests, "seed $seed: participant ${participant.index} holds back remote title edits without a composition")
                    editor.titleReplicaShownForTests?.let { replica ->
                        assertEquals(TitleReplica.fieldTextOf(replica.text), editor.titleField.text.toString(), "seed $seed: participant ${participant.index}'s title field differs from its replica")
                    }
                }
                assertTrue(editor.titleField.text.length <= OperationLimits.MAX_TITLE_LENGTH)
                val active = editor.activeBlockId ?: continue
                val block = editor.blocks.firstOrNull { it.id == active }
                    ?: fail("seed $seed: participant ${participant.index}'s active block $active is not on the page")
                val field = editor.blockField
                val selection = field.selection
                assertTrue(selection.min >= 0 && selection.max <= field.text.length, "seed $seed: caret $selection outside the field (${field.text.length})")
                if (field.composition != null) continue
                assertEquals(block.text, field.text.toString(), "seed $seed: participant ${participant.index}'s field differs from its block")
                assertTrue(!editor.replicaHoldsBackForTests, "seed $seed: participant ${participant.index} holds back remote edits without a composition")
                editor.replicaShownForTests?.let { replica ->
                    assertEquals(field.text.toString(), replica.text, "seed $seed: participant ${participant.index}'s field differs from its replica")
                }
                assertTrue(block.text.length <= OperationLimits.MAX_TEXT_LENGTH)
            }
            for (participant in participants) checkRemoteCarets(participant, mustResolve = false)
        }

        private suspend fun finish() {
            for (participant in participants) {
                val editor = participant.editor
                if (editor.titleFocused) blurTitle(participant)
                val composition = editor.blockField.composition
                if (composition != null) {
                    expectFieldEdit(participant, composition.min, composition.max, 1)
                    editor.blockField.imeEdit { buffer ->
                        buffer.replace(composition.min, composition.max, "終")
                        buffer.selection = FieldRange(composition.min + 1)
                        buffer.imeCommitComposition()
                    }
                    editor.syncFromField(fieldChanged = true)
                }
                participant.transport.online = true
                participant.transport.hub?.reconnectNow()
            }
            sockets?.setLive(true)
            settle()
            var quietRounds = 0
            var cycles = 0
            while (quietRounds < 2) {
                check(++cycles < 12) { "seed $seed: no quiescence after $cycles sync rounds" }
                for (participant in participants) {
                    participant.editor.flush()
                    syncOnce(participant)
                    settle()
                }
                val pending = participants.sumOf { it.store.pendingOperationCount() }
                quietRounds = if (pending == 0) quietRounds + 1 else 0
            }
            for (participant in participants) {
                syncOnce(participant)
                settle()
                participant.editor.reloadFromStore()
                settle()
            }
            checkRound()
            if (live) {
                // Everyone reports their caret on the final text; after the caret relay's interval each one resolves.
                for (participant in participants) reportCaret(participant)
                test.testScheduler.advanceTimeBy(1_500)
                test.testScheduler.runCurrent()
                settle()
                for (participant in participants) checkRemoteCarets(participant, mustResolve = true)
            }

            val (serverPages, serverBlocks) = runBlocking { server.rows() }
            println("Fuzz seed $seed: fingerprint ${serverBlocks.sortedBy { it.id.value }.joinToString("|") { it.id.value + ":" + it.text + ":" + it.textState }.hashCode()}")
            for (participant in participants) {
                val store = participant.store
                assertEquals(serverBlocks, store.loadAllBlocks().toSet(), "seed $seed: participant ${participant.index}'s blocks differ from the server's")
                assertEquals(serverPages, store.loadEveryPage().toSet(), "seed $seed: participant ${participant.index}'s pages differ from the server's")
                assertEquals(store.loadBlocks(pageId).map { it.text }, participant.editor.blocks.filterNot { participant.editor.isDraft(it.id) }.map { it.text }, "seed $seed: participant ${participant.index}'s editor differs from its store")
                // Live titles (docs/rtc-r5.md §6): everyone's title field shows the one converged title.
                val storedTitle = store.loadEveryPage().single { it.id == pageId }.title
                assertEquals(TitleReplica.fieldTextOf(storedTitle), participant.editor.titleField.text.toString(), "seed $seed: participant ${participant.index}'s title field differs from its store")
            }
            runBlocking { server.recordHistory() }
            val history: List<ConfirmedOperation> = server.history
            System.getenv("HIKI_EDITOR_FUZZ_TRACE")?.let { directory ->
                java.io.File(directory, "seed-$seed-${System.nanoTime()}.txt").writeText(
                    history.joinToString("\n") { "${it.serverSequence} ${it.operation.deviceId.value} ${it.operation.changes}" },
                )
            }
            checkServerLog(
                history, server.service.serverDeviceId, serverPages to serverBlocks, { seenWhenWritten[it.operation.operationId] }, statistics.replay,
                receivedLiveBefore = { confirmed, id ->
                    val received = sockets?.receivedAt(confirmed.operation.deviceId, id)
                    received != null && received < (committedAt[confirmed.operation.operationId] ?: Long.MAX_VALUE)
                },
                isHistory = { confirmed -> confirmed.operation.operationId in historyOperations },
                describeDevice = { deviceId, blockId ->
                    participants.firstOrNull { it.deviceId == deviceId }?.let { participant ->
                        "participant ${participant.index} live=${participant.live} platformInput=${participant.platformInput}; its writes to the block:\n" +
                            participant.writeLog.filter { blockId.value.takeLast(4) in it }.take(10).joinToString("\n")
                    }.orEmpty()
                },
                describeLive = { confirmed, id ->
                    val deleter = participants.firstOrNull { it.deviceId == confirmed.operation.deviceId }
                    "received live at ${sockets?.receivedAt(confirmed.operation.deviceId, id)}, committed at ${committedAt[confirmed.operation.operationId]}, " +
                        "deleter participant ${deleter?.index} live=${deleter?.live} feeds=${deleter?.transport?.feeds}; " +
                        "got live from ${id.replica}: ${sockets?.receivedFrom(confirmed.operation.deviceId, id.replica)?.let { list -> "${list.size} chars, clocks ${list.firstOrNull()}..${list.lastOrNull()}" }}; " +
                        "who got $id live: ${participants.map { it.index to sockets?.receivedAt(it.deviceId, id) }}"
                },
            )
        }

        // endregion
    }
}

/** Percent of a participant's actions that type into the page title (docs/rtc-r5.md §6, live titles). */
private const val TITLE_SHARE: Int = 6
