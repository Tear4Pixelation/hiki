package io.hiki.app.databases

import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * The database block's measurements (hiki/docs/ui-databases.md; the approved mockup's CSS px converted 1:1 to dp, text
 * px to sp). One place, so the look can be checked against the spec line by line.
 */
internal object DatabaseMetrics {
    // The block ("The database block").
    val BlockCorner = 24.dp
    val BlockPaddingTop = 4.dp
    val BlockPaddingSide = 8.dp
    val BlockPaddingBottom = 8.dp
    val BlockSpacingAbove = 20.dp
    val BlockSpacingBelow = 24.dp
    val BlockMaxWidth = 1120.dp
    val PhoneBleed = 8.dp

    // View bar.
    val ViewBarMinHeight = 52.dp
    val ViewBarStartPadding = 4.dp
    val ViewBarGap = 4.dp
    val ViewGroupGap = 2.dp
    val ViewGroupVerticalPadding = 6.dp
    val ViewButtonHeight = 40.dp
    val ViewButtonPadding = 16.dp
    val ViewButtonIconGap = 8.dp
    val ViewButtonIcon = 20.dp
    val ViewButtonInnerCorner = 8.dp
    val ViewButtonOuterCorner = 20.dp
    val ViewButtonDropDown = 18.dp
    val AddViewButton = 32.dp
    val AddViewIcon = 20.dp
    val RenameFieldWidth = 120.dp

    // Toolbar.
    val ToolGap = 4.dp
    val ToolButton = 40.dp
    val BadgeMin = 16.dp
    val BadgeCorner = 8.dp
    val BadgePadding = 4.dp
    val BadgeTop = 2.dp
    val BadgeFontSize = 11.sp
    val NewButtonHeight = 40.dp
    val NewButtonCorner = 20.dp
    val NewButtonStart = 12.dp
    val NewButtonEnd = 16.dp
    val QuickFilterMinWidth = 300.dp

    // Summary line.
    val SummaryMinHeight = 32.dp
    val SummaryPaddingVertical = 4.dp
    val SummaryPaddingSide = 12.dp
    val SummaryFontSize = 13.sp
    val SummaryLineHeight = 18.sp
    val SummaryRowGap = 4.dp
    val SummaryColumnGap = 8.dp
    val SummaryCorner = 12.dp
    val SummaryOutset = 4.dp
    val SummaryIcon = 16.dp
    val SummaryCodeFontSize = 12.sp

    // Notes under the body.
    val NotesPaddingTop = 8.dp
    val NotesPaddingEnd = 8.dp
    val NotesPaddingStart = 12.dp
    val NotesFontSize = 13.sp
    val NotesIcon = 18.dp

    // Grid.
    val ScrollerCorner = 16.dp
    val HeaderMinHeight = 40.dp
    val HeaderTopCorner = 16.dp
    val SegmentInnerCorner = 4.dp
    val SegmentGap = 2.dp
    val CellPaddingVertical = 4.dp
    val CellPaddingHorizontal = 12.dp
    val HeaderFontSize = 13.sp
    val HeaderTracking = 0.1.sp
    val HeaderGap = 6.dp
    val HeaderIcon = 18.dp
    val HeaderCellCorner = 12.dp
    val SortIcon = 16.dp
    val TrailingButton = 32.dp
    val TypeLabelHeight = 20.dp
    val TypeLabelPadding = 6.dp
    val TypeLabelCorner = 6.dp
    val TypeLabelFontSize = 11.sp
    val TypeLabelTracking = 0.5.sp
    val StickyShadow = 6.dp
    val ReorderThreshold = 6.dp
    val DropLine = 3.dp
    val DropLineInset = 4.dp
    val ResizeHandle = 12.dp
    val ResizePill = 4.dp
    val ResizePillInset = 10.dp

    // Rows.
    val RowMinHeight = 44.dp
    val InstanceRowMinHeight = 40.dp
    val RowCorner = 4.dp
    val SegmentEndCorner = 16.dp
    val InstanceInset = 4.dp
    val InstanceLastCorner = 12.dp
    val InstanceTitleStart = 20.dp
    val InstanceIcon = 18.dp
    val TitleStartPadding = 8.dp
    val TitleGap = 8.dp
    val TitleIcon = 20.dp
    val IncompleteBadge = 16.dp
    val FlashRing = 2.dp
    const val FlashMillis = 1400

