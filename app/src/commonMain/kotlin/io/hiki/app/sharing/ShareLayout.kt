package io.hiki.app.sharing

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/*
 * The share dialog's geometry (hiki/docs/ui-share.md §1.1, §1.1a): the layout mode by window width, the card's width,
 * the top zone's compaction by window height, and the zones' height rule: pinned parts never squash, the list between
 * them shrinks to two rows plus 24 dp of the third, and below that the whole zone scrolls as one.
 */

/** The three layouts of §1.1 by window width. */
enum class ShareLayoutMode { Split, Stacked, Compact }

/** §1.1: split from 882 dp, stacked from 600 dp, compact (full screen) below. */
fun shareLayoutMode(windowWidth: Dp): ShareLayoutMode = when {
    windowWidth >= ShareMetrics.SplitFrom -> ShareLayoutMode.Split
    windowWidth >= ShareMetrics.StackedFrom -> ShareLayoutMode.Stacked
    else -> ShareLayoutMode.Compact
}

/** The card's width: `min(window − 2 × 40, 960)` split, 560 stacked, the window compact. */
fun shareCardWidth(windowWidth: Dp, mode: ShareLayoutMode): Dp = when (mode) {
    ShareLayoutMode.Split -> minOf(windowWidth - ShareMetrics.WindowMargin * 2, ShareMetrics.CardMaxWidth)
    ShareLayoutMode.Stacked -> minOf(ShareMetrics.StackedWidth, windowWidth - ShareMetrics.WindowMargin * 2)
    ShareLayoutMode.Compact -> windowWidth
}

/**
 * The card's top edge (the user, 2026-11-21): fixed, so the top zone can enter at once and nothing moves when the
 * zones below arrive. It sits where a 640 dp card would be centred, never closer than 40 dp to the window's top.
 */
fun shareCardTop(windowHeight: Dp): Dp = maxOf(ShareMetrics.WindowMargin, (windowHeight - ShareMetrics.AnchorHeight) / 2)

/** How the top zone compacts on short windows (§1.1a): below 720 dp [short], below 560 dp [tiny] (no path line). */
data class TopZoneCompaction(val short: Boolean, val tiny: Boolean)

fun topZoneCompaction(windowHeight: Dp): TopZoneCompaction =
    TopZoneCompaction(short = windowHeight < ShareMetrics.ShortHeight, tiny = windowHeight < ShareMetrics.TinyHeight)

/** One zone's fit at a height: the list's height, or [whole] when the whole zone scrolls as one. */
data class ZoneFit(val listHeight: Float, val whole: Boolean)

/**
 * The zone height rule (§1.1a "Making room"): with [zoneHeight] for [pinned] + [list] + [foot] (natural heights, px),
 * the list takes what's left; when that is less than [listMinimum] (two rows plus 24 dp of the third, or the whole
 * list when it has fewer than three rows) the whole zone scrolls as one.
 */
fun fitZone(zoneHeight: Float, pinned: Float, list: Float, foot: Float, listMinimum: Float): ZoneFit {
    val space = zoneHeight - pinned - foot
    val minimum = minOf(list, listMinimum)
    return if (space + 0.5f < minimum) ZoneFit(list, whole = true) else ZoneFit(maxOf(space, 0f), whole = false)
}

/**
 * The natural sizes of one zone's parts, reported by its layout (px): the card adds them up to size itself (§1.1a:
 * as tall as its content, at most the window minus 80 dp) and the zone uses them for [fitZone].
 */
@Stable
class ZoneSizes {
    var pinned by mutableIntStateOf(0)
    var list by mutableIntStateOf(0)
    var foot by mutableIntStateOf(0)
    internal val rowTops = mutableStateMapOf<Any, Float>()
    internal var root: LayoutCoordinates? = null

    /** The zone's natural height. */
    val natural: Int get() = pinned + list + foot

    /** Two rows plus [peekPx] of the third, in list coordinates; the whole list with fewer than three rows. */
    fun listMinimum(peekPx: Float): Float {
        val tops = rowTops.values.sorted()
        return if (tops.size <= 2) list.toFloat() else minOf(list.toFloat(), tops[2] + peekPx)
    }
}

/** The list rows inside a zone report their tops here, for the list minimum. */
internal val LocalZoneSizes = staticCompositionLocalOf<ZoneSizes?> { null }

/** Marks a row of a zone's list (connected list rows and the URL segment call it): its top counts for the minimum. */
@Composable
internal fun Modifier.zoneRow(): Modifier {
    val sizes = LocalZoneSizes.current ?: return this
    val key = remember { Any() }
    DisposableEffect(sizes, key) { onDispose { sizes.rowTops.remove(key) } }
    return onGloballyPositioned { coordinates ->
        val root = sizes.root
        if (root != null && root.isAttached && coordinates.isAttached) sizes.rowTops[key] = root.localPositionOf(coordinates, Offset.Zero).y
    }
}

/**
 * One zone of the card or one view of the full-screen dialog (§1.1a): [pinned] on top (it carries its own padding and
 * its 16 dp bottom gap), the [list] scrolling between, [foot] pinned at the bottom (with its own 16 dp top gap). The
 * zone is [height] tall; when the list would fall below its minimum the whole zone scrolls as one and the foot becomes
 * sticky on the zone's [tone]. The overlay thumb sits 4 dp from the zone's end: its track starts 2 dp inside the list's
 * clip edge (12 dp from the zone's edges when the whole zone scrolls). [centerList] centres the list in its area (a
 * one-line state such as "You're offline", which would otherwise sit at the top of a zone made taller by its neighbour).
 */
