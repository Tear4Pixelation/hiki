package io.hiki.app.editor

import io.hiki.app.icons.SearchSymbols
import io.hiki.app.comments.CommentsLayer
import io.hiki.app.settings.LocalDevicePreferences
import androidx.compose.runtime.collectAsState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.interaction.DragInteraction
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import io.hiki.app.platform.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.AwaitPointerEventScope
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isCtrlPressed as isPointerCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed as isPointerMetaPressed
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isShiftPressed as isPointerShiftPressed
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.LocalPinnableContainer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.foundation.draganddrop.dragAndDropTarget
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import io.hiki.app.platform.PointerScrollbar
import io.hiki.app.platform.writeClipboardText
import io.hiki.app.ui.LocalPopoverKeyGuard
import io.hiki.app.ui.PopoverKeyGuard
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import io.hiki.app.properties.PagePropertiesSection
import io.hiki.app.platform.installBackspaceInterceptor
import io.hiki.app.platform.primaryInputKind
import io.hiki.app.platform.holdKeyboardForTap
import io.hiki.app.platform.imeDebugEnabled
import io.hiki.app.platform.imeDebugLog
import io.hiki.app.platform.showsKeyboardFromTap
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import io.hiki.app.shell.ShellShortcut
import io.hiki.app.shell.shellShortcutFor
import io.hiki.app.sidebar.InputKind
import io.hiki.app.ui.menu.HikiContextMenuPopup
import io.hiki.app.ui.menu.HikiContextMenuState
import io.hiki.app.ui.menu.MenuAvoidLine
import io.hiki.app.ui.menu.consumeSecondaryPresses
import io.hiki.app.ui.menu.isContextMenuKey
import io.hiki.app.ui.menu.rememberPasteAvailability
import io.hiki.app.ui.snackbar.LocalHikiSnackbarPlacement
import io.hiki.app.ui.snackbar.LocalHikiSnackbars
import io.hiki.app.ui.menu.ContextMenuGroups
import io.hiki.storage.SubmitResult
import io.hiki.core.editing.Caret
import io.hiki.core.editing.InlineFormat
import io.hiki.core.markdown.BlockKind
import io.hiki.core.editing.MathBlockBody
import io.hiki.core.markdown.BlockSyntax
import io.hiki.core.markdown.TableMarkdown
import io.hiki.core.markdown.DisplayProjection
import io.hiki.core.markdown.InlineParser
import io.hiki.core.markdown.InlineStyle
import io.hiki.core.markdown.TextRange
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import io.hiki.app.editor.find.openFor
import io.hiki.app.editor.spelling.PageSpellingFeed
import io.hiki.app.editor.spelling.SpellMistake
import io.hiki.app.editor.spelling.SpellingOverlay
import io.hiki.app.editor.spelling.mistake
import io.hiki.app.editor.spelling.rememberSpellCorrections
import io.hiki.app.editor.spelling.rememberSpellMarks
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** Items before the first block in the editor's list (the page header). */
internal const val HEADER_ITEM_COUNT = 1

/** Below the page title: 20 dp to the first line of text, as in the mockup (blocks have 3 dp padding of their own). */
internal val PageTitleBottomSpacing = 17.dp

/** Below the properties container: 24 dp to the first line of text (spec), minus the blocks' own 3 dp padding. */
private val PropertiesBottomSpacing = 21.dp

/** Width of the text column (the formatting-bar mockup's page width). */
private val ContentMaxWidth = 720.dp

/** Horizontal room for a bullet, number or checkbox; one list indentation level is as wide. */
private val GutterWidth = 24.dp
private val IndentStep = 24.dp
/** A math block's source box and hover background outside callouts (inside: [nestedBlockCorner]). */
private val MathBlockCorner = 8.dp

/** Pointer distance from the list's top or bottom edge at which a drag-select scrolls. */
private val AutoScrollEdge = 32.dp

/** The block handle's drop line (proposed): 3 dp `primary`, as the database's column drag. */
private val DropLineThickness = 3.dp

/** Files dragged in from outside: the approved images mockup's drop line. */
private val ImageDropLineThickness = 4.dp

/** The block handle beside an image block: level with the picture's top (its 12 dp spacing above). */
private val ImageHandleTop = 12.dp

/** A database's drop line sits in the spacing around its container (20 dp above, 24 dp below). */
private val DatabaseDropInsetTop = 10.dp
private val DatabaseDropInsetBottom = 12.dp

/** The block being dragged by its handle stays in place, dimmed (proposed). */
private const val LiftedBlockAlpha = 0.4f

/** Set once a long press opened a menu: the rest of that touch is swallowed. */
private class GestureSwallow {
    var active = false
}

internal val KeyEvent.isPrimaryModifierPressed: Boolean get() = isCtrlPressed || isMetaPressed

/** Which of the editor's two fields should take focus once it is composed. */
private class FocusWish {
    var blockField = false

    /** Whether an active block's field is composed (requesting focus on a detached requester only logs a warning). */
    var blockFieldAttached = false
}

/**
 * The block editor of one page (docs/editor.md): a lazy list of blocks below [header]. The active block is a text
 * field showing raw Markdown with dimmed markers; the others are formatted text. [pageTitle] gives the current
 * title of a linked page (null: broken link); [onOpenPage] opens one (Ctrl/Cmd+click); [onHistoryShortcut] runs
 * undo/redo through the shell, which routes them to this page's history.
 */
@Composable
fun PageEditor(
    editor: PageEditorState,
    pageTitle: (PageId) -> String?,
    onOpenPage: (PageId) -> Unit,
    onHistoryShortcut: (ShellShortcut) -> Boolean,
    contentPadding: PaddingValues,
    /** Pages the formatting bar's link picker offers. */
    linkablePages: List<LinkablePage>,
    /** The page's title as the page tree has it; the inline title follows it unless the user's own text is pending. */
    storedTitle: String,
    modifier: Modifier = Modifier,
    /** Above the inline title (the breadcrumbs); a type's description has no title, so this is all its header. */
    header: @Composable () -> Unit,
    /**
     * Hosting the editor in a larger scrolling screen (a type's description, ui-types.md T1): the screen's content is
     * [header] and [footer], items of this one list around the blocks. [listState] lets the host scroll it; null: the
     * editor's own. [endSpacing]: the click-to-continue area below the last block. [placeholder]: shown while the
     * only block is empty.
     */
    footer: (@Composable () -> Unit)? = null,
    listState: LazyListState? = null,
    endSpacing: Dp = 240.dp,
    placeholder: String? = null,
    /**
     * The page's comments (docs/comments.md): the title's 💬 and the discussion, the margin, tints, the menus' and the
     * bar's Comment, Ctrl/⌘+Shift+M and Ctrl+Alt+M. [commentsLayout] says how threads show beside the column.
     */
    comments: io.hiki.app.comments.PageComments? = null,
    commentsLayout: io.hiki.app.comments.CommentsGeometry? = null,
    /**
     * Select mode's toolbar in place of the page's own (the embed range picker's "Blocks 3–6 · Embed"); null: the
     * select toolbar of select-blocks.md §2.
     */
    selectToolbar: (@Composable BoxScope.(io.hiki.app.editor.select.BlockSelectState) -> Unit)? = null,
    /**
     * False: no inline title (and no properties or discussion under it), only [header] above the blocks. The embed
     * range picker shows the source's blocks alone: the title isn't a block and can't be picked (embeds review round 1).
     */
    showTitle: Boolean = true,
) {
    // Focusable popovers over this editor claim its keys (io.hiki.app.ui.PopoverKeyGuard).
    val popoverKeys = remember(editor) { PopoverKeyGuard() }
    CompositionLocalProvider(LocalPopoverKeyGuard provides popoverKeys) {
        PageEditorBody(
            editor = editor,
            pageTitle = pageTitle,
            onOpenPage = onOpenPage,
            onHistoryShortcut = onHistoryShortcut,
            contentPadding = contentPadding,
            linkablePages = linkablePages,
            storedTitle = storedTitle,
            modifier = modifier,
            header = header,
            footer = footer,
            listState = listState,
            endSpacing = endSpacing,
            placeholder = placeholder,
            comments = comments,
            commentsLayout = commentsLayout,
            selectToolbar = selectToolbar,
            showTitle = showTitle,
        )
    }
}

