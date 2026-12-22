package io.hiki.app.iterations

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.SnapshotStateList
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.PageEditing
import io.hiki.app.editor.PageEditor
import io.hiki.app.shell.ShellShortcut
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.core.iterations.BlockDiff
import io.hiki.core.iterations.CanvasChange
import io.hiki.core.iterations.DatabaseDiff
import io.hiki.core.iterations.PageDiff
import io.hiki.core.iterations.PropertyDiff
import io.hiki.core.iterations.RemovedReason
import io.hiki.core.iterations.RowDiff
import io.hiki.core.iterations.Snapshot
import io.hiki.core.iterations.SnapshotBlock
import io.hiki.core.iterations.SnapshotColumn
import io.hiki.core.iterations.SnapshotDatabase
import io.hiki.core.iterations.SnapshotProperty
import io.hiki.core.iterations.SnapshotRow
import io.hiki.core.iterations.WordSpan
import io.hiki.core.markdown.BlockKind
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.ordering.FractionalIndex

/** The diff's tones (docs/ui-iterations.md §5): insertions on the ok container, deletions struck on the error container. */
private object DiffTones {
    @Composable
    fun inserted(): Color = io.hiki.app.sharing.ShareTones.okContainer()

    @Composable
    fun onInserted(): Color = io.hiki.app.sharing.ShareTones.onOkContainer()

    @Composable
    fun addedBar(): Color = io.hiki.app.sharing.ShareTones.onOkContainer().copy(alpha = 0.6f)
}

/**
 * The page area while an old iteration or a comparison is on screen (docs/ui-iterations.md §4, §5): the banner pinned
 * at the top of the column, then the iteration in the editor's read-only mode, or the comparison. [sidePadding] puts
 * both in the page's column.
 */
@Composable
fun IterationScreenPane(
    controller: IterationsController,
    editing: PageEditing,
    pageId: PageId,
    sidePadding: Dp,
    topPadding: Dp,
    phone: Boolean,
    onOpenPage: (PageId) -> Unit,
    onHistoryShortcut: (ShellShortcut) -> Boolean,
    pageTitle: (PageId) -> String?,
    linkablePages: List<io.hiki.app.editor.LinkablePage>,
    modifier: Modifier = Modifier,
) {
    val screen = controller.screen ?: return
    val viewLoad = controller.view
    val entry = (viewLoad as? Loadable.Ready)?.value?.entry ?: controller.entry(screen.iterationId)
    Column(
        modifier.fillMaxSize().onPreviewKeyEvent { event ->
            // Esc leaves the view even while the read-only editor has focus (§4 "Ways out").
            event.type == KeyEventType.KeyDown && event.key == Key.Escape && controller.handleEscape()
        },
    ) {
        Box(Modifier.fillMaxWidth().padding(start = sidePadding, end = sidePadding, top = if (phone) 8.dp else 8.dp)) {
            Column(Modifier.widthIn(max = 720.dp).fillMaxWidth()) {
                if (entry != null) IterationBanner(controller, entry, screen, phone)
                val loading = viewLoad is Loadable.Loading || (screen.showChanges && controller.comparison is Loadable.Loading)
                // A 2 dp line while a snapshot or a comparison loads (nothing else moves).
                Box(Modifier.fillMaxWidth().height(2.dp).padding(horizontal = 16.dp)) {
                    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth().height(2.dp))
                }
            }
        }
        when (viewLoad) {
            Loadable.Loading -> Unit
            is Loadable.Failed -> FailedNote(viewLoad.message, sidePadding)
            is Loadable.Ready -> if (screen.showChanges) {
                when (val comparison = controller.comparison) {
                    Loadable.Loading -> Unit
                    is Loadable.Failed -> FailedNote(comparison.message, sidePadding)
                    is Loadable.Ready -> if (viewLoad.value.snapshot.layout == io.hiki.core.canvas.PageLayout.Canvas) {
                        CanvasDiffView(
                            controller = controller,
                            editing = editing,
                            pageId = pageId,
                            diff = comparison.value.diff,
                            canRestore = screen.compareTo == IterationRef.Now && controller.canEdit,
                            sidePadding = sidePadding,
                            phone = phone,
                            onOpenPage = onOpenPage,
                            onHistoryShortcut = onHistoryShortcut,
                            pageTitle = pageTitle,
                            linkablePages = linkablePages,
                        )
                    } else DiffView(
                        controller = controller,
                        diff = comparison.value.diff,
                        from = viewLoad.value.snapshot,
                        canRestore = screen.compareTo == IterationRef.Now && controller.canEdit,
                        sidePadding = sidePadding,
                        phone = phone,
                        onOpenPage = onOpenPage,
                    )
                }
            } else {
                if (viewLoad.value.snapshot.layout == io.hiki.core.canvas.PageLayout.Canvas) {
                    CanvasSnapshotView(controller, editing, pageId, viewLoad.value, sidePadding, phone, onOpenPage, onHistoryShortcut, pageTitle, linkablePages)
                } else {
                    SnapshotView(controller, editing, pageId, viewLoad.value, sidePadding, topPadding, onOpenPage, onHistoryShortcut, pageTitle, linkablePages)
                }
            }
        }
    }
}

