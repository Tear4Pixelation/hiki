package io.hiki.core.sync

import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyValue
import io.hiki.core.operations.Change
import io.hiki.core.operations.Operation

/**
 * "Export my changes" (accounts.md A21; offline-first: a rejected operation loses nothing): the text the user typed
 * in [operations] (rejected operations, oldest first), as Markdown the user can save or paste somewhere: titles they
 * gave pages, text they wrote in blocks, and text property values, grouped by page. Structure-only changes (moves,
 * deletes, types) carry no typed text and are left out. Pure.
 *
 * [titleOf] gives a page's current title on this device (null: unknown, e.g. a page this device no longer holds);
 * [pageOfBlock] the page a block is on (null: unknown, the text is listed under "Other changes").
 *
 * Example (the dialog's **Export my changes** button):
 * ```
 * val markdown = recoverableChangesMarkdown(rejected.map { it.operation }, titleOf = tree::titleOf, pageOfBlock = store::pageOf)
 * saveFile("Hiki – unsaved changes.md", markdown)
 * ```
 */
fun recoverableChangesMarkdown(
    operations: List<Operation>,
    titleOf: (PageId) -> String?,
    pageOfBlock: (BlockId) -> PageId? = { null },
): String {
    val sections = LinkedHashMap<PageId?, MutableList<String>>()
    val createdTitles = HashMap<PageId, String>()
    val createdBlockPages = HashMap<BlockId, PageId>()
    fun add(pageId: PageId?, text: String) {
        if (text.isBlank()) return
        sections.getOrPut(pageId) { ArrayList() } += text
    }
    for (operation in operations) {
        for (change in operation.changes) {
            when (change) {
                is Change.PageCreate -> {
                    createdTitles[change.pageId] = change.title
                    add(change.pageId, "Title: ${change.title}")
                }
                is Change.PageRename -> add(change.pageId, "Title: ${change.title}")
                // Typed into the title (docs/rtc-r5.md §6): the characters typed, as for block text.
                is Change.PageTitleDelta -> add(change.pageId, "Title: ${change.delta.inserts.joinToString("") { it.text }}")
                is Change.BlockCreate -> {
                    createdBlockPages[change.blockId] = change.pageId
                    add(change.pageId, change.text)
                }
                // A split's new block is on its source's page (docs/rtc-r5.md §5): typing into it recovers there.
                is Change.BlockSplit -> (createdBlockPages[change.blockId] ?: pageOfBlock(change.blockId))?.let { createdBlockPages[change.newBlockId] = it }
                is Change.BlockEditText -> add(createdBlockPages[change.blockId] ?: pageOfBlock(change.blockId), change.text)
                // The characters typed (rtc.md §2.3): deleted text is not recoverable content of the user's own.
                is Change.BlockTextDelta ->
                    add(createdBlockPages[change.blockId] ?: pageOfBlock(change.blockId), change.delta.inserts.joinToString("") { it.text })
                is Change.ValueSet -> (change.value as? PropertyValue.Text)?.let { add(change.pageId, "${change.path}: ${it.text}") }
                else -> Unit
            }
        }
    }
    return buildString {
        append("# Changes that couldn't be saved\n")
        for ((pageId, texts) in sections) {
            val heading = pageId?.let { titleOf(it) ?: createdTitles[it] }?.ifBlank { "Untitled" }
                ?: if (pageId == null) "Other changes" else "Untitled"
            append("\n## ").append(heading).append("\n\n")
            for (text in texts) append(text).append("\n\n")
        }
    }.trimEnd() + "\n"
}