@Composable
private fun PageEditorBody(    editor: PageEditorState,
    pageTitle: (PageId) -> String?,
    onOpenPage: (PageId) -> Unit,
    onHistoryShortcut: (ShellShortcut) -> Boolean,
    contentPadding: PaddingValues,
    /** Pages the formatting bar's link picker offers. */
    linkablePages: List<LinkablePage>,
    /** The page's title as the page tree has it; the inline title follows it unless the user's own text is pending. */
    storedTitle: String,
    modifier: Modifier = Modifier,
    /** Above the inline title (the breadcrumbs); a type's description has no title, so this is all its header. */
    header: @Composable () -> Unit,
    /**
     * Hosting the editor in a larger scrolling screen (a type's description, ui-types.md T1): the screen's content is
     * [header] and [footer], items of this one list around the blocks. [listState] lets the host scroll it; null: the
     * editor's own. [endSpacing]: the click-to-continue area below the last block. [placeholder]: shown while the
     * only block is empty.
     */
    footer: (@Composable () -> Unit)? = null,
    listState: LazyListState? = null,
    endSpacing: Dp = 240.dp,
    placeholder: String? = null,
    /**
     * The page's comments (docs/comments.md): the title's 💬 and the discussion, the margin, tints, the menus' and the
     * bar's Comment, Ctrl/⌘+Shift+M and Ctrl+Alt+M. [commentsLayout] says how threads show beside the column.
     */
    comments: io.hiki.app.comments.PageComments? = null,
    commentsLayout: io.hiki.app.comments.CommentsGeometry? = null,
    /**
     * Select mode's toolbar in place of the page's own (the embed range picker's "Blocks 3–6 · Embed"); null: the
     * select toolbar of select-blocks.md §2.
     */
    selectToolbar: (@Composable BoxScope.(io.hiki.app.editor.select.BlockSelectState) -> Unit)? = null,
    /**
     * False: no inline title (and no properties or discussion under it), only [header] above the blocks. The embed
     * range picker shows the source's blocks alone: the title isn't a block and can't be picked (embeds review round 1).
     */
    showTitle: Boolean = true,
) {
    val popoverKeys = LocalPopoverKeyGuard.current
    val styles = rememberMarkdownStyles()
    // Settings → Editing: the device's editor preferences, read by the editor's input logic.
    val editorSettings = LocalDevicePreferences.current?.editor?.settings?.collectAsState()?.value
    if (editorSettings != null) SideEffect { editor.settings = editorSettings }
    @Suppress("NAME_SHADOWING")
    val listState = listState ?: remember(editor) { LazyListState() }
    val geometry = remember(editor) { EditorGeometry() }
    val blockFocus = remember { FocusRequester() }
    val selectionFocus = remember { FocusRequester() }
    val focusWish = remember(editor) { FocusWish() }
    val titleFocus = remember { FocusRequester() }
    val titleFocusWish = remember(editor) { TitleFocusWish() }
    val coroutineScope = rememberCoroutineScope()
    val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
    var listCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    // A margin of body lines kept below the caret while keys move it down (CaretAutoScroll).
    val caretAutoScroll = remember(editor, geometry, listState) { CaretAutoScroll(coroutineScope, editor, geometry, listState) }
    // In-page find & replace (docs/ui-find-replace.md): the core's state behind the bar, reachable by the shell's
    // shortcuts and the palette through editor.findBar while this editor is shown.
    val devicePreferences = LocalDevicePreferences.current
    // The context reads editor.embeds at each search: embeds attached later are found too (see the refresh below).
    val findContext = remember(editor) { io.hiki.app.editor.find.PageFindContext.of(editor) }
    val findBar = remember(editor) {
        io.hiki.app.editor.find.FindBarState(
            io.hiki.app.editor.find.FindReplaceState(
                target = io.hiki.app.editor.find.PageEditorFindTarget(editor),
                context = findContext,
                scopeStore = devicePreferences?.let { io.hiki.app.editor.find.DevicePreferencesFindScopeStore(it) } ?: io.hiki.app.editor.find.InMemoryFindScopeStore(),
                memory = io.hiki.app.editor.find.windowFindMemory,
            ),
        )
    }
    DisposableEffect(editor, findBar) {
        editor.findBar = findBar
        // Navigating to another page closes the bar (§1); the query stays for the next Ctrl+F.
        onDispose {
            findBar.close(restoreFocus = false)
            if (editor.findBar === findBar) editor.findBar = null
        }
    }
    // A Ctrl+K "In content" hit on this page (§7, Q9): the bar opens with its query, at that hit.
    LaunchedEffect(findBar) {
        snapshotFlow { io.hiki.app.editor.find.FindSeedRequests.peek(editor.pageId) }.collect { request ->
            if (request == null) return@collect
            io.hiki.app.editor.find.FindSeedRequests.take(editor.pageId)
            // Once the page's blocks are laid out (a page just opened).
            withFrameNanos { }
            findBar.openFor(request)
        }
    }
    // A click on a highlighted match puts the caret there (a normal click) and makes it the current match (§1).
    LaunchedEffect(findBar) {
        snapshotFlow { if (findBar.isOpen && !findBar.hasFocus) editor.caret else null }.collect { caret ->
            if (caret == null) return@collect
            val find = findBar.find
            val clicked = find.matches.firstOrNull { match ->
                match.key == io.hiki.core.find.FindUnitKey.Block(caret.blockId) &&
                    find.rawRangeOf(match)?.let { range -> caret.offset >= range.start && caret.offset <= range.end } == true
            }
            if (clicked != null && clicked != find.current) find.select(clicked)
        }
    }
    // The core doesn't re-search by itself: after the page changes (typing, commands, remote edits), debounced 100 ms (§6.4).
    LaunchedEffect(findBar) {
        snapshotFlow {
            if (!findBar.isOpen) return@snapshotFlow null
            // Embeds attaching or their sources resolving (or changing) count as page changes too (§3.2).
            val embedded = editor.embeds?.let { _ ->
                editor.blocks.filter { io.hiki.core.embeds.EmbedConfigCodec.isEmbedText(it.text) }
                    .map { block -> findContext.embedded(block)?.blocks?.map { it.text } }
            }
            listOf(editor.blocks, editor.blockField.text.toString(), editor.titleField.text.toString(), editor.embeds, embedded)
        }
            .collectLatest { page ->
                if (page == null) return@collectLatest
                delay(FIND_REFRESH_DEBOUNCE_MILLIS)
                findBar.find.refresh()
            }
    }
    run {
        val bodyLineHeight = styles.textStyleFor(io.hiki.core.markdown.BlockKind.Paragraph).lineHeight
        val lineHeightPx = with(LocalDensity.current) { if (bodyLineHeight.isSp) bodyLineHeight.toPx() else 24.dp.toPx() }
        val reducedMotion = io.hiki.app.properties.LocalReducedMotion.current
        val scrollSpec = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
        SideEffect {
            caretAutoScroll.margin = CARET_MARGIN_LINES * lineHeightPx
            caretAutoScroll.animationSpec = if (reducedMotion) null else scrollSpec
        }
    }
    // Pages dragged from the sidebar and dropped here become links where they were dropped (ui-sidebar.md).
    androidx.compose.runtime.DisposableEffect(editor, geometry) {
        val drop: (Offset, List<Pair<io.hiki.core.model.PageId, String>>) -> Boolean = { windowPosition, pages ->
            val list = listCoordinates?.takeIf { it.isAttached }
            val caret = list?.let { geometry.caretAt(it.windowToLocal(windowPosition), it) }
            if (caret != null) editor.insertPageLinks(caret, pages)
            caret != null
        }
        editor.pageLinkDrop = drop
        onDispose { if (editor.pageLinkDrop === drop) editor.pageLinkDrop = null }
    }
    // Hiki's context menu (EditorContextMenu.kt): right-click on the blocks, Shift+F10 / the context-menu key.
    val contextMenu = remember(editor) { HikiContextMenuState() }
    val pasteAvailability = rememberPasteAvailability()
    val clipboard = LocalClipboard.current
    // The context menu's "Link…" opens the formatting bar's page picker where the context menu was.
    var linkPickerPosition by remember(editor) { mutableStateOf<Offset?>(null) }
    // The database block the open menu is for (its own menu: Add block above, Delete database); null: the editor's.
    var menuDatabase by remember(editor) { mutableStateOf<BlockId?>(null) }
    // The text block whose handle opened the menu (Turn into, Add block above for it; the caret stays); null: not a handle.
    var menuHandleBlock by remember(editor) { mutableStateOf<BlockId?>(null) }
    // Where each composed database block is (in the window), for a right-click or long press on it.
    val databaseRows = remember(editor) { mutableMapOf<BlockId, LayoutCoordinates>() }
    // The page's table blocks (docs/ui-tables.md): their editing state, and where each composed one is.
    val tables = remember(editor) { TableBlockStates() }
    val tableRows = remember(editor) { mutableMapOf<BlockId, LayoutCoordinates>() }
    // The list items around the blocks (breadcrumbs, title, properties, page discussion; a footer): their presses are
    // theirs, never a drag selection or a menu of the nearest block.
    val chromeRows = remember(editor) { mutableMapOf<String, LayoutCoordinates>() }
    // Spelling and grammar (docs/ui-spelling.md): null where the page isn't checked.
    val corrections = rememberSpellCorrections(editor, geometry, tables, listState, coroutineScope)
    // The marked word the open menu was opened on: its corrections come first.
    var menuMistake by remember(editor) { mutableStateOf<SpellMistake?>(null) }
    // The open menu is a table's (its cell, row, column or block menu): these groups; null: the editor's own.
    var menuTableGroups by remember(editor) { mutableStateOf<(() -> ContextMenuGroups)?>(null) }
    var menuTableState by remember(editor) { mutableStateOf<TableBlockState?>(null) }
    val blockDrag = remember(editor) { BlockDragState() }
    val longPressSwallow = remember(editor) { GestureSwallow() }
    val snackbars = LocalHikiSnackbars.current
    // Image blocks (docs/images.md): the workspace's files (a stand-in that shows "Image not found" where the editor
    // has none: then nothing inserts images), the platform's picker and clipboard, the insertion flow and its dialogs.
    val pageImages = editor.images
    val shownImages = pageImages ?: remember(editor) { io.hiki.app.images.PageImages(io.hiki.storage.files.InMemoryPageFiles()) }
    // The sizes of the page's images, asked for once it opens: blocks lay out at their final size before the pictures
    // load, so none grows (and pushes the page) when it scrolls into view or loads above it.
    val imageFileIds by remember(editor) {
        androidx.compose.runtime.derivedStateOf {
            editor.blocks.mapNotNullTo(LinkedHashSet()) { block ->
                if ("](hiki:file/" !in block.text) return@mapNotNullTo null
                (io.hiki.core.markdown.ImageMarkdown.parse(block.text)?.target as? io.hiki.core.markdown.ImageTarget.File)?.id
            }
        }
    }
    LaunchedEffect(shownImages, editor.pageId, imageFileIds) {
        if (imageFileIds.isNotEmpty()) shownImages.prefetchDimensions(editor.pageId, imageFileIds)
    }
    val imagePlatform = io.hiki.app.images.rememberImagePlatform()
    val imageInsertion = remember(editor, shownImages) {
        io.hiki.app.images.ImageInsertion(editor, shownImages, coroutineScope) { message ->
            coroutineScope.launch { snackbars?.show(message, null) }
        }
    }
    // Only an editor with the workspace's files takes pasted, dropped or picked images.
    val insertsImages = pageImages != null && !editor.isTypeDescription && !editor.readOnly
    // Files of any other type go in as chips (docs/ui-files.md "Adding").
    val pageFiles = editor.files
    val fileInsertion = pageFiles?.let { controller ->
        remember(editor, controller, imageInsertion, insertsImages) {
            io.hiki.app.files.FileInsertion(controller, imageInsertion.takeIf { insertsImages }, imagePlatform, coroutineScope)
        }
    }
    val takesFiles = insertsImages || (fileInsertion != null && editor.takesFiles)
    if (pageFiles != null) {
        ShowsFileChips(pageFiles, editor.pageId) { editor.blocks.map { it.text } }
        // Their popover and dialogs are drawn over the app, outside this editor: its keys rest meanwhile.
        if (pageFiles.details != null || pageFiles.dialog != null) io.hiki.app.ui.ClaimEditorKeys()
    }
    // Where each composed image block is (for presses: it handles its own), and its menu (for its handle).
    val imageRows = remember(editor) { mutableMapOf<BlockId, LayoutCoordinates>() }
    // Embed cards (docs/embeds.md §5): clicks inside are the card's (a caret in the source's blocks, its actions).
    val embedRows = remember(editor) { mutableMapOf<BlockId, LayoutCoordinates>() }
    val imageMenus = remember(editor) { mutableMapOf<BlockId, () -> ContextMenuGroups>() }
    // Files dragged over the page: the slot they would drop into, or the `/image` placeholder under them.
    var imageDropSlot by remember(editor) { mutableStateOf<Int?>(null) }
    var imageDropOnPlaceholder by remember(editor) { mutableStateOf(false) }

    /** Delete database: only the block goes (its pages stay); a snackbar offers Undo while it is the newest step. */
    fun deleteDatabase(blockId: BlockId) {
        val deferred = editor.removeDatabaseBlock(blockId) ?: return
        coroutineScope.launch {
            val result = deferred.await() as? SubmitResult.Committed ?: return@launch
            if (snackbars?.show("Deleted database. Its pages stay.", "Undo") == true) {
                snackbars.runHistoryStep { editor.undoIfNewest(result.operation.operationId) }
            }
        }
    }
    /** Delete block (the block menus): one undo step; a snackbar offers Undo while it is the newest step. */
    fun deleteBlock(blockId: BlockId) {
        val deferred = editor.deleteBlock(blockId) ?: return
        coroutineScope.launch {
            val result = deferred.await() as? SubmitResult.Committed ?: return@launch
            if (snackbars?.show("Deleted block", "Undo") == true) {
                snackbars.runHistoryStep { editor.undoIfNewest(result.operation.operationId) }
            }
        }
    }
    /**
     * A comment while the caret is in an embed (docs/embeds.md §6.1): a thread of the source page (its comments, its
     * access: Can comment on the source), on the selected text in one block or on the caret's block.
     */
    fun startEmbeddedComment(view: io.hiki.app.embeds.EmbedEditView) {
        val source = view.source
        val sourceComments = comments?.embeddedFor(source.pageId)
        if (sourceComments == null || !sourceComments.canComment) {
            val title = sourceComments?.title ?: editor.embeds?.pageTitle?.invoke(source.pageId)?.ifBlank { "Untitled" } ?: "the embedded page"
            snackbars?.post("You can't comment on $title", null)
            return
        }
        if (source.multiSelection != null) {
            snackbars?.post("Select text in one block to comment", null)
            return
        }
        val active = source.activeBlockId ?: return
        val selection = source.blockField.selection
        if (!selection.collapsed) {
            val text = source.blockField.text.toString()
            sourceComments.start(
                io.hiki.app.comments.CommentTarget.Text(active, selection.min, selection.max),
                quote = text.substring(selection.min.coerceIn(0, text.length), selection.max.coerceIn(0, text.length)),
            )
        } else {
            sourceComments.start(io.hiki.app.comments.CommentTarget.Block(active))
        }
        if (commentsLayout?.lane == io.hiki.app.comments.CommentsLane.Pills) sourceComments.sheet = io.hiki.app.comments.CommentsSheet.Draft
    }

    /**
     * Starts a comment (docs/comments.md §2): on [blockId] when given (the handle's menu); else on the selection in one
     * block (text), the caret's block, or the page while the title has focus. A selection across blocks can't be.
     */
    fun startComment(blockId: BlockId? = null) {
        // The caret is in an embed (docs/embeds.md §6.1): the thread is the source page's, on its block or text.
        val embedView = if (blockId == null) editor.embeds?.editingIn else null
        if (embedView != null) {
            startEmbeddedComment(embedView)
            return
        }
        val pageComments = comments?.takeIf { it.canComment } ?: return
        if (blockId == null && editor.titleFocused) {
            pageComments.start(io.hiki.app.comments.CommentTarget.Page)
            return
        }
        if (blockId == null && editor.multiSelection != null) {
            snackbars?.post("Select text in one block to comment", null)
            return
        }
        val active = editor.activeBlockId
        val selection = editor.blockField.selection
        if (active != null && (blockId == null || blockId == active) && !selection.collapsed) {
            val text = editor.blockField.text.toString()
            pageComments.start(
                io.hiki.app.comments.CommentTarget.Text(active, selection.min, selection.max),
                quote = text.substring(selection.min.coerceIn(0, text.length), selection.max.coerceIn(0, text.length)),
            )
        } else {
            val target = blockId ?: active ?: return
            pageComments.start(io.hiki.app.comments.CommentTarget.Block(target))
        }
        if (commentsLayout?.lane == io.hiki.app.comments.CommentsLane.Pills) pageComments.sheet = io.hiki.app.comments.CommentsSheet.Draft
    }
    // `/comment` (docs/comments.md §2): offered where the viewer may comment; choosing it opens a block comment.
    val canCommentHere = comments?.canComment == true
    SideEffect { editor.canComment = canCommentHere }
    val requestedComment = editor.commentRequest
    LaunchedEffect(requestedComment) {
        if (requestedComment != null) {
            editor.commentRequest = null
            startComment(requestedComment)
        }
    }
    val commentShortcut = remember { io.hiki.app.comments.commentShortcutLabel() }

    // Select mode (docs/select-blocks.md): its keys' focus target, and the page picker its Move to… opens.
    val selectModeFocus = remember(editor) { FocusRequester() }
    // Where this page's blocks are embedded (docs/embeds.md §3.3): reloaded when the page's blocks change.
    val blockIdsKey = editor.blocks.map { it.id }
    val embeddedBrackets by androidx.compose.runtime.produceState(emptyList<io.hiki.core.embeds.EmbedBracket>(), editor, blockIdsKey) {
        value = if (editor.embeds == null) emptyList() else runCatching { editor.embeddedInBrackets() }.getOrDefault(emptyList())
    }
    // Low emphasis (embeds review round 1): the open page's and the Share button's role, not a bright accent.
    val bracketColor = MaterialTheme.colorScheme.secondaryContainer
    val bracketActiveColor = MaterialTheme.colorScheme.onSecondaryContainer
    val embeddedIn = remember(editor) { EmbeddedInState() }
    /** The pages embedding [blockId] that the viewer can see (by title), as the bracket beside it lists them. */
    fun embeddedInHosts(blockId: BlockId): List<Pair<PageId, String>> {
        val index = editor.indexOf(blockId)
        if (index < 0) return emptyList()
        return embeddedBrackets
            .filter { bracket ->
                val first = editor.indexOf(bracket.firstBlockId)
                first >= 0 && index in first..editor.indexOf(bracket.lastBlockId)
            }
            .flatMap { it.hostPageIds }
            .distinct()
            .mapNotNull { hostId -> pageTitle(hostId)?.let { title -> hostId to title } }
    }
    /** The block menus' "Embedded in N pages ›" for [blockId] (docs/embeds.md §13); null outside an embedded stretch. */
    fun embeddedInItem(blockId: BlockId): io.hiki.app.ui.menu.ContextMenuItem? = embeddedInMenuItem(embeddedInHosts(blockId), onOpenPage)
    /** A table's or image's own menu [groups] with "Embedded in" for [blockId] (before a closing group of danger items). */
    fun withEmbeddedIn(blockId: BlockId, groups: ContextMenuGroups): ContextMenuGroups = withEmbeddedInGroup(groups, embeddedInItem(blockId))
    var selectMovePicker by remember(editor) { mutableStateOf(false) }
    var selectEmbedPicker by remember(editor) { mutableStateOf(false) }
    fun enterSelectMode(blockId: BlockId?) {
        contextMenu.close()
        editor.enterSelectMode(listOfNotNull(blockId))
    }
    /** A click on a block or its checkbox in select mode; Shift extends from the anchor. */
    fun selectClick(blockId: BlockId, shift: Boolean) {
        val state = editor.blockSelect ?: return
        if (shift) state.extendTo(blockId) else state.toggle(blockId)
        runCatching { selectModeFocus.requestFocus() }
    }
    /** "Paste as" → Embed: the pasted copy becomes one embed of the copied range; a snackbar offers Undo (§1.3). */
    fun pasteAsEmbed() {
        coroutineScope.launch {
            val submitted = editor.pasteAsEmbed() ?: return@launch
            val result = submitted.await() as? SubmitResult.Committed ?: return@launch
            if (snackbars?.show("Pasted as embed", "Undo") == true) snackbars.runHistoryStep { editor.undoIfNewest(result.operation.operationId) }
        }
    }
    // Typing, a click elsewhere (the caret moves) or another block keeps the pasted text: the menu closes.
    LaunchedEffect(editor, editor.pasteAsOffer) {
        val offer = editor.pasteAsOffer ?: return@LaunchedEffect
        snapshotFlow { Triple(editor.blockField.text.toString(), editor.blockField.selection, editor.activeBlockId) }.drop(1).first()
        if (editor.pasteAsOffer === offer) editor.closePasteAs()
    }
    fun copySelectedMarkdown(): Boolean {
        val state = editor.blockSelect ?: return false
        val selection = state.orderedSelection
        if (selection.isEmpty()) return false
        val markdown = editor.blocksMarkdown(selection)
        // Hiki's flavour beside the Markdown: the page and range, for "Paste as Embed" (docs/embeds.md §1.3).
        editor.recordBlocksCopy(selection, markdown)
        coroutineScope.launch { writeClipboardText(clipboard, markdown) }
        snackbars?.post("Copied ${io.hiki.app.editor.select.blocksText(state.count)}", null)
        return true
    }
    /** Select mode's Delete (toolbar, Delete/Backspace, cut): one undo step, a snackbar with Undo; the mode ends. */
    fun deleteSelectedBlocks() {
        val state = editor.blockSelect ?: return
        val asked = state.orderedSelection.size
        val units = state.count
        val (deferred, deleted) = editor.deleteBlocks(state.orderedSelection)
        editor.leaveSelectMode()
        if (deferred == null || deleted == 0) return
        val message = if (deleted >= asked) "Deleted ${io.hiki.app.editor.select.blocksText(units)}" else selectResultText("Deleted", deleted, asked)
        coroutineScope.launch {
            val result = deferred.await() as? SubmitResult.Committed ?: return@launch
            if (snackbars?.show(message, "Undo") == true) snackbars.runHistoryStep { editor.undoIfNewest(result.operation.operationId) }
        }
    }
    fun duplicateSelectedBlocks() {
        val state = editor.blockSelect ?: return
        val copies = editor.duplicateBlocks(state.orderedSelection)
        if (copies.isNotEmpty()) state.selectOnly(copies)
    }
    /** Comment (one block until block-range threads exist, select-blocks.md §4): the mode stays on. */
    fun commentOnSelectedBlock() {
        val state = editor.blockSelect ?: return
        if (state.count != 1) {
            snackbars?.post("Select one block to comment", null)
            return
        }
        state.orderedSelection.firstOrNull()?.let { blockId -> startComment(blockId) }
    }
    LaunchedEffect(editor, editor.blockSelect) {
        if (editor.blockSelect == null) return@LaunchedEffect
        withFrameNanos { }
        runCatching { selectModeFocus.requestFocus() }
    }
    // A click into the page title leaves select mode.
    LaunchedEffect(editor, editor.titleFocused) { if (editor.titleFocused) editor.leaveSelectMode() }
    // Read only: one menu for every block kind (Copy, Select all, Comment, Copy link), never a table's or an image's own.
    fun editorMenuGroups(): ContextMenuGroups = editorContextMenuGroups(
        editor = editor,
        clipboard = clipboard,
        scope = coroutineScope,
        pasteAvailable = pasteAvailability.available,
        onOpenLinkPicker = { linkPickerPosition = contextMenu.lastPosition },
        database = menuDatabase,
        onDeleteDatabase = ::deleteDatabase,
        onDeleteBlock = ::deleteBlock,
        handleBlock = menuHandleBlock,
        onComment = if (comments?.canComment == true) {
            val handle = menuHandleBlock
            { blockId: BlockId -> startComment(if (handle != null) blockId else null) }
        } else {
            null
        },
        commentShortcut = commentShortcut,
        onSelect = if (editor.blockSelect == null && !editor.isTypeDescription) ::enterSelectMode else null,
    )
    // The editor's own menu (a handle's, a database's, the caret's or selection's) adds "Embedded in N pages ›" for its
    // block when that block is in an embedded stretch (docs/embeds.md §13).
    fun contextMenuGroups(): ContextMenuGroups {
        val spellingGroups = menuMistake?.let { mistake ->
            corrections?.spelling?.currentIssue(mistake)?.let { issue -> corrections.groupsOf(mistake.key, issue) }
        }.orEmpty()
        menuTableGroups?.takeUnless { editor.readOnly }?.let { tableGroups -> return spellingGroups + tableGroups() }
        val menuBlock = menuHandleBlock ?: menuDatabase ?: editor.activeBlockId ?: editor.multiSelection?.focus?.blockId
        return spellingGroups + withEmbeddedInGroup(editorMenuGroups(), menuBlock?.let(::embeddedInItem))
    }
    /** Opens the menu at [at], below (else above) [avoidLine] so the clicked line stays visible (box coordinates). */
    fun openContextMenu(at: Offset, fromKeyboard: Boolean, avoidLine: MenuAvoidLine?, mistake: SpellMistake? = null) {
        menuMistake = mistake
        menuDatabase = null
        menuHandleBlock = null
        menuTableGroups = null
        pasteAvailability.refresh()
        contextMenu.open(at, fromKeyboard, contextMenuGroups(), avoidLine)
    }
    /**
     * A database block's own menu (right-click, long press, its handle). A press on the database stops editing; its
     * handle ([fromHandle]) leaves the caret where it is.
     */
    fun openDatabaseMenu(blockId: BlockId, at: Offset, avoidLine: MenuAvoidLine?, fromHandle: Boolean = false) {
        if (!fromHandle) editor.deactivate()
        menuMistake = null
        menuDatabase = blockId
        menuHandleBlock = null
        menuTableGroups = null
        contextMenu.open(at, fromKeyboard = false, contextMenuGroups(), avoidLine)
    }
    /** A text block's handle: its menu, the caret left where it is. */
    fun openHandleMenu(blockId: BlockId, at: Offset, avoidLine: MenuAvoidLine) {
        menuMistake = null
        menuDatabase = null
        menuHandleBlock = blockId
        menuTableGroups = null
        contextMenu.open(at, fromKeyboard = false, contextMenuGroups(), avoidLine)
        // The click landed on something that takes no focus: keep the field focused, as it was.
        editor.requestFieldFocus()
    }

    DisposableEffect(editor) {
        editor.focusTarget = object : EditorFocusTarget {
            override fun focusBlockField() {
                if (imeDebugEnabled) imeDebugLog("focusBlockField attached=${focusWish.blockFieldAttached} block=${editor.activeBlockId}")
                titleFocusWish.wanted = false
                focusWish.blockField = true
                // No block field has focus yet (a click into a block): keys typed before it has are kept (TypingHold).
                if (!editor.isBlockFieldFocused) TypingHold.start()
                // While no field is composed (coming from a selection) the new field asks itself once it is.
                if (focusWish.blockFieldAttached) blockFocus.requestFocus()
                requestAfterPointerEvent(blockFocus) { focusWish.blockField && focusWish.blockFieldAttached }
            }

            override fun focusSelectionField() {
                titleFocusWish.wanted = false
                focusWish.blockField = false
                runCatching { selectionFocus.requestFocus() }
                requestAfterPointerEvent(selectionFocus) { !focusWish.blockField }
            }

            override fun focusTitle() {
                focusWish.blockField = false
                titleFocusWish.wanted = true
                if (titleFocusWish.attached) {
                    runCatching { titleFocus.requestFocus() }
                } else {
                    // Scrolled out of the list: bring the header back; the field asks for focus once composed.
                    coroutineScope.launch { listState.scrollToItem(0) }
                }
                requestAfterPointerEvent(titleFocus) { titleFocusWish.wanted && titleFocusWish.attached }
            }

            /**
             * Again once the current event is handled: a click on something that cannot take focus (below the last
             * block, the empty part of a row, the end of a drag) clears focus after the click's handlers ran.
             */
            fun requestAfterPointerEvent(requester: FocusRequester, stillWanted: () -> Boolean) {
                coroutineScope.launch { if (stillWanted()) runCatching { requester.requestFocus() } }
            }
        }
        val removeInterceptor = installBackspaceInterceptor { editor.backspaceAtStart() || editor.deleteChipBackward() }
        onDispose {
            editor.focusTarget = null
            removeInterceptor()
        }
    }
    LaunchedEffect(editor) {
        // The composition too: remote edits held back while it lasts are written once it ends (docs/rtc.md §4.3).
        snapshotFlow { Triple(editor.blockField.text.toString(), editor.blockField.selection, editor.blockField.composition) }
            .collect { editor.syncFromField(fieldChanged = true) }
    }
    LaunchedEffect(editor, storedTitle) { editor.onStoredTitle(storedTitle) }
    // A new page opens with the caret in its empty title (editor.md §11).
    LaunchedEffect(editor) {
        if (editor.focusBodyWhenShown) {
            // A page created with a title (search's "Create page"): the caret goes to the end of the body.
            editor.focusBodyWhenShown = false
            withFrameNanos { }
            editor.focusEnd()
            return@LaunchedEffect
        }
        if (!editor.focusTitleWhenShown) return@LaunchedEffect
        editor.focusTitleWhenShown = false
        withFrameNanos { }
        editor.focusTarget?.focusTitle()
    }
    LaunchedEffect(editor, editor.titleFocused) { if (editor.titleFocused) titleFocusWish.wanted = false }
    SideEffect {
        editor.linkCandidates = linkablePages
        // An embed's source editor offers the same pages in its `[[` menu (docs/embeds.md §5 A).
        editor.embeds?.editingIn?.source?.linkCandidates = linkablePages
    }
    // `/canvas` asks for its new canvas to open (docs/canvas.md §1): once its operation is written, open it. The request
    // stays set while the flush suspends and is cleared only right before opening, with no suspension in between:
    // clearing it first restarted this effect (its key) and cancelled it mid-flush, so the canvas never opened.
    // Not a snapshotFlow: that observes every snapshot apply on any thread, and under the UI tests' unconfined effect
    // dispatcher it then resumed on the writing background thread and ran the composition's queued frame work there
    // (layout and semantics on two threads at once: "Detected multithreaded access to SnapshotStateObserver").
    val currentOnOpenPage by androidx.compose.runtime.rememberUpdatedState(onOpenPage)
    val openPageRequest = editor.openPageRequest
    LaunchedEffect(editor, openPageRequest) {
        val requested = openPageRequest ?: return@LaunchedEffect
        editor.flush()
        if (editor.openPageRequest == requested) editor.openPageRequest = null
        currentOnOpenPage(requested)
    }
    LaunchedEffect(editor, editor.scrollRequest) {
        val blockId = editor.activeBlockId ?: return@LaunchedEffect
        scrollBlockIntoView(listState, editor.indexOf(blockId) + HEADER_ITEM_COUNT, blockId.value)
    }

    fun handleHistoryKey(event: KeyEvent): Boolean? {
        val shortcut = shellShortcutFor(event) ?: return null
        if (shortcut == ShellShortcut.SimulateRemoteEdit || shortcut == ShellShortcut.Settings || shortcut == ShellShortcut.WorkspaceSettings || shortcut == ShellShortcut.Find || shortcut == ShellShortcut.Replace || shortcut == ShellShortcut.FindNext || shortcut == ShellShortcut.FindPrevious || shortcut == ShellShortcut.Share || shortcut == ShellShortcut.Export || shortcut == ShellShortcut.Spelling || shortcut == ShellShortcut.SpellingCorrections || shortcut.isInterfaceScale) return null
        // Read only: Undo and Redo change nothing here (the keys are used up so no field acts on them either).
        if (editor.readOnly && (shortcut == ShellShortcut.Undo || shortcut == ShellShortcut.Redo)) return true
        return onHistoryShortcut(shortcut)
    }

    fun handleSelectionKey(event: KeyEvent): Boolean = handleSelectionFieldKey(editor, event, ::handleHistoryKey)

    fun handleSelectModeKey(event: KeyEvent): Boolean {
        val state = editor.blockSelect ?: return false
        if (event.type != KeyEventType.KeyDown) return false
        handleHistoryKey(event)?.let { return it }
        val primary = event.isPrimaryModifierPressed
        val canEdit = !editor.readOnly
        when {
            event.key == Key.Escape -> editor.leaveSelectMode()
            event.key == Key.DirectionUp || event.key == Key.DirectionDown -> {
                val up = event.key == Key.DirectionUp
                if (event.isShiftPressed) state.extendFocus(up) else state.moveFocus(up)
            }
            event.key == Key.Spacebar -> state.toggleFocused()
            primary && event.key == Key.A -> state.selectAll()
            primary && event.key == Key.C -> copySelectedMarkdown()
            primary && event.key == Key.X && canEdit -> if (copySelectedMarkdown()) deleteSelectedBlocks()
            primary && event.key == Key.D && canEdit -> duplicateSelectedBlocks()
            !primary && canEdit && (event.key == Key.Delete || event.key == Key.Backspace) -> deleteSelectedBlocks()
            event.key == Key.Enter || event.key == Key.NumPadEnter -> {
                val confirm = state.onConfirm
                if (confirm != null) {
                    // The range picker (embeds review round 1): Enter embeds, as its Embed button. With nothing picked
                    // yet, the block with the focus ring is picked first (Enter on a focused block embeds that block).
                    if (state.orderedSelection.isEmpty() && !state.wholePage) state.toggleFocused()
                    confirm()
                } else {
                    editor.leaveSelectMode(caretAt = state.focused ?: state.orderedSelection.lastOrNull())
                }
            }
            else -> return false
        }
        return true
    }

    // Formatting bar (docs/ui-formatting-bar.md). Touch: docked at the bottom and always shown. Mouse and keyboard:
    // it floats above the selection while nothing is being typed.
    var touchMode by remember { mutableStateOf(primaryInputKind() == InputKind.Touch) }
    var pointerDown by remember { mutableStateOf(false) }
    // Whether the selection was last changed by the pointer (bar at once) or the keyboard (bar once it settled).
    var selectedByPointer by remember { mutableStateOf(false) }
    var barDismissedFor by remember { mutableStateOf<Any?>(null) }
    var boxCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    // Touch: the docked bar's top in the box, and how much of the box's bottom it and the keyboard below it cover.
    var dockedBarTop by remember { mutableStateOf<Float?>(null) }
    // The inset counts from the window's bottom: less what lies between the editor's bottom and the window's.
    val keyboardInset = onScreenKeyboardInsetIn(boxCoordinates)
    val barDock = remember(editor) { FormattingBarDock() }
    // Web: when the on-screen keyboard opens (or Safari pans), the block being edited moves above it and the bar.
    LaunchedEffect(editor, keyboardInset.value.toInt() / 8) {
        if (keyboardInset == 0.dp || !touchMode) return@LaunchedEffect
        val blockId = editor.activeBlockId ?: return@LaunchedEffect
        // The bar's new place (and with it the list's bottom padding) is known after the next layout.
        withFrameNanos { }
        withFrameNanos { }
        scrollBlockIntoView(listState, editor.indexOf(blockId) + HEADER_ITEM_COUNT, blockId.value)
    }
    val dockedBarClearance = run {
        val barTop = dockedBarTop
        val boxHeight = boxCoordinates?.size?.height
        if (barTop != null && boxHeight != null) with(LocalDensity.current) { (boxHeight - barTop).toDp() }.coerceAtLeast(0.dp) else 0.dp
    }
    // What covers the list's bottom: the docked bar and, below it, the on-screen keyboard (touch); nothing on desktop,
    // where the floating bar sits above the selection and hides while typing.
    val coveredBottomPx = with(LocalDensity.current) { if (touchMode) dockedBarClearance.toPx() else 0f }
    SideEffect { caretAutoScroll.coveredBottom = coveredBottomPx }
    // Web: a tap on the block being edited shows the keyboard from the tap itself (iOS needs a user gesture).
    val keyboardController = if (showsKeyboardFromTap) LocalSoftwareKeyboardController.current else null
    if (imeDebugEnabled) {
        LaunchedEffect(editor) { snapshotFlow { editor.activeBlockId }.collect { blockId -> imeDebugLog("active block $blockId") } }
    }

    /** A table's own menu (docs/ui-tables.md "Menus") at [at] in [anchor]'s coordinates. */
    fun openTableMenu(table: TableBlockState, groups: () -> ContextMenuGroups, anchor: LayoutCoordinates, at: Offset) {
        val box = boxCoordinates?.takeIf { it.isAttached } ?: return
        if (!anchor.isAttached) return
        menuMistake = listCoordinates?.takeIf { it.isAttached }?.let { list -> corrections?.mistakeAt(list.localPositionOf(anchor, at))?.first?.mistake }
        menuDatabase = null
        menuHandleBlock = null
        menuTableGroups = groups
        menuTableState = table
        contextMenu.open(box.localPositionOf(anchor, at), fromKeyboard = false, contextMenuGroups(), avoidLine = null)
    }
    // A closed menu releases the row or column handle it was opened from.
    LaunchedEffect(contextMenu.isOpen) {
        if (!contextMenu.isOpen) {
            menuTableState?.menuPart = null
            menuTableState = null
        }
    }

    /** Whether [position] (in the list's coordinates) is on a table: it handles its own presses (docs/ui-tables.md). */
    fun isOnTable(position: Offset): Boolean {
        val list = listCoordinates?.takeIf { it.isAttached } ?: return false
        // Image blocks too (docs/images.md): selected as a whole, with their own presses and menu.
        return (tableRows.values + imageRows.values + embedRows.values).any { row -> row.isAttached && list.localBoundingBoxOf(row, clipBounds = false).contains(position) }
    }

    /** An image block's own menu at [at] in [anchor]'s coordinates. */
    fun openImageMenu(groups: () -> ContextMenuGroups, anchor: LayoutCoordinates, at: Offset) {
        val box = boxCoordinates?.takeIf { it.isAttached } ?: return
        if (!anchor.isAttached) return
        menuDatabase = null
        menuHandleBlock = null
        menuTableGroups = groups
        menuTableState = null
        contextMenu.open(box.localPositionOf(anchor, at), fromKeyboard = false, groups(), avoidLine = null)
    }

    /** Whether [position] (in the list's coordinates) is on the page header or footer, which handle their own presses. */
    fun isOnChrome(position: Offset): Boolean {
        val list = listCoordinates?.takeIf { it.isAttached } ?: return false
        // By height only: the margins beside the narrow column belong to the row too.
        return chromeRows.values.any { row ->
            row.isAttached && list.localBoundingBoxOf(row, clipBounds = false).let { bounds -> position.y >= bounds.top && position.y < bounds.bottom }
        }
    }

    /** A press below the header (breadcrumbs, title): the title has its own context menu. */
    fun isOnBlocks(position: Offset): Boolean {
        val list = listCoordinates?.takeIf { it.isAttached } ?: return false
        if (isOnTable(position) || isOnChrome(position)) return false
        if (editor.isTypeDescription) return isOnBlockRow(editor, geometry, position, list)
        val firstRow = editor.blocks.firstOrNull()?.let { geometry.find(it.id)?.row?.takeIf { row -> row.isAttached } } ?: return true
        return position.y >= list.localBoundingBoxOf(firstRow, clipBounds = false).top
    }

    /** The database block at [position] (in the list's coordinates), if any. */
    fun databaseAt(position: Offset, list: LayoutCoordinates): BlockId? = databaseRows.entries.firstOrNull { (_, row) ->
        row.isAttached && list.localBoundingBoxOf(row, clipBounds = false).contains(position)
    }?.key

    /** A right-click outside the selection first puts the caret there, as a click would; on a database: its menu. */
    fun openContextMenuFromPointer(position: Offset) {
        val list = listCoordinates?.takeIf { it.isAttached } ?: return
        val box = boxCoordinates?.takeIf { it.isAttached } ?: return
        databaseAt(position, list)?.let { database ->
            openDatabaseMenu(database, box.localPositionOf(list, position), avoidLine = null)
            return
        }
        val caret = geometry.caretAt(position, list)
        // The line before the caret moves (activating a block shows its markers, but not on another line).
        val line = geometry.lineAt(position, list)?.let { lineInList ->
            val shift = box.localPositionOf(list, Offset.Zero).y
            MenuAvoidLine(lineInList.top + shift, lineInList.bottom + shift)
        }
        if (editor.blockSelect != null) {
            // Select mode: the block's own menu ("this block only"); the selection stays.
            val target = caret?.blockId ?: return
            val at = box.localPositionOf(list, position)
            openHandleMenu(target, at, line ?: MenuAvoidLine(at.y, at.y))
            return
        }
        // Before the caret moves, as the line: the marked word under the pointer.
        val mistake = corrections?.mistakeAt(position)?.first?.mistake
        if (caret != null && !editor.selectionContains(caret)) editor.activate(caret.blockId, CaretPlacement.AtOffset(caret.offset))
        openContextMenu(box.localPositionOf(list, position), fromKeyboard = false, line, mistake)
    }

    /**
     * Touch: a long press opens the block's menu, as a right-click does (a database's own menu). Not in the block being
     * edited, where the text field selects a word itself. Returns whether a menu opened.
     */
    fun openContextMenuFromLongPress(position: Offset): Boolean {
        val list = listCoordinates?.takeIf { it.isAttached } ?: return false
        if (isOnTable(position)) return false
        if (databaseAt(position, list) == null) {
            val caret = geometry.caretAt(position, list) ?: return false
            if (caret.blockId == editor.activeBlockId) return false
        }
        openContextMenuFromPointer(position)
        return true
    }

    /** The slot a dragged block drops into at [y] (the list's coordinates): before the first block whose middle is below. */
    fun dropSlot(y: Float): Int? {
        val layoutInfo = listState.layoutInfo
        val indices = editor.blocks.withIndex().associate { (index, block) -> block.id.value to index }
        var after: Int? = null
        for (item in layoutInfo.visibleItemsInfo) {
            val index = indices[item.key] ?: continue
            val top = item.offset - layoutInfo.viewportStartOffset
            if (y < top + item.size / 2f) return index
            after = index + 1
        }
        return after
    }

    /** Files dragged to [windowPosition]: the drop slot, or the placeholder under them (false: not over the blocks). */
    fun trackImageDrop(windowPosition: Offset): Boolean {
        val list = listCoordinates?.takeIf { it.isAttached } ?: return false
        if (!takesFiles) return false
        val position = list.windowToLocal(windowPosition)
        if (position.y < 0f || position.y > list.size.height || position.x < 0f || position.x > list.size.width) {
            imageDropSlot = null
            imageDropOnPlaceholder = false
            return false
        }
        val placeholderRow = editor.pendingImageId?.let { imageRows[it] }?.takeIf { it.isAttached }
        if (placeholderRow != null && list.localBoundingBoxOf(placeholderRow, clipBounds = false).contains(position)) {
            imageDropOnPlaceholder = true
            imageDropSlot = null
            return true
        }
        imageDropOnPlaceholder = false
        imageDropSlot = dropSlot(position.y) ?: editor.blocks.size
        return true
    }

    fun endImageDrop() {
        imageDropSlot = null
        imageDropOnPlaceholder = false
    }

    /** Files dropped at [windowPosition]: into the placeholder, or as new blocks at the slot. */
    fun dropImages(windowPosition: Offset, files: List<io.hiki.app.images.ImageFile>) {
        if (!trackImageDrop(windowPosition)) {
            endImageDrop()
            return
        }
        val placeholder = editor.pendingImageId
        val target = if (imageDropOnPlaceholder && placeholder != null) {
            PageEditorState.ImageInsertTarget.Replace(placeholder)
        } else {
            PageEditorState.ImageInsertTarget.AtSlot(imageDropSlot ?: editor.blocks.size)
        }
        endImageDrop()
        if (fileInsertion == null) {
            imageInsertion.insert(files, target)
            return
        }
        val replaced = target as? PageEditorState.ImageInsertTarget.Replace
        val slot = (target as? PageEditorState.ImageInsertTarget.AtSlot)?.slot ?: (editor.blocks.indexOfFirst { it.id == placeholder } + 1)
        fileInsertion.drop(files, editor, slot, replaced)
    }
    // Edit in place (docs/embeds.md §5 A): while the caret is in an embed, the editing tools (formatting bar, slash and
    // inline menus, link picker, popovers, comments' Comment) act on its source's editor, drawn at the embed's blocks.
    val embedTools = editor.embeds?.editingIn?.takeIf { it.geometry != null }
    val toolsEditor = embedTools?.source ?: editor

    /** Whether files pasted now go into the text being edited (a block, a table cell, an embed) or beside a selected image. */
    fun takesPaste(): Boolean {
        if (editor.activeBlockId != null || editor.selectedImageId != null) return takesFiles
        return fileInsertion != null && toolsEditor.takesFiles && (toolsEditor.activeBlockId != null || toolsEditor.editingCell != null)
    }

    /** Pasted [files]: pictures as image blocks where blocks can go, everything else as chips at the caret. */
    fun pasteFiles(files: List<io.hiki.app.images.ImageFile>) {
        val inOwnBlocks = toolsEditor === editor && editor.editingCell == null
        if (fileInsertion == null) imageInsertion.insert(files) else fileInsertion.paste(files, toolsEditor, takesPictures = inOwnBlocks)
    }
    val toolsGeometry = embedTools?.geometry ?: geometry
    val toolsComments = if (embedTools != null) comments?.embeddedFor(embedTools.source.pageId) else comments
    val selectionKey: Any? = toolsEditor.activeBlockId?.let { it to toolsEditor.blockField.selection }
        ?: toolsEditor.editingCell?.let { cell -> cell.blockId to cell.field.selection }
        ?: toolsEditor.multiSelection
    val density = LocalDensity.current
    var editorWidth by remember { mutableStateOf(Dp.Unspecified) }
    val compactBar = editorWidth != Dp.Unspecified && editorWidth < FormattingBarCompactWidth

    // While a block is dragged by its handle: scroll at the list's edges, the drop slot following.
    LaunchedEffect(editor, blockDrag.blockId) {
        if (blockDrag.blockId == null) return@LaunchedEffect
        val edge = with(density) { AutoScrollEdge.toPx() }
        while (isActive) {
            val height = listCoordinates?.size?.height ?: break
            val y = blockDrag.pointerY
            val delta = when {
                y < edge -> -(edge - y)
                y > height - edge -> y - (height - edge)
                else -> 0f
            }
            if (delta != 0f) {
                listState.scrollBy(delta / 2)
                blockDrag.slot = dropSlot(y)?.let { dropAt -> blockDrag.blockId?.let { dragged -> editor.dropSlotFor(dragged, dropAt) } ?: dropAt }
            }
            delay(16)
        }
    }

    // RTC R4: the open page's carets (null without presence, e.g. a local workspace or a type description).
    val pageCarets = io.hiki.app.presence.LocalPageCarets.current.takeIf { !editor.isTypeDescription }
    val caretLayer = remember(editor) { CaretLayerState() }
    // The web's pastes and drops of files arrive as DOM events (elsewhere this installs nothing).
    val currentTakesPaste by rememberUpdatedState(::takesPaste)
    val currentPasteFiles by rememberUpdatedState(::pasteFiles)
    DisposableEffect(editor, takesFiles, fileInsertion) {
        if (!takesFiles) return@DisposableEffect onDispose { }
        val remove = io.hiki.app.images.installImageEventListeners(object : io.hiki.app.images.ImageEventListener {
            override fun acceptsPaste(): Boolean = currentTakesPaste()

            override fun onPasteFiles(files: List<io.hiki.app.images.ImageFile>): Boolean {
                currentPasteFiles(files)
                return true
            }

            override fun onDragOver(windowX: Float, windowY: Float): Boolean = trackImageDrop(Offset(windowX, windowY))

            override fun onDragEnd() = endImageDrop()

            override fun onDrop(windowX: Float, windowY: Float, files: List<io.hiki.app.images.ImageFile>) = dropImages(Offset(windowX, windowY), files)
        })
        onDispose { remove() }
    }
    // The desktop's drops of files arrive as Compose drag-and-drop events.
    val imageDropTarget = remember(editor, fileInsertion) {
        object : androidx.compose.ui.draganddrop.DragAndDropTarget {
            override fun onMoved(event: androidx.compose.ui.draganddrop.DragAndDropEvent) {
                io.hiki.app.images.dragPosition(event, density.density)?.let { trackImageDrop(it) }
            }

            override fun onExited(event: androidx.compose.ui.draganddrop.DragAndDropEvent) = endImageDrop()

            override fun onEnded(event: androidx.compose.ui.draganddrop.DragAndDropEvent) = endImageDrop()

            override fun onDrop(event: androidx.compose.ui.draganddrop.DragAndDropEvent): Boolean {
                val position = io.hiki.app.images.dragPosition(event, density.density) ?: return false
                val files = io.hiki.app.images.droppedFiles(event)
                if (files.isEmpty()) return false
                dropImages(position, files)
                return true
            }
        }
    }
    Box(
        modifier
            .fillMaxSize()
            .then(
                if (pageCarets == null) {
                    Modifier
                } else {
                    // Hover over a caret shows its flag (desktop); the layer itself never takes the pointer.
                    Modifier.pointerInput(caretLayer) {
                        awaitPointerEventScope {
                            while (true) {
                                val event = awaitPointerEvent(PointerEventPass.Initial)
                                val change = event.changes.firstOrNull() ?: continue
                                val gone = event.type == PointerEventType.Exit
                                caretLayer.onPointer(if (gone) null else change.position, touch = change.type == PointerType.Touch)
                            }
                        }
                    }
                },
            )
            .onGloballyPositioned { coordinates ->
                boxCoordinates = coordinates
                editorWidth = with(density) { coordinates.size.width.toDp() }
            }
            .then(
                if (!takesFiles) {
                    Modifier
                } else {
                    Modifier.dragAndDropTarget(shouldStartDragAndDrop = { event -> io.hiki.app.images.dragCarriesFiles(event) }, target = imageDropTarget)
                },
            )
            .onPreviewKeyEvent { event ->
                // A focusable popover over the page (Remind me, a link's or a formula's popover, a menu) owns the keys:
                // any that still arrive here (the popover holds no focused node) must not act on the block under it.
                if (popoverKeys?.isClaimed == true) return@onPreviewKeyEvent true
                // The + menu's own field has the focus, and handles its keys (Enter, ↑/↓, Esc).
                if (barDock.isInsertOpen) return@onPreviewKeyEvent false
                if (corrections?.handleKey(event) == true) return@onPreviewKeyEvent true
                if (contextMenu.handleKey(event, contextMenuGroups())) return@onPreviewKeyEvent true
                // The title has its own menu (TextFieldContextMenuArea).
                if (event.isContextMenuKey() && !editor.titleFocused && editor.hasFocus) {
                    val anchor = contextMenuKeyAnchor(editor, geometry, listState, boxCoordinates)
                    if (anchor != null) {
                        openContextMenu(anchor.first, fromKeyboard = true, anchor.second, corrections?.mistakeAtCaret())
                        return@onPreviewKeyEvent true
                    }
                }
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                caretAutoScroll.onKeyDown()
                // "Paste as" (docs/embeds.md §1.3): ↑/↓ pick, Enter chooses (Text by default), Esc keeps the text.
                if (editor.pasteAsOffer != null && !event.isPrimaryModifierPressed && !event.isAltPressed) {
                    when (event.key) {
                        Key.DirectionUp, Key.DirectionDown -> {
                            editor.pasteAsHighlight = if (event.key == Key.DirectionDown) 1 else 0
                            return@onPreviewKeyEvent true
                        }
                        Key.Enter, Key.NumPadEnter -> {
                            if (editor.pasteAsHighlight == 1) pasteAsEmbed() else editor.closePasteAs()
                            return@onPreviewKeyEvent true
                        }
                        Key.Escape -> {
                            editor.closePasteAs()
                            return@onPreviewKeyEvent true
                        }
                    }
                }
                // Comment: Ctrl/⌘+Shift+M (Notion), and Ctrl+Alt+M everywhere (browsers keep Ctrl+Shift+M).
                val commentKey = event.key == Key.M &&
                    ((event.isPrimaryModifierPressed && event.isShiftPressed && !event.isAltPressed) || (event.isCtrlPressed && event.isAltPressed && !event.isShiftPressed))
                if (commentKey && comments != null) {
                    if (editor.blockSelect != null) commentOnSelectedBlock() else startComment()
                    return@onPreviewKeyEvent true
                }
                // The @ menu in page text takes its keys before the block does (Enter picks, it doesn't split).
                if (toolsEditor.mentionKeys?.invoke(event.key) == true) return@onPreviewKeyEvent true
                // Ctrl+V (Shift+Insert) with files or a picture on the clipboard (the desktop's).
                val pasteKey = (event.isPrimaryModifierPressed && event.key == Key.V) || (event.isShiftPressed && event.key == Key.Insert)
                if (pasteKey && takesPaste()) {
                    // Without the workspace's files (tests, older hosts) only pictures go in.
                    val pasted = imagePlatform.clipboardImages()?.filter { fileInsertion != null || io.hiki.app.images.looksLikeImage(it) }
                    if (!pasted.isNullOrEmpty()) {
                        pasteFiles(pasted)
                        return@onPreviewKeyEvent true
                    }
                }
                selectedByPointer = false
                // Esc hides the floating bar for the current selection (a second Esc does what it does without it).
                val dismissesBar = event.key == Key.Escape && !touchMode && toolsEditor.hasSelection && barDismissedFor != selectionKey
                if (dismissesBar) barDismissedFor = selectionKey
                // Esc with the find bar open and nothing else to close: the bar closes, the caret stays (ui-find-replace.md §1).
                if (!dismissesBar && event.key == Key.Escape && findBar.isOpen && editor.blockSelect == null && !editor.isInlineMenuShown &&
                    editor.blockField.selection.collapsed && editor.openLink == null && editor.openChip == null && editor.formulaEdit == null &&
                    !editor.isLinkPickerOpen && editor.linkPropertyAt == null && !contextMenu.isOpen
                ) {
                    findBar.close(restoreFocus = false)
                    return@onPreviewKeyEvent true
                }
                // Esc in a block being edited, no menu open and no text selected: select mode with that block (§1).
                val active = editor.activeBlockId
                if (!dismissesBar && event.key == Key.Escape && active != null && editor.blockSelect == null && !editor.isTypeDescription && !editor.isCodeLanguageFocused &&
                    !editor.isInlineMenuShown && editor.blockField.selection.collapsed && editor.openLink == null && editor.openChip == null &&
                    editor.formulaEdit == null && !editor.isLinkPickerOpen && editor.linkPropertyAt == null && !contextMenu.isOpen
                ) {
                    enterSelectMode(active)
                    return@onPreviewKeyEvent true
                }
                dismissesBar
            },
    ) {
        PopoverFocusSink(editor, popoverKeys, linkPickerOpen = linkPickerPosition != null)
        val arrivalTint = MaterialTheme.colorScheme.secondaryContainer
        // Touch: the docked bar (and on web the on-screen keyboard under it) covers the list's bottom; the same
        // clearance as bottom padding lets the last lines and the caret scroll above them (ui-formatting-bar.md).
        val coveredAtBottom = maxOf(if (touchMode) dockedBarClearance else 0.dp, editor.spelling?.bottomClearance ?: 0.dp)
        val listPadding = if (coveredAtBottom > 0.dp) contentPadding.plusBottom(coveredAtBottom) else contentPadding
        LazyColumn(
            state = listState,
            contentPadding = listPadding,
            modifier = Modifier
                .fillMaxSize()
                .onGloballyPositioned {
                    listCoordinates = it
                    caretAutoScroll.list = it
                    corrections?.list = it
                }
                .then(
                    if (corrections == null) {
                        Modifier
                    } else {
                        Modifier.pointerInput(corrections) { with(corrections) { watchClicks() } }
                    },
                )
                .pointerInput(Unit) {
                    awaitPointerEventScope {
                        while (true) {
                            val event = awaitPointerEvent(PointerEventPass.Initial)
                            val change = event.changes.firstOrNull() ?: continue
                            // After a long press opened a menu, the rest of that touch (its release) is the menu's:
                            // the block below must not take it as a tap.
                            if (longPressSwallow.active) {
                                event.changes.forEach { it.consume() }
                                if (event.changes.none { it.pressed }) longPressSwallow.active = false
                                continue
                            }
                            if (event.type == PointerEventType.Press || event.type == PointerEventType.Move) {
                                touchMode = change.type == PointerType.Touch
                            }
                            // Only the primary button selects: a right-click opens the context menu and must
                            // leave the formatting bar as it is (no hide on press, no show on release).
                            val mouseWithoutPrimary = change.type == PointerType.Mouse && !event.buttons.isPrimaryPressed
                            if (event.type == PointerEventType.Press && !mouseWithoutPrimary) selectedByPointer = true
                            // A click elsewhere or scrolling closes the slash menu / page picker (they are above
                            // the list, so their own clicks do not arrive here).
                            if (event.type == PointerEventType.Press || event.type == PointerEventType.Scroll) {
                                editor.closeInlineMenu()
                                if (event.type == PointerEventType.Scroll) corrections?.close()
                                caretAutoScroll.onPointer()
                            }
                            pointerDown = !mouseWithoutPrimary && event.changes.any { it.pressed }
                        }
                    }
                }
                .pointerInput(editor) { consumeSecondaryPresses(accepts = ::isOnBlocks, onPress = ::openContextMenuFromPointer) }
                .pointerInput(editor) {
                    // Touch: a long press without moving opens the block's menu (after the blocks saw the press).
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        if (down.type != PointerType.Touch || !isOnBlocks(down.position)) return@awaitEachGesture
                        val ended = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                if (!change.pressed || (change.position - down.position).getDistance() > viewConfiguration.touchSlop) break
                            }
                            true
                        }
                        if (ended == null && openContextMenuFromLongPress(down.position)) longPressSwallow.active = true
                    }
                }
                .dragSelectAndLinkClicks(
                    editor, geometry, listState, { listCoordinates }, onOpenPage, pageTitle, coroutineScope, blockDrag,
                    isOwnedElsewhere = { position -> isOnTable(position) || isOnChrome(position) },
                    onOpenUnavailable = io.hiki.app.move.LocalUnavailableLinkHandler.current,
                    // A route to a place on a page (a block's Copy link) opens in the app, the rest in the browser.
                    onOpenWeb = { address -> PageRoutes.parse(address)?.let { route -> PageRoutes.open(route, onOpenPage) } ?: runCatching { uriHandler.openUri(address) } },
                    showKeyboard = { keyboardController?.show() },
                ),
        ) {
            item(key = "page-header") {
                // The properties' hover-only actions also show while the title is hovered.
                val headerHover = remember { MutableInteractionSource() }
                Column(
                    Modifier.widthIn(max = ContentMaxWidth).fillMaxWidth().hoverable(headerHover)
                        .onGloballyPositioned { chromeRows["header"] = it },
                ) {
                    header()
                    if (editor.isTypeDescription || !showTitle) return@Column
                    val pageComments = comments
                    if (pageComments == null) {
                        PageTitleField(editor, titleFocus, titleFocusWish, ::handleHistoryKey)
                    } else {
                        val headerHovered by headerHover.collectIsHoveredAsState()
                        PageTitleField(editor, titleFocus, titleFocusWish, ::handleHistoryKey) {
                            io.hiki.app.comments.TitleCommentButton(pageComments, titleHovered = headerHovered || editor.titleFocused, touch = touchMode)
                        }
                    }
                    val properties = editor.properties
                    if (properties != null) {
                        // docs/ui-properties.md: tags, type chips and the properties container under the title;
                        // 24 dp below the container to the first line of text (blocks have 3 dp padding of their own).
                        // A page without any: only the empty header's gap, its chips shown on hover or title focus.
                        // Read only: the properties' existing view-only look (values and tags read only, no type
                        // chips to add, no locks since the page itself isn't editable).
                        val capabilities = io.hiki.app.properties.LocalPropertyCapabilities.current
                        androidx.compose.runtime.CompositionLocalProvider(
                            io.hiki.app.properties.LocalPropertyCapabilities provides if (editor.readOnly) {
                                capabilities.copy(editPropertyValues = false, editPageTypes = false, pageEditable = false)
                            } else {
                                capabilities
                            },
                        ) {
                            PagePropertiesSection(
                                properties,
                                bottomSpacing = PropertiesBottomSpacing,
                                areaHoverSource = headerHover,
                                areaFocused = editor.titleFocused,
                            )
                        }
                    } else {
                        // An old iteration (docs/ui-iterations.md §4): its frozen values, read only.
                        val snapshot = editor.snapshotPresentation
                        if (snapshot != null) snapshot.Properties() else Spacer(Modifier.height(PageTitleBottomSpacing))
                    }
                    // The page discussion: below the title, above the first block (docs/comments.md §3).
                    if (pageComments != null) io.hiki.app.comments.PageDiscussion(pageComments)
                }
            }
            val selecting = editor.blockSelect
            val selectedIds = selecting?.selected.orEmpty()
            // "Embedded in": the bracket beside each embedded stretch, by block (first, inside, last).
            val bracketOf = embeddedBrackets.flatMap { bracket ->
                val first = editor.indexOf(bracket.firstBlockId)
                val last = editor.indexOf(bracket.lastBlockId)
                if (first < 0 || last < first) emptyList() else (first..last).map { index -> editor.blocks[index].id to Triple(bracket, index == first, index == last) }
            }.toMap()
            val gutter = when {
                selecting == null -> HandleGutter
                touchMode -> SelectGutterTouch
                else -> SelectGutter
            }
            itemsIndexed(editor.blocks, key = { _, block -> block.id.value }) { index, block ->
                val databases = editor.databases
                val database = databases != null && io.hiki.app.databases.DatabaseBlockText.matches(block.text)
                if (database) {
                    DisposableEffect(block.id) { onDispose { databaseRows.remove(block.id) } }
                }
                // An embed block (docs/embeds.md §3): the card with the source's blocks.
                val pageEmbeds = editor.embeds
                val embed = !database && pageEmbeds != null && io.hiki.core.embeds.EmbedConfigCodec.isEmbedText(block.text)
                val isTable = !database && !embed && block.id != editor.activeBlockId && TableMarkdown.isTable(block.text)
                if (isTable) {
                    DisposableEffect(block.id) { onDispose { tableRows.remove(block.id) } }
                }
                if (embed) {
                    DisposableEffect(block.id) { onDispose { embedRows.remove(block.id) } }
                }
                val isImage = !database && !isTable && block.id != editor.activeBlockId && io.hiki.core.markdown.ImageMarkdown.parse(block.text) != null
                if (isImage) {
                    DisposableEffect(block.id) {
                        onDispose {
                            imageRows.remove(block.id)
                            imageMenus.remove(block.id)
                        }
                    }
                }
                val rowHover = remember { MutableInteractionSource() }
                val rowHovered by rowHover.collectIsHoveredAsState()
                // The hover 💬 right of the block (docs/comments.md §3, PC only): laid out in the row's own end gutter, so
                // it sits right after the block (never over its text) and hovering it keeps the block hovered.
                val commentsLane = commentsLayout?.lane
                val hoverComment = comments != null && !touchMode && !editor.isTypeDescription &&
                    (commentsLane == io.hiki.app.comments.CommentsLane.Cards || commentsLane == io.hiki.app.comments.CommentsLane.Badges)
                val endGutter = if (hoverComment) io.hiki.app.comments.BlockCommentButtonRoom else 0.dp
                // The drop line: above this block, or below the last one.
                // A dragged callout (or quote) lifts with its body and lands as one unit (PageEditorState.moveBlock).
                val dragUnit = blockDrag.blockId?.let(editor::movedUnitOf)
                val slot = blockDrag.slot?.takeIf { dropAt -> dragUnit != null && dropAt !in dragUnit.first..dragUnit.last + 1 }
                val lineAbove = slot == index || imageDropSlot == index
                val lineBelow = (slot ?: imageDropSlot) == editor.blocks.size && index == editor.blocks.lastIndex
                // A database's line sits in the spacing around it rather than on its container.
                val lineInsetTop = if (database) DatabaseDropInsetTop else 0.dp
                val lineInsetBottom = if (database) DatabaseDropInsetBottom else 0.dp
                val dropLineColor = MaterialTheme.colorScheme.primary
                Box(
                    (if (database) Modifier.fillMaxWidth() else Modifier.widthIn(max = ContentMaxWidth).fillMaxWidth())
                        // Touch has no gutter of its own: in select mode the text column makes room for ⋮ and the checkbox.
                        .then(if (selecting != null && touchMode) Modifier.padding(start = gutter) else Modifier)
                        .extendStart(gutter, end = endGutter)
                        .selectTint(
                            selected = block.id in selectedIds,
                            previousSelected = editor.blocks.getOrNull(index - 1)?.id?.let { it in selectedIds } == true,
                            nextSelected = editor.blocks.getOrNull(index + 1)?.id?.let { it in selectedIds } == true,
                            focused = selecting?.focused == block.id,
                            textStart = gutter,
                            textEnd = endGutter,
                            tint = MaterialTheme.colorScheme.secondaryContainer,
                            ring = MaterialTheme.colorScheme.secondary,
                        )
                        .then(
                            bracketOf[block.id]?.let { (bracket, first, last) ->
                                val active = embeddedIn.isActive(bracket)
                                // Hover changes only the line's colour (embeds review round 2): no fill behind it.
                                Modifier.embeddedInBracket(first, last, if (active) bracketActiveColor else bracketColor)
                            } ?: Modifier,
                        )
                        .hoverable(rowHover)
                        .then(if (database) Modifier.onGloballyPositioned { databaseRows[block.id] = it } else Modifier)
                        .then(if (isTable) Modifier.onGloballyPositioned { tableRows[block.id] = it } else Modifier)
                        .then(if (isImage) Modifier.onGloballyPositioned { imageRows[block.id] = it } else Modifier)
                        .drawWithContent {
                            drawContent()
                            // Files dragged in get the approved images mockup's 4 dp line; a dragged block the editor's own.
                            val stroke = (if (imageDropSlot != null) ImageDropLineThickness else DropLineThickness).toPx()
                            val start = gutter.toPx()
                            val lineSize = Size(size.width - start - endGutter.toPx(), stroke)
                            val corner = CornerRadius(stroke / 2)
                            if (lineAbove) drawRoundRect(dropLineColor, Offset(start, lineInsetTop.toPx() - stroke / 2), lineSize, corner)
                            if (lineBelow) drawRoundRect(dropLineColor, Offset(start, size.height - lineInsetBottom.toPx() - stroke / 2), lineSize, corner)
                        },
                ) {
                    val pasteOffer = editor.pasteAsOffer
                    val pastedHere = pasteOffer != null && block.id in pasteOffer.pastedBlockIds
                    Box(
                        Modifier
                            .padding(start = gutter, end = endGutter)
                            .alpha(if (dragUnit != null && index in dragUnit) LiftedBlockAlpha else 1f)
                            // The blocks just pasted, while "Paste as" is open (the mockup's tint).
                            .then(if (pastedHere) Modifier.background(MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f), RoundedCornerShape(4.dp)) else Modifier),
                    ) {
                        if (pasteOffer != null && pasteOffer.pastedBlockIds.lastOrNull() == block.id) {
                            PasteAsMenu(
                                sourceTitle = pageTitle(pasteOffer.copied.pageId)?.ifBlank { "Untitled" } ?: "Untitled",
                                highlighted = editor.pasteAsHighlight,
                                onText = editor::closePasteAs,
                                onEmbed = ::pasteAsEmbed,
                            )
                        }
                        // An old iteration (docs/ui-iterations.md §4): its database blocks as their frozen tables.
                        val frozenContent = editor.snapshotPresentation?.blockContent(block.id)
                        if (frozenContent != null) {
                            FoldAway(editor, index) { frozenContent() }
                        } else if (database && databases != null) {
                            // A database block (docs/ui-databases.md): wider than the text (up to 1120 dp, proposed 17).
                            databases.openPage = onOpenPage
                            FoldAway(editor, index) { io.hiki.app.databases.DatabaseBlock(databases.state(block.id)) }
                        } else if (embed && pageEmbeds != null) {
                            val embedConfig = remember(block.text) { io.hiki.core.embeds.EmbedConfigCodec.parse(block.text) }
                            val canEdit = !editor.readOnly
                            // The embedded blocks draw this page's find matches (docs/ui-find-replace.md §3.2, §4).
                            FoldAway(editor, index) {
                            androidx.compose.runtime.CompositionLocalProvider(LocalHostFindBar provides editor.findBar) {
                            io.hiki.app.embeds.EmbedBlock(
                                blockText = block.text,
                                embeds = pageEmbeds,
                                touch = touchMode,
                                hostBlockId = block.id,
                                historyKey = ::handleHistoryKey,
                                comments = comments,
                                modifier = Modifier.onGloballyPositioned { embedRows[block.id] = it },
                                actions = io.hiki.app.embeds.EmbedActions(
                                    openSource = { sourcePageId, firstBlock -> PageRoutes.open(PageRoutes.Route(sourcePageId, firstBlock), onOpenPage) },
                                    editRange = embedConfig?.takeIf { canEdit && pageEmbeds.canCreateEmbeds }?.let { config ->
                                        {
                                            // The caret may be in an embed (its source's editor has the tools then): it
                                            // leaves it, the request is this page's (embeds review round 1).
                                            pageEmbeds.stopEditing()
                                            editor.embedRequest = EmbedRequest(block.id, config.source)
                                        }
                                    },
                                    convertToCopy = if (canEdit) { copies -> editor.convertEmbedToCopy(block.id, copies.map { it.text }) } else null,
                                    remove = if (canEdit) { { deleteBlock(block.id) } } else null,
                                    copyLink = { sourcePageId, firstBlock ->
                                        if (firstBlock != null) coroutineScope.launch { writeClipboardText(clipboard, blockLink(sourcePageId, firstBlock)) }
                                    },
                                ),
                            )
                            }
                            }
                        } else if (isTable) {
                            val tableState = tables.state(block.id)
                            FoldAway(editor, index) {
                            TableBlock(
                                editor = editor,
                                blockId = block.id,
                                text = block.text,
                                state = tableState,
                                styles = styles,
                                pageTitle = pageTitle,
                                openMenu = { groups, anchor, at -> openTableMenu(tableState, { withEmbeddedIn(block.id, groups()) }, anchor, at) },
                                onHistoryKey = ::handleHistoryKey,
                                onOpenPage = onOpenPage,
                            )
                            }
                        } else if (isImage) {
                            FoldAway(editor, index) {
                            io.hiki.app.images.ImageBlock(
                                editor = editor,
                                blockId = block.id,
                                text = block.text,
                                images = shownImages,
                                insertion = imageInsertion,
                                platform = imagePlatform,
                                dropOver = imageDropOnPlaceholder && editor.isImagePlaceholder(block.id),
                                openMenu = { groups, anchor, at -> openImageMenu({ withEmbeddedIn(block.id, groups()) }, anchor, at) },
                                registerMenu = { groups -> imageMenus[block.id] = groups },
                                onHistoryKey = ::handleHistoryKey,
                            )
                            }
                        } else {
                            val shownText = if (block.id == editor.activeBlockId) editor.blockField.text else block.text
                            if (placeholder != null && editor.blocks.size == 1 && shownText.isEmpty()) {
                                Text(
                                    placeholder,
                                    style = styles.textStyleFor(BlockKind.Paragraph).copy(color = MaterialTheme.colorScheme.outline),
                                    modifier = Modifier.padding(blockPadding(BlockKind.Paragraph)),
                                )
                            }
                            // Quotes and callouts (docs/callouts.md): bars and tonal boxes around the block, folding.
                            val showsPill = comments != null && commentsLayout?.lane == io.hiki.app.comments.CommentsLane.Pills &&
                                comments.threadsOn(block.id).isNotEmpty()
                            Column {
                                ContainerFrame(editor, index, styles) {
                                    // A heading reached from the outline is tinted briefly (docs/ui-outline.md §4).
                                    Box(Modifier.fillMaxWidth().outlineArrivalTint(editor, block, arrivalTint)) {
                                        if (block.id == editor.activeBlockId) {
                                            ActiveBlock(editor, block.id, styles, geometry, blockFocus, focusWish, ::handleHistoryKey)
                                        } else {
                                            InactiveBlock(editor, index, block, styles, geometry, pageTitle)
                                        }
                                    }
                                }
                                // Phones: a pill under the block opens its threads in a bottom sheet (docs/comments.md §3).
                                if (showsPill && comments != null) io.hiki.app.comments.BlockCommentPill(comments, block.id)
                            }
                        }
                    }
                    bracketOf[block.id]?.let { (bracket, _, _) ->
                        EmbeddedInTarget(bracket, bracket.hostPageIds.mapNotNull { hostId -> pageTitle(hostId)?.let { hostId to it } }, embeddedIn)
                    }
                    // Select mode: a click on the block toggles it (no caret), over everything the block shows.
                    if (selecting != null) {
                        SelectRowOverlay(block.id, onClick = { shift -> selectClick(block.id, shift) }, Modifier.matchParentSize().padding(start = gutter, end = endGutter))
                    }
                    // PC only: touch opens the menu with a long press and has no handle (select mode shows it on touch too).
                    // A folded block has none: even transparent, the handle would keep its row 30 dp tall.
                    if ((!touchMode || selecting != null) && !editor.isTypeDescription && !editor.isHidden(index)) {
                        val handleTop = if (embed) {
                            io.hiki.app.embeds.EmbedHandleTop
                        } else if (database) {
                            io.hiki.app.databases.DatabaseMetrics.let { metrics -> metrics.BlockSpacingAbove + metrics.BlockPaddingTop + (metrics.ViewBarMinHeight - HandleSize) / 2 }
                        } else if (isTable) {
                            TableMetrics.blockHandleTop(HandleSize)
                        } else if (isImage) {
                            ImageHandleTop
                        } else if (BlockSyntax.of(block.text).kind == BlockKind.CodeBlock && (block.id != editor.activeBlockId || codeContentRange(block.text) != null)) {
                            // Centred on the code block's header.
                            6.dp + (CodeHeaderHeight - HandleSize) / 2
                        } else {
                            val kind = BlockSyntax.of(block.text).innerKind
                            val lineHeight = styles.textStyleFor(kind).lineHeight
                            val lineHeightDp = if (lineHeight.isSp) with(density) { lineHeight.toDp() } else HandleSize
                            // A quote's or callout's insets above the text (ContainerFrame).
                            val frameTop = BlockFrames.of(editor.containerStructure.getOrNull(index).orEmpty(), index, editor::isFoldable, editor::isCollapsed).topInset
                            frameTop + blockPadding(kind).calculateTopPadding() + (lineHeightDp - HandleSize) / 2
                        }
                        if (selecting != null && !editor.isHidden(index)) {
                            SelectCheckbox(
                                blockId = block.id,
                                checked = block.id in selectedIds,
                                locked = selecting.isLocked(block.id),
                                onClick = { shift -> selectClick(block.id, shift) },
                                modifier = Modifier.offset(x = gutter - 40.dp, y = handleTop + HandleSize / 2 - 20.dp),
                            )
                        }
                        BlockHandle(
                            visible = (rowHovered || selecting != null) && !editor.isHidden(index),
                            acceptsTouch = selecting != null,
                            dragging = blockDrag.blockId == block.id,
                            drag = blockDrag,
                            onClick = { handle, shift ->
                                // Shift+click on ⋮: select mode with this block; in select mode it extends from the anchor.
                                if (shift && !touchMode && !editor.isTypeDescription) {
                                    if (editor.blockSelect == null) enterSelectMode(block.id) else selectClick(block.id, shift = true)
                                    return@BlockHandle
                                }
                                val box = boxCoordinates?.takeIf { it.isAttached } ?: return@BlockHandle
                                val top = box.localPositionOf(handle, Offset.Zero)
                                val line = MenuAvoidLine(top.y, top.y + handle.size.height)
                                // The caret stays where it is: the menu acts on this block.
                                if (editor.readOnly) {
                                    // Read only: Comment and Copy link for any block (no editing items).
                                    openHandleMenu(block.id, top, line)
                                } else if (database) {
                                    openDatabaseMenu(block.id, top, line, fromHandle = true)
                                    editor.requestFieldFocus()
                                } else if (isImage) {
                                    val imageGroups = imageMenus[block.id] ?: return@BlockHandle
                                    val groups = { withEmbeddedIn(block.id, imageGroups()) }
                                    editor.selectImage(block.id)
                                    menuDatabase = null
                                    menuHandleBlock = null
                                    menuMistake = null
                                    menuTableGroups = groups
                                    menuTableState = null
                                    contextMenu.open(top, fromKeyboard = false, groups(), line)
                                } else if (isTable) {
                                    val tableState = tables.state(block.id)
                                    val tableGroups = tableState.blockMenuGroups ?: return@BlockHandle
                                    val groups = { withEmbeddedIn(block.id, tableGroups()) }
                                    menuDatabase = null
                                    menuHandleBlock = null
                                    menuMistake = null
                                    menuTableGroups = groups
                                    menuTableState = tableState
                                    contextMenu.open(top, fromKeyboard = false, groups(), line)
                                } else {
                                    openHandleMenu(block.id, top, line)
                                }
                            },
                            onDragStart = {
                                // Read only: blocks don't move; nor in select mode.
                                if (editor.readOnly || editor.blockSelect != null) return@BlockHandle
                                contextMenu.close()
                                editor.closeInlineMenu()
                                blockDrag.blockId = block.id
                            },
                            onDragTo = { position, handle ->
                                val list = listCoordinates?.takeIf { it.isAttached } ?: return@BlockHandle
                                blockDrag.pointerY = list.localPositionOf(handle, position).y
                                blockDrag.slot = dropSlot(blockDrag.pointerY)?.let { dropAt -> editor.dropSlotFor(block.id, dropAt) }
                            },
                            onDragEnd = { released ->
                                val dragged = blockDrag.blockId
                                val target = blockDrag.slot
                                blockDrag.blockId = null
                                blockDrag.slot = null
                                if (released && dragged != null && target != null) editor.moveBlock(dragged, target)
                            },
                            modifier = Modifier.padding(top = handleTop, start = if (selecting != null) 0.dp else (HandleGutter - HandleSize) / 2),
                        )
                        // Centred on the same first line as the handle.
                        if (hoverComment && comments != null && rowHovered && !editor.isHidden(index)) {
                            io.hiki.app.comments.BlockCommentButton(comments, block.id, lineCentre = handleTop + HandleSize / 2, Modifier.align(Alignment.TopEnd))
                        }
                    }
                    // A heading's fold chevron (docs/editor.md §16): left of ⋮ (in its place on touch). Shown on hover, always
                    // while collapsed or on touch; not in select mode (the checkbox takes the gutter).
                    val headingSyntax = BlockSyntax.of(block.text)
                    if (!database && !embed && !isTable && !isImage && selecting == null && !editor.isTypeDescription &&
                        io.hiki.core.markdown.HeadingSections.levelOf(headingSyntax) != null && editor.isHeadingFoldable(index) && !editor.isHidden(index)
                    ) {
                        val kind = headingSyntax.innerKind
                        val lineHeight = styles.textStyleFor(kind).lineHeight
                        val lineHeightDp = if (lineHeight.isSp) with(density) { lineHeight.toDp() } else HandleSize
                        val frameTop = BlockFrames.of(editor.containerStructure.getOrNull(index).orEmpty(), index, editor::isFoldable, editor::isCollapsed).topInset
                        val chevronTop = frameTop + blockPadding(kind).calculateTopPadding() + (lineHeightDp - HandleSize) / 2
                        val collapsed = editor.isHeadingCollapsed(index)
                        HeadingFoldChevron(
                            collapsed = collapsed,
                            visible = collapsed || touchMode || rowHovered,
                            onToggle = { editor.toggleHeadingFold(block.id) },
                            modifier = Modifier.offset(x = headingChevronStart(touchMode, listPadding.calculateStartPadding(androidx.compose.ui.platform.LocalLayoutDirection.current)), y = chevronTop),
                        )
                    }
                }
            }
            item(key = "page-end") {
                // Clicking below the last block continues editing at its end.
                Spacer(
                    Modifier.fillMaxWidth().height(endSpacing).pointerInput(editor) {
                        awaitEachGesture {
                            awaitFirstDown()
                            val up = waitForUpOrCancellation() ?: return@awaitEachGesture
                            up.consume()
                            // In select mode a click below the last block leaves it.
                            if (editor.blockSelect != null) editor.leaveSelectMode() else editor.focusEnd()
                        }
                    },
                )
            }
            if (footer != null) {
                item(key = "page-footer") {
                    Box(Modifier.widthIn(max = ContentMaxWidth).fillMaxWidth().onGloballyPositioned { chromeRows["footer"] = it }) { footer() }
                }
            }
        }
        // RTC R4 (docs/ui-rtc-carets.md): others' carets over the blocks, and the user's own caret sent to them.
        if (pageCarets != null) {
            RemoteCaretLayer(editor, geometry, tables, listState, pageCarets, caretLayer, touchMode)
            ReportLocalCaret(editor, geometry, tables, pageCarets)
        }
        // Comments: tints, the margin's cards or badges (docs/comments.md §3); the hover 💬 is in each block's row.
        if (comments != null && commentsLayout != null) {
            CommentsLayer(editor, geometry, listState, comments, commentsLayout)
        }
        EditorScrollbar(listState, onDrag = editor::closeInlineMenu)
        // docs/ui-spelling.md: the session follows the page; the Fixes chip and the corrections at the word.
        editor.spelling?.let { spelling -> PageSpellingFeed(spelling, listState) }
        if (corrections != null) SpellingOverlay(corrections, touchMode, isCovered = contextMenu.isOpen || pointerDown && editor.hasSelection)
        val historyStep: (ShellShortcut) -> Unit = { shortcut -> onHistoryShortcut(shortcut) }
        val commentBar = toolsComments?.takeIf { it.canComment }?.let { pageComments ->
            CommentBarAction(
                canEdit = pageComments.rights?.canEdit != false,
                enabled = toolsEditor.multiSelection == null && toolsEditor.activeBlockId != null,
                shortcut = commentShortcut,
                onClick = { startComment() },
            )
        }
        if (touchMode && editor.blockSelect == null) {
            val dockedCompact = editorWidth != Dp.Unspecified && editorWidth < DockedBarSinglePageWidth
            FormattingBar(
                editor = toolsEditor,
                pages = linkablePages,
                compact = dockedCompact,
                dock = barDock,
                onUndo = { historyStep(ShellShortcut.Undo) },
                onRedo = { historyStep(ShellShortcut.Redo) },
                comment = commentBar,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    // Above the on-screen keyboard (web: the iPad's keyboard covers the canvas; 0 elsewhere).
                    .padding(bottom = keyboardInset)
                    .padding(horizontal = if (dockedCompact) 8.dp else 16.dp, vertical = if (isOnScreenKeyboardShown()) 8.dp else 16.dp)
                    .onGloballyPositioned { bar -> dockedBarTop = boxCoordinates?.takeIf { it.isAttached }?.localPositionOf(bar, Offset.Zero)?.y },
            )
        }
        // The shell's snackbar stays above the docked bar (docs/ui-snackbar.md, "Placement"); the editor reaches down
        // to the bottom of the content area, where the snackbar sits.
        // The find bar (docs/ui-find-replace.md §2.1, §8): bottom-centre of the content area, 16 dp up (above the keyboard),
        // or 8 dp above the docked formatting bar on touch; while a block is edited there, only its search row.
        var findBarTop by remember { mutableStateOf<Float?>(null) }
        val findDensity = LocalDensity.current
        val contentWidth = boxCoordinates?.size?.width?.let { width -> with(findDensity) { width.toDp() } }
        val formattingDocked = touchMode && editor.blockSelect == null
        val findBottom = if (formattingDocked && dockedBarClearance > 0.dp) dockedBarClearance + 8.dp else keyboardInset + 16.dp
        val findMotion = MaterialTheme.motionScheme
        AnimatedVisibility(
            visible = findBar.isOpen && contentWidth != null,
            enter = fadeIn(findMotion.fastEffectsSpec()) + scaleIn(findMotion.fastSpatialSpec(), initialScale = 0.8f),
            exit = fadeOut(findMotion.fastEffectsSpec()) + scaleOut(findMotion.fastSpatialSpec(), targetScale = 0.8f),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = findBottom)
                .onGloballyPositioned { bar -> findBarTop = boxCoordinates?.takeIf { it.isAttached }?.localPositionOf(bar, Offset.Zero)?.y },
        ) {
            io.hiki.app.editor.find.FindBar(
                state = findBar,
                contentWidth = contentWidth ?: 0.dp,
                searchRowOnly = formattingDocked && toolsEditor.activeBlockId != null && !findBar.hasFocus,
                onReplaceAll = {
                    val outcome = findBar.find.replaceAll()
                    if (outcome != null && outcome.replaced > 0) {
                        val message = io.hiki.app.editor.find.FindTexts.replacedAll(outcome, editor::titleOf)
                        coroutineScope.launch {
                            val committed = outcome.write?.submitted?.await() as? SubmitResult.Committed
                            // Shown from the shell's scope (post), not this editor's: a snackbar waiting in a coroutine
                            // here went with it when that was cancelled, long before its 10 s (find review).
                            snackbars?.post(message, if (committed != null) "Undo" else null) {
                                if (committed != null) snackbars.runHistoryStep { editor.undoIfNewest(committed.operation.operationId) }
                            }
                        }
                    }
                },
            )
        }
        LaunchedEffect(findBar, findBar.revealRequest) {
            if (findBar.revealRequest == 0 || !findBar.isOpen) return@LaunchedEffect
            val insetPx = with(findDensity) { 16.dp.toPx() }
            revealFindMatch(
                findBar, editor, geometry, listState,
                list = { listCoordinates },
                visibleBottom = {
                    val list = listCoordinates?.takeIf { it.isAttached }
                    val box = boxCoordinates?.takeIf { it.isAttached }
                    val top = findBarTop
                    if (list == null || box == null || top == null) null else list.localPositionOf(box, Offset(0f, top)).y
                },
                inset = insetPx,
            )
        }
        val findClearance = run {
            val top = findBarTop
            val boxHeight = boxCoordinates?.size?.height
            if (findBar.isOpen && top != null && boxHeight != null) with(findDensity) { (boxHeight - top).toDp() }.coerceAtLeast(0.dp) else 0.dp
        }
        val snackbarPlacement = LocalHikiSnackbarPlacement.current
        if (snackbarPlacement != null) {
            val clearance = maxOf(if (touchMode) dockedBarClearance else 0.dp, findClearance)
            SideEffect { snackbarPlacement.bottomClearance = clearance }
            DisposableEffect(snackbarPlacement) { onDispose { snackbarPlacement.bottomClearance = 0.dp } }
        }
        if (!touchMode) {
            val wantBar = toolsEditor.hasSelection && !pointerDown && selectionKey != barDismissedFor
            var barVisible by remember { mutableStateOf(false) }
            LaunchedEffect(wantBar, selectionKey) {
                // A pointer selection shows the bar on release; a keyboard selection once it has been still for a
                // moment (each change restarts the wait). Typing collapses the selection, which hides the bar.
                if (wantBar && !barVisible && !selectedByPointer) delay(KEYBOARD_SELECTION_SETTLE_MILLIS)
                barVisible = wantBar
            }
            val motionScheme = MaterialTheme.motionScheme
            // Where the bar was put, kept while it is up (a format applied does not move it); a new showing starts afresh.
            val barPosition = remember { FloatingBarPosition() }
            SideEffect { barPosition.isShown = barVisible }
            AnimatedVisibility(
                visible = barVisible,
                enter = fadeIn(motionScheme.fastEffectsSpec()) + scaleIn(motionScheme.fastEffectsSpec(), initialScale = 0.86f),
                exit = fadeOut(motionScheme.fastEffectsSpec()) + scaleOut(motionScheme.fastEffectsSpec(), targetScale = 0.86f),
                modifier = Modifier.placeAboveSelection(barPosition) { selectionAnchor(toolsEditor, toolsGeometry, listState, boxCoordinates) },
            ) {
                FormattingBar(
                    editor = toolsEditor,
                    pages = linkablePages,
                    compact = compactBar,
                    onUndo = { historyStep(ShellShortcut.Undo) },
                    onRedo = { historyStep(ShellShortcut.Redo) },
                    comment = commentBar,
                    modifier = Modifier.testTag(FLOATING_FORMATTING_BAR_TAG),
                )
            }
        }
        // Select mode (docs/select-blocks.md): the toolbar, the key target, Move to…'s page picker.
        val selectState = editor.blockSelect
        if (selectState != null && selectToolbar != null) {
            Box(Modifier.size(1.dp).focusRequester(selectModeFocus).focusable().onPreviewKeyEvent(::handleSelectModeKey))
            selectToolbar(selectState)
        } else if (selectState != null) {
            Box(Modifier.size(1.dp).focusRequester(selectModeFocus).focusable().onPreviewKeyEvent(::handleSelectModeKey))
            val selection = selectState.orderedSelection
            fun leaveAfter(action: () -> Unit) {
                action()
                editor.leaveSelectMode()
            }
            val commands = SelectModeCommands(
                comment = if (comments?.canComment == true) ::commentOnSelectedBlock else null,
                clearFormatting = {
                    val changed = editor.clearBlocksFormatting(selection)
                    if (changed == 0) snackbars?.post("Nothing to clear", null)
                },
                turnInto = { kind -> leaveAfter { editor.setBlocksKind(selection, kind) } },
                copyMarkdown = { copySelectedMarkdown() },
                embedElsewhere = if (editor.embeds?.canCreateEmbeds == true) ({ selectEmbedPicker = true }) else null,
                duplicate = ::duplicateSelectedBlocks,
                moveTo = { selectMovePicker = true },
                copyLinks = {
                    val links = selection.joinToString("\n") { blockLink(editor.pageId, it) }
                    coroutineScope.launch { writeClipboardText(clipboard, links) }
                    snackbars?.post(if (selection.size == 1) "Copied block link" else "Copied ${selection.size} block links", null)
                },
                copyAsEmbed = if (editor.embeds?.canCreateEmbeds != true) null else ({
                    // The embed's own text: pasted anywhere in the workspace it is the embed (embeds.md §1.2).
                    val text = editor.embedTextOf(selection)
                    if (text != null) {
                        coroutineScope.launch { writeClipboardText(clipboard, text) }
                        snackbars?.post("Copied as embed", null)
                    }
                }),
                delete = ::deleteSelectedBlocks,
                // The page pickers are menus anchored at the toolbar's button (embeds review round 1).
                embedElsewherePicker = {
                    if (selectEmbedPicker) {
                        io.hiki.app.editor.select.PagePickerMenu(
                            title = "Embed ${io.hiki.app.editor.select.blocksText(selectState.count)} in",
                            pages = linkablePages,
                            recentPageIds = editor.recentPageIds,
                            currentPageId = editor.pageId,
                            placement = io.hiki.app.ui.menu.HikiMenuPlacement.Above,
                            onDismiss = { selectEmbedPicker = false },
                            onPick = { page ->
                                selectEmbedPicker = false
                                val embedding = selection
                                editor.leaveSelectMode()
                                coroutineScope.launch {
                                    editor.appendEmbedTo(embedding, page.id)?.await() as? SubmitResult.Committed ?: return@launch
                                    val title = page.title.ifBlank { "Untitled" }
                                    if (snackbars?.show("Embedded in $title", "Open") == true) onOpenPage(page.id)
                                }
                            },
                        )
                    }
                },
                moveToPicker = {
                    if (selectMovePicker) {
                        io.hiki.app.editor.select.PagePickerMenu(
                            title = "Move ${io.hiki.app.editor.select.blocksText(selectState.count)} to",
                            pages = linkablePages,
                            excluded = setOf(editor.pageId),
                            recentPageIds = editor.recentPageIds,
                            placement = io.hiki.app.ui.menu.HikiMenuPlacement.Above,
                            onDismiss = { selectMovePicker = false },
                            onPick = { page ->
                                selectMovePicker = false
                                val moving = selection
                                val count = selectState.count
                                editor.leaveSelectMode()
                                coroutineScope.launch {
                                    val (deferred, moved) = editor.moveBlocksToPage(moving, page.id)
                                    val result = deferred?.await() as? SubmitResult.Committed ?: return@launch
                                    val title = page.title.ifBlank { "Untitled" }
                                    val message = if (moved >= moving.size) "Moved ${io.hiki.app.editor.select.blocksText(count)} to $title" else "Moved $moved of ${moving.size} blocks to $title"
                                    if (snackbars?.show(message, "Undo") == true) snackbars.runHistoryStep { editor.undoIfNewest(result.operation.operationId) }
                                }
                            },
                        )
                    }
                },
            )
            val (actions, trailing) = selectToolbarActions(
                count = selectState.count,
                contiguous = selectState.isContiguous,
                canEdit = !editor.readOnly,
                currentKind = editor.commonKind(selection),
                docked = touchMode,
                commands = commands,
            )
            io.hiki.app.editor.select.BlockSelectToolbar(
                count = selectState.count,
                actions = actions,
                trailing = trailing,
                onClose = { editor.leaveSelectMode() },
                docked = touchMode,
                onSelectAll = selectState::selectAll,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        } else if (selectMovePicker || selectEmbedPicker) {
            selectMovePicker = false
            selectEmbedPicker = false
        }
        // `/embed` and Edit range (docs/embeds.md §1.1): the page search menu at the caret, then the range picker dialog.
        // Inside an embed `/embed` writes into the source page (its editor), through this page's embeds; a range that
        // holds this page's embed of it would show itself and is refused (§6.6). Edit range is always this page's own
        // request, also while the caret is in an embed (embeds review round 1: it was looked for on the embed's editor).
        val requestEditor = if (editor.embedRequest != null) editor else toolsEditor
        val embedRequest = requestEditor.embedRequest
        val requestEmbeds = editor.embeds
        if (embedRequest != null && requestEmbeds != null) {
            val requestGeometry = if (requestEditor === editor) geometry else toolsGeometry
            // The menu's anchor: this box, so the caret's line is in its coordinates.
            Box(Modifier.matchParentSize()) {
                io.hiki.app.embeds.EmbedPickers(
                    request = embedRequest,
                    host = requestEditor,
                    embeds = requestEmbeds,
                    pages = linkablePages,
                    outerEmbed = embedTools?.takeIf { requestEditor !== editor }?.let { view -> editor.pageId to view.hostBlockId },
                    recentPageIds = editor.recentPageIds,
                    caretLine = { pickerCaretLine(requestGeometry, embedRequest.blockId, embedRequest.caretOffset, boxCoordinates) },
                    onEmbed = { text ->
                        requestEditor.embedRequest = null
                        if (embedRequest.editing != null) requestEditor.replaceEmbed(embedRequest.blockId, text) else requestEditor.insertEmbed(embedRequest.blockId, text)
                    },
                    onDismiss = { requestEditor.embedRequest = null },
                )
            }
        }
        // The slash menu and the [[ page picker: above the blocks (and, on touch, above the docked bar), not focusable.
        InlineMenuOverlay(
            editor = toolsEditor,
            anchor = { inlineMenuAnchor(toolsEditor, toolsGeometry, listState, boxCoordinates) },
            bottomLimit = { if (touchMode) dockedBarTop else null },
        )
        // The docked bar's +: over the blocks and the bar, so a tap on either closes it.
        if (touchMode && editor.blockSelect == null) InsertMenuOverlay(toolsEditor, barDock) else SideEffect { barDock.closeInsert() }
        HikiContextMenuPopup(contextMenu, if (contextMenu.isOpen) contextMenuGroups() else emptyList())
        imageInsertion.dialog?.let { dialog -> io.hiki.app.images.ImageInsertionDialog(dialog) }
        InlineFormulaOverlays(toolsEditor, toolsGeometry, listState, boxCoordinates, linkablePages, onOpenPage)
        MathPreviewBubble(toolsEditor, toolsGeometry, listState, boxCoordinates, styles)
        LinkPickerMenu(
            editor = editor,
            pages = linkablePages,
            expanded = linkPickerPosition != null,
            onClose = { linkPickerPosition = null },
            offset = linkPickerPosition?.round(),
        )
        // Ctrl/Cmd+K with text selected: the same picker under the selection (pages or a pasted URL).
        if (toolsEditor.isLinkPickerOpen) {
            val activeId = toolsEditor.activeBlockId
            val selection = toolsEditor.blockField.selection
            val anchor = activeId?.let { caretAnchor(toolsGeometry, boxCoordinates, it, selection.min) }
            val end = activeId?.let { caretAnchor(toolsGeometry, boxCoordinates, it, selection.max) }
            LinkPickerMenu(
                editor = toolsEditor,
                pages = linkablePages,
                expanded = true,
                onClose = toolsEditor::closeLinkPicker,
                offset = IntOffset(anchor?.left ?: 0, (end?.bottom ?: anchor?.bottom ?: 0) + with(LocalDensity.current) { 6.dp.roundToPx() }),
            )
        }
        LinkPopoverOverlay(toolsEditor, toolsGeometry, boxCoordinates, linkablePages, onOpenPage)
        // docs/scheduler.md §2.1: the Remind me popover of `/remind`, `/date` or a clicked date chip.
        DateChipOverlay(toolsEditor, toolsGeometry, boxCoordinates)
        // docs/ui-files.md: the `/file` menu at the caret.
        val filePicker = toolsEditor.filePicker
        if (filePicker != null && pageFiles != null && fileInsertion != null) {
            // The menu's anchor: this box, so the caret's line is in its coordinates.
            Box(Modifier.matchParentSize()) {
                val caretLine = remember(filePicker) { pickerCaretLine(toolsGeometry, filePicker.at.blockId, filePicker.at.offset, boxCoordinates) }
                io.hiki.app.files.FilePickerMenu(
                    controller = pageFiles,
                    initialQuery = filePicker.query,
                    caretLine = caretLine ?: io.hiki.app.editor.select.PagePickerLine(0, 0, 0),
                    onUpload = { name ->
                        toolsEditor.closeFilePicker()
                        fileInsertion.pick(toolsEditor, filePicker.at, name)
                    },
                    onPick = { entry ->
                        toolsEditor.closeFilePicker()
                        fileInsertion.insert(toolsEditor, filePicker.at, entry)
                    },
                    onDismiss = toolsEditor::closeFilePicker,
                )
            }
        }
        // The stand-in for a selection across blocks: focused while blocks are selected, never visible.
        BasicTextField(
            state = editor.selectionField,
            readOnly = editor.readOnly,
            inputTransformation = editor.selectionInputTransformation,
            lineLimits = TextFieldLineLimits.SingleLine,
            // Far outside the window: also its selection handles and toolbar, which alpha does not hide.
            modifier = Modifier
                .offset(x = (-10_000).dp)
                .size(1.dp)
                .alpha(0f)
                .focusRequester(selectionFocus)
                .onFocusChanged { state -> editor.onSelectionFieldFocusChanged(state.isFocused) }
                .onPreviewKeyEvent(::handleSelectionKey),
        )
    }
}

