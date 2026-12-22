package io.hiki.server.access

import io.hiki.core.sync.SyncApi
import io.hiki.server.accounts.browser
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * The share dialog's JSON API (M8.5; ui-share.md §1–§2, §6, gaps G-SH1–G-SH7) on [HostedCanaryFixture]'s workspace A:
 * what each screen reads and changes, and what callers without Full don't get.
 */
class ShareApiTest {
    /** A link's property access and whether it is explicit (defaults may be left out of the JSON). */
    private fun JsonObject.access(): String = text("propertyAccess") ?: "read"
    private fun JsonObject.explicit(): String = text("propertyAccessExplicit") ?: "false"

    private fun JsonObject.text(key: String): String? = this[key]?.let { if (it is kotlinx.serialization.json.JsonNull) null else it.jsonPrimitive.content }

    @Test
    fun theDialogListsWhoHasAccessWithSourcesAndOnlyFullHoldersSeeLinks() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspace = fixture.workspaceA
        val shared = fixture.canaryWorkspace.shared
        val child = fixture.canaryWorkspace.sharedChild
        val base = "${SyncApi.WORKSPACE_PREFIX}/$workspace"
        // Gina can view `shared`; Maria gets her own entry on the child (changed here over nothing), and Gina is restricted there.
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Post, "$base/access/commands", """{"commands":[{"kind":"setEntry","pageId":"${child.value}","subject":{"kind":"user","id":"${fixture.ginaId.value}"},"level":"edit"}]}""").status, fixture.admin.lastBody)
        assertEquals(HttpStatusCode.Created, fixture.admin.json(HttpMethod.Post, "$base/links", """{"target":{"kind":"page","id":"${shared.value}"},"audience":"signedIn","level":"view"}""").status, fixture.admin.lastBody)

        assertEquals(HttpStatusCode.OK, fixture.admin.get("$base/pages/${child.value}/share").status, fixture.admin.lastBody)
        val dialog = Json.parseToJsonElement(fixture.admin.lastBody).jsonObject
        assertEquals("true", dialog.text("canShare"))
        val people = dialog["people"]!!.jsonArray.map { it.jsonObject }
        val gina = people.first { it["subject"]!!.jsonObject.text("id") == fixture.ginaId.value }
        assertEquals("edit", gina.text("level"))
        assertEquals("true", gina.text("changedHere"), "an own entry over an inherited one: changed here")
        assertEquals("view", gina.text("inheritedLevel"))
        assertEquals(shared.value, gina["inheritedSource"]!!.jsonObject.text("pageId"))
        assertEquals("true", gina.text("guest"))
        val links = dialog["links"]!!.jsonArray.map { it.jsonObject }
        assertEquals(1, links.size)
        assertEquals("true", links.single().text("inherited"), "the parent's link, inherited here")
        assertNotNull(dialog["linkRules"])
        // A revoked link leaves the dialog (its entry stays, so Undo brings it back); restored, it's listed again.
        val linkId = links.single().text("linkId")!!
        assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Delete, "$base/links/$linkId").status, fixture.admin.lastBody)
        fixture.admin.get("$base/pages/${child.value}/share")
        assertTrue(Json.parseToJsonElement(fixture.admin.lastBody).jsonObject["links"]!!.jsonArray.isEmpty(), "a revoked link isn't listed")
        assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Post, "$base/links/$linkId/restore").status, fixture.admin.lastBody)
        fixture.admin.get("$base/pages/${child.value}/share")
        assertEquals(1, Json.parseToJsonElement(fixture.admin.lastBody).jsonObject["links"]!!.jsonArray.size, "restored")
        // Ancestors the caller can see are named; `shared`'s parent (hidden) is a member-capped page the admin sees too.

        // Gina (Edit, not Full) gets the read-only dialog: no links, no rules.
        assertEquals(HttpStatusCode.OK, fixture.gina.get("$base/pages/${child.value}/share").status, fixture.gina.lastBody)
        val readOnly = Json.parseToJsonElement(fixture.gina.lastBody).jsonObject
        assertEquals("false", readOnly.text("canShare"))
        assertTrue(readOnly["links"]!!.jsonArray.isEmpty())
        assertEquals(null, readOnly["linkRules"]?.takeIf { it !is kotlinx.serialization.json.JsonNull })
        // Hidden page: 404 without detail.
        assertEquals(HttpStatusCode.NotFound, fixture.gina.get("$base/pages/${fixture.canaryWorkspace.hidden.value}/share").status)
    }

    /**
     * Decided 2026-11-17: the dialog also lists expired and switched-off links with their status, strictly below the
     * working ones; revoked links stay out; callers without Full still get no links at all.
     */
    @Test
    fun expiredAndSwitchedOffLinksAreListedBelowWorkingOnesAndRevokedOnesStayOut() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val shared = fixture.canaryWorkspace.shared
        val base = "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}"
        suspend fun create(audience: String, expiresAt: Long? = null): String {
            val expiryField = expiresAt?.let { ""","expiresAt":$it""" }.orEmpty()
            val response = fixture.admin.json(HttpMethod.Post, "$base/links", """{"target":{"kind":"page","id":"${shared.value}"},"audience":"$audience","level":"view"$expiryField}""")
            assertEquals(HttpStatusCode.Created, response.status, fixture.admin.lastBody)
            return Json.parseToJsonElement(fixture.admin.lastBody).jsonObject["link"]!!.jsonObject.text("linkId")!!
        }
        val now = fixture.server.clock.now()
        val expiring = create("signedIn", expiresAt = (now + kotlin.time.Duration.parse("1h")).toEpochMilliseconds())
        val public = create("anyone")
        val working = create("signedIn")
        val revoked = create("signedIn")
        assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Delete, "$base/links/$revoked").status, fixture.admin.lastBody)

        // Public links are switched off (by an Owner, in Settings: M9.7; the Anyone link is `off`), then the first link expires.
        val owner = fixture.ownerMaria()
        owner.get("/admin/settings")
        assertEquals(HttpStatusCode.SeeOther, owner.post("/admin/settings", mapOf("key" to "allowPublicLinks", "value" to "false")).status, owner.lastBody)
        fixture.server.clock.advance(kotlin.time.Duration.parse("2h"))

        assertEquals(HttpStatusCode.OK, fixture.admin.get("$base/pages/${shared.value}/share").status, fixture.admin.lastBody)
        val links = Json.parseToJsonElement(fixture.admin.lastBody).jsonObject["links"]!!.jsonArray.map { it.jsonObject }
        val statuses = links.associate { it.text("linkId")!! to it.text("status") }
        assertEquals(mapOf(working to "active", expiring to "expired", public to "off"), statuses, "revoked stays out; the others with their status")
        assertEquals(working, links.first().text("linkId"), "working links come first")

        // Gina (View, not Full) still gets no links, working or not; a hidden page is still 404.
        assertEquals(HttpStatusCode.OK, fixture.gina.get("$base/pages/${shared.value}/share").status, fixture.gina.lastBody)
        assertTrue(Json.parseToJsonElement(fixture.gina.lastBody).jsonObject["links"]!!.jsonArray.isEmpty())
        listOf(expiring, public, working, revoked).forEach { assertFalse(it in fixture.gina.lastBody, "no link id for a non-Full caller") }
    }

    @Test
    fun whySaysWhoSetAnEntryAndWhenAndGuestsOnlyLearnAboutThemselves() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val base = "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}"
        val shared = fixture.canaryWorkspace.shared
        assertEquals(HttpStatusCode.OK, fixture.admin.get("$base/pages/${fixture.canaryWorkspace.sharedChild.value}/access/explain?subject=user:${fixture.ginaId.value}").status, fixture.admin.lastBody)
        val why = Json.parseToJsonElement(fixture.admin.lastBody).jsonObject
        assertEquals("view", why.text("level"))
        val entry = why["reasons"]!!.jsonArray.map { it.jsonObject }.first { it.text("kind") == "entry" }
        assertEquals("true", entry.text("decides"))
        assertEquals(shared.value, entry["source"]!!.jsonObject.text("pageId"))
        assertNotNull(entry.text("setByName"), "G-SH2: who set it")
        assertNotNull(entry.text("setAt"), "G-SH2: when")
        assertTrue(why["reasons"]!!.jsonArray.any { it.jsonObject.text("kind") == "guestReach" }, "a guest's reach")
        // Gina asks about herself: fine; about the admin: not found.
        assertEquals(HttpStatusCode.OK, fixture.gina.get("$base/pages/${shared.value}/access/explain?subject=me").status)
        assertEquals(HttpStatusCode.NotFound, fixture.gina.get("$base/pages/${shared.value}/access/explain?subject=user:${fixture.adminId.value}").status)
    }

    @Test
    fun whatChangesPreviewsAndKeepMyAccessAppliesAsOne() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val base = "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}"
        val page = fixture.canaryWorkspace.open
        // Maria is an Editor: Full through her role (editors may share). Restricting members locks her out.
        val restrict = """{"kind":"setEntry","pageId":"${page.value}","subject":{"kind":"workspaceMembers"},"level":"none"}"""
        assertEquals(HttpStatusCode.OK, fixture.maria.json(HttpMethod.Post, "$base/access/preview-commands", """{"commands":[$restrict]}""").status, fixture.maria.lastBody)
        val preview = Json.parseToJsonElement(fixture.maria.lastBody).jsonObject
        assertEquals("true", preview.text("lowersOwnAccess"))
        assertEquals("true", preview.text("losesOwnShareRight"))
        assertEquals("true", preview.text("ownAccessFromRole"))
        assertEquals("full", preview["you"]!!.jsonObject.text("before"))
        assertEquals("none", preview["you"]!!.jsonObject.text("after"))
        // Keep my access: her own Full first, then the restriction, as one.
        val keep = """{"kind":"setEntry","pageId":"${page.value}","subject":{"kind":"user","id":"${fixture.mariaId.value}"},"level":"full"}"""
        assertEquals(HttpStatusCode.OK, fixture.maria.json(HttpMethod.Post, "$base/access/commands", """{"commands":[$keep,$restrict]}""").status, fixture.maria.lastBody)
        assertEquals(HttpStatusCode.OK, fixture.maria.get("$base/pages/${page.value}/share").status, fixture.maria.lastBody)
        assertEquals("true", Json.parseToJsonElement(fixture.maria.lastBody).jsonObject.text("canShare"), "she kept full access")
        // A batch whose second command is refused applies nothing (Gina may not share `open` at all: not found).
        val ginaGrant = """{"kind":"setEntry","pageId":"${fixture.canaryWorkspace.shared.value}","subject":{"kind":"user","id":"${fixture.felixId.value}"},"level":"view"}"""
        val forbidden = """{"kind":"setEntry","pageId":"${page.value}","subject":{"kind":"user","id":"${fixture.felixId.value}"},"level":"view"}"""
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Put, pageAccessPath(fixture.workspaceA, fixture.canaryWorkspace.shared, fixture.ginaId), """{"level":"full"}""").status)
        val refused = fixture.gina.json(HttpMethod.Post, "$base/access/commands", """{"commands":[$ginaGrant,$forbidden]}""")
        assertEquals(HttpStatusCode.NotFound, refused.status, fixture.gina.lastBody)
        fixture.admin.get("$base/pages/${fixture.canaryWorkspace.shared.value}/share")
        assertFalse(fixture.felixId.value in fixture.admin.lastBody, "the first command wasn't applied either")
        // M8.7: groups exist; an unknown group (or one not usable here) reads as unknown (§7a GR2).
        assertEquals(HttpStatusCode.NotFound, fixture.admin.json(HttpMethod.Post, "$base/access/commands", """{"commands":[{"kind":"setEntry","pageId":"${page.value}","subject":{"kind":"group","id":"0190f0f0-0000-7000-8000-000000000001"},"level":"view"}]}""").status)
    }

    @Test
    fun aGuestsPreviewNamesNoMembers() = testApplication {
        // Security review 2026-11-28 A1: a page guest read the member roster from a "Workspace members" preview.
        val fixture = HostedCanaryFixture.build(this)
        val base = "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}"
        val child = fixture.canaryWorkspace.sharedChild
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Post, "$base/access/commands", """{"commands":[{"kind":"setEntry","pageId":"${child.value}","subject":{"kind":"user","id":"${fixture.ginaId.value}"},"level":"view"}]}""").status, fixture.admin.lastBody)
        for (subject in listOf("""{"kind":"workspaceMembers"}""")) {
            val command = """{"kind":"setEntry","pageId":"${child.value}","subject":$subject,"level":"view"}"""
            val status = fixture.gina.json(HttpMethod.Post, "$base/access/preview-commands", """{"commands":[$command]}""").status
            assertTrue(status == HttpStatusCode.OK || status == HttpStatusCode.NotFound, "$status ${fixture.gina.lastBody}")
            assertFalse(fixture.mariaId.value in fixture.gina.lastBody, "no member's id: ${fixture.gina.lastBody}")
            assertFalse("maria" in fixture.gina.lastBody.lowercase(), "no member's name: ${fixture.gina.lastBody}")
        }
        // A member still sees who a change touches.
        val command = """{"kind":"setEntry","pageId":"${child.value}","subject":{"kind":"workspaceMembers"},"level":"edit"}"""
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Post, "$base/access/preview-commands", """{"commands":[$command]}""").status, fixture.admin.lastBody)
        assertTrue(fixture.mariaId.value in fixture.admin.lastBody, fixture.admin.lastBody)
    }

    @Test
    fun thePeoplePickerFindsMembersGuestsAndExactUsernamesOnly() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val path = "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}/people"
        fixture.admin.get("$path?query=mar")
        val people = Json.parseToJsonElement(fixture.admin.lastBody).jsonObject["people"]!!.jsonArray.map { it.jsonObject }
        assertEquals("member", people.single { it.text("username") == "maria" }.text("kind"))
        fixture.admin.get("$path?query=gi")
        assertEquals("guest", Json.parseToJsonElement(fixture.admin.lastBody).jsonObject["people"]!!.jsonArray.single().jsonObject.text("kind"))
        // Someone outside the organization (Felix taken out of it; A is the organization's shared workspace): only by
        // the exact username.
        fixture.makeGuest(fixture.felixId)
        fixture.admin.get("$path?query=fel")
        assertTrue(Json.parseToJsonElement(fixture.admin.lastBody).jsonObject["people"]!!.jsonArray.isEmpty(), fixture.admin.lastBody)
        fixture.admin.get("$path?query=felix")
        assertEquals("user", Json.parseToJsonElement(fixture.admin.lastBody).jsonObject["people"]!!.jsonArray.single().jsonObject.text("kind"))
        // Guests can't search people.
        assertEquals(HttpStatusCode.NotFound, fixture.gina.get("$path?query=mar").status)
    }

    @Test
    fun theTypeDialogTemplateLinksAndTheAnonymousHoldersName() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val base = "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}"
        val type = fixture.canaryWorkspace.visibleType
        assertEquals(HttpStatusCode.OK, fixture.admin.get("$base/types/${type.value}/share").status, fixture.admin.lastBody)
        val dialog = Json.parseToJsonElement(fixture.admin.lastBody).jsonObject
        assertEquals("true", dialog.text("canShare"))
        assertTrue((dialog.text("propertyCount") ?: "0").toInt() > 0)
        // G-SH5: a template link with options; G-SH7: it is listed on the type's dialog.
        val created = fixture.admin.json(
            HttpMethod.Post, "$base/links",
            """{"target":{"kind":"typeTemplate","id":"${type.value}"},"audience":"signedIn","templateOptions":{"description":false,"savedViews":true,"dependencies":[]}}""",
        )
        assertEquals(HttpStatusCode.Created, created.status, fixture.admin.lastBody)
        fixture.admin.get("$base/types/${type.value}/share")
        val templates = Json.parseToJsonElement(fixture.admin.lastBody).jsonObject["templateLinks"]!!.jsonArray
        assertEquals("false", templates.single().jsonObject["templateOptions"]!!.jsonObject.text("description"))
        // A member who isn't an Admin sees the dialog read-only (the lock banner names an admin); a guest who sees the type too.
        assertEquals(HttpStatusCode.OK, fixture.maria.get("$base/types/${type.value}/share").status)
        val locked = Json.parseToJsonElement(fixture.maria.lastBody).jsonObject
        assertEquals("false", locked.text("canShare"))
        assertTrue(locked["grants"]!!.jsonArray.isEmpty() && locked["links"]!!.jsonArray.isEmpty())
        assertEquals(HttpStatusCode.NotFound, fixture.gina.get("$base/types/${fixture.canaryWorkspace.hiddenType.value}/share").status)

        // G-SH4: an anonymous holder's name, in the session only.
        fixture.admin.json(HttpMethod.Post, "$base/links", """{"target":{"kind":"page","id":"${fixture.canaryWorkspace.shared.value}"},"audience":"anyone","level":"edit"}""")
        val token = Json.parseToJsonElement(fixture.admin.lastBody).jsonObject["url"]!!.jsonPrimitive.content.substringAfterLast("/s/")
        val visitor = browser("198.51.100.60")
        visitor.get("/s/$token")
        assertEquals(HttpStatusCode.OK, visitor.json(HttpMethod.Patch, "/api/v1/link-session", """{"displayName":"Lukas"}""").status, visitor.lastBody)
        assertEquals("Lukas", Json.parseToJsonElement(visitor.lastBody).jsonObject.text("displayName"))
        assertEquals(HttpStatusCode.BadRequest, visitor.json(HttpMethod.Patch, "/api/v1/link-session", """{"displayName":"${"x".repeat(41)}"}""").status)
        assertEquals("edit", visitor.get("/api/v1/link-session").let { Json.parseToJsonElement(visitor.lastBody).jsonObject.text("level") })
    }

    @Test
    fun theAdminPanelListsAndRevokesLinksAndPublicLinksCanBeSwitchedOff() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val base = "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}"
        fixture.admin.json(HttpMethod.Post, "$base/links", """{"target":{"kind":"page","id":"${fixture.canaryWorkspace.shared.value}"},"audience":"anyone","level":"view"}""")
        val created = Json.parseToJsonElement(fixture.admin.lastBody).jsonObject
        val token = created["url"]!!.jsonPrimitive.content.substringAfterLast("/s/")
        val linkId = created["link"]!!.jsonObject.text("linkId")!!
        // M9.7: the admin account has no Share links page; the organization's Owners list the links and revoke them.
        assertEquals(HttpStatusCode.NotFound, fixture.adminAccount.get("/admin/links").status)
        val owner = fixture.ownerMaria()
        assertEquals(HttpStatusCode.OK, owner.get("/admin/links").status, owner.lastBody)
        assertTrue("Revoke all public" in owner.lastBody, owner.lastBody)
        assertFalse(token in owner.lastBody)
        // Revoke, then Undo.
        val panelCsrf = owner.csrf
        val revoked = owner.post("/admin/links/$linkId/revoke", emptyMap(), csrf = panelCsrf)
        assertEquals(HttpStatusCode.SeeOther, revoked.status, owner.lastBody)
        assertEquals(HttpStatusCode.NotFound, browser("198.51.100.70").get("/s/$token").status)
        owner.post("/admin/links/$linkId/restore", emptyMap(), csrf = panelCsrf)
        assertEquals(HttpStatusCode.SeeOther, browser("198.51.100.71").get("/s/$token").status, "restored")
        // Public links off (Settings, the server's rule and the organization's switch in one): Anyone links stop at once; on again: back.
        owner.get("/admin/settings")
        owner.post("/admin/settings", mapOf("key" to "allowPublicLinks", "value" to "false"))
        assertEquals(HttpStatusCode.NotFound, browser("198.51.100.72").get("/s/$token").status, "public links are off")
        owner.get("/admin/settings")
        owner.post("/admin/settings", mapOf("key" to "allowPublicLinks", "value" to "true"))
        assertEquals(HttpStatusCode.SeeOther, browser("198.51.100.73").get("/s/$token").status, "public links are on again")
        // Creating an Anyone link while off is refused with its reason.
        owner.get("/admin/settings")
        owner.post("/admin/settings", mapOf("key" to "allowPublicLinks", "value" to "false"))
        val refused = fixture.admin.json(HttpMethod.Post, "$base/links", """{"target":{"kind":"page","id":"${fixture.canaryWorkspace.shared.value}"},"audience":"anyone","level":"view"}""")
        assertEquals(HttpStatusCode.Forbidden, refused.status, fixture.admin.lastBody)
        assertTrue("publicLinksOffServer" in fixture.admin.lastBody, fixture.admin.lastBody)
        // Everyone else: 404 on the panel's link forms.
        assertEquals(HttpStatusCode.NotFound, fixture.felix.post("/admin/links/$linkId/revoke", emptyMap(), csrf = "x").status)
    }

    /**
     * Decided by the user 2026-11-21 (accounts.md A16, A24): a link's property access defaults by audience (Anyone and
     * Signed-in users hidden, Members and Admins of <organization> read), follows audience changes while none is stored,
     * and once set explicitly survives them. Holders get exactly what the dialog shows.
     */
    @Test
    fun linkPropertyAccessFollowsTheAudienceUntilSetExplicitly() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspace = fixture.workspaceA
        val shared = fixture.canaryWorkspace.shared
        val base = "${SyncApi.WORKSPACE_PREFIX}/$workspace"
        suspend fun linkOf(linkId: String): JsonObject {
            assertEquals(HttpStatusCode.OK, fixture.admin.get("$base/pages/${shared.value}/share").status, fixture.admin.lastBody)
            return Json.parseToJsonElement(fixture.admin.lastBody).jsonObject["links"]!!.jsonArray.map { it.jsonObject }.single { it.text("linkId") == linkId }
        }
        suspend fun holderAccess(linkId: String): io.hiki.core.access.PropertyAccess {
            val tree = fixture.open(workspace).service.accessSnapshot.tree
            val facts = fixture.open(workspace).principals.factsOf(io.hiki.server.LocalPrincipals.linkKey(linkId), tree.access, tree.settings)
            return io.hiki.core.access.resolvePropertyAccess(facts, shared, tree)
        }
        // Defaults per audience, at creation without propertyAccess.
        val expected = mapOf("anyone" to "hidden", "signedIn" to "hidden", "orgMembers" to "read", "admins" to "read")
        for ((audience, access) in expected) {
            assertEquals(HttpStatusCode.Created, fixture.admin.json(HttpMethod.Post, "$base/links", """{"target":{"kind":"page","id":"${shared.value}"},"audience":"$audience","level":"edit"}""").status, fixture.admin.lastBody)
            val linkId = Json.parseToJsonElement(fixture.admin.lastBody).jsonObject["link"]!!.jsonObject.text("linkId")!!
            val link = linkOf(linkId)
            assertEquals(access, link.access(), audience)
            assertEquals("false", link.explicit(), audience)
            if (audience == "anyone") assertEquals(io.hiki.core.access.PropertyAccess.Hidden, holderAccess(linkId), "an Anyone holder gets no values")
            assertEquals(HttpStatusCode.OK, fixture.admin.request(HttpMethod.Delete, "$base/links/$linkId").status, fixture.admin.lastBody)
        }

        // Untouched: an audience change moves the default along.
        assertEquals(HttpStatusCode.Created, fixture.admin.json(HttpMethod.Post, "$base/links", """{"target":{"kind":"page","id":"${shared.value}"},"audience":"anyone","level":"edit"}""").status, fixture.admin.lastBody)
        val linkId = Json.parseToJsonElement(fixture.admin.lastBody).jsonObject["link"]!!.jsonObject.text("linkId")!!
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Patch, "$base/links/$linkId", """{"audience":"orgMembers"}""").status, fixture.admin.lastBody)
        assertEquals("read", linkOf(linkId).access())
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Patch, "$base/links/$linkId", """{"audience":"anyone"}""").status, fixture.admin.lastBody)
        assertEquals("hidden", linkOf(linkId).access())
        assertEquals(io.hiki.core.access.PropertyAccess.Hidden, holderAccess(linkId))

        // Set explicitly (even to a value an audience gives by default): stored, kept through audience changes.
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Patch, "$base/links/$linkId", """{"propertyAccess":"edit"}""").status, fixture.admin.lastBody)
        assertEquals("true", linkOf(linkId).explicit())
        assertEquals(io.hiki.core.access.PropertyAccess.Edit, holderAccess(linkId))
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Patch, "$base/links/$linkId", """{"audience":"signedIn"}""").status, fixture.admin.lastBody)
        assertEquals("edit", linkOf(linkId).access())
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Patch, "$base/links/$linkId", """{"audience":"anyone","level":"view"}""").status, fixture.admin.lastBody)
        val kept = linkOf(linkId)
        assertEquals("edit", kept.access(), "a level change keeps it too")
        assertEquals("true", kept.explicit())
        assertEquals(io.hiki.core.access.PropertyAccess.Read, holderAccess(linkId), "at View, edit acts as read")
        // Created with an explicit value: stored from the start.
        assertEquals(HttpStatusCode.Created, fixture.admin.json(HttpMethod.Post, "$base/links", """{"target":{"kind":"page","id":"${shared.value}"},"audience":"orgMembers","level":"view","propertyAccess":"hidden"}""").status, fixture.admin.lastBody)
        val explicitId = Json.parseToJsonElement(fixture.admin.lastBody).jsonObject["link"]!!.jsonObject.text("linkId")!!
        assertEquals("hidden", linkOf(explicitId).access())
        assertEquals("true", linkOf(explicitId).explicit())
    }
}

/** M9.7: Maria made an Owner of the server's organization (by the admin account), for the organization's admin pages. */
private suspend fun HostedCanaryFixture.ownerMaria(): io.hiki.server.accounts.Browser {
    val panel = builder.application.attributes[io.hiki.server.AdminPanelKey]
    panel.directory.makeOwner(io.hiki.server.accounts.Actor.Person(adminId, null), mariaId, null)
    return maria
}
