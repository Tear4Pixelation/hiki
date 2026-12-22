package io.hiki.core.lang

import io.hiki.core.lang.LangFixture.context
import io.hiki.core.model.SelectChoice
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** D12 (G20): formulas are plain text; renames rewrite the names they resolved to, keeping layout and comments. */
class RenameRewriteTest {
    private val subjectContext = LangFixture.subjectContext

    private fun rewrite(text: String, vararg renames: SchemaRename, context: LangContext = subjectContext) =
        rewriteForRenames(text, context, renames.toList())

    @Test
    fun renamingATypeRewritesItsNames() {
        val text = "pages(Assessment) // all tests\n  .where(\"school\" in it.tags())"
        val result = rewrite(text, SchemaRename.TypeRenamed(LangFixture.assessment, "Exam"))
        assertEquals("pages(Exam) // all tests\n  .where(\"school\" in it.tags())", result.text)
        assertTrue(result.changed && result.complete)
        assertEquals("pages(`Class test`)", rewrite("pages(Assessment)", SchemaRename.TypeRenamed(LangFixture.assessment, "Class test")).text)
        assertEquals(
            "pages(Book, Job).where(it.Book.due > today())",
            rewrite("pages(Book, Task).where(it.Book.due > today())", SchemaRename.TypeRenamed(LangFixture.task, "Job")).text,
            "unrelated qualifiers stay",
        )
        assertEquals(
            "pages(Volume, Task).where(it.Volume.due > today())",
            rewrite("pages(Book, Task).where(it.Book.due > today())", SchemaRename.TypeRenamed(LangFixture.book, "Volume")).text,
        )
    }

    @Test
    fun renamingAPropertyRewritesFieldsShorthandsAndThis() {
        val formula = """
            val tests = pages(Assessment).where("school" in it.tags() && this.subjectTag in it.tags())
            tests.where(grade > 1).avg(it.grade) * this.writtenWeight
        """.trimIndent()
        val renamed = rewrite(formula, SchemaRename.PropertyRenamed(LangFixture.grade, "mark"), SchemaRename.PropertyRenamed(LangFixture.writtenWeight, "weight"))
        assertEquals(
            """
            val tests = pages(Assessment).where("school" in it.tags() && this.subjectTag in it.tags())
            tests.where(mark > 1).avg(it.mark) * this.weight
            """.trimIndent(),
            renamed.text,
        )
        assertEquals("pages(Book).avg(it.ka.number)", rewrite("pages(Book).avg(it.ka.num)", SchemaRename.PropertyRenamed(LangFixture.num, "number")).text)
        assertEquals("pages(Book).where(it.review.deadline > today()).count()",
            rewrite("pages(Book).where(it.review.due > today()).count()", SchemaRename.PropertyRenamed(LangFixture.deadlineDue, "deadline")).text)
        assertEquals("pages(Book).where(it.`due date` > today()).count()",
            rewrite("pages(Book).where(it.due > today()).count()", SchemaRename.PropertyRenamed(LangFixture.bookDue, "due date")).text)
    }

    @Test
    fun aNameThatBecomesAmbiguousIsQualified() {
        val result = rewrite("pages(Book, Task).where(it.status == \"open\").count()", SchemaRename.PropertyRenamed(LangFixture.status, "done"))
        assertEquals("pages(Book, Task).where(it.Book.done == \"open\").count()", result.text)
        val analysis = LangFixture.language.analyze(result.text, context(schema = LangSchema(renamedRegistry(LangFixture.status, "done"))))
        assertEquals(null, analysis.error)
    }

    private fun renamedRegistry(propertyId: io.hiki.core.model.PropertyId, name: String) =
        io.hiki.core.properties.TypeRegistry(LangFixture.types, LangFixture.properties.map { if (it.id == propertyId) it.copy(name = name) else it })

    @Test
    fun relabellingAChoiceRewritesItsLiterals() {
        val text = "pages(Assessment).where(it.kind == \"written\" || \"oral\" == it.kind).count()"
        assertEquals(
            "pages(Assessment).where(it.kind == \"in writing\" || \"oral\" == it.kind).count()",
            rewrite(text, SchemaRename.ChoiceRelabelled(LangFixture.kind, LangFixture.written.id, "in writing")).text,
        )
        val quoted = rewrite(text, SchemaRename.ChoiceRelabelled(LangFixture.kind, LangFixture.written.id, "the \"real\" one"))
        assertTrue(quoted.unwritable)
        assertFalse(quoted.changed)
        assertEquals("pages(Assessment).where(it.test == \"written\").count()", rewrite("pages(Assessment).where(it.test == \"written\").count()",
            SchemaRename.ChoiceRelabelled(LangFixture.kind, LangFixture.written.id, "x")).text, "a text literal that isn't a choice stays")
    }

    @Test
    fun brokenCodeIsRewrittenUpToItsError() {
        val result = rewrite("pages(Assessment).where(it.grade > 1 && it.nope).count()", SchemaRename.PropertyRenamed(LangFixture.grade, "mark"))
        assertEquals("pages(Assessment).where(it.mark > 1 && it.nope).count()", result.text)
        assertFalse(result.complete)
        val syntaxError = rewrite("pages(Assessment).where(it.grade > ", SchemaRename.PropertyRenamed(LangFixture.grade, "mark"))
        assertFalse(syntaxError.changed)
        assertFalse(syntaxError.complete)
    }

    @Test
    fun embedsByIdNeedNoRewrite() {
        val text = "page(\"${LangFixture.physics}\").getProperty(\"${LangFixture.writtenWeight}\")"
        assertFalse(rewrite(text, SchemaRename.PropertyRenamed(LangFixture.writtenWeight, "weight")).changed)
    }

    @Test
    fun renamesComeFromTheChangesOfAnOperation() {
        val registry = LangFixture.registry
        val changes = listOf(
            Change.TypeRename(LangFixture.book, "Volume"),
            Change.TypeRename(LangFixture.book, "Tome"),
            Change.TypeRename(LangFixture.task, "Task"),
            Change.PropertyRename(LangFixture.grade, "mark"),
            Change.PropertyRenameWithValues(LangFixture.test, "exam"),
            Change.PropertySetValueType(LangFixture.kind, ValueType.Select(listOf(SelectChoice(LangFixture.written.id, "in writing"), LangFixture.oral))),
            Change.PageRename(LangFixture.physics, "Physik"),
        )
        assertEquals(
            listOf(
                SchemaRename.TypeRenamed(LangFixture.book, "Tome"),
                SchemaRename.PropertyRenamed(LangFixture.grade, "mark"),
                SchemaRename.PropertyRenamed(LangFixture.test, "exam"),
                SchemaRename.ChoiceRelabelled(LangFixture.kind, LangFixture.written.id, "in writing"),
            ),
            schemaRenamesOf(changes, registry),
        )
    }
}
