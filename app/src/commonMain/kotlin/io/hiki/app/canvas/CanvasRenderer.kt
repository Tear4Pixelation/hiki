package io.hiki.app.canvas

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.draw.drawBehind
import io.hiki.app.editor.MarkdownStyles
import io.hiki.app.editor.drawFileChips
import io.hiki.core.canvas.CanvasFallback
import io.hiki.core.canvas.CanvasItem
import io.hiki.core.canvas.CanvasItemType
import io.hiki.core.canvas.PlaneRect
import io.hiki.core.canvas.pageCardLabel
import io.hiki.core.canvas.pageCardTarget
import io.hiki.core.markdown.BlockKind
import io.hiki.core.markdown.DisplayProjection
import io.hiki.core.markdown.InlineParser
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import kotlin.math.roundToInt
import kotlin.time.TimeSource

/** Card metrics (§6.5): 16 dp corners and padding; frames 28 dp corners. */
internal object CanvasMetrics {
    const val CARD_CORNER = 16f
    const val CARD_PADDING = 16f
    const val FRAME_CORNER = 28f
    const val FRAME_TITLE_LEFT = 20f
    const val FRAME_TITLE_TOP = 14f
    const val BLOCK_GAP = 6f
    const val IMAGE_PADDING = 8f

    /** Text measured per frame at most (spike §9: ~4 ms), the rest in the next frames. */
    const val MEASURE_BUDGET_MILLIS = 4L

    /** Culling margin around the viewport, in viewport sizes on each side (spike §9: 0.5). */
    const val CULL_MARGIN = 0.5

    /** Queries change only every this many dp of panning (spike: quantised to 256 dp). */
    const val QUERY_QUANTUM = 256.0
}

/**
 * A card's text measured once in plane units (spike §9: never re-laid out for zoom): its blocks' layouts and their
 * tops in px, at width [widthPx], and the card's content height in plane dp.
 */
internal class CardText(val layouts: List<PlacedText>, val contentHeightDp: Double)

/**
 * One measured text of a card, at ([left], [top]) px inside the card's padding: a block's text ([blockIndex], its
 * [display] maps a tapped offset back to the Markdown, review round 1: double-click places the caret there), or a list
 * marker / title ([display] null).
 */
internal class PlacedText(val layout: TextLayoutResult, val left: Float, val top: Float, val blockIndex: Int = -1, val display: io.hiki.core.markdown.DisplayText? = null, val chipped: io.hiki.app.editor.ChippedText? = null) {
    /** The offset in the block's Markdown of [offset] in the measured text (null for a marker or title). */
    fun rawOffsetOf(offset: Int): Int? = display?.displayToRaw(chipped?.map?.toSource(offset) ?: offset)
}

/** The editor's list gutter and indent step (PageEditor: GutterWidth, IndentStep), so a card reads the same edited or not. */
private const val LIST_GUTTER_DP = 24f
private const val INDENT_STEP_DP = 24f

/** Why a cached layout is stale: the key of what it was measured from (zoom is not part of it). */
private data class CardTextKey(val texts: List<String>, val widthPx: Int, val color: Color, val dark: Boolean, val pageTitles: Int)

/**
 * The draw cache's text (spike §9): measured lazily within [CanvasMetrics.MEASURE_BUDGET_MILLIS] per frame, greek bars
 * until a card's layout is ready; [version] changes when new layouts arrive (the draw pass reads it).
 */
@Stable
internal class CanvasTextCache {
    private val entries = HashMap<BlockId, Pair<CardTextKey, CardText>>()
    private val wanted = LinkedHashMap<BlockId, () -> Pair<CardTextKey, () -> CardText>>()
    var version by mutableIntStateOf(0)
        private set

    fun get(itemId: BlockId): CardText? = entries[itemId]?.second

    /** Drops [itemId]'s layout: the next request measures it again (a card left after editing, review round 1). */
    fun forget(itemId: BlockId) {
        if (entries.remove(itemId) != null) version++
    }

