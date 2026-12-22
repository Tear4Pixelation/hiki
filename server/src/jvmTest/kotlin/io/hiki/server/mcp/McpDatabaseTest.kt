package io.hiki.server.mcp

import io.hiki.core.databases.ColumnConfig
import io.hiki.core.databases.DatabaseConfig
import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.StoredCode
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.ViewKind
import io.hiki.core.databases.ViewSlot
import io.hiki.core.databases.ViewSlotId
import io.hiki.core.databases.fieldKey
import io.hiki.core.databases.renderDatabaseBlock
import io.hiki.core.lang.BuiltinFunction
import io.hiki.core.lang.BuiltinMethod
import io.hiki.core.lang.HIKI_SYNTAX
import io.hiki.core.lang.Keyword
import io.hiki.core.model.BlockId
import io.hiki.core.model.ChoiceId
import io.hiki.core.model.PageId
import io.hiki.core.model.PathSegment
import io.hiki.core.model.PropertyId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.SelectChoice
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.sync.SyncApi
import io.hiki.server.TestDevice
import io.hiki.server.access.HostedCanaryFixture
import io.hiki.server.access.json
import io.hiki.server.access.push
import io.hiki.server.accounts.Browser
import io.hiki.server.createBlock
import io.hiki.server.createPage
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Database views through MCP, filter first: read_page shows tiny views inline and big ones as their count,
 * get_database gives the setup (views, properties, choices, counts; no rows), query_database needs a filter or search
 * and caps the matches, read_database_rows reads without a filter (capped higher, paged), a bad filter answers the parser's error
 * with its position, update_database_view changes a view through the writer and returns the previous settings, and
 * get_formula_docs documents every function, method and keyword of the language. The canaries: rows and values the
 * agent may not see never appear, not even in counts, computed values or as the effect of a filter.
 */
class McpDatabaseTest {
    private val taskType = TypeId.generate()
    private val status = PropertyId.generate()
    private val note = PropertyId.generate()
    private val total = PropertyId.generate()
    private val todo = ChoiceId.generate()
    private val done = ChoiceId.generate()
    private val device = TestDevice()

    private suspend fun Browser.pushOk(workspace: String, vararg changes: Change) {
        val response = push(workspace, device, *changes)
        assertEquals(HttpStatusCode.OK, response.status, lastBody)
        assertFalse("rejected" in lastBody.lowercase(), lastBody)
    }

    /** The Task type: a select, a text and a computed count of every Task (computed over what the reader may see). */
    private suspend fun Browser.defineTask(workspace: String) {
        pushOk(
            workspace,
            Change.TypeCreate(taskType, "Task"),
            Change.PropertyCreate(status, taskType, "status", ValueType.Select(listOf(SelectChoice(todo, "Todo"), SelectChoice(done, "Done"))), mayBeEmpty = true, position = FractionalIndex("a0")),
            Change.PropertyCreate(note, taskType, "note", ValueType.Text, mayBeEmpty = true, position = FractionalIndex("a1")),
            Change.PropertyCreate(total, taskType, "total", ValueType.Computed, position = FractionalIndex("a2")),
        )
        pushOk(workspace, Change.PropertySetFormula(total, StoredCode("pages(Task).count()")))
    }

    private suspend fun Browser.task(workspace: String, parent: PageId, title: String, noteText: String, choice: ChoiceId, key: String = "a0"): PageId {
        val pageId = PageId.generate()
        pushOk(
            workspace,
            createPage(pageId, title, parentId = parent, key = key),
            Change.PageAddType(pageId, taskType),
            Change.ValueSet(pageId, ValuePath.of(PathSegment.Property(status)), PropertyValue.Select(choice)),
            Change.ValueSet(pageId, ValuePath.of(PathSegment.Property(note)), PropertyValue.Text(noteText)),
        )
        return pageId
    }

    private fun column(propertyId: PropertyId, key: String) = FieldRef.Property(taskType, listOf(propertyId)).fieldKey to ColumnConfig(FractionalIndex(key), 120)