/**
 * Where Shift+F10 opens the context menu and the line it keeps clear of, in [box] coordinates: the caret's line in the
 * active block (the selection's focus end), the selected rows of a selection across blocks.
 */
private fun contextMenuKeyAnchor(
    editor: PageEditorState,
    geometry: EditorGeometry,
    listState: LazyListState,
    boxCoordinates: LayoutCoordinates?,
): Pair<Offset, MenuAvoidLine>? {
    val box = boxCoordinates?.takeIf { it.isAttached } ?: return null
    val activeId = editor.activeBlockId
    if (activeId != null) {
        val entry = geometry.find(activeId) ?: return null
        val layout = entry.layout ?: return null
        val text = entry.text?.takeIf { it.isAttached } ?: return null
        val offset = entry.layoutOffsetOf(editor.blockField.selection.end, layout)
        val line = layout.getLineForOffset(offset)
        val origin = box.localPositionOf(text, Offset.Zero)
        val caretBottomLeft = box.localPositionOf(text, layout.getCursorRect(offset).bottomLeft)
        return caretBottomLeft to MenuAvoidLine(origin.y + layout.getLineTop(line), origin.y + layout.getLineBottom(line))
    }
    val anchor = selectionAnchor(editor, geometry, listState, boxCoordinates) ?: return null
    return Offset(anchor.centerX, anchor.bottom) to MenuAvoidLine(anchor.top, anchor.bottom)
}

