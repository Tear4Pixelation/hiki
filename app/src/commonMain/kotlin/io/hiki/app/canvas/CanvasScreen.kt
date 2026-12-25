package io.hiki.app.canvas

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import io.hiki.app.platform.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isAltPressed as isPointerAltPressed
import androidx.compose.ui.input.pointer.isCtrlPressed as isPointerCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed as isPointerMetaPressed
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isShiftPressed as isPointerShiftPressed
import androidx.compose.ui.input.pointer.isTertiaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import io.hiki.app.comments.CommentTarget
import io.hiki.app.comments.LocalShellComments
import io.hiki.app.comments.PageComments
import io.hiki.app.editor.EditorStore
import io.hiki.app.editor.PageEditorState
import io.hiki.app.editor.rememberMarkdownStyles
import io.hiki.app.images.DecodedImage
import io.hiki.app.images.PageImages
import io.hiki.app.shell.ShellShortcut
import io.hiki.app.shell.shellShortcutFor
import io.hiki.core.canvas.CanvasDefaults
import io.hiki.core.canvas.CanvasItem
import io.hiki.core.canvas.CanvasItemType
import io.hiki.core.canvas.CanvasSize
import io.hiki.core.canvas.PlaneRect
import io.hiki.core.canvas.pageCardTarget
import io.hiki.core.markdown.ImageMarkdown
import io.hiki.core.markdown.ImageTarget
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.storage.files.ImageLoad
import io.hiki.app.comments.applyInboxTarget
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

/** What the canvas screen needs from its host (the shell's page content). */
class CanvasHost(
    val editor: PageEditorState,
    val store: EditorStore,
    val comments: PageComments?,
    val pageTitle: (PageId) -> String?,
    val onOpenPage: (PageId) -> Unit,
    val onHistoryShortcut: (ShellShortcut) -> Boolean,
    val images: PageImages? = null,
    /** The comments UI the canvas shows (a seam, [CanvasCommentsUi]). */
    val commentsUi: CanvasCommentsUi = AppCanvasCommentsUi,
    /** Where the undo shortcuts go: the canvas is the page's editor area while it has focus. */
    val onFocused: () -> Unit = {},
    /** Tests: the screen's state once it exists. */
    val onState: (CanvasState) -> Unit = {},
    /** The pages the Page card tool's picker and the cards' `[[` and link pickers offer. */
    val linkablePages: List<io.hiki.app.editor.LinkablePage> = emptyList(),
    /** Pick mode (§5 "Select Blocks on a canvas"): the canvas read only, a click picks one card; null: the normal canvas. */
    val pick: CanvasPick? = null,
    /**
     * An old iteration (docs/ui-iterations.md §5.1): where the view opens instead of the page's remembered viewport
     * (null from it: the whole canvas), and the page's viewport memory is neither read nor written. Null: the normal
     * canvas.
     */
    val initialFocus: ((CanvasState) -> io.hiki.core.canvas.PlaneRect?)? = null,
)

/**
 * The canvas as the source picker of an embed (docs/canvas.md §5, C3): a card is picked whole; ranges across cards are
 * not offered (decided 5). [refusal] says why an item can't be embedded (null: it can); [onPick] gets the card.
 */
class CanvasPick(val refusal: (CanvasItem) -> String?, val onPick: (CanvasItem) -> Unit, val onCancel: () -> Unit)

/** What the command palette can do on the canvas on screen (docs/canvas.md §4.4: "Canvas: Zoom to fit / selection"). */
class CanvasCommands(private val state: CanvasState, val zoomToFit: () -> Unit, val zoomToSelection: () -> Unit) {
    val hasSelection: Boolean get() = state.selection.isNotEmpty()
}

/** The canvas on screen (null: none), for the shell's palette. */
object ActiveCanvas {
    var current: CanvasCommands? by mutableStateOf(null)
}

/** The bottom toolbar's height and margin plus 8 dp: what the snackbars stay above (review round 1). */
internal fun canvasToolbarClearance(phone: Boolean): androidx.compose.ui.unit.Dp = if (phone) 12.dp + 56.dp + 8.dp else 16.dp + 64.dp + 8.dp

/** [content] at screen x [x] (its left edge), its middle at screen y [centerY], kept 8 dp inside the canvas's height. */
@Composable
internal fun VerticallyCenteredAtScreen(x: Float, centerY: Float, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    androidx.compose.ui.layout.Layout(content = content, modifier = Modifier.fillMaxSize().then(modifier)) { measurables, constraints ->
        val placeables = measurables.map { it.measure(constraints.copy(minWidth = 0, minHeight = 0)) }
        layout(constraints.maxWidth, constraints.maxHeight) {
            val margin = 8.dp.roundToPx()
            for (placeable in placeables) {
                val y = (centerY - placeable.height / 2f).roundToInt().coerceIn(margin, (constraints.maxHeight - placeable.height - margin).coerceAtLeast(margin))
                placeable.place(x.roundToInt(), y)
            }
        }
    }
}

/** A pointer gesture in progress on the plane. */
private sealed interface CanvasGesture {
    data class Move(val startX: Double, val startY: Double, val alt: Boolean) : CanvasGesture
    data class Marquee(val startX: Double, val startY: Double, val extend: Boolean) : CanvasGesture
    data object Pan : CanvasGesture
}

/** Phones (§6.2): content narrower than this uses the phone toolbar, the top-right zoom and bottom sheets. */
private val PhoneWidth = 600.dp

/**
 * A canvas page (docs/canvas.md §6): the plane with its items (one layer scaled for zoom, the draw cache for inactive
 * cards, composables only for the edited card and images), selection chrome, the item and selection toolbars, comment
 * pins and threads, the bottom toolbar and the zoom control.
 */
@Composable
fun CanvasScreen(host: CanvasHost, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    val state = remember(host.editor) { CanvasState(host.editor.pageId, host.editor, host.store, scope) }
    LaunchedEffect(state) { state.follow() }
    SideEffect { host.onState(state) }
    val cardEditing = remember(state) { EmbedCardEditing(host.editor, host.pageTitle, scope, state::memberChanges) }
    val currentPages = rememberUpdatedState(host.linkablePages)
    val embedCards: CanvasEmbedCards = remember(state, host.comments) { AppCanvasEmbedCards(host.editor, host.comments) { currentPages.value } }
    // Focusable popovers over a card (the bar's link menu, pickers) claim the canvas's keys and take the card's field
    // focus while open (PopoverKeyGuard, PopoverFocusSink): Backspace never reaches the card under them.
    val popoverKeys = remember(state) { io.hiki.app.ui.PopoverKeyGuard() }
    androidx.compose.runtime.CompositionLocalProvider(io.hiki.app.ui.LocalPopoverKeyGuard provides popoverKeys) {
        BoxWithConstraints(modifier.fillMaxSize().testTag("canvas-screen")) {
            val phone = maxWidth < PhoneWidth
            CanvasContent(state, host, cardEditing, embedCards, phone, popoverKeys)
        }
    }
}

