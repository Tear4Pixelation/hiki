package io.hiki.app.embeds

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import io.hiki.app.platform.primaryInputKind
import io.hiki.app.sidebar.InputKind
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.hiki.app.editor.EmbedRequest
import io.hiki.app.editor.LinkablePage
import io.hiki.app.editor.PageEditor
import io.hiki.app.editor.PageEditorState
import io.hiki.app.editor.select.BlockSelectState
import io.hiki.app.editor.select.BlockSelectToolbar
import io.hiki.app.editor.select.PagePickerLine
import io.hiki.app.editor.select.PagePickerMenu
import io.hiki.app.editor.select.SelectAction
import io.hiki.app.editor.select.SelectPurpose
import io.hiki.app.editor.select.blocksText
import io.hiki.app.icons.EmbedSymbols
import io.hiki.core.embeds.BlockRange
import io.hiki.core.embeds.EmbedConfig
import io.hiki.core.embeds.EmbedConfigCodec
import io.hiki.core.embeds.EmbedResolver
import io.hiki.core.embeds.EmbedSource
import io.hiki.core.model.PageId

/**
 * The range picker of a canvas source (docs/canvas.md §5, C3): the canvas itself, where one card is picked (ranges
 * across cards are not offered, decided 5). Provided by the shell (the canvas lives in its own package); null: canvas
 * sources are picked in the column like any page.
 */
interface CanvasSourcePicker {
    fun isCanvas(pageId: PageId): Boolean

    /** Shows [source] (a canvas page's editor) as a plane; [onPick] gets the picked card's blocks; [embedsHost]: the
     *  page the embed goes into (a card of that same canvas is refused: it would show itself). */
    @Composable
    fun Picker(source: PageEditorState, embedsHost: PageId, onPick: (List<io.hiki.core.model.BlockId>) -> Unit, onCancel: () -> Unit)
}

val LocalCanvasSourcePicker = androidx.compose.runtime.staticCompositionLocalOf<CanvasSourcePicker?> { null }

const val EMBED_RANGE_PICKER_TAG = "embed-range-picker"
const val EMBED_CONFIRM_TAG = "embed-confirm"
const val EMBED_WHOLE_PAGE_TAG = "embed-whole-page"

/**
 * `/embed` and Edit range (docs/embeds.md §1.1; embeds review round 1): the page search as a menu at the caret
 * ([PagePickerMenu], skipped when editing a range), then the range picker **dialog**: the source page's blocks (no
 * title) read only in select mode with the Range purpose, "Embed from *Title*" with a back arrow and the Whole page
 * switch on top, the floating toolbar "Blocks 3–6 · 4 blocks · ✕ · Embed" at the bottom with the keyboard hint above
 * it; Enter embeds as the Embed button does. [onEmbed] gets the chosen embed's text.
 *
 * Compose it in the Box the menu is anchored to: [caretLine] gives the caret's line in that Box's coordinates (read
 * once when the search opens); null: the menu opens at the Box's top-left.
 */
@Composable
fun EmbedPickers(
    request: EmbedRequest,
    host: PageEditorState,
    embeds: PageEmbeds,
    pages: List<LinkablePage>,
    onEmbed: (String) -> Unit,
    onDismiss: () -> Unit,
    /**
     * `/embed` inside an embed (docs/embeds.md §5 A): the page and embed block that show [host]'s blocks. A range of that
     * page holding that block would show itself (§6.6) and is refused like a range holding its own block.
     */
    outerEmbed: Pair<PageId, io.hiki.core.model.BlockId>? = null,
    /** Recently opened pages, most recent first: the search lists them while nothing is typed. */
    recentPageIds: List<PageId> = emptyList(),
    caretLine: (() -> PagePickerLine?)? = null,
) {
    var sourcePageId by remember(request) { mutableStateOf(request.editing?.pageId) }
    val chosen = sourcePageId
    if (chosen == null) {
        val line = remember(request) { caretLine?.invoke() } ?: PagePickerLine(0, 0, 0)
        PagePickerMenu(
            title = "Embed blocks from",
            pages = pages,
            recentPageIds = recentPageIds,
            currentPageId = host.pageId,
            caretLine = line,
            onPick = { page -> sourcePageId = page.id },
            onDismiss = onDismiss,
        )
        return
    }
    RangePickerDialog(
        sourcePageId = chosen,
        request = request,
        host = host,
        embeds = embeds,
        onBack = if (request.editing == null) ({ sourcePageId = null }) else null,
        onEmbed = onEmbed,
        onDismiss = onDismiss,
        outerEmbed = outerEmbed,
    )
}

