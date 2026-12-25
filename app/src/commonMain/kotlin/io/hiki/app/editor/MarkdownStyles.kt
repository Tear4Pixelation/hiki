package io.hiki.app.editor

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.runtime.collectAsState
import io.hiki.app.HikiFonts
import io.hiki.app.settings.LocalDevicePreferences
import io.hiki.core.markdown.BlockKind
import io.hiki.core.markdown.CodeHighlighting
import io.hiki.core.markdown.CodeToken
import io.hiki.core.markdown.CodeTokenKind
import io.hiki.app.theme.role
import io.hiki.core.markdown.DisplayText
import io.hiki.core.markdown.InlineSpan
import io.hiki.core.markdown.InlineStyle
import io.hiki.core.markdown.LatexHighlighting
import io.hiki.core.markdown.LatexToken
import io.hiki.core.editing.MathBlockBody
import io.hiki.app.code.HikiCodeFieldColors
import io.hiki.app.code.HikiCodeFieldDefaults
import io.hiki.core.markdown.ParsedBlock
import io.hiki.core.markdown.TextRange

/**
 * Maps parsed Markdown to Compose text styles, derived from the Material theme (the prototype editor's look,
 * Protiki `MarkdownStyles`, with the block kinds added in M5).
 */
@Immutable
internal class MarkdownStyles(
    private val typography: Typography,
    private val monospace: FontFamily,
    val textColor: Color,
    val mutedTextColor: Color,
    private val markerColor: Color,
    private val linkColor: Color,
    private val brokenLinkColor: Color,
    /** Inline code (and the table's and math source's boxes): `surfaceContainerHighest`, a small pill needs the contrast. */
    val codeBackground: Color,
    /** A code block's code segment (docs/editor.md §1, "Code block header"). */
    val codeBlockBackground: Color,
    /** A code block's header segment, one step above its code. */
    val codeHeaderBackground: Color,
    val quoteBarColor: Color,
    val selectionBackground: Color,
    /** The breaking space's dot ([drawWhitespaceDots]): `tertiary`, clearly marked (roadmap 2026-12-21). */
    val whitespaceDotColor: Color,
    /** Inline formula chips (docs/editor.md §13). */
    internal val chipColors: ChipColors,
    /** Settings → Editing → Ligatures in code: null keeps the font's ligatures, else turns them off. */
    private val codeFontFeatures: String? = null,
    /** Code block highlighting, by token kind (the code field's roles, docs/ui-code-field.md "Look"). */
    private val codeTokenColors: Map<CodeTokenKind, Color> = emptyMap(),
    /** The font theme (ui-settings.md §2.1.1): headings, body text and code in its fonts and weights; null: [typography] as is. */
    private val fonts: io.hiki.app.fonts.ThemeFonts? = null,
    /** LaTeX source highlighting (ui-math.md "Highlighting"): the code field's token and bracket colours; null: plain. */
    private val latexColors: HikiCodeFieldColors? = null,
) {
    /** Links (LinkRendering.kt): `primary`, broken in `error`, the globe in `onSurfaceVariant`. */
    internal val linkColors: LinkColors = LinkColors(link = linkColor, broken = brokenLinkColor, globe = mutedTextColor, highlight = textColor)

    /** The highlighting of [code] (a code block's content) in [language]: [addStyle] per token, offsets plus [offset]. */
    fun styleCode(language: String, code: String, offset: Int = 0, addStyle: (SpanStyle, Int, Int) -> Unit) {
        // LaTeX gets the math source's highlighting, brackets coloured by depth.
        if (latexColors != null && LatexHighlighting.isLatex(language)) return styleLatex(code, offset, addStyle)
        if (codeTokenColors.isEmpty()) return
        for (token in CodeTokenCache.tokens(language, code)) {
            val color = codeTokenColors[token.kind] ?: continue
            addStyle(SpanStyle(color = color), token.start + offset, token.end + offset)
        }
    }

    /**
     * The highlighting of LaTeX [source] (a math block's or inline math's source, or a LaTeX code block; ui-math.md
     * "Highlighting"): [addStyle] per token, offsets plus [offset]. Colours only, so carets and layout stay as they are.
     */
    fun styleLatex(source: String, offset: Int = 0, addStyle: (SpanStyle, Int, Int) -> Unit) {
        val colors = latexColors ?: return
        for (token in LatexTokenCache.tokens(source)) addStyle(SpanStyle(color = colors.ofLatex(token)), token.start + offset, token.end + offset)
    }

    fun textStyleFor(kind: BlockKind): TextStyle = when (kind) {
        // Headings in the theme's heading font: H1 and H2 at its "Headings 1 and 2" weight, H3 at "3 and below".
        BlockKind.Heading1 -> fonts?.headingStyle(typography.headlineLarge, fonts.weights.headingLarge) ?: typography.headlineLarge
        BlockKind.Heading2 -> fonts?.headingStyle(typography.headlineMedium, fonts.weights.headingLarge) ?: typography.headlineMedium
        BlockKind.Heading3 -> fonts?.headingStyle(typography.titleLarge, fonts.weights.headingSmall) ?: typography.titleLarge
        // A math block's source (ui-math.md) is set like code.
        BlockKind.CodeBlock, BlockKind.MathBlock -> codeTextStyle
        BlockKind.Paragraph, BlockKind.BulletItem, BlockKind.NumberedItem, BlockKind.Checkbox, BlockKind.Quote,
        BlockKind.Divider, BlockKind.Table, BlockKind.Image,
        -> fonts?.bodyStyle(typography.bodyLarge) ?: typography.bodyLarge
    }.copy(color = textColor)

    /** Code blocks: the code font at the body size one step down (M3 bodyMedium metrics), at the code weight. */
    private val codeTextStyle: TextStyle
        get() = (fonts?.codeStyle(typography.bodyMedium) ?: typography.bodyMedium).copy(fontFamily = monospace, fontFeatureSettings = codeFontFeatures)

    /** Bold body text: the body weight +300 (700 on today's 400). */
    private val boldWeight: FontWeight get() = fonts?.bodyBold ?: FontWeight.Bold

    /**
     * The style of an inline [style]. [codeBackgroundDrawn]: the caller draws inline code's rounded background itself
     * ([drawInlineCodeBackgrounds]), so the span gets none.
     */
    fun spanStyleFor(style: InlineStyle, brokenLink: Boolean = false, codeBackgroundDrawn: Boolean = false): SpanStyle = when (style) {
        InlineStyle.Bold -> SpanStyle(fontWeight = boldWeight)
        InlineStyle.Italic -> SpanStyle(fontStyle = FontStyle.Italic)
        InlineStyle.Strikethrough -> SpanStyle(textDecoration = TextDecoration.LineThrough)
        // No tracking: the body style's 0.5 sp would trail each glyph and make the right padding the larger one.
        InlineStyle.Code -> SpanStyle(
            fontFamily = monospace,
            background = if (codeBackgroundDrawn) Color.Unspecified else codeBackground,
            fontFeatureSettings = codeFontFeatures,
            letterSpacing = 0.sp,
        )
        // Shown as a chip (InlineFormulaChips.kt), which styles its own parts.
        InlineStyle.Formula -> SpanStyle()
        // The source of inline math (shown while the caret is in it, or when it is invalid): code at the code size.
        InlineStyle.Math -> SpanStyle(fontFamily = monospace, fontSize = typography.bodyMedium.fontSize, fontFeatureSettings = codeFontFeatures)
        // An @mention: drawn as a chip by the comments UI (docs/comments.md §6); until then styled like a link.
        InlineStyle.Mention -> SpanStyle(color = linkColor)
        // A date chip styles itself (DateChips.kt); without a view it reads as a link.
        InlineStyle.Date -> SpanStyle(color = linkColor)
        // A file chip styles itself (docs/ui-files.md); without a view it reads as a link.
        InlineStyle.File -> SpanStyle(color = linkColor)
        InlineStyle.PageLink ->
            if (brokenLink) {
                SpanStyle(color = brokenLinkColor, textDecoration = TextDecoration.LineThrough)
            } else {
                SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)
            }
    }

    /**
     * The backticks of inline code in an inactive block (kept in its display text, `DisplayProjection.project`'s
     * `keepCodeMarkers`): invisible and narrowed by negative tracking so each is [INLINE_CODE_PADDING] wide, the code's
     * horizontal padding. Being text, the padding is part of the layout: carets and hit-testing need no correction.
     * Narrowed rather than shrunk: a smaller font size keeps the 24 sp line height but sits lower on the baseline, which
     * made lines with inline code 5 px taller and the background off-centre (docs/editor.md §1, "Inline code").
     */
    val codePaddingStyle: SpanStyle = SpanStyle(fontFamily = monospace, color = Color.Transparent, letterSpacing = INLINE_CODE_MARKER_TRACKING)

    /** Invalid inline math, caret outside (ui-math.md): its source in `error`, underlined. */
    val mathErrorStyle: SpanStyle get() = SpanStyle(color = brokenLinkColor, textDecoration = TextDecoration.Underline)

    /** Markers, escapes and prefixes in the active block: visible but dimmed. */
    val markerStyle: SpanStyle = SpanStyle(color = markerColor, fontWeight = FontWeight.Normal, fontStyle = FontStyle.Normal)

    /**
     * Style ranges for the raw text of the active block: formatting applied to the content, markers dimmed. Calls
     * [addStyle] for each range so it works for both `AnnotatedString` builders and `TextFieldBuffer` output
     * transformations. Offsets go through [toShown] (the output transformation hides list indentation and shows inline
     * formulas as chips, which style themselves). Inline math [isRendered] shows as its formula (its placeholder is styled
     * by the caller); [isInvalid] math, not open, shows its source in [mathErrorStyle].
     */
    fun styleRawText(
        parsed: ParsedBlock,
        toShown: (Int) -> Int = { it },
        isRendered: (InlineSpan) -> Boolean = { false },
        isInvalid: (InlineSpan) -> Boolean = { false },
        codeBackgroundDrawn: Boolean = false,
        addStyle: (SpanStyle, Int, Int) -> Unit,
    ) {
        fun add(style: SpanStyle, start: Int, end: Int) {
            val shownStart = toShown(start)
            val shownEnd = toShown(end)
            if (shownEnd > shownStart) addStyle(style, shownStart, shownEnd)
        }
        if (parsed.kind == BlockKind.CodeBlock) {
            val content = parsed.syntax.content
            styleCode(parsed.syntax.codeLanguage, parsed.text.substring(content.start, content.end), content.start, ::add)
        }
        if (parsed.kind == BlockKind.MathBlock) {
            MathBlockBody.rangeOf(parsed.text)?.let { body -> styleLatex(parsed.text.substring(body.start, body.end), body.start, ::add) }
        }
        if (!parsed.prefix.isEmpty) add(markerStyle, parsed.prefix.start, parsed.prefix.end)
        if (!parsed.suffix.isEmpty) add(markerStyle, parsed.suffix.start, parsed.suffix.end)
        for (span in parsed.spans) {
            if (span.style == InlineStyle.Formula) continue
            if (span.style == InlineStyle.Math && isRendered(span)) continue
            if (span.style == InlineStyle.PageLink) {
                add(spanStyleFor(InlineStyle.PageLink), span.content.start, span.content.end)
                add(markerStyle, span.raw.start, span.content.start)
                add(markerStyle, span.content.end, span.raw.end)
            } else {
                add(spanStyleFor(span.style, codeBackgroundDrawn = codeBackgroundDrawn), span.raw.start, span.raw.end)
                add(markerStyle, span.openingMarker.start, span.openingMarker.end)
                add(markerStyle, span.closingMarker.start, span.closingMarker.end)
                if (span.style == InlineStyle.Math) {
                    // Its source shows (the caret is in it): highlighted; invalid with the caret outside: in error.
                    if (isInvalid(span)) {
                        add(mathErrorStyle, span.raw.start, span.raw.end)
                    } else {
                        styleLatex(parsed.text.substring(span.content.start, span.content.end), span.content.start, ::add)
                    }
                }
            }
        }
        for (escape in parsed.escapes) add(markerStyle, escape, escape + 1)
    }

    /**
     * Formatted text of an inactive block with its inline formulas as [chipped] chips, optionally with a highlighted
     * selection (display coordinates). A ticked checkbox item is struck through and muted. Inline math shows as
     * [chipped]'s formulas, their placeholders styled by [mathStyle]; math that cannot render shows its source in error.
     * [codeMarkersKept]: [display] keeps inline code's backticks (they become its padding, [codePaddingStyle]) and the
     * caller draws its background ([drawInlineCodeBackgrounds]).
     */
    fun displayText(
        display: DisplayText,
        highlight: TextRange?,
        checked: Boolean = false,
        chipped: ChippedText? = null,
        codeMarkersKept: Boolean = false,
        /** A code block's language (its fence's info string), for highlighting. */
        codeLanguage: String? = null,
        /** The person whose @mentions get the own tint (docs/comments.md §6). */
        mentionSelf: String? = null,
        /** The date chips' colours (docs/scheduler.md §2.6). */
        dateColors: DateChipColors? = null,
        /** The file chips' colours and text styles (docs/ui-files.md). */
        fileColors: FileChipColors? = null,
        mathStyle: ((PlacedMath) -> SpanStyle)? = null,
    ): AnnotatedString = buildAnnotatedString {
        val map = chipped?.map
        if (map == null || (chipped.chips.isEmpty() && chipped.maths.isEmpty() && chipped.links.isEmpty() && chipped.mentions.isEmpty() && chipped.dates.isEmpty() && chipped.files.isEmpty())) {
            append(display.text)
        } else {
            var cursor = 0
            for (replacement in map.replacements) {
                append(display.text, cursor, replacement.start)
                append(chipped.textFor(replacement))
                cursor = replacement.end
            }
            append(display.text, cursor, display.text.length)
        }
        fun shown(offset: Int): Int = map?.toOutput(offset) ?: offset
        // A code block's display text is its content (fences hidden, nothing else changed).
        if (display.kind == BlockKind.CodeBlock && codeLanguage != null) {
            styleCode(codeLanguage, display.text) { style, start, end -> addStyle(style, shown(start), shown(end)) }
        }
        if (checked && length > 0) {
            addStyle(SpanStyle(color = mutedTextColor, textDecoration = TextDecoration.LineThrough), 0, length)
        }
        val renderedMath = chipped?.maths.orEmpty().map { it.output }.toSet()
        val placedLinks = chipped?.links.orEmpty().map { it.output.first }.toSet()
        for (span in display.spans) {
            if (span.style == InlineStyle.Formula) continue
            // A placed link styles itself (styleLinks), its icon slot without the underline.
            if (span.style == InlineStyle.PageLink && shown(span.range.start) in placedLinks) continue
            if (span.style == InlineStyle.Math && shown(span.range.start) in renderedMath) continue
            addStyle(spanStyleFor(span.style, span.brokenLink, codeBackgroundDrawn = codeMarkersKept), shown(span.range.start), shown(span.range.end))
            if (codeMarkersKept && span.style == InlineStyle.Code && span.range.length >= 2) {
                addStyle(codePaddingStyle, shown(span.range.start), shown(span.range.start + 1))
                addStyle(codePaddingStyle, shown(span.range.end - 1), shown(span.range.end))
            }
            val invalidMath = span.style == InlineStyle.Math && span.range.length >= 2 &&
                MathCheck.errorOf(display.text.substring(span.range.start + 1, span.range.end - 1)) != null
            if (invalidMath) addStyle(mathErrorStyle, shown(span.range.start), shown(span.range.end))
        }
        chipped?.styleChips(chipColors) { style, start, end -> addStyle(style, start, end) }
        chipped?.styleLinks(linkColors) { style, start, end -> addStyle(style, start, end) }
        chipped?.styleMentions(linkColors.link, mentionSelf) { style, start, end -> addStyle(style, start, end) }
        if (dateColors != null) chipped?.styleDates(dateColors) { style, start, end -> addStyle(style, start, end) }
        if (fileColors != null) chipped?.styleFiles(fileColors) { style, start, end -> addStyle(style, start, end) }
        if (mathStyle != null) chipped?.maths?.forEach { math -> addStyle(mathStyle(math), math.output, math.output + MATH_PLACEHOLDER.length) }
        if (highlight != null && !highlight.isEmpty) {
            addStyle(SpanStyle(background = selectionBackground), shown(highlight.start), shown(highlight.end))
        }
    }
}

