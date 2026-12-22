package io.hiki.app.sidebar

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TreeRowAppearanceTest {
    private val restingLeaf = TreeRowState(
        hasChevron = false,
        isExpanded = false,
        isSelected = false,
        isHovered = false,
        hasFocusWithin = false,
        isMenuOpen = false,
        inputKind = InputKind.Pointer,
    )

    @Test
    fun restingLeafIsOnePill() {
        assertEquals(
            TreeRowAppearance(extrasRevealed = false, isSplit = false, trailingFullyRound = false, chevronOpticalOffset = false),
            deriveTreeRowAppearance(restingLeaf),
        )
    }

    @Test
    fun selectedLeafIsOnePillUntilHoveredWithPointer() {
        val selected = restingLeaf.copy(isSelected = true)
        assertFalse(deriveTreeRowAppearance(selected).isSplit)
        val hovered = deriveTreeRowAppearance(selected.copy(isHovered = true))
        assertTrue(hovered.extrasRevealed)
        assertTrue(hovered.isSplit)
    }

    @Test
    fun rowWithChevronIsAlwaysSplit() {
        val collapsed = deriveTreeRowAppearance(restingLeaf.copy(hasChevron = true))
        assertTrue(collapsed.isSplit)
        assertFalse(collapsed.extrasRevealed)
        assertFalse(collapsed.trailingFullyRound)
        assertTrue(collapsed.chevronOpticalOffset)

        val expanded = deriveTreeRowAppearance(restingLeaf.copy(hasChevron = true, isExpanded = true))
        assertTrue(expanded.trailingFullyRound)
        assertFalse(expanded.chevronOpticalOffset)
    }

    @Test
    fun expandedFlagWithoutChevronHasNoEffect() {
        val appearance = deriveTreeRowAppearance(restingLeaf.copy(isExpanded = true))
        assertFalse(appearance.trailingFullyRound)
        assertFalse(appearance.isSplit)
    }

    @Test
    fun focusAndOpenMenuRevealExtrasWithEitherInput() {
        for (inputKind in InputKind.entries) {
            assertTrue(deriveTreeRowAppearance(restingLeaf.copy(inputKind = inputKind, hasFocusWithin = true)).extrasRevealed)
            assertTrue(deriveTreeRowAppearance(restingLeaf.copy(inputKind = inputKind, isMenuOpen = true)).extrasRevealed)
        }
    }

    @Test
    fun touchRevealsExtrasOnTheSelectedRowOnly() {
        val touch = restingLeaf.copy(inputKind = InputKind.Touch)
        assertTrue(deriveTreeRowAppearance(touch.copy(isSelected = true)).extrasRevealed)
        assertFalse(deriveTreeRowAppearance(touch).extrasRevealed)
        // Hover (e.g. an emulated pointer) does not reveal in touch mode.
        assertFalse(deriveTreeRowAppearance(touch.copy(isHovered = true)).extrasRevealed)
    }

    @Test
    fun pointerDoesNotRevealOnSelectionAlone() {
        assertFalse(deriveTreeRowAppearance(restingLeaf.copy(isSelected = true)).extrasRevealed)
    }

    @Test
    fun innerCornersFollowTheSplitButtonSpec() {
        assertEquals(4f, innerCornerRadiusDp(segmentInteraction(isPressed = false, isHoveredOrFocused = false)))
        assertEquals(8f, innerCornerRadiusDp(segmentInteraction(isPressed = false, isHoveredOrFocused = true)))
        assertEquals(12f, innerCornerRadiusDp(segmentInteraction(isPressed = true, isHoveredOrFocused = true)))
        assertEquals(12f, innerCornerRadiusDp(segmentInteraction(isPressed = true, isHoveredOrFocused = false)))
    }

    @Test
    fun rowHeightDependsOnInputKind() {
        assertEquals(40f, SidebarMetrics.rowHeight(InputKind.Pointer).value)
        assertEquals(48f, SidebarMetrics.rowHeight(InputKind.Touch).value)
        assertEquals(220f, SidebarMetrics.clampRailWidthDp(100f))
        assertEquals(480f, SidebarMetrics.clampRailWidthDp(900f))
    }
}
