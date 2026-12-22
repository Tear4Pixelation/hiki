package io.hiki.app.code

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.OutputTransformation
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import io.hiki.app.HikiFonts
import io.hiki.app.icons.DatabaseSymbols
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.properties.typeIcon
import io.hiki.core.lang.Analysis
import io.hiki.core.lang.AutoIndent
import io.hiki.core.lang.Completion
import io.hiki.core.lang.CompletionItem
import io.hiki.core.lang.Diagnostic
import io.hiki.core.lang.HikiLanguage
import io.hiki.core.lang.LangContext
import io.hiki.core.lang.Severity
import io.hiki.core.lang.Token
import io.hiki.core.lang.TokenKind
import io.hiki.core.markdown.BracketNesting
import kotlinx.coroutines.flow.distinctUntilChanged

/*
 * The code field (hiki/docs/ui-code-field.md): the app's one editor for formula and query text. Every place that takes
 * code goes through it: the type editor's computed formula, the database settings' Edit as text, the footer's
 * Custom…, inline formulas. It knows nothing about the language: tokens, diagnostics, suggestions and type labels come
 * from a [HikiLanguage]; the look comes from [HikiCodeFieldDefaults].
 *
 * Built on BasicTextField: colours from the tokens through an output transformation (colour only, so widths never
 * change), the error underline drawn from the text layout, the suggestions menu in a popup that never takes focus,
 * anchored at the caret.
 */

/** Code shows every character as typed: no ligatures (`==` stays two characters; ui-code-field.md "Read-only"). */
const val NoLigatures = "liga 0, calt 0"

/** Test tag of the code field's text field. */
const val CODE_FIELD_TAG = "code-field"

/** Test tag of the suggestions menu. */
const val CODE_SUGGESTIONS_TAG = "code-suggestions"

/**
 * The code field's state: the text ([textFieldState], with its own undo), the last [analysis], and the open
 * suggestions. Setting the text with [setText] re-analyses without calling `onChange`.
 */
@Stable
class HikiCodeFieldState(initialText: String = "") {
    val textFieldState = TextFieldState(initialText)

    /** The last `analyze` result. */
    var analysis: Analysis by mutableStateOf(EmptyAnalysis)
        private set

    /** The open suggestions, or null. */
    var completion: Completion? by mutableStateOf(null)
        private set

    /** The keyboard-highlighted suggestion. */
    var highlighted: Int by mutableIntStateOf(0)
        internal set

    internal var language: HikiLanguage? = null
    internal var context: LangContext? = null

    /** A text set by [setText]: its change notification is not an edit. */
    internal var silentText: String? = null

    val text: String get() = textFieldState.text.toString()

    val isMenuOpen: Boolean get() = completion != null

    /** Replaces the text (caret at the end) and re-analyses, without `onChange`. */
    fun setText(value: String) {
        silentText = value
        textFieldState.setTextAndPlaceCursorAtEnd(value)
        refresh()
    }

    /** Re-analyses (e.g. after the context changed). */
    fun refresh() {
        val currentLanguage = language
        val currentContext = context
        analysis = if (currentLanguage == null || currentContext == null) EmptyAnalysis else currentLanguage.analyze(text, currentContext)
    }

    /** Sets the context (e.g. the host page changed) and re-analyses. */
    fun setContext(newContext: LangContext) {
        context = newContext
        refresh()
    }

    /**
     * Inserts [insertion] at the caret, or replaces `[from, to)`, through the text field's own edit history (Ctrl+Z inside
     * the field undoes it). Used by the Functions sheet.
     */
    fun insert(insertion: String, from: Int? = null, to: Int? = null) {
        val selection = textFieldState.selection
        val start = (from ?: selection.min).coerceIn(0, textFieldState.text.length)
        val end = (to ?: selection.max).coerceIn(start, textFieldState.text.length)
        textFieldState.edit {
            replace(start, end, insertion)
            this.selection = TextRange(start + insertion.length)
        }
    }

    /** Opens the suggestions at the caret now ([manual]: Ctrl+Space, anywhere). */
    fun suggest(manual: Boolean) {
        val currentLanguage = language ?: return
        val currentContext = context ?: return
        val result = currentLanguage.complete(text, textFieldState.selection.start, currentContext, manual)
        completion = result?.takeIf { it.items.isNotEmpty() }
        highlighted = 0
    }

