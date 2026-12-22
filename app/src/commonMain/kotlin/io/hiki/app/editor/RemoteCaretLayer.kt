package io.hiki.app.editor

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.AnimationSpec
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hiki.app.identity.isDarkScheme
import io.hiki.app.presence.CaretAnnouncer
import io.hiki.app.presence.CaretBox
import io.hiki.app.presence.CaretInput
import io.hiki.app.presence.CaretMark
import io.hiki.app.presence.CaretMetrics
import io.hiki.app.presence.CaretPane
import io.hiki.app.presence.CaretPlace
import io.hiki.app.presence.RemoteCaretPlacement
import io.hiki.app.presence.CaretSpotlight
import io.hiki.app.presence.CharRef
import io.hiki.app.presence.PageCarets
import io.hiki.app.presence.PlacedCaret
import io.hiki.app.presence.PlacedFlag
import io.hiki.app.presence.PresencePalette
import io.hiki.app.presence.ShownCaret
import io.hiki.app.presence.socketCaretOf
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.theme.withThemeFontFamily
import io.hiki.core.markdown.BlockKind
import io.hiki.core.markdown.BlockSyntax
import io.hiki.core.markdown.TableMarkdown
import io.hiki.core.model.BlockId
import io.hiki.core.sync.CaretTiming
import io.hiki.core.sync.SocketCaret
import io.hiki.core.text.CaretSide
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/*
 * Other people's carets and selections in the editor (RTC R4, hiki/docs/ui-rtc-carets.md, alternative A, approved
 * 2026-11-24; reference Protiki/rtc-carets/rtc-carets.html). One layer over the blocks draws every caret through
 * EditorGeometry (text blocks, active or not, code blocks) and the table's cell geometry, with the placement rules of
 * RemoteCaretPlacement (stacking, flips, no overlaps). It never takes the pointer: hover is read by the editor's box.
 */

/** Test tag of the caret layer. */
internal const val REMOTE_CARET_LAYER_TAG = "remote-caret-layer"

/** Test tag of the screen reader's announcement node. */
internal const val REMOTE_CARET_ANNOUNCEMENT_TAG = "remote-caret-announcement"

/** The layer's pointer state and its last placements (plain: read by the pointer handler, written while drawing). */
@Stable
internal class CaretLayerState {
    /** The caret (session) under the pointer, desktop only. */
    var hovered: String? by mutableStateOf(null)
        private set

    /** Placements of the last frame, in the layer's (the editor box's) coordinates. */
    var placements: List<PlacedCaret> = emptyList()
    var density: Float = 1f

    /** A pointer at [position] (the editor box's coordinates), or gone (null); touch never hovers. */
    fun onPointer(position: Offset?, touch: Boolean) {
        hovered = if (position == null || touch) {
            null
        } else {
            placements.firstOrNull { placed ->
                val area = placed.hitArea(density)
                position.x >= area[0] && position.x <= area[2] && position.y >= area[1] && position.y <= area[3]
            }?.key
        }
    }
}

/** A caret resolved on screen this frame: its gap, and the selection's tint rects (layer coordinates). */
private class ResolvedCaret(val shown: ShownCaret, val box: CaretBox, val tints: List<Rect>)

/** One caret's motion: flag and dot (opacity, scale), the spotlight halo (opacity, pulse). */
private class CaretMotion(showFlag: Boolean, reducedMotion: Boolean) {
    val flagAlpha = Animatable(if (showFlag && reducedMotion) 1f else 0f)
    val flagScale = Animatable(if (showFlag && reducedMotion) 1f else FLAG_HIDDEN_SCALE)
    val dotAlpha = Animatable(if (!showFlag) 1f else 0f)
    val dotScale = Animatable(if (!showFlag) 1f else 0f)
    val haloAlpha = Animatable(0f)
    val haloPulse = Animatable(0f)
}

private const val FLAG_HIDDEN_SCALE = 0.6f

/** The flag's Label Small: Inter 11/16, Medium 500, 0.5 tracking. */
private val FlagTextStyle = TextStyle(fontSize = 11.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.5.sp)

/**
 * The carets of [pageCarets] over the editor's blocks. [touchMode]: no hover (a phone). Also scrolls to a person's
 * cursor when the list asks ([PageCarets.goTo]), keeps the list's "where" sublines current, and makes the polite
 * announcement when someone starts editing the user's block.
 */
