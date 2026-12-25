package io.hiki.server.access

import io.hiki.core.accounts.AccountPreferences
import io.hiki.core.accounts.SpellingAccountData
import io.hiki.core.accounts.SpellingEntry
import io.hiki.core.accounts.SpellingPatch
import io.hiki.core.accounts.SpellingResponse
import io.hiki.server.accounts.Actor
import io.hiki.server.accounts.Browser
import io.hiki.server.accounts.browser
import io.hiki.server.isAccessCommand
import io.ktor.client.request.header
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * **The user's words, rules and languages** (`GET`/`PATCH /api/v1/me/spelling`, ui-settings.md §8.2a): per entry the
 * latest change wins in whatever order they arrive, the limits hold, and nobody else reads or changes them.
 */
class AccountSpellingTest {
    private val path = SpellingAccountData.PATH

    private fun word(name: String, changedAt: Long, removed: Boolean = false) =
        SpellingEntry(SpellingAccountData.WORD, name, removed = removed, changedAt = changedAt)

    private fun bodyOf(changes: List<SpellingEntry>) = Json.encodeToString(SpellingPatch.serializer(), SpellingPatch(changes))

    private suspend fun Browser.send(vararg changes: SpellingEntry): List<SpellingEntry> {
        assertEquals(HttpStatusCode.OK, json(HttpMethod.Patch, path, bodyOf(changes.toList())).status, lastBody)
        return entriesOf(lastBody)
    }

    private suspend fun Browser.read(): List<SpellingEntry> {
        assertEquals(HttpStatusCode.OK, get(path).status, lastBody)
        return entriesOf(lastBody)
    }

    private fun entriesOf(body: String) = Json.decodeFromString(SpellingResponse.serializer(), body).entries

    private fun List<SpellingEntry>.words() = filter { it.kind == SpellingAccountData.WORD && !it.removed }.map { it.name }

    @Test
    fun theLatestChangeOfEachEntryWins() = testApplication {
        val admin = HostedCanaryFixture.build(this).admin
        assertEquals(emptyList(), admin.read())
        assertEquals("no-store", admin.get(path).headers[HttpHeaders.CacheControl])
        val rule = SpellingEntry(SpellingAccountData.RULE, "GRAMMAR/COMMA/1", "Fehlendes Komma: „dass“", changedAt = 10)
        admin.send(word("Hiki", 10), rule)
        assertEquals(setOf(word("Hiki", 10), word("Straße/Weg", 11), rule), admin.send(word("Straße/Weg", 11)).toSet(), "another device's words stay")

        admin.send(word("Hiki", 20, removed = true))
        assertEquals(listOf("Straße/Weg"), admin.send(word("Hiki", 10)).words(), "sent once more")
        assertEquals(listOf("Straße/Weg"), admin.send(word("Hiki", 20)).words(), "not later")
        assertEquals(listOf("Hiki", "Straße/Weg"), admin.send(word("Hiki", 21)).words().sorted())
        assertEquals(listOf("Hiki", "Straße/Weg"), admin.send(word("Hiki", 15, removed = true)).words().sorted(), "an old removal arrives late")
        assertEquals(3, admin.read().size)
    }

    @Test
    fun invalidEntriesAreLeftOutAndTheRestIsStored() = testApplication {
        val admin = HostedCanaryFixture.build(this).admin
        val rule = SpellingAccountData.RULE
        val longest = "x".repeat(SpellingAccountData.MAX_WORD_LENGTH)
        val stored = admin.send(
            word("fine", 5),
            word("", 5), word(longest + "x", 5), word("a\nb", 5), word("undated", 0),
            word("valued", 5).copy(value = "x"),
            SpellingEntry(rule, "r".repeat(SpellingAccountData.MAX_RULE_LENGTH + 1), changedAt = 5),
            SpellingEntry(rule, "R", "m".repeat(SpellingAccountData.MAX_MESSAGE_LENGTH + 1), changedAt = 5),
            SpellingEntry(SpellingAccountData.LANGUAGE, "de,en", "0", changedAt = 5),
            SpellingEntry(SpellingAccountData.VARIANT, "en", "", changedAt = 5),
            SpellingEntry(SpellingAccountData.SWITCH, "other", "true", changedAt = 5),
            SpellingEntry("unknown", "x", changedAt = 5),
            word(longest, 5),
        )
        assertEquals(setOf("fine", longest), stored.map { it.name }.toSet())

        val tooMany = List(SpellingAccountData.MAX_CHANGES + 1) { i -> word("word$i", 5) }
        assertEquals(HttpStatusCode.BadRequest, admin.json(HttpMethod.Patch, path, bodyOf(tooMany)).status)
        assertTrue(SpellingAccountData.TOO_MANY_CHANGES in admin.lastBody)
        assertEquals(HttpStatusCode.BadRequest, admin.json(HttpMethod.Patch, path, "[").status)
        assertEquals(2, admin.read().size)
        assertTrue(isAccessCommand(HttpMethod.Patch, path))
    }

