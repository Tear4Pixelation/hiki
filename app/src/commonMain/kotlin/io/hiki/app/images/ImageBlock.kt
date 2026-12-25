package io.hiki.app.images

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.PageEditorState
import io.hiki.app.editor.PageEditorState.ImageInsertTarget
import io.hiki.app.editor.drawFindHighlights
import io.hiki.app.editor.findHighlightColors
import io.hiki.app.editor.highlightsIn
import io.hiki.app.editor.isPrimaryModifierPressed
import io.hiki.app.editor.withCurrentMatch
import io.hiki.app.export.LocalFileSaver
import io.hiki.app.icons.DatabaseSymbols
import io.hiki.app.icons.EditorSymbols
import io.hiki.app.icons.FontSymbols
import io.hiki.app.icons.IdentitySymbols
import io.hiki.app.icons.ImageSymbols
import io.hiki.app.icons.ShareSymbols
import io.hiki.app.platform.onPreviewKeyEvent
import io.hiki.app.platform.primaryInputKind
import io.hiki.app.platform.writeClipboardText
import io.hiki.app.sidebar.InputKind
import io.hiki.app.ui.focusVisible
import io.hiki.app.ui.menu.ContextMenuGroups
import io.hiki.app.ui.menu.ContextMenuItem
import io.hiki.app.ui.menu.consumeSecondaryPresses
import io.hiki.app.ui.menu.contextMenuIcon
import io.hiki.app.ui.menu.isContextMenuKey
import io.hiki.app.ui.menu.shortcutLabel
import io.hiki.app.ui.snackbar.LocalHikiSnackbars
import io.hiki.core.export.PageExport
import io.hiki.core.files.FileId
import io.hiki.core.files.ImageFormat
import io.hiki.core.files.ImageInfo
import io.hiki.core.files.ImageRules
import io.hiki.core.files.ImageSniffer
import io.hiki.core.markdown.ImageMarkdown
import io.hiki.core.markdown.ImageTarget
import io.hiki.core.model.BlockId
import io.hiki.storage.SubmitResult
import io.hiki.storage.files.ImageLoad
import io.hiki.storage.files.UploadState
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.roundToInt
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** What an image block shows (docs/images.md): the picture, or one of the placeholder boxes. */
private sealed interface ImageContent {
    data object Loading : ImageContent

    /** [image] decoded; [approximate]: a thumbnail, so the original is only known to be wider than the column. */
    class Shown(val image: DecodedImage, val approximate: Boolean) : ImageContent

    /** Another device's upload is in flight (or stalled). */
    class Pending(val load: ImageLoad.Pending) : ImageContent

    data object Offline : ImageContent

    data object NotFound : ImageContent

    /** It loaded but can't be drawn here: an SVG on Android ([svg]), or a file that doesn't decode. */
    class CantShow(val svg: Boolean) : ImageContent

    /** An `http(s)` image, never loaded on its own ([loading] while the user's Load runs). */
    class External(val url: String, val loading: Boolean) : ImageContent

    /** Any other target (a relative path, `data:`): not shown. */
    class Other(val raw: String) : ImageContent
}

/**
 * An image block (docs/images.md; approved mockup Protiki/images/images.html): the picture at its stored height
 * (`{height=N}`; the width follows the aspect ratio and never exceeds the column, narrower images centred), its alt text
 * as the caption, the upload's status under it, a ring when selected and the database block's height handle on its
 * bottom edge. Atomic: selected as a whole, with its own keys and menu ([openMenu] opens the editor's menu with these
 * groups at a point in an anchor's coordinates). [dropOver]: files are dragged over the `/image` placeholder.
 */
