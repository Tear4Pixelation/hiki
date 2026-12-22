package io.hiki.app.editor.find

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.hiki.app.editor.CaretPlacement
import io.hiki.app.editor.FindReplaceWrite
import io.hiki.app.editor.PageEditorState
import io.hiki.core.editing.Caret
import io.hiki.core.find.FindContext
import io.hiki.core.find.FindDeadline
import io.hiki.core.find.FindMatch
import io.hiki.core.find.FindMatcher
import io.hiki.core.find.FindPage
import io.hiki.core.find.FindQuery
import io.hiki.core.find.FindReplacePlan
import io.hiki.core.find.FindReplacePlanner
import io.hiki.core.find.FindRequest
import io.hiki.core.find.FindResult
import io.hiki.core.find.FindScope
import io.hiki.core.find.FindUnitKey
import io.hiki.core.find.FindUnits
import io.hiki.core.find.NotReplaceableReason
import io.hiki.core.find.ReplacementExpander
import io.hiki.core.find.TextOffsetMapping
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId

/**
 * The page the find bar works on: the seam between [FindReplaceState] and the editor ([PageEditorFindTarget] for
 * [PageEditorState]; tests use a fake).
 */
interface FindTarget {
    val readOnly: Boolean

    /** The page as it is now (typing included). */
    fun findPage(): FindPage

    /** Writes what [plan] plans from the page as it is now, as one undo step labelled [label]; null if refused. */
    fun replace(label: String, plan: (FindPage) -> FindReplacePlan?): FindReplaceWrite?

    /** Where the focus is before the bar opens (Esc goes back there, §1). */
    fun focusOrigin(): FindFocusOrigin

    /** Puts the focus back to [origin] (its offset already mapped through edits made meanwhile). */
    fun restoreFocus(origin: FindFocusOrigin)
}

/** Where Ctrl+F was pressed: a caret in a block (with that block's text then, to map the offset), the title, or elsewhere. */
sealed interface FindFocusOrigin {
    data class InBlock(val blockId: BlockId, val offset: Int, val textThen: String) : FindFocusOrigin
    data object InTitle : FindFocusOrigin
    data object Elsewhere : FindFocusOrigin
}

/**
 * Where "Search in" (§3.2) is kept: the personal setting `ui.findScope` next to `ui.colorStyle` (Q17 approved),
 * [DevicePreferencesFindScopeStore] in the app; [InMemoryFindScopeStore] for tests.
 */
interface FindScopeStore {
    fun load(): FindScope
    fun save(scope: FindScope)
}

class InMemoryFindScopeStore(private var scope: FindScope = FindScope.Default) : FindScopeStore {
    override fun load(): FindScope = scope
    override fun save(scope: FindScope) {
        this.scope = scope
    }
}

/** "Search in" as the device preference `ui.findScope` ([io.hiki.app.settings.DevicePreferences.findScope]). */
class DevicePreferencesFindScopeStore(private val preferences: io.hiki.app.settings.DevicePreferences) : FindScopeStore {
    override fun load(): FindScope = preferences.findScope.value
    override fun save(scope: FindScope) = preferences.setFindScope(scope)
}

/** The last query and options of a window, for the next Ctrl+F (§1, §5.1: per window, per session, not stored). */
class FindSessionMemory {
    var query: FindQuery = FindQuery("")
    var replacement: String = ""
}

/** What Replace all did, for the snackbar: "Replaced 17 · 2 skipped" (+ " (3 in Deploy guide)": [replacedInOtherPages], Q19) with Undo. */
data class ReplaceAllOutcome(val replaced: Int, val skipped: Int, val replacedInOtherPages: Map<PageId, Int>, val write: FindReplaceWrite?)

/**
 * The find bar's state and commands (docs/ui-find-replace.md): query and options, scope, the matches and the current
 * one, next / previous with wrap-around, Replace (one undo step each) and Replace all (one compound operation, one undo
 * step), open / close restoring the focus. No UI here: the bar ([FindBar] over [FindBarState]), the shortcuts, the
 * palette entries and the web key intercepts build on it (§1, §2, §7).
 *
 * Searching is synchronous and bounded by [FindDeadline.DEFAULT_BUDGET] on every platform (the deadline spike,
 * docs/find-replace-progress.md): typing a query re-runs it at once (latest wins). The page editor calls [refresh]
 * after the page changes (local and remote edits, debounced 100 ms, §6.4: PageEditor's snapshotFlow on the blocks).
 */
