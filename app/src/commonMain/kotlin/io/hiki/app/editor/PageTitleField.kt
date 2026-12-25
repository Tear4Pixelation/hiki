package io.hiki.app.editor

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldDecorator
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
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
import androidx.compose.ui.layout.LocalPinnableContainer
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import io.hiki.app.theme.withThemeFontFamily
import io.hiki.app.ui.menu.MenuAvoidLine
import io.hiki.app.ui.menu.TextFieldContextMenuArea

/**
 * Page title: 32 sp / 40 sp (M3 headlineLarge size) in Inter SemiBold (600). Regular read too light for
 * the page's main header next to the 14 sp medium sidebar; SemiBold gives clear hierarchy without the
 * heaviness of Bold (700) at this size.
 */
/** Test tag of the inline title field. */
const val PAGE_TITLE_TAG = "page-title"

internal val PageTitleTextStyle =TextStyle(fontSize = 32.sp, fontWeight = FontWeight.SemiBold, lineHeight = 40.sp)

/**
 * The page title's style in the font theme (ui-settings.md §2.1.1): the heading font at the "Page title" weight (Classic
 * and Default: 800), scaled like headings; [PageTitleTextStyle] in the interface font outside a theme.
 */
@Composable
internal fun pageTitleTextStyle(): TextStyle {
    val fonts = io.hiki.app.fonts.LocalThemeFonts.current ?: return PageTitleTextStyle.withThemeFontFamily()
    return fonts.headingStyle(PageTitleTextStyle, fonts.weights.pageTitle)
}

/** Whether the title field should take focus once it is composed (it may be scrolled out of the list). */
internal class TitleFocusWish {
    var wanted = false
    var attached = false
}

/**
 * The inline page title (docs/editor.md, "Page title"): [PageEditorState.titleField] drawn exactly like the
 * header's title text (same style, size and place, no field chrome), wrapping like it; "Untitled" in
 * `onSurfaceVariant` while empty. Enter and ↓ (on the last line) continue in the first block.
 */
@Composable
internal fun PageTitleField(
    editor: PageEditorState,
    focusRequester: FocusRequester,
    focusWish: TitleFocusWish,
    handleHistoryKey: (KeyEvent) -> Boolean?,
    /**
     * Drawn right after the title's last line, centred on it (the comments' 💬, docs/comments.md §2); kept inside the
     * field's width.
     */
    trailing: (@Composable () -> Unit)? = null,
) {
    if (trailing == null) {
        PageTitleFieldContent(editor, focusRequester, focusWish, handleHistoryKey, onLastLine = {})
        return
    }
    var lastLine by remember { mutableStateOf<androidx.compose.ui.geometry.Rect?>(null) }
    androidx.compose.ui.layout.Layout(
        content = {
            PageTitleFieldContent(editor, focusRequester, focusWish, handleHistoryKey, onLastLine = { lastLine = it })
            Box { trailing() }
        },
    ) { measurables, constraints ->
        val field = measurables[0].measure(constraints)
        val button = measurables[1].measure(constraints.copy(minWidth = 0, minHeight = 0))
        val line = lastLine
        val gap = 8.dp.roundToPx()
        val x = ((line?.right ?: 0f).toInt() + gap).coerceAtMost(field.width - button.width).coerceAtLeast(0)
        val y = line?.let { (it.top + (it.height - button.height) / 2).toInt() } ?: 0
        layout(field.width, field.height) {
            field.place(0, 0)
            button.place(x, y)
        }
    }
}

