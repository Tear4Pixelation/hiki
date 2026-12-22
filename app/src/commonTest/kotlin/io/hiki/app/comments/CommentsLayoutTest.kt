package io.hiki.app.comments

import androidx.compose.ui.unit.dp
import io.hiki.core.access.UserId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Where the column and the comments go (comments.md §3), how cards stack, and the mention syntax (§6). */
class CommentsLayoutTest {
    @Test
    fun wideWindowsKeepTheColumnCentredBesideTheCards() {
        val geometry = commentsGeometry(1_600.dp, 720.dp, 40.dp, InlineComments.Beside, phone = false, panelOpen = false)
        assertEquals(CommentsLane.Cards, geometry.lane)
        assertEquals(440.dp, geometry.start)
        assertEquals(720.dp, geometry.column)
    }

    @Test
    fun fromElevenTwentyTheColumnMovesLeftJustEnough() {
        val geometry = commentsGeometry(1_120.dp, 720.dp, 40.dp, InlineComments.Beside, phone = false, panelOpen = false)
        assertEquals(CommentsLane.Cards, geometry.lane)
        assertEquals(40.dp, geometry.start)
        assertEquals(360.dp, geometry.end)
        assertEquals(800.dp, geometry.laneStart)
    }

    @Test
    fun narrowerWindowsShowBadges() {
        val geometry = commentsGeometry(1_000.dp, 720.dp, 40.dp, InlineComments.Beside, phone = false, panelOpen = false)
        assertEquals(CommentsLane.Badges, geometry.lane)
    }

    @Test
    fun iconsOnlyNeverShowsCards() {
        val geometry = commentsGeometry(1_600.dp, 720.dp, 40.dp, InlineComments.Icons, phone = false, panelOpen = false)
        assertEquals(CommentsLane.Badges, geometry.lane)
        assertEquals(440.dp, geometry.start)
    }

    @Test
    fun phonesUsePillsAndAnOpenPanelHidesTheMargin() {
        assertEquals(CommentsLane.Pills, commentsGeometry(400.dp, 720.dp, 16.dp, InlineComments.Beside, phone = true, panelOpen = false).lane)
        assertEquals(CommentsLane.None, commentsGeometry(1_600.dp, 720.dp, 40.dp, InlineComments.Beside, phone = false, panelOpen = true).lane)
    }

    @Test
    fun theOutlineReserveTakesRoomFromTheMargin() {
        // 1,120 dp fits the cards; with 100 dp kept for the minimap it no longer does.
        val geometry = commentsGeometry(1_120.dp, 720.dp, 40.dp, InlineComments.Beside, phone = false, panelOpen = false, endReserve = 100.dp)
        assertEquals(CommentsLane.Badges, geometry.lane)
    }

    @Test
    fun cardsStackDownwardWithoutAnOpenOne() {
        val tops = stackCards(listOf(0f, 10f, 500f), listOf(100f, 100f, 50f), active = null, gap = 8f)
        assertEquals(listOf(0f, 108f, 500f), tops)
    }

    @Test
    fun theOpenCardSitsOnItsLineAndPushesTheOthers() {
        val tops = stackCards(listOf(0f, 50f, 60f), listOf(100f, 100f, 100f), active = 1, gap = 8f)
        assertEquals(50f, tops[1])
        assertEquals(158f, tops[2])
        assertEquals(-58f, tops[0])
    }

    @Test
    fun mentionsRoundTripAndQueriesStartAtWords() {
        val markdown = MentionSyntax.markdown("Anna [N]", UserId("0193a3c0-7c1e-7d2a-9f0e-3b2d4c5e6f70"))
        val found = MentionSyntax.mentionsIn("Hi $markdown!").single()
        assertEquals("Anna [N]", found.label)
        assertEquals("Hi @Anna [N]!", MentionSyntax.plain("Hi $markdown!"))
        assertEquals(3 to "an", MentionSyntax.queryAt("Hi @an", 6))
        assertNull(MentionSyntax.queryAt("mail@an", 7))
    }

    @Test
    fun peopleWithoutAccessSortLast() {
        val sorted = MentionSyntax.sorted(
            listOf(
                MentionCandidate(UserId("t"), "Tom Berg", "tom", hasAccess = false),
                MentionCandidate(UserId("b"), "Ben Okafor", "ben", hasAccess = true),
                MentionCandidate(UserId("a"), "Anna Novak", "anna", hasAccess = true),
            ),
        )
        assertEquals(listOf("Anna Novak", "Ben Okafor", "Tom Berg"), sorted.map { it.displayName })
    }
}
