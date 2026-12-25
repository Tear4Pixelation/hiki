package io.hiki.app.files

import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.IconToggleButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.hiki.app.export.LocalFileSaver
import io.hiki.app.icons.FileSymbols
import io.hiki.app.platform.writeClipboardText
import io.hiki.app.sharing.ShareIconButton
import io.hiki.app.sharing.ShareTooltip
import io.hiki.app.ui.ClaimEditorKeys
import io.hiki.core.files.FilePreview
import io.hiki.core.files.FileRules
import io.hiki.core.files.FileType
import io.hiki.core.markdown.CodeToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the viewer has of the file's text so far. */
private sealed interface ViewerText {
    data object Loading : ViewerText
    data object Missing : ViewerText
    data class Shown(val source: String, val lines: FileText) : ViewerText
}

/**
 * A text file as a whole (docs/ui-files.md "Preview"): line numbers, "Wrap lines", copy, download; full-screen on
 * phones. Only the visible rows are laid out, and the colours come when they are ready, so 2 MB open at once.
 */
@Composable
internal fun FileViewer(controller: FilesController, viewer: FileDialog.Viewer) {
    val close = { controller.dialog = null }
    val windowWidth = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() }
    val fullScreen = windowWidth > 0.dp && windowWidth < 600.dp
    val listState = rememberLazyListState()
    val focusRequester = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    ClaimEditorKeys()
    Dialog(onDismissRequest = close, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        // The keyboard scrolls the text and closes the preview from the start, without a click into it.
        LaunchedEffect(Unit) { focusRequester.requestFocus() }
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            shape = if (fullScreen) RoundedCornerShape(0.dp) else MaterialTheme.shapes.extraLarge,
            modifier = (if (fullScreen) Modifier.fillMaxSize() else Modifier.padding(24.dp).widthIn(max = 920.dp).fillMaxWidth().heightIn(max = 680.dp).fillMaxHeight())
                .onKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                    if (event.key == Key.Escape) {
                        close()
                        return@onKeyEvent true
                    }
                    val row = listState.scrollTarget(event.key) ?: return@onKeyEvent false
                    scope.launch { listState.scrollToItem(row) }
                    true
                }
                .focusRequester(focusRequester)
                .focusable()
                .testTag(FileTestTags.VIEWER),
        ) {
            Column(if (fullScreen) Modifier.windowInsetsPadding(WindowInsets.safeDrawing) else Modifier) { ViewerContent(controller, viewer, listState, fullScreen, close) }
        }
    }
}

/** Where ↑ ↓, Page Up/Down, Home and End scroll a list of lines; null for other keys. */
private fun LazyListState.scrollTarget(key: Key): Int? {
    val page = (layoutInfo.visibleItemsInfo.size - 2).coerceAtLeast(1)
    val row = when (key) {
        Key.DirectionDown -> firstVisibleItemIndex + 1
        Key.DirectionUp -> firstVisibleItemIndex - 1
        Key.PageDown -> firstVisibleItemIndex + page
        Key.PageUp -> firstVisibleItemIndex - page
        Key.MoveHome -> 0
        Key.MoveEnd -> layoutInfo.totalItemsCount - 1
        else -> return null
    }
    return row.coerceIn(0, (layoutInfo.totalItemsCount - 1).coerceAtLeast(0))
}