@Composable
internal fun rememberMarkdownStyles(): MarkdownStyles {
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val monospace = HikiFonts.monospace
    val fonts = io.hiki.app.fonts.LocalThemeFonts.current
    val ligatures = LocalDevicePreferences.current?.editor?.settings?.collectAsState()?.value?.codeLigatures ?: true
    // The code field's colours, so LaTeX source reads as the same family (ui-math.md "Highlighting").
    val latexColors = HikiCodeFieldDefaults.colors()
    return remember(colors, typography, monospace, ligatures, fonts, latexColors) {
        MarkdownStyles(
            fonts = fonts,
            typography = typography,
            monospace = monospace,
            textColor = colors.onSurface,
            mutedTextColor = colors.onSurfaceVariant,
            markerColor = colors.onSurfaceVariant.copy(alpha = 0.55f),
            linkColor = colors.primary,
            brokenLinkColor = colors.error,
            codeBackground = colors.surfaceContainerHighest,
            codeBlockBackground = colors.surfaceContainer,
            codeHeaderBackground = colors.surfaceContainerHigh,
            quoteBarColor = colors.outlineVariant,
            selectionBackground = colors.primary.copy(alpha = 0.25f),
            whitespaceDotColor = colors.tertiary,
            chipColors = ChipColors(
                outline = colors.outlineVariant,
                text = colors.onSurface,
                muted = colors.onSurfaceVariant,
                separator = colors.outline,
                primary = colors.primary,
                error = colors.error,
                monospace = monospace,
            ),
            codeFontFeatures = if (ligatures) null else NO_CODE_LIGATURES,
            // The same roles the published site's code uses (core DesignTokens, docs/publish.md §4.5).
            codeTokenColors = io.hiki.core.publish.DesignTokens.codeTokenRoles.mapValues { (_, role) -> colors.role(role) },
            latexColors = latexColors,
        )
    }
}

