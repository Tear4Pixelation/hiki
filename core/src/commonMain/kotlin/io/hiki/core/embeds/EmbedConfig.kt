package io.hiki.core.embeds

import io.hiki.core.databases.canonical
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.model.isValidUuid
import io.hiki.core.operations.OperationLimits
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.ordering.FractionalIndexing
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.intOrNull

/** The fence's info string of an embed block (docs/embeds.md §2.1). */
const val EMBED_INFO_STRING: String = "hiki-embed"

/**
 * One end of a [BlockRange]: a stored block order key `(position, blockId)` of the source page (docs/embeds.md §2.2).
 * It is a key, not a row: it holds after the block it was taken from is deleted, moved or merged away. The block id
 * also labels "Edit range" (it re-opens with that block checked when it still exists).
 */
@Serializable
data class RangeBound(
    @SerialName("pos") val position: FractionalIndex,
    @SerialName("block") val blockId: BlockId,
) {
    /** Compares the order key `(position, id)` of [block] with this bound's, exactly as [io.hiki.core.model.blockOrder]. */
    fun compareToKeyOf(block: Block): Int {
        val byPosition = position.compareTo(block.position)
        return if (byPosition != 0) byPosition else blockId.value.compareTo(block.id.value)
    }

    companion object {
        /** The bound at [block]'s current order key. */
        fun of(block: Block): RangeBound = RangeBound(block.position, block.id)
    }
}

/**
 * A stretch of a page's block order (docs/embeds.md §2.2): every block whose key `(position, id)` is at or after [from]
 * and before [until]. A null [from] is the page start, a null [until] the page end; both null is the whole page.
 * Shared by embeds, select mode's Range purpose and (later) block-range comments.
 */
data class BlockRange(val from: RangeBound?, val until: RangeBound?) {
    /** Both ends open: the whole page, blocks added at the top included. */
    val isWholePage: Boolean get() = from == null && until == null

    /** Whether [block]'s order key is inside: `from ≤ key < until`. Says nothing about the block's page or deletion. */
    fun contains(block: Block): Boolean {
        if (from != null && from.compareToKeyOf(block) > 0) return false
        if (until != null && until.compareToKeyOf(block) <= 0) return false
        return true
    }

    companion object {
        val WHOLE_PAGE: BlockRange = BlockRange(null, null)

        /**
         * The range of a selection of [orderedBlocks] (a page's live blocks in [io.hiki.core.model.blockOrder]) from
         * [firstIndex] to [lastIndex], both inclusive: from the first selected block's key until the key of the block
         * after the last selected one, or open at the end when the last selected block is the page's last. So a block
         * typed after the last selected one (Enter at its end) is inside, one inserted before the first is not.
         */
        fun ofSelection(orderedBlocks: List<Block>, firstIndex: Int, lastIndex: Int): BlockRange {
            require(firstIndex in orderedBlocks.indices && lastIndex in firstIndex until orderedBlocks.size) {
                "Invalid selection $firstIndex..$lastIndex of ${orderedBlocks.size} blocks"
            }
            return BlockRange(RangeBound.of(orderedBlocks[firstIndex]), orderedBlocks.getOrNull(lastIndex + 1)?.let(RangeBound::of))
        }
    }
}

/**
 * What an embed shows (docs/embeds.md §2.4). The host (an embed block today, a canvas item later) is separate.
 * Build one with [EmbedSource.of] to get the canonical form (an open range is [WholePage]).
 */
sealed interface EmbedSource {
    val pageId: PageId

    /** The range this source covers ([BlockRange.WHOLE_PAGE] for [WholePage]). */
    val range: BlockRange

    /** A stretch of [pageId] (doc §2.4's `BlockRange` source). */
    data class Range(override val pageId: PageId, override val range: BlockRange) : EmbedSource

    /** All of [pageId], blocks added at the top or bottom included. */
    data class WholePage(override val pageId: PageId) : EmbedSource {
        override val range: BlockRange get() = BlockRange.WHOLE_PAGE
    }

    companion object {
        /** The canonical source of [range] on [pageId]: [WholePage] when both ends are open, else [Range]. */
        fun of(pageId: PageId, range: BlockRange): EmbedSource = if (range.isWholePage) WholePage(pageId) else Range(pageId, range)
    }
}

/** The config of an embed block (docs/embeds.md §2.1): nothing but its [source]; no title snapshot. */
data class EmbedConfig(val source: EmbedSource)

/**
 * Text form of embed blocks (docs/embeds.md §2.1), like `DatabaseConfigCodec`: the fence, canonical JSON
 * `{"src":{"from":{"block":…,"pos":…},"page":…,"until":{…}},"v":1}` (keys sorted, absent bounds left out, both
 * absent = the whole page), the fence. Equal configs give equal text, so no-op writes write nothing.
 *
 * Reading is strict: an unknown version, an unknown key, a malformed id or position, or a config over
 * [MAX_CONFIG_LENGTH] characters reads as null (the block then shows as the code block it is).
 */
