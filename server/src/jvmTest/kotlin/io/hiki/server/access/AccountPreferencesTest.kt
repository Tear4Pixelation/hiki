package io.hiki.server.access

import io.hiki.core.accounts.AccountPreferences
import io.hiki.core.sync.SyncApi
import io.hiki.server.accounts.Browser
import io.hiki.server.accounts.browser
import io.hiki.server.isAccessCommand
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.header
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * **Account preferences** (`GET`/`PATCH /api/v1/me/preferences`, ui-settings.md §8.2): the caller's own allowlisted
 * keys, size-limited, last write wins; and **nobody else** (another user, a guest, an agent key, a link session, an
 * anonymous client) can read or change them.
 */
class AccountPreferencesTest {
    private val path = AccountPreferences.PATH

    private suspend fun Browser.patchPreferences(body: String) = json(HttpMethod.Patch, path, body)

    private fun valuesOf(body: String): Map<String, String> =
        Json.parseToJsonElement(body).jsonObject["values"]!!.jsonObject.mapValues { it.value.jsonPrimitive.content }

    private fun versionOf(body: String): Long = Json.parseToJsonElement(body).jsonObject["version"]!!.jsonPrimitive.long

    @Test
    fun theUserStoresReadsAndRemovesTheirOwnPreferences() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val admin = fixture.admin
        assertEquals(HttpStatusCode.OK, admin.get(path).status, admin.lastBody)
        assertEquals(emptyMap(), valuesOf(admin.lastBody))
        assertEquals(0L, versionOf(admin.lastBody))
        assertEquals("no-store", admin.get(path).headers[HttpHeaders.CacheControl])

        assertEquals(HttpStatusCode.OK, admin.patchPreferences("""{"set":{"font.theme":"modern","font.chosen":"true"}}""").status, admin.lastBody)
        assertEquals(mapOf("font.chosen" to "true", "font.theme" to "modern"), valuesOf(admin.lastBody))
        val first = versionOf(admin.lastBody)
        assertTrue(first > 0)

        // Last write wins: a second write (even in the same millisecond) replaces the value and raises the version.
        admin.patchPreferences("""{"set":{"font.theme":"custom;heading=inter;body=inter;interface=;code=jetbrains-mono;weights=800,700,600,400,400,400"}}""")
        assertEquals(HttpStatusCode.OK, admin.get(path).status)
        assertTrue(valuesOf(admin.lastBody).getValue("font.theme").startsWith("custom;"))
        assertTrue(versionOf(admin.lastBody) > first)

