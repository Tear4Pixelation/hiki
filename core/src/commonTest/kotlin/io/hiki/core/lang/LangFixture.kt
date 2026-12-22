package io.hiki.core.lang

import io.hiki.core.model.ChoiceId
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.SelectChoice
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.properties.TypeRegistry
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.fail

/**
 * The mockup's school example (VISION §4) plus Book/Task/Deadline (ambiguity, instances) and a Group property:
 * - Assessment: grade (Number), kind (Select written/oral), test (Text)
 * - Subject: writtenWeight (Number), subjectTag (Text), name (Text)
 * - Book: due (Date), status (Select open/done), review (Deadline), ka (Group: num (Number)), pages (Number)
 * - Task: due (Date), done (Checkbox), owner (Text, shareable), note (Text)
 * - Deadline: due (Date), owner (Text, shareable)
 */
object LangFixture {
    fun uuid(number: Int): String = "00000000-0000-7000-8000-" + number.toString().padStart(12, '0')

    val assessment = TypeId(uuid(1))
    val subject = TypeId(uuid(2))
    val book = TypeId(uuid(3))
    val task = TypeId(uuid(4))
    val deadline = TypeId(uuid(5))

    val written = SelectChoice(ChoiceId(uuid(50)), "written")
    val oral = SelectChoice(ChoiceId(uuid(51)), "oral")
    val open = SelectChoice(ChoiceId(uuid(52)), "open")
    val done = SelectChoice(ChoiceId(uuid(53)), "done")

    val grade = PropertyId(uuid(101))
    val kind = PropertyId(uuid(102))
    val test = PropertyId(uuid(103))
    val writtenWeight = PropertyId(uuid(111))
    val subjectTag = PropertyId(uuid(112))
    val subjectName = PropertyId(uuid(113))
    val bookDue = PropertyId(uuid(121))
    val status = PropertyId(uuid(122))
    val review = PropertyId(uuid(123))
    val ka = PropertyId(uuid(124))
    val num = PropertyId(uuid(125))
    val bookPages = PropertyId(uuid(126))
    val removed = PropertyId(uuid(127))
    val taskDue = PropertyId(uuid(131))
    val taskDone = PropertyId(uuid(132))
    val taskOwner = PropertyId(uuid(133))
    val taskNote = PropertyId(uuid(134))
    val deadlineDue = PropertyId(uuid(141))
    val deadlineOwner = PropertyId(uuid(142))

    private val positions = FractionalIndex.nBetween(null, null, 20)

    private fun property(
        id: PropertyId, type: TypeId, name: String, valueType: ValueType, index: Int,
        shareable: Boolean = false, parent: PropertyId? = null, deleted: Boolean = false,
    ) = PropertyDefinition(id, type, name, valueType, shareable = shareable, position = positions[index], parentId = parent, deleted = deleted)

    val types = listOf(
        TypeDefinition(assessment, "Assessment"),
        TypeDefinition(subject, "Subject"),
        TypeDefinition(book, "Book"),
        TypeDefinition(task, "Task"),
        TypeDefinition(deadline, "Deadline"),
    )

    val properties = listOf(
        property(grade, assessment, "grade", ValueType.Number, 0),
        property(kind, assessment, "kind", ValueType.Select(listOf(written, oral)), 1),
        property(test, assessment, "test", ValueType.Text, 2),
        property(writtenWeight, subject, "writtenWeight", ValueType.Number, 0),
        property(subjectTag, subject, "subjectTag", ValueType.Text, 1),
        property(subjectName, subject, "name", ValueType.Text, 2),
        property(bookDue, book, "due", ValueType.Date, 0),
        property(status, book, "status", ValueType.Select(listOf(open, done)), 1),
        property(review, book, "review", ValueType.TypeRef(deadline), 2),
        property(ka, book, "ka", ValueType.Group, 3),
        property(num, book, "num", ValueType.Number, 0, parent = ka),
        property(bookPages, book, "pages", ValueType.Number, 4),
        property(removed, book, "isbn", ValueType.Text, 5, deleted = true),
        property(taskDue, task, "due", ValueType.Date, 0),
        property(taskDone, task, "done", ValueType.Checkbox, 1),
        property(taskOwner, task, "owner", ValueType.Text, 2, shareable = true),
        property(taskNote, task, "note", ValueType.Text, 3),
        property(deadlineDue, deadline, "due", ValueType.Date, 0),
        property(deadlineOwner, deadline, "owner", ValueType.Text, 1, shareable = true),
    )

