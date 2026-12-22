package io.hiki.server.accounts

import io.hiki.core.sync.SyncApi
import io.hiki.server.crypto.Base32
import io.hiki.server.crypto.Totp
import io.hiki.server.crypto.sha256
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.encodeURLParameter
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import kotlin.io.encoding.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * The real served pages (ui-login.md, approved revision 11) on the Ktor test host: every page and state, its status,
 * its key content, PRG, the forms working without the script (the test browser never runs it), the assets and the
 * CSP hash of the one script.
 */
class AuthPagesTest {
    private fun hostedTest(body: suspend ApplicationTestBuilder.(HostedServer) -> Unit) = testApplication {
        val server = HostedServer()
        server.install(this)
        startApplication()
        body(server)
    }

    /** Every `<form>` of [page]: its method, action and whether it carries the CSRF field. */
    private fun forms(page: String): List<Triple<String, String, Boolean>> =
        Regex("""<form id="([^"]+)" method="(post|get)" action="([^"]*)"[^>]*>(.*?)</form>""", RegexOption.DOT_MATCHES_ALL).findAll(page).map { match ->
            Triple(match.groupValues[2], match.groupValues[3], "name=\"csrf\"" in match.groupValues[4])
        }.toList()

    private fun assertPostFormsCarryCsrf(page: String) {
        val found = forms(page)
        assertTrue(found.isNotEmpty(), "a page with a form")
        for ((method, action, csrf) in found) if (method == "post") assertTrue(csrf, "the post form to $action carries csrf")
        // Submit buttons outside a form point at one with form="…" (the phone's pinned column).
        val ids = Regex("""<form id="([^"]+)"""").findAll(page).map { it.groupValues[1] }.toSet()
        for (target in Regex("""<button type="submit"[^>]* form="([^"]+)"""").findAll(page).map { it.groupValues[1] }) assertTrue(target in ids, "form=$target exists")
    }

    private fun title(page: String): String = assertNotNull(Regex("""<h1 class="ttl">([^<]*)</h1>""").find(page), page.take(300)).groupValues[1]

    @Test
    fun theOneScriptIsServedAndAllowedByTheHashOfItsBytes() = hostedTest { _ ->
        val browser = browser()
        val policy = browser.get("/login").headers["Content-Security-Policy"]!!
        val loginPage = browser.lastBody
        val scriptPath = assertNotNull(Regex("""<script src="(/_hiki/hiki\.[0-9a-f]{12}\.js)" integrity="(sha256-[^"]+)">""").find(browser.lastBody)).groupValues
        val served = browser.get(scriptPath[1])
        assertEquals(HttpStatusCode.OK, served.status)
        val bytes = served.readRawBytes()
        val hash = "sha256-" + Base64.encode(sha256(bytes))
        assertEquals(hash, scriptPath[2], "integrity is the served bytes' hash")
        assertTrue("script-src '$hash';" in policy, policy)
        assertEquals("public, max-age=31536000, immutable", served.headers[HttpHeaders.CacheControl])
        assertEquals("nosniff", served.headers["X-Content-Type-Options"])
        assertTrue(served.headers[HttpHeaders.ContentType]!!.startsWith("text/javascript"))
        // The stylesheet and the fonts it names.
        val cssPath = assertNotNull(Regex("""<link rel="stylesheet" href="(/_hiki/hiki-auth\.[0-9a-f]{12}\.css)">""").find(loginPage)).groupValues[1]
        browser.get(cssPath)
        val css = browser.lastBody
        assertTrue("--surface-container-highest" in css && "@container vp (max-width:599px)" in css)
        val fonts = Regex("""url\((/_hiki/fonts/[a-z0-9.-]+\.ttf)\)""").findAll(css).map { it.groupValues[1] }.toList()
        assertEquals(2, fonts.size, "Inter (one variable file, every weight) and JetBrains Mono")
        val font = browser.get(fonts.first())
        assertEquals(HttpStatusCode.OK, font.status)
        assertEquals("font/ttf", font.headers[HttpHeaders.ContentType])
        assertTrue(font.readRawBytes().size > 100_000, "the app's own Inter file")
        assertEquals(HttpStatusCode.NotFound, browser.get("/_hiki/hiki.000000000000.js").status, "only the current names")
        assertEquals(HttpStatusCode.NotFound, browser.get("/_hiki/fonts/inter-400.ttf").status)
    }

    @Test
    fun theSetupStepsThroughToDone() = hostedTest { server ->
        val browser = browser()
        val setupPath = assertNotNull(server.announcedSetupPath)
        browser.get(setupPath)
        assertEquals("Create the admin account", title(browser.lastBody))
        assertTrue("Step 1 of 3" in browser.lastBody && "New Hiki server" in browser.lastBody && "Setting up" in browser.lastBody)
        assertPostFormsCarryCsrf(browser.lastBody)
        // Errors: one line inside the segment, the values kept, no password echoed.
        val refused = browser.post(setupPath, mapOf("username" to "Jan Müller", "password" to "password1234", "confirm" to "password1234"))
        assertEquals(HttpStatusCode.UnprocessableEntity, refused.status)
        assertTrue("Use lowercase letters, digits, dot, dash or underscore" in browser.lastBody, browser.lastBody)
        assertTrue("value=\"Jan Müller\"" in browser.lastBody && "password1234" !in browser.lastBody)
        assertEquals("setup-1", Regex("""data-step="([^"]+)"""").find(browser.lastBody)!!.groupValues[1], "the same step: no motion")
        // M9.7: step 1 is the admin account; its 2FA (offered, skippable) lives under /admin, its cookie's path.
        val created = browser.post(setupPath, mapOf("username" to "root", "password" to GOOD_PASSWORD, "confirm" to GOOD_PASSWORD))
        assertEquals("/admin/account/2fa?flow=admin-setup", created.headers[HttpHeaders.Location])
        browser.get("/admin/account/2fa?flow=admin-setup")
        assertEquals("Two-step verification", title(browser.lastBody))
        assertTrue("Step 1 of 3" in browser.lastBody && "href=\"/admin/account/owner\"" in browser.lastBody, "Skip for now goes to step 2")
        assertTrue("For the admin account <b>root</b>" in browser.lastBody, browser.lastBody)
        browser.get("/admin/account/2fa?flow=admin-setup&step=scan")
        assertEquals("Scan the code", title(browser.lastBody))
        val key = Regex("""data-copy-text="([A-Z2-7]+)"""").find(browser.lastBody)!!.groupValues[1]
        assertTrue(Regex("""<div class="qr"><svg viewBox="0 0 (\d+) \1" shape-rendering="crispEdges"""").containsMatchIn(browser.lastBody))
        assertTrue("href=\"/admin/account/owner\"" in browser.lastBody, "Skip on the scan step too")
        val wrong = browser.post("/admin/account/2fa", mapOf("code" to "000000", "flow" to "admin-setup"))
        assertEquals(HttpStatusCode.Unauthorized, wrong.status)
        assertTrue("That code didn’t match. Check your phone’s clock" in browser.lastBody)
        val secret = Base32.decode(key)!!
        browser.post("/admin/account/2fa", mapOf("code" to Totp.codeAt(secret, Totp.stepAt(server.clock.now().epochSeconds)), "flow" to "admin-setup"))
        assertEquals("Save your recovery codes", title(browser.lastBody))
        assertTrue("""<form id="stepform" method="get" action="/admin/account/owner">""" in browser.lastBody, "Continue without script: a plain form")
        assertTrue("""<input type="checkbox" class="cb" required>""" in browser.lastBody, "the required checkbox, native")
        assertTrue("download=\"hiki-recovery-codes.txt\"" in browser.lastBody && "href=\"data:text/plain;charset=utf-8," in browser.lastBody)
        assertTrue(Regex("""data-copy="#codes"[^>]* hidden data-js-only""").containsMatchIn(browser.lastBody), "Copy only with the script")
        // Step 2: the first person's own account, the Owner (no skip).
        browser.get("/admin/account/owner")
        assertEquals("Your own account", title(browser.lastBody))
        assertTrue("Step 2 of 3" in browser.lastBody)
        val owner = browser.post("/admin/account/owner", mapOf("displayName" to "Jan", "username" to "jan", "password" to GOOD_PASSWORD, "confirm" to GOOD_PASSWORD))
        assertEquals("/setup/server", owner.headers[HttpHeaders.Location], browser.lastBody)
        // Step 3 and done (without an image: a plain urlencoded post also works).
        browser.get("/setup/server")
        assertEquals("Your server", title(browser.lastBody))
        assertTrue("Step 3 of 3" in browser.lastBody && "enctype=\"multipart/form-data\"" in browser.lastBody)
        assertTrue("Set with HIKI_PUBLIC_ORIGIN" in browser.lastBody && "value=\"$TEST_ORIGIN\" placeholder=\" \" autocomplete=\"off\" readonly" in browser.lastBody)
        assertEquals("img-src 'self' blob:", browser.get("/setup/server").headers["Content-Security-Policy"]!!.split("; ").first { it.startsWith("img-src") })
        val badName = browser.postMultipart("/setup/server", mapOf("serverName" to "", "dailyBackups" to "true"))
        assertEquals(HttpStatusCode.UnprocessableEntity, badName.status)
        assertTrue("Enter a name of 1 to 64 characters" in browser.lastBody)
        val finished = browser.postMultipart("/setup/server", mapOf("serverName" to "Hiki at home", "dailyBackups" to "true"))
        assertEquals("/setup/done", finished.headers[HttpHeaders.Location])
        browser.get("/setup/done")
        assertEquals("Hiki at home is ready", title(browser.lastBody))
        assertTrue("@jan" in browser.lastBody && "The first backup runs tonight at 03:00." in browser.lastBody && "Signed in to" in browser.lastBody)
        assertTrue(">HH</div>" in browser.lastBody, "the initials stand in without an image")
        // The used link.
        val later = browser("192.0.2.77")
        assertEquals(HttpStatusCode.NotFound, later.get(setupPath).status)
        assertEquals("This setup link doesn’t work", title(later.lastBody))
        assertTrue("hiki-server admin setup-link" in later.lastBody && "href=\"/login\"" in later.lastBody)
    }

    @Test
    fun signInStatesAndTheSecondStep() = hostedTest { server ->
        val admin = browser()
        firstAdminThroughSetup(server, admin)
        val visitor = browser("192.0.2.40")
        visitor.get("/login")
        assertEquals("Sign in", title(visitor.lastBody))
        assertTrue("Forgot your password? Ask an admin of this server for a reset link." in visitor.lastBody && "Create account" !in visitor.lastBody)
        assertPostFormsCarryCsrf(visitor.lastBody)
        visitor.get("/login?m=signedOut")
        assertTrue("You signed out." in visitor.lastBody)
        visitor.get("/login?m=ended")
        assertTrue("Your session ended. Sign in again to continue." in visitor.lastBody)
        visitor.get("/login?m=expired")
        assertEquals("Sign-in timed out", title(visitor.lastBody))
        visitor.get("/login?m=passwordReset&login_hint=admin")
        assertEquals("Password changed", title(visitor.lastBody))
        assertTrue("href=\"/login?login_hint=admin\"" in visitor.lastBody)
        // Wrong password: the banner, the username kept, the password cleared.
        val wrong = signInThroughLogin(visitor, "admin", "not the password at all")
        assertEquals(HttpStatusCode.Unauthorized, wrong.status)
        assertTrue("Username or password is incorrect." in visitor.lastBody && "value=\"admin\"" in visitor.lastBody && "not the password" !in visitor.lastBody)
        // Too many attempts: the warning banner with the absolute time (the script adds the countdown).
        val attacker = browser("203.0.113.9")
        repeat(10) { signInThroughLogin(attacker, "user$it", "guess number $it") }
        val limited = signInThroughLogin(attacker, "admin", GOOD_PASSWORD)
        assertEquals(HttpStatusCode.TooManyRequests, limited.status)
        assertTrue(Regex("""Try again after <time datetime="[^"]+" data-countdown>\d\d:\d\d UTC</time>\.""").containsMatchIn(attacker.lastBody), attacker.lastBody)
        // Sign-up open shows Create account.
        val accounts = server.accounts(this)
        accounts.admin.updateSettings(Actor.Person(accounts.userByUsername("admin")!!.id, null), signupOpen = true)
        visitor.get("/login")
        assertTrue("href=\"/signup\"" in visitor.lastBody)
        // The second step.
        admin.get("/account/2fa?flow=account")
        val secret = Base32.decode(Regex("""data-copy-text="([A-Z2-7]+)"""").find(admin.lastBody)!!.groupValues[1])!!
        admin.post("/account/2fa", mapOf("code" to Totp.codeAt(secret, Totp.stepAt(server.clock.now().epochSeconds)), "flow" to "account"))
        assertEquals("Save your recovery codes", title(admin.lastBody))
        val codes = Regex("[A-Z2-7]{4}-[A-Z2-7]{4}-[A-Z2-7]{4}-[A-Z2-7]{4}").findAll(admin.lastBody).map { it.value }.toList()
        server.clock.advance(30.seconds)
        val phone = browser("192.0.2.41")
        assertEquals("/login/2fa", signInThroughLogin(phone, "admin").headers[HttpHeaders.Location])
        phone.get("/login/2fa")
        assertEquals("Two-step verification", title(phone.lastBody))
        assertTrue("Enter the code from your authenticator app." in phone.lastBody && "href=\"/login/2fa?method=recovery\"" in phone.lastBody && "@admin" in phone.lastBody)
        assertEquals(HttpStatusCode.Unauthorized, phone.post("/login/2fa", mapOf("code" to "123456")).status)
        assertTrue("That code didn’t work. Type the newest one" in phone.lastBody)
        phone.get("/login/2fa?method=recovery")
        assertTrue("action=\"/login/2fa?method=recovery\"" in phone.lastBody && "Use the authenticator app instead" in phone.lastBody)
        assertEquals(HttpStatusCode.Unauthorized, phone.post("/login/2fa?method=recovery", mapOf("code" to "AAAA-AAAA-AAAA-AAAA")).status)
        assertTrue("That code didn’t work. Each code works once" in phone.lastBody)
        assertEquals(HttpStatusCode.SeeOther, phone.post("/login/2fa?method=recovery", mapOf("code" to codes[0])).status)
        // Down to three codes: the "codes left" page.
        for (index in 1..6) {
            val another = browser("192.0.2.${42 + index}")
            signInThroughLogin(another, "admin")
            another.get("/login/2fa")
            another.post("/login/2fa", mapOf("code" to codes[index]))
            if (index == 6) {
                assertEquals("3 recovery codes left", title(another.lastBody))
                assertPostFormsCarryCsrf(another.lastBody)
                assertTrue("action=\"/account/recovery-codes\"" in another.lastBody)
            }
        }
    }

    @Test
    fun reauthNamesTheActionAndKeepsTheReturnPath() = hostedTest { server ->
        val browser = browser()
        firstAdminThroughSetup(server, browser)
        server.clock.advance(11.minutes)
        browser.get("/reauth?next=" + "/account/2fa".encodeURLParameter())
        assertEquals("Confirm it’s you", title(browser.lastBody))
        assertTrue("To change two-step verification. You won’t be asked again for 10 minutes." in browser.lastBody)
        assertTrue("name=\"next\" value=\"/account/2fa\"" in browser.lastBody && "autocomplete=\"username\" value=\"admin\"" in browser.lastBody)
        assertEquals(HttpStatusCode.Unauthorized, browser.post("/reauth", mapOf("password" to "wrong password here", "next" to "/account/2fa")).status)
        assertTrue("That password isn’t right" in browser.lastBody)
    }

    @Test
    fun appSignInOutcomes() = hostedTest { server ->
        firstAdminThroughSetup(server, browser())
        val browser = browser("192.0.2.60")
        assertEquals(HttpStatusCode.BadRequest, browser.get("/login/app?challenge=x&redirect=https%3A%2F%2Fevil.example&device=d").status)
        assertEquals("This request isn’t valid", title(browser.lastBody))
        assertEquals(HttpStatusCode.Gone, browser.get("/login/app?request=nope").status)
        assertEquals("This request expired", title(browser.lastBody))
        val challenge = base64Url.encode(sha256("y".repeat(64).encodeToByteArray()))
        val opened = browser.get("/login/app?challenge=$challenge&redirect=${"http://127.0.0.1:43123/callback".encodeURLParameter()}&device=jan-thinkpad")
        val requestPath = opened.headers[HttpHeaders.Location]!!
        browser.get("/login?next=" + requestPath.encodeURLParameter())
        assertTrue("To continue to <b>Hiki on jan-thinkpad</b>." in browser.lastBody)
        browser.post("/login", mapOf("username" to "admin", "password" to GOOD_PASSWORD, "next" to requestPath))
        browser.get(requestPath)
        assertEquals("Sign in to Hiki on jan-thinkpad?", title(browser.lastBody))
        assertTrue("Hiki for desktop · asked just now" in browser.lastBody && "name=\"action\" value=\"approve\"" in browser.lastBody)
        assertTrue("""<form id="otheraccount" method="post" action="/logout">""" in browser.lastBody, "Use another account signs out first")
        assertPostFormsCarryCsrf(browser.lastBody)
        val cancelled = browser.post("/login/app/confirm", mapOf("request" to requestPath.substringAfter("request="), "action" to "cancel"))
        assertTrue(cancelled.headers[HttpHeaders.Location]!!.startsWith("http://127.0.0.1:43123/callback?error=access_denied"))
        browser.get("/login/app/done?result=approved&device=jan-thinkpad")
        assertEquals("Signed in on jan-thinkpad", title(browser.lastBody))
        browser.get("/login/app/done?result=cancelled&device=%3Cscript%3E")
        assertTrue("&lt;script&gt; wasn’t signed in" in browser.lastBody, "escaped")
        browser.get("${AppSignInService.APP_LINK_PATH}?code=abc&state=s")
        assertTrue("Hiki should have opened. If not, open it here." in browser.lastBody && "href=\"/app-callback?code=abc&amp;state=s\"" in browser.lastBody)
    }

    @Test
    fun inviteSignupResetAndWelcome() = hostedTest { server ->
        firstAdminThroughSetup(server, browser())
        val accounts = server.accounts(this)
        val admin = accounts.userByUsername("admin")!!
        val actor = Actor.Person(admin.id, null)
        accounts.admin.updateSettings(actor, serverName = "Hiki at home")
        val invite = (accounts.admin.createInvite(InvitePayload(username = "felix"), actor = actor) as AdminResult.Done).value
        val newcomer = browser("192.0.2.80")
        newcomer.get(invite.path)
        assertEquals("Join Hiki at home", title(newcomer.lastBody))
        assertTrue("<b>The Admin</b> invited you. The link works once, until 23 November." in newcomer.lastBody, newcomer.lastBody)
        assertTrue("value=\"felix\"" in newcomer.lastBody && "Chosen by The Admin with the invite" in newcomer.lastBody && "readonly" in newcomer.lastBody)
        val differ = newcomer.post(invite.path, mapOf("displayName" to "Felix", "password" to GOOD_PASSWORD, "confirm" to "something else entirely"))
        assertEquals(HttpStatusCode.UnprocessableEntity, differ.status)
        assertTrue("The passwords don’t match" in newcomer.lastBody)
        val joined = newcomer.post(invite.path, mapOf("displayName" to "Felix", "password" to GOOD_PASSWORD, "confirm" to GOOD_PASSWORD))
        assertEquals("/account/2fa?flow=join", joined.headers[HttpHeaders.Location])
        newcomer.get("/account/2fa?flow=join")
        assertTrue("Joining" in newcomer.lastBody && "Step 2 of 3" !in newcomer.lastBody && "href=\"/welcome\"" in newcomer.lastBody)
        newcomer.get("/welcome")
        assertEquals("Welcome, Felix", title(newcomer.lastBody))
        assertEquals(HttpStatusCode.NotFound, newcomer.get("/invite/not-a-token").status)
        assertEquals("This invite link doesn’t work", title(newcomer.lastBody))
        assertEquals(HttpStatusCode.NotFound, newcomer.get("/setup/done").status, "admins only: the generic 404")
        assertEquals("Not found", title(newcomer.lastBody))
        // Sign-up: off is the generic 404; approval mode says so up front and ends at "Waiting for approval".
        val stranger = browser("192.0.2.81")
        assertEquals(HttpStatusCode.NotFound, stranger.get("/signup").status)
        assertTrue("There’s nothing here, or you don’t have access to it." in stranger.lastBody)
        accounts.admin.updateSettings(actor, signupOpen = true, signupApproval = true)
        stranger.get("/signup")
        assertTrue("An admin approves new accounts before they can be used." in stranger.lastBody && "Creating an account on" in stranger.lastBody)
        stranger.post("/signup", mapOf("username" to "lena.f", "displayName" to "Lena", "password" to GOOD_PASSWORD, "confirm" to GOOD_PASSWORD))
        assertEquals("Waiting for approval", title(stranger.lastBody))
        assertTrue("<b>@lena.f</b> was created." in stranger.lastBody)
        // Reset.
        val reset = (accounts.admin.createResetLink(admin.id, actor) as AdminResult.Done).value
        stranger.get(reset.path)
        assertEquals("Set a new password", title(stranger.lastBody))
        assertTrue("The Admin created this link for you." in stranger.lastBody && "@admin" in stranger.lastBody)
        assertEquals(HttpStatusCode.NotFound, stranger.get("/reset/not-a-token").status)
        assertEquals("This reset link doesn’t work", title(stranger.lastBody))
    }

    @Test
    fun theAccountPageAndItsPostRedirectGets() = hostedTest { server ->
        val browser = browser()
        firstAdminThroughSetup(server, browser)
        val other = browser("192.0.2.33")
        signInThroughLogin(other, "admin")
        browser.get("/account")
        assertEquals("Account &amp; security", title(browser.lastBody))
        assertTrue("This browser" in browser.lastBody && "Sign out everywhere else" in browser.lastBody && "Two-step verification <span class=\"tag w\">Off</span>" in browser.lastBody)
        assertPostFormsCarryCsrf(browser.lastBody)
        browser.get("/account/password")
        assertEquals("Change password", title(browser.lastBody))
        assertEquals(HttpStatusCode.Unauthorized, browser.post("/account/password", mapOf("current" to "not it at all", "password" to "a fresh long passphrase", "confirm" to "a fresh long passphrase")).status)
        assertTrue("That password isn’t right" in browser.lastBody)
        val changed = browser.post("/account/password", mapOf("current" to GOOD_PASSWORD, "password" to "a fresh long passphrase", "confirm" to "a fresh long passphrase"))
        assertEquals("/account?m=passwordChanged", changed.headers[HttpHeaders.Location], "PRG")
        browser.follow(changed)
        assertTrue("Password changed. Your other devices were signed out." in browser.lastBody)
        assertEquals("/account", browser.get("/account/sessions").headers[HttpHeaders.Location])
        assertEquals("/account", browser.get("/").headers[HttpHeaders.Location], "no web app: the account page")
    }

    @Test
    fun everythingUserProvidedIsEscaped() = hostedTest { server ->
        val browser = browser()
        firstAdminThroughSetup(server, browser)
        val accounts = server.accounts(this)
        val admin = accounts.userByUsername("admin")!!
        accounts.admin.updateSettings(Actor.Person(admin.id, null), serverName = "<img src=x onerror=alert(1)>")
        browser.get("/account")
        assertFalse("<img src=x" in browser.lastBody)
        assertTrue("&lt;img src=x onerror=alert(1)&gt;" in browser.lastBody)
        val fresh = browser("192.0.2.70")
        fresh.get("/login?login_hint=" + "\"><script>alert(1)</script>".encodeURLParameter())
        assertFalse("<script>alert" in fresh.lastBody)
    }

    @Test
    fun healthReportsTheServerImage() = hostedTest { _ ->
        val browser = browser()
        browser.get(SyncApi.HEALTH_PATH)
        assertEquals(JsonNull, Json.parseToJsonElement(browser.lastBody).jsonObject["icon"])
        assertEquals(HttpStatusCode.NotFound, browser.get("/server-icon").status)
    }
}