    /** Closes the suggestions. */
    fun closeMenu() {
        completion = null
    }

    /** Moves the highlight by [step], wrapping. */
    internal fun moveHighlight(step: Int) {
        val items = completion?.items ?: return
        highlighted = ((highlighted + step) % items.size + items.size) % items.size
    }

    /**
     * Accepts [item]: replaces the completion's range with its insert; an insert ending in `(` skips its `(` when one
     * already follows; after an insert ending in a symbol (`this.`, `where(`) the suggestions open again.
     */
    fun accept(item: CompletionItem) {
        val current = completion ?: return
        completion = null
        val textNow = text
        var insertion = item.insert
        val from = current.range.start.coerceIn(0, textNow.length)
        var end = current.range.end.coerceIn(from, textNow.length)
        if (insertion.endsWith("(") && textNow.getOrNull(end) == '(') {
            insertion = insertion.dropLast(1)
            end += 1
            textFieldState.edit {
                replace(from, end - 1, insertion)
                selection = TextRange(from + insertion.length + 1)
            }
        } else {
            insert(insertion, from, end)
        }
        val last = item.insert.lastOrNull()
        if (last != null && !last.isLetterOrDigit() && last != ' ' && last != ')') suggest(manual = false)
    }
}

/** Remembers a [HikiCodeFieldState] starting with [initialText]. */
@Composable
fun rememberHikiCodeFieldState(initialText: String = ""): HikiCodeFieldState = remember { HikiCodeFieldState(initialText) }

