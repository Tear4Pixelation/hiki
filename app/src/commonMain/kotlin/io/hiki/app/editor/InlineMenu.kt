package io.hiki.app.editor

import io.hiki.core.editing.SlashMenu
import io.hiki.core.editing.SlashCommandGroup
import io.hiki.core.editing.InlineMenuKind
import io.hiki.core.editing.InlineTrigger
import io.hiki.core.editing.SlashCommand
import io.hiki.core.markdown.CalloutType
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId

/** The kinds of inline menu: the two of core ([InlineMenuKind]) and the tag menu (typing `#tag`, docs/editor.md §12). */
enum class InlineMenuType {
    Slash,
    PageLink,
    Tag,
}

/**
 * The slash menu, `[[` picker or tag menu open in the active block (docs/editor.md, "Slash menu", "`[[` links" and
 * "Tags typed in the text"): its [type], the offset of its trigger (`/`, the first `[` of `[[`, or `#`) in the block's
 * raw text, the [query] typed after it, and the keyboard-[highlighted] entry.
 */
data class InlineMenuState(
    val blockId: BlockId,
    val type: InlineMenuType,
    val start: Int,
    val query: String,
    val highlighted: Int = 0,
) {
    /** A menu of core's triggers. */
    constructor(blockId: BlockId, trigger: InlineTrigger, query: String, highlighted: Int = 0) :
        this(blockId, trigger.kind.menuType, trigger.start, query, highlighted)

    /** Core's trigger of a slash menu or page picker; null for the tag menu (its rules are the app's, [TagTyping]). */
    val trigger: InlineTrigger?
        get() = when (type) {
            InlineMenuType.Slash -> InlineTrigger(InlineMenuKind.Slash, start)
            InlineMenuType.PageLink -> InlineTrigger(InlineMenuKind.PageLink, start)
            InlineMenuType.Tag -> null
        }
}

private val InlineMenuKind.menuType: InlineMenuType
    get() = when (this) {
        InlineMenuKind.Slash -> InlineMenuType.Slash
        InlineMenuKind.PageLink -> InlineMenuType.PageLink
    }

/** One entry of an inline menu. */
sealed interface InlineMenuEntry {
    /** A slash command. */
    data class Command(val command: SlashCommand) : InlineMenuEntry

    /** A slash command of the app's own (`/database`, `/link-property`; ui-databases.md). */
    data class AppCommand(val command: AppSlashCommand) : InlineMenuEntry

    /** An existing page to link to (`[[`). */
    data class Page(val page: LinkablePage) : InlineMenuEntry

    /** "Create page “title”" (`[[`): a new subpage of the current page, linked in one step. */
    data class CreatePage(val title: String) : InlineMenuEntry

    /** An existing tag of the workspace (`#`): moved to the page's tags line. */
    data class Tag(val name: String) : InlineMenuEntry

    /** "Create “#name”" (`#`): a tag not used anywhere yet, added to the page's tags line. */
    data class CreateTag(val name: String) : InlineMenuEntry
}

/**
 * Slash commands the app adds to core's [SlashCommand] list (core's list is the block kinds and page commands). Matched
 * with core's rules and shown in core's [SlashCommandGroup]s.
 */
enum class AppSlashCommand(
    val label: String,
    val group: SlashCommandGroup,
    val aliases: List<String>,
    /** The callout this command inserts (docs/callouts.md §3); null for other commands. */
    val callout: CalloutType? = null,
    /** Listed only when the query matches it, never in the full menu (the five callout types). */
    val onlyWhenTyped: Boolean = false,
    /** The shortcut shown at the item's end. */
    val shortcut: String? = null,
) {
    /** `/database`: a database block with one empty table view, its settings dialog open (VISION §4, G1). */
    Database("Database", SlashCommandGroup.Insert, listOf("table", "board", "view", "query", "db")),

    /**
     * `/link-property`: a live chip of another page's property (ui-databases.md "Property chips", D9.1): page →
     * property → optional label, inserted as the plain-text inline formula `{= "label" + page(…).getProperty(…) }`.
     */
    LinkProperty("Link property", SlashCommandGroup.Insert, listOf("link-property", "property", "value", "formula")),

    /**
     * `/embed` (docs/embeds.md §1.1): page search, then the range picker; the chosen stretch of that page shows here as
     * an embed block, kept in sync.
     */
    Embed("Embed blocks", SlashCommandGroup.Insert, listOf("embed", "transclude", "synced"), shortcut = "/embed"),

    /** `/remind`: a reminder chip, set in the Remind me popover (docs/scheduler.md §2.1). */
    Reminder("Reminder", SlashCommandGroup.Insert, listOf("remind", "reminder", "alarm", "@remind")),

    /** `/date`: the same chip without the bell (Q1); its popover's switch makes it a reminder. Listed under `/remind` too (mockup). */
    Date("Date", SlashCommandGroup.Insert, listOf("date", "calendar", "today", "@date", "remind")),

    /**
     * `/canvas` (docs/canvas.md §1): a new subpage that is a canvas, linked here like `/page`'s, and opened at once.
     */
    Canvas("Canvas", SlashCommandGroup.Insert, listOf("whiteboard", "board", "new canvas", "subcanvas")),

    /**
     * `/comment` (docs/comments.md §2): the command's text goes, and the composer opens on this block, as the handle
     * menu's Comment does. Listed only where the viewer may comment ([PageEditorState.canComment]).
     */
    Comment("Comment", SlashCommandGroup.Insert, listOf("discuss", "annotate", "remark")),

    /** `/image`: a placeholder that takes a picked, pasted or dropped file (docs/images.md, approved mockup). */
    Image("Image", SlashCommandGroup.Insert, listOf("picture", "photo", "upload", "img")),

    /** `/file`: a menu to attach a file of the workspace or upload one, as a chip in the text (docs/ui-files.md). */
    File("File", SlashCommandGroup.Insert, listOf("attach", "attachment", "upload", "document", "pdf")),

    /**
     * `/callout` (user decision 2026-11-27): one entry that makes a Note; the five types below show only when the query
     * matches them (`/note`, `/tip`, `/warn` …). The caret goes into the new callout's body.
     */
    Callout("Callout", SlashCommandGroup.BasicBlocks, listOf("alert", "admonition"), CalloutType.Note, shortcut = "> [!"),
    CalloutNote("Note", SlashCommandGroup.BasicBlocks, listOf("note", "info", "callout", "alert"), CalloutType.Note, onlyWhenTyped = true, shortcut = "[!NOTE]"),
    CalloutTip("Tip", SlashCommandGroup.BasicBlocks, listOf("tip", "hint", "callout", "alert"), CalloutType.Tip, onlyWhenTyped = true, shortcut = "[!TIP]"),
    CalloutImportant("Important", SlashCommandGroup.BasicBlocks, listOf("important", "callout", "alert"), CalloutType.Important, onlyWhenTyped = true, shortcut = "[!IMPORTANT]"),
    CalloutWarning("Warning", SlashCommandGroup.BasicBlocks, listOf("warning", "warn", "callout", "alert"), CalloutType.Warning, onlyWhenTyped = true, shortcut = "[!WARNING]"),
    CalloutCaution("Caution", SlashCommandGroup.BasicBlocks, listOf("caution", "danger", "callout", "alert"), CalloutType.Caution, onlyWhenTyped = true, shortcut = "[!CAUTION]"),
    ;

    /** `/database` and `/link-property` need the page's databases. */
    val needsDatabases: Boolean get() = this == Database || this == LinkProperty
}

