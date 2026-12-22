package io.hiki.app.presence

import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import io.hiki.core.sync.PresenceCaret
import io.hiki.core.sync.PresenceViewer
import io.hiki.core.sync.SocketCharRef
import io.hiki.core.text.BlockText
import io.hiki.core.text.CaretSide
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * RTC R4 caret models (ui-rtc-carets.md): character references survive concurrent edits, the wire form, the tracker's
 * local times, people and guest numbering, the list's sublines, and the announcement's rate limit.
 */
class RemoteCaretModelTest {
    private val anna = DeviceId("anna-device")
    private val ben = DeviceId("ben-device")

    /** Two replicas of one block, kept in step by exchanging deltas. */
    private fun twoReplicas(text: String): Pair<BlockText, BlockText> {
        val first = BlockText.seed(text, 1)
        return first to first.copy()
    }

    /**
     * Found by the live multi-editor fuzz (seed 15): the editor's shown text and its state differed around emoji that share
     * a high surrogate (😀 and 👍 both start with U+D83D), the common prefix ended between the halves, and the caret was
     * sent as "after the high surrogate of 👍": others drew it inside the emoji.
     */
    @Test
    fun aCaretNeverNamesOrResolvesInsideASurrogatePair() {
        assertEquals(1, CaretRefs.mapOffset("a😀😀b", "a👍b", 3), "the changed part's start, moved out of 👍")
        val state = BlockText.seed("a👍b", 1)
        val inside = CaretRefs.refAt(state, 2)
        assertEquals(CaretRefs.refAt(state, 1), inside, "an offset inside 👍 is taken as before it")
        assertTrue(inside.charId == state.idAt(0), "after 'a', not after a half of 👍")
        // A reference to the high half (from an older sender) resolves before the pair.
        assertEquals(1, CaretRefs.offsetOf(state, CharRef(state.idAt(1), CaretSide.After)))
    }

    @Test
    fun aCaretStaysOnItsCharactersWhileOthersType() {
        val (annaState, benState) = twoReplicas("Hello world")
        // Ben's caret after "Hello" (offset 5), sent as ids.
        val benCaret = CaretRefs.refAt(benState, 5)
        assertEquals(CaretSide.After, benCaret.side)
        assertEquals(5, CaretRefs.offsetOf(annaState, benCaret))

        // Anna types before it and after it; Ben's caret moves with the text before it only.
        val before = annaState.insert(anna, 0, ">> ")
        val after = annaState.insert(anna, annaState.length, "!")
        assertEquals(8, CaretRefs.offsetOf(annaState, benCaret))
        benState.applyDelta(before)
        benState.applyDelta(after)
        assertEquals(">> Hello world!", benState.text)

        // Anna types exactly at Ben's caret: it stays before her text (it is after "o").
        annaState.insert(anna, 8, ",")
        assertEquals(8, CaretRefs.offsetOf(annaState, benCaret))

        // The character it sticks to is deleted: it resolves to where that character was.
        annaState.delete(6, 3) // "llo"
        assertEquals(6, CaretRefs.offsetOf(annaState, benCaret))
        // An id that never arrived: unresolved (not drawn).
        val unknown = CharRef(io.hiki.core.text.CharId(ben, 99), CaretSide.Before)
        assertNull(CaretRefs.offsetOf(annaState, unknown))
    }

    @Test
    fun theSideDecidesLineStartsAndUnwrittenCharactersAreSkipped() {
        val state = BlockText.seed("abc def", 1)
        assertEquals(CaretSide.Before, CaretRefs.refAt(state, 4, preferBefore = true).side)
        assertEquals(4, CaretRefs.offsetOf(state, CaretRefs.refAt(state, 4, preferBefore = true)))
        assertEquals(CharRef.BlockStart, CaretRefs.refAt(BlockText.seed("", 1), 0))
        assertEquals(CaretSide.Before, CaretRefs.refAt(state, 0).side)

        // Typed but not written yet: the caret is described on the characters peers have.
        state.insert(anna, 7, "gh")
        val typed = state.idAt(7)
        val ref = CaretRefs.refAt(state, 9) { id -> id.replica != anna }
        assertEquals(CharRef(state.idAt(6), CaretSide.After), ref)
        assertTrue(typed.replica == anna)
    }

    @Test
    fun offsetsMapBetweenTwoVersionsOfOneText() {
        assertEquals(4, CaretRefs.mapOffset("abcdef", "abXcdef", 3))
        assertEquals(2, CaretRefs.mapOffset("abcdef", "abXcdef", 2))
        assertEquals(7, CaretRefs.mapOffset("abcdef", "abXcdef", 6))
        assertEquals(2, CaretRefs.mapOffset("abcdef", "abef", 3), "inside the changed part: its start")
    }

    @Test
    fun wireFormRoundTripsAndRejectsGarbage() {
        val ref = CharRef(io.hiki.core.text.CharId(DeviceId("0190-dev~d"), 42), CaretSide.After)
        assertEquals(SocketCharRef("0190-dev~d@42", "after"), ref.toWire())
        assertEquals(ref, CharRef.fromWire(ref.toWire()))
        assertEquals(CharRef.BlockStart, CharRef.fromWire(SocketCharRef()))
        assertNull(CharRef.fromWire(SocketCharRef("no-clock", "before")))
        assertNull(CharRef.fromWire(SocketCharRef("d@x", "before")))
        assertNull(CharRef.fromWire(SocketCharRef("d@1", "sideways")))
    }

