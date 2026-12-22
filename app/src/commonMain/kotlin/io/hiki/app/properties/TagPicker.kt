package io.hiki.app.properties

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import io.hiki.app.icons.PropertySymbols
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.core.properties.normalizeTag
import io.hiki.core.properties.tagProblem

/*
 * The tag picker (gap G30, properties.md §1.10): how a `Tag` value is chosen, on a page's property row, as an element
 * of a `[Tag]` list, and in a database cell. It offers the workspace's tags like the editor's `#tag` menu
 * (`TagSuggestions`: names starting with what is typed, most used first) and creates a new one with
 * `Create “#…”`. A value is normalized as the tags line stores tags (`normalizeTag`, `tagProblem`; `planSetTags`).
 * **Proposed** throughout (ui-properties.md "Tag values").
 */

/** What the tag picker lists for a query: existing tags, and the tag a "Create" entry would add. */
data class TagPickerEntries(val tags: List<WorkspaceTag>, val create: String?)

object TagPicker {
    /** At most this many existing tags are listed (the `#tag` menu's limit). */
    const val MAX_TAGS = 8

    /**
     * The tags of [tags] whose name starts with [query] (normalized: no `#`, trimmed; ignoring case), most used first,
     * then by name, without those in [exclude] (a list's own elements, ignoring case); and the "Create" tag: the
     * normalized query when it is a valid tag ([tag]) that no workspace tag has (any case) and isn't excluded.
     */
    fun entries(tags: List<WorkspaceTag>, query: String, exclude: Collection<String> = emptyList()): TagPickerEntries {
        val wanted = normalizeTag(query)
        val excluded = exclude.mapTo(HashSet()) { it.lowercase() }
        val matches = tags
            .filter { it.name.lowercase() !in excluded && it.name.startsWith(wanted, ignoreCase = true) }
            .sortedWith(compareByDescending<WorkspaceTag> { it.pageCount }.thenBy { it.name.lowercase() })
            .take(MAX_TAGS)
        val create = tag(query)?.takeIf { created ->
            tags.none { it.name.equals(created, ignoreCase = true) } && created.lowercase() !in excluded
        }
        return TagPickerEntries(matches, create)
    }

    /** [text] as a `Tag` value (`#Physics ` → `Physics`), or null when nothing valid is left (blank, `#`, too long). */
    fun tag(text: String): String? = normalizeTag(text).takeIf { it.isNotEmpty() && tagProblem(it) == null }

    /** The text a tag value shows: `#physics` (like the tags line). */
    fun label(tag: String): String = "#$tag"
}

/**
 * The tag picker as a menu (M3 Expressive, the app's [HikiMenu]): a search field "Find or create a tag", the matching
 * workspace tags (`#name`, hint "N pages", the current one selected), `Create “#…”`, then "Empty" when [onEmpty] is
 * given. Enter picks Create when offered, else the first tag. [loadTags] runs each time it opens.
 */
@Composable
internal fun TagPickerMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    loadTags: suspend () -> List<WorkspaceTag>,
    onPick: (String) -> Unit,
    selected: String? = null,
    exclude: Collection<String> = emptyList(),
    emptySelected: Boolean = false,
    onEmpty: (() -> Unit)? = null,
) {
    var tags by remember { mutableStateOf<List<WorkspaceTag>>(emptyList()) }
    LaunchedEffect(expanded) { if (expanded) tags = loadTags() }
    val searchState = remember(expanded) { TextFieldState() }
    val entries = TagPicker.entries(tags, searchState.text.toString(), exclude)
    fun pick(tag: String) {
        onDismiss()
        onPick(tag)
    }
    HikiMenu(expanded = expanded, onDismissRequest = onDismiss, arrowKeysMoveFocus = false) {
        field { colors ->
            DropdownSearchField(
                searchState = searchState,
                colors = colors,
                onMove = {},
                onConfirm = {
                    val create = entries.create
                    val first = entries.tags.firstOrNull()
                    when {
                        create != null -> pick(create)
                        first != null -> pick(first.name)
                    }
                },
                onDismiss = onDismiss,
                placeholder = "Find or create a tag",
                testTag = PropertiesTestTags.TAG_SEARCH,
            )
        }
        group {
            entries.create?.let { create ->
                item("Create “${TagPicker.label(create)}”", leadingIcon = { Icon(PropertySymbols.Add, null) }, onClick = { pick(create) })
            }
            if (entries.tags.isEmpty() && entries.create == null) item("No tags", onClick = {}, enabled = false)
            for (tag in entries.tags) {
                item(
                    TagPicker.label(tag.name),
                    selected = selected != null && tag.name.equals(selected, ignoreCase = true),
                    trailingText = if (tag.pageCount == 1) "1 page" else "${tag.pageCount} pages",
                    onClick = { pick(tag.name) },
                )
            }
        }
        if (onEmpty != null) {
            group {
                item("Empty", leadingIcon = { Icon(PropertySymbols.Block, null) }, selected = emptySelected, onClick = {
                    onDismiss()
                    onEmpty()
                })
            }
        }
    }
}