@Composable
private fun CanvasContent(
    state: CanvasState,
    host: CanvasHost,
    cardEditing: CanvasCardEditing,
    embedCards: CanvasEmbedCards,
    phone: Boolean,
    popoverKeys: io.hiki.app.ui.PopoverKeyGuard,
) {
    val picking = host.pick != null
    // An old iteration's plane leaves the page's own viewport memory alone.
    val keepsViewport = !picking && host.initialFocus == null
    val density = LocalDensity.current
    val camera = state.camera
    camera.density = density.density
    val scheme = MaterialTheme.colorScheme
    val surfaces = remember(scheme) { CanvasSurfaces(scheme) }
    val markdown = rememberMarkdownStyles()
    val typography = MaterialTheme.typography
    // File chips on the cards (docs/ui-files.md): their looks, and what they say now (a card is measured again with it).
    val fileTexts = host.editor.blocks.map { it.text }.filter { "hiki:file/" in it }
    val fileLooks = io.hiki.app.editor.rememberFileChipLooks(fileTexts.joinToString("\n"))
    val canvasFiles = host.editor.files
    if (canvasFiles != null) io.hiki.app.editor.ShowsFileChips(canvasFiles, host.editor.pageId) { host.editor.blocks.map { it.text } }
    val textStyles = remember(markdown, typography, scheme, fileLooks) {
        CanvasTextStyles(
            markdown = markdown,
            textColor = scheme.onSurface,
            frameTitle = typography.titleMedium,
            frameHeadingTitle = typography.headlineSmall,
            pageCardTitle = typography.titleMedium,
            label = typography.labelLarge.copy(color = scheme.onSurfaceVariant),
            fileLooks = fileLooks,
        )
    }
    val measurer = rememberTextMeasurer(cacheSize = 0)
    val cache = remember(state) { CanvasTextCache() }
    CanvasMeasuring(state, cache)
    var viewport by remember { mutableStateOf(IntSize.Zero) }
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    val snackbars = io.hiki.app.ui.snackbar.LocalHikiSnackbars.current
    val shellComments = LocalShellComments.current
    val comments = host.comments
    var threadItemId by remember { mutableStateOf<BlockId?>(null) }
    var pagePickerAt by remember { mutableStateOf<PagePickerPlace?>(null) }
    // The item toolbar's drag handle is dragging: the toolbar stays (invisible) where the drag began.
    var handleDragAt by remember { mutableStateOf<androidx.compose.ui.geometry.Offset?>(null) }
    var embedPickerAt by remember { mutableStateOf<EmbedPickerPlace?>(null) }
    // A double-click on empty plane: the add menu at that plane point.
    var addMenuAt by remember { mutableStateOf<io.hiki.core.canvas.PlanePoint?>(null) }
    // The pie menu (hold C, or a desktop double-click on empty plane): CanvasPie.kt.
    var pie by remember { mutableStateOf<CanvasPieState?>(null) }
    // Where the pointer last was over the canvas (px): where hold C opens the pie. Not state: moves never recompose.
    val lastPointer = remember { arrayOfNulls<androidx.compose.ui.geometry.Offset>(1) }
    var pieRelease by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    var spaceHeld by remember { mutableStateOf(false) }
    var gestureGuides by remember { mutableStateOf<List<SnapGuide>>(emptyList()) }
    val currentHost by rememberUpdatedState(host)

    val viewportMemory = io.hiki.app.settings.LocalDevicePreferences.current?.canvasViewports ?: CanvasViewports
    // Review round 1: the shell's snackbars ("Item deleted") sit above the bottom toolbar, never over it.
    val snackbarPlacement = io.hiki.app.ui.snackbar.LocalHikiSnackbarPlacement.current
    if (snackbarPlacement != null) {
        val clearance = canvasToolbarClearance(phone)
        SideEffect { snackbarPlacement.bottomClearance = clearance }
        DisposableEffect(snackbarPlacement) { onDispose { snackbarPlacement.bottomClearance = 0.dp } }
    }
    val clipboard = androidx.compose.ui.platform.LocalClipboard.current
    SideEffect {
        state.onNotice = { message -> snackbars?.post(message, null) }
        // Magnetic arrow ends: a larger pull on touch.
        state.captureRadiusDp = if (phone) 56.0 else 40.0
    }

    // First open (§6.2): the remembered viewport, else fit everything unless that drops below Full on a small screen.
    var placed by remember(state) { mutableStateOf(false) }
    LaunchedEffect(state, viewport, state.loaded) {
        if (placed || viewport == IntSize.Zero || !state.loaded) return@LaunchedEffect
        val remembered = if (keepsViewport) viewportMemory.of(state.pageId) else null
        val focus = host.initialFocus?.let { focusOf -> focusOf(state) ?: state.contentBounds }
        if (remembered != null) {
            camera.restore(remembered)
        } else if (focus != null) {
            camera.fit(focus, viewport.width, viewport.height, paddingPx = 64f * density.density)
        } else {
            val bounds = state.contentBounds
            if (bounds == null) {
                camera.zoomTo(1f)
                camera.panX = viewport.width / 2f - 160f * density.density
                camera.panY = viewport.height / 3f
            } else {
                camera.fit(bounds, viewport.width, viewport.height)
                if (camera.zoom < CanvasLod.FULL_FROM) {
                    val firstFrame = state.scene.readingOrder(state.rects).firstOrNull { it.type == CanvasItemType.Frame }
                    val target = firstFrame?.let { state.rects[it.id] } ?: bounds
                    camera.zoomTo(0.7f)
                    camera.panX = 48f * density.density - (target.x * camera.scale).toFloat()
                    camera.panY = 48f * density.density - (target.y * camera.scale).toFloat()
                }
            }
        }
        placed = true
    }
    DisposableEffect(state, viewportMemory) { onDispose { if (placed && keepsViewport) viewportMemory.remember(state.pageId, camera.snapshot()) } }
    // Saved once the view has been still for a moment, so a closed app keeps it too (§2.8: per device, never synced).
    LaunchedEffect(state, viewportMemory, placed) {
        if (!placed || !keepsViewport) return@LaunchedEffect
        androidx.compose.runtime.snapshotFlow { camera.snapshot() }.collectLatest { viewport ->
            kotlinx.coroutines.delay(600)
            viewportMemory.remember(state.pageId, viewport)
        }
    }

    var lod by remember { mutableStateOf(CanvasLod.Full) }
    SideEffect { lod = CanvasLod.of(camera.zoom, lod) }
    val currentLod = CanvasLod.of(camera.zoom, lod)

    // Culling (spike §9): viewport + 0.5 screen, quantised to 256 dp.
    val queryRect by remember(state) {
        derivedStateOf {
            if (viewport == IntSize.Zero) return@derivedStateOf PlaneRect(0.0, 0.0, 0.0, 0.0)
            val visible = camera.visibleRect(viewport.width, viewport.height)
            val marginX = visible.width * CanvasMetrics.CULL_MARGIN
            val marginY = visible.height * CanvasMetrics.CULL_MARGIN
            val quantum = CanvasMetrics.QUERY_QUANTUM
            val left = floor((visible.x - marginX) / quantum) * quantum
            val top = floor((visible.y - marginY) / quantum) * quantum
            val right = ceil((visible.right + marginX) / quantum) * quantum
            val bottom = ceil((visible.bottom + marginY) / quantum) * quantum
            PlaneRect(left, top, right - left, bottom - top)
        }
    }
    val visibleItems by remember(state) {
        derivedStateOf {
            val ids = state.index.query(queryRect)
            val stacking = state.scene.stacking + state.scene.items.filter { it.isUnplaced }
            stacking.filter { it.id in ids || it.id in state.selection }
        }
    }
    // Text for the visible cards, measured over the next frames (greek bars until then).
    val dark = surfaces.dark
    LaunchedEffect(visibleItems, currentLod, state.blocks, dark, state.editingItemId, io.hiki.app.editor.fileChipTexts(fileTexts, fileLooks)) {
        if (currentLod == CanvasLod.Overview) return@LaunchedEffect
        for (item in visibleItems) {
            if (item.type == CanvasItemType.Frame || item.type == CanvasItemType.Image || item.type == CanvasItemType.Connector) continue
            val widthPx = (state.scene.width(item) * density.density).roundToInt()
            val color = surfaces.cardText(item.color)
            val texts = item.blocks.map { it.text }
            cache.request(item.id) {
                cache.keyFor(texts + io.hiki.app.editor.fileChipTexts(texts, fileLooks), widthPx, color, dark, 0) to { measureCard(item, widthPx, measurer, textStyles, density, color, host.pageTitle) }
            }
        }
    }

    val editingItem = state.editingItemId?.let(state::item)
    val editingCardTools = editingItem != null && !state.readOnly
    val imageItems = if (currentLod == CanvasLod.Full) visibleItems.filter { it.type == CanvasItemType.Image } else emptyList()
    // C3: embed cards are the app's embed card (live blocks) at Full; Compact and Overview draw their chip.
    val embedItems = if (currentLod == CanvasLod.Full) visibleItems.filter { it.type == CanvasItemType.Embed } else emptyList()
    val composed = buildSet {
        editingItem?.let { add(it.id) }
        imageItems.forEach { add(it.id) }
        embedItems.forEach { add(it.id) }
    }
    val dragging = if (state.movePreview != null) state.selection else emptySet()
    val drawInput = CanvasDrawInput(visibleItems, currentLod, surfaces, textStyles, cache, measurer, composed, dragging)

    fun handleHistoryKey(event: KeyEvent): Boolean? {
        val shortcut = shellShortcutFor(event) ?: return null
        if (shortcut != ShellShortcut.Undo && shortcut != ShellShortcut.Redo) return null
        if (state.readOnly) return true
        return currentHost.onHistoryShortcut(shortcut)
    }

    /** The caret back into [item]'s field where it was (the card moved between the plane and the dialog). */
    fun refocusCard(item: CanvasItem) {
        val blockId = host.editor.activeBlockId?.takeIf { active -> item.blocks.any { it.id == active } }
        cardEditing.begin(item, atEnd = true, at = blockId?.let { it to host.editor.blockField.selection.start })
    }

    fun stopEditing() {
        state.poppedOutItemId = null
        cardEditing.stop()
        state.editingItemId?.let { itemId ->
            cache.forget(itemId)
            state.measuredHeights.remove(itemId)
        }
        state.editingItemId = null
        runCatching { focus.requestFocus() }
    }

    /**
     * The block and raw offset under plane point ([planeX], [planeY]) of [item] as it is drawn (review round 1: a
     * double-click edits with the caret there): from the card's measured text, its display offset mapped to Markdown.
     */
    fun caretAt(item: CanvasItem, planeX: Double, planeY: Double): Pair<BlockId, Int>? {
        val rect = state.shownRect(item.id) ?: return null
        val text = cache.get(item.id) ?: return null
        val unit = density.density
        val localX = ((planeX - rect.x) * unit).toFloat() - CanvasMetrics.CARD_PADDING * unit
        val localY = ((planeY - rect.y) * unit).toFloat()
        val blocks = text.layouts.filter { it.display != null && it.blockIndex in item.blocks.indices }
        val placed = blocks.firstOrNull { localY < it.top + it.layout.size.height } ?: blocks.lastOrNull() ?: return null
        val offset = placed.layout.getOffsetForPosition(androidx.compose.ui.geometry.Offset(localX - placed.left, localY - placed.top))
        return item.blocks[placed.blockIndex].id to (placed.rawOffsetOf(offset) ?: 0)
    }

    fun beginEditing(item: CanvasItem, atEnd: Boolean = true, at: Pair<BlockId, Int>? = null) {
        if (state.readOnly) return
        if (item.type == CanvasItemType.Image || item.type == CanvasItemType.PageCard) return
        state.selection = setOf(item.id)
        state.editingItemId = item.id
        host.onFocused()
        if (item.type != CanvasItemType.Embed) cardEditing.begin(item, atEnd, at)
    }

    fun fitAll() {
        state.contentBounds?.let { camera.fit(it, viewport.width, viewport.height) }
    }

    fun fitSelection() {
        state.selectionBounds?.let { camera.fit(it, viewport.width, viewport.height, maxZoom = 2f) }
    }

    fun animateTo(rect: PlaneRect, minZoom: Float) {
        val targetZoom = maxOf(camera.zoom, minZoom).coerceAtMost(CanvasCamera.MAX_ZOOM)
        val panelWidth = if (shellComments?.panelOpen == true && !phone) 376f * density.density else 0f
        val targetPanX = (viewport.width - panelWidth) / 2f - (rect.centerX * targetZoom * density.density).toFloat()
        val targetPanY = viewport.height / 2f - (rect.centerY * targetZoom * density.density).toFloat()
        val startZoom = camera.zoom
        val startX = camera.panX
        val startY = camera.panY
        scope.launch {
            val progress = Animatable(0f)
            progress.animateTo(1f, tween(300, easing = androidx.compose.animation.core.CubicBezierEasing(0.2f, 0f, 0f, 1f))) {
                camera.zoomTo(startZoom + (targetZoom - startZoom) * value)
                camera.panX = startX + (targetPanX - startX) * value
                camera.panY = startY + (targetPanY - startY) * value
            }
        }
    }

    fun deleteSelection() {
        state.deleteSelection { operationId, count ->
            if (operationId != null) {
                snackbars?.post(if (count == 1) "Item deleted" else "$count items deleted", "Undo") {
                    scope.launch { host.editor.undoIfNewest(operationId) }
                }
            }
        }
    }

    /** Zooms to [item] (search hits, Copy link to item, the Inbox; §4.4): selected, at ≥ 90 %, 300 ms emphasized. */
    fun revealItem(item: CanvasItem, openThread: Boolean) {
        state.selection = setOf(item.id)
        state.shownRect(item.id)?.let { animateTo(it, 0.9f) }
        if (openThread) threadItemId = item.id
    }

    /** "Copy embed" (§5): an embed of the card's blocks on the clipboard; pasted into a page it is an embed block. */
    fun copyEmbed(item: CanvasItem) {
        val text = host.editor.embedTextOf(item.blocks.map { it.id }) ?: return
        scope.launch { io.hiki.app.platform.writeClipboardText(clipboard, text) }
        snackbars?.post("Copied as embed", null)
    }

    fun createEmbedCard(embedText: String, planeX: Double, planeY: Double, centred: Boolean = false) {
        val size = CanvasSize(CanvasDefaults.EMBED_WIDTH)
        val (atX, atY) = if (centred) CanvasState.topLeftCentredOn(CanvasTool.Embed, planeX, planeY, size) else planeX to planeY
        state.create(CanvasTool.Embed, atX, atY, text = embedText, size = size)
    }

    /** An embed card's own actions (§3.2): Open source, Edit range (the pickers at the card), Remove (deletes the card). */
    fun embedActionsOf(item: CanvasItem): CanvasEmbedActions = CanvasEmbedActions(
        openSource = { pageId, _ -> currentHost.onOpenPage(pageId) },
        editRange = if (state.readOnly) null else ({
            val config = io.hiki.core.embeds.EmbedConfigCodec.parse(item.head.text)
            val rect = state.shownRect(item.id)
            if (config != null && rect != null) embedPickerAt = EmbedPickerPlace(rect.x, rect.y, editing = config.source, replacing = item.head.id)
        }),
        remove = if (state.readOnly) null else ({
            state.selection = setOf(item.id)
            deleteSelection()
        }),
    )

    fun copyLink(item: CanvasItem) {
        val link = io.hiki.app.editor.PageRoutes.blockRoute(state.pageId, item.head.id)
        scope.launch { io.hiki.app.platform.writeClipboardText(clipboard, link) }
        snackbars?.post("Copied link to item", null)
    }

    fun startComment(item: CanvasItem?) {
        val pageComments = comments ?: return
        if (!pageComments.canComment) return
        if (item == null) {
            shellComments?.panelOpen = true
            pageComments.start(CommentTarget.Page)
            return
        }
        pageComments.start(CommentTarget.Block(item.head.id))
        threadItemId = item.id
    }

    fun pickImage(platform: io.hiki.app.images.ImagePlatform, insertion: io.hiki.app.images.ImageInsertion?, atX: Double, atY: Double, centred: Boolean = false) {
        insertion ?: return
        scope.launch {
            val files = platform.pickImages(multiple = false)
            val uploaded = insertion.upload(files).firstOrNull() ?: return@launch
            val (markdownText, widthPx, heightPx) = uploaded
            val width = minOf(480.0, widthPx.toDouble().coerceAtLeast(CanvasDefaults.GRID * 3))
            val height = if (widthPx > 0) width * heightPx / widthPx else width
            val size = CanvasSize(width, height.coerceAtLeast(24.0))
            val (x, y) = if (centred) CanvasState.topLeftCentredOn(CanvasTool.Image, atX, atY, size) else atX to atY
            state.create(CanvasTool.Image, x, y, text = markdownText, size = size)
        }
    }

    val imagePlatform = io.hiki.app.images.rememberImagePlatform()
    val imageInsertion = host.images?.let { images ->
        remember(images, host.editor) { io.hiki.app.images.ImageInsertion(host.editor, images, scope) { message -> snackbars?.post(message, null) } }
    }
    imageInsertion?.dialog?.let { io.hiki.app.images.ImageInsertionDialog(it) }

    fun createPageCard(page: io.hiki.app.editor.LinkablePage, planeX: Double, planeY: Double, centred: Boolean = false) {
        val label = page.title.ifBlank { "Untitled" }.replace("\\", "\\\\").replace("[", "\\[").replace("]", "\\]")
        val (atX, atY) = if (centred) CanvasState.topLeftCentredOn(CanvasTool.Page, planeX, planeY, null) else planeX to planeY
        state.create(CanvasTool.Page, atX, atY, text = "[$label](hiki:page/${page.id.value})")
    }

    fun activateTool(tool: CanvasTool) {
        if (!tool.enabled) return
        state.tool = tool
        // Page card (§6.4): the page picker opens at the tool's button; a click on the plane opens it there instead.
        pagePickerAt = if (tool == CanvasTool.Page) PagePickerPlace.Toolbar else null
        // Embed card (C3): the same for the embed pickers (page search, then the range).
        embedPickerAt = if (tool == CanvasTool.Embed) EmbedPickerPlace(null, null) else null
        if (tool == CanvasTool.Image) {
            // The image goes to the middle of the view.
            val visible = camera.visibleRect(viewport.width, viewport.height)
            pickImage(imagePlatform, imageInsertion, visible.centerX - 160, visible.centerY - 120)
            state.tool = CanvasTool.Select
        }
        runCatching { focus.requestFocus() }
    }

    fun createAt(tool: CanvasTool, planeX: Double, planeY: Double, centred: Boolean = false) {
        // The pie and the Add list centre the new item on their point (user 2026-12-05), by its default size (an image's
        // and the cards' real size once known); a creating tool's click keeps the item's corner there.
        val corner = if (centred) CanvasState.topLeftCentredOn(tool, planeX, planeY, null) else planeX to planeY
        when (tool) {
            CanvasTool.Text -> state.create(CanvasTool.Text, corner.first, corner.second)?.let { id ->
                scope.launch {
                    // Open the new card for typing once its block is read back.
                    withTimeoutOrNull(2_000) { while (state.item(id) == null) kotlinx.coroutines.delay(16) }
                    state.item(id)?.let { beginEditing(it) }
                }
            }
            CanvasTool.Frame -> state.create(CanvasTool.Frame, corner.first, corner.second, text = "Frame")
            CanvasTool.Page -> pagePickerAt = PagePickerPlace.Plane(planeX, planeY, centred)
            CanvasTool.Embed -> embedPickerAt = EmbedPickerPlace(planeX, planeY, centred = centred)
            CanvasTool.Image -> pickImage(imagePlatform, imageInsertion, planeX, planeY, centred)
            else -> Unit
        }
    }

    /** Ctrl/⌘+Shift+M or the bar's Comment in a card (§4.2): a text thread on the selected text, else a block thread. */
    fun commentOnCardSelection() {
        val pageComments = comments?.takeIf { it.canComment } ?: return
        val blockId = host.editor.activeBlockId
        val selection = host.editor.blockField.selection
        val item = state.editingItemId?.let(state::item)
        if (blockId != null && !selection.collapsed) {
            pageComments.start(CommentTarget.Text(blockId, selection.min, selection.max), host.editor.blockField.text.substring(selection.min, selection.max))
            threadItemId = item?.id
        } else {
            startComment(item)
        }
    }

    fun closePie() {
        pie = null
        pieRelease?.cancel()
        pieRelease = null
        runCatching { focus.requestFocus() }
    }

    /** The pie's pick: the item made at the pie's centre (Page and Embed open their pickers there, as their tools do). */
    fun pickFromPie(slot: CanvasPieSlot) {
        val open = pie ?: return
        closePie()
        createAt(slot.tool, camera.planeX(open.centre.x), camera.planeY(open.centre.y), centred = true)
    }

    fun openPie(at: androidx.compose.ui.geometry.Offset, mode: CanvasPieMode) {
        addMenuAt = null
        pie = CanvasPieState.open(at, mode, density.density, viewport.width, viewport.height)
    }

    /**
     * Hold C (press, move, release), and the pie's keys while it is open: its letters pick, Esc cancels. Auto-repeat
     * never reopens it, and a release only counts when C is not pressed again within 60 ms (key repeat that arrives as
     * release + press pairs). Never while a card is typed in ([onKey] only sees keys no field took).
     */
    fun pieKey(event: KeyEvent): Boolean? {
        val open = pie
        val plain = !event.isCtrlPressed && !event.isMetaPressed && !event.isAltPressed
        if (event.type == KeyEventType.KeyUp) {
            if (event.key != Key.C || open?.mode != CanvasPieMode.Hold) return null
            pieRelease?.cancel()
            pieRelease = scope.launch {
                kotlinx.coroutines.delay(60)
                pieRelease = null
                val held = pie ?: return@launch
                if (held.mode != CanvasPieMode.Hold) return@launch
                val slot = held.highlighted
                if (slot != null) pickFromPie(slot) else closePie()
            }
            return true
        }
        if (event.type != KeyEventType.KeyDown) return null
        if (event.key == Key.C && plain) {
            if (pieRelease != null) {
                pieRelease?.cancel()
                pieRelease = null
                return true
            }
            if (open != null) return true
            if (state.editingItemId != null || state.readOnly || picking || state.tool == CanvasTool.Arrow) return null
            openPie(lastPointer[0] ?: androidx.compose.ui.geometry.Offset(viewport.width / 2f, viewport.height / 2f), CanvasPieMode.Hold)
            return true
        }
        if (open == null) return null
        if (event.key == Key.Escape) {
            closePie()
            return true
        }
        if (plain) {
            val slot = CanvasPieGeometry.slots.firstOrNull { event.key == keyOf(it.key) }
            if (slot != null) {
                pickFromPie(slot)
                return true
            }
        }
        // Other keys wait while the pie is open (no tool switches under it).
        return true
    }

    fun onKey(event: KeyEvent): Boolean {
        pieKey(event)?.let { return it }
        if (event.type != KeyEventType.KeyDown) {
            if (event.key == Key.Spacebar) spaceHeld = false
            return false
        }
        val primary = event.isCtrlPressed || event.isMetaPressed
        handleHistoryKey(event)?.let { return it }
        val commentKey = event.key == Key.M && primary && (event.isShiftPressed || event.isAltPressed)
        if (state.editingItemId != null) {
            // Ctrl/⌘+Shift+M in a card (§4.2): a text thread on the selected text, else a block thread on the item.
            if (!commentKey || comments?.canComment != true) return false
            commentOnCardSelection()
            return true
        }
        val step = if (event.isShiftPressed) CanvasDefaults.GRID else 1.0
        when {
            event.key == Key.Spacebar -> spaceHeld = true
            event.key == Key.Escape -> if (state.selection.isNotEmpty()) state.clearSelection() else return false
            (event.key == Key.Delete || event.key == Key.Backspace) && !state.readOnly && state.selection.isNotEmpty() -> deleteSelection()
            primary && event.key == Key.D -> state.duplicateSelection()
            primary && event.isShiftPressed && event.key == Key.G -> state.ungroupSelection()
            primary && event.key == Key.G -> state.groupSelection()
            primary && event.key == Key.Zero -> camera.zoomAt(1f / camera.zoom, viewport.width / 2f, viewport.height / 2f)
            primary && event.key == Key.RightBracket -> state.bringToFront()
            primary && event.key == Key.LeftBracket -> state.sendToBack()
            event.key == Key.RightBracket -> state.forward()
            event.key == Key.LeftBracket -> state.backward()
            event.isShiftPressed && event.key == Key.One -> fitAll()
            event.isShiftPressed && event.key == Key.Two -> fitSelection()
            primary && event.isShiftPressed && event.key == Key.M || primary && event.isAltPressed && event.key == Key.M ->
                startComment(state.selection.singleOrNull()?.let(state::item))
            event.key == Key.Equals || event.key == Key.Plus || event.key == Key.NumPadAdd ->
                camera.zoomAt(CanvasCamera.nextStep(camera.zoom, up = true) / camera.zoom, viewport.width / 2f, viewport.height / 2f)
            event.key == Key.Minus || event.key == Key.NumPadSubtract ->
                camera.zoomAt(CanvasCamera.nextStep(camera.zoom, up = false) / camera.zoom, viewport.width / 2f, viewport.height / 2f)
            event.key == Key.DirectionLeft && state.selection.isNotEmpty() -> state.nudge(-step, 0.0)
            event.key == Key.DirectionRight && state.selection.isNotEmpty() -> state.nudge(step, 0.0)
            event.key == Key.DirectionUp && state.selection.isNotEmpty() -> state.nudge(0.0, -step)
            event.key == Key.DirectionDown && state.selection.isNotEmpty() -> state.nudge(0.0, step)
            event.key == Key.Enter && state.selection.size == 1 -> state.item(state.selection.first())?.let { beginEditing(it) }
            event.key == Key.Tab -> {
                // Tab / Shift+Tab move through the items in reading order (§6.2).
                val order = state.scene.readingOrder(state.rects)
                if (order.isEmpty()) return true
                val current = order.indexOfFirst { it.id in state.selection }
                val next = when {
                    current < 0 -> if (event.isShiftPressed) order.last() else order.first()
                    event.isShiftPressed -> order[(current - 1 + order.size) % order.size]
                    else -> order[(current + 1) % order.size]
                }
                state.selection = setOf(next.id)
                state.rects[next.id]?.let { rect ->
                    val visible = camera.visibleRect(viewport.width, viewport.height)
                    if (!visible.contains(rect)) animateTo(rect, camera.zoom)
                }
            }
            !primary && !event.isAltPressed -> {
                val tool = CanvasTool.entries.firstOrNull { it.key != null && event.key == keyOf(it.key) } ?: return false
                if (state.readOnly && tool != CanvasTool.Select && tool != CanvasTool.Hand) return false
                activateTool(tool)
            }
            else -> return false
        }
        return true
    }

    val panelOpen = shellComments?.panelOpen == true && comments != null
    var rootCoordinates by remember { mutableStateOf<androidx.compose.ui.layout.LayoutCoordinates?>(null) }
    val panelReserve = if (panelOpen && !phone) 376.dp else 0.dp

    Box(
        Modifier
            .fillMaxSize()
            .background(surfaces.plane)
            .onSizeChanged { viewport = it }
            .onGloballyPositioned { rootCoordinates = it }
            .focusRequester(focus)
            .focusable()
            .onPreviewKeyEvent { event ->
                // A focusable popover over the canvas has the keys (PopoverKeyGuard): none reach a card.
                if (popoverKeys.isClaimed) return@onPreviewKeyEvent true
                // An open slash / `[[` menu takes Esc itself.
                if (event.key == Key.Escape && host.editor.isInlineMenuShown) return@onPreviewKeyEvent false
                // An arrow's label is one line: Enter (any modifier) ends typing instead of making a second block.
                val editingArrow = state.editingItemId?.let(state::item)?.type == CanvasItemType.Connector
                if (editingArrow && (event.key == Key.Enter || event.key == Key.NumPadEnter)) {
                    if (event.type == KeyEventType.KeyDown) stopEditing()
                    return@onPreviewKeyEvent true
                }
                // Esc while a card is edited leaves the card first (the item stays selected, §6.2).
                if (event.type == KeyEventType.KeyDown && event.key == Key.Escape && state.editingItemId != null) {
                    stopEditing()
                    true
                } else {
                    false
                }
            }
            .onKeyEvent(::onKey)
            .drawBehind { if (currentLod == CanvasLod.Full) drawGridDots(camera, surfaces.gridDot) }
            .canvasWheel(state)
            .canvasMiddlePan(camera)
            .canvasArrowHover(state)
            .pointerInput(Unit) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        lastPointer[0] = if (event.type == PointerEventType.Exit) null else event.changes.firstOrNull()?.position
                    }
                }
            }
            .canvasPointer(
                state = state,
                spaceHeld = { spaceHeld },
                onFocus = {
                    runCatching { focus.requestFocus() }
                    currentHost.onFocused()
                },
                onCreate = ::createAt,
                onEdit = { item, planeX, planeY ->
                    if (item.type == CanvasItemType.PageCard) pageCardTarget(item.head.text)?.let(currentHost.onOpenPage) else beginEditing(item, at = caretAt(item, planeX, planeY))
                },
                onStopEditing = ::stopEditing,
                onAddMenu = { planeX, planeY, screen, touch ->
                    // Desktop: the pie in click mode. Phones and touch keep the Add list (a thumb covers half a pie).
                    if (touch || phone) addMenuAt = io.hiki.core.canvas.PlanePoint(planeX, planeY) else openPie(screen, CanvasPieMode.Click)
                },
                onGuides = { gestureGuides = it },
                editedContent = {
                    // Inside the edited card's padding the field handles the pointer (text selection).
                    val item = state.editingItemId?.let(state::item) ?: return@canvasPointer null
                    val rect = state.shownRect(item.id) ?: return@canvasPointer null
                    if (item.type == CanvasItemType.Embed) {
                        rect
                    } else if (item.type == CanvasItemType.Frame) {
                        PlaneRect(rect.x + CanvasMetrics.FRAME_TITLE_LEFT, rect.y + 8, rect.width - 2 * CanvasMetrics.FRAME_TITLE_LEFT, 40.0)
                    } else {
                        PlaneRect(rect.x + CanvasMetrics.CARD_PADDING, rect.y + CanvasMetrics.CARD_PADDING, rect.width - 2 * CanvasMetrics.CARD_PADDING, rect.height - 2 * CanvasMetrics.CARD_PADDING)
                    }
                },
            ),
    ) {
        // The plane: one layer scaled for zoom (never re-laid out, never offscreen: spike §9).
        Box(
            Modifier
                .fillMaxSize()
                .graphicsLayer {
                    transformOrigin = TransformOrigin(0f, 0f)
                    scaleX = camera.zoom
                    scaleY = camera.zoom
                    translationX = camera.panX
                    translationY = camera.panY
                },
        ) {
            // Frames, then the arrows (§6.3, and the arrow being drawn), then the cards: arrows never run over a
            // card's text (a label can hide under a card instead).
            CanvasItemsLayer(state, drawInput, frames = true)
            androidx.compose.foundation.layout.Spacer(Modifier.fillMaxSize().drawBehind { drawConnectors(state, drawInput) })
            CanvasItemsLayer(state, drawInput, frames = false)
            for (item in imageItems) {
                val rect = state.shownRect(item.id) ?: continue
                key(item.id.value) { CanvasImageItem(host, item, rect, surfaces) }
            }
            for (item in embedItems) {
                val rect = state.shownRect(item.id) ?: continue
                key(item.id.value) {
                    CanvasEmbedItem(state, item, rect, embedCards, editing = state.editingItemId == item.id, historyKey = ::handleHistoryKey, actions = embedActionsOf(item))
                }
            }
            if (editingItem != null && editingItem.type != CanvasItemType.Embed) {
                val rect = state.shownRect(editingItem.id)
                if (rect != null) {
                    if (state.poppedOutItemId != editingItem.id) {
                        key(editingItem.id.value) { EditedCard(state, editingItem, rect, cardEditing, surfaces, ::handleHistoryKey, onOpenFull = { state.poppedOutItemId = editingItem.id }) }
                    }
                }
            }
        }

        // Screen-space chrome: selection outlines, resize handles, guides, the marquee.
        SelectionChrome(state, currentLod, surfaces, gestureGuides + (state.movePreview?.guides ?: emptyList()) + (state.resizePreview?.guides ?: emptyList()))
        if (!state.readOnly && state.selection.size == 1 && state.movePreview == null && currentLod != CanvasLod.Overview) {
            state.item(state.selection.first())?.let { item -> EdgeHandles(state, item, phone) }
        }
        if (currentLod != CanvasLod.Overview) {
            ConnectionPointsOverlay(state)
            // The item toolbar sits 8 dp left of the selection unless that is off screen (then right of it).
            // The item toolbar now sits beyond the handles (review round 1): all four show.
            ArrowHandles(state, phone, leftCovered = false)
            ReattachChips(state)
        }

        // Comment pins (constant screen size, §4.3).
        if (comments != null) {
            val byItem = openThreadsByItem(state, comments)
            val pinned = pinnedItems(state, byItem, currentLod)
            for ((itemId, threads) in pinned) {
                val item = state.item(itemId) ?: continue
                val rect = state.shownRect(itemId) ?: continue
                if (currentLod == CanvasLod.Overview && item.type != CanvasItemType.Frame && item.frameId != null) continue
                val latest = threads.flatMap { it.comments }.maxByOrNull { it.createdAt }
                val inside = currentLod == CanvasLod.Overview && item.type == CanvasItemType.Frame
                val x = camera.screenX(rect.right) - with(density) { (if (inside) 64.dp else 14.dp).toPx() }
                val y = camera.screenY(rect.y) - with(density) { (if (inside) -12.dp else 14.dp).toPx() }
                AtScreen(x, y) {
                    CommentPin(
                        count = threads.size,
                        latestAuthor = latest?.author?.shownName,
                        latestAuthorId = latest?.author?.id,
                        active = threadItemId == itemId,
                        compact = currentLod != CanvasLod.Full,
                        onClick = {
                            if (inside) {
                                animateTo(rect, 0.9f)
                            } else {
                                threadItemId = if (threadItemId == itemId) null else itemId
                                state.selection = setOf(itemId)
                            }
                        },
                        modifier = Modifier.testTag("canvas-pin-${itemId.value}"),
                    )
                }
            }
        }

        // The item toolbar left of the selected or edited item (§6.4); hidden while dragging, at Overview, for viewers.
        val selectedItems = state.selection.mapNotNull(state::item)
        val toolbarItem = selectedItems.firstOrNull { it.type != CanvasItemType.Connector }
        val selectedArrow = selectedItems.singleOrNull()?.takeIf { it.type == CanvasItemType.Connector }
        if (selectedArrow != null && state.movePreview == null && state.endDrag == null && state.editingItemId == null && currentLod != CanvasLod.Overview) {
            val ends = selectedArrow.placement?.connector
            val bounds = state.connectorPath(selectedArrow.id)?.bounds
            if (ends != null && bounds != null && (!state.readOnly || comments?.canComment == true)) {
                val top = camera.screenY(bounds.y) - with(density) { 64.dp.toPx() }
                CenteredAtScreen(camera.screenX(bounds.centerX), top.coerceAtLeast(with(density) { 8.dp.toPx() })) {
                    if (state.readOnly) {
                        CanvasItemToolbar(
                            color = null, mixedColors = false, surfaces = surfaces, canEdit = false, canComment = true, phone = phone,
                            onColor = {}, onComment = { startComment(selectedArrow) }, onDragStart = {}, onDrag = { _, _ -> }, onDragEnd = {},
                        )
                    } else {
                        CanvasArrowToolbar(
                            route = ends.route,
                            heads = ends.heads,
                            dash = ends.dash,
                            canComment = comments?.canComment == true,
                            onRoute = { state.setRoute(it) },
                            onHeads = { state.setHeads(it) },
                            onDash = { state.setDash(it) },
                            onLabel = { beginEditing(selectedArrow) },
                            onComment = { startComment(selectedArrow) },
                            onDelete = ::deleteSelection,
                            compact = phone,
                        )
                    }
                }
            }
        }
        val canComment = comments?.canComment == true
        val handleDragging = handleDragAt != null
        val handlesShown = !state.readOnly && state.editingItemId == null && selectedItems.size == 1 &&
            selectedItems.first().type != CanvasItemType.Connector
        val toolbarGap = if (handlesShown) 36.dp else 12.dp
        if (toolbarItem != null && (state.movePreview == null || handleDragging) && currentLod != CanvasLod.Overview && (!state.readOnly || canComment)) {
            val bounds = state.selectionBounds
            if (bounds != null) {
                val toolbarWidth = with(density) { 48.dp.toPx() }
                val margin = with(density) { 8.dp.toPx() }
                // Review round 1: both toolbars the same distance from the item, beyond the side handles when shown.
                val gap = with(density) { toolbarGap.toPx() }
                var x = camera.screenX(bounds.x) - gap - toolbarWidth
                if (x < margin) x = camera.screenX(bounds.right) + gap
                // Centred on the part of the item that is on screen (a tall card keeps its toolbar in view).
                val visibleTop = camera.screenY(bounds.y).coerceAtLeast(margin)
                val visibleBottom = camera.screenY(bounds.bottom).coerceAtMost(viewport.height - margin)
                val centreY = (visibleTop + visibleBottom) / 2
                val colors = selectedItems.filter { it.type != CanvasItemType.Connector }.map { it.color }.distinct()
                val shownAt = handleDragAt ?: androidx.compose.ui.geometry.Offset(x, centreY)
                VerticallyCenteredAtScreen(shownAt.x, shownAt.y, Modifier.alpha(if (handleDragging) 0f else 1f)) {
                    CanvasItemToolbar(
                        color = colors.singleOrNull(),
                        mixedColors = colors.size > 1,
                        surfaces = surfaces,
                        canEdit = !state.readOnly,
                        canComment = canComment && state.selection.size == 1,
                        phone = phone,
                        onColor = { state.recolor(it) },
                        onComment = { startComment(toolbarItem) },
                        onDragStart = {
                            handleDragAt = shownAt
                            state.movePreview = CanvasMovePreview(0.0, 0.0, emptyList())
                        },
                        onDrag = { dxPx, dyPx ->
                            val preview = state.movePreview ?: CanvasMovePreview(0.0, 0.0, emptyList())
                            state.movePreview = preview.copy(dx = preview.dx + dxPx / camera.scale, dy = preview.dy + dyPx / camera.scale)
                            state.dropFrameId = dropFrameFor(state)
                        },
                        onDragEnd = {
                            handleDragAt = null
                            state.movePreview?.let { preview -> state.commitMove(preview.dx, preview.dy) }
                            state.dropFrameId = null
                        },
                    )
                }
                if (!state.readOnly && state.editingItemId == null && state.movePreview == null) {
                    val centre = camera.screenX(bounds.centerX)
                    // The same gap as the item toolbar's, above the 48 dp toolbar.
                    val top = camera.screenY(bounds.y) - gap - with(density) { 48.dp.toPx() }
                    if (top > 0) {
                        CenteredAtScreen(centre, top) {
                            val boxes = selectedItems.count { it.type != CanvasItemType.Connector }
                            CanvasSelectionToolbar(
                                onFront = state::bringToFront,
                                onBack = state::sendToBack,
                                onDuplicate = state::duplicateSelection,
                                onDelete = ::deleteSelection,
                                itemCount = boxes,
                                isGroup = state.selectionIsGroup,
                                onGroup = state::groupSelection,
                                onUngroup = state::ungroupSelection,
                                onAlign = { state.align(it) },
                                onDistribute = { state.distribute(it) },
                                onCopyLink = selectedItems.singleOrNull()?.let { item -> { copyLink(item) } },
                                fixedSize = state.selectionFixed,
                                onSizeMode = { fixed -> selectedItems.singleOrNull()?.let { state.setFixed(it.id, fixed) } },
                                onCopyEmbed = selectedItems.singleOrNull()?.takeIf { it.type != CanvasItemType.Frame && it.type != CanvasItemType.Connector && !it.isUnplaced }
                                    ?.let { item -> { copyEmbed(item) } },
                            )
                        }
                    }
                }
            }
        }

        // The thread popover beside its item (desktop) or a bottom sheet (phone).
        val threadItem = threadItemId?.let(state::item)
        if (comments != null && threadItem != null) {
            val byItem = openThreadsByItem(state, comments)
            val threads = byItem[threadItem.id].orEmpty()
            val draftOnItem = comments.draft?.let { draft ->
                val blockId = (draft.target as? CommentTarget.Block)?.blockId ?: (draft.target as? CommentTarget.Text)?.blockId
                blockId != null && threadItem.blocks.any { it.id == blockId }
            } == true
            if (threads.isEmpty() && !draftOnItem) {
                SideEffect { threadItemId = null }
            } else if (phone) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
                    CanvasThreadSheet(comments, threadItem, threads, host.commentsUi, { id -> state.blocks.firstOrNull { it.id == id }?.text }, onClose = {
                        threadItemId = null
                        comments.cancelDraft()
                    })
                }
            } else {
                val rect = state.shownRect(threadItem.id)
                if (rect != null) {
                    val gap = with(density) { 28.dp.toPx() }
                    val popoverWidth = with(density) { 340.dp.toPx() }
                    val right = camera.screenX(rect.right) + gap
                    val x = if (right + popoverWidth < viewport.width - with(density) { panelReserve.toPx() }) right else camera.screenX(rect.x) - gap - popoverWidth
                    val y = camera.screenY(rect.y).coerceIn(8f, (viewport.height - with(density) { 200.dp.toPx() }).coerceAtLeast(8f))
                    AtScreen(x, y) {
                        CanvasThreadPopover(comments, threadItem, threads, host.commentsUi, { id -> state.blocks.firstOrNull { it.id == id }?.text })
                    }
                }
            }
        }

        // The bottom toolbar and the zoom control (both move left of an open panel).
        BoxWithConstraints(Modifier.fillMaxSize().padding(end = panelReserve)) {
            // Too narrow for the toolbar and the zoom side by side (an open panel on a small window): the zoom goes top-right.
            val zoomOnTop = phone || maxWidth < 760.dp
            if (picking) {
                CanvasPickBar(state, host.pick!!, Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp))
            } else if (!(phone && editingCardTools)) {
                CanvasBottomToolbar(
                    state = state,
                    phone = phone,
                    onTool = ::activateTool,
                    modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = if (phone) 12.dp else 16.dp),
                    pagePicker = {
                        if (pagePickerAt == PagePickerPlace.Toolbar) {
                            CanvasPagePicker(host, state.pageId, io.hiki.app.ui.menu.HikiMenuPlacement.Above, onDismiss = { pagePickerAt = null }) { page ->
                                pagePickerAt = null
                                val visible = camera.visibleRect(viewport.width, viewport.height)
                                createPageCard(page, visible.centerX - 140, visible.centerY - 44)
                            }
                        }
                    },
                    embedPicker = {
                        val place = embedPickerAt
                        if (place != null && place.x == null) {
                            embedCards.Pickers(editing = null, line = io.hiki.app.editor.select.PagePickerLine(0, 0, 0), onEmbed = { text ->
                                embedPickerAt = null
                                val visible = camera.visibleRect(viewport.width, viewport.height)
                                createEmbedCard(text, visible.centerX - CanvasDefaults.EMBED_WIDTH / 2, visible.centerY - 100)
                            }, onDismiss = { embedPickerAt = null })
                        }
                    },
                )
            }
            CanvasZoomControl(
                zoom = camera.zoom,
                phone = phone,
                onZoomStep = { up -> camera.zoomAt(CanvasCamera.nextStep(camera.zoom, up) / camera.zoom, viewport.width / 2f, viewport.height / 2f) },
                onFitAll = ::fitAll,
                onFitSelection = if (state.selection.isEmpty()) null else ::fitSelection,
                onZoomTo = { zoom -> camera.zoomAt(zoom / camera.zoom, viewport.width / 2f, viewport.height / 2f) },
                onFitContent = if (state.contentBounds != null) ::fitAll else null,
                modifier = Modifier.align(if (zoomOnTop) Alignment.TopEnd else Alignment.BottomEnd).padding(if (phone) 12.dp else 16.dp),
            )
        }

        // The comments panel (§4.3): at the right on a desktop, a tall bottom sheet on a phone.
        if (panelOpen && comments != null) {
            val panelModifier = if (phone) {
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().fillMaxHeight(0.88f)
            } else {
                Modifier.align(Alignment.CenterEnd).padding(8.dp).width(368.dp).fillMaxHeight()
            }
            CanvasCommentsPanel(
                state = state,
                comments = comments,
                ui = host.commentsUi,
                phone = phone,
                onJump = { item ->
                    state.selection = setOf(item.id)
                    state.shownRect(item.id)?.let { animateTo(it, 0.9f) }
                    if (phone) shellComments?.panelOpen = false
                    threadItemId = item.id
                },
                onClose = { shellComments?.panelOpen = false },
                modifier = panelModifier,
            )
        }

        // A page card dropped on the plane: the page picker at the drop point (§6.4).
        (pagePickerAt as? PagePickerPlace.Plane)?.let { place ->
            AtScreen(camera.screenX(place.x), camera.screenY(place.y)) {
                Box(Modifier.size(1.dp)) {
                    CanvasPagePicker(host, state.pageId, io.hiki.app.ui.menu.HikiMenuPlacement.BelowWithGap, onDismiss = { pagePickerAt = null }) { page ->
                        pagePickerAt = null
                        createPageCard(page, place.x, place.y, place.centred)
                    }
                }
            }
        }

        // The add menu of a double-click on empty plane: every kind of item, made at that spot (Page and Embed open their
        // pickers there, as their tools do).
        addMenuAt?.let { place ->
            AtScreen(camera.screenX(place.x), camera.screenY(place.y)) {
                Box(Modifier.size(1.dp)) {
                    CanvasAddMenu(onDismiss = { addMenuAt = null }) { tool ->
                        addMenuAt = null
                        createAt(tool, place.x, place.y, centred = true)
                    }
                }
            }
        }

        pie?.let { open -> CanvasPie(open, onPick = ::pickFromPie, onCancel = ::closePie) }

        // An embed card dropped on the plane, `/embed` in a card or Edit range: the embed pickers there (C3).
        embedPickerAt?.takeIf { it.x != null && it.y != null }?.let { place ->
            AtScreen(camera.screenX(place.x!!), camera.screenY(place.y!!)) {
                Box(Modifier.size(1.dp)) {
                    embedCards.Pickers(editing = place.editing, line = io.hiki.app.editor.select.PagePickerLine(0, 0, 0), onEmbed = { text ->
                        embedPickerAt = null
                        val target = place.replacing
                        if (target != null) {
                            host.editor.replaceEmbed(target, text)
                        } else {
                            createEmbedCard(text, place.x, place.y, place.centred)
                        }
                    }, onDismiss = { embedPickerAt = null })
                }
            }
        }

        // Open in full (approved sizing mockup): the edited fixed card in a dialog; closing returns to the card.
        val poppedOut = state.poppedOutItemId?.let(state::item)?.takeIf { it.id == state.editingItemId }
        if (poppedOut != null) {
            val size = poppedOut.placement?.size
            CardDialog(
                item = poppedOut,
                editing = cardEditing,
                host = host,
                phone = phone,
                sizeText = "${size?.w?.roundToInt() ?: 0} × ${size?.h?.roundToInt() ?: 0}",
                historyKey = ::handleHistoryKey,
                onClose = {
                    state.poppedOutItemId = null
                    refocusCard(poppedOut)
                },
            )
            LaunchedEffect(poppedOut.id) { refocusCard(poppedOut) }
        } else if (state.poppedOutItemId != null) {
            SideEffect { state.poppedOutItemId = null }
        }

        // The editor's tools over the edited card: formatting bar, slash menu, link picker (C1 gap, §4.2).
        if (editingCardTools && poppedOut == null && editingItem?.type != CanvasItemType.Connector && editingItem?.type != CanvasItemType.Embed) {
            val commentBar = comments?.takeIf { it.canComment }?.let { pageComments ->
                io.hiki.app.editor.CommentBarAction(
                    canEdit = pageComments.rights?.canEdit != false,
                    enabled = host.editor.multiSelection == null && host.editor.activeBlockId != null,
                    shortcut = "Ctrl+Shift+M",
                    onClick = ::commentOnCardSelection,
                )
            }
            CanvasCardTools(
                editor = host.editor,
                geometry = cardEditing.geometry,
                camera = camera,
                box = { rootCoordinates },
                pages = host.linkablePages,
                phone = phone,
                comment = commentBar,
                onUndo = { host.onHistoryShortcut(ShellShortcut.Undo) },
                onRedo = { host.onHistoryShortcut(ShellShortcut.Redo) },
            )
        }
        io.hiki.app.editor.PopoverFocusSink(host.editor, popoverKeys)
        // `/embed` typed in a card (C3): the embed becomes its own embed card right of that card (§2.2: an embed card
        // is one block; a card holds no embed block).
        val embedRequest = host.editor.embedRequest
        LaunchedEffect(embedRequest) {
            if (embedRequest != null) {
                host.editor.embedRequest = null
                val card = state.scene.itemOf(embedRequest.blockId)?.let { state.shownRect(it.id) }
                val at = card?.let { it.right + 40 to it.y } ?: camera.visibleRect(viewport.width, viewport.height).let { it.centerX to it.centerY }
                embedPickerAt = EmbedPickerPlace(at.first, at.second)
            }
        }

        if (state.loaded && state.scene.items.isEmpty() && !state.readOnly) {
            Text(
                "Pick Text or Frame below and click the canvas",
                style = MaterialTheme.typography.bodyLarge,
                color = scheme.onSurfaceVariant,
                modifier = Modifier.align(Alignment.Center).testTag("canvas-empty-hint"),
            )
        }
    }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    // Middle-button drag pans the plane (review); on the web the browser's own autoscroll would take that button.
    LaunchedEffect(Unit) { io.hiki.app.platform.preventMiddleClickAutoscroll() }

    // The palette's "Canvas: Zoom to fit / Zoom to selection" act on this canvas while it shows (§4.4).
    val commands = remember(state) { CanvasCommands(state, zoomToFit = { fitAll() }, zoomToSelection = { fitSelection() }) }
    DisposableEffect(commands, picking) {
        if (!picking) ActiveCanvas.current = commands
        onDispose { if (ActiveCanvas.current === commands) ActiveCanvas.current = null }
    }

    // A search hit, a copied item link or an Inbox item on this canvas: zoom to its item (§4.4, §5).
    LaunchedEffect(state) {
        io.hiki.app.inbox.InboxPageTargets.pending.collect { request ->
            if (picking || request == null || request.pageId != state.pageId.value) return@collect
            androidx.compose.runtime.snapshotFlow { state.loaded && placed }.first { it }
            io.hiki.app.inbox.InboxPageTargets.consume(request)
            val place = comments?.let { pageComments ->
                androidx.compose.runtime.snapshotFlow { pageComments.loaded }.first { it }
                pageComments.applyInboxTarget(request.target)
            }
            val blockId = (place as? io.hiki.app.comments.TargetPlace.Block)?.blockId
                ?: request.target.blockId?.let(::BlockId)
                ?: request.target.mentionId?.substringBefore('/')?.takeIf { it.isNotEmpty() }?.let(::BlockId)
            if (place == io.hiki.app.comments.TargetPlace.Panel || place == io.hiki.app.comments.TargetPlace.Header) shellComments?.panelOpen = true
            val item = blockId?.let(state.scene::itemOf) ?: return@collect
            revealItem(item, openThread = request.target.threadId != null)
        }
    }
}

