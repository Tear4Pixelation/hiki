package io.hiki.app.editor

import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.foundation.text.input.TextFieldState
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import io.hiki.core.model.Page
import io.hiki.core.operations.ApplyContext
import io.hiki.core.operations.ApplyResult
import io.hiki.core.operations.BlockTexts
import io.hiki.core.operations.isConflictCopyText
import io.hiki.core.operations.withoutConflictCopyPrefix
import io.hiki.core.operations.Change
import io.hiki.core.operations.ConfirmedOperation
import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.InMemoryStateView
import io.hiki.core.operations.Operation
import io.hiki.core.operations.applyOperation
import io.hiki.core.operations.unseenTextCopyOf
import io.hiki.core.sync.FeedLine
import io.hiki.core.sync.PushResult
import io.hiki.core.text.BlockText
import io.hiki.core.text.CharId
import io.hiki.core.text.Surrogates
import io.hiki.server.FeedRequest
import io.hiki.server.SERVER_DATABASE_FILE
import io.hiki.server.SyncService
import io.hiki.server.openSqlDriver
import io.hiki.storage.SyncTransport
import io.hiki.storage.SyncTransportException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import androidx.compose.ui.text.TextRange as FieldRange

/** The real sync server in process (SyncService on SQLite in [directory]) and its operation log as the fuzz saw it. */
internal class FuzzServer(directory: File) : AutoCloseable {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val service: SyncService = SyncService.open(openSqlDriver(directory.absolutePath, SERVER_DATABASE_FILE), scope)
        .also { it.reseedSettings = FUZZ_RESEED }

    companion object {
        /**
         * docs/rtc-r5.md §9 "Editor": resets forced while people type. A write past 600 state bytes is reset in its own
         * commit (the hard path); [io.hiki.server.SyncService.reseedIdleBlocks] with these settings resets every block that
         * has a state, open or not, idle or not (the fuzz calls it in random rounds, during typing and IME composition).
         */
        val FUZZ_RESEED = io.hiki.server.ReseedSettings(softFactor = 0, softBytes = 1, idle = kotlin.time.Duration.ZERO, hardBytes = 600)
    }

    /** Every confirmed operation, in commit order (gap-free). */
    val history = ArrayList<ConfirmedOperation>()

    suspend fun recordHistory() {
        while (true) {
            val after = history.lastOrNull()?.serverSequence ?: 0L
            val page = service.operationLog(after, 1_000)
            history += page
            if (page.size < 1_000) return
        }
    }

    /** The server's rows, read as a fresh device's whole-state feed. */
    suspend fun rows(): Pair<Set<Page>, Set<Block>> {
        val bytes = ByteArrayOutputStream()
        service.streamFeed(FeedRequest(cursor = null, deviceId = DeviceId.generate())) { chunk -> bytes.write(chunk) }
        val lines = bytes.toString(Charsets.UTF_8).lineSequence().filter { it.isNotEmpty() }
            .map { HikiJson.client.decodeFromString(FeedLine.serializer(), it) }.toList()
        return lines.mapNotNull { it.page }.toSet() to lines.mapNotNull { it.block }.toSet()
    }

    override fun close() {
        service.close()
        scope.cancel()
    }
}

/**
 * [SyncTransport] straight into [server]'s SyncService through the same encodings as HTTP (strict operation JSON in,
 * the NDJSON feed out). [online] false: every exchange fails like a dropped connection (the participant is offline).
 *
 * The server runs on its own threads; the calls block instead of suspending, so a test on virtual time never sees an
 * idle scheduler while the server works (runTest would advance virtual time then, and debounces would fire at
 * timing-dependent moments): every seed replays the same interleaving.
 */
internal class FuzzTransport(private val server: FuzzServer) : SyncTransport {
    var online = true

    /**
     * Live mode: the participant's real [io.hiki.storage.SyncSocketHub] on a [FuzzSocketServer] socket; this transport
     * then carries the live path exactly as `HttpSyncTransport` does with its socket hub. Null: HTTP only (not live).
     */
    var hub: io.hiki.storage.SyncSocketHub? = null

