package io.hiki.core.operations

import io.hiki.core.editing.Caret
import io.hiki.core.model.BlockId
import io.hiki.core.model.OperationId
import io.hiki.core.model.PageId

/** Which undo stack a change belongs to (docs/operations.md §4). Focus picks the scope. */
sealed interface UndoScope {
    /** Block changes of one page plus a rename from the page header. */
    data class OnPage(val pageId: PageId) : UndoScope

    /** The sidebar tree. */
    data object Workspace : UndoScope
}

/** How a recorded operation joins the undo history. */
sealed interface UndoGrouping {
    /**
     * Typing in [blockId] whose last keystroke was at [atMillis] (any monotonic clock). Joins the previous group if
     * that is typing in the same block, the group was not broken, and this edit's first keystroke ([sinceMillis])
     * came less than [UndoManager.typingGroupWindowMillis] after the previous group's last one. A debounced text
     * edit (docs/operations.md §3) covers many keystrokes, so it passes both ends; one keystroke passes only [atMillis].
     */
    data class Typing(val blockId: BlockId, val atMillis: Long, val sinceMillis: Long = atMillis) : UndoGrouping

    /**
     * Typing in the title of [pageId] in the page header (a debounced `page.rename`, recorded in the page's scope):
     * grouped exactly like [Typing], with the title as the "block".
     */
    data class TitleTyping(val pageId: PageId, val atMillis: Long, val sinceMillis: Long = atMillis) : UndoGrouping

    /**
     * A debounced save of a field edited by typing that isn't block text (docs/databases.md D10, proposed 35): a
     * computed property's formula while it checks (`"formula:<propertyId>"`), and any later field of that kind. [key]
     * names the field; saves with the same key join like [Typing]: within [UndoManager.typingGroupWindowMillis] of the
     * previous save's last keystroke, while the group was not broken. With [untilBroken], the window doesn't apply: the
     * saves join for as long as the group stays open, so one focus session of the field is one undo step
     * (ui-types.md "Saving while valid"); the caller ends it with [UndoManager.breakTypingGroup] when the field loses
     * focus. Any other recorded change in the scope also ends it.
     */
    data class Editing(val key: String, val atMillis: Long, val sinceMillis: Long = atMillis, val untilBroken: Boolean = false) : UndoGrouping

    /** Its own group: split, merge, paste, `/page`, drag-moves, sidebar actions. */
    data object Separate : UndoGrouping

    /** Joins the previous group unconditionally: the later operations of a chunked paste or flatten. */
    data object ContinuePrevious : UndoGrouping
}

/** A locally submitted operation and its inverse (from [ApplyResult.Applied.inverse]). */
data class SubmittedOperation(
    val operationId: OperationId,
    val inverse: List<UndoChange>,
    /** Characters the operation's text undo changes typed again under new ids ([TextUndo.resolve]); empty for other edits. */
    val textReplacements: List<TextReplacement> = emptyList(),
)

/** One undo change and the operation it undoes, so a server rejection can prune it. */
data class UndoEntry(val sourceOperationId: OperationId, val undoChange: UndoChange)

/** A group of undo changes, stored in the order they must run (newest first). */
data class UndoGroup(
    /** Unique per [UndoManager]; lets a forced undo check it still targets the group the user was asked about. */
    val groupId: Long,
    val entries: List<UndoEntry>,
    val caretBefore: Caret?,
    val caretAfter: Caret?,
    /**
     * What the step did, for "Undone: Edit grade" / "Redone: …" (ui-databases.md "Undo and redo"; D10, proposed): the
     * label of the change that opened the group, kept by its mirror. Null if the caller gave none.
     */
    val label: String? = null,
    /** What the open typing group types into: a [BlockId], a [PageId] for its title, or an edited field (D10). */
    internal val typingTarget: Any? = null,
    internal val lastTypingMillis: Long = 0,
    internal val open: Boolean = false,
) {
    val sourceOperationIds: Set<OperationId> get() = entries.mapTo(LinkedHashSet()) { it.sourceOperationId }
}

enum class UndoDirection { Undo, Redo }

/**
 * An undo (or redo) that would overwrite changes made elsewhere since the edit (§4). Nothing was applied and the
 * group is still on its stack. The UI asks "Changed on another device since your edit. Undo anyway?": **Undo anyway**
 * calls [UndoManager.force] with this value, **Cancel** simply does nothing.
 */
