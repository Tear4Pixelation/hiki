package io.hiki.app.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hiki.app.icons.EditorSymbols
import io.hiki.app.icons.SearchSymbols
import io.hiki.app.platform.writeClipboardText
import io.hiki.app.properties.SmallIconButton
import io.hiki.core.markdown.BlockKind
import io.hiki.core.markdown.BlockSyntax
import io.hiki.core.markdown.TextRange
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/*
 * A code block's header and code segment (docs/editor.md §1, "Code block header"): a header segment (language, copy button) above the
 * code segment, a segmented container like the app's other segmented groups — 2 dp apart, 4 dp inner corners, 20 dp
 * outer corners (M3 Expressive "large increased", concentric with the 32 dp round copy button 4 dp inside the header).
 * The code on `surfaceContainer`, the header one step up on `surfaceContainerHigh` (as the database grid's header row
 * sits a step above its rows).
 */

/** The frame's outer corners: M3 Expressive large-increased (20 dp) = the copy button's 16 dp radius + its 4 dp inset. */
internal val CodeBlockOuterCorner = 20.dp

/**
 * The outer corners of a code or math block inside [calloutDepth] callouts, concentric with the callout's own corners
 * (docs/callouts.md §3): [outermost] outside any callout, 8 dp in a top-level callout, 4 dp deeper.
 */
internal fun nestedBlockCorner(calloutDepth: Int, outermost: Dp): Dp = when {
    calloutDepth <= 0 -> outermost
    calloutDepth == 1 -> 8.dp
    else -> 4.dp
}

/** How many callouts enclose block [index] (quotes do not count: they have no box). */
internal fun PageEditorState.calloutDepth(index: Int): Int =
    containerStructure.getOrNull(index).orEmpty().count { container -> container.isCallout }

/** Where the header meets the code (the segmented style's inner corners). */
internal val CodeBlockInnerCorner = 4.dp

/** Between the header and the code segment. */
internal val CodeBlockSegmentGap = 2.dp

/** The header: the copy button (32 dp) with 4 dp around it. */
internal val CodeHeaderHeight = 40.dp

/** The copy button: M3 Expressive extra-small icon button (32 dp container, 20 dp icon), 4 dp from the header's end. */
private val CopyButtonSize = 32.dp
private val CopyIconSize = 20.dp
private val CopyButtonInset = 4.dp

/** How long the copy button shows its check after copying. */
private const val COPIED_FEEDBACK_MILLIS = 1500L

/** Where the code starts in its segment; the header's language starts at the same inset, so the two align. */
private val CodeTextInset = 16.dp

/** The code segment's padding. */
internal val CodeBodyPadding = PaddingValues(horizontal = CodeTextInset, vertical = 12.dp)

private fun headerShape(outerCorner: Dp) = RoundedCornerShape(
    topStart = outerCorner,
    topEnd = outerCorner,
    bottomStart = minOf(CodeBlockInnerCorner, outerCorner),
    bottomEnd = minOf(CodeBlockInnerCorner, outerCorner),
)

private fun bodyShape(outerCorner: Dp) = RoundedCornerShape(
    topStart = minOf(CodeBlockInnerCorner, outerCorner),
    topEnd = minOf(CodeBlockInnerCorner, outerCorner),
    bottomStart = outerCorner,
    bottomEnd = outerCorner,
)

/**
 * The code of [text] when it is a code block whose opening fence line is complete (has its line break): the raw range
 * between the fences, which the active field shows alone (the fences hidden, the language in the header). Null for
 * anything else, including a fence still being typed (```` ```kot ````) and database blocks.
 */
internal fun codeContentRange(text: String): TextRange? {
    if (!text.startsWith(BlockSyntax.FENCE) || !text.contains('\n')) return null
    val syntax = BlockSyntax.of(text)
    if (syntax.kind != BlockKind.CodeBlock || syntax.isDatabase) return null
    return TextRange(syntax.prefixEnd, syntax.suffixStart)
}

/** The language label's style: the code font one step below the code (labelMedium metrics), muted. */
@Composable
private fun languageStyle(styles: MarkdownStyles): TextStyle =
    styles.textStyleFor(BlockKind.CodeBlock)
        .merge(MaterialTheme.typography.labelMedium.copy(fontFamily = null))
        .copy(color = styles.mutedTextColor, letterSpacing = 0.sp)

/**
 * A code block's header segment: its [language] content at the start, the copy button at the end, the 2 dp gap below.
 * [code] gives the text the copy button copies (the code only, no fences). The code segment below is
 * [codeBlockBody]; the two are siblings, not one wrapper, so the active field keeps its place in the composition when
 * the header appears (typing the opening fence's line break).
 */
