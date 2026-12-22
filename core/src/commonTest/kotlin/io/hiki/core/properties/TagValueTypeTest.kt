package io.hiki.core.properties

import io.hiki.core.databases.BuilderQuery
import io.hiki.core.databases.ConditionOp
import io.hiki.core.databases.FieldKind
import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.GroupKey
import io.hiki.core.databases.MatchingPageOption
import io.hiki.core.databases.fieldKind
import io.hiki.core.databases.isTagField
import io.hiki.core.databases.matchingPageOptions
import io.hiki.core.databases.operatorsFor
import io.hiki.core.lang.FormulaPlace
import io.hiki.core.lang.LangContext
import io.hiki.core.lang.LangFixture
import io.hiki.core.lang.LangSchema
import io.hiki.core.lang.LangType
import io.hiki.core.lang.hikiLanguage
import io.hiki.core.model.ChoiceId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.SelectChoice
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.ValueKind
import io.hiki.core.model.ValueType
import io.hiki.core.model.shareKey
import io.hiki.core.operations.Change
import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.OperationFixtures.Companion.uuid
import io.hiki.core.operations.RejectionReason
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** G21: the `Tag` value type (docs/properties.md §1.10): wire form, validation, completeness, conversions, language, builder. */
class TagValueTypeTest {
    /** LangFixture's school example with `Subject.subjectTag: Tag`. */
    private val registry = TypeRegistry(
        LangFixture.types,
        LangFixture.properties.map { if (it.id == LangFixture.subjectTag) it.copy(valueType = ValueType.Tag) else it },
    )

    @Test
    fun wireForm() {
        assertEquals("""{"kind":"tag"}""", HikiJson.client.encodeToString(ValueType.serializer(), ValueType.Tag))
        assertEquals("""{"kind":"tag","tag":"physics"}""", HikiJson.client.encodeToString(PropertyValue.serializer(), PropertyValue.Tag("physics")))
        assertEquals(PropertyValue.Tag("physics"), HikiJson.server.decodeFromString(PropertyValue.serializer(), """{"kind":"tag","tag":"physics"}"""))
        assertEquals("tag", ValueType.Tag.shareKey)
        assertEquals("tag", PropertyValue.Tag("x").wireKind)
        assertEquals(ValueKind.Tag, PropertyValue.Tag("x").valueKind)
        assertEquals(ValueKind.Tag, ValueType.Tag.expectedKind)
        assertEquals(TypeChoice.Primitive(PrimitiveKind.Tag), ValueType.Tag.typeChoice)
    }

    @Test
    fun aTagValueIsATagAsTheTagsLineStoresIt() = runTest {
        assertEquals(null, tagProblem("physics"))
        assertEquals(null, tagProblem("Class tests"))
        for (bad in listOf("", "#physics", " physics", "physics ", "x".repeat(201), "a\tb")) assertTrue(tagProblem(bad) != null, bad)

        val world = PropertyWorld()
        val subject = world.type("Subject")
        val subjectTag = world.property(subject, "subjectTag", ValueType.Tag, defaultValue = PropertyValue.Tag("school"))
        val page = world.page("Physics")
        world.apply(Change.PageAddType(page, subject))
        assertEquals(RejectionReason.Malformed, world.rejection(Change.ValueSet(page, byId(subjectTag), PropertyValue.Tag("#physics"))).reason)
        assertEquals(
            RejectionReason.Malformed,
            world.rejection(Change.PropertyCreate(world.propertyId(), subject, "bad", ValueType.Tag, defaultValue = PropertyValue.Tag(""), position = world.position())).reason,
        )

        // Missing → incomplete; a tag → complete; a text where a tag belongs → a kind mismatch (kept, incomplete).
        assertFalse(world.pageProperties(page).completeness.getValue(subject).isComplete)
        world.set(page, byId(subjectTag), PropertyValue.Tag("physics"))
        assertTrue(world.pageProperties(page).completeness.getValue(subject).isComplete)
        world.set(page, byId(subjectTag), PropertyValue.Text("physics"))
        val issue = world.pageProperties(page).completeness.getValue(subject).issues.single()
        assertEquals(CompletenessIssue.KindMismatch(byId(subjectTag), subjectTag, ValueType.Tag, ValueKind.Text), issue)

        // A new page of the type gets the default tag.
        val other = world.page("Maths")
        world.apply(planAddType(other, subject, world.registry(), emptyList()))
        assertEquals(PropertyValue.Tag("school"), world.value(other, byId(subjectTag))?.value)
    }

    @Test
    fun conversions() {
        val choices = ValueType.Select(listOf(SelectChoice(ChoiceId(uuid(0xC1)), "Physics"), SelectChoice(ChoiceId(uuid(0xC2)), "#Maths")))
        fun convert(value: PropertyValue, to: ValueType, from: ValueType = ValueType.Text) = convertValue(value, from, to)
        fun converted(value: PropertyValue) = Conversion.Converted(value)
        assertEquals(converted(PropertyValue.Tag("Physics")), convert(text(" #Physics "), ValueType.Tag))
        assertEquals(converted(PropertyValue.Empty), convert(text("  "), ValueType.Tag), "blank text becomes empty")
        assertEquals(Conversion.NotConvertible, convert(text("#"), ValueType.Tag))
        assertEquals(Conversion.NotConvertible, convert(text("a\u0001b"), ValueType.Tag))
        assertEquals(converted(PropertyValue.Tag("Maths")), convert(PropertyValue.Select(ChoiceId(uuid(0xC2))), ValueType.Tag, from = choices))
        assertEquals(Conversion.NotConvertible, convert(PropertyValue.Number("2"), ValueType.Tag), "only text and selects become tags")
        assertEquals(converted(text("physics")), convert(PropertyValue.Tag("physics"), ValueType.Text, from = ValueType.Tag))
        assertEquals(converted(PropertyValue.Select(ChoiceId(uuid(0xC1)))), convert(PropertyValue.Tag("physics"), choices, from = ValueType.Tag))
        assertEquals(Conversion.NotConvertible, convert(PropertyValue.Tag("2"), ValueType.Number, from = ValueType.Tag))
        assertEquals(Conversion.Unchanged, convert(PropertyValue.Tag("x"), ValueType.Tag, from = ValueType.Tag))
    }