    /** Asks for [itemId]'s layout under [key] (measured by [measure] in a later frame unless it is cached). */
    fun request(itemId: BlockId, keyAndMeasure: () -> Pair<Any, () -> CardText>) {
        @Suppress("UNCHECKED_CAST")
        wanted[itemId] = keyAndMeasure as () -> Pair<CardTextKey, () -> CardText>
        requests++
    }

    /** Counts [request]s, so the measuring loop wakes up. */
    var requests by mutableIntStateOf(0)
        private set

    val hasPending: Boolean get() = wanted.isNotEmpty()

    /** True when [itemId]'s cached layout matches [key] (nothing to measure). */
    fun isCurrent(itemId: BlockId, key: Any): Boolean = entries[itemId]?.first == key

    /** Measures wanted layouts until the budget is used; returns how many were measured. */
    fun measurePending(budgetMillis: Long, onMeasured: (BlockId, CardText) -> Unit): Int {
        if (wanted.isEmpty()) return 0
        val start = TimeSource.Monotonic.markNow()
        var measured = 0
        val iterator = wanted.entries.iterator()
        while (iterator.hasNext()) {
            val (itemId, producer) = iterator.next()
            iterator.remove()
            val (key, measure) = producer()
            if (entries[itemId]?.first == key) continue
            val text = measure()
            entries[itemId] = key to text
            onMeasured(itemId, text)
            measured++
            if (start.elapsedNow().inWholeMilliseconds >= budgetMillis) break
        }
        if (measured > 0) version++
        if (entries.size > MAX_ENTRIES) entries.keys.take(entries.size - MAX_ENTRIES).forEach(entries::remove)
        return measured
    }

    @Suppress("UNCHECKED_CAST")
    fun keyFor(texts: List<String>, widthPx: Int, color: Color, dark: Boolean, pageTitles: Int): Any = CardTextKey(texts, widthPx, color, dark, pageTitles)

    private companion object {
        const val MAX_ENTRIES = 6_000
    }
}

/** The styles a card's blocks are drawn in: the editor's Markdown styles in [textColor]. */
internal class CanvasTextStyles(val markdown: MarkdownStyles, val textColor: Color, val frameTitle: TextStyle, val frameHeadingTitle: TextStyle, val pageCardTitle: TextStyle, val label: TextStyle, val fileLooks: io.hiki.app.editor.FileChipLooks? = null)

/**
 * A block as a card draws it (review round 1: exactly as the editor lays it out, so editing moves nothing): its display
 * text in its kind's style, the list marker (drawn in the editor's 24 dp gutter), the indent level and the block's
 * vertical padding (the editor's `blockPadding`).
 */
internal class BlockDisplay(
    val text: AnnotatedString,
    val style: TextStyle,
    val display: io.hiki.core.markdown.DisplayText?,
    val marker: String?,
    val indentLevel: Int,
    val padding: androidx.compose.foundation.layout.PaddingValues,
    /** The block's file chips (docs/ui-files.md); null: none. */
    val chipped: io.hiki.app.editor.ChippedText? = null,
)