/** Inline code's horizontal padding (proposed; 0.25 em, 4 dp at body size), inside its rounded background. */
internal val INLINE_CODE_PADDING = 0.25.em

/** The tracking that makes a JetBrains Mono backtick (advance 600/1000 em) [INLINE_CODE_PADDING] wide. */
private val INLINE_CODE_MARKER_TRACKING = (INLINE_CODE_PADDING.value - MONOSPACE_ADVANCE).em

/** JetBrains Mono's advance width (every glyph), in em. */
private const val MONOSPACE_ADVANCE = 0.6f

/** JetBrains Mono's cap height (730/1000 em): inline code's background is centred on it. */
private const val MONOSPACE_CAP_HEIGHT = 0.73f

/** Inline code's background corners (M3 extra-small shape). */
private val InlineCodeCorner = 4.dp

/** How far inline code's background stays inside its line box, top and bottom, so stacked lines don't touch. */
private val InlineCodeVerticalInset = 2.dp

/**
 * Draws inline code's background behind [layout]: a rounded rectangle per line over each of [ranges] (offsets in
 * [layout]'s text, markers included), in [color]. Drawn rather than a `SpanStyle.background`, which has no corners.
 */
internal fun DrawScope.drawInlineCodeBackgrounds(layout: TextLayoutResult, ranges: List<TextRange>, color: Color) {
    val corner = CornerRadius(InlineCodeCorner.toPx())
    for (rect in inlineCodeBackgroundRects(layout, ranges)) drawRoundRect(color, rect.topLeft, rect.size, corner)
}

