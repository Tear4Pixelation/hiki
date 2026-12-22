package io.hiki.server.security

import io.hiki.core.model.PageId
import io.hiki.core.model.TypeId
import io.hiki.core.operations.Change
import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.Operation
import io.hiki.core.sync.PushRequest
import io.hiki.core.sync.PushResponse
import io.hiki.core.sync.PushResult
import io.hiki.server.SyncService
import io.hiki.server.WorkspacesKey
import io.ktor.http.HttpHeaders
import io.hiki.core.sync.SyncApi
import io.hiki.core.sync.SyncErrors
import io.hiki.server.TestDevice
import io.hiki.server.accounts.Actor
import io.hiki.server.accounts.Browser
import io.hiki.server.accounts.HostedServer
import io.hiki.server.accounts.browser
import io.hiki.server.accounts.firstAdminThroughSetup
import io.hiki.server.createPage
import io.hiki.server.workspaces.StorageQuotas
import io.hiki.server.workspaces.StorageQuotasKey
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/**
 * A35's storage quota (deploy.md D2), on JVM and linuxX64: a full workspace refuses growing pushes and icon uploads with
 * 413 `quotaExceeded` and a constant body (no size: members may not see everything) but still takes deletes, up to a
 * grace above the quota; a server admin sees usage, sets the default and each workspace's own quota (or No limit) in
 * `/admin/storage`, and can turn storage limits off.
 */
class StorageQuotaTest {
    private val device = TestDevice()

    private fun hostedTest(body: suspend ApplicationTestBuilder.(StorageQuotas, Browser, String) -> Unit) = testApplication {
        val server = HostedServer()
        server.install(this)
        startApplication()
        val admin = browser()
        firstAdminThroughSetup(server, admin)
        assertEquals(HttpStatusCode.OK, admin.request(HttpMethod.Get, SyncApi.WORKSPACES_PATH).status, admin.lastBody)
        val workspaceId = Json.parseToJsonElement(admin.lastBody).jsonObject["workspaces"]!!.jsonArray.first().jsonObject["id"]!!.jsonPrimitive.content
        body(application.attributes[StorageQuotasKey], admin, workspaceId)
    }

    private suspend fun Browser.pushPage(workspaceId: String, empty: Boolean = false): HttpResponse =
        request(HttpMethod.Post, SyncApi.workspaceOperationsPath(workspaceId)) {
            contentType(ContentType.Application.Json)
            val operations = if (empty) emptyList() else listOf(device.operation(createPage()))
            setBody(HikiJson.client.encodeToString(PushRequest.serializer(), PushRequest(operations)))
        }

    /** Pushes [operations]; a refused push gives their device sequences back, so the next push follows on. */
    private suspend fun Browser.push(workspaceId: String, vararg operations: Operation): HttpResponse {
        val response = request(HttpMethod.Post, SyncApi.workspaceOperationsPath(workspaceId)) {
            contentType(ContentType.Application.Json)
            setBody(HikiJson.client.encodeToString(PushRequest.serializer(), PushRequest(operations.toList())))
        }
        if (response.status != HttpStatusCode.OK) device.nextDeviceSequence -= operations.size
        return response
    }

    private fun Browser.assertAccepted(response: HttpResponse) {
        assertEquals(HttpStatusCode.OK, response.status, lastBody)
        val results = HikiJson.client.decodeFromString(PushResponse.serializer(), lastBody).results
        assertTrue(results.isNotEmpty() && results.all { it is PushResult.Accepted }, lastBody)
    }

    private suspend fun ApplicationTestBuilder.openService(workspaceId: String): SyncService =
        application.attributes[WorkspacesKey].registry.openOrNull(workspaceId)!!.service

    private fun assertQuotaExceeded(response: HttpResponse, body: String) {
        assertEquals(HttpStatusCode.PayloadTooLarge, response.status, body)
        val fields = Json.parseToJsonElement(body).jsonObject
        assertEquals(SyncErrors.QUOTA_EXCEEDED, fields["error"]?.jsonPrimitive?.content)
        assertEquals(setOf("error", "serverOpsVersion"), fields.keys, "no size, no quota, no workspace detail: $body")
    }

