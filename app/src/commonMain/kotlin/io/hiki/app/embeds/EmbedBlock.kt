package io.hiki.app.embeds

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.EmbeddedBlocks
import io.hiki.app.icons.EmbedSymbols
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.app.ui.menu.HikiMenuPlacement
import io.hiki.app.ui.menu.contextMenuIcon
import io.hiki.core.embeds.EmbedConfig
import io.hiki.core.embeds.EmbedConfigCodec
import io.hiki.core.embeds.EmbedResolution
import io.hiki.core.embeds.EmbedResolver
import io.hiki.core.embeds.EmbedSource
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId

const val EMBED_CARD_TAG = "embed-card"
const val EMBED_PLACEHOLDER_TAG = "embed-placeholder"
const val EMBED_CARD_HEADER_TAG = "embed-card-header"
const val EMBED_CARD_BODY_TAG = "embed-card-body"
const val EMBED_CARD_ACTIONS_TAG = "embed-card-actions"

/** The card's two segments (embeds review round 1): the header, 2 dp apart from the content below it. */
internal object EmbedCardMetrics {
    val OuterCorner = 16.dp
    val InnerCorner = 4.dp
    val SegmentGap = 2.dp
    val HeaderRowHeight = 32.dp
    val HeaderVerticalPadding = 4.dp
    val HeaderShape = RoundedCornerShape(topStart = OuterCorner, topEnd = OuterCorner, bottomStart = InnerCorner, bottomEnd = InnerCorner)
    val BodyShape = RoundedCornerShape(topStart = InnerCorner, topEnd = InnerCorner, bottomStart = OuterCorner, bottomEnd = OuterCorner)
}

/** Where the block handle sits beside an embed card: centred on its header's 32 dp row (4 dp + 4 dp above it). */
internal val EmbedHandleTop = 4.dp + EmbedCardMetrics.HeaderVerticalPadding + (EmbedCardMetrics.HeaderRowHeight - 24.dp) / 2

/** What the card's actions do (docs/embeds.md §3.2); null: not offered (no Edit on the page, a nested embed). */
class EmbedActions(
    val openSource: (PageId, BlockId?) -> Unit,
    val editRange: (() -> Unit)? = null,
    val convertToCopy: ((List<Block>) -> Unit)? = null,
    val remove: (() -> Unit)? = null,
    val copyLink: ((PageId, BlockId?) -> Unit)? = null,
)

/**
 * An embed block on a page (docs/embeds.md §3.1, decided: **B · Card**): a tonal card one surface level above the pane
 * (light `surfaceContainer` on the white pane, dark `surfaceContainerHigh` on the `surfaceContainerLow` pane), 16 dp
 * corners, 6/16/10 dp padding, the label row "From *Release notes*" as its header with the actions on hover, and the
 * source's blocks (or a state, §3.3) inside. [stack]: the embeds around this one (cycles, the depth cap).
 */
