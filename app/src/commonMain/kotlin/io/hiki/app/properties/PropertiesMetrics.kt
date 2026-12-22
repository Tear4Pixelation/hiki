package io.hiki.app.properties

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Every measurement of the page properties (hiki/docs/ui-properties.md), with the reference HTML's CSS where the spec
 * names none (Protiki/properties_types/properties.html, default switches). Menus use the app's [io.hiki.app.ui.menu]
 * component and its own values (user decision).
 */
internal object PropertiesMetrics {
    // Page head (spec "Tags line", "Type chips")
    /** `.page-title` margin-bottom. */
    val TitleBottom: Dp = 2.dp

    /** `.tags-row` min-height: the line's 4 dp padding + 20 dp text. */
    val TagsRowHeight: Dp = 28.dp
    val TagsLinePaddingHorizontal: Dp = 8.dp
    val TagsLinePaddingVertical: Dp = 4.dp
    val TagsLineCorner: Dp = 8.dp
    val TagGap: Dp = 10.dp
    val TagsFieldMaxWidth: Dp = 480.dp
    const val TagsHoverAlpha: Float = 0.04f
    val TagsToChips: Dp = 5.dp

    val ChipHeight: Dp = 32.dp
    val ChipCorner: Dp = 8.dp
    val ChipGap: Dp = 8.dp
    val ChipIcon: Dp = 18.dp
    val ChipInnerGap: Dp = 8.dp
    val TypeChipPaddingStart: Dp = 8.dp
    val TypeChipPaddingEnd: Dp = 4.dp
    /** `.type-chip .warn` margin-left -4 dp: the warning sits 4 dp after the name. */
    val ChipWarningGap: Dp = 4.dp
    val ChipCloseTarget: Dp = 24.dp
    const val ChipCloseHoverAlpha: Float = 0.12f
    val AddChipPaddingStart: Dp = 8.dp
    val AddChipPaddingEnd: Dp = 16.dp
    val AddChipBorder: Dp = 1.dp

    // Segmented container (spec "Segmented container")
    val ChipsToContainer: Dp = 5.dp
    /** Above the add row when "+ Add property" is used on an empty page. */
    val EmptyActionsTop: Dp = 5.dp

    // Empty header (spec "Empty header", decided 2026-11-17): a page without tags, types or properties
    /**
     * The gap under the title that the hover/focus chips overlay: [TitleBottom] + this = 34 dp from the title's line
     * box to the first block, which then starts with its own 3 dp padding. It is exactly the chips' height, so they sit
     * 2 dp under the title's line box (below its descenders) and end where the first block begins: no text is covered.
     */
    val EmptyHeaderGap: Dp = ChipHeight
    /** The chips' entrance: from this scale (the search entrance's 0.88) to 1, with the fade. */
    const val EmptyChipsStartScale: Float = 0.88f
    val ContainerBottom: Dp = 24.dp
    val OuterCorner: Dp = 24.dp
    val InnerCorner: Dp = 4.dp
    val SegmentGap: Dp = 2.dp
    val SegmentPadding: Dp = 8.dp

    // Properties line
    val LineHeight: Dp = 40.dp
    val LineCorner: Dp = 16.dp
    val LinePaddingStart: Dp = 12.dp
    val LineGap: Dp = 4.dp
    val LabelBadgeGap: Dp = 6.dp
    val ChevronSlot: Dp = 40.dp
    val BadgeSize: Dp = 16.dp
    val BadgePaddingHorizontal: Dp = 4.dp
    const val LineHoverAlpha: Float = 0.08f

    // Preview (collapsed)
    val PreviewPaddingVertical: Dp = 8.dp
    val PreviewPaddingStart: Dp = 12.dp
    val PreviewColumnGap: Dp = 16.dp
    val PreviewRowGap: Dp = 4.dp
    val PreviewDotMargin: Dp = 8.dp

