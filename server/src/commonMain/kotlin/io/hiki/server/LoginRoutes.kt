package io.hiki.server

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.contentType
import io.ktor.server.request.receiveParameters
import io.ktor.server.response.header
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post

/**
 * The plain-HTML login (docs/operations.md §8, VISION.md: password managers cannot see into the canvas UI). No
 * JavaScript, no external resources. `POST /login` sets an HttpOnly, SameSite=Strict session cookie (`Secure` over
 * https). `/` is the web app ([webApp]) for signed-in browsers, else a plain "signed in" page.
 */
internal fun Route.loginRoutes(security: ServerSecurity, webApp: WebAppFiles? = null) {
    get("/login") {
        call.respondHtml(HttpStatusCode.OK, loginPage(message = null))
    }

    post("/login") {
        if (!call.request.contentType().match(ContentType.Application.FormUrlEncoded)) {
            return@post call.respondHtml(HttpStatusCode.UnsupportedMediaType, loginPage("Unsupported form encoding."))
        }
        val candidate = call.receiveParameters()["token"].orEmpty().trim()
        when (val outcome = security.login(candidate)) {
            is LoginOutcome.SignedIn -> {
                call.response.header(HttpHeaders.SetCookie, security.sessionCookieHeader(outcome.sessionId))
                call.response.header(HttpHeaders.Location, "/")
                call.respondText("", status = HttpStatusCode.SeeOther)
            }
            LoginOutcome.WrongToken -> call.respondHtml(HttpStatusCode.Unauthorized, loginPage("That token is not correct."))
            LoginOutcome.Throttled ->
                call.respondHtml(HttpStatusCode.TooManyRequests, loginPage("Too many attempts. Wait a minute and try again."))
        }
    }

    post("/logout") {
        call.request.cookies[SESSION_COOKIE]?.let { security.logout(it) }
        call.response.header(HttpHeaders.SetCookie, security.sessionCookieHeader("", maxAge = kotlin.time.Duration.ZERO))
        call.response.header(HttpHeaders.Location, "/login")
        call.respondText("", status = HttpStatusCode.SeeOther)
    }

    get("/") {
        if (security.authenticate(call) == null) {
            call.response.header(HttpHeaders.Location, "/login")
            return@get call.respondText("", status = HttpStatusCode.SeeOther)
        }
        val index = webApp?.index()
        if (webApp != null && index != null) call.respondWebAppFile(webApp, index) else call.respondHtml(HttpStatusCode.OK, signedInPage())
    }
}

private suspend fun io.ktor.server.application.ApplicationCall.respondHtml(status: HttpStatusCode, html: String) {
    response.header("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; form-action 'self'; frame-ancestors 'none'")
    response.header("X-Frame-Options", "DENY")
    response.header(HttpHeaders.CacheControl, "no-store")
    respondText(html, ContentType.Text.Html.withParameter("charset", "utf-8"), status)
}

private const val PAGE_STYLE = "body{font-family:system-ui,sans-serif;max-width:24rem;margin:4rem auto;padding:0 1rem;color:#1d1b20}" +
    "label{display:block;margin:1rem 0 .25rem}input{width:100%;box-sizing:border-box;padding:.5rem;font:inherit}" +
    "button{margin-top:1rem;padding:.5rem 1rem;font:inherit}.message{color:#b3261e}" +
    "@media (prefers-color-scheme:dark){body{background:#141218;color:#e6e0e9}}"

/** [message] is one of our fixed strings, never user input, so nothing needs escaping. */
private fun loginPage(message: String?): String = """
    <!doctype html>
    <html lang="en">
    <head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
    <title>Sign in · Hiki</title><style>$PAGE_STYLE</style></head>
    <body>
    <h1>Sign in to Hiki</h1>
    ${if (message != null) "<p class=\"message\" role=\"alert\">$message</p>" else ""}
    <form method="post" action="/login">
    <input type="text" name="username" value="hiki" autocomplete="username" hidden>
    <label for="token">Access token</label>
    <input id="token" type="password" name="token" autocomplete="current-password" required autofocus>
    <button type="submit">Sign in</button>
    </form>
    <p>The token is in the file <code>$TOKEN_FILE_NAME</code> in the server's data directory.</p>
    </body>
    </html>
""".trimIndent()

private fun signedInPage(): String = """
    <!doctype html>
    <html lang="en">
    <head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
    <title>Hiki</title><style>$PAGE_STYLE</style></head>
    <body>
    <h1>Hiki server</h1>
    <p>You are signed in.</p>
    <form method="post" action="/logout"><button type="submit">Sign out</button></form>
    </body>
    </html>
""".trimIndent()
