package io.hiki.app.shell

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.unit.max
import io.hiki.app.settings.LocalDevicePreferences
import io.hiki.app.settings.PageWidth
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hiki.app.data.toCore
import io.hiki.app.data.toSidebar
import io.hiki.app.editor.LinkablePage
import io.hiki.app.editor.PageEditing
import io.hiki.app.editor.PageEditor
import io.hiki.app.editor.PageEditorState
import io.hiki.app.editor.spelling.AttachPageSpelling
import io.hiki.app.editor.spelling.SpellingPanelMetrics
import io.hiki.app.editor.spelling.SpellingSheet
import io.hiki.app.editor.spelling.SpellingSidebar
import io.hiki.app.editor.PageTitleBottomSpacing
import io.hiki.app.editor.PageTitleText
import io.hiki.app.sidebar.PageId
import io.hiki.app.sidebar.SidebarNode
import io.hiki.app.theme.withThemeFontFamily
import io.hiki.app.outline.OutlineMetrics
import io.hiki.app.outline.OutlineMinimap
import io.hiki.app.outline.OutlineState
import io.hiki.app.outline.PageOutlineHost
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalDensity
import io.hiki.core.model.PageId as CorePageId
import kotlinx.coroutines.launch

private val BreadcrumbTextStyle = TextStyle(fontSize = 13.sp, lineHeight = 16.sp)

/**
 * The content area: breadcrumbs and title of the open page (as in the approved shell mockup) above the page's block
 * editor, whose header makes the title editable in place (docs/editor.md, "Page title"). Without [editing] (previews)
 * and while the editor loads, the same header shows the title as text, in the same place.
 */
@Composable
internal fun PageContent(
    editing: PageEditing?,
    pageId: PageId?,
    breadcrumbs: List<String>,
    title: String?,
    tree: List<SidebarNode>,
    onOpenPage: (PageId) -> Unit,
    onHistoryShortcut: (ShellShortcut) -> Boolean,
    modifier: Modifier = Modifier,
    horizontalPadding: Dp = 40.dp,
    topPadding: Dp = 24.dp,
    /** False when the breadcrumbs are shown in the content top bar instead ([ContentTopBar]). */
    showBreadcrumbs: Boolean = true,
    /** The shell's link to the page's outline (docs/ui-outline.md): the page registers its [OutlineState] there. */
    outlineHost: PageOutlineHost? = null,
    /** Wide windows: the outline's minimap at the pane's end, when the page column leaves room for it. */
    allowMinimap: Boolean = false,
    /** No Edit on the page: the editor's read-only mode (docs/comments.md: select, copy, comment; nothing changes). */
    readOnly: Boolean = false,
) {
    // Settings → Editing → Page width (the column centred, at least [horizontalPadding] on each side) and Appearance →
    // Page text size (a factor on the font scale, so every sp of the page grows; dp sizes stay).
    val preferences = LocalDevicePreferences.current
    val pageWidth = preferences?.editor?.settings?.collectAsState()?.value?.pageWidth ?: PageWidth.Full
    val textScale = preferences?.textSize?.collectAsState()?.value?.scale ?: 1f
    // The page's Iterations panel (docs/ui-iterations.md §3): beside the page from the comments panel's inline width,
    // else over it; phones show the full-screen list instead (CompactShell).
    val iterations = io.hiki.app.iterations.LocalShellIterations.current?.takeIf { controller -> pageId != null && controller.pageId?.value == pageId.value }
    BoxWithConstraints(modifier.fillMaxSize()) {
        val iterationsPanel = iterations != null && iterations.panelOpen && !iterations.phone
        // Spelling's sidebar (docs/ui-spelling.md): beside the page, over it when the page would get too narrow, on
        // phones a sheet at the bottom.
        val shellSpelling = LocalShellSpelling.current?.takeIf { it.panelOpen }
        val spelling = shellSpelling?.available()
        val spellingInline = maxWidth >= SpellingPanelMetrics.InlineMinWidth
        val iterationsInline = iterationsPanel && maxWidth >= io.hiki.app.comments.CommentsMetrics.PanelInlineMinWidth
        androidx.compose.foundation.layout.Row(Modifier.fillMaxSize()) {
            BoxWithConstraints(Modifier.weight(1f).fillMaxSize()) {
                val sidePadding = pageWidth.maxWidth?.let { columnWidth -> max(horizontalPadding, (maxWidth - columnWidth) / 2) } ?: horizontalPadding
                val area = PageArea(maxWidth, pageWidth.maxWidth, horizontalPadding, sidePadding)
                // The minimap needs the free space right of the column (docs/ui-outline.md §3); its panel the area's height less 16 dp.
                val minimapPanelHeight = (maxHeight - 16.dp).takeIf { allowMinimap && sidePadding >= OutlineMetrics.MinimapNeeds }
                io.hiki.app.settings.ProvideTextSize(textScale) {
                    PageContentColumn(
                        editing, pageId, breadcrumbs, title, tree, onOpenPage, onHistoryShortcut, Modifier.fillMaxSize(), area, topPadding, showBreadcrumbs,
                        outlineHost, minimapPanelHeight, readOnly,
                    )
                }
                // Over the page, the panel steps aside while an old view is on screen (it would cover the view's
                // restore actions) and comes back with the page; "Compare with…" picking shows it again.
                if (iterationsPanel && !iterationsInline && iterations != null && (iterations.screen == null || iterations.comparePick != null)) {
                    io.hiki.app.iterations.IterationsPanel(iterations, Modifier.align(Alignment.TopEnd), overlay = true)
                }
            }
            if (iterationsInline && iterations != null) io.hiki.app.iterations.IterationsPanel(iterations)
            if (spelling != null && spellingInline) SpellingSidebar(spelling, isFloating = false, onClose = { shellSpelling.close() }, onSettings = shellSpelling.openSettings)
        }
        if (spelling != null && !spellingInline) {
            if (maxWidth < PhoneWidth) {
                SpellingSheet(
                    spelling, maxHeight * SpellingPanelMetrics.SHEET_HEIGHT_FRACTION,
                    onClose = { returnFocus -> shellSpelling.close(returnFocus) }, onSettings = shellSpelling.openSettings, Modifier.align(Alignment.BottomCenter),
                )
            } else {
                SpellingSidebar(spelling, isFloating = true, onClose = { shellSpelling.close() }, onSettings = shellSpelling.openSettings, Modifier.align(Alignment.TopEnd))
            }
        }
    }
}