/** The slash menu's entries: core's commands and the app's, grouped and ranked like core's filter. */
object AppSlashMenu {
    fun entries(query: String): List<InlineMenuEntry> {
        val core = SlashMenu.filter(query)
        val app = AppSlashCommand.entries
            .filter { command -> !command.onlyWhenTyped || query.isNotBlank() }
            .mapNotNull { command -> score(command, query)?.let { command to it } }
        if (app.isEmpty()) return core.map { InlineMenuEntry.Command(it) }
        val ranked = core.mapIndexed { index, command -> RankedEntry(InlineMenuEntry.Command(command), command.group, SlashMenu.matchScore(command, query) ?: 0, index) } +
            app.map { (command, score) -> RankedEntry(InlineMenuEntry.AppCommand(command), command.group, score, orderOf(command)) }
        val bestByGroup = ranked.groupBy { it.group }.mapValues { (_, members) -> members.minOf { it.score } }
        return ranked.sortedWith(compareBy({ bestByGroup.getValue(it.group) }, { it.group.ordinal }, { it.score }, { it.order })).map { it.entry }
    }

    /** Images lead their group (user decision 2026-12-23: the most used on a phone), then files; the others follow core's commands. */
    private fun orderOf(command: AppSlashCommand): Int = when (command) {
        AppSlashCommand.Image -> -2
        AppSlashCommand.File -> -1
        else -> SlashCommand.entries.size + command.ordinal
    }

    /** The text after `/file ` of [query], for the file menu's search; null when [query] isn't that. */
    fun fileSearchIn(query: String): String? = query.takeIf { it.startsWith("file ", ignoreCase = true) }?.substring("file ".length)

    private data class RankedEntry(val entry: InlineMenuEntry, val group: SlashCommandGroup, val score: Int, val order: Int)

    /** Core's matching rules for an app command (label, words, compact label, aliases, substrings). */
    fun score(command: AppSlashCommand, query: String): Int? {
        val wanted = query.trim().lowercase()
        if (wanted.isEmpty()) return 0
        val label = command.label.lowercase()
        val aliases = command.aliases.map { it.lowercase() }
        val compact = wanted.replace(" ", "")
        return when {
            label.startsWith(wanted) -> 0
            label.split(' ').any { it.startsWith(wanted) } -> 1
            label.replace(" ", "").startsWith(compact) -> 1
            aliases.any { it.startsWith(wanted) } -> 2
            wanted.length >= 2 && label.contains(wanted) -> 3
            wanted.length >= 2 && aliases.any { it.contains(wanted) } -> 4
            else -> null
        }
    }
}

/** The `[[` picker's choice of pages (pure; tested). */
object PagePicker {
    /** At most this many pages are listed (plus "Create page"). */
    const val MAX_PAGES = 8

    /**
     * The pages matching [query], best first, by the shared [PageMatcher] (words in any order in the title or its
     * ancestors' titles; `C A` finds `A / B / C`). The current page itself is left out.
     */
    fun rank(pages: List<LinkablePage>, query: String, currentPageId: PageId, recentPageIds: List<PageId>): List<LinkablePage> =
        PageMatcher.rank(pages, query, recentPageIds, currentPageId).filter { it.id != currentPageId }

    /**
     * The picker's entries: the best [MAX_PAGES] pages, then "Create page “query”" when the query is not blank and no
     * page has exactly that title (**proposed** — the spec asks for it when nothing matches; it also helps when only
     * longer titles match).
     */
    fun entries(pages: List<LinkablePage>, query: String, currentPageId: PageId, recentPageIds: List<PageId>): List<InlineMenuEntry> {
        val ranked = rank(pages, query, currentPageId, recentPageIds).take(MAX_PAGES).map { InlineMenuEntry.Page(it) }
        val title = query.trim()
        val exists = pages.any { it.title.equals(title, ignoreCase = true) }
        return if (title.isNotEmpty() && !exists) ranked + InlineMenuEntry.CreatePage(title) else ranked
    }
}