    // Segment header ("Book", "Own properties")
    val GroupHeadHeight: Dp = 32.dp
    val GroupHeadPaddingStart: Dp = 16.dp
    val GroupHeadPaddingEnd: Dp = 8.dp
    val GroupHeadGap: Dp = 8.dp
    val GroupHeadIcon: Dp = 16.dp
    val GroupHeadWarningGap: Dp = 4.dp

    // Rows (spec "Groups: segmented rows", "Rows")
    val RowGap: Dp = 2.dp
    val RowOuterCorner: Dp = 16.dp
    val RowInnerCorner: Dp = 4.dp
    val RowMinHeight: Dp = 44.dp
    /** Nested rows inside an opened instance or group (`.row`): 40 dp, 12 dp corners. */
    val NestedRowMinHeight: Dp = 40.dp
    val NestedRowCorner: Dp = 12.dp
    val RowPaddingStart: Dp = 8.dp
    val RowPaddingEnd: Dp = 4.dp
    val RowInnerGap: Dp = 8.dp
    const val RowHoverAlpha: Float = 0.08f
    val LabelWidth: Dp = 168.dp
    val NarrowLabelWidth: Dp = 120.dp
    val NarrowWindow: Dp = 600.dp
    val IndentStep: Dp = 20.dp
    val LabelGap: Dp = 6.dp
    /** `.chev` 24 dp with margin-right -2 dp: 4 dp to the icon. */
    val LabelChevronSlot: Dp = 24.dp
    val LabelChevronToIcon: Dp = 4.dp
    val LabelChevronIcon: Dp = 20.dp
    val PrimitiveIcon: Dp = 18.dp
    val ValuePaddingVertical: Dp = 4.dp
    val ValueGap: Dp = 6.dp
    val MoreButton: Dp = 32.dp
    val MoreIcon: Dp = 20.dp
    val ChildrenPaddingBottom: Dp = 4.dp

    // Values (spec "Values")
    /** `.val-input` / `.val-btn`: 6 / 8 dp padding, pulled 8 dp to the start so the text lines up with the column. */
    val ValueFieldPaddingHorizontal: Dp = 8.dp
    val ValueFieldPaddingVertical: Dp = 6.dp
    val ValueFieldPull: Dp = 8.dp
    val ValueFieldCorner: Dp = 4.dp
    val ValueFieldIndicator: Dp = 2.dp
    val ValueButtonCorner: Dp = 8.dp
    val ValueButtonGap: Dp = 6.dp
    val DropIcon: Dp = 20.dp
    val WarningIcon: Dp = 18.dp
    val MissingGap: Dp = 4.dp
    const val ValueHoverAlpha: Float = 0.04f
    const val ButtonHoverAlpha: Float = 0.08f
    val CheckboxTarget: Dp = 40.dp
    val InputChipPaddingStart: Dp = 12.dp
    val InputChipPaddingEnd: Dp = 4.dp
    val InputChipGap: Dp = 4.dp
    val ListAddButton: Dp = 32.dp
    val ListFieldWidth: Dp = 120.dp
    val ListFieldPadding: Dp = 10.dp
    val TypeTagHeight: Dp = 20.dp
    val TypeTagCorner: Dp = 6.dp
    val TypeTagPadding: Dp = 6.dp

    // "+ Add property" and the add row (spec "Adding a property")
    val FootPaddingTop: Dp = 4.dp
    val TextButtonHeight: Dp = 40.dp
    /** "Set to empty" next to "Missing": a compact text button that fits the 32 dp row. */
    val SetEmptyButtonHeight: Dp = 24.dp
    val TextButtonPadding: Dp = 12.dp
    val TextButtonIcon: Dp = 20.dp
    val TextButtonIconGap: Dp = 8.dp
    val AddRowMinHeight: Dp = 48.dp
    val AddRowPaddingStart: Dp = 8.dp
    val AddRowPadding: Dp = 4.dp
    val AddRowGap: Dp = 8.dp
    val AddFieldHeight: Dp = 40.dp
    val AddFieldPadding: Dp = 12.dp
    val AddFieldIndicator: Dp = 1.dp
    val AddFieldFocusedIndicator: Dp = 2.dp
    val TypeFieldWidth: Dp = 200.dp
    val TypeFieldMinWidth: Dp = 140.dp
    val TypeFieldPaddingEnd: Dp = 4.dp
    val TypeFieldIcon: Dp = 20.dp
    val NameFieldBasis: Dp = 180.dp
    val TonalButtonPadding: Dp = 16.dp
    val CancelButton: Dp = 32.dp