@Composable
private fun RangePickerDialog(
    sourcePageId: PageId,
    request: EmbedRequest,
    host: PageEditorState,
    embeds: PageEmbeds,
    onBack: (() -> Unit)?,
    onEmbed: (String) -> Unit,
    onDismiss: () -> Unit,
    outerEmbed: Pair<PageId, io.hiki.core.model.BlockId>?,
) {
    var source by remember(sourcePageId) { mutableStateOf<PageEditorState?>(null) }
    var missing by remember(sourcePageId) { mutableStateOf(false) }
    LaunchedEffect(sourcePageId) {
        val opened = embeds.openPicker(sourcePageId)
        if (opened == null) missing = true
        source = opened
    }
    DisposableEffect(sourcePageId) { onDispose { source?.let(embeds::close) } }
    val title = embeds.pageTitle(sourcePageId)?.ifBlank { "Untitled" } ?: "Untitled"
    val canvasPicker = LocalCanvasSourcePicker.current?.takeIf { it.isCanvas(sourcePageId) }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        BoxWithConstraints(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
            val width = maxWidth.coerceAtMost(960.dp)
            Surface(
                shape = RoundedCornerShape(28.dp),
                color = MaterialTheme.colorScheme.surfaceContainerLowest,
                modifier = Modifier.width(width).height(maxHeight * 0.9f).testTag(EMBED_RANGE_PICKER_TAG),
            ) {
                Column(Modifier.fillMaxSize()) {
                    val editor = source
                    if (canvasPicker != null) {
                        // A canvas: its plane, one card picked whole (canvas.md §5).
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 8.dp)) {
                            if (onBack != null) {
                                IconButton(onClick = onBack) { Icon(EmbedSymbols.ArrowBack, contentDescription = "Back to search") }
                            } else {
                                Spacer(Modifier.width(16.dp))
                            }
                            Text("Embed a card from $title", style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        }
                        Box(Modifier.weight(1f).fillMaxWidth()) {
                            when {
                                missing -> Text("You can't see this page.", style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.align(Alignment.Center))
                                editor != null -> canvasPicker.Picker(editor, host.pageId, onPick = { blockIds ->
                                    editor.embedTextOf(blockIds)?.let(onEmbed)
                                }, onCancel = onDismiss)
                            }
                        }
                        return@Column
                    }
                    val state = remember(editor) {
                        editor?.newBlockSelectState(SelectPurpose.Range(allowWholePage = true))?.also { picker ->
                            // Edit range re-opens with the current range checked.
                            val current = request.editing
                            if (current != null) {
                                if (current.range.isWholePage) {
                                    picker.wholePage = true
                                } else {
                                    picker.selectOnly(EmbedResolver.blocksIn(current.range, editor.blocks).map { it.id })
                                }
                            }
                            editor.startBlockSelect(picker)
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 8.dp)) {
                        if (onBack != null) {
                            IconButton(onClick = onBack) { Icon(EmbedSymbols.ArrowBack, contentDescription = "Back to search") }
                        } else {
                            Spacer(Modifier.width(16.dp))
                        }
                        Text(
                            "Embed from $title",
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (state != null) {
                            Text("Whole page", style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(end = 12.dp))
                            Switch(checked = state.wholePage, onCheckedChange = { state.wholePage = it }, modifier = Modifier.testTag(EMBED_WHOLE_PAGE_TAG))
                            Spacer(Modifier.width(16.dp))
                        }
                    }
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        when {
                            missing -> Text(
                                "You can't see this page.",
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.align(Alignment.Center),
                            )
                            editor != null && state != null -> {
                                // Esc in the picker (select mode's own key) cancels it.
                                LaunchedEffect(editor) { snapshotFlow { editor.blockSelect }.collect { if (it == null) onDismiss() } }
                                PageEditor(
                                    editor = editor,
                                    pageTitle = embeds.pageTitle,
                                    onOpenPage = {},
                                    onHistoryShortcut = { false },
                                    contentPadding = PaddingValues(start = 88.dp, end = 32.dp, top = 8.dp, bottom = 120.dp),
                                    linkablePages = emptyList(),
                                    storedTitle = title,
                                    endSpacing = 80.dp,
                                    header = {},
                                    showTitle = false,
                                    selectToolbar = { picker ->
                                        RangePickerToolbar(picker, editor, request, host, sourcePageId, onEmbed, onDismiss, Modifier.align(Alignment.BottomCenter), outerEmbed)
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/** The keyboard hint above the range picker's toolbar (embeds review round 1); not shown on touch. */
const val EMBED_RANGE_HINT_TAG = "embed-range-hint"
const val EMBED_RANGE_HINT = "↑↓ to move · Space to select · Enter to embed"

/** What the range picker would embed now: why it can't ([reason], null: it can), and the embed's text. */
private class RangeChoice(val reason: String?, val embedText: String)

private fun rangeChoice(
    state: BlockSelectState,
    editor: PageEditorState,
    request: EmbedRequest,
    host: PageEditorState,
    sourcePageId: PageId,
    outerEmbed: Pair<PageId, io.hiki.core.model.BlockId>?,
): RangeChoice {
    val indices = state.rangeIndices
    // The picker refuses a range holding the embed block it fills (§6.6 "This would embed itself").
    val embedsItself = (sourcePageId == host.pageId && request.blockId in state.selected) ||
        // Inside an embed: a range of the page around it that holds that embed (it would show itself again).
        (outerEmbed != null && sourcePageId == outerEmbed.first && (state.wholePage || outerEmbed.second in state.selected))
    val reason = when {
        indices == null && !state.wholePage -> "Pick the blocks to embed"
        embedsItself || (state.wholePage && sourcePageId == host.pageId) -> "This would embed itself"
        else -> null
    }
    val range = if (state.wholePage || indices == null) BlockRange.WHOLE_PAGE else BlockRange.ofSelection(editor.blocks, indices.first, indices.last)
    return RangeChoice(reason, EmbedConfigCodec.render(EmbedConfig(EmbedSource.of(sourcePageId, range))))
}

@Composable
private fun RangePickerToolbar(
    state: BlockSelectState,
    editor: PageEditorState,
    request: EmbedRequest,
    host: PageEditorState,
    sourcePageId: PageId,
    onEmbed: (String) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier,
    outerEmbed: Pair<PageId, io.hiki.core.model.BlockId>? = null,
) {
    val indices = state.rangeIndices
    val count = state.orderedSelection.size
    val label = when {
        state.wholePage -> "Whole page · ${blocksText(editor.blocks.size)}"
        indices == null -> "Pick the first block"
        indices.first == indices.last -> "Block ${indices.first + 1} · 1 block"
        else -> "Blocks ${indices.first + 1}–${indices.last + 1} · ${blocksText(count)}"
    }
    val choice = rangeChoice(state, editor, request, host, sourcePageId, outerEmbed)
    // Enter embeds like the button (select mode's key handler); the range is read when the key comes.
    val currentOnEmbed = rememberUpdatedState(onEmbed)
    DisposableEffect(state, editor, request, host, sourcePageId, outerEmbed) {
        state.onConfirm = {
            val now = rangeChoice(state, editor, request, host, sourcePageId, outerEmbed)
            if (now.reason == null) currentOnEmbed.value(now.embedText)
        }
        onDispose { state.onConfirm = null }
    }
    val embed = SelectAction(
        label = "Embed",
        icon = EmbedSymbols.Stacks,
        disabledReason = choice.reason,
        filled = true,
        testTag = EMBED_CONFIRM_TAG,
        onClick = { onEmbed(choice.embedText) },
    )
    val keyboard = remember { primaryInputKind() != InputKind.Touch }
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        if (keyboard) {
            // M3 supporting text, on the dialog's surface so blocks scrolling under it don't run through it.
            Text(
                EMBED_RANGE_HINT,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .padding(bottom = 8.dp)
                    .background(MaterialTheme.colorScheme.surfaceContainerLowest, RoundedCornerShape(8.dp))
                    .padding(horizontal = 8.dp, vertical = 2.dp)
                    .testTag(EMBED_RANGE_HINT_TAG),
            )
        }
        BlockSelectToolbar(
            count = count,
            actions = emptyList(),
            trailing = listOf(embed),
            onClose = onDismiss,
            label = label,
        )
    }
}