@Composable
internal fun BoxScope.RemoteCaretLayer(
    editor: PageEditorState,
    geometry: EditorGeometry,
    tables: TableBlockStates,
    listState: LazyListState,
    pageCarets: PageCarets,
    layerState: CaretLayerState,
    touchMode: Boolean,
) {
    val carets = pageCarets.carets
    val reducedMotion = LocalReducedMotion.current
    val motionScheme = MaterialTheme.motionScheme
    val colorScheme = MaterialTheme.colorScheme
    val dark = isDarkScheme()
    val density = LocalDensity.current.density
    var layerCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }

    // The clock idle and spotlight read: ticks while something can still change by time alone.
    var now by remember { mutableLongStateOf(pageCarets.clock()) }
    LaunchedEffect(carets, pageCarets.spotlight) {
        now = pageCarets.clock()
        while (true) {
            // The next moment something changes by time alone: a caret going idle, a spotlight ending.
            val idleAt = carets.map { maxOf(it.caret.lastMovedAt, it.caret.lastTypedAt ?: Long.MIN_VALUE) + CaretTiming.IDLE_MILLIS }
            val spotlightEnd = pageCarets.spotlight?.let { it.startedAt + CaretSpotlight.SPOTLIGHT_MILLIS }
            val next = (idleAt + listOfNotNull(spotlightEnd)).filter { it > now }.minOrNull() ?: break
            delay((next - now).coerceIn(1, TICK_MILLIS * 4))
            val later = pageCarets.clock()
            // A stopped clock (tests) changes nothing more.
            if (later == now) break
            now = later
        }
    }
    val spotlight = pageCarets.spotlight?.takeIf { it.isOn(now) }

    // Flags measured once per name (Label Small, at most 120 dp with an ellipsis).
    val textMeasurer = rememberTextMeasurer()
    val flagStyle = FlagTextStyle.withThemeFontFamily()
    val maxLabelWidth = ((CaretMetrics.FLAG_MAX_WIDTH - 2 * CaretMetrics.FLAG_PADDING) * density).toInt()
    val labels = remember(carets.map { it.person.flagName }.distinct(), flagStyle, density) {
        carets.map { it.person.flagName }.distinct().associateWith { name ->
            textMeasurer.measure(name, flagStyle, overflow = TextOverflow.Ellipsis, maxLines = 1, constraints = Constraints(maxWidth = maxLabelWidth))
        }
    }

    // Motion per session (alternative A: the flag while active or emphasized, else the dot).
    val motions = remember { HashMap<String, CaretMotion>() }
    val targets = HashMap<String, Boolean>()
    for (shown in carets) {
        val session = shown.caret.sessionId
        key(session) {
            val fromPile = pageCarets.hoveredViewer == shown.person.viewerId && !touchMode
            val spotlit = spotlight?.viewerId == shown.person.viewerId && pageCarets.caretOf(shown.person.viewerId)?.caret?.sessionId == session
            val emphasized = (layerState.hovered == session && !touchMode) || fromPile || spotlit
            val showFlag = !shown.caret.isIdle(now) || emphasized
            val halo = fromPile || spotlit
            targets[session] = showFlag
            val motion = remember { CaretMotion(showFlag, reducedMotion) }
            SideEffect { motions[session] = motion }
            DisposableEffect(Unit) { onDispose { motions.remove(session) } }
            LaunchedEffect(showFlag, reducedMotion) {
                if (reducedMotion) {
                    motion.flagAlpha.snapTo(if (showFlag) 1f else 0f)
                    motion.flagScale.snapTo(1f)
                    motion.dotAlpha.snapTo(if (showFlag) 0f else 1f)
                    motion.dotScale.snapTo(1f)
                    return@LaunchedEffect
                }
                launch { motion.flagAlpha.animateTo(if (showFlag) 1f else 0f, motionScheme.defaultEffectsSpec()) }
                launch { motion.flagScale.animateTo(if (showFlag) 1f else FLAG_HIDDEN_SCALE, motionScheme.fastSpatialSpec()) }
                launch { motion.dotAlpha.animateTo(if (showFlag) 0f else 1f, motionScheme.defaultEffectsSpec()) }
                launch { motion.dotScale.animateTo(if (showFlag) 0f else 1f, motionScheme.fastSpatialSpec()) }
            }
            LaunchedEffect(halo, reducedMotion) {
                if (!halo) {
                    motion.haloAlpha.animateTo(0f, if (reducedMotion) snap() else motionScheme.defaultEffectsSpec())
                    motion.haloPulse.snapTo(0f)
                    return@LaunchedEffect
                }
                launch { motion.haloAlpha.animateTo(1f, if (reducedMotion) snap() else motionScheme.defaultEffectsSpec()) }
                // Pulsing twice, 1 s each (slow effects per half); reduced motion: a static halo.
                if (!reducedMotion) {
                    repeat(2) {
                        motion.haloPulse.animateTo(1f, motionScheme.slowEffectsSpec())
                        motion.haloPulse.animateTo(0f, motionScheme.slowEffectsSpec())
                    }
                }
            }
        }
    }

    // The list's sublines: where each person is (their most recently active session).
    val blocks = editor.blocks
    val places = remember(carets, blocks) {
        carets.mapNotNull { shown ->
            val best = pageCarets.caretOf(shown.person.viewerId) ?: return@mapNotNull null
            if (best.caret.sessionId != shown.caret.sessionId) return@mapNotNull null
            val block = blocks.firstOrNull { it.id == shown.caret.blockId } ?: return@mapNotNull null
            shown.person.viewerId to placeOf(block.text)
        }.toMap()
    }
    SideEffect { if (pageCarets.places != places) pageCarets.places = places }

    // Go to a person's cursor (the list): into view, its caret in the vertical middle, spotlit for 2 s.
    LaunchedEffect(pageCarets) {
        // Collected, not keyed: clearing the request must not cancel the scroll it started.
        snapshotFlow { pageCarets.goTo }.collect { request ->
            if (request == null) return@collect
            pageCarets.goToHandled(request)
            val target = pageCarets.caretOf(request.viewerId) ?: return@collect
            val index = editor.indexOf(target.caret.blockId)
            if (index < 0) return@collect
            val key = target.caret.blockId.value
            if (listState.layoutInfo.visibleItemsInfo.none { it.key == key }) {
                // The page header is item 0.
                if (reducedMotion) listState.scrollToItem(index + 1) else listState.animateScrollToItem(index + 1)
            }
            // Its line, once laid out: the caret's middle to the pane's middle (the list clamps at the page's ends).
            repeat(3) { delay(16) }
            val layer = layerCoordinates?.takeIf { it.isAttached }
            val resolved = layer?.let { resolveCaret(target, editor, geometry, tables, it) }
            if (layer != null && resolved != null) {
                val delta = resolved.box.top + resolved.box.height / 2 - layer.size.height / 2f
                if (reducedMotion) listState.scrollBy(delta) else listState.animateScrollBy(delta, motionScheme.defaultSpatialSpec())
            }
            pageCarets.spotlight = CaretSpotlight(request.viewerId, pageCarets.clock())
        }
    }

    // The polite announcement when someone starts editing the user's block (once per person, block and minute).
    val announcer = remember { CaretAnnouncer() }
    var announcement by remember { mutableStateOf("") }
    val ownBlockId = editor.activeBlockId?.takeIf { editor.hasFocus && !editor.titleFocused }
    val ownPlace = ownBlockId?.let { id -> blocks.firstOrNull { it.id == id }?.let { placeOf(it.text) } }
    LaunchedEffect(carets, ownBlockId) {
        announcer.announcement(carets, ownBlockId, ownPlace, pageCarets.clock())?.let { announcement = it }
    }
    if (announcement.isNotEmpty()) {
        Box(
            Modifier.size(1.dp).testTag(REMOTE_CARET_ANNOUNCEMENT_TAG).clearAndSetSemantics {
                liveRegion = LiveRegionMode.Polite
                contentDescription = announcement
            },
        )
    }

    // Decorative: no semantics, never the pointer's target. Clipped to the editor's viewport, as the list's rows are:
    // a caret, flag or tint whose line scrolls under the top bar never draws over it (roadmap bug "Comments Over UI").
    Box(
        Modifier
            .matchParentSize()
            .clipToBounds()
            .testTag(REMOTE_CARET_LAYER_TAG)
            .clearAndSetSemantics {}
            .onGloballyPositioned { layerCoordinates = it }
            .drawBehind {
                // Positions follow scrolling and the text layout each frame.
                listState.firstVisibleItemIndex
                listState.firstVisibleItemScrollOffset
                editor.blockField.text
                editor.blocks
                val layer = layerCoordinates?.takeIf { it.isAttached } ?: return@drawBehind
                val resolved = carets.mapNotNull { resolveCaret(it, editor, geometry, tables, layer) }
                val inputs = resolved.map { caret ->
                    val session = caret.shown.caret.sessionId
                    val label = labels[caret.shown.person.flagName]
                    val mark = if (targets[session] == true && label != null) CaretMark.Flag(flagWidth(label, density)) else CaretMark.Dot
                    CaretInput(session, carets.indexOf(caret.shown), caret.box, mark)
                }
                val pane = CaretPane(top = 0f, start = 0f, end = size.width)
                val placed = RemoteCaretPlacement.place(inputs, pane, density)
                layerState.placements = placed
                layerState.density = density
                val byKey = resolved.associateBy { it.shown.caret.sessionId }
                // Tints first (under every caret), then halos, bars, dots and flags.
                for (caret in resolved) {
                    val color = colorsOf(caret.shown, dark, colorScheme.onSurfaceVariant, colorScheme.surface).first
                    for (rect in caret.tints) {
                        drawRoundRect(color.copy(alpha = CaretMetrics.SELECTION_ALPHA), rect.topLeft, rect.size, CornerRadius(CaretMetrics.SELECTION_CORNER * density))
                    }
                }
                for (caret in placed) {
                    val shown = byKey[caret.key]?.shown ?: continue
                    val motion = motions[caret.key] ?: continue
                    val (fill, onFill) = colorsOf(shown, dark, colorScheme.onSurfaceVariant, colorScheme.surface)
                    drawHalo(caret, fill, motion, density)
                    drawRoundRect(
                        fill,
                        Offset(caret.barLeft(density), caret.box.top),
                        Size(CaretMetrics.BAR_WIDTH * density, caret.box.height),
                        CornerRadius(CaretMetrics.BAR_CORNER * density),
                    )
                    drawDot(caret, fill, motion, density)
                    val label = labels[shown.person.flagName] ?: continue
                    // A fading flag (shrinking to the dot) is drawn where it would sit on its own.
                    val flag = caret.flag ?: RemoteCaretPlacement.place(
                        listOf(CaretInput(caret.key, 0, caret.box, CaretMark.Flag(flagWidth(label, density)))), pane, density,
                    ).single().flag
                    if (flag != null) drawFlag(flag, label, fill, onFill, motion, density)
                }
            },
    )
}

