package io.hiki.core.operations

import io.hiki.core.markdown.BlockKind
import io.hiki.core.markdown.BlockSyntax
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import io.hiki.core.ordering.FractionalIndex

/**
 * Prefix of an unnamed conflict copy's text (docs/operations.md §6.5): every copy made before 2026-11-28, and copies
 * made where no name is known (local mode, a local-only workspace). Named copies use [conflictCopyPrefix]; anything
 * that recognises copies uses [isConflictCopyText], which accepts both forms.
 */
const val CONFLICT_COPY_PREFIX: String = "⚠ Conflict copy: "

/** How a named copy starts: `⚠ Conflict copy from Anna: …`, Anna the author of the copied text (2026-11-28). */
const val CONFLICT_COPY_NAMED_START: String = "⚠ Conflict copy from "

/** At most this many characters of an author's name go into a label. */
const val CONFLICT_COPY_MAX_NAME_LENGTH: Int = 60

/**
 * The prefix of a copy of text [author] wrote: `⚠ Conflict copy from Anna: `, or [CONFLICT_COPY_PREFIX] when
 * [author] is null or blank. The text is stored once for everyone, so it holds the author's display name, never
 * per-viewer wording. The name is put on one line (line breaks and other whitespace runs become one space) and
 * shortened to [CONFLICT_COPY_MAX_NAME_LENGTH] characters.
 */
fun conflictCopyPrefix(author: String?): String {
    val name = conflictCopyAuthorName(author) ?: return CONFLICT_COPY_PREFIX
    return "$CONFLICT_COPY_NAMED_START$name: "
}

/** The label paragraph of a fenced, atomic or table copy: [conflictCopyPrefix] without its trailing space. */
fun conflictCopyLabel(author: String?): String = conflictCopyPrefix(author).trimEnd()

/** True for a conflict copy's text or label in either form (`⚠ Conflict copy: …`, `⚠ Conflict copy from Anna: …`). */
fun isConflictCopyText(text: String): Boolean =
    text.startsWith(CONFLICT_COPY_PREFIX.trimEnd()) || text.startsWith(CONFLICT_COPY_NAMED_START)

/**
 * [text] without its conflict-copy prefix (either form), or null when it isn't a copy. A name holding `: ` itself is
 * cut at its first one, so this is for tests and diagnostics, not for anything stored.
 */
fun withoutConflictCopyPrefix(text: String): String? = when {
    text.startsWith(CONFLICT_COPY_PREFIX) -> text.removePrefix(CONFLICT_COPY_PREFIX)
    text.startsWith(CONFLICT_COPY_NAMED_START) -> {
        val end = text.indexOf(": ", CONFLICT_COPY_NAMED_START.length)
        if (end < 0) null else text.substring(end + 2)
    }
    else -> null
}

/** [author] as a label shows it (see [conflictCopyPrefix]); null when nothing readable is left. */
internal fun conflictCopyAuthorName(author: String?): String? {
    if (author == null) return null
    val oneLine = buildString {
        var pendingSpace = false
        for (character in author) {
            if (character.isWhitespace() || character.isISOControl()) {
                pendingSpace = isNotEmpty()
            } else {
                if (pendingSpace) append(' ')
                pendingSpace = false
                append(character)
            }
        }
    }
    if (oneLine.isEmpty()) return null
    if (oneLine.length <= CONFLICT_COPY_MAX_NAME_LENGTH) return oneLine
    // Never split a surrogate pair.
    var end = CONFLICT_COPY_MAX_NAME_LENGTH
    if (oneLine[end - 1].isHighSurrogate()) end--
    return oneLine.substring(0, end).trimEnd() + "…"
}

/**
 * The server's conflict rule (§6.5): an incoming text edit overwrites someone else's newer text if the block's text
 * version is newer than the edit's base *and* the last writer was a different device. A device's own successive edits
 * share the same stale base, so the device check keeps them from conflicting with each other.
 */
fun detectTextConflict(block: Block, edit: Change.BlockEditText, editingDeviceId: DeviceId): Boolean =
    block.textVersion > edit.baseTextVersion && block.textDeviceId != editingDeviceId && !onlyReseededSince(block, edit.baseTextVersion)

/**
 * docs/rtc-r5.md §3.1, "Why `reseededAt`": a base right before an epoch reset is current while the block is still at the
 * reset's version (the reset changed no text). Pure, the same on the device and the server.
 */