/** Test tag of the floating formatting bar (mouse and keyboard). */
internal const val FLOATING_FORMATTING_BAR_TAG = "hiki-floating-formatting-bar"

/** A keyboard selection must be still this long before the formatting bar shows. */
private const val KEYBOARD_SELECTION_SETTLE_MILLIS = 150L

/** How long the find bar waits after a page change before it searches again (docs/ui-find-replace.md §6.4). */
private const val FIND_REFRESH_DEBOUNCE_MILLIS = 100L

/**
 * The selection's first line in editor coordinates: where the floating bar points to. [lineKey] identifies that line
 * (block and line).
 */
private class SelectionAnchor(val centerX: Float, val top: Float, val bottom: Float, val lineKey: Any)

/** Read during layout: follows scrolling (layoutInfo) and selection changes. */
private fun selectionAnchor(
    editor: PageEditorState,
    geometry: EditorGeometry,
    listState: LazyListState,
    boxCoordinates: LayoutCoordinates?,
): SelectionAnchor? {
    val box = boxCoordinates?.takeIf { it.isAttached } ?: return null
    listState.layoutInfo
    val activeId = editor.activeBlockId
    // The table cell being edited (ui-tables.md "Markdown in cells"): its field's geometry, like the active block's.
    val cell = editor.editingCell.takeIf { activeId == null }
    if (activeId != null || cell != null) {
        val selection = if (cell != null) cell.field.selection else editor.blockField.selection
        if (selection.collapsed) return null
        val entry = (if (cell != null) cell.entry else activeId?.let(geometry::find)) ?: return null
        val layout = entry.layout ?: return null
        val text = entry.text?.takeIf { it.isAttached } ?: return null
        val length = layout.layoutInput.text.length
        val end = entry.layoutOffsetOf(selection.max, layout).coerceIn(0, length)
        val start = entry.layoutOffsetOf(selection.min, layout).coerceIn(0, end)
        val bounds = layout.getPathForRange(start, end).getBounds()
        val firstLine = layout.getLineForOffset(start)
        val firstLineTop = layout.getLineTop(firstLine)
        val origin = box.localPositionOf(text, Offset.Zero)
        return SelectionAnchor(
            centerX = origin.x + bounds.center.x,
            top = origin.y + firstLineTop,
            bottom = origin.y + bounds.bottom,
            lineKey = (cell?.blockId ?: activeId) to firstLine,
        )
    }
    val bounds = editor.selectionBounds ?: return null
    val rows = listOf(bounds.startIndex, bounds.endIndex).mapNotNull { index ->
        editor.blocks.getOrNull(index)?.let { geometry.find(it.id)?.row?.takeIf { row -> row.isAttached } }
    }
    if (rows.isEmpty()) return null
    val first = box.localBoundingBoxOf(rows.first(), clipBounds = false)
    val last = box.localBoundingBoxOf(rows.last(), clipBounds = false)
    return SelectionAnchor(
        centerX = first.center.x,
        top = first.top,
        bottom = last.bottom,
        lineKey = "blocks" to editor.blocks.getOrNull(bounds.startIndex)?.id,
    )
}

