package io.hiki.app.editor

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.State
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hiki.app.files.FileChipKey
import io.hiki.app.files.FileChipView
import io.hiki.app.files.FileState
import io.hiki.app.files.FilesController
import io.hiki.app.files.LocalFiles
import io.hiki.app.files.icon
import io.hiki.app.icons.FileSymbols
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.core.files.FileId
import io.hiki.core.files.FileNames
import io.hiki.core.files.FileType
import io.hiki.core.markdown.FileLinkInfo

/*
 * File chips `[name](hiki:file/<id>)` in page text (docs/ui-files.md "The chip"; Protiki/files/files.html): one atomic
 * outlined chip with the type's icon, the file's current name and its size or state. Placed like date chips
 * ([ChippedText.files]): the chip's Markdown is replaced by its words, padded for the icon, with the outline and the
 * icon drawn behind the text.
 */

/** A file chip placed in shown text: its file and range in the raw text ([link]), how it looks, its range in the shown text. */
internal class PlacedFile(val link: FileLinkInfo, val view: FileChipView, val output: IntRange) {
    val fileId: FileId get() = link.fileId

    /** Where the chip starts in the block's raw text. */
    val rawStart: Int get() = link.raw.start
    val text: String get() = textOf(view)

    companion object {
        /** The most characters of a name a chip shows (about the mockup's 320 dp with the size). */
        const val MAX_NAME: Int = 28

        /** The name as shown: shortened in the middle, never broken inside. */
        fun nameText(view: FileChipView): String = unbroken(FileNames.shortened(view.name, MAX_NAME))

        /** A no-break space for the icon's room, the name, then a gap and the size or state, a trailing pad. */
        fun textOf(view: FileChipView): String =
            NBSP + nameText(view) + (if (view.meta.isEmpty()) "" else NBSP + unbroken(view.meta)) + NBSP

        /** [text] without places where a line could break: no-break spaces, and a word joiner after signs and ideographs. */
        private fun unbroken(text: String): String = buildString {
            for (character in text) {
                append(if (character.isWhitespace()) NBSP[0] else character)
                if (character in BREAKS_AFTER || (character >= '\u2E80' && !character.isSurrogate())) append(WORD_JOINER)
            }
        }

        private const val BREAKS_AFTER = "-–—!?|})]%+&…"
        private const val WORD_JOINER = '\u2060'
    }
}

/** The theme's colours and text styles of file chips. */
@Immutable
internal class FileChipColors(
    val outline: Color,
    val outlineBad: Color,
    val text: Color,
    val muted: Color,
    val primary: Color,
    val error: Color,
    val ringTrack: Color,
    val nameStyle: TextStyle,
    val metaStyle: TextStyle,
)

/** Everything a text needs to show file chips: how a file looks now, colours, icons, the busy ring and the open chip. */
internal class FileChipLooks(
    val controller: FilesController?,
    val colors: FileChipColors,
    private val icons: Map<FileType, Painter>,
    private val cloudOff: Painter,
    private val error: Painter,
    private val gone: Painter,
    val ringAngle: State<Float>,
) {
    /** How the chip of [link] looks to this viewer (snapshot state: a caller updates with it). */
    fun viewOf(link: FileLinkInfo): FileChipView = controller?.chipOf(link.fileId, link.name)
        ?: link.name.ifBlank { FileNames.FALLBACK }.let { FileChipView(it, FileType.of(it), FileState.Ready, "") }

    /** The icon in front of the name; null: the busy ring. */
    fun iconOf(view: FileChipView): Painter? = when (view.state) {
        FileState.Ready -> icons.getValue(view.type)
        FileState.Uploading, FileState.SomeoneUploading -> null
        FileState.Waiting -> cloudOff
        FileState.WorkspaceFull, FileState.NotUploaded -> error
        FileState.Deleted -> gone
    }

    /** [textStart]: where the shown text starts in the place's text (a line of a table cell). */
    fun isOpen(place: String, file: PlacedFile, textStart: Int = 0): Boolean = controller?.details?.chip == FileChipKey(place, textStart + file.rawStart)
}

