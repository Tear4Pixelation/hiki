package io.hiki.app.comments

import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import io.hiki.app.editor.LinkablePage
import io.hiki.app.editor.PagePicker
import io.hiki.app.editor.PageRoutes
import io.hiki.app.editor.menuIcon
import io.hiki.app.icons.EditorSymbols
import io.hiki.app.ui.menu.HikiMenuContent
import io.hiki.core.comments.CommentLinks
import io.hiki.core.markdown.PageLinkSyntax
import io.hiki.core.model.PageId
import io.hiki.core.model.isValidUuid
import kotlinx.coroutines.flow.distinctUntilChanged

/*
 * Page links in comments (roadmap "Link Pages from Comments"): `[[` in a comment field opens the `[[` page menu of the
 * editor (PagePicker's matching, the same rows), a pasted Hiki page address becomes a link, and the Markdown is the
 * editor's, `[Title](hiki:page/<id>)` (docs/links.md §1.3), so links follow renames. A comment shows a link with the
 * target's current title when the viewer can see the target, and "No access" otherwise (never the stored snapshot).
 */

/** The pages a comment can link to and show: the workspace's tree as the viewer sees it, set by the shell. */
class CommentLinkPages(
    val pages: List<LinkablePage>,
    val recentPageIds: List<PageId> = emptyList(),
    val openPage: (PageId) -> Unit = {},
) {
    private val titles: Map<PageId, String> = pages.associate { it.id to it.title }

    /** The title the viewer may see ("Untitled" for a blank one), or null: they can't see the page (or it is gone). */
    fun titleOf(pageId: PageId): String? = titles[pageId]?.ifBlank { UNTITLED }

    companion object {
        const val UNTITLED = "Untitled"
        val NONE = CommentLinkPages(emptyList())
    }
}

/** Pure rules of page links in comment fields and bodies (tested). */
object CommentPageLinkSyntax {
    /** What a link shows to a viewer who can't see its target. */
    const val NO_ACCESS = "No access"

    /** The longest `[[` query the menu follows. */
    private const val MAX_QUERY = 60

    /** One page link in a comment's Markdown and what it shows: [visible] false is the "No access" link. */
    data class ShownLink(val raw: TextRange, val target: PageId, val shown: String, val visible: Boolean)

    fun linksIn(markdown: String, titleOf: (PageId) -> String?): List<ShownLink> = CommentLinks.pageLinksIn(markdown).map { link ->
        val title = titleOf(link.target)
        ShownLink(
            TextRange(link.start, link.endExclusive),
            link.target,
            shown = when {
                title == null -> NO_ACCESS
                link.custom -> link.label
                else -> title
            },
            visible = title != null,
        )
    }

    /** [markdown] for a one-line preview: mentions as "@Name", page links as what they show ("No access" included). */
    fun plain(markdown: String, titleOf: (PageId) -> String?): String {
        val withMentions = MentionSyntax.plain(markdown)
        val links = linksIn(withMentions, titleOf)
        if (links.isEmpty()) return withMentions
        return buildString {
            var index = 0
            for (link in links) {
                append(withMentions, index, link.raw.start)
                append(link.shown)
                index = link.raw.end
            }
            append(withMentions, index, withMentions.length)
        }
    }

    /**
     * The `[[` query being typed at [caret] in [text]: `[[` then up to 60 characters without a line break or bracket.
     * Returns the offset of the first `[` and the query, or null.
     */
    fun queryAt(text: String, caret: Int): Pair<Int, String>? {
        if (caret < 2 || caret > text.length) return null
        var index = caret - 1
        while (index >= 1 && caret - index <= MAX_QUERY + 1) {
            val character = text[index]
            if (character == '\n' || character == ']' || character == '(' || character == ')') return null
            if (character == '[') {
                if (text[index - 1] != '[') return null
                // A third `[` before them is text, not the trigger.
                if (index >= 2 && text[index - 2] == '[') return null
                return (index - 1) to text.substring(index + 1, caret)
            }
            index--
        }
        return null
    }

    /** The menu's pages for [query]: the editor's `[[` ranking ([PagePicker.rank]), at most [PagePicker.MAX_PAGES]. */
    fun candidates(pages: CommentLinkPages, query: String, currentPageId: PageId): List<LinkablePage> =
        PagePicker.rank(pages.pages, query, currentPageId, pages.recentPageIds).take(PagePicker.MAX_PAGES)

    /** The Markdown of a link to [page]: a default link with its title as snapshot. */
    fun markdown(page: LinkablePage): String = PageLinkSyntax.write(page.id, page.title.ifBlank { CommentLinkPages.UNTITLED }, custom = false)

