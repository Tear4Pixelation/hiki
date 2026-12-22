package io.hiki.app.editor

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.CalloutSymbols
import io.hiki.app.icons.EditorSymbols
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.core.editing.MathBlockBody
import io.hiki.core.markdown.BlockSyntax
import io.hiki.core.markdown.CalloutFold
import io.hiki.core.markdown.CalloutType
import io.hiki.core.markdown.Container
import io.hiki.core.markdown.TextRange
import kotlin.time.TimeSource

/**
 * The part of a block's text the caret may be in, where something is hidden before it: a code block's code between
 * its hidden fences (docs/editor.md §1), a math block's LaTeX between its hidden `$$` fences (ui-math.md), a quote or
 * callout block's text after its `> ` prefix, a callout header's title (its marker hidden too). Null: the whole text.
 */
internal fun caretRangeOf(text: String): TextRange? {
    codeContentRange(text)?.let { return it }
    MathBlockBody.rangeOf(text)?.let { return it }
    if (!text.startsWith(BlockSyntax.CONTAINER_MARKER)) return null
    val syntax = BlockSyntax.of(text)
    val hidden = syntax.callout?.titleStart ?: syntax.containerPrefixLength
    return if (hidden > 0) TextRange(hidden, text.length) else null
}

/**
 * How many characters at the start of the active field are hidden: a list item's indentation (container prefix
 * included), a header's container prefix and marker, a quoted block's `> ` prefix.
 */
internal fun hiddenPrefixOf(syntax: BlockSyntax): Int = when {
    syntax.kind.isListItem -> syntax.indentationLength
    syntax.callout != null -> syntax.callout!!.titleStart
    else -> syntax.containerPrefixLength
}

/**
 * One container level's part of one block's slice (approved mockup, style A): a quote's bar or a callout's tonal box,
 * and the insets it adds around the block. The [animatedTop] / [animatedBottom] insets fold away with the body.
 */
internal data class FrameLevel(
    val container: Container,
    val start: Dp,
    val end: Dp,
    val top: Dp,
    val bottom: Dp,
    val animatedTop: Dp,
    val animatedBottom: Dp,
    /** The first block of the container (rounded top), and the last (rounded bottom). */
    val isFirst: Boolean,
    val isLast: Boolean,
    val cornerRadius: Dp,
) {
    val isCallout: Boolean get() = container.isCallout
}

/**
 * A block's container decorations (pure; tested): the levels drawn around it ([outer], outside the fold animation) and
 * inside it ([inner]), split at the callout that folds it.
 */
internal data class BlockFrames(val outer: List<FrameLevel>, val inner: List<FrameLevel>) {
    val isEmpty: Boolean get() = outer.isEmpty() && inner.isEmpty()

    /** The space above the block's own content in its slice (for the block handle). */
    val topInset: Dp get() = (outer + inner).fold(0.dp) { total, level -> total + level.top + level.animatedTop }