    @Test
    fun theTrackerStampsLocalTimesAndKeepsArrivalOrder() {
        val tracker = RemoteCaretTracker()
        fun wire(session: String, clock: Int, typing: Boolean = false) =
            PresenceCaret("anna", session, "block", SocketCharRef("d@$clock", "after"), SocketCharRef("d@$clock", "after"), typing = typing)
        var carets = tracker.update(listOf(wire("s1", 1), wire("s2", 5)), now = 1_000)
        assertEquals(listOf("s1", "s2"), carets.map { it.sessionId })
        assertEquals(1_000, carets[0].lastMovedAt)
        assertTrue(carets[0].isIdle(4_000))

        // The same position again: not a move. A new one with typing: moved and typed.
        carets = tracker.update(listOf(wire("s2", 5), wire("s1", 2, typing = true)), now = 2_000)
        assertEquals(listOf("s1", "s2"), carets.map { it.sessionId }, "places kept")
        assertEquals(2_000, carets[0].lastMovedAt)
        assertEquals(2_000, carets[0].lastTypedAt)
        assertEquals(1_000, carets[1].lastMovedAt)
        assertTrue(carets[0].isTyping(4_999))
        assertTrue(!carets[0].isIdle(4_999) && carets[0].isIdle(5_000), "idle after 3 s")

        // A malformed one is left out; a gone session disappears.
        carets = tracker.update(listOf(PresenceCaret("anna", "s3", "b", SocketCharRef("bad", "after"), SocketCharRef())), now = 3_000)
        assertEquals(emptyList(), carets)
    }

    @Test
    fun peopleAreNamedForFlagsAndAnonymousGuestsNumbered() {
        val people = caretPeople(
            listOf(
                PresenceViewer("anna", "Anna Novak", 3),
                PresenceViewer("g1", "Visitor", 0, guest = true),
                PresenceViewer("lukas", "Lukas (visitor)", 1, guest = true),
                PresenceViewer("g2", "Visitor", 2, guest = true),
            ),
        )
        assertEquals(listOf("Anna", "Visitor", "Lukas (visitor)", "Visitor 2"), people.values.map { it.flagName })
        assertEquals(listOf("Anna Novak", "Visitor", "Lukas (visitor)", "Visitor 2"), people.values.map { it.fullName })
        assertEquals(listOf(0, 1, 2, 3), people.values.map { it.order })

        // Carets of someone not (yet) in presence, or hidden, show nothing.
        val caret = RemoteCaret("zoe", "s", BlockId("b"), CharRef.BlockStart, CharRef.BlockStart, null, 0, null)
        assertEquals(emptyList(), shownCarets(listOf(caret), people))
    }

    @Test
    fun theListSaysWhereEveryoneIs() {
        val idle = RemoteCaret("anna", "s", BlockId("b"), CharRef.BlockStart, CharRef.BlockStart, null, 0, null)
        val typing = idle.copy(lastTypedAt = 10_000)
        val selecting = idle.copy(focus = CharRef(io.hiki.core.text.CharId(anna, 3), CaretSide.After))
        assertEquals("In a paragraph", whereText(idle, CaretPlace.Paragraph, guest = false, now = 11_000))
        assertEquals("Typing in a paragraph", whereText(typing, CaretPlace.Paragraph, guest = false, now = 11_000))
        assertEquals("Selecting in a list item", whereText(selecting, CaretPlace.ListItem, guest = false, now = 11_000))
        assertEquals("In “Timeline”", whereText(idle, CaretPlace.Heading("Timeline"), guest = false, now = 0))
        assertEquals("In the code block", whereText(idle, CaretPlace.CodeBlock, guest = false, now = 0))
        assertEquals("Visitor via a link · In the table", whereText(idle, CaretPlace.Table, guest = true, now = 0))
        assertEquals("Viewing now", whereText(null, null, guest = false, now = 0))
        val person = CaretPerson("anna", "Anna Novak", "Anna", 3, guest = false, order = 0)
        assertEquals("Go to Anna Novak’s cursor, typing in a paragraph", goToLabel(person, "Typing in a paragraph"))
    }

    @Test
    fun announcementsAreRateLimitedPerPersonAndBlock() {
        val announcer = CaretAnnouncer()
        val block = BlockId("b")
        val person = CaretPerson("anna", "Anna Novak", "Anna", 3, guest = false, order = 0)
        fun typingAt(now: Long) = listOf(ShownCaret(RemoteCaret("anna", "s", block, CharRef.BlockStart, CharRef.BlockStart, null, now, now), person))
        assertEquals("Anna Novak is editing this paragraph", announcer.announcement(typingAt(0), block, CaretPlace.Paragraph, 0))
        assertNull(announcer.announcement(typingAt(30_000), block, CaretPlace.Paragraph, 30_000), "once a minute")
        assertNull(announcer.announcement(typingAt(30_000), BlockId("other"), CaretPlace.Paragraph, 30_000), "only in the user's block")
        assertEquals("Anna Novak is editing this paragraph", announcer.announcement(typingAt(61_000), block, CaretPlace.Paragraph, 61_000))
        // Not typing (only moving): silent.
        val idle = listOf(ShownCaret(RemoteCaret("anna", "s", block, CharRef.BlockStart, CharRef.BlockStart, null, 200_000, null), person))
        assertNull(announcer.announcement(idle, block, CaretPlace.Paragraph, 200_000))
    }
}