    /** A host page under [parent] with a database: "All tasks" (table, by title) and "By status" (board). */
    private suspend fun Browser.databaseHost(workspace: String, parent: PageId): Pair<PageId, BlockId> {
        val host = PageId.generate()
        val blockId = BlockId.generate()
        val columns = mapOf(column(status, "a0"), column(note, "a1"), column(total, "a2"))
        val config = DatabaseConfig(
            views = mapOf(
                ViewSlotId.generate() to ViewSlot.Local(FractionalIndex("a0"), view = ViewConfig("All tasks", query = StoredCode("pages(Task).sort(it.title())"), columns = columns)),
                ViewSlotId.generate() to ViewSlot.Local(FractionalIndex("a1"), view = ViewConfig("By status", kind = ViewKind.Board, query = StoredCode("pages(Task).group(it.status)"), columns = columns)),
                // A board with swimlanes: columns by status, lanes by note.
                ViewSlotId.generate() to ViewSlot.Local(
                    FractionalIndex("a2"),
                    view = ViewConfig(
                        "Lanes", kind = ViewKind.Board, query = StoredCode("pages(Task).group(it.note)"), columns = columns,
                        board = io.hiki.core.databases.BoardOptions(columns = FieldRef.Property(taskType, listOf(status)).fieldKey),
                    ),
                ),
            ),
        )
        pushOk(workspace, createPage(host, "Task list", parentId = parent, key = "a9"), createBlock(blockId, host, renderDatabaseBlock(config)))
        return host to blockId
    }