/**
 * The code field (ui-code-field.md "Component API"). [multiline] false: one logical line (Enter submits, pasted
 * newlines become spaces), still wrapping visually. [minLines]: the minimum height in lines (default 4 / 1).
 * [preview]: the caller's live preview after "Returns". [onChange] runs after every edit (the caller decides whether to
 * apply); [onSubmit] on Ctrl/Cmd+Enter (and Enter when single-line), by default leaving the field; [onEscape] on Esc
 * with no suggestions open, after leaving the field (the field consumes that Esc: leaving and closing are two presses,
 * proposed in ui-databases.md "Keyboard and Esc").
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HikiCodeField(
    state: HikiCodeFieldState,
    language: HikiLanguage,
    context: LangContext,
    modifier: Modifier = Modifier,
    multiline: Boolean = true,
    minLines: Int = if (multiline) 4 else 1,
    label: String? = null,
    placeholder: String? = null,
    accessibilityLabel: String? = label,
    showResultType: Boolean = true,
    errorNote: String? = null,
    autofocus: Boolean = false,
    focusRequester: FocusRequester = remember { FocusRequester() },
    preview: (@Composable (Analysis) -> Unit)? = null,
    onChange: (String, Analysis) -> Unit = { _, _ -> },
    onSubmit: ((String, Analysis) -> Unit)? = null,
    onEscape: (() -> Unit)? = null,
    onFocusChange: (Boolean) -> Unit = {},
    colors: HikiCodeFieldColors = HikiCodeFieldDefaults.colors(),
    metrics: HikiCodeFieldMetrics = HikiCodeFieldDefaults.metrics,
) {
    state.language = language
    if (state.context != context) state.setContext(context)
    val focusManager = LocalFocusManager.current
    val currentOnChange by rememberUpdatedState(onChange)
    val currentOnSubmit by rememberUpdatedState(onSubmit)
    val currentOnEscape by rememberUpdatedState(onEscape)
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    val hovered by interactionSource.collectIsHoveredAsState()
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }

    // Every edit: re-analyse, tell the caller, and open or close the suggestions (typing a name, `.`, `(`).
    LaunchedEffect(state) {
        state.refresh()
        var previousText = state.text
        snapshotFlow { state.textFieldState.text.toString() to state.textFieldState.selection }
            .distinctUntilChanged()
            .collect { (text, selection) ->
                if (text != previousText) {
                    val grew = text.length > previousText.length
                    previousText = text
                    state.refresh()
                    if (state.silentText == text) {
                        state.silentText = null
                        state.closeMenu()
                        return@collect
                    }
                    currentOnChange(text, state.analysis)
                    val typed = text.getOrNull(selection.start - 1)
                    val suggests = grew && selection.collapsed && typed != null && (typed.isLetterOrDigit() || typed == '_' || typed == '.' || typed == '(')
                    if (suggests) state.suggest(manual = false) else state.closeMenu()
                } else if (state.isMenuOpen) {
                    // A click in the field (menu open) re-suggests at the new caret.
                    state.suggest(manual = false)
                }
            }
    }
    LaunchedEffect(autofocus) { if (autofocus) focusRequester.requestFocus() }

    fun leaveField() {
        state.closeMenu()
        focusManager.clearFocus()
    }

    fun handleKey(event: KeyEvent): Boolean {
        if (event.type != KeyEventType.KeyDown) return false
        val command = event.isCtrlPressed || event.isMetaPressed
        val completion = state.completion
        if (completion != null) {
            when (event.key) {
                Key.DirectionDown -> { state.moveHighlight(1); return true }
                Key.DirectionUp -> { state.moveHighlight(-1); return true }
                Key.Enter, Key.NumPadEnter, Key.Tab -> if (!command) {
                    completion.items.getOrNull(state.highlighted)?.let(state::accept)
                    return true
                }
                Key.Escape -> { state.closeMenu(); return true }
                Key.DirectionLeft, Key.DirectionRight, Key.MoveHome, Key.MoveEnd -> state.closeMenu()
                else -> Unit
            }
        }
        return when {
            event.key == Key.Spacebar && event.isCtrlPressed -> { state.suggest(manual = true); true }
            (event.key == Key.Enter || event.key == Key.NumPadEnter) && (command || !multiline) -> {
                val submit = currentOnSubmit
                if (submit != null) submit(state.text, state.analysis) else leaveField()
                true
            }
            event.key == Key.Escape -> {
                leaveField()
                currentOnEscape?.invoke()
                true
            }
            else -> false
        }
    }

    val error = state.analysis.error
    val invalid = error != null
    val monospace = HikiFonts.monospace
    val textStyle = TextStyle(fontFamily = monospace, fontSize = metrics.fontSize, lineHeight = metrics.lineHeight, color = colors.text, fontFeatureSettings = NoLigatures)
    val labelStyle = MaterialTheme.typography.bodySmall.copy(
        fontSize = metrics.labelFontSize,
        lineHeight = metrics.labelLineHeight,
        letterSpacing = metrics.labelTracking,
    )
    val indicatorColor = when {
        invalid -> colors.error
        focused -> colors.focusedIndicator
        else -> colors.indicator
    }
    val indicatorWidth = if (focused || invalid) metrics.focusedIndicator else metrics.indicator
    val density = LocalDensity.current
    // One transformation for the field's lifetime: BasicTextField keys its transformed state, text layout and selection
    // state (with the pointer gesture in progress) on it, so a new one per recomposition (hover, focus) dropped every
    // press-and-drag, double- and triple-click and shift-click. The language, context and colours are read as state
    // inside it, so the text field's derived output state re-colours when they change.
    val currentLanguage = rememberUpdatedState(language)
    val currentContext = rememberUpdatedState(context)
    val currentColors = rememberUpdatedState(colors)
    val outputTransformation = remember {
        OutputTransformation {
            val source = toString()
            val tokenColors = currentColors.value
            val tokens = currentLanguage.value.tokenize(source, currentContext.value)
            for (token in tokens) {
                val from = token.range.start.coerceIn(0, length)
                val to = token.range.end.coerceIn(from, length)
                if (to > from) addStyle(SpanStyle(color = tokenColors.of(token.kind)), from, to)
            }
            styleBrackets(source, tokens, tokenColors) { style, from, to -> addStyle(style, from, to) }
        }
    }
    val inputTransformation = remember(multiline, language) {
        if (multiline) {
            val autoIndent = AutoIndent(language.syntax)
            InputTransformation {
                // Auto-indent (ui-code-field.md "Multi-line editing"): one typed character, in the same edit (one undo).
                if (changes.changeCount != 1) return@InputTransformation
                val range = changes.getRange(0)
                val deleted = changes.getOriginalRange(0)
                // Backspace (one character before a collapsed caret) with only indent to its left: joins the lines.
                if (range.length == 0 && deleted.length == 1 && originalSelection.collapsed && originalSelection.start == deleted.end) {
                    val edit = autoIndent.backspace(originalText.toString(), deleted.end) ?: return@InputTransformation
                    revertAllChanges()
                    replace(edit.start, edit.end, edit.replacement)
                    selection = TextRange(edit.caret)
                    return@InputTransformation
                }
                if (range.length != 1) return@InputTransformation
                val text = toString()
                val edit = if (text[range.start] == '\n') autoIndent.afterLineBreak(text, range.start) else autoIndent.afterTyped(text, range.start)
                if (edit != null) {
                    replace(edit.start, edit.end, edit.replacement)
                    selection = TextRange(edit.caret)
                }
            }
        } else {
            InputTransformation {
                // One logical line: pasted line breaks become spaces.
                val current = toString()
                if (current.contains('\n')) {
                    val selectionBefore = selection
                    replace(0, length, current.replace('\n', ' '))
                    selection = selectionBefore
                }
            }
        }
    }

    val verticalPadding = if (multiline) metrics.verticalPadding else metrics.singleLineVerticalPadding
    val textTop = if (label != null) metrics.labelledTextTop else verticalPadding
    val textBottom = if (label != null && !multiline) metrics.labelledSingleLineBottom else verticalPadding
    val textStart = if (label != null) metrics.labelledTextStart else metrics.startPadding
    val minHeight = metrics.lineHeightDp * minLines + textTop + textBottom

    Column(modifier) {
        Box(
            Modifier
                .fillMaxWidth()
                .heightIn(min = minHeight)
                .background(if (hovered && !focused) colors.containerHover else colors.container, HikiCodeFieldDefaults.shape)
                .hoverable(interactionSource)
                .drawBehind {
                    val stroke = indicatorWidth.toPx()
                    drawRect(indicatorColor, topLeft = Offset(0f, size.height - stroke), size = size.copy(height = stroke))
                },
        ) {
            if (label != null) {
                Text(
                    label,
                    style = labelStyle,
                    color = when {
                        invalid -> colors.error
                        focused -> colors.focusedLabel
                        else -> colors.label
                    },
                    modifier = Modifier.padding(start = metrics.labelStart, top = metrics.labelTop),
                )
            }
            Box(Modifier.fillMaxWidth().padding(start = textStart, end = metrics.endPadding, top = textTop, bottom = textBottom)) {
                if (state.textFieldState.text.isEmpty() && placeholder != null) {
                    Text(placeholder, style = textStyle.copy(color = colors.placeholder), maxLines = if (multiline) Int.MAX_VALUE else 1)
                }
                CompositionLocalProvider(LocalTextSelectionColors provides TextSelectionColors(colors.caret, colors.selection)) {
                    BasicTextField(
                        state = state.textFieldState,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag(CODE_FIELD_TAG)
                            .semantics { if (accessibilityLabel != null) contentDescription = accessibilityLabel }
                            .focusRequester(focusRequester)
                            .onFocusChanged { focusState ->
                                if (!focusState.isFocused) state.closeMenu()
                                onFocusChange(focusState.isFocused)
                            }
                            .onPreviewKeyEvent(::handleKey)
                            .drawWithContent {
                                drawContent()
                                val currentLayout = layout
                                if (error != null && currentLayout != null) {
                                    drawErrorUnderline(currentLayout, error, colors.error, metrics.errorUnderline.toPx(), metrics.errorUnderlineOffset.toPx())
                                }
                            },
                        textStyle = textStyle,
                        lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = 1),
                        inputTransformation = inputTransformation,
                        outputTransformation = outputTransformation,
                        cursorBrush = SolidColor(if (invalid) colors.error else colors.caret),
                        interactionSource = interactionSource,
                        onTextLayout = { getResult ->
                            val result = getResult()
                            // Only a different layout is news (every pass gives a new object).
                            if (result != null && (result.layoutInput != layout?.layoutInput || result.size != layout?.size)) layout = result
                        },
                    )
                }
                val completion = state.completion
                val currentLayout = layout
                if (completion != null && focused && currentLayout != null) {
                    val caret = state.textFieldState.selection.start.coerceIn(0, currentLayout.layoutInput.text.length)
                    val caretRect = currentLayout.getCursorRect(caret)
                    CodeSuggestionsMenu(state, completion, caretRect, colors, metrics)
                }
            }
        }
        val warning = state.analysis.diagnostics.firstOrNull { it.severity == Severity.Warning }.takeIf { error == null }
        if (warning != null) {
            // A warning (D2.3: "this page has no …"): the message in the status colour, no red indicator.
            Spacer(Modifier.height(metrics.spacing))
            Row(
                Modifier.fillMaxWidth().padding(start = metrics.errorStart, end = metrics.errorEnd),
                verticalAlignment = Alignment.Top,
            ) {
                Icon(DatabaseSymbols.Warning, contentDescription = null, tint = colors.status, modifier = Modifier.size(metrics.errorIcon))
                Spacer(Modifier.width(metrics.errorIconGap))
                Text(warning.message, style = MaterialTheme.typography.bodySmall.copy(fontSize = metrics.errorFontSize, lineHeight = metrics.errorLineHeight), color = colors.status)
            }
        }
        if (error != null) {
            Spacer(Modifier.height(metrics.spacing))
            Row(
                Modifier.fillMaxWidth().padding(start = metrics.errorStart, end = metrics.errorEnd),
                verticalAlignment = Alignment.Top,
            ) {
                Icon(DatabaseSymbols.Error, contentDescription = null, tint = colors.error, modifier = Modifier.size(metrics.errorIcon))
                Spacer(Modifier.width(metrics.errorIconGap))
                val errorStyle = MaterialTheme.typography.bodySmall.copy(fontSize = metrics.errorFontSize, lineHeight = metrics.errorLineHeight)
                Text(
                    buildAnnotatedString {
                        withStyle(SpanStyle(color = colors.error)) { append(error.message) }
                        if (errorNote != null) withStyle(SpanStyle(color = colors.errorNote)) { append(" "); append(errorNote) }
                    },
                    style = errorStyle,
                )
            }
        }
        if (showResultType || preview != null) {
            Spacer(Modifier.height(metrics.spacing + if (multiline) metrics.statusTop else metrics.statusSingleLineTop))
            val statusStyle = MaterialTheme.typography.bodyMedium.copy(
                fontSize = if (multiline) metrics.statusFontSize else metrics.statusSingleLineFontSize,
                lineHeight = metrics.statusLineHeight,
                color = colors.status,
            )
            FlowRow(
                Modifier.fillMaxWidth().padding(start = metrics.startPadding),
                horizontalArrangement = Arrangement.spacedBy(metrics.statusRowGap),
                verticalArrangement = Arrangement.spacedBy(metrics.statusGap),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                if (showResultType) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Returns", style = statusStyle)
                        Spacer(Modifier.width(metrics.chipGap))
                        ResultTypeChip(state.analysis.resultType?.let { language.typeLabel(it, context.schema) } ?: "—", colors, metrics)
                    }
                }
                if (preview != null) {
                    CompositionLocalProvider(androidx.compose.material3.LocalTextStyle provides statusStyle) { preview(state.analysis) }
                }
            }
        }
    }
}

/** The status line's result chip: 24 dp, 8 dp padding, 6 dp corners, 12 sp medium 0.5 tracking. */
@Composable
private fun ResultTypeChip(label: String, colors: HikiCodeFieldColors, metrics: HikiCodeFieldMetrics) {
    Box(
        Modifier
            .height(metrics.chipHeight)
            .background(colors.resultChip, RoundedCornerShape(metrics.chipCorner))
            .padding(horizontal = metrics.chipPadding),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelMedium.copy(fontSize = metrics.chipFontSize, letterSpacing = metrics.chipTracking, fontWeight = FontWeight.Medium),
            color = colors.onResultChip,
            maxLines = 1,
        )
    }
}