@Composable
internal fun ImageBlock(
    editor: PageEditorState,
    blockId: BlockId,
    text: String,
    images: PageImages,
    insertion: ImageInsertion,
    platform: ImagePlatform,
    dropOver: Boolean,
    openMenu: (groups: () -> ContextMenuGroups, anchor: LayoutCoordinates, at: Offset) -> Unit,
    registerMenu: (() -> ContextMenuGroups) -> Unit,
    onHistoryKey: (KeyEvent) -> Boolean?,
) {
    val image = remember(text) { ImageMarkdown.parse(text) } ?: return
    val placeholder = editor.isImagePlaceholder(blockId)
    val selected = editor.selectedImageId == blockId
    val storedHeight = image.height
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val snackbars = LocalHikiSnackbars.current
    val clipboard = LocalClipboard.current
    val fileSaver = LocalFileSaver.current
    val uriHandler = LocalUriHandler.current
    val density = LocalDensity.current
    val figureFocus = remember { FocusRequester() }
    val handleFocus = remember { FocusRequester() }
    val altFocus = remember { FocusRequester() }
    val figureInteraction = remember { MutableInteractionSource() }
    val hoverSource = remember { MutableInteractionSource() }
    val hovered by hoverSource.collectIsHoveredAsState()
    val figureFocusVisible = focusVisible(figureInteraction)
    var figureFocused by remember { mutableStateOf(false) }
    var handleFocused by remember { mutableStateOf(false) }
    var frameCoordinates by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var editingAlt by remember(blockId) { mutableStateOf(false) }
    val altField = rememberTextFieldState()
    var touch by remember { mutableStateOf(primaryInputKind() == InputKind.Touch) }
    var drag by remember { mutableStateOf<ImageLayout.DragHeight?>(null) }
    val fileId = (image.target as? ImageTarget.File)?.id
    val uploads by images.files.uploads.collectAsState()
    val upload = fileId?.let { uploads[it] }
    var originalSize by remember(fileId) { mutableStateOf<Long?>(null) }
    // "Lena is uploading this image": the uploader's name from the workspace's people ("Someone" when unknown).
    val memberNames = LocalMemberNames.current
    var uploaderNames by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    val uploaderName: (String?) -> String = { userId -> userId?.let { uploaderNames[it] } ?: "Someone" }
    var content by remember(image.target) {
        mutableStateOf(
            when (val target = image.target) {
                is ImageTarget.File -> ImageContent.Loading
                is ImageTarget.External -> {
                    val loaded = images.loadedExternal(target.url)
                    val info = loaded?.let(ImageSniffer::sniff)
                    val cached = loaded?.let { images.cached("external:${target.url}") }
                    if (cached != null && info != null) ImageContent.Shown(cached, approximate = false) else ImageContent.External(target.url, loading = false)
                }
                is ImageTarget.Other -> ImageContent.Other(target.raw)
            },
        )
    }

    fun <T> withUndoSnackbar(message: String, deferred: Deferred<T>?) {
        if (deferred == null) return
        scope.launch {
            val result = deferred.await() as? SubmitResult.Committed ?: return@launch
            if (snackbars?.show(message, "Undo") == true) snackbars.runHistoryStep { editor.undoIfNewest(result.operation.operationId) }
        }
    }

    fun notify(message: String) {
        scope.launch { snackbars?.show(message, null, SnackbarDuration.Short) }
    }

    fun currentText(): String? = editor.blocks.firstOrNull { it.id == blockId }?.text

    // region Actions

    fun select() {
        editor.selectImage(blockId)
        runCatching { figureFocus.requestFocus() }
    }

    fun setHeight(height: Int?) {
        val current = currentText() ?: return
        val updated = ImageMarkdown.withHeight(current, height) ?: return
        editor.replaceImage(blockId, updated)
    }

    fun resetHeight(columnWidth: Float, naturalWidth: Int) {
        if (storedHeight == null) return
        setHeight(null)
        notify(if (naturalWidth > columnWidth) "Height reset: the image’s own height, fitted to the column" else "Height reset: the image’s own height")
    }

    fun startAltEdit() {
        editor.selectImage(blockId)
        altField.setTextAndPlaceCursorAtEnd(image.alt)
        editingAlt = true
    }

    /** [startAltEdit] with the caret at [offset]; only moves the caret if the caption is being edited already. */
    fun startAltEditAt(offset: Int) {
        if (!editingAlt) startAltEdit()
        altField.edit { selection = androidx.compose.ui.text.TextRange(offset.coerceIn(0, length)) }
    }

    fun finishAltEdit(save: Boolean, select: Boolean = true) {
        if (!editingAlt) return
        editingAlt = false
        if (save) {
            val alt = altField.text.toString().replace('\n', ' ').trim()
            val current = currentText()
            val before = current?.let(ImageMarkdown::parse)?.alt
            if (current != null && alt != before) {
                ImageMarkdown.withAlt(current, alt)?.let { editor.replaceImage(blockId, it) }
                notify(if (alt.isEmpty()) "Alt text removed" else "Alt text saved")
            }
        }
        if (select) editor.selectImage(blockId)
    }

    /** The caption lost the focus: the image is selected, unless another text of the page took it, which would lose it again. */
    fun leaveAltEdit() {
        if (!editingAlt) return
        finishAltEdit(save = true, select = false)
        scope.launch {
            androidx.compose.runtime.withFrameNanos { }
            val isInOtherText = editor.activeBlockId != null || editor.titleFocused || editor.editingCell != null || editor.editingCaption != null
            if (isInOtherText) editor.deselectImage(blockId) else editor.selectImage(blockId)
        }
    }

    fun delete(withSnackbar: Boolean, forward: Boolean = false) {
        val deferred = editor.removeImageBlock(blockId, forward)
        if (withSnackbar) withUndoSnackbar("Deleted image", deferred)
    }

    fun cancelUpload() {
        val id = fileId ?: return
        scope.launch { images.files.discard(id) }
        editor.removeImageBlock(blockId)
        notify("Upload cancelled")
    }

    fun removeFailed() {
        val id = fileId ?: return
        scope.launch { images.files.discard(id) }
        delete(withSnackbar = false)
    }

    suspend fun originalBytes(): Pair<ByteArray, ImageInfo>? = when (val target = image.target) {
        is ImageTarget.File -> (images.original(editor.pageId, target.id) as? ImageLoad.Ready)?.let { it.bytes to it.info }
        is ImageTarget.External -> images.loadedExternal(target.url)?.let { bytes -> ImageSniffer.sniff(bytes)?.let { bytes to it } }
        is ImageTarget.Other -> null
    }

    fun copyImage() {
        scope.launch {
            val original = originalBytes()
            val png = original?.let { (bytes, info) -> pngOf(bytes, info) }
            if (png != null && platform.copyPng(png)) {
                notify("Image copied")
            } else {
                currentText()?.let { runCatching { writeClipboardText(clipboard, it) } }
                notify("Copied the image as Markdown")
            }
        }
    }

    fun download() {
        val saver = fileSaver ?: return
        scope.launch {
            val (bytes, info) = originalBytes() ?: run {
                notify("The image isn’t on this device")
                return@launch
            }
            val name = PageExport.fileName(image.alt.ifBlank { "image" }.take(60), info.format.extension)
            if (saver.save(name, info.format.mimeType, bytes)) notify("Downloading “$name”")
        }
    }

    fun pickAndInsert(replaceBlock: Boolean) {
        scope.launch {
            val files = platform.pickImages(multiple = !replaceBlock || placeholder)
            if (files.isEmpty()) return@launch
            if (placeholder) {
                insertion.insert(files, ImageInsertTarget.Replace(blockId))
            } else {
                insertion.replace(blockId, files.first())
            }
        }
    }

    fun loadExternal(url: String) {
        content = ImageContent.External(url, loading = true)
        scope.launch {
            val loaded = images.loadExternal(url)
            val decoded = loaded?.let { (bytes, info) -> images.decode(bytes, info, density) }
            if (decoded == null) {
                content = ImageContent.External(url, loading = false)
                notify("Couldn’t load the image from ${hostOf(url)}")
            } else {
                images.remember("external:$url", decoded)
                content = ImageContent.Shown(decoded, approximate = false)
            }
            select()
        }
    }

    fun askAdmin() {
        scope.launch {
            runCatching { writeClipboardText(clipboard, "This Hiki workspace is full; could you raise its storage limit?") }
            snackbars?.show("Message for an admin copied. No admin has been notified — send it to one yourself", null)
        }
    }

    fun item(text: String, icon: ImageVector, enabled: Boolean = true, danger: Boolean = false, trailing: String? = null, onClick: () -> Unit) =
        ContextMenuItem(text, enabled, onClick, contextMenuIcon(icon), trailing, danger = danger)

    fun menuGroups(): ContextMenuGroups {
        val deleteGroup = listOf(item("Delete", EditorSymbols.Delete, danger = true, trailing = "Del") { delete(withSnackbar = true) })
        val altLabel = if (image.alt.isEmpty()) "Add alt text" else "Edit alt text"
        if (placeholder) return listOf(listOf(item("Upload…", IdentitySymbols.Upload) { pickAndInsert(replaceBlock = true) }), deleteGroup)
        return when (val shown = content) {
            ImageContent.NotFound, is ImageContent.Other -> listOf(
                listOf(item("Replace…", FontSymbols.SwapHoriz) { pickAndInsert(replaceBlock = true) }, item(altLabel, ImageSymbols.TextFields, onClick = ::startAltEdit)),
                deleteGroup,
            )
            is ImageContent.Pending -> listOf(deleteGroup)
            is ImageContent.External -> listOf(
                listOf(
                    item("Load image", ImageSymbols.Image, enabled = !shown.loading) { loadExternal(shown.url) },
                    item("Open link", ShareSymbols.OpenInNew) { runCatching { uriHandler.openUri(shown.url) } },
                    item("Copy link", ShareSymbols.Link) { scope.launch { runCatching { writeClipboardText(clipboard, shown.url) }; notify("Link copied") } },
                ),
                deleteGroup,
            )
            else -> listOf(
                when (upload) {
                    UploadState.Uploading, UploadState.Waiting -> listOf(item("Cancel upload", ShareSymbols.Close, onClick = ::cancelUpload))
                    UploadState.Failed -> listOf(item("Retry upload", ImageSymbols.Refresh) { scope.launch { images.files.retryUploads() } })
                    else -> emptyList()
                },
                listOf(
                    item(altLabel, ImageSymbols.TextFields, onClick = ::startAltEdit),
                    item("Replace…", FontSymbols.SwapHoriz) { pickAndInsert(replaceBlock = true) },
                    item("Reset height", DatabaseSymbols.Height, enabled = storedHeight != null) { setHeight(null) },
                ),
                listOf(
                    item("Copy image", EditorSymbols.ContentCopy, trailing = shortcutLabel("C"), onClick = ::copyImage),
                    item("Download", ShareSymbols.Download, enabled = fileSaver != null, onClick = ::download),
                ),
                deleteGroup,
            ).filter { it.isNotEmpty() }
        }
    }

    // The block handle's menu is this one too.
    androidx.compose.runtime.SideEffect { registerMenu(::menuGroups) }

    fun openMenuAt(at: Offset?) {
        val anchor = frameCoordinates?.takeIf { it.isAttached } ?: return
        select()
        openMenu(::menuGroups, anchor, at ?: Offset(anchor.size.width.toFloat(), 0f))
    }

    // endregion

    // Loading the picture: the variant for the column's width (device pixels), decoded off the UI thread.
    BoxWithConstraints(
        Modifier
            .fillMaxWidth()
            .padding(vertical = BlockSpacing)
            .hoverable(hoverSource)
            .testTag("$IMAGE_BLOCK_TAG-${blockId.value}"),
    ) {
        val columnWidth = maxWidth.value
        val columnPx = ceil(maxWidth.value * density.density / COLUMN_BUCKET_PX).toInt() * COLUMN_BUCKET_PX
        if (fileId != null) {
            LaunchedEffect(fileId, columnPx) {
                val load = images.files.load(editor.pageId, fileId, columnPx)
                content = when (load) {
                    is ImageLoad.Ready -> {
                        val key = "${fileId.value}:${load.variantWidth ?: "original"}"
                        val decoded = images.cached(key) ?: images.decode(load.bytes, load.info, density)?.also { images.remember(key, it) }
                        if (decoded == null) {
                            ImageContent.CantShow(svg = load.info.format == ImageFormat.Svg)
                        } else {
                            if (load.variantWidth == null && decoded is DecodedImage.Bitmap) images.noteDimensions(fileId, load.info.width, load.info.height)
                            images.noteShown(fileId, columnPx, key, approximate = load.variantWidth != null)
                            ImageContent.Shown(decoded, approximate = load.variantWidth != null)
                        }.also { if (decoded != null) launch { images.keepVariantIfUseful(fileId, load, columnPx) } }
                    }
                    is ImageLoad.Pending -> ImageContent.Pending(load)
                    ImageLoad.Offline -> ImageContent.Offline
                    ImageLoad.NotFound -> ImageContent.NotFound
                }
            }
            // A pending upload by another device: asked again now and then (the server's nudge retries it too).
            if (content is ImageContent.Pending) {
                LaunchedEffect(fileId, uploads) {
                    delay(PENDING_RETRY_MILLIS)
                    (images.files.load(editor.pageId, fileId, columnPx) as? ImageLoad.Ready)?.let { ready ->
                        images.decode(ready.bytes, ready.info, density)?.let { content = ImageContent.Shown(it, approximate = ready.variantWidth != null) }
                    }
                }
            }
            val pendingUploader = (content as? ImageContent.Pending)?.load?.uploaderUserId
            if (pendingUploader != null && pendingUploader !in uploaderNames) {
                LaunchedEffect(pendingUploader, memberNames) {
                    memberNames.nameOf(pendingUploader)?.let { name -> uploaderNames = uploaderNames + (pendingUploader to name) }
                }
            }
            if (upload != null && originalSize == null) {
                LaunchedEffect(fileId) { originalSize = (images.original(editor.pageId, fileId) as? ImageLoad.Ready)?.bytes?.size?.toLong() }
            }
        }
        // The keyboard selected this image (arrows, a new insert): take focus.
        val focusRequest = editor.imageFocusRequest
        LaunchedEffect(focusRequest) {
            if (focusRequest?.blockId != blockId) return@LaunchedEffect
            editor.takeImageFocusRequest(blockId)
            runCatching { if (focusRequest.handle) handleFocus.requestFocus() else figureFocus.requestFocus() }
        }
        LaunchedEffect(editingAlt) { if (editingAlt) runCatching { altFocus.requestFocus() } }
        val captionRequest = editor.captionEditRequest
        LaunchedEffect(captionRequest) {
            if (captionRequest?.blockId != blockId) return@LaunchedEffect
            editor.captionEditRequest = null
            startAltEditAt(captionRequest.offset)
        }
        DisposableEffect(editor, blockId, editingAlt) {
            val caption = io.hiki.app.editor.CaptionText(blockId, altField, focus = { runCatching { altFocus.requestFocus() } })
            if (editingAlt) editor.editingCaption = caption
            onDispose { if (editor.editingCaption === caption) editor.editingCaption = null }
        }
        val captionKey = remember(blockId) { io.hiki.core.find.FindUnitKey.ImageCaption(blockId) }
        val placedCaption = io.hiki.app.editor.spelling.rememberPlacedText(editor, captionKey)
        val captionMarks = io.hiki.app.editor.spelling.rememberSpellMarks(editor, captionKey)

        // Back in the list (scrolled up to it): the picture it showed, at once. The load above runs again and brings the
        // same picture; without this the first frame had the 80 dp loading box and the page jumped when it grew.
        val showing = if (content == ImageContent.Loading && fileId != null) {
            images.lastShown(fileId, columnPx)?.let { (picture, approximate) -> ImageContent.Shown(picture, approximate) } ?: content
        } else {
            content
        }
        val shown = showing as? ImageContent.Shown
        // The original's own size from the server (or this device's cache), asked for when the page opened: the box
        // before the picture loads is already the picture's size in this column.
        val known = fileId?.let(images::dimensionsOf)?.let { it.width to it.height }
        val natural = when {
            shown == null -> (showing as? ImageContent.Pending)?.load?.takeIf { it.width > 0 && it.height > 0 }?.let { it.width to it.height }
                ?: known ?: (0 to 0)
            shown.approximate && known != null -> known
            shown.approximate -> {
                // A thumbnail: the original is wider than the column (that is why a thumbnail came); its ratio is right.
                val width = maxOf(shown.image.width, (columnWidth * 2).roundToInt())
                width to (width.toLong() * shown.image.height / shown.image.width.coerceAtLeast(1)).toInt()
            }
            else -> shown.image.width to shown.image.height
        }
        val (naturalWidth, naturalHeight) = natural
        val size = drag?.let { dragging ->
            val ratio = ImageLayout.ratioOf(naturalWidth, naturalHeight)
            DisplaySize(minOf(dragging.height * ratio, columnWidth), minOf(dragging.height * ratio, columnWidth) / ratio)
        } ?: ImageLayout.displaySize(storedHeight, naturalWidth, naturalHeight, columnWidth)
        val captionWidth = minOf(maxOf(size.width, CaptionMinWidth), columnWidth)
        val box = shown == null
        val ringShown = selected || figureFocusVisible

        Column(
            Modifier
                .fillMaxWidth()
                .focusRequester(figureFocus)
                .onFocusChanged { state ->
                    figureFocused = state.isFocused
                    if (state.isFocused) editor.onImageFocused(blockId)
                    if (!state.hasFocus) {
                        scope.launch {
                            delay(FOCUS_LOSS_GRACE_MILLIS)
                            if (!figureFocused && !handleFocused && !editingAlt) editor.deselectImage(blockId)
                        }
                    }
                }
                .focusable(interactionSource = figureInteraction)
                .semantics {
                    role = Role.Image
                    contentDescription = when {
                        placeholder -> "Empty image block"
                        image.alt.isNotEmpty() -> "Image: ${image.alt}"
                        else -> "Image without alt text"
                    }
                }
                .onKeyEvent { event -> figureFocused && handleFigureKey(event, editor, blockId, placeholder, onHistoryKey, ::openMenuAt, ::copyImage, ::delete) },
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // The picture or its box.
            Box(
                Modifier
                    .then(if (box) Modifier.fillMaxWidth() else Modifier.size(size.width.dp, size.height.dp))
                    .onGloballyPositioned { frameCoordinates = it }
                    .drawWithContent {
                        drawContent()
                        if (ringShown && !box) {
                            val stroke = RingWidth.toPx()
                            val outset = RingOffset.toPx() + stroke / 2
                            drawRoundRect(
                                colors.primary,
                                topLeft = Offset(-outset, -outset),
                                size = Size(this.size.width + outset * 2, this.size.height + outset * 2),
                                cornerRadius = CornerRadius(ImageCorner.toPx() + outset),
                                style = Stroke(stroke),
                            )
                        }
                    }
                    .pointerInput(blockId) {
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                            touch = down.type == PointerType.Touch
                        }
                    }
                    .pointerInput(blockId) { consumeSecondaryPresses { position -> openMenuAt(position) } }
                    .pointerInput(blockId) {
                        // A click selects; a touch long press opens the menu. A double-click does nothing (kept for a viewer).
                        detectTapGestures(
                            onTap = {
                                if (editingAlt) finishAltEdit(save = true)
                                select()
                            },
                            onLongPress = { position -> openMenuAt(position) },
                        )
                    },
            ) {
                when (val current = showing) {
                    is ImageContent.Shown -> {
                        val shape = RoundedCornerShape(ImageCorner)
                        when (val decoded = current.image) {
                            is DecodedImage.Bitmap -> Image(
                                decoded.bitmap,
                                contentDescription = image.alt.ifEmpty { null },
                                contentScale = ContentScale.FillBounds,
                                modifier = Modifier.fillMaxSize().clip(shape).background(colors.surfaceContainer),
                            )
                            is DecodedImage.Drawing -> Image(
                                decoded.painter,
                                contentDescription = image.alt.ifEmpty { null },
                                contentScale = ContentScale.FillBounds,
                                modifier = Modifier.fillMaxSize().clip(shape),
                            )
                        }
                        ImageToolbar(visible = (hovered && !touch) || selected, modifier = Modifier.align(Alignment.TopEnd)) { openMenuAt(null) }
                        val dragging = drag
                        if (dragging != null) {
                            Text(
                                ImageLayout.dragLabel(dragging),
                                style = MaterialTheme.typography.labelMedium,
                                color = colors.inverseOnSurface,
                                maxLines = 1,
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .padding(bottom = 8.dp)
                                    .background(colors.inverseSurface, RoundedCornerShape(12.dp))
                                    .padding(horizontal = 10.dp, vertical = 4.dp),
                            )
                        }
                        HeightHandle(
                            visible = (hovered && !touch) || selected || drag != null,
                            touch = touch,
                            enabled = !touch || selected,
                            focusRequester = handleFocus,
                            onFocused = { focused ->
                                handleFocused = focused
                                if (focused) editor.onImageFocused(blockId)
                            },
                            currentHeight = { size.height },
                            onDrag = { startHeight, travel ->
                                editor.selectImage(blockId)
                                drag = ImageLayout.dragHeight(startHeight, travel, naturalWidth, naturalHeight, columnWidth)
                            },
                            onDragEnd = {
                                val released = drag
                                drag = null
                                if (released != null) {
                                    val stored = ImageLayout.storedAfterDrag(released, naturalWidth, naturalHeight, columnWidth)
                                    if (stored != storedHeight) setHeight(stored)
                                }
                            },
                            onReset = { resetHeight(columnWidth, naturalWidth) },
                            onStep = { down ->
                                ImageLayout.steppedHeight(storedHeight, naturalWidth, naturalHeight, columnWidth, down)?.let { next ->
                                    setHeight(next)
                                    editor.selectImage(blockId, handle = true)
                                }
                            },
                            onEscape = { select() },
                            ariaHeight = size.height.roundToInt(),
                            modifier = Modifier.align(Alignment.BottomCenter),
                        )
                    }
                    else -> ImageBox(
                        content = current,
                        placeholder = placeholder,
                        selected = ringShown,
                        hovered = hovered,
                        touch = touch,
                        dropOver = dropOver,
                        minHeight = boxMinHeight(current, storedHeight, naturalHeight, size),
                        uploaderName = uploaderName,
                        onUpload = { pickAndInsert(replaceBlock = true) },
                        onReplace = { pickAndInsert(replaceBlock = true) },
                        onRemove = { delete(withSnackbar = true) },
                        onLoad = { url -> loadExternal(url) },
                        onOpenLink = { url -> runCatching { uriHandler.openUri(url) } },
                        onDownload = ::download,
                        onMenu = { openMenuAt(null) },
                    )
                }
            }
            // The caption: the alt text (Body Medium, onSurfaceVariant), edited in place on a selected image.
            if (!placeholder && showing !is ImageContent.Pending) {
                when {
                    editingAlt -> AltTextField(
                        field = altField,
                        focusRequester = altFocus,
                        placed = placedCaption,
                        marks = captionMarks,
                        width = captionWidth.dp,
                        onSave = { finishAltEdit(save = true) },
                        onLeave = ::leaveAltEdit,
                        onCancel = { finishAltEdit(save = false) },
                    )
                    image.alt.isNotEmpty() -> Row(
                        Modifier.width(captionWidth.dp).heightIn(min = 32.dp).padding(top = 8.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // The find bar's matches in the caption (docs/ui-find-replace.md §4): offsets are the alt text's.
                        val findColors = findHighlightColors()
                        val findRanges = editor.findBar.highlightsIn(captionKey).map { it.raw to it.current }
                        var captionLayout by remember { mutableStateOf<androidx.compose.ui.text.TextLayoutResult?>(null) }
                        Text(
                            if (findRanges.isEmpty()) androidx.compose.ui.text.AnnotatedString(image.alt) else androidx.compose.ui.text.AnnotatedString(image.alt).withCurrentMatch(findRanges, findColors),
                            onTextLayout = {
                                captionLayout = it
                                placedCaption.layout = it
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                            modifier = Modifier
                                .weight(1f, fill = false)
                                .padding(vertical = 6.dp)
                                .then(if (selected) Modifier.clickable(onClickLabel = "Edit alt text", onClick = ::startAltEdit) else Modifier)
                                .onPlaced { placedCaption.coordinates = it }
                                .drawBehind {
                                    val layout = captionLayout ?: return@drawBehind
                                    if (findRanges.isNotEmpty()) drawFindHighlights(layout, findRanges, findColors)
                                    captionMarks?.draw(this, layout, emptyList()) { it }
                                }
                                .testTag(IMAGE_CAPTION_TAG),
                        )
                        if (selected) {
                            IconButton(onClick = ::startAltEdit, modifier = Modifier.size(32.dp).testTag(IMAGE_EDIT_ALT_TAG)) {
                                Icon(ShareSymbols.Edit, contentDescription = "Edit alt text", modifier = Modifier.size(18.dp), tint = colors.onSurfaceVariant)
                            }
                        }
                    }
                    selected -> Row(Modifier.width(captionWidth.dp).heightIn(min = 32.dp).padding(top = 8.dp), horizontalArrangement = Arrangement.Center) {
                        TextButton(
                            onClick = ::startAltEdit,
                            contentPadding = ButtonDefaults.TextButtonWithIconContentPadding,
                            modifier = Modifier.height(32.dp).testTag(IMAGE_ADD_ALT_TAG),
                        ) {
                            Icon(ShareSymbols.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Add alt text")
                        }
                    }
                }
            }
            // The upload's state under the picture (only this device's uploads are listed).
            if (shown != null) {
                UploadStatus(
                    upload = upload,
                    sizeText = originalSize?.let(ImageInsertion::sizeText),
                    externalHost = (image.target as? ImageTarget.External)?.url?.let(::hostOf),
                    width = captionWidth.dp,
                    onCancel = ::cancelUpload,
                    onRetry = { scope.launch { images.files.retryUploads() } },
                    onRemove = ::removeFailed,
                    onAskAdmin = ::askAdmin,
                )
            }
        }
    }
}

/**
 * A box keeps the stored height of a loading, missing or still uploading image (so the page doesn't jump when it
 * arrives: a block loading above the viewport would push the page down as it grew).
 */
private fun boxMinHeight(content: ImageContent, storedHeight: Int?, naturalHeight: Int, size: DisplaySize): Dp? = when {
    content !is ImageContent.Pending && content != ImageContent.NotFound && content != ImageContent.Loading -> null
    storedHeight != null -> size.height.dp
    (content is ImageContent.Pending || content == ImageContent.Loading) && naturalHeight > 0 -> size.height.dp
    else -> null
}

/** The figure's keys (approved mockup "Keys"); true when handled. */
private fun handleFigureKey(
    event: KeyEvent,
    editor: PageEditorState,
    blockId: BlockId,
    placeholder: Boolean,
    onHistoryKey: (KeyEvent) -> Boolean?,
    openMenuAt: (Offset?) -> Unit,
    copyImage: () -> Unit,
    delete: (Boolean, Boolean) -> Unit,
): Boolean {
    if (event.isContextMenuKey()) {
        if (event.type == KeyEventType.KeyDown) openMenuAt(null)
        return true
    }
    if (event.type != KeyEventType.KeyDown) return false
    onHistoryKey(event)?.let { return it }
    val primary = event.isPrimaryModifierPressed
    when (event.key) {
        Key.DirectionUp, Key.DirectionLeft -> editor.leaveImage(blockId, up = true)
        Key.DirectionDown, Key.DirectionRight -> editor.leaveImage(blockId, up = false)
        Key.Enter, Key.NumPadEnter -> if (placeholder) return false else editor.insertParagraphAfterImage(blockId)
        Key.Backspace -> delete(false, false)
        Key.Delete -> delete(false, true)
        Key.Escape -> if (placeholder) editor.discardImagePlaceholder(blockId) else editor.deselectImage(blockId)
        Key.C -> if (primary && !placeholder) copyImage() else return typed(event, editor, blockId, placeholder)
        Key.X -> if (primary && !placeholder) {
            copyImage()
            delete(false, false)
        } else {
            return typed(event, editor, blockId, placeholder)
        }
        else -> return typed(event, editor, blockId, placeholder)
    }
    return true
}

/** Typing on a selected image starts a new paragraph after it with that character. */
private fun typed(event: KeyEvent, editor: PageEditorState, blockId: BlockId, placeholder: Boolean): Boolean {
    if (placeholder || event.isCtrlPressed || event.isMetaPressed || event.isAltPressed) return false
    val codePoint = event.utf16CodePoint
    if (codePoint < 0x20 || codePoint == 0x7F) return false
    val typed = if (codePoint > 0xFFFF) {
        val shifted = codePoint - 0x10000
        charArrayOf((0xD800 + (shifted shr 10)).toChar(), (0xDC00 + (shifted and 0x3FF)).toChar()).concatToString()
    } else {
        codePoint.toChar().toString()
    }
    editor.insertParagraphAfterImage(blockId, typed)
    return true
}

/** The small toolbar on the picture: the menu button on a neutral pill (it sits on a photo). */
@Composable
private fun ImageToolbar(visible: Boolean, modifier: Modifier, onMenu: () -> Unit) {
    val alpha by animateFloatAsState(if (visible) 1f else 0f, MaterialTheme.motionScheme.fastEffectsSpec())
    if (alpha == 0f) return
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.92f),
        shadowElevation = 3.dp,
        modifier = modifier.padding(8.dp).graphicsLayer { this.alpha = alpha },
    ) {
        IconButton(onClick = onMenu, modifier = Modifier.padding(4.dp).size(32.dp).testTag(IMAGE_MENU_BUTTON_TAG)) {
            Icon(EditorSymbols.MoreVert, contentDescription = "Image options", tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/**
 * The height handle: exactly the database block's (ui-databases.md "Height"), centred on the picture's bottom edge and
 * overlapping it by 10 dp; 72 × 20 dp hit area, a 32 × 4 dp pill (40 dp and 80 % while hovered or dragged). Touch: a
 * 96 × 48 dp hit area and a 6 dp pill, only on a selected image. Double-click or Enter resets; ↑/↓ change by 40.
 */
@Composable
private fun HeightHandle(
    visible: Boolean,
    touch: Boolean,
    enabled: Boolean,
    focusRequester: FocusRequester,
    onFocused: (Boolean) -> Unit,
    currentHeight: () -> Float,
    onDrag: (startHeight: Float, travel: Float) -> Unit,
    onDragEnd: () -> Unit,
    onReset: () -> Unit,
    onStep: (down: Boolean) -> Unit,
    onEscape: () -> Unit,
    ariaHeight: Int,
    modifier: Modifier,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val focused by interactionSource.collectIsFocusedAsState()
    var dragging by remember { mutableStateOf(false) }
    val active = hovered || dragging
    val pillWidth by animateDpAsState(if (active) 40.dp else 32.dp, MaterialTheme.motionScheme.fastSpatialSpec())
    val pillAlpha by animateFloatAsState(if (active) 0.8f else 0.4f, MaterialTheme.motionScheme.fastEffectsSpec())
    val shown = (visible && enabled) || focused || dragging
    val alpha by animateFloatAsState(if (shown) 1f else 0f, MaterialTheme.motionScheme.fastEffectsSpec())
    val viewConfiguration = LocalViewConfiguration.current
    val density = LocalDensity.current
    // The last press's time, for a double-click (null: none yet; a clock may start near 0).
    var lastTap by remember { mutableStateOf<Long?>(null) }
    val hitWidth: Dp = if (touch) 96.dp else 72.dp
    val hitHeight: Dp = if (touch) 48.dp else 20.dp
    val focusRing = focused && focusVisible(interactionSource)
    // The pointer input below lives across recompositions: it calls the latest callbacks.
    val latestHeight by androidx.compose.runtime.rememberUpdatedState(currentHeight)
    val latestDrag by androidx.compose.runtime.rememberUpdatedState(onDrag)
    val latestDragEnd by androidx.compose.runtime.rememberUpdatedState(onDragEnd)
    val latestReset by androidx.compose.runtime.rememberUpdatedState(onReset)
    Box(
        modifier
            .offset(y = hitHeight / 2)
            .size(hitWidth, hitHeight)
            .testTag(IMAGE_HEIGHT_HANDLE_TAG)
            .semantics { role = Role.Button; contentDescription = "Image height, $ariaHeight" }
            .focusRequester(focusRequester)
            .onFocusChanged { onFocused(it.isFocused) }
            .hoverable(interactionSource)
            .focusable(interactionSource = interactionSource)
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (event.key) {
                    Key.Enter, Key.NumPadEnter -> { onReset(); true }
                    Key.DirectionUp -> { onStep(false); true }
                    Key.DirectionDown -> { onStep(true); true }
                    Key.Escape -> { onEscape(); true }
                    else -> false
                }
            }
            .then(
                if (!enabled) {
                    Modifier
                } else {
                    Modifier.pointerInput(Unit) {
                        awaitEachGesture {
                            val down = awaitFirstDown(pass = PointerEventPass.Initial)
                            down.consume()
                            val now = down.uptimeMillis
                            val previous = lastTap
                            if (previous != null && now - previous < viewConfiguration.doubleTapTimeoutMillis) {
                                lastTap = null
                                latestReset()
                                return@awaitEachGesture
                            }
                            lastTap = now
                            val threshold = 3.dp.toPx()
                            val startHeight = latestHeight()
                            var moved = false
                            // The pointer's travel since the press, summed from each change's own delta (the handle moves
                            // with the height it sets; see the database block's handle).
                            var travel = 0f
                            try {
                                while (true) {
                                    val event = awaitPointerEvent()
                                    val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                    if (!change.pressed) break
                                    travel += change.position.y - change.previousPosition.y
                                    if (!moved && abs(travel) > threshold) {
                                        moved = true
                                        dragging = true
                                    }
                                    if (moved) {
                                        change.consume()
                                        latestDrag(startHeight, travel / density.density)
                                    }
                                }
                            } finally {
                                dragging = false
                                if (moved) latestDragEnd()
                            }
                        }
                    }
                },
            )
            .graphicsLayer { this.alpha = alpha },
        contentAlignment = Alignment.Center,
    ) {
        val pillHeight = if (touch) 6.dp else 4.dp
        val pillColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = if (focusRing) 1f else pillAlpha)
        val ringColor = MaterialTheme.colorScheme.primary
        Box(
            Modifier
                .size(pillWidth, pillHeight)
                .drawBehind {
                    drawRoundRect(pillColor, cornerRadius = CornerRadius(size.height / 2))
                    if (focusRing) {
                        val ring = 2.dp.toPx()
                        drawRoundRect(
                            ringColor,
                            topLeft = Offset(-ring, -ring),
                            size = Size(size.width + ring * 2, size.height + ring * 2),
                            cornerRadius = CornerRadius(size.height / 2 + ring),
                            style = Stroke(ring),
                        )
                    }
                },
        )
    }
}

/** The boxes in the picture's place: placeholder, not found, someone else uploading, offline, external, can't show. */
@Composable
private fun ImageBox(
    content: ImageContent,
    placeholder: Boolean,
    selected: Boolean,
    hovered: Boolean,
    touch: Boolean,
    dropOver: Boolean,
    minHeight: Dp?,
    uploaderName: (String?) -> String,
    onUpload: () -> Unit,
    onReplace: () -> Unit,
    onRemove: () -> Unit,
    onLoad: (String) -> Unit,
    onOpenLink: (String) -> Unit,
    onDownload: () -> Unit,
    onMenu: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(ImageCorner)
    var icon: ImageVector = ImageSymbols.BrokenImage
    var title = ""
    var subtitle = ""
    var url: String? = null
    var indeterminate = false
    var boxMinHeight = 80.dp
    var actions: @Composable () -> Unit = {}
    when {
        placeholder -> {
            icon = ImageSymbols.AddPhotoAlternate
            title = "Add an image"
            subtitle = if (touch) "Paste one here, or pick one from this device." else "Paste or drop one here, or upload one from this device."
            actions = {
                FilledTonalButton(onClick = onUpload, contentPadding = ButtonDefaults.ButtonWithIconContentPadding, modifier = Modifier.testTag(IMAGE_UPLOAD_BUTTON_TAG)) {
                    Icon(IdentitySymbols.Upload, contentDescription = null, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Upload")
                }
            }
        }
        content is ImageContent.Pending && content.load.stalled -> {
            icon = ShareSymbols.Warning
            title = "Upload didn’t finish"
            subtitle = "${uploaderName(content.load.uploaderUserId)} started uploading this image, but it never arrived."
            actions = { TextButton(onClick = onRemove) { Text("Remove") } }
        }
        content is ImageContent.Pending -> {
            icon = ImageSymbols.CloudUpload
            title = "${uploaderName(content.load.uploaderUserId)} is uploading this image"
            subtitle = "It appears here when the upload finishes."
            indeterminate = true
        }
        content == ImageContent.Offline -> {
            icon = ShareSymbols.CloudOff
            title = "Not available offline"
            subtitle = "It shows when you’re back online."
        }
        content is ImageContent.External -> {
            val host = hostOf(content.url)
            icon = ShareSymbols.Public
            title = "Image from $host"
            subtitle = "Not loaded: loading it tells $host that this page was opened."
            url = content.url
            actions = {
                TextButton(onClick = { onLoad(content.url) }, enabled = !content.loading, modifier = Modifier.testTag(IMAGE_LOAD_BUTTON_TAG)) {
                    Text(if (content.loading) "Loading…" else "Load")
                }
            }
        }
        content is ImageContent.CantShow && content.svg -> {
            icon = ImageSymbols.Image
            title = "SVG drawing"
            subtitle = "SVG drawings can’t be shown on this device yet."
            actions = { TextButton(onClick = onDownload) { Text("Open") } }
        }
        content is ImageContent.CantShow -> {
            title = "Can’t show this image"
            subtitle = "Its file doesn’t decode on this device."
            actions = { TextButton(onClick = onReplace) { Text("Replace") } }
        }
        content is ImageContent.Other -> {
            title = "Image not found"
            subtitle = "Hiki can’t show “${content.raw.take(80)}”."
            boxMinHeight = 140.dp
            actions = { TextButton(onClick = onReplace) { Text("Replace") } }
        }
        content == ImageContent.Loading -> {
            icon = ImageSymbols.Image
            title = "Loading…"
        }
        else -> {
            title = "Image not found"
            subtitle = "It was deleted, or its upload never finished."
            boxMinHeight = 140.dp
            actions = { TextButton(onClick = onReplace) { Text("Replace") } }
        }
    }
    val background = if (dropOver && placeholder) colors.primary.copy(alpha = 0.12f).compositeOverSurface(colors.surfaceContainer) else colors.surfaceContainer
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = maxOf(boxMinHeight, minHeight ?: 0.dp))
            .clip(shape)
            .background(background)
            .drawWithContent {
                drawContent()
                val ringWidth = 2.dp.toPx()
                if (dropOver && placeholder) {
                    drawRoundRect(colors.primary, topLeft = Offset(ringWidth / 2, ringWidth / 2), size = Size(size.width - ringWidth, size.height - ringWidth), cornerRadius = CornerRadius(ImageCorner.toPx()), style = Stroke(ringWidth))
                } else if (selected) {
                    drawRoundRect(colors.primary, topLeft = Offset(ringWidth / 2, ringWidth / 2), size = Size(size.width - ringWidth, size.height - ringWidth), cornerRadius = CornerRadius(ImageCorner.toPx()), style = Stroke(ringWidth))
                }
            }
            .padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 12.dp)
            .testTag(if (placeholder) IMAGE_PLACEHOLDER_TAG else IMAGE_BOX_TAG),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Icon(icon, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(24.dp))
        Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = colors.onSurface)
            if (subtitle.isNotEmpty()) Text(subtitle, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, modifier = Modifier.padding(top = 2.dp))
            url?.let { link ->
                Text(
                    link,
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = 4.dp).clickable { onOpenLink(link) },
                )
            }
            if (indeterminate) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 12.dp))
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            actions()
            val menuAlpha = if (selected || hovered || touch) 1f else 0f
            IconButton(onClick = onMenu, modifier = Modifier.size(32.dp).graphicsLayer { alpha = menuAlpha }.testTag(IMAGE_MENU_BUTTON_TAG)) {
                Icon(EditorSymbols.MoreVert, contentDescription = "Image options", tint = colors.onSurfaceVariant)
            }
        }
    }
}