@Composable
private fun FailedNote(message: String, sidePadding: Dp) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.padding(start = sidePadding + 16.dp, end = sidePadding, top = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(IterationSymbols.CloudOff, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
        Text(message, style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant)
    }
}

/**
 * The banner (§4): wide windows start with the back arrow ("Back to the page (Esc)"); the message, "Jan · 9 December,
 * 16:20 · read-only" (or "· changes from then to now"), Show changes / Hide changes, Restore… (tonal). Phones leave the
 * way out to the top bar and put the actions on their own line.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun IterationBanner(controller: IterationsController, entry: IterationEntry, screen: IterationScreen, phone: Boolean) {
    val colors = MaterialTheme.colorScheme
    val now = controller.nowMillis()
    val detail = buildString {
        append(entry.author.shownName)
        append(" · ")
        append(IterationTexts.dayAndTime(entry.createdAt, now))
        append(" · ")
        append(
            when {
                !screen.showChanges -> "read-only"
                screen.compareTo == IterationRef.Now -> "changes from then to now"
                else -> "changes to “${(screen.compareTo as? IterationRef.Of)?.let { controller.entry(it.id) }?.let(IterationTexts::title).orEmpty()}”"
            },
        )
    }
    val content = colors.onSecondaryContainer
    FlowRow(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(colors.secondaryContainer)
            .padding(start = if (phone) 16.dp else 8.dp, end = 8.dp, top = 8.dp, bottom = 8.dp)
            .testTag(IterationsTestTags.BANNER),
        horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
        verticalArrangement = Arrangement.Center,
    ) {
        Row(Modifier.weight(1f).widthIn(min = 200.dp).align(Alignment.CenterVertically), verticalAlignment = Alignment.CenterVertically) {
            if (!phone) {
                TooltipBox(
                    positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
                    tooltip = { PlainTooltip { Text("Back to the page (Esc)") } },
                    state = rememberTooltipState(),
                ) {
                    IconButton(
                        onClick = controller::closeScreen,
                        colors = IconButtonDefaults.iconButtonColors(contentColor = content),
                        modifier = Modifier.testTag(IterationsTestTags.BANNER_BACK),
                    ) { Icon(IterationSymbols.ArrowBack, contentDescription = "Back to the page") }
                }
                Spacer(Modifier.width(4.dp))
            }
            Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
                Text(IterationTexts.title(entry), style = MaterialTheme.typography.titleMedium, color = content, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(detail, style = MaterialTheme.typography.bodyMedium, color = content)
            }
        }
        Row(
            Modifier.align(Alignment.CenterVertically).then(if (phone) Modifier.fillMaxWidth() else Modifier),
            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = controller::toggleChanges, modifier = Modifier.testTag(IterationsTestTags.BANNER_CHANGES)) {
                Text(if (screen.showChanges) "Hide changes" else "Show changes", style = MaterialTheme.typography.labelLarge, color = content)
            }
            if (controller.rights?.canEdit != false) {
                FilledTonalButton(
                    onClick = { controller.openRestore(screen.iterationId) },
                    enabled = controller.canEdit,
                    colors = ButtonDefaults.filledTonalButtonColors(containerColor = colors.surfaceContainerLowest, contentColor = colors.onSurface),
                    modifier = Modifier.testTag(IterationsTestTags.BANNER_RESTORE),
                ) { Text("Restore…", style = MaterialTheme.typography.labelLarge) }
            }
        }
    }
}

// region The old iteration, read only

/**
 * The old iteration in the editor's read-only mode (§4): a read-only editor over the snapshot's blocks (select, copy,
 * follow links), the frozen properties under the title and the database blocks as frozen tables. No comments, no
 * presence.
 */
@Composable
private fun SnapshotView(
    controller: IterationsController,
    editing: PageEditing,
    pageId: PageId,
    view: IterationView,
    sidePadding: Dp,
    topPadding: Dp,
    onOpenPage: (PageId) -> Unit,
    onHistoryShortcut: (ShellShortcut) -> Boolean,
    pageTitle: (PageId) -> String?,
    linkablePages: List<io.hiki.app.editor.LinkablePage>,
) {
    val snapshot = view.snapshot
    val asOf = "As of ${IterationTexts.dayAndTime(snapshot.capturedAt.takeIf { it > 0 } ?: view.entry.createdAt, controller.nowMillis())}"
    val editor = remember(snapshot) {
        var previous: FractionalIndex? = null
        val blocks = snapshot.blocks.map { block ->
            val position = FractionalIndex.between(previous, null)
            previous = position
            Block(block.id, pageId, position, block.text, canvas = block.canvas)
        }
        editing.openSnapshot(pageId, blocks).also { opened ->
            opened.snapshotPresentation = object : SnapshotPresentation {
                @Composable
                override fun Properties() = SnapshotProperties(snapshot.properties)

                override fun blockContent(blockId: BlockId): (@Composable () -> Unit)? {
                    val table = snapshot.databases.firstOrNull { it.blockId == blockId } ?: return null
                    return { FrozenTable(table, asOf, onOpenPage) }
                }
            }
        }
    }
    DisposableEffect(editor) { onDispose { editing.closeSnapshot(editor) } }
    val listState = remember(editor) { LazyListState() }
    Box(Modifier.fillMaxSize().testTag(IterationsTestTags.SNAPSHOT_VIEW)) {
        PageEditor(
            editor = editor,
            pageTitle = pageTitle,
            onOpenPage = onOpenPage,
            onHistoryShortcut = onHistoryShortcut,
            linkablePages = linkablePages,
            storedTitle = snapshot.title,
            contentPadding = PaddingValues(start = sidePadding, end = sidePadding, top = topPadding, bottom = 24.dp),
            modifier = Modifier.fillMaxSize(),
            header = {
                val captured = snapshot.capturedAt.takeIf { it > 0 } ?: view.entry.createdAt
                Text(
                    "Includes changes up to ${IterationTexts.timeWithSeconds(captured)}. Comments and presence are hidden here; embeds show their live content." +
                        if (view.hiddenCount > 0) " ${view.hiddenCount} values you can’t see are left out." else "",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 16.dp),
                )
            },
            listState = listState,
        )
    }
}

