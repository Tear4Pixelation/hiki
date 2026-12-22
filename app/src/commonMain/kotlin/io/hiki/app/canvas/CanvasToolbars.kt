package io.hiki.app.canvas

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.CanvasSymbols
import io.hiki.core.canvas.ItemColor

/** The tool's glyph (mockup TOOLS). */
internal val CanvasTool.icon: ImageVector
    get() = when (this) {
        CanvasTool.Select -> CanvasSymbols.Select
        CanvasTool.Hand -> CanvasSymbols.Hand
        CanvasTool.Text -> CanvasSymbols.Text
        CanvasTool.Frame -> CanvasSymbols.Frame
        CanvasTool.Arrow -> CanvasSymbols.Arrow
        CanvasTool.Embed -> CanvasSymbols.Embed
        CanvasTool.Page -> CanvasSymbols.PageCard
        CanvasTool.Image -> CanvasSymbols.Image
    }

/** A 48 dp (phone 44 dp) toolbar button: a filled toggle when [selected] (the shape morphs to 16 dp corners, §6.4). */
@Composable
private fun ToolButton(icon: ImageVector, label: String, selected: Boolean, enabled: Boolean, size: androidx.compose.ui.unit.Dp, tag: String, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(if (selected) 16.dp else size / 2)
    Box(
        Modifier
            .size(size)
            .clip(shape)
            .background(if (selected) colors.primary else Color.Transparent)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .semantics {
                contentDescription = label
                this.selected = selected
            }
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        val tint = when {
            selected -> colors.onPrimary
            !enabled -> colors.onPrimaryContainer.copy(alpha = 0.38f)
            else -> colors.onPrimaryContainer
        }
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(24.dp))
    }
}

/**
 * The bottom-centre floating toolbar (decided 2; M3 Expressive, vibrant `primaryContainer`, §6.4): Select · Hand │ Text ·
 * Frame · Arrow │ Embed · Page · Image. Arrow (C2) and Embed (C3) are disabled in C1. Viewers get Select and Hand.
 * On a phone: Select · Text · Frame · Arrow · Embed and a "+" overflow (Page card, Image, Hand).
 */
