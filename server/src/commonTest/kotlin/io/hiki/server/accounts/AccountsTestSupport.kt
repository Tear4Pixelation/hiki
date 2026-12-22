package io.hiki.server.accounts

import io.hiki.server.AccountsKey
import io.hiki.server.ServerConfig
import io.hiki.server.freshDataDirectory
import io.hiki.server.hikiModule
import io.hiki.server.newServerSecret
import io.hiki.server.prepareDataDirectory
import io.hiki.server.crypto.Argon2Cost
import io.ktor.client.HttpClient
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.forms.submitForm
import io.ktor.client.request.forms.submitFormWithBinaryData
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.encodeURLParameter
import io.ktor.http.parameters
import io.ktor.server.testing.ApplicationTestBuilder
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

/** A clock the tests move by hand. */
internal class TestClock(var current: Instant = Instant.parse("2026-11-16T10:00:00Z")) : Clock {
    override fun now(): Instant = current

    fun advance(duration: Duration) {
        current += duration
    }
}

/** Argon2id cheap enough for many sign-ins per test; the real cost is tested in `IdentityCryptoTest`. */
internal val CHEAP_COST = Argon2Cost(memoryKiB = 64, iterations = 1)

internal const val TEST_ORIGIN = "https://hiki.test"
internal const val TEST_HOST = "hiki.test"
internal const val GOOD_PASSWORD = "a long and unusual passphrase"

/** The admin account's username in tests (M9.7: setup step 1; the first person's own account is "admin" by default). */
internal const val ADMIN_ACCOUNT = "serveradmin"

internal fun clientAt(address: String) = ClientAddresses.describe(address)

/** [Accounts] on a fresh `accounts.db` with a test clock and cheap hashes, for service-level tests. */
internal class AccountsHarness(val clock: TestClock = TestClock()) {
    val directory: String = freshDataDirectory().also(::prepareDataDirectory)
    val accounts = Accounts(AccountsDatabase.open(directory), AccountsConfig(TEST_ORIGIN, passwordCost = CHEAP_COST), clock, newServerSecret())

    /** A distinct network per call, so tests that make many attempts don't run into the per-network limit by accident. */
    private var nextClient = 1
    fun freshClient(): ClientAddress = clientAt("198.51.100.${nextClient++ % 250 + 1}")

    /**
     * The first admin **as a server set up before M9.7 has it** (accounts.md item 19's transition): a person's account
     * holding the server role, the Owner of the server's organization, signed in. Service tests that need someone who
     * both administers and owns content use it (a supported state until the admin account exists); [adminAccount]
     * creates the admin account through the setup link, as a new server's setup does.
     */
    suspend fun firstAdmin(username: String = "admin", password: String = GOOD_PASSWORD): Pair<User, NewSession> {
        val phc = accounts.hasher.hash(password)
        val now = clock.now()
        val client = freshClient()
        return accounts.database.transaction {
            val user = insertUser(username, "The Admin", ServerRole.Admin, UserStatus.Active, now)
            joinServerOrganization(user, now, accounts.config.serverName)
            setPassword(user.id, phc, now)
            val session = with(accounts.sessions) { insertSession(SessionKind.Browser, user, "Test browser", client, recentAuth = true) }
            userById(user.id)!! to session
        }.also { accounts.organizations.reloadRoster() }
    }

    /** M9.7: the admin account, through the setup link (a new server's setup step 1, or the transition's CLI link). */
    suspend fun adminAccount(username: String = ADMIN_ACCOUNT, password: String = GOOD_PASSWORD): Pair<User, NewSession> {
        val link = assertNotNull(accounts.enrolment.newFirstAdminSetupLink(Actor.System))
        val result = accounts.enrolment.completeSetup(link.token(), username, "", password, password, freshClient(), "Test browser")
        val created = assertIs<EnrolmentResult.Created>(result, "$result")
        return created.user to created.session
    }

    /** An ordinary account with a password, created by [admin] and set up through its setup link. */
    suspend fun member(admin: User, username: String, password: String = GOOD_PASSWORD, role: ServerRole = ServerRole.User): Pair<User, NewSession> {
        val (_, link) = assertIs<AdminResult.Done<Pair<User, IssuedLink>>>(accounts.admin.createAccount(username, username.replaceFirstChar { it.uppercase() }, role, Actor.Person(admin.id, null))).value
        val result = accounts.enrolment.completeSetup(link.token(), null, username.replaceFirstChar { it.uppercase() }, password, password, freshClient(), "Test browser")
        val created = assertIs<EnrolmentResult.Created>(result, "$result")
        return created.user to created.session
    }

