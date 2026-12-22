package io.hiki.app.publish

import io.hiki.app.export.ExportMathRenderer
import io.hiki.app.export.ExportOptions
import io.hiki.app.export.ExportPageBuilder
import io.hiki.core.export.ExportPage
import io.hiki.core.export.ExportProperty
import io.hiki.core.export.MathImage
import io.hiki.core.export.MathKey
import io.hiki.core.model.PageId
import io.hiki.core.model.pageOrder
import io.hiki.core.operations.StateView
import io.hiki.core.publish.PublishBundles

/**
 * The real [PublishGatherer] (docs/publish.md §2.1, §4.2): the open session's pages as the page export resolves them
 * ([ExportPageBuilder]: database blocks as their active view's table, inline formulas as values, properties as display
 * text), and the formulas the MathML converter can't express rendered by the app's own LaTeX renderer ([math]).
 *
 * - The "Description" text property is always kept (it becomes the meta description); the other properties only when
 *   [PublishGatherer.gather]'s `propertiesShown`.
 * - A whole workspace is a synthetic root titled [workspaceName] whose subpages are the top-level pages.
 * - Trashed pages leave the site (their ids are reported for the change list).
 *
 * **Nothing unpublished leaks** (docs/publish.md §2.1): database views, rollups, formulas, counts and inline formulas
 * are computed where only the site's pages exist ([ExportOptions.publishedPages], one closed world per gather), so a
 * relation to another page drops out and a total counts the site's pages only; database rows of pages outside the
 * site are left out. "Not published" stays only where a value can't be computed that way.
 */
class ExportPublishGatherer(
    private val builder: ExportPageBuilder,
    private val pages: StateView,
    private val math: ExportMathRenderer?,
    private val workspaceName: String,
    /** Writes pending edits first (the session's flush). */
    private val beforeGather: suspend () -> Unit = {},
) : PublishGatherer {
    override suspend fun gather(rootPageId: String, scope: PublishScope, propertiesShown: Boolean): GatheredSite {
        beforeGather()
        // Computed values only from published pages (docs/publish.md §2.1): the builder evaluates them where only the
        // site's pages exist and leaves out database rows of other pages.
        val published = scopePages(rootPageId, scope)
        val options = ExportOptions(includeSubpages = scope != PublishScope.Page, includeProperties = true, header = null, publishedPages = published)
        val root = when (scope) {
            PublishScope.Workspace -> ExportPage(
                id = PageId(PublishBundles.SYNTHETIC_ROOT_ID),
                title = workspaceName,
                subpages = builder.buildAll(pages.childPages(null).filter { !it.deleted && !it.isTypeDescription }.sortedWith(pageOrder).map { it.id }, options),
            )
            else -> builder.build(PageId(rootPageId), options)
        }
        val descriptions = HashMap<String, String>()
        for (page in root.allPages()) {
            page.properties.firstOrNull { it.name.equals(DESCRIPTION, ignoreCase = true) && it.value.isNotBlank() }?.let { descriptions[page.id.value] = it.value.trim() }
        }
        val shown = if (propertiesShown) root else withoutProperties(root)
        return GatheredSite(
            root = shown,
            description = descriptions,
            trashedPageIds = trashedBelow(if (scope == PublishScope.Workspace) null else PageId(rootPageId), scope),
            unpublishedEmbeds = unpublishedEmbeds(published),
        )
    }

    /**
     * The source pages that pages of the site embed but that aren't part of it (docs/embeds.md §6.3): on the site those
     * embeds read "Not published". Each once, in the order they are embedded; a source this device doesn't hold (no
     * access) or that is in the trash has no title (the dialog counts it without naming it).
     */
    private suspend fun unpublishedEmbeds(published: Set<PageId>): List<UnpublishedEmbedSource> {
        val sources = LinkedHashSet<PageId>()
        for (pageId in published) {
            for (block in pages.blocksOfPage(pageId).filter { !it.deleted }.sortedWith(io.hiki.core.model.blockOrder)) {
                if (!io.hiki.core.markdown.BlockSyntax.of(block.text).isEmbed) continue
                val source = io.hiki.core.embeds.EmbedConfigCodec.parse(block.text)?.source?.pageId ?: continue
                if (source !in published) sources += source
            }
        }
        return sources.map { source ->
            val visible = io.hiki.core.embeds.EmbedContent.statusOf(source, pages) == io.hiki.core.embeds.EmbedPageStatus.Visible
            val page = pages.page(source)?.takeIf { visible }
            val path = if (page == null) emptyList() else pages.parentChain(source).asReversed().mapNotNull { ancestor -> pages.page(ancestor)?.title?.ifBlank { "Untitled" } }
            UnpublishedEmbedSource(source.value, page?.title?.ifBlank { "Untitled" }, path)
        }
    }

    /** Renders [keys] with the app's LaTeX renderer (the formulas the server's MathML converter can't express). */
    override suspend fun renderMath(keys: Set<MathKey>): Map<MathKey, MathImage> {
        val renderer = math ?: return emptyMap()
        return renderer.renderAll(keys)
    }

    override suspend fun pageCount(rootPageId: String, scope: PublishScope): Int = scopePages(rootPageId, scope).size

    /** The first top-level page in the tree's order (what the whole-workspace site's site opens on). */
    override suspend fun firstPageId(): String? =
        pages.childPages(null).filter { !it.deleted && !it.isTypeDescription }.sortedWith(pageOrder).firstOrNull()?.id?.value

    /** The live pages [scope] covers (a workspace: every live page, no synthetic root). */
    private suspend fun scopePages(rootPageId: String, scope: PublishScope): Set<PageId> {
        val result = LinkedHashSet<PageId>()
        if (scope != PublishScope.Workspace) result += PageId(rootPageId)
        if (scope == PublishScope.Page) return result
        suspend fun visit(parent: PageId?, depth: Int) {
            if (depth > MAX_DEPTH) return
            for (child in pages.childPages(parent)) {
                if (child.deleted || child.isTypeDescription) continue
                result += child.id
                visit(child.id, depth + 1)
            }
        }
        visit(if (scope == PublishScope.Workspace) null else PageId(rootPageId), 0)
        return result
    }

    private fun withoutProperties(page: ExportPage): ExportPage =
        page.copy(properties = emptyList<ExportProperty>(), subpages = page.subpages.map(::withoutProperties))

    /** Pages in the trash within the scope (and everything below them). */
    private suspend fun trashedBelow(root: PageId?, scope: PublishScope): Set<String> {
        if (scope == PublishScope.Page) return emptySet()
        val result = HashSet<String>()
        suspend fun visit(parent: PageId?, inTrash: Boolean, depth: Int) {
            if (depth > MAX_DEPTH) return
            for (child in pages.childPages(parent)) {
                val trashed = inTrash || child.deleted
                if (trashed) result += child.id.value
                visit(child.id, trashed, depth + 1)
            }
        }
        visit(root, inTrash = false, depth = 0)
        return result
    }

    private companion object {
        const val DESCRIPTION = "Description"
        const val MAX_DEPTH = 200
    }
}
