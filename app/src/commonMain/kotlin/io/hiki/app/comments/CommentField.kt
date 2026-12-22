package io.hiki.app.comments

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.delete
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import io.hiki.app.ui.menu.HikiMenuContent
import io.hiki.app.ui.menu.HikiMenuScope
import kotlinx.coroutines.flow.distinctUntilChanged

/**
 * A comment field (the reference's `.field`): an M3 filled field (`surfaceContainerHighest`, 4 dp top corners, a 1 dp
 * `onSurfaceVariant` indicator, 2 dp `primary` while focused), Body Medium; under it, while focused or not empty, the
 * hint, Cancel and the FilledTonal submit. Ctrl/⌘+Enter submits, Esc cancels. Typing `@` opens the @ menu (§6), `[[`
 * the editor's page-link menu, and a pasted page address becomes a link; mentions and page links show as their names
 * and titles, and Backspace right after one removes it whole.
 */
@Composable
internal fun CommentField(
    state: TextFieldState,
    comments: PageComments,
    placeholder: String,
    submitLabel: String,
    hint: String,
    onSubmit: () -> Unit,
    onCancel: () -> Unit,
    alwaysShowActions: Boolean,
    /** Focus the field each time this changes (null: never on its own). */
    focusKey: Int?,
    modifier: Modifier = Modifier,
    minLines: Int = 1,
) {
    val colors = MaterialTheme.colorScheme
    val interactions = remember { MutableInteractionSource() }
    val focused by interactions.collectIsFocusedAsState()
    val focusRequester = remember { FocusRequester() }
    if (focusKey != null) LaunchedEffect(focusKey) { runCatching { focusRequester.requestFocus() } }
    val textColors = commentTextColors()
    val me = comments.rights?.me?.value
    val output = remember(textColors, me, comments) { mentionOutputTransformation(textColors, me) { comments.linkPages } }
    val pasteLinks = remember(comments) { pageLinkPasteTransformation { comments.linkPages::titleOf } }
    val mention = rememberMentionMenu(state, comments)
    val pageLink = rememberPageLinkMenu(state, comments)
    val empty = state.text.isBlank()
    var fieldHeight by remember { mutableIntStateOf(0) }

    Column(modifier.fillMaxWidth()) {
        Box {
            BasicTextField(
                state = state,
                interactionSource = interactions,
                textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
                cursorBrush = SolidColor(colors.primary),
                outputTransformation = output,
                inputTransformation = pasteLinks,
                lineLimits = TextFieldLineLimits.MultiLine(minHeightInLines = minLines, maxHeightInLines = 8),
                modifier = Modifier
                    .fillMaxWidth()
                    .focusRequester(focusRequester)
                    .onGloballyPositioned { fieldHeight = it.size.height }
                    .onPreviewKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        if (mention.handleKey(event.key)) return@onPreviewKeyEvent true
                        if (pageLink.handleKey(event.key)) return@onPreviewKeyEvent true
                        when {
                            (event.key == Key.Enter || event.key == Key.NumPadEnter) && (event.isCtrlPressed || event.isMetaPressed) -> {
                                if (!empty) onSubmit()
                                true
                            }
                            event.key == Key.Escape -> {
                                onCancel()
                                true
                            }
                            event.key == Key.Backspace && !event.isShiftPressed -> removeMentionBeforeCaret(state)
                            else -> false
                        }
                    }
                    .testTag("comment-field"),
                decorator = { innerField ->
                    val indicator = if (focused) colors.primary else colors.onSurfaceVariant
                    val thickness = if (focused) 2.dp else 1.dp
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp))
                            .background(colors.surfaceContainerHighest)
                            .drawBehind {
                                val stroke = thickness.toPx()
                                drawRect(indicator, topLeft = Offset(0f, size.height - stroke), size = androidx.compose.ui.geometry.Size(size.width, stroke))
                            }
                            .heightIn(min = 40.dp)
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                    ) {
                        if (state.text.isEmpty()) {
                            Text(placeholder, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, maxLines = 1)
                        }
                        innerField()
                    }
                },
            )
            val menuOffset = IntOffset(0, fieldHeight + with(LocalDensity.current) { 4.dp.roundToPx() })
            MentionMenuPopup(mention, comments, offset = menuOffset)
            PageLinkMenuPopup(pageLink, offset = menuOffset)
        }
        if (alwaysShowActions || focused || !empty) {
            Row(Modifier.padding(top = 8.dp).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text(hint, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                TextButton(onClick = onCancel, modifier = Modifier.height(32.dp), contentPadding = PaddingValues(horizontal = 12.dp)) { Text("Cancel") }
                FilledTonalButton(
                    onClick = onSubmit,
                    enabled = !empty,
                    modifier = Modifier.height(32.dp).testTag("comment-submit"),
                    contentPadding = PaddingValues(horizontal = 12.dp),
                ) { Text(submitLabel) }
            }
        }
    }
}

/** Backspace with the caret right after a mention or a page link: removes it whole. */
private fun removeMentionBeforeCaret(state: TextFieldState): Boolean {
    val selection = state.selection
    if (!selection.collapsed) return false
    val text = state.text.toString()
    val raw = MentionSyntax.mentionsIn(text).firstOrNull { it.raw.end == selection.start }?.raw
        ?: io.hiki.core.comments.CommentLinks.pageLinksIn(text).firstOrNull { it.endExclusive == selection.start }?.let { androidx.compose.ui.text.TextRange(it.start, it.endExclusive) }
        ?: return false
    state.edit {
        delete(raw.start, raw.end)
        placeCursorBeforeCharAt(raw.start)
    }
    return true
}

