package io.hiki.core.properties

import io.hiki.core.databases.StoredCode
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.operations.HikiJson
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** docs/accounts.md A26 "Its definition as a template" (M8.6): the bundle never names an unshared type; import round-trips. */
class TypeTemplatesTest {
    @Test
    fun aBundleCarriesOnlyTheSharedTypesAndLeavesOutPropertiesThatNameOthers() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val person = world.type("Secret person")
        world.property(book, "Pages", ValueType.Number)
        world.property(book, "Author", ValueType.TypeRef(person))
        world.property(book, "Co-authors", ValueType.ListOf(ValueType.TypeRef(person)))
        world.property(person, "Salary", ValueType.Number)

        val bundle = assertNotNull(buildTemplateBundle(world.state, listOf(book)))
        assertEquals(listOf("Book"), bundle.types.map { it.type.name })
        assertEquals(listOf("Pages"), bundle.types.single().properties.map { it.name })
        assertEquals(2, bundle.omittedProperties)
        val json = HikiJson.server.encodeToString(TemplateBundle.serializer(), bundle)
        assertFalse(person.value in json, "the unshared type's id never appears")
        assertFalse("Secret person" in json, "the unshared type's name never appears")
        assertFalse("Salary" in json)
    }

    @Test
    fun deletedTypesAndPropertiesAreNotShared() = runTest {
        val world = PropertyWorld()
        val book = world.type("Book")
        val gone = world.property(book, "Gone")
        world.apply(Change.PropertyDelete(gone))
        val deletedType = world.type("Old")
        world.apply(Change.TypeDelete(deletedType))
        val bundle = assertNotNull(buildTemplateBundle(world.state, listOf(book, deletedType)))
        assertEquals(listOf("Book"), bundle.types.map { it.type.name })
        assertTrue(bundle.types.single().properties.isEmpty())
        assertNull(buildTemplateBundle(world.state, listOf(deletedType)))
    }

    @Test
    fun importingRecreatesTheTypesWithNewIdsRewritesReferencesAndRenamesCollisions() = runTest {
        val source = PropertyWorld()
        val book = source.type("Book")
        val chapter = source.type("Chapter")
        source.property(book, "Chapters", ValueType.ListOf(ValueType.TypeRef(chapter)))
        val group = source.property(book, "Meta", ValueType.Group)
        source.child(group, "Isbn")
        val score = source.property(book, "Score", ValueType.Computed)
        source.apply(Change.PropertySetFormula(score, StoredCode("1 + 1")))
        source.apply(Change.PropertySetPreview(score, true))
        source.property(chapter, "Number", ValueType.Number, defaultValue = PropertyValue.Number("1"))
        val bundle = assertNotNull(buildTemplateBundle(source.state, listOf(book, chapter)))

        val target = PropertyWorld()
        target.type("Book")
        val plan = planImportTemplate(bundle, setOf("book"), newId = sequenceIds())
        assertEquals(setOf("Book 2", "Chapter"), plan.createdTypes.values.toSet())
        target.apply(plan.changes)

        val types = target.state.allTypes.associateBy { it.name }
        val newBook = assertNotNull(types["Book 2"])
        val newChapter = assertNotNull(types["Chapter"])
        assertFalse(newBook.id == book || newChapter.id == chapter, "new ids")
        val properties = target.state.allProperties.filter { it.typeId == newBook.id }.associateBy { it.name }
        assertEquals(ValueType.ListOf(ValueType.TypeRef(newChapter.id)), properties.getValue("Chapters").valueType)
        assertEquals(properties.getValue("Meta").id, properties.getValue("Isbn").parentId)
        assertEquals(StoredCode("1 + 1"), properties.getValue("Score").formula)
        assertTrue(properties.getValue("Score").preview)
        assertEquals(PropertyValue.Number("1"), target.state.allProperties.single { it.typeId == newChapter.id }.defaultValue)
    }

    private fun sequenceIds(): () -> String {
        var next = 0x9000L
        return { "00000000-0000-7000-b000-" + (next++).toString(16).padStart(12, '0') }
    }
}