    // Type dropdown (spec "Type dropdown"; the menu's own values come from HikiMenuDefaults)
    val DropdownWidth: Dp = 300.dp
    val DropdownVisibleRows: Int = 5
    val DropdownSearchHeight: Dp = 44.dp
    val DropdownSearchCorner: Dp = 12.dp
    val DropdownSearchPadding: Dp = 16.dp
    val DropdownSearchGap: Dp = 12.dp
    val DropdownSearchIcon: Dp = 20.dp
    val DropdownScrollbarInset: Dp = 4.dp
    val DialogScrollbarInset: Dp = 8.dp

    // "Choose a type" dialog
    val DialogCorner: Dp = 28.dp
    val DialogPadding: Dp = 24.dp
    val DialogMaxWidth: Dp = 560.dp
    val DialogMinWidth: Dp = 280.dp
    val DialogHeadlineBottom: Dp = 16.dp
    val DialogSearchHeight: Dp = 48.dp
    val DialogSearchGap: Dp = 12.dp
    val DialogSearchPadding: Dp = 16.dp
    val DialogSearchBottom: Dp = 8.dp
    val DialogListMaxHeight: Dp = 420.dp
    const val DialogListMaxWindowFraction: Float = 0.55f
    val DialogGroupHeadTop: Dp = 12.dp
    val DialogGroupHeadBottom: Dp = 6.dp
    val DialogGroupHeadStart: Dp = 4.dp
    val DialogRowMinHeight: Dp = 56.dp
    val DialogRowPaddingVertical: Dp = 8.dp
    val DialogRowPaddingHorizontal: Dp = 16.dp
    val DialogRowGap: Dp = 16.dp
    /** The half-height actions strip (user decision): 6 dp above, a 32 dp text button, 6 dp below. */
    val CompactActionsGap: Dp = 6.dp
    val CompactButtonHeight: Dp = 32.dp

    // Remove-type dialog values (`.dialog .vals`)
    val DialogValuesTop: Dp = 16.dp
    val DialogValueGap: Dp = 2.dp
    val DialogValueOuterCorner: Dp = 12.dp
    val DialogValueInnerCorner: Dp = 4.dp
    val DialogValuePaddingVertical: Dp = 8.dp
    val DialogValuePaddingHorizontal: Dp = 12.dp
    val DialogValueNameWidth: Dp = 96.dp

    // Docked date picker
    val PickerWidth: Dp = 328.dp
    val PickerCorner: Dp = 16.dp
    val PickerPaddingTop: Dp = 4.dp
    val PickerPaddingHorizontal: Dp = 12.dp
    val PickerPaddingBottom: Dp = 8.dp
    val PickerHeadHeight: Dp = 48.dp
    val PickerHeadPaddingStart: Dp = 8.dp
    val PickerCell: Dp = 40.dp
    val PickerRowGap: Dp = 2.dp
    val PickerFootTop: Dp = 4.dp
    val PickerFootGap: Dp = 4.dp
    val PickerTodayRing: Dp = 1.dp
    val PickerElevation: Dp = 6.dp
    val PopupGap: Dp = 4.dp

    // Motion (spec "Motion")
    const val SegmentDelayMillis: Long = 60
    const val SegmentStaggerMillis: Long = 40
    const val RowDelayMillis: Long = 120
    const val RowStaggerMillis: Long = 30
    const val RowStartScale: Float = 0.88f
    const val PreviewFadeInDelayMillis: Long = 120

    /** "emphasized (350 ms, no overshoot)" for collapsing: M3's emphasized easing. */
    const val EmphasizedDurationMillis: Int = 350
    val EmphasizedEasing = CubicBezierEasing(0.2f, 0f, 0f, 1f)
}