/**
 * The floating bar's horizontal position while it is up: [FormattingBarPlacement] decides whether it stays or moves; a
 * move is a jump (only showing and hiding animate: fade and scale, user decision 2026-11-19). Vertically the bar always
 * follows its line at once (scrolling, a taller heading).
 */
private class FloatingBarPosition {
    private var placed: FormattingBarPlacement.Placed? = null
    private var shownCenterX = 0f

    /** False once the bar is hiding (it fades out where it is), so the next showing is placed afresh. */
    var isShown: Boolean = false

    /** Called while placing: the bar's left edge. */
    fun x(anchor: SelectionAnchor, barWidth: Int, containerWidth: Int, margin: Int, threshold: Int): Int {
        if (!isShown) {
            placed = null
            return (shownCenterX - barWidth / 2f).roundToInt()
        }
        val target = FormattingBarPlacement.Target(anchor.lineKey, anchor.centerX)
        val resolved = FormattingBarPlacement.resolveX(placed, target, barWidth, containerWidth, margin, threshold)
        placed = FormattingBarPlacement.Placed(resolved, anchor.lineKey)
        shownCenterX = resolved
        return (resolved - barWidth / 2f).roundToInt()
    }
}

/** How far the bar's centred place may be from where it is before it moves (proposed — for user review). */
private val BarMoveThreshold = 48.dp

