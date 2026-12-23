package io.hiki.app.editor

import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import io.hiki.app.ui.menu.HikiMenuContent
import io.hiki.app.ui.menu.HikiMenuDefaults

/*
 * The docked bar's + menu (docs/ui-formatting-bar.md "Insert"): the slash menu's commands above the bar, with a field
 * at its bottom that filters them. Drawn over the editor and not in a Popup, so the focus goes from the block's field to
 * the menu's within one window and the on-screen keyboard stays up. Nothing is written into the page until an entry is
 * chosen.
 */

const val INSERT_MENU_TAG = "insert-menu"
const val INSERT_MENU_FIELD_TAG = "insert-menu-field"
const val INSERT_MENU_SCRIM_TAG = "insert-menu-scrim"

/** Space between the menu and the bar, and the least distance to the editor's edges. */
private val InsertMenuGap = 4.dp
private val InsertMenuMargin = 8.dp

@Composable
internal fun InsertMenuOverlay(editor: PageEditorState, dock: FormattingBarDock) {
    if (!dock.isInsertOpen) return
    // The block went (a remote delete), or became one nothing goes into.
    if (!editor.canInsert) {
        LaunchedEffect(Unit) { dock.closeInsert() }
        return
    }
    var query by remember { mutableStateOf("") }
    var highlighted by remember { mutableIntStateOf(0) }
    val entries = editor.insertMenuEntries(query)
    val typing = query.isNotBlank()
    val requesters = remember(entries.size) { List(entries.size) { BringIntoViewRequester() } }
    LaunchedEffect(highlighted, typing) { if (typing) requesters.getOrNull(highlighted)?.bringIntoView() }

    fun close() {
        dock.closeInsert()
        editor.requestFieldFocus()
    }

    fun choose(entry: InlineMenuEntry) {
        val offset = dock.insertOffset
        dock.closeInsert()
        editor.chooseInsertMenuEntry(entry, offset)
        editor.requestFieldFocus()
    }

    var overlayOrigin by remember { mutableStateOf<Offset?>(null) }
    // A tap anywhere else closes the menu, the bar's buttons included (so + closes it too).
    Box(
        Modifier
            .fillMaxSize()
            .onGloballyPositioned { overlayOrigin = it.positionInWindow() }
            .pointerInput(dock) { detectTapGestures { close() } }
            .testTag(INSERT_MENU_SCRIM_TAG),
    )
    Column(
        Modifier
            .layout { measurable, constraints ->
                val button = dock.insertButton
                val origin = overlayOrigin
                val margin = InsertMenuMargin.roundToPx()
                val bottom = if (button == null || origin == null) 0 else (button.top - origin.y - (ToolbarVerticalPadding + InsertMenuGap).toPx()).toInt()
                val mostHeight = (SlashMenuMaxHeight + HikiMenuDefaults.FieldSegmentHeight).roundToPx()
                val placeable = measurable.measure(Constraints(maxWidth = constraints.maxWidth, maxHeight = (bottom - margin).coerceIn(0, mostHeight)))
                layout(constraints.maxWidth, constraints.maxHeight) {
                    if (button == null || origin == null) return@layout
                    val mostLeft = (constraints.maxWidth - placeable.width - margin).coerceAtLeast(margin)
                    placeable.place((button.left - origin.x).toInt().coerceIn(margin, mostLeft), bottom - placeable.height)
                }
            }
            // A tap between two entries is the menu's, not the scrim's.
            .pointerInput(Unit) { detectTapGestures { } }
            .testTag(INSERT_MENU_TAG),
        // The scrolling list keeps room for its shadow at its end: the field moves up into it, one group gap away.
        verticalArrangement = Arrangement.spacedBy(HikiMenuDefaults.GroupGap - HikiMenuDefaults.ScrollShadowRoom),
    ) {
        // Nothing in the list takes the focus: it stays in the field, and the keyboard up.
        Box(Modifier.weight(1f, fill = false).focusProperties { canFocus = false }) {
            // Each query starts at the top of its list.
            key(query) {
                HikiMenuContent(width = SlashMenuWidth, arrowKeysMoveFocus = false, maxHeight = SlashMenuMaxHeight) {
                    if (entries.isEmpty()) {
                        group {
                            custom { colors ->
                                Text(
                                    "No results",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = colors.itemIcon,
                                    modifier = Modifier.padding(horizontal = HikiMenuDefaults.ItemHorizontalPadding, vertical = 14.dp),
                                )
                            }
                        }
                    }
                    for ((slashGroup, members) in entries.withIndex().groupBy { it.value.slashGroup }) {
                        group(label = slashGroup?.label) {
                            for ((index, entry) in members) {
                                val (label, icon, shortcut) = when (entry) {
                                    is InlineMenuEntry.Command -> Triple(entry.command.label, entry.command.icon, entry.command.shortcut)
                                    is InlineMenuEntry.AppCommand -> Triple(entry.command.label, entry.command.icon, entry.command.shortcut)
                                    else -> continue
                                }
                                item(
                                    text = label,
                                    leadingIcon = menuIcon(icon),
                                    trailingText = shortcut,
                                    // Only once something is typed: before that, Enter chooses nothing.
                                    selected = typing && index == highlighted,
                                    modifier = Modifier.bringIntoViewRequester(requesters[index]),
                                    onClick = { choose(entry) },
                                )
                            }
                        }
                    }
                }
            }
        }
        HikiMenuContent(width = SlashMenuWidth, arrowKeysMoveFocus = false) {
            field { colors ->
                LinkSearchField(
                    query = query,
                    onQueryChange = { newQuery ->
                        query = newQuery
                        highlighted = 0
                    },
                    colors = colors,
                    onMoveHighlight = { step -> if (typing) highlighted = (highlighted + step).coerceIn(0, (entries.size - 1).coerceAtLeast(0)) },
                    onConfirm = { if (typing) entries.getOrNull(highlighted)?.let(::choose) },
                    placeholder = "Type to filter",
                    testTag = INSERT_MENU_FIELD_TAG,
                    onEscape = ::close,
                    takesFocus = dock.insertTakesFocus,
                )
            }
        }
    }
}
