package io.hiki.server

import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.model.descriptionPageIdOf
import io.hiki.core.model.PagePreviewOverride
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.CONFLICT_COPY_PREFIX
import io.hiki.core.operations.Change
import io.hiki.core.operations.CoreProtocol
import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.Operation
import io.hiki.core.operations.RejectionReason
import io.hiki.core.sql.SharedSchema
import io.hiki.core.sql.SqlValue
import io.hiki.core.sync.PushRequest
import io.hiki.core.sync.PushResult
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** M6 properties and types on the server (docs/properties.md §3–§5): validation, conflicts, snapshot, migration. */
class PropertySyncTest {
    private val pageId = PageId.generate()
    private val bookType = TypeId.generate()
    private val authorProperty = PropertyId.generate()
    private val authorPath = ValuePath.of(PathSegment.Property(authorProperty))

    private fun schema(device: TestDevice): Operation = device.operation(
        createPage(pageId, "Earthsea"),
        Change.TypeCreate(bookType, "Book"),
        Change.PropertyCreate(authorProperty, bookType, "author", ValueType.Text, position = position("a0")),
        Change.PageAddType(pageId, bookType),
        Change.ValueSet(pageId, authorPath, PropertyValue.Text("Le Guin")),
    )

    @Test
    fun propertyOperationsArePushedPulledAndInTheSnapshot() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        val device = TestDevice()
        val operation = schema(device)
        assertEquals(listOf(PushResult.Accepted), client.push(operation).results)
        assertEquals(listOf(operation), serverLog(after = 0).operations.map { it.operation })

        val lines = client.fullFeedLines()
        assertEquals(listOf("Book"), lines.mapNotNull { it.type?.name })
        assertEquals(listOf(authorProperty), lines.mapNotNull { it.property?.id })
        assertEquals(listOf(pageId), lines.mapNotNull { it.membership?.pageId })
        val value = lines.mapNotNull { it.value }.single()
        assertEquals(PropertyValue.Text("Le Guin"), value.value)
        assertEquals(1, value.version, "row-local (A18): the value's first confirmed write")
        assertEquals(
            listOf(1, 0, 1, 1, 1, 1),
            listOf(
                lines.count { it.page != null }, lines.count { it.block != null }, lines.count { it.type != null },
                lines.count { it.property != null }, lines.count { it.membership != null }, lines.count { it.value != null },
            ),
        )
        assertEquals(5L, lines.last().end!!.rowCount)

