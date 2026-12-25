package io.hiki.app.shell

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import io.hiki.app.sidebar.PageId
import io.hiki.app.types.ContentDestination
import io.hiki.core.model.TypeId

/** One place of the content area that back and forward return to: a page, the Types overview, a type's screen or Files. */
sealed interface NavigationEntry {
    data class Page(val pageId: PageId) : NavigationEntry

    data object TypesOverview : NavigationEntry

    data class Type(val typeId: TypeId) : NavigationEntry

    data object Files : NavigationEntry

    /**
     * A page's Iterations place (docs/ui-iterations.md §4 "Ways out"): an old iteration or comparison on screen, or the
     * phone's full-screen list. Back from it returns to the page (or the list), so browser and system back close it.
     */
    data class Iterations(val pageId: PageId, val place: io.hiki.app.iterations.IterationsPlace) : NavigationEntry

    companion object {
        /** Where the content area is: the types' destination while one is shown, otherwise the open page (or nothing). */
        fun of(destination: ContentDestination, pageId: PageId?): NavigationEntry? = when (destination) {
            ContentDestination.Page -> pageId?.let(::Page)
            ContentDestination.TypesOverview -> TypesOverview
            ContentDestination.Files -> Files
            is ContentDestination.Type -> Type(destination.typeId)
        }
    }
}

/**
 * The browser-like history of the content area, per window and workspace session: opening a place [record]s it (and
 * drops the forward entries), [back] and [forward] move through it and skip places that are gone (deleted, lost, moved
 * pages, deleted types). At most [capacity] entries; the oldest go first.
 *
 * Observable: [revision] changes with every change, so [canGoBack] / [canGoForward] read in composition recompose.
 */
class NavigationHistory(private val capacity: Int = DEFAULT_CAPACITY) {
    private val entries = ArrayList<NavigationEntry>()
    private var position = -1

    /** Bumped on every change; read it (or the getters below, which do) to observe the history. */
    var revision by mutableIntStateOf(0)
        private set

    val current: NavigationEntry? get() = revision.let { entries.getOrNull(position) }

    /** A copy of the entries, oldest first (tests). */
    val snapshot: List<NavigationEntry> get() = revision.let { entries.toList() }

    /** The user went to [entry]: unless it is already the current entry, it becomes the newest and forward is cleared. */
    fun record(entry: NavigationEntry): Boolean {
        if (entries.getOrNull(position) == entry) return false
        while (entries.size > position + 1) entries.removeAt(entries.lastIndex)
        entries.add(entry)
        position = entries.lastIndex
        while (entries.size > capacity) {
            entries.removeAt(0)
            position--
        }
        revision++
        return true
    }

    fun canGoBack(isAvailable: (NavigationEntry) -> Boolean): Boolean = revision.let { targetIndex(-1, isAvailable) != null }

    fun canGoForward(isAvailable: (NavigationEntry) -> Boolean): Boolean = revision.let { targetIndex(1, isAvailable) != null }

    /** Moves to the nearest earlier entry that [isAvailable] and returns it; null (nothing moves) if there is none. */
    fun back(isAvailable: (NavigationEntry) -> Boolean): NavigationEntry? = move(-1, isAvailable)

    /** Moves to the nearest later entry that [isAvailable] and returns it; null (nothing moves) if there is none. */
    fun forward(isAvailable: (NavigationEntry) -> Boolean): NavigationEntry? = move(1, isAvailable)

    private fun move(step: Int, isAvailable: (NavigationEntry) -> Boolean): NavigationEntry? {
        val target = targetIndex(step, isAvailable) ?: return null
        position = target
        revision++
        return entries[target]
    }

    private fun targetIndex(step: Int, isAvailable: (NavigationEntry) -> Boolean): Int? {
        val current = entries.getOrNull(position)
        var index = position + step
        while (index in entries.indices) {
            val entry = entries[index]
            // An entry equal to the current one (the places between went away) would not move anything visible.
            if (entry != current && isAvailable(entry)) return index
            index += step
        }
        return null
    }

    companion object {
        const val DEFAULT_CAPACITY: Int = 100
    }
}

/**
 * The platform's own history that mirrors the [NavigationHistory] (web: the browser's, so its back and forward buttons,
 * the mouse's side buttons and Alt+← work). The shell reports what it records; back and forward go through the platform,
 * which calls the listener back when the user moved.
 */
interface PlatformNavigationHistory {
    /** A new session's history starts (nothing to go back to inside it). */
    fun reset()

    /** The shell recorded a new entry. */
    fun pushed()

    /** Asks the platform to go back; it calls [listen]'s onBack once it did. */
    fun requestBack()

    fun requestForward()

    /** Back / forward done in the platform's own UI; returns the unregistration. */
    fun listen(onBack: () -> Unit, onForward: () -> Unit): () -> Unit
}