data class UndoConflict(
    val scope: UndoScope,
    val direction: UndoDirection,
    val groupId: Long,
    val conflicts: List<ConflictedEntity>,
)

sealed interface UndoOutcome {
    /**
     * The undo (or redo) was submitted as [operationIds] (one, or several for very large groups; none if every change
     * was already in place). [droppedChanges] counts changes a forced run had to leave out because they can no longer
     * be applied.
     */
    data class Done(val operationIds: List<OperationId>, val caret: Caret?, val droppedChanges: Int, val label: String? = null) : UndoOutcome

    /** Preconditions failed; see [UndoConflict]. Nothing changed. */
    data class Conflict(val conflict: UndoConflict) : UndoOutcome

    /** The stack was empty. */
    data object NothingToUndo : UndoOutcome

    /** A forced run found nothing that can still be applied; the group was dropped. */
    data object NothingApplicable : UndoOutcome

    /** [UndoManager.force] was called for a group that is no longer on top of its stack; nothing changed. */
    data object Stale : UndoOutcome

    /** The store rejected the undo operation (a bug, §5.2); the group stays on its stack. */
    data object SubmitFailed : UndoOutcome
}

/**
 * Emits [changes] as one local operation (through the outbox like any other) and returns it with its inverse, or
 * null if the store rejected it. It must not call [UndoManager.recordLocal]: the manager records undo operations itself.
 */
typealias UndoSubmitter = suspend (changes: List<Change>) -> SubmittedOperation?

/**
 * Runs an undo's planning and its submission as one unit: [inTransaction] gives [body] a view of the current state and
 * a submitter, and no other write may happen between them (storage runs both in one transaction on its writer). Without
 * it, a sync rebase landing between planning and submitting could make the planned changes stale.
 *
 * [body] must only read the view and submit; it may run on another thread than the caller.
 */
interface UndoTransactionRunner {
    suspend fun <Result> inTransaction(body: suspend (view: TreeReader, submit: UndoSubmitter) -> Result): Result
}

/** A page, block, type, property or saved view id in a change's JSON ([UndoManager.dropGroupsMentioning]). */
private val UUID_PATTERN = Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")

/**
 * Undo and redo with inverse operations (docs/operations.md §4), one undo and one redo stack per [UndoScope], in memory
 * only, at most [maxGroupsPerStack] groups each. Not thread-safe; use it from the UI thread.
 *
 * Callers flush the pending text edit before [undo] or [redo] and pass a view that includes all local writes.
 * If every precondition of the group holds, the group runs as one normal operation and its inverse (computed against
 * the state at that moment) becomes the mirror group: undo pushes onto the redo stack and vice versa. If any
 * precondition fails, nothing runs and an [UndoConflict] is returned; [force] then runs the group regardless, and the
 * values it overwrote are captured in the mirror group, so the forced undo can itself be reverted.
 */