/** The @ menu of a field: the query at the caret, the people found and the highlighted one. */
internal class MentionMenuState(private val state: TextFieldState, private val comments: PageComments) {
    var query: Pair<Int, String>? by mutableStateOf(null)
    var candidates: List<MentionCandidate> by mutableStateOf(emptyList())
    var highlighted: Int by mutableIntStateOf(0)

    /** Esc leaves a plain "@": the menu stays shut until the query changes. */
    var dismissedAt: Int? = null

    val isOpen: Boolean get() = query != null && candidates.isNotEmpty() && dismissedAt != query?.first

    fun handleKey(key: Key): Boolean {
        if (!isOpen) return false
        return when (key) {
            Key.DirectionDown -> { highlighted = (highlighted + 1) % candidates.size; true }
            Key.DirectionUp -> { highlighted = (highlighted - 1 + candidates.size) % candidates.size; true }
            Key.Enter, Key.NumPadEnter, Key.Tab -> { pick(candidates[highlighted]); true }
            Key.Escape -> { dismissedAt = query?.first; query = query?.copy(); true }
            else -> false
        }
    }

    fun pick(candidate: MentionCandidate) {
        val (at, typed) = query ?: return
        val end = at + 1 + typed.length
        comments.pickMention(
            candidate,
            insert = { picked ->
                val markdown = MentionSyntax.markdown(picked.displayName, picked.userId) + " "
                val current = state.text.toString()
                // The typed "@query" is still where it was unless the text changed meanwhile.
                val replaceEnd = if (current.length >= end && current.substring(at, end) == "@$typed") end else at
                state.edit {
                    replace(at, replaceEnd, markdown)
                    placeCursorBeforeCharAt(at + markdown.length)
                }
            },
            remove = {
                val current = state.text.toString()
                if (current.length >= end && current.substring(at, end) == "@$typed") {
                    state.edit {
                        delete(at, end)
                        placeCursorBeforeCharAt(at)
                    }
                }
            },
        )
        query = null
        candidates = emptyList()
    }
}

@Composable
internal fun rememberMentionMenu(state: TextFieldState, comments: PageComments): MentionMenuState {
    val menu = remember(state, comments) { MentionMenuState(state, comments) }
    LaunchedEffect(menu) {
        snapshotFlow { MentionSyntax.queryAt(state.text.toString(), state.selection.start.takeIf { state.selection.collapsed } ?: -1) }
            .distinctUntilChanged()
            .collect { found ->
                menu.query = found
                if (found == null || found.first != menu.dismissedAt) menu.dismissedAt = null
                menu.candidates = if (found == null || !comments.canComment) emptyList() else comments.mentionCandidates(found.second)
                menu.highlighted = 0
            }
    }
    return menu
}

/** The @ menu below its field: not focusable (the field keeps the keys), HikiMenu's look. */
@Composable
internal fun MentionMenuPopup(menu: MentionMenuState, comments: PageComments, offset: IntOffset) {
    if (!menu.isOpen) return
    Popup(offset = offset, properties = PopupProperties(focusable = false)) {
        // ↑/↓ (wrapping) scroll the highlighted person into view, with the menu's end when it is the first or last.
        val requesters = remember(menu.candidates.size) { List(menu.candidates.size) { BringIntoViewRequester() } }
        LaunchedEffect(menu.highlighted, menu.candidates) { requesters.getOrNull(menu.highlighted)?.bringIntoView() }
        HikiMenuContent(arrowKeysMoveFocus = false, maxHeight = 320.dp) {
            mentionItems(menu.candidates, menu.highlighted, me = comments.rights?.me?.value, onPick = menu::pick, requesters = requesters)
        }
    }
}

/**
 * The @ menu's people (§6): 24 dp avatars, "(you)", and "No access" chips (24 dp, 8 dp corners, outlined in the menu's
 * content colour at 40 %) on people without View, who sort last.
 */
internal fun HikiMenuScope.mentionItems(
    candidates: List<MentionCandidate>,
    highlighted: Int,
    me: String?,
    onPick: (MentionCandidate) -> Unit,
    requesters: List<BringIntoViewRequester> = emptyList(),
) {
    group {
        candidates.forEachIndexed { index, candidate ->
            val requester = requesters.getOrNull(index)
            item(
                text = candidate.displayName + if (candidate.userId.value == me) " (you)" else "",
                onClick = { onPick(candidate) },
                leadingIcon = { CommentAvatar(CommentAuthor(candidate.userId.value, candidate.displayName), 24.dp) },
                selected = index == highlighted,
                modifier = Modifier.testTag("mention-${candidate.userId.value}")
                    .then(if (requester != null) Modifier.bringIntoViewRequester(requester) else Modifier),
                trailingContent = if (candidate.hasAccess) null else { { NoAccessChip() } },
            )
        }
    }
}

@Composable
private fun NoAccessChip() {
    val content = androidx.compose.material3.LocalContentColor.current
    Box(
        Modifier
            .padding(start = 8.dp)
            .height(24.dp)
            .border(1.dp, content.copy(alpha = 0.4f), RoundedCornerShape(8.dp))
            .padding(horizontal = 8.dp),
        contentAlignment = androidx.compose.ui.Alignment.Center,
    ) {
        Text("No access", style = MaterialTheme.typography.labelMedium, color = content)
    }
}
