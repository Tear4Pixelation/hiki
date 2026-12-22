package io.hiki.server.access

import io.hiki.core.access.OrgAccess
import io.hiki.core.access.OrgId
import io.hiki.core.databases.AggregateKind
import io.hiki.core.databases.BoardOptions
import io.hiki.core.databases.ColumnConfig
import io.hiki.core.databases.DatabaseConfig
import io.hiki.core.databases.FieldRef
import io.hiki.core.databases.FooterCell
import io.hiki.core.databases.GroupHeaderConfig
import io.hiki.core.databases.SavedViewId
import io.hiki.core.databases.StoredCode
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.ViewKind
import io.hiki.core.databases.ViewSlot
import io.hiki.core.databases.ViewSlotId
import io.hiki.core.databases.blockTextReferences
import io.hiki.core.databases.fieldKey
import io.hiki.core.databases.isDatabaseBlockText
import io.hiki.core.databases.parseDatabaseBlock
import io.hiki.core.databases.parseFieldKey
import io.hiki.core.databases.planCreateSavedView
import io.hiki.core.databases.renderDatabaseBlock
import io.hiki.core.databases.savedViewReferences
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
import io.hiki.server.accounts.Browser
import io.hiki.server.createBlock
import io.hiki.server.createPage
import io.hiki.server.workspaces.OrganizationWorkspaceCreation
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.boolean
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Saved views in moves and copies across workspaces (docs/move-across-workspaces.md §3.2, decided 2026-11-25): the moved
 * tables' tab views and the self-contained views of the types that come along are copied with their ids (the source
 * keeps its own), or the tabs become local views of their tables. Always across two **different** workspaces with a
 * board grouped by a select and group header fields: every id a copied or localized view names must exist in the target
 * (the writer refuses the whole operation otherwise, the bug of 2026-11-25).
 */
class MoveSavedViewsTest {
    private fun Browser.body(): JsonObject = Json.parseToJsonElement(lastBody).jsonObject

    /** The source's library: Novel (status select, pages number), three saved views, "Reading list" with its table. */
    private class Library(
        val novel: TypeId,
        val status: PropertyId,
        val pages: PropertyId,
        val reading: ChoiceId,
        val done: ChoiceId,
        val board: SavedViewId,
        val table: SavedViewId,
        val typeView: SavedViewId,
        val root: PageId,
        val child: PageId,
        val elsewhere: PageId,
        val databaseBlock: BlockId,
        val boardSlot: ViewSlotId,
        val tableSlot: ViewSlotId,
        val localSlot: ViewSlotId,
        val originalText: String,
    )

    private suspend fun Browser.library(workspaceId: String): Library {
        val novel = TypeId.generate()
        val status = PropertyId.generate()
        val pages = PropertyId.generate()
        val reading = ChoiceId.generate()
        val done = ChoiceId.generate()
        val statusField = FieldRef.Property(novel, listOf(status))
        val pagesField = FieldRef.Property(novel, listOf(pages))
        val boardView = ViewConfig(
            "Reading now",
            kind = ViewKind.Board,
            query = StoredCode("pages(Novel)"),
            columns = mapOf(statusField.fieldKey to ColumnConfig(FractionalIndex("a0"), 120), pagesField.fieldKey to ColumnConfig(FractionalIndex("a1"), 80)),
            footer = true,
            footerCells = mapOf(pagesField.fieldKey to FooterCell.Preset(AggregateKind.Sum, splitBy = statusField)),
            groupHeader = GroupHeaderConfig.Fields(listOf(statusField)),
            boardColumnOrder = listOf(done, reading),
            board = BoardOptions(columns = statusField.fieldKey),
        )
        val tableView = ViewConfig("By pages", query = StoredCode("pages(Novel)"), columns = mapOf(pagesField.fieldKey to ColumnConfig(FractionalIndex("a0"), 80)))
        val typeView = ViewConfig("Unread Novels", query = StoredCode("pages(Novel)"), columns = mapOf(statusField.fieldKey to ColumnConfig(FractionalIndex("a0"), 120)))
        val board = SavedViewId.generate()
        val table = SavedViewId.generate()
        val typeViewId = SavedViewId.generate()
        val root = PageId.generate()
        val child = PageId.generate()
        val elsewhere = PageId.generate()
        val databaseBlock = BlockId.generate()
        val boardSlot = ViewSlotId.generate()
        val tableSlot = ViewSlotId.generate()
        val localSlot = ViewSlotId.generate()
        val text = renderDatabaseBlock(
            DatabaseConfig(
                views = mapOf(
                    boardSlot to ViewSlot.Saved(FractionalIndex("a0"), savedViewId = board),
                    tableSlot to ViewSlot.Saved(FractionalIndex("a1"), savedViewId = table),
                    localSlot to ViewSlot.Local(FractionalIndex("a2"), view = ViewConfig("Mine", query = StoredCode("pages(Novel)"), columns = mapOf(statusField.fieldKey to ColumnConfig(FractionalIndex("a0"), 100)))),
                ),
            ),
        )
        val elsewhereText = renderDatabaseBlock(DatabaseConfig(views = mapOf(ViewSlotId.generate() to ViewSlot.Saved(FractionalIndex("a0"), savedViewId = table))))
        val pushed = push(
            workspaceId,
            TestDevice(),
            Change.TypeCreate(novel, "Novel"),
            Change.PropertyCreate(status, novel, "status", ValueType.Select(listOf(SelectChoice(reading, "Reading"), SelectChoice(done, "Done"))), mayBeEmpty = true, position = FractionalIndex("a0")),
            Change.PropertyCreate(pages, novel, "length", ValueType.Number, mayBeEmpty = true, position = FractionalIndex("a1")),
            planCreateSavedView(board, boardView),
            planCreateSavedView(table, tableView),
            planCreateSavedView(typeViewId, typeView),
            createPage(root, "Reading list"),
            createBlock(databaseBlock, root, text),
            createPage(child, "Dune", parentId = root),
            Change.PageAddType(child, novel),
            Change.ValueSet(child, ValuePath(listOf(PathSegment.Property(status))), PropertyValue.Select(reading)),
            createPage(elsewhere, "Elsewhere", key = "a1"),
            createBlock(BlockId.generate(), elsewhere, elsewhereText),
        )
        assertEquals(HttpStatusCode.OK, pushed.status, lastBody)
        assertFalse("rejected" in lastBody.lowercase(), lastBody)
        return Library(novel, status, pages, reading, done, board, table, typeViewId, root, child, elsewhere, databaseBlock, boardSlot, tableSlot, localSlot, text)
    }