class UndoManager(
    val maxGroupsPerStack: Int = 500,
    val typingGroupWindowMillis: Long = 1000,
) {
    private val undoStacks = HashMap<UndoScope, ArrayDeque<UndoGroup>>()
    private val redoStacks = HashMap<UndoScope, ArrayDeque<UndoGroup>>()
    private var nextGroupId = 1L

    fun canUndo(scope: UndoScope): Boolean = undoStacks[scope]?.isNotEmpty() == true
    fun canRedo(scope: UndoScope): Boolean = redoStacks[scope]?.isNotEmpty() == true

    /** The groups of a stack, oldest first (for tests and debugging). */
    fun undoGroups(scope: UndoScope): List<UndoGroup> = undoStacks[scope]?.toList().orEmpty()
    fun redoGroups(scope: UndoScope): List<UndoGroup> = redoStacks[scope]?.toList().orEmpty()

    /**
     * Records a new local operation in [scope]. Clears the scope's redo stack (redo invalidation). [label] names the
     * step for the undo snackbars; a group joined by later operations keeps its first label.
     */
    fun recordLocal(
        scope: UndoScope,
        submitted: SubmittedOperation,
        grouping: UndoGrouping,
        caretBefore: Caret? = null,
        caretAfter: Caret? = null,
        label: String? = null,
    ) {
        redoStacks.remove(scope)
        val newEntries = submitted.inverse.map { UndoEntry(submitted.operationId, it) }
        val stack = undoStacks.getOrPut(scope) { ArrayDeque() }
        val top = stack.lastOrNull()
        val typing = TypingKeystrokes.of(grouping)
        val joined = when {
            typing != null ->
                if (top != null && top.open && top.typingTarget == typing.target &&
                    (typing.untilBroken || typing.sinceMillis - top.lastTypingMillis < typingGroupWindowMillis)
                ) {
                    top.copy(entries = newEntries + top.entries, caretAfter = caretAfter, lastTypingMillis = typing.atMillis, label = top.label ?: label)
                } else {
                    null
                }
            grouping == UndoGrouping.ContinuePrevious -> top?.copy(entries = newEntries + top.entries, caretAfter = caretAfter, label = top.label ?: label)
            else -> null
        }
        if (joined != null) {
            stack[stack.lastIndex] = joined
            return
        }
        if (newEntries.isEmpty()) {
            // A change without effect has nothing to undo, but it still ends a typing group.
            breakTypingGroup(scope)
            return
        }
        val group = UndoGroup(
            groupId = nextGroupId++,
            entries = newEntries,
            caretBefore = caretBefore,
            caretAfter = caretAfter,
            label = label,
            typingTarget = typing?.target,
            lastTypingMillis = typing?.atMillis ?: 0,
            open = typing != null,
        )
        push(stack, group)
    }

    /** The caret moved elsewhere: the next typing starts a new group. */
    fun breakTypingGroup(scope: UndoScope) {
        val stack = undoStacks[scope] ?: return
        val top = stack.lastOrNull() ?: return
        if (top.open) stack[stack.lastIndex] = top.copy(open = false)
    }

    /** Undoes the newest group of [scope], unless a precondition fails ([UndoOutcome.Conflict]). */
    suspend fun undo(scope: UndoScope, view: TreeReader, submit: UndoSubmitter): UndoOutcome =
        run(scope, UndoDirection.Undo, view, submit, forcedGroupId = null)

    /** Redoes the newest undone group of [scope]; the mirror image of [undo]. Does not clear the redo stack. */
    suspend fun redo(scope: UndoScope, view: TreeReader, submit: UndoSubmitter): UndoOutcome =
        run(scope, UndoDirection.Redo, view, submit, forcedGroupId = null)

    /**
     * "Undo anyway" (or "Redo anyway"): runs the group [conflict] was about, ignoring preconditions. Returns
     * [UndoOutcome.Stale] if that group is no longer on top of its stack (something else happened meanwhile).
     */
    suspend fun force(conflict: UndoConflict, view: TreeReader, submit: UndoSubmitter): UndoOutcome =
        run(conflict.scope, conflict.direction, view, submit, forcedGroupId = conflict.groupId)

    /** [undo] with planning and submission in one transaction of [runner] (no write can slip in between). */
    suspend fun undo(scope: UndoScope, runner: UndoTransactionRunner): UndoOutcome =
        runAtomically(scope, UndoDirection.Undo, runner, forcedGroupId = null)

    /** [redo] with planning and submission in one transaction of [runner]. */
    suspend fun redo(scope: UndoScope, runner: UndoTransactionRunner): UndoOutcome =
        runAtomically(scope, UndoDirection.Redo, runner, forcedGroupId = null)

    /** [force] with planning and submission in one transaction of [runner]. */
    suspend fun force(conflict: UndoConflict, runner: UndoTransactionRunner): UndoOutcome =
        runAtomically(conflict.scope, conflict.direction, runner, forcedGroupId = conflict.groupId)

    /**
     * The device lost access to rows (docs/accounts.md A21 purge, G29, M8.3): every undo and redo group whose changes name
     * one of [ids] (pages, blocks, types, properties, saved views) is dropped, so no before-image of a scope the user may
     * no longer see stays in memory and no undo can be attempted on it ("Can't undo: you no longer have access").
     * Returns how many groups were dropped.
     *
     * Example (the session, on every rebase): `if (event.removedIds.isNotEmpty()) undoManager.dropGroupsMentioning(event.removedIds)`.
     */
    fun dropGroupsMentioning(ids: Set<String>): Int {
        if (ids.isEmpty()) return 0
        var dropped = 0
        for (stacks in listOf(undoStacks, redoStacks)) {
            for (stack in stacks.values) {
                val before = stack.size
                stack.removeAll { group -> group.entries.any { entry -> mentionsAny(entry.undoChange.change, ids) } }
                dropped += before - stack.size
            }
        }
        return dropped
    }

    private fun mentionsAny(change: Change, ids: Set<String>): Boolean {
        val json = HikiJson.client.encodeToString(ChangeSerializer, change)
        return UUID_PATTERN.findAll(json).any { it.value in ids }
    }

    /** The server rejected [operationId]: its undo changes are removed from every group, empty groups dropped. */
    fun onOperationRejected(operationId: OperationId) {
        for (stacks in listOf(undoStacks, redoStacks)) {
            for (stack in stacks.values) {
                val pruned = stack.mapNotNull { group ->
                    val remaining = group.entries.filter { it.sourceOperationId != operationId }
                    if (remaining.isEmpty()) null else group.copy(entries = remaining)
                }
                stack.clear()
                stack.addAll(pruned)
            }
        }
    }

    private suspend fun run(
        scope: UndoScope,
        direction: UndoDirection,
        view: TreeReader,
        submit: UndoSubmitter,
        forcedGroupId: Long?,
    ): UndoOutcome = execute(scope, direction, forcedGroupId) { attempt -> attempt(view, submit) }

    private suspend fun runAtomically(
        scope: UndoScope,
        direction: UndoDirection,
        runner: UndoTransactionRunner,
        forcedGroupId: Long?,
    ): UndoOutcome = execute(scope, direction, forcedGroupId) { attempt -> runner.inTransaction(attempt) }

    /**
     * Picks the group on the caller's side, lets [executeAttempt] plan and submit it (possibly elsewhere, in one
     * transaction), then updates the stacks on the caller's side again. Stacks are only touched here, never inside the
     * attempt, so this class stays single-threaded.
     */
    private suspend fun execute(
        scope: UndoScope,
        direction: UndoDirection,
        forcedGroupId: Long?,
        executeAttempt: suspend (attempt: suspend (TreeReader, UndoSubmitter) -> UndoAttempt) -> UndoAttempt,
    ): UndoOutcome {
        val (sourceStacks, mirrorStacks) = when (direction) {
            UndoDirection.Undo -> undoStacks to redoStacks
            UndoDirection.Redo -> redoStacks to undoStacks
        }
        val stack = sourceStacks[scope]
        val group = stack?.lastOrNull() ?: return if (forcedGroupId == null) UndoOutcome.NothingToUndo else UndoOutcome.Stale
        if (forcedGroupId != null && group.groupId != forcedGroupId) return UndoOutcome.Stale

        val force = forcedGroupId != null
        val attempt = executeAttempt { view, submit -> attemptUndo(group.entries, view, submit, force) }
        return when (attempt) {
            is UndoAttempt.Conflicted -> UndoOutcome.Conflict(UndoConflict(scope, direction, group.groupId, attempt.conflicts))
            UndoAttempt.NothingApplicable -> {
                stack.removeAll { it.groupId == group.groupId }
                UndoOutcome.NothingApplicable
            }
            // Nothing was written: keep the group so the user can try again.
            UndoAttempt.SubmitFailed -> UndoOutcome.SubmitFailed
            is UndoAttempt.Submitted -> {
                // By id: a local change may have been recorded on top while the attempt ran elsewhere.
                stack.removeAll { it.groupId == group.groupId }
                followTextReplacements(attempt.textReplacements)
                if (attempt.mirrorEntries.isNotEmpty()) {
                    val mirror = UndoGroup(
                        groupId = nextGroupId++,
                        entries = attempt.mirrorEntries,
                        caretBefore = group.caretAfter,
                        caretAfter = group.caretBefore,
                        label = group.label,
                    )
                    push(mirrorStacks.getOrPut(scope) { ArrayDeque() }, mirror)
                }
                UndoOutcome.Done(attempt.operationIds, group.caretBefore, attempt.droppedChanges, group.label)
            }
        }
    }

    /**
     * The undo typed deleted text again under new ids ([TextReplacement]): every undo and redo step that deletes the old
     * characters deletes the new ones instead, so undoing the typing that inserted them removes them (docs/rtc.md §4.4).
     */
    private fun followTextReplacements(replacements: List<TextReplacement>) {
        if (replacements.isEmpty()) return
        for (stacks in listOf(undoStacks, redoStacks)) {
            for (stack in stacks.values) {
                for (index in stack.indices) {
                    val group = stack[index]
                    val entries = group.entries.map { entry ->
                        val translated = TextUndo.translated(entry.undoChange.change, replacements)
                        if (translated === entry.undoChange.change) entry else entry.copy(undoChange = entry.undoChange.copy(change = translated))
                    }
                    if (entries != group.entries) stack[index] = group.copy(entries = entries)
                }
            }
        }
    }

    private fun push(stack: ArrayDeque<UndoGroup>, group: UndoGroup) {
        stack.addLast(group)
        while (stack.size > maxGroupsPerStack) stack.removeFirst()
    }
}