private const val TICK_MILLIS = 250L

private fun <T> snap(): AnimationSpec<T> = androidx.compose.animation.core.snap()

private fun flagWidth(label: TextLayoutResult, density: Float): Float =
    minOf(label.size.width + 2 * CaretMetrics.FLAG_PADDING * density, CaretMetrics.FLAG_MAX_WIDTH * density)

/** A caret's fill and "on" colour: the presence colour, or `onSurfaceVariant` / `surface` for a guest. */
private fun colorsOf(shown: ShownCaret, dark: Boolean, guestFill: Color, guestOn: Color): Pair<Color, Color> =
    if (shown.person.guest) guestFill to guestOn else PresencePalette.colors(shown.person.colorIndex, dark)

private fun DrawScope.drawHalo(caret: PlacedCaret, color: Color, motion: CaretMotion, density: Float) {
    val alpha = motion.haloAlpha.value
    if (alpha <= 0f) return
    val area = caret.haloArea(density)
    val pulse = motion.haloPulse.value
    val scaleX = 1f + 0.25f * pulse
    val scaleY = 1f + 0.08f * pulse
    withTransform({ scale(scaleX, scaleY, Offset(caret.x, (area[1] + area[3]) / 2)) }) {
        drawRoundRect(
            color.copy(alpha = CaretMetrics.SELECTION_ALPHA * alpha),
            Offset(area[0], area[1]),
            Size(area[2] - area[0], area[3] - area[1]),
            CornerRadius(CaretMetrics.HALO_CORNER * density),
        )
    }
}