    /** The server sequence of the last complete feed (any cycle, the fuzz's or SyncClient's own): what it has pulled. */
    @Volatile
    var pulledThrough = 0L
        private set

    override suspend fun push(operationJsons: List<String>, expectedWorkspaceId: String?): List<PushResult> {
        if (!online) throw SyncTransportException.Network("offline (simulated)")
        val service = server.service
        if (expectedWorkspaceId != null && expectedWorkspaceId != service.workspaceId) throw SyncTransportException.WorkspaceChanged(service.workspaceId)
        val operations = operationJsons.map { HikiJson.server.decodeFromString(Operation.serializer(), it) }
        return runBlocking { service.push(operations) }
    }

    override suspend fun feed(cursor: String?, deviceId: DeviceId, expectedWorkspaceId: String?, consume: suspend (FeedLine) -> Unit) {
        if (!online) throw SyncTransportException.Network("offline (simulated)")
        val service = server.service
        if (expectedWorkspaceId != null && expectedWorkspaceId != service.workspaceId) throw SyncTransportException.WorkspaceChanged(service.workspaceId)
        val bytes = ByteArrayOutputStream()
        // Nothing commits while this blocks the test thread (every push comes from it): the feed holds exactly this.
        val sequence = runBlocking { service.latestSequence() }
        runBlocking { service.streamFeed(FeedRequest(cursor, deviceId)) { chunk -> bytes.write(chunk) } }
        for (line in bytes.toString(Charsets.UTF_8).lineSequence().filter { it.isNotEmpty() }) {
            consume(HikiJson.client.decodeFromString(FeedLine.serializer(), line))
        }
        if (sequence > pulledThrough) pulledThrough = sequence
        feeds += sequence
    }

    /** Every complete feed's sequence, in order (diagnostics). */
    val feeds: MutableList<Long> = java.util.Collections.synchronizedList(ArrayList())

    /** Live: the socket's nudges (one on every connect; the fuzz server sends no others: the fuzz runs the feed). */
    override fun notifications(): Flow<Unit> = hub?.workspaceNudges(server.service.workspaceId) ?: emptyFlow()

    override val live: kotlinx.coroutines.flow.StateFlow<Boolean> get() = hub?.live ?: super.live

    override suspend fun pushLive(operationJsons: List<String>, expectedWorkspaceId: String?): io.hiki.storage.LivePushOutcome? {
        val socketHub = hub ?: return null
        val ack = socketHub.pushOperations(expectedWorkspaceId ?: server.service.workspaceId, operationJsons) ?: return null
        return when (ack.error) {
            null -> if (ack.results.size == operationJsons.size) io.hiki.storage.LivePushOutcome.Results(ack.results) else null
            else -> io.hiki.storage.LivePushOutcome.Refused(ack.error!!)
        }
    }

    override fun liveOperations(): Flow<io.hiki.core.sync.SocketLive> = hub?.liveOperations ?: emptyFlow()
}

// region The field's input as the platform delivers it (reflection on Compose internals, as in PageEditorStateTest)

/** Replaces the field's selection by [text] as user input: through [transformation] and the field's change list. */
internal fun TextFieldState.typeAsUser(transformation: InputTransformation, text: String) {
    val selection = this.selection
    val editAsUser = TextFieldState::class.java.methods.first { it.name == "editAsUser\$org_jetbrains_compose_foundation_foundation\$default" }
    val edit = { buffer: TextFieldBuffer ->
        buffer.replace(selection.min, selection.max, text)
        buffer.selection = FieldRange(selection.min + text.length)
    }
    // Defaults (mask 0b110) for restartImeIfContentChanges and undoBehavior.
    editAsUser.invoke(null, this, transformation, false, null, edit, 6, null)
}

/**
 * [text] typed as Compose's platform input session delivers it on the web and to a desktop IME: every keystroke (a code
 * point) is one `replace(0, length, newText)` of the whole field (skiko's `onEditCommand`); an empty [text] deletes the
 * selection the same way. [afterEach] runs after every keystroke (the editor's `syncFromField`).
 */
