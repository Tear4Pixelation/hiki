package io.hiki.app.commands

import androidx.compose.ui.graphics.vector.ImageVector
import io.hiki.core.markdown.TextRange
import io.hiki.core.search.QueryGrammar
import io.hiki.core.search.SearchQueries
import io.hiki.core.search.SearchQuery
import io.hiki.core.search.TextSearch
import io.hiki.core.search.WordMatcher

/**
 * What a command acts on, the "Page" of "Page: Share" (hiki "Features" → Command pallette: search's look, with actions
 * instead of pages). The order is the palette's order with an empty query. Kept apart from the action so rendering can
 * change (a muted scope, a scope icon) without touching the commands.
 */
enum class CommandScope(val label: String) {
    Page("Page"),

    /** The open canvas (docs/canvas.md §4.4): "Canvas: Zoom to fit", "Canvas: Zoom to selection". */
    Canvas("Canvas"),

    /** The open page's Share dialog (guest-accounts.md §13 ★D3): "Share: Invite a guest". */
    Share("Share"),

    /** The organization's People page (§13 ★D3, Owners and Admins): "People: Invite someone". */
    People("People"),
    Edit("Edit"),
    Search("Search"),
    Type("Type"),
    Files("Files"),
    Trash("Trash"),
    Sync("Sync"),
    Settings("Settings"),
    /** The open workspace's settings (ui-settings-split.md §2.5): "Workspace: Open settings". */
    Workspace("Workspace"),
    Appearance("Appearance"),
    Sidebar("Sidebar"),
    Navigate("Navigate"),
}

/**
 * One command of the palette, shown as "<scope>: <action>" ("Page: Share"). [id] is stable (list keys, tests);
 * [shortcut] is the key label shown at the row's end ("Ctrl+Z", "⌘Z"); [keywords] match too but are never shown
 * ("delete" finds "Page: Move to trash"). The shell lists commands that can run now; the few that are listed while they
 * can't (guest-accounts.md §13 ★D4: the invite entries) carry [disabledReason], shown under the label, and don't run.
 */
data class PaletteCommand(
    val id: String,
    val scope: CommandScope,
    val action: String,
    val icon: ImageVector,
    val shortcut: String? = null,
    val keywords: List<String> = emptyList(),
    val disabledReason: String? = null,
    val run: () -> Unit,
) {
    /** The name as the palette shows it today: "Page: Share". */
    val label: String get() = "${scope.label}$SCOPE_SEPARATOR$action"

    companion object {
        const val SCOPE_SEPARATOR: String = ": "
    }
}

/**
 * A primary-modifier shortcut's label, as the undo buttons write theirs: "Ctrl+K", "Ctrl+Shift+S"; on Apple "⌘K",
 * "⇧⌘S".
 */
fun commandShortcutLabel(key: String, isApple: Boolean, shift: Boolean = false): String = when {
    isApple && shift -> "⇧⌘$key"
    isApple -> "⌘$key"
    shift -> "Ctrl+Shift+$key"
    else -> "Ctrl+$key"
}

/** What the palette's list shows: section headers (search's), commands and the no-match line. */
sealed interface PaletteListItem {
    val key: String

    data class Header(val label: String, val count: Int?) : PaletteListItem {
        override val key: String get() = "header:$label"
    }

    /** A command with the matched characters of its scope and of its action, each counted from its own start. */
    data class Command(
        val command: PaletteCommand,
        val scopeHighlights: List<TextRange> = emptyList(),
        val actionHighlights: List<TextRange> = emptyList(),
    ) : PaletteListItem {
        override val key: String get() = "command:${command.id}"

        /** Both highlights in [PaletteCommand.label] ("<scope>: <action>"). */
        val labelHighlights: List<TextRange>
            get() {
                val actionStart = command.scope.label.length + PaletteCommand.SCOPE_SEPARATOR.length
                return scopeHighlights + actionHighlights.map { TextRange(it.start + actionStart, it.end + actionStart) }
            }
    }

    data class Message(val text: String) : PaletteListItem {
        override val key: String get() = "message"
    }
}

/**
 * Command matching on search's query engine (core `SearchQueries` with [QueryGrammar.Commands], `WordMatcher`;
 * hiki/docs/ui-search-filters.md "Who reuses what"): words in any order, a colon separates words, "quoted phrases"
 * stay together.
 */
object CommandMatching {
    /** [query] parsed with the palette's grammar. */
    fun parse(query: String): SearchQuery = SearchQueries.parse(query, QueryGrammar.Commands)

    /**
     * How well [command] matches [query] (already normalized, not empty), or null: every term of the query must occur
     * in the scope, the action or a keyword, ignoring case ("page share", "page: sh" and "share" all find "Page: Share").
     * Lower is better: the action or the whole name starts with the query, then a word of the name does, then the name
     * contains it, then every word starts a word of the name, then only scattered words or keywords match.
     */
    fun rank(command: PaletteCommand, query: String): Int? = rank(command, parse(query))

    /** [rank] for an already parsed query. */
    fun rank(command: PaletteCommand, query: SearchQuery): Int? {
        if (!WordMatcher.matchesAll(listOf(command.scope.label, command.action) + command.keywords, query)) return null
        val words = query.terms.map { it.text }
        val phrase = words.joinToString(" ")
        val name = "${command.scope.label} ${command.action}"
        val nameWords = nameWords(name)
        return when {
            command.action.startsWith(phrase, ignoreCase = true) || name.startsWith(phrase, ignoreCase = true) -> 0
            nameWords.any { it.startsWith(phrase, ignoreCase = true) } -> 1
            TextSearch.contains(name, phrase) -> 2
            words.all { word -> nameWords.any { it.startsWith(word, ignoreCase = true) } } -> 3
            else -> 4
        }
    }

    /** [text]'s characters to highlight: every occurrence of every query term, merged where they overlap or touch. */
    fun highlights(text: String, query: String): List<TextRange> = highlights(text, parse(query))

    fun highlights(text: String, query: SearchQuery): List<TextRange> = WordMatcher.highlightRanges(text, query)

    private fun nameWords(name: String): List<String> = name.split(' ', '-', '/').filter { it.isNotEmpty() }
}

/**
 * The palette's rows for [rawQuery] under one "Commands n" header: empty, every command in [CommandScope] order (within a
 * scope, the shell's order); otherwise the matches, best first and equally good ones in that same order, or a message
 * when nothing matches.
 */
fun buildPaletteList(commands: List<PaletteCommand>, rawQuery: String): List<PaletteListItem> {
    val query = TextSearch.normalizeQuery(rawQuery)
    val rows = if (query.isEmpty()) {
        commands.sortedBy { it.scope.ordinal }.map { PaletteListItem.Command(it) }
    } else {
        val parsed = CommandMatching.parse(query)
        commands
            .mapIndexedNotNull { order, command -> CommandMatching.rank(command, parsed)?.let { rank -> Triple(rank, order, command) } }
            .sortedWith(compareBy({ it.first }, { it.third.scope.ordinal }, { it.second }))
            .map { (_, _, command) ->
                PaletteListItem.Command(command, CommandMatching.highlights(command.scope.label, parsed), CommandMatching.highlights(command.action, parsed))
            }
    }
    if (rows.isEmpty()) return if (query.isEmpty()) emptyList() else listOf(PaletteListItem.Message("No commands match “$query”"))
    return listOf(PaletteListItem.Header("Commands", rows.size)) + rows
}