/** The frozen property values under the title (read-only rows, ƒ for computed ones). */
@Composable
private fun SnapshotProperties(properties: List<SnapshotProperty>) {
    if (properties.isEmpty()) {
        Spacer(Modifier.height(17.dp))
        return
    }
    val colors = MaterialTheme.colorScheme
    Column(Modifier.padding(top = 8.dp, bottom = 24.dp)) {
        for (property in properties) {
            Row(Modifier.heightIn(min = 36.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Icon(IterationSymbols.kind(property.kind), contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(property.name, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, modifier = Modifier.width(140.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    property.display.ifEmpty { "—" } + if (property.computed) "  ƒ" else "",
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (property.display.isEmpty()) colors.onSurfaceVariant else colors.onSurface,
                )
            }
        }
    }
}

/** Column widths of frozen tables (the database block's table look; computed columns narrower, numbers at the end). */
private fun columnWidth(column: SnapshotColumn?, index: Int): Dp = when {
    index == 0 -> 200.dp
    column?.computed == true -> 112.dp
    else -> 140.dp
}

/** A database block as its frozen table (§4): "Database · As of …", the columns, the rows; scrolls sideways. */
@Composable
private fun FrozenTable(table: SnapshotDatabase, asOf: String, onOpenPage: (PageId) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp).testTag(IterationsTestTags.FROZEN_TABLE)) {
        TableHeading("Database", asOf)
        val scroll = rememberScrollState()
        Column(Modifier.horizontalScroll(scroll)) {
            Row(Modifier.drawBottomLine(colors.outlineVariant)) {
                table.columns.forEachIndexed { index, column -> HeaderCell(column, columnWidth(column, index)) }
            }
            for (row in table.rows) {
                Row(Modifier.drawBottomLine(colors.outlineVariant).combinedClickable(onClick = { onOpenPage(row.pageId) })) {
                    table.columns.forEachIndexed { index, column ->
                        TableCell(row.cells[column.key]?.display.orEmpty(), columnWidth(column, index), numeric = column.computed)
                    }
                }
            }
        }
        if (table.rowsNotCaptured > 0) {
            Text("Rows not captured: ${table.rowsNotCaptured} rows", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, modifier = Modifier.padding(top = 8.dp))
        }
        if (table.rowsHidden > 0) {
            Text("${table.rowsHidden} rows you can’t see are left out", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp))
        }
    }
}

@Composable
private fun TableHeading(name: String, detail: String) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(IterationSymbols.Table, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
        Text(name, style = MaterialTheme.typography.titleSmall, color = colors.onSurface)
        Text("· $detail", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
    }
}

private fun Modifier.drawBottomLine(color: Color): Modifier = drawBehind {
    drawRect(color, topLeft = Offset(0f, size.height - 1.dp.toPx()), size = Size(size.width, 1.dp.toPx()))
}

