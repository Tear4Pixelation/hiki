package io.hiki.app.types

import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * Every measurement of the type editor (hiki/docs/ui-types.md), with the reference HTML's CSS where the spec names none
 * (Protiki/properties_types/types.html, default switches). Menus are the app's HikiMenu with its own values.
 */
internal object TypeMetrics {
    // Content column (page-like: the page editor's column)
    val ContentMaxWidth: Dp = 720.dp
    val ContentBottom: Dp = 96.dp

    // Breadcrumb (`.crumb`): 2 / 4 dp padding, 6 dp corners; drawn into the gap so "Types" stays where it was
    val CrumbPaddingHorizontal: Dp = 4.dp
    val CrumbPaddingVertical: Dp = 2.dp
    val CrumbCorner: Dp = 6.dp
    val CrumbGap: Dp = 4.dp

    // Overview
    val TitleToSubtitle: Dp = 4.dp
    val SubtitleToFilter: Dp = 20.dp
    val FilterHeight: Dp = 48.dp
    val FilterPadding: Dp = 16.dp
    val FilterGap: Dp = 12.dp
    val FilterToList: Dp = 16.dp
    val ListGap: Dp = 2.dp
    val ListOuterCorner: Dp = 16.dp
    val ListInnerCorner: Dp = 4.dp
    val OverviewRowMinHeight: Dp = 72.dp
    val OverviewRowPaddingStart: Dp = 16.dp
    val OverviewRowPaddingEnd: Dp = 8.dp
    val OverviewRowPaddingVertical: Dp = 8.dp
    val OverviewRowGap: Dp = 16.dp
    val TileSize: Dp = 40.dp
    val TileCorner: Dp = 12.dp
    val TileIcon: Dp = 24.dp
    /** `.ov-row > .sym` margin-right. */
    val ChevronEndMargin: Dp = 4.dp
    val EmptyPaddingVertical: Dp = 24.dp
    val EmptyPaddingHorizontal: Dp = 16.dp

    // "New type": M3 Expressive small extended FAB
    val FabHeight: Dp = 56.dp
    val FabCorner: Dp = 16.dp
    val FabPaddingStart: Dp = 16.dp
    val FabPaddingEnd: Dp = 20.dp
    val FabIconGap: Dp = 12.dp
    val FabIcon: Dp = 24.dp
    val FabInset: Dp = 24.dp
    val FabCompactInset: Dp = 16.dp
    /** Level 3 resting, level 4 hovered. */
    val FabElevation: Dp = 6.dp
    val FabHoverElevation: Dp = 8.dp
    const val FabStartScale: Float = 0.4f

    // Type screen header
    val HeadGap: Dp = 16.dp
    val IconButtonSize: Dp = 56.dp
    val IconButtonCorner: Dp = 16.dp
    val IconButtonOpenCorner: Dp = 28.dp
    val IconButtonTop: Dp = 4.dp
    val IconButtonIcon: Dp = 32.dp
    val MetaTop: Dp = 4.dp
    val MetaGap: Dp = 8.dp
    val TypeLabelHeight: Dp = 24.dp
    val TypeLabelCorner: Dp = 6.dp
    val TypeLabelPaddingStart: Dp = 6.dp
    val TypeLabelPaddingEnd: Dp = 8.dp
    val TypeLabelGap: Dp = 4.dp
    val TypeLabelIcon: Dp = 16.dp
    val MoreButton: Dp = 40.dp
    val MoreIcon: Dp = 24.dp
    val MoreTop: Dp = 12.dp

    // Properties container
    val PropertiesTop: Dp = 24.dp
    val ContainerCorner: Dp = 24.dp
    val ContainerPadding: Dp = 8.dp
    val HeaderHeight: Dp = 40.dp
    val HeaderPaddingStart: Dp = 12.dp
    val HeaderPaddingEnd: Dp = 4.dp
    val HeaderGap: Dp = 8.dp
    const val CountAlpha: Float = 0.8f
    val PropertyGap: Dp = 2.dp
    val EmptyListPaddingHorizontal: Dp = 12.dp
    val EmptyListPaddingTop: Dp = 12.dp
    val EmptyListPaddingBottom: Dp = 8.dp
    val FootTop: Dp = 4.dp