@Composable
internal fun CodeBlockHeader(
    styles: MarkdownStyles,
    code: () -> String,
    modifier: Modifier = Modifier,
    outerCorner: Dp = CodeBlockOuterCorner,
    language: @Composable RowScope.() -> Unit,
) {
    Row(
        modifier
            .padding(bottom = CodeBlockSegmentGap)
            .fillMaxWidth()
            .height(CodeHeaderHeight)
            .background(styles.codeHeaderBackground, headerShape(outerCorner))
            .padding(start = CodeTextInset, end = CopyButtonInset),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) { language() }
        CopyCodeButton(code)
    }
}

/**
 * The code segment: below a [CodeBlockHeader] ([withHeader]) its top corners are the inner ones; alone (an active block
 * whose opening fence is still being typed, so it is visible in the field) all four are outer. Inside callouts
 * [outerCorner] is smaller ([nestedBlockCorner]).
 */
internal fun Modifier.codeBlockBody(styles: MarkdownStyles, withHeader: Boolean, outerCorner: Dp = CodeBlockOuterCorner): Modifier =
    background(styles.codeBlockBackground, if (withHeader) bodyShape(outerCorner) else RoundedCornerShape(outerCorner)).padding(CodeBodyPadding)

/** The code of a code block's [text] (what the copy button copies): between the fences, nothing while the fence is typed. */
internal fun codeOf(text: String): String = codeContentRange(text)?.let { range -> text.substring(range.start, range.end) } ?: ""

/** The info string of a code block's opening fence, as written (the language field edits it); empty without one. */
internal fun fenceInfoOf(text: String): String {
    val lineEnd = text.indexOf('\n')
    if (!text.startsWith(BlockSyntax.FENCE) || lineEnd < 0) return ""
    return text.substring(BlockSyntax.FENCE.length, lineEnd)
}

/** The inactive header's language: the fence's info string, or nothing. */
@Composable
internal fun RowScope.CodeLanguageLabel(language: String, styles: MarkdownStyles) {
    if (language.isNotEmpty()) Text(language, style = languageStyle(styles), maxLines = 1)
}

/**
 * The active header's language: a compact inline field bound to the fence's info string ([onChange] writes it). Enter,
 * Esc, ↓ and Tab go back to the code ([onLeave]); the code's Shift+Tab comes here (PageEditor).
 */
@Composable
internal fun RowScope.CodeLanguageField(
    language: String,
    styles: MarkdownStyles,
    focusRequester: FocusRequester,
    onChange: (String) -> Unit,
    onLeave: () -> Unit,
    onFocusChange: (Boolean) -> Unit = {},
) {
    var focused by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val style = languageStyle(styles).let { base -> if (focused) base.copy(color = styles.textColor) else base }
    // M3 filled-field indicator, compact: 1 dp outlineVariant, 2 dp primary while focused, just under the text.
    val indicatorColor = if (focused) colors.primary else colors.outlineVariant
    BasicTextField(
        value = language,
        onValueChange = onChange,
        singleLine = true,
        textStyle = style,
        cursorBrush = SolidColor(colors.primary),
        keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Done),
        modifier = Modifier
            .weight(1f, fill = false)
            .focusRequester(focusRequester)
            .onFocusChanged {
                focused = it.isFocused
                onFocusChange(it.isFocused)
            }
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                val leaves = event.key == Key.Enter || event.key == Key.NumPadEnter || event.key == Key.Escape ||
                    event.key == Key.DirectionDown || (event.key == Key.Tab && !event.isShiftPressed)
                if (leaves) onLeave()
                leaves
            }
            .testTag("code-language")
            .drawBehind {
                val thickness = (if (focused) 2.dp else 1.dp).toPx()
                val y = size.height + 2.dp.toPx()
                drawLine(indicatorColor, Offset(0f, y), Offset(size.width, y), strokeWidth = thickness)
            },
        decorationBox = { inner ->
            Box {
                if (language.isEmpty()) Text("Language", style = style.copy(color = styles.mutedTextColor.copy(alpha = 0.6f)), maxLines = 1)
                inner()
            }
        },
    )
}

/** The header's copy button: copies the code, then shows a check for a moment. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CopyCodeButton(code: () -> String) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    // Each copy restarts the check's timer.
    var copies by remember { mutableIntStateOf(0) }
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copies) {
        if (copies == 0) return@LaunchedEffect
        copied = true
        delay(COPIED_FEEDBACK_MILLIS)
        copied = false
    }
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
        tooltip = { PlainTooltip { Text(if (copied) "Copied" else "Copy code") } },
        state = rememberTooltipState(),
    ) {
        SmallIconButton(
            icon = if (copied) SearchSymbols.Check else EditorSymbols.ContentCopy,
            contentDescription = if (copied) "Copied" else "Copy code",
            onClick = {
                val text = code()
                scope.launch {
                    // A refused clipboard (no permission, no fallback) must never crash the editor.
                    val written = runCatching { writeClipboardText(clipboard, text) }.isSuccess
                    if (written) copies++
                }
            },
            size = CopyButtonSize,
            iconSize = CopyIconSize,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("copy-code"),
        )
    }
}
