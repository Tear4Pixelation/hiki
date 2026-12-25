package io.hiki.app.editor.spelling

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Stable
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerInputScope
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.isAltPressed
import androidx.compose.ui.input.pointer.isCtrlPressed
import androidx.compose.ui.input.pointer.isMetaPressed
import androidx.compose.ui.input.pointer.isPrimaryPressed
import androidx.compose.ui.input.pointer.isShiftPressed
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.CaretPlacement
import io.hiki.app.editor.HEADER_ITEM_COUNT
import io.hiki.app.editor.PageEditorState
import io.hiki.app.editor.unfoldAround
import io.hiki.app.icons.ShareSymbols
import io.hiki.app.icons.SpellingSymbols
import io.hiki.app.spelling.PageSpellEntry
import io.hiki.app.spelling.PageSpellIssue
import io.hiki.app.spelling.SpellCaret
import io.hiki.app.spelling.SpellIssueKind
import io.hiki.app.ui.menu.ContextMenuGroups
import io.hiki.app.ui.menu.ContextMenuItem
import io.hiki.app.ui.menu.HikiContextMenuState
import io.hiki.app.ui.menu.contextMenuIcon
import io.hiki.core.find.FindUnitKey
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** At most this many corrections are offered. */
private const val MAX_CORRECTIONS = 5

/** How long Ctrl+. waits for the check of a word that was just typed. */
private const val CHECK_WAIT_MILLIS = 1_000L
private const val CHECK_POLL_MILLIS = 30L

/** At most this many frames are waited for a text to be laid out and to have the caret. */
private const val LAYOUT_FRAME_LIMIT = 20

/**
 * The corrections menu of a page (docs/ui-spelling.md "Corrections"): what opens it, what is in it and its keys. The
 * caret stays in the text while it is open.
 */