internal fun TextFieldState.typeAsPlatformInput(transformation: InputTransformation, text: String, afterEach: () -> Unit) {
    val editAsUser = TextFieldState::class.java.methods.first { it.name == "editAsUser\$org_jetbrains_compose_foundation_foundation\$default" }
    fun replaceWhole(piece: String) {
        val current = this.text.toString()
        val selection = this.selection
        val newText = current.replaceRange(selection.min, selection.max, piece)
        val edit = { buffer: TextFieldBuffer ->
            buffer.replace(0, buffer.length, newText)
            buffer.selection = FieldRange(selection.min + piece.length)
        }
        editAsUser.invoke(null, this, transformation, false, null, edit, 6, null)
        afterEach()
    }
    if (text.isEmpty()) return replaceWhole("")
    var index = 0
    while (index < text.length) {
        val end = if (text[index].isHighSurrogate() && index + 1 < text.length) index + 2 else index + 1
        replaceWhole(text.substring(index, end))
        index = end
    }
}

/**
 * One keystroke as Compose's web input applies it when the hidden DOM input's caret is still [staleCaret]
 * ([StaleWebCaret]): `[SetSelection(staleCaret, staleEnd), CommitText(piece)]` (Backspace: an empty [piece] over
 * `[staleCaret - 1, staleCaret)`), run as one replace of the whole text.
 */
internal fun TextFieldState.typeAtStaleWebCaret(transformation: InputTransformation, piece: String, staleCaret: Int) {
    val editAsUser = TextFieldState::class.java.methods.first { it.name == "editAsUser\$org_jetbrains_compose_foundation_foundation\$default" }
    val current = this.text.toString()
    val start = if (piece.isEmpty()) staleCaret - 1 else staleCaret
    val newText = current.replaceRange(start, staleCaret, piece)
    val edit = { buffer: TextFieldBuffer ->
        buffer.replace(0, buffer.length, newText)
        buffer.selection = FieldRange(start + piece.length)
    }
    editAsUser.invoke(null, this, transformation, false, null, edit, 6, null)
}

/** A selection-only edit of Compose's web input (its `selectionchange` path): the same text written again, the caret at [at]. */
internal fun TextFieldState.selectAsWebInput(transformation: InputTransformation, at: Int) {
    val editAsUser = TextFieldState::class.java.methods.first { it.name == "editAsUser\$org_jetbrains_compose_foundation_foundation\$default" }
    val current = this.text.toString()
    val edit = { buffer: TextFieldBuffer ->
        buffer.replace(0, buffer.length, current)
        buffer.selection = FieldRange(at)
    }
    editAsUser.invoke(null, this, transformation, false, null, edit, 6, null)
}

/** An edit by the platform's input session (IME), which keeps a composition. */
internal fun TextFieldState.imeEdit(block: (TextFieldBuffer) -> Unit) {
    val method = TextFieldState::class.java.getMethod("editWithNoSideEffects\$org_jetbrains_compose_foundation_foundation", Function1::class.java)
    method.invoke(this, { buffer: TextFieldBuffer -> block(buffer) })
}

internal fun TextFieldBuffer.imeSetComposition(start: Int, end: Int) {
    TextFieldBuffer::class.java.getMethod(
        "setComposition\$org_jetbrains_compose_foundation_foundation",
        Int::class.javaPrimitiveType,
        Int::class.javaPrimitiveType,
        List::class.java,
    ).invoke(this, start, end, null)
}

internal fun TextFieldBuffer.imeCommitComposition() {
    TextFieldBuffer::class.java.getMethod("commitComposition\$org_jetbrains_compose_foundation_foundation").invoke(this)
}

// endregion

/** What the log replay counted (reported per run). */
internal class ReplayStatistics {
    var trackedCharacters = 0L
    var conflictCopies = 0

    /** Copies of text typed into a block that was already deleted (§2.5). */
    var copiesTypedIntoDeleted = 0