@Stable
class FindReplaceState(
    private val target: FindTarget,
    private val context: FindContext,
    private val scopeStore: FindScopeStore = InMemoryFindScopeStore(),
    private val memory: FindSessionMemory = FindSessionMemory(),
) {
    var isOpen: Boolean by mutableStateOf(false)
        private set

    /** The replace row is shown (never on a read-only page, §6.5). */
    var expanded: Boolean by mutableStateOf(false)
        private set

    var query: FindQuery by mutableStateOf(memory.query)
        private set

    var replacement: String by mutableStateOf(memory.replacement)

    var scope: FindScope by mutableStateOf(scopeStore.load())
        private set

    /** The last search's result (empty query, matches, invalid pattern, too slow). */
    var result: FindResult by mutableStateOf(FindResult.Empty)
        private set

    /** Index into [matches] of the current match, or -1. */
    var currentIndex: Int by mutableStateOf(-1)
        private set

    private var origin: FindFocusOrigin = FindFocusOrigin.Elsewhere

    val matches: List<FindMatch> get() = (result as? FindResult.Found)?.matches.orEmpty()

    val current: FindMatch? get() = matches.getOrNull(currentIndex)

    val canReplace: Boolean get() = !target.readOnly

    /** Why Replace is disabled for the current match (its tooltip, §2.4), or null when it can replace. */
    val currentNotReplaceable: NotReplaceableReason? get() = if (target.readOnly) NotReplaceableReason.ReadOnly else current?.notReplaceable

    /** The count slot (§2.4): "3 of 17", "3 of 10,000+", "No results", "Invalid", "Too slow"; null for an empty query. */
    val countLabel: String?
        get() = when (val shown = result) {
            FindResult.Empty -> null
            is FindResult.InvalidPattern -> "Invalid"
            FindResult.TooSlow -> "Too slow"
            is FindResult.Found -> when {
                shown.matches.isEmpty() -> "No results"
                shown.matches.size > FindMatcher.DISPLAY_CAP || !shown.complete -> "${currentIndex + 1} of ${formatCount(FindMatcher.DISPLAY_CAP)}+"
                else -> "${currentIndex + 1} of ${shown.matches.size}"
            }
        }

    /** The error tooltip above the field (§2.4), or null. */
    val errorMessage: String?
        get() = when (val shown = result) {
            is FindResult.InvalidPattern -> shown.message
            FindResult.TooSlow -> "This pattern takes too long"
            else -> null
        }

    /**
     * Ctrl+F (or Ctrl+H with [expand]): opens the bar, seeded with [seed] (the editor's one-line selection, §1) or the
     * last query of this window. Pressed again while open it only re-seeds. The current match is the first at or after
     * the caret.
     */
    fun open(seed: String? = null, expand: Boolean = false) {
        if (!isOpen) origin = target.focusOrigin()
        isOpen = true
        if (expand && !target.readOnly) expanded = true
        val seeded = seed?.takeIf { it.isNotEmpty() && '\n' !in it && it.length <= MAX_SEED_LENGTH }
        if (seeded != null && seeded != query.text) query = query.copy(text = seeded)
        search(startAtOrigin = true)
    }

    /** Esc / ✕ (§1): closes in one press, drops the highlights and puts the focus back where it was. */
    fun close(restoreFocus: Boolean = true) {
        if (!isOpen) return
        isOpen = false
        expanded = false
        memory.query = query
        memory.replacement = replacement
        result = FindResult.Empty
        currentIndex = -1
        if (restoreFocus) target.restoreFocus(mappedOrigin())
    }

    /** The chevron (§2.1): shows or hides the replace row. */
    fun toggleReplace(open: Boolean = !expanded) {
        expanded = open && !target.readOnly
    }

    fun setQueryText(text: String) = updateQuery(query.copy(text = text))
    fun toggleMatchCase() = updateQuery(query.copy(matchCase = !query.matchCase))
    fun toggleWholeWord() = updateQuery(query.copy(wholeWord = !query.wholeWord))
    fun toggleRegex() = updateQuery(query.copy(regex = !query.regex))

    fun updateScope(newScope: FindScope) {
        if (newScope == scope) return
        scope = newScope
        scopeStore.save(newScope)
        refresh()
    }

    private fun updateQuery(newQuery: FindQuery) {
        if (newQuery == query) return
        query = newQuery
        memory.query = newQuery
        search(startAtOrigin = true)
    }

    /** Re-runs the search on the page as it is now, keeping the current match by identity (§4, §6.4). */
    fun refresh() {
        if (!isOpen) return
        val previous = current
        search(startAtOrigin = false)
        if (previous != null) currentIndex = indexAtOrAfter(previous.key, previous.range.start)
    }

    fun next() = step(1)
    fun previous() = step(-1)

    /** A click on a highlighted match makes it current (§1). */
    fun select(match: FindMatch) {
        val index = matches.indexOf(match)
        if (index >= 0) currentIndex = index
    }

    private fun step(direction: Int) {
        val count = matches.size
        if (count == 0) return
        currentIndex = if (currentIndex < 0) 0 else (currentIndex + direction + count) % count
    }

    /**
     * Replace (§6.2): the current match as it is now, one undo step "Replace", then the next match becomes current.
     * Null when refused (read-only, no current match, not replaceable, or it changed under the user).
     */
    fun replace(): FindReplaceWrite? {
        if (target.readOnly) return null
        val match = current ?: return null
        if (!match.replaceable) return null
        val inserted = ReplacementExpander.expand(replacement, match, query.regex).length
        val write = target.replace(REPLACE_LABEL) { page ->
            FindReplacePlanner.replaceOne(request(page), match.key, match.range, replacement)
        }
        search(startAtOrigin = false)
        currentIndex = indexAtOrAfter(match.key, match.range.start + inserted)
        return write?.takeIf { it.plan.replaced > 0 }
    }

    /** Replace all (§6.3): every replaceable match, one compound operation, one undo step "Replace all". */
    fun replaceAll(): ReplaceAllOutcome? {
        if (target.readOnly) return null
        val write = target.replace(REPLACE_ALL_LABEL) { page -> FindReplacePlanner.replaceAll(request(page), replacement) } ?: return null
        search(startAtOrigin = false)
        val plan = write.plan
        return ReplaceAllOutcome(plan.replaced, plan.skipped, plan.replacedInOtherPages, write)
    }

    private fun request(page: FindPage) = FindRequest(page, query, scope, context)

    private fun search(startAtOrigin: Boolean) {
        val units = FindUnits.of(target.findPage(), scope, context)
        result = FindMatcher.find(units, query, FindDeadline(FindDeadline.DEFAULT_BUDGET))
        lastUnits = units
        lastUnitOrder = units.mapIndexed { index, unit -> unit.key to index }.toMap()
        val found = matches
        currentIndex = when {
            found.isEmpty() -> -1
            !startAtOrigin -> currentIndex.coerceIn(0, found.lastIndex)
            else -> when (val at = mappedOrigin()) {
                is FindFocusOrigin.InBlock -> indexAtOrAfter(FindUnitKey.Block(at.blockId), at.offset, rawOffsets = true)
                else -> 0
            }
        }
    }

    private var lastUnits: List<io.hiki.core.find.FindUnit> = emptyList()
    private var lastUnitOrder: Map<FindUnitKey, Int> = emptyMap()

    /** The first match at or after [offset] in unit [key] (else the next unit's first, wrapping to the first). */
    private fun indexAtOrAfter(key: FindUnitKey, offset: Int, rawOffsets: Boolean = false): Int {
        val found = matches
        if (found.isEmpty()) return -1
        val unitIndex = lastUnitOrder[key] ?: return 0
        val index = found.indexOfFirst { match ->
            match.unitIndex > unitIndex || (match.unitIndex == unitIndex && (if (rawOffsets) rawStartOf(match) else match.range.start) >= offset)
        }
        return if (index < 0) 0 else index
    }

    /** A block match's start as a raw offset (the caret is raw); its unit offset where there is no raw mapping. */
    private fun rawStartOf(match: FindMatch): Int = rawRangeOf(match)?.start ?: match.range.start

    /**
     * The highlight seams (§4): [match]'s range in its unit's source (raw Markdown of the active block, a cell's Markdown,
     * the title), and in an inactive block's display text (`DisplayProjection`); null when the unit has none.
     */
    fun rawRangeOf(match: FindMatch): io.hiki.core.markdown.TextRange? = lastUnits.getOrNull(match.unitIndex)?.rawRangeOf(match.range)

    fun displayRangeOf(match: FindMatch): io.hiki.core.markdown.TextRange? = lastUnits.getOrNull(match.unitIndex)?.displayRangeOf(match.range)

    /**
     * The line [match] is on, as the user reads it (the unit's searched text, cut to [maxLength] around the match): what
     * a screen reader announces when the match becomes current (§9).
     */
    fun lineOf(match: FindMatch, maxLength: Int = 120): String? {
        val text = lastUnits.getOrNull(match.unitIndex)?.text ?: return null
        val start = match.range.start.coerceIn(0, text.length)
        val lineStart = text.lastIndexOf('\n', start - 1) + 1
        val lineEnd = text.indexOf('\n', start).let { if (it < 0) text.length else it }
        var from = lineStart
        var to = lineEnd
        if (to - from > maxLength) {
            from = maxOf(lineStart, start - maxLength / 3)
            to = minOf(lineEnd, from + maxLength)
        }
        val line = text.substring(from, to).trim()
        return line.ifEmpty { null }?.let { (if (from > lineStart) "…" else "") + it + (if (to < lineEnd) "…" else "") }
    }

    /** [origin] with its offset mapped through what changed in its block since the bar opened (§1, Esc). */
    private fun mappedOrigin(): FindFocusOrigin {
        val at = origin as? FindFocusOrigin.InBlock ?: return origin
        val now = target.findPage().blocks.firstOrNull { it.id == at.blockId }?.text ?: return FindFocusOrigin.Elsewhere
        if (now == at.textThen) return at
        return at.copy(offset = TextOffsetMapping(at.textThen, now).map(at.offset), textThen = now)
    }

    companion object {
        const val REPLACE_LABEL = "Replace"
        const val REPLACE_ALL_LABEL = "Replace all"

        /** The longest selection that seeds the query (§1). */
        const val MAX_SEED_LENGTH = 200

        private fun formatCount(count: Int): String = count.toString().reversed().chunked(3).joinToString(",").reversed()
    }
}

