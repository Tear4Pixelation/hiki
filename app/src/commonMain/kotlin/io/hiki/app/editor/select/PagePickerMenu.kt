package io.hiki.app.editor.select

import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import io.hiki.app.editor.LinkSearchField
import io.hiki.app.editor.LinkablePage
import io.hiki.app.editor.PagePicker
import io.hiki.app.editor.PageMatcher
import io.hiki.app.editor.menuIcon
import io.hiki.app.icons.EditorSymbols
import io.hiki.app.ui.ClaimEditorKeys
import io.hiki.app.ui.menu.ClearOfLinePositionProvider
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.app.ui.menu.HikiMenuContent
import io.hiki.app.ui.menu.HikiMenuDefaults
import io.hiki.app.ui.menu.HikiMenuPlacement
import io.hiki.app.ui.menu.HikiMenuScope
import io.hiki.core.model.PageId

/** The picker's container (the menu's root). */
const val PAGE_PICKER_MENU_TAG = "page-picker-menu"
const val PAGE_PICKER_FIELD_TAG = "page-picker-field"

/** The picker was a dialog until embeds review round 1; the tag now names the menu. */
@Deprecated("The page picker is a menu now", ReplaceWith("PAGE_PICKER_MENU_TAG"))
const val PAGE_PICKER_DIALOG_TAG = PAGE_PICKER_MENU_TAG

/** Test tag of a page row in the picker. */
fun pagePickerRowTag(pageId: PageId): String = "page-picker-row-${pageId.value}"

/** At most this many pages are listed (as the `[[` picker). */
private const val MAX_PAGE_PICKER_RESULTS = PagePicker.MAX_PAGES

/**
 * A line in the anchor's coordinates (pixels from its top-left) the picker keeps clear of: the caret's line for `/embed`.
 * The menu starts at [x], 4 dp below the line, or above it when there is no room below.
 */
@Immutable
data class PagePickerLine(val x: Int, val top: Int, val bottom: Int)

/** What the picker lists for [query]: a group label ("Recent" while nothing is typed) and the pages, best first. */
internal data class PagePickerResults(val label: String?, val pages: List<LinkablePage>)

/**
 * The pages offered for [query], ranked as the `[[` picker ranks them ([PagePicker.rank]): with nothing typed the recently
 * opened pages ([recentPageIds]) under "Recent", else (none opened yet) every page in the `[[` order. [currentPageId] is
 * listed after the others when it matches (embedding a stretch of the page itself is allowed); [excluded] never.
 */
internal fun pagePickerResults(
    pages: List<LinkablePage>,
    query: String,
    excluded: Set<PageId>,
    recentPageIds: List<PageId>,
    currentPageId: PageId?,
): PagePickerResults {
    val candidates = pages.filter { it.id !in excluded }
    if (query.isBlank()) {
        val byId = candidates.associateBy { it.id }
        val recent = recentPageIds.distinct().mapNotNull(byId::get).take(MAX_PAGE_PICKER_RESULTS)
        if (recent.isNotEmpty()) return PagePickerResults("Recent", recent)
    }
    val rankedAgainst = currentPageId ?: PageId("")
    val ranked = PagePicker.rank(candidates, query, rankedAgainst, recentPageIds)
    val current = candidates.firstOrNull { it.id == currentPageId }?.takeIf { PageMatcher.matches(it, query) }
    return PagePickerResults(null, (ranked + listOfNotNull(current)).take(MAX_PAGE_PICKER_RESULTS))
}

/**
 * The page picker (embeds review round 1, replacing the dialog): a menu like the editor's completion menus (the slash
 * menu, `[[`), in segments: the autofocused search field (a stadium segment of its own), then under [title] the pages
 * as standard completion rows (the page icon, the title, the path as supporting text, the menu's selected highlight on
 * the active row). ↑/↓ move the highlight, Enter picks, Esc (or a click outside) dismisses. With nothing typed it lists the recently opened pages.
 *
 * Place it in the Box of its anchor like a [HikiMenu]: [caretLine] (the caret's line in the anchor's coordinates, for
 * `/embed`) or else [placement] beside the anchor (above the select toolbar's button). Used by `/embed`, the select
 * toolbar's Embed elsewhere… and Move to…. The search's `#tag` / `type:` filters are not offered here: the editor has
 * no tag or type index of the pages (a typed `#` is matched as text).
 */
