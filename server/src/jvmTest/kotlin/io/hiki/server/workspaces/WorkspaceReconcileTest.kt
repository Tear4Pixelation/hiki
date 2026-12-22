package io.hiki.server.workspaces

import io.hiki.core.sync.SyncApi
import io.hiki.server.AccountsKey
import io.hiki.server.WorkspacesKey
import io.hiki.server.accounts.HostedServer
import io.hiki.server.accounts.browser
import io.hiki.server.accounts.firstAdminThroughSetup
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration

/**
 * M8.10 (G43): the startup check rebuilds `workspace_index` from closed workspace files through one plain connection,
 * without opening them in the registry.
 */
class WorkspaceReconcileTest {
    @Test
    fun closedWorkspacesAreReconciledWithoutOpeningThem() = testApplication {
        val server = HostedServer()
        server.install(this)
        startApplication()
        val admin = browser()
        firstAdminThroughSetup(server, admin)
        assertEquals(HttpStatusCode.OK, admin.request(HttpMethod.Get, SyncApi.WORKSPACES_PATH).status, admin.lastBody)
        val workspaceId = Json.parseToJsonElement(admin.lastBody).jsonObject["workspaces"]!!.jsonArray.first().jsonObject["id"]!!.jsonPrimitive.content
        val accounts = application.attributes[AccountsKey]
        val workspaces = application.attributes[WorkspacesKey]
        suspend fun indexRows() = run {
            accounts.database.transaction { query("SELECT user_id, relation FROM workspace_index WHERE workspace_id = ?", workspaceId) { row -> row.text(0) to row.text(1) } }
        }
        val before = indexRows()
        assertTrue(before.isNotEmpty(), "the owner is listed")
        // A crash between the file and the cache: the rows are gone; the workspace is closed.
        accounts.database.transaction { execute("DELETE FROM workspace_index WHERE workspace_id = ?", workspaceId) }
        workspaces.registry.closeIdle(idleFor = Duration.ZERO)
        assertTrue(workspaces.registry.openWorkspaceIds().isEmpty())
        assertNotNull(workspaces.registry.files.readAccessState(workspaceId), "the file is at the current schema")
        workspaces.reconcileAll()
        assertEquals(before.toSet(), indexRows().toSet(), "rebuilt from the file")
        assertTrue(workspaces.registry.openWorkspaceIds().isEmpty(), "read through a plain connection, not opened")
        // An open workspace is reconciled through its service, as before.
        workspaces.registry.withWorkspace(workspaceId) { open ->
            accounts.database.transaction { execute("DELETE FROM workspace_index WHERE workspace_id = ?", workspaceId) }
            workspaces.reconcileAll()
            assertEquals(workspaceId, open.id)
        }
        assertEquals(before.toSet(), indexRows().toSet())
    }
}
