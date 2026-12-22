package io.hiki.app.sidebar

/**
 * Pure functions on an immutable page tree (a list of top-level [SidebarNode]s). Used by the in-memory
 * store and by the sidebar (breadcrumbs, move targets).
 */
internal object PageTreeEdits {

    fun find(tree: List<SidebarNode>, pageId: PageId): SidebarNode? {
        for (node in tree) {
            if (node.id == pageId) return node
            find(node.children, pageId)?.let { return it }
        }
        return null
    }

    /** The nodes from the top level down to [pageId] (inclusive), or an empty list if it is absent. */
    fun pathTo(tree: List<SidebarNode>, pageId: PageId): List<SidebarNode> {
        for (node in tree) {
            if (node.id == pageId) return listOf(node)
            val subPath = pathTo(node.children, pageId)
            if (subPath.isNotEmpty()) return listOf(node) + subPath
        }
        return emptyList()
    }

    fun positionOf(tree: List<SidebarNode>, pageId: PageId): TreePosition? {
        val path = pathTo(tree, pageId)
        if (path.isEmpty()) return null
        val parent = path.getOrNull(path.size - 2)
        val siblings = parent?.children ?: tree
        return TreePosition(parentId = parent?.id, index = siblings.indexOfFirst { it.id == pageId })
    }

    /** True if [candidateId] is [ancestorId] itself or lies in its subtree. */
    fun isSelfOrDescendant(tree: List<SidebarNode>, ancestorId: PageId, candidateId: PageId): Boolean {
        val ancestor = find(tree, ancestorId) ?: return false
        return find(listOf(ancestor), candidateId) != null
    }

    /** Inserts [node] under [parentId] (`null` = top level) at [index] (`null` or out of range = last). */
    fun insert(tree: List<SidebarNode>, node: SidebarNode, parentId: PageId?, index: Int?): List<SidebarNode> {
        fun insertInto(siblings: List<SidebarNode>): List<SidebarNode> {
            val position = if (index == null || index !in 0..siblings.size) siblings.size else index
            return siblings.toMutableList().apply { add(position, node) }
        }
        if (parentId == null) return insertInto(tree)
        return mapNode(tree, parentId) { parent -> parent.copy(children = insertInto(parent.children)) }
    }

    /** Removes [pageId] with its subtree. */
    fun remove(tree: List<SidebarNode>, pageId: PageId): List<SidebarNode> =
        tree.filter { it.id != pageId }.map { node ->
            val children = remove(node.children, pageId)
            if (children == node.children) node else node.copy(children = children)
        }

    fun rename(tree: List<SidebarNode>, pageId: PageId, newTitle: String): List<SidebarNode> =
        mapNode(tree, pageId) { it.copy(title = newTitle) }

    /**
     * Moves [pageId] to the end of [newParentId]'s children. Returns the tree unchanged if the page is
     * missing, the target is missing, or the target is the page itself or one of its descendants.
     */
    fun move(tree: List<SidebarNode>, pageId: PageId, newParentId: PageId?): List<SidebarNode> {
        val node = find(tree, pageId) ?: return tree
        if (newParentId != null) {
            if (find(tree, newParentId) == null) return tree
            if (isSelfOrDescendant(tree, pageId, newParentId)) return tree
        }
        return insert(remove(tree, pageId), node, newParentId, index = null)
    }

    /**
     * Moves [pageId] under [newParentId] (`null` = top level) at [index] in the new parent's children as
     * they are without the page (`null` or out of range = last). Same refusals as [move].
     */
    fun moveTo(tree: List<SidebarNode>, pageId: PageId, newParentId: PageId?, index: Int?): List<SidebarNode> {
        val node = find(tree, pageId) ?: return tree
        if (newParentId != null) {
            if (find(tree, newParentId) == null) return tree
            if (isSelfOrDescendant(tree, pageId, newParentId)) return tree
        }
        return insert(remove(tree, pageId), node, newParentId, index)
    }

    /** Number of pages below [node], at any depth. */
    fun countDescendants(node: SidebarNode): Int = node.children.sumOf { 1 + countDescendants(it) }

    private fun mapNode(
        tree: List<SidebarNode>,
        pageId: PageId,
        transform: (SidebarNode) -> SidebarNode,
    ): List<SidebarNode> =
        tree.map { node ->
            if (node.id == pageId) {
                transform(node)
            } else {
                val children = mapNode(node.children, pageId, transform)
                if (children == node.children) node else node.copy(children = children)
            }
        }
}