@Composable
private fun PageTitleFieldContent(
    editor: PageEditorState,
    focusRequester: FocusRequester,
    focusWish: TitleFocusWish,
    handleHistoryKey: (KeyEvent) -> Boolean?,
    onLastLine: (androidx.compose.ui.geometry.Rect) -> Unit,
) {
    val colorScheme = MaterialTheme.colorScheme
    val titleStyle = pageTitleTextStyle()
    val focusManager = LocalFocusManager.current
    // Keep the header composed while the title is scrolled out of view, so the field keeps focus and IME.
    val pinnableContainer = LocalPinnableContainer.current
    if (editor.titleFocused) {
        DisposableEffect(pinnableContainer) {
            val pinnedHandle = pinnableContainer?.pin()
            onDispose { pinnedHandle?.release() }
        }
    }
    // Synchronously while the field is attached (↑ from the first block may have to scroll the header back in first).
    DisposableEffect(Unit) {
        focusWish.attached = true
        if (focusWish.wanted) focusRequester.requestFocus()
        onDispose { focusWish.attached = false }
    }
    LaunchedEffect(editor) {
        snapshotFlow { editor.titleField.text.toString() }.collect { editor.syncFromTitleField() }
    }

    fun handleKey(event: KeyEvent): Boolean {
        if (event.type != KeyEventType.KeyDown) return false
        handleHistoryKey(event)?.let { return it }
        // A block is already being edited (Enter or ↓ just left the title; its field takes focus a frame later): the
        // keys are its input (titleInputTransformation forwards the text), not the title's commands.
        if (editor.activeBlockId != null) return false
        val plain = !event.isCtrlPressed && !event.isMetaPressed && !event.isAltPressed && !event.isShiftPressed
        return when {
            (event.key == Key.Enter || event.key == Key.NumPadEnter) && !event.isCtrlPressed && !event.isMetaPressed -> {
                editor.titleEnter()
                true
            }
            event.key == Key.DirectionDown && plain -> editor.titleDown()
            // Tab leaves the title for the header's chips ("+ Add type", …), Shift+Tab goes back; it never types a
            // tab (the title has none, docs/editor.md §11).
            event.key == Key.Tab && !event.isCtrlPressed && !event.isMetaPressed && !event.isAltPressed -> {
                focusManager.moveFocus(if (event.isShiftPressed) FocusDirection.Previous else FocusDirection.Next)
                true
            }
            else -> false
        }
    }

    // A focus requested while the field is first composed reaches it before BasicTextField collects its interactions:
    // the source hands that focus on, or the field would show no caret (FocusReplayingInteractionSource).
    val interactions = remember { FocusReplayingInteractionSource() }
    val placeholderColor = colorScheme.onSurfaceVariant
    // The field has no padding, so its text layout's coordinates are the area's (the caret for Shift+F10).
    val titleLayout = remember { arrayOfNulls<TextLayoutResult>(1) }
    val placeholderWidth = remember { floatArrayOf(0f) }
    val placedTitle = io.hiki.app.editor.spelling.rememberPlacedText(editor, io.hiki.core.find.FindUnitKey.Title)
    val spellMarks = io.hiki.app.editor.spelling.rememberSpellMarks(editor, io.hiki.core.find.FindUnitKey.Title)
    // The find bar's matches in the title (docs/ui-find-replace.md §4): fills behind, the current one's text in onTertiary.
    val findColors = findHighlightColors()
    val findHighlights = editor.findBar.highlightsIn(io.hiki.core.find.FindUnitKey.Title)
    val findOutput = remember(editor, findColors) {
        androidx.compose.foundation.text.input.OutputTransformation {
            val current = editor.findBar.highlightsIn(io.hiki.core.find.FindUnitKey.Title).firstOrNull { it.current } ?: return@OutputTransformation
            val start = current.raw.start.coerceIn(0, length)
            val end = current.raw.end.coerceIn(start, length)
            if (end > start) addStyle(androidx.compose.ui.text.SpanStyle(color = findColors.onCurrent), start, end)
        }
    }
    TextFieldContextMenuArea(
        state = editor.titleField,
        focusRequester = focusRequester,
        lineAt = { y ->
            titleLayout[0]?.let { layout ->
                val line = layout.getLineForVerticalPosition(y)
                MenuAvoidLine(layout.getLineTop(line), layout.getLineBottom(line))
            }
        },
        caretRect = {
            titleLayout[0]?.let { layout ->
                layout.getCursorRect(editor.titleField.selection.end.coerceIn(0, layout.layoutInput.text.length))
            }
        },
        afterEdit = PageTitleText::afterEdit,
    ) {
        BasicTextField(
            state = editor.titleField,
            readOnly = editor.readOnly,
            interactionSource = interactions,
            modifier = Modifier
                .fillMaxWidth()
                .testTag(PAGE_TITLE_TAG)
                .focusRequester(focusRequester)
                .onFocusChanged { state -> editor.onTitleFocusChanged(state.isFocused) }
                .onPreviewKeyEvent(::handleKey)
                .onPlaced { placedTitle.coordinates = it }
                .drawBehind {
                    val layout = titleLayout[0] ?: return@drawBehind
                    if (findHighlights.isNotEmpty()) drawFindHighlights(layout, findHighlights.map { it.raw to it.current }, findColors)
                    spellMarks?.draw(this, layout, emptyList()) { it }
                },
            inputTransformation = editor.titleInputTransformation,
            outputTransformation = findOutput,
            textStyle = titleStyle.copy(color = colorScheme.onSurface),
            cursorBrush = SolidColor(colorScheme.primary),
            lineLimits = TextFieldLineLimits.MultiLine(),
            onTextLayout = { getResult ->
                getResult()?.let { layout ->
                    titleLayout[0] = layout
                    placedTitle.layout = layout
                    editor.onTitleLayout(layout)
                    // An empty title shows "Untitled", as wide as the placeholder's text.
                    val last = (layout.lineCount - 1).coerceAtLeast(0)
                    val right = if (editor.titleField.text.isEmpty()) layout.size.width.toFloat().coerceAtMost(placeholderWidth[0]) else layout.getLineRight(last)
                    onLastLine(androidx.compose.ui.geometry.Rect(0f, layout.getLineTop(last), right, layout.getLineBottom(last)))
                }
            },
            decorator = TextFieldDecorator { innerTextField ->
                Box {
                    // Always composed, only hidden: a placeholder added in front of the inner field when the text becomes
                    // empty moved the field to another place in the composition, which recreated it and dropped its focus
                    // (on the web it also threw from the DOM selection sync).
                    val isEmpty = editor.titleField.text.isEmpty()
                    Text(
                        text = PageTitleText.UNTITLED,
                        style = titleStyle,
                        color = placeholderColor,
                        maxLines = 1,
                        modifier = Modifier.alpha(if (isEmpty) 1f else 0f).clearAndSetSemantics { },
                        onTextLayout = { placeholderWidth[0] = it.size.width.toFloat() },
                    )
                    innerTextField()
                }
            },
        )
    }
}