    @Test
    fun theNumberOfEntriesIsLimited() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val spelling = fixture.accounts.spelling
        suspend fun send(changes: List<SpellingEntry>): List<SpellingEntry> =
            changes.chunked(SpellingAccountData.MAX_CHANGES).map { spelling.change(fixture.adminId, SpellingPatch(it))!! }.last().entries
        val limit = SpellingAccountData.MAX_ENTRIES.getValue(SpellingAccountData.WORD)
        val words = List(limit + 1) { i -> word("word$i", 10L + i) }
        assertEquals(words.dropLast(1).toSet(), send(words).toSet())
        // One goes, one comes; the other kinds have their own room.
        val rule = SpellingEntry(SpellingAccountData.RULE, "COMMA", "Missing comma", changedAt = 5)
        val changed = send(listOf(word("word0", 9_000, removed = true), words.last(), rule))
        assertTrue(words.last() in changed && rule in changed)

        // The oldest removals are forgotten.
        val removed = send(words.drop(1).map { it.copy(removed = true, changedAt = 10_000 + it.changedAt) }).filter { it.removed }
        assertEquals(SpellingAccountData.MAX_REMOVED, removed.size)
        assertEquals("word$limit", removed.maxBy { it.changedAt }.name)
        assertFalse(removed.any { it.name == "word0" })
    }

    @Test
    fun thePreferencesDoNotShowThemAndADeletedAccountsWordsAreGone() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val canary = "CANARYxWORDxZ"
        fixture.felix.json(HttpMethod.Patch, AccountPreferences.PATH, """{"set":{"font.theme":"modern"}}""")
        val before = fixture.felix.lastBody
        fixture.felix.send(word(canary, Long.MAX_VALUE - 1))
        fixture.felix.get(AccountPreferences.PATH)
        assertEquals(before, fixture.felix.lastBody, "neither the values nor the version")
        fixture.felix.json(HttpMethod.Patch, AccountPreferences.PATH, """{"set":{"spelling/word/$canary":"+"}}""")
        assertTrue("unknownPreference" in fixture.felix.lastBody)

        fixture.accounts.admin.deleteUser(fixture.felixId, Actor.System)
        assertEquals(emptyList(), fixture.accounts.spelling.read(fixture.felixId).entries)
    }

    @Test
    fun nobodyElseReadsOrChangesThem() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val canary = "CANARYxWORDxZ"
        fixture.admin.send(word(canary, 10))
        for (other in listOf(fixture.felix, fixture.gina)) {
            assertEquals(emptyList(), other.read())
            other.send(word(canary, 20, removed = true))
            other.get("$path?userId=${fixture.adminId.value}")
            assertEquals(emptyList(), entriesOf(other.lastBody).words())
        }

        fixture.admin.json(HttpMethod.Post, "/api/v1/account/agents", """{"name":"Helper","keyName":"Laptop","keyExpiry":"never"}""")
        val secret = Json.parseToJsonElement(fixture.admin.lastBody).jsonObject["secret"]!!.jsonPrimitive.content
        val agent = browser("198.51.100.20")
        val anonymous = browser("198.51.100.22")
        for (method in listOf(HttpMethod.Get, HttpMethod.Patch)) {
            val response = agent.request(method, path) {
                header(HttpHeaders.Authorization, "Bearer $secret")
                if (method == HttpMethod.Patch) {
                    contentType(ContentType.Application.Json)
                    setBody(bodyOf(emptyList()))
                }
            }
            assertEquals(HttpStatusCode.Unauthorized, response.status)
            assertEquals(HttpStatusCode.Unauthorized, anonymous.call(method, path).status)
        }
        assertEquals(listOf(canary), fixture.admin.read().words())
    }
}