    // Values.
    val ValueMinHeight = 32.dp
    val ValuePadding = 8.dp
    val ValueCorner = 8.dp
    val EditorHeight = 32.dp
    val EditorCorner = 4.dp
    val EditorIndicator = 2.dp
    val InstanceLabelMinWidth = 56.dp
    val InstanceLabelFontSize = 12.sp
    val InstanceLabelTracking = 0.3.sp
    val SelectMenuMinWidth = 180.dp
    val MissingIcon = 18.dp

    // Doesn't match.
    val MismatchChipHeight = 20.dp
    val MismatchChipCorner = 6.dp
    val MismatchIcon = 14.dp

    // Empty table.
    val EmptyPaddingVertical = 28.dp
    val EmptyPaddingHorizontal = 16.dp

    // Grouping.
    val GroupGap = 8.dp
    val GroupHeaderMinHeight = 48.dp
    val GroupHeaderPaddingTop = 6.dp
    val GroupHeaderPaddingEnd = 12.dp
    val GroupHeaderPaddingBottom = 6.dp
    val GroupHeaderPaddingStart = 10.dp
    val GroupHeaderGap = 10.dp
    val GroupHeaderRowGap = 6.dp
    val GroupIcon = 20.dp
    val FxChipHeight = 28.dp
    val FxChipCorner = 8.dp

    // Footer.
    val FooterMinHeight = 40.dp
    val FooterFontSize = 12.sp
    val FooterValueFontSize = 13.sp
    val FooterMenuMinWidth = 240.dp
    val CustomPopoverWidth = 520.dp

    // fx marker.
    val FxHeight = 16.dp
    val FxPadding = 4.dp
    val FxCorner = 4.dp
    val FxFontSize = 10.sp

    // Board.
    val BoardColumnGap = 8.dp
    val BoardColumnWidth = 272.dp

    /** Card size Small / Large (ui-databases.md "Kind options in the view row"); Medium is [BoardColumnWidth]. */
    val BoardColumnWidthSmall = 232.dp
    val BoardColumnWidthLarge = 336.dp

    /** Swimlanes: a lane header (min 40 dp, 8 dp above), its 32 dp expand toggle; cells 2 dp under it, 4 dp corners. */
    val LaneHeaderMinHeight = 40.dp
    val LaneHeaderAbove = 8.dp
    val LaneToggle = 32.dp
    val LaneCellGap = 2.dp
    val LaneCellCorner = 4.dp

    /**
     * A lane cell's count line (user decision 2026-11-25): 20 dp at the cell's top, its text 12 dp in from the cell's
     * padding (the cards' content start); a collapsed lane keeps just this line per column (4 + 20 + 4 = 28 dp).
     */
    val LaneCountHeight = 20.dp
    val BoardColumnWidthPhone = 240.dp
    val BoardColumnCorner = 16.dp
    val BoardColumnPadding = 4.dp
    val BoardHeaderHeight = 40.dp
    val BoardHeaderStart = 12.dp
    val BoardHeaderEnd = 8.dp
    val CardGap = 2.dp
    val CardCorner = 4.dp
    val CardEndCorner = 12.dp
    val CardPaddingVertical = 10.dp
    val CardPaddingHorizontal = 12.dp
    val CardIcon = 18.dp
    val CardPropertiesInset = 26.dp
    val CardPropertiesRowGap = 2.dp
    val CardPropertiesColumnGap = 10.dp

    // Height handle.
    val HandleOverlap = 10.dp
    val HandleHitWidth = 72.dp
    val HandleHitHeight = 20.dp
    val HandlePillWidth = 32.dp
    val HandlePillWidthActive = 40.dp
    val HandlePillHeight = 4.dp
    val HandleDragThreshold = 3.dp

    // Popovers.
    val PopoverCorner = 20.dp
    val FilterPopoverWidth = 620.dp
    val FormulaPopoverWidth = 460.dp
    val PopoverMargin = 16.dp
}
