package io.hiki.app.presence

import io.hiki.core.sync.PresenceViewer
import io.hiki.core.sync.linkGuestName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Viewers → the facepile (ui-presence.md, alternative A, approved 2026-11-18): thresholds, guests, the setting. */
class FacepileModelTest {
    private val anna = PresenceViewer("u-anna", "Anna Novak", 2)
    private val ben = PresenceViewer("u-ben", "Ben Hartmann", 5)
    private val mira = PresenceViewer("u-mira", "Mira Okafor", 1)
    private val sam = PresenceViewer("u-sam", "Sam Reed", 6)
    private val tomas = PresenceViewer("u-tomas", "Tomás Ruiz", 3)
    private val yuki = PresenceViewer("u-yuki", "Yuki Tanaka", 7)
    private val lea = PresenceViewer("u-lea", "Lea Braun", 4)
    private val anonymousGuest = PresenceViewer("link-1", linkGuestName(null), 4, guest = true)
    private val namedGuest = PresenceViewer("link-2", linkGuestName("Lukas"), 1, guest = true)

    @Test
    fun nobodyElseShowsNothingEvenWhenHidden() {
        assertNull(facepileModel(emptyList(), compact = false, showMe = true))
        assertNull(facepileModel(emptyList(), compact = true, showMe = false))
    }

    @Test
    fun threePeopleShowAllInArrivalOrder() {
        val model = facepileModel(listOf(anna, ben, mira), compact = false, showMe = true)!!
        assertEquals(listOf("A", "B", "M"), model.shown.map { it.letter })
        assertEquals(listOf(2, 5, 1), model.shown.map { it.colorIndex })
        assertEquals(0, model.overflow)
        assertFalse(model.selfHidden)
        assertEquals("On this page: Anna Novak, Ben Hartmann, Mira Okafor", model.label)
        assertEquals("On this page · 3", model.listLabel)
    }

    @Test
    fun desktopShowsThreeThenPlusN() {
        val seven = listOf(anna, ben, mira, sam, tomas, yuki, lea)
        val model = facepileModel(seven, compact = false, showMe = true)!!
        assertEquals(listOf("u-anna", "u-ben", "u-mira"), model.shown.map { it.id })
        assertEquals(4, model.overflow)
        assertEquals(listOf("Sam Reed", "Tomás Ruiz", "Yuki Tanaka", "Lea Braun"), model.overflowNames)
        assertEquals(7, model.everyone.size)
    }

    @Test
    fun fourShowAllFourOnDesktopBecausePlusOneTakesTheSameRoom() {
        val model = facepileModel(listOf(anna, ben, mira, sam), compact = false, showMe = true)!!
        assertEquals(4, model.shown.size)
        assertEquals(0, model.overflow)
    }

    @Test
    fun phoneShowsTwoThenPlusNAndThreeShowAllThree() {
        val three = facepileModel(listOf(anna, ben, mira), compact = true, showMe = true)!!
        assertEquals(3, three.shown.size)
        assertEquals(0, three.overflow)
        val four = facepileModel(listOf(anna, ben, mira, sam), compact = true, showMe = true)!!
        assertEquals(listOf("u-anna", "u-ben"), four.shown.map { it.id })
        assertEquals(2, four.overflow)
    }

    @Test
    fun linkGuestsTakeTheGuestCircle() {
        val model = facepileModel(listOf(anna, anonymousGuest, namedGuest), compact = false, showMe = true)!!
        val (member, anonymous, named) = model.shown
        assertFalse(member.guest)
        assertEquals("Viewing now", member.subline)
        assertTrue(anonymous.anonymous)
        assertEquals("", anonymous.letter)
        assertEquals("Visitor", anonymous.name)
        assertEquals("Visitor via a link", anonymous.subline)
        assertTrue(named.guest)
        assertFalse(named.anonymous)
        assertEquals("L", named.letter)
        assertEquals("Lukas (visitor)", named.name)
    }

    @Test
    fun settingOffAddsTheGlyph() {
        val model = facepileModel(listOf(anna), compact = false, showMe = false)!!
        assertTrue(model.selfHidden)
        assertEquals(1, model.shown.size)
    }

    @Test
    fun onePersonOnSeveralDevicesShowsOnce() {
        val model = facepileModel(listOf(anna, ben, anna.copy()), compact = false, showMe = true)!!
        assertEquals(listOf("u-anna", "u-ben"), model.everyone.map { it.id })
    }

    @Test
    fun lettersAndColours() {
        assertEquals("Ö", presenceLetter("örjan"))
        assertEquals("M", presenceLetter("  (Maximiliane)"))
        assertEquals("?", presenceLetter("…"))
        assertEquals(1, facepilePerson(PresenceViewer("u-x", "X", 9)).colorIndex)
    }
}