private fun DrawScope.drawDot(caret: PlacedCaret, color: Color, motion: CaretMotion, density: Float) {
    val alpha = motion.dotAlpha.value
    if (alpha <= 0f) return
    val size = CaretMetrics.DOT_SIZE * density
    val dot = caret.dot ?: io.hiki.app.presence.PlacedDot(caret.x - size / 2, caret.box.top - size + CaretMetrics.DOT_OVERLAP * density, size)
    val radius = dot.size / 2 * motion.dotScale.value
    drawCircle(color.copy(alpha = color.alpha * alpha), radius, Offset(dot.left + dot.size / 2, dot.top + dot.size / 2))
}

private fun DrawScope.drawFlag(flag: PlacedFlag, label: TextLayoutResult, fill: Color, onFill: Color, motion: CaretMotion, density: Float) {
    val alpha = motion.flagAlpha.value
    if (alpha <= 0f) return
    val corner = CornerRadius(CaretMetrics.FLAG_CORNER * density)
    val square = CornerRadius.Zero
    val joined = flag.joinedCorner
    val shape = RoundRect(
        left = flag.left, top = flag.top, right = flag.right, bottom = flag.top + flag.height,
        topLeftCornerRadius = if (joined == PlacedFlag.Corner.TopStart) square else corner,
        topRightCornerRadius = if (joined == PlacedFlag.Corner.TopEnd) square else corner,
        bottomRightCornerRadius = if (joined == PlacedFlag.Corner.BottomEnd) square else corner,
        bottomLeftCornerRadius = if (joined == PlacedFlag.Corner.BottomStart) square else corner,
    )
    // Scaled from the corner joined to the caret (0.6 → 1).
    val pivotX = if (flag.towardsStart) flag.right else flag.left
    val pivotY = if (flag.below) flag.top else flag.top + flag.height
    val scale = motion.flagScale.value
    withTransform({ scale(scale, scale, Offset(pivotX, pivotY)) }) {
        drawPath(Path().apply { addRoundRect(shape) }, fill.copy(alpha = fill.alpha * alpha))
        val textTop = flag.top + (flag.height - label.size.height) / 2
        drawText(label, color = onFill, topLeft = Offset(flag.left + CaretMetrics.FLAG_PADDING * density, textTop), alpha = alpha)
    }
}

