package io.hiki.server.files

import io.hiki.core.files.FileReferences
import io.hiki.core.model.PageId
import io.hiki.core.model.TypeId
import io.hiki.core.sql.SqlRow
import io.hiki.core.sync.FeedScope
import io.hiki.server.DriverSqlExecutor
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi

/** A page a file is on or was uploaded on. [trashed]: it or an ancestor is in the trash. */
internal class FilePage(val id: PageId, val trashed: Boolean, private val descriptionOf: TypeId?) {
    /** The scope whose level decides what a principal may do here: a description page belongs to its type (A15). */
    val scope: FeedScope get() = descriptionOf?.let { FeedScope.type(it) } ?: FeedScope.page(id)
}

/**
 * Where a file stands in its workspace, for everyone: what [io.hiki.server.DeviceGate.fileUse] turns into one
 * principal's rights. [pages]: every page with a live block showing it, in the tree's order, trashed ones included;
 * [home]: the page it was uploaded on while that page exists; [inSavedVersion]: an iteration shows it.
 */
internal class FileFacts(val file: StoredFile, val pages: List<FilePage>, val home: FilePage?, val inSavedVersion: Boolean)

/**
 * Which files the workspace's blocks and iterations name, at one state of it (docs/files.md §4). Read once per state,
 * not per file: [FileReferenceCache].
 */
internal class FileReferenceIndex private constructor(
    private val pagesOfFile: Map<String, List<FilePage>>,
    private val namedAnywhere: Set<String>,
    private val inIterations: Set<String>,
    private val pages: Map<String, FilePage>,
) {
    fun factsOf(file: StoredFile) = FileFacts(file, pagesOf(file.id.value), file.homePageId?.let { pages[it.value] }, file.id.value in inIterations)

    /** The pages with a live block showing file [id]. */
    fun pagesOf(id: String): List<FilePage> = pagesOfFile[id].orEmpty()

    /** True if any block (also a deleted one, which undo may bring back) or iteration names [id]. */
    fun isNamed(id: String): Boolean = id in namedAnywhere || id in inIterations

    private class PageNode(val id: String, val parentId: String?, val position: String, val deleted: Boolean, val descriptionOf: TypeId?)

    companion object {
        fun load(executor: DriverSqlExecutor): FileReferenceIndex {
            val livePages = HashMap<String, HashSet<String>>()
            val named = HashSet<String>()
            executor.queryBlocking(FileSchema.REFERENCING_BLOCKS) { row ->
                val pageId = row.text(0)
                val live = !row.boolean(1)
                for (fileId in FileReferences.idsIn(row.text(2))) {
                    named += fileId.value
                    if (live) livePages.getOrPut(fileId.value) { HashSet() } += pageId
                }
            }
            val inIterations = executor.queryBlocking(io.hiki.server.iterations.IterationSchema.SELECT_REFERENCED_FILES) { it.text(0) }.toSet()
            val pages = inTreeOrder(executor.queryBlocking(FileSchema.PAGE_NODES, readRow = ::readNode))
            val order = HashMap<String, Int>()
            for (pageId in pages.keys) order[pageId] = order.size
            val pagesOfFile = livePages.mapValues { (_, pageIds) ->
                pageIds.sortedBy { order[it] ?: Int.MAX_VALUE }.map { pages[it] ?: FilePage(PageId(it), trashed = true, descriptionOf = null) }
            }
            return FileReferenceIndex(pagesOfFile, named, inIterations, pages)
        }

        private fun readNode(row: SqlRow) =
            PageNode(row.text(0), row.textOrNull(1), row.text(2), row.boolean(3), row.textOrNull(4)?.let(::TypeId))

        /** Every page, parents before children and siblings by position; a page without its parent counts as a root. */
        private fun inTreeOrder(nodes: List<PageNode>): LinkedHashMap<String, FilePage> {
            val known = nodes.mapTo(HashSet()) { it.id }
            val children = nodes.groupBy { node -> node.parentId?.takeIf { it in known } }
                .mapValues { (_, siblings) -> siblings.sortedWith(compareByDescending<PageNode> { it.position }.thenByDescending { it.id }) }
            val ordered = LinkedHashMap<String, FilePage>()
            val waiting = ArrayList<Pair<PageNode, Boolean>>()
            children[null].orEmpty().mapTo(waiting) { it to false }
            while (waiting.isNotEmpty()) {
                val (node, parentTrashed) = waiting.removeAt(waiting.size - 1)
                val trashed = parentTrashed || node.deleted
                if (ordered.containsKey(node.id)) continue
                ordered[node.id] = FilePage(PageId(node.id), trashed, node.descriptionOf)
                children[node.id].orEmpty().mapTo(waiting) { it to trashed }
            }
            return ordered
        }

        /**
         * [file]'s facts read afresh by [executor], for a check inside the writer's transaction (nothing can change
         * between it and the write). [FilePage.trashed] isn't read there: no right depends on it.
         */
        fun factsNow(executor: DriverSqlExecutor, file: StoredFile): FileFacts {
            fun pageOf(pageId: String): FilePage? =
                executor.queryBlocking(FileSchema.PAGE_NODE, listOf(io.hiki.core.sql.SqlValue.Text(pageId)), ::readNode).firstOrNull()
                    ?.let { FilePage(PageId(it.id), it.deleted, it.descriptionOf) }
            val pageIds = LinkedHashSet<String>()
            val reference = io.hiki.core.sql.SqlValue.Text(io.hiki.core.files.HikiFileUrl.of(file.id))
            executor.queryBlocking(FileSchema.SHOWING_BLOCKS, listOf(reference)) { row ->
                if (FileReferences.references(row.text(1), file.id)) pageIds += row.text(0)
            }
            val inIteration = executor.queryBlocking(FileSchema.IN_ITERATION, listOf(io.hiki.core.sql.SqlValue.Text(file.id.value))) { it.long(0) == 1L }.single()
            return FileFacts(
                file, pageIds.map { pageOf(it) ?: FilePage(PageId(it), trashed = true, descriptionOf = null) },
                file.homePageId?.let { pageOf(it.value) }, inIteration,
            )
        }
    }
}

/**
 * The latest [FileReferenceIndex] of one workspace, kept until its next commit: a list of a thousand files reads the
 * referencing blocks once. The sequence is taken before the read, so an index may know more than its sequence, never less.
 */
@OptIn(ExperimentalAtomicApi::class)
internal class FileReferenceCache {
    private class Entry(val sequence: Long, val index: FileReferenceIndex)

    private val current = AtomicReference<Entry?>(null)

    suspend fun at(sequence: Long, load: suspend () -> FileReferenceIndex): FileReferenceIndex {
        current.load()?.takeIf { it.sequence == sequence }?.let { return it.index }
        val index = load()
        current.store(Entry(sequence, index))
        return index
    }
}