private fun androidx.compose.ui.graphics.Color.compositeOverSurface(surface: androidx.compose.ui.graphics.Color): androidx.compose.ui.graphics.Color =
    compositeOver(surface)

/** The in-place alt text field: the caption's own text in a filled field (surfaceContainerHighest, 2 dp primary indicator). */
@Composable
private fun AltTextField(
    field: androidx.compose.foundation.text.input.TextFieldState,
    focusRequester: FocusRequester,
    placed: io.hiki.app.editor.spelling.PlacedText,
    marks: io.hiki.app.editor.spelling.SpellMarks?,
    width: Dp,
    onSave: () -> Unit,
    onLeave: () -> Unit,
    onCancel: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var hadFocus by remember { mutableStateOf(false) }
    val scroll = rememberScrollState()
    var layoutOf by remember { mutableStateOf<(() -> androidx.compose.ui.text.TextLayoutResult?)?>(null) }
    Row(
        Modifier
            .padding(top = 8.dp)
            .width(maxOf(width, CaptionMinWidth.dp))
            .background(colors.surfaceContainerHighest, RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp))
            .drawBehind {
                val indicator = 2.dp.toPx()
                drawRect(colors.primary, topLeft = Offset(0f, size.height - indicator), size = Size(size.width, indicator))
            }
            .padding(start = 16.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicTextField(
            state = field,
            lineLimits = TextFieldLineLimits.SingleLine,
            scrollState = scroll,
            onTextLayout = { getResult ->
                layoutOf = getResult
                placed.layout = getResult()
            },
            textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface, textAlign = TextAlign.Center),
            cursorBrush = androidx.compose.ui.graphics.SolidColor(colors.primary),
            modifier = Modifier
                .weight(1f)
                .padding(vertical = 8.dp)
                .focusRequester(focusRequester)
                .onFocusChanged { state ->
                    if (state.isFocused) hadFocus = true else if (hadFocus) onLeave()
                }
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (event.key) {
                        Key.Enter, Key.NumPadEnter -> { onSave(); true }
                        Key.Escape -> { onCancel(); true }
                        else -> false
                    }
                }
                .testTag(IMAGE_ALT_FIELD_TAG),
            decorator = { inner ->
                Box(contentAlignment = Alignment.Center) {
                    if (field.text.isEmpty()) {
                        Text("Describe the image", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, textAlign = TextAlign.Center)
                    }
                    // The layout is as wide as the text; a long one is scrolled.
                    Box(
                        Modifier.clipToBounds().drawBehind {
                            val layout = layoutOf?.invoke() ?: return@drawBehind
                            translate(left = -scroll.value.toFloat()) { marks?.draw(this, layout, emptyList()) { it } }
                        },
                    ) {
                        Box(Modifier.matchParentSize().offset { IntOffset(-scroll.value, 0) }.onPlaced { placed.coordinates = it })
                        inner()
                    }
                }
            },
        )
        IconButton(onClick = onSave, modifier = Modifier.size(32.dp)) {
            Icon(FontSymbols.Check, contentDescription = "Save alt text", tint = colors.primary, modifier = Modifier.size(18.dp))
        }
    }
}

