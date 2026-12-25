package io.hiki.app.files

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.EditorPopover
import io.hiki.app.editor.rememberMarkdownStyles
import io.hiki.app.export.LocalFileSaver
import io.hiki.app.icons.EditorSymbols
import io.hiki.app.icons.FileSymbols
import io.hiki.app.platform.writeClipboardText
import io.hiki.app.sharing.ShareIconButton
import io.hiki.app.sharing.ShareTooltip
import io.hiki.app.theme.role
import io.hiki.core.files.FileEntry
import io.hiki.core.files.FileId
import io.hiki.core.files.FilePreview
import io.hiki.core.files.FileRules
import io.hiki.core.files.FileType
import io.hiki.core.markdown.BlockKind
import io.hiki.core.markdown.CodeToken
import io.hiki.core.markdown.CodeTokenKind
import io.hiki.core.markdown.FileLinkSyntax
import io.hiki.core.publish.DesignTokens
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Test tags of a file's details, preview and dialogs. */
object FileTestTags {
    const val DETAILS = "file-details"
    const val PREVIEW = "file-preview"
    const val VIEWER = "file-viewer"
    const val VIEWER_LINES = "file-viewer-lines"
    const val RENAME_FIELD = "file-rename-field"
    const val TOO_BIG = "file-too-big"
    const val DELETE = "file-delete"
    const val RENAME = "file-rename"
    const val PICKER = "file-picker"
    const val PICKER_FIELD = "file-picker-field"
    const val PAGE = "files-page"
    const val LIST = "files-list"
    const val SEARCH = "files-search"
    const val UPLOAD = "files-upload"
    const val WARNING = "files-warning"
    const val SORT = "files-sort"
    const val SIDEBAR_HEADER = "files-sidebar-header"
    fun row(fileId: String) = "files-row-$fileId"
    fun more(fileId: String) = "files-more-$fileId"
}

/** Below this window width the details are a bottom sheet (as the link popover). */
private val SheetBelowWidth = 600.dp

/**
 * The open file's details, the preview and the dialogs of [controller] (docs/ui-files.md), over the whole app: place it
 * once, over everything, at the window's origin.
 */
@Composable
internal fun FileOverlays(controller: FilesController) {
    Box(Modifier.fillMaxSize()) {
        controller.details?.let { details -> FileDetailsPopover(controller, details) }
        when (val dialog = controller.dialog) {
            null -> Unit
            is FileDialog.Viewer -> FileViewer(controller, dialog)
            is FileDialog.TooBig -> FileTooBigDialog(dialog) { controller.dialog = null }
            is FileDialog.Rename -> RenameFileDialog(controller, dialog)
            is FileDialog.Delete -> DeleteFileDialog(controller, dialog)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun FileDetailsPopover(controller: FilesController, details: FileDetails) {
    LaunchedEffect(details.fileId) {
        controller.reload()
        controller.uploaderIdOf(details.fileId)?.let { controller.loadPerson(it) }
    }
    val close = { if (controller.details === details) controller.details = null }
    val windowWidth = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() }
    if (windowWidth > 0.dp && windowWidth < SheetBelowWidth) {
        ModalBottomSheet(onDismissRequest = close, containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 20.dp).testTag(FileTestTags.DETAILS)) {
                FileDetailsContent(controller, details, close, pageRowHeight = 48.dp)
            }
        }
    } else {
        EditorPopover(details.anchor, 400.dp, FileTestTags.DETAILS, onDismiss = close) {
            Column(
                Modifier.verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp).semantics { contentDescription = "File details" },
            ) { FileDetailsContent(controller, details, close) }
        }
    }
}

