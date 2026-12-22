package io.hiki.app.types

import io.hiki.app.data.HikiSession
import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.core.markdown.InlineParser
import io.hiki.core.model.BlockId
import io.hiki.core.model.ChoiceId
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.SelectChoice
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.model.descriptionPageIdOf
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.properties.TypeRegistry
import io.hiki.storage.SqliteHikiStore
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files

/**
 * The types reference's example (Protiki/properties_types/types.html) in a real desktop store, opened as a whole
 * session ([HikiSession], as the app does): Book (6 pages, Sapiens incomplete; `edition` holds "2", "2nd", "1",
 * "first" for the retype), Task (4 pages; its `review` embeds Deadline), Deadline, Person (unused) and Recipe (Lasagne,
 * whose `vegetarian` has no value). "The Hobbit" implements Book and Task and is the first page.
 */
class TypesFixture : AutoCloseable {
    private val dataDirectory: File = Files.createTempDirectory("hiki-types-test").toFile()
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    lateinit var store: SqliteHikiStore
    lateinit var session: HikiSession

    val types: TypeEditing get() = session.types!!

    val book = TypeId.generate()
    val task = TypeId.generate()
    val deadline = TypeId.generate()
    val person = TypeId.generate()
    val recipe = TypeId.generate()

    val hobbit = PageId.generate()
    private val pageIds = LinkedHashMap<String, PageId>()

    fun open(): TypesFixture = runBlocking {
        store = openDesktopStore(dataDirectory) as SqliteHikiStore
        store.writer.submit(schema())
        store.writer.submit(pages())
        store.writer.submit(description(book, bookDescription()))
        store.awaitIdle()
        session = HikiSession.open(store, InMemoryKeyValueStorage(), scope)
        withTimeout(5_000) { while (types.registry == null) delay(5) }
        this@TypesFixture
    }

    /** Waits until every queued write is in, then reads the registry. */
    fun registry(): TypeRegistry = runBlocking {
        store.awaitIdle()
        store.loadTypeRegistry()
    }

    fun type(name: String): TypeDefinition? = registry().allTypes.firstOrNull { it.name == name && !it.deleted }

    fun property(typeId: TypeId, name: String): PropertyDefinition? = registry().liveProperties(typeId).firstOrNull { it.name == name }

    fun pageId(title: String): PageId = pageIds.getValue(title)

    /** The live value of [property] at the root of [pageId], or null. */
    fun value(pageId: PageId, property: PropertyDefinition): PropertyValue? = runBlocking {
        store.awaitIdle()
        store.loadAllValues().firstOrNull { it.pageId == pageId && it.path == ValuePath.of(property.slotSegment) && !it.deleted }?.value
    }

    fun liveValues(): List<PropertyValueRow> = runBlocking {
        store.awaitIdle()
        store.loadAllValues().filter { !it.deleted }
    }

    /** Waits (up to 5 s) until [condition] holds, re-reading the store each time. */
    fun awaitStore(condition: () -> Boolean) = runBlocking {
        withTimeout(5_000) {
            while (true) {
                store.awaitIdle()
                if (condition()) break
                delay(20)
            }
        }
    }

    // region Data

    private val ids = HashMap<String, PropertyId>()

    /** The id of `type.property` as seeded ("Book.edition"). */
    fun seeded(key: String): PropertyId = ids.getValue(key)

    private fun schema(): List<Change> {
        val changes = ArrayList<Change>()
        changes += Change.TypeCreate(book, "Book")
        changes += Change.TypeCreate(task, "Task")
        changes += Change.TypeCreate(deadline, "Deadline")
        changes += Change.TypeCreate(person, "Person")
        changes += Change.TypeCreate(recipe, "Recipe")
        var position: FractionalIndex? = null
        fun property(typeId: TypeId, typeName: String, name: String, valueType: ValueType, mayBeEmpty: Boolean = false, preview: Boolean = false, default: PropertyValue? = null) {
            val id = PropertyId.generate()
            ids["$typeName.$name"] = id
            position = FractionalIndex.between(position, null)
            changes += Change.PropertyCreate(id, typeId, name, valueType, mayBeEmpty = mayBeEmpty, defaultValue = default, position = position!!)
            if (preview) changes += Change.PropertySetPreview(id, true)
        }
        property(book, "Book", "author", ValueType.Text, mayBeEmpty = true, preview = true)
        property(book, "Book", "series", ValueType.Text, mayBeEmpty = true)
        property(book, "Book", "genre", ValueType.Select(listOf(Fantasy, SelectChoice(ChoiceId.generate(), "Science fiction"), SelectChoice(ChoiceId.generate(), "Non-fiction"), SelectChoice(ChoiceId.generate(), "Poetry"))))
        property(book, "Book", "pages", ValueType.Number, mayBeEmpty = true, preview = true)
        property(book, "Book", "edition", ValueType.Text, mayBeEmpty = true)
        property(book, "Book", "due", ValueType.Date, mayBeEmpty = true)
        property(task, "Task", "done", ValueType.Checkbox, preview = true, default = PropertyValue.Checkbox(false))
        property(task, "Task", "due", ValueType.Date, preview = true)
        property(task, "Task", "priority", ValueType.Select(listOf(SelectChoice(ChoiceId.generate(), "Low"), SelectChoice(ChoiceId.generate(), "Medium"), SelectChoice(ChoiceId.generate(), "High"))), mayBeEmpty = true)
        property(task, "Task", "review", ValueType.TypeRef(deadline))
        property(deadline, "Deadline", "owner", ValueType.Text)
        property(deadline, "Deadline", "due", ValueType.Date, preview = true)
        property(person, "Person", "name", ValueType.Text, preview = true)
        property(person, "Person", "birthday", ValueType.Date, mayBeEmpty = true)
        property(recipe, "Recipe", "servings", ValueType.Number, preview = true, default = PropertyValue.Number("2"))
        property(recipe, "Recipe", "vegetarian", ValueType.Checkbox)
        changes += Change.TypeSetIcon(book, "menu_book")
        changes += Change.TypeSetIcon(task, "task_alt")
        changes += Change.TypeSetIcon(deadline, "event")
        changes += Change.TypeSetIcon(person, "person")
        changes += Change.TypeSetIcon(recipe, "restaurant")
        return changes
    }