/**
 * The content area's width and the page column's: [sidePadding] centres the column without comments; with comments
 * beside the text the column moves left ([io.hiki.app.comments.commentsGeometry]).
 */
private class PageArea(val width: Dp, val columnMax: Dp?, val minSide: Dp, val sidePadding: Dp)

/**
 * Room kept at the pane's far end for the outline minimap (the page sets it while the minimap shows); the comments margin sits
 * between the column and it.
 */
internal val LocalOutlineReserve = androidx.compose.runtime.compositionLocalOf { 0.dp }

/** Phones: content narrower than this shows comment pills and a bottom sheet. */
private val PhoneWidth = 600.dp

/** The editor's text column (PageEditor's rows are at most this wide). */
private val TextColumnWidth = 720.dp

@Composable
private fun PageContentColumn(
    editing: PageEditing?,
    pageId: PageId?,
    breadcrumbs: List<String>,
    title: String?,
    tree: List<SidebarNode>,
    onOpenPage: (PageId) -> Unit,
    onHistoryShortcut: (ShellShortcut) -> Boolean,
    modifier: Modifier,
    area: PageArea,
    topPadding: Dp,
    showBreadcrumbs: Boolean,
    outlineHost: PageOutlineHost?,
    /** Non-null: the minimap is shown (when the page has an outline), its hover panel at most this high. */
    minimapPanelHeight: Dp?,
    readOnly: Boolean,
) {
    val horizontalPadding = area.sidePadding
    val header: @Composable () -> Unit = { PageHeader(breadcrumbs, title, showBreadcrumbs) }
    if (pageId == null || title == null || editing == null) {
        Column(modifier.fillMaxSize().padding(start = horizontalPadding, end = horizontalPadding, top = topPadding)) { header() }
        return
    }
    // Pages that are not in the trash: links to anything else render as broken.
    val linkablePages = remember(tree) { linkablePagesOf(tree) }
    val visibleTitles = remember(linkablePages) { linkablePages.associate { it.id to it.title } }
    // C3 (docs/canvas.md §5): the embed range picker shows a canvas source as its plane, one card picked.
    val canvasSourcePicker = remember(tree, editing, visibleTitles) {
        editing?.let { pageEditing ->
            io.hiki.app.canvas.AppCanvasSourcePicker(
                store = pageEditing.editorStore,
                canvasPage = { candidate -> io.hiki.app.sidebar.PageTreeEdits.find(tree, PageId(candidate.value))?.iconKey == io.hiki.app.icons.PageIcons.CANVAS_KEY },
                pageTitle = { linked -> visibleTitles[linked] },
            )
        }
    }
    androidx.compose.runtime.CompositionLocalProvider(io.hiki.app.embeds.LocalCanvasSourcePicker provides canvasSourcePicker) {
        key(pageId) {
            var editor by remember { mutableStateOf<PageEditorState?>(null) }
            val currentReadOnly = androidx.compose.runtime.rememberUpdatedState(readOnly)
            // Read only from the first frame on (the SideEffect below follows later changes of access).
            LaunchedEffect(Unit) { editor = editing.open(pageId.toCore()).also { opened -> opened.readOnly = currentReadOnly.value } }
            DisposableEffect(Unit) {
                onDispose { editor?.let(editing::close) }
            }
            val openEditor = editor
            if (openEditor != null) SideEffect { openEditor.readOnly = readOnly }
            val comments = rememberPageComments(pageId.toCore(), title)
            // Page links in comments: the `[[` menu's pages and the titles this viewer may see (roadmap "Link Pages from Comments").
            val currentOpenPage = androidx.compose.runtime.rememberUpdatedState(onOpenPage)
            val recentPageIds = openEditor?.recentPageIds.orEmpty()
            val commentLinkPages = remember(linkablePages, recentPageIds) {
                io.hiki.app.comments.CommentLinkPages(linkablePages, recentPageIds) { linked -> currentOpenPage.value(linked.toSidebar()) }
            }
            if (comments != null) SideEffect { comments.ownLinkPages = commentLinkPages }
            // A canvas page shows its plane instead of the column (docs/canvas.md §1, §6).
            val isCanvas = remember(tree, pageId) { io.hiki.app.sidebar.PageTreeEdits.find(tree, pageId)?.iconKey == io.hiki.app.icons.PageIcons.CANVAS_KEY }
            // An old iteration or a comparison replaces the page (docs/ui-iterations.md §4, §5); the live editor stays open.
            val iterations = io.hiki.app.iterations.LocalShellIterations.current?.takeIf { controller -> controller.pageId == pageId.toCore() }
            if (openEditor != null && iterations != null) {
                DisposableEffect(iterations, openEditor) {
                    iterations.liveEditor = openEditor
                    onDispose { if (iterations.liveEditor === openEditor) iterations.liveEditor = null }
                }
            }
            // Kept across the old view, so the page is where it was on the way back.
            val pageListState = remember(openEditor) { LazyListState() }
            // (An if-chain, not `return@key`: a return out of `key` compiled to an unloadable class, ClassFormatError.)
            if (openEditor != null && iterations != null && iterations.screen != null) {
                io.hiki.app.iterations.IterationScreenPane(
                    controller = iterations,
                    editing = editing,
                    pageId = pageId.toCore(),
                    sidePadding = horizontalPadding,
                    topPadding = topPadding,
                    phone = area.width < PhoneWidth,
                    onOpenPage = { linkedPageId -> onOpenPage(linkedPageId.toSidebar()) },
                    onHistoryShortcut = onHistoryShortcut,
                    pageTitle = { linkedPageId -> visibleTitles[linkedPageId] },
                    linkablePages = linkablePages,
                    modifier = modifier,
                )
            } else if (openEditor != null && isCanvas) {
                CanvasPage(editing, openEditor, comments, breadcrumbs, title, showBreadcrumbs, visibleTitles, linkablePages, onOpenPage, onHistoryShortcut, modifier)
            } else if (openEditor == null) {
                // Loading takes a few milliseconds: show the header only, no spinner.
                Column(modifier.fillMaxSize().padding(start = horizontalPadding, end = horizontalPadding, top = topPadding)) { header() }
            } else {
                val listState = pageListState
                val outlineScope = rememberCoroutineScope()
                val outline = remember(openEditor) { OutlineState(openEditor, listState, outlineScope) }
                val density = LocalDensity.current
                val reducedMotion = io.hiki.app.properties.LocalReducedMotion.current
                SideEffect {
                    outline.density = density
                    outline.reducedMotion = reducedMotion
                }
                LaunchedEffect(outline) { outline.releaseLockOnScroll() }
                AttachPageSpelling(openEditor)
                if (outlineHost != null) {
                    DisposableEffect(outline, outlineHost) {
                        outlineHost.attach(outline)
                        onDispose { outlineHost.detach(outline) }
                    }
                }
                val editorWithMinimap: @Composable (PaddingValues, io.hiki.app.comments.CommentsGeometry?) -> Unit = { contentPadding, layout ->
                    Box(Modifier.fillMaxSize()) {
                        PageEditor(
                            editor = openEditor,
                            pageTitle = { linkedPageId -> visibleTitles[linkedPageId] },
                            onOpenPage = { linkedPageId -> onOpenPage(linkedPageId.toSidebar()) },
                            onHistoryShortcut = onHistoryShortcut,
                            linkablePages = linkablePages,
                            storedTitle = title,
                            contentPadding = contentPadding,
                            modifier = Modifier.fillMaxSize(),
                            header = { PageBreadcrumbs(breadcrumbs, showBreadcrumbs) },
                            listState = listState,
                            comments = comments,
                            commentsLayout = layout,
                        )
                        if (minimapPanelHeight != null && outline.isShown) {
                            // The page area less the lane's 24 dp margins (minimapPanelHeight is that area less 16 dp).
                            val maxLaneHeight = minimapPanelHeight + 16.dp - OutlineMetrics.LaneOuterMargin * 2
                            // Centred at the pane's end, at least 24 dp from the top and bottom (the comments margin
                            // sits between the column and this lane).
                            Box(
                                Modifier.fillMaxSize().padding(top = OutlineMetrics.LaneOuterMargin, bottom = OutlineMetrics.LaneOuterMargin, end = OutlineMetrics.LaneEndInset),
                                contentAlignment = Alignment.CenterEnd,
                            ) {
                                OutlineMinimap(outline, minimapPanelHeight, laneMaxHeight = maxLaneHeight)
                            }
                        }
                    }
                }
                if (comments == null) {
                    Box(modifier) { editorWithMinimap(PaddingValues(start = horizontalPadding, end = horizontalPadding, top = topPadding, bottom = 24.dp), null) }
                } else {
                    // The comments margin sits between the column and the minimap's lane (docs/comments.md §3).
                    val reserve = if (minimapPanelHeight != null && outline.isShown) OutlineMetrics.MinimapNeeds else 0.dp
                    androidx.compose.runtime.CompositionLocalProvider(LocalOutlineReserve provides reserve) {
                        CommentedPage(comments, area, topPadding, modifier, editorWithMinimap)
                    }
                }
            }
        }
    }
}

