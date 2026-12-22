package io.hiki.app.editor

import kotlin.math.abs

/**
 * Where the floating formatting bar goes horizontally (hiki/docs/ui-formatting-bar.md, "Behaviour", proposed — for
 * user review). Pure, in pixels, so the rule is testable without a layout. Positions are the bar's centre, since the
 * bar is anchored at its centre (a button springing wider grows it both ways).
 *
 * The bar is centred over the selection's first line. While it stays up, it keeps its position unless the new place
 * would be "a lot" away, so applying a format (which adds or removes markers and shifts the selection a little) does
 * not make it jump.
 */
internal object FormattingBarPlacement {
    /** Where the bar was last put: its centre and the selection line it pointed to. */
    data class Placed(val centerX: Float, val lineKey: Any)

    /** The selection the bar points to: its first line ([lineKey] identifies it) and its centre. */
    data class Target(val lineKey: Any, val centerX: Float)

    /** The bar's centre over [centerX], the bar kept [margin] from both sides of a container [containerWidth] wide. */
    fun centredX(centerX: Float, barWidth: Int, containerWidth: Int, margin: Int): Float {
        val half = barWidth / 2f
        val lowest = margin + half
        val highest = (containerWidth - margin - half).coerceAtLeast(lowest)
        return centerX.coerceIn(lowest, highest)
    }

    /**
     * The bar's centre for [target]: [previous]'s when the bar is already up ([previous] not null) and all of these
     * hold, else the centred position ([centredX]):
     * - the selection's first line is the same ([Target.lineKey]);
     * - the centred position is at most [threshold] away from [previous];
     * - the bar would still be on screen (at least [margin] from both sides).
     *
     * So a kept bar is never more than [threshold] from where it would be centred, and always over the selection.
     */
    fun resolveX(previous: Placed?, target: Target, barWidth: Int, containerWidth: Int, margin: Int, threshold: Int): Float {
        val centred = centredX(target.centerX, barWidth, containerWidth, margin)
        if (previous == null || previous.lineKey != target.lineKey) return centred
        if (abs(centred - previous.centerX) > threshold) return centred
        if (centredX(previous.centerX, barWidth, containerWidth, margin) != previous.centerX) return centred
        return previous.centerX
    }
}