/** How the list and announcements name the block [text] is in. */
internal fun placeOf(text: String): CaretPlace {
    if (TableMarkdown.isTable(text)) return CaretPlace.Table
    val syntax = BlockSyntax.of(text)
    return when (syntax.kind) {
        BlockKind.Heading1, BlockKind.Heading2, BlockKind.Heading3 -> CaretPlace.Heading(text.substring(syntax.prefixEnd).trim())
        BlockKind.BulletItem, BlockKind.NumberedItem, BlockKind.Checkbox -> CaretPlace.ListItem
        BlockKind.CodeBlock -> CaretPlace.CodeBlock
        BlockKind.MathBlock -> CaretPlace.MathBlock
        BlockKind.Quote -> CaretPlace.Quote
        BlockKind.Table -> CaretPlace.Table
        else -> CaretPlace.Paragraph
    }
}

// region Resolving a caret on screen

/** [shown]'s caret on screen now (layer coordinates), or null: its block isn't composed, or its character hasn't arrived. */
private fun resolveCaret(shown: ShownCaret, editor: PageEditorState, geometry: EditorGeometry, tables: TableBlockStates, layer: LayoutCoordinates): ResolvedCaret? {
    val caret = shown.caret
    val entry = geometry.find(caret.blockId)
    if (entry != null) {
        val text = entry.text?.takeIf { it.isAttached } ?: return null
        val layout = entry.layout ?: return null
        val focusOffset = editor.caretOffsetOf(caret.blockId, entry.rawText, caret.focus) ?: return null
        val origin = layer.localPositionOf(text, Offset.Zero)
        val box = boxAt(layout, entry.layoutOffsetOf(focusOffset, layout), caret.focus.side, origin, entry.plainCaret)
        // A code line scrolled sideways out of view: not drawn (no edge marker).
        val visible = layer.localBoundingBoxOf(text, clipBounds = true)
        if (visible.width <= 0f || box.x < visible.left - 1f || box.x > visible.right + 1f) return null
        val tints = ArrayList<Rect>()
        val anchorBlock = caret.anchorBlockId ?: caret.blockId
        if (anchorBlock == caret.blockId) {
            val anchorOffset = editor.caretOffsetOf(caret.blockId, entry.rawText, caret.anchor)
            if (anchorOffset != null && anchorOffset != focusOffset) {
                tints += lineRects(layout, entry.layoutOffsetOf(minOf(anchorOffset, focusOffset), layout), entry.layoutOffsetOf(maxOf(anchorOffset, focusOffset), layout), origin)
            }
        } else {
            tints += crossBlockTints(caret.anchorBlockId!!, caret.anchor, caret.blockId, focusOffset, editor, geometry, layer)
        }
        return ResolvedCaret(shown, box, tints.map { it.intersectOrSelf(visible) })
    }
    val table = tables.find(caret.blockId) ?: return null
    return resolveInTable(shown, table, editor, layer)
}

