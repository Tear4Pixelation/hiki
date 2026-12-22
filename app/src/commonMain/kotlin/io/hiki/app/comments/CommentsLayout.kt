package io.hiki.app.comments

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.max
import androidx.compose.ui.unit.min

/*
 * Where the page column and the comments sit (hiki/docs/comments.md §3; the approved reference's `computeGeometry`):
 * beside the text when the window has room (the column moves left from centred just enough, from 1,120 dp of content
 * width with the 720 dp column), else count badges in the margin, phones a pill under the block. Pure, tested.
 */

/** "Inline comments" (§3): each viewer's own device preference `comments.inline`. */
enum class InlineComments(val key: String, val label: String) {
    Beside("beside", "Beside the text"),
    Icons("icons", "Icons only"),
    ;

    companion object {
        fun ofKey(key: String?): InlineComments = entries.firstOrNull { it.key == key } ?: Beside
    }
}

/** The device's "Inline comments" choice (a local preference, as `ui.colorStyle`; never synced). */
interface InlineCommentsPreference {
    val inline: kotlinx.coroutines.flow.StateFlow<InlineComments>

    fun setInline(inline: InlineComments)
}

/** The preference in memory (previews, tests, stores without local settings). */
class InMemoryInlineComments(initial: InlineComments = InlineComments.Beside) : InlineCommentsPreference {
    private val state = kotlinx.coroutines.flow.MutableStateFlow(initial)
    override val inline: kotlinx.coroutines.flow.StateFlow<InlineComments> = state

    override fun setInline(inline: InlineComments) {
        state.value = inline
    }
}

val LocalInlineComments = androidx.compose.runtime.staticCompositionLocalOf<InlineCommentsPreference?> { null }

/** How the page's text and block threads show right now. */
enum class CommentsLane {
    /** Thread cards in the margin, aligned to their lines. */
    Cards,

    /** A count badge per block in the margin; a click opens the threads in a popover. */
    Badges,

    /** Phones: a pill under the block, threads in a bottom sheet. */
    Pills,

    /** The side panel is open: threads are listed there only. */
    None,
}

/** The page's horizontal layout: padding on each side, the column's width, and how threads show. */
data class CommentsGeometry(val start: Dp, val end: Dp, val column: Dp, val lane: CommentsLane) {
    /** Where the margin lane's cards start (the column's end plus the gap). */
    val laneStart: Dp get() = start + column + CommentsMetrics.LaneGap

    /** Where count badges and the hover button start (4 dp after the column, as `.rside`). */
    val sideStart: Dp get() = start + column + CommentsMetrics.SideGap
}

object CommentsMetrics {
    val CardWidth = 296.dp
    val LaneGap = 40.dp
    val LaneEnd = 24.dp
    val BadgeSide = 64.dp
    val SideGap = 4.dp

    /** The hover 💬 after a block (the reference's `.icon-button.sm`). */
    val SideButton = 32.dp

    /** Room the lane needs after the column. */
    val LaneNeed: Dp get() = LaneGap + CardWidth + LaneEnd

    /** The narrowest column a Full-width page shrinks to for the cards. */
    val MinColumn = 480.dp

    val PanelWidth = 360.dp

    /** Below this content width the panel overlays the page (the reference's medium window). */
    val PanelInlineMinWidth = 1_000.dp

    /** Gap between stacked cards in the lane. */
    val CardGap = 8.dp

    /** The open card moves this far left (`.tcard.active`: translateX(-12px)). */
    val ActiveShift = 12.dp
}

/**
 * The geometry for a content area [width] wide: [columnMax] is the page width setting's column (null: Full),
 * [minSide] the least padding on each side, [endReserve] the room kept at the far end for the outline minimap (the
 * comments margin sits between the column and it).
 */
fun commentsGeometry(
    width: Dp,
    columnMax: Dp?,
    minSide: Dp,
    inline: InlineComments,
    phone: Boolean,
    panelOpen: Boolean,
    endReserve: Dp = 0.dp,
): CommentsGeometry {
    val usable = width - endReserve
    val column = min(columnMax ?: (usable - minSide * 2), usable - minSide * 2).coerceAtLeast(0.dp)
    fun centred(lane: CommentsLane, columnWidth: Dp = column): CommentsGeometry {
        val side = max(minSide, (usable - columnWidth) / 2)
        return CommentsGeometry(side, width - side - columnWidth, columnWidth, lane)
    }
    if (phone) return centred(CommentsLane.Pills)
    if (panelOpen) return centred(CommentsLane.None)
    val need = CommentsMetrics.LaneNeed
    if (inline == InlineComments.Beside) {
        val centredSide = (usable - column) / 2
        if (centredSide >= need) return centred(CommentsLane.Cards)
        // Move the column left just enough.
        if (usable - column - need >= minSide) return CommentsGeometry(usable - column - need, need + endReserve, column, CommentsLane.Cards)
        // A Full-width column gives way to the cards while it stays wide enough.
        if (columnMax == null) {
            val narrowed = usable - minSide - need
            if (narrowed >= CommentsMetrics.MinColumn) return CommentsGeometry(minSide, need + endReserve, narrowed, CommentsLane.Cards)
        }
    }
    val badgeColumn = min(column, usable - minSide - CommentsMetrics.BadgeSide).coerceAtLeast(0.dp)
    val side = (usable - badgeColumn) / 2
    return if (side >= CommentsMetrics.BadgeSide) {
        CommentsGeometry(side, width - side - badgeColumn, badgeColumn, CommentsLane.Badges)
    } else {
        CommentsGeometry(minSide, width - minSide - badgeColumn, badgeColumn, CommentsLane.Badges)
    }
}

/**
 * Stacks the margin's cards (the reference's lane): each wants [desired] top (its line), cards keep [gap] apart and
 * keep their order. The [active] card sits exactly on its line; the ones after it are pushed down, the ones before it
 * up. Without an active card every card is pushed down from the first. Returns the tops, in the input order.
 */
fun stackCards(desired: List<Float>, heights: List<Float>, active: Int?, gap: Float): List<Float> {
    val count = desired.size
    if (count == 0) return emptyList()
    val tops = FloatArray(count)
    if (active == null || active !in 0 until count) {
        var floor = Float.NEGATIVE_INFINITY
        for (i in 0 until count) {
            tops[i] = maxOf(desired[i], floor)
            floor = tops[i] + heights[i] + gap
        }
        return tops.toList()
    }
    tops[active] = desired[active]
    var floor = tops[active] + heights[active] + gap
    for (i in active + 1 until count) {
        tops[i] = maxOf(desired[i], floor)
        floor = tops[i] + heights[i] + gap
    }
    var ceiling = tops[active] - gap
    for (i in active - 1 downTo 0) {
        tops[i] = minOf(desired[i], ceiling - heights[i])
        ceiling = tops[i] - gap
    }
    return tops.toList()
}