    suspend fun authenticated(session: NewSession): AuthenticatedSession =
        assertIs<SessionLookup.Valid>(accounts.sessions.authenticate(session.secret, session.kind, freshClient())).authenticated
}

/** Runs [body] on a fresh [AccountsHarness] and closes it. */
internal fun accountsTest(body: suspend AccountsHarness.() -> Unit) = kotlinx.coroutines.runBlocking {
    val harness = AccountsHarness()
    try {
        harness.body()
    } finally {
        harness.accounts.close()
    }
}

/** The token of an issued link (the last path segment). */
internal fun IssuedLink.token(): String = path.substringAfterLast('/')

/** A hosted server on the Ktor test host, with the setup link it announced; [dataDirectory] may hold a local server's data (A12). */
internal class HostedServer(
    val clock: TestClock = TestClock(),
    dataDirectory: String = freshDataDirectory(),
    limits: io.hiki.server.ServerLimits = io.hiki.server.ServerLimits(),
    private val faviconTransport: io.hiki.server.favicons.FaviconTransport? = null,
    /** docs/publish.md §11.3: the custom address DNS check's lookups (tests never touch DNS; default: nothing resolves). */
    private val addressResolver: (String) -> List<String> = { emptyList() },
    /** docs/publish.md §11.3: the custom address HTTPS check (default: not checked). */
    private val addressHttps: io.hiki.server.publish.AddressHttpsClient? = null,
) {
    val config = ServerConfig(dataDirectory = dataDirectory, publicOrigin = TEST_ORIGIN, trustedProxies = setOf("localhost", "127.0.0.1"), limits = limits)
    var announcedSetupPath: String? = null

    fun install(builder: ApplicationTestBuilder) {
        builder.application {
            hikiModule(
                config,
                announce = { line -> announcedSetupPath = Regex("/setup/[A-Za-z0-9_-]+").find(line)?.value },
                tuning = AccountsTuning(CHEAP_COST, clock, backupSchedule = false, faviconTransport = faviconTransport, addressResolver = addressResolver, addressHttps = addressHttps),
            )
        }
    }

    fun accounts(builder: ApplicationTestBuilder): Accounts = builder.application.attributes[AccountsKey]
}

/**
 * A browser on the test host: no redirects followed, its own cookie jar (the test host is plain http, so `Secure`
 * cookies are carried by hand), its own network address (`X-Forwarded-For` from the trusted test peer), `Origin` on
 * every POST, and the CSRF field of the last page it saw.
 */
internal class Browser(private val http: HttpClient, val address: String = "192.0.2.10", val origin: String = TEST_ORIGIN) {
    val cookies = LinkedHashMap<String, String>()
    val setCookies = ArrayList<String>()

    /** Sent on every request when set (the session's device name comes from it). */
    var userAgent: String? = null
    var lastBody: String = ""

    /** The `Host` header sent (a custom address's host to read its sites, docs/publish.md §11.7). */
    var host: String = TEST_HOST

