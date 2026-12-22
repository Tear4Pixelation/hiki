package io.hiki.server.access

import io.hiki.core.accounts.WorkspaceStorage
import io.hiki.core.operations.HikiJson
import io.hiki.core.sync.SyncApi
import io.hiki.server.accounts.Actor
import io.hiki.server.workspaces.StorageQuotasKey
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * `GET /api/v1/w/{id}/storage` (ui-storage.md, the details dialog's Storage row): a workspace's size tells how much
 * content exists, so only callers who see all of it get the numbers — its Admins (Full everywhere, never restricted)
 * and server admins. A member gets 403 and a guest or an outsider 404, with no size, quota or switch in the body.
 */
class WorkspaceStorageLeakTest {
    private fun storageOf(body: String): WorkspaceStorage = HikiJson.client.decodeFromString(WorkspaceStorage.serializer(), body)

    /** The refusal names nothing about storage: only the error fields every refusal has. */
    private fun assertNoNumbers(body: String, who: String) {
        val fields = Json.parseToJsonElement(body).jsonObject.keys
        assertTrue(fields.none { it in setOf("usedBytes", "quotaBytes", "limitsOn") }, "$who got storage fields: $body")
        assertFalse("Bytes" in body || "limitsOn" in body, "$who: $body")
    }

    @Test
    fun onlyAdminsAndServerAdminsGetUsageAndQuota() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val quotas = application.attributes[StorageQuotasKey]
        val pathA = SyncApi.workspaceStoragePath(fixture.workspaceA)
        val pathB = SyncApi.workspaceStoragePath(fixture.workspaceB)

        // A's owner (a workspace Admin and a server admin): usage against the 1 GB default.
        assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Get, pathA).status, fixture.admin.lastBody)
        val ofA = storageOf(fixture.admin.lastBody)
        assertTrue(ofA.usedBytes > 0 && ofA.quotaBytes == 1_000_000_000L && ofA.limitsOn, fixture.admin.lastBody)
        // B's owner, a workspace Admin who isn't a server admin.
        assertEquals(HttpStatusCode.OK, fixture.felix.request(HttpMethod.Get, pathB).status, fixture.felix.lastBody)

        // Maria, an editor of A (a member who may be restricted): 403 and no numbers.
        assertEquals(HttpStatusCode.Forbidden, fixture.maria.request(HttpMethod.Get, pathA).status, fixture.maria.lastBody)
        assertNoNumbers(fixture.maria.lastBody, "a member")
        // Gina, a guest of A: 404, as for anything the workspace doesn't list her for.
        assertEquals(HttpStatusCode.NotFound, fixture.gina.request(HttpMethod.Get, pathA).status, fixture.gina.lastBody)
        assertNoNumbers(fixture.gina.lastBody, "a guest")
        // Outsiders, a server admin included: 404 (the panel is where a server admin sees every workspace).
        assertEquals(HttpStatusCode.NotFound, fixture.felix.request(HttpMethod.Get, pathA).status, fixture.felix.lastBody)
        assertNoNumbers(fixture.felix.lastBody, "an outsider")
        assertEquals(HttpStatusCode.NotFound, fixture.admin.request(HttpMethod.Get, pathB).status, fixture.admin.lastBody)
        assertNoNumbers(fixture.admin.lastBody, "a server admin outside B")

        // M9.7: a person's account holds no server role (the admin account runs the server and never uses the API): the
        // organization's Owner with only a page of B shared with them gets no numbers of B.
        val added = fixture.felix.json(HttpMethod.Put, pageAccessPath(fixture.workspaceB, fixture.workspaceBPage, fixture.adminId), """{"level":"view"}""")
        assertEquals(HttpStatusCode.OK, added.status, fixture.felix.lastBody)
        assertTrue(fixture.admin.request(HttpMethod.Get, pathB).status != HttpStatusCode.OK, fixture.admin.lastBody)
        assertNoNumbers(fixture.admin.lastBody, "an Owner with a page of B")
        // ...while a viewer who isn't one doesn't.
        val felixJoins = fixture.admin.json(HttpMethod.Post, SyncApi.workspaceMembersPath(fixture.workspaceA), """{"username":"felix","role":"viewer"}""")
        assertEquals(HttpStatusCode.OK, felixJoins.status, fixture.admin.lastBody)
        assertEquals(HttpStatusCode.Forbidden, fixture.felix.request(HttpMethod.Get, pathA).status, fixture.felix.lastBody)
        assertNoNumbers(fixture.felix.lastBody, "a viewer")

        // A's own No limit: quota 0 with limits on; limits off: quota 0, usage alone.
        assertTrue(quotas.setQuota(fixture.workspaceA, 0, Actor.System))
        fixture.admin.request(HttpMethod.Get, pathA)
        assertEquals(WorkspaceStorage(storageOf(fixture.admin.lastBody).usedBytes, 0, limitsOn = true), storageOf(fixture.admin.lastBody))
        assertTrue(quotas.setQuota(fixture.workspaceA, 5_000_000_000, Actor.System))
        quotas.setLimitsOn(false, Actor.System)
        fixture.admin.request(HttpMethod.Get, pathA)
        assertEquals(WorkspaceStorage(storageOf(fixture.admin.lastBody).usedBytes, 0, limitsOn = false), storageOf(fixture.admin.lastBody))
        quotas.setLimitsOn(true, Actor.System)
        fixture.admin.request(HttpMethod.Get, pathA)
        assertEquals(5_000_000_000, storageOf(fixture.admin.lastBody).quotaBytes)
    }
}
