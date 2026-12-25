package io.hiki.storage

import androidx.sqlite.SQLiteConnection
import androidx.sqlite.async.executeSQL
import androidx.sqlite.async.open
import androidx.sqlite.async.prepare
import androidx.sqlite.async.step
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import io.hiki.core.databases.DatabaseConfig
import io.hiki.core.databases.DatabaseField
import io.hiki.core.databases.StoredCode
import io.hiki.core.databases.SavedViewId
import io.hiki.core.databases.SavedViewUse
import io.hiki.core.databases.planSaveAsReusableView
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.ViewField
import io.hiki.core.databases.ViewSlot
import io.hiki.core.databases.ViewSlotId
import io.hiki.core.databases.parseDatabaseBlock
import io.hiki.core.databases.renderDatabaseBlock
import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import io.hiki.core.model.PageId
import io.hiki.core.model.PagePreviewOverride
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.sql.SharedSchema
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.properties.TypeInstance
import io.hiki.core.model.descriptionPageIdOf
import io.hiki.core.properties.planDescriptionPage
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import java.io.File
import java.io.RandomAccessFile
import kotlin.test.AfterTest
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MigrationTest {
    private val directory = newTestDirectory()
    private val databaseFile = File(directory, "client.db")

    @AfterTest
    fun deleteDirectory() {
        directory.deleteRecursively()
    }

    private suspend fun openConnection(file: File = databaseFile): SQLiteConnection =
        BundledSQLiteDriver().open(file.absolutePath)

    /** Writes the version 1 fixture (a database as M1 left it) to [databaseFile]. */
    private suspend fun writeVersion1Fixture() {
        val script = MigrationTest::class.java.getResource("/migration/v1-fixture.sql")!!.readText()
        val statements = script.lines()
            .filterNot { it.trimStart().startsWith("--") }
            .joinToString("\n")
            .split(Regex(";\\s*\\n"))
            .map { it.trim().removeSuffix(";") }
            .filter { it.isNotEmpty() }
        val connection = openConnection()
        for (statement in statements) connection.executeSQL(statement)
        connection.close()
    }

    private suspend fun SQLiteConnection.rows(sql: String): List<List<String?>> {
        val statement = prepare(sql)
        try {
            val rows = ArrayList<List<String?>>()
            while (statement.step()) {
                rows.add(List(statement.getColumnCount()) { column -> if (statement.isNull(column)) null else statement.getText(column) })
            }
            return rows
        } finally {
            statement.close()
        }
    }

    /** Column definitions and indexes of the shared tables, for comparing two databases. */
    private suspend fun SQLiteConnection.sharedTableShapes(): Map<String, List<List<String?>>> =
        SharedSchema.rowTables.associateWith { table ->
            rows("PRAGMA table_info($table)") +
                rows("SELECT name, sql FROM sqlite_master WHERE type = 'index' AND tbl_name = '$table' ORDER BY name")
        }

    @Test
    fun version1FixtureMigratesWithItsData() = runTest {
        writeVersion1Fixture()
        val store = openTestStore(directory)
        assertEquals(DeviceId("0193a5c4-0000-7000-8000-0000000000dd"), store.deviceId)
        val pages = store.loadAllPages().associateBy { it.title }
        assertEquals(setOf("Home", "Child", "Old trash"), pages.keys)
        assertEquals(pages.getValue("Home").id, pages.getValue("Child").parentId)
        assertTrue(pages.getValue("Old trash").deleted)
        assertNull(pages.getValue("Old trash").deletedAt)
        val home = pages.getValue("Home").id
        assertEquals(listOf("# Home", "some **bold** text"), store.loadBlocks(home).map { it.text })
        assertTrue(store.loadAllBlocks().all { it.textDeviceId == null && it.textVersion == 0L })
        assertEquals(0, store.pendingOperationCount())

        // The migrated database takes operations; the first one gets device sequence 1.
        val committed = store.commit(listOf(Change.BlockCreate(BlockId.generate(), home, FractionalIndex("a3"), "new")))
        assertEquals(1, committed.operation.deviceSequence)
        store.close()

        val connection = openConnection()
        assertEquals(listOf(listOf<String?>("${SqliteHikiStore.schemaVersion}")), connection.rows("PRAGMA user_version"))
        connection.close()
    }

    @Test
    fun version2WithPendingWorkMigratesToTheCurrentVersion() = runTest {
        // A database as M2 left it: version 2 with an operation in the outbox and a confirmed sequence.
        val version2 = openConnection()
        for (statement in ClientMigrations.all.take(2).flatten()) version2.executeSQL(statement)
        version2.executeSQL("PRAGMA user_version = 2")
        version2.close()
        val store = openTestStore(directory)
        val pageId = PageId.generate()
        store.commit(listOf(Change.PageCreate(pageId, null, FractionalIndex("a0"), "Pending")))
        store.close()
        val reopened = openTestStore(directory)
        assertEquals(1, reopened.pendingOperationCount())
        assertEquals(0L, reopened.syncStorage.stagedRowCount(), "the snapshot staging tables exist and are empty")
        assertEquals(null, reopened.syncStorage.syncState().workspaceId)
        reopened.close()
        val connection = openConnection()
        assertEquals(listOf(listOf<String?>("${SqliteHikiStore.schemaVersion}")), connection.rows("PRAGMA user_version"))
        connection.close()
    }

    @Test
    fun version3WithDataMigratesToVersion4AndTakesPropertyOperations() = runTest {
        // A database as M3 left it: version 3 with a confirmed page, a pending block and a staged snapshot row.
        val version3 = openConnection()
        for (statement in ClientMigrations.all.take(3).flatten()) version3.executeSQL(statement)
        version3.executeSQL("PRAGMA user_version = 3")
        version3.close()
        val store = openTestStore(directory)
        val pageId = PageId.generate()
        store.commit(listOf(Change.PageCreate(pageId, null, FractionalIndex("a0"), "Book page")))
        store.close()

        val migrated = openTestStore(directory)
        assertEquals(1, migrated.pendingOperationCount(), "the pending work survives")
        assertEquals(0L, migrated.syncStorage.stagedRowCount())
        val typeId = TypeId.generate()
        val propertyId = PropertyId.generate()
        migrated.commit(
            listOf(
                Change.TypeCreate(typeId, "Book"),
                Change.PropertyCreate(propertyId, typeId, "author", ValueType.Text, position = FractionalIndex("a0")),
                Change.PageAddType(pageId, typeId),
                Change.ValueSet(pageId, ValuePath.of(PathSegment.Property(propertyId)), PropertyValue.Text("Le Guin")),
            ),
        )
        val properties = migrated.loadPageProperties(pageId)
        assertTrue(properties.isComplete)
        assertEquals(listOf(TypeInstance(pageId, ValuePath.ROOT, complete = true)), migrated.findInstances(typeId))
        migrated.close()
        val connection = openConnection()
        assertEquals(listOf(listOf<String?>("${SqliteHikiStore.schemaVersion}")), connection.rows("PRAGMA user_version"))
        connection.close()
    }

    @Test
    fun version4WithPropertiesMigratesToVersion5AndTakesPreviewOperations() = runTest {
        // A database as the M6 backend left it: version 4 with a type, a property and a staged snapshot property.
        val version4 = openConnection()
        for (statement in ClientMigrations.all.take(4).flatten()) version4.executeSQL(statement)
        val typeId = TypeId.generate()
        val propertyId = PropertyId.generate()
        version4.executeSQL("INSERT INTO types(id, name, deleted) VALUES ('${typeId.value}', 'Book', 0)")
        for (table in listOf("type_properties", "snapshot_type_properties")) {
            version4.executeSQL(
                "INSERT INTO $table(id, type_id, name, value_type, may_be_empty, shareable, default_value, position, deleted) " +
                    "VALUES ('${propertyId.value}', '${typeId.value}', 'author', '{\"kind\":\"text\"}', 0, 0, NULL, 'a0', 0)",
            )
        }
        version4.executeSQL("PRAGMA user_version = 4")
        version4.close()

        val migrated = openTestStore(directory)
        val author = migrated.loadTypeRegistry().property(propertyId)!!
        assertEquals(false, author.preview, "existing properties are not previewed")
        assertEquals(1L, migrated.syncStorage.stagedRowCount(), "staging gained the column")
        val pageId = PageId.generate()
        val path = ValuePath.of(PathSegment.Name("note"))
        migrated.commit(
            listOf(
                Change.PageCreate(pageId, null, FractionalIndex("a0"), "Page"),
                Change.PropertySetPreview(propertyId, true),
                Change.PageSetPreview(pageId, path, show = true),
            ),
        )
        assertTrue(migrated.loadTypeRegistry().property(propertyId)!!.preview)
        assertEquals(listOf(PagePreviewOverride(pageId, path, show = true)), migrated.loadAllPreviews())
        migrated.close()
    }

    @Test
    fun version5WithPagesMigratesToVersion6AndTakesTypeDescriptions() = runTest {
        // A database as the page-properties backend left it: version 5 with a page, a type and a staged snapshot page.
        val version5 = openConnection()
        for (statement in ClientMigrations.all.take(5).flatten()) version5.executeSQL(statement)
        val pageId = PageId.generate()
        val typeId = TypeId.generate()
        for (table in listOf("pages", "snapshot_pages")) {
            version5.executeSQL("INSERT INTO $table(id, parent_id, position, title, deleted) VALUES ('${pageId.value}', NULL, 'a0', 'Old page', 0)")
        }
        version5.executeSQL("INSERT INTO types(id, name, deleted) VALUES ('${typeId.value}', 'Book', 0)")
        version5.executeSQL("PRAGMA user_version = 5")
        version5.close()

        val migrated = openTestStore(directory)
        assertEquals(listOf(pageId), migrated.loadAllPages().map { it.id }, "existing pages are ordinary pages")
        assertNull(migrated.loadAllPages().single().descriptionOf)
        assertEquals(1L, migrated.syncStorage.stagedRowCount(), "staging gained the column")
        val descriptionPage = descriptionPageIdOf(typeId)
        migrated.commit(
            planDescriptionPage(typeId, migrated.loadTypeDescriptionPage(typeId)) +
                Change.BlockCreate(BlockId.generate(), descriptionPage, FractionalIndex("a0"), "About books"),
        )
        assertEquals(typeId, migrated.loadTypeDescriptionPage(typeId)!!.descriptionOf)
        assertEquals(listOf("About books"), migrated.loadBlocks(descriptionPage).map { it.text })
        assertEquals(listOf(pageId), migrated.loadAllPages().map { it.id }, "the description page is not a workspace page")
        migrated.close()
        val connection = openConnection()
        assertEquals(listOf(listOf<String?>("${SqliteHikiStore.schemaVersion}")), connection.rows("PRAGMA user_version"))
        connection.close()
    }

    @Test
    fun version6WithPropertiesMigratesToVersion7AndTakesSubproperties() = runTest {
        // A database as the type editor's backend left it: version 6 with a Group property and a staged snapshot copy.
        val version6 = openConnection()
        for (statement in ClientMigrations.all.take(6).flatten()) version6.executeSQL(statement)
        val typeId = TypeId.generate()
        val groupId = PropertyId.generate()
        version6.executeSQL("INSERT INTO types(id, name, deleted) VALUES ('${typeId.value}', 'Book', 0)")
        for (table in listOf("type_properties", "snapshot_type_properties")) {
            version6.executeSQL(
                "INSERT INTO $table(id, type_id, name, value_type, may_be_empty, shareable, default_value, position, deleted, preview) " +
                    "VALUES ('${groupId.value}', '${typeId.value}', 'ka', '{\"kind\":\"group\"}', 0, 0, NULL, 'a0', 0, 1)",
            )
        }
        version6.executeSQL("PRAGMA user_version = 6")
        version6.close()

        val migrated = openTestStore(directory)
        val ka = migrated.loadTypeRegistry().property(groupId)!!
        assertNull(ka.parentId, "existing properties are top-level")
        assertNull(ka.previewName)
        assertTrue(ka.preview, "the other columns are untouched")
        assertEquals(1L, migrated.syncStorage.stagedRowCount(), "staging gained the columns")
        val childId = PropertyId.generate()
        migrated.commit(
            listOf(
                Change.PropertyCreateChild(childId, groupId, "num", ValueType.Text, position = FractionalIndex("a0")),
                Change.PropertySetPreviewName(childId, "KA number"),
            ),
        )
        val registry = migrated.loadTypeRegistry()
        assertEquals(groupId, registry.property(childId)!!.parentId)
        assertEquals("KA number", registry.previewLabel(childId))
        assertEquals(listOf(groupId, childId), registry.liveDefinitions(typeId).map { it.id })
        migrated.close()
        val connection = openConnection()
        assertEquals(listOf(listOf<String?>("${SqliteHikiStore.schemaVersion}")), connection.rows("PRAGMA user_version"))
        connection.close()
    }

    @Test
    fun version7WithEmptyGroupsMigratesToVersion8AndStoresThemAsGroups() = runTest {
        // A database as the subproperties' backend left it: explicit empties at groups and elsewhere.
        val version7 = openConnection()
        for (statement in ClientMigrations.all.take(7).flatten()) version7.executeSQL(statement)
        val pageId = PageId.generate()
        val typeId = TypeId.generate()
        val ka = PropertyId.generate()
        val title = PropertyId.generate()
        version7.executeSQL("INSERT INTO pages(id, parent_id, position, title, deleted) VALUES ('${pageId.value}', NULL, 'a0', 'Page', 0)")
        version7.executeSQL("INSERT INTO types(id, name, deleted) VALUES ('${typeId.value}', 'Book', 0)")
        for ((propertyId, name, valueType) in listOf(Triple(ka, "ka", "group"), Triple(title, "title", "text"))) {
            version7.executeSQL(
                "INSERT INTO type_properties(id, type_id, name, value_type, may_be_empty, shareable, default_value, position, deleted) " +
                    "VALUES ('${propertyId.value}', '${typeId.value}', '$name', '{\"kind\":\"$valueType\"}', 1, 0, NULL, 'a0', 0)",
            )
        }
        val empty = "'{\"kind\":\"empty\"}'"
        val emptyBefore = "'{\"value\":{\"kind\":\"empty\"},\"deleted\":false}'"
        // (path SQL, property_id, deleted, declared_type, bulk_previous)
        val rows = listOf(
            listOf("'p:${ka.value}'", "'${ka.value}'", "0", "NULL", emptyBefore),
            listOf("'p:${title.value}'", "'${title.value}'", "0", "NULL", emptyBefore),
            listOf("'s:group:box'", "NULL", "1", "NULL", "NULL"),
            listOf("'s:group:box' || char(31) || 'n:inner'", "NULL", "0", "NULL", "NULL"),
            listOf("'n:address'", "NULL", "0", "'{\"kind\":\"group\"}'", "NULL"),
            listOf("'n:note'", "NULL", "0", "NULL", "NULL"),
        )
        for ((path, propertyId, deleted, declared, bulkPrevious) in rows) {
            version7.executeSQL(
                "INSERT INTO property_values(id, page_id, path, property_id, value, deleted, declared_type, bulk_previous) " +
                    "VALUES ('${pageId.value}:' || $path, '${pageId.value}', $path, $propertyId, $empty, $deleted, $declared, $bulkPrevious)",
            )
        }
        version7.executeSQL("PRAGMA user_version = 7")
        version7.close()

        openTestStore(directory).close()
        val connection = openConnection()
        val stored = connection.rows("SELECT replace(path, char(31), '/'), value, bulk_previous FROM property_values ORDER BY path")
            .associate { (path, value, bulkPrevious) -> path!! to (value to bulkPrevious) }
        val group = "{\"kind\":\"group\"}"
        val emptyValue = "{\"kind\":\"empty\"}"
        assertEquals(group to "{\"value\":{\"kind\":\"group\"},\"deleted\":false}", stored["p:${ka.value}"], "a Group property's slot")
        assertEquals(emptyValue to "{\"value\":{\"kind\":\"empty\"},\"deleted\":false}", stored["p:${title.value}"], "a Text property keeps its empty")
        assertEquals(group to null, stored["s:group:box"], "a shared group key, deleted too")
        assertEquals(emptyValue to null, stored["s:group:box/n:inner"], "a field inside a group is not a group")
        assertEquals(group to null, stored["n:address"], "an own property declared as a group")
        assertEquals(emptyValue to null, stored["n:note"])
        assertEquals(listOf(listOf<String?>("${SqliteHikiStore.schemaVersion}")), connection.rows("PRAGMA user_version"))
        connection.close()
    }

    @Test
    fun version8WithBlocksMigratesToVersion9AndRemembersActiveSlots() = runTest {
        // A version 8 database with a page and a database block (written by a client that knew the block text only).
        val version8 = openConnection()
        for (statement in ClientMigrations.all.take(8).flatten()) version8.executeSQL(statement)
        val pageId = PageId.generate()
        val blockId = BlockId.generate()
        val slotId = ViewSlotId(PageId.generate().value)
        val config = DatabaseConfig(views = mapOf(slotId to ViewSlot.Local(FractionalIndex("a0"), view = ViewConfig("Table"))))
        val text = renderDatabaseBlock(config).replace("'", "''")
        version8.executeSQL("INSERT INTO pages(id, parent_id, position, title, deleted) VALUES ('${pageId.value}', NULL, 'a0', 'Page', 0)")
        version8.executeSQL("INSERT INTO blocks(id, page_id, position, text, deleted) VALUES ('${blockId.value}', '${pageId.value}', 'a0', '$text', 0)")
        version8.executeSQL("PRAGMA user_version = 8")
        version8.close()

        val store = openTestStore(directory)
        assertEquals(null, store.activeSlot(blockId))
        store.setActiveSlot(blockId, slotId)
        assertEquals(slotId, store.activeSlot(blockId))
        val typeId = TypeId.generate()
        store.commit(listOf(Change.TypeCreate(typeId, "Subject"), Change.PageAddType(pageId, typeId)))
        store.commit(listOf(Change.DatabaseSet(blockId, DatabaseField.View(slotId, ViewField.Name), JsonPrimitive("Tests"))))
        val blocks = store.loadDatabaseBlocks()
        assertEquals(listOf(blockId), blocks.map { it.blockId })
        assertEquals(setOf(typeId), blocks.single().hostTypes)
        assertEquals("Tests", (parseDatabaseBlock(blocks.single().text)!!.views.getValue(slotId) as ViewSlot.Local).view.name)
        store.close()
        assertEquals(listOf(listOf<String?>("${SqliteHikiStore.schemaVersion}")), openConnection().rows("PRAGMA user_version"))
        assertEquals(22, SqliteHikiStore.schemaVersion)
        // Version 21 (iterations): page_iterations and the snapshot cache, empty after the migration.
        assertEquals(listOf(listOf<String?>("0")), openConnection().rows("SELECT COUNT(*) FROM page_iterations"))
        assertEquals(listOf(listOf<String?>("0")), openConnection().rows("SELECT COUNT(*) FROM iteration_cache"))
    }

    /**
     * Version 13 (the row feed, accounts.md A18): the sequence bookkeeping goes, the workspace and the outbox stay, and
     * the next feed is the whole state (no cursor). `operation_log` now holds the device's own confirmed operations.
     */
    @Test
    fun version12WithSequencesMigratesToVersion13KeepingTheOutbox() = runTest {
        val version12 = openConnection()
        for (statement in ClientMigrations.all.take(12).flatten()) version12.executeSQL(statement)
        version12.executeSQL("INSERT INTO sync_state(key, value) VALUES ('last_applied_sequence', '41'), ('snapshot_sequence', '7'), ('server_workspace_id', 'w-1')")
        version12.executeSQL("INSERT INTO operation_log(server_sequence, operation_id, operation_json) VALUES (41, 'op', '{}')")
        version12.executeSQL("PRAGMA user_version = 12")
        version12.close()

        val store = openTestStore(directory)
        assertEquals(StoredSyncState(cursor = null, workspaceId = "w-1"), store.syncStorage.syncState())
        val pageId = PageId.generate()
        val committed = store.commit(listOf(Change.PageCreate(pageId, null, FractionalIndex("a0"), "Written offline")))
        store.writer.rebase { confirmThrough(committed.operation.deviceSequence, emptyList(), kotlin.time.Instant.parse("2026-11-16T10:00:00Z")) }
        store.close()
        val connection = openConnection()
        assertEquals(listOf(listOf<String?>("1", committed.operation.operationId.value)), connection.rows("SELECT device_sequence, operation_id FROM operation_log"))
        assertEquals(emptyList(), connection.rows("SELECT key FROM sync_state WHERE key IN ('last_applied_sequence', 'snapshot_sequence')"))
        connection.close()
    }

    @Test
    fun version10WithDatabaseBlocksMigratesToVersion11AndTakesSavedViews() = runTest {
        // A version 10 database (before saved views) with a page, a database block and a staged snapshot block.
        val version10 = openConnection()
        for (statement in ClientMigrations.all.take(10).flatten()) version10.executeSQL(statement)
        val pageId = PageId.generate()
        val blockId = BlockId.generate()
        val slotId = ViewSlotId(PageId.generate().value)
        val config = DatabaseConfig(views = mapOf(slotId to ViewSlot.Local(FractionalIndex("a0"), view = ViewConfig("Class tests"))))
        val text = renderDatabaseBlock(config).replace("'", "''")
        version10.executeSQL("INSERT INTO pages(id, parent_id, position, title, deleted) VALUES ('${pageId.value}', NULL, 'a0', 'Physics', 0)")
        version10.executeSQL("INSERT INTO blocks(id, page_id, position, text, deleted) VALUES ('${blockId.value}', '${pageId.value}', 'a0', '$text', 0)")
        version10.executeSQL("INSERT INTO snapshot_blocks(id, page_id, position, text, deleted) VALUES ('${blockId.value}', '${pageId.value}', 'a0', 'staged', 0)")
        version10.executeSQL("PRAGMA user_version = 10")
        version10.close()

        val store = openTestStore(directory)
        assertEquals(emptyList(), store.loadSavedViews())
        val savedViewId = SavedViewId.generate()
        store.commit(planSaveAsReusableView(blockId, parseDatabaseBlock(store.stateView.block(blockId)!!.text)!!, slotId, savedViewId, "Class tests"))
        assertEquals(listOf("Class tests" to 1), store.loadSavedViews().map { it.name to it.pageCount })
        assertEquals(listOf(SavedViewUse(blockId, pageId, "Physics")), store.savedViewUsage(savedViewId))
        assertEquals(ViewConfig("Class tests"), store.loadSavedView(savedViewId)?.view)
        store.close()
        val connection = openConnection()
        assertEquals(listOf(listOf<String?>("${SqliteHikiStore.schemaVersion}")), connection.rows("PRAGMA user_version"))
        assertEquals(listOf(listOf<String?>("staged")), connection.rows("SELECT text FROM snapshot_blocks"), "staged rows kept")
        assertEquals(listOf(listOf<String?>("0")), connection.rows("SELECT COUNT(*) FROM snapshot_saved_views"))
        connection.close()
    }

    @Test
    fun version11WithPropertiesMigratesToVersion12AndStoresFormulas() = runTest {
        // A version 11 database (saved views, before computed properties) with a type and a property.
        val version11 = openConnection()
        for (statement in ClientMigrations.all.take(11).flatten()) version11.executeSQL(statement)
        val pageId = PageId.generate()
        val typeId = TypeId.generate()
        val grade = PropertyId.generate()
        version11.executeSQL("INSERT INTO pages(id, parent_id, position, title, deleted) VALUES ('${pageId.value}', NULL, 'a0', 'Physics', 0)")
        version11.executeSQL("INSERT INTO types(id, name, deleted) VALUES ('${typeId.value}', 'Subject', 0)")
        version11.executeSQL(
            "INSERT INTO type_properties(id, type_id, name, value_type, may_be_empty, shareable, default_value, position, deleted, preview, parent_id, preview_name, nested_into) " +
                "VALUES ('${grade.value}', '${typeId.value}', 'grade', '{\"kind\":\"number\"}', 0, 0, NULL, 'a0', 0, 1, NULL, NULL, NULL)",
        )
        version11.executeSQL("PRAGMA user_version = 11")
        version11.close()

        val store = openTestStore(directory)
        val migrated = store.loadTypeRegistry().property(grade)!!
        assertEquals(ValueType.Number, migrated.valueType)
        assertEquals(null, migrated.formula)
        assertEquals(true, migrated.preview, "earlier columns untouched")
        // Retyped to Computed with a formula: stored and read back (the column and the staging copy exist).
        store.commit(listOf(Change.PropertySetValueType(grade, ValueType.Computed), Change.PropertySetFormula(grade, StoredCode("1 + 2"))))
        val computed = store.loadTypeRegistry().property(grade)!!
        assertEquals(ValueType.Computed, computed.valueType)
        assertEquals(StoredCode("1 + 2"), computed.formula)
        store.close()
        val connection = openConnection()
        for (table in listOf("type_properties", "snapshot_type_properties")) {
            assertTrue(connection.rows("PRAGMA table_info($table)").any { it[1] == "formula" }, table)
        }
        assertEquals(listOf(listOf<String?>("{\"text\":\"1 + 2\",\"v\":1}")), connection.rows("SELECT formula FROM type_properties"))
        connection.close()
    }

    @Test
    fun version15WithBlocksMigratesToVersion16AndTakesTextDeltas() = runTest {
        // A version 15 database (before the text CRDT, docs/rtc.md §3) with a confirmed block and a staged one.
        val version15 = openConnection()
        for (statement in ClientMigrations.all.take(15).flatten()) version15.executeSQL(statement)
        val pageId = PageId.generate()
        val blockId = BlockId.generate()
        version15.executeSQL("INSERT INTO pages(id, parent_id, position, title, deleted) VALUES ('${pageId.value}', NULL, 'a0', 'Notes', 0)")
        version15.executeSQL(
            "INSERT INTO blocks(id, page_id, position, text, text_version, deleted, text_device_id) VALUES ('${blockId.value}', '${pageId.value}', 'a0', 'hello', 7, 0, NULL)",
        )
        version15.executeSQL("INSERT INTO snapshot_blocks(id, page_id, position, text, deleted) VALUES ('${blockId.value}', '${pageId.value}', 'a0', 'staged', 0)")
        version15.executeSQL("PRAGMA user_version = 15")
        version15.close()

        val store = openTestStore(directory)
        val plain = store.stateView.block(blockId)!!
        assertEquals(null, plain.textState, "existing blocks stay plain")
        assertEquals(7L, plain.textVersion)
        // A delta made against the implicit seed (hello @ 7) integrates and stores the state.
        val delta = io.hiki.core.operations.BlockTexts.stateOf(plain)!!.insert(store.deviceId, 5, " world")
        store.commit(listOf(Change.BlockTextDelta(blockId, delta)))
        val edited = store.stateView.block(blockId)!!
        assertEquals("hello world", edited.text)
        assertEquals("hello world", io.hiki.core.operations.BlockTexts.stateOf(edited)?.text)
        store.close()
        val connection = openConnection()
        assertEquals(listOf(listOf<String?>("${SqliteHikiStore.schemaVersion}")), connection.rows("PRAGMA user_version"))
        assertEquals(listOf(listOf<String?>(edited.textState)), connection.rows("SELECT text_state FROM blocks"))
        assertEquals(listOf(listOf<String?>("staged", null)), connection.rows("SELECT text, text_state FROM snapshot_blocks"), "staged rows kept")
        connection.close()
    }

    @Test
    fun version17WithBlocksMigratesToVersion18AndStoresReseededAt() = runTest {
        // A version 17 database (before the epoch reset, docs/rtc-r5.md §3.1) with a block that has a state.
        val version17 = openConnection()
        for (statement in ClientMigrations.all.take(17).flatten()) version17.executeSQL(statement)
        val pageId = PageId.generate()
        val blockId = BlockId.generate()
        val state = io.hiki.core.text.BlockText.seed("hello", 4).also { it.insert(io.hiki.core.model.DeviceId("d"), 5, "!") }
        val encoded = io.hiki.core.text.TextCodec.encodeBase64(state)
        version17.executeSQL("INSERT INTO pages(id, parent_id, position, title, deleted) VALUES ('${pageId.value}', NULL, 'a0', 'Notes', 0)")
        version17.executeSQL(
            "INSERT INTO blocks(id, page_id, position, text, text_version, deleted, text_device_id, text_state) " +
                "VALUES ('${blockId.value}', '${pageId.value}', 'a0', 'hello!', 5, 0, NULL, '$encoded')",
        )
        version17.executeSQL("PRAGMA user_version = 17")
        version17.close()

        val store = openTestStore(directory)
        val kept = store.stateView.block(blockId)!!
        assertEquals(null, kept.reseededAt, "never reset")
        assertEquals(encoded, kept.textState)
        store.close()
        val connection = openConnection()
        assertEquals(listOf(listOf<String?>("${SqliteHikiStore.schemaVersion}")), connection.rows("PRAGMA user_version"))
        connection.executeSQL("UPDATE blocks SET text_state = NULL, text_version = 6, reseeded_at = 6")
        connection.close()
        val reopened = openTestStore(directory)
        assertEquals(6L, reopened.stateView.block(blockId)!!.reseededAt)
        reopened.close()
    }

    @Test
    fun version18WithPagesMigratesToVersion19AndTakesTitleDeltas() = runTest {
        // A version 18 database (before live titles, docs/rtc-r5.md §6) with a page and a staged one.
        val version18 = openConnection()
        for (statement in ClientMigrations.all.take(18).flatten()) version18.executeSQL(statement)
        val pageId = PageId.generate()
        version18.executeSQL("INSERT INTO pages(id, parent_id, position, title, deleted) VALUES ('${pageId.value}', NULL, 'a0', 'Notes', 0)")
        version18.executeSQL("INSERT INTO snapshot_pages(id, parent_id, position, title, deleted) VALUES ('${pageId.value}', NULL, 'a0', 'Staged', 0)")
        version18.executeSQL("PRAGMA user_version = 18")
        version18.close()

        val store = openTestStore(directory)
        val plain = store.stateView.page(pageId)!!
        assertEquals(null, plain.titleState, "existing titles stay plain")
        assertEquals(0L, plain.titleVersion)
        // A title delta made against the implicit seed (Notes @ 0, seeded as 1) integrates and stores the state.
        val delta = io.hiki.core.operations.PageTitles.stateOf(plain)!!.insert(store.deviceId, 5, " 2")
        store.commit(listOf(Change.PageTitleDelta(pageId, delta)))
        val edited = store.stateView.page(pageId)!!
        assertEquals("Notes 2", edited.title)
        assertEquals("Notes 2", io.hiki.core.operations.PageTitles.stateOf(edited)?.text)
        store.close()
        val connection = openConnection()
        assertEquals(listOf(listOf<String?>("${SqliteHikiStore.schemaVersion}")), connection.rows("PRAGMA user_version"))
        assertEquals(listOf(listOf<String?>("0", edited.titleState)), connection.rows("SELECT title_version, title_state FROM pages"))
        assertEquals(listOf(listOf<String?>("Staged", "0", null)), connection.rows("SELECT title, title_version, title_state FROM snapshot_pages"), "staged rows kept")
        connection.close()
    }

    @Test
    fun version19MigratesToVersion20AndStoresCanvasPagesAndPlacements() = runTest {
        // A version 19 database (before canvases, docs/canvas.md §2) with a page, a block and a staged block.
        val version19 = openConnection()
        for (statement in ClientMigrations.all.take(19).flatten()) version19.executeSQL(statement)
        val pageId = PageId.generate()
        val blockId = BlockId.generate()
        version19.executeSQL("INSERT INTO pages(id, parent_id, position, title, deleted) VALUES ('${pageId.value}', NULL, 'a0', 'Notes', 0)")
        version19.executeSQL("INSERT INTO blocks(id, page_id, position, text, text_version, deleted) VALUES ('${blockId.value}', '${pageId.value}', 'a0', 'Hi', 1, 0)")
        version19.executeSQL("INSERT INTO snapshot_blocks(id, page_id, position, text, text_version, deleted) VALUES ('${blockId.value}', '${pageId.value}', 'a0', 'Staged', 1, 0)")
        version19.executeSQL("PRAGMA user_version = 19")
        version19.close()

        val store = openTestStore(directory)
        assertEquals(io.hiki.core.canvas.PageLayout.Document, store.stateView.page(pageId)!!.layout, "existing pages are documents")
        assertEquals(null, store.stateView.block(blockId)!!.canvas, "existing blocks are unplaced")
        val canvasId = PageId.generate()
        val card = BlockId.generate()
        val placement = io.hiki.core.canvas.CanvasPlacement.Item(io.hiki.core.canvas.ItemKind.Frame, io.hiki.core.canvas.CanvasAt(null, 1.0, 2.0), null, io.hiki.core.ordering.FractionalIndex("a0"))
        store.commit(
            listOf(
                Change.PageCreate(canvasId, null, io.hiki.core.ordering.FractionalIndex("a1"), "Board", layout = io.hiki.core.canvas.PageLayout.Canvas),
                Change.BlockCreate(card, canvasId, io.hiki.core.ordering.FractionalIndex("a0"), "Frame"),
                Change.CanvasSet(card, io.hiki.core.canvas.CanvasField.Placement, io.hiki.core.canvas.CanvasJson.placementValue(placement)),
            ),
        )
        store.close()
        val reopened = openTestStore(directory)
        assertEquals(io.hiki.core.canvas.PageLayout.Canvas, reopened.stateView.page(canvasId)!!.layout)
        assertEquals(placement, io.hiki.core.canvas.CanvasJson.parse(reopened.stateView.block(card)!!.canvas))
        reopened.close()
        val connection = openConnection()
        assertEquals(listOf(listOf<String?>("Staged", null)), connection.rows("SELECT text, canvas FROM snapshot_blocks"), "staged rows kept")
        connection.close()
    }

    @Test
    fun migratedSharedTablesMatchTheSharedSchema() = runTest {
        writeVersion1Fixture()
        openTestStore(directory).close()
        val migrated = openConnection()
        val fresh = openConnection(File(directory, "shared.db"))
        for (sql in SharedSchema.createAll) fresh.executeSQL(sql)
        assertEquals(fresh.sharedTableShapes(), migrated.sharedTableShapes())

        // A brand-new client database ends up with the same tables as a migrated one.
        openTestStore(directory, "new.db").close()
        val newClient = openConnection(File(directory, "new.db"))
        val tableList = "SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name"
        assertEquals(migrated.rows(tableList), newClient.rows(tableList))
        for (table in migrated.rows(tableList).map { it.single()!! }) {
            assertEquals(migrated.rows("PRAGMA table_info($table)"), newClient.rows("PRAGMA table_info($table)"), table)
        }
        migrated.close()
        fresh.close()
        newClient.close()
    }

    @Test
    fun aNewerSchemaIsRefused() = runTest {
        openTestStore(directory).close()
        val connection = openConnection()
        connection.executeSQL("PRAGMA user_version = ${SqliteHikiStore.schemaVersion + 1}")
        connection.close()
        val refusal = assertFailsWith<NewerSchemaException> { openTestStore(directory) }
        assertEquals(SqliteHikiStore.schemaVersion + 1, refusal.databaseVersion)
    }

    @Test
    fun aDamagedDatabaseIsRefusedAtStartup() = runTest {
        // At the fixed `now`, not the real clock: the check's record would otherwise be today's, and `now + 8.days`
        // not yet a week after it once the real date passed 2026-12-12.
        val store = openAt(now)
        val pageId = PageId.generate()
        val positions = FractionalIndex.nBetween(null, null, 400)
        store.commit(listOf(Change.PageCreate(pageId, null, FractionalIndex("a0"), "Page")))
        for (chunk in positions.chunked(100)) {
            store.commit(chunk.map { Change.BlockCreate(BlockId.generate(), pageId, it, "text ".repeat(20)) })
        }
        store.close()
        // Overwrite the middle of the file (b-tree pages, not the header) with garbage.
        RandomAccessFile(databaseFile, "rw").use { file ->
            val garbage = ByteArray(8192) { index -> (index * 31 + 7).toByte() }
            file.seek(file.length() / 2)
            file.write(garbage)
        }
        // quick_check runs weekly (docs/web-load-perf.md P5): a week later it finds the damage.
        assertFailsWith<StoreIntegrityException> { openAt(now + 8.days) }
    }

    private val now = Instant.parse("2026-12-11T10:00:00Z")

    private suspend fun openAt(instant: Instant): SqliteHikiStore =
        SqliteHikiStore.open(BundledSQLiteDriver(), databaseFile.absolutePath, clock = FixedClock(instant))

    private class FixedClock(private val instant: Instant) : Clock {
        override fun now(): Instant = instant
    }

    private suspend fun checkedAt(): String? {
        val connection = openConnection()
        try {
            return connection.rows("SELECT value FROM device WHERE key = '${ClientSql.INTEGRITY_CHECKED_AT_KEY}'").singleOrNull()?.single()
        } finally {
            connection.close()
        }
    }

    @Test
    fun quickCheckRunsWeeklyAndWhenTheClockWentBack() = runTest {
        openAt(now).close()
        assertEquals(now.toEpochMilliseconds().toString(), checkedAt(), "a new database is checked")
        openAt(now + 6.days).close()
        assertEquals(now.toEpochMilliseconds().toString(), checkedAt(), "within a week: no check")
        openAt(now + 8.days).close()
        assertEquals((now + 8.days).toEpochMilliseconds().toString(), checkedAt(), "a week later: checked")
        openAt(now).close()
        assertEquals(now.toEpochMilliseconds().toString(), checkedAt(), "clock went back: checked")
        val connection = openConnection()
        connection.executeSQL("DELETE FROM device WHERE key = '${ClientSql.INTEGRITY_CHECKED_AT_KEY}'")
        connection.close()
        openAt(now + 1.days).close()
        assertEquals((now + 1.days).toEpochMilliseconds().toString(), checkedAt(), "no record: checked")
    }
}
