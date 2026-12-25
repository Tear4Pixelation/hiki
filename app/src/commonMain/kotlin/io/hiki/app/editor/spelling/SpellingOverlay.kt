package io.hiki.app.editor.spelling

import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.PopupPositionProvider
import io.hiki.app.editor.EditorGeometry
import io.hiki.app.editor.PageEditorState
import io.hiki.app.editor.TableBlockStates
import io.hiki.app.icons.SpellingSymbols
import io.hiki.app.platform.isApplePlatform
import io.hiki.app.settings.EditorSettings
import io.hiki.app.settings.LocalDevicePreferences
import io.hiki.app.ui.menu.AboveKeyboardPositionProvider
import io.hiki.app.ui.menu.HikiContextMenuPopup
import io.hiki.app.ui.menu.contextMenuPosition
import io.hiki.app.ui.menu.menuMaxHeightAboveKeyboard
import kotlinx.coroutines.CoroutineScope
import kotlin.math.roundToInt

internal object SpellingTestTags {
    const val CHIP = "hiki-spelling-fixes"
}

/** The space between a word and its Fixes chip or corrections. */
private val WordGap = 6.dp

/** The shortcut of the corrections as the chip shows it: Ctrl on Apple too. */
internal fun correctionsShortcutLabel(): String = if (isApplePlatform()) "⌃." else "Ctrl+."

/** The device's editing settings, live. */
@Composable
internal fun currentEditorSettings(editor: PageEditorState): EditorSettings =
    LocalDevicePreferences.current?.editor?.settings?.collectAsState()?.value ?: editor.settings

/** The corrections of the page of [editor] while it is checked, else null. */
@Composable
internal fun rememberSpellCorrections(editor: PageEditorState, geometry: EditorGeometry, tables: TableBlockStates, listState: LazyListState, scope: CoroutineScope): SpellCorrections? {
    val spelling = editor.spelling ?: return null
    val density = LocalDensity.current
    val corrections = remember(spelling, geometry, tables, listState) { SpellCorrections(spelling, SpellGeometry(geometry, tables, spelling.placedTexts, spelling::textOf), listState, scope) }
    SideEffect { corrections.density = density }
    DisposableEffect(corrections) { onDispose { corrections.close() } }
    return corrections.takeIf { spelling.isAvailable(currentEditorSettings(editor)) }
}

/** The Fixes chip or the open corrections at their word, and what the shell and the sidebar ask for. */
@Composable
internal fun SpellingOverlay(corrections: SpellCorrections, touchMode: Boolean, isCovered: Boolean) {
    val spelling = corrections.spelling
    val clearance = with(LocalDensity.current) { spelling.bottomClearance.toPx() }
    SideEffect { corrections.visibleBottom = { corrections.list?.takeIf { it.isAttached }?.let { it.size.height - clearance } } }
    // Not the requests of before this page was shown.
    val formerCorrections = remember(corrections) { spelling.correctionsRequest }
    LaunchedEffect(corrections, spelling.correctionsRequest) {
        if (spelling.correctionsRequest != formerCorrections) corrections.openAtCaretOrNext()
    }
    val formerReveals = remember(corrections) { spelling.revealRequest }
    LaunchedEffect(corrections, spelling.revealRequest) {
        if (spelling.revealRequest != formerReveals) spelling.selected?.let { corrections.reveal(it) }
    }
    if (corrections.menu.isOpen) CorrectionsMenu(corrections) else if (!isCovered) FixesChip(corrections, touchMode)
}

@Composable
private fun FixesChip(corrections: SpellCorrections, touchMode: Boolean) {
    val spelling = corrections.spelling
    val editor = spelling.editor
    val entry = spelling.session.caretIssue.collectAsState().value ?: return
    val isEditing = editor.editingCell != null || editor.editingCaption != null || ((editor.activeBlockId != null || editor.titleFocused) && editor.hasFocus)
    if (!isEditing || editor.blockSelect != null || editor.isInlineMenuShown || editor.openLink != null || editor.openChip != null) return
    FixesChipButton(
        word = entry.issue.word,
        shortcut = if (touchMode) null else correctionsShortcutLabel(),
        onClick = {
            corrections.open(entry.key, entry.issue)
            editor.requestFieldFocus()
        },
        modifier = Modifier.atWord(corrections, entry.mistake) { word, size, width ->
            IntOffset(
                (word.center.x - size.width / 2f).roundToInt().coerceIn(0, (width - size.width).coerceAtLeast(0)),
                (word.bottom + WordGap.toPx()).roundToInt(),
            )
        },
    )
}

