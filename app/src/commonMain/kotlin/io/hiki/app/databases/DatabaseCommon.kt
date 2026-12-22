package io.hiki.app.databases

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Icon
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import io.hiki.app.HikiFonts
import io.hiki.app.icons.DatabaseSymbols
import io.hiki.app.properties.PropertyIcon
import io.hiki.app.properties.typeIcon
import io.hiki.app.properties.vector
import io.hiki.app.search.thumbGeometry
import io.hiki.app.ui.menu.HikiMenuContent
import io.hiki.app.ui.menu.HikiMenuScope
import io.hiki.app.ui.menu.LocalHikiColorStyle
import io.hiki.core.databases.FieldKind
import kotlin.math.roundToInt

/** A plain tooltip below [content]; with a [hold], hidden while [TooltipHold.held]. */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
internal fun DatabaseTooltip(text: String, hold: TooltipHold? = null, content: @Composable () -> Unit) {
    val base = rememberTooltipState()
    val state = remember(base, hold) { if (hold == null) base else HeldQuietTooltipState(base, hold) }
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
        tooltip = { PlainTooltip { Text(text) } },
        state = state,
        content = content,
    )
}

/**
 * Keeps a [DatabaseTooltip] hidden while its anchor is held: [TooltipBox] shows the tooltip on a touch long press and
 * on mouse hover, and neither may pop it up over a handle being pressed or dragged. Setting [held] hides it at once;
 * every show is ignored until it is cleared on the release.
 */
internal class TooltipHold {
    internal var onHeld: (() -> Unit)? = null
    var held: Boolean = false
        set(value) {
            field = value
            if (value) onHeld?.invoke()
        }
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
private class HeldQuietTooltipState(
    private val delegate: androidx.compose.material3.TooltipState,
    private val hold: TooltipHold,
) : androidx.compose.material3.TooltipState by delegate {
    init {
        hold.onHeld = { delegate.dismiss() }
    }

    override suspend fun show(mutatePriority: androidx.compose.foundation.MutatePriority) {
        if (!hold.held) delegate.show(mutatePriority)
    }
}

/** The `fx` marker of computed values (ui-databases.md "Computed values"): 16 dp, `primary` 14 %, monospace 10 sp bold. */
@Composable
internal fun FxMarker(modifier: Modifier = Modifier) = io.hiki.app.properties.FxMarker(modifier)

/**
 * The type label of an ambiguous name (`due [Book]`): 20 dp, 6 dp padding and corners, 11 sp medium 0.5 tracking,
 * `onSurfaceVariant` on [container] (proposed 19: `surfaceContainerHigh` on the higher header row).
 */
@Composable
internal fun TypeLabel(name: String, container: Color = MaterialTheme.colorScheme.surfaceContainerHighest, modifier: Modifier = Modifier) {
    Box(
        modifier
            .height(DatabaseMetrics.TypeLabelHeight)
            .background(container, RoundedCornerShape(DatabaseMetrics.TypeLabelCorner))
            .padding(horizontal = DatabaseMetrics.TypeLabelPadding),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            name,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = DatabaseMetrics.TypeLabelFontSize, letterSpacing = DatabaseMetrics.TypeLabelTracking, fontWeight = FontWeight.Medium),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
        )
    }
}