    /** Copies of an uninformed full-text overwrite (a stale `block.editText`, or the client rule's stale case). */
    var copiesOfOverwrites = 0

    /** Conflict-copy blocks the devices' writers made themselves (the client rule's stale case, §2.4). */
    var clientMadeCopies = 0

    /**
     * Deletes of a block holding typed text its deleter hadn't pulled (§2.5, "Deleting text you haven't seen"), and the
     * copies the server made for deletes. Every such character is accounted for: in the copy, or received live first.
     */
    var deletedWithUnseenTyping = 0
    var copiesOfUnseenDeleted = 0

    /** Unseen characters of such deletes that the deleter had received live before (covered by its vector, no copy). */
    var unseenButReceivedLive = 0L

    /** Long inserts checked against the block's other text ([checkNoDuplicatedText]). */
    var duplicateChecks = 0L

    /**
     * Text a block got twice through a merge's copy + delete (rtc.md §2.6): a failure since R5.4 (docs/rtc-r5.md §5.2:
     * merges move characters with their ids, a second merge of the same block moves nothing), so it stays 0.
     */
    var concurrentMergeDuplicates = 0

    /** Text a block got twice through undos re-typing it (two people restoring the same deleted text, §4.4): counted. */
    var undoRetypeDuplicates = 0

    /** Text repeated by a paste or typing over a cross-block selection, which stay copy + delete (not moves): counted. */
    var legacyCopyDuplicates = 0

    override fun toString(): String =
        "trackedCharacters=$trackedCharacters conflictCopies=$conflictCopies (typedIntoDeleted=$copiesTypedIntoDeleted " +
            "overwrites=$copiesOfOverwrites clientMade=$clientMadeCopies unseenDeleted=$copiesOfUnseenDeleted) " +
            "deletedWithUnseenTyping=$deletedWithUnseenTyping unseenButReceivedLive=$unseenButReceivedLive duplicateChecks=$duplicateChecks " +
            "concurrentMergeDuplicates=$concurrentMergeDuplicates undoRetypeDuplicates=$undoRetypeDuplicates legacyCopyDuplicates=$legacyCopyDuplicates"
}

/**
 * The CRDT-aware lost-text check (docs/rtc.md §8) over the server's log, as ConvergenceSimulationTest does it: the log
 * replays to the server's state; every character a delta typed arrives with its own content under a fresh id; a typed
 * character disappears only by a delta naming its id (a device names only ids it has seen) or a full-text write; text
 * typed into a block that was already deleted, and an uninformed full-text overwrite, get a conflict copy (by the
 * server right after, or by the device's writer in the same operation, §2.4).
 *
 * [seenSequenceOf]: for an operation, the last server sequence its device had pulled when it wrote it (null: unknown).
 * A block deleted while it held typed characters its deleter had not pulled (§2.5, "Deleting text you haven't seen"):
 * each such character must be outside the delete's seen vector, so in the server's copy right after, unless
 * [receivedLiveBefore] says the device got it over the live relay before it wrote the delete (then its vector may
 * cover it: it was seen). Anything else fails: text silently gone to the trash.
 */