/** The status line under an image: this device's upload (or where an external image came from). */
@Composable
private fun UploadStatus(
    upload: UploadState?,
    sizeText: String?,
    externalHost: String?,
    width: Dp,
    onCancel: () -> Unit,
    onRetry: () -> Unit,
    onRemove: () -> Unit,
    onAskAdmin: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    if (upload == null && externalHost == null) return
    Column(Modifier.width(width).padding(top = 8.dp).testTag(IMAGE_STATUS_TAG), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        if (upload == UploadState.Uploading) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 2.dp))
        Row(Modifier.fillMaxWidth().heightIn(min = 32.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            val error = upload == UploadState.Failed || upload == UploadState.WorkspaceFull
            val tint = if (error) colors.error else colors.onSurfaceVariant
            val (icon, message) = when (upload) {
                UploadState.Uploading -> null to if (sizeText != null) "Uploading · $sizeText" else "Uploading…"
                UploadState.Waiting -> ImageSymbols.CloudUpload to "Waiting to upload. Only you can see it until then."
                UploadState.Failed -> ShareSymbols.Error to "Couldn’t upload. Check the connection and try again."
                UploadState.WorkspaceFull -> ShareSymbols.CloudOff to "The workspace is full, so this image waits on this device."
                null -> ShareSymbols.Public to "From $externalHost"
            }
            if (icon != null) Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(18.dp))
            Text(message, style = MaterialTheme.typography.bodySmall, color = tint, modifier = Modifier.weight(1f))
            when (upload) {
                UploadState.Uploading, UploadState.Waiting -> TextButton(onClick = onCancel, modifier = Modifier.height(32.dp)) { Text("Cancel") }
                UploadState.Failed -> {
                    TextButton(onClick = onRetry, modifier = Modifier.height(32.dp)) { Text("Retry") }
                    TextButton(onClick = onRemove, modifier = Modifier.height(32.dp)) { Text("Remove") }
                }
                UploadState.WorkspaceFull -> TextButton(onClick = onAskAdmin, modifier = Modifier.height(32.dp)) { Text("Ask an admin") }
                null -> Unit
            }
        }
    }
}

