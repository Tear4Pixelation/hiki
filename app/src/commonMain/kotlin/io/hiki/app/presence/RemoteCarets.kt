package io.hiki.app.presence

import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import io.hiki.core.sync.CaretSides
import io.hiki.core.sync.CaretTiming
import io.hiki.core.sync.PresenceCaret
import io.hiki.core.sync.PresenceViewer
import io.hiki.core.sync.SocketCaret
import io.hiki.core.sync.SocketCharRef
import io.hiki.core.sync.isAnonymousLinkGuestName
import io.hiki.core.text.BlockText
import io.hiki.core.text.CaretSide
import io.hiki.core.text.CharId

/*
 * Other people's carets and selections (RTC R4, hiki/docs/ui-rtc-carets.md, alternative A, approved 2026-11-24): the
 * pure part. Character references and their wire form, the per-session tracker with local receive times, the join with
 * the presence list (names, colours, guest numbering), the list's "where" sublines and the screen reader's
 * announcements. Placement on screen is RemoteCaretPlacement.kt; drawing is editor/RemoteCaretLayer.kt.
 */

/** One end of a caret: character [charId] with the [side] it sticks to; a null id is the start of the block. */
data class CharRef(val charId: CharId?, val side: CaretSide) {
    fun toWire(): SocketCharRef = SocketCharRef(charId?.toString(), if (side == CaretSide.Before) CaretSides.BEFORE else CaretSides.AFTER)

    companion object {
        val BlockStart: CharRef = CharRef(null, CaretSide.Before)

        /** [ref] from the wire, or null when it is malformed. */
        fun fromWire(ref: SocketCharRef): CharRef? {
            val side = when (ref.side) {
                CaretSides.BEFORE -> CaretSide.Before
                CaretSides.AFTER -> CaretSide.After
                else -> return null
            }
            val text = ref.id ?: return CharRef(null, side)
            val separator = text.lastIndexOf('@')
            if (separator <= 0) return null
            val clock = text.substring(separator + 1).toLongOrNull()?.takeIf { it >= 0 } ?: return null
            return CharRef(CharId(DeviceId(text.substring(0, separator)), clock), side)
        }
    }
}

/**
 * Character references on a block's text state (docs/rtc.md §5): offsets become ids with a side when sent, and ids
 * become offsets again when drawn, so a caret stays on its characters while others type.
 */
object CaretRefs {
    /**
     * The reference for caret [offset] in [state]'s text: after the character on its left (so text typed at the caret by
     * someone else goes after it), or before the one on its right when [preferBefore] (the start of a visual line: the
     * caret is drawn there, not at the end of the line above) or there is none. Characters [known] says peers can't
     * have yet (this device's typing not written yet) are skipped: the caret sits where they will appear. An [offset]
     * inside a surrogate pair counts as before the pair (a reference never names one half of an emoji).
     */
    fun refAt(state: BlockText, offset: Int, preferBefore: Boolean = false, known: (CharId) -> Boolean = { true }): CharRef {
        val length = state.length
        val clamped = codePointStart(state.text, offset.coerceIn(0, length))
        fun left(): CharRef? {
            var index = clamped - 1
            while (index >= 0) {
                val id = state.idAt(index)
                if (known(id)) return CharRef(id, CaretSide.After)
                index--
            }
            return null
        }
        fun right(): CharRef? {
            var index = clamped
            while (index < length) {
                val id = state.idAt(index)
                if (known(id)) return CharRef(id, CaretSide.Before)
                index++
            }
            return null
        }
        val reference = if (preferBefore || clamped == 0) right() ?: left() else left() ?: right()
        return reference ?: CharRef.BlockStart
    }

    /**
     * The caret offset of [ref] in [state]'s text: a deleted character resolves to where it was (its nearest surviving
     * neighbour on the same side); null when the character is not in this state (it hasn't arrived yet).
     */
    fun offsetOf(state: BlockText, ref: CharRef): Int? {
        val id = ref.charId ?: return 0
        // A reference to one half of a pair (an older sender's) resolves to before the pair, never between its halves.
        return state.indexOf(id, ref.side)?.let { index -> codePointStart(state.text, index) }
    }

    /**
     * [offset] in [from] mapped onto [to] (two versions of one text): kept in the common prefix, shifted in the common
     * suffix, the start of the changed part inside it. For text the editor shows that its state doesn't have yet.
     */
    fun mapOffset(from: String, to: String, offset: Int): Int = codePointStart(to, mapUnits(from, to, offset))

    /**
     * [mapOffset] per UTF-16 unit: the common prefix can end between the two halves of a pair (😀 and 👍 share their
     * high surrogate), so an offset in the changed part could land inside an emoji of [to]; [mapOffset] moves it out.
     */
    private fun mapUnits(from: String, to: String, offset: Int): Int {
        val clamped = offset.coerceIn(0, from.length)
        if (from == to) return clamped
        var prefix = 0
        val shorter = minOf(from.length, to.length)
        while (prefix < shorter && from[prefix] == to[prefix]) prefix++
        var suffix = 0
        while (suffix < shorter - prefix && from[from.length - 1 - suffix] == to[to.length - 1 - suffix]) suffix++
        return when {
            clamped <= prefix -> clamped
            clamped >= from.length - suffix -> clamped - from.length + to.length
            else -> prefix
        }
    }
}