internal suspend fun checkServerLog(
    history: List<ConfirmedOperation>,
    serverDevice: DeviceId,
    serverRows: Pair<Set<Page>, Set<Block>>,
    seenSequenceOf: (ConfirmedOperation) -> Long?,
    statistics: ReplayStatistics,
    receivedLiveBefore: (ConfirmedOperation, CharId) -> Boolean = { _, _ -> false },
    describeDevice: (DeviceId, BlockId) -> String = { _, _ -> "" },
    describeLive: (ConfirmedOperation, CharId) -> String = { _, _ -> "" },
    isHistory: (ConfirmedOperation) -> Boolean = { false },
) {
    val replay = InMemoryStateView()
    /** Per block, its last operations (for failure messages). */
    val blockTrails = HashMap<BlockId, ArrayDeque<String>>()

    /**
     * Characters a merge brought into a block (copied from the block it deleted, under new ids), or an undo or redo
     * typed again: text that can legitimately appear twice (merges are copy + delete, §2.6; two people restoring the
     * same deleted text, §4.4).
     */
    val mergeMovedIds = HashSet<CharId>()
    /** Per typed character id, the server sequence that inserted it. */
    val insertedAt = HashMap<CharId, Long>()
    history.forEachIndexed { index, confirmed ->
        assertEquals(index + 1L, confirmed.serverSequence, "the log has a gap")
        val operation = confirmed.operation
        val uninformed = ArrayList<String>()
        for (change in operation.changes) {
            if (change !is Change.BlockEditText) continue
            val before = replay.block(change.blockId) ?: continue
            val informed = change.baseTextVersion >= before.textVersion || before.textDeviceId == operation.deviceId
            if (!informed && before.text.isNotEmpty() && before.text != change.text) uninformed += before.text
        }
        val textBefore = operation.changes.mapNotNull(::textWriteTarget).toSet().associateWith { replay.block(it) }
        val deletedBefore = operation.changes.filterIsInstance<Change.BlockDelete>().associate { it.blockId to replay.block(it.blockId) }
        val applied = applyOperation(replay, operation, ApplyContext.confirmed(confirmed.serverSequence, confirmed.receivedAt))
        check(applied is ApplyResult.Applied) { "logged operation ${confirmed.serverSequence} does not replay: $applied" }
        replay.write(applied.rowWrites)
        for (blockId in textBefore.keys + deletedBefore.keys) {
            val trail = blockTrails.getOrPut(blockId) { ArrayDeque() }
            trail.addLast("${confirmed.serverSequence} ${operation.deviceId.value.takeLast(4)}: " + operation.changes.joinToString("; ") { change -> describe(change) })
            if (trail.size > 10) trail.removeFirst()
        }
        // A merge copies the deleted block's text as its author saw it (its seen ranges), so compare with that too.
        val mergedTexts = deletedBefore.values.mapNotNull { it?.text } + operation.changes.filterIsInstance<Change.BlockDelete>().mapNotNull { change ->
            val seenRanges = change.seen ?: return@mapNotNull null
            val state = deletedBefore[change.blockId]?.let(BlockTexts::stateOf) ?: return@mapNotNull null
            val ids = state.visibleIds()
            val text = state.text
            buildString { for (i in ids.indices) if (seenRanges.any { it.replica == ids[i].replica && it.covers(ids[i].clock) }) append(text[i]) }
        }
        val fromHistory = isHistory(confirmed)
        val movesText = fromHistory || deletedBefore.isNotEmpty()
        val typedIntoDeleted = typedCharacters(operation, textBefore, replay, confirmed.serverSequence, insertedAt, statistics, blockTrails, mergedTexts, mergeMovedIds, movesText, fromHistory) { blockId ->
            describeDevice(operation.deviceId, blockId)
        }
        if (fromHistory) {
            for (insert in operation.changes.filterIsInstance<Change.BlockTextDelta>().flatMap { it.delta.inserts }) {
                for (offset in insert.text.indices) mergeMovedIds += CharId(insert.id.replica, insert.id.clock + offset)
            }
        }
        // An operation that deletes a block and inserts text (Backspace-merge, a delete across blocks) moves that text.
        if (deletedBefore.isNotEmpty()) {
            for (insert in operation.changes.filterIsInstance<Change.BlockTextDelta>().flatMap { it.delta.inserts }) {
                for (offset in insert.text.indices) mergeMovedIds += CharId(insert.id.replica, insert.id.clock + offset)
            }
        }
        val mustBeCopied = (uninformed + typedIntoDeleted).toMutableSet()
        statistics.copiesTypedIntoDeleted += typedIntoDeleted.count { it.isNotBlank() }
        statistics.copiesOfOverwrites += uninformed.size
        if (operation.deviceId != serverDevice) {
            statistics.clientMadeCopies += operation.changes.count { it is Change.BlockCreate && isConflictCopyText(it.text) }
        }

        // A deleted block's typed text that its deleter had not seen: copied, or received live before (see above).
        val seen = seenSequenceOf(confirmed)
        val own = setOf(operation.deviceId, BlockTexts.diffReplicaOf(operation.deviceId))
        for ((blockId, before) in deletedBefore) {
            if (before == null || before.deleted) continue
            val after = replay.block(blockId)?.takeIf { it.deleted } ?: continue
            val change = operation.changes.filterIsInstance<Change.BlockDelete>().first { it.blockId == blockId }
            unseenTextCopyOf(after, change, operation.deviceId)?.let { copy ->
                mustBeCopied += copy.text
                statistics.copiesOfUnseenDeleted++
            }
            if (seen == null) continue
            val state = BlockTexts.stateOf(after) ?: continue
            val unseen = state.visibleIds().filter { id -> isTyped(id) && id.replica !in own && (insertedAt[id] ?: 0L) > seen }
            if (unseen.isEmpty()) continue
            statistics.deletedWithUnseenTyping++
            val vector = assertNotNull(change.seen, "text lost at ${confirmed.serverSequence}: delete of $blockId carries no seen ranges")
            for (id in unseen) {
                val covered = vector.any { it.replica == id.replica && it.covers(id.clock) }
                if (!covered) continue
                assertTrue(
                    receivedLiveBefore(confirmed, id),
                    "text lost at ${confirmed.serverSequence}: delete of $blockId by ${operation.deviceId} covers $id (seen ${change.seen}), " +
                        "typed at ${insertedAt[id]} after its device's last feed ($seen) and not received live before (${describeLive(confirmed, id)}); " +
                        "its operations:\n${blockTrails[blockId].orEmpty().joinToString("\n")}",
                )
                statistics.unseenButReceivedLive++
            }
        }

        mustBeCopied.removeAll { it.isBlank() }
        if (mustBeCopied.isEmpty()) return@forEachIndexed
        val sameOperation = operation.changes.filterIsInstance<Change.BlockCreate>().map { withoutConflictCopyPrefix(it.text) ?: it.text }
        val next = history.getOrNull(index + 1)?.operation?.takeIf { it.deviceId == serverDevice }
        val nextCopies = next?.changes.orEmpty().filterIsInstance<Change.BlockCreate>().map { withoutConflictCopyPrefix(it.text) ?: it.text }
        val copied = (sameOperation + nextCopies).toSet()
        assertTrue(copied.containsAll(mustBeCopied), "texts lost at ${confirmed.serverSequence}: ${mustBeCopied - copied}")
        statistics.conflictCopies += mustBeCopied.size
    }
    assertEquals(serverRows.second, replay.allBlocks.toSet(), "the log does not replay to the server's blocks")
    for (block in replay.allBlocks) {
        assertEquals(0, Surrogates.unpairedCount(block.text), "block ${block.id} holds a lone surrogate: ${block.text}")
    }
}