    @Test
    fun aFullWorkspaceRefusesPushesAndUploadsUntilTheQuotaIsRaised() = hostedTest { quotas, admin, workspaceId ->
        assertEquals(1_000_000_000, quotas.defaultQuota(), "A35: 1 GB")
        assertEquals(HttpStatusCode.OK, admin.pushPage(workspaceId).status, admin.lastBody)
        quotas.setDefaultQuota(1, Actor.System)
        assertQuotaExceeded(admin.pushPage(workspaceId), admin.lastBody)
        assertEquals(HttpStatusCode.OK, admin.pushPage(workspaceId, empty = true).status, "an empty push changes nothing and is answered")
        val upload = admin.request(HttpMethod.Put, SyncApi.workspacePath(workspaceId) + "/icon") {
            contentType(ContentType.Image.PNG)
            setBody(ByteArray(64))
        }
        assertQuotaExceeded(upload, admin.lastBody)
        // The workspace's own quota wins over the default: 0 is no quota.
        assertTrue(quotas.setQuota(workspaceId, 0, Actor.System))
        assertEquals(HttpStatusCode.OK, admin.pushPage(workspaceId).status, admin.lastBody)
        assertTrue(quotas.setQuota(workspaceId, null, Actor.System))
        assertQuotaExceeded(admin.pushPage(workspaceId), admin.lastBody)
        assertFalse(quotas.setQuota("01933b6e-0000-7000-8000-00000000dead", 5, Actor.System), "unknown workspace")
        // A workspace the caller isn't listed for answers 404 before any quota is looked at.
        val foreign = admin.request(HttpMethod.Post, SyncApi.workspaceOperationsPath("01933b6e-0000-7000-8000-00000000dead")) {
            contentType(ContentType.Application.Json)
            setBody("""{"operations":[]}""")
        }
        assertEquals(HttpStatusCode.NotFound, foreign.status)
    }

    @Test
    fun usageCountsUsedPagesAndTheIcon() = hostedTest { quotas, admin, workspaceId ->
        val before = quotas.usageOf(workspaceId)
        assertTrue(before > 0, "a workspace file takes some space: $before")
        repeat(3) { assertEquals(HttpStatusCode.OK, admin.pushPage(workspaceId).status, admin.lastBody) }
        assertTrue(quotas.usageOf(workspaceId) >= before)
    }

    @Test
    fun theAdminPanelShowsUsageAndSetsBothQuotas() = hostedTest { quotas, admin, workspaceId ->
        assertEquals(HttpStatusCode.OK, admin.get("/admin/storage").status, admin.lastBody)
        assertTrue("Default quota per workspace" in admin.lastBody)
        assertTrue(" of 1 GB" in admin.lastBody, "usage of the quota per workspace")
        val token = admin.csrf
        assertEquals(303, admin.post("/admin/workspaces/$workspaceId/quota", mapOf("value" to "5000000000"), csrf = token).status.value, admin.lastBody)
        admin.get("/admin/storage")
        assertTrue(" of 5 GB" in admin.lastBody, admin.lastBody)
        assertEquals(303, admin.post("/admin/settings", mapOf("key" to "defaultQuota", "value" to "250000000"), csrf = token).status.value, admin.lastBody)
        assertEquals(250_000_000, quotas.defaultQuota())
        assertEquals(303, admin.post("/admin/workspaces/$workspaceId/quota", mapOf("value" to "default"), csrf = token).status.value)
        assertEquals(250_000_000, quotas.quotaOf(workspaceId))
        // Refused input: a negative or absurd number, an unknown workspace.
        assertEquals(HttpStatusCode.BadRequest, admin.post("/admin/workspaces/$workspaceId/quota", mapOf("value" to "-1"), csrf = token).status)
        assertEquals(HttpStatusCode.BadRequest, admin.post("/admin/settings", mapOf("key" to "defaultQuota", "value" to "lots"), csrf = token).status)
        assertEquals(HttpStatusCode.NotFound, admin.post("/admin/workspaces/01933b6e-0000-7000-8000-00000000dead/quota", mapOf("value" to "default"), csrf = token).status)
        assertEquals(HttpStatusCode.Forbidden, admin.post("/admin/workspaces/$workspaceId/quota", mapOf("value" to "0"), csrf = "forged").status)
    }

    @Test
    fun aFullWorkspaceStillTakesDeletesButNothingThatGrowsIt() = hostedTest { quotas, admin, workspaceId ->
        val kept = PageId.generate()
        val doomed = PageId.generate()
        val alsoDoomed = PageId.generate()
        admin.assertAccepted(
            admin.push(workspaceId, device.operation(createPage(kept)), device.operation(createPage(doomed, key = "a1")), device.operation(createPage(alsoDoomed, key = "a2"))),
        )
        quotas.setDefaultQuota(1, Actor.System)
        assertEquals(StorageQuotas.QuotaState.Full, quotas.stateOf(openService(workspaceId)))
        // Growing: a new page, a rename (a new value, even a shorter one).
        assertQuotaExceeded(admin.push(workspaceId, device.operation(createPage())), admin.lastBody)
        assertQuotaExceeded(admin.push(workspaceId, device.operation(Change.PageRename(kept, "K"))), admin.lastBody)
        // A push mixing a delete with a growing operation, or one operation mixing both, is refused as a whole.
        assertQuotaExceeded(admin.push(workspaceId, device.operation(Change.PageDelete(doomed)), device.operation(createPage())), admin.lastBody)
        assertQuotaExceeded(admin.push(workspaceId, device.operation(Change.PageDelete(doomed), createPage())), admin.lastBody)
        // Deletes alone pass, several at once too; so does clearing a type's icon (the writer judges the type).
        admin.assertAccepted(admin.push(workspaceId, device.operation(Change.PageDelete(doomed))))
        admin.assertAccepted(admin.push(workspaceId, device.operation(Change.PageDelete(alsoDoomed)), device.operation(Change.PageDelete(kept))))
        assertEquals(HttpStatusCode.OK, admin.push(workspaceId, device.operation(Change.TypeSetIcon(TypeId.generate(), null))).status, admin.lastBody)
        // A restore brings content back: growth, refused.
        assertQuotaExceeded(admin.push(workspaceId, device.operation(Change.PageRestore(kept))), admin.lastBody)
        // Uploads stay refused while full.
        val upload = admin.request(HttpMethod.Put, SyncApi.workspacePath(workspaceId) + "/icon") {
            contentType(ContentType.Image.PNG)
            setBody(ByteArray(64))
        }
        assertQuotaExceeded(upload, admin.lastBody)
        // Past the grace above the quota even deletes are refused, with the same constant body.
        quotas.minimumGraceBytes = 0
        assertEquals(StorageQuotas.QuotaState.OverGrace, quotas.stateOf(openService(workspaceId)))
        assertQuotaExceeded(admin.push(workspaceId, device.operation(Change.PageDelete(kept))), admin.lastBody)
    }