    companion object {
        val None = BlockFrames(emptyList(), emptyList())

        /** A quote: a 3 dp bar and a 12 dp gap (as before nesting). */
        val QuoteBarWidth = 3.dp
        val QuoteGap = 12.dp

        /** A callout: 12 dp sides; header 8 dp above (5 + the block's 3), body 4 dp below it, 8 dp at the bottom. */
        private val CalloutSide = 12.dp

        /** The outermost callout's corners (M3 Expressive "large increased"), then concentric: 8 dp, 4 dp. */
        private val CornerRadii = listOf(20.dp, 8.dp, 4.dp)

        /**
         * The frames of block [index] in [containers] (its containers, outermost first). [isFoldable] and
         * [isCollapsed] give the viewer's fold state.
         */
        fun of(
            containers: List<Container>,
            index: Int,
            isFoldable: (Container) -> Boolean,
            isCollapsed: (Container) -> Boolean,
        ): BlockFrames {
            if (containers.isEmpty()) return None
            var calloutsAbove = 0
            val levels = containers.map { container ->
                val isHeader = container.start == index
                val isFirst = container.start == index
                val isLast = container.end == index + 1
                val level = if (container.isCallout) {
                    FrameLevel(
                        container = container,
                        start = CalloutSide,
                        end = CalloutSide,
                        top = if (isHeader) 5.dp else 0.dp,
                        bottom = if (isLast) 5.dp else 0.dp,
                        animatedTop = if (container.start == index - 1) 1.dp else 0.dp,
                        animatedBottom = if (isLast && !isHeader) 3.dp else 0.dp,
                        isFirst = isFirst,
                        isLast = isLast,
                        cornerRadius = CornerRadii[calloutsAbove.coerceAtMost(CornerRadii.lastIndex)],
                    )
                } else {
                    FrameLevel(container, QuoteBarWidth + QuoteGap, 0.dp, 0.dp, 0.dp, 0.dp, 0.dp, isFirst, isLast, 0.dp)
                }
                if (container.isCallout) calloutsAbove++
                level
            }
            // The fold split: the outermost collapsed callout this block is in the body of, else the innermost foldable one.
            val inBody = containers.withIndex().filter { (_, container) -> container.isCallout && container.start != index && isFoldable(container) }
            val split = inBody.firstOrNull { (_, container) -> isCollapsed(container) }?.index ?: inBody.lastOrNull()?.index ?: return BlockFrames(levels, emptyList())
            val splitLevel = levels[split]
            val outer = levels.subList(0, split) + splitLevel.copy(animatedTop = 0.dp, animatedBottom = 0.dp)
            // The split level's folding insets go inside, as a level that draws nothing.
            val spacer = splitLevel.copy(
                start = 0.dp, end = 0.dp, top = splitLevel.animatedTop, bottom = splitLevel.animatedBottom,
                animatedTop = 0.dp, animatedBottom = 0.dp, cornerRadius = SPACER_RADIUS,
            )
            return BlockFrames(outer, listOf(spacer) + levels.subList(split + 1, levels.size))
        }
    }
}

/** The corner radius that marks a spacer level: it only adds insets (a callout's folding insets) and draws nothing. */
private val SPACER_RADIUS = (-1).dp

internal val FrameLevel.isSpacer: Boolean get() = cornerRadius < 0.dp

private fun List<FrameLevel>.totalPadding(): PaddingValues = PaddingValues(
    start = fold(0.dp) { total, level -> total + level.start },
    end = fold(0.dp) { total, level -> total + level.end },
    top = fold(0.dp) { total, level -> total + level.top + level.animatedTop },
    bottom = fold(0.dp) { total, level -> total + level.bottom + level.animatedBottom },
)

/** Draws [levels] nested: each one's background or bar inside the insets of the ones around it. */
private fun DrawScope.drawFrames(levels: List<FrameLevel>, quoteBarColor: Color, containerColor: (FrameLevel) -> Color) {
    var left = 0f
    var top = 0f
    var right = size.width
    var bottom = size.height
    for (level in levels) {
        if (!level.isSpacer && right > left && bottom > top) {
            if (level.isCallout) {
                val radius = level.cornerRadius.toPx()
                val topCorner = CornerRadius(if (level.isFirst) radius else 0f)
                val bottomCorner = CornerRadius(if (level.isLast) radius else 0f)
                val path = Path().apply {
                    addRoundRect(RoundRect(left, top, right, bottom, topCorner, topCorner, bottomCorner, bottomCorner))
                }
                drawPath(path, containerColor(level))
            } else {
                val barWidth = BlockFrames.QuoteBarWidth.toPx()
                val topCorner = CornerRadius(if (level.isFirst) barWidth / 2 else 0f)
                val bottomCorner = CornerRadius(if (level.isLast) barWidth / 2 else 0f)
                val path = Path().apply {
                    addRoundRect(RoundRect(left, top, left + barWidth, bottom, topCorner, topCorner, bottomCorner, bottomCorner))
                }
                drawPath(path, quoteBarColor)
            }
        }
        left += level.start.toPx()
        right -= level.end.toPx()
        top += (level.top + level.animatedTop).toPx()
        bottom -= (level.bottom + level.animatedBottom).toPx()
    }
}