/** [offset] of [text], moved to the start of the surrogate pair it is inside, if any. */
private fun codePointStart(text: String, offset: Int): Int =
    if (io.hiki.core.text.Surrogates.splitsPair(text, offset)) offset - 1 else offset

/**
 * A caret of another session (ui-rtc-carets.md "What the UI gets"): [lastMovedAt] / [lastTypedAt] are this device's
 * receive times in milliseconds, so "idle" never depends on another device's clock. [anchorBlockId] is the anchor's
 * block of a selection across blocks (null: [blockId]).
 */
data class RemoteCaret(
    val viewerId: String,
    val sessionId: String,
    val blockId: BlockId,
    val anchor: CharRef,
    val focus: CharRef,
    val anchorBlockId: BlockId?,
    val lastMovedAt: Long,
    val lastTypedAt: Long?,
) {
    val isSelection: Boolean get() = anchor != focus || (anchorBlockId != null && anchorBlockId != blockId)

    fun isTyping(now: Long): Boolean = lastTypedAt != null && now - lastTypedAt < CaretTiming.IDLE_MILLIS

    /** No movement and no typing for [CaretTiming.IDLE_MILLIS]: alternative A shows the dot instead of the flag. */
    fun isIdle(now: Long): Boolean = now - maxOf(lastMovedAt, lastTypedAt ?: Long.MIN_VALUE) >= CaretTiming.IDLE_MILLIS
}

/**
 * Keeps the carets of a page's other sessions as the server lists them, stamping local receive times: a caret that
 * moved (another block, anchor or focus) gets a new [RemoteCaret.lastMovedAt], one that says it typed a new
 * [RemoteCaret.lastTypedAt]. Arrival order is kept (two carets at one spot sit side by side in it).
 */
class RemoteCaretTracker {
    private var bySession = LinkedHashMap<String, RemoteCaret>()

    val carets: List<RemoteCaret> get() = bySession.values.toList()

    /** The server's list now, received at [now]. Malformed entries are left out. */
    fun update(list: List<PresenceCaret>, now: Long): List<RemoteCaret> {
        val next = LinkedHashMap<String, RemoteCaret>()
        // Sessions already here keep their place; new ones follow in the server's (arrival) order.
        val incoming = list.associateBy { it.sessionId }
        for ((sessionId, previous) in bySession) {
            val wire = incoming[sessionId] ?: continue
            convert(wire, previous, now)?.let { next[sessionId] = it }
        }
        for (wire in list) {
            if (wire.sessionId in next) continue
            convert(wire, null, now)?.let { next[wire.sessionId] = it }
        }
        bySession = next
        return carets
    }

    private fun convert(wire: PresenceCaret, previous: RemoteCaret?, now: Long): RemoteCaret? {
        val anchor = CharRef.fromWire(wire.anchor) ?: return null
        val focus = CharRef.fromWire(wire.focus) ?: return null
        val blockId = BlockId(wire.blockId)
        val anchorBlockId = wire.anchorBlockId?.let(::BlockId)
        val moved = previous == null || previous.blockId != blockId || previous.anchor != anchor || previous.focus != focus || previous.anchorBlockId != anchorBlockId
        return RemoteCaret(
            viewerId = wire.viewerId,
            sessionId = wire.sessionId,
            blockId = blockId,
            anchor = anchor,
            focus = focus,
            anchorBlockId = anchorBlockId,
            lastMovedAt = if (moved) now else previous!!.lastMovedAt,
            lastTypedAt = if (wire.typing && moved) now else previous?.lastTypedAt,
        )
    }
}

/** The local caret as sent: [SocketCaret] from refs (RTC R4). */
fun socketCaretOf(blockId: BlockId, anchor: CharRef, focus: CharRef, anchorBlockId: BlockId?, typing: Boolean): SocketCaret =
    SocketCaret(blockId.value, anchor.toWire(), focus.toWire(), anchorBlockId?.takeIf { it != blockId }?.value, typing)

/** Who a caret belongs to, as drawn (ui-rtc-carets.md "Flags"): from the presence list, never from the caret message. */
data class CaretPerson(
    val viewerId: String,
    /** "Anna Novak", "Visitor", "Visitor 2", "Lukas (visitor)": the tooltip, the list, announcements. */
    val fullName: String,
    /** The flag: the first word ("Anna"), "Lukas (visitor)", "Visitor", "Visitor 2" (open questions 5 and 9). */
    val flagName: String,
    val colorIndex: Int,
    val guest: Boolean,
    /** Arrival order on the page (the presence list's order). */
    val order: Int,
)