internal fun blockDisplay(text: String, styles: MarkdownStyles, pageTitle: (PageId) -> String?, fileLooks: io.hiki.app.editor.FileChipLooks? = null): BlockDisplay {
    val parsed = InlineParser.parse(text)
    val syntax = parsed.syntax
    val kind = syntax.innerKind
    val display = DisplayProjection.project(parsed, keepCodeMarkers = false, pageTitle = pageTitle)
    val chipped = if (fileLooks == null || "hiki:file/" !in text || syntax.kind.isFenced) null else io.hiki.app.editor.ChippedText.forDisplay(text, display, null, fileView = fileLooks::viewOf)
    val body = if (chipped == null) {
        styles.displayText(display, highlight = null, checked = syntax.checked, codeLanguage = syntax.codeLanguage.takeIf { kind == BlockKind.CodeBlock })
    } else {
        styles.displayText(display, highlight = null, checked = syntax.checked, chipped = chipped, fileColors = fileLooks?.colors)
    }
    val marker = when (kind) {
        BlockKind.BulletItem -> "•"
        BlockKind.NumberedItem -> "${syntax.writtenNumber.coerceAtLeast(1)}."
        BlockKind.Checkbox -> if (syntax.checked) "☑" else "☐"
        else -> null
    }
    val padding = if (kind == BlockKind.CodeBlock || kind == BlockKind.MathBlock) {
        androidx.compose.foundation.layout.PaddingValues(vertical = androidx.compose.ui.unit.Dp(6f))
    } else {
        io.hiki.app.editor.blockPadding(kind)
    }
    val shown = when (kind) {
        BlockKind.Divider -> BlockDisplay(AnnotatedString("———"), styles.textStyleFor(kind), null, null, 0, padding)
        BlockKind.Table -> BlockDisplay(AnnotatedString("▦ Table"), styles.textStyleFor(kind), null, null, 0, padding)
        else -> BlockDisplay(body, styles.textStyleFor(kind), display, marker, if (marker != null) syntax.indentLevel else 0, padding, chipped)
    }
    return shown
}

/** Measures a text card's (or an unplaced block's) [item] blocks at [widthPx] in plane units. */
internal fun measureCard(
    item: CanvasItem,
    widthPx: Int,
    measurer: TextMeasurer,
    styles: CanvasTextStyles,
    density: Density,
    color: Color,
    pageTitle: (PageId) -> String?,
): CardText {
    val paddingPx = CanvasMetrics.CARD_PADDING * density.density
    val innerWidth = (widthPx - 2 * paddingPx).roundToInt().coerceAtLeast(1)
    val layouts = ArrayList<PlacedText>()
    var top = paddingPx
    when (item.type) {
        // C3: an embed card's chip at Compact and Overview: "From <source>" (nothing of a source the viewer can't see).
        CanvasItemType.Embed -> {
            val sourceTitle = io.hiki.core.embeds.EmbedConfigCodec.parse(item.head.text)?.source?.pageId?.let(pageTitle)?.ifBlank { "Untitled" }
            val chip = if (sourceTitle != null) "From $sourceTitle" else "Embedded content"
            val layout = measurer.measure(AnnotatedString(chip), styles.pageCardTitle.copy(color = color), TextOverflow.Ellipsis, maxLines = 1,
                constraints = Constraints(maxWidth = innerWidth), density = density, layoutDirection = LayoutDirection.Ltr)
            layouts += PlacedText(layout, 0f, top)
            top += layout.size.height
        }
        CanvasItemType.PageCard -> {
            val title = pageCardTarget(item.head.text)?.let(pageTitle) ?: pageCardLabel(item.head.text) ?: "Untitled"
            val layout = measurer.measure(AnnotatedString(title), styles.pageCardTitle.copy(color = color), TextOverflow.Ellipsis, maxLines = 2,
                constraints = Constraints(maxWidth = (innerWidth - 28 * density.density).roundToInt().coerceAtLeast(1)), density = density, layoutDirection = LayoutDirection.Ltr)
            layouts += PlacedText(layout, 28 * density.density, top)
            top += layout.size.height
        }
        // The editor's layout: each block its vertical padding, list text right of a 24 dp gutter (plus its indent).
        else -> for ((index, block) in item.blocks.withIndex()) {
            val shown = blockDisplay(block.text, styles.markdown, pageTitle, styles.fileLooks)
            top += with(density) { shown.padding.calculateTopPadding().toPx() }
            val indent = shown.indentLevel * INDENT_STEP_DP * density.density
            val textLeft = if (shown.marker != null) indent + LIST_GUTTER_DP * density.density else 0f
            val style = shown.style.copy(color = color)
            val layout = measurer.measure(shown.text, style, TextOverflow.Clip, constraints = Constraints(maxWidth = (innerWidth - textLeft).roundToInt().coerceAtLeast(1)), density = density, layoutDirection = LayoutDirection.Ltr)
            if (shown.marker != null) {
                val markerLayout = measurer.measure(AnnotatedString(shown.marker), style.copy(color = styles.markdown.mutedTextColor), density = density, layoutDirection = LayoutDirection.Ltr)
                layouts += PlacedText(markerLayout, indent, top)
            }
            layouts += PlacedText(layout, textLeft, top, index, shown.display, shown.chipped)
            top += layout.size.height + with(density) { shown.padding.calculateBottomPadding().toPx() }
        }
    }
    top += paddingPx
    return CardText(layouts, (top / density.density).toDouble())
}