/**
 * Centres the bar over the anchor (so a button springing wider grows it both ways), 8 dp above the selection's first
 * line, or below the selection when there is no room above. While the bar is up it keeps its x unless the centred
 * place is far away ([FloatingBarPosition]).
 */
private fun Modifier.placeAboveSelection(
    position: FloatingBarPosition,
    anchor: () -> SelectionAnchor?,
): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
    layout(constraints.maxWidth, constraints.maxHeight) {
        val currentAnchor = anchor() ?: return@layout
        val margin = 16.dp.roundToPx()
        val gap = 8.dp.roundToPx()
        val x = position.x(currentAnchor, placeable.width, constraints.maxWidth, margin, BarMoveThreshold.roundToPx())
        val above = currentAnchor.top.toInt() - placeable.height - gap
        val y = if (above >= gap) above else currentAnchor.bottom.toInt() + gap
        placeable.place(x, y)
    }
}

@Composable
private fun BoxScope.EditorScrollbar(listState: LazyListState, onDrag: () -> Unit) {
    val interactionSource = remember { MutableInteractionSource() }
    LaunchedEffect(interactionSource) {
        interactionSource.interactions.collect { interaction -> if (interaction is DragInteraction.Start) onDrag() }
    }
    PointerScrollbar(listState, interactionSource, Modifier.align(Alignment.TopEnd).fillMaxHeight())
}

/**
 * Mouse gestures over the whole list, seen before the blocks see them: a drag that leaves its block (or starts in an
 * inactive block) selects across blocks, scrolling at the edges; Ctrl/Cmd+click on a link opens the page. Touch is
 * left alone (it scrolls).
 */
/** Whether [position] (in [container]'s coordinates) is on the row of a composed block. */
private fun isOnBlockRow(editor: PageEditorState, geometry: EditorGeometry, position: Offset, container: LayoutCoordinates): Boolean =
    editor.blocks.any { block ->
        val row = geometry.find(block.id)?.row?.takeIf { it.isAttached } ?: return@any false
        val bounds = container.localBoundingBoxOf(row, clipBounds = false)
        position.y >= bounds.top && position.y <= bounds.bottom
    }

private fun Modifier.dragSelectAndLinkClicks(
    editor: PageEditorState,
    geometry: EditorGeometry,
    listState: LazyListState,
    listCoordinates: () -> LayoutCoordinates?,
    onOpenPage: (PageId) -> Unit,
    pageTitle: (PageId) -> String?,
    coroutineScope: CoroutineScope,
    blockDrag: BlockDragState,
    /** A press here is not the editor's (a table selects, drags and edits by itself). */
    isOwnedElsewhere: (Offset) -> Boolean,
    /** Ctrl/Cmd+click on a link to a page that isn't here (link forwarding, move-across-workspaces.md §3.3); null: ignored. */
    onOpenUnavailable: ((String) -> Unit)? = null,
    /** Ctrl/Cmd+click on a web link: opens the address in the browser. */
    onOpenWeb: (String) -> Unit = {},
    /** Shows the on-screen keyboard; called during a touch tap on the block being edited (web, ime-web-research.md F2b). */
    showKeyboard: () -> Unit = {},
): Modifier = pointerInput(editor, onOpenUnavailable) {
    // The last click on a block that was not being edited (it activated the block), for a double-click.
    var activatingClick: ActivatingClick? = null
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        // Select mode: clicks toggle blocks (SelectRowOverlay), never place a caret or select text.
        if (editor.blockSelect != null) return@awaitEachGesture
        if (down.type == PointerType.Touch) {
            activatingClick = awaitTouchDoubleTap(down, activatingClick, editor, geometry, listCoordinates, coroutineScope, isOwnedElsewhere, showKeyboard)
            return@awaitEachGesture
        }
        if (down.type != PointerType.Mouse || !currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
        if (isOwnedElsewhere(down.position)) return@awaitEachGesture
        val container = listCoordinates() ?: return@awaitEachGesture
        // A type's screen around its description has its own gestures (dragging a property, selecting the name).
        if (editor.isTypeDescription && !isOnBlockRow(editor, geometry, down.position, container)) return@awaitEachGesture
        val keyboardModifiers = currentEvent.keyboardModifiers
        if (keyboardModifiers.isPointerCtrlPressed || keyboardModifiers.isPointerMetaPressed) {
            // A web link or bare URL opens in the browser (docs/links.md §2).
            val webAddress = geometry.webLinkAt(down.position, container)
            if (webAddress != null) {
                down.consume()
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    event.changes.forEach { it.consume() }
                    if (event.changes.none { it.pressed }) break
                }
                onOpenWeb(webAddress)
                return@awaitEachGesture
            }
            val target = geometry.linkAt(down.position, container) ?: return@awaitEachGesture
            val unavailable = pageTitle(target) == null
            if (unavailable && onOpenUnavailable == null) return@awaitEachGesture
            down.consume()
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                event.changes.forEach { it.consume() }
                if (event.changes.none { it.pressed }) break
            }
            if (unavailable) onOpenUnavailable?.invoke(target.value) else onOpenPage(target)
            return@awaitEachGesture
        }
        if (keyboardModifiers.isPointerShiftPressed) return@awaitEachGesture
        val firstClick = activatingClick
        activatingClick = null
        // The second click of a double-click that activated a block (docs/editor.md §4): the revealed marks have moved
        // the text, so select the word under the first click (its raw offset, from the formatted layout).
        if (firstClick != null && firstClick.blockId == editor.activeBlockId &&
            down.uptimeMillis - firstClick.uptimeMillis <= viewConfiguration.doubleTapTimeoutMillis &&
            (down.position - firstClick.position).getDistance() <= viewConfiguration.touchSlop
        ) {
            val word = wordRangeAt(editor.blockField.text.toString(), firstClick.rawOffset)
            if (word != null) {
                down.consume()
                while (true) {
                    val event = awaitPointerEvent(PointerEventPass.Initial)
                    event.changes.forEach { it.consume() }
                    if (event.changes.none { it.pressed }) break
                }
                // After the event is handled, so it wins over whatever the field did with the press.
                coroutineScope.launch { editor.selectInActiveBlock(firstClick.blockId, word.start, word.end) }
                return@awaitEachGesture
            }
        }
        val anchor = geometry.caretAt(down.position, container) ?: return@awaitEachGesture
        val anchorIsActive = anchor.blockId == editor.activeBlockId
        if (!anchorIsActive) activatingClick = ActivatingClick(anchor.blockId, anchor.offset, down.uptimeMillis, down.position)
        var dragging = false
        var lastPosition = down.position
        var autoScroll: Job? = null
        val edge = AutoScrollEdge.toPx()
        try {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                if (!change.pressed) {
                    if (dragging) {
                        change.consume()
                        editor.endDragSelection()
                    }
                    break
                }
                lastPosition = change.position
                if (!dragging) {
                    // A press on a block's handle: the handle drags the block (or opens its menu), not a selection.
                    if (blockDrag.pressed) break
                    if ((change.position - down.position).getDistance() < viewConfiguration.touchSlop) continue
                    val target = geometry.caretAt(change.position, container) ?: continue
                    // Inside the active block the field selects text itself.
                    if (anchorIsActive && target.blockId == anchor.blockId) continue
                    dragging = true
                    autoScroll = coroutineScope.launch {
                        while (isActive) {
                            val height = container.size.height
                            val delta = when {
                                lastPosition.y < edge -> -(edge - lastPosition.y)
                                lastPosition.y > height - edge -> lastPosition.y - (height - edge)
                                else -> 0f
                            }
                            if (delta != 0f) {
                                listState.scrollBy(delta / 2)
                                geometry.caretAt(lastPosition, container)?.let { editor.dragSelectTo(anchor, it) }
                            }
                            delay(16)
                        }
                    }
                }
                change.consume()
                geometry.caretAt(change.position, container)?.let { editor.dragSelectTo(anchor, it) }
            }
        } finally {
            autoScroll?.cancel()
        }
    }
}

/** How far apart the two taps of a touch double-tap may be (fingers are less exact than the mouse's touch slop). */
private val TouchDoubleTapSlop = 40.dp

/**
 * A touch press for the double-tap on a block that is not being edited (docs/editor.md §4): the first tap (released
 * soon, without moving: not a scroll or long press) activates the block and is remembered with its raw offset in the
 * formatted layout; a second tap nearby within the double-tap timeout selects the word there. Returns the tap to
 * remember for the next press. Single taps, scrolling and long presses are left to the block, the list and the field.
 */
private suspend fun AwaitPointerEventScope.awaitTouchDoubleTap(
    down: PointerInputChange,
    previousTap: ActivatingClick?,
    editor: PageEditorState,
    geometry: EditorGeometry,
    listCoordinates: () -> LayoutCoordinates?,
    coroutineScope: CoroutineScope,
    isOwnedElsewhere: (Offset) -> Boolean,
    showKeyboard: () -> Unit,
): ActivatingClick? {
    if (isOwnedElsewhere(down.position)) return null
    val container = listCoordinates() ?: return null
    if (editor.isTypeDescription && !isOnBlockRow(editor, geometry, down.position, container)) return null
    if (previousTap != null && previousTap.blockId == editor.activeBlockId &&
        down.uptimeMillis - previousTap.uptimeMillis <= viewConfiguration.doubleTapTimeoutMillis &&
        (down.position - previousTap.position).getDistance() <= TouchDoubleTapSlop.toPx()
    ) {
        val word = wordRangeAt(editor.blockField.text.toString(), previousTap.rawOffset)
        if (word != null) {
            down.consume()
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                event.changes.forEach { it.consume() }
                if (event.changes.none { it.pressed }) break
            }
            // After the event is handled, so it wins over whatever the field did with the press.
            coroutineScope.launch { editor.selectInActiveBlock(previousTap.blockId, word.start, word.end) }
            return null
        }
    }
    val anchor = geometry.caretAt(down.position, container) ?: return null
    val tapsActiveBlock = anchor.blockId == editor.activeBlockId
    // The field handles taps in the block being edited itself; on web the tap still shows the keyboard (iOS needs the
    // focus during the tap, and the field may already have it after the keyboard's hide key).
    if (tapsActiveBlock && !showsKeyboardFromTap) return null
    val up = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
        var released: PointerInputChange? = null
        while (released == null) {
            val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == down.id } ?: break
            if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) break
            if (!change.pressed) released = change
        }
        released
    } ?: return null
    // Still inside the release's event: on web this runs within the browser's user gesture.
    if (tapsActiveBlock) {
        if (imeDebugEnabled) imeDebugLog("tap on active block: show keyboard")
        showKeyboard()
        return null
    }
    // The block becomes active now, its field only in the next frame: keep the keyboard up until then (web).
    if (imeDebugEnabled) imeDebugLog("tap activates ${anchor.blockId}: hold keyboard")
    holdKeyboardForTap()
    // The timeout counts from the release, as for the field's own double-tap.
    return ActivatingClick(anchor.blockId, anchor.offset, up.uptimeMillis, down.position)
}