    /**
     * [pasted] as a page link when it is one Hiki page address (`hiki:page/<id>`, also a block's or thread's route, which
     * links its page), titled with [titleOf] (no text when the viewer can't see it). Null for anything else; a pasted
     * `[Title](hiki:page/<id>)` is Markdown already and stays as it is.
     */
    fun pastedLink(pasted: String, titleOf: (PageId) -> String?): String? {
        val trimmed = pasted.trim()
        if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return null
        val route = PageRoutes.parse(trimmed) ?: return null
        if (!isValidUuid(route.pageId.value)) return null
        return PageLinkSyntax.write(route.pageId, titleOf(route.pageId) ?: "", custom = false)
    }
}

/** A comment field's paste rule: one pasted Hiki page address becomes its page link (the caret after it). */
internal fun pageLinkPasteTransformation(titleOf: () -> (PageId) -> String?): InputTransformation = InputTransformation {
    if (changes.changeCount != 1) return@InputTransformation
    val range = changes.getRange(0)
    // A paste inserts the address at once; typing it inserts one character at a time.
    if (range.length < PageRoutes.PREFIX.length + 1) return@InputTransformation
    val inserted = toString().substring(range.start, range.end)
    val link = CommentPageLinkSyntax.pastedLink(inserted, titleOf()) ?: return@InputTransformation
    replace(range.start, range.end, link)
    selection = TextRange(range.start + link.length)
}

/** The `[[` menu of a comment field: the query at the caret, the pages found and the highlighted one. */
internal class PageLinkMenuState(private val state: TextFieldState) {
    var query: Pair<Int, String>? by mutableStateOf(null)
    var candidates: List<LinkablePage> by mutableStateOf(emptyList())
    var highlighted: Int by mutableIntStateOf(0)

    /** Esc leaves the typed `[[` as text: the menu stays shut until the query starts elsewhere. */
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

    fun pick(page: LinkablePage) {
        val (at, typed) = query ?: return
        val current = state.text.toString()
        val end = at + 2 + typed.length
        // The typed "[[query" is still where it was unless the text changed meanwhile; a "]]" right after it goes too.
        if (current.length < end || current.substring(at, end) != "[[$typed") return
        val replaceEnd = if (current.startsWith("]]", end)) end + 2 else end
        val markdown = CommentPageLinkSyntax.markdown(page) + " "
        state.edit {
            replace(at, replaceEnd, markdown)
            placeCursorBeforeCharAt(at + markdown.length)
        }
        query = null
        candidates = emptyList()
    }
}

@Composable
internal fun rememberPageLinkMenu(state: TextFieldState, comments: PageComments): PageLinkMenuState {
    val menu = remember(state) { PageLinkMenuState(state) }
    LaunchedEffect(menu, comments) {
        snapshotFlow { CommentPageLinkSyntax.queryAt(state.text.toString(), state.selection.start.takeIf { state.selection.collapsed } ?: -1) }
            .distinctUntilChanged()
            .collect { found ->
                menu.query = found
                if (found == null || found.first != menu.dismissedAt) menu.dismissedAt = null
                menu.candidates = if (found == null) emptyList() else CommentPageLinkSyntax.candidates(comments.linkPages, found.second, comments.pageId)
                menu.highlighted = 0
            }
    }
    return menu
}

/** Test tag of a page row in a comment field's `[[` menu. */
fun commentPageLinkRowTag(pageId: PageId): String = "comment-page-link-${pageId.value}"

/** The `[[` menu below its field: not focusable (the field keeps the keys), the editor's `[[` rows. */
@Composable
internal fun PageLinkMenuPopup(menu: PageLinkMenuState, offset: IntOffset) {
    if (!menu.isOpen) return
    Popup(offset = offset, properties = PopupProperties(focusable = false)) {
        val requesters = remember(menu.candidates.size) { List(menu.candidates.size) { BringIntoViewRequester() } }
        LaunchedEffect(menu.highlighted, menu.candidates) { requesters.getOrNull(menu.highlighted)?.bringIntoView() }
        HikiMenuContent(arrowKeysMoveFocus = false, maxHeight = 320.dp, modifier = Modifier.testTag("comment-page-link-menu")) {
            group {
                menu.candidates.forEachIndexed { index, page ->
                    item(
                        text = page.title.ifBlank { CommentLinkPages.UNTITLED },
                        leadingIcon = menuIcon(EditorSymbols.Description),
                        supportingText = page.path.takeIf { it.isNotEmpty() }?.joinToString(" / "),
                        selected = index == menu.highlighted,
                        modifier = Modifier.testTag(commentPageLinkRowTag(page.id))
                            .then(requesters.getOrNull(index)?.let { Modifier.bringIntoViewRequester(it) } ?: Modifier),
                        onClick = { menu.pick(page) },
                    )
                }
            }
        }
    }
}
