package io.hiki.server.access

import io.hiki.core.comments.CommentAuthorRef
import io.hiki.core.iterations.IterationId
import io.hiki.core.iterations.IterationKind
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.model.PageIterationRow
import io.hiki.core.model.newUuidV7
import io.hiki.core.operations.Change
import io.hiki.core.sync.SyncApi
import io.hiki.server.SyncService
import io.hiki.server.TestDevice
import io.hiki.core.access.OrgAccess
import io.hiki.core.access.OrgId
import io.hiki.server.createBlock
import io.hiki.server.createPage
import io.hiki.server.iterations.IterationStore
import io.hiki.server.workspaces.OrganizationWorkspaceCreation
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * docs/iterations.md §14: iterations move across workspaces with their page (same ids, snapshots and times, "Moved
 * from"), come back with an Undo, and a copy brings copies with new ids whose snapshots name the copied page.
 */
class MoveIterationsTest {
    private val movesBody = { mode: String, roots: List<PageId>, target: String ->
        """{"mode":"$mode","roots":[${roots.joinToString(",") { "\"${it.value}\"" }}],"destination":{"workspaceId":"$target"}}"""
    }

    private suspend fun HostedCanaryFixture.targetWorkspace(): String {
        val created = workspaces.createForOrganization("u:${adminId.value}", OrgId(orgId), "Move target", OrgAccess.Closed)
        return (created as OrganizationWorkspaceCreation.Created).workspace.id
    }

    private suspend fun SyncService.iterationsOf(pageId: PageId): List<PageIterationRow> =
        readState { view, _ -> view.pageIterationsOfPage(pageId).filter { !it.deleted } }

    private suspend fun SyncService.textOf(row: PageIterationRow): String? =
        readState { _, executor -> IterationStore(executor).snapshot(row) }?.blocks?.joinToString { it.text }

    private suspend fun HostedCanaryFixture.moveOrCopy(mode: String, source: String, root: PageId, target: String): Pair<String, PageId> {
        val path = "${SyncApi.WORKSPACE_PREFIX}/$source/moves"
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, "$path/preview", movesBody(mode, listOf(root), target)).status, admin.lastBody)
        val token = Json.parseToJsonElement(admin.lastBody).jsonObject["planToken"]!!.jsonPrimitive.content
        val commit = movesBody(mode, listOf(root), target).replaceFirst("{", "{\"planToken\":\"$token\",")
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, path, commit).status, admin.lastBody)
        val result = Json.parseToJsonElement(admin.lastBody).jsonObject
        return result["moveId"]!!.jsonPrimitive.content to PageId(result["rootIds"]!!.jsonArray.single().jsonPrimitive.content)
    }

    @Test
    fun iterationsMoveWithTheirPageAndComeBackWithUndo() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspaceA = fixture.workspaceA
        val root = PageId.generate()
        val block = BlockId.generate()
        val device = TestDevice()
        assertEquals(HttpStatusCode.OK, fixture.admin.push(workspaceA, device, createPage(root, "Plans"), createBlock(block, root, "Leave at nine")).status, fixture.admin.lastBody)
        val author = CommentAuthorRef.Person(fixture.adminId.value)
        val first = IterationId(newUuidV7())
        assertEquals(HttpStatusCode.OK, fixture.admin.push(workspaceA, device, Change.PageSaveIteration(root, first, "First draft", author)).status, fixture.admin.lastBody)
        assertEquals(HttpStatusCode.OK, fixture.admin.push(workspaceA, device, Change.BlockEditText(block, "Leave at ten", fixture.open(workspaceA).service.readState { view, _ -> view.block(block)!!.textVersion })).status, fixture.admin.lastBody)
        val second = IterationId(newUuidV7())
        assertEquals(HttpStatusCode.OK, fixture.admin.push(workspaceA, device, Change.PageSaveIteration(root, second, "Before restoring", author, IterationKind.BeforeRestore)).status, fixture.admin.lastBody)
        val source = fixture.open(workspaceA).service
        val createdAt = source.iterationsOf(root).associate { it.id to it.createdAt }
        val target = fixture.targetWorkspace()

        val (moveId, movedRoot) = fixture.moveOrCopy("move", workspaceA, root, target)
        assertEquals(root, movedRoot)
        val moved = fixture.open(target).service
        val there = moved.iterationsOf(root).associateBy { it.id }
        assertEquals(setOf(first, second), there.keys, "same ids")
        assertEquals("Leave at nine", moved.textOf(there.getValue(first)))
        assertEquals("Leave at ten", moved.textOf(there.getValue(second)))
        assertEquals(createdAt, there.mapValues { it.value.createdAt }, "original times")
        assertEquals(IterationKind.BeforeRestore, there.getValue(second).kind)
        assertTrue(there.values.all { it.captured && it.movedFrom != null }, "$there")
        assertTrue(source.iterationsOf(root).isEmpty(), "they left the source")

        assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Post, "/api/v1/moves/$moveId/undo").status, fixture.admin.lastBody)
        val back = source.iterationsOf(root).associateBy { it.id }
        assertEquals(setOf(first, second), back.keys, "Undo brought them back")
        assertEquals("Leave at nine", source.textOf(back.getValue(first)))
    }

    /** The target's quota counts the iterations a move brings (their stored bytes), not only the pages. */
    @Test
    fun aMovesQuotaCheckCountsItsIterations() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspaceA = fixture.workspaceA
        val root = PageId.generate()
        val block = BlockId.generate()
        val device = TestDevice()
        val random = kotlin.random.Random(11)
        fun text() = buildString { repeat(50_000) { append('a' + random.nextInt(26)) } }
        assertEquals(HttpStatusCode.OK, fixture.admin.push(workspaceA, device, createPage(root, "Big"), createBlock(block, root, text())).status, fixture.admin.lastBody)
        val source = fixture.open(workspaceA).service
        val author = CommentAuthorRef.Person(fixture.adminId.value)
        repeat(8) { index ->
            assertEquals(HttpStatusCode.OK, fixture.admin.push(workspaceA, device, Change.PageSaveIteration(root, IterationId(newUuidV7()), "Version $index", author)).status)
            val version = source.readState { view, _ -> view.block(block)!!.textVersion }
            assertEquals(HttpStatusCode.OK, fixture.admin.push(workspaceA, device, Change.BlockEditText(block, text(), version)).status)
        }
        val carried = source.iterationsOf(root).sumOf { it.uniqueBytes }
        assertTrue(carried > 200_000, "the iterations hold $carried bytes")
        val target = fixture.targetWorkspace()
        val quotas = application.attributes[io.hiki.server.workspaces.StorageQuotasKey]
        val usage = quotas.usageOf(fixture.open(target).service)
        val path = "${SyncApi.WORKSPACE_PREFIX}/$workspaceA/moves"
        suspend fun commit(): HttpStatusCode {
            assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Post, "$path/preview", movesBody("move", listOf(root), target)).status, fixture.admin.lastBody)
            val token = Json.parseToJsonElement(fixture.admin.lastBody).jsonObject["planToken"]!!.jsonPrimitive.content
            return fixture.admin.json(HttpMethod.Post, path, movesBody("move", listOf(root), target).replaceFirst("{", "{\"planToken\":\"$token\",")).status
        }

        // The preview's figure is what the quota check counts: page text and iterations.
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Post, "$path/preview", movesBody("move", listOf(root), target)).status, fixture.admin.lastBody)
        val previewBytes = Json.parseToJsonElement(fixture.admin.lastBody).jsonObject["bytes"]!!.jsonPrimitive.content.toLong()
        assertTrue(previewBytes >= carried + 50_000, "the preview says $previewBytes, iterations alone are $carried")

        // Room for the page but not for its iterations: refused, nothing moved.
        quotas.setQuota(target, usage + 150_000, io.hiki.server.accounts.Actor.System)
        assertEquals(HttpStatusCode.PayloadTooLarge, commit(), fixture.admin.lastBody)
        assertEquals(8, source.iterationsOf(root).size)
        // Room for both: the move goes through, iterations and all.
        quotas.setQuota(target, usage + 150_000 + carried * 2, io.hiki.server.accounts.Actor.System)
        assertEquals(HttpStatusCode.OK, commit(), fixture.admin.lastBody)
        assertEquals(8, fixture.open(target).service.iterationsOf(root).size)
    }

    @Test
    fun aCopyBringsCopiesWithNewIds() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspaceA = fixture.workspaceA
        val root = PageId.generate()
        val block = BlockId.generate()
        val device = TestDevice()
        assertEquals(HttpStatusCode.OK, fixture.admin.push(workspaceA, device, createPage(root, "Plans"), createBlock(block, root, "Leave at nine")).status, fixture.admin.lastBody)
        val saved = IterationId(newUuidV7())
        assertEquals(HttpStatusCode.OK, fixture.admin.push(workspaceA, device, Change.PageSaveIteration(root, saved, "First draft", CommentAuthorRef.Person(fixture.adminId.value))).status, fixture.admin.lastBody)
        val target = fixture.targetWorkspace()

        val (_, copyRoot) = fixture.moveOrCopy("copy", workspaceA, root, target)
        assertNotEquals(root, copyRoot)
        val copied = fixture.open(target).service
        val copy = copied.iterationsOf(copyRoot).single()
        assertNotEquals(saved, copy.id)
        assertEquals("First draft", copy.message)
        val snapshot = assertNotNull(copied.readState { _, executor -> IterationStore(executor).snapshot(copy) })
        assertEquals(copyRoot, snapshot.pageId)
        assertNotEquals(block, snapshot.blocks.single().id, "the copy's block ids")
        assertEquals(listOf(saved), fixture.open(workspaceA).service.iterationsOf(root).map { it.id }, "the original stays")
    }
}
