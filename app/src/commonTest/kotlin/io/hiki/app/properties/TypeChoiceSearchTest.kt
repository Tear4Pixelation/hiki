package io.hiki.app.properties

import io.hiki.app.types.typeChoicesFor
import io.hiki.core.model.TypeId
import io.hiki.core.properties.TypeRegistry
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The type pickers' search (ui-select.md "Search"): common synonyms find Select. */
class TypeChoiceSearchTest {
    private val primitives = PropertyPrimitive.entries.map(::typeChoiceOf)

    private fun found(query: String): List<PropertyPrimitive> =
        primitives.filter { it.matches(query) }.map { (it.key as TypeChoiceKey.Primitive).primitive }

    @Test
    fun choicesAndOptionsFindSelect() {
        for (query in listOf("choices", "Choices", "choice", "cho", "options", "option", " dropdown ")) {
            assertTrue(PropertyPrimitive.Select in found(query), "“$query” finds Select")
        }
    }

    @Test
    fun labelsStillMatchBySubstring() {
        assertEquals(listOf(PropertyPrimitive.Select), found("sel"))
        assertTrue(PropertyPrimitive.DateTime in found("time"))
        assertEquals(primitives.size, found("").size)
    }

    @Test
    fun keywordsMatchOnlyFromTheirStart() {
        // "ions" is inside "options" but no word starts with it.
        assertTrue(found("ions").isEmpty())
    }

    @Test
    fun theTypeEditorsPickerHasTheKeywordsToo() {
        val choices = typeChoicesFor(TypeId.generate(), TypeRegistry(emptyList(), emptyList()), usage = null)
        val hits = choices.filter { it.matches("choices") }.map { it.key }
        assertEquals(listOf<TypeChoiceKey>(TypeChoiceKey.Primitive(PropertyPrimitive.Select)), hits)
    }
}
