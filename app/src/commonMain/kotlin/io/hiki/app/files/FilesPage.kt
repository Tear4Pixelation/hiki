package io.hiki.app.files

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draganddrop.DragAndDropEvent
import androidx.compose.ui.draganddrop.DragAndDropTarget
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.menuIcon
import io.hiki.app.editor.pageTitleTextStyle
import io.hiki.app.export.LocalFileSaver
import io.hiki.app.icons.EditorSymbols
import io.hiki.app.icons.FileSymbols
import io.hiki.app.images.ImageEventListener
import io.hiki.app.images.ImageFile
import io.hiki.app.images.ImagePlatform
import io.hiki.app.images.dragCarriesFiles
import io.hiki.app.images.droppedFiles
import io.hiki.app.images.installImageEventListeners
import io.hiki.app.images.rememberImagePlatform
import io.hiki.app.platform.writeClipboardText
import io.hiki.app.sharing.LinksSearchField
import io.hiki.app.sharing.ShareIconButton
import io.hiki.app.types.TypeMetrics
import io.hiki.app.types.segmentShape
import io.hiki.app.ui.focusIndicatorSemantics
import io.hiki.app.ui.focusVisible
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.app.ui.menu.HikiMenuPlacement
import io.hiki.core.files.FileEntry
import io.hiki.core.files.FileGroup
import io.hiki.core.files.FileId
import io.hiki.core.files.FileRules
import io.hiki.core.files.FileType
import io.hiki.core.markdown.FileLinkSyntax
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

/** Which files the page lists. */
internal enum class FilesFilter(val label: String) {
    All("All"),
    Documents("Documents"),
    Images("Images"),
    Other("Other"),
    Unused("Not on a page"),
    ;

    fun keeps(entry: FileEntry): Boolean = when (this) {
        All -> true
        Documents -> FileType.of(entry.name).group == FileGroup.Documents
        Images -> FileType.of(entry.name).group == FileGroup.Images
        Other -> FileType.of(entry.name).group == FileGroup.Other
        Unused -> entry.isOnNoPage
    }
}

internal enum class FilesSort { Newest, Largest, Name }

internal val FileEntry.isOnNoPage: Boolean get() = pageIds.isEmpty() && !onOtherPages

/** What the Files page searches, filters and sorts by; it stays while the person looks at a page. */
@Stable
internal class FilesPageState {
    var query: String by mutableStateOf("")
    var filter: FilesFilter by mutableStateOf(FilesFilter.All)
    var sort: FilesSort by mutableStateOf(FilesSort.Newest)

    /** "Show in Files": the files named [name], whatever was filtered before. */
    fun showOnly(name: String) {
        query = name
        filter = FilesFilter.All
    }

    /** The rows of [entries] in order. */
    fun rows(controller: FilesController, entries: List<FileEntry>): List<FileEntry> {
        val matches = if (query.isBlank()) entries else controller.search(query, entries).let { found ->
            val ids = (found.good + found.weak).mapTo(HashSet()) { it.id }
            entries.filter { it.id in ids }
        }
        val kept = matches.filter(filter::keeps)
        return when (sort) {
            FilesSort.Newest -> kept.sortedByDescending { it.uploadedAt }
            FilesSort.Largest -> kept.sortedByDescending { it.byteSize }
            FilesSort.Name -> kept.sortedBy { it.name.lowercase() }
        }
    }
}

/** An Inbox item's "Show in Files" on its way to the shell of [Request.workspaceId] (which may still have to open). */
internal object ShowInFiles {
    data class Request(val workspaceId: String, val name: String)

    var request: Request? by mutableStateOf(null)
}

/** Opens the platform's picker and uploads what was picked to Files; call it from the click itself (the browser asks for that). */
internal fun FilesController.pickAndUpload(platform: ImagePlatform, scope: CoroutineScope) {
    scope.launch(start = CoroutineStart.UNDISPATCHED) {
        uploadToFiles(platform.pickFiles(multiple = true)) { pickAndUpload(platform, scope) }
    }
}

/** From this content width the pages have a column of their own. */
private val UsageColumnFrom = 621.dp
private val UsageColumnWidth = 200.dp