/** The block being edited: the persistent [PageEditorState.blockField], decorated like the block it stands for. */
@Composable
private fun ActiveBlock(
    editor: PageEditorState,
    blockId: BlockId,
    styles: MarkdownStyles,
    geometry: EditorGeometry,
    blockFocus: FocusRequester,
    focusWish: FocusWish,
    handleHistoryKey: (KeyEvent) -> Boolean?,
) {
    val clipboard = LocalClipboard.current
    val clipboardScope = rememberCoroutineScope()
    // Keep the item composed while it is scrolled out of view, so the field keeps focus and IME.
    val pinnableContainer = LocalPinnableContainer.current
    DisposableEffect(pinnableContainer) {
        val pinnedHandle = pinnableContainer?.pin()
        onDispose { pinnedHandle?.release() }
    }
    // Synchronously while the new field is attached (not in a LaunchedEffect, a frame later on the web): keys typed
    // right after Enter must not arrive while no field has focus.
    DisposableEffect(blockId) {
        focusWish.blockFieldAttached = true
        if (focusWish.blockField) blockFocus.requestFocus()
        onDispose { focusWish.blockFieldAttached = false }
    }
    val entry = remember(blockId) { geometry.register(blockId) }
    DisposableEffect(entry) { onDispose { geometry.remove(blockId, entry) } }

    val text = editor.blockField.text.toString()
    val syntax = BlockSyntax.of(text)
    // Inside a quote or callout the block shows as its inner kind; the frame draws the container (ContainerFrame).
    val kind = syntax.innerKind
    val calloutType = syntax.callout?.type
    val textStyle = if (calloutType != null) calloutTitleStyle(styles.textStyleFor(kind), calloutType) else styles.textStyleFor(kind)
    // List items hide their indentation (shown as space instead), a quoted block its `> ` prefix, a callout header its
    // marker, and inline formulas show as chips (§13): see the output transformation.
    val displayShift = hiddenPrefixOf(syntax)
    // Inline math shows rendered unless the caret is in it (ui-math.md): see the output transformation.
    val inlineMath = rememberInlineMath(styles.textColor, enabled = InlineParser.MATH_MARKER in text)
    val selection = editor.blockField.selection
    // A code block shows only its code: the fences are hidden, the header holds the language (docs/editor.md §1).
    val codeContent = if (kind == BlockKind.CodeBlock) codeContentRange(text) else null
    // A math block shows only its LaTeX: the `$$` fences are hidden, typing never alters them (ui-math.md).
    val fencedContent = codeContent ?: MathBlockBody.rangeOf(text)
    val languageFocus = remember(blockId) { FocusRequester() }
    val dateView = rememberDateView(blockId.value)
    val dateColors = rememberDateChipColors()
    val dateIcons = rememberDateChipIcons()
    val fileLooks = rememberFileChipLooks(text)
    val chipped = ChippedText.forField(
        text,
        hiddenPrefix = fencedContent?.start ?: displayShift,
        values = editor.formulaValues,
        selectionStart = selection.start,
        selectionEnd = selection.end,
        hiddenSuffixStart = fencedContent?.end ?: text.length,
        linkTitle = editor::linkTitle,
        dateView = dateView,
        fileView = fileLooks::viewOf,
    ) { source -> inlineMath.sizeOf(source, textStyle) }
    entry.display = null
    entry.shown = chipped
    entry.rawText = text
    // The space that keeps a run formatted only while the caret is at it (`*foo |*`, `$x |$`): a tertiary dot (docs/editor.md §1).
    val breakingSpace = remember(text, selection) {
        if (kind.isFenced || kind == BlockKind.Divider) null else InlineParser.breakingWhitespace(text, selection.start.takeIf { selection.collapsed })
    }
    // Inline code's rounded background, markers included (drawn behind the field, MarkdownStyles).
    val codeRanges = remember(text, chipped.map) { inlineCodeRanges(text, chipped) }

    val mentionSelf = LocalMentionSelf.current
    // The find bar's matches in this block (docs/ui-find-replace.md §4): fills behind the field, the current one's text
    // in onTertiary through the output transformation (it reads the bar's state, so it re-runs when that changes).
    val findColors = findHighlightColors()
    val (findBarHere, findKey) = blockFindKey(editor, blockId)
    val findHighlights = findBarHere.highlightsIn(findKey)
    val spellMarks = rememberSpellMarks(editor, io.hiki.core.find.FindUnitKey.Block(blockId))
    val outputTransformation = rememberStableOutputTransformation(blockId) {
        val currentMatch = findBarHere.highlightsIn(findKey).firstOrNull { it.current }
        showActiveMarkdown(
            styles,
            selection = editor.blockField.selection,
            inlineMath = inlineMath,
            formulaValues = editor.formulaValues,
            linkTitle = editor::linkTitle,
            dateView = dateView,
            dateColors = dateColors,
            fileLooks = fileLooks,
            mentionSelf = mentionSelf,
            shownRange = { raw, parsed ->
                val code = (if (parsed.kind == BlockKind.CodeBlock) codeContentRange(raw) else null) ?: MathBlockBody.rangeOf(raw)
                TextRange(code?.start ?: hiddenPrefixOf(parsed.syntax), code?.end ?: raw.length)
            },
            textStyle = { parsed -> styles.textStyleFor(parsed.syntax.innerKind) },
            currentMatch = currentMatch?.let { it.raw to findColors.onCurrent },
        )
    }
    var fieldLayout by remember(blockId) { mutableStateOf<TextLayoutResult?>(null) }
    var hoveredMath by remember(blockId) { mutableStateOf<PlacedMath?>(null) }
    // With rendered inline math the field's caret (as tall as its line) is hidden and a text-sized one drawn instead.
    val mathCaret = chipped.maths.isNotEmpty()
    var fieldFocused by remember(blockId) { mutableStateOf(false) }
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    val plainCaret = rememberPlainCaret(textStyle)
    entry.plainCaret = if (mathCaret) plainCaret else null
    val caretOn = caretBlink(mathCaret && fieldFocused && windowFocused, text, selection)
    val chipIcons = rememberChipIcons()
    val linkIcons = rememberLinkIcons()
    val favicons = io.hiki.app.links.LocalFaviconImages.current
    val density = LocalDensity.current.density

    /** Runs a command bound to a key that is always consumed. */
    fun runCommand(command: () -> Unit): Boolean {
        command()
        return true
    }

    fun handleFieldKey(event: KeyEvent): Boolean {
        if (event.type != KeyEventType.KeyDown) return false
        // Ctrl/Cmd+K: a selected link's popover, or the link picker for selected text; else the shell's search (below).
        if (event.isPrimaryModifierPressed && !event.isShiftPressed && !event.isAltPressed && event.key == Key.K && editor.linkShortcut()) return true
        // Ctrl/⌘+D: Duplicate (the block menu's), a callout with its body.
        if (event.isPrimaryModifierPressed && !event.isShiftPressed && !event.isAltPressed && event.key == Key.D) return runCommand { editor.duplicateBlock(blockId) }
        handleHistoryKey(event)?.let { return it }
        // An open slash menu or page picker takes ↑/↓ and Esc; Enter and Tab choose (PageEditorState.enter/indent).
        if (editor.isInlineMenuShown && !event.isAltPressed && !event.isPrimaryModifierPressed && !event.isShiftPressed) {
            when (event.key) {
                Key.DirectionDown -> return runCommand { editor.moveInlineMenuHighlight(1) }
                Key.DirectionUp -> return runCommand { editor.moveInlineMenuHighlight(-1) }
                Key.Escape -> return runCommand(editor::closeInlineMenu)
            }
        }
        val primary = event.isPrimaryModifierPressed
        val plain = !primary && !event.isAltPressed && !event.isShiftPressed
        return when {
            event.key == Key.Enter || event.key == Key.NumPadEnter -> when {
                event.isShiftPressed -> runCommand(editor::insertLineBreak)
                primary -> runCommand { editor.controlEnter() }
                event.isAltPressed -> false
                // A selected chip (Shift+← / → takes it whole): Enter opens it like a click.
                editor.selectedChip() != null -> runCommand { editor.selectedChip()?.let { editor.openChipPopover(blockId, it) } }
                // A selected file chip: its details.
                editor.selectedFile() != null -> runCommand {
                    val link = editor.selectedFile() ?: return@runCommand
                    val placed = entry.shown.files.firstOrNull { it.rawStart == link.raw.start } ?: return@runCommand
                    editor.openFileChip(blockId, link, fileAnchor(entry.text, entry.layout, placed, density))
                }
                // A selected link (Shift+arrows take it whole): Enter opens its popover.
                editor.selectedLink() != null -> runCommand { editor.selectedLink()?.let { editor.openLinkPopover(blockId, it) } }
                else -> runCommand(editor::enter)
            }
            event.key == Key.Backspace && plain -> editor.backspaceAtStart() || editor.deleteChipBackward()
            // The word-delete chord in an empty block deletes the block, as Backspace does; with text, the previous word.
            event.key == Key.Backspace && !event.isShiftPressed && (primary || event.isAltPressed) -> editor.wordBackspaceInEmptyBlock()
            event.key == Key.Delete && plain -> editor.deleteAtEnd() || editor.deleteChipForward()
            // Shift+Tab in code goes to the header's language field (Tab there, Enter, Esc or ↓ come back).
            event.key == Key.Tab && event.isShiftPressed && !primary && !event.isAltPressed && codeContent != null -> runCommand { languageFocus.requestFocus() }
            event.key == Key.Tab && !primary && !event.isAltPressed -> runCommand { editor.indent(outdent = event.isShiftPressed) }
            // Ctrl/⌘+Shift+X; Ctrl+Shift+S stays Share's, also while a block is edited (user decision 2026-11-28).
            primary && event.isShiftPressed && event.key == Key.X -> runCommand { editor.toggleFormat(InlineFormat.Strikethrough) }
            primary && event.key == Key.B -> runCommand { editor.toggleFormat(InlineFormat.Bold) }
            primary && event.key == Key.I -> runCommand { editor.toggleFormat(InlineFormat.Italic) }
            // Without Shift: Ctrl+Shift+E opens Export (ShellShortcut.Export).
            primary && !event.isShiftPressed && event.key == Key.E -> runCommand { editor.toggleFormat(InlineFormat.Code) }
            primary && event.key == Key.A -> editor.selectAllBlocksIfBlockSelected()
            // Copy and cut take the raw text (`$…$` included, ui-math.md), not what the field shows: the field's own copy
            // would take the shown text, where an inline formula is a one-space placeholder.
            primary && !event.isAltPressed && (event.key == Key.C || (event.key == Key.X && !editor.readOnly)) -> {
                val raw = editor.selectionMarkdown() ?: return false
                clipboardScope.launch { writeClipboardText(clipboard, raw) }
                if (event.key == Key.X) editor.deleteSelection()
                true
            }
            primary || event.isAltPressed -> false
            else -> {
                val direction = event.key.selectionDirection() ?: return false
                if (event.isShiftPressed) {
                    editor.extendSelectionFromField(direction)
                } else {
                    when (direction) {
                        SelectionDirection.Up -> editor.moveVertically(up = true)
                        SelectionDirection.Down -> editor.moveVertically(up = false)
                        SelectionDirection.Left -> editor.stepIntoMath(left = true) || editor.moveOverChip(left = true) || editor.moveHorizontally(left = true)
                        SelectionDirection.Right -> editor.stepIntoMath(left = false) || editor.moveOverChip(left = false) || editor.moveHorizontally(left = false)
                    }
                }
            }
        }
    }

    // The field is focused while it is first composed (above), before BasicTextField collects its interactions: the
    // source must hand that focus to it, or the field shows no caret (FocusReplayingInteractionSource).
    val fieldInteractions = remember(blockId) { FocusReplayingInteractionSource() }
    val caretColor = MaterialTheme.colorScheme.primary
    val field: @Composable (Modifier) -> Unit = { fieldModifier ->
        BasicTextField(
            state = editor.blockField,
            readOnly = editor.readOnly,
            interactionSource = fieldInteractions,
            modifier = fieldModifier
                .focusRequester(blockFocus)
                .onFocusChanged { state ->
                    fieldFocused = state.isFocused
                    editor.onBlockFieldFocusChanged(state.isFocused)
                }
                .onPreviewKeyEvent(::handleFieldKey)
                .onGloballyPositioned { entry.text = it }
                .chipClicks(entry, density) { chip -> editor.openChipPopover(blockId, chip.formula) }
                .dateClicks(entry, density) { date -> editor.openDateChip(blockId, date) }
                .fileClicks(entry, density) { file -> editor.openFileChip(blockId, file.link, fileAnchor(entry.text, entry.layout, file, density)) }
                .linkClicks(entry) { placed -> editor.openLinkPopover(blockId, placed.link) }
                .mathClicks(entry) { math -> editor.enterMath(math.raw.end - 1) }
                .drawBehind {
                    val layout = entry.layout ?: return@drawBehind
                    if (layout.layoutInput.text.length == entry.shown.map.outputLength) {
                        drawInlineCodeBackgrounds(layout, codeRanges, styles.codeBackground)
                        if (breakingSpace != null) drawWhitespaceDots(layout, breakingSpace, entry.shown.map::toOutput, styles.whitespaceDotColor)
                    }
                    if (findHighlights.isNotEmpty()) {
                        drawFindHighlights(layout, findLayoutRanges(findHighlights, entry.shown.maths) { raw -> entry.layoutOffsetOf(raw, layout) }, findColors)
                    }
                    if (layout.layoutInput.text.length == entry.shown.map.outputLength) {
                        spellMarks?.draw(this, layout, entry.shown.maths) { raw -> entry.layoutOffsetOf(raw, layout) }
                    }
                    drawChips(layout, entry.shown, styles.chipColors, chipIcons.page, chipIcons.broken)
                    drawDateChips(layout, entry.shown, dateColors, dateIcons)
                    drawFileChips(layout, entry.shown, fileLooks, blockId.value)
                    drawLinks(layout, entry.shown, styles.linkColors, linkIcons, favicons, editor.openLink?.takeIf { it.blockId == blockId }?.link)
                }
                .drawWithContent {
                    drawContent()
                    val caret = editor.blockField.selection
                    val layout = fieldLayout
                    if (mathCaret && fieldFocused && windowFocused && caretOn.value && caret.collapsed && layout != null) {
                        drawMathCaret(layout, entry.layoutOffsetOf(caret.start, layout), plainCaret, caretColor)
                    }
                },
            inputTransformation = editor.blockInputTransformation,
            outputTransformation = outputTransformation,
            // Settings → Editing → Autocorrect (soft keyboards); never in code.
            keyboardOptions = KeyboardOptions(autoCorrectEnabled = editor.settings.keyboardAutocorrect && !kind.isFenced),
            textStyle = textStyle,
            cursorBrush = SolidColor(if (mathCaret) Color.Transparent else caretColor),
            onTextLayout = { getResult ->
                getResult()?.let { layout ->
                    entry.layout = layout
                    fieldLayout = layout
                    editor.onFieldLayout(blockId, layout, chipped.map)
                }
            },
        )
    }

    // One layout for every kind, so that typing a prefix that changes the kind ("1. ") never recreates the field
    // (that would drop its focus and the keys typed next).
    val leadingSpace = when {
        // The raw marker sits where the bullet or number is when inactive, so the text does not move sideways.
        kind.isListItem -> {
            val textMeasurer = rememberTextMeasurer()
            val markerWidth = with(LocalDensity.current) { textMeasurer.measure(syntax.marker, textStyle).size.width.toDp() }
            IndentStep * syntax.indentLevel + (GutterWidth - markerWidth).coerceAtLeast(0.dp)
        }
        else -> 0.dp
    }
    // A math block shows its live preview (or error line) below the source box; the column is there for every kind so
    // that the field keeps its place in the composition.
    Column(
        Modifier
            .fillMaxWidth()
            .onGloballyPositioned { entry.row = it }
            .padding(if (kind.isFenced) PaddingValues(vertical = 6.dp) else blockPadding(kind)),
    ) {
        // Before the field's row as its own group, so the field is not recreated when the header appears.
        val calloutDepth = editor.calloutDepth(editor.indexOf(blockId))
        if (codeContent != null) {
            CodeBlockHeader(styles, code = { codeOf(editor.blockField.text.toString()) }, outerCorner = nestedBlockCorner(calloutDepth, CodeBlockOuterCorner)) {
                CodeLanguageField(
                    language = fenceInfoOf(text),
                    styles = styles,
                    focusRequester = languageFocus,
                    onChange = { language -> editor.setCodeLanguage(blockId, language) },
                    onLeave = { blockFocus.requestFocus() },
                    onFocusChange = { focusedNow -> editor.isCodeLanguageFocused = focusedNow },
                )
            }
        }
        Row(Modifier.fillMaxWidth()) {
            Spacer(Modifier.width(leadingSpace))
            val decoration = when (kind) {
                BlockKind.CodeBlock -> Modifier.codeBlockBody(styles, withHeader = codeContent != null, outerCorner = nestedBlockCorner(calloutDepth, CodeBlockOuterCorner))
                BlockKind.MathBlock -> Modifier.background(styles.codeBackground, RoundedCornerShape(nestedBlockCorner(calloutDepth, MathBlockCorner))).padding(MathSourcePadding)
                else -> Modifier
            }
            Box(Modifier.weight(1f).then(decoration).mathHover(entry) { hoveredMath = it }) {
                // Find matches in rendered formulas: filled under them (ui-find-replace.md §3.1).
                FindFormulaUnderlay({ fieldLayout }, findLayoutRanges(findHighlights, chipped.maths, formulas = true) { it }, findColors, Modifier.matchParentSize())
                // The rendered inline formulas, under the field (it is transparent and takes the pointer).
                InlineMathOverlay({ fieldLayout }, chipped, inlineMath, textStyle, styles.textColor, hoveredMath, Modifier.matchParentSize())
                field(Modifier.fillMaxWidth())
                // Only `$$` typed so far: Enter (or the first LaTeX character) starts the block (ui-math.md, "Inserting").
                if (kind == BlockKind.MathBlock && fencedContent == null && text.substring(syntax.containerPrefixLength) == BlockSyntax.MATH_FENCE) {
                    Icon(
                        SearchSymbols.KeyboardReturn,
                        contentDescription = "Press Enter to start a math block",
                        tint = styles.textColor.copy(alpha = 0.6f),
                        modifier = Modifier.align(Alignment.CenterEnd).size(18.dp),
                    )
                }
            }
        }
        if (kind == BlockKind.MathBlock) MathBlockPreview(text.substring(syntax.prefixEnd, syntax.suffixStart), styles)
    }
}

/** A math block's source box: 12 dp top, bottom and start, 16 dp end (ui-math.md). */
private val MathSourcePadding = PaddingValues(start = 12.dp, top = 12.dp, end = 16.dp, bottom = 12.dp)

/** Under an active math block's source: the rendered formula, centred (12 dp above, 4 dp below), or the error line. */
@Composable
private fun MathBlockPreview(source: String, styles: MarkdownStyles) {
    val error = MathCheck.errorOf(source)
    when {
        error != null -> MathErrorLine(error, startPadding = 12.dp, modifier = Modifier.padding(top = 4.dp))
        source.isNotBlank() -> CenteredMathFormula(
            source,
            rememberMathConfig(styles.textStyleFor(BlockKind.Paragraph).fontSize * MATH_SCALE, styles.textColor),
            Modifier.padding(top = 12.dp, bottom = 4.dp),
        )
    }
}

/** A block that is not being edited: formatted text (Markdown markers hidden), links show their page's title. */
@Composable
private fun InactiveBlock(
    editor: PageEditorState,
    index: Int,
    block: Block,
    styles: MarkdownStyles,
    geometry: EditorGeometry,
    pageTitle: (PageId) -> String?,
    /** What a click does instead of activating the block in [editor] (an embed's block: through its embed, §5 A). */
    onActivate: ((BlockId, CaretPlacement) -> Unit)? = null,
    /** With [onActivate]: what a Shift+click does (null: it activates, as a click does). */
    onExtend: ((Caret) -> Unit)? = null,
) {
    val activate: (BlockId, CaretPlacement) -> Unit = onActivate ?: editor::activate
    val parsed = remember(block.text) { InlineParser.parse(block.text) }
    val syntax = parsed.syntax
    // Inside a quote or callout the block shows as its inner kind; the frame draws the container (ContainerFrame).
    val kind = syntax.innerKind
    // Inline code keeps its backticks as invisible padding (MarkdownStyles.codePaddingStyle).
    val display = DisplayProjection.project(parsed, keepCodeMarkers = true, pageTitle = pageTitle)
    val selectedRawRange = editor.selectedRawRange(index)
    val highlight = selectedRawRange?.let { range -> TextRange(display.rawToDisplay(range.start), display.rawToDisplay(range.end)) }
    // Nothing visible to highlight (an empty block, a divider) or a rendered math block: highlight the whole block instead.
    val highlightWholeBlock = selectedRawRange != null && (display.text.isEmpty() || kind == BlockKind.MathBlock)
    val calloutType = syntax.callout?.type
    val textStyle = if (calloutType != null) calloutTitleStyle(styles.textStyleFor(kind), calloutType) else styles.textStyleFor(kind)
    // Inline formulas show as chips with their live values (docs/editor.md §13), inline math rendered (ui-math.md).
    val inlineMath = rememberInlineMath(styles.textColor, enabled = InlineParser.MATH_MARKER in block.text)
    val dateView = rememberDateView(block.id.value)
    val dateColors = rememberDateChipColors()
    val dateIcons = rememberDateChipIcons()
    val fileLooks = rememberFileChipLooks(block.text)
    val chipped = ChippedText.forDisplay(block.text, display, editor.formulaValues, linkTitle = pageTitle, dateView = dateView, fileView = fileLooks::viewOf) { source -> inlineMath.sizeOf(source, textStyle) }
    val mentionSelf = LocalMentionSelf.current
    val annotated = styles.displayText(display, highlight, checked = syntax.checked, chipped = chipped, codeMarkersKept = true, codeLanguage = syntax.codeLanguage, mentionSelf = mentionSelf, dateColors = dateColors, fileColors = fileLooks.colors) { math -> inlineMath.placeholderStyle(math, textStyle) }
    val codeRanges = display.spans.filter { it.style == InlineStyle.Code }.map { span ->
        TextRange(chipped.map.toOutput(span.range.start), chipped.map.toOutput(span.range.end))
    }
    // The find bar's matches (docs/ui-find-replace.md §4): fills behind the text, the current one's text in onTertiary.
    val findColors = findHighlightColors()
    val (findBarHere, findKey) = blockFindKey(editor, block.id)
    val findHighlights = findBarHere.highlightsIn(findKey)
    val spellMarks = rememberSpellMarks(editor, io.hiki.core.find.FindUnitKey.Block(block.id))
    val findRanges = if (findHighlights.isEmpty()) emptyList() else findLayoutRanges(findHighlights, chipped.maths) { raw -> chipped.map.toOutput(display.rawToDisplay(raw)) }
    val findFormulaRanges = if (findHighlights.isEmpty()) emptyList() else findLayoutRanges(findHighlights, chipped.maths, formulas = true) { it }
    var textLayout by remember(block.id) { mutableStateOf<TextLayoutResult?>(null) }
    var hoveredMath by remember(block.id) { mutableStateOf<PlacedMath?>(null) }

    val entry = remember(block.id) { geometry.register(block.id) }
    DisposableEffect(entry) { onDispose { geometry.remove(block.id, entry) } }
    entry.display = display
    entry.shown = chipped
    entry.rawText = block.text
    // Others' carets next to rendered inline math are text-sized, as the local one is (RemoteCaretLayer).
    entry.plainCaret = if (chipped.maths.isNotEmpty()) rememberPlainCaret(textStyle) else null
    if (kind == BlockKind.Divider || kind == BlockKind.MathBlock) entry.layout = null
    val chipIcons = rememberChipIcons()
    val linkIcons = rememberLinkIcons()
    val favicons = io.hiki.app.links.LocalFaviconImages.current
    val density = LocalDensity.current.density
    var hoveredChip by remember { mutableStateOf<PlacedChip?>(null) }
    var hoveredLink by remember { mutableStateOf<PlacedLink?>(null) }
    var hoveredDate by remember { mutableStateOf<PlacedDate?>(null) }
    var hoveredFile by remember { mutableStateOf<PlacedFile?>(null) }

    var hoverIcon by remember { mutableStateOf(PointerIcon.Text) }
    val pointerModifier = Modifier
        .pointerHoverIcon(if (kind == BlockKind.Divider) PointerIcon.Default else hoverIcon)
        .pointerInput(block.id) {
            // Ctrl/Cmd over a link shows the hand: Ctrl/Cmd+click opens the page, a plain click edits.
            awaitPointerEventScope {
                while (true) {
                    val event = awaitPointerEvent()
                    if (event.type != PointerEventType.Move && event.type != PointerEventType.Enter) continue
                    val modifiers = event.keyboardModifiers
                    val position = event.changes.firstOrNull()?.position ?: continue
                    val overLink = (modifiers.isPointerCtrlPressed || modifiers.isPointerMetaPressed) &&
                        linkUnder(entry, position, pageTitle)
                    val chip = chipUnder(entry, position, density)
                    hoveredChip = chip
                    hoveredLink = placedLinkUnder(entry, position)
                    hoveredDate = dateUnder(entry, position, density)
                    hoveredFile = fileUnder(entry, position, density)
                    hoveredMath = mathUnder(entry, position)
                    hoverIcon = if (overLink || chip != null || hoveredLink != null || hoveredDate != null || hoveredFile != null) PointerIcon.Hand else PointerIcon.Text
                }
            }
        }
        .pointerInput(block.id) {
            awaitEachGesture {
                awaitFirstDown()
                val extend = currentEvent.keyboardModifiers.isPointerShiftPressed
                val up = waitForUpOrCancellation() ?: return@awaitEachGesture
                up.consume()
                // A click on a chip opens its popover (the block stays as it is).
                val chip = if (extend) null else chipUnder(entry, up.position, density)
                if (chip != null) {
                    editor.openChipPopover(block.id, chip.formula)
                    return@awaitEachGesture
                }
                // A click on a date chip opens the Remind me popover (docs/scheduler.md §2.1).
                val date = if (extend) null else dateUnder(entry, up.position, density)
                if (date != null) {
                    editor.openDateChip(block.id, date)
                    return@awaitEachGesture
                }
                // A click on a file chip opens its details (docs/ui-files.md).
                val file = if (extend) null else fileUnder(entry, up.position, density, fileChipReach(up.type))
                if (file != null) {
                    editor.openFileChip(block.id, file.link, fileAnchor(entry.text, entry.layout, file, density))
                    return@awaitEachGesture
                }
                // A click on a link opens its popover straight into editing (the approved links mockup).
                val placedLink = if (extend) null else placedLinkUnder(entry, up.position)
                if (placedLink != null) {
                    editor.openLinkPopover(block.id, placedLink.link)
                    return@awaitEachGesture
                }
                // A click on a rendered formula: the caret goes to the end of its LaTeX (ui-math.md).
                val math = if (extend) null else mathUnder(entry, up.position)
                if (math != null) {
                    activate(block.id, CaretPlacement.AtOffset(math.raw.end - 1))
                    return@awaitEachGesture
                }
                val row = entry.row
                val text = entry.text
                val clickedSyntax = BlockSyntax.of(entry.rawText)
                val rawOffset = if (clickedSyntax.kind == BlockKind.MathBlock) {
                    // A math block is one unit: the caret goes to the end of its LaTeX (ui-math.md).
                    clickedSyntax.suffixStart
                } else if (row != null && text != null && row.isAttached && text.isAttached) {
                    entry.rawOffsetAt(text.localPositionOf(row, up.position))
                } else {
                    block.text.length
                }
                if (extend && (onActivate == null || onExtend != null)) {
                    (onExtend ?: editor::extendSelectionTo)(Caret(block.id, rawOffset))
                } else {
                    activate(block.id, CaretPlacement.AtOffset(rawOffset))
                }
            }
        }
    val rowModifier = Modifier
        .fillMaxWidth()
        .onGloballyPositioned { entry.row = it }
        .then(if (highlightWholeBlock) Modifier.background(styles.selectionBackground) else Modifier)
        .then(pointerModifier)
    val textModifier = Modifier.onGloballyPositioned { entry.text = it }

    @Composable
    fun BlockText(modifier: Modifier) {
        val chipsModifier = if (chipped.chips.isEmpty() && codeRanges.isEmpty() && chipped.links.isEmpty() && chipped.dates.isEmpty() && chipped.files.isEmpty() && findRanges.isEmpty() && spellMarks == null) {
            Modifier
        } else {
            Modifier.drawBehind {
                val layout = entry.layout ?: return@drawBehind
                if (layout.layoutInput.text.length == chipped.map.outputLength) drawInlineCodeBackgrounds(layout, codeRanges, styles.codeBackground)
                if (layout.layoutInput.text.length == chipped.map.outputLength) drawFindHighlights(layout, findRanges, findColors)
                if (layout.layoutInput.text.length == chipped.map.outputLength) {
                    spellMarks?.draw(this, layout, chipped.maths) { raw -> chipped.map.toOutput(display.rawToDisplay(raw)) }
                }
                drawChips(layout, chipped, styles.chipColors, chipIcons.page, chipIcons.broken, hoveredChip?.takeIf { it in chipped.chips })
                drawDateChips(layout, chipped, dateColors, dateIcons, hoveredDate?.takeIf { it in chipped.dates })
                drawFileChips(layout, chipped, fileLooks, block.id.value, hoveredFile?.takeIf { it in chipped.files })
                drawLinks(layout, chipped, styles.linkColors, linkIcons, favicons, editor.openLink?.takeIf { it.blockId == block.id }?.link, hoveredLink?.takeIf { it in chipped.links })
            }
        }
        Box(modifier) {
            // Find matches in rendered formulas: filled under them (ui-find-replace.md §3.1).
            FindFormulaUnderlay({ textLayout }, findFormulaRanges, findColors, Modifier.matchParentSize())
            // The rendered inline formulas, under the text.
            InlineMathOverlay({ textLayout }, chipped, inlineMath, textStyle, if (syntax.checked) styles.mutedTextColor else styles.textColor, hoveredMath, Modifier.matchParentSize())
            Text(
                text = if (findRanges.isEmpty()) annotated else annotated.withCurrentMatch(findRanges, findColors),
                style = textStyle,
                onTextLayout = { layout ->
                    entry.layout = layout
                    textLayout = layout
                },
                modifier = Modifier.fillMaxWidth().then(textModifier).then(chipsModifier),
            )
        }
    }

    when (kind) {
        BlockKind.Divider -> Box(rowModifier.padding(blockPadding(kind)).height(24.dp), contentAlignment = Alignment.Center) {
            HorizontalDivider(Modifier.fillMaxWidth().then(textModifier))
        }
        BlockKind.CodeBlock -> Column(rowModifier.padding(vertical = 6.dp)) {
            val outerCorner = nestedBlockCorner(editor.calloutDepth(index), CodeBlockOuterCorner)
            CodeBlockHeader(styles, code = { codeOf(block.text) }, outerCorner = outerCorner) { CodeLanguageLabel(fenceInfoOf(block.text).trim(), styles) }
            Box(Modifier.fillMaxWidth().codeBlockBody(styles, withHeader = true, outerCorner = outerCorner)) {
                BlockText(Modifier.fillMaxWidth())
            }
        }
        BlockKind.MathBlock -> Box(rowModifier.padding(vertical = 6.dp)) {
            InactiveMathBlock(
                block.text,
                syntax.content.let { range -> block.text.substring(range.start, range.end) },
                styles,
                textModifier,
                nestedBlockCorner(editor.calloutDepth(index), MathBlockCorner),
                // A rendered formula is filled whole (§3.1): the current match's fill if it is in it.
                findFill = when {
                    findHighlights.isEmpty() -> null
                    findHighlights.any { it.current } -> findColors.current
                    else -> findColors.match
                },
            )
        }
        BlockKind.BulletItem, BlockKind.NumberedItem, BlockKind.Checkbox -> Row(rowModifier.padding(blockPadding(kind))) {
            Spacer(Modifier.width(IndentStep * syntax.indentLevel))
            // At least one gutter wide; long numbers ("10.") widen it a little.
            Box(Modifier.widthIn(min = GutterWidth).height(with(LocalDensity.current) { textStyle.lineHeight.toDp() })) {
                when (kind) {
                    BlockKind.BulletItem -> Text("•", style = textStyle, modifier = Modifier.align(Alignment.CenterStart))
                    BlockKind.NumberedItem -> Text(
                        "${editor.displayNumbers.getOrElse(index) { syntax.writtenNumber }}.",
                        style = textStyle,
                        modifier = Modifier.align(Alignment.CenterStart).padding(end = 6.dp),
                    )
                    else -> CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
                        Checkbox(
                            checked = syntax.checked,
                            onCheckedChange = { editor.toggleCheckbox(block.id) },
                            modifier = Modifier.align(Alignment.CenterStart).padding(end = 6.dp),
                        )
                    }
                }
            }
            BlockText(Modifier.weight(1f))
        }
        else -> Box(rowModifier.padding(blockPadding(kind))) { BlockText(Modifier.fillMaxWidth()) }
    }
}

