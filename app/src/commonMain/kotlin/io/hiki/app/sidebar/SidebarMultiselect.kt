package io.hiki.app.sidebar

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import io.hiki.app.icons.MaterialSymbols
import io.hiki.app.icons.PageIcons
import kotlin.math.roundToInt

/** A drag of sidebar pages in progress (docs/ui-sidebar.md "Drag and drop"). */
data class SidebarDrag(
    /** The dragged pages: the whole selection when a picked row was grabbed, else only that row's page. */
    val pageIds: Set<PageId>,
    /** The row that was grabbed: the preview shows its icon and title. */
    val grabbed: SidebarRow,
    /** The pointer in window coordinates. */
    val pointer: Offset,
    val target: DropTarget? = null,
    val verdict: DropVerdict? = null,
    /** A reason the drag can't start or go anywhere at all (e.g. no edit access to any dragged page). */
    val blockedReason: String? = null,
)

/**
 * The sidebar's multiselect and drag state, hoisted to the shell so the selection toolbar, the dialogs and the editor
 * (a drop target) share it. Geometry (window coordinates) is registered by the rows and areas while they are laid out.
 */
@Stable
class SidebarMultiselectState {
    var selection: SidebarSelection by mutableStateOf(SidebarSelection())
    var drag: SidebarDrag? by mutableStateOf(null)

    /** The open page's editor in the wide layout (a drop target for links), or null. */
    var editorBounds: Rect? = null

    internal val rowBounds = HashMap<SidebarRowKey, Rect>()
    internal var trashBounds: Rect? = null
    internal var pinnedBounds: Rect? = null
    internal var pagesAreaBounds: Rect? = null

    /** "Shared with me" in the rail: never a drop target (another sharing scope, decision 5). */
    internal var sharedWithMeBounds: Rect? = null

    fun clear() {
        selection = SidebarSelection()
    }

    /** The pages a drag grabbing [row] moves: the selection if the row is picked, else only the row's page. */
    fun draggedPagesFor(row: SidebarRow): Set<PageId> =
        if (row.pageId in selection) selection.pageIds else setOf(row.pageId)
}

/** Metrics of the selection toolbar: the vibrant floating toolbar's (like the formatting bar). */
internal object SelectionToolbarMetrics {
    val Height = 48.dp
    val ButtonSize = 40.dp
    val HorizontalPadding = 4.dp
    val BottomOffset = 8.dp
}

/**
 * The selection toolbar (mockup section 3): a vibrant floating toolbar (48 dp, `tertiaryContainer`, elevation level 3)
 * floating over the user row: × (Clear selection), "N selected", Move to…, Copy to… (with other workspaces reachable;
 * then a narrow rail shows just "N"), Pin/Unpin, Move to trash (in `error`, like
 * the menu's danger item). A button whose action no picked page allows is disabled (38 %) and says why on hover.
 */
@Composable
internal fun SelectionToolbar(
    visible: Boolean,
    count: Int,
    allPinned: Boolean,
    moveDisabledReason: String?,
    trashDisabledReason: String?,
    onClear: () -> Unit,
    onMove: () -> Unit,
    onTogglePin: () -> Unit,
    onTrash: () -> Unit,
    modifier: Modifier = Modifier,
    /** "Copy N pages to…" (other workspaces only), after Move; null: not offered (no other workspaces reachable). */
    onCopy: (() -> Unit)? = null,
) {
    val motionScheme = MaterialTheme.motionScheme
    AnimatedVisibility(
        visible = visible,
        enter = slideInVertically(motionScheme.fastSpatialSpec()) { it } + fadeIn(motionScheme.fastEffectsSpec()),
        exit = slideOutVertically(motionScheme.fastSpatialSpec()) { it } + fadeOut(motionScheme.fastEffectsSpec()),
        modifier = modifier,
    ) {
        val colorScheme = MaterialTheme.colorScheme
        val shape = CircleShape
        // With Copy the toolbar has five buttons; on a narrow rail the label shortens to the count so they all fit.
        val labelStyle = MaterialTheme.typography.labelLarge
        val textMeasurer = rememberTextMeasurer()
        val density = LocalDensity.current
        val buttonCount = if (onCopy != null) 5 else 4
        val fullLabel = "$count selected"
        BoxWithConstraints {
            val fullLabelWidth = with(density) { textMeasurer.measure(fullLabel, labelStyle).size.width.toDp() } + 12.dp
            val fixedWidth = SelectionToolbarMetrics.HorizontalPadding * 2 + SelectionToolbarMetrics.ButtonSize * buttonCount + 2.dp * buttonCount
            val label = if (fixedWidth + fullLabelWidth <= maxWidth) fullLabel else "$count"
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp),
                modifier = Modifier
                    .padding(bottom = SelectionToolbarMetrics.BottomOffset)
                    .shadow(6.dp, shape) // elevation level 3
                    .background(colorScheme.tertiaryContainer, shape)
                    .height(SelectionToolbarMetrics.Height)
                    .padding(horizontal = SelectionToolbarMetrics.HorizontalPadding)
                    .semantics { contentDescription = "$count selected" },
            ) {
                CompositionLocalProvider(LocalContentColor provides colorScheme.onTertiaryContainer) {
                    ToolbarIconButton(MaterialSymbols.Close, "Clear selection (Esc)", onClick = onClear)
                    Text(
                        label,
                        style = labelStyle,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 6.dp).semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    ToolbarIconButton(
                        MaterialSymbols.DriveFileMove,
                        moveDisabledReason ?: "Move ${pagesText(count)} to… (M)",
                        enabled = moveDisabledReason == null,
                        onClick = onMove,
                    )
                    if (onCopy != null) {
                        ToolbarIconButton(io.hiki.app.icons.ShareSymbols.ContentCopy, "Copy ${pagesText(count)} to…", onClick = onCopy)
                    }
                    ToolbarIconButton(
                        if (allPinned) MaterialSymbols.KeepOff else MaterialSymbols.Keep,
                        if (allPinned) "Unpin" else "Pin",
                        onClick = onTogglePin,
                    )
                    ToolbarIconButton(
                        MaterialSymbols.Delete,
                        trashDisabledReason ?: "Move ${pagesText(count)} to trash (Del)",
                        enabled = trashDisabledReason == null,
                        tint = colorScheme.error,
                        onClick = onTrash,
                    )
                }
            }
        }
    }
}