/** The frame's title text (heading markers dropped) and whether it is a heading (Headline Small, §6.5). */
internal fun frameTitleOf(item: CanvasItem): Pair<String, Boolean> {
    val text = item.head.text
    val heading = io.hiki.core.markdown.BlockSyntax.of(text).kind.let { it == BlockKind.Heading1 || it == BlockKind.Heading2 || it == BlockKind.Heading3 }
    return CanvasFallback.frameTitle(text) to heading
}

/** What the draw pass needs about the plane besides the state. */
internal class CanvasDrawInput(
    val visible: List<CanvasItem>,
    val lod: CanvasLod,
    val surfaces: CanvasSurfaces,
    val styles: CanvasTextStyles,
    val cache: CanvasTextCache,
    val measurer: TextMeasurer,
    /** Items drawn by composables instead (the edited card, images): only their surface is drawn here. */
    val composed: Set<BlockId>,
    val dragging: Set<BlockId>,
)

/**
 * One draw pass over the visible items (spike §9: the draw cache), in plane px (dp × density) under the plane's layer
 * scale: frames, then cards by z; Compact draws titles and greek bars, Overview filled rects only.
 */
internal fun DrawScope.drawCanvasItems(state: CanvasState, input: CanvasDrawInput, frames: Boolean) {
    val unit = density
    val surfaces = input.surfaces
    for (item in input.visible) {
        // Two passes: frames, then (after the arrows) the cards.
        if ((item.type == CanvasItemType.Frame) != frames) continue
        val rect = state.shownRect(item.id) ?: continue
        val left = (rect.x * unit).toFloat()
        val top = (rect.y * unit).toFloat()
        val width = (rect.width * unit).toFloat()
        val height = (rect.height * unit).toFloat()
        val color = item.color
        when (item.type) {
            CanvasItemType.Frame -> {
                val fill = when {
                    input.lod == CanvasLod.Overview && color == null -> surfaces.overviewFrame
                    else -> surfaces.frameFill(color)
                }
                drawRoundRect(fill, Offset(left, top), Size(width, height), CornerRadius(CanvasMetrics.FRAME_CORNER * unit))
                if (state.dropFrameId == item.id) {
                    drawRoundRect(surfaces.scheme.tertiary, Offset(left, top), Size(width, height), CornerRadius(CanvasMetrics.FRAME_CORNER * unit),
                        style = androidx.compose.ui.graphics.drawscope.Stroke(2f * unit / state.camera.zoom))
                }
                if (item.id !in input.composed) drawFrameTitle(item, left, top, width, input, state.camera.zoom)
            }
            CanvasItemType.Connector -> Unit
            // At Full an embed card is the app's embed card (a composable with its own surfaces).
            CanvasItemType.Embed -> if (item.id !in input.composed) {
                drawRoundRect(surfaces.cardFill(color, item.frameId != null), Offset(left, top), Size(width, height), CornerRadius(CanvasMetrics.CARD_CORNER * unit))
                if (input.lod != CanvasLod.Overview) drawCompactCard(item, left, top, width, height, input)
            }
            else -> {
                val inFrame = item.frameId != null && state.scene.item(item.frameId!!)?.type == CanvasItemType.Frame
                val fill = surfaces.cardFill(color, inFrame)
                if (item.id in input.dragging) {
                    // A dragged card rises to level 3 (§6.5): a soft shadow under it.
                    drawRoundRect(Color.Black.copy(alpha = if (surfaces.dark) 0.45f else 0.16f), Offset(left, top + 4f * unit), Size(width, height), CornerRadius(CanvasMetrics.CARD_CORNER * unit))
                }
                drawRoundRect(fill, Offset(left, top), Size(width, height), CornerRadius(CanvasMetrics.CARD_CORNER * unit))
                if (item.id in input.composed || item.type == CanvasItemType.Image) continue
                when (input.lod) {
                    CanvasLod.Overview -> Unit
                    CanvasLod.Compact -> drawCompactCard(item, left, top, width, height, input)
                    CanvasLod.Full -> {
                        val text = input.cache.get(item.id)
                        if (text == null) {
                            drawGreekBars(left, top, width, height, input.surfaces.greek, unit)
                        } else {
                            // A fixed card scrolls inside (review round 1, #6): its text shifted by its scroll.
                            val scroll = (state.scrollOf(item.id) * unit).toFloat()
                            clipRectSafely(left, top, width, height) {
                                for (placed in text.layouts) {
                                    val textLeft = left + CanvasMetrics.CARD_PADDING * unit + placed.left
                                    val textTop = top + placed.top - scroll
                                    val fileLooks = input.styles.fileLooks
                                    if (placed.chipped != null && fileLooks != null) {
                                        translate(textLeft, textTop) { drawFileChips(placed.layout, placed.chipped, fileLooks, place = "") }
                                    }
                                    drawText(placed.layout, topLeft = Offset(textLeft, textTop))
                                }
                                if (item.type == CanvasItemType.PageCard) {
                                    // The page glyph: a small rounded sheet in `primary`.
                                    val glyphLeft = left + CanvasMetrics.CARD_PADDING * unit
                                    val glyphTop = top + CanvasMetrics.CARD_PADDING * unit + 2f * unit
                                    drawRoundRect(surfaces.scheme.primary, Offset(glyphLeft + 2f * unit, glyphTop), Size(16f * unit, 20f * unit), CornerRadius(3f * unit),
                                        style = androidx.compose.ui.graphics.drawscope.Stroke(2f * unit))
                                }
                            }
                            val overflow = state.overflow(item.id)
                            if (overflow > 0.5) {
                                val showThumb = item.id == state.hoveredItemId || item.id in state.selection
                                drawScrollHints(left, top, width, height, scroll, (overflow * unit).toFloat(), fill, surfaces.scheme.onSurfaceVariant, showThumb)
                            }
                        }
                    }
                }
            }
        }
    }
}