/** The rectangles [drawInlineCodeBackgrounds] fills: one per line of each of [ranges]. */
internal fun Density.inlineCodeBackgroundRects(layout: TextLayoutResult, ranges: List<TextRange>): List<Rect> {
    val textLength = layout.layoutInput.text.length
    val inset = InlineCodeVerticalInset.toPx()
    val rects = mutableListOf<Rect>()
    for (range in ranges) {
        val start = range.start.coerceIn(0, textLength)
        val end = range.end.coerceIn(0, textLength)
        if (end <= start) continue
        var lineStart = start
        while (lineStart < end) {
            val line = layout.getLineForOffset(lineStart)
            val lineEnd = minOf(end, layout.getLineEnd(line, visibleEnd = true)).coerceAtLeast(lineStart + 1)
            val first = layout.getBoundingBox(lineStart)
            val last = layout.getBoundingBox(lineEnd - 1)
            val left = minOf(first.left, last.left)
            val right = maxOf(first.right, last.right)
            // Centred on the code's capitals (between cap height and baseline: what reads as the glyphs' middle,
            // ascenders and descenders balancing out), as tall as the line minus the insets, kept inside the line.
            val lineTop = layout.getLineTop(line)
            val lineBottom = layout.getLineBottom(line)
            val fontSize = layout.layoutInput.style.fontSize
            val glyphCenter = if (fontSize.isSp) layout.getLineBaseline(line) - MONOSPACE_CAP_HEIGHT * fontSize.toPx() / 2 else (lineTop + lineBottom) / 2
            val halfHeight = (lineBottom - lineTop) / 2 - inset
            val top = maxOf(lineTop, glyphCenter - halfHeight)
            val bottom = minOf(lineBottom, glyphCenter + halfHeight)
            if (right > left && bottom > top) rects += Rect(left, top, right, bottom)
            lineStart = maxOf(lineEnd, layout.getLineEnd(line))
        }
    }
    return rects
}