private fun Rect.intersectOrSelf(clip: Rect): Rect = if (overlaps(clip)) intersect(clip) else Rect.Zero

/** The tints of a selection from [anchor] in [anchorBlockId] to [focusOffset] in [focusBlockId]: every block between, whole. */
private fun crossBlockTints(
    anchorBlockId: BlockId,
    anchor: CharRef,
    focusBlockId: BlockId,
    focusOffset: Int,
    editor: PageEditorState,
    geometry: EditorGeometry,
    layer: LayoutCoordinates,
): List<Rect> {
    val anchorIndex = editor.indexOf(anchorBlockId)
    val focusIndex = editor.indexOf(focusBlockId)
    if (anchorIndex < 0 || focusIndex < 0) return emptyList()
    val forward = anchorIndex < focusIndex
    val rects = ArrayList<Rect>()
    for (index in minOf(anchorIndex, focusIndex)..maxOf(anchorIndex, focusIndex)) {
        val block = editor.blocks.getOrNull(index) ?: continue
        val entry = geometry.find(block.id) ?: continue
        val text = entry.text?.takeIf { it.isAttached } ?: continue
        val layout = entry.layout ?: continue
        val length = entry.rawText.length
        val (from, to) = when (block.id) {
            anchorBlockId -> {
                val offset = editor.caretOffsetOf(block.id, entry.rawText, anchor) ?: continue
                if (forward) offset to length else 0 to offset
            }
            focusBlockId -> if (forward) 0 to focusOffset else focusOffset to length
            else -> 0 to length
        }
        if (from >= to) continue
        rects += lineRects(layout, entry.layoutOffsetOf(from, layout), entry.layoutOffsetOf(to, layout), layer.localPositionOf(text, Offset.Zero))
    }
    return rects
}