@Composable
private fun ViewerContent(controller: FilesController, viewer: FileDialog.Viewer, listState: LazyListState, fullScreen: Boolean, close: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val clipboard = LocalClipboard.current
    val saver = LocalFileSaver.current
    val scope = rememberCoroutineScope()
    val name = controller.nameOf(viewer.fileId, viewer.name)
    var wrapsLines by remember { mutableStateOf(false) }
    var text by remember(viewer.fileId) { mutableStateOf<ViewerText>(ViewerText.Loading) }
    var tokens by remember(viewer.fileId) { mutableStateOf<List<CodeToken>>(emptyList()) }
    LaunchedEffect(viewer.fileId) {
        val preview = controller.preview(viewer.fileId, viewer.name, viewer.pageId)
        if (preview !is FilePreview.Text) {
            text = ViewerText.Missing
            return@LaunchedEffect
        }
        val lines = withContext(Dispatchers.Default) { FileText.of(preview.text) }
        text = ViewerText.Shown(preview.text, lines)
        val language = preview.language ?: return@LaunchedEffect
        withContext(Dispatchers.Default) { FileText.highlight(lines.text, language) }?.let { tokens = it }
    }
    val shown = text as? ViewerText.Shown

    Row(
        Modifier.fillMaxWidth().padding(start = if (fullScreen) 16.dp else 24.dp, end = if (fullScreen) 4.dp else 12.dp, top = 12.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = 8.dp)) {
            FileNameText(name, MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium), colors.onSurface)
            val lineText = shown?.lines?.lineCount?.let { if (it == 1) "1 line" else "${groupedDigits(it)} lines" }
            Text(
                listOfNotNull(FileType.of(name).label, controller.byteSizeOf(viewer.fileId)?.let(FileRules::sizeText), lineText).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        ShareTooltip("Wrap lines") {
            IconToggleButton(
                checked = wrapsLines,
                onCheckedChange = { wrapsLines = it },
                colors = IconButtonDefaults.iconToggleButtonColors(
                    contentColor = colors.onSurfaceVariant,
                    checkedContainerColor = colors.secondaryContainer,
                    checkedContentColor = colors.onSecondaryContainer,
                ),
                modifier = Modifier.semantics { contentDescription = "Wrap lines" },
            ) { Icon(FileSymbols.WrapText, contentDescription = null) }
        }
        ShareTooltip("Copy all") {
            ShareIconButton(FileSymbols.ContentCopy, "Copy all", {
                val source = shown?.source ?: return@ShareIconButton
                scope.launch {
                    writeClipboardText(clipboard, source)
                    controller.say("Copied")
                }
            }, size = 48.dp)
        }
        if (saver != null) {
            ShareTooltip("Download") {
                ShareIconButton(FileSymbols.Download, "Download", {
                    controller.download(viewer.fileId, name, viewer.pageId) { fileName, bytes -> saver.save(fileName, DOWNLOAD_TYPE, bytes) }
                }, size = 48.dp)
            }
        }
        ShareTooltip("Close") { ShareIconButton(FileSymbols.Close, "Close", close, size = 48.dp) }
    }
    Box(
        Modifier.fillMaxSize().padding(start = 8.dp, end = 8.dp, bottom = 8.dp).clip(RoundedCornerShape(20.dp)).background(colors.surfaceContainerLowest),
        contentAlignment = Alignment.Center,
    ) {
        when (text) {
            ViewerText.Loading -> CircularProgressIndicator()
            ViewerText.Missing -> Text("The preview couldn’t be loaded.", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, textAlign = TextAlign.Center, modifier = Modifier.padding(24.dp))
            is ViewerText.Shown -> shown?.let { FileLines(it.lines, tokens, wrapsLines, listState) }
        }
    }
}

private val GutterPadding = 16.dp
private val GutterMinWidth = 52.dp

/** The rows of [lines] with their numbers; without [wrapsLines] the whole list scrolls sideways, the numbers with it. */
@Composable
private fun FileLines(lines: FileText, tokens: List<CodeToken>, wrapsLines: Boolean, listState: LazyListState) {
    val colors = MaterialTheme.colorScheme
    val style = fileTextStyle()
    val tokenColors = rememberCodeTokenColors()
    val measurer = rememberTextMeasurer()
    val density = LocalDensity.current
    // The code font is monospace: every column is as wide as this one.
    val columnWidth = remember(style, density) { measurer.measure("0".repeat(50), style, softWrap = false).size.width / 50f }
    val gutter = maxOf(GutterMinWidth, with(density) { (columnWidth * (lines.lineCount.toString().length)).toDp() } + GutterPadding + 12.dp)
    val sideways = rememberScrollState()
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val available = maxWidth
        val contentWidth = if (wrapsLines) available else maxOf(available, gutter + with(density) { (columnWidth * (lines.widestRow + 1)).toDp() } + 24.dp)
        LazyColumn(
            state = listState,
            contentPadding = PaddingValues(vertical = 12.dp),
            modifier = Modifier
                .fillMaxHeight()
                .then(if (wrapsLines) Modifier.fillMaxWidth() else Modifier.horizontalScroll(sideways).width(contentWidth))
                .testTag(FileTestTags.VIEWER_LINES),
        ) {
            items(lines.rowCount) { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
                    Text(
                        lines.numberOf(row)?.toString().orEmpty(),
                        style = style,
                        color = colors.outline,
                        textAlign = TextAlign.End,
                        maxLines = 1,
                        softWrap = false,
                        modifier = Modifier.width(gutter).padding(end = GutterPadding).clearAndSetSemantics { },
                    )
                    Text(
                        remember(lines, row, tokens, tokenColors) { lines.row(row, tokens, tokenColors) },
                        style = style,
                        color = colors.onSurface,
                        softWrap = wrapsLines,
                        maxLines = if (wrapsLines) Int.MAX_VALUE else 1,
                        overflow = TextOverflow.Visible,
                        modifier = Modifier.weight(1f).padding(end = 24.dp),
                    )
                }
            }
        }
    }
}

/** `12345` as `12,345`. */
internal fun groupedDigits(number: Int): String = number.toString().reversed().chunked(3).joinToString(",").reversed()