@Composable
internal fun ShareZone(
    height: Dp,
    sizes: ZoneSizes,
    listScroll: ScrollState,
    tone: Color,
    modifier: Modifier = Modifier,
    testTag: String? = null,
    pinned: (@Composable () -> Unit)? = null,
    foot: (@Composable () -> Unit)? = null,
    centerList: Boolean = false,
    list: @Composable () -> Unit,
) {
    val density = LocalDensity.current
    val heightPx = with(density) { height.toPx() }
    val peekPx = with(density) { ShareMetrics.ThirdRowPeek.toPx() }
    val fit = fitZone(heightPx, sizes.pinned.toFloat(), sizes.list.toFloat(), sizes.foot.toFloat(), sizes.listMinimum(peekPx))
    val zoneScroll = remember { ScrollState(0) }
    val listContent: @Composable () -> Unit = {
        CompositionLocalProvider(LocalZoneSizes provides sizes) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .onGloballyPositioned { sizes.root = it }
                    .onSizeChanged { sizes.list = it.height },
            ) { list() }
        }
    }
    Box(
        modifier
            .fillMaxWidth()
            .height(height)
            .background(tone)
            .then(if (testTag != null) Modifier.testTag(testTag) else Modifier),
    ) {
        if (!fit.whole) {
            // A list that can scroll is at least its viewport plus its scroll range tall: its natural height must count
            // that, or the card (sized by the natural heights) would keep the list clipped (seen on the web, where the
            // list's own size report stayed at its viewport's height).
            val scrollRange = listScroll.maxValue
            val viewport = listScroll.viewportSize
            LaunchedEffect(scrollRange, viewport) {
                if (scrollRange > 0 && scrollRange != Int.MAX_VALUE && viewport + scrollRange > sizes.list) sizes.list = viewport + scrollRange
            }
            Layout(
                contents = listOf(
                    { Box(Modifier.onSizeChanged { sizes.pinned = it.height }) { pinned?.invoke() } },
                    {
                        Box(Modifier.testTag(if (testTag != null) "$testTag-list" else "share-zone-list")) {
                            if (centerList) {
                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { listContent() }
                            } else {
                                Column(Modifier.fillMaxWidth().verticalScroll(listScroll)) { listContent() }
                            }
                            ShareScrollbar(listScroll, trackInset = 2.dp, modifier = Modifier.align(Alignment.TopEnd))
                        }
                    },
                    { Box(Modifier.onSizeChanged { sizes.foot = it.height }) { foot?.invoke() } },
                ),
            ) { (pinnedMeasurables, listMeasurables, footMeasurables), constraints ->
                val loose = constraints.copy(minHeight = 0, maxHeight = Constraints.Infinity)
                val pinnedPlaceable = pinnedMeasurables.first().measure(loose)
                val footPlaceable = footMeasurables.first().measure(loose)
                val listHeight = (constraints.maxHeight - pinnedPlaceable.height - footPlaceable.height).coerceAtLeast(0)
                val listPlaceable = listMeasurables.first().measure(Constraints.fixed(constraints.maxWidth, listHeight))
                layout(constraints.maxWidth, constraints.maxHeight) {
                    pinnedPlaceable.place(0, 0)
                    listPlaceable.place(0, pinnedPlaceable.height)
                    footPlaceable.place(0, constraints.maxHeight - footPlaceable.height)
                }
            }
        } else {
            // Whole-zone scrolling (§1.1a step 3): the picker, its gap and the list scroll together; the foot is sticky.
            Box(Modifier.fillMaxWidth().fillMaxHeight().testTag("share-zone-whole")) {
                Column(Modifier.fillMaxWidth().verticalScroll(zoneScroll)) {
                    Box(Modifier.onSizeChanged { sizes.pinned = it.height }) { pinned?.invoke() }
                    listContent()
                    if (foot != null) Box(Modifier.height(with(density) { sizes.foot.toDp() }))
                }
                if (foot != null) {
                    Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().background(tone).onSizeChanged { sizes.foot = it.height }) { foot() }
                }
                ShareScrollbar(zoneScroll, trackInset = 12.dp, modifier = Modifier.align(Alignment.TopEnd))
            }
        }
    }
}

/** The pinned part of a zone: 24 dp padding at the top and sides, its 16 dp gap at the bottom (round 4). */
internal fun Modifier.zonePinnedPadding(compact: Boolean): Modifier =
    if (compact) padding(start = 16.dp, end = 16.dp, bottom = ShareMetrics.PinnedGap) else padding(start = 24.dp, end = 24.dp, top = 24.dp, bottom = ShareMetrics.PinnedGap)

/** A zone's scroll content: no top padding (it starts at the clip edge), 24 dp sides, 24 dp bottom unless actions follow. */
internal fun Modifier.zoneListPadding(compact: Boolean, footFollows: Boolean, topPadding: Dp = 0.dp): Modifier =
    padding(start = if (compact) 16.dp else 24.dp, end = if (compact) 16.dp else 24.dp, top = topPadding, bottom = if (footFollows) 0.dp else 24.dp)

/** A zone's foot (the link editor's actions): 16 dp top gap, 24 dp sides and bottom (compact: 12/16/16). */
internal fun Modifier.zoneFootPadding(compact: Boolean): Modifier =
    if (compact) padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 16.dp) else padding(start = 24.dp, end = 24.dp, top = ShareMetrics.PinnedGap, bottom = 24.dp)

/** Remembers a [ZoneSizes] per key (each view of a zone measures on its own). */
@Composable
internal fun rememberZoneSizes(): ZoneSizes = remember { ZoneSizes() }

/** A mutable holder for the top zone's measured height (px). */
@Stable
internal class MeasuredHeight {
    var value by mutableFloatStateOf(0f)
}

/** The small dialog's scroll state marker: whether the body scrolls (dividers on the pinned parts). */
@Stable
internal class ScrollFlag {
    var scrolls by mutableStateOf(false)
}