/**
 * An inactive math block (ui-math.md): the display formula centred, no container, 8 dp vertical padding, a 4 % hover
 * background; invalid LaTeX shows the source with its fences in `error` and the error line under it.
 */
@Composable
private fun InactiveMathBlock(rawText: String, source: String, styles: MarkdownStyles, textModifier: Modifier, corner: Dp, findFill: Color? = null) {
    val error = MathCheck.errorOf(source)
    if (error != null) {
        Column(Modifier.fillMaxWidth().then(textModifier)) {
            Text(rawText, style = styles.textStyleFor(BlockKind.MathBlock).copy(color = MaterialTheme.colorScheme.error))
            MathErrorLine(error, startPadding = 0.dp, modifier = Modifier.padding(top = 4.dp))
        }
        return
    }
    val hoverSource = remember { MutableInteractionSource() }
    val hovered by hoverSource.collectIsHoveredAsState()
    val hoverColor = styles.textColor.copy(alpha = if (hovered) 0.04f else 0f)
    CenteredMathFormula(
        source,
        rememberMathConfig(styles.textStyleFor(BlockKind.Paragraph).fontSize * MATH_SCALE, styles.textColor),
        Modifier
            .hoverable(hoverSource)
            .then(if (findFill != null) Modifier.background(findFill, RoundedCornerShape(corner)) else Modifier)
            .background(hoverColor, RoundedCornerShape(corner))
            .padding(vertical = 8.dp)
            .then(textModifier)
            .testTag(MATH_BLOCK_TAG),
    )
}

/** Test tag of an inactive math block's rendered formula. */
internal const val MATH_BLOCK_TAG = "hiki-math-block"

/** The rendered inline formula under [positionInRow] of an inactive block, or null. */
private fun mathUnder(entry: EditorGeometry.Entry, positionInRow: Offset): PlacedMath? {
    val row = entry.row ?: return null
    val text = entry.text ?: return null
    if (!row.isAttached || !text.isAttached) return null
    return entry.mathAt(text.localPositionOf(row, positionInRow))
}

/** The chip under [positionInRow] of an inactive block, or null. */
private fun chipUnder(entry: EditorGeometry.Entry, positionInRow: Offset, density: Float): PlacedChip? {
    val row = entry.row ?: return null
    val text = entry.text ?: return null
    if (!row.isAttached || !text.isAttached) return null
    return entry.chipAt(text.localPositionOf(row, positionInRow), density)
}

/** The link drawn under [positionInRow] of an inactive block, or null. */
private fun placedLinkUnder(entry: EditorGeometry.Entry, positionInRow: Offset): PlacedLink? {
    val row = entry.row ?: return null
    val text = entry.text ?: return null
    if (!row.isAttached || !text.isAttached) return null
    return entry.linkAt(text.localPositionOf(row, positionInRow))
}

private fun linkUnder(entry: EditorGeometry.Entry, positionInRow: Offset, pageTitle: (PageId) -> String?): Boolean {
    val row = entry.row ?: return false
    val text = entry.text ?: return false
    if (!row.isAttached || !text.isAttached) return false
    val rawOffset = entry.rawOffsetAt(text.localPositionOf(row, positionInRow))
    return InlineParser.parse(entry.rawText).spans.any { span ->
        span.style == InlineStyle.PageLink && rawOffset >= span.raw.start && rawOffset <= span.raw.end &&
            span.linkTarget?.let(pageTitle) != null
    }
}

internal fun blockPadding(kind: BlockKind): PaddingValues = when (kind) {
    BlockKind.Heading1, BlockKind.Heading2 -> PaddingValues(top = 16.dp, bottom = 4.dp)
    BlockKind.Heading3 -> PaddingValues(top = 12.dp, bottom = 2.dp)
    else -> PaddingValues(vertical = 3.dp)
}

private fun Key.selectionDirection(): SelectionDirection? = when (this) {
    Key.DirectionUp -> SelectionDirection.Up
    Key.DirectionDown -> SelectionDirection.Down
    Key.DirectionLeft -> SelectionDirection.Left
    Key.DirectionRight -> SelectionDirection.Right
    else -> null
}

/** These paddings with [extra] added at the bottom. */
private fun PaddingValues.plusBottom(extra: Dp): PaddingValues {
    val base = this
    return object : PaddingValues {
        override fun calculateLeftPadding(layoutDirection: LayoutDirection): Dp = base.calculateLeftPadding(layoutDirection)
        override fun calculateTopPadding(): Dp = base.calculateTopPadding()
        override fun calculateRightPadding(layoutDirection: LayoutDirection): Dp = base.calculateRightPadding(layoutDirection)
        override fun calculateBottomPadding(): Dp = base.calculateBottomPadding() + extra
    }
}

private suspend fun scrollBlockIntoView(listState: LazyListState, itemIndex: Int, key: String) {
    var layoutInfo = listState.layoutInfo
    var item = layoutInfo.visibleItemsInfo.firstOrNull { it.key == key }
    if (item == null) {
        // A block made this frame (Enter) is in the list only after its layout: without the wait the list would jump
        // to put it a third down the viewport, although it sits right below the caret (ime-web-research.md, #1).
        withFrameNanos { }
        layoutInfo = listState.layoutInfo
        item = layoutInfo.visibleItemsInfo.firstOrNull { it.key == key }
    }
    if (item == null) {
        listState.scrollToItem(itemIndex, scrollOffset = -layoutInfo.viewportSize.height / 3)
        return
    }
    val viewportEnd = layoutInfo.viewportEndOffset - layoutInfo.afterContentPadding
    val viewportStart = layoutInfo.viewportStartOffset + layoutInfo.beforeContentPadding
    when {
        item.offset < viewportStart -> listState.scrollBy((item.offset - viewportStart).toFloat())
        item.offset + item.size > viewportEnd -> listState.scrollBy((item.offset + item.size - viewportEnd).toFloat())
    }
}

/**
 * A key on the stand-in field of a selection across [editor]'s blocks (the page's own, or an embed's: its source editor,
 * docs/embeds.md §5 A). [historyKey]: Undo/Redo and the shell's shortcuts first.
 */
internal fun handleSelectionFieldKey(editor: PageEditorState, event: KeyEvent, historyKey: (KeyEvent) -> Boolean?): Boolean {
    if (event.type != KeyEventType.KeyDown) return false
    historyKey(event)?.let { return it }
    val primary = event.isPrimaryModifierPressed
    val direction = event.key.selectionDirection()
    return when {
        direction != null && event.isShiftPressed -> {
            editor.extendMultiSelection(direction)
            true
        }
        direction != null -> {
            editor.collapseMultiSelection(direction)
            true
        }
        event.key == Key.Escape -> {
            editor.collapseMultiSelection(null)
            true
        }
        event.key == Key.Tab -> editor.indent(outdent = event.isShiftPressed)
        event.key == Key.Enter || event.key == Key.NumPadEnter -> {
            editor.replaceSelection("\n")
            true
        }
        primary && event.key == Key.A -> {
            editor.selectAllBlocks()
            true
        }
        // Formatting across blocks is not supported yet; keep the browser from using these keys.
        primary && (event.key == Key.B || event.key == Key.I || event.key == Key.E) -> true
        // Typing, Backspace, Delete, copy, cut and paste: the field handles them (selectionInputTransformation).
        else -> false
    }
}

/**
 * Editing in place inside one embed (docs/embeds.md §5 A): the embed's [view] (its source editor and range), the
 * page's [embeds] that route the caret in and out, and the host page's history keys (Undo/Redo then go to the source:
 * PageEditing.focusedEmbedded).
 */
internal class EmbeddedEditing(
    val view: io.hiki.app.embeds.EmbedEditView,
    val embeds: io.hiki.app.embeds.PageEmbeds,
    val handleHistoryKey: (KeyEvent) -> Boolean?,
)

/** Test tag of an embedded block's row ([EmbeddedBlocks]). */
internal fun embeddedBlockTag(blockId: BlockId): String = "embedded-block-${blockId.value}"

/**
 * The blocks of an embed (docs/embeds.md §3): [blocks] of [source] (a source page's editor), rendered as on the source
 * with their quote and callout frames. Embed blocks among them are drawn by [nested] (an embed inside an embed);
 * tables, images and database blocks show a one-line pointer to the source by [other] (v1). [carets]: the other people's
 * carets on the source (§3.3 "remote carets of people on the source show inside the embed").
 *
 * [editing] (null: read only): a click puts the caret into a block, which then is the source editor's own field with its
 * keys, focus and history; the embed's edges hold ([EmbedEdge]).
 */
@Composable
internal fun EmbeddedBlocks(
    source: PageEditorState,
    blocks: List<Block>,
    pageTitle: (PageId) -> String?,
    nested: @Composable (Block) -> Unit,
    other: @Composable (Block, String) -> Unit,
    carets: List<io.hiki.app.presence.ShownCaret> = emptyList(),
    editing: EmbeddedEditing? = null,
    /** Where the blocks are laid out: the host page's comments and editing tools are drawn at them (§5 A, §6.1). */
    geometry: EditorGeometry = remember(source) { EditorGeometry() },
) {
    val styles = rememberMarkdownStyles()
    val blockFocus = remember(source) { FocusRequester() }
    val selectionFocus = remember(source) { FocusRequester() }
    val focusWish = remember(source) { FocusWish() }
    val coroutineScope = rememberCoroutineScope()
    var columnCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    if (editing != null) {
        val view = editing.view
        view.geometry = geometry
        // Where ↑/↓ from the host page enter: the first and last text blocks shown.
        view.textBlockIds = blocks.filter { block -> isEditableInEmbed(block.text) }.map { it.id }
        DisposableEffect(view) {
            val target = object : EditorFocusTarget {
                override fun focusBlockField() {
                    focusWish.blockField = true
                    if (focusWish.blockFieldAttached) runCatching { blockFocus.requestFocus() }
                    // Again once the click that asked is handled (it may land on something that takes no focus).
                    coroutineScope.launch { if (focusWish.blockField && focusWish.blockFieldAttached) runCatching { blockFocus.requestFocus() } }
                }

                // A selection across the embed's blocks: its stand-in field (below) takes the keys, copy, cut and delete.
                override fun focusSelectionField() {
                    focusWish.blockField = false
                    runCatching { selectionFocus.requestFocus() }
                    coroutineScope.launch { if (!focusWish.blockField) runCatching { selectionFocus.requestFocus() } }
                }

                override fun focusTitle() {}
            }
            view.focusTarget = target
            editing.embeds.register(view)
            onDispose {
                editing.embeds.unregister(view)
                if (source.focusTarget === target) source.focusTarget = null
            }
        }
        // The field's text and caret reach the source editor (its operations, its replica), as the page editor does.
        LaunchedEffect(source) {
            snapshotFlow { Triple(source.blockField.text.toString(), source.blockField.selection, source.blockField.composition) }
                .collect { if (editing.embeds.editingIn?.source === source) source.syncFromField(fieldChanged = true) }
        }
    }
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val flagMeasurer = rememberTextMeasurer()
    val editingThis = editing != null && editing.embeds.editingIn === editing.view
    Column(
        Modifier
            .fillMaxWidth()
            .onGloballyPositioned { columnCoordinates = it }
            .then(if (editing != null) Modifier.embeddedDragSelect(source, editing, geometry) { columnCoordinates } else Modifier),
    ) {
        for (block in blocks) {
            androidx.compose.runtime.key(block.id.value) {
                val index = source.indexOf(block.id)
                val syntax = BlockSyntax.of(block.text)
                when {
                    index < 0 -> Unit
                    syntax.isEmbed -> nested(block)
                    syntax.isDatabase -> other(block, "Database")
                    TableMarkdown.isTable(block.text) -> other(block, "Table")
                    io.hiki.core.markdown.ImageMarkdown.parse(block.text) != null -> other(block, "Image")
                    else -> ContainerFrame(source, index, styles) {
                        val editingHere = editing != null && editing.embeds.editingIn === editing.view && source.activeBlockId == block.id
                        var rowCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
                        val caretsHere = carets.filter { it.caret.blockId == block.id }
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .testTag(embeddedBlockTag(block.id))
                                .onGloballyPositioned { rowCoordinates = it }
                                .drawWithContent {
                                    drawContent()
                                    val row = rowCoordinates ?: return@drawWithContent
                                    for (shown in caretsHere) drawEmbeddedCaret(shown, source, block, geometry, row, flagMeasurer, dark)
                                },
                        ) {
                            if (editingHere && editing != null) {
                                ActiveBlock(source, block.id, styles, geometry, blockFocus, focusWish, editing.handleHistoryKey)
                            } else {
                                InactiveBlock(
                                    source, index, block, styles, geometry, pageTitle,
                                    // A click puts the caret into the source's block through the embed (its edges, its focus).
                                    onActivate = editing?.let { embedEditing -> { blockId, placement -> embedEditing.embeds.beginEditing(embedEditing.view, blockId, placement) } },
                                    // Shift+click while the caret is in this embed: a selection from it (within the embed).
                                    onExtend = if (editingThis) source::extendSelectionTo else null,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
    if (editing != null) {
        // The stand-in for a selection across the embed's blocks (as the page's own): focused while they are selected.
        BasicTextField(
            state = source.selectionField,
            readOnly = source.readOnly,
            inputTransformation = source.selectionInputTransformation,
            lineLimits = TextFieldLineLimits.SingleLine,
            modifier = Modifier
                .offset(x = (-10_000).dp)
                .size(1.dp)
                .alpha(0f)
                .focusRequester(selectionFocus)
                .onFocusChanged { state -> source.onSelectionFieldFocusChanged(state.isFocused) }
                .onPreviewKeyEvent { event -> handleSelectionFieldKey(source, event, editing.handleHistoryKey) },
        )
    }
}

/**
 * A mouse drag across an embed's blocks (docs/embeds.md §5 A): a selection across them in the source's editor, as on
 * the page (never beyond the embed: [geometry] holds its blocks only). The caret goes into the embed first.
 */
private fun Modifier.embeddedDragSelect(
    source: PageEditorState,
    editing: EmbeddedEditing,
    geometry: EditorGeometry,
    container: () -> LayoutCoordinates?,
): Modifier = pointerInput(source, editing.view) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
        if (down.type != PointerType.Mouse || !currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
        if (currentEvent.keyboardModifiers.isPointerShiftPressed) return@awaitEachGesture
        val column = container()?.takeIf { it.isAttached } ?: return@awaitEachGesture
        val anchor = geometry.caretAt(down.position, column) ?: return@awaitEachGesture
        val anchorIsActive = editing.embeds.editingIn === editing.view && anchor.blockId == source.activeBlockId
        var dragging = false
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val change = event.changes.firstOrNull { it.id == down.id } ?: break
            if (!change.pressed) {
                if (dragging) {
                    change.consume()
                    source.endDragSelection()
                }
                break
            }
            if (!dragging) {
                if ((change.position - down.position).getDistance() < viewConfiguration.touchSlop) continue
                val target = geometry.caretAt(change.position, column) ?: continue
                // Inside the block being edited the field selects text itself.
                if (anchorIsActive && target.blockId == anchor.blockId) continue
                dragging = true
                if (editing.embeds.editingIn !== editing.view) editing.embeds.beginEditing(editing.view, anchor.blockId, CaretPlacement.AtOffset(anchor.offset))
            }
            change.consume()
            geometry.caretAt(change.position, column)?.let { source.dragSelectTo(anchor, it) }
        }
    }
}

/** Blocks the caret can be in inside an embed: text blocks (atomic, table and image blocks show a pointer, v1). */
private fun isEditableInEmbed(text: String): Boolean {
    val syntax = BlockSyntax.of(text)
    return !syntax.isEmbed && !syntax.isDatabase && !TableMarkdown.isTable(text) && io.hiki.core.markdown.ImageMarkdown.parse(text) == null
}

/**
 * Someone's caret in an embedded block (docs/embeds.md §3.3): a 2 dp bar in their colour where their caret is and a
 * flag with their first name above it, as on the source page (simplified: no stacking or idle dot).
 */
private fun DrawScope.drawEmbeddedCaret(
    shown: io.hiki.app.presence.ShownCaret,
    source: PageEditorState,
    block: Block,
    geometry: EditorGeometry,
    row: LayoutCoordinates,
    measurer: androidx.compose.ui.text.TextMeasurer,
    dark: Boolean,
) {
    val entry = geometry.find(block.id) ?: return
    val layout = entry.layout ?: return
    val text = entry.text?.takeIf { it.isAttached && row.isAttached } ?: return
    val shownText = entry.rawText.ifEmpty { block.text }
    val offset = source.caretOffsetOf(block.id, shownText, shown.caret.focus) ?: return
    val cursor = layout.getCursorRect(entry.layoutOffsetOf(offset, layout).coerceIn(0, layout.layoutInput.text.length))
    val origin = row.localPositionOf(text, Offset(cursor.left, cursor.top))
    val (fill, onFill) = io.hiki.app.presence.PresencePalette.colors(shown.person.colorIndex, dark)
    drawRect(fill, origin, Size(2.dp.toPx(), cursor.height))
    val flag = measurer.measure(shown.person.flagName, TextStyle(fontSize = 11.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium, color = onFill))
    val padding = 4.dp.toPx()
    val flagTop = origin.y - flag.size.height - 2.dp.toPx()
    drawRoundRect(fill, Offset(origin.x, flagTop), Size(flag.size.width + padding * 2, flag.size.height.toFloat()), CornerRadius(4.dp.toPx()))
    drawText(flag, topLeft = Offset(origin.x + padding, flagTop))
}