private fun textWriteTarget(change: Change): BlockId? = when (change) {
    is Change.BlockTextDelta -> change.blockId
    is Change.BlockEditText -> change.blockId
    is Change.DatabaseSet -> change.blockId
    else -> null
}

/** One change, short, for failure messages. */
internal fun describe(change: Change): String = when (change) {
    is Change.BlockTextDelta -> "delta ${change.blockId.value.takeLast(4)} +${change.delta.inserts.map { "${it.id}<${it.originLeft}|${it.originRight}>\"${it.text}\"" }} -${change.delta.deletes.map { "${it.replica}@${it.clock}x${it.length}" }}"
    is Change.BlockEditText -> "editText ${change.blockId.value.takeLast(4)} \"${change.text}\" base ${change.baseTextVersion}"
    is Change.BlockCreate -> "create ${change.blockId.value.takeLast(4)} \"${change.text.take(60)}\""
    is Change.BlockDelete -> "delete ${change.blockId.value.takeLast(4)} seen=${change.seen}"
    else -> change.kind
}

/** Shortest copy of existing text an insert may repeat before it counts as a duplicated block ([checkNoDuplicatedText]). */
private const val DUPLICATE_MIN_LENGTH = 24

/**
 * No insert repeats text the block still shows (the whole-block replacement bug: concurrent full-text replacements
 * each re-insert the old text, and the block ends up holding it twice). An insert of at least [DUPLICATE_MIN_LENGTH]
 * characters fails when most of it (80 %) is one stretch of the block's other visible text after the operation. Every
 * paste of the fuzz carries its own number and typed pieces are short and random, so a legitimate match that long
 * doesn't happen (merges of one block by two people at once are counted apart, see below).
 */