@Composable
internal fun CanvasBottomToolbar(
    state: CanvasState,
    phone: Boolean,
    onTool: (CanvasTool) -> Unit,
    modifier: Modifier = Modifier,
    /** The page picker of the Page card tool, anchored at its button (or the phone's "+"): shown while it is open. */
    pagePicker: @Composable () -> Unit = {},
    /** The embed pickers of the Embed tool (C3), anchored at its button. */
    embedPicker: @Composable () -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    val buttonSize = if (phone) 44.dp else 48.dp
    val editable = !state.readOnly
    val groups: List<List<CanvasTool>> = when {
        !editable -> listOf(listOf(CanvasTool.Select, CanvasTool.Hand))
        phone -> listOf(listOf(CanvasTool.Select, CanvasTool.Text, CanvasTool.Frame, CanvasTool.Arrow, CanvasTool.Embed))
        else -> listOf(
            listOf(CanvasTool.Select, CanvasTool.Hand),
            listOf(CanvasTool.Text, CanvasTool.Frame, CanvasTool.Arrow),
            listOf(CanvasTool.Embed, CanvasTool.Page, CanvasTool.Image),
        )
    }
    Surface(
        modifier = modifier.testTag("canvas-toolbar"),
        shape = RoundedCornerShape(32.dp),
        color = colors.primaryContainer,
        contentColor = colors.onPrimaryContainer,
        shadowElevation = 6.dp,
    ) {
        Row(Modifier.padding(if (phone) 6.dp else 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(if (phone) 0.dp else 4.dp)) {
            for ((index, group) in groups.withIndex()) {
                if (index > 0) Separator()
                for (tool in group) {
                    val hint = when {
                        tool.key != null -> "${tool.label} (${tool.key})"
                        else -> tool.label
                    }
                    Box {
                        ToolButton(tool.icon, hint, state.tool == tool, tool.enabled, buttonSize, "canvas-tool-${tool.name.lowercase()}") { onTool(tool) }
                        if (tool == CanvasTool.Page) pagePicker()
                        if (tool == CanvasTool.Embed) embedPicker()
                    }
                }
            }
            if (phone && editable) {
                Separator()
                var open by remember { mutableStateOf(false) }
                Box {
                    ToolButton(CanvasSymbols.Add, "More tools", false, true, buttonSize, "canvas-tool-more") { open = true }
                    pagePicker()
                    DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                        for (tool in listOf(CanvasTool.Page, CanvasTool.Image, CanvasTool.Hand)) {
                            DropdownMenuItem(
                                text = { Text(tool.label) },
                                leadingIcon = { Icon(tool.icon, contentDescription = null) },
                                onClick = {
                                    open = false
                                    onTool(tool)
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Separator() {
    Box(Modifier.padding(horizontal = 4.dp).width(1.dp).height(32.dp).background(MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.2f)))
}

/** The zoom control bottom-right (§6.4): − · "84 %" (menu: Fit all, Fit selection, 50/100/200 %) · +. Phone: the % only, top-right. */
@Composable
internal fun CanvasZoomControl(
    zoom: Float,
    phone: Boolean,
    onZoomStep: (Boolean) -> Unit,
    onFitAll: () -> Unit,
    onFitSelection: (() -> Unit)?,
    onZoomTo: (Float) -> Unit,
    modifier: Modifier = Modifier,
    /** Back to the content (review round 1): zoom to fit everything; null when the canvas is empty. */
    onFitContent: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    var menu by remember { mutableStateOf(false) }
    Surface(modifier = modifier.testTag("canvas-zoom"), shape = RoundedCornerShape(24.dp), color = colors.surfaceContainerHigh, contentColor = colors.onSurfaceVariant, shadowElevation = 3.dp) {
        Row(Modifier.padding(4.dp).height(if (phone) 32.dp else 40.dp), verticalAlignment = Alignment.CenterVertically) {
            if (onFitContent != null) {
                SmallIconButton(CanvasSymbols.Frame, "Zoom to fit (Shift+1)", size = if (phone) 32.dp else 40.dp, modifier = Modifier.testTag("canvas-zoom-fit"), onClick = onFitContent)
            }
            if (!phone) SmallIconButton(CanvasSymbols.Remove, "Zoom out") { onZoomStep(false) }
            Box {
                Box(
                    Modifier.clip(RoundedCornerShape(20.dp)).clickable(role = Role.Button) { menu = true }.widthIn(min = 56.dp).padding(horizontal = 8.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("${(zoom * 100).toInt()} %", style = MaterialTheme.typography.labelLarge, modifier = Modifier.testTag("canvas-zoom-percent"))
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text("Fit all") }, trailingIcon = { Text("Shift+1") }, onClick = { menu = false; onFitAll() })
                    DropdownMenuItem(text = { Text("Fit selection") }, trailingIcon = { Text("Shift+2") }, enabled = onFitSelection != null, onClick = { menu = false; onFitSelection?.invoke() })
                    for (preset in listOf(0.5f, 1f, 2f)) {
                        DropdownMenuItem(text = { Text("${(preset * 100).toInt()} %") }, onClick = { menu = false; onZoomTo(preset) })
                    }
                }
            }
            if (!phone) SmallIconButton(CanvasSymbols.Add, "Zoom in") { onZoomStep(true) }
        }
    }
}

@Composable
private fun SmallIconButton(icon: ImageVector, label: String, size: androidx.compose.ui.unit.Dp = 40.dp, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier.size(size).clip(CircleShape).clickable(role = Role.Button, onClick = onClick).semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp))
    }
}

/**
 * The item toolbar (decided 3/11, §6.4): 8 dp left of the selected or edited item, `surfaceContainerHigh`, 20 dp
 * corners, elevation 2, 40 dp buttons: the colour circle (palette to its right), Comment, the drag handle (moves the item
 * even while its text is edited). Can comment: Comment only.
 */
@Composable
internal fun CanvasItemToolbar(
    color: ItemColor?,
    mixedColors: Boolean,
    surfaces: CanvasSurfaces,
    canEdit: Boolean,
    canComment: Boolean,
    phone: Boolean,
    onColor: (ItemColor?) -> Unit,
    onComment: () -> Unit,
    onDragStart: () -> Unit,
    onDrag: (dxPx: Float, dyPx: Float) -> Unit,
    onDragEnd: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    var palette by remember { mutableStateOf(false) }
    Surface(modifier = modifier.testTag("canvas-item-toolbar"), shape = RoundedCornerShape(20.dp), color = colors.surfaceContainerHigh, contentColor = colors.onSurfaceVariant, shadowElevation = 2.dp) {
        Column(Modifier.padding(4.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (canEdit) {
                Box {
                    Box(
                        Modifier.size(40.dp).clip(CircleShape).clickable(role = Role.Button) { palette = true }
                            .semantics { contentDescription = "Colour" }.testTag("canvas-color-circle"),
                        contentAlignment = Alignment.Center,
                    ) {
                        val fill = if (color == null || mixedColors) surfaces.cardOnPlane else surfaces.colors(color).container
                        Box(Modifier.size(20.dp).clip(CircleShape).background(fill).border(1.dp, MaterialTheme.colorScheme.outline, CircleShape))
                    }
                    if (palette) {
                        androidx.compose.ui.window.Popup(
                            alignment = Alignment.TopStart,
                            offset = androidx.compose.ui.unit.IntOffset(0, 0),
                            onDismissRequest = { palette = false },
                            properties = androidx.compose.ui.window.PopupProperties(focusable = true),
                        ) {
                            Box(Modifier.padding(start = 48.dp)) {
                                CanvasColorPalette(color.takeUnless { mixedColors }, surfaces, phone) { chosen ->
                                    palette = false
                                    onColor(chosen)
                                }
                            }
                        }
                    }
                }
            }
            if (canComment) SmallIconButton(CanvasSymbols.AddComment, "Comment", modifier = Modifier.testTag("canvas-item-comment"), onClick = onComment)
            if (canEdit) {
                Box(
                    Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .pointerHoverIcon(PointerIcon.Hand)
                        .semantics { contentDescription = "Drag to move" }
                        .testTag("canvas-drag-handle")
                        .pointerInput(Unit) {
                            detectDragGestures(
                                onDragStart = { onDragStart() },
                                onDragEnd = onDragEnd,
                                onDragCancel = onDragEnd,
                            ) { change, amount ->
                                change.consume()
                                onDrag(amount.x, amount.y)
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(CanvasSymbols.DragIndicator, contentDescription = null, modifier = Modifier.size(20.dp))
                }
            }
        }
    }
}

/** The palette (§6.4): None and the six colours as 32 dp circles in one row (two rows of four on a phone), the current ringed. */
@Composable
internal fun CanvasColorPalette(current: ItemColor?, surfaces: CanvasSurfaces, phone: Boolean, onPick: (ItemColor?) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(shape = RoundedCornerShape(20.dp), color = colors.surfaceContainerHigh, shadowElevation = 6.dp, modifier = Modifier.testTag("canvas-palette")) {
        FlowRow(Modifier.padding(8.dp).widthIn(max = if (phone) 184.dp else 344.dp), horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            // Review round 1: no grey (the default card colour is the neutral one); stored grey still draws.
            val choices: List<ItemColor?> = listOf(null) + ItemColor.entries.filter { it != ItemColor.Grey }
            for (choice in choices) {
                val label = choice?.name ?: "Default"
                Box(
                    Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .then(if (choice == current) Modifier.border(2.dp, colors.onSurface, CircleShape) else Modifier)
                        .clickable(role = Role.Button) { onPick(choice) }
                        .semantics { contentDescription = label }
                        .testTag("canvas-palette-${label.lowercase()}"),
                    contentAlignment = Alignment.Center,
                ) {
                    val fill = if (choice == null) surfaces.cardOnPlane else surfaces.colors(choice).container
                    Box(Modifier.size(32.dp).clip(CircleShape).background(fill).border(1.dp, colors.outline, CircleShape))
                }
            }
        }
    }
}

/**
 * The selection toolbar above the selection (§6.4, the formatting bar's place): align and distribute (C2, two or more
 * items: an "Align" menu), group / ungroup (C2), z-order, Duplicate, Copy link to item (one item), Delete.
 */
@Composable
internal fun CanvasSelectionToolbar(
    onFront: () -> Unit,
    onBack: () -> Unit,
    onDuplicate: () -> Unit,
    onDelete: () -> Unit,
    modifier: Modifier = Modifier,
    /** Items selected (arrows apart): align from two, distribute from three, group from two. */
    itemCount: Int = 1,
    isGroup: Boolean = false,
    onGroup: () -> Unit = {},
    onUngroup: () -> Unit = {},
    onAlign: (io.hiki.core.canvas.CanvasPlanners.Alignment) -> Unit = {},
    onDistribute: (Boolean) -> Unit = {},
    /** One item: "Copy link to item" (§5); null: not offered. */
    onCopyLink: (() -> Unit)? = null,
    /** One card: "Copy embed" (§5, C3: paste it into a page for an embed of the card); null: not offered. */
    onCopyEmbed: (() -> Unit)? = null,
    /** One card that can fit its content: true when it has a fixed size, false when it fits; null: no size group. */
    fixedSize: Boolean? = null,
    onSizeMode: (Boolean) -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    Surface(modifier = modifier.testTag("canvas-selection-toolbar"), shape = RoundedCornerShape(24.dp), color = colors.surfaceContainerHigh, contentColor = colors.onSurfaceVariant, shadowElevation = 2.dp) {
        Row(Modifier.padding(4.dp), verticalAlignment = Alignment.CenterVertically) {
            if (fixedSize != null) {
                // The approved sizing mockup: an M3 Expressive connected button group, Fit content | Fixed size.
                SizeModeGroup(fixed = fixedSize, onSizeMode = onSizeMode)
                Box(Modifier.padding(horizontal = 4.dp).width(1.dp).height(24.dp).background(colors.outlineVariant))
            }
            if (itemCount >= 2) {
                var alignMenu by remember { mutableStateOf(false) }
                Box {
                    SmallIconButton(CanvasSymbols.AlignLeft, "Align and distribute", modifier = Modifier.testTag("canvas-align")) { alignMenu = true }
                    DropdownMenu(expanded = alignMenu, onDismissRequest = { alignMenu = false }) {
                        val alignments = listOf(
                            Triple(io.hiki.core.canvas.CanvasPlanners.Alignment.Left, "Align left", CanvasSymbols.AlignLeft),
                            Triple(io.hiki.core.canvas.CanvasPlanners.Alignment.CenterHorizontally, "Align centres horizontally", CanvasSymbols.AlignCenterHorizontally),
                            Triple(io.hiki.core.canvas.CanvasPlanners.Alignment.Right, "Align right", CanvasSymbols.AlignRight),
                            Triple(io.hiki.core.canvas.CanvasPlanners.Alignment.Top, "Align top", CanvasSymbols.AlignTop),
                            Triple(io.hiki.core.canvas.CanvasPlanners.Alignment.CenterVertically, "Align centres vertically", CanvasSymbols.AlignCenterVertically),
                            Triple(io.hiki.core.canvas.CanvasPlanners.Alignment.Bottom, "Align bottom", CanvasSymbols.AlignBottom),
                        )
                        for ((alignment, label, icon) in alignments) {
                            DropdownMenuItem(
                                text = { Text(label) },
                                leadingIcon = { Icon(icon, contentDescription = null) },
                                onClick = {
                                    alignMenu = false
                                    onAlign(alignment)
                                },
                                modifier = Modifier.testTag("canvas-align-${alignment.name.lowercase()}"),
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("Distribute horizontally") },
                            leadingIcon = { Icon(CanvasSymbols.DistributeHorizontally, contentDescription = null) },
                            enabled = itemCount >= 3,
                            onClick = {
                                alignMenu = false
                                onDistribute(true)
                            },
                            modifier = Modifier.testTag("canvas-distribute-horizontally"),
                        )
                        DropdownMenuItem(
                            text = { Text("Distribute vertically") },
                            leadingIcon = { Icon(CanvasSymbols.DistributeVertically, contentDescription = null) },
                            enabled = itemCount >= 3,
                            onClick = {
                                alignMenu = false
                                onDistribute(false)
                            },
                            modifier = Modifier.testTag("canvas-distribute-vertically"),
                        )
                    }
                }
            }
            if (isGroup) {
                SmallIconButton(CanvasSymbols.Ungroup, "Ungroup (Ctrl+Shift+G)", modifier = Modifier.testTag("canvas-ungroup"), onClick = onUngroup)
            } else if (itemCount >= 2) {
                SmallIconButton(CanvasSymbols.Group, "Group (Ctrl+G)", modifier = Modifier.testTag("canvas-group"), onClick = onGroup)
            }
            if (itemCount >= 2 || isGroup) Box(Modifier.padding(horizontal = 4.dp).width(1.dp).height(24.dp).background(colors.outlineVariant))
            SmallIconButton(CanvasSymbols.BringToFront, "Bring to front (Ctrl+])", onClick = onFront)
            SmallIconButton(CanvasSymbols.SendToBack, "Send to back (Ctrl+[)", onClick = onBack)
            Box(Modifier.padding(horizontal = 4.dp).width(1.dp).height(24.dp).background(colors.outlineVariant))
            SmallIconButton(CanvasSymbols.ContentCopy, "Duplicate (Ctrl+D)", onClick = onDuplicate)
            if (onCopyLink != null) SmallIconButton(CanvasSymbols.Link, "Copy link to item", modifier = Modifier.testTag("canvas-copy-link"), onClick = onCopyLink)
            if (onCopyEmbed != null) SmallIconButton(CanvasSymbols.Embed, "Copy embed", modifier = Modifier.testTag("canvas-copy-embed"), onClick = onCopyEmbed)
            SmallIconButton(CanvasSymbols.Delete, "Delete", modifier = Modifier.testTag("canvas-delete"), onClick = onDelete)
        }
    }
}

/** "Fit content | Fixed size": two connected buttons, the chosen one `secondaryContainer` and fully round. */
@Composable
private fun SizeModeGroup(fixed: Boolean, onSizeMode: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        for ((isFixed, label) in listOf(false to "Fit content", true to "Fixed size")) {
            val selected = fixed == isFixed
            val shape = when {
                selected -> RoundedCornerShape(20.dp)
                !isFixed -> RoundedCornerShape(topStart = 20.dp, bottomStart = 20.dp, topEnd = 6.dp, bottomEnd = 6.dp)
                else -> RoundedCornerShape(topStart = 6.dp, bottomStart = 6.dp, topEnd = 20.dp, bottomEnd = 20.dp)
            }
            Row(
                Modifier
                    .height(40.dp)
                    .clip(shape)
                    .background(if (selected) colors.secondaryContainer else colors.surfaceContainerHighest)
                    .clickable(role = Role.Button) { onSizeMode(isFixed) }
                    .semantics {
                        contentDescription = label
                        this.selected = selected
                    }
                    .testTag(if (isFixed) "canvas-size-fixed" else "canvas-size-fit")
                    .padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(if (isFixed) CanvasSymbols.FixedSize else CanvasSymbols.FitContent, contentDescription = null, modifier = Modifier.size(18.dp),
                    tint = if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant)
                Text(label, style = MaterialTheme.typography.labelLarge, color = if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant)
            }
        }
    }
}

/** A 40 dp round icon button that shows [selected] as a `secondaryContainer` fill (the arrow toolbar's choices). */
@Composable
internal fun ToggleIcon(icon: ImageVector, label: String, selected: Boolean, tag: String, size: androidx.compose.ui.unit.Dp = 40.dp, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier
            .size(size)
            .clip(CircleShape)
            .background(if (selected) colors.secondaryContainer else Color.Transparent)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics {
                contentDescription = label
                this.selected = selected
            }
            .testTag(tag),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
    }
}