/**
 * Where the embed pickers are open (C3): at the toolbar's button ([x] null), or at a plane point (a click with the Embed
 * tool, `/embed` in a card, Edit range of the card [replacing] with its current source [editing]).
 */
private data class EmbedPickerPlace(
    val x: Double?,
    val y: Double?,
    val editing: io.hiki.core.embeds.EmbedSource? = null,
    val replacing: BlockId? = null,
    /** Made from the pie or the Add list: the card is centred on ([x], [y]). */
    val centred: Boolean = false,
)

/**
 * An embed card (C3, §2.2, §6.5 "the card look decided for embeds in pages"): the app's embed card at the item's place
 * in the plane's layer; its height is measured (automatic). Until the card is edited (double-click), a cover keeps the
 * pointer for the canvas (select, move); while edited, its source's blocks take it (edit in place, embeds.md §5 A).
 */
@Composable
private fun CanvasEmbedItem(
    state: CanvasState,
    item: CanvasItem,
    rect: PlaneRect,
    cards: CanvasEmbedCards,
    editing: Boolean,
    historyKey: (KeyEvent) -> Boolean?,
    actions: CanvasEmbedActions,
) {
    val density = LocalDensity.current
    val left = rect.x * density.density
    val top = rect.y * density.density
    val fixed = state.isFixed(item)
    Box(
        Modifier
            .offset { IntOffset(left.roundToInt(), top.roundToInt()) }
            .width(rect.width.dp)
            .then(if (fixed) Modifier.height(rect.height.dp).clip(RoundedCornerShape(CanvasMetrics.CARD_CORNER.dp)) else Modifier)
            .onSizeChanged { size ->
                if (item.placement?.size?.h == null) {
                    val height = size.height / density.density.toDouble()
                    if (abs((state.measuredHeights[item.id] ?: 0.0) - height) > 0.5) state.measuredHeights[item.id] = height
                }
            }
            .testTag("canvas-embed-${item.id.value}"),
    ) {
        // A fixed embed card scrolls inside (the wheel over it moves its content, [CanvasState.scrollCard]).
        Box(
            Modifier
                .then(if (fixed) Modifier.wrapContentHeight(align = Alignment.Top, unbounded = true) else Modifier)
                .offset { IntOffset(0, -(state.scrollOf(item.id) * density.density).roundToInt()) }
                .onSizeChanged { size -> state.contentHeights[item.id] = size.height / density.density.toDouble() },
        ) {
            cards.Card(item.head.id, item.head.text, editing, inFrame = item.frameId != null && state.item(item.frameId!!) != null, historyKey = historyKey, actions = actions)
        }
        // Not edited: the canvas has the pointer (the cover takes the hit, nothing consumes it).
        if (!editing) Box(Modifier.matchParentSize().pointerInput(item.id) { awaitPointerEventScope { while (true) awaitPointerEvent() } })
    }
}