    @Test
    fun theGraceIsOnePercentAndAtLeastAMegabyte() {
        assertEquals(10_000_000, StorageQuotas.graceOf(1_000_000_000))
        assertEquals(StorageQuotas.MINIMUM_GRACE_BYTES, StorageQuotas.graceOf(5_000_000))
        assertEquals(0, StorageQuotas.graceOf(0, minimum = 0))
    }

    @Test
    fun withLimitsOffNothingIsRefusedForSize() = hostedTest { quotas, admin, workspaceId ->
        quotas.setDefaultQuota(1, Actor.System)
        assertQuotaExceeded(admin.push(workspaceId, device.operation(createPage())), admin.lastBody)
        quotas.setLimitsOn(false, Actor.System)
        assertFalse(quotas.limitsOn())
        assertEquals(StorageQuotas.QuotaState.Room, quotas.stateOf(openService(workspaceId)))
        admin.assertAccepted(admin.push(workspaceId, device.operation(createPage())))
        val upload = admin.request(HttpMethod.Put, SyncApi.workspacePath(workspaceId) + "/icon") {
            contentType(ContentType.Image.PNG)
            setBody(ByteArray(64))
        }
        assertNotEquals(HttpStatusCode.PayloadTooLarge, upload.status, "not a PNG, but not refused for size: ${admin.lastBody}")
        assertTrue(quotas.usageOf(workspaceId) > 0, "usage is still measured")
        quotas.setLimitsOn(true, Actor.System)
        assertQuotaExceeded(admin.push(workspaceId, device.operation(createPage())), admin.lastBody)
        // A workspace's own "No limit" (0) frees it alone while limits are on.
        assertTrue(quotas.setQuota(workspaceId, 0, Actor.System))
        admin.assertAccepted(admin.push(workspaceId, device.operation(createPage())))
    }

    @Test
    fun theStorageLimitSwitchIsAnUndoableSetting() = hostedTest { quotas, admin, workspaceId ->
        admin.get("/admin/storage")
        assertTrue("Storage limits" in admin.lastBody, admin.lastBody)
        val token = admin.csrf
        val off = admin.post("/admin/settings", mapOf("key" to "storageLimits", "value" to "false"), csrf = token)
        assertEquals(303, off.status.value, admin.lastBody)
        assertFalse(quotas.limitsOn())
        val saved = off.headers[HttpHeaders.Location].orEmpty()
        assertTrue("undoKey=storageLimits" in saved && "undoValue=true" in saved, "the snackbar offers Undo: $saved")
        admin.get("/admin/storage")
        assertTrue("Off: no workspace is refused for its size" in admin.lastBody, admin.lastBody)
        assertFalse(" of 1 GB" in admin.lastBody, "no quota is shown against usage while limits are off")
        assertEquals(303, admin.post("/admin/settings", mapOf("key" to "storageLimits", "value" to "true"), csrf = token).status.value)
        assertTrue(quotas.limitsOn())
        assertEquals(HttpStatusCode.BadRequest, admin.post("/admin/settings", mapOf("key" to "storageLimits", "value" to "maybe"), csrf = token).status)
        assertEquals(HttpStatusCode.Forbidden, admin.post("/admin/settings", mapOf("key" to "storageLimits", "value" to "false"), csrf = "forged").status)
        assertTrue(quotas.limitsOn())
        // A workspace's own "No limit" shows on its row.
        assertEquals(303, admin.post("/admin/workspaces/$workspaceId/quota", mapOf("value" to "0"), csrf = token).status.value)
        admin.get("/admin/storage")
        assertTrue(" · no limit" in admin.lastBody, admin.lastBody)
    }
}