private inline fun DrawScope.clipRectSafely(left: Float, top: Float, width: Float, height: Float, block: DrawScope.() -> Unit) {
    drawContext.canvas.save()
    drawContext.canvas.clipRect(left, top, left + width, top + height)
    block()
    drawContext.canvas.restore()
}

/**
 * A fixed card's scroll hints (approved sizing mockup): soft 24 dp fades where there is more above or below, and, on hover
 * or selection, a thin thumb (4 dp, on-surface-variant at 38 %) at the right edge. Pixels of the plane layer.
 */
internal fun DrawScope.drawScrollHints(left: Float, top: Float, width: Float, height: Float, scroll: Float, overflow: Float, fill: Color, thumbColor: Color, showThumb: Boolean) {
    val unit = density
    val fade = 24f * unit
    if (scroll > 0.5f) {
        drawRect(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(fill, fill.copy(alpha = 0f)), startY = top, endY = top + fade), Offset(left + 8f * unit, top), Size(width - 16f * unit, fade))
    }
    if (scroll < overflow - 0.5f) {
        drawRect(androidx.compose.ui.graphics.Brush.verticalGradient(listOf(fill.copy(alpha = 0f), fill), startY = top + height - fade, endY = top + height), Offset(left + 8f * unit, top + height - fade), Size(width - 16f * unit, fade))
    }
    if (showThumb) {
        val track = height - 16f * unit
        val thumb = (track * height / (height + overflow)).coerceAtLeast(24f * unit)
        val thumbTop = top + 8f * unit + (track - thumb) * (scroll / overflow)
        drawRoundRect(thumbColor.copy(alpha = 0.38f), Offset(left + width - 8f * unit, thumbTop), Size(4f * unit, thumb), CornerRadius(2f * unit))
    }
}