/** A callout title's text style: Title Medium (16/24, medium), in the type's on-container colour. */
@Composable
internal fun calloutTitleStyle(base: TextStyle, type: CalloutType): TextStyle {
    val colors = CalloutPalette.colors(type, MaterialTheme.colorScheme)
    return base.merge(MaterialTheme.typography.titleMedium.copy(fontFamily = base.fontFamily)).copy(color = colors.onContainer)
}

/** Test tags of a callout header's leading icon (opens the type menu) and its fold chevron. */
internal const val CALLOUT_ICON_TAG = "hiki-callout-icon"
internal const val CALLOUT_CHEVRON_TAG = "hiki-callout-chevron"

/**
 * Block [index]'s quote and callout decorations around [content] (docs/callouts.md; approved mockup
 * Protiki/callouts/callouts.html): bars per quote level, tonal boxes per callout level drawn as slices that join from
 * block to block; a header gets the type icon (opens the type menu) and, if it folds, the chevron at its end. A block
 * in a collapsed callout's body folds away (height on defaultSpatial, fade on defaultEffects). The composition is the
 * same for every block, so typing a `> ` never recreates the field inside.
 */
@Composable
internal fun ContainerFrame(editor: PageEditorState, index: Int, styles: MarkdownStyles, content: @Composable () -> Unit) {
    val containers = editor.containerStructure.getOrNull(index).orEmpty()
    val frames = BlockFrames.of(containers, index, editor::isFoldable, editor::isCollapsed)
    val scheme = MaterialTheme.colorScheme
    val containerColor: (FrameLevel) -> Color = { level -> CalloutPalette.colors(level.container.callout!!.type, scheme).container }
    val quoteBarColor = styles.quoteBarColor
    val motion = MaterialTheme.motionScheme
    val header = containers.lastOrNull()?.takeIf { it.start == index && it.isCallout }
    Box(
        Modifier
            .fillMaxWidth()
            .then(if (frames.outer.isEmpty()) Modifier else Modifier.drawBehind { drawFrames(frames.outer, quoteBarColor, containerColor) })
            .padding(frames.outer.totalPadding()),
    ) {
        AnimatedVisibility(
            visible = !editor.isHidden(index),
            enter = expandVertically(motion.defaultSpatialSpec(), expandFrom = Alignment.Top) + fadeIn(motion.defaultEffectsSpec()),
            exit = shrinkVertically(motion.defaultSpatialSpec(), shrinkTowards = Alignment.Top) + fadeOut(motion.defaultEffectsSpec()),
        ) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .then(if (frames.inner.isEmpty()) Modifier else Modifier.drawBehind { drawFrames(frames.inner, quoteBarColor, containerColor) })
                    .padding(frames.inner.totalPadding()),
            ) {
                Row(Modifier.fillMaxWidth()) {
                    if (header != null) {
                        CalloutIcon(editor, index, header)
                        Spacer(Modifier.width(12.dp))
                    }
                    Box(Modifier.weight(1f)) {
                        if (header != null) TitlePlaceholder(editor, index, header, styles)
                        content()
                    }
                    if (header != null && editor.isFoldable(header)) {
                        Spacer(Modifier.width(12.dp))
                        FoldChevron(editor, index, header)
                    }
                }
            }
        }
    }
}

/**
 * Block [index]'s [content] for the kinds drawn without a [ContainerFrame] (images, tables, databases, embeds, frozen
 * blocks): it folds away under a collapsed heading or callout like a text block does.
 */