/** The dot's radius in em: a middle dot's size (Inter's · is about 0.16 em across). */
private const val WHITESPACE_DOT_RADIUS = 0.08f

/** Inter's x-height (1118/2048 em): the dot sits in its middle, where a typed · would. */
private const val BODY_X_HEIGHT = 0.546f

/**
 * Draws a middle dot on each whitespace character of raw [range] in [layout] ([toOutput] maps raw offsets to the
 * layout's): the space that keeps a run formatted only while the caret is at it (`InlineParser.breakingWhitespace`).
 * Drawn, not substituted, so the text and its layout stay exactly as stored.
 */
internal fun DrawScope.drawWhitespaceDots(layout: TextLayoutResult, range: TextRange, toOutput: (Int) -> Int, color: Color) {
    val textLength = layout.layoutInput.text.length
    val fontSize = layout.layoutInput.style.fontSize
    if (!fontSize.isSp) return
    val fontSizePx = fontSize.toPx()
    for (rawOffset in range.start until range.end) {
        val offset = toOutput(rawOffset)
        if (offset !in 0 until textLength || !layout.layoutInput.text[offset].isWhitespace()) continue
        val box = layout.getBoundingBox(offset)
        val baseline = layout.getLineBaseline(layout.getLineForOffset(offset))
        drawCircle(color, radius = WHITESPACE_DOT_RADIUS * fontSizePx, center = Offset(box.center.x, baseline - BODY_X_HEIGHT * fontSizePx / 2))
    }
}