/** [FindTarget] over the page editor. */
class PageEditorFindTarget(private val editor: PageEditorState) : FindTarget {
    override val readOnly: Boolean get() = editor.readOnly

    override fun findPage(): FindPage = editor.findPage()

    override fun replace(label: String, plan: (FindPage) -> FindReplacePlan?): FindReplaceWrite? = editor.replaceFound(label, plan)

    override fun focusOrigin(): FindFocusOrigin {
        if (editor.titleFocused) return FindFocusOrigin.InTitle
        val caret: Caret = editor.caret ?: return FindFocusOrigin.Elsewhere
        val text = editor.blocks.firstOrNull { it.id == caret.blockId }?.text ?: return FindFocusOrigin.Elsewhere
        return FindFocusOrigin.InBlock(caret.blockId, caret.offset, text)
    }

    override fun restoreFocus(origin: FindFocusOrigin) {
        when (origin) {
            is FindFocusOrigin.InBlock -> {
                if (editor.indexOf(origin.blockId) >= 0) editor.activate(origin.blockId, CaretPlacement.AtOffset(origin.offset))
                editor.requestFieldFocus()
            }
            FindFocusOrigin.InTitle -> editor.focusTarget?.focusTitle()
            // A tree row the focus came from (§1) is given back by FindBarState (FindFocusReturn).
            FindFocusOrigin.Elsewhere -> Unit
        }
    }
}