private fun onlyReseededSince(block: Block, baseTextVersion: Long): Boolean {
    val reseededAt = block.reseededAt ?: return false
    return block.textVersion == reseededAt && baseTextVersion == reseededAt - 1
}

/**
 * The changes the server appends after a conflicting edit: new blocks right after [overwritten] holding its previous
 * text. [overwritten] is the block as it was before the edit.
 *
 * Usually one block, [conflictCopyPrefix] + the text (`⚠ Conflict copy from Anna: …`). A fenced block (a code or math
 * block, a `hiki-database` block) gets its kind from its first characters, so a prefix would turn it into a paragraph
 * with a dangling fence. It gets two blocks instead: a label paragraph ([conflictCopyLabel]) and then the overwritten
 * text verbatim, still a valid fence (databases.md G15). A table too: its kind needs `|` first (docs/ui-tables.md).
 *
 * [author] is the display name of whoever wrote the text inside the copy (readers take the label as "this text is
 * Anna's"; docs/rtc.md §2.5 "Labels"), null when it isn't known (the unnamed form).
 */
suspend fun conflictCopyChanges(view: StateView, overwritten: Block, author: String?, newBlockId: () -> BlockId): List<Change.BlockCreate> =
    conflictCopyChanges(overwritten, view.nextSiblingPosition(overwritten.id), author, newBlockId)

/**
 * docs/rtc.md §2.5, "Deleting text you haven't seen": [deleted] is a block [change] just deleted (the row after the
 * operation: still holding its text and state, at its current place). Returns a stand-in row for
 * [conflictCopyChanges] holding the visible characters the deleter ([deleterId]) had not received, by [Change.BlockDelete.seen],
 * in document order; null when the delete carries no vector, the block has no readable state, or nothing unseen and
 * non-blank is left. The deleter's own replicas (its device and its `~diff` replica) count as seen. Pure: every replica
 * that runs it on the same row gets the same text.
 */
fun unseenTextCopyOf(deleted: Block, change: Change.BlockDelete, deleterId: DeviceId): Block? {
    val seen = change.seen ?: return null
    val state = BlockTexts.stateOf(deleted) ?: return null
    val diffReplica = BlockTexts.diffReplicaOf(deleterId)
    val unseen = state.unseenText(seen) { replica -> replica == deleterId || replica == diffReplica }
    return if (unseen.isBlank()) null else deleted.copy(text = unseen, textState = null)
}

/**
 * The devices that wrote the characters [unseenTextCopyOf] copies, a `~diff` replica counted as its device: the
 * authors its label names (docs/rtc.md §2.5 "Labels"). Empty when nothing is copied. A replica that isn't a device
 * (a seeded plain text's) comes back as is; the server finds no author for it and leaves the name out.
 */
fun unseenTextAuthorsOf(deleted: Block, change: Change.BlockDelete, deleterId: DeviceId): Set<DeviceId> {
    val seen = change.seen ?: return emptySet()
    val state = BlockTexts.stateOf(deleted) ?: return emptySet()
    val diffReplica = BlockTexts.diffReplicaOf(deleterId)
    val authors = LinkedHashSet<DeviceId>()
    val unseen = state.unseenText(seen, onUnseen = { replica -> authors += BlockTexts.deviceOfReplica(replica) }) { replica ->
        replica == deleterId || replica == diffReplica
    }
    return if (unseen.isBlank()) emptySet() else authors
}

/** [conflictCopyChanges] placed between [overwritten] and [nextPosition] (null: the page's end). */
fun conflictCopyChanges(overwritten: Block, nextPosition: FractionalIndex?, author: String?, newBlockId: () -> BlockId): List<Change.BlockCreate> {
    val position = FractionalIndex.between(overwritten.position, nextPosition)
    val kind = BlockSyntax.of(overwritten.text).kind
    if (!kind.isFenced && !kind.isAtomic) {
        return listOf(Change.BlockCreate(newBlockId(), overwritten.pageId, position, conflictCopyPrefix(author) + overwritten.text))
    }
    val copyPosition = FractionalIndex.between(position, nextPosition)
    return listOf(
        Change.BlockCreate(newBlockId(), overwritten.pageId, position, conflictCopyLabel(author)),
        Change.BlockCreate(newBlockId(), overwritten.pageId, copyPosition, overwritten.text),
    )
}