    @Test
    fun retypingTextToTagConvertsListsElementwiseAndKeepsWhatFails() = runTest {
        val world = PropertyWorld()
        val subject = world.type("Subject")
        val single = world.property(subject, "subjectTag")
        val many = world.property(subject, "topics", ValueType.ListOf(ValueType.Text))
        val page = world.page("Physics")
        world.apply(Change.PageAddType(page, subject))
        world.set(page, byId(single), text("#physics"))
        val first = world.elementId()
        val second = world.elementId()
        world.set(page, byId(many), PropertyValue.ListValue)
        world.set(page, byId(many).element(first), text("waves"), world.position())
        world.set(page, byId(many).element(second), text("#"), world.position())

        world.apply(planRetype(world.state, single, ValueType.Tag).changes)
        assertEquals(PropertyValue.Tag("physics"), world.value(page, byId(single))?.value)
        val plan = planRetype(world.state, many, ValueType.ListOf(ValueType.Tag))
        assertEquals(1, plan.preview.fails.size, "\"#\" is no tag: kept as it is, the page becomes incomplete")
        world.apply(plan.changes)
        assertEquals(PropertyValue.Tag("waves"), world.value(page, byId(many).element(first))?.value)
        assertEquals(text("#"), world.value(page, byId(many).element(second))?.value)
        assertFalse(world.pageProperties(page).completeness.getValue(subject).isComplete)
    }

    @Test
    fun aTagReadsAsTextInTheLanguage() {
        val schema = LangSchema(registry)
        assertEquals(LangType.Text, schema.typeOf(registry.property(LangFixture.subjectTag)!!))
        val language = hikiLanguage()
        val context = LangContext(schema, setOf(LangFixture.subject), place = FormulaPlace.Query)
        val code = "pages(Assessment)\n  .where(\"school\" in it.tags() && this.subjectTag in it.tags())"
        val analysis = language.analyze(code, context)
        assertTrue(analysis.isValid, "${analysis.diagnostics}")
        val grouped = "pages(Assessment)\n  .group(pages(Subject).filter(s -> s.subjectTag in it.tags()) ?: \"No subject\")"
        val program = assertNotNull(language.analyze(grouped, context).program)
        val query = assertNotNull(BuilderQuery.fromAst(program, registry))
        assertEquals(GroupKey.MatchingPage(LangFixture.subject, LangFixture.subjectTag, "No subject"), query.group)
        assertEquals(grouped, query.toCode(registry, setOf(LangFixture.subject)))
    }

    @Test
    fun theBuilderOffersTagPropertiesForMatchingPages() {
        // Another live type with a Tag property, a deleted type with one, and a Tag subproperty: only live top-level ones.
        val project = io.hiki.core.model.TypeId(uuid(0x501))
        val archived = io.hiki.core.model.TypeId(uuid(0x502))
        val projectTag = io.hiki.core.model.PropertyId(uuid(0x511))
        val types = registry.allTypes.toList() + TypeDefinition(project, "project") + TypeDefinition(archived, "Archive", deleted = true)
        val extra = listOf(
            io.hiki.core.model.PropertyDefinition(projectTag, project, "projectTag", ValueType.Tag, position = io.hiki.core.ordering.FractionalIndex("a0")),
            io.hiki.core.model.PropertyDefinition(io.hiki.core.model.PropertyId(uuid(0x512)), archived, "tag", ValueType.Tag, position = io.hiki.core.ordering.FractionalIndex("a0")),
            io.hiki.core.model.PropertyDefinition(io.hiki.core.model.PropertyId(uuid(0x513)), LangFixture.book, "kaTag", ValueType.Tag, position = io.hiki.core.ordering.FractionalIndex("a1"), parentId = LangFixture.ka),
            io.hiki.core.model.PropertyDefinition(io.hiki.core.model.PropertyId(uuid(0x514)), project, "tags list", ValueType.ListOf(ValueType.Tag), position = io.hiki.core.ordering.FractionalIndex("a1")),
        )
        val withProject = TypeRegistry(types, registry.allProperties.toList() + extra)
        assertEquals(
            listOf(
                MatchingPageOption(project, projectTag, "project", "projectTag"),
                MatchingPageOption(LangFixture.subject, LangFixture.subjectTag, "Subject", "subjectTag"),
            ),
            matchingPageOptions(withProject),
        )
        assertEquals(GroupKey.MatchingPage(project, projectTag, "None"), matchingPageOptions(withProject).first().groupKey("None"))
        assertEquals(emptyList(), matchingPageOptions(LangFixture.registry), "a Text subjectTag isn't offered")

        val field = FieldRef.Property(LangFixture.subject, listOf(LangFixture.subjectTag))
        assertTrue(isTagField(field, registry))
        assertFalse(isTagField(field, LangFixture.registry))
        assertTrue(isTagField(FieldRef.Shared("tag", "topic"), registry))
        assertFalse(isTagField(FieldRef.Tags, registry))
        assertEquals(FieldKind.Text, fieldKind(field, registry))
        assertEquals(ConditionOp.Is, operatorsFor(field, registry).first())
    }
}