/**
 * A canvas page (docs/canvas.md §6): its path and title in a slim header row, then the plane filling the content area.
 * The page's editor (opened as for any page) edits the cards' text and holds the page's undo history.
 */
@Composable
private fun CanvasPage(
    editing: PageEditing,
    editor: PageEditorState,
    comments: io.hiki.app.comments.PageComments?,
    breadcrumbs: List<String>,
    title: String,
    showBreadcrumbs: Boolean,
    visibleTitles: Map<CorePageId, String>,
    linkablePages: List<io.hiki.app.editor.LinkablePage>,
    onOpenPage: (PageId) -> Unit,
    onHistoryShortcut: (ShellShortcut) -> Boolean,
    modifier: Modifier,
) {
    val host = remember(editor, comments, editing.images, linkablePages) {
        io.hiki.app.canvas.CanvasHost(
            editor = editor,
            store = editing.editorStore,
            comments = comments,
            pageTitle = { linked -> visibleTitles[linked] },
            linkablePages = linkablePages,
            onOpenPage = { linked -> onOpenPage(linked.toSidebar()) },
            onHistoryShortcut = onHistoryShortcut,
            images = editing.images,
            onFocused = { editing.historyArea = io.hiki.app.editor.HistoryArea.Editor },
        )
    }
    Column(modifier.fillMaxSize()) {
        androidx.compose.foundation.layout.Row(
            Modifier.padding(start = 24.dp, end = 24.dp, top = 12.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            androidx.compose.material3.Icon(io.hiki.app.icons.CanvasSymbols.DashboardCustomize, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.padding(start = 8.dp))
            Column {
                if (showBreadcrumbs && breadcrumbs.size > 1) {
                    Text(breadcrumbs.dropLast(1).joinToString(" / "), style = BreadcrumbTextStyle.withThemeFontFamily(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                // The title font (user 2026-12-05): the font theme's title family and weight, at the Title Large role.
                val canvasTitleStyle = io.hiki.app.fonts.LocalThemeFonts.current?.let { fonts -> fonts.headingStyle(MaterialTheme.typography.titleLarge, fonts.weights.pageTitle) }
                    ?: MaterialTheme.typography.titleLarge.copy(fontFamily = io.hiki.app.editor.pageTitleTextStyle().fontFamily, fontWeight = io.hiki.app.editor.pageTitleTextStyle().fontWeight)
                Text(
                    PageTitleText.displayed(title).ifEmpty { PageTitleText.UNTITLED },
                    style = canvasTitleStyle,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.testTag("canvas-page-title"),
                )
            }
        }
        io.hiki.app.canvas.CanvasScreen(host, Modifier.weight(1f).fillMaxSize())
    }
}

/**
 * The page's comments while it shows: from the workspace's [io.hiki.app.comments.LocalCommentsRepository] (none: no
 * comments UI), registered with the shell for the top bar's button.
 */
@Composable
private fun rememberPageComments(pageId: CorePageId, title: String): io.hiki.app.comments.PageComments? {
    val repository = io.hiki.app.comments.LocalCommentsRepository.current ?: return null
    val snackbars = io.hiki.app.ui.snackbar.LocalHikiSnackbars.current
    val clipboard = androidx.compose.ui.platform.LocalClipboard.current
    val scope = androidx.compose.runtime.rememberCoroutineScope()
    val currentTitle = androidx.compose.runtime.rememberUpdatedState(title)
    val comments = remember(repository, pageId) {
        io.hiki.app.comments.PageComments(
            pageId = pageId,
            repository = repository,
            scope = scope,
            messages = { message, action, onAction -> snackbars?.post(message, action, onAction) },
            copyText = { text -> scope.launch { io.hiki.app.platform.writeClipboardText(clipboard, text) } },
            pageTitle = { PageTitleText.displayed(currentTitle.value).ifEmpty { PageTitleText.UNTITLED } },
        )
    }
    LaunchedEffect(comments) { comments.collect() }
    val shell = io.hiki.app.comments.LocalShellComments.current
    if (shell != null) {
        DisposableEffect(shell, comments) {
            shell.current = comments
            onDispose { if (shell.current === comments) shell.current = null }
        }
    }
    return comments
}

/**
 * A page with comments (docs/comments.md §3): the editor with the column moved for the margin, the side panel (inline
 * from [io.hiki.app.comments.CommentsMetrics.PanelInlineMinWidth], else over the page), the phone sheet and the
 * share-or-remove dialog of the @ menu.
 */
@Composable
private fun CommentedPage(
    comments: io.hiki.app.comments.PageComments,
    area: PageArea,
    topPadding: Dp,
    modifier: Modifier,
    content: @Composable (PaddingValues, io.hiki.app.comments.CommentsGeometry) -> Unit,
) {
    val shell = io.hiki.app.comments.LocalShellComments.current
    val panelOpen = shell?.panelOpen == true
    val inline = io.hiki.app.comments.LocalInlineComments.current?.inline?.collectAsState()?.value ?: io.hiki.app.comments.InlineComments.Beside
    val phone = area.width < PhoneWidth
    val panelInline = panelOpen && !phone && area.width >= io.hiki.app.comments.CommentsMetrics.PanelInlineMinWidth
    val pageWidth = if (panelInline) area.width - io.hiki.app.comments.CommentsMetrics.PanelWidth else area.width
    val reserve = LocalOutlineReserve.current
    // The column moves for the margin only while the page has threads beside its text (or one is being started).
    val draftOnBlock = comments.draft?.target.let { it is io.hiki.app.comments.CommentTarget.Block || it is io.hiki.app.comments.CommentTarget.Text }
    val beside = comments.placedThreads.isNotEmpty() || draftOnBlock
    val layout = io.hiki.app.comments.commentsGeometry(
        width = pageWidth,
        columnMax = minOf(area.columnMax ?: TextColumnWidth, TextColumnWidth),
        minSide = area.minSide,
        inline = inline,
        phone = phone,
        panelOpen = panelOpen,
        endReserve = reserve,
    )
    val padding = if (beside && layout.lane == io.hiki.app.comments.CommentsLane.Cards || beside && layout.lane == io.hiki.app.comments.CommentsLane.Badges) {
        PaddingValues(start = layout.start, end = layout.end, top = topPadding, bottom = 24.dp)
    } else {
        val side = if (panelInline) max(area.minSide, (pageWidth - (area.columnMax ?: (pageWidth - area.minSide * 2))) / 2) else area.sidePadding
        PaddingValues(start = side, end = side, top = topPadding, bottom = 24.dp)
    }
    // Phones: the top bar's 💬 opens every thread in the sheet instead of the panel.
    if (phone && panelOpen && shell != null) {
        LaunchedEffect(Unit) {
            comments.sheet = io.hiki.app.comments.CommentsSheet.All
            shell.panelOpen = false
        }
    }
    androidx.compose.foundation.layout.Row(modifier.fillMaxSize()) {
        androidx.compose.foundation.layout.Box(Modifier.weight(1f).fillMaxSize()) {
            androidx.compose.runtime.CompositionLocalProvider(io.hiki.app.editor.LocalMentionSelf provides comments.rights?.me?.value) {
                content(padding, layout)
            }
            if (panelOpen && !panelInline && !phone && shell != null) {
                io.hiki.app.comments.CommentsPanel(
                    comments,
                    onClose = { shell.panelOpen = false },
                    overlay = true,
                    modifier = Modifier.align(androidx.compose.ui.Alignment.TopEnd),
                )
            }
        }
        if (panelInline && shell != null) io.hiki.app.comments.CommentsPanel(comments, onClose = { shell.panelOpen = false })
    }
    io.hiki.app.comments.CommentsBottomSheet(comments)
    comments.mentionShare?.let { request -> io.hiki.app.comments.MentionShareDialog(request) }
}

/** The header without an editor: breadcrumbs and the title as text, where the editor's inline title will be. */
@Composable
private fun PageHeader(breadcrumbs: List<String>, title: String?, showBreadcrumbs: Boolean) {
    val colorScheme = MaterialTheme.colorScheme
    val titleStyle = io.hiki.app.editor.pageTitleTextStyle()
    Column {
        if (title == null) {
            Text("No page open", style = titleStyle, color = colorScheme.onSurfaceVariant)
            return@Column
        }
        PageBreadcrumbs(breadcrumbs, showBreadcrumbs)
        // "Untitled" looks like the inline title's placeholder, so nothing changes when the editor has loaded.
        val displayed = PageTitleText.displayed(title)
        if (displayed.isEmpty()) {
            Text(text = PageTitleText.UNTITLED, style = titleStyle, color = colorScheme.onSurfaceVariant)
        } else {
            Text(text = displayed, style = titleStyle, color = colorScheme.onSurface)
        }
        Spacer(Modifier.height(PageTitleBottomSpacing))
    }
}

/** The path to the open page above its title (unless the content top bar shows it). */
@Composable
private fun PageBreadcrumbs(breadcrumbs: List<String>, showBreadcrumbs: Boolean) {
    if (!showBreadcrumbs) return
    Text(
        text = breadcrumbs.joinToString(" / "),
        style = BreadcrumbTextStyle.withThemeFontFamily(),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
    Spacer(Modifier.height(8.dp))
}

/** Pages a link can point to: every page of the tree (not in the trash), in tree order. */
internal fun linkablePagesOf(tree: List<SidebarNode>): List<LinkablePage> =
    ArrayList<LinkablePage>().also { collectPages(tree, emptyList(), emptyList(), it) }

/** Every page of the tree with its title and ancestors, in tree order (depth first). */
private fun collectPages(
    nodes: List<SidebarNode>,
    ancestorIds: List<CorePageId>,
    path: List<String>,
    into: MutableList<LinkablePage>,
) {
    for (node in nodes) {
        val pageId = node.id.toCore()
        into.add(LinkablePage(pageId, node.title, ancestorIds, path))
        collectPages(node.children, ancestorIds + pageId, path + node.title, into)
    }
}
