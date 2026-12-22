package io.hiki.core.comments

import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import io.hiki.core.model.newUuidV7
import io.hiki.core.text.CaretSide
import io.hiki.core.text.CharId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.jvm.JvmInline

/** Identifier of a comment thread (docs/comments.md §7). Text form is a lowercase UUIDv7. */
@Serializable
@JvmInline
value class ThreadId(val value: String) {
    override fun toString(): String = value

    companion object {
        fun generate(): ThreadId = ThreadId(newUuidV7())
    }
}

/** Identifier of one comment in a thread (docs/comments.md §7). Text form is a lowercase UUIDv7. */
@Serializable
@JvmInline
value class CommentId(val value: String) {
    override fun toString(): String = value

    companion object {
        fun generate(): CommentId = CommentId(newUuidV7())
    }
}

/**
 * Who wrote a comment or started, resolved or deleted a thread (docs/comments.md §7 `created_by_json`): a person, an
 * agent acting for its owner (shown "Research agent, for Jan"), or a signed-in link holder by name. The server checks
 * that a change's author is its principal (`Need.Author`), so nobody writes under another name.
 */
@Serializable
sealed interface CommentAuthorRef {
    @Serializable
    @SerialName("user")
    data class Person(val userId: String) : CommentAuthorRef

    @Serializable
    @SerialName("agent")
    data class Agent(val agentId: String, val ownerUserId: String) : CommentAuthorRef

    @Serializable
    @SerialName("link")
    data class Link(val linkId: String, val displayName: String) : CommentAuthorRef

    /** The server's healing pass (docs/comments.md §4.3); never written by a principal. */
    @Serializable
    @SerialName("system")
    data object System : CommentAuthorRef
}

/**
 * One end of a [TextAnchor]: a character of the block's text CRDT by its id (`"<replica>@<clock>"`, docs/rtc.md §2.2,
 * the same form as a remote caret's `SocketCharRef`) and the side the range sticks to. Ids are stable for the
 * character's whole life; a deleted character stays as a tombstone with its id.
 */
@Serializable
data class CharRef(val id: String, val side: CaretSide) {
    /** The CRDT id, or null for a malformed [id]. */
    val charId: CharId?
        get() {
            val at = id.lastIndexOf('@')
            if (at <= 0 || at == id.length - 1) return null
            val clock = id.substring(at + 1).toLongOrNull() ?: return null
            return CharId(DeviceId(id.substring(0, at)), clock)
        }

    companion object {
        fun of(charId: CharId, side: CaretSide): CharRef = CharRef(charId.toString(), side)
    }
}

/**
 * Where a text thread sits (docs/comments.md §4.1): from the first commented character ([start], side Before) to the
 * last ([end], side After) of block [blockId], with the [quote] (the raw Markdown of the range at creation, at most
 * [MAX_QUOTE] characters) and up to [MAX_CONTEXT] characters of context on each side ([before], [after]) for
 * re-finding it after a writer without character ids rewrote the text (§4.3).
 */
@Serializable
data class TextAnchor(
    val blockId: BlockId,
    val start: CharRef,
    val end: CharRef,
    val quote: String,
    val before: String = "",
    val after: String = "",
) {
    companion object {
        const val MAX_QUOTE: Int = 1_000
        const val MAX_CONTEXT: Int = 32
    }
}

/**
 * A text range in raw Markdown offsets of a block's text (`start until endExclusive`), as editors and the healing pass
 * name it before it becomes a [TextAnchor] (`comment.reanchor`'s `range`, resolved against the block's state where it
 * applies).
 */
@Serializable
data class TextRange(val start: Int, val endExclusive: Int) {
    val isEmpty: Boolean get() = endExclusive <= start
}

/** Why a thread shows differently from its level (docs/comments.md §4.3). */
@Serializable
enum class ThreadNote {
    /** A text thread the healing pass couldn't re-find: now a block thread, "The commented text changed". */
    @SerialName("textChanged")
    TextChanged,
}

/** Limits of comments (docs/comments.md §7, §8). */
object CommentLimits {
    /** A comment's Markdown body. */
    const val MAX_BODY: Int = 10_000

    /** Distinct emoji reactions on one comment. */
    const val MAX_REACTION_KINDS: Int = 64

    /** One reaction's emoji text (a grapheme cluster with modifiers fits easily). */
    const val MAX_EMOJI_LENGTH: Int = 32

    /** A block thread's stored last text of its deleted block ([io.hiki.core.model.CommentThreadRow.orphanText]). */
    const val MAX_ORPHAN_TEXT: Int = 1_000
}
