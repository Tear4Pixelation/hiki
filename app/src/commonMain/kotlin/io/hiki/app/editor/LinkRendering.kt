package io.hiki.app.editor

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hiki.app.icons.EditorSymbols
import io.hiki.app.icons.SearchSymbols
import io.hiki.app.icons.ShareSymbols
import io.hiki.app.links.FaviconImages

/*
 * Links in the editor (docs/links.md; approved mockup Protiki/links/links.html, style A): underlined text in `primary`
 * with a leading icon (the page icon, the site's favicon, or the globe), wrapping like text. A broken page link is in
 * `error`, struck through, with link_off. Like chips, a link is text: its raw Markdown is replaced by an icon slot and
 * its shown text ([OffsetMap]); the icon is drawn into the slot from the layout.
 */

/** A link placed in shown text: [output] is its range there (the icon slot, then [shown]). */
internal class PlacedLink(val link: EditorLink, val shown: String, val broken: Boolean, val output: IntRange) {
    val text: String = textOf(shown)

    companion object {
        /** The icon's slot: one no-break space widened by letter spacing ([LINK_ICON_SLOT_STYLE]). */
        const val ICON_SLOT = NBSP

        /** What a link shows: the icon slot and its text, never broken inside the slot. */
        fun textOf(shown: String): String = ICON_SLOT + shown.replace('\n', ' ')
    }
}

/** The colours of links (from the theme). */
@Immutable
internal class LinkColors(val link: Color, val broken: Color, val globe: Color, val highlight: Color)

/** The icon slot: 18 dp icon + 2 dp gap (14 sp no-break space ≈ 3.5 sp, widened). */
private val LINK_ICON_SLOT_STYLE = SpanStyle(fontSize = 14.sp, letterSpacing = 17.sp, textDecoration = TextDecoration.None, fontWeight = FontWeight.Normal, fontStyle = FontStyle.Normal)

/** Calls [addStyle] for each link: the icon slot plain, the text underlined in `primary` (broken: `error`, struck through). */
internal fun ChippedText.styleLinks(colors: LinkColors, addStyle: (SpanStyle, Int, Int) -> Unit) {
    for (link in links) {
        val start = link.output.first
        val end = link.output.last + 1
        addStyle(LINK_ICON_SLOT_STYLE, start, start + 1)
        val textStyle = if (link.broken) {
            SpanStyle(color = colors.broken, textDecoration = TextDecoration.LineThrough)
        } else {
            SpanStyle(color = colors.link, textDecoration = TextDecoration.Underline)
        }
        if (end > start + 1) addStyle(textStyle, start + 1, end)
    }
}

/** The painters links draw: the page icon, the globe and the broken link's. */
internal class LinkIcons(val page: Painter, val globe: Painter, val broken: Painter)

@Composable
internal fun rememberLinkIcons(): LinkIcons {
    val page = rememberVectorPainter(SearchSymbols.pageIcon(null, filled = false))
    val globe = rememberVectorPainter(ShareSymbols.Public)
    val broken = rememberVectorPainter(EditorSymbols.LinkOff)
    return remember(page, globe, broken) { LinkIcons(page, globe, broken) }
}

/** The boxes a link covers (one per line), text-local; [withSlot] false leaves out the icon. */
internal fun linkBoxes(layout: TextLayoutResult, link: PlacedLink): List<Rect> {
    val length = layout.layoutInput.text.length
    if (link.output.isEmpty() || link.output.last >= length) return emptyList()
    val firstLine = layout.getLineForOffset(link.output.first)
    val lastLine = layout.getLineForOffset(link.output.last)
    return (firstLine..lastLine).map { line ->
        val left = if (line == firstLine) layout.getBoundingBox(link.output.first).left else layout.getLineLeft(line)
        val right = if (line == lastLine) layout.getBoundingBox(link.output.last).right else layout.getLineRight(line)
        Rect(left, layout.getLineTop(line), right, layout.getLineBottom(line))
    }
}