private fun checkNoDuplicatedText(
    inserts: List<io.hiki.core.text.TextInsert>,
    afterState: BlockText,
    insertedHere: Set<CharId>,
    blockId: BlockId,
    sequence: Long,
    statistics: ReplayStatistics,
    mergedTexts: List<String>,
    mergeMovedIds: Set<CharId>,
    movesText: Boolean,
    fromHistory: Boolean,
    trail: () -> String,
) {
    val long = inserts.filter { it.text.length >= DUPLICATE_MIN_LENGTH }
    if (long.isEmpty()) return
    val ids = afterState.visibleIds()
    val visible = afterState.text
    val otherIds = ids.filter { it !in insertedHere }
    val others = buildString { for (i in ids.indices) if (ids[i] !in insertedHere) append(visible[i]) }
    for (insert in long) {
        val (common, endInOthers) = longestCommonSubstring(insert.text, others)
        statistics.duplicateChecks++
        val duplicated = common >= DUPLICATE_MIN_LENGTH && common * 5 >= insert.text.length * 4
        // An undo re-typing text that someone else restored too (§4.4): counted, not failed. Before R5.4 merges were copy +
        // delete (docs/rtc.md §2.6) and a merge of one block by two people at once appended it twice; since R5.4 merges
        // move characters by id (docs/rtc-r5.md §5.2), so a merge's copy that repeats text is a failure.
        val fromMerge = mergedTexts.any { merged -> longestCommonSubstring(insert.text, merged).first * 5 >= insert.text.length * 4 }
        val matchMoved = duplicated && otherIds.subList(endInOthers - common, endInOthers).count { it in mergeMovedIds } * 2 >= common
        if (duplicated && fromHistory) {
            statistics.undoRetypeDuplicates++
            continue
        }
        // Paste and typing over a cross-block selection stay copy + delete (rtc-r5.md §11, question 8): counted.
        if (duplicated && movesText && !fromMerge && !matchMoved) {
            statistics.legacyCopyDuplicates++
            continue
        }
        if (duplicated && (fromMerge || matchMoved)) {
            statistics.concurrentMergeDuplicates++
            fail(
                "block $blockId at $sequence: a merge copied text the block shows already (concurrentMergeDuplicates): " +
                    "\"${insert.text.take(80)}\"; merged texts $mergedTexts; its operations:\n${trail()}",
            )
        }
        assertTrue(
            common < DUPLICATE_MIN_LENGTH || common * 5 < insert.text.length * 4,
            "block $blockId at $sequence: insert ${insert.id} repeats $common characters the block still shows " +
                "(a duplicated block): \"${insert.text.take(80)}\" in \"${others.take(120)}\"; merged texts $mergedTexts; its operations:\n${trail()}",
        )
    }
}

/** The longest common substring's length, and where it ends in [second] (exclusive). */
private fun longestCommonSubstring(first: String, second: String): Pair<Int, Int> {
    if (first.isEmpty() || second.isEmpty()) return 0 to 0
    var previous = IntArray(second.length + 1)
    var current = IntArray(second.length + 1)
    var best = 0
    var bestEnd = 0
    for (i in 1..first.length) {
        for (j in 1..second.length) {
            current[j] = if (first[i - 1] == second[j - 1]) previous[j - 1] + 1 else 0
            if (current[j] > best) {
                best = current[j]
                bestEnd = j
            }
        }
        val swap = previous
        previous = current
        current = swap
        current.fill(0)
    }
    return best to bestEnd
}

