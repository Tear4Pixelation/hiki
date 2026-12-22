package io.hiki.app.icons

import androidx.compose.ui.graphics.vector.ImageVector

/**
 * Glyphs of the canvas (docs/canvas.md §6.4, mockups/canvas.html): Material Symbols Rounded, generated into
 * [FontSymbols] by app/scripts/generate-font-symbols.py from the font in tools/fonts (rerun it after naming a new one).
 */
internal object CanvasSymbols {
    /** `dashboard_customize`: a canvas page (decided 13). */
    val DashboardCustomize: ImageVector get() = FontSymbols.DashboardCustomize
    val DashboardCustomizeFilled: ImageVector get() = FontSymbols.DashboardCustomizeFilled

    val Select: ImageVector get() = FontSymbols.ArrowSelectorTool
    val Hand: ImageVector get() = FontSymbols.PanTool
    val Frame: ImageVector get() = FontSymbols.CropFree
    val Arrow: ImageVector get() = FontSymbols.ArrowRightAlt

    /** Jump to item. */
    val CenterFocus: ImageVector get() = FontSymbols.CenterFocusStrong
    val BringToFront: ImageVector get() = FontSymbols.FlipToFront
    val SendToBack: ImageVector get() = FontSymbols.FlipToBack

    /** A compact comment pin's glyph (filled). */
    val ChatBubble: ImageVector get() = FontSymbols.ChatBubbleFilled

    /** "No colour" in the item toolbar and the palette (`block`: a circle with a slash). */
    val NoColor: ImageVector get() = FontSymbols.Block

    // Arrows (C2, §6.3): route, heads, dash, label.
    val RouteStraight: ImageVector get() = FontSymbols.DiagonalLine
    val RouteElbow: ImageVector get() = FontSymbols.SubdirectoryArrowRight
    val RouteCurved: ImageVector get() = FontSymbols.LineCurve
    val HeadsNone: ImageVector get() = FontSymbols.LineEnd
    val HeadsEnd: ImageVector get() = FontSymbols.LineEndArrowNotch
    val HeadsBoth: ImageVector get() = FontSymbols.ArrowRange
    val Dash: ImageVector get() = FontSymbols.LineStyle
    val Label: ImageVector get() = FontSymbols.TextFields

    // Groups and align/distribute (C2).
    val Group: ImageVector get() = FontSymbols.AdGroup
    val Ungroup: ImageVector get() = FontSymbols.Ungroup
    val AlignLeft: ImageVector get() = FontSymbols.AlignHorizontalLeft
    val AlignCenterHorizontally: ImageVector get() = FontSymbols.AlignHorizontalCenter
    val AlignRight: ImageVector get() = FontSymbols.AlignHorizontalRight
    val AlignTop: ImageVector get() = FontSymbols.AlignVerticalTop
    val AlignCenterVertically: ImageVector get() = FontSymbols.AlignVerticalCenter
    val AlignBottom: ImageVector get() = FontSymbols.AlignVerticalBottom
    val DistributeHorizontally: ImageVector get() = FontSymbols.HorizontalDistribute
    val DistributeVertically: ImageVector get() = FontSymbols.VerticalDistribute

    // Sizing (review round 1, #6): Fit content / Fixed size, open a fixed card in full and back.
    val FitContent: ImageVector get() = FontSymbols.FitPageHeight
    val FixedSize: ImageVector get() = FontSymbols.AspectRatio
    val OpenInFull: ImageVector get() = FontSymbols.OpenInFull
    val CloseFullscreen: ImageVector get() = FontSymbols.CloseFullscreen

    // Existing symbols.
    val Text: ImageVector get() = EditorSymbols.Title
    val PageCard: ImageVector get() = MaterialSymbols.Description
    val Image: ImageVector get() = ImageSymbols.Image
    val Embed: ImageVector get() = EmbedSymbols.Stacks
    val DragIndicator: ImageVector get() = DatabaseSymbols.DragIndicator
    val AddComment: ImageVector get() = CommentSymbols.AddComment
    val Add: ImageVector get() = MaterialSymbols.Add
    val Remove: ImageVector get() = MaterialSymbols.Remove
    val Delete: ImageVector get() = MaterialSymbols.Delete
    val MoreVert: ImageVector get() = EditorSymbols.MoreVert
    val Close: ImageVector get() = MaterialSymbols.Close
    val ContentCopy: ImageVector get() = EditorSymbols.ContentCopy
    val Link: ImageVector get() = EditorSymbols.Link
    val ArrowUpward: ImageVector get() = DatabaseSymbols.ArrowUpward
    val ArrowDownward: ImageVector get() = DatabaseSymbols.ArrowDownward
}