/** Compact (§6.1): the first line as a title, the other lines as rounded "greek" bars. */
private fun DrawScope.drawCompactCard(item: CanvasItem, left: Float, top: Float, width: Float, height: Float, input: CanvasDrawInput) {
    val unit = density
    val text = input.cache.get(item.id)
    val first = (text?.layouts?.firstOrNull { it.display != null } ?: text?.layouts?.firstOrNull())?.layout
    val padding = CanvasMetrics.CARD_PADDING * unit
    var barsTop = top + padding
    if (first != null && first.lineCount > 0) {
        clipRectSafely(left, top, width, height) {
            drawContext.canvas.save()
            drawContext.canvas.clipRect(left, top, left + width, top + padding + first.getLineBottom(0))
            drawText(first, topLeft = Offset(left + padding, top + padding))
            drawContext.canvas.restore()
        }
        barsTop += first.getLineBottom(0) + 8f * unit
    }
    drawGreekBars(left, barsTop - padding, width, height - (barsTop - top), input.surfaces.greek, unit)
}

private fun DrawScope.drawGreekBars(left: Float, top: Float, width: Float, height: Float, color: Color, unit: Float) {
    val padding = CanvasMetrics.CARD_PADDING * unit
    val lineHeight = 24f * unit
    val barHeight = 10f * unit
    val available = height - 2 * padding
    if (available <= 0f) return
    val lines = (available / lineHeight).toInt().coerceAtLeast(1)
    for (line in 0 until lines) {
        val barWidth = if (line == lines - 1 && lines > 1) (width - 2 * padding) * 0.6f else width - 2 * padding
        drawRoundRect(color, Offset(left + padding, top + padding + line * lineHeight + (lineHeight - barHeight) / 2), Size(barWidth, barHeight), CornerRadius(barHeight / 2))
    }
}

/**
 * A frame's title (§6.1, §6.5): above-left inside at Full in Title Medium (a heading: Headline Small); at Compact and
 * Overview above the frame and larger, so it stays readable (≥ 14 sp on screen).
 */
private fun DrawScope.drawFrameTitle(item: CanvasItem, left: Float, top: Float, width: Float, input: CanvasDrawInput, zoom: Float) {
    val (title, heading) = frameTitleOf(item)
    if (title.isEmpty()) return
    val unit = density
    val base = if (heading) input.styles.frameHeadingTitle else input.styles.frameTitle
    val color = input.surfaces.frameTitle(item.color)
    val scale = when (input.lod) {
        CanvasLod.Full -> 1f
        // At least 14 sp on screen: 14 / (16 × zoom).
        CanvasLod.Compact, CanvasLod.Overview -> maxOf(1f, 14f / (16f * zoom))
    }
    val style = base.copy(
        color = if (input.lod == CanvasLod.Full) color else input.surfaces.scheme.onSurface,
        fontSize = base.fontSize * scale,
        lineHeight = base.lineHeight * scale,
        fontWeight = if (input.lod == CanvasLod.Full) base.fontWeight else FontWeight.SemiBold,
    )
    val layout = input.measurer.measure(AnnotatedString(title), style, TextOverflow.Ellipsis, maxLines = 1,
        constraints = Constraints(maxWidth = (width - 2 * CanvasMetrics.FRAME_TITLE_LEFT * unit).roundToInt().coerceAtLeast(1)), density = this)
    if (input.lod == CanvasLod.Full) {
        drawText(layout, topLeft = Offset(left + CanvasMetrics.FRAME_TITLE_LEFT * unit, top + CanvasMetrics.FRAME_TITLE_TOP * unit))
    } else {
        drawText(layout, topLeft = Offset(left + 8f * unit, top - layout.size.height - 4f * unit))
    }
}

