package io.hiki.server.access

import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.operations.Change
import io.hiki.core.operations.isConflictCopyText
import io.hiki.core.sync.SyncApi
import io.hiki.server.TestDevice
import io.hiki.server.accounts.browser
import io.hiki.server.createBlock
import io.hiki.server.sync.replicaState
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Conflict copies name the author of the text inside them (decided 2026-11-28, docs/rtc.md §2.5 "Labels"): on a hosted
 * server the label holds the account's display name, or a link guest's "Lukas (visitor)" (the name typed in their
 * session, G-SH4), the text stored once for everyone.
 */
class ConflictCopyNamesTest {
    @Test
    fun aMembersAndALinkGuestsCopiesCarryTheirNames() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspaceId = fixture.workspaceA
        val shared = fixture.canaryWorkspace.shared
        val adminDevice = TestDevice()
        val guestDevice = TestDevice()
        val stale = BlockId.generate()
        val staleGuest = BlockId.generate()
        val deleted = BlockId.generate()
        val pushed = fixture.admin.push(
            workspaceId, adminDevice,
            createBlock(stale, shared, "draft", "a7"), createBlock(staleGuest, shared, "plan", "a8"), createBlock(deleted, shared, "notes", "a9"),
        )
        assertEquals(HttpStatusCode.OK, pushed.status, fixture.admin.lastBody)
        // An anonymous holder of an edit link on the page, who typed the name "Lukas" (G-SH4).
        fixture.admin.json(HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/$workspaceId/links", """{"target":{"kind":"page","id":"${shared.value}"},"audience":"anyone","level":"edit"}""")
        val token = Json.parseToJsonElement(fixture.admin.lastBody).jsonObject["url"]!!.jsonPrimitive.content.substringAfterLast("/s/")
        val visitor = browser("198.51.100.61")
        visitor.get("/s/$token")
        assertEquals(HttpStatusCode.OK, visitor.json(HttpMethod.Patch, "/api/v1/link-session", """{"displayName":"Lukas"}""").status, visitor.lastBody)

        // The guest's newer text, then a stale full-text write by the admin: the copy holds the guest's text, so it
        // names the guest ("this text is Lukas's"), not the admin whose write caused it.
        visitor.push(workspaceId, guestDevice, Change.BlockEditText(stale, "guest text", 1))
        assertAccepted(visitor.lastBody)
        fixture.admin.push(workspaceId, adminDevice, Change.BlockEditText(stale, "admin text", 1))
        assertAccepted(fixture.admin.lastBody)
        assertEquals(listOf("⚠ Conflict copy from Lukas (visitor): guest text"), copies(fixture))

        // The other way round: the admin's newer text overwritten by the guest's stale write names the admin's account.
        fixture.admin.push(workspaceId, adminDevice, Change.BlockEditText(staleGuest, "admin plan", 1))
        assertAccepted(fixture.admin.lastBody)
        visitor.push(workspaceId, guestDevice, Change.BlockEditText(staleGuest, "guest plan", 1))
        assertAccepted(visitor.lastBody)
        val adminName = fixture.accounts.user(fixture.adminId)!!.displayName
        assertEquals(listOf("⚠ Conflict copy from Lukas (visitor): guest text", "⚠ Conflict copy from $adminName: admin plan"), copies(fixture))

        // The guest types into a block the admin deleted: the copy holds the guest's own text, "Lukas (visitor)".
        fixture.admin.push(workspaceId, adminDevice, Change.BlockDelete(deleted))
        assertAccepted(fixture.admin.lastBody)
        val typed = io.hiki.core.text.BlockText.seed("notes", 1).insert(guestDevice.deviceId, 5, " from the train")
        visitor.push(workspaceId, guestDevice, Change.BlockTextDelta(deleted, typed))
        assertAccepted(visitor.lastBody)
        assertEquals(
            listOf("⚠ Conflict copy from Lukas (visitor): guest text", "⚠ Conflict copy from $adminName: admin plan", "⚠ Conflict copy from Lukas (visitor):  from the train"),
            copies(fixture),
        )
    }

    private fun assertAccepted(body: String) = kotlin.test.assertTrue("\"accepted\"" in body && "rejected" !in body, body)

    private suspend fun copies(fixture: HostedCanaryFixture): List<String> =
        fixture.workspaces.registry.withWorkspace(fixture.workspaceA) { open -> open.service.replicaState("u:${fixture.adminId.value}").blocks }
            .let { use -> (use as io.hiki.server.workspaces.WorkspaceUse.Done<Set<Block>>).value }
            .filter { !it.deleted && isConflictCopyText(it.text) }
            .sortedBy { it.position }
            .map { it.text }
}
