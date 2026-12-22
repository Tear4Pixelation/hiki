package io.hiki.server.oauth

import io.hiki.server.access.HostedCanaryFixture
import io.hiki.server.accounts.Browser
import io.hiki.server.accounts.ClientMetadataResponse
import io.hiki.server.accounts.ClientMetadataTransport
import io.hiki.server.accounts.TEST_HOST
import io.hiki.server.accounts.TEST_ORIGIN
import io.ktor.client.HttpClient
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import io.ktor.http.parameters
import io.ktor.server.testing.ApplicationTestBuilder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.security.MessageDigest
import java.util.Base64
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration

internal const val CLAUDE_CALLBACK = "https://claude.ai/api/mcp/auth_callback"
internal const val MCP_RESOURCE = "$TEST_ORIGIN/mcp"

/** A PKCE pair (RFC 7636): a random verifier and its S256 challenge. */
internal class Pkce(val verifier: String = randomVerifier()) {
    val challenge: String = Base64.getUrlEncoder().withoutPadding().encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))

    companion object {
        private val random = java.security.SecureRandom()

        fun randomVerifier(): String = ByteArray(48).also(random::nextBytes).let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
    }
}

/** A JSON answer of the OAuth endpoints. */
internal class OAuthAnswer(val status: HttpStatusCode, val text: String, val response: HttpResponse) {
    val json: JsonObject get() = Json.parseToJsonElement(text).jsonObject

    fun string(name: String): String? = json[name]?.jsonPrimitive?.content
}

/**
 * An OAuth client as claude.ai's backend is one: no cookies, no `Origin`, its own network address (the per-network
 * limits), the token endpoint as a form post and the registration as JSON.
 */
internal class OAuthClientSim(private val http: HttpClient, private val address: String) {
    suspend fun get(path: String): OAuthAnswer {
        val response = http.get(path) { header(HttpHeaders.Host, TEST_HOST); header("X-Forwarded-For", address) }
        return OAuthAnswer(response.status, response.bodyAsText(), response)
    }

    suspend fun form(path: String, fields: Map<String, String?>): OAuthAnswer {
        val response = http.submitForm(path, parameters { fields.forEach { (name, value) -> if (value != null) append(name, value) } }) {
            header(HttpHeaders.Host, TEST_HOST)
            header("X-Forwarded-For", address)
        }
        return OAuthAnswer(response.status, response.bodyAsText(), response)
    }

    suspend fun json(path: String, body: String): OAuthAnswer {
        val response = http.post(path) {
            header(HttpHeaders.Host, TEST_HOST)
            header("X-Forwarded-For", address)
            contentType(ContentType.Application.Json)
            setBody(body)
        }
        return OAuthAnswer(response.status, response.bodyAsText(), response)
    }

    /** RFC 7591: registers a public client for [redirectUris]; answers its `client_id`. */
    suspend fun register(name: String = "Claude", redirectUris: List<String> = listOf(CLAUDE_CALLBACK)): String {
        val answer = json(
            "/oauth/register",
            """{"client_name":"$name","redirect_uris":[${redirectUris.joinToString(",") { "\"$it\"" }}],"grant_types":["authorization_code","refresh_token"],"token_endpoint_auth_method":"none"}""",
        )
        assertEquals(HttpStatusCode.Created, answer.status, answer.text)
        return assertNotNull(answer.string("client_id"))
    }

    suspend fun exchange(code: String, clientId: String, verifier: String, redirectUri: String = CLAUDE_CALLBACK, resource: String? = MCP_RESOURCE): OAuthAnswer =
        form(
            "/oauth/token",
            mapOf("grant_type" to "authorization_code", "code" to code, "client_id" to clientId, "code_verifier" to verifier, "redirect_uri" to redirectUri, "resource" to resource),
        )

    suspend fun refresh(refreshToken: String, clientId: String, scope: String? = null): OAuthAnswer =
        form("/oauth/token", mapOf("grant_type" to "refresh_token", "refresh_token" to refreshToken, "client_id" to clientId, "resource" to MCP_RESOURCE, "scope" to scope))
}

internal fun ApplicationTestBuilder.oauthClient(address: String = "198.51.100.90"): OAuthClientSim =
    OAuthClientSim(createClient { followRedirects = false }, address)

/** `/oauth/authorize?…` with these parameters (nulls left out), each URL-encoded. */
internal fun authorizePath(
    clientId: String,
    pkce: Pkce?,
    redirectUri: String = CLAUDE_CALLBACK,
    state: String? = "state-123",
    scope: String? = "hiki:read hiki:write offline_access",
    resource: String? = MCP_RESOURCE,
    method: String? = "S256",
    responseType: String = "code",
): String {
    val parameters = listOf(
        "response_type" to responseType, "client_id" to clientId, "redirect_uri" to redirectUri, "state" to state,
        "code_challenge" to pkce?.challenge, "code_challenge_method" to method, "scope" to scope, "resource" to resource,
    )
    return "/oauth/authorize?" + parameters.filter { it.second != null }.joinToString("&") { (name, value) -> "$name=${value!!.encodeURLParameter()}" }
}

/**
 * Where a Connected / Not connected page goes on to (ui-oauth.md screen 4): its manual link, which must equal its
 * `refresh` target (both HTML-escaped in the page).
 */
