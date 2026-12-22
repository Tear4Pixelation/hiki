package io.hiki.core.databases

import io.hiki.core.lang.LangFixture
import io.hiki.core.lang.LangType
import io.hiki.core.properties.TypeRegistry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** D8: the catalogue for the mockup's data (Book/Task/Deadline with review, a Group), ambiguity, sharing, holders. */
class PropertyCatalogueTest {
    private val registry = LangFixture.registry
    private val book = LangFixture.book
    private val task = LangFixture.task
    private val deadline = LangFixture.deadline

    private fun labels(group: CatalogueGroup) = group.entries.map { entry -> entry.label.name + (entry.label.typeChip?.let { " [$it]" } ?: "") + (entry.holderName?.let { " · only “$it”" } ?: "") }

    @Test
    fun groupsAndEntries() {
        val catalogue = propertyCatalogue(listOf(book, task), registry)
        assertEquals(listOf("Page", "Book", "Task"), catalogue.groups.map { it.label })
        assertEquals(listOf("title", "tags"), labels(catalogue.groups[0]))
        assertEquals(listOf("due [Book]", "status", "review.due", "review.owner", "ka.num", "pages"), labels(catalogue.groups[1]))
        assertEquals(listOf("due [Task]", "done", "owner", "note"), labels(catalogue.groups[2]))
        val num = catalogue.entries.single { it.label.name == "ka.num" }
        assertEquals(FieldRef.Property(book, listOf(LangFixture.ka, LangFixture.num)), num.field)
        assertTrue(num.nested)
        assertEquals(LangType.Number, num.kind)
        val reviewDue = catalogue.entries.single { it.label.name == "review.due" }
        assertEquals(FieldRef.Property(book, listOf(LangFixture.review, LangFixture.deadlineDue)), reviewDue.field)
        assertEquals(LangType.Date, reviewDue.kind)
        assertTrue(catalogue.entries.none { it.label.name == "isbn" }, "deleted properties aren't offered")
    }

    @Test
    fun sharedPropertiesAreOneColumn() {
        val catalogue = propertyCatalogue(listOf(task, deadline), registry)
        val owners = catalogue.entries.filter { it.label.name == "owner" }
        assertEquals(1, owners.size)
        assertEquals(FieldRef.Shared("text", "owner"), owners.single().field)
        assertEquals(null, owners.single().label.typeChip)
        assertEquals(listOf("due [Deadline]"), labels(catalogue.groups[2]))
    }

    @Test
    fun perHolderEntries() {
        val catalogue = propertyCatalogue(listOf(deadline), registry, holders = mapOf(deadline to setOf(listOf(LangFixture.review))))
        assertEquals(listOf("due", "owner", "due [Deadline] · only “review”", "owner [Deadline] · only “review”"), labels(catalogue.groups[1]))
        val holder = catalogue.groups[1].entries[2]
        assertEquals(FieldRef.Property(deadline, listOf(LangFixture.deadlineDue), holder = listOf(LangFixture.review)), holder.field)
        assertEquals("review", holder.holderName)
    }

    @Test
    fun removedPropertiesKeepTheirColumnLabel() {
        val label = columnLabel(FieldRef.Property(book, listOf(LangFixture.removed)), listOf(book), registry)
        assertEquals(ColumnLabel("isbn", removed = true), label)
        assertEquals(ColumnLabel("due", "Book"), columnLabel(FieldRef.Property(book, listOf(LangFixture.bookDue)), listOf(book, task), registry))
        assertEquals(ColumnLabel("due"), columnLabel(FieldRef.Property(book, listOf(LangFixture.bookDue)), listOf(book), registry))
    }

    @Test
    fun defaultColumnsArePreviewProperties() {
        val withPreview = TypeRegistry(
            LangFixture.types,
            LangFixture.properties.map { if (it.id == LangFixture.grade || it.id == LangFixture.num || it.id == LangFixture.kind) it.copy(preview = true) else it },
        )
        val columns = defaultColumns(listOf(LangFixture.assessment, book), withPreview)
        val grade = FieldRef.Property(LangFixture.assessment, listOf(LangFixture.grade)).fieldKey
        val kind = FieldRef.Property(LangFixture.assessment, listOf(LangFixture.kind)).fieldKey
        val num = FieldRef.Property(book, listOf(LangFixture.ka, LangFixture.num)).fieldKey
        assertEquals(listOf(grade, kind, num), columns.entries.sortedBy { it.value.position }.map { it.key })
        assertEquals(listOf(110, 140, 110), listOf(grade, kind, num).map { columns.getValue(it).width })
        assertEquals(emptyMap(), defaultColumns(emptyList(), withPreview))
    }
}
