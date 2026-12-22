package io.hiki.core.query

import io.hiki.core.databases.ColumnConfig
import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.StoredCode
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.fieldKey
import io.hiki.core.lang.LangFixture
import io.hiki.core.model.ElementId
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.model.PagePreviewOverride
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.TypeId
import io.hiki.core.model.TypeMembership
import io.hiki.core.model.ValuePath
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.properties.ReservedProperties

/**
 * Stored rows over [LangFixture]'s schema (Assessment, Subject, Book with review: Deadline and ka.num, Task, Deadline)
 * for index and view tests. Every property is required (none may be empty) unless a test changes the registry.
 */
class ViewFixture {
    val pages = LinkedHashMap<PageId, Page>()
    val memberships = ArrayList<TypeMembership>()
    val values = ArrayList<PropertyValueRow>()
    val previews = ArrayList<PagePreviewOverride>()
    private var nextId = 5000
    private val positions = FractionalIndex.nBetween(null, null, 200)

    fun id(): String = LangFixture.uuid(nextId++)

    fun page(
        title: String,
        types: List<TypeId> = emptyList(),
        tags: List<String> = emptyList(),
        parent: PageId? = null,
        deleted: Boolean = false,
        id: PageId = PageId(id()),
        descriptionOf: TypeId? = null,
    ): PageId {
        pages[id] = Page(id, parent, positions[pages.size % positions.size], title, deleted = deleted, descriptionOf = descriptionOf)
        types.forEachIndexed { index, typeId -> memberships += TypeMembership(id, typeId, position = positions[index]) }
        if (tags.isNotEmpty()) {
            values += PropertyValueRow(id, ReservedProperties.TAGS_PATH, PropertyValue.ListValue)
            tags.forEachIndexed { index, tag ->
                values += PropertyValueRow(id, ReservedProperties.TAGS_PATH.child(PathSegment.Element(ElementId(id()))), PropertyValue.Text(tag), position = positions[index])
            }
        }
        return id
    }

    fun set(pageId: PageId, path: ValuePath, value: PropertyValue) {
        values.removeAll { it.pageId == pageId && it.path == path }
        values += PropertyValueRow(pageId, path, value)
    }

    fun slot(first: PropertyId, second: PropertyId? = null): ValuePath = slotOf(listOfNotNull(first, second))

    fun slotOf(properties: List<PropertyId>): ValuePath =
        ValuePath(properties.map { LangFixture.registry.property(it)!!.slotSegment })

    /** An Assessment with every required value. */
    fun assessment(title: String, grade: Double?, kind: io.hiki.core.model.SelectChoice?, tags: List<String> = listOf("school"), parent: PageId? = null): PageId {
        val page = page(title, listOf(LangFixture.assessment), tags, parent)
        if (grade != null) set(page, slot(LangFixture.grade), PropertyValue.Number(number(grade)))
        if (kind != null) set(page, slot(LangFixture.kind), PropertyValue.Select(kind.id))
        set(page, slot(LangFixture.test), PropertyValue.Text("t"))
        return page
    }

    /** A Book with every required value; [review] adds a Deadline instance at `review`. */
    fun book(title: String, due: String, status: io.hiki.core.model.SelectChoice, review: String? = "2026-12-01", pagesCount: Double = 100.0): PageId {
        val page = page(title, listOf(LangFixture.book))
        set(page, slot(LangFixture.bookDue), PropertyValue.Date(due))
        set(page, slot(LangFixture.status), PropertyValue.Select(status.id))
        set(page, slot(LangFixture.ka), PropertyValue.Group)
        set(page, slot(LangFixture.ka, LangFixture.num), PropertyValue.Number("1"))
        set(page, slot(LangFixture.bookPages), PropertyValue.Number(number(pagesCount)))
        if (review != null) deadline(page, LangFixture.review, review, "Mara")
        return page
    }

    /** A Deadline instance at [holder] of [pageId]. */
    fun deadline(pageId: PageId, holder: PropertyId, due: String, owner: String) {
        val path = slot(holder)
        set(pageId, path, PropertyValue.Instance(LangFixture.deadline))
        set(pageId, path.child(LangFixture.registry.property(LangFixture.deadlineDue)!!.slotSegment), PropertyValue.Date(due))
        set(pageId, path.child(LangFixture.registry.property(LangFixture.deadlineOwner)!!.slotSegment), PropertyValue.Text(owner))
    }

    fun index(today: String = "2026-11-15", loadAll: Boolean = true, properties: List<io.hiki.core.model.PropertyDefinition> = LangFixture.properties): QueryIndex {
        val index = QueryIndex(LangFixture.types, properties, pages.values, memberships, today, previews)
        if (loadAll) for (type in LangFixture.types) load(index, type.id)
        return index
    }

    fun load(index: QueryIndex, typeId: TypeId) {
        val holding = memberships.filter { it.typeId == typeId && !it.deleted }.map { it.pageId } +
            values.filter { (it.value as? PropertyValue.Instance)?.typeId == typeId && !it.deleted }.map { it.pageId }
        val pageIds = holding.distinct()
        index.loadType(typeId, pageIds, values.filter { it.pageId in pageIds })
    }

    companion object {
        fun number(value: Double): String = if (value == kotlin.math.floor(value)) value.toLong().toString() else value.toString()

        fun view(query: String, vararg columns: FieldRef, configure: ViewConfig.() -> ViewConfig = { this }): ViewConfig {
            val positions = FractionalIndex.nBetween(null, null, columns.size.coerceAtLeast(1))
            return ViewConfig(
                name = "Table",
                query = StoredCode(query),
                columns = columns.withIndex().associate { (index, field) -> field.fieldKey to ColumnConfig(positions[index], 140) },
            ).configure()
        }

        fun property(typeId: TypeId, first: PropertyId, second: PropertyId? = null): FieldRef.Property = FieldRef.Property(typeId, listOfNotNull(first, second))
    }
}