/** Pick mode's bar (§5): the picked card, Embed (disabled with the reason) and Cancel. */
@Composable
private fun CanvasPickBar(state: CanvasState, pick: CanvasPick, modifier: Modifier) {
    val picked = state.selection.singleOrNull()?.let(state::item)
    val reason = when {
        picked == null -> "Click the card to embed"
        else -> pick.refusal(picked)
    }
    val colors = MaterialTheme.colorScheme
    androidx.compose.material3.Surface(modifier = modifier.testTag("canvas-pick-bar"), shape = RoundedCornerShape(28.dp), color = colors.surfaceContainerHigh, shadowElevation = 3.dp) {
        androidx.compose.foundation.layout.Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (picked != null && reason == null) "Embed “${itemLabel(picked)}”" else reason ?: "",
                style = MaterialTheme.typography.labelLarge,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier.padding(horizontal = 12.dp).widthIn(max = 320.dp),
            )
            androidx.compose.material3.TextButton(onClick = pick.onCancel, modifier = Modifier.testTag("canvas-pick-cancel")) { Text("Cancel") }
            androidx.compose.material3.Button(onClick = { picked?.let(pick.onPick) }, enabled = picked != null && reason == null, modifier = Modifier.testTag("canvas-pick-embed")) {
                Text("Embed")
            }
        }
    }
}