/**
 * The people of [viewers] (arrival order) as carets and the list name them: anonymous link visitors are numbered in
 * arrival order ("Visitor", "Visitor 2", …; open question 5), members by their first name in the flag.
 */
fun caretPeople(viewers: List<PresenceViewer>): Map<String, CaretPerson> {
    var anonymousGuests = 0
    val people = LinkedHashMap<String, CaretPerson>()
    for (viewer in viewers.distinctBy { it.id }) {
        val anonymous = viewer.guest && isAnonymousLinkGuestName(viewer.displayName)
        val (fullName, flagName) = when {
            anonymous -> {
                anonymousGuests++
                if (anonymousGuests == 1) "Visitor" to "Visitor" else "Visitor $anonymousGuests" to "Visitor $anonymousGuests"
            }
            viewer.guest -> viewer.displayName to viewer.displayName
            else -> viewer.displayName to (viewer.displayName.trim().split(' ').firstOrNull { it.isNotEmpty() } ?: viewer.displayName)
        }
        people[viewer.id] = CaretPerson(viewer.id, fullName, flagName, viewer.colorIndex, viewer.guest, people.size)
    }
    return people
}

/** A caret with its person: what the editor draws. */
data class ShownCaret(val caret: RemoteCaret, val person: CaretPerson)

/** [carets] whose person is in the presence list ([people]); others (not listed yet, or hidden) show nothing. */
fun shownCarets(carets: List<RemoteCaret>, people: Map<String, CaretPerson>): List<ShownCaret> =
    carets.mapNotNull { caret -> people[caret.viewerId]?.let { ShownCaret(caret, it) } }

/** How the list and announcements name the kind of block a caret is in (ui-rtc-carets.md, "The list"). */
sealed interface CaretPlace {
    data object Paragraph : CaretPlace
    data object ListItem : CaretPlace
    data object CodeBlock : CaretPlace
    data object Table : CaretPlace
    data object Quote : CaretPlace
    data object MathBlock : CaretPlace

    /** A heading, named by its text: In “Timeline”. */
    data class Heading(val text: String) : CaretPlace

    /** "a paragraph", "the code block", "“Timeline”". */
    val phrase: String
        get() = when (this) {
            Paragraph -> "a paragraph"
            ListItem -> "a list item"
            CodeBlock -> "the code block"
            Table -> "the table"
            Quote -> "a quote"
            MathBlock -> "the math block"
            is Heading -> "“$text”"
        }

    /** For "is editing this paragraph": "paragraph", "heading", "code block". */
    val noun: String
        get() = when (this) {
            Paragraph -> "paragraph"
            ListItem -> "list item"
            CodeBlock -> "code block"
            Table -> "table"
            Quote -> "quote"
            MathBlock -> "math block"
            is Heading -> "heading"
        }
}

/**
 * The list's subline for a person (ui-rtc-carets.md "The list"): "Typing in a paragraph", "Selecting in a list item",
 * "In the code block", "In “Timeline”"; without a caret "Viewing now"; guests prefixed "Visitor via a link · ".
 */
fun whereText(caret: RemoteCaret?, place: CaretPlace?, guest: Boolean, now: Long): String {
    val where = when {
        caret == null || place == null -> "Viewing now"
        caret.isSelection -> "Selecting in ${place.phrase}"
        caret.isTyping(now) -> "Typing in ${place.phrase}"
        else -> "In ${place.phrase}"
    }
    return if (guest) "Visitor via a link · $where" else where
}

/** The accessible label of a list row with a caret: "Go to Anna Novak's cursor, typing in a paragraph". */
fun goToLabel(person: CaretPerson, where: String): String =
    "Go to ${person.fullName}’s cursor, ${where.removePrefix("Visitor via a link · ").replaceFirstChar { it.lowercase() }}"

/**
 * The polite screen reader announcement when someone starts editing the block the user is in ("Anna Novak is editing
 * this paragraph"), at most once per person per block per [INTERVAL_MILLIS] (open question 7).
 */
class CaretAnnouncer {
    private val lastAnnounced = HashMap<Pair<String, BlockId>, Long>()

    /** The announcement for [carets] at [now] while the user is in [ownBlockId] (a [CaretPlace] of [ownPlace]), or null. */
    fun announcement(carets: List<ShownCaret>, ownBlockId: BlockId?, ownPlace: CaretPlace?, now: Long): String? {
        if (ownBlockId == null || ownPlace == null) return null
        for (shown in carets) {
            val caret = shown.caret
            if (caret.blockId != ownBlockId || !caret.isTyping(now)) continue
            val key = shown.person.viewerId to ownBlockId
            val last = lastAnnounced[key]
            if (last != null && now - last < INTERVAL_MILLIS) continue
            lastAnnounced[key] = now
            return "${shown.person.fullName} is editing this ${ownPlace.noun}"
        }
        return null
    }

    companion object {
        const val INTERVAL_MILLIS: Long = 60_000
    }
}
