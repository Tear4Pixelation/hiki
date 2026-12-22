package io.hiki.app.databases

import io.hiki.core.databases.newDatabaseBlock
import io.hiki.core.markdown.BlockSyntax
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.properties.TypeRegistry

/** A database block's text (databases.md D1.1): a code block with the `hiki-database` info string. */
object DatabaseBlockText {
    /** Whether [text] is a database block, readable or not (`BlockSyntax.isDatabase`). */
    fun matches(text: String): Boolean = BlockSyntax.of(text).isDatabase

    /**
     * The text of a new block (`/database`, G1): D1's `newDatabaseBlock`, one Table view without sources yet (the
     * settings dialog opens on Source).
     */
    fun new(blockId: BlockId, pageId: PageId, position: FractionalIndex): String =
        newDatabaseBlock(blockId, pageId, position, sources = emptyList(), registry = NoTypes).text

    private val NoTypes = TypeRegistry(emptyList(), emptyList())
}

/**
 * The database blocks of one page editor: one [DatabaseBlockState] per block, made on first use. [hostFor] gives each
 * block its [DatabaseHost] (the page editor's submit, open-page and remove-block).
 */
class PageDatabases(val backend: DatabaseBackend, private val hostFor: (BlockId) -> DatabaseHost) {
    private val states = HashMap<BlockId, DatabaseBlockState>()
    private val newBlocks = HashSet<BlockId>()

    /** Opens a page (set by the editor's composable, which knows how). */
    var openPage: (PageId) -> Unit = {}

    /** [blockId] was just inserted with `/database`: its settings dialog opens on Source. */
    fun markNew(blockId: BlockId) {
        newBlocks += blockId
    }

    fun state(blockId: BlockId): DatabaseBlockState = states.getOrPut(blockId) {
        DatabaseBlockState(blockId, backend, hostFor(blockId), isNew = newBlocks.remove(blockId))
    }
}