@Composable
fun EmbedBlock(
    blockText: String,
    embeds: PageEmbeds,
    actions: EmbedActions,
    modifier: Modifier = Modifier,
    stack: List<EmbedSource> = emptyList(),
    /** Touch: the actions show at all times (there is no hover). */
    touch: Boolean = false,
    /** The embed block on the host page (null: a nested embed, never edited in place). */
    hostBlockId: BlockId? = null,
    /** The host page's Undo/Redo keys, for the blocks edited in place (they go to the source's history). */
    historyKey: ((androidx.compose.ui.input.key.KeyEvent) -> Boolean?)? = null,
    /**
     * The host page's comments: the source's threads on the embedded blocks show in its comment layer and panel, and
     * comments written here go to the source page (docs/embeds.md §6.1). Null: no comments (a nested embed).
     */
    comments: io.hiki.app.comments.PageComments? = null,
) {
    val config = remember(blockText) { EmbedConfigCodec.parse(blockText) } ?: return
    androidx.compose.runtime.LaunchedEffect(embeds, config.source.pageId) { embeds.load(config.source.pageId) }
    val resolution = embeds.resolve(config, stack)
    val colors = MaterialTheme.colorScheme
    val dark = colors.surface.luminance() < 0.5f
    val nestingLevel = stack.size
    // One step up per nesting level: the card on the pane, a card inside it one level higher.
    val container = when {
        nestingLevel >= 1 -> colors.surfaceContainerHighest
        dark -> colors.surfaceContainerHigh
        else -> colors.surfaceContainer
    }
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    val blocks = (resolution as? EmbedResolution.Blocks)?.blocks.orEmpty()
    val sourceTitle = embeds.pageTitle(config.source.pageId)?.ifBlank { "Untitled" }
    // "Editing *Release notes*" while the caret is in this embed (§5 A).
    val editingHere = hostBlockId != null && embeds.editingIn?.hostBlockId == hostBlockId
    // A viewer who can't see the source learns nothing of it: no title, no count, no link (§3.3).
    val showsSource = resolution != null && resolution !is EmbedResolution.NoAccess && sourceTitle != null
    // The header is a segment of its own above the content (embeds review round 1), as the app's segmented containers
    // (a database's header row): one container step higher, 16 dp outer and 4 dp inner corners, 2 dp apart.
    val headerContainer = when {
        nestingLevel >= 1 -> colors.surfaceContainerHighest
        dark -> colors.surfaceContainerHighest
        else -> colors.surfaceContainerHigh
    }
    Column(
        modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .hoverable(hover)
            .testTag(EMBED_CARD_TAG),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .clip(EmbedCardMetrics.HeaderShape)
                .background(headerContainer)
                .padding(start = 16.dp, end = 4.dp, top = EmbedCardMetrics.HeaderVerticalPadding, bottom = EmbedCardMetrics.HeaderVerticalPadding)
                .height(EmbedCardMetrics.HeaderRowHeight)
                .testTag(EMBED_CARD_HEADER_TAG),
        ) {
            Icon(EmbedSymbols.Stacks, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            val label = if (showsSource) {
                buildAnnotatedString {
                    append(if (editingHere && embeds.isEditable(config.source.pageId)) "Editing " else "From ")
                    withStyle(SpanStyle(color = colors.primary)) { append(sourceTitle) }
                }
            } else {
                buildAnnotatedString { append("Embedded content") }
            }
            // The label takes the room left of the actions, so they sit at the header's end whatever its length.
            Box(Modifier.weight(1f)) {
                Text(
                    label,
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = if (showsSource) Modifier.clickable { actions.openSource(config.source.pageId, blocks.firstOrNull()?.id) } else Modifier,
                )
            }
            if (showsSource || actions.remove != null) {
                Row(Modifier.alpha(if (hovered || touch) 1f else 0f).testTag(EMBED_CARD_ACTIONS_TAG), horizontalArrangement = Arrangement.spacedBy(0.dp)) {
                    if (showsSource) {
                        CardAction(EmbedSymbols.OpenInNew, "Open source", "embed-open-source") { actions.openSource(config.source.pageId, blocks.firstOrNull()?.id) }
                        actions.editRange?.let { CardAction(EmbedSymbols.SelectAll, "Edit range", "embed-edit-range", it) }
                    }
                    UnembedMenu(actions, blocks, showsSource, config)
                }
            }
        }
        Spacer(Modifier.height(EmbedCardMetrics.SegmentGap))
        Column(
            Modifier
                .fillMaxWidth()
                .clip(EmbedCardMetrics.BodyShape)
                .background(container)
                .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 10.dp)
                .testTag(EMBED_CARD_BODY_TAG),
        ) {
        when (resolution) {
            null -> Skeleton()
            is EmbedResolution.Blocks -> {
                val sourceState = embeds.source(resolution.pageId)
                val source = sourceState?.editor
                io.hiki.app.files.LocalFiles.current?.let { files -> io.hiki.app.editor.ShowsFileChips(files, resolution.pageId) { resolution.blocks.map { it.text } } }
                // The source's comments on these blocks (§6.1): threads of the source page, the viewer's access on it.
                val topLevel = source != null && hostBlockId != null && stack.isEmpty()
                val sourceComments = if (topLevel && comments != null) rememberEmbeddedComments(comments, resolution.pageId) { sourceTitle ?: "Untitled" } else null
                // Edit in place (§5 A): a top-level embed whose source (and host page) the user may edit.
                val editable = topLevel && historyKey != null && embeds.isEditable(resolution.pageId)
                // Who may only comment on the source puts the caret in its blocks too (read only) to select text.
                val caretOnly = !editable && topLevel && historyKey != null && sourceComments?.canComment == true
                if (topLevel && source != null) {
                    androidx.compose.runtime.SideEffect { source.readOnly = !editable }
                }
                val editView = if ((editable || caretOnly) && source != null && hostBlockId != null) remember(source, hostBlockId) { EmbedEditView(hostBlockId, source) } else null
                editView?.range = config.source.range
                val geometry = remember(source) { io.hiki.app.editor.EditorGeometry() }
                if (sourceComments != null && source != null && hostBlockId != null) {
                    val commentsView = remember(source, hostBlockId, sourceComments) { io.hiki.app.comments.EmbedCommentsView(hostBlockId, source, geometry, sourceComments) }
                    val shownIds = resolution.blocks.mapTo(HashSet()) { it.id }
                    androidx.compose.runtime.SideEffect { if (commentsView.blockIds != shownIds) commentsView.blockIds = shownIds }
                    androidx.compose.runtime.DisposableEffect(commentsView, comments) {
                        comments?.embedViews?.add(commentsView)
                        onDispose { comments?.embedViews?.remove(commentsView) }
                    }
                }
                if (source != null) {
                    // Read only: a click inside doesn't place a caret on the source.
                    // Find (docs/ui-find-replace.md §3.2): a top-level embed's blocks show the host page's matches.
                    val hostFind = io.hiki.app.editor.LocalHostFindBar.current
                    val findSource = if (topLevel && hostFind != null && hostBlockId != null) {
                        remember(hostFind, hostBlockId, resolution.pageId) {
                            io.hiki.app.editor.FindHighlightSource(hostFind) { sourceBlockId -> io.hiki.core.find.FindUnitKey.Embedded(hostBlockId, resolution.pageId, sourceBlockId) }
                        }
                    } else {
                        // Nested embeds aren't searched (v1): no highlights inside them.
                        remember { io.hiki.app.editor.FindHighlightSource(null) { sourceBlockId -> io.hiki.core.find.FindUnitKey.Block(sourceBlockId) } }
                    }
                    Box {
                        androidx.compose.runtime.CompositionLocalProvider(io.hiki.app.editor.LocalFindHighlightSource provides findSource) {
                        EmbeddedBlocks(
                            source = source,
                            blocks = resolution.blocks,
                            pageTitle = embeds.pageTitle,
                            carets = sourceState.carets,
                            editing = if (editView != null && historyKey != null) io.hiki.app.editor.EmbeddedEditing(editView, embeds, historyKey) else null,
                            geometry = geometry,
                            nested = { inner ->
                                EmbedBlock(
                                    blockText = inner.text,
                                    embeds = embeds,
                                    actions = EmbedActions(openSource = actions.openSource),
                                    stack = EmbedResolver.nested(stack, config.source),
                                    touch = touch,
                                )
                            },
                            other = { block, kind ->
                                StateLine(null, "$kind · open $sourceTitle to see it", null) {
                                    TextButton(onClick = { actions.openSource(resolution.pageId, block.id) }) { Text("Open") }
                                }
                            },
                        )
                        }
                        if (editView == null) Box(Modifier.matchParentSize().pointerInput(Unit) { awaitEachGesture { awaitFirstDown().consume() } })
                    }
                }
                if (resolution.hiddenCount > 0) {
                    StateLine(null, "Open $sourceTitle to see ${resolution.hiddenCount} more blocks", null) {
                        TextButton(onClick = { actions.openSource(resolution.pageId, null) }) { Text("Open") }
                    }
                }
            }
            EmbedResolution.NoAccess -> StateLine(EmbedSymbols.Lock, "You can't see this content", "It's embedded from a page that isn't shared with you.")
            EmbedResolution.SourceInTrash -> StateLine(EmbedSymbols.Delete, "The source page is in the trash", null)
            EmbedResolution.SourceDeleted -> StateLine(EmbedSymbols.Delete, "The embedded content was deleted", null)
            EmbedResolution.OtherWorkspace -> StateLine(EmbedSymbols.DriveFileMove, "Moved to another workspace", null)
            EmbedResolution.Empty -> StateLine(null, "The embedded blocks were deleted", null) {
                actions.editRange?.let { TextButton(onClick = it) { Text("Edit range") } }
            }
            EmbedResolution.Cycle -> StateLine(EmbedSymbols.Stacks, "This embed shows itself", null)
            is EmbedResolution.TooDeep -> StateLine(null, "Open $sourceTitle to see more", null) {
                TextButton(onClick = { actions.openSource(resolution.pageId, null) }) { Text("Open") }
            }
        }
        }
    }
}