    /** docs/iterations.md §8.2: an iteration freezes a database's rows (display and raw values); a diff names changed rows. */
    @Test
    fun anIterationFreezesTheDatabaseRows() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val admin = fixture.admin
        val workspace = fixture.workspaceA
        val pages = fixture.canaryWorkspace
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Put, "${SyncApi.WORKSPACE_PREFIX}/$workspace/members/${fixture.mariaId.value}/may-add-agents", """{"allowed":true}""").status, admin.lastBody)
        val helper = fixture.maria.createAgent("Helper")
        assertEquals(HttpStatusCode.OK, fixture.maria.shareWith(workspace, pages.open, "agent", helper.agentId, "edit"), fixture.maria.lastBody)
        val client = mcpClient(helper.secret)
        admin.defineTask(workspace)
        val alpha = admin.task(workspace, pages.open, "Alpha", "first note", todo, "a1")
        admin.task(workspace, pages.open, "Gamma", "third note", done, "a3")
        val (host, blockId) = admin.databaseHost(workspace, pages.open)

        val saved = client.ok("save_iteration", """{"page_id":"${host.value}","message":"Before the review"}""").structured.text("iteration_id")
        val service = fixture.open(workspace).service
        val row = service.readState { view, _ -> view.pageIteration(io.hiki.core.iterations.IterationId(saved)) }!!
        val snapshot = service.readState { _, executor -> io.hiki.server.iterations.IterationStore(executor).snapshot(row) }!!
        val database = snapshot.databases.single()
        assertEquals(blockId, database.blockId)
        val frozenAlpha = database.rows.single { it.pageId == alpha }
        val statusKey = FieldRef.Property(taskType, listOf(status)).fieldKey
        assertEquals("Todo", frozenAlpha.cells.getValue(statusKey).display)
        assertTrue(frozenAlpha.cells.getValue(statusKey).raw != null, "restorable")
        assertTrue(database.rows.any { it.title == "Gamma" })

        admin.pushOk(workspace, Change.ValueSet(alpha, ValuePath.of(PathSegment.Property(status)), PropertyValue.Select(done)))
        val diff = client.ok("diff_iterations", """{"page_id":"${host.value}","from_iteration_id":"$saved"}""").toolText
        assertTrue("row changed: Alpha" in diff && "Todo → Done" in diff, diff)
    }

    @Test
    fun anAgentReadsQueriesAndEditsADatabaseItMaySee() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val admin = fixture.admin
        val workspace = fixture.workspaceA
        val pages = fixture.canaryWorkspace
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Put, "${SyncApi.WORKSPACE_PREFIX}/$workspace/members/${fixture.mariaId.value}/may-add-agents", """{"allowed":true}""").status, admin.lastBody)
        val helper = fixture.maria.createAgent("Helper")
        assertEquals(HttpStatusCode.OK, fixture.maria.shareWith(workspace, pages.open, "agent", helper.agentId, "edit"), fixture.maria.lastBody)
        val client = mcpClient(helper.secret)

        admin.defineTask(workspace)
        val alpha = admin.task(workspace, pages.open, "Alpha", "first note", todo, "a1")
        admin.task(workspace, pages.open, "Beta", "second | note", todo, "a2")
        val gamma = admin.task(workspace, pages.open, "Gamma", "third note", done, "a3")
        val (host, blockId) = admin.databaseHost(workspace, pages.open)

        // read_page: the first view inline, with its query, ids, counts and each row's page_id.
        val read = client.ok("read_page", """{"page_id":"${host.value}"}""").toolText
        assertTrue("**Database view \"All tasks\"** (table" in read, read)
        assertTrue("block_id ${blockId.value}" in read && "query: `pages(Task).sort(it.title())`" in read, read)
        assertTrue("\"By status\" (board" in read, read)
        assertTrue("- 3 rows" in read && McpDatabaseViews.CLOSED_WORLD_NOTE in read, read)
        assertTrue("| Title | status | note | total | page_id |" in read, read)
        assertTrue("| Alpha | Todo | first note | 3 | ${alpha.value} |" in read, read)
        assertTrue("second \\| note" in read, read)
        assertTrue(read.indexOf("| Alpha") < read.indexOf("| Beta") && read.indexOf("| Beta") < read.indexOf("| Gamma"), read)

        // get_database: the setup without rows — views with their queries and counts, properties with types and choices.
        val setup = client.ok("get_database", """{"page_id":"${host.value}"}""").toolText
        assertTrue("<database_setup>" in setup && "user-authored" in setup && "block_id ${blockId.value}" in setup, setup)
        assertTrue("\"All tasks\" (table" in setup && "\"By status\" (board" in setup, setup)
        // OPS 18: the server adopts the old-style board (its `.group(it.status)` becomes the board's columns).
        assertTrue("query: `pages(Task)`" in setup && "board columns: `it.status`" in setup, setup)
        assertTrue("  - 3 rows (${McpDatabaseViews.CLOSED_WORLD_NOTE})" in setup, setup)
        assertTrue("in 2 groups (\"Todo\": 2, \"Done\": 1)" in setup, setup)
        assertTrue("`it.status`: select, choices \"Todo\", \"Done\"" in setup && "`it.note`: text" in setup && "`it.total`: computed = `pages(Task).count()`" in setup, setup)
        assertTrue("e.g. `it.status == \"Todo\"`" in setup && "query_database" in setup, setup)
        assertFalse("| Alpha" in setup || alpha.value in setup, setup)
        assertTrue("block_id ${blockId.value}" in client.ok("get_database", """{"page_id":"${host.value}","block_id":"${blockId.value}"}""").toolText)
        assertTrue("not a database block" in client.refused("get_database", """{"page_id":"${host.value}","block_id":"nope"}"""))

        // query_database: a filter or search is required; then a filter, a search, a sort with a limit, a board's groups.
        val unfiltered = client.refused("query_database", """{"page_id":"${host.value}","view":"By status"}""")
        assertTrue("needs a filter or a search" in unfiltered && "get_database" in unfiltered && "read_database_rows" in unfiltered, unfiltered)
        val board = client.ok("query_database", """{"page_id":"${host.value}","view":"By status","search":"note"}""").toolText
        assertTrue("#### Todo (2)" in board && "#### Done (1)" in board, board)
        assertTrue("<database_rows>" in board && "user-authored" in board, board)
        // Swimlanes (user decision 2026-11-25): each column lists its cards per lane, every lane in order.
        val lanes = client.ok("query_database", """{"page_id":"${host.value}","view":"Lanes","search":"note"}""").toolText
        assertTrue("#### Todo (2)\nswimlanes: first note: 1 · second | note: 1 · third note: 0\n" in lanes, lanes)
        assertTrue("#### Done (1)\nswimlanes: first note: 0 · second | note: 0 · third note: 1\n" in lanes, lanes)
        assertTrue("\"Todo\" by swimlane: first note: 1 · second | note: 1 · third note: 0" in setup, setup)
        val filtered = client.ok("query_database", """{"page_id":"${host.value}","filter":${quoted("it.status == \"Done\"")}}""").toolText
        assertTrue("- 1 row " in filtered && "| Gamma |" in filtered && "| Alpha |" !in filtered, filtered)
        val searched = client.ok("query_database", """{"page_id":"${host.value}","search":"SECOND"}""").toolText
        assertTrue("| Beta |" in searched && "| Alpha |" !in searched, searched)
        val top = client.ok("query_database", """{"page_id":"${host.value}","filter":${quoted("it.status == \"Todo\"")},"sort":"desc(it.title())","limit":1}""").toolText
        assertTrue("| Beta |" in top && "| Alpha |" !in top && "call query_database again" in top && "offset 1" in top, top)

        // read_database_rows (not recommended): no filter needed, sorted and paged.
        val sorted = client.ok("read_database_rows", """{"page_id":"${host.value}","sort":"desc(it.title())","limit":2}""").toolText
        assertTrue(sorted.indexOf("| Gamma") in 0 until sorted.indexOf("| Beta"), sorted)
        assertTrue("| Alpha |" !in sorted && "call read_database_rows again" in sorted && "offset 2" in sorted, sorted)
        val rest = client.ok("read_database_rows", """{"page_id":"${host.value}","sort":"desc(it.title())","limit":2,"offset":2}""").toolText
        assertTrue("| Alpha |" in rest && "Showing rows 3–3 of 3" in rest, rest)
        assertTrue("| ${gamma.value} |" in sorted)
        assertTrue("#### Todo (2)" in client.ok("read_database_rows", """{"page_id":"${host.value}","view":"By status"}""").toolText)

        // A bad filter or sort: the parser's message with its position in what the agent wrote.
        val badFilter = client.refused("query_database", """{"page_id":"${host.value}","filter":${quoted("it.statsu == \"Done\"")}}""")
        assertTrue("The filter has an error at character 4" in badFilter && "statsu" in badFilter && "   ^" in badFilter, badFilter)
        val unclosed = client.refused("query_database", """{"page_id":"${host.value}","filter":${quoted("it.status == \"Done")}}""")
        assertTrue("filter" in unclosed, unclosed)
        assertTrue("The sort has an error" in client.refused("read_database_rows", """{"page_id":"${host.value}","sort":"desc(it.nope)"}"""))
        assertTrue("no view" in client.refused("query_database", """{"page_id":"${host.value}","view":"Nope","search":"x"}"""))
        assertTrue("no database" in client.refused("get_database", """{"page_id":"${alpha.value}"}"""))
        assertTrue("no database" in client.refused("query_database", """{"page_id":"${alpha.value}","search":"x"}"""))

        // update_database_view: a bad query changes nothing; a good one is written as the agent, with the previous query back.
        val before = versionIn(read)
        val badQuery = client.refused("update_database_view", """{"page_id":"${host.value}","query":${quoted("pages(Task).where(it.stat == \"Todo\")")}}""")
        assertTrue("The query has an error at character" in badQuery && "stat" in badQuery && "Nothing was changed" in badQuery, badQuery)
        val dry = client.ok("update_database_view", """{"page_id":"${host.value}","query":${quoted("pages(Task).where(it.status == \"Todo\")")},"dry_run":true}""")
        assertEquals(true, dry.structured["dry_run"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(before, versionIn(client.ok("read_page", """{"page_id":"${host.value}"}""").toolText))
        val edited = client.ok("update_database_view", """{"page_id":"${host.value}","view":"All tasks","name":"Open tasks","query":${quoted("pages(Task).where(it.status == \"Todo\").sort(it.title())")}}""")
        assertEquals("pages(Task).sort(it.title())", edited.structured["previous"]!!.jsonObject["query"]!!.jsonPrimitive.content)
        assertEquals("All tasks", edited.structured["previous"]!!.jsonObject["name"]!!.jsonPrimitive.content)
        assertTrue("It now shows 2 rows" in edited.toolText && "to undo" in edited.toolText, edited.toolText)
        val after = client.ok("read_page", """{"page_id":"${host.value}"}""").toolText
        assertTrue("**Database view \"Open tasks\"**" in after && "- 2 rows" in after && "| Gamma |" !in after, after)
        // Undo with the previous settings it was given.
        client.ok("update_database_view", """{"page_id":"${host.value}","view":"Open tasks","name":"All tasks","query":"pages(Task).sort(it.title())"}""")
        assertTrue("- 3 rows" in client.ok("read_page", """{"page_id":"${host.value}"}""").toolText)

        // The Agents row at View: reading goes on, changing the view is refused.
        assertEquals(HttpStatusCode.OK, admin.shareWith(workspace, pages.open, "agents", null, "view"), admin.lastBody)
        assertTrue("view only" in client.refused("update_database_view", """{"page_id":"${host.value}","kind":"board"}"""))
        client.ok("get_database", """{"page_id":"${host.value}"}""")
        client.ok("query_database", """{"page_id":"${host.value}","search":"note"}""")
        assertEquals(HttpStatusCode.OK, admin.shareWith(workspace, pages.open, "agents", null, null), admin.lastBody)

        // Too big for read_page (the count and the way on); too many for query_database (narrow it); read_database_rows reads it.
        val bulkCount = McpDatabaseViews.QUERY_MAX_MATCHING_ROWS + 1
        val many = (1..bulkCount).map { number ->
            val pageId = PageId.generate()
            listOf(createPage(pageId, "Bulk $number", parentId = pages.open, key = "c${number.toString().padStart(3, '0')}"), Change.PageAddType(pageId, taskType), Change.ValueSet(pageId, ValuePath.of(PathSegment.Property(note)), PropertyValue.Text("bulk")), Change.ValueSet(pageId, ValuePath.of(PathSegment.Property(status)), PropertyValue.Select(todo)))
        }
        for (chunk in many.chunked(25)) admin.pushOk(workspace, *chunk.flatten().toTypedArray())
        val big = client.ok("read_page", """{"page_id":"${host.value}"}""").toolText
        assertTrue("Rows not shown here: ${bulkCount + 3} rows" in big && "get_database" in big && "query_database" in big, big)
        assertFalse("| Bulk 1 |" in big, big)
        val tooMany = client.refused("query_database", """{"page_id":"${host.value}","filter":${quoted("it.note == \"bulk\"")}}""")
        assertTrue("Too many: $bulkCount rows match" in tooMany && "Narrow the filter" in tooMany, tooMany)
        val narrowed = client.ok("query_database", """{"page_id":"${host.value}","search":"Bulk 7"}""").toolText
        assertTrue("| Bulk 7 |" in narrowed && "| Bulk 77 |" in narrowed && "- 11 rows " in narrowed, narrowed)
        val bulk = client.ok("read_database_rows", """{"page_id":"${host.value}"}""").toolText
        assertTrue("Showing rows 1–${McpDatabaseViews.BULK_DEFAULT_LIMIT} of ${bulkCount + 3}" in bulk && "offset ${McpDatabaseViews.BULK_DEFAULT_LIMIT}" in bulk, bulk)
    }

    @Test
    fun hiddenRowsAndValuesNeverShowNotEvenInCounts() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val admin = fixture.admin
        val workspace = fixture.workspaceA
        val pages = fixture.canaryWorkspace
        val shared = "${SyncApi.WORKSPACE_PREFIX}/$workspace"
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Put, "$shared/members/${fixture.mariaId.value}/may-add-agents", """{"allowed":true}""").status, admin.lastBody)
        val helper = fixture.maria.createAgent("Helper")
        assertEquals(HttpStatusCode.OK, fixture.maria.shareWith(workspace, pages.open, "agent", helper.agentId, "edit"), fixture.maria.lastBody)
        val client = mcpClient(helper.secret)

        admin.defineTask(workspace)
        admin.task(workspace, pages.open, "Alpha", "first note", todo, "a1")
        admin.task(workspace, pages.open, "Beta", "second note", done, "a2")
        // Rows the agent may not see: under a page its owner sees but it wasn't given, and under one its owner can't see.
        val elsewhere = PageId.generate()
        admin.pushOk(workspace, createPage(elsewhere, "Elsewhere", key = "a8"))
        val secrets = ArrayList<String>()
        for (number in 1..2) admin.task(workspace, elsewhere, "SECRETxROW${number}xELSEWHEREZ".also(secrets::add), "SECRETxNOTE${number}Z".also(secrets::add), done, "a$number")
        for (number in 3..5) admin.task(workspace, pages.hidden, "SECRETxROW${number}xHIDDENZ".also(secrets::add), "SECRETxNOTE${number}Z".also(secrets::add), done, "a$number")
        val (host, _) = admin.databaseHost(workspace, pages.open)

        val outputs = ArrayList<String>()
        outputs += client.ok("read_page", """{"page_id":"${host.value}"}""").toolText
        outputs += client.ok("read_database_rows", """{"page_id":"${host.value}","view":"By status"}""").toolText
        outputs += client.ok("query_database", """{"page_id":"${host.value}","search":"SECRET"}""").toolText
        outputs += client.ok("query_database", """{"page_id":"${host.value}","filter":${quoted("\"SECRETxROW\" in it.title()")}}""").toolText
        outputs += client.ok("get_database", """{"page_id":"${host.value}"}""").toolText
        for (output in outputs) for (secret in secrets) assertFalse(secret in output, "$secret leaked: $output")
        // Counts are of visible rows only: 2 rows, Done (1), and the computed pages(Task).count() is 2, never 7.
        assertTrue("- 2 rows" in outputs[0] && "| 2 | " in outputs[0], outputs[0])
        assertFalse("| 7 |" in outputs[0] || "7 rows" in outputs[0], outputs[0])
        assertTrue("#### Done (1)" in outputs[1], outputs[1])
        assertTrue("(no rows)" in outputs[2] && "(no rows)" in outputs[3], outputs[2] + outputs[3])
        assertTrue("  - 2 rows in 2 groups (\"Todo\": 1, \"Done\": 1)" in outputs[4], outputs[4])
        assertFalse("7 rows" in outputs[4] || "5 rows" in outputs[4], outputs[4])

        // Property access Hidden (A16): an organization member outside the workspace, values hidden on `shared`.
        val olga = fixture.newUser("olga", "192.0.2.91")
        val olgaId = fixture.accounts.userByUsername("olga")!!.id
        val setOlga = """{"commands":[{"kind":"setEntry","pageId":"${pages.shared.value}","subject":{"kind":"user","id":"${olgaId.value}"},"level":"edit","propertyAccess":"hidden"}]}"""
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, "$shared/access/commands", setOlga).status, admin.lastBody)
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Put, "$shared/members/${olgaId.value}/may-add-agents", """{"allowed":true}""").status, admin.lastBody)
        admin.task(workspace, pages.shared, "Visible title", "VALUExSECRETxNOTEZ", done, "a5")
        val (valueHost, _) = admin.databaseHost(workspace, pages.shared)
        val olgaHelper = olga.createAgent("Olga's helper")
        assertEquals(HttpStatusCode.OK, olga.shareWith(workspace, pages.shared, "agent", olgaHelper.agentId, "edit"), olga.lastBody)
        val olgaClient = mcpClient(olgaHelper.secret)
        val valueOutputs = ArrayList<String>()
        valueOutputs += olgaClient.ok("read_page", """{"page_id":"${valueHost.value}"}""").toolText
        valueOutputs += olgaClient.ok("read_database_rows", """{"page_id":"${valueHost.value}","view":"By status"}""").toolText
        valueOutputs += olgaClient.ok("query_database", """{"page_id":"${valueHost.value}","search":"VALUExSECRET"}""").toolText
        valueOutputs += olgaClient.ok("get_database", """{"page_id":"${valueHost.value}"}""").toolText
        for (output in valueOutputs) assertFalse("VALUExSECRETxNOTEZ" in output, output)
        assertTrue("1 incomplete page left out" in valueOutputs[3], valueOutputs[3])
        // The board can't place the card by its hidden status: it isn't in the Done column.
        assertFalse("#### Done" in valueOutputs[1], valueOutputs[1])
        // Without its values the row is incomplete for the agent, as on its owner's device: left out, counted as such.
        assertTrue("- 0 rows" in valueOutputs[0] && "1 incomplete page left out" in valueOutputs[0], valueOutputs[0])
        // A filter can't probe a hidden value: the right guess and a wrong one answer the same.
        val right = olgaClient.ok("query_database", """{"page_id":"${valueHost.value}","filter":${quoted("it.note == \"VALUExSECRETxNOTEZ\"")}}""").toolText
        val wrong = olgaClient.ok("query_database", """{"page_id":"${valueHost.value}","filter":${quoted("it.note == \"something else\"")}}""").toolText
        assertTrue("(no rows)" in right, right)
        assertEquals(wrong.replace("something else", "X"), right.replace("VALUExSECRETxNOTEZ", "X"))
    }

    @Test
    fun theFormulaDocsNameEveryFunctionMethodAndKeyword() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val agent = fixture.felix.createAgent("Claude")
        val docs = mcpClient(agent.secret).ok("get_formula_docs").toolText
        val syntax = HIKI_SYNTAX
        for (function in BuiltinFunction.entries) assertTrue("`${syntax.function(function)}(" in docs, "function $function undocumented")
        for (method in BuiltinMethod.entries) assertTrue("`.${syntax.method(method)}(" in docs, "method $method undocumented")
        for (keyword in Keyword.entries) for (spelling in syntax.spellings(keyword)) assertTrue("`$spelling`" in docs, "keyword $spelling undocumented")
    }
}