/** The "Unplaced" lane's label above its first card (§2.6). */
internal fun DrawScope.drawUnplacedLabel(rect: PlaneRect, measurer: TextMeasurer, style: TextStyle) {
    val unit = density
    val layout = measurer.measure(AnnotatedString("Unplaced"), style, density = this)
    drawText(layout, topLeft = Offset((rect.x * unit).toFloat() + 4f * unit, (rect.y * unit).toFloat() - layout.size.height - 6f * unit))
}

/** The plane's dot grid (≥ 60 % zoom, §6.2), in screen space: one dot every 24 dp. */
internal fun DrawScope.drawGridDots(camera: CanvasCamera, color: Color) {
    val spacing = 24f * camera.scale
    if (spacing < 10f) return
    val radius = 1.2f * camera.density
    var x = camera.panX % spacing
    if (x < 0) x += spacing
    while (x < size.width) {
        var y = camera.panY % spacing
        if (y < 0) y += spacing
        while (y < size.height) {
            drawCircle(color, radius, Offset(x, y))
            y += spacing
        }
        x += spacing
    }
}

/**
 * The text measuring loop (spike §9): every frame measures wanted layouts for at most
 * [CanvasMetrics.MEASURE_BUDGET_MILLIS], and reports measured content heights to [state].
 */
@Composable
internal fun CanvasMeasuring(state: CanvasState, cache: CanvasTextCache) {
    // Frames are asked for only while layouts are wanted (an idle canvas asks for none).
    LaunchedEffect(state, cache) {
        androidx.compose.runtime.snapshotFlow { cache.requests }.collect {
            while (cache.hasPending) {
                withFrameNanos { }
                measureSome(state, cache)
            }
        }
    }
}

private fun measureSome(state: CanvasState, cache: CanvasTextCache) {
    run {
        run {
            cache.measurePending(CanvasMetrics.MEASURE_BUDGET_MILLIS) { itemId, text ->
                val item = state.item(itemId) ?: return@measurePending
                val auto = item.placement?.size?.h == null
                if (item.type != CanvasItemType.Embed && state.contentHeights[itemId] != text.contentHeightDp) state.contentHeights[itemId] = text.contentHeightDp
                // An embed card's height is its live card's, measured where it is composed (C3).
                if (auto && item.type != CanvasItemType.Frame && item.type != CanvasItemType.Image && item.type != CanvasItemType.Embed) {
                    if (state.measuredHeights[itemId] != text.contentHeightDp) state.measuredHeights[itemId] = text.contentHeightDp
                }
            }
        }
    }
}

/** The draw-cache layer itself: one [Spacer] drawing every visible item (no composable per card). */
@Composable
internal fun CanvasItemsLayer(state: CanvasState, input: CanvasDrawInput, frames: Boolean) {
    Spacer(
        Modifier.fillMaxSize().drawBehind {
            input.cache.version
            drawCanvasItems(state, input, frames)
            if (!frames && input.lod != CanvasLod.Overview) state.scene.unplacedLaneTop(state.rects)?.let { drawUnplacedLabel(it, input.measurer, input.styles.label) }
        },
    )
}

/** Keeps [content] from re-reading the cache map while it draws; a helper for translate in plane px. */
internal inline fun DrawScope.atPlane(rect: PlaneRect, block: DrawScope.() -> Unit) {
    translate((rect.x * density).toFloat(), (rect.y * density).toFloat(), block)
}