/** Whether something is wrong with the file: error outline, icon and word. */
internal val FileState.isBad: Boolean get() = this == FileState.WorkspaceFull || this == FileState.NotUploaded || this == FileState.Deleted

private val StillRing: State<Float> = mutableStateOf(-90f)

/** The [FileChipLooks] of the open workspace; [text] says whether there is a chip at all (else nothing is animated). */
@Composable
internal fun rememberFileChipLooks(text: String): FileChipLooks {
    val controller = LocalFiles.current
    val scheme = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val colors = remember(scheme, typography) {
        FileChipColors(
            outline = scheme.outlineVariant,
            outlineBad = lerp(scheme.outlineVariant, scheme.error, 0.5f),
            text = scheme.onSurface,
            muted = scheme.onSurfaceVariant,
            primary = scheme.primary,
            error = scheme.error,
            ringTrack = scheme.secondaryContainer,
            nameStyle = typography.labelLarge,
            metaStyle = typography.bodySmall,
        )
    }
    val icons = FileType.entries.associateWith { type -> rememberVectorPainter(type.icon) }
    val cloudOff = rememberVectorPainter(FileSymbols.CloudOff)
    val error = rememberVectorPainter(FileSymbols.Error)
    val gone = rememberVectorPainter(FileSymbols.Draft)
    val links = remember(text) { io.hiki.core.markdown.FileLinkSyntax.linksIn(text) }
    val busy = controller != null && links.any { link -> controller.stateOf(link.fileId).let { it == FileState.Uploading || it == FileState.SomeoneUploading } }
    val ringAngle = if (busy && !LocalReducedMotion.current) {
        rememberInfiniteTransition().animateFloat(-90f, 270f, infiniteRepeatable(tween(RING_TURN_MILLIS, easing = LinearEasing), RepeatMode.Restart))
    } else {
        StillRing
    }
    return remember(controller, colors, icons, cloudOff, error, gone, ringAngle) { FileChipLooks(controller, colors, icons, cloudOff, error, gone, ringAngle) }
}

private const val RING_TURN_MILLIS = 1200

/** Styles each file chip: the icon's room, the name (Label Large), the size or state (Body Small). */
internal fun ChippedText.styleFiles(colors: FileChipColors, addStyle: (SpanStyle, Int, Int) -> Unit) {
    for (file in files) {
        val start = file.output.first
        val end = file.output.last + 1
        val nameEnd = start + 1 + PlacedFile.nameText(file.view).length
        val deleted = file.view.state == FileState.Deleted
        val reset = SpanStyle(textDecoration = TextDecoration.None, background = Color.Transparent, fontStyle = FontStyle.Normal)
        addStyle(colors.nameStyle.toSpanStyle().merge(reset).merge(SpanStyle(color = if (deleted) colors.muted else colors.text)), start, end)
        if (deleted) addStyle(SpanStyle(textDecoration = TextDecoration.LineThrough), start + 1, nameEnd)
        // 6 dp padding, the 16 dp icon, a 6 dp gap; 8 dp at the end.
        addStyle(SpanStyle(letterSpacing = 24.sp), start, start + 1)
        if (nameEnd < end - 1) {
            addStyle(SpanStyle(letterSpacing = 2.sp), nameEnd, nameEnd + 1)
            addStyle(colors.metaStyle.toSpanStyle().merge(SpanStyle(color = if (file.view.state.isBad) colors.error else colors.muted)), nameEnd + 1, end - 1)
        }
        addStyle(SpanStyle(letterSpacing = 4.sp), end - 1, end)
    }
}

private const val FILE_CHIP_HEIGHT_DP = 24f
private const val FILE_CHIP_CORNER_DP = 8f
private const val FILE_ICON_DP = 16f

/**
 * While it is composed, the chips in [texts] (blocks of page [pageId]) count as shown: their current names and states are
 * asked for, and again when the server says files changed.
 */