    // Collapsed property row
    val PropertyCorner: Dp = 16.dp
    val RowMinHeight: Dp = 48.dp
    val RowPaddingHorizontal: Dp = 4.dp
    val RowGap: Dp = 12.dp
    val DragSlotWidth: Dp = 24.dp
    val DragSlotHeight: Dp = 32.dp
    val DragIcon: Dp = 20.dp
    val PrimitiveIcon: Dp = 20.dp
    val NameMinWidth: Dp = 96.dp
    const val NameMaxFraction: Float = 0.4f
    const val ChoiceCountAlpha: Float = 0.7f
    val TagHeight: Dp = 20.dp
    val TagCorner: Dp = 6.dp
    val TagPadding: Dp = 6.dp
    val MarkerGap: Dp = 4.dp
    val MarkerIcon: Dp = 14.dp
    val MarkerIconGap: Dp = 2.dp
    val ChevronSlot: Dp = 40.dp
    val ChevronIcon: Dp = 24.dp

    // Subproperties (VISION.md §3, 2026-11-15): the + in a 40 dp slot like the chevron, children 20 dp in per level
    val AddSubpropertyIcon: Dp = 20.dp
    val SubpropertyIndent: Dp = 20.dp
    /** The least a subproperty's name column shrinks to while giving up its indentation. */
    val NestedNameMinWidth: Dp = 48.dp

    /** The "Preview name" field in its segment: up to 240 dp, at least 160 dp (proposed). */
    val PreviewNameFieldMaxWidth: Dp = 240.dp
    val PreviewNameFieldMinWidth: Dp = 160.dp

    // Expanded detail
    val DetailPaddingTop: Dp = 4.dp
    val DetailPaddingEnd: Dp = 16.dp
    val DetailPaddingBottom: Dp = 12.dp
    val DetailPaddingStart: Dp = 44.dp
    val DetailCompactPaddingStart: Dp = 12.dp
    val DetailGap: Dp = 12.dp
    val FieldLabelGap: Dp = 4.dp
    val FieldRowGap: Dp = 12.dp
    val NameFieldBasis: Dp = 200.dp
    val TypeFieldBasis: Dp = 220.dp
    val TypeFieldMinWidth: Dp = 180.dp
    val FieldHeight: Dp = 40.dp
    val FieldPadding: Dp = 12.dp

    /** M3 supporting text (an inline error) below a field: 4 dp, aligned with the field's text. */
    val SupportingTextTop: Dp = 4.dp
    val ChoiceGap: Dp = 8.dp
    val InputChipHeight: Dp = 32.dp
    val InputChipCorner: Dp = 8.dp
    val InputChipPaddingStart: Dp = 12.dp
    val InputChipPaddingEnd: Dp = 4.dp
    val InputChipGap: Dp = 4.dp
    val ChipCloseTarget: Dp = 24.dp
    val ChipCloseIcon: Dp = 18.dp
    val ChoiceFieldWidth: Dp = 130.dp
    val ChoiceFieldPadding: Dp = 10.dp
    val SwitchGap: Dp = 2.dp
    val SwitchOuterCorner: Dp = 12.dp
    val SwitchInnerCorner: Dp = 4.dp
    val SwitchRowMinHeight: Dp = 56.dp
    val SwitchRowPaddingStart: Dp = 12.dp
    val SwitchRowPaddingEnd: Dp = 8.dp
    val SwitchRowPaddingVertical: Dp = 8.dp
    val SwitchRowGap: Dp = 16.dp
    val SwitchRowIcon: Dp = 20.dp
    /** `.detail-foot` margin-top: -4 dp. */
    val FootPull: Dp = 4.dp

    // Type description
    val SectionTop: Dp = 32.dp
    val SectionHeaderGap: Dp = 8.dp
    val SectionHeaderIcon: Dp = 20.dp
    val SectionHeaderPaddingBottom: Dp = 8.dp
    val DividerThickness: Dp = 1.dp
    val BlocksPaddingVertical: Dp = 8.dp
    val BlocksMinHeight: Dp = 48.dp
    /** Divider to the first line of text: 8 dp, minus the blocks' own 3 dp padding (the editor's). */
    val DescriptionBlocksTop: Dp = 5.dp

    /** Below the description's last block: 8 dp + the 32 dp section gap - 3 dp block padding; a click there continues the text. */
    val DescriptionEndArea: Dp = 37.dp

    // Used by
    val WarnIcon: Dp = 18.dp
    val WarnGap: Dp = 4.dp
    val UsedRowMinHeight: Dp = 44.dp
    val UsedRowPaddingHorizontal: Dp = 16.dp
    val UsedRowGap: Dp = 12.dp
    val UsedRowIcon: Dp = 20.dp
    val BadIcon: Dp = 16.dp

