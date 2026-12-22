package io.hiki.core.operations

import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.text.BlockText
import io.hiki.core.text.TextDelta

/**
 * What a character-level text change writes (docs/rtc-r5.md §6): a block's text (`block.textDelta`) or a page's title
 * (`page.titleDelta`). Both are the same text CRDT, so the writer's client rule, selective undo and the live feed join
 * treat them alike through [TextChanges].
 */
sealed interface TextTarget {
    data class OfBlock(val blockId: BlockId) : TextTarget

    data class OfTitle(val pageId: PageId) : TextTarget
}

/** The text deltas of an operation, block text and titles alike ([TextTarget]). */
object TextChanges {
    /** The target of a text delta change, or null for any other change. */
    fun targetOf(change: Change): TextTarget? = when (change) {
        is Change.BlockTextDelta -> TextTarget.OfBlock(change.blockId)
        is Change.PageTitleDelta -> TextTarget.OfTitle(change.pageId)
        else -> null
    }

    /** The delta of a text delta change, or null for any other change. */
    fun deltaOf(change: Change): TextDelta? = when (change) {
        is Change.BlockTextDelta -> change.delta
        is Change.PageTitleDelta -> change.delta
        else -> null
    }

    /** True for `block.textDelta` and `page.titleDelta`. */
    fun isTextDelta(change: Change): Boolean = change is Change.BlockTextDelta || change is Change.PageTitleDelta

    /** The text delta change of [target] carrying [delta]. */
    fun changeOf(target: TextTarget, delta: TextDelta): Change = when (target) {
        is TextTarget.OfBlock -> Change.BlockTextDelta(target.blockId, delta)
        is TextTarget.OfTitle -> Change.PageTitleDelta(target.pageId, delta)
    }

    /** The text CRDT of [target] as [reader] holds it, or null when the row is missing or its state unreadable. */
    suspend fun stateOf(reader: RowReader, target: TextTarget): BlockText? = when (target) {
        is TextTarget.OfBlock -> reader.block(target.blockId)?.let(BlockTexts::stateOf)
        is TextTarget.OfTitle -> reader.page(target.pageId)?.let(PageTitles::stateOf)
    }
}