/** The add menu (a double-click on empty plane): Text card, Page card, Embed card, Frame, Image. */
@Composable
private fun CanvasAddMenu(onDismiss: () -> Unit, onPick: (CanvasTool) -> Unit) {
    io.hiki.app.ui.menu.HikiMenu(expanded = true, onDismissRequest = onDismiss, offset = IntOffset.Zero, modifier = Modifier.testTag("canvas-add-menu")) {
        group(label = "Add") {
            for ((tool, label) in listOf(
                CanvasTool.Text to "Text card",
                CanvasTool.Page to "Page card",
                CanvasTool.Embed to "Embed card",
                CanvasTool.Frame to "Frame",
                CanvasTool.Image to "Image",
            )) {
                item(
                    text = label,
                    onClick = { onPick(tool) },
                    leadingIcon = { androidx.compose.material3.Icon(tool.icon, contentDescription = null, modifier = Modifier.size(io.hiki.app.ui.menu.HikiMenuDefaults.IconSize)) },
                    modifier = Modifier.testTag("canvas-add-${tool.name.lowercase()}"),
                )
            }
        }
    }
}

/** Where the Page card tool's picker is open: at the toolbar's button, or at the point clicked on the plane. */
private sealed interface PagePickerPlace {
    data object Toolbar : PagePickerPlace
    data class Plane(val x: Double, val y: Double, val centred: Boolean = false) : PagePickerPlace
}