@Composable
private fun ColumnScope.FileDetailsContent(controller: FilesController, details: FileDetails, close: () -> Unit, pageRowHeight: Dp = 40.dp) {
    val colors = MaterialTheme.colorScheme
    val fileId = details.fileId
    val name = controller.nameOf(fileId, details.storedName)
    val state = controller.stateOf(fileId)
    val entry = controller.entryOf(fileId)
    val isReady = state == FileState.Ready
    val clipboard = LocalClipboard.current
    val saver = LocalFileSaver.current
    val scope = rememberCoroutineScope()

    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        FileTypeTile(FileType.of(name))
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Medium), color = colors.onSurface)
            Text(
                controller.detailsLine(fileId, name),
                style = MaterialTheme.typography.bodySmall,
                color = if (state.isProblem) colors.error else colors.onSurfaceVariant,
            )
        }
    }
    if (isReady) {
        FileSnippet(controller, fileId, name, details.pageId) {
            close()
            controller.dialog = FileDialog.Viewer(fileId, name, details.pageId)
        }
        if (entry != null) FilePlaces(controller, entry, details.pageId, pageRowHeight, close)
    }
    Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        if (isReady) {
            if (entry?.mayRename == true) {
                ActionIcon(FileSymbols.Edit, "Rename") {
                    close()
                    controller.dialog = FileDialog.Rename(fileId, name)
                }
            }
            ActionIcon(FileSymbols.ContentCopy, "Copy") {
                scope.launch {
                    writeClipboardText(clipboard, FileLinkSyntax.write(fileId, name))
                    close()
                    controller.say(COPIED)
                }
            }
            val openFilesPage = controller.openFilesPage
            if (details.pageId != null && openFilesPage != null && entry != null) {
                ActionIcon(FileSymbols.FolderOpen, "Show in Files") {
                    close()
                    openFilesPage(name)
                }
            }
        }
        val remove = details.onRemove
        if (remove != null) {
            ActionIcon(FileSymbols.Backspace, "Remove from this page") {
                close()
                remove()
                // An upload that can't finish has nothing left to finish for.
                if (state == FileState.NotUploaded || state == FileState.WorkspaceFull) controller.discard(fileId)
            }
        }
        if (details.pageId == null && entry?.mayDelete == true && state != FileState.Deleted) {
            ActionIcon(FileSymbols.Delete, "Delete file") {
                close()
                controller.dialog = FileDialog.Delete(fileId, name)
            }
        }
        Spacer(Modifier.weight(1f))
        when {
            isReady && saver != null -> TonalIconTextButton(FileSymbols.Download, "Download") {
                controller.download(fileId, name, details.pageId) { fileName, bytes -> saver.save(fileName, DOWNLOAD_TYPE, bytes) }
            }
            state == FileState.NotUploaded && controller.isOwnUpload(fileId) || state == FileState.WorkspaceFull ->
                TonalIconTextButton(FileSymbols.Refresh, "Try again") { controller.retry() }
        }
    }
}

/** The snackbar after a file was copied: its chip's Markdown is on the clipboard. */
internal const val COPIED: String = "Copied. Paste it into any page."

/** Downloads never claim a type of their own: the ending says it. */
internal const val DOWNLOAD_TYPE: String = "application/octet-stream"

private val FileState.isProblem: Boolean get() = this == FileState.WorkspaceFull || this == FileState.NotUploaded || this == FileState.Deleted

/** The line under the name: "GPX track · 1.4 MB · Marie, 22 Dec", or what is wrong. */
internal fun FilesController.detailsLine(fileId: FileId, name: String): String = when (stateOf(fileId)) {
    FileState.Ready -> {
        val entry = entryOf(fileId)
        val person = personOf(uploaderIdOf(fileId))
        val day = entry?.uploadedAt?.let(::dayText)
        listOfNotNull(FileType.of(name).label, byteSizeOf(fileId)?.let(FileRules::sizeText), listOfNotNull(person, day).joinToString(", ").ifEmpty { null }).joinToString(" · ")
    }
    FileState.Uploading -> "Uploading…"
    FileState.SomeoneUploading -> "${personOf(uploaderIdOf(fileId))?.takeIf { it != "You" } ?: "Someone"} is uploading this file."
    FileState.Waiting -> "You’re offline. The file uploads when you’re back."
    FileState.WorkspaceFull -> "The workspace is full. The file uploads once there’s room."
    FileState.NotUploaded -> "The upload didn’t finish."
    FileState.Deleted -> "This file was deleted."
}

@Composable
private fun ActionIcon(icon: ImageVector, label: String, onClick: () -> Unit) {
    ShareTooltip(label) { ShareIconButton(icon, label, onClick, size = 48.dp) }
}

/** A filled tonal button with a leading icon ("Download", "Upload"). */
@Composable
internal fun TonalIconTextButton(icon: ImageVector, label: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    FilledTonalButton(onClick, modifier, contentPadding = ButtonDefaults.ButtonWithIconContentPadding) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
        Spacer(Modifier.size(ButtonDefaults.IconSpacing))
        Text(label, maxLines = 1)
    }
}

/** The 40 dp tile with the type's icon. */
@Composable
internal fun FileTypeTile(type: FileType, modifier: Modifier = Modifier, size: Dp = 40.dp) {
    val colors = MaterialTheme.colorScheme
    Box(modifier.size(size).background(colors.secondaryContainer, RoundedCornerShape(8.dp)), contentAlignment = Alignment.Center) {
        Icon(type.icon, contentDescription = null, tint = colors.onSecondaryContainer, modifier = Modifier.size(24.dp))
    }
}