@Composable
internal fun FoldAway(editor: PageEditorState, index: Int, content: @Composable () -> Unit) {
    val motion = MaterialTheme.motionScheme
    AnimatedVisibility(
        visible = !editor.isHidden(index),
        enter = expandVertically(motion.defaultSpatialSpec(), expandFrom = Alignment.Top) + fadeIn(motion.defaultEffectsSpec()),
        exit = shrinkVertically(motion.defaultSpatialSpec(), shrinkTowards = Alignment.Top) + fadeOut(motion.defaultEffectsSpec()),
    ) {
        content()
    }
}

/** The type's name where the title is empty: dimmed while it is edited (mockup). */
@Composable
private fun TitlePlaceholder(editor: PageEditorState, index: Int, header: Container, styles: MarkdownStyles) {
    val callout = header.callout ?: return
    val block = editor.blocks.getOrNull(index) ?: return
    val text = if (block.id == editor.activeBlockId) editor.blockField.text.toString() else block.text
    val current = BlockSyntax.of(text).callout ?: return
    if (current.title(text).isNotBlank()) return
    val style = calloutTitleStyle(styles.textStyleFor(io.hiki.core.markdown.BlockKind.Paragraph), callout.type)
    val dimmed = block.id == editor.activeBlockId
    Text(current.label, style = style.copy(color = style.color.copy(alpha = if (dimmed) 0.55f else 1f)), modifier = Modifier.padding(vertical = 3.dp))
}

/** A 20 dp glyph in the 24 dp title line, with a 32 dp round state layer around it (overlapping the padding). */
@Composable
private fun HeaderButton(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    tint: Color,
    description: String,
    tag: String,
    open: Boolean,
    onClick: () -> Unit,
    iconModifier: Modifier = Modifier,
) {
    val interactions = remember { MutableInteractionSource() }
    val hovered by interactions.collectIsHoveredAsState()
    val pressed by interactions.collectIsPressedAsState()
    val layerAlpha = when {
        pressed || open -> 0.12f
        hovered -> 0.08f
        else -> 0f
    }
    // The block's 3 dp padding above the title line: the glyph sits on the title's line.
    Box(Modifier.padding(top = 3.dp).size(width = 20.dp, height = 24.dp).wrapContentSize(unbounded = true), contentAlignment = Alignment.Center) {
        Box(
            Modifier
                .requiredSize(32.dp)
                .clip(CircleShape)
                .background(tint.copy(alpha = layerAlpha))
                .hoverable(interactions)
                .clickable(interactionSource = interactions, indication = null, onClick = onClick)
                .semantics { contentDescription = description }
                .testTag(tag),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(20.dp).then(iconModifier))
        }
    }
}

/** The chevron at the header's end: folds for this viewer only (not stored); rotation on fastSpatial. */
@Composable
private fun FoldChevron(editor: PageEditorState, index: Int, header: Container) {
    val type = header.callout?.type ?: return
    val colors = CalloutPalette.colors(type, MaterialTheme.colorScheme)
    val collapsed = editor.isCollapsed(header)
    val angle by animateFloatAsState(if (collapsed) 0f else 180f, MaterialTheme.motionScheme.fastSpatialSpec())
    val headerId = editor.blocks.getOrNull(index)?.id ?: return
    HeaderButton(
        icon = CalloutSymbols.ExpandMore,
        tint = colors.onContainer,
        description = if (collapsed) "Expand" else "Collapse",
        tag = CALLOUT_CHEVRON_TAG,
        open = false,
        onClick = { editor.toggleFold(headerId) },
        iconModifier = Modifier.rotate(angle),
    )
}

/**
 * The leading icon: opens the type menu (HikiMenu): the five types, the fold group (WARNING and CAUTION never fold),
 * Remove callout (keeps the text) and Delete callout. A click on the icon while its menu is open closes it.
 */