/** The page picker of the Page card tool (embeds review round 1's [io.hiki.app.editor.select.PagePickerMenu]). */
@Composable
private fun CanvasPagePicker(
    host: CanvasHost,
    canvasPageId: PageId,
    placement: io.hiki.app.ui.menu.HikiMenuPlacement,
    onDismiss: () -> Unit,
    onPick: (io.hiki.app.editor.LinkablePage) -> Unit,
) {
    io.hiki.app.editor.select.PagePickerMenu(
        title = "Add a page card",
        pages = host.linkablePages,
        recentPageIds = host.editor.recentPageIds,
        currentPageId = canvasPageId,
        placement = placement,
        onPick = onPick,
        onDismiss = onDismiss,
    )
}

private fun keyOf(character: Char): Key = when (character) {
    'V' -> Key.V
    'H' -> Key.H
    'T' -> Key.T
    'F' -> Key.F
    'A' -> Key.A
    'E' -> Key.E
    'P' -> Key.P
    'I' -> Key.I
    else -> Key.Unknown
}

@Composable
private fun key(value: String, content: @Composable () -> Unit) = androidx.compose.runtime.key(value) { content() }

/** The frame a move drops into: the one under the moved selection's centre (none for frames, which don't nest). */
private fun dropFrameFor(state: CanvasState): BlockId? {
    val bounds = state.selectionBounds ?: return null
    if (state.selection.any { state.item(it)?.type == CanvasItemType.Frame }) return null
    return state.frameAt(bounds.centerX, bounds.centerY, exclude = state.selection)?.id
}

/** The edited card: its blocks as the editor's fields at the card's place (in the plane layer, so text scales). */
@Composable
private fun EditedCard(
    state: CanvasState,
    item: CanvasItem,
    rect: PlaneRect,
    editing: CanvasCardEditing,
    surfaces: CanvasSurfaces,
    historyKey: (KeyEvent) -> Boolean?,
    onOpenFull: () -> Unit,
) {
    val density = LocalDensity.current
    val frame = item.type == CanvasItemType.Frame
    val fixed = state.isFixed(item)
    val contentColor = if (frame) surfaces.frameTitle(item.color) else surfaces.cardText(item.color)
    val left = rect.x * density.density
    val top = rect.y * density.density
    // A fixed card keeps its size and scroll position while edited (the approved sizing mockup); its content scrolls.
    val scrollState = androidx.compose.foundation.rememberScrollState()
    if (fixed) {
        LaunchedEffect(item.id) { scrollState.scrollTo((state.scrollOf(item.id) * density.density).roundToInt()) }
        LaunchedEffect(item.id) { androidx.compose.runtime.snapshotFlow { scrollState.value }.collect { state.cardScroll[item.id] = it / density.density.toDouble() } }
    }
    Box(
        Modifier
            .offset { IntOffset(left.roundToInt(), top.roundToInt()) }
            .width(rect.width.dp)
            .then(if (fixed) Modifier.height(rect.height.dp).clip(RoundedCornerShape(CanvasMetrics.CARD_CORNER.dp)) else Modifier)
            .testTag("canvas-edited-card"),
    ) {
        Box(
            Modifier
                .then(if (fixed) Modifier.fillMaxSize().verticalScroll(scrollState) else Modifier)
                .padding(if (frame) androidx.compose.foundation.layout.PaddingValues(start = 16.dp, top = 6.dp, end = 16.dp) else androidx.compose.foundation.layout.PaddingValues(CanvasMetrics.CARD_PADDING.dp))
                .onSizeChanged { size ->
                    val height = size.height / density.density.toDouble() + 2 * CanvasMetrics.CARD_PADDING
                    if (!frame && item.placement?.size?.h == null) {
                        if (abs((state.measuredHeights[item.id] ?: 0.0) - height) > 0.5) state.measuredHeights[item.id] = height
                    }
                    if (!frame) state.contentHeights[item.id] = height
                },
        ) {
            androidx.compose.runtime.CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides contentColor) {
                editing.Content(item, historyKey)
            }
        }
        if (fixed) {
            // Open in full: the card in a larger dialog (full screen on a phone); closing returns to it, same size.
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(6.dp)
                    .size(32.dp)
                    .clip(androidx.compose.foundation.shape.CircleShape)
                    .background(MaterialTheme.colorScheme.secondaryContainer)
                    .clickable(onClick = onOpenFull)
                    .semantics { contentDescription = "Open in full" }
                    .testTag("canvas-open-full"),
                contentAlignment = Alignment.Center,
            ) {
                androidx.compose.material3.Icon(io.hiki.app.icons.CanvasSymbols.OpenInFull, contentDescription = null, tint = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.size(18.dp))
            }
        }
    }
}

/**
 * "Open in full" (the approved sizing mockup): a fixed card edited in a larger dialog (desktop, 28 dp corners) or full
 * screen (phone): the card's title, a note that the card keeps its size, its blocks as the editor's fields, the
 * formatting bar. Closing (✕ / Done / Esc / outside) returns to the card on the plane, same size, still edited.
 */
@Composable
private fun CardDialog(
    item: CanvasItem,
    editing: CanvasCardEditing,
    host: CanvasHost,
    phone: Boolean,
    sizeText: String,
    historyKey: (KeyEvent) -> Boolean?,
    onClose: () -> Unit,
) {
    androidx.compose.ui.window.Dialog(onDismissRequest = onClose, properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
        val colors = MaterialTheme.colorScheme
        Box(Modifier.fillMaxSize().padding(if (phone) 0.dp else 24.dp), contentAlignment = Alignment.Center) {
            androidx.compose.material3.Surface(
                shape = if (phone) androidx.compose.ui.graphics.RectangleShape else RoundedCornerShape(28.dp),
                color = colors.surfaceContainerHigh,
                modifier = (if (phone) Modifier.fillMaxSize() else Modifier.widthIn(max = 720.dp).fillMaxWidth().fillMaxHeight(0.85f)).testTag("canvas-card-dialog"),
            ) {
                androidx.compose.foundation.layout.Column(Modifier.fillMaxSize()) {
                    androidx.compose.foundation.layout.Row(
                        Modifier.fillMaxWidth().padding(start = if (phone) 4.dp else 24.dp, end = 8.dp, top = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (phone) {
                            androidx.compose.material3.IconButton(onClick = onClose) { androidx.compose.material3.Icon(io.hiki.app.icons.CanvasSymbols.Close, contentDescription = "Close") }
                        }
                        Text(itemLabel(item), style = MaterialTheme.typography.headlineSmall, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        if (phone) {
                            androidx.compose.material3.TextButton(onClick = onClose, modifier = Modifier.testTag("canvas-card-dialog-close")) { Text("Done") }
                        } else {
                            androidx.compose.material3.IconButton(onClick = onClose, modifier = Modifier.testTag("canvas-card-dialog-close")) {
                                androidx.compose.material3.Icon(io.hiki.app.icons.CanvasSymbols.CloseFullscreen, contentDescription = "Back to the card")
                            }
                        }
                    }
                    Text(
                        "The card keeps its size ($sizeText)",
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                        modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 8.dp),
                    )
                    androidx.compose.material3.Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = colors.surfaceContainerLowest,
                        modifier = Modifier.weight(1f).fillMaxWidth().padding(horizontal = if (phone) 8.dp else 16.dp),
                    ) {
                        Box(Modifier.fillMaxSize().verticalScroll(androidx.compose.foundation.rememberScrollState()).padding(horizontal = 24.dp, vertical = 20.dp)) {
                            editing.Content(item, historyKey)
                        }
                    }
                    io.hiki.app.editor.FormattingBar(
                        editor = host.editor,
                        pages = host.linkablePages,
                        compact = phone,
                        onUndo = { host.onHistoryShortcut(ShellShortcut.Undo) },
                        onRedo = { host.onHistoryShortcut(ShellShortcut.Redo) },
                        modifier = Modifier.align(Alignment.CenterHorizontally).padding(12.dp),
                    )
                }
            }
        }
    }
}