        assertEquals(HttpStatusCode.OK, admin.patchPreferences("""{"remove":["font.theme"]}""").status, admin.lastBody)
        assertEquals(mapOf("font.chosen" to "true"), valuesOf(admin.lastBody))
        // Removing a key that isn't stored is fine; an empty change is fine.
        assertEquals(HttpStatusCode.OK, admin.patchPreferences("""{"remove":["font.theme"]}""").status)
        assertEquals(HttpStatusCode.OK, admin.patchPreferences("{}").status)
    }

    @Test
    fun onlyAllowlistedKeysAndSmallValuesAreStored() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val admin = fixture.admin
        val refusals = listOf(
            """{"set":{"workspace.lastOpened":"${fixture.workspaceA}"}}""" to "unknownPreference",
            """{"set":{"font.theme":"modern","editor.spellCheck":"true"}}""" to "unknownPreference",
            """{"remove":["anything"]}""" to "unknownPreference",
            """{"set":{"font.theme":"${"x".repeat(AccountPreferences.MAX_VALUE_BYTES + 1)}"}}""" to "preferenceTooLarge",
            // 129 two-byte characters: 258 bytes, though only 129 characters.
            """{"set":{"font.theme":"${"é".repeat(129)}"}}""" to "preferenceTooLarge",
            """{"set":{"font.theme":"a\nb"}}""" to "invalidPreference",
            """{"remove":[${(0..AccountPreferences.MAX_KEYS).joinToString(",") { "\"font.theme\"" }}]}""" to "tooManyPreferences",
            """{"set":"modern"}""" to "invalidBody",
            "[" to "invalidBody",
        )
        for ((body, error) in refusals) {
            assertEquals(HttpStatusCode.BadRequest, admin.patchPreferences(body).status, "$body → ${admin.lastBody}")
            assertTrue("\"$error\"" in admin.lastBody, "$body → ${admin.lastBody}")
        }
        // Nothing of a refused change was stored (all or nothing).
        admin.get(path)
        assertEquals(emptyMap(), valuesOf(admin.lastBody))
        // Exactly the limit is fine.
        assertEquals(HttpStatusCode.OK, admin.patchPreferences("""{"set":{"font.theme":"${"x".repeat(AccountPreferences.MAX_VALUE_BYTES)}"}}""").status)
        // A form (what a cross-site page could send) is refused before anything is read.
        val form = admin.request(HttpMethod.Patch, path) { setBody(FormDataContent(Parameters.build { append("set", "x") })) }
        assertEquals(HttpStatusCode.UnsupportedMediaType, form.status)
        // PATCH counts against the per-user access-command limit, like the consent routes.
        assertTrue(isAccessCommand(HttpMethod.Patch, path))
        assertFalse(isAccessCommand(HttpMethod.Get, path))
    }

    @Test
    fun nobodyElseReadsOrWritesAUsersPreferences() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val canary = "CANARYxPREFERENCExZ"
        assertEquals(HttpStatusCode.OK, fixture.admin.patchPreferences("""{"set":{"font.theme":"$canary","font.chosen":"true"}}""").status)
        val adminVersion = versionOf(fixture.admin.lastBody)
        val problems = ArrayList<String>()

        // Other users (Felix, and Gina, a guest of the admin's workspace): their own empty set, never the admin's.
        for ((name, other) in listOf("felix" to fixture.felix, "gina (guest)" to fixture.gina)) {
            if (other.get(path).status != HttpStatusCode.OK) problems += "$name GET → ${other.lastBody}"
            if (canary in other.lastBody || valuesOf(other.lastBody).isNotEmpty()) problems += "$name sees ${other.lastBody}"
            other.patchPreferences("""{"set":{"font.theme":"techy"}}""")
            if (canary in other.lastBody) problems += "$name PATCH answer carries the admin's value"
            // There is no parameter naming a user: a user id in the path or query is just another route (404) or ignored.
            other.get("$path/${fixture.adminId.value}")
            if (canary in other.lastBody) problems += "$name with the admin's id → ${other.lastBody}"
            other.get("$path?userId=${fixture.adminId.value}")
            if (canary in other.lastBody) problems += "$name with ?userId → ${other.lastBody}"
        }

        // An agent key of the admin's own: refused like no credential at all (agents reach only their allowlisted routes).
        assertEquals(HttpStatusCode.Created, fixture.admin.json(HttpMethod.Post, "/api/v1/account/agents", """{"name":"Helper","keyName":"Laptop","keyExpiry":"never"}""").status, fixture.admin.lastBody)
        val secret = Json.parseToJsonElement(fixture.admin.lastBody).jsonObject["secret"]!!.jsonPrimitive.content
        val agentClient = browser("198.51.100.20")
        for (method in listOf(HttpMethod.Get, HttpMethod.Patch)) {
            val response = agentClient.request(method, path) {
                header(HttpHeaders.Authorization, "Bearer $secret")
                if (method == HttpMethod.Patch) {
                    contentType(ContentType.Application.Json)
                    setBody("""{"set":{"font.theme":"techy"}}""")
                }
            }
            if (response.status != HttpStatusCode.Unauthorized) problems += "agent $method → ${response.status}"
            if (canary in agentClient.lastBody) problems += "agent $method sees the value"
        }

        // A link session (an anonymous holder of an Anyone link to the admin's workspace).
        val created = fixture.admin.json(
            HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/${fixture.workspaceA}/links",
            """{"target":{"kind":"page","id":"${fixture.canaryWorkspace.shared.value}"},"audience":"anyone","level":"view"}""",
        )
        assertEquals(HttpStatusCode.Created, created.status, fixture.admin.lastBody)
        val token = Json.parseToJsonElement(fixture.admin.lastBody).jsonObject["url"]!!.jsonPrimitive.content.substringAfterLast("/s/")
        val visitor = browser("198.51.100.21")
        assertEquals(HttpStatusCode.SeeOther, visitor.get("/s/$token").status, visitor.lastBody)
        for (method in listOf(HttpMethod.Get, HttpMethod.Patch)) {
            val response = visitor.call(method, path)
            if (response.status.value < 400) problems += "link session $method → ${response.status}"
            if (canary in visitor.lastBody) problems += "link session $method sees the value"
        }

        // Signed out.
        val anonymous = browser("198.51.100.22")
        for (method in listOf(HttpMethod.Get, HttpMethod.Patch)) {
            if (anonymous.call(method, path).status != HttpStatusCode.Unauthorized) problems += "anonymous $method → ${anonymous.lastBody}"
        }

        // The admin's set is unchanged by all of the above.
        fixture.admin.get(path)
        assertEquals(mapOf("font.chosen" to "true", "font.theme" to canary), valuesOf(fixture.admin.lastBody))
        assertEquals(adminVersion, versionOf(fixture.admin.lastBody))
        // Felix's own write landed in Felix's set only.
        fixture.felix.get(path)
        assertEquals(mapOf("font.theme" to "techy"), valuesOf(fixture.felix.lastBody))
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }
}