/** The chip's look. It never takes the focus: the caret stays in the word. */
@Composable
internal fun FixesChipButton(word: String, shortcut: String?, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val interactions = remember { MutableInteractionSource() }
    val shape = RoundedCornerShape(8.dp)
    Surface(
        shape = shape,
        color = MaterialTheme.colorScheme.tertiaryContainer,
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        shadowElevation = 3.dp,
        modifier = modifier
            .testTag(SpellingTestTags.CHIP)
            .focusProperties { canFocus = false }
            .clearAndSetSemantics {
                contentDescription = "Fixes for “$word”"
                role = Role.Button
                onClick {
                    onClick()
                    true
                }
            },
    ) {
        Row(
            Modifier.clip(shape).clickable(interactions, ripple(), onClick = onClick).height(24.dp).padding(start = 6.dp, end = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(SpellingSymbols.Spellcheck, contentDescription = null, modifier = Modifier.size(16.dp))
            Spacer(Modifier.width(4.dp))
            Text("Fixes", style = MaterialTheme.typography.labelMedium, maxLines = 1)
            if (shortcut != null) {
                Spacer(Modifier.width(4.dp))
                Text(shortcut, style = MaterialTheme.typography.labelMedium, maxLines = 1, modifier = Modifier.alpha(0.8f))
            }
        }
    }
}

@Composable
private fun CorrectionsMenu(corrections: SpellCorrections) {
    val spelling = corrections.spelling
    val editor = spelling.editor
    val opened = spelling.opened ?: return
    val shown by remember(spelling, opened.key) { spelling.session.issues(opened.key) }.collectAsState()
    // After the composition that fed the session: the mistake is looked up in the text as it is now.
    LaunchedEffect(opened, shown, editor.blocks, editor.blockField.text.toString(), spelling.caret(), editor.blockSelect) { corrections.closeIfLeft() }
    val groups = corrections.groups()
    if (groups.isEmpty()) return
    val density = LocalDensity.current
    // The on-screen keyboard stays open: the menu goes above it, or above the word.
    val keyboard = maxOf(io.hiki.app.platform.onScreenKeyboardBottomInset(), with(density) { WindowInsets.ime.getBottom(this).toDp() })
    val keyboardPx = with(density) { keyboard.roundToPx() }
    val gap = with(density) { WordGap.roundToPx() }
    val placement = remember(keyboardPx, gap) {
        val atWord = AtWordPositionProvider(gap)
        if (keyboardPx == 0) atWord else AboveKeyboardPositionProvider(atWord, keyboardPx)
    }
    val maxHeight = if (keyboard > 0.dp) {
        menuMaxHeightAboveKeyboard(with(density) { LocalWindowInfo.current.containerSize.height.toDp() }, keyboard, anchorTop = null)
    } else {
        Dp.Unspecified
    }
    // The popup's anchor: as large as the word, so the menu follows it when the page scrolls or the keyboard opens.
    Box(Modifier.asWord(corrections, opened)) { HikiContextMenuPopup(corrections.menu, groups, placement, maxHeight) }
}

/** Below the word that is the anchor and aligned with its start, else above it. */
private class AtWordPositionProvider(private val gap: Int) : PopupPositionProvider {
    override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset =
        contextMenuPosition(anchorBounds, windowSize, layoutDirection, popupContentSize, IntOffset.Zero, lineTop = 0, lineBottom = anchorBounds.height, gap)
}

/** The first line of the word of [mistake], if it is on the visible part of the page. Read while placing. */
private fun wordOnScreen(corrections: SpellCorrections, mistake: SpellMistake): Rect? {
    // Follows scrolling and the texts' layout.
    corrections.trackLayout()
    val word = corrections.rectOf(mistake) ?: return null
    val height = corrections.list?.takeIf { it.isAttached }?.size?.height ?: return null
    return word.takeIf { it.bottom > 0 && it.top < height }
}

/** Fills the page and places the content where [position] says, given the word, the content's size and the page's width. */
private fun Modifier.atWord(
    corrections: SpellCorrections,
    mistake: SpellMistake,
    position: androidx.compose.ui.unit.Density.(word: Rect, size: IntSize, width: Int) -> IntOffset,
): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints.copy(minWidth = 0, minHeight = 0))
    layout(constraints.maxWidth, constraints.maxHeight) {
        val word = wordOnScreen(corrections, mistake) ?: return@layout
        placeable.place(position(word, IntSize(placeable.width, placeable.height), constraints.maxWidth))
    }
}

/** Fills the page and makes the content as large as the word, at its place. */
private fun Modifier.asWord(corrections: SpellCorrections, mistake: SpellMistake): Modifier = layout { measurable, constraints ->
    val word = wordOnScreen(corrections, mistake)
    val size = IntSize(word?.width?.roundToInt()?.coerceAtLeast(0) ?: 0, word?.height?.roundToInt()?.coerceAtLeast(0) ?: 0)
    val placeable = measurable.measure(androidx.compose.ui.unit.Constraints.fixed(size.width, size.height))
    layout(constraints.maxWidth, constraints.maxHeight) {
        val placed = wordOnScreen(corrections, mistake) ?: word ?: return@layout
        placeable.place(placed.left.roundToInt(), placed.top.roundToInt())
    }
}
