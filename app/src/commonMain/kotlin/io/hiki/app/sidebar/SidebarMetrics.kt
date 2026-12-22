package io.hiki.app.sidebar

import androidx.compose.material3.SplitButtonDefaults
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/** Dimensions from docs/ui-sidebar.md and the approved mockup (mockups/sidebar.html). */
object SidebarMetrics {
    const val DefaultRailWidthDp: Float = 288f
    const val MinRailWidthDp: Float = 220f
    const val MaxRailWidthDp: Float = 480f

    fun clampRailWidthDp(widthDp: Float): Float = widthDp.coerceIn(MinRailWidthDp, MaxRailWidthDp)

    val CollapsedRailWidth: Dp = 96.dp
    val RailPaddingHorizontal: Dp = 12.dp
    val RailPaddingTop: Dp = 12.dp
    val RailPaddingBottom: Dp = 16.dp

    /** The scroll area reaches 4 dp into the rail padding so focus rings are not clipped. */
    val ScrollAreaBleed: Dp = 4.dp

    /** Space below the last row: none since the FAB is gone (user decision 2026-11-15, ui-sidebar.md). */
    val ListBottomPadding: Dp = 0.dp

    val TopBarIconButtonSize: Dp = 48.dp
    val TopBarIconSize: Dp = 24.dp
    val TopBarSpacing: Dp = 4.dp
    val TopBarBottomMargin: Dp = 8.dp

    val FabInset: Dp = 16.dp

    /** Collapsed rail: the FAB is centred in the 96 dp rail. */
    val CollapsedFabInset: Dp = 20.dp

    /**
     * Rail resize zone around the rail's trailing edge (pointer only): the drag handle pill appears while
     * the pointer is inside it, and a drag anywhere in it resizes. Inside the rail it is exactly the rail's
     * horizontal padding, so it never covers rail content; outside it lies over the content area's 40 dp
     * margin.
     */
    val ResizeZoneInsideRail: Dp = RailPaddingHorizontal
    val ResizeZoneOutsideRail: Dp = 16.dp

    fun rowHeight(inputKind: InputKind): Dp = when (inputKind) {
        InputKind.Pointer -> 40.dp
        InputKind.Touch -> 48.dp
    }

    /** 1 dp above and below each row: a 2 dp gap between rows. */
    val RowVerticalMargin: Dp = 1.dp
    val IndentPerLevel: Dp = 16.dp
    val LeadingPaddingStart: Dp = 12.dp
    val LeadingPaddingEnd: Dp = 12.dp
    val PageIconSize: Dp = 20.dp
    val PageIconLabelGap: Dp = 8.dp

    /** Gap between the two segments of a split row (M3 split button spacing, 2 dp). */
    val SegmentGap: Dp = SplitButtonDefaults.Spacing

    /** Horizontal padding inside the trailing segment while the row is split. */
    val TrailingSegmentPadding: Dp = 2.dp
    val TrailingButtonSize: Dp = 32.dp
    val TrailingStateLayerSize: Dp = 28.dp
    val TrailingIconSize: Dp = 20.dp

    /** Width of the extras ("Add subpage" and "More") when revealed. */
    val ExtrasWidth: Dp = TrailingButtonSize * 2

    /** Optical centering of the chevron in the collapsed split shape (split-button spec). */
    val ChevronOpticalOffset: Dp = (-1).dp

    val SectionHeaderPaddingStart: Dp = 16.dp
    val SectionHeaderPaddingTop: Dp = 16.dp
    val SectionHeaderPaddingBottom: Dp = 6.dp
    val SectionHeaderButtonSize: Dp = 28.dp

    /**
     * Distance from a row's end to the centre of its trailing column: a collapsed chevron sits at
     * 2 dp segment padding + 16 dp (half of the 32 dp button) + 1 dp optical offset = 19 dp. The other
     * trailing buttons are within 1 dp of it ("More" on a leaf 18 dp, an expanded chevron 20 dp).
     */
    val TrailingColumnCenterInset: Dp = TrailingSegmentPadding + TrailingButtonSize / 2 - ChevronOpticalOffset

    /** Header end padding that centres the header's 28 dp button on the rows' trailing column (5 dp). */
    val SectionHeaderPaddingEnd: Dp = TrailingColumnCenterInset - SectionHeaderButtonSize / 2

    /**
     * The pinned rows (below the fixed "Pinned" header) take at most this fraction of the height below the
     * top row; beyond that they scroll on their own, so "Pages" always keeps most of the rail.
     */
    const val PinnedRowsMaxHeightFraction: Float = 0.4f
    val SectionHeaderIconSize: Dp = 18.dp

    /** Maximum width of a collapsed rail item's label. */
    val CollapsedItemWidth: Dp = 80.dp

    /**
     * Space between collapsed rail items. The stock item is 52 dp tall (32 indicator + 4 + 16 label line);
     * 10 dp gives the mockup's 62 dp pitch (its 12 px margin sits below a ~14 px label line).
     */
    val CollapsedItemSpacing: Dp = 10.dp

    /** Below this window width the rail becomes a modal (spec "Narrow windows"). */
    val CompactWidthThreshold: Dp = 600.dp
}