    private suspend fun HostedCanaryFixture.newTarget(name: String = "Move target"): String {
        val created = workspaces.createForOrganization("u:${adminId.value}", OrgId(orgId), name, OrgAccess.Closed)
        return (created as OrganizationWorkspaceCreation.Created).workspace.id
    }

    private fun destination(target: String, parentId: PageId?) = """{"workspaceId":"$target"${parentId?.let { ",\"parentId\":\"${it.value}\"" } ?: ""}}"""

    private suspend fun Browser.preview(source: String, mode: String, root: PageId, target: String, parentId: PageId? = null): JsonObject {
        val response = json(HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/$source/moves/preview", """{"mode":"$mode","roots":["${root.value}"],"destination":${destination(target, parentId)}}""")
        assertEquals(HttpStatusCode.OK, response.status, lastBody)
        return body()
    }

    private suspend fun Browser.commit(source: String, mode: String, root: PageId, target: String, preview: JsonObject, extra: String = "", parentId: PageId? = null): JsonObject {
        val token = preview["planToken"]!!.jsonPrimitive.content
        val response = json(
            HttpMethod.Post,
            "${SyncApi.WORKSPACE_PREFIX}/$source/moves",
            """{"planToken":"$token","mode":"$mode","roots":["${root.value}"],"destination":${destination(target, parentId)}$extra}""",
        )
        assertEquals(HttpStatusCode.OK, response.status, lastBody)
        return body()
    }

    /** Every type, property and saved view the live saved views and [pages]' blocks of [workspaceId] name exists there. */
    private suspend fun HostedCanaryFixture.assertReferencesExist(workspaceId: String, pages: List<PageId>) {
        open(workspaceId).service.readState { view, _ ->
            val saved = view.allSavedViews()
            val references = saved.filter { !it.deleted }.map { it.id.value to savedViewReferences(it.config) } +
                pages.flatMap { page -> view.blocksOfPage(page).filter { !it.deleted }.map { it.id.value to blockTextReferences(it.text) } }
            for ((owner, reference) in references) {
                reference.typeIds.forEach { assertTrue(view.type(it)?.deleted == false, "$owner names type $it, not in $workspaceId") }
                reference.propertyIds.forEach { assertTrue(view.property(it)?.deleted == false, "$owner names property $it, not in $workspaceId") }
                reference.savedViewIds.forEach { id -> assertTrue(saved.any { it.id == id }, "$owner names saved view $id, not in $workspaceId") }
            }
        }
    }

    private suspend fun HostedCanaryFixture.databaseConfig(workspaceId: String, page: PageId): DatabaseConfig =
        open(workspaceId).service.readState { view, _ -> view.blocksOfPage(page).first { !it.deleted && isDatabaseBlockText(it.text) }.text }.let { assertNotNull(parseDatabaseBlock(it)) }

    private suspend fun HostedCanaryFixture.savedViews(workspaceId: String): Map<SavedViewId, ViewConfig> =
        open(workspaceId).service.readState { view, _ -> view.allSavedViews().filter { !it.deleted }.associate { it.id to assertNotNull(it.view) } }

    @Test
    fun thePreviewListsTabViewsThenTypeViewsWithCounts() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val library = fixture.admin.library(fixture.workspaceA)
        val target = fixture.newTarget()
        val preview = fixture.admin.preview(fixture.workspaceA, "move", library.root, target)
        assertTrue(preview["mayCopySavedViews"]!!.jsonPrimitive.boolean, fixture.admin.lastBody)
        assertEquals(2, preview["savedViewsBecomeLocal"]!!.jsonPrimitive.int)
        val views = preview["savedViews"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf(library.board.value, library.table.value, library.typeView.value), views.map { it["savedViewId"]!!.jsonPrimitive.content })
        val (board, table, typeView) = views
        assertEquals("Reading now", board["name"]!!.jsonPrimitive.content)
        assertEquals("board", board["kind"]!!.jsonPrimitive.content)
        assertEquals(1, board["tabPages"]!!.jsonPrimitive.int)
        assertEquals("Reading list", board["tabPageTitle"]!!.jsonPrimitive.content)
        assertEquals(0, board["otherPages"]?.jsonPrimitive?.int ?: 0)
        assertEquals("Novel", board["typeName"]!!.jsonPrimitive.content, "a tab view that reads one type names it")
        assertEquals(1, table["otherPages"]!!.jsonPrimitive.int, "“Elsewhere” stays and shows it")
        assertEquals(0, typeView["tabPages"]?.jsonPrimitive?.int ?: 0)
        assertNull(typeView["tabPageTitle"])
        assertEquals(library.novel.value, typeView["typeId"]!!.jsonPrimitive.content)
        assertEquals("table", typeView["kind"]!!.jsonPrimitive.content)
    }

    @Test
    fun bringingCopiesAcrossWorkspacesKeepsTheSourceViewsAndNamesOnlyTargetIds() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val library = fixture.admin.library(fixture.workspaceA)
        val target = fixture.newTarget()
        val preview = fixture.admin.preview(fixture.workspaceA, "move", library.root, target)
        val result = fixture.admin.commit(fixture.workspaceA, "move", library.root, target, preview)
        assertEquals(3, result["savedViewsCopied"]!!.jsonPrimitive.int, fixture.admin.lastBody)
        assertEquals(0, result["savedViewsMadeLocal"]?.jsonPrimitive?.int ?: 0)

        val copies = fixture.savedViews(target)
        assertEquals(setOf(library.board, library.table, library.typeView), copies.keys, "copies with the same ids")
        val board = copies.getValue(library.board)
        val grouping = assertNotNull(board.board?.columns?.let(::parseFieldKey) as? FieldRef.Property)
        assertEquals(FieldRef.Property(library.novel, listOf(library.status)), grouping, "Bring a copy keeps the ids")
        assertEquals(GroupHeaderConfig.Fields(listOf(grouping)), board.groupHeader)
        assertEquals(listOf(library.done, library.reading), board.boardColumnOrder)
        fixture.assertReferencesExist(target, listOf(library.root, library.child))
        val config = fixture.databaseConfig(target, library.root)
        assertEquals(ViewSlot.Saved(FractionalIndex("a0"), savedViewId = library.board), config.views[library.boardSlot], "the moved table uses the copies")
        // The source keeps its own: "Elsewhere" still shows its view.
        assertTrue(fixture.savedViews(fixture.workspaceA).keys.containsAll(setOf(library.board, library.table, library.typeView)))
        fixture.assertReferencesExist(fixture.workspaceA, listOf(library.elsewhere))
    }

    @Test
    fun useTheirsRemapsTheCopiesToTheTargetTypesIdsAndChoices() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val library = fixture.admin.library(fixture.workspaceA)
        val target = fixture.newTarget()
        val theirNovel = TypeId.generate()
        val theirStatus = PropertyId.generate()
        val theirPages = PropertyId.generate()
        val theirReading = ChoiceId.generate()
        val theirDone = ChoiceId.generate()
        val pushed = fixture.admin.push(
            target,
            TestDevice(),
            Change.TypeCreate(theirNovel, "Novel"),
            Change.PropertyCreate(theirStatus, theirNovel, "Status", ValueType.Select(listOf(SelectChoice(theirDone, "done"), SelectChoice(theirReading, "reading"))), mayBeEmpty = true, position = FractionalIndex("a0")),
            Change.PropertyCreate(theirPages, theirNovel, "length", ValueType.Number, mayBeEmpty = true, position = FractionalIndex("a1")),
        )
        assertEquals(HttpStatusCode.OK, pushed.status, fixture.admin.lastBody)
        val preview = fixture.admin.preview(fixture.workspaceA, "move", library.root, target)
        assertEquals("useTheirs", preview["types"]!!.jsonArray.single().jsonObject["choice"]!!.jsonPrimitive.content, fixture.admin.lastBody)
        val result = fixture.admin.commit(fixture.workspaceA, "move", library.root, target, preview)
        assertEquals(3, result["savedViewsCopied"]!!.jsonPrimitive.int, fixture.admin.lastBody)

        val board = fixture.savedViews(target).getValue(library.board)
        val theirField = FieldRef.Property(theirNovel, listOf(theirStatus))
        assertEquals(theirField.fieldKey, board.board?.columns)
        assertEquals(GroupHeaderConfig.Fields(listOf(theirField)), board.groupHeader)
        assertEquals(listOf(theirDone, theirReading), board.boardColumnOrder, "the column order by label")
        val pagesField = FieldRef.Property(theirNovel, listOf(theirPages))
        assertEquals(FooterCell.Preset(AggregateKind.Sum, splitBy = theirField), board.footerCells[pagesField.fieldKey])
        assertEquals(setOf(theirField.fieldKey, pagesField.fieldKey), board.columns.keys)
        // The moved table's own view is carried too.
        val local = assertNotNull(fixture.databaseConfig(target, library.root).views[library.localSlot] as? ViewSlot.Local)
        assertEquals(setOf(theirField.fieldKey), local.view.columns.keys)
        fixture.assertReferencesExist(target, listOf(library.root, library.child))
    }

    @Test
    fun keepAsPropertiesLeavesTheTypeViewBehindAndDropsItsFields() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val library = fixture.admin.library(fixture.workspaceA)
        val target = fixture.newTarget()
        val preview = fixture.admin.preview(fixture.workspaceA, "move", library.root, target)
        val result = fixture.admin.commit(fixture.workspaceA, "move", library.root, target, preview, extra = ""","types":[{"typeId":"${library.novel.value}","choice":"keepAsProperties"}]""")
        assertEquals(2, result["savedViewsCopied"]!!.jsonPrimitive.int, fixture.admin.lastBody)
        val copies = fixture.savedViews(target)
        assertEquals(setOf(library.board, library.table), copies.keys, "“Unread Novels” stays: Novel doesn't come along")
        val board = copies.getValue(library.board)
        assertTrue(board.columns.isEmpty() && board.board?.columns == null && board.groupHeader == GroupHeaderConfig.Preview, board.toString())
        fixture.assertReferencesExist(target, listOf(library.root, library.child))
    }

    @Test
    fun withoutTheRightTheTabsBecomeLocalViewsAtTheirPlaces() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val maria = fixture.maria
        val personal = maria.workspaceIds().first { it != fixture.workspaceA }
        val library = maria.library(personal)
        val target = fixture.newTarget()
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Post, SyncApi.workspaceMembersPath(target), """{"username":"maria","role":"viewer"}""").status, fixture.admin.lastBody)
        val inbox = PageId.generate()
        assertEquals(HttpStatusCode.OK, fixture.admin.push(target, TestDevice(), createPage(inbox, "Inbox")).status, fixture.admin.lastBody)
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Put, pageAccessPath(target, inbox, fixture.mariaId), """{"level":"full"}""").status, fixture.admin.lastBody)

        val preview = maria.preview(personal, "move", library.root, target, parentId = inbox)
        assertFalse(preview["mayCopySavedViews"]?.jsonPrimitive?.boolean ?: false, maria.lastBody)
        assertEquals(2, preview["savedViewsBecomeLocal"]!!.jsonPrimitive.int)
        val result = maria.commit(personal, "move", library.root, target, preview, parentId = inbox)
        assertEquals(0, result["savedViewsCopied"]?.jsonPrimitive?.int ?: 0, maria.lastBody)
        assertEquals(2, result["savedViewsMadeLocal"]!!.jsonPrimitive.int)
        assertTrue(fixture.savedViews(target).isEmpty())
        val config = fixture.databaseConfig(target, library.root)
        val board = assertNotNull(config.views[library.boardSlot] as? ViewSlot.Local, config.toString())
        assertEquals(FractionalIndex("a0"), board.position)
        assertEquals("Reading now", board.view.name)
        assertEquals(ViewKind.Board, board.view.kind)
        assertEquals(FractionalIndex("a1"), (config.views[library.tableSlot] as ViewSlot.Local).position)
        fixture.assertReferencesExist(target, listOf(library.root, library.child))
    }

    @Test
    fun switchOffMakesTabsLocalAndUndoRestoresTheOriginalTable() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val library = fixture.admin.library(fixture.workspaceA)
        val target = fixture.newTarget()
        val preview = fixture.admin.preview(fixture.workspaceA, "move", library.root, target)
        val result = fixture.admin.commit(fixture.workspaceA, "move", library.root, target, preview, extra = ""","bringSavedViews":false""")
        assertEquals(0, result["savedViewsCopied"]?.jsonPrimitive?.int ?: 0, fixture.admin.lastBody)
        assertEquals(2, result["savedViewsMadeLocal"]!!.jsonPrimitive.int)
        assertTrue(fixture.savedViews(target).isEmpty(), "no copies, not even the type's view")
        val board = assertNotNull(fixture.databaseConfig(target, library.root).views[library.boardSlot] as? ViewSlot.Local)
        assertEquals(FieldRef.Property(library.novel, listOf(library.status)).fieldKey, board.view.board?.columns, "Novel came along: its ids stay")
        assertEquals(listOf(library.done, library.reading), board.view.boardColumnOrder)
        fixture.assertReferencesExist(target, listOf(library.root, library.child))

        val moveId = result["moveId"]!!.jsonPrimitive.content
        assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Post, "/api/v1/moves/$moveId/undo").status, fixture.admin.lastBody)
        val text = fixture.open(fixture.workspaceA).service.readState { view, _ -> view.blocksOfPage(library.root).first { !it.deleted && isDatabaseBlockText(it.text) }.text }
        assertEquals(library.originalText, text, "the tabs point at the source's saved views again")
        assertTrue(fixture.savedViews(fixture.workspaceA).keys.containsAll(setOf(library.board, library.table, library.typeView)))
    }

    @Test
    fun undoAfterCopiesBringsTheTabsBackToTheSourceViews() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val library = fixture.admin.library(fixture.workspaceA)
        val target = fixture.newTarget()
        val preview = fixture.admin.preview(fixture.workspaceA, "move", library.root, target)
        val result = fixture.admin.commit(fixture.workspaceA, "move", library.root, target, preview)
        val moveId = result["moveId"]!!.jsonPrimitive.content
        assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Post, "/api/v1/moves/$moveId/undo").status, fixture.admin.lastBody)
        val config = fixture.databaseConfig(fixture.workspaceA, library.root)
        assertEquals(ViewSlot.Saved(FractionalIndex("a0"), savedViewId = library.board), config.views[library.boardSlot])
        assertEquals(ViewSlot.Saved(FractionalIndex("a1"), savedViewId = library.table), config.views[library.tableSlot])
        fixture.assertReferencesExist(fixture.workspaceA, listOf(library.root, library.child))
        // The copies stay in the target (another move reuses them).
        assertEquals(setOf(library.board, library.table, library.typeView), fixture.savedViews(target).keys)
    }

    @Test
    fun copyModeCopiesTheViewsAndASecondCopyReusesThem() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val library = fixture.admin.library(fixture.workspaceA)
        val target = fixture.newTarget()
        val first = fixture.admin.commit(fixture.workspaceA, "copy", library.root, target, fixture.admin.preview(fixture.workspaceA, "copy", library.root, target))
        assertEquals(3, first["savedViewsCopied"]!!.jsonPrimitive.int, fixture.admin.lastBody)
        val second = fixture.admin.commit(fixture.workspaceA, "copy", library.root, target, fixture.admin.preview(fixture.workspaceA, "copy", library.root, target))
        assertEquals(0, second["savedViewsCopied"]?.jsonPrimitive?.int ?: 0, "the target has them already: reused")
        assertEquals(setOf(library.board, library.table, library.typeView), fixture.savedViews(target).keys)
        assertTrue(fixture.savedViews(fixture.workspaceA).keys.containsAll(setOf(library.board, library.table, library.typeView)), "a copy leaves the source as it was")
        val roots = (first["rootIds"]!!.jsonArray + second["rootIds"]!!.jsonArray).map { PageId(it.jsonPrimitive.content) }
        for (root in roots) {
            val config = fixture.databaseConfig(target, root)
            assertEquals(library.board, (config.views[library.boardSlot] as ViewSlot.Saved).savedViewId)
        }
        fixture.assertReferencesExist(target, roots)
    }
}