/**
 * The last code blocks' tokens, so a caret move or a recomposition does not tokenize again: only a changed text does.
 * Not thread-safe by design: the editor composes and runs its output transformation on the UI thread.
 */
internal object CodeTokenCache {
    private const val CAPACITY = 32
    private val entries = LinkedHashMap<Pair<String, String>, List<CodeToken>>()

    fun tokens(language: String, code: String): List<CodeToken> {
        val key = language to code
        // Re-inserted on every use, so the first key is the least recently used one.
        val tokens = entries.remove(key) ?: CodeHighlighting.tokens(language, code)
        entries[key] = tokens
        if (entries.size > CAPACITY) entries.remove(entries.keys.first())
        return tokens
    }
}

/** The last LaTeX sources' tokens ([CodeTokenCache] for math source): only a changed source is tokenized again. */
internal object LatexTokenCache {
    private const val CAPACITY = 32
    private val entries = LinkedHashMap<String, List<LatexToken>>()

    fun tokens(source: String): List<LatexToken> {
        val tokens = entries.remove(source) ?: LatexHighlighting.tokens(source)
        entries[source] = tokens
        if (entries.size > CAPACITY) entries.remove(entries.keys.first())
        return tokens
    }
}

/** Turns off standard and contextual ligatures in code (as the code field does, HikiCodeField). */
private const val NO_CODE_LIGATURES = "liga 0, calt 0"