/** Characters typed by a delta (a device's own replica), not the seed's or a diff write's. */
private fun isTyped(id: CharId): Boolean = !io.hiki.core.text.TextMoves.isBlockLocal(io.hiki.core.text.TextMoves.unqualifiedName(id.replica))

/** The blocks a `block.split` or `block.merge` of [operation] moves characters between (docs/rtc-r5.md §5). */
private fun movedBlocksOf(operation: Operation): Set<BlockId> = operation.changes.flatMapTo(LinkedHashSet()) { change ->
    when (change) {
        is Change.BlockSplit -> listOf(change.blockId, change.newBlockId)
        is Change.BlockMerge -> listOf(change.blockId, change.into)
        else -> emptyList()
    }
}

/** See [checkServerLog]; returns the text typed into blocks that were already deleted (must be copied). */
private suspend fun typedCharacters(
    operation: Operation,
    textBefore: Map<BlockId, Block?>,
    replay: InMemoryStateView,
    sequence: Long,
    insertedAt: MutableMap<CharId, Long>,
    statistics: ReplayStatistics,
    blockTrails: Map<BlockId, ArrayDeque<String>> = emptyMap(),
    mergedTexts: List<String> = emptyList(),
    mergeMovedIds: Set<CharId> = emptySet(),
    movesText: Boolean = false,
    fromHistory: Boolean = false,
    describeAuthor: (BlockId) -> String = { "" },
): List<String> {
    val typedIntoDeleted = ArrayList<String>()
    // R5.4: characters a split or merge moved are visible in the block they went to (device ids keep their names).
    val movedTo = movedBlocksOf(operation).flatMap { replay.block(it)?.let(BlockTexts::stateOf)?.visibleIds().orEmpty() }.toHashSet()
    for ((blockId, before) in textBefore) {
        before ?: continue
        val after = replay.block(blockId) ?: continue
        val beforeState = assertNotNull(BlockTexts.stateOf(before), "block $blockId has an unreadable state before $sequence")
        val afterState = assertNotNull(BlockTexts.stateOf(after), "block $blockId has an unreadable state after $sequence")
        val deltas = operation.changes.filterIsInstance<Change.BlockTextDelta>().filter { it.blockId == blockId }
        val deletedByDelta = deltas.flatMap { it.delta.deletes }
        val fullTextWrite = operation.changes.any { it !is Change.BlockTextDelta && textWriteTarget(it) == blockId }
        val remaining = afterState.visibleIds().toHashSet()
        for (id in beforeState.visibleIds()) {
            if (!isTyped(id) || id in remaining || id in movedTo) continue
            val named = deletedByDelta.any { it.replica == id.replica && id.clock >= it.clock && id.clock - it.clock < it.length }
            assertTrue(named || fullTextWrite, "typed character $id of block $blockId lost at $sequence without being deleted")
        }
        val typed = StringBuilder()
        val insertedHere = HashSet<CharId>()
        for (insert in deltas.flatMap { it.delta.inserts }) {
            val arrived = afterState.visibleText(insert.id, insert.text.length)
            typed.append(arrived)
            for (offset in insert.text.indices) {
                val id = CharId(insert.id.replica, insert.id.clock + offset)
                assertTrue(!beforeState.contains(id) && insertedHere.add(id), "insert ${insert.id} at $sequence reuses id $id: its text would be skipped")
                insertedAt[id] = sequence
            }
            statistics.trackedCharacters += insert.text.length
            if (arrived.length == insert.text.length) assertEquals(insert.text, arrived, "insert ${insert.id} at $sequence arrived changed")
        }
        checkNoDuplicatedText(deltas.flatMap { it.delta.inserts }, afterState, insertedHere, blockId, sequence, statistics, mergedTexts, mergeMovedIds, movesText, fromHistory) {
            blockTrails[blockId].orEmpty().joinToString("\n") + "\nits author: " + describeAuthor(blockId)
        }
        if (before.deleted && typed.isNotBlank()) typedIntoDeleted += typed.toString()
    }
    return typedIntoDeleted
}