@Composable
private fun HeaderCell(column: SnapshotColumn, width: Dp) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.width(width).padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(IterationSymbols.kind(column.kind), contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(4.dp))
        Text(column.name + if (column.computed) " ƒ" else "", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun TableCell(text: String, width: Dp, numeric: Boolean = false, color: Color = MaterialTheme.colorScheme.onSurface, struck: Boolean = false, old: String? = null, note: String? = null, background: Color = Color.Transparent) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.width(width).background(background).padding(horizontal = 12.dp, vertical = 8.dp)) {
        if (old != null) {
            Text(
                old.ifEmpty { "—" },
                style = MaterialTheme.typography.bodySmall.copy(textDecoration = TextDecoration.LineThrough),
                color = colors.onSurfaceVariant,
                textAlign = if (numeric) TextAlign.End else TextAlign.Start,
                modifier = Modifier.fillMaxWidth(),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Text(
            text,
            style = MaterialTheme.typography.bodyMedium.let { if (struck) it.copy(textDecoration = TextDecoration.LineThrough) else it },
            color = color,
            textAlign = if (numeric) TextAlign.End else TextAlign.Start,
            modifier = Modifier.fillMaxWidth(),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
        if (note != null) Text(note, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
    }
}

/** A canvas page's old iteration on its canvas (§4): the note line, then the plane, read only. */
@Composable
private fun CanvasSnapshotView(
    controller: IterationsController,
    editing: PageEditing,
    pageId: PageId,
    view: IterationView,
    sidePadding: Dp,
    phone: Boolean,
    onOpenPage: (PageId) -> Unit,
    onHistoryShortcut: (ShellShortcut) -> Boolean,
    pageTitle: (PageId) -> String?,
    linkablePages: List<io.hiki.app.editor.LinkablePage>,
) {
    val snapshot = view.snapshot
    val blocks = remember(snapshot) { snapshotBlocks(pageId, snapshot.blocks) }
    val captured = snapshot.capturedAt.takeIf { it > 0 } ?: view.entry.createdAt
    Column(Modifier.fillMaxSize().testTag(IterationsTestTags.SNAPSHOT_VIEW)) {
        Text(
            "Includes changes up to ${IterationTexts.timeWithSeconds(captured)}. Read only: pan and zoom to look around.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = sidePadding + 16.dp, end = sidePadding, top = 8.dp, bottom = 8.dp),
        )
        IterationCanvas(
            editing = editing,
            pageId = pageId,
            blocks = blocks,
            marks = emptyMap(),
            onRestore = null,
            touch = phone,
            pageTitle = pageTitle,
            onOpenPage = onOpenPage,
            onHistoryShortcut = onHistoryShortcut,
            linkablePages = linkablePages,
            modifier = Modifier.weight(1f).fillMaxWidth(),
        )
    }
}

// endregion

// region The comparison

/**
 * A canvas page's comparison (§5.1): the summary chips and changed properties, then one plane with the newer side's
 * cards and the removed ones, each changed card outlined with its label and its restore action.
 */
@Composable
private fun CanvasDiffView(
    controller: IterationsController,
    editing: PageEditing,
    pageId: PageId,
    diff: PageDiff,
    canRestore: Boolean,
    sidePadding: Dp,
    phone: Boolean,
    onOpenPage: (PageId) -> Unit,
    onHistoryShortcut: (ShellShortcut) -> Boolean,
    pageTitle: (PageId) -> String?,
    linkablePages: List<io.hiki.app.editor.LinkablePage>,
) {
    val iterationId = controller.screen?.iterationId ?: return
    val comparison = remember(diff) { canvasComparison(pageId, diff) }
    Column(Modifier.fillMaxSize().testTag(IterationsTestTags.DIFF_VIEW)) {
        Column(Modifier.padding(start = sidePadding, end = sidePadding)) {
            SummaryChips(diff)
            for (change in diff.properties) {
                PropertyChangeRow(change, canRestore && !change.computed, phone) { controller.restoreValue(iterationId, change.path) }
            }
        }
        IterationCanvas(
            editing = editing,
            pageId = pageId,
            blocks = comparison.blocks,
            marks = comparison.marks,
            onRestore = if (canRestore) ({ blockId -> controller.restoreBlock(iterationId, blockId) }) else null,
            touch = phone,
            pageTitle = pageTitle,
            onOpenPage = onOpenPage,
            onHistoryShortcut = onHistoryShortcut,
            linkablePages = linkablePages,
            modifier = Modifier.weight(1f).fillMaxWidth(),
        )
    }
}

/**
 * The comparison (§5): the summary chips, the title, Properties, then the blocks with unchanged runs collapsed, changed
 * text word by word, database blocks as their changed rows. With [canRestore] (the newer side is now) each change has its
 * restore action.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DiffView(
    controller: IterationsController,
    diff: PageDiff,
    from: Snapshot,
    canRestore: Boolean,
    sidePadding: Dp,
    phone: Boolean,
    onOpenPage: (PageId) -> Unit,
) {
    val iterationId = controller.screen?.iterationId ?: return
    val expanded: SnapshotStateList<String> = remember(diff) { mutableStateListOf() }
    val touch = remember { io.hiki.app.platform.primaryInputKind() } == io.hiki.app.sidebar.InputKind.Touch || phone
    val items = remember(diff) { diffItems(diff) }
    LazyColumn(
        Modifier.fillMaxSize().testTag(IterationsTestTags.DIFF_VIEW),
        contentPadding = PaddingValues(start = sidePadding, end = sidePadding, top = 8.dp, bottom = 96.dp),
    ) {
        item(key = "summary") { SummaryChips(diff) }
        item(key = "title") {
            val style = io.hiki.app.editor.pageTitleTextStyle()
            val title = diff.title
            Text(
                if (title != null) spansText(title.spans, MaterialTheme.colorScheme, DiffTones.inserted(), DiffTones.onInserted()) else AnnotatedString(from.title),
                style = style,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.widthIn(max = 720.dp).padding(top = 8.dp, bottom = 8.dp),
            )
        }
        val hasProperties = diff.properties.isNotEmpty() || diff.typesAdded.isNotEmpty() || diff.typesRemoved.isNotEmpty() || diff.subpagesAdded.isNotEmpty() || diff.subpagesRemoved.isNotEmpty()
        if (hasProperties) {
            item(key = "properties-heading") { SectionHeading("Properties") }
            for (change in diff.properties) {
                item(key = "property-${change.path}") { PropertyChangeRow(change, canRestore && !change.computed, phone) { controller.restoreValue(iterationId, change.path) } }
            }
            for (type in diff.typesAdded) item(key = "type-added-${type.typeId}") { NoteLine("Type “${type.name}” added") }
            for (type in diff.typesRemoved) item(key = "type-removed-${type.typeId}") { NoteLine("Type “${type.name}” removed") }
            for (subpage in diff.subpagesAdded) item(key = "subpage-added-${subpage.pageId.value}") { NoteLine("Subpage “${subpage.title}” added") }
            for (subpage in diff.subpagesRemoved) item(key = "subpage-removed-${subpage.pageId.value}") { NoteLine("Subpage “${subpage.title}” removed") }
            item(key = "blocks-heading") { SectionHeading("Blocks") }
        }
        for (diffItem in items) {
            when (diffItem) {
                is DiffItem.Run -> if (diffItem.key in expanded) {
                    for (block in diffItem.blocks) item(key = "same-${block.id.value}") { BlockText(block.text, Modifier.widthIn(max = 720.dp).padding(start = 16.dp, end = if (touch) 40.dp else 0.dp, top = 4.dp, bottom = 4.dp)) }
                } else {
                    item(key = "run-${diffItem.key}") { UnchangedRun(diffItem.blocks.size) { expanded.add(diffItem.key) } }
                }
                is DiffItem.Change -> item(key = "change-${diffItem.diff.blockId.value}") {
                    val database = (diffItem.diff as? BlockDiff.Changed)?.let { changed -> diff.databases.firstOrNull { it.blockId == changed.blockId } }
                        ?: diff.databases.firstOrNull { it.blockId == diffItem.diff.blockId }
                    if (database != null && diffItem.diff !is BlockDiff.Added && diffItem.diff !is BlockDiff.Removed) {
                        DatabaseChange(controller, iterationId, database, from.databases.firstOrNull { it.blockId == database.blockId }, canRestore, onOpenPage)
                    } else {
                        BlockChange(diffItem.diff, canRestore, touch) { controller.restoreBlock(iterationId, diffItem.diff.blockId) }
                    }
                }
            }
        }
        // Database blocks whose rows changed while their text (setup) didn't: the backend reports them unchanged.
        val inBlocks = items.filterIsInstance<DiffItem.Change>().map { it.diff.blockId }.toSet()
        for (database in diff.databases.filter { it.blockId !in inBlocks && items.none { item -> item is DiffItem.Run && item.blocks.any { block -> block.id == it.blockId } } }) {
            item(key = "database-${database.blockId.value}") {
                DatabaseChange(controller, iterationId, database, from.databases.firstOrNull { it.blockId == database.blockId }, canRestore, onOpenPage)
            }
        }
    }
}

/** A comparison's list: changed blocks, and runs of unchanged ones (database blocks with row changes count as changed). */
private sealed interface DiffItem {
    data class Run(val key: String, val blocks: List<SnapshotBlock>) : DiffItem

    data class Change(val diff: BlockDiff) : DiffItem
}

private fun diffItems(diff: PageDiff): List<DiffItem> {
    val databases = diff.databases.map { it.blockId }.toSet()
    val items = ArrayList<DiffItem>()
    val run = ArrayList<SnapshotBlock>()
    fun flush() {
        if (run.isEmpty()) return
        if (run.size >= 2) {
            items.add(DiffItem.Run(run.joinToString(",") { it.id.value }, run.toList()))
        } else {
            items.add(DiffItem.Change(BlockDiff.Unchanged(run.single())))
        }
        run.clear()
    }
    for (block in diff.blocks) {
        if (block is BlockDiff.Unchanged && block.blockId !in databases) {
            run.add(block.block)
        } else {
            flush()
            items.add(DiffItem.Change(block))
        }
    }
    flush()
    return items
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SummaryChips(diff: PageDiff) {
    val colors = MaterialTheme.colorScheme
    val summary = diff.summary
    FlowRow(
        Modifier.padding(top = 16.dp, bottom = 8.dp).testTag(IterationsTestTags.DIFF_SUMMARY),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (summary.isEmpty) {
            Text("No changes", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            return@FlowRow
        }
        val changed = summary.blocksChanged + summary.blocksMoved + if (summary.titleChanged) 1 else 0
        if (changed > 0) Chip("$changed changed", colors.surfaceContainerHighest, colors.onSurfaceVariant)
        if (summary.blocksAdded > 0) Chip("${summary.blocksAdded} added", DiffTones.inserted(), DiffTones.onInserted())
        if (summary.blocksRemoved > 0) Chip("${summary.blocksRemoved} removed", colors.errorContainer, colors.onErrorContainer)
        if (summary.properties > 0) Chip("${summary.properties} ${if (summary.properties == 1) "property" else "properties"}", colors.surfaceContainerHighest, colors.onSurfaceVariant)
        if (summary.rows > 0) Chip("${summary.rows} ${if (summary.rows == 1) "row" else "rows"}", colors.surfaceContainerHighest, colors.onSurfaceVariant)
    }
}

@Composable
private fun Chip(text: String, container: Color, content: Color) {
    Box(Modifier.height(24.dp).clip(RoundedCornerShape(8.dp)).background(container).padding(horizontal = 8.dp), contentAlignment = Alignment.Center) {
        Text(text, style = MaterialTheme.typography.labelMedium, color = content, maxLines = 1)
    }
}

@Composable
private fun SectionHeading(text: String) {
    Text(text, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 24.dp, bottom = 8.dp))
}

@Composable
private fun NoteLine(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.padding(start = 28.dp, top = 4.dp, bottom = 4.dp))
}

/** "Status · ~~Draft~~ → In review" with the restore icon (wraps onto two lines on phones). */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PropertyChangeRow(change: PropertyDiff, canRestore: Boolean, phone: Boolean, onRestore: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val kind = (change.new ?: change.old)?.kind.orEmpty()
    Row(Modifier.widthIn(max = 720.dp).fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(IterationSymbols.kind(kind), contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(8.dp))
        Text(change.name + if (change.computed) " ƒ" else "", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, modifier = Modifier.width(if (phone) 96.dp else 140.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
        FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.Center) {
            Text(
                change.old?.display?.ifEmpty { null } ?: "—",
                style = MaterialTheme.typography.bodyMedium.copy(textDecoration = TextDecoration.LineThrough),
                color = colors.onSurfaceVariant,
            )
            Icon(IterationSymbols.ArrowForward, contentDescription = "to", tint = colors.outline, modifier = Modifier.size(16.dp).align(Alignment.CenterVertically))
            Text(change.new?.display?.ifEmpty { null } ?: "—", style = MaterialTheme.typography.bodyMedium, color = colors.onSurface)
        }
        if (canRestore) {
            RestoreIconButton("Restore this value", IterationsTestTags.VALUE_RESTORE, visible = true, onClick = onRestore)
        }
    }
}

/** The block-level restore: `settings_backup_restore`, tooltip; [visible] false keeps its room (hover-only on pointers). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RestoreIconButton(label: String, testTag: String, visible: Boolean, onClick: () -> Unit) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
        tooltip = { PlainTooltip { Text(label) } },
        state = rememberTooltipState(),
    ) {
        IconButton(onClick = onClick, modifier = Modifier.alpha(if (visible) 1f else 0f).testTag(testTag)) {
            Icon(IterationSymbols.Restore, contentDescription = label, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** "*n* unchanged blocks": expands in place. */
@Composable
private fun UnchangedRun(count: Int, onExpand: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .widthIn(max = 720.dp)
            .fillMaxWidth()
            .padding(vertical = 4.dp)
            .height(36.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(colors.surfaceContainer)
            .combinedClickable(role = Role.Button, onClick = onExpand)
            .padding(horizontal = 12.dp)
            .testTag(IterationsTestTags.UNCHANGED_RUN),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Icon(IterationSymbols.UnfoldMore, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(18.dp))
        Text("$count unchanged blocks", style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
    }
}

/** A block's text style by its kind (typography roles; headings as the editor's heading roles). */
@Composable
private fun blockStyle(kind: BlockKind): TextStyle = when (kind) {
    BlockKind.Heading1 -> MaterialTheme.typography.headlineSmall
    BlockKind.Heading2 -> MaterialTheme.typography.titleLarge
    BlockKind.Heading3 -> MaterialTheme.typography.titleMedium
    BlockKind.CodeBlock, BlockKind.MathBlock -> MaterialTheme.typography.bodyMedium.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace)
    else -> MaterialTheme.typography.bodyLarge
}

private fun bullet(kind: BlockKind): String = when (kind) {
    BlockKind.BulletItem -> "• "
    BlockKind.NumberedItem -> "1. "
    BlockKind.Checkbox -> "☐ "
    else -> ""
}

@Composable
private fun BlockText(markdown: String, modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.onSurface, struck: Boolean = false) {
    val kind = DiffText.kindOf(markdown)
    val text = if (kind == BlockKind.Divider) "———" else bullet(kind) + DiffText.shown(markdown)
    Text(
        text,
        style = blockStyle(kind).let { if (struck) it.copy(textDecoration = TextDecoration.LineThrough) else it },
        color = color,
        modifier = modifier,
    )
}

private fun spansText(spans: List<WordSpan>, colors: androidx.compose.material3.ColorScheme, inserted: Color = Color.Unspecified, onInserted: Color = Color.Unspecified): AnnotatedString = buildAnnotatedString {
    for (span in spans) {
        when (span.kind) {
            WordSpan.Kind.Same -> append(span.text)
            WordSpan.Kind.Inserted -> withStyle(SpanStyle(background = inserted.takeIf { it != Color.Unspecified } ?: colors.tertiaryContainer, color = onInserted)) { append(span.text) }
            WordSpan.Kind.Deleted -> withStyle(SpanStyle(background = colors.errorContainer, color = colors.onErrorContainer, textDecoration = TextDecoration.LineThrough)) { append(span.text) }
        }
    }
}

/** One added, removed or changed block: the 4 dp bar, the text (word diff), the label, the restore action at its end. */
@Composable
private fun BlockChange(change: BlockDiff, canRestore: Boolean, touch: Boolean, onRestore: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val focused by interaction.collectIsFocusedAsState()
    val bar = when (change) {
        is BlockDiff.Added -> DiffTones.addedBar()
        is BlockDiff.Removed -> colors.error
        is BlockDiff.Changed -> colors.tertiary
        is BlockDiff.Unchanged -> Color.Transparent
    }
    val inserted = DiffTones.inserted()
    val onInserted = DiffTones.onInserted()
    Row(
        Modifier
            .widthIn(max = 720.dp + 48.dp)
            .fillMaxWidth()
            .hoverable(interaction)
            .padding(vertical = 4.dp)
            .testTag(IterationsTestTags.DIFF_BLOCK),
        verticalAlignment = Alignment.Top,
    ) {
        Column(
            Modifier
                .weight(1f)
                .drawBehind {
                    drawRoundRect(bar, topLeft = Offset(0f, 4.dp.toPx()), size = Size(4.dp.toPx(), size.height - 8.dp.toPx()), cornerRadius = CornerRadius(2.dp.toPx()))
                }
                .padding(start = 16.dp),
        ) {
            when (change) {
                is BlockDiff.Changed -> {
                    val kind = DiffText.kindOf(change.new.text)
                    val text = change.text
                    if (text != null) {
                        Text(
                            buildAnnotatedString {
                                append(bullet(kind))
                                append(spansText(DiffText.shownSpans(text.spans, change.old.text, change.new.text), colors, inserted, onInserted))
                            },
                            style = blockStyle(kind),
                            color = colors.onSurface,
                        )
                    } else {
                        BlockText(change.new.text)
                    }
                    val labels = buildList {
                        if (change.oldKind != null && change.newKind != null) add("${DiffText.kindName(change.oldKind!!)} → ${DiffText.kindName(change.newKind!!)}")
                        if (change.moved) add("Moved")
                        if (CanvasChange.Moved in change.canvas && !change.moved) add("Moved")
                        if (CanvasChange.Resized in change.canvas) add("Resized")
                        if (CanvasChange.Restyled in change.canvas) add("Restyled")
                    }
                    if (labels.isNotEmpty()) Label(labels.joinToString(" · "))
                }
                is BlockDiff.Added -> {
                    BlockText(change.block.text)
                    Label("Added")
                }
                is BlockDiff.Removed -> {
                    BlockText(change.block.text, color = colors.onSurfaceVariant, struck = true)
                    Label("Removed")
                }
                is BlockDiff.Unchanged -> BlockText(change.block.text)
            }
        }
        if (canRestore && change !is BlockDiff.Unchanged) {
            // Touch: always shown (no hover); pointers: on hover or focus, its room kept so nothing moves.
            RestoreIconButton(
                if (change is BlockDiff.Added) "Remove this block" else "Restore this block",
                IterationsTestTags.BLOCK_RESTORE,
                visible = touch || hovered || focused,
                onClick = onRestore,
            )
        } else if (canRestore) {
            Spacer(Modifier.width(48.dp))
        }
    }
}

@Composable
private fun Label(text: String) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp))
}

/**
 * A database block's changes (§5): "Database · 2 rows changed · setup: 1 change", the setup lines, the changed rows only
 * (added tinted ok, removed tinted error with the reason, changed cells with the old value struck above), the restore
 * column and a long-press menu per row; scrolls sideways inside its block.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DatabaseChange(
    controller: IterationsController,
    iterationId: io.hiki.core.iterations.IterationId,
    database: DatabaseDiff,
    old: SnapshotDatabase?,
    canRestore: Boolean,
    onOpenPage: (PageId) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val columns: List<SnapshotColumn> = old?.columns?.takeIf { it.isNotEmpty() }
        ?: database.rows.filterIsInstance<RowDiff.Changed>().flatMap { row -> row.cells.map { it.column } }.distinctBy { it.key }
    val changedCount = database.rows.size
    val detail = buildString {
        append("$changedCount ${if (changedCount == 1) "row" else "rows"} changed")
        if (database.setup.isNotEmpty()) append(" · setup: ${database.setup.size} ${if (database.setup.size == 1) "change" else "changes"}")
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 12.dp)) {
        TableHeading("Database", detail)
        if (database.setup.isNotEmpty()) {
            Column(
                Modifier.widthIn(max = 720.dp).fillMaxWidth().padding(bottom = 8.dp).clip(RoundedCornerShape(12.dp)).background(colors.surfaceContainer).padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                for (line in database.setup) {
                    Row(Modifier.padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(IterationSymbols.Tune, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(18.dp))
                        Text(line, style = MaterialTheme.typography.bodyMedium, color = colors.onSurface)
                    }
                }
            }
        }
        if (database.rows.isNotEmpty()) {
            val scroll = rememberScrollState()
            Column(Modifier.horizontalScroll(scroll)) {
                Row(Modifier.drawBottomLine(colors.outlineVariant)) {
                    columns.forEachIndexed { index, column -> HeaderCell(column, columnWidth(column, index)) }
                    if (canRestore) Spacer(Modifier.width(148.dp))
                }
                for (row in database.rows) DiffRow(controller, iterationId, database.blockId, row, columns, canRestore, onOpenPage)
            }
        }
        val unchanged = (old?.rows?.size ?: 0) - database.rows.count { it !is RowDiff.Added }
        val computed = columns.filter { it.computed }.joinToString(", ") { it.name }
        val note = buildList {
            if (unchanged > 0) add("$unchanged unchanged ${if (unchanged == 1) "row" else "rows"} hidden.")
            if (computed.isNotEmpty()) add("ƒ $computed ${if (columns.count { it.computed } == 1) "is" else "are"} computed: ${if (columns.count { it.computed } == 1) "it follows" else "they follow"} other values and ${if (columns.count { it.computed } == 1) "is" else "are"} never restored.")
        }.joinToString(" ")
        if (note.isNotEmpty()) Text(note, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, modifier = Modifier.widthIn(max = 720.dp).padding(top = 8.dp))
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DiffRow(
    controller: IterationsController,
    iterationId: io.hiki.core.iterations.IterationId,
    databaseBlockId: BlockId,
    row: RowDiff,
    columns: List<SnapshotColumn>,
    canRestore: Boolean,
    onOpenPage: (PageId) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var menuOpen by remember { mutableStateOf(false) }
    val shown: SnapshotRow = when (row) {
        is RowDiff.Added -> row.row
        is RowDiff.Removed -> row.row
        is RowDiff.Changed -> row.new
    }
    val rowTint = when (row) {
        is RowDiff.Added -> DiffTones.inserted().copy(alpha = 0.6f)
        is RowDiff.Removed -> colors.errorContainer.copy(alpha = 0.45f)
        is RowDiff.Changed -> Color.Transparent
    }
    val restoreLabel = when (row) {
        is RowDiff.Changed -> "Restore values"
        is RowDiff.Removed -> "Restore row"
        is RowDiff.Added -> null
    }
    val restore = { controller.restoreRow(iterationId, databaseBlockId, row) }
    Box {
        Row(
            Modifier
                .height(IntrinsicSize.Min)
                .background(rowTint)
                .drawBottomLine(colors.outlineVariant)
                .combinedClickable(
                    onClick = { onOpenPage(shown.pageId) },
                    onLongClick = { menuOpen = true },
                    onLongClickLabel = "More options",
                ),
            verticalAlignment = Alignment.Top,
        ) {
            columns.forEachIndexed { index, column ->
                val cell = shown.cells[column.key]
                val changedCell = (row as? RowDiff.Changed)?.cells?.firstOrNull { it.column.key == column.key }
                val isTitle = index == 0
                val reason = if (isTitle && row is RowDiff.Removed) {
                    when (row.reason) {
                        RemovedReason.InTrash -> "In the trash"
                        RemovedReason.NoLongerMatches, null -> "No longer matches the query"
                        RemovedReason.DeletedForever -> "Deleted forever"
                    }
                } else if (isTitle && row is RowDiff.Added) {
                    "Added"
                } else {
                    null
                }
                TableCell(
                    text = (if (isTitle) cell?.display?.ifEmpty { null } ?: shown.title else cell?.display.orEmpty()),
                    width = columnWidth(column, index),
                    numeric = column.computed,
                    color = if (row is RowDiff.Removed) colors.onSurfaceVariant else colors.onSurface,
                    struck = isTitle && row is RowDiff.Removed,
                    old = changedCell?.old?.display ?: if (changedCell != null) "" else null,
                    note = reason,
                    background = if (changedCell != null) colors.tertiaryContainer.copy(alpha = 0.55f) else Color.Transparent,
                )
            }
            if (canRestore) {
                Box(Modifier.width(148.dp).fillMaxHeight().padding(horizontal = 4.dp), contentAlignment = Alignment.CenterEnd) {
                    if (restoreLabel != null) {
                        TextButton(onClick = restore, modifier = Modifier.testTag(IterationsTestTags.ROW_RESTORE)) {
                            Text(restoreLabel, style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }
            }
        }
        HikiMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
            group {
                if (canRestore && restoreLabel != null) {
                    item(restoreLabel, {
                        menuOpen = false
                        restore()
                    }, leadingIcon = { Icon(IterationSymbols.Restore, contentDescription = null, modifier = Modifier.size(20.dp)) })
                }
                item("Open row page", {
                    menuOpen = false
                    onOpenPage(shown.pageId)
                }, leadingIcon = { Icon(IterationSymbols.OpenRow, contentDescription = null, modifier = Modifier.size(20.dp)) })
            }
        }
    }
}

// endregion
