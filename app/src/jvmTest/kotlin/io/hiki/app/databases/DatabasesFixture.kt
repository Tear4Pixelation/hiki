package io.hiki.app.databases

import io.hiki.app.code.AppLanguage
import io.hiki.app.editor.HikiEditorStore
import io.hiki.core.databases.AggregateKind
import io.hiki.core.databases.BuilderQuery
import io.hiki.core.databases.ColumnConfig
import io.hiki.core.databases.Condition
import io.hiki.core.databases.ConditionOp
import io.hiki.core.databases.DatabaseConfig
import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.FooterCell
import io.hiki.core.databases.GroupKey
import io.hiki.core.databases.Operand
import io.hiki.core.databases.SortKey
import io.hiki.core.databases.StoredCode
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.ViewKind
import io.hiki.core.databases.ViewSlot
import io.hiki.core.databases.ViewSlotId
import io.hiki.core.databases.fieldKey
import io.hiki.core.databases.parseDatabaseBlock
import io.hiki.core.databases.renderDatabaseBlock
import io.hiki.core.lang.LangValue
import io.hiki.core.properties.TypeRegistry
import io.hiki.app.editor.PageEditing
import io.hiki.app.editor.PageEditorState
import io.hiki.core.model.BlockId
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
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import java.io.File
import java.nio.file.Files

/**
 * The databases mockup's "Grades" example in a real (desktop SQLite) store: Assessment pages (kind written / oral, a
 * grade, a date, tags) as subpages of "Grades", one of them incomplete (no grade); Task pages with a status for boards
 * and a Deadline instance (`review`) for "one row per instance". The host page "Grades" holds a database block
 * ([withBlock]) whose text is the config of [gradesConfig] (D1: the config is the block's text).
 */