    val registry = TypeRegistry(types, properties)
    val schema = LangSchema(registry, pageCounts = mapOf(assessment to 6, subject to 2))
    val language = hikiLanguage()

    fun context(
        thisTypes: Set<TypeId>? = null,
        place: FormulaPlace = FormulaPlace.Any,
        editing: PropertyId? = null,
        predefined: Map<String, LangType> = emptyMap(),
        schema: LangSchema = LangFixture.schema,
    ) = LangContext(schema, thisTypes, editing, predefined, place)

    val subjectContext = context(thisTypes = setOf(subject))

    fun analyze(text: String, context: LangContext = subjectContext, language: HikiLanguage = LangFixture.language): Analysis =
        language.analyze(text, context)

    fun type(text: String, context: LangContext = subjectContext): LangType {
        val analysis = analyze(text, context)
        assertNull(analysis.error, "unexpected error in `$text`: ${analysis.error}")
        return assertNotNull(analysis.resultType)
    }

    /** The first error's message; fails if [text] checks. */
    fun error(text: String, context: LangContext = subjectContext, language: HikiLanguage = LangFixture.language): String =
        analyze(text, context, language).error?.message ?: fail("expected an error in `$text`")

    fun errorRange(text: String, context: LangContext = subjectContext): SourceRange =
        analyze(text, context).error?.range ?: fail("expected an error in `$text`")

    /** Pages of the school example: two subjects, six assessments; Physics is `this`. */
    val physics = PageId(uuid(1001))
    val maths = PageId(uuid(1002))

    fun schoolData(today: String = "2026-11-15"): FakeData {
        val data = FakeData(today)
        data.page(physics, "Physics", tags = listOf("school"), types = setOf(subject), values = mapOf(writtenWeight to num(0.6), subjectTag to LangValue.Text("physics")))
        data.page(maths, "Maths", tags = listOf("school"), types = setOf(subject), values = mapOf(writtenWeight to num(0.5), subjectTag to LangValue.Text("maths")))
        val assessments = listOf(
            Triple("Test 1", "physics", written) to 2.0,
            Triple("Test 2", "physics", written) to 3.0,
            Triple("Oral 1", "physics", oral) to 1.0,
            Triple("Test 3", "maths", written) to 4.0,
            Triple("Oral 2", "maths", oral) to 2.0,
            Triple("Homework", "physics", oral) to null,
        )
        assessments.forEachIndexed { index, (info, gradeValue) ->
            val (title, tag, choice) = info
            val values = buildMap<PropertyId, LangValue> {
                put(kind, LangValue.Choice(choice.id, choice.label))
                if (gradeValue != null) put(grade, num(gradeValue))
            }
            data.page(PageId(uuid(2001 + index)), title, tags = listOf("School", tag), types = setOf(assessment), values = values, parent = physics.takeIf { index < 3 })
        }
        return data
    }

    fun num(value: Double) = LangValue.Number(value)

