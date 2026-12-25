package io.hiki.app.files

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import io.hiki.app.editor.LinkSearchField
import io.hiki.app.editor.menuIcon
import io.hiki.app.editor.select.PagePickerLine
import io.hiki.app.icons.FileSymbols
import io.hiki.app.ui.ClaimEditorKeys
import io.hiki.app.ui.menu.ClearOfLinePositionProvider
import io.hiki.app.ui.menu.HikiMenuContent
import io.hiki.app.ui.menu.HikiMenuDefaults
import io.hiki.app.ui.menu.HikiMenuScope
import io.hiki.app.platform.onScreenKeyboardBottomInset
import io.hiki.core.files.FileEntry
import io.hiki.core.files.FileId
import io.hiki.core.files.FileNames
import io.hiki.core.files.FileRules
import io.hiki.core.files.FileType

/** One row of the `/file` menu. */
internal sealed interface FilePickerRow {
    /** "Upload from this device…", or "Upload as “[name]”…" when something was typed. */
    data class Upload(val name: String?) : FilePickerRow
    data class Existing(val entry: FileEntry) : FilePickerRow
}

/** The rows under one [label] (null: none). */
internal data class FilePickerGroup(val label: String?, val rows: List<FilePickerRow>)

/** The menu's rows for [query] (docs/files.md §7): Enter takes the first one. Only files that are uploaded are offered. */
internal fun FilesController.pickerGroups(query: String): List<FilePickerGroup> {
    val typed = query.trim()
    val ready = listing?.files.orEmpty().filter { stateOf(FileId(it.id)) == FileState.Ready }
    if (typed.isEmpty()) {
        return listOf(
            FilePickerGroup(null, listOf(FilePickerRow.Upload(null))),
            FilePickerGroup("Recent files", ready.sortedByDescending { it.uploadedAt }.take(MAX_RECENT).map(FilePickerRow::Existing)),
        ).filter { it.rows.isNotEmpty() }
    }
    val matches = search(typed, ready)
    val upload = FilePickerGroup(null, listOf(FilePickerRow.Upload(typed)))
    val files = FilePickerGroup("Files", matches.good.take(MAX_MATCHES).map(FilePickerRow::Existing))
    val others = FilePickerGroup("Other matches", matches.weak.take(MAX_MATCHES).map(FilePickerRow::Existing))
    return (if (matches.uploadFirst) listOf(upload, others) else listOf(files, others, upload)).filter { it.rows.isNotEmpty() }
}

private const val MAX_RECENT = 8
private const val MAX_MATCHES = 20

/** What fits on a row of the 336 dp menu. */
private const val MAX_ROW_NAME = 34

/**
 * The `/file` menu at the caret's line [caretLine] (docs/ui-files.md): a search field, then the rows of [pickerGroups].
 * ↑/↓ move the highlight, Enter takes it, Esc or a click outside closes the menu.
 */
@Composable
internal fun FilePickerMenu(
    controller: FilesController,
    initialQuery: String,
    caretLine: PagePickerLine,
    onUpload: (name: String?) -> Unit,
    onPick: (FileEntry) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf(initialQuery) }
    var highlighted by remember { mutableIntStateOf(0) }
    val groups = controller.pickerGroups(query)
    val rows = groups.flatMap { it.rows }
    val activeRow = highlighted.coerceIn(0, (rows.size - 1).coerceAtLeast(0))
    val bringIntoView = remember { BringIntoViewRequester() }
    var movedByKeys by remember { mutableIntStateOf(0) }
    LaunchedEffect(movedByKeys) { if (movedByKeys > 0) bringIntoView.bringIntoView() }

    fun choose(row: FilePickerRow) = when (row) {
        is FilePickerRow.Upload -> onUpload(row.name)
        is FilePickerRow.Existing -> onPick(row.entry)
    }

    val searchField: HikiMenuScope.() -> Unit = {
        field { colors ->
            LinkSearchField(
                query = query,
                onQueryChange = { typed ->
                    if (typed != query) highlighted = 0
                    query = typed
                },
                colors = colors,
                onMoveHighlight = { step ->
                    highlighted = (activeRow + step).coerceIn(0, (rows.size - 1).coerceAtLeast(0))
                    movedByKeys++
                },
                onConfirm = { rows.getOrNull(activeRow)?.let(::choose) },
                placeholder = "Search files",
                testTag = FileTestTags.PICKER_FIELD,
                onEscape = onDismiss,
            )
        }
    }
    val content: HikiMenuScope.() -> Unit = {
        var index = 0
        for (group in groups) {
            group(label = group.label) {
                for (row in group.rows) {
                    val rowIndex = index++
                    val modifier = Modifier
                        .then(if (rowIndex == activeRow) Modifier.bringIntoViewRequester(bringIntoView) else Modifier)
                        // As the completion menus: the pointer moves the highlight.
                        .pointerInput(rowIndex) {
                            awaitPointerEventScope {
                                while (true) {
                                    if (awaitPointerEvent(PointerEventPass.Initial).type == PointerEventType.Move) highlighted = rowIndex
                                }
                            }
                        }
                    when (row) {
                        is FilePickerRow.Upload -> item(
                            text = if (row.name == null) "Upload from this device…" else "Upload as “${FileNames.shortened(row.name, MAX_ROW_NAME - 12)}”…",
                            leadingIcon = menuIcon(FileSymbols.Upload),
                            selected = rowIndex == activeRow,
                            modifier = modifier,
                            onClick = { choose(row) },
                        )
                        is FilePickerRow.Existing -> item(
                            text = FileNames.shortened(row.entry.name, MAX_ROW_NAME),
                            supportingText = "${FileRules.sizeText(row.entry.byteSize)} · ${controller.usageText(row.entry)}",
                            leadingIcon = menuIcon(FileType.of(row.entry.name).icon),
                            selected = rowIndex == activeRow,
                            modifier = modifier,
                            onClick = { choose(row) },
                        )
                    }
                }
            }
        }
        if (controller.listState == FileListState.Offline || controller.listState == FileListState.Failed) {
            group {
                custom { colors ->
                    Text(
                        if (controller.listState == FileListState.Offline) "Offline: files of the workspace can’t be searched." else "The files couldn’t be loaded.",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.itemIcon,
                        modifier = Modifier.padding(horizontal = HikiMenuDefaults.ItemHorizontalPadding, vertical = 12.dp),
                    )
                }
            }
        }
    }
    val density = LocalDensity.current
    val gap = with(density) { 4.dp.roundToPx() }
    val windowHeight = with(density) { LocalWindowInfo.current.containerSize.height.toDp() }
    val room = (windowHeight - onScreenKeyboardBottomInset()) / 2
    val positionProvider = remember(caretLine, gap) { ClearOfLinePositionProvider(IntOffset(caretLine.x, caretLine.bottom), caretLine.top, caretLine.bottom, gap) }
    ClaimEditorKeys()
    Popup(popupPositionProvider = positionProvider, onDismissRequest = onDismiss, properties = PopupProperties(focusable = true)) {
        // The field stays while the rows scroll; the scrolling part brings its own room for shadows.
        Column(Modifier.width(336.dp).testTag(FileTestTags.PICKER), verticalArrangement = Arrangement.spacedBy(HikiMenuDefaults.GroupGap - HikiMenuDefaults.ScrollShadowRoom)) {
            HikiMenuContent(arrowKeysMoveFocus = false, width = 336.dp, content = searchField)
            HikiMenuContent(arrowKeysMoveFocus = false, width = 336.dp, maxHeight = room.coerceIn(160.dp, 400.dp), content = content)
        }
    }
}
