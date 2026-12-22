package io.hiki.app.properties

import io.hiki.app.editor.HikiEditorStore
import io.hiki.app.editor.PageEditing
import io.hiki.app.editor.PageEditorState
import io.hiki.core.model.ChoiceId
import io.hiki.core.model.ElementId
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.SelectChoice
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.operations.UndoManager
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.properties.planSetTags
import io.hiki.storage.SqliteHikiStore
import io.hiki.storage.openDesktopStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.nio.file.Files

/**
 * The reference mockup's example in a real (desktop SQLite) store: "The Hobbit" implements Book and Task (in that
 * order); Task.due is missing (incomplete), Book.series is explicitly empty, review is a Deadline instance, formats a
 * list and loan an untyped group (own properties). Book previews author and pages, Task done and due (B1); the page is
 * tagged fantasy, reread, bookclub (B4); the types have icons. Person is a type the page does not implement.
 * [expanded] stores the page's expanded state on this device before it opens (B6).
 */
class PropertiesFixture(
    private val expanded: Boolean = false,
    private val content: Content = Content.Full,
    /** More changes written after the schema and the page, before the editor opens (e.g. subproperties). */
    private val extraChanges: suspend (PropertiesFixture) -> List<Change> = { emptyList() },
) : AutoCloseable {
    /** What the page has: the mockup's example, the same without tags, or nothing at all (the schema is always there). */
    enum class Content { Full, NoTags, Bare }

    private val dataDirectory: File = Files.createTempDirectory("hiki-properties-test").toFile()
    val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    lateinit var store: SqliteHikiStore
    lateinit var backend: StorePageProperties
    lateinit var editor: PageEditorState
    private var editing: PageEditing? = null

    val pageId: PageId = PageId.generate()
    val book = TypeId.generate()
    val task = TypeId.generate()
    val deadline = TypeId.generate()
    val person = TypeId.generate()

    val author = PropertyId.generate()
    val series = PropertyId.generate()
    val genre = PropertyId.generate()
    val pages = PropertyId.generate()
    val bookDue = PropertyId.generate()
    val done = PropertyId.generate()
    val taskDue = PropertyId.generate()
    val priority = PropertyId.generate()
    val review = PropertyId.generate()
    val owner = PropertyId.generate()
    val deadlineDue = PropertyId.generate()
    val personName = PropertyId.generate()

    private val fantasy = ChoiceId.generate()
    private val high = ChoiceId.generate()

    val properties: PagePropertiesState get() = editor.properties!!

    fun open(): PropertiesFixture = runBlocking {
        store = openDesktopStore(dataDirectory) as SqliteHikiStore
        store.writer.submit(schema())
        store.writer.submit(page())
        extraChanges(this@PropertiesFixture).takeIf { it.isNotEmpty() }?.let { store.writer.submit(it) }
        if (expanded) store.setPropertiesExpanded(pageId, true)
        openEditor()
        this@PropertiesFixture
    }

    /** Closes the store and opens it again from disk, with a new page editor (as after a restart). */
    fun reopen() = runBlocking {
        editing?.flush()
        store.awaitIdle()
        // Stop the old editor first: its properties state must not read the closed store.
        editing?.cancelAll()
        store.close()
        store = openDesktopStore(dataDirectory) as SqliteHikiStore
        openEditor()
    }

    private suspend fun openEditor() {
        backend = StorePageProperties(store)
        val opened = PageEditing(HikiEditorStore(store), UndoManager(), sessionScope, pageTitle = { "The Hobbit" }, propertiesBackend = backend)
        editing = opened
        editor = opened.open(pageId)
        // The first load (after the remembered expanded state) runs in the editor's scope.
        withTimeout(5_000) { while (properties.snapshot == null) delay(5) }
        awaitLoaded()
    }

    /** Waits until the properties have loaded and every queued write is in. */
    fun awaitLoaded() = runBlocking {
        store.awaitIdle()
        properties.reload()
    }

    fun path(propertyId: PropertyId): ValuePath = ValuePath.of(PathSegment.Property(propertyId))

    fun value(path: ValuePath): PropertyValue? = runBlocking {
        store.awaitIdle()
        store.loadAllValues().firstOrNull { it.pageId == pageId && it.path == path && !it.deleted }?.value
    }

    fun isMember(typeId: TypeId): Boolean = runBlocking {
        store.awaitIdle()
        store.loadAllMemberships().any { it.pageId == pageId && it.typeId == typeId && !it.deleted }
    }

    private fun schema(): List<Change> {
        val changes = ArrayList<Change>()
        changes += Change.TypeCreate(book, "Book")
        changes += Change.TypeCreate(task, "Task")
        changes += Change.TypeCreate(deadline, "Deadline")
        changes += Change.TypeCreate(person, "Person")
        var position: FractionalIndex? = null
        fun next(): FractionalIndex = FractionalIndex.between(position, null).also { position = it }
        fun property(id: PropertyId, typeId: TypeId, name: String, valueType: ValueType, mayBeEmpty: Boolean = false, default: PropertyValue? = null) {
            changes += Change.PropertyCreate(id, typeId, name, valueType, mayBeEmpty = mayBeEmpty, defaultValue = default, position = next())
        }
        property(author, book, "author", ValueType.Text, mayBeEmpty = true)
        property(series, book, "series", ValueType.Text, mayBeEmpty = true)
        property(
            genre, book, "genre",
            ValueType.Select(
                listOf(
                    SelectChoice(fantasy, "Fantasy"),
                    SelectChoice(ChoiceId.generate(), "Science fiction"),
                    SelectChoice(ChoiceId.generate(), "Non-fiction"),
                    SelectChoice(ChoiceId.generate(), "Poetry"),
                ),
            ),
        )
        property(pages, book, "pages", ValueType.Number, mayBeEmpty = true)
        property(bookDue, book, "due", ValueType.Date, mayBeEmpty = true)
        property(done, task, "done", ValueType.Checkbox, default = PropertyValue.Checkbox(false))
        property(taskDue, task, "due", ValueType.Date)
        property(
            priority, task, "priority",
            ValueType.Select(listOf(SelectChoice(ChoiceId.generate(), "Low"), SelectChoice(ChoiceId.generate(), "Medium"), SelectChoice(high, "High"))),
            mayBeEmpty = true,
        )
        property(review, task, "review", ValueType.TypeRef(deadline))
        property(owner, deadline, "owner", ValueType.Text)
        property(deadlineDue, deadline, "due", ValueType.Date)
        property(personName, person, "name", ValueType.Text)
        // The mockup's preview (B1) and the types' icons.
        for (previewed in listOf(author, pages, done, taskDue)) changes += Change.PropertySetPreview(previewed, true)
        changes += Change.TypeSetIcon(book, "menu_book")
        changes += Change.TypeSetIcon(task, "task_alt")
        changes += Change.TypeSetIcon(deadline, "event")
        changes += Change.TypeSetIcon(person, "person")
        return changes
    }

    private fun page(): List<Change> {
        val changes = ArrayList<Change>()
        changes += Change.PageCreate(pageId, null, FractionalIndex.between(null, null), "The Hobbit")
        if (content == Content.Bare) return changes
        // Book first, then Task: the order they were added.
        val bookPosition = FractionalIndex.between(null, null)
        changes += Change.PageAddType(pageId, book)
        changes += Change.PageMoveType(pageId, book, bookPosition)
        changes += Change.PageAddType(pageId, task)
        changes += Change.PageMoveType(pageId, task, FractionalIndex.between(bookPosition, null))
        if (content == Content.Full) changes += planSetTags(pageId, listOf("fantasy", "reread", "bookclub"), emptyList()) { ElementId.generate() }
        fun set(path: ValuePath, value: PropertyValue, position: FractionalIndex? = null) {
            changes += Change.ValueSet(pageId, path, value, position = position)
        }
        set(path(author), PropertyValue.Text("J. R. R. Tolkien"))
        set(path(series), PropertyValue.Empty)
        set(path(genre), PropertyValue.Select(fantasy))
        set(path(pages), PropertyValue.Number("310"))
        set(path(bookDue), PropertyValue.Date("2026-11-21"))
        set(path(done), PropertyValue.Checkbox(false))
        set(path(priority), PropertyValue.Select(high))
        set(path(review), PropertyValue.Instance(deadline))
        set(path(review).child(PathSegment.Property(owner)), PropertyValue.Text("Mara"))
        set(path(review).child(PathSegment.Property(deadlineDue)), PropertyValue.Date("2026-12-03"))
        val formats = ValuePath.of(PathSegment.Name("formats"))
        set(formats, PropertyValue.ListValue)
        val first = FractionalIndex.between(null, null)
        set(formats.child(PathSegment.Element(ElementId.generate())), PropertyValue.Text("paperback"), first)
        set(formats.child(PathSegment.Element(ElementId.generate())), PropertyValue.Text("ebook"), FractionalIndex.between(first, null))
        val loan = ValuePath.of(PathSegment.Name("loan"))
        set(loan, PropertyValue.Group)
        set(loan.child(PathSegment.Name("from")), PropertyValue.Text("Anna"))
        set(loan.child(PathSegment.Name("since")), PropertyValue.Date("2026-11-02"))
        return changes
    }

    override fun close() {
        runBlocking {
            // Wait for the editor's coroutines (a properties reload may be reading) before the store closes under them.
            sessionScope.coroutineContext.job.cancelAndJoin()
            runCatching { store.close() }
        }
        dataDirectory.deleteRecursively()
    }
}