    private fun pages(): List<Change> {
        val changes = ArrayList<Change>()
        var position: FractionalIndex? = null
        fun page(title: String, typeIds: List<TypeId>, pageId: PageId = PageId.generate()): PageId {
            position = FractionalIndex.between(position, null)
            changes += Change.PageCreate(pageId, null, position!!, title)
            var typePosition: FractionalIndex? = null
            for (typeId in typeIds) {
                typePosition = FractionalIndex.between(typePosition, null)
                changes += Change.PageAddType(pageId, typeId)
                changes += Change.PageMoveType(pageId, typeId, typePosition!!)
            }
            pageIds[title] = pageId
            return pageId
        }
        fun set(pageId: PageId, key: String, value: PropertyValue, under: ValuePath = ValuePath.ROOT) {
            changes += Change.ValueSet(pageId, under.child(PathSegment.Property(seeded(key))), value)
        }
        val books = listOf(
            Triple(page("The Hobbit", listOf(book, task), pageId = hobbit), "J. R. R. Tolkien", "2"),
            Triple(page("Dune", listOf(book)), "Frank Herbert", "2nd"),
            Triple(page("Neuromancer", listOf(book)), "William Gibson", "1"),
            Triple(page("Sapiens", listOf(book)), "Yuval Noah Harari", "first"),
            Triple(page("Ficciones", listOf(book)), "Jorge Luis Borges", null),
            Triple(page("The Odyssey", listOf(book)), "Homer", null),
        )
        for ((pageId, author, edition) in books) {
            set(pageId, "Book.author", PropertyValue.Text(author))
            set(pageId, "Book.pages", PropertyValue.Number("310"))
            // Sapiens has no genre: Book is incomplete there.
            if (pageId != pageIds["Sapiens"]) set(pageId, "Book.genre", PropertyValue.Select(Fantasy.id))
            // Explicitly empty where there's no edition: complete, and not part of the retype's dry run.
            set(pageId, "Book.edition", if (edition == null) PropertyValue.Empty else PropertyValue.Text(edition))
            set(pageId, "Book.series", PropertyValue.Empty)
            set(pageId, "Book.due", PropertyValue.Empty)
        }
        // Task: The Hobbit misses `due` (incomplete); its review is a Deadline instance.
        set(hobbit, "Task.done", PropertyValue.Checkbox(false))
        val review = ValuePath.of(PathSegment.Property(seeded("Task.review")))
        set(hobbit, "Task.review", PropertyValue.Instance(deadline))
        set(hobbit, "Deadline.owner", PropertyValue.Text("Mara"), under = review)
        set(hobbit, "Deadline.due", PropertyValue.Date("2026-12-03"), under = review)
        for (title in listOf("Weekly review", "Book club notes", "Groceries")) {
            val pageId = page(title, listOf(task))
            set(pageId, "Task.done", PropertyValue.Checkbox(title == "Book club notes"))
            set(pageId, "Task.due", PropertyValue.Date("2026-11-20"))
            set(pageId, "Task.review", PropertyValue.Instance(deadline))
            set(pageId, "Deadline.owner", PropertyValue.Text("Anna"), under = review)
            set(pageId, "Deadline.due", PropertyValue.Date("2026-11-27"), under = review)
        }
        val lasagne = page("Lasagne", listOf(recipe))
        set(lasagne, "Recipe.servings", PropertyValue.Number("4"))
        return changes
    }

    /** Book's seeded description (T1): formatting, a link to a page, a list item. */
    fun bookDescription(): List<String> = listOf(
        BOOK_DESCRIPTION_FIRST_LINE,
        "Fill in **author** and **genre**; *edition* only for a specific printing. Reviews go on " +
            InlineParser.pageLink("Book club notes", pageId("Book club notes")) + ".",
        "- One page per book, titled as on its cover",
    )

    /** [typeId]'s description (T1) as one operation: its hidden page and one block per line of [lines]. */
    private fun description(typeId: TypeId, lines: List<String>): List<Change> {
        val pageId = descriptionPageIdOf(typeId)
        val positions = FractionalIndex.nBetween(null, null, lines.size)
        return listOf(Change.TypeCreateDescription(typeId, pageId)) +
            lines.mapIndexed { index, line -> Change.BlockCreate(BlockId.generate(), pageId, positions[index], line) }
    }

    /** The live text of [typeId]'s description, one block per line (empty without one). */
    fun descriptionText(typeId: TypeId): List<String> = runBlocking {
        store.awaitIdle()
        store.loadBlocks(descriptionPageIdOf(typeId)).map { it.text }
    }

    // endregion

    override fun close() {
        runBlocking { runCatching { session.close() } }
        scope.cancel()
        dataDirectory.deleteRecursively()
    }

    companion object {
        private val Fantasy = SelectChoice(ChoiceId.generate(), "Fantasy")

        /** The first line of Book's seeded description (T1). */
        const val BOOK_DESCRIPTION_FIRST_LINE = "A book I own or want to read."
    }
}