object EmbedConfigCodec {
    /** Longest JSON body read (doc §6.7: two bounds and an id). */
    const val MAX_CONFIG_LENGTH: Int = 1_000

    const val VERSION: Int = 1

    private const val FENCE = "```"
    private const val OPENING = FENCE + EMBED_INFO_STRING + "\n"
    private const val CLOSING = "\n" + FENCE

    /** Whether [text] is an embed block by its first line, readable or not (like `isDatabaseBlockText`). */
    fun isEmbedText(text: String): Boolean = text.startsWith(FENCE + EMBED_INFO_STRING) &&
        text.substring(FENCE.length + EMBED_INFO_STRING.length).let { it.isEmpty() || it[0] == '\n' || it.substringBefore('\n').isBlank() }

    /** The config of an embed block's [blockText] (trailing whitespace ignored); null if it isn't one or can't be read. */
    fun parse(blockText: String): EmbedConfig? {
        val text = blockText.trimEnd()
        if (!isEmbedText(text) || text.length > MAX_CONFIG_LENGTH + OPENING.length + CLOSING.length) return null
        val bodyStart = text.indexOf('\n')
        if (bodyStart < 0) return null
        val closing = text.lastIndexOf('\n')
        if (closing <= bodyStart || text.substring(closing + 1) != FENCE) return null
        val body = text.substring(bodyStart + 1, closing)
        if (body.length > MAX_CONFIG_LENGTH) return null
        val root = runCatching { Json.parseToJsonElement(body) }.getOrNull() as? JsonObject ?: return null
        if (root.keys != setOf(KEY_VERSION, KEY_SOURCE)) return null
        val version = (root[KEY_VERSION] as? JsonPrimitive)?.takeIf { !it.isString }?.intOrNull ?: return null
        if (version != VERSION) return null
        val source = root[KEY_SOURCE] as? JsonObject ?: return null
        if (KEY_PAGE !in source || !(source.keys - setOf(KEY_PAGE, KEY_FROM, KEY_UNTIL)).isEmpty()) return null
        val pageId = uuidOf(source[KEY_PAGE])?.let(::PageId) ?: return null
        val from = source[KEY_FROM]?.let { boundOf(it) ?: return null }
        val until = source[KEY_UNTIL]?.let { boundOf(it) ?: return null }
        return EmbedConfig(EmbedSource.of(pageId, BlockRange(from, until)))
    }

    /** The block text of [config]: the fence, its canonical JSON, the fence. */
    fun render(config: EmbedConfig): String = OPENING + canonicalJson(config) + CLOSING

    /** [config] as canonical JSON (keys sorted, no whitespace, absent bounds left out). */
    fun canonicalJson(config: EmbedConfig): String {
        val source = config.source
        val sourceFields = linkedMapOf<String, JsonElement>(KEY_PAGE to JsonPrimitive(source.pageId.value))
        source.range.from?.let { sourceFields[KEY_FROM] = boundElement(it) }
        source.range.until?.let { sourceFields[KEY_UNTIL] = boundElement(it) }
        val root = JsonObject(mapOf(KEY_VERSION to JsonPrimitive(VERSION), KEY_SOURCE to JsonObject(sourceFields)))
        return canonical(root).toString()
    }

    /** The source page an embed block's [text] names; null for any other block or a config this build can't read. */
    fun sourcePageOf(text: String): PageId? = if (isEmbedText(text)) parse(text)?.source?.pageId else null

    private fun boundElement(bound: RangeBound): JsonObject =
        JsonObject(mapOf(KEY_BOUND_POSITION to JsonPrimitive(bound.position.key), KEY_BOUND_BLOCK to JsonPrimitive(bound.blockId.value)))

    private fun boundOf(element: JsonElement): RangeBound? {
        val bound = element as? JsonObject ?: return null
        if (bound.keys != setOf(KEY_BOUND_POSITION, KEY_BOUND_BLOCK)) return null
        val positionKey = (bound[KEY_BOUND_POSITION] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: return null
        if (positionKey.isEmpty() || positionKey.length > OperationLimits.MAX_POSITION_LENGTH) return null
        if (runCatching { FractionalIndexing.validateOrderKey(positionKey) }.isFailure) return null
        val blockId = uuidOf(bound[KEY_BOUND_BLOCK])?.let(::BlockId) ?: return null
        return RangeBound(FractionalIndex(positionKey), blockId)
    }

    private fun uuidOf(element: JsonElement?): String? =
        (element as? JsonPrimitive)?.takeIf { it.isString }?.content?.takeIf(::isValidUuid)

    private const val KEY_VERSION = "v"
    private const val KEY_SOURCE = "src"
    private const val KEY_PAGE = "page"
    private const val KEY_FROM = "from"
    private const val KEY_UNTIL = "until"
    private const val KEY_BOUND_POSITION = "pos"
    private const val KEY_BOUND_BLOCK = "block"
}