/** [host]'s comments of the embedded source [sourcePageId], held while this embed shows it (docs/embeds.md §6.1). */
@Composable
private fun rememberEmbeddedComments(host: io.hiki.app.comments.PageComments, sourcePageId: PageId, title: () -> String): io.hiki.app.comments.PageComments {
    val currentTitle = androidx.compose.runtime.rememberUpdatedState(title)
    val sourceComments = remember(host, sourcePageId) { host.acquireEmbedded(sourcePageId) { currentTitle.value() } }
    androidx.compose.runtime.DisposableEffect(host, sourcePageId) { onDispose { host.releaseEmbedded(sourcePageId) } }
    return sourceComments
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CardAction(icon: ImageVector, label: String, tag: String, onClick: () -> Unit) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text(label) } },
        state = rememberTooltipState(),
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(32.dp)
                .clip(CircleShape)
                .clickable(onClick = onClick)
                .semantics { contentDescription = label }
                .testTag(tag),
        ) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
        }
    }
}

/** Unembed ▸ Convert to copy · Remove embed (danger), and Copy link to source blocks (§3.2). */
@Composable
private fun UnembedMenu(actions: EmbedActions, blocks: List<Block>, showsSource: Boolean, config: EmbedConfig) {
    val convert = actions.convertToCopy?.takeIf { showsSource && blocks.isNotEmpty() }
    val remove = actions.remove
    val copyLink = actions.copyLink?.takeIf { showsSource }
    if (convert == null && remove == null && copyLink == null) return
    var open by remember { mutableStateOf(false) }
    Box {
        CardAction(EmbedSymbols.MoreHoriz, "Unembed and more", "embed-more") { open = true }
        HikiMenu(expanded = open, onDismissRequest = { open = false }, placement = HikiMenuPlacement.BelowEndWithGap) {
            group {
                if (convert != null) item("Convert to copy", onClick = { open = false; convert(blocks) }, leadingIcon = contextMenuIcon(EmbedSymbols.ContentCopy))
                if (copyLink != null) item("Copy link to source blocks", onClick = { open = false; copyLink(config.source.pageId, blocks.firstOrNull()?.id) }, leadingIcon = contextMenuIcon(EmbedSymbols.Link))
            }
            if (remove != null) group { item("Remove embed", onClick = { open = false; remove() }, leadingIcon = contextMenuIcon(EmbedSymbols.Delete), danger = true) }
        }
    }
}

/** A state of the embed (§3.3): an icon, a line, an optional secondary line and actions, inside the card. */
@Composable
private fun StateLine(icon: ImageVector?, text: String, secondary: String?, actions: @Composable () -> Unit = {}) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp).testTag(EMBED_PLACEHOLDER_TAG)) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(12.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface)
            if (secondary != null) Text(secondary, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.primary) { actions() }
    }
}

/** Loading (the source not on the device yet): three skeleton lines. */
@Composable
private fun Skeleton() {
    val tone = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.08f)
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        for (fraction in listOf(0.9f, 0.75f, 0.5f)) {
            Box(Modifier.fillMaxWidth(fraction).height(14.dp).clip(RoundedCornerShape(7.dp)).background(tone))
        }
    }
}