internal fun pagesText(count: Int): String = if (count == 1) "1 page" else "$count pages"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ToolbarIconButton(
    icon: ImageVector,
    tooltip: String,
    enabled: Boolean = true,
    tint: androidx.compose.ui.graphics.Color = LocalContentColor.current,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val pressed by interaction.collectIsPressedAsState()
    val contentColor = LocalContentColor.current
    val stateLayer = when {
        !enabled -> 0f
        pressed -> 0.10f
        hovered -> 0.08f
        else -> 0f
    }
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text(tooltip) } },
        state = rememberTooltipState(),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(SelectionToolbarMetrics.ButtonSize)
                .clip(CircleShape)
                .background(contentColor.copy(alpha = stateLayer))
                .focusProperties { canFocus = false }
                // A disabled button still shows its tooltip (the reason) on hover.
                .hoverable(interaction)
                .clickable(interactionSource = interaction, indication = null, enabled = enabled, role = Role.Button, onClick = onClick)
                .semantics { contentDescription = tooltip },
        ) {
            Icon(icon, contentDescription = null, tint = if (enabled) tint else tint.copy(alpha = 0.38f), modifier = Modifier.size(24.dp))
        }
    }
}

/**
 * The drag preview (mockup 5.1): the grabbed row lifted (elevation 4, `surfaceContainerHighest`) next to the pointer,
 * with a large badge counting the pages; refused drops fade it and show `block`. Below it, the drop's tooltip ("Move
 * into Roadmap", or why not). On touch it floats above the finger. Drawn in a popup so it shows over the editor too.
 */
@Composable
internal fun SidebarDragPreview(drag: SidebarDrag, label: String?, touch: Boolean) {
    val refused = drag.blockedReason != null || drag.verdict is DropVerdict.Refused
    val provider = remember(drag.pointer, touch) {
        object : PopupPositionProvider {
            override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
                val x = if (touch) drag.pointer.x - 40f else drag.pointer.x + 14f
                val y = if (touch) drag.pointer.y - popupContentSize.height - 24f else drag.pointer.y + 16f
                return IntOffset(
                    x.roundToInt().coerceIn(0, (windowSize.width - popupContentSize.width).coerceAtLeast(0)),
                    y.roundToInt().coerceIn(0, (windowSize.height - popupContentSize.height).coerceAtLeast(0)),
                )
            }
        }
    }
    Popup(popupPositionProvider = provider, properties = PopupProperties(focusable = false, clippingEnabled = false)) {
        val colorScheme = MaterialTheme.colorScheme
        Column {
            val chipShape = RoundedCornerShape(20.dp)
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .alpha(if (refused) 0.6f else 1f)
                    .shadow(8.dp, chipShape) // elevation level 4
                    .background(colorScheme.surfaceContainerHighest, chipShape)
                    .heightIn(min = 40.dp)
                    .widthIn(max = 240.dp)
                    .padding(start = 12.dp, end = 12.dp),
            ) {
                Icon(
                    if (refused) MaterialSymbols.Block else PageIcons.forKey(drag.grabbed.iconKey, filled = false),
                    contentDescription = null,
                    tint = colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(SidebarMetrics.PageIconSize),
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    drag.grabbed.title,
                    style = MaterialTheme.typography.labelLarge,
                    color = colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (drag.pageIds.size > 1) {
                    Spacer(Modifier.width(8.dp))
                    // M3 large badge: 16 dp high, `error` / `onError`, label small.
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier
                            .heightIn(min = 16.dp)
                            .widthIn(min = 16.dp)
                            .background(colorScheme.error, CircleShape)
                            .padding(horizontal = 4.dp),
                    ) {
                        Text("${drag.pageIds.size}", style = MaterialTheme.typography.labelSmall, color = colorScheme.onError)
                    }
                }
            }
            if (label != null) {
                Spacer(Modifier.height(6.dp))
                Text(
                    label,
                    style = MaterialTheme.typography.bodySmall,
                    color = colorScheme.inverseOnSurface,
                    modifier = Modifier
                        .background(colorScheme.inverseSurface, RoundedCornerShape(4.dp))
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        }
    }
}

/** The 2 dp `primary` outline of a drop target (mockup 5.2). */
@Composable
internal fun Modifier.dropTargetOutline(active: Boolean, shape: androidx.compose.ui.graphics.Shape = CircleShape): Modifier =
    if (active) this.border(2.dp, MaterialTheme.colorScheme.primary, shape) else this