/**
 * The keystroke times of a typing grouping and what it types into (a block, a page's title, or an [EditedField]);
 * [untilBroken]: joins regardless of time ([UndoGrouping.Editing.untilBroken]).
 */
private class TypingKeystrokes(val target: Any, val atMillis: Long, val sinceMillis: Long, val untilBroken: Boolean = false) {
    companion object {
        fun of(grouping: UndoGrouping): TypingKeystrokes? = when (grouping) {
            is UndoGrouping.Typing -> TypingKeystrokes(grouping.blockId, grouping.atMillis, grouping.sinceMillis)
            is UndoGrouping.TitleTyping -> TypingKeystrokes(grouping.pageId, grouping.atMillis, grouping.sinceMillis)
            is UndoGrouping.Editing -> TypingKeystrokes(EditedField(grouping.key), grouping.atMillis, grouping.sinceMillis, grouping.untilBroken)
            UndoGrouping.Separate, UndoGrouping.ContinuePrevious -> null
        }
    }
}

/** The target of an [UndoGrouping.Editing] group: its key, never equal to a block or page id. */
private data class EditedField(val key: String)

/** What planning and submitting one undo group did; no [UndoManager] state involved. */
private sealed interface UndoAttempt {
    data class Conflicted(val conflicts: List<ConflictedEntity>) : UndoAttempt
    data object NothingApplicable : UndoAttempt
    data object SubmitFailed : UndoAttempt
    data class Submitted(
        val operationIds: List<OperationId>,
        val mirrorEntries: List<UndoEntry>,
        val droppedChanges: Int,
        val textReplacements: List<TextReplacement> = emptyList(),
    ) : UndoAttempt
}