@Composable
internal fun ShowsFileChips(controller: FilesController, pageId: io.hiki.core.model.PageId, texts: () -> List<String>) {
    val holder = remember { Any() }
    val currentTexts by androidx.compose.runtime.rememberUpdatedState(texts)
    val fileIds by remember { androidx.compose.runtime.derivedStateOf { currentTexts().flatMap(::fileIdsIn).toSet() } }
    androidx.compose.runtime.LaunchedEffect(controller, pageId, fileIds) { controller.showChips(holder, pageId, fileIds) }
    androidx.compose.runtime.DisposableEffect(controller) { onDispose { controller.hideChips(holder) } }
}

private fun fileIdsIn(text: String): List<FileId> =
    if ("hiki:file/" in text) io.hiki.core.markdown.FileLinkSyntax.linksIn(text).map { it.fileId } else emptyList()

/** What the chips in [texts] say now: part of the key of a cached layout. */
internal fun fileChipTexts(texts: List<String>, looks: FileChipLooks): List<String> =
    texts.filter { "hiki:file/" in it }.flatMap { io.hiki.core.markdown.FileLinkSyntax.linksIn(it) }.map { PlacedFile.textOf(looks.viewOf(it)) }

/** [shown] (a display text, which keeps file links as Markdown) with each file's name in their place, for places without chips. */
internal fun withFileNames(shown: String, nameOf: (FileLinkInfo) -> String = { it.name.ifBlank { FileNames.FALLBACK } }): String {
    if ("hiki:file/" !in shown) return shown
    return io.hiki.core.markdown.FileLinkSyntax.linksIn(shown).asReversed().fold(shown) { text, link -> text.replaceRange(link.raw.start, link.raw.end, nameOf(link)) }
}

/** The boxes a file chip covers (one per line, one unless the line is narrower than the chip), text-local. */
internal fun fileBoxes(layout: TextLayoutResult, file: PlacedFile, density: Float): List<Rect> {
    val length = layout.layoutInput.text.length
    if (file.output.isEmpty() || file.output.last >= length) return emptyList()
    val firstLine = layout.getLineForOffset(file.output.first)
    val lastLine = layout.getLineForOffset(file.output.last)
    return (firstLine..lastLine).map { line ->
        val left = if (line == firstLine) layout.getBoundingBox(file.output.first).left else layout.getLineLeft(line)
        val right = if (line == lastLine) layout.getBoundingBox(file.output.last).right else layout.getLineRight(line)
        val center = (layout.getLineTop(line) + layout.getLineBottom(line)) / 2
        val half = FILE_CHIP_HEIGHT_DP * density / 2
        Rect(left, center - half, right, center + half)
    }
}

/** The file chip under [position] (text-local), or null; [reach] dp around it count too (touch: 48 dp targets). */
internal fun ChippedText.fileAt(layout: TextLayoutResult, position: Offset, density: Float, reach: Float = 2f): PlacedFile? {
    if (files.isEmpty() || map.outputLength != layout.layoutInput.text.length) return null
    files.firstOrNull { file -> fileBoxes(layout, file, density).any { it.contains(position) } }?.let { return it }
    return files.firstOrNull { file -> fileBoxes(layout, file, density).any { it.inflate(reach * density).contains(position) } }
}

/** Draws the file chips' outlines and icons behind the text of [layout]; [place] names the text for the open chip. */
internal fun DrawScope.drawFileChips(layout: TextLayoutResult, chipped: ChippedText, looks: FileChipLooks, place: String, hovered: PlacedFile? = null, textStart: Int = 0) {
    if (chipped.files.isEmpty() || layout.layoutInput.text.length != chipped.map.outputLength) return
    val colors = looks.colors
    val corner = CornerRadius(FILE_CHIP_CORNER_DP.dp.toPx())
    val line = 1.dp.toPx()
    for (file in chipped.files) {
        val state = file.view.state
        val open = looks.isOpen(place, file, textStart)
        val outline = when {
            open -> colors.primary
            state.isBad -> colors.outlineBad
            else -> colors.outline
        }
        val boxes = fileBoxes(layout, file, density)
        for (box in boxes) {
            val inner = box.deflate(line / 2)
            if (open) drawRoundRect(colors.primary.copy(alpha = 0.08f), box.topLeft, box.size, corner)
            if (file === hovered) drawRoundRect(colors.text.copy(alpha = 0.08f), box.topLeft, box.size, corner)
            drawRoundRect(outline, inner.topLeft, inner.size, corner, style = Stroke(line))
        }
        val first = boxes.firstOrNull() ?: continue
        val iconSize = FILE_ICON_DP.dp.toPx()
        val icon = looks.iconOf(file.view)
        translate(first.left + 6.dp.toPx(), first.center.y - iconSize / 2) {
            if (icon != null) {
                with(icon) { draw(Size(iconSize, iconSize), colorFilter = ColorFilter.tint(if (state.isBad) colors.error else colors.primary)) }
            } else {
                drawBusyRing(iconSize, looks.ringAngle.value, colors)
            }
        }
    }
}