    // Icon picker
    val PickerWidth: Dp = 376.dp
    val PickerCorner: Dp = 16.dp
    val PickerPadding: Dp = 12.dp
    val PickerPaddingBottom: Dp = 8.dp
    val PickerElevation: Dp = 6.dp
    val PickerSearchHeight: Dp = 48.dp
    val PickerSearchPadding: Dp = 16.dp
    val PickerSearchGap: Dp = 12.dp
    val PickerSearchIcon: Dp = 24.dp
    val PickerScrollTop: Dp = 8.dp
    val PickerBodyHeight: Dp = 296.dp
    val PickerSectionPaddingTop: Dp = 8.dp
    val PickerSectionPaddingBottom: Dp = 4.dp
    val PickerSectionPaddingHorizontal: Dp = 4.dp
    const val PickerColumns: Int = 8
    val PickerCell: Dp = 40.dp
    val PickerCellCorner: Dp = 12.dp
    val PickerCellIcon: Dp = 24.dp
    val PickerRowGap: Dp = 4.dp
    val PickerQueryTop: Dp = 4.dp
    val PickerFootTop: Dp = 4.dp
    val PickerFootMinHeight: Dp = 36.dp
    val PickerEmptyPaddingVertical: Dp = 24.dp
    val PickerEmptyPaddingHorizontal: Dp = 8.dp
    /** `.ip-scroll .thumb{right:-10px}`: the thumb sits in the picker's padding. */
    val PickerScrollbarOffset: Dp = 10.dp
    val PickerScrollbarInset: Dp = 4.dp
    val PopupGap: Dp = 4.dp
    const val PopupStartScale: Float = 0.92f

    // Dialogs (`.radios`, `.seg`)
    val DialogListTop: Dp = 16.dp
    val DialogListGap: Dp = 2.dp
    val DialogOuterCorner: Dp = 12.dp
    val DialogInnerCorner: Dp = 4.dp
    val RadioPaddingVertical: Dp = 10.dp
    val RadioPaddingHorizontal: Dp = 12.dp
    val RadioGap: Dp = 12.dp
    val RadioSize: Dp = 20.dp
    val RadioBorder: Dp = 2.dp
    val RadioDot: Dp = 10.dp
    val RadioTextGap: Dp = 2.dp
    val RadioFieldTop: Dp = 6.dp
    const val DisabledAlpha: Float = 0.38f
    val DependentTop: Dp = 20.dp
    val SegRowMinHeight: Dp = 40.dp
    val SegRowPaddingVertical: Dp = 8.dp
    val SegRowPaddingHorizontal: Dp = 12.dp
    val SegRowGap: Dp = 12.dp
    val SegOldMinWidth: Dp = 72.dp
    val SegNewMinWidth: Dp = 120.dp
    val SegIcon: Dp = 18.dp
    val SegIconGap: Dp = 4.dp

    // Sidebar "Types" header
    val TypesHeaderTop: Dp = 6.dp
    val TypesHeaderHeight: Dp = 40.dp
    val TypesHeaderPaddingStart: Dp = 16.dp
    val TypesHeaderPaddingEnd: Dp = 5.dp

    // Computed properties (ui-types.md "Formula field", "Functions reference")
    val FormulaGap: Dp = 4.dp
    val FormulaLabelRowHeight: Dp = 32.dp
    val FormulaLabelPullTop: Dp = 6.dp
    val FormulaLabelPullBottom: Dp = 2.dp
    val PreviewGap: Dp = 6.dp
    val PreviewArrowIcon: Dp = 18.dp
    val PreviewPageHeight: Dp = 32.dp
    val PreviewPageCorner: Dp = 8.dp
    val PreviewPagePaddingStart: Dp = 12.dp
    val PreviewPagePaddingEnd: Dp = 4.dp
    val FunctionsSheetWidth: Dp = 360.dp

    /** "no formula yet" in "Computed · no formula yet". */
    const val NoFormulaAlpha: Float = 0.7f

    /** At or below this width the Functions sheet overlays the content instead of pushing it. */
    val FunctionsSheetPushMinWidth: Dp = 900.dp

    // Motion: the detail grows with default spatial (500 ms) and shrinks with emphasized (300 ms)
    const val CollapseDurationMillis: Int = 300
    val EmphasizedEasing = CubicBezierEasing(0.2f, 0f, 0f, 1f)
}