@Composable
fun PagePickerMenu(
    title: String,
    pages: List<LinkablePage>,
    onPick: (LinkablePage) -> Unit,
    onDismiss: () -> Unit,
    excluded: Set<PageId> = emptySet(),
    recentPageIds: List<PageId> = emptyList(),
    currentPageId: PageId? = null,
    placement: HikiMenuPlacement = HikiMenuPlacement.BelowWithGap,
    caretLine: PagePickerLine? = null,
) {
    var query by remember { mutableStateOf("") }
    var highlighted by remember { mutableIntStateOf(0) }
    val results = remember(pages, query, excluded, recentPageIds, currentPageId) { pagePickerResults(pages, query, excluded, recentPageIds, currentPageId) }
    val shown = results.pages
    val content: HikiMenuScope.() -> Unit = {
        field { colors ->
            LinkSearchField(
                query = query,
                onQueryChange = { newQuery ->
                    if (newQuery != query) highlighted = 0
                    query = newQuery
                },
                colors = colors,
                onMoveHighlight = { step -> highlighted = (highlighted + step).coerceIn(0, (shown.size - 1).coerceAtLeast(0)) },
                onConfirm = { shown.getOrNull(highlighted)?.let(onPick) },
                placeholder = "Search pages",
                testTag = PAGE_PICKER_FIELD_TAG,
                onEscape = onDismiss,
            )
        }
        // The field is a segment of its own: the title heads the pages' segment ("Embed blocks from · Recent").
        group(label = listOfNotNull(title, results.label).joinToString(" · ")) {
            if (shown.isEmpty()) {
                custom { colors ->
                    Text(
                        "No pages",
                        style = MaterialTheme.typography.bodyMedium,
                        color = colors.itemIcon,
                        modifier = Modifier.padding(horizontal = HikiMenuDefaults.ItemHorizontalPadding, vertical = 14.dp),
                    )
                }
            }
            shown.forEachIndexed { index, page ->
                item(
                    text = page.title.ifBlank { "Untitled" },
                    leadingIcon = menuIcon(EditorSymbols.Description),
                    supportingText = page.path.takeIf { it.isNotEmpty() }?.joinToString(" / "),
                    selected = index == highlighted,
                    // As the completion menus: the pointer moves the highlight.
                    modifier = Modifier
                        .testTag(pagePickerRowTag(page.id))
                        .pointerInput(index) {
                            awaitPointerEventScope {
                                while (true) {
                                    val event = awaitPointerEvent(PointerEventPass.Initial)
                                    if (event.type == PointerEventType.Enter || event.type == PointerEventType.Move) highlighted = index
                                }
                            }
                        },
                    onClick = { onPick(page) },
                )
            }
        }
    }
    val menuModifier = Modifier.width(HikiMenuDefaults.MaxWidth).testTag(PAGE_PICKER_MENU_TAG)
    if (caretLine == null) {
        // The search field moves the highlight with ↑/↓: the menu doesn't move focus with them.
        HikiMenu(expanded = true, onDismissRequest = onDismiss, modifier = menuModifier, arrowKeysMoveFocus = false, placement = placement, content = content)
        return
    }
    val gap = with(LocalDensity.current) { 4.dp.roundToPx() }
    val positionProvider = remember(caretLine, gap) { ClearOfLinePositionProvider(IntOffset(caretLine.x, caretLine.bottom), caretLine.top, caretLine.bottom, gap) }
    ClaimEditorKeys()
    Popup(popupPositionProvider = positionProvider, onDismissRequest = onDismiss, properties = PopupProperties(focusable = true)) {
        HikiMenuContent(modifier = menuModifier, arrowKeysMoveFocus = false, content = content)
    }
}

/** The page picker as it was called while it was a dialog: now [PagePickerMenu] below its anchor. */
@Deprecated("The page picker is a menu now", ReplaceWith("PagePickerMenu(title, pages, onPick, onDismiss, excluded)"))
@Composable
fun PagePickerDialog(
    title: String,
    pages: List<LinkablePage>,
    onPick: (LinkablePage) -> Unit,
    onDismiss: () -> Unit,
    excluded: Set<PageId> = emptySet(),
) = PagePickerMenu(title, pages, onPick, onDismiss, excluded)