    /** Evaluates [text] on [data] with `this` = [thisPage]. */
    fun evaluate(text: String, data: FormulaData, thisPage: PageId? = physics, context: LangContext = subjectContext, predefined: Map<String, LangValue> = emptyMap()): LangValue {
        val analysis = analyze(text, context)
        val program = analysis.program ?: fail("`$text` doesn't check: ${analysis.error}")
        val thisItem = thisPage?.let { ItemRef(it, ValuePath.ROOT, context.thisTypes?.singleOrNull()) }
        return when (val result = Evaluator().evaluate(program, EvaluationScope(thisItem, predefined), data)) {
            is EvaluationResult.Value -> result.value
            is EvaluationResult.Failure -> fail("`$text` failed: ${result.message}")
        }
    }

    fun assertEvaluates(expected: LangValue, text: String, data: FormulaData = schoolData()) =
        assertEquals(expected, evaluate(text, data), text)
}

/** An in-memory [FormulaData]: pages with types, tags and values; containers (groups, instances) by path. */
class FakeData(override val today: String) : FormulaData {
    class FakePage(val id: PageId, val title: String, val tags: List<String>, val types: Set<TypeId>, val parent: PageId?)

    val pages = LinkedHashMap<PageId, FakePage>()
    private val values = HashMap<Pair<PageId, ValuePath>, MutableMap<PropertyId, LangValue>>()
    private val instances = HashMap<TypeId, MutableList<ItemRef>>()

    fun page(id: PageId, title: String, tags: List<String> = emptyList(), types: Set<TypeId> = emptySet(), values: Map<PropertyId, LangValue> = emptyMap(), parent: PageId? = null) {
        pages[id] = FakePage(id, title, tags, types, parent)
        this.values.getOrPut(id to ValuePath.ROOT) { HashMap() }.putAll(values)
    }

    /** An embedded instance of [typeId] on [pageId] at [path] (also a value of the holding property). */
    fun instance(pageId: PageId, holder: PropertyId, typeId: TypeId, values: Map<PropertyId, LangValue>): ItemRef {
        val path = ValuePath.of(PathSegment.Property(holder))
        val ref = ItemRef(pageId, path, typeId)
        this.values.getOrPut(pageId to path) { HashMap() }.putAll(values)
        this.values.getOrPut(pageId to ValuePath.ROOT) { HashMap() }[holder] = LangValue.Item(ref)
        instances.getOrPut(typeId) { ArrayList() }.add(ref)
        return ref
    }

    /** A Group container on [pageId] at [holder]. */
    fun group(pageId: PageId, holder: PropertyId, values: Map<PropertyId, LangValue>) {
        val path = ValuePath.of(PathSegment.Property(holder))
        this.values.getOrPut(pageId to path) { HashMap() }.putAll(values)
        this.values.getOrPut(pageId to ValuePath.ROOT) { HashMap() }[holder] = LangValue.Item(ItemRef(pageId, path, null))
    }

    var reads = 0

    override fun items(types: Set<TypeId>): List<ItemRef> {
        val result = ArrayList<ItemRef>()
        for (page in pages.values) for (typeId in types) if (typeId in page.types) result += ItemRef(page.id, ValuePath.ROOT, typeId)
        for (typeId in types) result += instances[typeId].orEmpty()
        return result.sortedWith(compareBy({ it.pageId.value }, { it.path.storageKey }))
    }

    override fun children(pageId: PageId, typeId: TypeId?): List<ItemRef> =
        pages.values.filter { it.parent == pageId && (typeId == null || typeId in it.types) }.sortedBy { it.id.value }.map { ItemRef(it.id, ValuePath.ROOT, typeId) }

    override fun allPages(): List<ItemRef> = pages.keys.sortedBy { it.value }.map { ItemRef(it) }

    override fun page(pageId: PageId): ItemRef? = pages[pageId]?.let { ItemRef(it.id) }

    override fun field(container: ItemRef, propertyId: PropertyId): LangValue {
        reads++
        return values[container.pageId to container.path]?.get(propertyId) ?: LangValue.Empty
    }

    override fun title(item: ItemRef): String = pages[item.pageId]?.title ?: ""

    override fun tags(item: ItemRef): List<String> = pages[item.pageId]?.tags.orEmpty()
}