/** The link whose text or icon is under [position] (text-local), or null. */
internal fun ChippedText.linkAt(layout: TextLayoutResult, position: Offset): PlacedLink? {
    if (links.isEmpty() || layout.layoutInput.text.length != map.outputLength) return null
    return links.firstOrNull { link -> linkBoxes(layout, link).any { it.contains(position) } }
}

/** The link under [positionInText] of [this] entry's text (text-local), or null. */
internal fun EditorGeometry.Entry.linkAt(positionInText: Offset): PlacedLink? {
    val currentLayout = layout ?: return null
    return shown.linkAt(currentLayout, positionInText)
}

/**
 * A plain click (or tap) on a link in the active field (seen before the field, which would place the caret): [onLink]
 * opens its popover. Ctrl/Cmd+click is the editor's (it opens the link); a drag that starts on a link selects text.
 */
internal fun androidx.compose.ui.Modifier.linkClicks(entry: EditorGeometry.Entry, onLink: (PlacedLink) -> Unit): androidx.compose.ui.Modifier =
    pointerInput(entry) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (down.isConsumed) return@awaitEachGesture
            val modifiers = currentEvent.keyboardModifiers
            if (modifiers.isCtrlPressed || modifiers.isMetaPressed || modifiers.isShiftPressed) return@awaitEachGesture
            if (down.type == PointerType.Mouse && !currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
            val placed = entry.linkAt(down.position) ?: return@awaitEachGesture
            down.consume()
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                val change = event.changes.firstOrNull() ?: break
                if ((change.position - down.position).getDistance() > viewConfiguration.touchSlop) return@awaitEachGesture
                event.changes.forEach { it.consume() }
                if (event.changes.none { it.pressed }) break
            }
            onLink(placed)
        }
    }

/**
 * Draws each link's icon into its slot ([favicons] for web links when loaded, else the globe) and the 12 % `primary`
 * layer behind the link whose popover is open ([open]) or the 8 % hover layer ([hovered]).
 */
internal fun DrawScope.drawLinks(
    layout: TextLayoutResult,
    chipped: ChippedText,
    colors: LinkColors,
    icons: LinkIcons,
    favicons: FaviconImages?,
    open: EditorLink? = null,
    hovered: PlacedLink? = null,
) {
    if (chipped.links.isEmpty() || layout.layoutInput.text.length != chipped.map.outputLength) return
    val corner = CornerRadius(4.dp.toPx())
    for (link in chipped.links) {
        val boxes = linkBoxes(layout, link)
        val layer = when {
            open != null && link.link.raw == open.raw -> colors.link.copy(alpha = 0.12f)
            link === hovered -> colors.highlight.copy(alpha = 0.08f)
            else -> null
        }
        if (layer != null) {
            for (box in boxes) drawRoundRect(layer, Offset(box.left - 2.dp.toPx(), box.top), Size(box.width + 4.dp.toPx(), box.height), corner)
        }
        val slot = link.output.first
        if (slot >= layout.layoutInput.text.length) continue
        val slotBox = layout.getBoundingBox(slot)
        val line = layout.getLineForOffset(slot)
        val center = (layout.getLineTop(line) + layout.getLineBottom(line)) / 2
        val favicon = if (link.link.url != null && !link.broken) favicons?.imageFor(link.link.openUrl ?: link.link.url) else null
        if (favicon != null) {
            val size = 16.dp.toPx()
            translate(slotBox.left + 1.dp.toPx(), center - size / 2) {
                with(BitmapPainter(favicon)) { draw(Size(size, size)) }
            }
            continue
        }
        val size = 18.dp.toPx()
        val (painter, tint) = when {
            link.broken -> icons.broken to colors.broken
            link.link.page != null -> icons.page to colors.link
            else -> icons.globe to colors.globe
        }
        translate(slotBox.left, center - size / 2) {
            with(painter) { draw(Size(size, size), colorFilter = ColorFilter.tint(tint)) }
        }
    }
}
