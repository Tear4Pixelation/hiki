package io.hiki.server.access

import io.hiki.core.access.AccessCommand
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.OrgAccess
import io.hiki.core.access.OrgId
import io.hiki.core.access.Subject
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.sync.SyncApi
import io.hiki.server.AccessCommandResult
import io.hiki.server.TestDevice
import io.hiki.server.accounts.Browser
import io.hiki.server.createBlock
import io.hiki.server.createPage
import io.hiki.server.workspaces.OrganizationWorkspaceCreation
import io.ktor.client.request.header
import io.ktor.client.request.setBody
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Moving and copying pages to another workspace (docs/move-across-workspaces.md, move-api.md) on a hosted server with two
 * workspaces of canaries ([HostedCanaryFixture]): the flows (move, undo, copy, copy's undo), **no escalation** (Full on
 * every page of the subtree, admins only move out of a shared workspace, never into someone else's personal workspace)
 * and **nothing leaks** (a hidden root, workspace or page reads byte for byte like a missing one; answers carry no
 * canary the caller may not see).
 */
class MoveLeakTest {
    private fun Browser.body(): JsonObject = Json.parseToJsonElement(lastBody).jsonObject

    private suspend fun Browser.newPage(workspaceId: String, title: String, parentId: PageId? = null, key: String = "a0", text: String? = null): PageId {
        val pageId = PageId.generate()
        val changes = listOfNotNull(createPage(pageId, title, parentId, key), text?.let { createBlock(BlockId.generate(), pageId, it) })
        assertEquals(HttpStatusCode.OK, push(workspaceId, TestDevice(), *changes.toTypedArray()).status, lastBody)
        return pageId
    }

    private suspend fun HostedCanaryFixture.targetWorkspace(): String {
        val created = workspaces.createForOrganization("u:${adminId.value}", OrgId(orgId), "Move target", OrgAccess.Closed)
        return (created as OrganizationWorkspaceCreation.Created).workspace.id
    }

    private fun previewBody(mode: String, roots: List<PageId>, target: String, parentId: PageId? = null): String =
        """{"mode":"$mode","roots":[${roots.joinToString(",") { "\"${it.value}\"" }}],"destination":{"workspaceId":"$target"${parentId?.let { ",\"parentId\":\"${it.value}\"" } ?: ""}}}"""

    private fun commitBody(token: String, mode: String, roots: List<PageId>, target: String, extra: String = ""): String =
        """{"planToken":"$token","mode":"$mode","roots":[${roots.joinToString(",") { "\"${it.value}\"" }}],"destination":{"workspaceId":"$target"}$extra}"""

    private fun movesPath(workspaceId: String) = "${SyncApi.WORKSPACE_PREFIX}/$workspaceId/moves"

    /** One operation of a fresh device, with a client's `Hiki-Ops-Version`; the response body. */
    private suspend fun Browser.pushWithOps(workspaceId: String, change: io.hiki.core.operations.Change, opsVersion: Int = io.hiki.core.operations.CoreProtocol.OPS_VERSION): String {
        request(HttpMethod.Post, SyncApi.workspaceOperationsPath(workspaceId)) {
            contentType(io.ktor.http.ContentType.Application.Json)
            header(io.hiki.core.operations.CoreProtocol.OPS_VERSION_HEADER, opsVersion.toString())
            setBody(
                io.hiki.core.operations.HikiJson.client.encodeToString(io.hiki.core.sync.PushRequest.serializer(), io.hiki.core.sync.PushRequest(listOf(TestDevice().operation(change)))),
            )
        }
        return lastBody
    }

    /** A socket `{"op"}` renaming [page] in [workspaceId], from a fresh device. */
    private fun lateEdit(workspaceId: String, page: PageId): String {
        val operation = TestDevice().operation(io.hiki.core.operations.Change.PageRename(page, "Late edit"))
        val json = io.hiki.core.operations.HikiJson.client.encodeToString(io.hiki.core.operations.Operation.serializer(), operation)
        return """{"op":{"workspaceId":"$workspaceId","operations":[$json]}}"""
    }

    private suspend fun Browser.targets(source: String, root: PageId) =
        request(HttpMethod.Get, "/api/v1/move-targets?from=$source&roots=${root.value}")

    @Test
    fun anAdminMovesASubtreeWithItsSharesAndUndoesIt() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val admin = fixture.admin
        val workspaceA = fixture.workspaceA
        val root = admin.newPage(workspaceA, "Reading list", text = "hello")
        val child = admin.newPage(workspaceA, "Chapter", parentId = root)
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Put, pageAccessPath(workspaceA, root, fixture.mariaId), """{"level":"edit"}""").status, admin.lastBody)
        val target = fixture.targetWorkspace()

        assertEquals(HttpStatusCode.OK, admin.targets(workspaceA, root).status, admin.lastBody)
        val targets = admin.body()
        assertTrue(targets["targets"]!!.jsonArray.any { it.jsonObject["workspaceId"]!!.jsonPrimitive.content == target }, admin.lastBody)
        assertNull(targets["moveUnavailable"]?.jsonPrimitive?.contentOrNullSafe())

        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, "${movesPath(workspaceA)}/preview", previewBody("move", listOf(root), target)).status, admin.lastBody)
        val preview = admin.body()
        assertTrue(preview["conflicts"]?.jsonArray.isNullOrEmpty(), admin.lastBody)
        assertEquals("2", preview["pageCount"]!!.jsonPrimitive.content)
        val token = preview["planToken"]!!.jsonPrimitive.content

        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, movesPath(workspaceA), commitBody(token, "move", listOf(root), target)).status, admin.lastBody)
        val result = admin.body()
        val moveId = result["moveId"]!!.jsonPrimitive.content
        assertEquals(root.value, result["rootIds"]!!.jsonArray.single().jsonPrimitive.content, "same ids (decision 1)")

        val source = fixture.open(workspaceA).service
        val moved = fixture.open(target).service
        assertTrue(source.pageFacts(listOf(root, child)).isEmpty(), "the rows left the source")
        assertEquals(setOf(root, child), moved.pageFacts(listOf(root, child)).keys)
        assertEquals(target, source.movedOut(root)?.first)
        assertEquals(AccessLevel.Edit, moved.accessSnapshot.tree.entries(root)[Subject.User(fixture.mariaId)], "Maria's share came along")
        assertEquals(HttpStatusCode.OK, admin.request(HttpMethod.Get, "/api/v1/pages/${root.value}/location").status, admin.lastBody)
        assertEquals(target, admin.body()["workspaceId"]!!.jsonPrimitive.content)

        // A late edit to the moved page in A: `moved` with the target for those who can view it there (Maria, whose
        // share came along), plain `notFound` for anyone else and for clients that don't know the reason.
        val rename = io.hiki.core.operations.Change.PageRename(root, "Late edit")
        assertTrue("\"moved\"" in fixture.maria.pushWithOps(workspaceA, rename) && target in fixture.maria.lastBody, fixture.maria.lastBody)
        assertTrue("\"moved\"" !in fixture.gina.pushWithOps(workspaceA, rename) && target !in fixture.gina.lastBody, fixture.gina.lastBody)
        assertTrue("\"moved\"" !in fixture.maria.pushWithOps(workspaceA, rename, opsVersion = 17) && target !in fixture.maria.lastBody, fixture.maria.lastBody)

        assertEquals(HttpStatusCode.OK, admin.request(HttpMethod.Post, "/api/v1/moves/$moveId/undo").status, admin.lastBody)
        assertEquals(setOf(root, child), source.pageFacts(listOf(root, child)).keys, "Undo moved it back")
        assertTrue(moved.pageFacts(listOf(root, child)).isEmpty())
        assertEquals(AccessLevel.Edit, source.accessSnapshot.tree.entries(root)[Subject.User(fixture.mariaId)], "and its share")
        // Someone else's undo, or a second one, is 404 / 409.
        assertEquals(HttpStatusCode.NotFound, fixture.maria.request(HttpMethod.Post, "/api/v1/moves/$moveId/undo").status)
    }

    @Test
    fun aMemberCopiesButCannotMoveOutOfASharedWorkspace() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val maria = fixture.maria
        val workspaceA = fixture.workspaceA
        val page = fixture.admin.newPage(workspaceA, "Team notes", text = "notes")
        val personal = maria.workspaceIds().first { it != workspaceA }

        assertEquals(HttpStatusCode.OK, maria.targets(workspaceA, page).status, maria.lastBody)
        val targets = maria.body()
        assertEquals("adminsOnlyMoveOut", targets["moveUnavailable"]!!.jsonPrimitive.content)
        assertTrue(targets["copyUnavailable"] == null || targets["copyUnavailable"]!!.jsonPrimitive.contentOrNullSafe() == null, maria.lastBody)
        assertTrue(targets["targets"]!!.jsonArray.any { it.jsonObject["workspaceId"]!!.jsonPrimitive.content == personal }, maria.lastBody)

        val refused = maria.json(HttpMethod.Post, "${movesPath(workspaceA)}/preview", previewBody("move", listOf(page), personal))
        assertEquals(HttpStatusCode.Forbidden, refused.status, maria.lastBody)
        assertTrue("adminsOnlyMoveOut" in maria.lastBody)

        assertEquals(HttpStatusCode.OK, maria.json(HttpMethod.Post, "${movesPath(workspaceA)}/preview", previewBody("copy", listOf(page), personal)).status, maria.lastBody)
        val token = maria.body()["planToken"]!!.jsonPrimitive.content
        assertEquals(HttpStatusCode.OK, maria.json(HttpMethod.Post, movesPath(workspaceA), commitBody(token, "copy", listOf(page), personal)).status, maria.lastBody)
        val result = maria.body()
        val copyRoot = PageId(result["rootIds"]!!.jsonArray.single().jsonPrimitive.content)
        assertNotEquals(page, copyRoot, "a copy has new ids")
        assertEquals("Team notes", fixture.open(personal).service.pageFacts(listOf(copyRoot))[copyRoot]?.first)
        assertTrue(page in fixture.open(workspaceA).service.pageFacts(listOf(page)), "the original stays")

        assertEquals(HttpStatusCode.OK, maria.request(HttpMethod.Post, "/api/v1/moves/${result["moveId"]!!.jsonPrimitive.content}/undo").status, maria.lastBody)
        assertEquals(true, fixture.open(personal).service.pageFacts(listOf(copyRoot))[copyRoot]?.second, "Undo trashes the copy")
    }

    /**
     * Decision 2: Full on the root **and every subpage**. A subpage the mover can't see and a visible subpage without
     * Full read the same (the same status and bytes), and nothing is copied either way.
     */
    @Test
    fun fullAccessOnEverySubpageIsNeededAndAHiddenSubpageReadsLikeAVisibleOne() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val maria = fixture.maria
        val workspaceA = fixture.workspaceA
        val service = fixture.open(workspaceA).service
        val adminKey = "u:${fixture.adminId.value}"
        val withHidden = fixture.admin.newPage(workspaceA, "Has a hidden subpage")
        val hidden = fixture.admin.newPage(workspaceA, "Hidden", parentId = withHidden)
        assertEquals(AccessCommandResult.Applied, service.applyAccessCommand(adminKey, AccessCommand.SetEntry(hidden, Subject.WorkspaceMembers, AccessLevel.None)))
        val withEditOnly = fixture.admin.newPage(workspaceA, "Has an edit-only subpage", key = "a1")
        val editOnly = fixture.admin.newPage(workspaceA, "Edit only", parentId = withEditOnly)
        assertEquals(AccessCommandResult.Applied, service.applyAccessCommand(adminKey, AccessCommand.SetEntry(editOnly, Subject.WorkspaceMembers, AccessLevel.Edit)))
        val personal = maria.workspaceIds().first { it != workspaceA }

        val hiddenTargets = maria.targets(workspaceA, withHidden).let { maria.lastBody }
        val editTargets = maria.targets(workspaceA, withEditOnly).let { maria.lastBody }
        assertTrue("needsFullAccess" in hiddenTargets, hiddenTargets)
        assertEquals(hiddenTargets.replace(withHidden.value, "ROOT"), editTargets.replace(withEditOnly.value, "ROOT"))

        val hiddenPreview = maria.json(HttpMethod.Post, "${movesPath(workspaceA)}/preview", previewBody("copy", listOf(withHidden), personal))
        val hiddenBody = maria.lastBody
        val editPreview = maria.json(HttpMethod.Post, "${movesPath(workspaceA)}/preview", previewBody("copy", listOf(withEditOnly), personal))
        assertEquals(HttpStatusCode.Forbidden, hiddenPreview.status, hiddenBody)
        assertEquals(hiddenPreview.status, editPreview.status)
        assertEquals(hiddenBody, maria.lastBody)
        assertTrue("Hidden" !in hiddenBody)

        // A forged commit (any token) is refused the same way and copies nothing.
        maria.json(HttpMethod.Post, movesPath(workspaceA), commitBody("forged", "copy", listOf(withHidden), personal))
        assertEquals(hiddenBody, maria.lastBody)
        val copied = fixture.workspaces.registry.withWorkspace(personal) { open -> open.service.liveTreeOrder().map { it.title } }
        val titles = (copied as io.hiki.server.workspaces.WorkspaceUse.Done).value
        assertTrue(titles.none { it == "Hidden" || it == "Has a hidden subpage" }, "$titles")
    }

    /** A hidden root, a workspace the caller isn't in, a page they can't see anywhere: 404 byte for byte like a missing one. */
    @Test
    fun hiddenAndMissingReadTheSameAndAnswersCarryNoCanaries() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val gina = fixture.gina
        val maria = fixture.maria
        val felix = fixture.felix
        val workspaceA = fixture.workspaceA
        val hidden = fixture.canaryWorkspace.hidden
        val missing = PageId.generate()

        gina.targets(workspaceA, hidden)
        val hiddenAnswer = gina.lastBody
        assertEquals(HttpStatusCode.NotFound, gina.targets(workspaceA, missing).status)
        assertEquals(hiddenAnswer, gina.lastBody)

        gina.request(HttpMethod.Get, "/api/v1/pages/${hidden.value}/location")
        val hiddenLocation = gina.lastBody
        assertEquals(HttpStatusCode.NotFound, gina.request(HttpMethod.Get, "/api/v1/pages/${missing.value}/location").status)
        assertEquals(hiddenLocation, gina.lastBody)

        // Felix isn't in A: its destinations, preview and commit read like a workspace that doesn't exist.
        val unknownWorkspace = "0190f0f0-0000-7000-8000-00000000beef"
        for (path in listOf("${movesPath(workspaceA)}/destinations")) {
            felix.request(HttpMethod.Get, path)
            val inA = felix.lastBody to felix.request(HttpMethod.Get, path).status
            felix.request(HttpMethod.Get, path.replace(workspaceA, unknownWorkspace))
            assertEquals(inA.first, felix.lastBody)
            assertEquals(HttpStatusCode.NotFound, inA.second)
        }
        val body = previewBody("copy", listOf(fixture.canaryWorkspace.shared), fixture.workspaceB)
        assertEquals(HttpStatusCode.NotFound, felix.json(HttpMethod.Post, "${movesPath(workspaceA)}/preview", body).status)
        val felixInA = felix.lastBody
        felix.json(HttpMethod.Post, "${movesPath(unknownWorkspace)}/preview", body)
        assertEquals(felixInA, felix.lastBody)

        // A guest of A isn't offered A as a destination (decision 10's targets: members only), and the targets of
        // others never name A's pages.
        assertEquals(HttpStatusCode.NotFound, gina.request(HttpMethod.Get, "${movesPath(workspaceA)}/destinations").status)

        // A member's destination list and preview carry only what she may see.
        val mariaOracle = fixture.oracleFor(fixture.mariaId)
        assertEquals(HttpStatusCode.OK, maria.request(HttpMethod.Get, "${movesPath(workspaceA)}/destinations").status, maria.lastBody)
        assertTrue(fixture.leaks(maria.lastBody, mariaOracle).isEmpty(), "destinations leak ${fixture.leaks(maria.lastBody, mariaOracle)}")
        val personal = maria.workspaceIds().first { it != workspaceA }
        for (root in listOf(fixture.canaryWorkspace.shared, hidden)) {
            maria.json(HttpMethod.Post, "${movesPath(workspaceA)}/preview", previewBody("copy", listOf(root), personal))
            assertTrue(fixture.leaks(maria.lastBody, mariaOracle).isEmpty(), "preview of $root leaks ${fixture.leaks(maria.lastBody, mariaOracle)}")
            maria.targets(workspaceA, root)
            assertTrue(fixture.leaks(maria.lastBody, mariaOracle).isEmpty(), "targets leak ${fixture.leaks(maria.lastBody, mariaOracle)}")
        }
    }

    /** Decision 10: never into someone else's personal workspace, even where a page there is shared with the mover. */
    @Test
    fun nobodyMovesIntoSomeoneElsesPersonalWorkspace() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val admin = fixture.admin
        val workspaceB = fixture.workspaceB
        assertEquals(HttpStatusCode.OK, fixture.felix.json(HttpMethod.Put, pageAccessPath(workspaceB, fixture.workspaceBPage, fixture.adminId), """{"level":"edit"}""").status, fixture.felix.lastBody)
        assertTrue(workspaceB in admin.workspaceIds(), "the admin is a guest of B now")
        val page = admin.newPage(fixture.workspaceA, "Mine")

        admin.targets(fixture.workspaceA, page)
        assertTrue(workspaceB !in admin.lastBody, admin.lastBody)
        val refused = admin.json(HttpMethod.Post, "${movesPath(fixture.workspaceA)}/preview", previewBody("move", listOf(page), workspaceB, fixture.workspaceBPage))
        assertEquals(HttpStatusCode.NotFound, refused.status, admin.lastBody)
        assertTrue(fixture.workspaceBCanaries.none { it in admin.lastBody })
    }

    /** Decision 4: "Agents allowed" is read by members, set by Admins only, and caps agents at once. */
    @Test
    fun theAgentsSwitchIsForAdmins() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val path = "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}/settings/agents"
        assertEquals(HttpStatusCode.OK, fixture.maria.request(HttpMethod.Get, path).status)
        assertEquals("""{"allowed":true}""", fixture.maria.lastBody)
        assertEquals(HttpStatusCode.Forbidden, fixture.maria.json(HttpMethod.Put, path, """{"allowed":false}""").status)
        assertEquals(HttpStatusCode.NotFound, fixture.gina.request(HttpMethod.Get, path).status)
        assertEquals(HttpStatusCode.NotFound, fixture.felix.request(HttpMethod.Get, path).status)
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Put, path, """{"allowed":false}""").status, fixture.admin.lastBody)
        assertEquals(false, fixture.open(fixture.workspaceA).service.accessSnapshot.tree.settings.agentsAllowed)
        assertEquals("""{"allowed":false}""", fixture.maria.request(HttpMethod.Get, path).let { fixture.maria.lastBody })
        assertNotNull(fixture.admin)
    }

    /** One feed of [device] after [cursor]: (body, the end line's cursor). */
    private suspend fun Browser.feedOf(workspaceId: String, device: String, cursor: String?): Pair<String, String> {
        val response = request(HttpMethod.Get, SyncApi.workspaceFeedPath(workspaceId) + (cursor?.let { "?${SyncApi.CURSOR_PARAMETER}=$it" } ?: "")) {
            headers.append(SyncApi.DEVICE_HEADER, device)
        }
        assertEquals(HttpStatusCode.OK, response.status, lastBody)
        val end = lastBody.lines().filter { it.isNotBlank() }.last()
        return lastBody to Json.parseToJsonElement(end).jsonObject["end"]!!.jsonObject["cursor"]!!.jsonPrimitive.content
    }

    /**
     * §2.5 / §2.8: when a move commits, the source's removal of the moved page names the target only for someone who
     * can view the page there (Maria, whose share came along); a guest of the source who saw it through its parent
     * (Gina) gets the plain removal and the plain `lost`, with nothing about the target.
     */
    @Test
    fun theRemovalAndTheSocketNoticeNameTheTargetOnlyForThoseWhoCanViewItThere() = testApplication {
        val app = this
        val fixture = HostedCanaryFixture.build(this)
        val admin = fixture.admin
        val workspaceA = fixture.workspaceA
        val page = admin.newPage(workspaceA, "Moving out", parentId = fixture.canaryWorkspace.shared, text = "hello")
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Put, pageAccessPath(workspaceA, page, fixture.mariaId), """{"level":"view"}""").status, admin.lastBody)
        val target = fixture.targetWorkspace()
        val mariaDevice = PageId.generate().value
        val ginaDevice = PageId.generate().value
        val mariaCursor = fixture.maria.feedOf(workspaceA, mariaDevice, null).let { (body, cursor) -> assertTrue(page.value in body); cursor }
        val ginaCursor = fixture.gina.feedOf(workspaceA, ginaDevice, null).let { (body, cursor) -> assertTrue(page.value in body, "Gina sees it through its parent"); cursor }

        val open = """{"open":{"workspaceId":"$workspaceA","pageId":"${page.value}"}}"""
        var mariaNotice: String? = null
        var ginaNotice: String? = null
        var mariaAck: String? = null
        var ginaAck: String? = null
        app.socketAs(fixture.maria) {
            send(Frame.Text(open))
            assertTrue(nextText()!!.startsWith("{\"opened\""))
            // Following the workspace too, so the socket still takes `{"op"}` for it after the page has gone.
            send(Frame.Text("""{"subscribe":{"workspaces":["$workspaceA"]}}"""))
            app.socketAs(fixture.gina) {
                send(Frame.Text(open))
                assertTrue(nextText()!!.startsWith("{\"opened\""))
                assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, "${movesPath(workspaceA)}/preview", previewBody("move", listOf(page), target)).status, admin.lastBody)
                val token = admin.body()["planToken"]!!.jsonPrimitive.content
                assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, movesPath(workspaceA), commitBody(token, "move", listOf(page), target)).status, admin.lastBody)
                ginaNotice = textsWithin(1_500.milliseconds).firstOrNull { "\"access\"" in it }
                // A late edit over the socket (RTC R3 `{"op"}`) reads like the HTTP push's (§2.6): plain `notFound`.
                send(Frame.Text(lateEdit(workspaceA, page)))
                ginaAck = textsWithin(1_500.milliseconds).firstOrNull { "\"ack\"" in it }
            }
            mariaNotice = textsWithin(1_500.milliseconds).firstOrNull { "\"access\"" in it }
            // …and `moved` with the target for Maria, who can view it there.
            send(Frame.Text(lateEdit(workspaceA, page)))
            mariaAck = textsWithin(1_500.milliseconds).firstOrNull { "\"ack\"" in it }
        }
        assertTrue(mariaAck != null && "\"moved\"" in mariaAck!! && target in mariaAck!!, mariaAck)
        assertTrue(ginaAck != null && "\"notFound\"" in ginaAck!! && "\"moved\"" !in ginaAck!! && target !in ginaAck!!, ginaAck)
        assertEquals("""{"access":{"workspaceId":"$workspaceA","pageId":"${page.value}","status":"lost","targetWorkspaceId":"$target"}}""", mariaNotice)
        assertEquals("""{"access":{"workspaceId":"$workspaceA","pageId":"${page.value}","status":"lost"}}""", ginaNotice)

        val pageScope = """{"kind":"page","id":"${page.value}"}"""
        val mariaFeed = fixture.maria.feedOf(workspaceA, mariaDevice, mariaCursor).first
        assertTrue("""{"remove":{"scope":$pageScope,"targetWorkspaceId":"$target"}}""" in mariaFeed, mariaFeed)
        val ginaFeed = fixture.gina.feedOf(workspaceA, ginaDevice, ginaCursor).first
        assertTrue("""{"remove":{"scope":$pageScope}}""" in ginaFeed, ginaFeed)
        assertTrue(target !in ginaFeed && target !in ginaNotice!!, "nothing about the target reaches Gina")
        // Old clients decode the lines as before (the field is ignored, no new line kind).
        for (line in mariaFeed.lines().filter { it.isNotBlank() }) io.hiki.core.operations.HikiJson.client.decodeFromString(io.hiki.core.sync.FeedLine.serializer(), line)
    }

    /** §5.3: moves (10) and previews (60) a minute per user; then 429 with `Retry-After`, before any body is read. */
    @Test
    fun movesAndPreviewsAreRateLimitedPerUser() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val admin = fixture.admin
        val path = movesPath(fixture.workspaceA)
        repeat(10) { assertNotEquals(HttpStatusCode.TooManyRequests, admin.json(HttpMethod.Post, path, "{}").status, admin.lastBody) }
        val refused = admin.json(HttpMethod.Post, path, "{}")
        assertEquals(HttpStatusCode.TooManyRequests, refused.status, admin.lastBody)
        assertTrue((refused.headers[io.ktor.http.HttpHeaders.RetryAfter]?.toLongOrNull() ?: 0) >= 1)
        assertEquals("rateLimited", admin.body()["error"]!!.jsonPrimitive.content)
        // Per user: Maria still moves.
        assertNotEquals(HttpStatusCode.TooManyRequests, fixture.maria.json(HttpMethod.Post, movesPath(fixture.workspaceA), "{}").status)
        repeat(60) { assertNotEquals(HttpStatusCode.TooManyRequests, admin.json(HttpMethod.Post, "$path/preview", "{}").status, admin.lastBody) }
        assertEquals(HttpStatusCode.TooManyRequests, admin.json(HttpMethod.Post, "$path/preview", "{}").status)
    }
}

private fun kotlinx.serialization.json.JsonPrimitive.contentOrNullSafe(): String? = if (this is kotlinx.serialization.json.JsonNull) null else content