    val csrf: String get() = assertNotNull(Regex("""name="csrf" value="([^"]+)"""").find(lastBody), "no csrf field in: $lastBody").groupValues[1]

    private fun io.ktor.client.request.HttpRequestBuilder.common() {
        header(HttpHeaders.Host, host)
        header("X-Forwarded-For", address)
        userAgent?.let { header(HttpHeaders.UserAgent, it) }
        if (cookies.isNotEmpty()) header(HttpHeaders.Cookie, cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
    }

    private suspend fun remember(response: HttpResponse): HttpResponse {
        for (cookie in response.headers.getAll(HttpHeaders.SetCookie).orEmpty()) {
            setCookies += cookie
            val (name, value) = cookie.substringBefore(';').split('=', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
            if ("Max-Age=0" in cookie || value.isEmpty()) cookies.remove(name) else cookies[name] = value
        }
        // Binary bodies (fonts, images) aren't text; Ktor on Native refuses to decode them.
        lastBody = runCatching { response.bodyAsText() }.getOrDefault("")
        return response
    }

    suspend fun get(path: String, configure: io.ktor.client.request.HttpRequestBuilder.() -> Unit = {}): HttpResponse =
        remember(http.get(path) { common(); configure() })

    /**
     * A form post with the last page's CSRF token (unless [csrf] says otherwise; null leaves it out), `Origin:
     * [originHeader]` (unless [withOrigin] is false) and any [extraHeaders] (such as a `Referer`).
     */
    suspend fun post(
        path: String,
        fields: Map<String, String>,
        csrf: String? = this.csrf,
        withOrigin: Boolean = true,
        originHeader: String = origin,
        extraHeaders: Map<String, String> = emptyMap(),
    ): HttpResponse {
        val response = http.submitForm(path, parameters {
            fields.forEach { (name, value) -> append(name, value) }
            if (csrf != null) append("csrf", csrf)
        }) {
            common()
            if (withOrigin) header(HttpHeaders.Origin, originHeader)
            extraHeaders.forEach { (name, value) -> header(name, value) }
        }
        return remember(response)
    }

    /** A `multipart/form-data` post (setup step 3, the admin image endpoint) with the last page's CSRF token and a file part. */
    suspend fun postMultipart(path: String, fields: Map<String, String>, fileName: String? = null, file: ByteArray? = null, csrf: String? = this.csrf): HttpResponse {
        val response = http.submitFormWithBinaryData(
            path,
            io.ktor.client.request.forms.formData {
                fields.forEach { (name, value) -> append(name, value) }
                if (csrf != null) append("csrf", csrf)
                if (file != null) {
                    append("icon", file, io.ktor.http.Headers.build {
                        append(HttpHeaders.ContentDisposition, "filename=\"${fileName ?: "image"}\"")
                        append(HttpHeaders.ContentType, "application/octet-stream")
                    })
                }
            },
        ) {
            common()
            header(HttpHeaders.Origin, origin)
        }
        return remember(response)
    }

    suspend fun request(method: HttpMethod, path: String, configure: io.ktor.client.request.HttpRequestBuilder.() -> Unit = {}): HttpResponse =
        remember(http.request(path) { this.method = method; common(); if (method != HttpMethod.Get) header(HttpHeaders.Origin, origin); configure() })

    /** Follows a 303 once. */
    suspend fun follow(response: HttpResponse): HttpResponse {
        assertEquals(303, response.status.value, lastBody)
        return get(assertNotNull(response.headers[HttpHeaders.Location]))
    }
}

internal fun ApplicationTestBuilder.browser(address: String = "192.0.2.10"): Browser =
    Browser(createClient { followRedirects = false; defaultRequest { } }, address)

/**
 * Sets a new server up through the announced setup link (M9.7, ui-admin-merged.md §5): step 1 the admin account
 * ([adminAccountUsername], its cookie scoped to `/admin`), step 2 the first person's own account [username] ("The Admin"),
 * the organization's Owner. [browser] ends signed in as both: the admin account under `/admin`, the person everywhere
 * else (the test browser sends every cookie on every path; the server reads the admin cookie only under `/admin`).
 */
internal suspend fun firstAdminThroughSetup(
    server: HostedServer,
    browser: Browser,
    username: String = "admin",
    password: String = GOOD_PASSWORD,
    adminAccountUsername: String = ADMIN_ACCOUNT,
) {
    val setupPath = assertNotNull(server.announcedSetupPath, "the server announced no setup link")
    browser.get(setupPath)
    val created = browser.post(setupPath, mapOf("username" to adminAccountUsername, "password" to password, "confirm" to password))
    assertEquals(303, created.status.value, browser.lastBody)
    browser.get(AdminAccountPaths.FIRST_OWNER)
    val owner = browser.post(AdminAccountPaths.FIRST_OWNER, mapOf("username" to username, "displayName" to "The Admin", "password" to password, "confirm" to password))
    assertEquals(303, owner.status.value, browser.lastBody)
}

/** Signs [browser] in through `/login` (no 2FA). */
internal suspend fun signInThroughLogin(browser: Browser, username: String, password: String = GOOD_PASSWORD, next: String? = null): HttpResponse {
    browser.get("/login" + (next?.let { "?next=" + it.encodeURLParameter() } ?: ""))
    return browser.post("/login", buildMap {
        put("username", username)
        put("password", password)
        if (next != null) put("next", next)
    })
}

/**
 * Signs [browser] in as the admin account (M9.7) through the admin area's sign-in card, which shows even while a
 * person's own account is signed in in the same browser; the answer sets only the `/admin`-scoped cookie.
 */
internal suspend fun signInAsAdminAccount(browser: Browser, username: String = ADMIN_ACCOUNT, password: String = GOOD_PASSWORD, next: String? = null): HttpResponse {
    browser.get(AdminAccountPaths.LOGIN + (next?.let { "?next=" + it.encodeURLParameter() } ?: ""))
    return browser.post(AdminAccountPaths.LOGIN, buildMap {
        put("username", username)
        put("password", password)
        if (next != null) put("next", next)
    })
}