/** An image item (§2.2): its picture loaded like the image block's, on its card (8 dp padding). */
@Composable
private fun CanvasImageItem(host: CanvasHost, item: CanvasItem, rect: PlaneRect, surfaces: CanvasSurfaces) {
    val images = host.images
    val density = LocalDensity.current
    val image = remember(item.head.text) { ImageMarkdown.parse(item.head.text) }
    var decoded by remember(item.head.text) { mutableStateOf<DecodedImage?>(null) }
    val fileId = (image?.target as? ImageTarget.File)?.id
    if (images != null && fileId != null) {
        LaunchedEffect(fileId) {
            val widthPx = (ceil(rect.width * density.density / 256.0) * 256).toInt()
            val load = images.files.load(host.editor.pageId, fileId, widthPx)
            if (load is ImageLoad.Ready) {
                val key = "${fileId.value}:${load.variantWidth ?: "original"}"
                decoded = images.cached(key) ?: images.decode(load.bytes, load.info, density)?.also { images.remember(key, it) }
            }
        }
    }
    val left = rect.x * density.density
    val top = rect.y * density.density
    Box(
        Modifier
            .offset { IntOffset(left.roundToInt(), top.roundToInt()) }
            .size(rect.width.dp, rect.height.dp)
            .padding(CanvasMetrics.IMAGE_PADDING.dp)
            .clip(RoundedCornerShape(8.dp))
            .testTag("canvas-image-${item.id.value}"),
        contentAlignment = Alignment.Center,
    ) {
        when (val shown = decoded) {
            is DecodedImage.Bitmap -> Image(shown.bitmap, contentDescription = image?.alt, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
            is DecodedImage.Drawing -> Image(shown.painter, contentDescription = image?.alt, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
            null -> Box(Modifier.fillMaxSize().background(surfaces.greek))
        }
    }
}

/** Selection outlines (2 dp `primary`), snapping guides (1 dp `tertiary`) and the marquee, in screen space. */
@Composable
private fun SelectionChrome(state: CanvasState, lod: CanvasLod, surfaces: CanvasSurfaces, guides: List<SnapGuide>) {
    val camera = state.camera
    val scheme = surfaces.scheme
    androidx.compose.foundation.Canvas(Modifier.fillMaxSize()) {
        val stroke = 2.dp.toPx()
        for (itemId in state.selection) {
            val item = state.item(itemId) ?: continue
            if (item.type == CanvasItemType.Connector) continue
            val rect = state.shownRect(itemId) ?: continue
            val corner = (if (item.type == CanvasItemType.Frame) CanvasMetrics.FRAME_CORNER + 2 else CanvasMetrics.CARD_CORNER + 2) * camera.scale
            val inset = 3.dp.toPx()
            drawRoundRect(
                scheme.primary,
                Offset(camera.screenX(rect.x) - inset, camera.screenY(rect.y) - inset),
                Size((rect.width * camera.scale).toFloat() + 2 * inset, (rect.height * camera.scale).toFloat() + 2 * inset),
                CornerRadius(corner),
                style = Stroke(stroke),
            )
        }
        for (guide in guides) {
            if (guide.vertical) {
                val x = camera.screenX(guide.at)
                drawLine(scheme.tertiary, Offset(x, camera.screenY(guide.from)), Offset(x, camera.screenY(guide.to)), 1.dp.toPx())
            } else {
                val y = camera.screenY(guide.at)
                drawLine(scheme.tertiary, Offset(camera.screenX(guide.from), y), Offset(camera.screenX(guide.to), y), 1.dp.toPx())
            }
        }
        state.marquee?.let { area ->
            val topLeft = Offset(camera.screenX(area.x), camera.screenY(area.y))
            val size = Size((area.width * camera.scale).toFloat(), (area.height * camera.scale).toFloat())
            drawRect(scheme.primary.copy(alpha = 0.08f), topLeft, size)
            drawRect(scheme.primary, topLeft, size, style = Stroke(1.dp.toPx()))
        }
        if (lod == CanvasLod.Overview) return@Canvas
    }
}

/** An item's edge a resize handle sits on (approved sizing mockup: side handles only, no corners). */
private enum class ResizeEdge(val tag: String, val vertical: Boolean) {
    Left("left", false), Right("right", false), Top("top", true), Bottom("bottom", true)
}

/**
 * Resize handles on the selected item's edges (review round 1, #6): left and right change the width (a card that fits
 * its content keeps fitting), top and bottom set a height (the card becomes Fixed size). While a card fits its content
 * only the bottom handle of the two shows, quieter (outlined) with the tooltip "Drag to set a fixed height"; a
 * double-click on the top or bottom handle of a fixed card fits it again. Drags snap to the 8 dp grid (§6.2).
 */
@Composable
private fun EdgeHandles(state: CanvasState, item: CanvasItem, phone: Boolean) {
    // The handles stay where the drag started (a handle that followed the preview would cancel its own drag).
    val rect = state.rects[item.id] ?: return
    val fitting = state.canFit(item) && !state.isFixed(item)
    val edges = ResizeEdge.entries.filter { edge -> !(fitting && edge == ResizeEdge.Top) }
    for (edge in edges) {
        val quiet = fitting && edge == ResizeEdge.Bottom
        if (quiet) {
            ResizeTooltip("Drag to set a fixed height") { EdgeHandle(state, item, rect, edge, phone, quiet = true) }
        } else {
            EdgeHandle(state, item, rect, edge, phone, quiet = false)
        }
    }
}

@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
private fun ResizeTooltip(text: String, content: @Composable () -> Unit) {
    // The app's standard plain tooltip (inverse surface), no extra emphasis.
    androidx.compose.material3.TooltipBox(
        positionProvider = androidx.compose.material3.TooltipDefaults.rememberTooltipPositionProvider(androidx.compose.material3.TooltipAnchorPosition.Below),
        tooltip = { PlainTooltip { Text(text) } },
        state = androidx.compose.material3.rememberTooltipState(),
        content = content,
    )
}

@Composable
private fun EdgeHandle(state: CanvasState, item: CanvasItem, rect: PlaneRect, edge: ResizeEdge, phone: Boolean, quiet: Boolean) {
    val camera = state.camera
    val density = LocalDensity.current
    val scheme = MaterialTheme.colorScheme
    val long = if (phone) 40.dp else 32.dp
    val short = if (phone) 24.dp else 16.dp
    val targetWidth = if (edge.vertical) long else short
    val targetHeight = if (edge.vertical) short else long
    val anchorX = when (edge) {
        ResizeEdge.Left -> rect.x
        ResizeEdge.Right -> rect.right
        else -> rect.centerX
    }
    val anchorY = when (edge) {
        ResizeEdge.Top -> rect.y
        ResizeEdge.Bottom -> rect.bottom
        else -> rect.centerY
    }
    val x = camera.screenX(anchorX) - with(density) { targetWidth.toPx() } / 2
    val y = camera.screenY(anchorY) - with(density) { targetHeight.toPx() } / 2
    Box(
        Modifier
            .offset { IntOffset(x.roundToInt(), y.roundToInt()) }
            .size(targetWidth, targetHeight)
            .testTag("canvas-resize-${edge.tag}")
            .pointerInput(item.id, edge) {
                var lastRelease = 0L
                // The handle takes the press itself (consumed), so the plane underneath never starts a move.
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    var current = state.rects[item.id] ?: rect
                    var moved = false
                    while (true) {
                        val event = awaitPointerEvent()
                        val change = event.changes.firstOrNull { it.id == down.id } ?: break
                        if (!change.pressed) {
                            change.consume()
                            if (moved) {
                                state.resizePreview?.let { preview -> state.commitResize(item.id, preview.rect, setsHeight = edge.vertical) }
                            } else if (edge.vertical && change.uptimeMillis - lastRelease < viewConfiguration.doubleTapTimeoutMillis) {
                                // A double-click on the top or bottom handle: fit the content again.
                                state.setFixed(item.id, fixed = false)
                            }
                            lastRelease = change.uptimeMillis
                            break
                        }
                        val amount = change.position - change.previousPosition
                        change.consume()
                        if (amount == Offset.Zero) continue
                        moved = true
                        current = resizedByEdge(current, edge, (amount.x / camera.scale).toDouble(), (amount.y / camera.scale).toDouble())
                        state.resizePreview = CanvasResizePreview(item.id, snappedEdge(current, edge), emptyList())
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        val barModifier = Modifier.size(if (edge.vertical) 28.dp else 6.dp, if (edge.vertical) 6.dp else 28.dp).clip(RoundedCornerShape(3.dp))
        Box(if (quiet) barModifier.background(scheme.surface).border(1.5.dp, scheme.outline, RoundedCornerShape(3.dp)) else barModifier.background(scheme.primary))
    }
}

/** [current] with [edge] moved by ([dx], [dy]) plane dp, never below the minimum size. */
private fun resizedByEdge(current: PlaneRect, edge: ResizeEdge, dx: Double, dy: Double): PlaneRect {
    val minimum = io.hiki.core.canvas.CanvasLimits.MIN_SIZE
    val left = if (edge == ResizeEdge.Left) minOf(current.x + dx, current.right - minimum) else current.x
    val top = if (edge == ResizeEdge.Top) minOf(current.y + dy, current.bottom - minimum) else current.y
    val right = if (edge == ResizeEdge.Right) maxOf(current.right + dx, current.x + minimum) else current.right
    val bottom = if (edge == ResizeEdge.Bottom) maxOf(current.bottom + dy, current.y + minimum) else current.bottom
    return PlaneRect(left, top, right - left, bottom - top)
}

/** The moving edge of [current] on the 8 dp grid (§6.2: resize snaps like a move). */
private fun snappedEdge(current: PlaneRect, edge: ResizeEdge): PlaneRect {
    val left = if (edge == ResizeEdge.Left) CanvasSnapping.toGrid(current.x) else current.x
    val top = if (edge == ResizeEdge.Top) CanvasSnapping.toGrid(current.y) else current.y
    val right = if (edge == ResizeEdge.Right) CanvasSnapping.toGrid(current.right) else current.right
    val bottom = if (edge == ResizeEdge.Bottom) CanvasSnapping.toGrid(current.bottom) else current.bottom
    return PlaneRect(left, top, right - left, bottom - top)
}

/**
 * A middle-button drag pans the plane, over items too (review): seen first (the initial pass) and consumed, so the
 * plane's own gestures (select, move, marquee) never start from it.
 */
private fun Modifier.canvasMiddlePan(camera: CanvasCamera): Modifier = pointerInput(camera) {
    awaitPointerEventScope {
        var panning = false
        var last = Offset.Zero
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val change = event.changes.firstOrNull() ?: continue
            when {
                event.type == PointerEventType.Press && event.buttons.isTertiaryPressed -> {
                    panning = true
                    last = change.position
                    change.consume()
                }
                panning && !event.buttons.isTertiaryPressed -> {
                    panning = false
                    change.consume()
                }
                panning -> {
                    camera.panX += change.position.x - last.x
                    camera.panY += change.position.y - last.y
                    last = change.position
                    change.consume()
                }
            }
        }
    }
}

/** The pointer's place while the Arrow tool hovers the plane (#13), for the connection points overlay. */
private fun Modifier.canvasArrowHover(state: CanvasState): Modifier = pointerInput(state) {
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent(PointerEventPass.Initial)
            val change = event.changes.firstOrNull() ?: continue
            val plane = io.hiki.core.canvas.PlanePoint(state.camera.planeX(change.position.x), state.camera.planeY(change.position.y))
            if (event.type == PointerEventType.Move || event.type == PointerEventType.Enter || event.type == PointerEventType.Exit) {
                state.hoveredItemId = if (event.type == PointerEventType.Exit) null else state.boxAt(plane.x, plane.y)?.id
            }
            state.arrowHover = when {
                state.tool != CanvasTool.Arrow || event.type == PointerEventType.Exit -> null
                else -> io.hiki.core.canvas.PlanePoint(state.camera.planeX(change.position.x), state.camera.planeY(change.position.y))
            }
        }
    }
}

/** Wheel and trackpad: scroll pans, Ctrl/⌘ + scroll (and pinch on a trackpad) zooms at the pointer (§6.2). */
private fun Modifier.canvasWheel(state: CanvasState): Modifier = pointerInput(state) {
    val camera = state.camera
    awaitPointerEventScope {
        while (true) {
            val event = awaitPointerEvent()
            if (event.type != PointerEventType.Scroll) continue
            val change = event.changes.firstOrNull() ?: continue
            val delta = change.scrollDelta
            val modifiers = event.keyboardModifiers
            val web = io.hiki.app.platform.isWebPlatform()
            if (modifiers.isPointerCtrlPressed || modifiers.isPointerMetaPressed) {
                camera.zoomAt(CanvasWheel.zoomFactor(CanvasWheel.notches(delta.y, web)), change.position.x, change.position.y)
            } else {
                // Over a fixed card with more content: the card scrolls (the plane doesn't), as in the sizing mockup.
                val over = state.itemAt(camera.planeX(change.position.x), camera.planeY(change.position.y))
                val cardDy = CanvasWheel.panPx(delta.y, web, density) / camera.scale
                if (!modifiers.isPointerShiftPressed && over != null && delta.y != 0f && state.scrollCard(over.id, cardDy.toDouble())) {
                    change.consume()
                    continue
                }
                // Shift turns a vertical wheel into horizontal panning (a trackpad already gives x).
                val sideways = modifiers.isPointerShiftPressed && delta.x == 0f
                camera.panX -= CanvasWheel.panPx(if (sideways) delta.y else delta.x, web, density)
                camera.panY -= if (sideways) 0f else CanvasWheel.panPx(delta.y, web, density)
            }
            change.consume()
        }
    }
}

/**
 * The plane's pointer (§6.2): select (click, Shift+click), move (drag; touch: long press + drag) with snapping and the
 * 8 dp grid (Alt off), marquee on empty plane (Alt: fully inside), pan (Hand tool, Space+drag, middle drag, one finger
 * on empty plane, two fingers), pinch zoom, double click / tap to edit, the creating tools' click.
 */
private fun Modifier.canvasPointer(
    state: CanvasState,
    spaceHeld: () -> Boolean,
    onFocus: () -> Unit,
    onCreate: (CanvasTool, Double, Double) -> Unit,
    onEdit: (CanvasItem, Double, Double) -> Unit,
    onStopEditing: () -> Unit,
    onAddMenu: (Double, Double, Offset, Boolean) -> Unit,
    onGuides: (List<SnapGuide>) -> Unit,
    editedContent: () -> PlaneRect?,
): Modifier = pointerInput(state) {
    val camera = state.camera
    var lastClickMillis = 0L
    var lastClickItem: BlockId? = null
    var lastClickWasEmpty = false
    var lastClickPosition = Offset.Zero
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = true, pass = PointerEventPass.Main)
        val touch = down.type == PointerType.Touch
        val event = currentEvent
        val planeX = camera.planeX(down.position.x)
        val planeY = camera.planeY(down.position.y)
        // The edited card's text handles its own pointer.
        editedContent()?.takeIf { it.contains(planeX, planeY) }?.let { return@awaitEachGesture }
        onFocus()
        val modifiers = event.keyboardModifiers
        val shift = modifiers.isPointerShiftPressed
        val middle = event.buttons.isTertiaryPressed
        val hit = state.itemAt(planeX, planeY)
        val now = down.uptimeMillis
        val inTime = now - lastClickMillis < viewConfiguration.doubleTapTimeoutMillis &&
            (down.position - lastClickPosition).getDistance() < viewConfiguration.touchSlop * 2
        val doubleClick = hit != null && hit.id == lastClickItem && inTime
        val emptyDoubleClick = hit == null && lastClickWasEmpty && inTime
        lastClickWasEmpty = hit == null
        lastClickMillis = now
        lastClickItem = hit?.id
        lastClickPosition = down.position

        if (state.tool == CanvasTool.Arrow && !middle && !spaceHeld()) {
            // C2 (§6.2): the Arrow tool draws from the item (or point) pressed to the item (or point) released on.
            down.consume()
            // The start takes the same target as the end (user 2026-12-05): the item under the pointer, else the
            // nearest connection point within the capture radius; only then a loose start.
            val startItemId = state.arrowTargetAt(planeX, planeY, null)
            val startItem = startItemId?.let(state::item)
            val from = state.dragEnd(startItemId, planeX, planeY)
            var lastX = planeX
            var lastY = planeY
            var over: BlockId? = null
            while (true) {
                val next = awaitPointerEvent()
                val change = next.changes.firstOrNull { it.id == down.id } ?: break
                change.consume()
                lastX = camera.planeX(change.position.x)
                lastY = camera.planeY(change.position.y)
                over = state.arrowTargetAt(lastX, lastY, startItem?.id)
                if (!change.pressed) break
                state.arrowDraft = CanvasArrowDraft(from, lastX, lastY, over)
            }
            state.arrowDraft = null
            val far = kotlin.math.hypot(lastX - planeX, lastY - planeY) * camera.scale > viewConfiguration.touchSlop * 2
            if (far || over != null) state.createArrow(from, state.dragEnd(over, lastX, lastY))
            return@awaitEachGesture
        }
        if (state.tool.creates && !middle && !spaceHeld()) {
            down.consume()
            // A click places the item; release first.
            while (true) {
                val next = awaitPointerEvent()
                if (next.changes.none { it.pressed }) break
            }
            onCreate(state.tool, planeX, planeY)
            return@awaitEachGesture
        }
        if (doubleClick && hit != null && !touch || doubleClick && touch && hit != null) {
            down.consume()
            onEdit(hit, planeX, planeY)
            return@awaitEachGesture
        }
        if (emptyDoubleClick && !state.readOnly && state.tool == CanvasTool.Select && !middle && !spaceHeld()) {
            // A double-click on empty plane (user 2026-12-05): the menu of what can be added, at the pointer.
            down.consume()
            lastClickWasEmpty = false
            onAddMenu(planeX, planeY, down.position, touch)
            return@awaitEachGesture
        }
        if (state.editingItemId != null && hit?.id != state.editingItemId) onStopEditing()

        val pan = middle || spaceHeld() || state.tool == CanvasTool.Hand || (touch && hit == null)
        var gesture: CanvasGesture? = null
        if (!pan && hit != null) {
            if (!touch) {
                if (shift) state.select(hit.id, extend = true) else if (hit.id !in state.selection) state.select(hit.id, extend = false)
            }
        }
        var longPressed = false
        if (touch && !pan) {
            // Touch: long press before a drag moves an item (or draws a marquee on empty plane).
            val released = withTimeoutOrNull(viewConfiguration.longPressTimeoutMillis) {
                while (true) {
                    val next = awaitPointerEvent()
                    val change = next.changes.firstOrNull { it.id == down.id } ?: return@withTimeoutOrNull true
                    if (!change.pressed) return@withTimeoutOrNull true
                    if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) return@withTimeoutOrNull false
                }
                @Suppress("UNREACHABLE_CODE")
                false
            }
            when (released) {
                true -> {
                    // A tap: select (or clear).
                    if (hit != null) state.select(hit.id, extend = false) else state.clearSelection()
                    return@awaitEachGesture
                }
                false -> {
                    // Moved before the long press: one finger pans.
                    gesture = CanvasGesture.Pan
                }
                null -> {
                    longPressed = true
                    if (hit != null && hit.id !in state.selection) state.select(hit.id, extend = false)
                }
            }
        }
        var moved = false
        var lastPosition = down.position
        while (true) {
            val next = awaitPointerEvent()
            val pressed = next.changes.filter { it.pressed }
            // Two fingers: pinch zoom and pan about their centroid.
            if (pressed.size >= 2) {
                val first = pressed[0]
                val second = pressed[1]
                val previousDistance = (first.previousPosition - second.previousPosition).getDistance()
                val distance = (first.position - second.position).getDistance()
                val centroid = (first.position + second.position) / 2f
                val previousCentroid = (first.previousPosition + second.previousPosition) / 2f
                if (previousDistance > 0f) camera.zoomAt(distance / previousDistance, centroid.x, centroid.y)
                camera.panX += centroid.x - previousCentroid.x
                camera.panY += centroid.y - previousCentroid.y
                next.changes.forEach { it.consume() }
                gesture = CanvasGesture.Pan
                moved = true
                lastPosition = centroid
                continue
            }
            val change = next.changes.firstOrNull { it.id == down.id } ?: break
            // A handle above the plane (resize, the item toolbar's drag handle) took the drag.
            if (change.isConsumed && gesture == null) return@awaitEachGesture
            if (!change.pressed) break
            val distance = (change.position - down.position).getDistance()
            if (gesture == null) {
                if (distance < viewConfiguration.touchSlop && !longPressed) continue
                gesture = when {
                    pan -> CanvasGesture.Pan
                    hit != null && !state.readOnly && (!touch || longPressed) -> CanvasGesture.Move(planeX, planeY, next.keyboardModifiers.isPointerAltPressed)
                    hit == null || touch -> CanvasGesture.Marquee(planeX, planeY, shift)
                    else -> null
                }
                if (gesture == null) continue
            }
            moved = true
            change.consume()
            val currentX = camera.planeX(change.position.x)
            val currentY = camera.planeY(change.position.y)
            when (val active = gesture) {
                CanvasGesture.Pan -> {
                    camera.panX += change.position.x - lastPosition.x
                    camera.panY += change.position.y - lastPosition.y
                }
                is CanvasGesture.Move -> {
                    val rawDx = currentX - active.startX
                    val rawDy = currentY - active.startY
                    val bounds = state.selection.mapNotNull { state.rects[it] }.reduceOrNull(PlaneRect::union)
                    val snap = if (bounds == null || next.keyboardModifiers.isPointerAltPressed) {
                        SnapResult(0.0, 0.0, emptyList())
                    } else {
                        val moving = PlaneRect(bounds.x + rawDx, bounds.y + rawDy, bounds.width, bounds.height)
                        val area = PlaneRect(moving.x - moving.width, moving.y - moving.height, moving.width * 3, moving.height * 3)
                        val others = state.index.query(area).filter { id ->
                            id !in state.selection && state.item(id)?.frameId?.let { it in state.selection } != true
                        }.mapNotNull { state.rects[it] }
                        CanvasSnapping.snap(moving, others, threshold = 6.0 / camera.scale)
                    }
                    state.movePreview = CanvasMovePreview(rawDx + snap.dx, rawDy + snap.dy, snap.guides)
                    state.dropFrameId = dropFrameFor(state)
                }
                is CanvasGesture.Marquee -> {
                    val left = minOf(active.startX, currentX)
                    val top = minOf(active.startY, currentY)
                    state.marquee = PlaneRect(left, top, abs(currentX - active.startX), abs(currentY - active.startY))
                }
            }
            lastPosition = change.position
        }
        when (val finished = gesture) {
            is CanvasGesture.Move -> {
                state.movePreview?.let { preview -> state.commitMove(preview.dx, preview.dy) }
                state.dropFrameId = null
                onGuides(emptyList())
            }
            is CanvasGesture.Marquee -> {
                state.marquee?.let { area -> state.selectInMarquee(area, fullyInside = currentEvent.keyboardModifiers.isPointerAltPressed, extend = finished.extend) }
                state.marquee = null
            }
            CanvasGesture.Pan, null -> if (!moved && !touch && hit == null && !pan) state.clearSelection()
        }
    }
}