/** [bytes] ([info]) as PNG for the clipboard; null when it doesn't decode. */
private suspend fun pngOf(bytes: ByteArray, info: ImageInfo): ByteArray? = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
    when (info.format) {
        ImageFormat.Png -> bytes
        ImageFormat.Svg -> decodeSvg(bytes, androidx.compose.ui.unit.Density(1f))?.let { painter ->
            val (width, height) = svgSize(painter, info)
            encodeImage(rasterize(painter, width, height), ImageFormat.Png, 100)
        }
        else -> decodeRaster(bytes)?.let { encodeImage(it, ImageFormat.Png, 100) }
    }
}

/** "fossils.example.org" of a URL (the URL itself when it has no host). */
internal fun hostOf(url: String): String {
    val afterScheme = url.substringAfter("://", url)
    return afterScheme.substringBefore('/').substringBefore('?').substringBefore('#').substringAfter('@').ifEmpty { url }
}

/** Space above and below the block (the mockup's 12 dp margins). */
private val BlockSpacing = 12.dp
private val ImageCorner = 12.dp
private val RingWidth = 3.dp
private val RingOffset = 3.dp
private const val CaptionMinWidth = 320f

/** The column width is rounded up to this many pixels before asking for a variant (a resize doesn't reload each pixel). */
private const val COLUMN_BUCKET_PX = 160
private const val FOCUS_LOSS_GRACE_MILLIS = 100L
private const val PENDING_RETRY_MILLIS = 15_000L

internal const val IMAGE_BLOCK_TAG = "image-block"
internal const val IMAGE_HEIGHT_HANDLE_TAG = "image-height-handle"
internal const val IMAGE_CAPTION_TAG = "image-caption"
internal const val IMAGE_EDIT_ALT_TAG = "image-edit-alt"
internal const val IMAGE_ADD_ALT_TAG = "image-add-alt"
internal const val IMAGE_ALT_FIELD_TAG = "image-alt-field"
internal const val IMAGE_MENU_BUTTON_TAG = "image-menu-button"
internal const val IMAGE_PLACEHOLDER_TAG = "image-placeholder"
internal const val IMAGE_BOX_TAG = "image-box"
internal const val IMAGE_UPLOAD_BUTTON_TAG = "image-upload"
internal const val IMAGE_LOAD_BUTTON_TAG = "image-load"
internal const val IMAGE_STATUS_TAG = "image-status"