class DatabasesFixture(
    private val withBlock: Boolean = true,
    /** The backend the editor's database blocks use, around the store's (tests that intercept its reads). */
    private val wrapBackend: (StoreDatabaseBackend) -> DatabaseBackend = { it },
) : AutoCloseable {
    private val dataDirectory: File = Files.createTempDirectory("hiki-databases-test").toFile()
    val sessionScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    lateinit var store: SqliteHikiStore
    lateinit var backend: StoreDatabaseBackend

    /** The session's query engine (D4.7), kept across [openEditor] like the app's. */
    lateinit var engine: io.hiki.storage.databases.DatabaseEngine
    lateinit var editor: PageEditorState

    /** The editor's undo history (the host page's steps are in `UndoScope.OnPage(hostPageId)`). */
    lateinit var undoManager: UndoManager
    private var editing: PageEditing? = null
    val opened = ArrayList<PageId>()

    val hostPageId: PageId = PageId.generate()
    val blockId: BlockId = BlockId.generate()
    val firstBlockId: BlockId = BlockId.generate()

    val assessment = TypeId.generate()
    val task = TypeId.generate()
    val deadline = TypeId.generate()
    val kind = PropertyId.generate()
    val grade = PropertyId.generate()
    val date = PropertyId.generate()
    val weight = PropertyId.generate()
    val status = PropertyId.generate()
    val due = PropertyId.generate()
    val review = PropertyId.generate()
    val owner = PropertyId.generate()
    val deadlineDue = PropertyId.generate()

    val written = ChoiceId.generate()
    val oral = ChoiceId.generate()
    val todo = ChoiceId.generate()
    val doing = ChoiceId.generate()
    val done = ChoiceId.generate()

    val pages = LinkedHashMap<String, PageId>()

    val tableSlot = ViewSlotId.generate()
    val allSlot = ViewSlotId.generate()
    val boardSlot = ViewSlotId.generate()

    /** The schema once written (the queries are printed against it). */
    lateinit var registry: TypeRegistry

    fun open(): DatabasesFixture = runBlocking {
        store = openDesktopStore(dataDirectory) as SqliteHikiStore
        store.writer.submit(schema())
        registry = store.loadTypeRegistry()
        store.writer.submit(content())
        openEditor()
        this@DatabasesFixture
    }

    /** Opens the host page in a new editor and backend (a reload: everything is read from the store again). */
    fun openEditor() {
        runBlocking {
            editing?.flush()
            editing?.cancelAll()
        }
        if (!::engine.isInitialized) engine = startDatabaseEngine(store, sessionScope)
        backend = StoreDatabaseBackend(store, engine)
        undoManager = UndoManager()
        val pageEditing = PageEditing(
            HikiEditorStore(store), undoManager, sessionScope,
            pageTitle = { id -> runBlocking { store.stateView.page(id)?.title } },
            databaseBackend = wrapBackend(backend),
        )
        editing = pageEditing
        editor = runBlocking { pageEditing.open(hostPageId) }
        editor.databases?.openPage = { opened += it }
    }

    /** A second page, "Physics", with a database block of one local table (saved views used on two pages, D11). */
    val secondPageId: PageId = PageId.generate()
    val secondBlockId: BlockId = BlockId.generate()
    lateinit var secondEditor: PageEditorState

    /** Writes the second page (once) and opens it in its own editor; returns its block's state. */
    fun openSecondPage(): DatabaseBlockState {
        runBlocking {
            if (store.stateView.page(secondPageId) == null) {
                val position = FractionalIndex.between(FractionalIndex.between(null, null), null)
                val slotPosition = FractionalIndex.between(null, null)
                val config = DatabaseConfig(views = mapOf(ViewSlotId.generate() to ViewSlot.Local(slotPosition, view = ViewConfig("Table"))))
                store.writer.submit(
                    listOf(
                        Change.PageCreate(secondPageId, null, position, "Physics"),
                        Change.BlockCreate(secondBlockId, secondPageId, FractionalIndex.between(null, null), renderDatabaseBlock(config)),
                    ),
                )
            }
            secondEditor = editing!!.open(secondPageId)
        }
        return secondEditor.databases!!.state(secondBlockId)
    }

    /**
     * A `subject: Tag` property on Assessment (may be empty), "maths" on Algebra test, shown as a column of the "All"
     * view (the tag picker in a cell, G30). Reopens the editor so the block reads the new schema. Returns the property.
     */
    fun addTagColumn(): PropertyId {
        val subject = PropertyId.generate()
        runBlocking {
            val position = store.loadTypeRegistry().liveProperties(assessment).maxOf { it.position }
            store.writer.submit(
                listOf(
                    Change.PropertyCreate(subject, assessment, "subject", ValueType.Tag, mayBeEmpty = true, position = FractionalIndex.between(position, null)),
                    Change.ValueSet(pages.getValue("Algebra test"), ValuePath.of(PathSegment.Property(subject)), PropertyValue.Tag("maths")),
                ),
            )
        }
        registry = runBlocking { store.loadTypeRegistry() }
        openEditor()
        primeBlock()
        val column = field(assessment, subject).fieldKey
        block.updateView(allSlot) { view ->
            val last = view.columns.values.maxOfOrNull { it.position }
            view.copy(columns = view.columns + (column to ColumnConfig(FractionalIndex.between(last, null), 140)))
        }
        awaitWrites()
        return subject
    }

    /** Waits until both editors' submissions are written. */
    fun awaitWrites() = runBlocking {
        editor.flush()
        if (::secondEditor.isInitialized) secondEditor.flush()
        store.awaitIdle()
    }

    /** Reads what the block loads when shown (registry, page counts, host page), for changes before the first frame. */
    fun primeBlock() = runBlocking {
        block.registry = backend.registry()
        block.pageCounts = backend.pageCounts()
        block.hostPage = backend.hostPage(hostPageId)
    }

    /** A field of [typeId]'s top-level property [propertyId]. */
    fun field(typeId: TypeId, propertyId: PropertyId): FieldRef = FieldRef.Property(typeId, listOf(propertyId))

    /** The block's config as stored (after the editor's pending writes). */
    fun storedConfig(): DatabaseConfig? = runBlocking {
        editor.flush()
        store.awaitIdle()
        store.loadBlocks(hostPageId).firstOrNull { it.id == blockId }?.text?.let(::parseDatabaseBlock)
    }

    /** The language context of the block's queries (`this` = the host page, which has no type). */
    fun queryContext() = io.hiki.core.lang.LangContext(io.hiki.core.lang.LangSchema(registry), thisTypes = emptySet(), place = io.hiki.core.lang.FormulaPlace.Query)

    /** The block's state (the one the editor renders). */
    val block: DatabaseBlockState get() = editor.databases!!.state(blockId)

    fun value(pageId: PageId, propertyId: PropertyId): PropertyValue? = runBlocking {
        store.awaitIdle()
        store.loadAllValues().firstOrNull { it.pageId == pageId && it.path == ValuePath.of(PathSegment.Property(propertyId)) && !it.deleted }?.value
    }

    fun title(pageId: PageId): String? = runBlocking {
        store.awaitIdle()
        store.stateView.page(pageId)?.title
    }

    fun blockTexts(): List<String> = runBlocking {
        editor.flush()
        store.awaitIdle()
        store.loadBlocks(hostPageId).map { it.text }
    }

    /** The "By kind" table: Assessment, grouped by kind, sorted by grade, the footer on; "All"; and a Board of Tasks. */
    fun gradesConfig(): DatabaseConfig {
        val kindField = field(assessment, kind)
        val gradeField = field(assessment, grade)
        fun code(query: BuilderQuery) = StoredCode(query.toCode(registry)!!)
        fun columns(vararg columns: Pair<FieldRef, Int>): Map<String, ColumnConfig> {
            val positions = FractionalIndex.nBetween(null, null, columns.size)
            return columns.withIndex().associate { (index, column) -> column.first.fieldKey to ColumnConfig(positions[index], column.second) }
        }
        val slotPositions = FractionalIndex.nBetween(null, null, 3)
        val byKind = ViewConfig(
            name = "By kind",
            kind = ViewKind.Table,
            query = code(
                BuilderQuery(
                    sources = listOf(assessment),
                    conditions = listOf(Condition(FieldRef.Tags, ConditionOp.Has, Operand.Literal(LangValue.Text("school")))),
                    group = GroupKey.Field(kindField),
                    sorts = listOf(SortKey(gradeField, descending = true)),
                ),
            ),
            columns = columns(kindField to 140, gradeField to 110, field(assessment, date) to 140, FieldRef.Tags to 180),
            footer = true,
            footerCells = mapOf(FieldRef.Title.fieldKey to FooterCell.Preset(AggregateKind.Count), gradeField.fieldKey to FooterCell.Preset(AggregateKind.Average)),
        )
        val all = ViewConfig(name = "All", kind = ViewKind.Table, query = code(BuilderQuery(listOf(assessment))), columns = columns(gradeField to 110))
        val board = ViewConfig(
            name = "Tasks",
            kind = ViewKind.Board,
            query = code(BuilderQuery(listOf(task), group = GroupKey.Field(field(task, status)))),
            columns = columns(field(task, due) to 140, field(task, status) to 140),
        )
        return DatabaseConfig(
            views = mapOf(
                tableSlot to ViewSlot.Local(slotPositions[0], view = byKind),
                allSlot to ViewSlot.Local(slotPositions[1], view = all),
                boardSlot to ViewSlot.Local(slotPositions[2], view = board),
            ),
        )
    }

    /** The analysis of [text] as one of the block's queries. */
    fun analyze(text: String) = AppLanguage.analyze(text, queryContext())

    private fun schema(): List<Change> {
        val changes = ArrayList<Change>()
        changes += Change.TypeCreate(assessment, "Assessment")
        changes += Change.TypeCreate(task, "Task")
        changes += Change.TypeCreate(deadline, "Deadline")
        var position: FractionalIndex? = null
        fun next(): FractionalIndex = FractionalIndex.between(position, null).also { position = it }
        fun property(id: PropertyId, typeId: TypeId, name: String, valueType: ValueType, mayBeEmpty: Boolean = false) {
            changes += Change.PropertyCreate(id, typeId, name, valueType, mayBeEmpty = mayBeEmpty, position = next())
        }
        property(kind, assessment, "kind", ValueType.Select(listOf(SelectChoice(written, "written"), SelectChoice(oral, "oral"))))
        property(grade, assessment, "grade", ValueType.Number)
        property(date, assessment, "date", ValueType.Date, mayBeEmpty = true)
        property(weight, assessment, "weight", ValueType.Number, mayBeEmpty = true)
        property(status, task, "status", ValueType.Select(listOf(SelectChoice(todo, "Todo"), SelectChoice(doing, "Doing"), SelectChoice(done, "Done"))))
        property(due, task, "due", ValueType.Date, mayBeEmpty = true)
        property(review, task, "review", ValueType.TypeRef(deadline), mayBeEmpty = true)
        property(owner, deadline, "owner", ValueType.Text, mayBeEmpty = true)
        property(deadlineDue, deadline, "due", ValueType.Date, mayBeEmpty = true)
        for (previewed in listOf(kind, grade, status, due)) changes += Change.PropertySetPreview(previewed, true)
        changes += Change.TypeSetIcon(assessment, "assignment")
        changes += Change.TypeSetIcon(task, "task_alt")
        changes += Change.TypeSetIcon(deadline, "event")
        return changes
    }

    private fun content(): List<Change> {
        val changes = ArrayList<Change>()
        changes += Change.PageCreate(hostPageId, null, FractionalIndex.between(null, null), "Grades")
        var blockPosition = FractionalIndex.between(null, null)
        changes += Change.BlockCreate(firstBlockId, hostPageId, blockPosition, "Grades of this school year.")
        if (withBlock) {
            blockPosition = FractionalIndex.between(blockPosition, null)
            changes += Change.BlockCreate(blockId, hostPageId, blockPosition, renderDatabaseBlock(gradesConfig()))
        }
        changes += Change.BlockCreate(BlockId.generate(), hostPageId, FractionalIndex.between(blockPosition, null), "Notes below the database.")
        var pagePosition: FractionalIndex? = null
        fun page(title: String, typeId: TypeId, tags: List<String>, values: List<Pair<PropertyId, PropertyValue>>): PageId {
            val pageId = PageId.generate()
            pagePosition = FractionalIndex.between(pagePosition, null)
            changes += Change.PageCreate(pageId, hostPageId, pagePosition!!, title)
            changes += Change.PageAddType(pageId, typeId)
            changes += Change.PageMoveType(pageId, typeId, FractionalIndex.between(null, null))
            if (tags.isNotEmpty()) changes += planSetTags(pageId, tags, emptyList()) { ElementId.generate() }
            // Properties that may be empty are explicitly empty unless given (else the page is incomplete).
            val defaults = when (typeId) {
                assessment -> listOf(date to PropertyValue.Empty, weight to PropertyValue.Empty)
                task -> listOf(due to PropertyValue.Empty, review to PropertyValue.Empty)
                else -> emptyList()
            }
            val all = defaults.filter { (id, _) -> values.none { it.first == id } } + values
            for ((propertyId, value) in all) changes += Change.ValueSet(pageId, ValuePath.of(PathSegment.Property(propertyId)), value)
            pages[title] = pageId
            return pageId
        }
        fun select(id: ChoiceId) = PropertyValue.Select(id)
        page("Algebra test", assessment, listOf("school", "maths"), listOf(kind to select(written), grade to PropertyValue.Number("1.7"), date to PropertyValue.Date("2026-10-02")))
        page("Essay on Kafka", assessment, listOf("school", "german"), listOf(kind to select(written), grade to PropertyValue.Number("2.3"), date to PropertyValue.Date("2026-10-14")))
        page("Physics quiz", assessment, listOf("school", "physics"), listOf(kind to select(written), grade to PropertyValue.Number("2.5"), date to PropertyValue.Date("2026-11-03"), weight to PropertyValue.Number("0.5")))
        page("Oral exam", assessment, listOf("school", "english"), listOf(kind to select(oral), grade to PropertyValue.Number("2.0"), date to PropertyValue.Date("2026-11-10")))
        page("Presentation", assessment, listOf("school", "history"), listOf(kind to select(oral), grade to PropertyValue.Number("1.3")))
        // Incomplete: grade is required and missing.
        page("Snow Crash report", assessment, listOf("school"), listOf(kind to select(written)))
        page("Write Q4 report", task, emptyList(), listOf(status to select(doing), due to PropertyValue.Date("2026-12-01")))
        val withReview = page("Tax return", task, emptyList(), listOf(status to select(todo), due to PropertyValue.Date("2027-01-31")))
        val reviewPath = ValuePath.of(PathSegment.Property(review))
        changes += Change.ValueSet(withReview, reviewPath, PropertyValue.Instance(deadline))
        changes += Change.ValueSet(withReview, reviewPath.child(PathSegment.Property(owner)), PropertyValue.Text("Mara"))
        changes += Change.ValueSet(withReview, reviewPath.child(PathSegment.Property(deadlineDue)), PropertyValue.Date("2027-01-15"))
        page("Plan holidays", task, emptyList(), listOf(status to select(done)))
        page("Book dentist", task, emptyList(), listOf(status to select(todo)))
        return changes
    }

    override fun close() {
        runBlocking {
            editing?.flush()
            editing?.cancelAll()
            store.awaitIdle()
            // The session's coroutines (the engine's) stop before the store closes, as in HikiSession.close.
            sessionScope.coroutineContext.job.cancelAndJoin()
            if (::engine.isInitialized) engine.close()
            store.close()
        }
        dataDirectory.deleteRecursively()
    }
}