/** The wavy error underline under `[from, to)`; at the end of the text a small hook mark. */
private fun DrawScope.drawErrorUnderline(layout: TextLayoutResult, error: Diagnostic, color: Color, strokeWidth: Float, offset: Float) {
    val textLength = layout.layoutInput.text.length
    val from = error.range.start.coerceIn(0, textLength)
    val to = error.range.end.coerceIn(from, textLength)
    val amplitude = strokeWidth
    val wavelength = strokeWidth * 4f
    fun wave(startX: Float, endX: Float, baseline: Float) {
        if (endX - startX < 1f) return
        val path = Path()
        val y = baseline + offset
        path.moveTo(startX, y)
        var x = startX
        var up = true
        while (x < endX) {
            val next = minOf(x + wavelength / 2f, endX)
            path.quadraticTo((x + next) / 2f, if (up) y - amplitude * 2f else y + amplitude * 2f, next, y)
            x = next
            up = !up
        }
        drawPath(path, color, style = Stroke(width = strokeWidth))
    }
    if (from == to) {
        val caret = layout.getCursorRect(from)
        val line = layout.getLineForOffset(from)
        wave(caret.left, caret.left + wavelength * 2f, layout.getLineBaseline(line))
        return
    }
    val firstLine = layout.getLineForOffset(from)
    val lastLine = layout.getLineForOffset((to - 1).coerceAtLeast(from))
    for (line in firstLine..lastLine) {
        val startX = if (line == firstLine) layout.getHorizontalPosition(from, true) else layout.getLineLeft(line)
        val endX = if (line == lastLine) layout.getHorizontalPosition(to, true) else layout.getLineRight(line)
        wave(minOf(startX, endX), maxOf(startX, endX), layout.getLineBaseline(line))
    }
}

