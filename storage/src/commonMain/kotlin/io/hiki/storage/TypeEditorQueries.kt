package io.hiki.storage

import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.properties.PageValueTree
import io.hiki.core.properties.TypeRegistry
import io.hiki.core.properties.instanceIssues
import io.hiki.core.properties.liveTypes
import io.hiki.core.search.TextSearch
import io.hiki.core.sql.RowSql
import io.hiki.core.sql.SqlExecutor
import io.hiki.core.sql.SqlValue

/**
 * One row of the Types overview and of the search's type rows (ui-types.md T2): a live type with its icon, its live
 * property count, the live pages implementing it (in the tree: not trashed, no trashed ancestor), how many of those
 * are incomplete for it, and the first line of its description (null if it has none).
 */
data class TypeSummary(
    val typeId: TypeId,
    val name: String,
    val icon: String?,
    val propertyCount: Int,
    val pageCount: Int,
    val incompletePageCount: Int,
    val descriptionFirstLine: String?,
)

/** One row of a type screen's "Used by" list (ui-types.md T3). */
data class TypePage(val pageId: PageId, val title: String, val incomplete: Boolean)

/**
 * The type editor's reads (ui-types.md T2, T3) on the client database. Completeness is the pure check of
 * docs/properties.md §1.5 ([instanceIssues], as `findInstances` uses), over the value rows of every member page read
 * in **one** query (not one per page). The pages in the tree are read once into memory and the other queries are plain
 * index lookups: joining the recursive `visible` CTE into them made SQLite's plan quadratic (12.8 s for 10k pages).
 */
internal object TypeEditorQueries {
    private val SELECT_VISIBLE_PAGE_IDS = "${PageSearch.VISIBLE_PAGES}\nSELECT id FROM visible"

    /** Live memberships of live types: `type_id, page_id, title`; the caller keeps the pages in the tree. */
    private const val LIVE_MEMBERS =
        "SELECT m.type_id, m.page_id, p.title FROM type_memberships AS m JOIN types AS t ON t.id = m.type_id " +
            "JOIN pages AS p ON p.id = m.page_id WHERE m.deleted = 0 AND t.deleted = 0"
    private const val LIVE_MEMBERS_OF_TYPE = "$LIVE_MEMBERS AND m.type_id = ?"

    /**
     * The live value rows under type slots (`p:`, `s:`; own `n:` rows never count for a type's completeness) of every
     * page implementing a live type (one type, in the second form).
     */
    private const val MEMBER_VALUES =
        "SELECT ${RowSql.VALUE_COLUMNS} FROM property_values WHERE deleted = 0 AND substr(path, 1, 2) <> 'n:' AND page_id IN (" +
            "SELECT m.page_id FROM type_memberships AS m JOIN types AS t ON t.id = m.type_id WHERE m.deleted = 0 AND t.deleted = 0"
    private const val SELECT_MEMBER_VALUES = "$MEMBER_VALUES)"
    private const val SELECT_MEMBER_VALUES_OF_TYPE = "$MEMBER_VALUES AND m.type_id = ?)"

    /** The live blocks of every description page, in display order per type: `description_of, text`. */
    private const val SELECT_DESCRIPTION_BLOCKS =
        "SELECT p.description_of, b.text FROM blocks AS b JOIN pages AS p ON p.id = b.page_id " +
            "WHERE p.description_of IS NOT NULL AND b.deleted = 0 ORDER BY p.description_of, b.position, b.id"

    private class Member(val typeId: TypeId, val pageId: PageId, val title: String)

    suspend fun typeSummaries(executor: SqlExecutor, registry: TypeRegistry): List<TypeSummary> {
        val members = liveMembers(executor, LIVE_MEMBERS, emptyList())
        val rows = executor.query(SELECT_MEMBER_VALUES, readRow = RowSql::readValue)
        val incomplete = incompleteMembers(registry, members, rows)
        val pageCounts = members.groupingBy { it.typeId }.eachCount()
        val incompleteCounts = incomplete.groupingBy { it.typeId }.eachCount()
        val firstLines = descriptionFirstLines(executor)
        return registry.liveTypes().map { type ->
            TypeSummary(
                typeId = type.id,
                name = type.name,
                icon = type.icon,
                propertyCount = registry.liveProperties(type.id).size,
                pageCount = pageCounts[type.id] ?: 0,
                incompletePageCount = incompleteCounts[type.id] ?: 0,
                descriptionFirstLine = firstLines[type.id],
            )
        }
    }

    suspend fun pagesOfType(executor: SqlExecutor, registry: TypeRegistry, typeId: TypeId): List<TypePage> {
        if (!registry.isActive(typeId)) return emptyList()
        val typeArgument = listOf(SqlValue.Text(typeId.value))
        val members = liveMembers(executor, LIVE_MEMBERS_OF_TYPE, typeArgument)
        val rows = executor.query(SELECT_MEMBER_VALUES_OF_TYPE, typeArgument, RowSql::readValue)
        val incomplete = incompleteMembers(registry, members, rows).mapTo(HashSet()) { it.pageId }
        return members.map { TypePage(it.pageId, it.title, it.pageId in incomplete) }
            .sortedWith(compareBy<TypePage, String>(String.CASE_INSENSITIVE_ORDER) { it.title }.thenBy { it.pageId.value })
    }

    /** The live memberships [sql] returns, on pages in the tree. */
    private suspend fun liveMembers(executor: SqlExecutor, sql: String, arguments: List<SqlValue>): List<Member> {
        val visible = executor.query(SELECT_VISIBLE_PAGE_IDS) { it.text(0) }.toHashSet()
        return executor.query(sql, arguments) { Member(TypeId(it.text(0)), PageId(it.text(1)), it.text(2)) }
            .filter { it.pageId.value in visible }
    }

    /** The [members] whose page is incomplete for the type (docs/properties.md §1.5), from the pages' live [rows]. */
    private fun incompleteMembers(registry: TypeRegistry, members: List<Member>, rows: List<PropertyValueRow>): List<Member> {
        if (members.isEmpty()) return emptyList()
        val rowsByPage = rows.groupBy(PropertyValueRow::pageId)
        val trees = HashMap<PageId, PageValueTree>()
        return members.filter { member ->
            val tree = trees.getOrPut(member.pageId) { PageValueTree(member.pageId, rowsByPage[member.pageId].orEmpty()) }
            instanceIssues(tree, ValuePath.ROOT, member.typeId, registry).isNotEmpty()
        }
    }

    /** Per type with a description, the first non-blank line of its description's display text. */
    private suspend fun descriptionFirstLines(executor: SqlExecutor): Map<TypeId, String> {
        val firstLines = HashMap<TypeId, String>()
        executor.query(SELECT_DESCRIPTION_BLOCKS) { TypeId(it.text(0)) to it.text(1) }.forEach { (typeId, text) ->
            if (typeId in firstLines) return@forEach
            TextSearch.searchableBlockText(text).lineSequence().map(String::trim).firstOrNull(String::isNotEmpty)
                ?.let { firstLines[typeId] = it }
        }
        return firstLines
    }
}