internal fun returnUrlOf(page: String): String {
    fun unescape(text: String) = text.replace("&quot;", "\"").replace("&#39;", "'").replace("&lt;", "<").replace("&gt;", ">").replace("&amp;", "&")
    val link = Regex("""<a id="return" href="([^"]*)"""").find(page)?.groupValues?.get(1) ?: error("no return link in ${page.take(400)}")
    val refresh = Regex("""<meta http-equiv="refresh" content="\d+;url=([^"]*)"""").find(page)?.groupValues?.get(1) ?: error("no refresh in ${page.take(400)}")
    assertEquals(unescape(link), unescape(refresh), "the refresh and the link go to the same place")
    return unescape(link)
}

/** The query parameters of a redirect's `Location` (decoded). */
internal fun queryOf(location: String): Map<String, String> =
    location.substringAfter('?', "").split('&').filter { it.isNotEmpty() }.associate { pair ->
        val (name, value) = pair.split('=', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
        java.net.URLDecoder.decode(name, Charsets.UTF_8) to java.net.URLDecoder.decode(value, Charsets.UTF_8)
    }

/** What a finished consent gave: the redirect's parameters and the token answer. */
internal class Connected(val clientId: String, val code: String, val tokens: OAuthAnswer, val agentId: String) {
    val accessToken: String get() = tokens.string("access_token")!!
    val refreshToken: String get() = tokens.string("refresh_token")!!
}

/**
 * The whole flow as [person] would go through it: the client sends them to `/oauth/authorize`, they see the consent
 * page and press Allow with [fields] (the form's own fields added), and the client exchanges the code.
 */
internal suspend fun connect(
    fixture: HostedCanaryFixture,
    person: Browser,
    client: OAuthClientSim,
    clientId: String,
    fields: Map<String, String> = mapOf("agent" to "new", "agentName" to "Claude", "allowWrite" to "true"),
    scope: String = "hiki:read hiki:write offline_access",
    redirectUri: String = CLAUDE_CALLBACK,
    agentName: String = fields["agentName"] ?: "Claude",
): Connected {
    val pkce = Pkce()
    val opened = person.get(authorizePath(clientId, pkce, redirectUri = redirectUri, scope = scope))
    assertEquals(HttpStatusCode.SeeOther, opened.status, person.lastBody)
    val consentPath = assertNotNull(opened.headers[HttpHeaders.Location])
    assertTrue(consentPath.startsWith("/oauth/authorize?request="), consentPath)
    val consent = person.get(consentPath)
    assertEquals(HttpStatusCode.OK, consent.status, person.lastBody)
    val decided = person.post("/oauth/authorize", fields + mapOf("request" to queryOf(consentPath).getValue("request"), "action" to "allow"))
    assertEquals(HttpStatusCode.OK, decided.status, person.lastBody)
    val location = returnUrlOf(person.lastBody)
    assertTrue(location.startsWith(redirectUri.substringBefore("://") + "://"), location)
    val query = queryOf(location)
    assertEquals("state-123", query["state"], "state round trip")
    assertEquals(TEST_ORIGIN, query["iss"], "RFC 9207 iss")
    val code = assertNotNull(query["code"], location)
    val tokens = client.exchange(code, clientId, pkce.verifier, redirectUri)
    assertEquals(HttpStatusCode.OK, tokens.status, tokens.text)
    val agentId = if (fields["agent"] == "new" || fields["agent"] == null) {
        fixture.accounts.agents.agentsOf(person.userId(fixture)).last { it.name == agentName }.id.value
    } else {
        fields.getValue("agent")
    }
    return Connected(clientId, code, tokens, agentId)
}

/** The fixture's user id of [this] browser (Felix, Maria or the admin). */
internal fun Browser.userId(fixture: HostedCanaryFixture) = when (this) {
    fixture.felix -> fixture.felixId
    fixture.maria -> fixture.mariaId
    fixture.admin -> fixture.adminId
    else -> error("unknown browser")
}

/** A fake network for Client ID Metadata Documents: names resolve as listed, documents answer as stored. */
internal class FakeMetadataTransport : ClientMetadataTransport {
    val addresses = HashMap<String, List<String>>()
    val documents = HashMap<String, ClientMetadataResponse>()
    val fetched = ArrayList<Pair<String, String>>()

    override suspend fun resolve(host: String): List<String> = addresses[host].orEmpty()

    override suspend fun get(url: String, address: String, maxBytes: Int, timeout: Duration): ClientMetadataResponse? {
        fetched += url to address
        return documents[url]
    }

    /** A valid document at [url] (a public client), served from a public address. */
    fun publish(url: String, redirectUris: List<String>, name: String = "ChatGPT", address: String = "93.184.215.14", extra: String = "", cacheControl: String? = "max-age=3600") {
        addresses[io.hiki.server.accounts.OAuthRedirects.hostOf(url)] = listOf(address)
        val body = """{"client_id":"$url","client_name":"$name","redirect_uris":[${redirectUris.joinToString(",") { "\"$it\"" }}],"grant_types":["authorization_code","refresh_token"],"response_types":["code"],"token_endpoint_auth_methods_supported":["none","private_key_jwt"],"token_endpoint_auth_method":"private_key_jwt"$extra}"""
        documents[url] = ClientMetadataResponse(200, "application/json", cacheControl, body.encodeToByteArray())
    }
}
