package io.hiki.app.data

import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.storage.HikiStore
import io.hiki.storage.SubmitResult

/**
 * The small welcome tree a new, empty database starts with. Written through the store's writer as one
 * ordinary operation (so it syncs like any edit) and not recorded in the undo history.
 */
internal object WelcomePages {
    private class WelcomePage(val title: String, val subpages: List<WelcomePage> = emptyList())

    private val tree = listOf(
        WelcomePage(
            "Welcome to Hiki",
            listOf(WelcomePage("Getting started"), WelcomePage("Keyboard shortcuts")),
        ),
        WelcomePage("Start"),
        WelcomePage("Projects", listOf(WelcomePage("First project"))),
    )

    /** The changes that create the welcome tree with new page ids. */
    fun changes(): List<Change.PageCreate> {
        val changes = ArrayList<Change.PageCreate>()
        fun addLevel(pages: List<WelcomePage>, parentId: PageId?) {
            val positions = FractionalIndex.nBetween(null, null, pages.size)
            pages.forEachIndexed { index, page ->
                val pageId = PageId.generate()
                changes.add(Change.PageCreate(pageId, parentId, positions[index], page.title))
                addLevel(page.subpages, pageId)
            }
        }
        addLevel(tree, parentId = null)
        return changes
    }

    /**
     * Creates the welcome tree if [store] has no pages at all (not even in the trash). Types and their hidden
     * description pages (ui-types.md T1) are not pages of the tree (`loadAllPages` leaves them out), so a workspace
     * with only types still counts as empty.
     */
    suspend fun seedIfEmpty(store: HikiStore): Boolean {
        if (store.loadAllPages().isNotEmpty()) return false
        return store.writer.submit(changes()) is SubmitResult.Committed
    }
}
