package io.hiki.server.security

import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.Operation
import io.hiki.core.sync.SyncApi
import io.hiki.server.TestDevice
import io.hiki.server.TestServer
import io.hiki.server.createPage
import io.hiki.server.hikiModule
import io.hiki.server.testClient
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.patch
import io.ktor.client.request.put
import io.ktor.client.request.get
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * A short property-based fuzz of the JSON endpoints (docs/deploy.md "Security review", dynamic testing): valid bodies
 * mutated at random (flipped structure characters, cuts, repeats, deep nesting, huge numbers, odd Unicode). **Property:**
 * every answer is a 2xx or a 4xx with a JSON `error`, never a 5xx, never an exception's text, and the server answers
 * `/health` afterwards (a native stack overflow would have killed it). Seeded, so a failure reproduces; [ITERATIONS] per
 * endpoint keeps it a few seconds on every target.
 */
class JsonFuzzTest {
    private val structure = listOf("{", "}", "[", "]", "\"", ":", ",", "\\", "\\u0000", "\\ud800", "null", "true", "-", "1e999999", "0x10", "NaN", "\u0000", "é", "😀")

    private fun mutate(seed: String, random: Random): String {
        var text = seed
        repeat(random.nextInt(1, 5)) {
            val at = if (text.isEmpty()) 0 else random.nextInt(text.length + 1)
            text = when (random.nextInt(8)) {
                0 -> text.substring(0, at) + structure.random(random) + text.substring(at)
                1 -> if (at < text.length) text.substring(0, at) + text.substring(minOf(text.length, at + random.nextInt(1, 20))) else text
                2 -> text.substring(0, at) + text.substring(at, minOf(text.length, at + random.nextInt(1, 40))).repeat(random.nextInt(2, 50)) + text.substring(at)
                3 -> random.nextInt(10, 3_000).let { depth -> text.substring(0, at) + "[".repeat(depth) + "]".repeat(depth) + text.substring(at) }
                4 -> random.nextInt(10, 3_000).let { depth -> text.substring(0, at) + "{\"a\":".repeat(depth) + "1" + "}".repeat(depth) + text.substring(at) }
                5 -> text.substring(0, at) + "9".repeat(random.nextInt(20, 5_000)) + text.substring(at)
                6 -> text.substring(0, at)
                else -> text.substring(0, at) + random.nextInt(0x20, 0xD7FF).toChar() + text.substring(at)
            }
        }
        return text.take(300_000)
    }

    private suspend fun checkAnswer(label: String, body: String, response: HttpResponse, problems: MutableList<String>) {
        val text = runCatching { response.bodyAsText() }.getOrDefault("")
        val status = response.status.value
        if (status >= 500) problems += "$label → $status for ${body.take(120)}: ${text.take(200)}"
        if (listOf("Exception", "at io.", "at kotlin", ".kt:").any { it in text }) problems += "$label → exception text: ${text.take(200)}"
        if (status in 400..499 && "\"error\"" !in text) problems += "$label → $status without an error code: ${text.take(200)}"
    }

    @Test
    fun mutatedBodiesNeverCauseAServerError() = testApplication {
        val server = TestServer()
        application { hikiModule(server.config) }
        val client = testClient(server)
        startApplication()
        val device = TestDevice()
        val operation = HikiJson.client.encodeToString(Operation.serializer(), device.operation(createPage(title = "Fuzz")))
        val workspaceId = kotlinx.serialization.json.Json.parseToJsonElement(client.get(SyncApi.WORKSPACES_PATH).bodyAsText())
            .let { it as kotlinx.serialization.json.JsonObject }["workspaces"]!!
            .let { (it as kotlinx.serialization.json.JsonArray).first() as kotlinx.serialization.json.JsonObject }["id"]!!
            .let { (it as kotlinx.serialization.json.JsonPrimitive).content }
        val endpoints: List<Pair<String, suspend (HttpClient, String) -> HttpResponse>> = listOf(
            """{"operations":[$operation]}""" to { http, body -> http.post(SyncApi.OPERATIONS_PATH) { json(body); header(SyncApi.DEVICE_HEADER, device.deviceId.value) } },
            """{"operations":[$operation]}""" to { http, body -> http.post(SyncApi.workspaceOperationsPath(workspaceId)) { json(body) } },
            """{"name":"Fuzzed"}""" to { http, body -> http.post(SyncApi.WORKSPACES_PATH) { json(body) } },
            """{"name":"Renamed"}""" to { http, body -> http.patch(SyncApi.workspacePath(workspaceId)) { json(body) } },
            """{"username":"someone","role":"editor"}""" to { http, body -> http.post(SyncApi.workspaceMembersPath(workspaceId)) { json(body) } },
            """{"level":"view"}""" to { http, body -> http.put("${SyncApi.workspacePath(workspaceId)}/pages/01933b6e-0000-7000-8000-000000000001/access/someone") { json(body) } },
        )
        val problems = ArrayList<String>()
        for ((index, endpoint) in endpoints.withIndex()) {
            val (seed, call) = endpoint
            val random = Random(20261117 + index)
            repeat(ITERATIONS) { iteration ->
                val body = mutate(seed, random)
                checkAnswer("endpoint $index #$iteration", body, call(client, body), problems)
            }
        }
        assertEquals(HttpStatusCode.OK, client.get(SyncApi.HEALTH_PATH).status, "the server still answers")
        assertTrue(problems.isEmpty(), problems.take(20).joinToString("\n"))
    }

    private fun io.ktor.client.request.HttpRequestBuilder.json(body: String) {
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private companion object {
        const val ITERATIONS = 60
    }
}