/** The pages the file is on, or since when it is on none and who sees it then. */
@Composable
private fun ColumnScope.FilePlaces(controller: FilesController, entry: FileEntry, currentPage: io.hiki.core.model.PageId?, rowHeight: Dp, close: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val pages = controller.pageTitlesOf(entry)
    if (pages.isNotEmpty()) {
        // The page the person looks at isn't news.
        if (pages.size == 1 && pages[0].first == currentPage && !entry.onOtherPages) return
        Text(
            when {
                entry.onOtherPages -> "On these and other pages"
                pages.size == 1 -> "On 1 page"
                else -> "On ${pages.size} pages"
            },
            style = MaterialTheme.typography.labelMedium,
            color = colors.onSurfaceVariant,
            modifier = Modifier.padding(top = 16.dp, bottom = 4.dp),
        )
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            pages.forEachIndexed { index, (pageId, title) ->
                val openPage = controller.openPage
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(io.hiki.app.types.segmentShape(index, pages.size, 12.dp, 4.dp))
                        .background(colors.surfaceContainerHighest)
                        .clickable(enabled = openPage != null, role = Role.Button) {
                            close()
                            if (pageId != currentPage) openPage?.invoke(pageId)
                        }
                        .heightIn(min = rowHeight)
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(EditorSymbols.Description, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
                    Text(title, style = MaterialTheme.typography.labelLarge, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                    if (pageId == currentPage) Text("You’re here", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
            }
        }
        return
    }
    if (entry.onOtherPages) {
        Text("On pages you can’t open or in the trash", style = MaterialTheme.typography.bodyMedium, color = colors.onSurface, modifier = Modifier.padding(top = 16.dp))
        return
    }
    Row(Modifier.fillMaxWidth().padding(top = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(controller.unplacedText(entry), style = MaterialTheme.typography.bodyMedium, color = colors.onSurface)
            val homeTitle = entry.homePageId?.let { controller.pageTitle(io.hiki.core.model.PageId(it)) }?.ifBlank { "Untitled" }
            val visibility = when {
                homeTitle != null -> "Visible to people who can open $homeTitle"
                entry.onFilesHome -> "Visible to everyone in ${controller.workspaceName}"
                else -> null
            }
            if (visibility != null) Text(visibility, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        if (entry.warn) {
            TextButton(onClick = {
                close()
                controller.keep(FileId(entry.id), entry.name)
            }) { Text("Keep") }
        }
    }
}

/** "On no page since 3 Dec" once the file is warned about, "Not on a page" before. */
internal fun FilesController.unplacedText(entry: FileEntry): String {
    val since = entry.unusedSince
    return if (entry.warn && since != null) "On no page since ${dayText(since)}" else "Not on a page"
}

/** The first lines of a text file, and the way into the whole preview; nothing for files that aren't text. */
@Composable
private fun FileSnippet(controller: FilesController, fileId: FileId, name: String, pageId: io.hiki.core.model.PageId?, onOpen: () -> Unit) {
    val byteSize = controller.byteSizeOf(fileId) ?: return
    if (!FilePreview.mayHave(name, byteSize)) return
    var snippet by remember(fileId) { mutableStateOf<Pair<FileText, List<CodeToken>>?>(null) }
    var isText by remember(fileId) { mutableStateOf(true) }
    LaunchedEffect(fileId, name, byteSize) {
        val preview = controller.preview(fileId, name, pageId, SNIPPET_CHARACTERS)
        if (preview !is FilePreview.Text) {
            isText = false
            return@LaunchedEffect
        }
        snippet = withContext(Dispatchers.Default) {
            val firstLines = FileText.of(preview.text.lineSequence().take(SNIPPET_LINES).joinToString("\n") { it.take(SNIPPET_LINE_LENGTH) })
            firstLines to (preview.language?.let { FileText.highlight(firstLines.text, it) }.orEmpty())
        }
    }
    if (!isText) return
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier
            .padding(top = 12.dp)
            .fillMaxWidth()
            .height(148.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(colors.surfaceContainerLowest)
            .clickable(role = Role.Button, onClickLabel = "Open preview", onClick = onOpen)
            .testTag(FileTestTags.PREVIEW)
            .semantics(mergeDescendants = true) { contentDescription = "Open preview" },
    ) {
        val shown = snippet
        val fade = colors.surfaceContainerLowest
        if (shown != null) {
            val tokenColors = rememberCodeTokenColors()
            val style = fileTextStyle()
            Column(
                Modifier.fillMaxSize().drawWithContent {
                    drawContent()
                    drawRect(Brush.verticalGradient(0.75f to Color.Transparent, 1f to fade))
                }.padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                for (row in 0 until shown.first.rowCount) {
                    Text(shown.first.row(row, shown.second, tokenColors), style = style, color = colors.onSurface, softWrap = false, maxLines = 1, overflow = TextOverflow.Clip)
                }
            }
        }
        Box(
            Modifier.align(Alignment.TopEnd).padding(8.dp).size(32.dp).background(colors.surfaceContainerHigh, CircleShape),
            contentAlignment = Alignment.Center,
        ) { Icon(FileSymbols.OpenInFull, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(18.dp)) }
    }
}

private const val SNIPPET_CHARACTERS = 20_000
private const val SNIPPET_LINES = 9
private const val SNIPPET_LINE_LENGTH = 200

/** The colours of highlighted code: the roles of code blocks and published pages (core `DesignTokens`). */
@Composable
internal fun rememberCodeTokenColors(): Map<CodeTokenKind, Color> {
    val scheme = MaterialTheme.colorScheme
    return remember(scheme) { DesignTokens.codeTokenRoles.mapValues { (_, role) -> scheme.role(role) } }
}

/** File text is set like a code block. */
@Composable
internal fun fileTextStyle(): TextStyle = rememberMarkdownStyles().textStyleFor(BlockKind.CodeBlock)