/**
 * Files (docs/ui-files.md "The Files page"): every file of the workspace the person may see, with search, filters, sort,
 * upload and the warning about files on no page. [header] draws what the shell has no top bar for; [showTitle]: false on
 * phones, where the top app bar says "Files".
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun FilesPage(controller: FilesController, horizontalPadding: Dp, topPadding: Dp, showTitle: Boolean) {
    val colors = MaterialTheme.colorScheme
    val state = controller.pageState
    val platform = rememberImagePlatform()
    val scope = rememberCoroutineScope()
    val listing = controller.listing
    val entries = listing?.files.orEmpty()
    val rows = state.rows(controller, entries)
    val uploads = controller.unlistedUploads
    val mayUpload = listing?.mayUpload == true
    var isDropTarget by remember { mutableStateOf(false) }
    LaunchedEffect(controller) { controller.reload() }

    FileDropEffect(
        mayDrop = mayUpload,
        onHover = { isDropTarget = it },
        onDrop = { files -> if (mayUpload) controller.uploadToFiles(files) else controller.say("You can only view this workspace.") },
    ) { dropModifier ->
        BoxWithConstraints(Modifier.fillMaxSize().then(dropModifier).testTag(FileTestTags.PAGE)) {
            val contentWidth = minOf(maxWidth - horizontalPadding * 2, TypeMetrics.ContentMaxWidth)
            val hasUsageColumn = contentWidth >= UsageColumnFrom
            val centred: @Composable (content: @Composable () -> Unit) -> Unit = { content -> Box(Modifier.widthIn(max = TypeMetrics.ContentMaxWidth).fillMaxWidth()) { content() } }
            LazyColumn(
                Modifier.fillMaxSize().testTag(FileTestTags.LIST),
                contentPadding = PaddingValues(start = horizontalPadding, end = horizontalPadding, top = topPadding, bottom = TypeMetrics.ContentBottom),
            ) {
                item("head") { centred { FilesHead(controller, entries, showTitle, mayUpload) { controller.pickAndUpload(platform, scope) } } }
                val warned = entries.filter { it.warn }
                if (warned.isNotEmpty() && state.filter != FilesFilter.Unused) {
                    item("warning") { centred { UnusedWarning(warned) { state.filter = FilesFilter.Unused } } }
                }
                if (listing != null) {
                    item("search") { centred { LinksSearchField(state.query, { state.query = it }, "Search files, pages and people", FileTestTags.SEARCH) } }
                    item("tools") { centred { FilesTools(state) } }
                }
                when {
                    listing == null -> item("state") { centred { MissingList(controller) } }
                    rows.isEmpty() && (uploads.isEmpty() || state.query.isNotBlank()) -> item("state") {
                        centred {
                            when {
                                entries.isNotEmpty() -> FilesMessage("No files match.", null)
                                mayUpload -> FilesMessage("No files yet", "Upload a file here, or put one into a page.")
                                else -> FilesMessage("No files yet", null)
                            }
                        }
                    }
                    else -> {
                        val shownUploads = if (state.query.isBlank() && state.filter == FilesFilter.All) uploads else emptyList()
                        val count = shownUploads.size + rows.size
                        itemsIndexed(shownUploads, key = { _, upload -> "upload-${upload.fileId.value}" }) { index, upload ->
                            centred { UploadRow(controller, upload, segmentShape(index, count, 16.dp, 4.dp), index == 0, isDropTarget) }
                        }
                        itemsIndexed(rows, key = { _, entry -> entry.id }) { index, entry ->
                            val position = shownUploads.size + index
                            centred { FileRow(controller, entry, segmentShape(position, count, 16.dp, 4.dp), position == 0, hasUsageColumn) }
                        }
                    }
                }
            }
            if (isDropTarget) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .padding(8.dp)
                        .background(colors.primary.copy(alpha = 0.06f), RoundedCornerShape(12.dp))
                        .border(2.dp, colors.primary, RoundedCornerShape(12.dp)),
                )
            }
        }
    }
}

/** The title, how many files there are and how large they are, and Upload (beside them, under them when narrow). */
@Composable
private fun FilesHead(controller: FilesController, entries: List<FileEntry>, showTitle: Boolean, mayUpload: Boolean, onUpload: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val summary = if (controller.listing == null) "" else filesSummary(entries)
    val upload: @Composable (Modifier) -> Unit = { modifier -> TonalIconTextButton(FileSymbols.Upload, "Upload", modifier.testTag(FileTestTags.UPLOAD), onUpload) }
    if (showTitle) {
        Row(Modifier.fillMaxWidth().padding(bottom = 20.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Column(Modifier.weight(1f)) {
                Text("Files", style = pageTitleTextStyle(), color = colors.onSurface, modifier = Modifier.semantics { heading() })
                Text(summary, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, modifier = Modifier.padding(top = TypeMetrics.TitleToSubtitle))
            }
            if (mayUpload) upload(Modifier.padding(top = 4.dp))
        }
    } else {
        Row(Modifier.fillMaxWidth().padding(bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(summary, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, modifier = Modifier.weight(1f))
            if (mayUpload) upload(Modifier)
        }
    }
}

/** "12 files, 34.5 MB". */
internal fun filesSummary(entries: List<FileEntry>): String =
    (if (entries.size == 1) "1 file" else "${groupedDigits(entries.size)} files") + if (entries.isEmpty()) "" else ", ${FileRules.sizeText(entries.sumOf { it.byteSize })}"

/** "2 files aren’t on any page": who may delete them is told, nothing is deleted by itself. */
@Composable
private fun UnusedWarning(warned: List<FileEntry>, onReview: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier
            .padding(bottom = 16.dp)
            .fillMaxWidth()
            .background(colors.surfaceContainerHigh, RoundedCornerShape(16.dp))
            .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 12.dp)
            .testTag(FileTestTags.WARNING),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(FileSymbols.Warning, contentDescription = null, tint = colors.error, modifier = Modifier.size(24.dp))
        Column(Modifier.weight(1f)) {
            Text(
                if (warned.size == 1) "1 file isn’t on any page" else "${warned.size} files aren’t on any page",
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                color = colors.onSurface,
            )
            Text("${FileRules.sizeText(warned.sumOf { it.byteSize })} you can delete or keep", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
        TextButton(onClick = onReview) { Text("Review") }
    }
}

/** The filters (a connected button group, scrolling sideways when narrow) and the order. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun FilesTools(state: FilesPageState) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(ButtonGroupDefaults.ConnectedSpaceBetween)) {
            FilesFilter.entries.forEachIndexed { index, filter ->
                ToggleButton(
                    checked = state.filter == filter,
                    onCheckedChange = { state.filter = filter },
                    shapes = when (index) {
                        0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                        FilesFilter.entries.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                        else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                    },
                    colors = ToggleButtonDefaults.colors(
                        containerColor = colors.surfaceContainerHigh,
                        contentColor = colors.onSurfaceVariant,
                        checkedContainerColor = colors.secondary,
                        checkedContentColor = colors.onSecondary,
                    ),
                    modifier = Modifier.semantics { role = Role.RadioButton },
                ) { Text(filter.label, maxLines = 1) }
            }
        }
        Box {
            var isOpen by remember { mutableStateOf(false) }
            TextButton(onClick = { isOpen = true }, contentPadding = ButtonDefaults.TextButtonWithIconContentPadding, modifier = Modifier.testTag(FileTestTags.SORT).semantics { contentDescription = "Order: ${state.sort.name}" }) {
                Icon(FileSymbols.Sort, contentDescription = null, modifier = Modifier.size(ButtonDefaults.IconSize))
                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                Text(state.sort.name)
            }
            HikiMenu(expanded = isOpen, onDismissRequest = { isOpen = false }, placement = HikiMenuPlacement.BelowEndWithGap) {
                group {
                    FilesSort.entries.forEach { sort ->
                        item(text = sort.name, selected = state.sort == sort, onClick = {
                            state.sort = sort
                            isOpen = false
                        })
                    }
                }
            }
        }
    }
}

@Composable
private fun MissingList(controller: FilesController) {
    when (controller.listState) {
        FileListState.Offline -> FilesMessage("You’re offline", "The files show when you’re back.") { controller.reload() }
        FileListState.Failed -> FilesMessage("The files couldn’t be loaded", null) { controller.reload() }
        else -> Box(Modifier.fillMaxWidth().padding(vertical = 48.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
    }
}

/** An empty list: an icon, what there is to say, and "Try again" when that can help. */
@Composable
private fun FilesMessage(headline: String, detail: String?, onRetry: (() -> Unit)? = null) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.fillMaxWidth().padding(vertical = 48.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Icon(FileSymbols.FolderOpen, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(40.dp))
        Text(headline, style = MaterialTheme.typography.bodyLarge, color = colors.onSurface)
        if (detail != null) Text(detail, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        if (onRetry != null) TextButton(onClick = onRetry) { Text("Try again") }
    }
}

/** One file: tile, name, "size · uploader, day", the pages it is on, ⋮. A click opens its details. */
@Composable
private fun FileRow(controller: FilesController, entry: FileEntry, shape: RoundedCornerShape, isFirst: Boolean, hasUsageColumn: Boolean) {
    val colors = MaterialTheme.colorScheme
    val fileId = FileId(entry.id)
    val usage = if (entry.isOnNoPage) controller.unplacedText(entry) else controller.usageText(entry)
    val uploaded = listOfNotNull(controller.personOf(entry.uploaderUserId), controller.dayText(entry.uploadedAt)).joinToString(", ")
    var coordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val openDetails = {
        val bounds = coordinates?.takeIf { it.isAttached }?.boundsInWindow()
        controller.details = FileDetails(
            fileId, entry.name, pageId = null,
            anchor = bounds?.let { IntRect(it.left.toInt(), it.top.toInt(), it.right.toInt(), it.bottom.toInt()) } ?: IntRect.Zero,
        )
    }
    ListRow(
        shape = shape,
        isFirst = isFirst,
        isOpen = controller.details?.let { it.fileId == fileId && it.pageId == null } == true,
        onClick = openDetails,
        modifier = Modifier.onGloballyPositioned { coordinates = it }.testTag(FileTestTags.row(entry.id)),
    ) {
        FileTypeTile(FileType.of(entry.name))
        Column(Modifier.weight(1f)) {
            FileNameText(entry.name, MaterialTheme.typography.bodyLarge, colors.onSurface, Modifier.fillMaxWidth())
            Text(
                buildAnnotatedString {
                    val size = FileRules.sizeText(entry.byteSize)
                    if (hasUsageColumn) {
                        append("$size · $uploaded")
                    } else if (entry.warn) {
                        // What needs a decision comes first on a phone.
                        withStyle(SpanStyle(color = colors.error)) { append(usage) }
                        append(" · $size · $uploaded")
                    } else {
                        append("$size · $usage · $uploaded")
                    }
                },
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (hasUsageColumn) {
            val usageColor = if (entry.warn) colors.error else colors.onSurfaceVariant
            Row(Modifier.width(UsageColumnWidth), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Icon(
                    when {
                        !entry.isOnNoPage -> EditorSymbols.Description
                        entry.warn -> FileSymbols.Warning
                        else -> FileSymbols.Draft
                    },
                    contentDescription = null,
                    tint = usageColor,
                    modifier = Modifier.size(18.dp),
                )
                Text(usage, style = MaterialTheme.typography.bodyMedium, color = usageColor, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        FileRowMenu(controller, entry)
    }
}

/** ⋮ of a row: Download, Rename, Copy, Keep, and Delete… apart from them; only what the person may do. */
@Composable
private fun FileRowMenu(controller: FilesController, entry: FileEntry) {
    val fileId = FileId(entry.id)
    val saver = LocalFileSaver.current
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var isOpen by remember { mutableStateOf(false) }
    fun run(action: () -> Unit) {
        isOpen = false
        action()
    }
    Box {
        ShareIconButton(FileSymbols.MoreVert, "More for ${entry.name}", { isOpen = true }, Modifier.testTag(FileTestTags.more(entry.id)), size = 48.dp)
        HikiMenu(expanded = isOpen, onDismissRequest = { isOpen = false }, placement = HikiMenuPlacement.BelowEndWithGap, width = 216.dp) {
            group {
                if (saver != null) {
                    item(text = "Download", leadingIcon = menuIcon(FileSymbols.Download), onClick = {
                        run { controller.download(fileId, entry.name, pageId = null) { name, bytes -> saver.save(name, DOWNLOAD_TYPE, bytes) } }
                    })
                }
                if (entry.mayRename) item(text = "Rename", leadingIcon = menuIcon(FileSymbols.Edit), onClick = { run { controller.dialog = FileDialog.Rename(fileId, entry.name) } })
                item(text = "Copy", leadingIcon = menuIcon(FileSymbols.ContentCopy), onClick = {
                    run {
                        scope.launch {
                            writeClipboardText(clipboard, FileLinkSyntax.write(fileId, entry.name))
                            controller.say(COPIED)
                        }
                    }
                })
                if (entry.warn) item(text = "Keep", leadingIcon = menuIcon(FileSymbols.Bookmark), onClick = { run { controller.keep(fileId, entry.name) } })
            }
            if (entry.mayDelete) {
                group { item(text = "Delete…", leadingIcon = menuIcon(FileSymbols.Delete), danger = true, onClick = { run { controller.dialog = FileDialog.Delete(fileId, entry.name) } }) }
            }
        }
    }
}

/** A file uploaded here that the list doesn't have yet: its state, "Try again" and "Remove" when it failed. */
@Composable
private fun UploadRow(controller: FilesController, upload: UnlistedUpload, shape: RoundedCornerShape, isFirst: Boolean, isDropTarget: Boolean) {
    val colors = MaterialTheme.colorScheme
    val state = controller.stateOf(upload.fileId)
    val isBad = state == FileState.NotUploaded || state == FileState.WorkspaceFull
    ListRow(shape, isFirst, isOpen = false, onClick = null, modifier = Modifier.testTag(FileTestTags.row(upload.fileId.value))) {
        FileTypeTile(FileType.of(upload.name))
        Column(Modifier.weight(1f)) {
            FileNameText(upload.name, MaterialTheme.typography.bodyLarge, colors.onSurface, Modifier.fillMaxWidth())
            Text(
                when (state) {
                    FileState.Waiting -> "Waiting: you’re offline"
                    FileState.WorkspaceFull -> "The workspace is full"
                    FileState.NotUploaded -> "The upload didn’t finish"
                    else -> "Uploading…"
                },
                style = MaterialTheme.typography.bodyMedium,
                color = if (isBad) colors.error else colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        when {
            isBad -> {
                TextButton(onClick = controller::retry) { Text("Try again") }
                ShareIconButton(FileSymbols.Close, "Remove", { controller.dropUpload(upload.fileId) }, size = 48.dp)
            }
            state != FileState.Waiting && !isDropTarget -> CircularProgressIndicator(Modifier.padding(end = 12.dp).size(24.dp), strokeWidth = 3.dp)
        }
    }
}

/** The list's row: at least 72 dp, `surfaceContainerLow`, 2 dp from the one above. */
@Composable
private fun ListRow(
    shape: RoundedCornerShape,
    isFirst: Boolean,
    isOpen: Boolean,
    onClick: (() -> Unit)?,
    modifier: Modifier = Modifier,
    content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()
    val keyboardFocused = focusVisible(interactionSource)
    Row(
        Modifier
            .padding(top = if (isFirst) 0.dp else 2.dp)
            .then(modifier)
            .fillMaxWidth()
            .heightIn(min = 72.dp)
            .clip(shape)
            .background(if (isOpen || (onClick != null && isHovered)) colors.surfaceContainerHigh else colors.surfaceContainerLow)
            .border(2.dp, if (keyboardFocused) colors.secondary else Color.Transparent, shape)
            .focusIndicatorSemantics(keyboardFocused)
            .hoverable(interactionSource)
            .then(if (onClick != null) Modifier.clickable(interactionSource, indication = null, role = Role.Button, onClick = onClick) else Modifier)
            .padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        content = content,
    )
}

/**
 * Files dragged over and dropped on the content: the desktop's Compose drops and the web's DOM events (which come for
 * the whole window). [content] gets the modifier that takes the desktop's.
 */
@Composable
private fun FileDropEffect(mayDrop: Boolean, onHover: (Boolean) -> Unit, onDrop: (List<ImageFile>) -> Unit, content: @Composable (Modifier) -> Unit) {
    val currentMayDrop by rememberUpdatedState(mayDrop)
    val currentOnHover by rememberUpdatedState(onHover)
    val currentOnDrop by rememberUpdatedState(onDrop)
    DisposableEffect(Unit) {
        val remove = installImageEventListeners(object : ImageEventListener {
            override fun acceptsPaste(): Boolean = false

            override fun onPasteFiles(files: List<ImageFile>): Boolean = false

            override fun onDragOver(windowX: Float, windowY: Float): Boolean {
                currentOnHover(currentMayDrop)
                return currentMayDrop
            }

            override fun onDragEnd() = currentOnHover(false)

            override fun onDrop(windowX: Float, windowY: Float, files: List<ImageFile>) = currentOnDrop(files)
        })
        onDispose { remove() }
    }
    val target = remember {
        object : DragAndDropTarget {
            override fun onEntered(event: DragAndDropEvent) = currentOnHover(currentMayDrop)

            override fun onExited(event: DragAndDropEvent) = currentOnHover(false)

            override fun onEnded(event: DragAndDropEvent) = currentOnHover(false)

            override fun onDrop(event: DragAndDropEvent): Boolean {
                val files = droppedFiles(event)
                if (files.isEmpty()) return false
                currentOnDrop(files)
                return true
            }
        }
    }
    content(Modifier.dragAndDropTarget(shouldStartDragAndDrop = ::dragCarriesFiles, target = target))
}