/** A caret in a table block: on the cell field's layout when that cell is being edited here, else on the cell's line. */
private fun resolveInTable(shown: ShownCaret, table: TableBlockState, editor: PageEditorState, layer: LayoutCoordinates): ResolvedCaret? {
    val caret = shown.caret
    val text = editor.blocks.firstOrNull { it.id == caret.blockId }?.text ?: return null
    val focusRaw = editor.caretOffsetOf(caret.blockId, text, caret.focus) ?: return null
    val focus = TableCaretMap.cellAt(text, focusRaw) ?: return null
    val anchorRaw = if (caret.anchorBlockId == null || caret.anchorBlockId == caret.blockId) editor.caretOffsetOf(caret.blockId, text, caret.anchor) else null
    val anchor = anchorRaw?.let { TableCaretMap.cellAt(text, it) }?.takeIf { it.row == focus.row && it.column == focus.column }
    val cell = CellRef(focus.row, focus.column)
    if (table.editing == cell) {
        val coordinates = table.fieldCoordinates?.takeIf { it.isAttached } ?: return null
        val layout = table.fieldLayout?.invoke() ?: return null
        val length = layout.layoutInput.text.length
        val origin = layer.localPositionOf(coordinates, Offset.Zero)
        val box = boxAt(layout, focus.offset.coerceIn(0, length), caret.focus.side, origin)
        val tints = anchor?.takeIf { it.offset != focus.offset }?.let { other ->
            lineRects(layout, minOf(other.offset, focus.offset).coerceIn(0, length), maxOf(other.offset, focus.offset).coerceIn(0, length), origin)
        }.orEmpty()
        return ResolvedCaret(shown, box, tints)
    }
    val cellText = TableMarkdown.parse(text)?.let { parsed -> parsed.rows.getOrNull(focus.row)?.getOrNull(focus.column) } ?: return null
    fun lineOf(offset: Int): Pair<Int, Int> {
        var lineIndex = 0
        var lineStart = 0
        for (i in 0 until offset.coerceAtMost(cellText.length)) {
            if (cellText[i] == '\n') {
                lineIndex++
                lineStart = i + 1
            }
        }
        return lineIndex to offset - lineStart
    }
    val (focusLine, focusInLine) = lineOf(focus.offset)
    val line = table.cellLineOrNull(cell, focusLine) ?: return null
    val coordinates = line.coordinates?.takeIf { it.isAttached } ?: return null
    val origin = layer.localPositionOf(coordinates, Offset.Zero)
    val layout = line.layout
    if (layout == null) {
        // An empty cell: the caret at the start of its line box.
        return ResolvedCaret(shown, CaretBox(origin.x, origin.y, coordinates.size.height.toFloat()), emptyList())
    }
    val box = boxAt(layout, line.layoutOffsetOf(focusInLine, layout), caret.focus.side, origin)
    val tints = ArrayList<Rect>()
    if (anchor != null && anchor.offset != focus.offset) {
        val (anchorLine, anchorInLine) = lineOf(anchor.offset)
        val (firstLine, firstOffset) = if (anchor.offset < focus.offset) anchorLine to anchorInLine else focusLine to focusInLine
        val (lastLine, lastOffset) = if (anchor.offset < focus.offset) focusLine to focusInLine else anchorLine to anchorInLine
        for (index in firstLine..lastLine) {
            val other = table.cellLineOrNull(cell, index) ?: continue
            val otherLayout = other.layout ?: continue
            val otherCoordinates = other.coordinates?.takeIf { it.isAttached } ?: continue
            val from = if (index == firstLine) other.layoutOffsetOf(firstOffset, otherLayout) else 0
            val to = if (index == lastLine) other.layoutOffsetOf(lastOffset, otherLayout) else otherLayout.layoutInput.text.length
            tints += lineRects(otherLayout, from, to, layer.localPositionOf(otherCoordinates, Offset.Zero))
        }
    }
    return ResolvedCaret(shown, box, tints)
}

/**
 * The gap at layout [offset] as a [CaretBox] (the line box, [origin] added). The side decides line ends: a caret
 * after the last character of a visual line stays at its end, one before the first character of the next line at its
 * start (ui-rtc-carets.md "The caret"). With [plain] (the block shows rendered inline math) the box is text-sized.
 */
internal fun boxAt(layout: TextLayoutResult, offset: Int, side: CaretSide, origin: Offset, plain: PlainCaret? = null): CaretBox {
    val text = layout.layoutInput.text
    val clamped = offset.coerceIn(0, text.length)
    var line = layout.getLineForOffset(clamped)
    var x = layout.getHorizontalPosition(clamped, usePrimaryDirection = true)
    if (side == CaretSide.After && clamped > 0 && line > 0 && layout.getLineStart(line) == clamped && text[clamped - 1] != '\n') {
        // A soft wrap: the end of the line above, after its last visible character.
        line -= 1
        var last = clamped - 1
        val lineStart = layout.getLineStart(line)
        while (last > lineStart && text[last].isWhitespace()) last--
        x = layout.getBoundingBox(last).right
    }
    if (plain != null) {
        // A block with rendered inline math: as tall as plain text, like the local caret (a formula makes its line taller).
        val (top, bottom) = plain.spanOn(layout, line)
        return CaretBox(origin.x + x, origin.y + top, bottom - top)
    }
    val top = layout.getLineTop(line)
    return CaretBox(origin.x + x, origin.y + top, layout.getLineBottom(line) - top)
}

/** The selection from layout offset [from] to [to] as one rect per visual line, as tall as the line box. */
internal fun lineRects(layout: TextLayoutResult, from: Int, to: Int, origin: Offset): List<Rect> {
    val length = layout.layoutInput.text.length
    val start = from.coerceIn(0, length)
    val end = to.coerceIn(0, length)
    if (start >= end) return emptyList()
    val firstLine = layout.getLineForOffset(start)
    val lastLine = layout.getLineForOffset(end)
    val rects = ArrayList<Rect>()
    for (line in firstLine..lastLine) {
        val left = if (line == firstLine) layout.getHorizontalPosition(start, true) else layout.getLineLeft(line)
        val right = if (line == lastLine) layout.getHorizontalPosition(end, true) else layout.getLineRight(line)
        if (right - left < 0.5f) continue
        rects += Rect(origin.x + left, origin.y + layout.getLineTop(line), origin.x + right, origin.y + layout.getLineBottom(line))
    }
    return rects
}