@Stable
internal class SpellCorrections(
    val spelling: PageSpelling,
    val geometry: SpellGeometry,
    private val listState: LazyListState,
    private val scope: CoroutineScope,
) {
    private val editor: PageEditorState = spelling.editor
    val menu = HikiContextMenuState(isWhileTyping = true, onClose = { spelling.opened = null })

    /** The page's list, whose coordinates [mistakeAt] and scrolling count in. */
    var list: LayoutCoordinates? = null
    var density: Density = Density(1f)

    /** Where what covers the page's end starts, in the list's coordinates. */
    var visibleBottom: () -> Float? = { null }
    private var openJob: Job? = null

    /** The groups for the open menu, or none if its mistake is gone. */
    fun groups(): ContextMenuGroups {
        val opened = spelling.opened ?: return emptyList()
        val issue = spelling.currentIssue(opened) ?: return emptyList()
        return groupsOf(opened.key, issue)
    }

    /** The groups for [issue]: also above Cut, Copy and Paste in the editor's context menu. */
    fun groupsOf(key: FindUnitKey, issue: PageSpellIssue): ContextMenuGroups {
        fun item(text: String, icon: androidx.compose.ui.graphics.vector.ImageVector, action: () -> Unit) =
            ContextMenuItem(text, enabled = true, onClick = { action(); editor.requestFieldFocus() }, leadingIcon = contextMenuIcon(icon))

        fun note(text: String) = ContextMenuItem(text, enabled = false, onClick = {}, isNote = true)
        val corrections = buildList {
            if (issue.kind == SpellIssueKind.Grammar && issue.message.isNotBlank()) add(note(issue.message))
            if (issue.replacements.isEmpty()) add(note("No corrections"))
            issue.replacements.take(MAX_CORRECTIONS).forEachIndexed { index, replacement ->
                add(
                    ContextMenuItem(
                        correctionLabel(replacement),
                        enabled = true,
                        onClick = {
                            spelling.correct(key, issue, replacement)
                            editor.requestFieldFocus()
                        },
                        emphasized = index == 0,
                    ),
                )
            }
        }
        val ignore = item("Ignore on this page", ShareSymbols.VisibilityOff) { spelling.session.ignore(issue) }
        val others = when (issue.kind) {
            SpellIssueKind.Spelling -> listOf(item("Add to dictionary", SpellingSymbols.Dictionary) { spelling.acceptForever(issue) }, ignore)
            SpellIssueKind.Grammar -> listOf(ignore, item("Turn off this rule", SpellingSymbols.DoNotDisturbOn) { spelling.acceptForever(issue) })
        }
        return listOf(corrections, others)
    }

    fun open(key: FindUnitKey, issue: PageSpellIssue) {
        menu.close()
        spelling.opened = SpellMistake(key, issue.id)
        // The first correction is highlighted at once; without one, nothing: Enter must not add to the dictionary.
        menu.open(Offset.Zero, fromKeyboard = issue.replacements.isNotEmpty(), groupsOf(key, issue))
    }

    fun close() {
        openJob?.cancel()
        if (menu.isOpen) menu.close()
    }

    /** The menu's keys, and Ctrl+. (Ctrl on Apple too). */
    fun handleKey(event: KeyEvent): Boolean {
        if (event.isCorrectionsShortcut()) {
            if (event.type == KeyEventType.KeyDown) spelling.requestCorrections()
            return true
        }
        if (!menu.isOpen) return false
        return menu.handleKey(event, groups())
    }

    /** Ctrl+.: opens the corrections of the word the caret is in, also one just typed, else goes to the next mistake. */
    fun openAtCaretOrNext() {
        val openedBefore = spelling.opened
        close()
        if (editor.blockSelect != null) return
        openJob = scope.launch {
            var from = spelling.caret()
            val skipped = openedBefore?.let { opened -> spelling.currentIssue(opened)?.let { SpellCaret(opened.key, it.end) } }
            if (skipped != null) {
                // Pressed again: on to the next one.
                from = skipped
            } else if (from != null) {
                val issue = awaitIssueAt(from)
                if (issue != null) {
                    open(from.key, issue)
                    return@launch
                }
            }
            val next = spelling.session.nextIssue(from) ?: return@launch
            goTo(next)
        }
    }

    /** The mistake at [caret]; a word whose check is still to come is waited for, so that nothing jumps away from it. */
    private suspend fun awaitIssueAt(caret: SpellCaret): PageSpellIssue? {
        var waited = 0L
        while (true) {
            spelling.session.correctableAt(caret.key, caret.offset)?.let { return it }
            if (!isInWord(caret) || !spelling.session.isWaiting(caret.key) || waited >= CHECK_WAIT_MILLIS || spelling.caret() != caret) return null
            delay(CHECK_POLL_MILLIS)
            waited += CHECK_POLL_MILLIS
        }
    }

    private fun isInWord(caret: SpellCaret): Boolean {
        val text = spelling.textOf(caret.key) ?: return false
        return text.getOrNull(caret.offset)?.isLetter() == true || text.getOrNull(caret.offset - 1)?.isLetter() == true
    }

    /** Puts the caret at the end of [entry]'s word, brings it into view and opens its corrections. */
    private suspend fun goTo(entry: PageSpellEntry) {
        reveal(entry.mistake)
        when (val key = entry.key) {
            is FindUnitKey.Block -> editor.activate(key.blockId, CaretPlacement.AtOffset(entry.issue.end))
            is FindUnitKey.TableCell -> editor.focusTableCell(key.blockId, PageEditorState.CellCaret(key.row, key.column, entry.issue.end))
            is FindUnitKey.ImageCaption -> editor.editCaption(key.blockId, entry.issue.end)
            FindUnitKey.Title -> editor.focusTitleAt(entry.issue.end)
            is FindUnitKey.Embedded -> return
        }
        editor.requestFieldFocus()
        openOnceCaretIsAt(entry.mistake)
    }

    private suspend fun openOnceCaretIsAt(mistake: SpellMistake) {
        repeat(LAYOUT_FRAME_LIMIT) {
            val issue = spelling.currentIssue(mistake) ?: return
            val caret = spelling.caret()
            if (caret != null && caret.key == mistake.key && caret.offset in issue.start..issue.end && rectOf(mistake) != null) {
                open(mistake.key, issue)
                return
            }
            withFrameNanos { }
        }
    }

    /** The first line of the word of [mistake] in the list's coordinates; null while it isn't laid out. */
    fun rectOf(mistake: SpellMistake): Rect? {
        val container = list?.takeIf { it.isAttached } ?: return null
        val issue = spelling.currentIssue(mistake) ?: return null
        return geometry.rectsOf(mistake.key, issue, container, density).firstOrNull()
    }

    /** Read while placing something at a word: it is placed again when the page scrolls or a text is laid out. */
    fun trackLayout() {
        listState.layoutInfo
    }

    /** Unfolds what hides the mistake and scrolls it to a third of the visible height, unless it is in view already. */
    suspend fun reveal(mistake: SpellMistake) {
        val blockId = mistake.key.blockId()
        // The title is in the header.
        var itemIndex = 0
        if (blockId != null) {
            val index = editor.indexOf(blockId)
            if (index < 0) return
            editor.unfoldAround(index)
            editor.unfoldHeadingsAround(index)
            itemIndex = index + HEADER_ITEM_COUNT
        }
        if (listState.layoutInfo.visibleItemsInfo.none { it.index == itemIndex }) listState.scrollToItem(itemIndex)
        // What was unfolded or scrolled to is laid out in the next frame.
        withFrameNanos { }
        val container = list?.takeIf { it.isAttached } ?: return
        val rect = rectOf(mistake) ?: return
        val height = container.size.height.toFloat()
        val bottom = (visibleBottom() ?: height).coerceAtMost(height)
        val inset = with(density) { 16.dp.toPx() }
        if (rect.top >= inset && rect.bottom <= bottom - inset) return
        listState.scrollBy(rect.top - bottom / 3f)
    }

    fun mistakeAtCaret(): SpellMistake? {
        val caret = spelling.caret() ?: return null
        return spelling.session.correctableAt(caret.key, caret.offset)?.let { SpellMistake(caret.key, it.id) }
    }

    /** The marked word at [position] of the list. */
    fun mistakeAt(position: Offset): Pair<PageSpellEntry, Int>? {
        val container = list?.takeIf { it.isAttached } ?: return null
        val visible = listState.layoutInfo.visibleItemsInfo.mapNotNullTo(HashSet()) { it.key as? String }
        val entries = spelling.session.pageIssues.value.filter { entry -> entry.key.blockId().let { it == null || it.value in visible } }
        return geometry.mistakeAt(position, entries, container, density)
    }

    /**
     * Opens the corrections of a clicked or tapped word once the text below has put the caret there. The text's own
     * handlers get every event as before: this only looks on. A drag, a second click, a long press, a click with a
     * modifier and one that opened something else (a link) open nothing.
     */
    suspend fun PointerInputScope.watchClicks() {
        var lastClickMillis = Long.MIN_VALUE / 2
        var lastClickAt = Offset.Zero
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            if (down.type == PointerType.Mouse && !currentEvent.buttons.isPrimaryPressed) return@awaitEachGesture
            val modifiers = currentEvent.keyboardModifiers
            if (modifiers.isShiftPressed || modifiers.isCtrlPressed || modifiers.isMetaPressed || modifiers.isAltPressed) return@awaitEachGesture
            val isRepeated = down.uptimeMillis - lastClickMillis < viewConfiguration.doubleTapTimeoutMillis &&
                (down.position - lastClickAt).getDistance() < viewConfiguration.touchSlop
            val hit = if (isRepeated || editor.blockSelect != null) null else mistakeAt(down.position)
            if (isRepeated) close()
            val wasEditing = editor.editingCell?.key?.invoke()
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Final)
                val change = event.changes.firstOrNull { it.id == down.id } ?: return@awaitEachGesture
                if (event.changes.size > 1 || (change.position - down.position).getDistance() > viewConfiguration.touchSlop) return@awaitEachGesture
                if (down.type != PointerType.Mouse && change.uptimeMillis - down.uptimeMillis >= viewConfiguration.longPressTimeoutMillis) return@awaitEachGesture
                if (change.pressed) continue
                lastClickMillis = change.uptimeMillis
                lastClickAt = change.position
                break
            }
            val (entry, offset) = hit ?: return@awaitEachGesture
            openJob?.cancel()
            openJob = scope.launch {
                val key = entry.key
                if (key is FindUnitKey.TableCell && wasEditing != key) {
                    // A click on a cell starts editing it with the caret at its end.
                    if (!awaitEditingOf(key)) return@launch
                    editor.editingCell?.field?.edit { selection = androidx.compose.ui.text.TextRange(offset.coerceIn(0, length)) }
                }
                // The image around it may only have been selected.
                if (key is FindUnitKey.ImageCaption) editor.editCaption(key.blockId, offset)
                openOnceCaretIsAt(entry.mistake)
            }
        }
    }

    private suspend fun awaitEditingOf(key: FindUnitKey.TableCell): Boolean {
        repeat(LAYOUT_FRAME_LIMIT) {
            if (editor.editingCell?.key?.invoke() == key) return true
            withFrameNanos { }
        }
        return false
    }

    /** Closes the menu when its mistake is gone or the caret left it: by typing, an edit of others or a click. */
    fun closeIfLeft() {
        val opened = spelling.opened ?: return
        val issue = spelling.currentIssue(opened)
        val caret = spelling.caret()
        if (issue == null || caret == null || caret.key != opened.key || caret.offset !in issue.start..issue.end || editor.blockSelect != null || editor.readOnly) close()
    }
}

/** Ctrl+. on every system: ⌘. is taken on Apple's. */
internal fun KeyEvent.isCorrectionsShortcut(): Boolean = key == Key.Period && isCtrlPressed && !isMetaPressed && !isAltPressed && !isShiftPressed

/** A correction as its item or chip shows it; an empty one takes the words out. */
internal fun correctionLabel(replacement: String): String = replacement.ifBlank { "Remove" }
