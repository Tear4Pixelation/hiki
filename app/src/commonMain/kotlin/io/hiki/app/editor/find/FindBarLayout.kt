package io.hiki.app.editor.find

import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * The measured widths [FindBarLayout.choose] decides with (docs/ui-find-replace.md §2.2). The bar measures its labels
 * with the real font, so toggles or translations that make it wider move the switch with them.
 */
internal data class FindBarWidths(
    /** Row 1 of the wide bar without the find field: the search segment's fixed parts, tools, chevron, the 2 dp gaps. */
    val wideFixed: Dp,
    /** The compact bar's second row (tools, gap, the chevron segment with its "Replace" label). */
    val compactToolsRowWithLabel: Dp,
    /** The compact replace row without its field, Replace and Replace all as labelled text buttons. */
    val compactReplaceFixedWithLabels: Dp,
    /** The same with Replace and Replace all as icon buttons. */
    val compactReplaceFixedIcons: Dp,
)

/** How the bar is laid out at a content width. */
internal sealed interface FindBarMode {
    val barWidth: Dp

    /** One row of three segments; [fieldWidth] is the find field's (160–360 dp). */
    data class Wide(override val barWidth: Dp, val fieldWidth: Dp) : FindBarMode

    /**
     * Search row, tools row, replace row, as wide as the content less the margins. [chevronLabel]: the chevron
     * segment says "Replace"; [replaceLabels]: Replace and Replace all are text buttons (else icons).
     */
    data class Compact(override val barWidth: Dp, val chevronLabel: Boolean, val replaceLabels: Boolean) : FindBarMode
}

/**
 * The narrow-window rule (§2.2, approved Q20): at least 16 dp to both edges of the content area; the find field shrinks
 * first (360 → 160 dp); when the wide bar doesn't fit even then, the compact layout; compact rows that still don't fit
 * drop labels, first the chevron's "Replace", then Replace / Replace all's.
 */
internal object FindBarLayout {
    val EdgeMargin = 16.dp
    val MinFieldWidth = 160.dp
    val MaxFieldWidth = 360.dp

    /** The smallest find or replace field a compact row keeps before it drops labels. */
    val MinCompactFieldWidth = 100.dp

    // The approved sizes (§2.1): 48 dp segments, 40 dp buttons, 8 dp side padding, 4 dp between items, 2 dp gaps.
    val SegmentPadding = 8.dp
    val ItemSpacing = 4.dp
    val ButtonSize = 40.dp
    val SegmentGap = 2.dp
    val CountWidth = 72.dp
    val CompactCountWidth = 44.dp

    /** Search segment without its field: icon slot, count, previous, next. */
    val searchSegmentFixed: Dp = SegmentPadding * 2 + ButtonSize + CountWidth + ButtonSize * 2 + ItemSpacing * 4

    /** Tools segment: the three toggles and ⋮. */
    val toolsSegment: Dp = SegmentPadding * 2 + ButtonSize * 4 + ItemSpacing * 3

    /** Chevron segment: expand and close. */
    val chevronSegment: Dp = SegmentPadding * 2 + ButtonSize * 2 + ItemSpacing

    /** The wide bar's row 1 without its field (384 − 160 + 2 + 188 + 2 + 100 = 516 dp with the approved toggles). */
    val wideFixed: Dp = searchSegmentFixed + SegmentGap + toolsSegment + SegmentGap + chevronSegment

    /** The widths for measured text: [replaceLabel] the chevron's "Replace", [replaceButton] / [replaceAllButton] the text buttons' labels. */
    fun widths(chevronLabel: Dp, replaceButtonLabel: Dp, replaceAllButtonLabel: Dp): FindBarWidths {
        // The compact chevron button: 16 dp before the label, 4 dp to the 20 dp chevron, 8 dp after it.
        val chevronButton = 16.dp + chevronLabel + ItemSpacing + 20.dp + 8.dp
        val compactChevronSegment = SegmentPadding * 2 + chevronButton
        val textButton = { label: Dp -> label + 12.dp * 2 }
        val replaceRowEnds = SegmentPadding * 2 + ButtonSize + ItemSpacing * 3
        return FindBarWidths(
            wideFixed = wideFixed,
            compactToolsRowWithLabel = toolsSegment + SegmentGap + compactChevronSegment,
            compactReplaceFixedWithLabels = replaceRowEnds + textButton(replaceButtonLabel) + textButton(replaceAllButtonLabel),
            compactReplaceFixedIcons = replaceRowEnds + ButtonSize * 2,
        )
    }

    fun choose(contentWidth: Dp, widths: FindBarWidths): FindBarMode {
        val available = (contentWidth - EdgeMargin * 2).coerceAtLeast(0.dp)
        if (available >= widths.wideFixed + MinFieldWidth) {
            val field = (available - widths.wideFixed).coerceIn(MinFieldWidth, MaxFieldWidth)
            return FindBarMode.Wide(barWidth = widths.wideFixed + field, fieldWidth = field)
        }
        val replaceLabels = widths.compactReplaceFixedWithLabels + MinCompactFieldWidth <= available
        val chevronLabel = replaceLabels && widths.compactToolsRowWithLabel <= available
        return FindBarMode.Compact(barWidth = available, chevronLabel = chevronLabel, replaceLabels = replaceLabels)
    }
}
