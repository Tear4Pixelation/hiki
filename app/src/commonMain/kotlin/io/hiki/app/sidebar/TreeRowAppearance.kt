package io.hiki.app.sidebar

/** How the user is interacting: decides row height and how extras are revealed (spec "Reveal"). */
enum class InputKind { Pointer, Touch }

/** Interaction state of one segment of a split row, which drives its inner corners. */
enum class SegmentInteraction { Rest, HoveredOrFocused, Pressed }

/** Inputs of [deriveTreeRowAppearance]. */
data class TreeRowState(
    val hasChevron: Boolean,
    val isExpanded: Boolean,
    /** The row shows the current page (never true for pinned rows, see the mockup). */
    val isSelected: Boolean,
    val isHovered: Boolean,
    val hasFocusWithin: Boolean,
    val isMenuOpen: Boolean,
    val inputKind: InputKind,
    /** Multiselect is on (docs/ui-sidebar.md "Multiselect"): no hover extras, only an open menu keeps them. */
    val isSelecting: Boolean = false,
)

/** The discrete visual state of a tree row; the UI animates between these. */
data class TreeRowAppearance(
    /** "Add subpage" and "More" are visible in the trailing segment. */
    val extrasRevealed: Boolean,
    /** Two segments with a 2 dp gap and small inner corners; otherwise one full pill. */
    val isSplit: Boolean,
    /** The trailing segment is a full circle/pill (expanded row with chevron). */
    val trailingFullyRound: Boolean,
    /** The chevron is nudged −1 dp horizontally (optical centering in the collapsed split shape). */
    val chevronOpticalOffset: Boolean,
)

fun deriveTreeRowAppearance(state: TreeRowState): TreeRowAppearance {
    val revealedByInput = when (state.inputKind) {
        InputKind.Pointer -> state.isHovered
        // Touch has no hover: the current page's row always shows its extras.
        InputKind.Touch -> state.isSelected
    }
    // Keyboard focus and an open menu keep the extras visible with either input kind.
    val extrasRevealed = if (state.isSelecting) state.isMenuOpen else revealedByInput || state.hasFocusWithin || state.isMenuOpen
    val isSplit = state.hasChevron || extrasRevealed
    val trailingFullyRound = state.hasChevron && state.isExpanded
    return TreeRowAppearance(
        extrasRevealed = extrasRevealed,
        isSplit = isSplit,
        trailingFullyRound = trailingFullyRound,
        chevronOpticalOffset = state.hasChevron && !state.isExpanded,
    )
}

/** Split-button inner corner radius in dp for a segment (spec: 4 at rest, 8 hovered/focused, 12 pressed). */
fun innerCornerRadiusDp(interaction: SegmentInteraction): Float = when (interaction) {
    SegmentInteraction.Rest -> 4f
    SegmentInteraction.HoveredOrFocused -> 8f
    SegmentInteraction.Pressed -> 12f
}

fun segmentInteraction(isPressed: Boolean, isHoveredOrFocused: Boolean): SegmentInteraction = when {
    isPressed -> SegmentInteraction.Pressed
    isHoveredOrFocused -> SegmentInteraction.HoveredOrFocused
    else -> SegmentInteraction.Rest
}
