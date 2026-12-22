package io.hiki.server.access

import io.hiki.core.access.GroupId
import io.hiki.core.access.OrgId
import io.hiki.server.accounts.Actor
import io.hiki.server.accounts.GroupActor
import io.hiki.server.accounts.GroupService
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * §7a GR9 (M8.7 GR-M7): the SSO seam. A group linked to an identity provider has the provider's members: people in
 * Hiki can't change them (`ssoManaged`), only that provider's claims or SCIM can; any other group refuses provider
 * writes. The read-only UI gets the provider's name and `syncLock` on the wire.
 */
class GroupSsoSeamTest {
    @Test
    fun aLinkedGroupsMembersAreTheProvidersAndOthersRefuseTheProvider() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val admin = fixture.admin
        val org = "/api/v1/orgs/${fixture.orgId}"
        assertEquals(HttpStatusCode.OK, admin.json(HttpMethod.Post, "$org/members", """{"username":"maria","role":"member"}""").status)
        assertEquals(HttpStatusCode.Created, admin.json(HttpMethod.Post, "$org/groups", """{"name":"Board"}""").status)
        val board = GroupId(Json.parseToJsonElement(admin.lastBody).jsonObject["id"]!!.jsonPrimitive.content)
        val service = fixture.accounts.groupService
        val providerId = service.registerProvider(OrgId(fixture.orgId), "oidc", "Okta", mapOf("board" to board), Actor.System)
        assertTrue(service.link(board, providerId, "board", GroupService.SSO_VIA_CLAIM, Actor.System))
        // The wire: provider name and sync lock; nobody in Hiki edits its members or name.
        assertEquals(HttpStatusCode.OK, admin.get("/api/v1/groups/${board.value}").status)
        val detail = Json.parseToJsonElement(admin.lastBody).jsonObject
        val sso = detail["summary"]!!.jsonObject["sso"]!!.jsonObject
        assertEquals("Okta", sso["providerName"]!!.jsonPrimitive.content)
        assertEquals("true", sso["syncLock"]?.jsonPrimitive?.content ?: "true")
        assertEquals("false", detail["canEditMembers"]?.jsonPrimitive?.content ?: "false")
        assertEquals(HttpStatusCode.Forbidden, admin.json(HttpMethod.Post, "/api/v1/groups/${board.value}/members", """{"username":"maria"}""").status)
        assertTrue("ssoManaged" in admin.lastBody, admin.lastBody)
        assertEquals(HttpStatusCode.Forbidden, admin.json(HttpMethod.Patch, "/api/v1/groups/${board.value}", """{"name":"Directors"}""").status)
        assertEquals(GroupService.WriteResult.SsoManaged, service.addMember(board, fixture.mariaId, GroupActor.User(fixture.adminId)))
        // The provider's claims at sign-in: in, then out, each audited with source/reason sso.
        assertEquals(setOf(board), service.reconcileClaims(providerId, fixture.mariaId, setOf("board", "unmapped")))
        assertEquals(HttpStatusCode.OK, admin.get("/api/v1/groups/${board.value}").status)
        val members = Json.parseToJsonElement(admin.lastBody).jsonObject["members"]!!.jsonArray.map { it.jsonObject }
        assertEquals(listOf("maria" to "sso"), members.map { it["username"]!!.jsonPrimitive.content to it["source"]!!.jsonPrimitive.content })
        assertEquals(emptySet(), service.reconcileClaims(providerId, fixture.mariaId, setOf("board")), "already in: nothing changes")
        assertEquals(setOf(board), service.reconcileClaims(providerId, fixture.mariaId, emptySet()))
        // Another provider, SCIM on a claim-linked group, or a provider on an ordinary group: refused.
        assertEquals(GroupService.WriteResult.NotLinked, service.addMember(board, fixture.mariaId, GroupActor.Sso("another-provider")))
        assertEquals(GroupService.WriteResult.NotLinked, service.addMember(board, fixture.mariaId, GroupActor.Scim(providerId)))
        val canary = GroupId(fixture.orgGroupId)
        assertEquals(GroupService.WriteResult.NotLinked, service.addMember(canary, fixture.mariaId, GroupActor.Sso(providerId)))
        assertEquals(GroupService.WriteResult.Done, service.addMember(canary, fixture.mariaId, GroupActor.User(fixture.adminId)))
    }
}