        // Preview choices (ui-properties.md B1, B2) are synced and in the snapshot too.
        val previews = device.operation(Change.PropertySetPreview(authorProperty, true), Change.PageSetPreview(pageId, authorPath, show = false))
        assertEquals(listOf(PushResult.Accepted), client.push(previews).results)
        val withPreviews = client.fullFeedLines()
        assertEquals(listOf(true), withPreviews.mapNotNull { it.property?.preview })
        assertEquals(listOf(PagePreviewOverride(pageId, authorPath, show = false)), withPreviews.mapNotNull { it.preview })
        assertEquals(1, withPreviews.count { it.preview != null })
    }

    @Test
    fun invalidPropertyOperationsAreRejectedAndNothingIsApplied() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        val device = TestDevice()
        client.push(schema(device))
        val deadline = TypeId.generate()
        val cases = listOf(
            Change.PropertyCreate(PropertyId.generate(), bookType, "self", ValueType.TypeRef(bookType), position = position("a1"))
                to RejectionReason.Cycle,
            Change.PageAddType(pageId, TypeId.generate()) to RejectionReason.NotFound,
            Change.ValueSet(pageId, ValuePath.of(PathSegment.Property(PropertyId.generate())), PropertyValue.Text("x")) to RejectionReason.NotFound,
            Change.ValueSet(pageId, ValuePath.of(PathSegment.Name("n")), PropertyValue.Number("1,5")) to RejectionReason.Malformed,
            Change.ValueSet(pageId, ValuePath.of(PathSegment.Name("t")), PropertyValue.Text("x".repeat(100_001))) to RejectionReason.Malformed,
            Change.ValueSet(pageId, ValuePath(List(40) { PathSegment.Name("deep") }), PropertyValue.Text("x")) to RejectionReason.Malformed,
            Change.TypeCreate(deadline, "x".repeat(201)) to RejectionReason.Malformed,
            // M8.3: the footprint check comes first (A19); a page id that can't exist reads like any missing page.
            Change.ValueSet(PageId("not-a-uuid"), ValuePath.of(PathSegment.Name("t")), PropertyValue.Text("x")) to RejectionReason.NotFound,
            Change.ValueRevertBulk("") to RejectionReason.Malformed,
        )
        for ((change, reason) in cases) {
            val result = assertIs<PushResult.Rejected>(client.push(device.operation(change)).results.single(), "$change")
            assertEquals(reason, result.reason, "$change")
        }
        assertEquals(1, serverLog(after = 0).latestSequence, "nothing was logged")

        // Strict decoding: an unknown field or an invalid path segment is a bad request, an unknown kind a rejection.
        val withUnknownField = """{"operations":[${operationJson(device, """{"kind":"type.create","typeId":"$deadline","name":"D","color":"red"}""")}]}"""
        assertEquals(HttpStatusCode.BadRequest, client.pushRaw(withUnknownField).status)
        device.nextDeviceSequence--
        val withBadPath = """{"operations":[${operationJson(device, """{"kind":"value.delete","pageId":"$pageId","path":["q:oops"]}""")}]}"""
        assertEquals(HttpStatusCode.BadRequest, client.pushRaw(withBadPath).status)
        device.nextDeviceSequence--
        val unknownKind = """{"operations":[${operationJson(device, """{"kind":"property.frobnicate","propertyId":"$authorProperty"}""")}]}"""
        val response = client.pushRaw(unknownKind)
        assertEquals(HttpStatusCode.OK, response.status)
        assertTrue(response.bodyAsText().contains("unsupportedKind"))
    }

    @Test
    fun anUninformedTextValueEditLeavesAConflictCopy() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        val laptop = TestDevice()
        val phone = TestDevice()
        client.push(schema(laptop))
        // Both edit on top of version 1; the phone's edit arrives second and overwrites without seeing the laptop's.
        client.push(laptop.operation(Change.ValueSet(pageId, authorPath, PropertyValue.Text("Ursula K. Le Guin"), baseVersion = 1)))
        client.push(phone.operation(Change.ValueSet(pageId, authorPath, PropertyValue.Text("U. Le Guin"), baseVersion = 1)))
        val pulled = serverLog(after = 0).operations
        assertEquals(4, pulled.size)
        val copy = pulled.last().operation.changes.single()
        val copySet = assertIs<Change.ValueSet>(copy)
        assertEquals(ValuePath.of(PathSegment.Name(CONFLICT_COPY_PREFIX + "author")), copySet.path)
        assertEquals(PropertyValue.Text("Ursula K. Le Guin"), copySet.value)

        // A number is last writer wins, no copy.
        val count = ValuePath.of(PathSegment.Name("count"))
        client.push(laptop.operation(Change.ValueSet(pageId, count, PropertyValue.Number("1"))))
        client.push(phone.operation(Change.ValueSet(pageId, count, PropertyValue.Number("2"), baseVersion = 1)))
        assertEquals(6, serverLog(after = 0).latestSequence)
    }

    @Test
    fun propertyPushesNeedTheTokenAndOurOrigin() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val body = HikiJson.client.encodeToString(PushRequest.serializer(), PushRequest(listOf(schema(TestDevice()))))
        assertEquals(HttpStatusCode.Unauthorized, testClient(null).pushRaw(body).status)
        val foreign = testClient(server) { headers.append(HttpHeaders.Origin, "https://evil.example") }
        assertEquals(HttpStatusCode.Forbidden, foreign.pushRaw(body).status)
        val tooNew = testClient(server).pushRaw(body) { headers[CoreProtocol.OPS_VERSION_HEADER] = (CoreProtocol.OPS_VERSION + 1).toString() }
        assertEquals(HttpStatusCode.Conflict, tooNew.status)
        assertEquals(0, serverLog(after = 0).latestSequence)
    }

    @Test
    fun logsNameKindsButNeverPropertyValues() {
        val dataDirectory = freshDataDirectory()
        SystemFileSystem.createDirectories(Path(dataDirectory))
        val logged = ArrayList<String>()
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val service = SyncService.open(openSqlDriver(dataDirectory, SERVER_DATABASE_FILE), scope, log = { logged += it })
            try {
                val device = TestDevice()
                service.push(listOf(schema(device)))
                service.push(listOf(device.operation(Change.ValueSet(pageId, ValuePath.of(PathSegment.Name("secret")), PropertyValue.Number("not a number")))))
            } finally {
                service.close()
                scope.cancel()
            }
        }
        assertTrue(logged.any { "value.set" in it }, "$logged")
        assertFalse(logged.any { "not a number" in it || "secret" in it || "Le Guin" in it }, "$logged")
    }

    @Test
    fun aVersion1ServerDatabaseMigratesWithItsData() {
        val dataDirectory = freshDataDirectory()
        SystemFileSystem.createDirectories(Path(dataDirectory))
        // A database as M3 left it: schema 1, one page and one logged operation.
        val version1 = openSqlDriver(dataDirectory, SERVER_DATABASE_FILE)
        val executor = DriverSqlExecutor(version1)
        val laterTables = SharedSchema.propertyTablesM6 + SharedSchema.previewTablesM6b + SharedSchema.typeEditorM6c + SharedSchema.subpropertiesM6d +
            SharedSchema.nestedIntoM6f + SharedSchema.savedViewsM7 + SharedSchema.computedPropertiesM7
        for (statement in ServerSchema.createAll.filterNot { it in ServerSchema.rowFeedM8 + laterTables }) executor.executeBlocking(statement)
        executor.executeBlocking(ServerSchema.UPSERT_META, listOf(SqlValue.Text(ServerSchema.SCHEMA_VERSION_KEY), SqlValue.Text("1")))
        executor.executeBlocking(ServerSchema.UPSERT_META, listOf(SqlValue.Text(ServerSchema.OPS_VERSION_KEY), SqlValue.Text("1")))
        executor.executeBlocking(
            "INSERT INTO pages(id, parent_id, position, title, deleted, deleted_at) VALUES (?, NULL, 'a0', 'Old page', 0, NULL)",
            listOf(SqlValue.Text(pageId.value)),
        )
        version1.close()

        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val service = SyncService.open(openSqlDriver(dataDirectory, SERVER_DATABASE_FILE), scope)
            try {
                val device = TestDevice()
                val results = service.push(
                    listOf(
                        device.operation(
                            Change.TypeCreate(bookType, "Book"),
                            Change.PageAddType(pageId, bookType),
                            Change.ValueSet(pageId, ValuePath.of(PathSegment.Name("note")), PropertyValue.Text("kept")),
                        ),
                    ),
                )
                assertIs<PushResult.Accepted>(results.single())
            } finally {
                service.close()
                scope.cancel()
            }
        }
        val migratedDriver = openSqlDriver(dataDirectory, SERVER_DATABASE_FILE)
        val migrated = DriverSqlExecutor(migratedDriver)
        val version = migrated.queryBlocking(ServerSchema.SELECT_META, listOf(SqlValue.Text(ServerSchema.SCHEMA_VERSION_KEY))) { it.text(0) }
        assertEquals(listOf(ServerSchema.VERSION.toString()), version)
        assertEquals(listOf("Old page"), migrated.queryBlocking("SELECT title FROM pages") { it.text(0) })
        assertEquals(listOf(1L), migrated.queryBlocking("SELECT COUNT(*) FROM property_values") { it.long(0) })
        migratedDriver.close()
    }

    @Test
    fun aVersion2ServerDatabaseMigratesToPreviews() {
        val dataDirectory = freshDataDirectory()
        SystemFileSystem.createDirectories(Path(dataDirectory))
        // A database as the M6 backend left it: schema 2 with a type and a property.
        val version2 = openSqlDriver(dataDirectory, SERVER_DATABASE_FILE)
        val executor = DriverSqlExecutor(version2)
        for (statement in ServerSchema.createAll.filterNot { it in ServerSchema.rowFeedM8 + SharedSchema.previewTablesM6b + SharedSchema.typeEditorM6c + SharedSchema.subpropertiesM6d + SharedSchema.nestedIntoM6f + SharedSchema.savedViewsM7 + SharedSchema.computedPropertiesM7 }) {
            executor.executeBlocking(statement)
        }
        executor.executeBlocking(ServerSchema.UPSERT_META, listOf(SqlValue.Text(ServerSchema.SCHEMA_VERSION_KEY), SqlValue.Text("2")))
        executor.executeBlocking(ServerSchema.UPSERT_META, listOf(SqlValue.Text(ServerSchema.OPS_VERSION_KEY), SqlValue.Text("2")))
        executor.executeBlocking(
            "INSERT INTO pages(id, parent_id, position, title, deleted, deleted_at) VALUES (?, NULL, 'a0', 'Book page', 0, NULL)",
            listOf(SqlValue.Text(pageId.value)),
        )
        executor.executeBlocking("INSERT INTO types(id, name, deleted) VALUES (?, 'Book', 0)", listOf(SqlValue.Text(bookType.value)))
        executor.executeBlocking(
            "INSERT INTO type_properties(id, type_id, name, value_type, may_be_empty, shareable, default_value, position, deleted) " +
                "VALUES (?, ?, 'author', '{\"kind\":\"text\"}', 0, 0, NULL, 'a0', 0)",
            listOf(SqlValue.Text(authorProperty.value), SqlValue.Text(bookType.value)),
        )
        version2.close()

        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val service = SyncService.open(openSqlDriver(dataDirectory, SERVER_DATABASE_FILE), scope)
            try {
                val device = TestDevice()
                val results = service.push(
                    listOf(
                        device.operation(
                            Change.PropertySetPreview(authorProperty, true),
                            Change.PageSetPreview(pageId, ValuePath.of(PathSegment.Property(authorProperty)), show = false),
                        ),
                    ),
                )
                assertIs<PushResult.Accepted>(results.single())
            } finally {
                service.close()
                scope.cancel()
            }
        }
        val migratedDriver = openSqlDriver(dataDirectory, SERVER_DATABASE_FILE)
        val migrated = DriverSqlExecutor(migratedDriver)
        val version = migrated.queryBlocking(ServerSchema.SELECT_META, listOf(SqlValue.Text(ServerSchema.SCHEMA_VERSION_KEY))) { it.text(0) }
        assertEquals(listOf(ServerSchema.VERSION.toString()), version)
        assertEquals(listOf(1L), migrated.queryBlocking("SELECT preview FROM type_properties") { it.long(0) })
        assertEquals(listOf(0L), migrated.queryBlocking("SELECT show FROM page_previews") { it.long(0) })
        migratedDriver.close()
    }

    @Test
    fun aVersion3ServerDatabaseMigratesToTypeDescriptions() {
        val dataDirectory = freshDataDirectory()
        SystemFileSystem.createDirectories(Path(dataDirectory))
        // A database as the page-properties backend left it: schema 3 with a page and a type.
        val version3 = openSqlDriver(dataDirectory, SERVER_DATABASE_FILE)
        val executor = DriverSqlExecutor(version3)
        for (statement in ServerSchema.createAll.filterNot { it in ServerSchema.rowFeedM8 + SharedSchema.typeEditorM6c + SharedSchema.subpropertiesM6d + SharedSchema.nestedIntoM6f + SharedSchema.savedViewsM7 + SharedSchema.computedPropertiesM7 }) executor.executeBlocking(statement)
        executor.executeBlocking(ServerSchema.UPSERT_META, listOf(SqlValue.Text(ServerSchema.SCHEMA_VERSION_KEY), SqlValue.Text("3")))
        executor.executeBlocking(ServerSchema.UPSERT_META, listOf(SqlValue.Text(ServerSchema.OPS_VERSION_KEY), SqlValue.Text("4")))
        executor.executeBlocking(
            "INSERT INTO pages(id, parent_id, position, title, deleted, deleted_at) VALUES (?, NULL, 'a0', 'Old page', 0, NULL)",
            listOf(SqlValue.Text(pageId.value)),
        )
        executor.executeBlocking("INSERT INTO types(id, name, deleted) VALUES (?, 'Book', 0)", listOf(SqlValue.Text(bookType.value)))
        version3.close()

        val descriptionPage = descriptionPageIdOf(bookType)
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val service = SyncService.open(openSqlDriver(dataDirectory, SERVER_DATABASE_FILE), scope)
            try {
                val device = TestDevice()
                val results = service.push(
                    listOf(
                        device.operation(
                            Change.TypeCreateDescription(bookType, descriptionPage),
                            Change.BlockCreate(BlockId.generate(), descriptionPage, position("a0"), "About books"),
                        ),
                    ),
                )
                assertIs<PushResult.Accepted>(results.single())
            } finally {
                service.close()
                scope.cancel()
            }
        }
        val migratedDriver = openSqlDriver(dataDirectory, SERVER_DATABASE_FILE)
        val migrated = DriverSqlExecutor(migratedDriver)
        val version = migrated.queryBlocking(ServerSchema.SELECT_META, listOf(SqlValue.Text(ServerSchema.SCHEMA_VERSION_KEY))) { it.text(0) }
        assertEquals(listOf(ServerSchema.VERSION.toString()), version)
        assertEquals(
            listOf(pageId.value to null, descriptionPage.value to bookType.value).sortedBy { it.first },
            migrated.queryBlocking("SELECT id, description_of FROM pages ORDER BY id") { it.text(0) to it.textOrNull(1) },
        )
        migratedDriver.close()
    }

    @Test
    fun typeDescriptionsAndCopiedBlocksArePushedPulledAndInTheSnapshot() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        val laptop = TestDevice()
        val phone = TestDevice()
        client.push(schema(laptop))
        val descriptionPage = descriptionPageIdOf(bookType)
        // Both devices write the first description block offline: both create the page, neither is rejected.
        val first = laptop.operation(
            Change.TypeCreateDescription(bookType, descriptionPage),
            Change.BlockCreate(BlockId.generate(), descriptionPage, position("a0"), "laptop"),
        )
        val second = phone.operation(
            Change.TypeCreateDescription(bookType, descriptionPage),
            Change.BlockCreate(BlockId.generate(), descriptionPage, position("a1"), "phone"),
        )
        assertEquals(listOf(PushResult.Accepted), client.push(first).results)
        assertEquals(listOf(PushResult.Accepted), client.push(second).results)
        val copyType = TypeId.generate()
        val copyPage = descriptionPageIdOf(copyType)
        val duplicate = laptop.operation(
            Change.TypeCreate(copyType, "Book copy"),
            Change.TypeCreateDescription(copyType, copyPage),
            Change.PageCopyBlocks(descriptionPage, copyPage),
        )
        assertEquals(listOf(PushResult.Accepted), client.push(duplicate).results)
        val wrongPage = laptop.operation(Change.TypeCreateDescription(bookType, pageId))
        assertEquals(RejectionReason.Malformed, assertIs<PushResult.Rejected>(client.push(wrongPage).results.single()).reason)

        val lines = client.fullFeedLines()
        val pages = lines.mapNotNull { it.page }
        assertEquals(mapOf(pageId to null, descriptionPage to bookType, copyPage to copyType), pages.associate { it.id to it.descriptionOf })
        val blocks = lines.mapNotNull { it.block }
        assertEquals(listOf("laptop", "phone"), blocks.filter { it.pageId == copyPage }.sortedBy { it.position }.map { it.text })
        assertEquals(4, blocks.size)
    }

    @Test
    fun aVersion4ServerDatabaseMigratesToSubproperties() {
        val dataDirectory = freshDataDirectory()
        SystemFileSystem.createDirectories(Path(dataDirectory))
        // A database as the type editor's backend left it: schema 4 with a type and a Group property.
        val version4 = openSqlDriver(dataDirectory, SERVER_DATABASE_FILE)
        val executor = DriverSqlExecutor(version4)
        for (statement in ServerSchema.createAll.filterNot { it in ServerSchema.rowFeedM8 + SharedSchema.subpropertiesM6d + SharedSchema.nestedIntoM6f + SharedSchema.savedViewsM7 + SharedSchema.computedPropertiesM7 }) executor.executeBlocking(statement)
        executor.executeBlocking(ServerSchema.UPSERT_META, listOf(SqlValue.Text(ServerSchema.SCHEMA_VERSION_KEY), SqlValue.Text("4")))
        executor.executeBlocking(ServerSchema.UPSERT_META, listOf(SqlValue.Text(ServerSchema.OPS_VERSION_KEY), SqlValue.Text("5")))
        val groupProperty = PropertyId.generate()
        executor.executeBlocking("INSERT INTO types(id, name, deleted) VALUES (?, 'Book', 0)", listOf(SqlValue.Text(bookType.value)))
        executor.executeBlocking(
            "INSERT INTO type_properties(id, type_id, name, value_type, may_be_empty, shareable, default_value, position, deleted, preview) " +
                "VALUES (?, ?, 'ka', '{\"kind\":\"group\"}', 0, 0, NULL, 'a0', 0, 0)",
            listOf(SqlValue.Text(groupProperty.value), SqlValue.Text(bookType.value)),
        )
        version4.close()

        val child = PropertyId.generate()
        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val service = SyncService.open(openSqlDriver(dataDirectory, SERVER_DATABASE_FILE), scope)
            try {
                val device = TestDevice()
                val results = service.push(
                    listOf(
                        device.operation(
                            Change.PropertyCreateChild(child, groupProperty, "num", ValueType.Text, position = position("a0")),
                            Change.PropertySetPreviewName(child, "KA number"),
                        ),
                    ),
                )
                assertIs<PushResult.Accepted>(results.single())
            } finally {
                service.close()
                scope.cancel()
            }
        }
        val migratedDriver = openSqlDriver(dataDirectory, SERVER_DATABASE_FILE)
        val migrated = DriverSqlExecutor(migratedDriver)
        val version = migrated.queryBlocking(ServerSchema.SELECT_META, listOf(SqlValue.Text(ServerSchema.SCHEMA_VERSION_KEY))) { it.text(0) }
        assertEquals(listOf(ServerSchema.VERSION.toString()), version)
        assertEquals(
            listOf(Triple(groupProperty.value, null, null), Triple(child.value, groupProperty.value, "KA number")).sortedBy { it.first },
            migrated.queryBlocking("SELECT id, parent_id, preview_name FROM type_properties ORDER BY id") {
                Triple(it.text(0), it.textOrNull(1), it.textOrNull(2))
            },
        )
        migratedDriver.close()
    }

    @Test
    fun aVersion5ServerDatabaseMigratesEmptyGroupsToGroups() {
        val dataDirectory = freshDataDirectory()
        SystemFileSystem.createDirectories(Path(dataDirectory))
        // A database as the subproperties' backend left it: schema 5 with an explicit empty at a Group property's slot.
        val version5 = openSqlDriver(dataDirectory, SERVER_DATABASE_FILE)
        val executor = DriverSqlExecutor(version5)
        for (statement in ServerSchema.createAll.filterNot { it in ServerSchema.rowFeedM8 + SharedSchema.nestedIntoM6f + SharedSchema.savedViewsM7 + SharedSchema.computedPropertiesM7 }) executor.executeBlocking(statement)
        executor.executeBlocking(ServerSchema.UPSERT_META, listOf(SqlValue.Text(ServerSchema.SCHEMA_VERSION_KEY), SqlValue.Text("5")))
        executor.executeBlocking(ServerSchema.UPSERT_META, listOf(SqlValue.Text(ServerSchema.OPS_VERSION_KEY), SqlValue.Text("6")))
        val groupProperty = PropertyId.generate()
        val textProperty = PropertyId.generate()
        val pageId = PageId.generate()
        executor.executeBlocking("INSERT INTO types(id, name, deleted) VALUES (?, 'Book', 0)", listOf(SqlValue.Text(bookType.value)))
        for ((propertyId, valueType) in listOf(groupProperty to "group", textProperty to "text")) {
            executor.executeBlocking(
                "INSERT INTO type_properties(id, type_id, name, value_type, may_be_empty, shareable, default_value, position, deleted, preview) " +
                    "VALUES (?, ?, 'p', '{\"kind\":\"$valueType\"}', 1, 0, NULL, 'a0', 0, 0)",
                listOf(SqlValue.Text(propertyId.value), SqlValue.Text(bookType.value)),
            )
            executor.executeBlocking(
                "INSERT INTO property_values(id, page_id, path, property_id, value, deleted) VALUES (?, ?, ?, ?, '{\"kind\":\"empty\"}', 0)",
                listOf(
                    SqlValue.Text("${pageId.value}:p:${propertyId.value}"),
                    SqlValue.Text(pageId.value),
                    SqlValue.Text("p:${propertyId.value}"),
                    SqlValue.Text(propertyId.value),
                ),
            )
        }
        version5.close()

        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            SyncService.open(openSqlDriver(dataDirectory, SERVER_DATABASE_FILE), scope).close()
            scope.cancel()
        }
        val migratedDriver = openSqlDriver(dataDirectory, SERVER_DATABASE_FILE)
        val migrated = DriverSqlExecutor(migratedDriver)
        val version = migrated.queryBlocking(ServerSchema.SELECT_META, listOf(SqlValue.Text(ServerSchema.SCHEMA_VERSION_KEY))) { it.text(0) }
        assertEquals(listOf(ServerSchema.VERSION.toString()), version)
        assertEquals(
            mapOf(groupProperty.value to "{\"kind\":\"group\"}", textProperty.value to "{\"kind\":\"empty\"}"),
            migrated.queryBlocking("SELECT property_id, value FROM property_values") { it.text(0) to it.text(1) }.toMap(),
        )
        // Schema 7: no conversion recorded yet (late writes, §1.9).
        assertEquals(listOf(true, true), migrated.queryBlocking("SELECT nested_into FROM type_properties") { it.isNull(0) })
        // Schema 9: no formulas yet (computed properties, docs/databases.md D5).
        assertEquals(listOf(true, true), migrated.queryBlocking("SELECT formula FROM type_properties") { it.isNull(0) })
        migratedDriver.close()
    }

    @Test
    fun aVersion7ServerDatabaseMigratesToComputedProperties() {
        val dataDirectory = freshDataDirectory()
        SystemFileSystem.createDirectories(Path(dataDirectory))
        // A database as real-app left it before the M7 batches: schema 7 with a property.
        val version7 = openSqlDriver(dataDirectory, SERVER_DATABASE_FILE)
        val executor = DriverSqlExecutor(version7)
        for (statement in ServerSchema.createAll.filterNot { it in ServerSchema.rowFeedM8 + SharedSchema.savedViewsM7 + SharedSchema.computedPropertiesM7 }) executor.executeBlocking(statement)
        executor.executeBlocking(ServerSchema.UPSERT_META, listOf(SqlValue.Text(ServerSchema.SCHEMA_VERSION_KEY), SqlValue.Text("7")))
        executor.executeBlocking(ServerSchema.UPSERT_META, listOf(SqlValue.Text(ServerSchema.OPS_VERSION_KEY), SqlValue.Text("9")))
        val property = PropertyId.generate()
        executor.executeBlocking("INSERT INTO types(id, name, deleted) VALUES (?, 'Book', 0)", listOf(SqlValue.Text(bookType.value)))
        executor.executeBlocking(
            "INSERT INTO type_properties(id, type_id, name, value_type, may_be_empty, shareable, default_value, position, deleted, preview, nested_into) " +
                "VALUES (?, ?, 'pages', '{\"kind\":\"number\"}', 0, 0, NULL, 'a0', 0, 1, NULL)",
            listOf(SqlValue.Text(property.value), SqlValue.Text(bookType.value)),
        )
        version7.close()

        runBlocking {
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            SyncService.open(openSqlDriver(dataDirectory, SERVER_DATABASE_FILE), scope).close()
            scope.cancel()
        }
        val migratedDriver = openSqlDriver(dataDirectory, SERVER_DATABASE_FILE)
        val migrated = DriverSqlExecutor(migratedDriver)
        val version = migrated.queryBlocking(ServerSchema.SELECT_META, listOf(SqlValue.Text(ServerSchema.SCHEMA_VERSION_KEY))) { it.text(0) }
        assertEquals(listOf(ServerSchema.VERSION.toString()), version)
        assertEquals(
            listOf(Triple("pages", true, true)),
            migrated.queryBlocking("SELECT name, preview, formula FROM type_properties") { Triple(it.text(0), it.long(1) == 1L, it.isNull(2)) },
        )
        migratedDriver.close()
    }

    @Test
    fun subpropertiesAndPreviewNamesArePushedPulledAndInTheSnapshot() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        val device = TestDevice()
        client.push(schema(device))
        val ka = PropertyId.generate()
        val num = PropertyId.generate()
        val kaPath = ValuePath.of(PathSegment.Property(ka))
        val numPath = kaPath.child(PathSegment.Property(num))
        val operation = device.operation(
            Change.PropertyCreate(ka, bookType, "ka", ValueType.Group, position = position("a1")),
            Change.PropertyCreateChild(num, ka, "num", ValueType.Text, position = position("a0")),
            Change.PropertySetPreviewName(num, "KA number"),
            Change.ValueSet(pageId, kaPath, PropertyValue.Group),
            Change.ValueSet(pageId, numPath, PropertyValue.Text("17")),
            Change.PageSetPreview(pageId, numPath, show = true),
        )
        assertEquals(listOf(PushResult.Accepted), client.push(operation).results)
        assertEquals(operation, serverLog(after = 1).operations.single().operation)

        // A subproperty of a property that is not a group is malformed.
        val underText = device.operation(Change.PropertyCreateChild(PropertyId.generate(), authorProperty, "x", ValueType.Text, position = position("a0")))
        assertEquals(RejectionReason.Malformed, assertIs<PushResult.Rejected>(client.push(underText).results.single()).reason)

        val lines = client.fullFeedLines()
        val properties = lines.mapNotNull { it.property }.associateBy { it.id }
        assertEquals(ka, properties.getValue(num).parentId)
        assertEquals("KA number", properties.getValue(num).previewName)
        assertEquals(null, properties.getValue(authorProperty).parentId)
        assertEquals(PropertyValue.Text("17"), lines.mapNotNull { it.value }.single { it.path == numPath }.value)
        assertEquals(listOf(PagePreviewOverride(pageId, numPath, show = true)), lines.mapNotNull { it.preview })
    }

    @Test
    fun computedPropertiesAndFormulasArePushedPulledAndInTheSnapshot() = testApplication {
        // docs/databases.md D5: the server checks the formula's form only, never its meaning.
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        val device = TestDevice()
        client.push(schema(device))
        val total = PropertyId.generate()
        val operation = device.operation(
            Change.PropertyCreate(total, bookType, "total", ValueType.Computed, position = position("a2")),
            Change.PropertySetFormula(total, io.hiki.core.databases.StoredCode("pages(Nothing).count()")),
            Change.PropertyReleaseValues(authorProperty, keepValues = true),
        )
        assertEquals(listOf(PushResult.Accepted), client.push(operation).results)
        assertEquals(operation, serverLog(after = 1).operations.single().operation)
        val shareable = device.operation(Change.PropertyCreate(PropertyId.generate(), bookType, "x", ValueType.Computed, shareable = true, position = position("a3")))
        assertEquals(RejectionReason.Malformed, assertIs<PushResult.Rejected>(client.push(shareable).results.single()).reason)
        val property = client.fullFeedLines().mapNotNull { it.property }.single { it.id == total }
        assertEquals(ValueType.Computed, property.valueType)
        assertEquals("pages(Nothing).count()", property.formula?.text)
    }

    private fun operationJson(device: TestDevice, changeJson: String): String {
        val placeholder = device.operation(Change.PageDelete(pageId))
        val envelope = HikiJson.client.encodeToString(Operation.serializer(), placeholder)
        return envelope.replace("""{"kind":"page.delete","pageId":"$pageId"}""", changeJson)
    }

}