@Composable
private fun CalloutIcon(editor: PageEditorState, index: Int, header: Container) {
    val callout = header.callout ?: return
    val colors = CalloutPalette.colors(callout.type, MaterialTheme.colorScheme)
    val headerId = editor.blocks.getOrNull(index)?.id ?: return
    var menuOpen by remember { mutableStateOf(false) }
    // The press that dismisses the menu (outside its popup) also reaches the icon: that click must not reopen it.
    var dismissedAt by remember { mutableStateOf<TimeSource.Monotonic.ValueTimeMark?>(null) }
    Box {
        HeaderButton(
            icon = callout.type.icon,
            tint = colors.accent,
            description = "Callout type: ${callout.type.label}",
            tag = CALLOUT_ICON_TAG,
            open = menuOpen,
            onClick = {
                val closedJustNow = dismissedAt?.let { it.elapsedNow().inWholeMilliseconds < MENU_REOPEN_GUARD_MILLIS } == true
                dismissedAt = null
                // Read only, a callout that doesn't fold has nothing to offer.
                val nothingToOffer = editor.readOnly && !editor.isFoldable(header)
                if (!closedJustNow && !nothingToOffer) menuOpen = !menuOpen
            },
        )
        HikiMenu(
            expanded = menuOpen,
            onDismissRequest = {
                menuOpen = false
                dismissedAt = TimeSource.Monotonic.markNow()
            },
            width = 280.dp,
        ) {
            fun close() {
                menuOpen = false
                editor.requestFieldFocus()
            }
            // Read only: no types, no fold marker (it is written for everyone), no remove or delete; only this
            // viewer's own folding, as the chevron does.
            if (editor.readOnly) {
                group {
                    val collapsed = editor.isCollapsed(header)
                    item(
                        text = if (collapsed) "Expand" else "Collapse",
                        leadingIcon = { Icon(if (collapsed) CalloutSymbols.UnfoldMore else CalloutSymbols.UnfoldLess, contentDescription = null) },
                        onClick = {
                            close()
                            editor.toggleFold(headerId)
                        },
                        modifier = Modifier.testTag("callout-menu-read-only-fold"),
                    )
                }
                return@HikiMenu
            }
            group {
                for (type in CalloutType.entries) {
                    item(
                        text = type.label,
                        leadingIcon = { Icon(type.icon, contentDescription = null) },
                        trailingText = "[!${type.markerName}]",
                        selected = type == callout.type,
                        onClick = {
                            close()
                            editor.setCalloutType(headerId, type)
                        },
                    )
                }
            }
            group {
                if (callout.type.foldable) {
                    val folds = listOf(
                        Triple(CalloutFold.None, "Not foldable", CalloutSymbols.CheckIndeterminateSmall),
                        Triple(CalloutFold.Expanded, "Foldable, open", CalloutSymbols.UnfoldMore),
                        Triple(CalloutFold.Collapsed, "Foldable, collapsed", CalloutSymbols.UnfoldLess),
                    )
                    for ((fold, label, icon) in folds) {
                        item(
                            text = label,
                            leadingIcon = { Icon(icon, contentDescription = null) },
                            trailingText = when (fold) {
                                CalloutFold.None -> null
                                CalloutFold.Expanded -> "+"
                                CalloutFold.Collapsed -> "−"
                            },
                            selected = fold == callout.fold,
                            onClick = {
                                close()
                                editor.setCalloutFold(headerId, fold)
                            },
                        )
                    }
                } else {
                    item(
                        text = "${callout.type.label}s never fold",
                        leadingIcon = { Icon(CalloutSymbols.Lock, contentDescription = null) },
                        enabled = false,
                        onClick = {},
                    )
                }
            }
            group {
                item(
                    text = "Remove callout",
                    leadingIcon = { Icon(CalloutSymbols.Close, contentDescription = null) },
                    trailingText = "keeps text",
                    onClick = {
                        close()
                        editor.removeCallout(headerId)
                    },
                )
                item(
                    text = "Delete callout",
                    leadingIcon = { Icon(EditorSymbols.Delete, contentDescription = null) },
                    danger = true,
                    onClick = {
                        close()
                        editor.deleteCallout(headerId)
                    },
                )
            }
        }
    }
}

/** A click on the icon within this long after the menu was dismissed is the dismissing click itself. */
private const val MENU_REOPEN_GUARD_MILLIS = 400L
