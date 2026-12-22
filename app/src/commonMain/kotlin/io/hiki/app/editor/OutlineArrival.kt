package io.hiki.app.editor

import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.Stable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.hiki.core.markdown.BlockSyntax
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId

/**
 * A heading reached from the outline (docs/ui-outline.md §4): `secondaryContainer` behind its text for
 * [DURATION_MILLIS], fading in over the first 12 %, held until 55 %, then fading out (the approved mockup's `arrive`).
 * [progress] runs from 0 to 1 once; the editor reads it while drawing.
 */
@Stable
class OutlineArrival(val blockId: BlockId) {
    val progress = Animatable(0f)

    /** The tint's opacity at [progress]. */
    val alpha: Float
        get() {
            val value = progress.value
            return when {
                value <= 0f || value >= 1f -> 0f
                value < FADE_IN_END -> value / FADE_IN_END
                value <= HOLD_END -> 1f
                else -> (1f - value) / (1f - HOLD_END)
            }
        }

    companion object {
        const val DURATION_MILLIS: Int = 1600
        private const val FADE_IN_END = 0.12f
        private const val HOLD_END = 0.55f
    }
}

/** The tint reaches 8 dp past the text on each side, 4 dp above its first line and 2 dp below the block, 8 dp corners. */
private val ArrivalOverhang = 8.dp
private val ArrivalAboveText = 4.dp
private val ArrivalBelowBlock = 2.dp
private val ArrivalCorner = 8.dp

/** Draws [OutlineArrival]'s tint behind [block] while it is the one arrived at (reads the state in the draw phase only). */
internal fun Modifier.outlineArrivalTint(editor: PageEditorState, block: Block, color: Color): Modifier = drawBehind {
    val arrival = editor.outlineArrival ?: return@drawBehind
    if (arrival.blockId != block.id) return@drawBehind
    val alpha = arrival.alpha
    if (alpha <= 0f) return@drawBehind
    val top = (blockPadding(BlockSyntax.of(block.text).innerKind).calculateTopPadding() - ArrivalAboveText).toPx()
    val overhang = ArrivalOverhang.toPx()
    drawRoundRect(
        color = color.copy(alpha = color.alpha * alpha),
        topLeft = Offset(-overhang, top),
        size = Size(size.width + 2 * overhang, size.height - top + ArrivalBelowBlock.toPx()),
        cornerRadius = CornerRadius(ArrivalCorner.toPx()),
    )
}

/** The editor list's item index of block [blockIndex] (the page header comes first). */
internal fun editorItemIndexOf(blockIndex: Int): Int = blockIndex + HEADER_ITEM_COUNT

/**
 * From the top of block [blockIndex]'s list item to the top of its first line of text: the insets of its quotes and
 * callouts ([BlockFrames]) and the block's own padding (16 dp above H1 and H2, 12 dp above H3).
 */
internal fun textTopInset(editor: PageEditorState, blockIndex: Int): Dp {
    val block = editor.blocks.getOrNull(blockIndex) ?: return 0.dp
    val frames = BlockFrames.of(editor.containerStructure.getOrNull(blockIndex).orEmpty(), blockIndex, editor::isFoldable, editor::isCollapsed)
    return frames.topInset + blockPadding(BlockSyntax.of(block.text).innerKind).calculateTopPadding()
}