/** The incomplete "!" badge: 16 dp, `error` / `onError`, 11 sp semibold. */
@Composable
internal fun IncompleteBadge(missing: List<String>) {
    DatabaseTooltip(if (missing.isEmpty()) "Incomplete" else "Incomplete: missing ${missing.joinToString(", ")}") {
        Box(
            Modifier.size(DatabaseMetrics.IncompleteBadge).background(MaterialTheme.colorScheme.error, RoundedCornerShape(8.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Text("!", style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp, fontWeight = FontWeight.SemiBold, lineHeight = 16.sp), color = MaterialTheme.colorScheme.onError)
        }
    }
}

/** Test tag prefix of a row's "Doesn't match this view" chip ("database-mismatch-<row key>"). */
const val MISMATCH_CHIP_TAG = "database-mismatch"

/**
 * "Doesn’t match this view" (ui-databases.md, D7.2): under the title of a row kept visible after an edit; 20 dp,
 * padding 0 6 0 4 dp, 6 dp corners, `tertiaryContainer` / `onTertiaryContainer`, 11 sp medium 0.3 tracking,
 * `filter_alt_off` 14 dp. The tooltip says why ("Doesn’t match: incomplete, kind is written. Shown until you leave
 * this view.").
 */
@Composable
internal fun MismatchChip(state: DatabaseBlockState, row: DatabaseRow, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    DatabaseTooltip(mismatchTooltip(state, row.mismatch)) {
        Row(
            modifier
                .testTag("$MISMATCH_CHIP_TAG-${row.key}")
                .height(20.dp)
                .background(colors.tertiaryContainer, RoundedCornerShape(6.dp))
                .padding(start = 4.dp, end = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Icon(DatabaseSymbols.FilterAltOff, null, tint = colors.onTertiaryContainer, modifier = Modifier.size(14.dp))
            Text(
                "Doesn’t match this view",
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.3.sp, lineHeight = 16.sp),
                color = colors.onTertiaryContainer,
                maxLines = 1,
            )
        }
    }
}

/** The chip's tooltip: the reasons of [explanation] (D7.2 `MatchExplanation`), then how long the row stays. */
@Composable
internal fun mismatchTooltip(state: DatabaseBlockState, explanation: io.hiki.core.query.MatchExplanation?): String {
    val reasons = mismatchReasons(state, explanation)
    return (if (reasons.isEmpty()) "Doesn’t match this view" else "Doesn’t match: $reasons") + ". Shown until you leave this view."
}

/** "incomplete, kind is written": each reason, a failing condition as the builder shows it (else as written). */
@Composable
internal fun mismatchReasons(state: DatabaseBlockState, explanation: io.hiki.core.query.MatchExplanation?): String {
    val texts = ArrayList<String>()
    for (reason in explanation?.reasons.orEmpty()) {
        texts += when (reason) {
            is io.hiki.core.query.MismatchReason.Incomplete -> "incomplete"
            is io.hiki.core.query.MismatchReason.ConditionFails -> {
                val condition = reason.condition
                if (condition != null) conditionSummary(condition, state).text else reason.conditionText
            }
            io.hiki.core.query.MismatchReason.NotInSource -> "not of a source type any more"
            io.hiki.core.query.MismatchReason.Trashed -> "in the trash"
            io.hiki.core.query.MismatchReason.LeftOut -> "left out by the query"
        }
    }
    return texts.joinToString(", ")
}

/** A field's kind icon (header cells, pickers, menus): `title`, `notes`, `tag`, `arrow_drop_down_circle`, … */
internal fun fieldIcon(kind: FieldKind): ImageVector = when (kind) {
    FieldKind.Title -> DatabaseSymbols.Title
    FieldKind.Tags -> DatabaseSymbols.Sell
    FieldKind.Text -> PropertyIcon.Text.vector()
    FieldKind.Number -> PropertyIcon.Number.vector()
    FieldKind.Select -> PropertyIcon.Select.vector()
    FieldKind.Date -> DatabaseSymbols.CalendarToday
    FieldKind.Checkbox -> PropertyIcon.Checkbox.vector()
    FieldKind.List -> PropertyIcon.List.vector()
    FieldKind.Other -> PropertyIcon.Group.vector()
}

/** [field]'s icon: its kind's, or `sell` for a `Tag` property (G30; `FieldKind.Text` for the language). */
internal fun fieldIcon(field: CatalogueField): ImageVector = if (field.isTag) DatabaseSymbols.Sell else fieldIcon(field.kind)

/** A type's icon by its key (`TypeDefinition.icon`). */
internal fun typeIconOf(key: String?): ImageVector = typeIcon(key)

/**
 * A `HikiMenu` anchored to the composable around it: below it, start- or [alignEnd]-aligned, kept inside the window.
 * [minWidth] widens the menu (the quick filter menu is 300 dp).
 */
@Composable
internal fun AnchoredMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    alignEnd: Boolean = false,
    minWidth: Dp = Dp.Unspecified,
    maxHeight: Dp = Dp.Unspecified,
    offset: IntOffset = IntOffset.Zero,
    /** The items' leading slot (ui-select.md: a select menu's icon + dot is 38 dp). */
    leadingSlotWidth: Dp = io.hiki.app.ui.menu.HikiMenuDefaults.IconSize,
    content: HikiMenuScope.() -> Unit,
) {
    if (!expanded) return
    val gap = with(LocalDensity.current) { 4.dp.roundToPx() }
    val provider = remember(alignEnd, gap, offset) { BelowAnchor(alignEnd, gap, offset) }
    Popup(popupPositionProvider = provider, onDismissRequest = onDismiss, properties = PopupProperties(focusable = true)) {
        androidx.compose.runtime.CompositionLocalProvider(io.hiki.app.ui.menu.LocalMenuLeadingSlotWidth provides leadingSlotWidth) {
            HikiMenuContent(
                modifier = if (minWidth != Dp.Unspecified) Modifier.widthIn(min = minWidth) else Modifier,
                style = LocalHikiColorStyle.current,
                maxHeight = maxHeight,
                content = content,
            )
        }
    }
}