private suspend fun attemptUndo(entries: List<UndoEntry>, view: TreeReader, submit: UndoSubmitter, force: Boolean): UndoAttempt {
    val ready = when (val plan = planUndo(entries.map { it.undoChange }, view, force)) {
        is UndoPlan.Conflicted -> return UndoAttempt.Conflicted(plan.conflicts)
        UndoPlan.NothingApplicable -> return UndoAttempt.NothingApplicable
        is UndoPlan.Ready -> plan
    }
    val operationIds = ArrayList<OperationId>()
    var mirrorEntries = emptyList<UndoEntry>()
    val textReplacements = ArrayList<TextReplacement>()
    for (chunk in ready.changes.chunked(OperationLimits.MAX_CHANGES_PER_OPERATION)) {
        // Characters an earlier chunk typed again are named by their new ids (the writer resolves each chunk alone).
        val submitted = submit(chunk.map { TextUndo.translated(it, textReplacements) }) ?: break
        operationIds.add(submitted.operationId)
        textReplacements += submitted.textReplacements
        mirrorEntries = submitted.inverse.map { UndoEntry(submitted.operationId, it) } + mirrorEntries
    }
    if (ready.changes.isNotEmpty() && operationIds.isEmpty()) return UndoAttempt.SubmitFailed
    // Changes whose effect was already there wrote nothing, but redo must still bring our value back. They keep the
    // source operation of the edit they undid: if the server rejects that edit, there is nothing to bring back either.
    // They run last on redo (an approximation of their place in the group; they never touch the same aspect as a
    // written change).
    val alreadyInPlaceMirrors = ready.alreadyInPlace.asReversed().mapNotNull { index ->
        val entry = entries[index]
        alreadyInPlaceMirror(entry.undoChange)?.let { mirror -> UndoEntry(entry.sourceOperationId, mirror) }
    }
    return UndoAttempt.Submitted(operationIds, mirrorEntries + alreadyInPlaceMirrors, ready.droppedChanges, textReplacements)
}