/**
 * The suggestions menu (ui-code-field.md "Suggestions menu"): the vibrant menu look, anchored at the caret (its start
 * 16 dp left of the caret, 6 dp below the line; above when there is no room; kept 8 dp inside the window). It never
 * takes the focus: the field keeps it, and its keys move the highlight.
 */
@Composable
private fun CodeSuggestionsMenu(
    state: HikiCodeFieldState,
    completion: Completion,
    caretRect: Rect,
    colors: HikiCodeFieldColors,
    metrics: HikiCodeFieldMetrics,
) {
    val density = LocalDensity.current
    val provider = remember(caretRect, density) {
        with(density) {
            CaretPositionProvider(
                caretRect = caretRect,
                startShift = metrics.menuStartFromCaret.roundToPx(),
                gap = metrics.menuBelowLine.roundToPx(),
                margin = metrics.menuWindowMargin.roundToPx(),
            )
        }
    }
    val reducedMotion = LocalReducedMotion.current
    val appear = remember { Animatable(if (reducedMotion) 1f else 0f) }
    LaunchedEffect(Unit) { if (!reducedMotion) appear.animateTo(1f, tween(150)) }
    Popup(popupPositionProvider = provider, properties = PopupProperties(focusable = false)) {
        androidx.compose.foundation.layout.BoxWithConstraints {
            val windowCap = maxHeight * metrics.menuMaxHeightFraction
            val maxMenuHeight = if (maxHeight == Dp.Infinity) metrics.menuMaxHeight else minOf(metrics.menuMaxHeight, windowCap)
            Column(
                Modifier
                    .testTag(CODE_SUGGESTIONS_TAG)
                    .graphicsLayer {
                        val scale = 0.92f + 0.08f * appear.value
                        scaleX = scale
                        scaleY = scale
                        alpha = appear.value
                        transformOrigin = androidx.compose.ui.graphics.TransformOrigin(0f, 0f)
                    }
                    .widthIn(min = metrics.menuMinWidth, max = metrics.menuMaxWidth)
                    .width(androidx.compose.foundation.layout.IntrinsicSize.Max)
                    .heightIn(max = maxMenuHeight)
                    .verticalScroll(rememberScrollState())
                    .padding(4.dp),
                verticalArrangement = Arrangement.spacedBy(metrics.menuGroupGap),
            ) {
                val sections = completion.items.withIndex().groupBy { it.value.section }.toList()
                sections.forEachIndexed { sectionIndex, (section, indexedItems) ->
                    val first = sectionIndex == 0
                    val last = sectionIndex == sections.lastIndex
                    val outer = metrics.menuOuterCorner
                    val inner = metrics.menuInnerCorner
                    Surface(
                        shape = RoundedCornerShape(
                            topStart = if (first) outer else inner,
                            topEnd = if (first) outer else inner,
                            bottomStart = if (last) outer else inner,
                            bottomEnd = if (last) outer else inner,
                        ),
                        color = colors.menuContainer,
                        contentColor = colors.menuContent,
                        shadowElevation = metrics.menuElevation,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(horizontal = metrics.menuGroupHorizontalPadding, vertical = metrics.menuGroupVerticalPadding)) {
                            Text(
                                section,
                                style = MaterialTheme.typography.labelMedium.copy(
                                    fontSize = metrics.sectionFontSize,
                                    lineHeight = metrics.sectionLineHeight,
                                    letterSpacing = metrics.sectionTracking,
                                    fontWeight = FontWeight.Medium,
                                ),
                                color = colors.menuContent.copy(alpha = metrics.sectionAlpha),
                                modifier = Modifier.padding(
                                    start = metrics.sectionPaddingHorizontal - metrics.menuGroupHorizontalPadding,
                                    end = metrics.sectionPaddingHorizontal - metrics.menuGroupHorizontalPadding,
                                    top = metrics.sectionPaddingTop - metrics.menuGroupVerticalPadding,
                                    bottom = metrics.sectionPaddingBottom,
                                ),
                            )
                            indexedItems.forEachIndexed { position, (index, item) ->
                                val isLast = position == indexedItems.lastIndex
                                SuggestionRow(
                                    item = item,
                                    prefix = completion.prefix,
                                    active = index == state.highlighted,
                                    bottomCorner = if (isLast) metrics.itemEndCorner else metrics.itemCorner,
                                    colors = colors,
                                    metrics = metrics,
                                    onHover = { state.highlighted = index },
                                    onPick = { state.accept(item) },
                                )
                                if (!isLast) Spacer(Modifier.height(2.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SuggestionRow(
    item: CompletionItem,
    prefix: String,
    active: Boolean,
    bottomCorner: Dp,
    colors: HikiCodeFieldColors,
    metrics: HikiCodeFieldMetrics,
    onHover: () -> Unit,
    onPick: () -> Unit,
) {
    val currentOnPick by rememberUpdatedState(onPick)
    val currentOnHover by rememberUpdatedState(onHover)
    val shape = RoundedCornerShape(topStart = metrics.itemCorner, topEnd = metrics.itemCorner, bottomStart = bottomCorner, bottomEnd = bottomCorner)
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = metrics.itemMinHeight)
            .background(if (active) colors.menuContent.copy(alpha = metrics.itemActiveAlpha) else Color.Transparent, shape)
            .pointerInput(item) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        when (event.type) {
                            PointerEventType.Enter, PointerEventType.Move -> currentOnHover()
                            PointerEventType.Release -> {
                                event.changes.forEach { it.consume() }
                                currentOnPick()
                            }
                            else -> Unit
                        }
                    }
                }
            }
            .padding(horizontal = metrics.itemHorizontalPadding - metrics.menuGroupHorizontalPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(metrics.itemGap),
    ) {
        Icon(suggestionIcon(item.icon), contentDescription = null, tint = colors.menuContent, modifier = Modifier.size(metrics.itemIcon))
        Text(
            highlightedLabel(item, prefix),
            style = TextStyle(fontFamily = HikiFonts.monospace, fontSize = metrics.itemFontSize, color = colors.menuContent, fontFeatureSettings = NoLigatures),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        if (item.detail.isNotEmpty()) {
            Text(
                item.detail,
                style = MaterialTheme.typography.bodySmall.copy(fontSize = metrics.detailFontSize),
                color = colors.menuContent.copy(alpha = metrics.detailAlpha),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.widthIn(max = metrics.detailMaxWidth),
            )
        }
    }
}

/** The label with the typed prefix bold (where the label starts with it, else where it first contains it). */
private fun highlightedLabel(item: CompletionItem, prefix: String): AnnotatedString = buildAnnotatedString {
    val label = item.label
    val at = if (prefix.isEmpty()) -1 else label.indexOf(prefix, ignoreCase = true)
    if (at < 0) {
        append(label)
        return@buildAnnotatedString
    }
    append(label.substring(0, at))
    withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(label.substring(at, at + prefix.length)) }
    append(label.substring(at + prefix.length))
}

/** The icon of a suggestion: D3 names Material Symbols (`function`, `numbers`, …); a type's own icon key otherwise. */
private fun suggestionIcon(key: String) = when (key) {
    "function" -> DatabaseSymbols.Function
    "sort" -> DatabaseSymbols.SwapVert
    "code" -> DatabaseSymbols.Code
    "description" -> io.hiki.app.icons.PropertySymbols.Description
    "table_rows" -> DatabaseSymbols.TableRows
    "label" -> DatabaseSymbols.DataObject
    "subdirectory_arrow_right" -> DatabaseSymbols.SubdirectoryArrowRight
    "title" -> DatabaseSymbols.Title
    "sell" -> DatabaseSymbols.Sell
    "fingerprint" -> DatabaseSymbols.Tag
    "notes" -> DatabaseSymbols.Notes
    "numbers" -> DatabaseSymbols.Numbers
    "check_box" -> DatabaseSymbols.CheckBox
    "calendar_today" -> DatabaseSymbols.CalendarToday
    "schedule" -> DatabaseSymbols.Schedule
    "list" -> DatabaseSymbols.List
    "format_list_bulleted" -> io.hiki.app.icons.PropertySymbols.FormatListBulleted
    "folder" -> DatabaseSymbols.DataObject
    else -> typeIcon(key)
}

/** Places the menu at the caret: start 16 dp left of it, 6 dp below its line, flipped above, kept inside the window. */
private class CaretPositionProvider(
    private val caretRect: Rect,
    private val startShift: Int,
    private val gap: Int,
    private val margin: Int,
) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
        val caretX = anchorBounds.left + caretRect.left.toInt()
        val below = anchorBounds.top + caretRect.bottom.toInt() + gap
        val above = anchorBounds.top + caretRect.top.toInt() - gap - popupContentSize.height
        val y = if (below + popupContentSize.height <= windowSize.height - margin || above < margin) below else above
        val x = (caretX - startShift).coerceIn(margin, (windowSize.width - popupContentSize.width - margin).coerceAtLeast(margin))
        return IntOffset(x, y.coerceAtLeast(margin))
    }
}

/**
 * Read-only highlighted code (ui-code-field.md `highlight`): the same font, size and colours as the field, wrapping.
 * [fontSize] / [lineHeight] default to the field's; the formula popover uses 12.5 / 19 sp.
 */
@Composable
fun HikiCode(
    text: String,
    language: HikiLanguage,
    context: LangContext,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = HikiCodeFieldDefaults.metrics.fontSize,
    lineHeight: TextUnit = HikiCodeFieldDefaults.metrics.lineHeight,
    colors: HikiCodeFieldColors = HikiCodeFieldDefaults.colors(),
    errors: List<Diagnostic> = emptyList(),
) {
    val annotated = remember(text, language, context, colors) { highlight(text, language, context, colors) }
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    val error = errors.firstOrNull()
    Text(
        annotated,
        style = TextStyle(fontFamily = HikiFonts.monospace, fontSize = fontSize, lineHeight = lineHeight, color = colors.text, fontFeatureSettings = NoLigatures),
        onTextLayout = { layout = it },
        modifier = modifier.drawWithContent {
            drawContent()
            val currentLayout = layout
            if (error != null && currentLayout != null) drawErrorUnderline(currentLayout, error, colors.error, 1.5.dp.toPx(), 4.dp.toPx())
        },
    )
}

/** The coloured text of [text] (the static `highlight`). */
fun highlight(text: String, language: HikiLanguage, context: LangContext, colors: HikiCodeFieldColors): AnnotatedString =
    buildAnnotatedString {
        append(text)
        val tokens = language.tokenize(text, context)
        for (token in tokens) {
            val from = token.range.start.coerceIn(0, text.length)
            val to = token.range.end.coerceIn(from, text.length)
            if (to > from) addStyle(SpanStyle(color = colors.of(token.kind)), from, to)
        }
        styleBrackets(text, tokens, colors) { style, from, to -> addStyle(style, from, to) }
    }

/**
 * Depth-coloured brackets (ui-code-field.md "Look"): the `( ) [ ] { }` punctuation tokens of [source] (never those in
 * text or comments) paired by shape, each pair in [HikiCodeFieldColors.bracket] of its depth, unmatched in `error`.
 */
internal fun styleBrackets(source: String, tokens: List<Token>, colors: HikiCodeFieldColors, addStyle: (SpanStyle, Int, Int) -> Unit) {
    val brackets = tokens.filter { token ->
        token.kind == TokenKind.Punctuation && token.range.end == token.range.start + 1 && token.range.start in source.indices &&
            source[token.range.start] in BRACKET_CHARACTERS
    }
    if (brackets.isEmpty()) return
    val marks = brackets.map { token ->
        val shape = BRACKET_CHARACTERS.indexOf(source[token.range.start])
        BracketNesting.Mark(opening = shape < 3, group = shape % 3)
    }
    val depths = BracketNesting.depths(marks)
    for ((index, token) in brackets.withIndex()) {
        addStyle(SpanStyle(color = colors.bracket(depths[index])), token.range.start, token.range.end)
    }
}

/** Openers then closers, in the same shape order. */
private const val BRACKET_CHARACTERS = "([{)]}"