// endregion

// region The user's own caret, as sent

/** The user's caret as sent, and the text it is in (a change of that text while the caret moves is typing). */
internal data class LocalCaret(val caret: SocketCaret, val blockId: BlockId, val text: String)

/**
 * Where the user's caret or selection is, as character references (RTC R4): a cell being edited in a table, a
 * selection across blocks, or the active block while one of its fields has focus; null otherwise (the title, nothing
 * focused). Reads snapshot state, so [snapshotFlow] follows it.
 */
internal fun localCaretOf(editor: PageEditorState, geometry: EditorGeometry, tables: TableBlockStates): LocalCaret? {
    editor.caretRevision
    for (table in tables.all()) {
        val cell = table.editing ?: continue
        val text = editor.blocks.firstOrNull { it.id == table.blockId }?.text ?: continue
        val selection = table.field.selection
        val anchorRaw = TableCaretMap.rawOffsetOf(text, cell.row, cell.column, selection.start) ?: continue
        val focusRaw = TableCaretMap.rawOffsetOf(text, cell.row, cell.column, selection.end) ?: continue
        val anchor = editor.caretRefOf(table.blockId, text, anchorRaw, preferBefore = false) ?: continue
        val focus = editor.caretRefOf(table.blockId, text, focusRaw, preferBefore = false) ?: continue
        return LocalCaret(socketCaretOf(table.blockId, anchor, focus, null, typing = false), table.blockId, table.field.text.toString())
    }
    val multi = editor.multiSelection
    if (multi != null) {
        fun ref(blockId: BlockId, offset: Int): CharRef? {
            val text = editor.blocks.firstOrNull { it.id == blockId }?.text ?: return null
            return editor.caretRefOf(blockId, text, offset, preferBefore = false)
        }
        val anchor = ref(multi.anchor.blockId, multi.anchor.offset) ?: return null
        val focus = ref(multi.focus.blockId, multi.focus.offset) ?: return null
        return LocalCaret(socketCaretOf(multi.focus.blockId, anchor, focus, multi.anchor.blockId, typing = false), multi.focus.blockId, "")
    }
    val active = editor.activeBlockId ?: return null
    if (!editor.hasFocus || editor.titleFocused) return null
    val text = editor.blockField.text.toString()
    val selection = editor.blockField.selection
    val entry = geometry.find(active)
    fun startsVisualLine(offset: Int): Boolean {
        val layout = entry?.layout ?: return false
        if (offset <= 0 || offset > text.length || text[offset - 1] == '\n') return false
        val layoutOffset = entry.layoutOffsetOf(offset, layout)
        val line = layout.getLineForOffset(layoutOffset)
        return line > 0 && layout.getLineStart(line) == layoutOffset
    }
    val anchor = editor.caretRefOf(active, text, selection.start, startsVisualLine(selection.start)) ?: return null
    val focus = editor.caretRefOf(active, text, selection.end, startsVisualLine(selection.end)) ?: return null
    return LocalCaret(socketCaretOf(active, anchor, focus, null, typing = false), active, text)
}

/**
 * Reports the user's caret to [pageCarets] while composed: on every change (the hub throttles), with `typing` when the
 * text it is in changed since the previous report.
 */
@Composable
internal fun ReportLocalCaret(editor: PageEditorState, geometry: EditorGeometry, tables: TableBlockStates, pageCarets: PageCarets) {
    LaunchedEffect(editor, pageCarets) {
        var previous: LocalCaret? = null
        try {
            snapshotFlow { localCaretOf(editor, geometry, tables) }.collect { local ->
                val typing = local != null && previous != null && previous!!.blockId == local.blockId && previous!!.text != local.text
                previous = local
                pageCarets.reportLocal(local?.caret?.copy(typing = typing))
            }
        } finally {
            pageCarets.reportLocal(null)
        }
    }
}

// endregion