/** The upload's ring without a known progress: a 30 % arc turning on its track. */
private fun DrawScope.drawBusyRing(size: Float, startAngle: Float, colors: FileChipColors) {
    val stroke = Stroke(2.2.dp.toPx(), cap = StrokeCap.Round)
    val inset = stroke.width / 2 + 0.5.dp.toPx()
    val arc = Size(size - 2 * inset, size - 2 * inset)
    drawArc(colors.ringTrack, 0f, 360f, useCenter = false, topLeft = Offset(inset, inset), size = arc, style = stroke)
    drawArc(colors.primary, startAngle, 108f, useCenter = false, topLeft = Offset(inset, inset), size = arc, style = stroke)
}

/** How far around a chip a press of [type] still counts: a finger gets a 48 dp target, a mouse the chip. */
internal fun fileChipReach(type: PointerType): Float = if (type == PointerType.Touch) 12f else 2f

/** Clicks on a file chip in an active field (before the field would place the caret). */
internal fun Modifier.fileClicks(entry: EditorGeometry.Entry, density: Float, onFile: (PlacedFile) -> Unit): Modifier =
    pointerInput(entry) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (down.type == PointerType.Mouse && !currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
            val layout = entry.layout ?: return@awaitEachGesture
            val file = entry.shown.fileAt(layout, down.position, density, fileChipReach(down.type)) ?: return@awaitEachGesture
            down.consume()
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                event.changes.forEach { it.consume() }
                if (event.changes.none { it.pressed }) break
            }
            onFile(file)
        }
    }

/** The file chip under [positionInRow] of an inactive block, or null. */
internal fun fileUnder(entry: EditorGeometry.Entry, positionInRow: Offset, density: Float, reach: Float = 2f): PlacedFile? {
    val row = entry.row ?: return null
    val text = entry.text ?: return null
    val layout = entry.layout ?: return null
    if (!row.isAttached || !text.isAttached) return null
    return entry.shown.fileAt(layout, text.localPositionOf(row, positionInRow), density, reach)
}

/** The box of [file] in window pixels, for its popover; [text] is the text node [layout] was drawn in. */
internal fun fileAnchor(text: LayoutCoordinates?, layout: TextLayoutResult?, file: PlacedFile, density: Float): IntRect {
    if (text == null || !text.isAttached || layout == null) return IntRect.Zero
    val box = fileBoxes(layout, file, density).lastOrNull() ?: return IntRect.Zero
    val inWindow = box.translate(text.positionInWindow())
    return IntRect(inWindow.left.toInt(), inWindow.top.toInt(), inWindow.right.toInt(), inWindow.bottom.toInt())
}

/** [text] without the chip of [fileId] at raw [start] (and one of the two spaces around it); null when it isn't there any more. */
internal fun withoutFileChip(text: String, start: Int, fileId: FileId): String? {
    val link = io.hiki.core.markdown.FileLinkSyntax.linksIn(text).firstOrNull { it.raw.start == start && it.fileId == fileId } ?: return null
    val spaceLeftOver = text.getOrNull(link.raw.end) == ' ' && (start == 0 || text[start - 1] == ' ')
    return text.removeRange(start, if (spaceLeftOver) link.raw.end + 1 else link.raw.end)
}