/** Below the anchor (above when it doesn't fit), start- or end-aligned, 8 px inside the window. */
internal class BelowAnchor(private val alignEnd: Boolean, private val gap: Int, private val offset: IntOffset = IntOffset.Zero) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
        val margin = 8
        val x = (if (alignEnd) anchorBounds.right - popupContentSize.width else anchorBounds.left) + offset.x
        val below = anchorBounds.bottom + gap + offset.y
        val y = if (below + popupContentSize.height <= windowSize.height - margin) below else (anchorBounds.top - gap - popupContentSize.height).coerceAtLeast(margin)
        return IntOffset(x.coerceIn(margin, (windowSize.width - popupContentSize.width - margin).coerceAtLeast(margin)), y)
    }
}

/**
 * A thin overlay scrollbar over a [ScrollState] (ui-databases.md "Grid": thin, `outlineVariant`): 4 dp, 6 dp on
 * hover and while dragged, only when the content overflows and only while scrolling, hovered or dragged
 * ([io.hiki.app.platform.rememberScrollbarVisible]). [vertical] false: along the bottom edge, [bottomInset] above it (negative: below the content's edge, in the
 * space around it, so the bar reserves none).
 */
@Composable
internal fun BoxScope.GridScrollbar(state: ScrollState, vertical: Boolean, startInset: Dp = 8.dp, endInset: Dp = 8.dp, bottomInset: Dp = 2.dp) {
    if (state.maxValue <= 0) return
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    var dragging by remember { mutableStateOf(false) }
    val thickness by animateDpAsState(if (hovered || dragging) 6.dp else 4.dp, MaterialTheme.motionScheme.fastSpatialSpec())
    val visible = io.hiki.app.platform.rememberScrollbarVisible(state.value, engaged = hovered || dragging)
    val alpha by animateFloatAsState(if (!visible) 0f else if (hovered || dragging) 1f else 0.8f, MaterialTheme.motionScheme.fastEffectsSpec())
    val color = MaterialTheme.colorScheme.outlineVariant
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.matchParentSize()) {
        val trackDp = (if (vertical) maxHeight else maxWidth) - startInset - endInset
        val track = with(density) { trackDp.toPx() }
        val viewport = state.viewportSize.toFloat()
        val geometry = thumbGeometry(viewport + state.maxValue, viewport, state.value.toFloat(), track, with(density) { 32.dp.toPx() }) ?: return@BoxWithConstraints
        val draggable = Modifier.draggable(
            rememberDraggableState { delta -> state.dispatchRawDelta(delta * geometry.scrollPerTrackPixel) },
            if (vertical) Orientation.Vertical else Orientation.Horizontal,
            onDragStarted = { dragging = true },
            onDragStopped = { dragging = false },
        )
        val start = with(density) { startInset.toPx() } + geometry.offset
        val length = with(density) { geometry.length.toDp() }
        Box(
            if (vertical) {
                Modifier.align(Alignment.TopEnd).offset { IntOffset(-2.dp.roundToPx(), start.roundToInt()) }.width(12.dp).height(length)
            } else {
                Modifier.align(Alignment.BottomStart).offset { IntOffset(start.roundToInt(), -bottomInset.roundToPx()) }.height(12.dp).width(length)
            }
                .hoverable(interactionSource)
                .then(draggable),
            contentAlignment = if (vertical) Alignment.CenterEnd else Alignment.BottomCenter,
        ) {
            Box(
                (if (vertical) Modifier.width(thickness).fillMaxHeight() else Modifier.height(thickness).fillMaxWidth())
                    .background(color.copy(alpha = color.alpha * alpha), CircleShape),
            )
        }
    }
}

/** Clamps [value] to [range] (dp ints). */
internal fun Int.clampTo(range: IntRange): Int = coerceIn(range.first, range.last)
