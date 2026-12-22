package io.hiki.server.accounts

import io.hiki.core.accounts.SessionEndReasons
import io.hiki.core.accounts.SessionEndedBody
import io.hiki.server.ServerSecurity
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.header
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Duration

/**
 * The only ways the identity routes write to a client (listed in `OutgoingPathsTest`): pages built by [AuthPages],
 * JSON bodies of the `@Serializable` identity types in this package (accounts, sessions, tokens; never workspace data),
 * and empty redirects. Identity code never reads a workspace (`OutgoingPathsTest` also checks that this package doesn't
 * touch the sync service, the gate or the feed).
 */
class AuthHtml internal constructor(val html: String, internal val allowBlobImages: Boolean = false)

/**
 * The CSP sources of the one first-party script the served identity pages may run (the user, 2026-11-16: allowed by
 * its hash, as on `/admin`; every form still works without it): the `'sha256-…'` of the exact bytes the server serves
 * ([AuthAssets.script]), computed at startup.
 */
internal val AUTH_PAGE_SCRIPT_SOURCES: List<String> get() = listOf(AuthAssets.scriptSource)

/**
 * The CSP of every served identity page (ui-login.md "Headers on every served page"; A6, A35): no script but
 * [AUTH_PAGE_SCRIPT_SOURCES], the served stylesheet and fonts only, images from this server only (the setup's server
 * image adds `blob:` for the chosen file's preview), forms only to this server, no framing, no base.
 */
internal fun authPagePolicy(formActionSource: String? = null, allowBlobImages: Boolean = false): String =
    "default-src 'none'; script-src ${AUTH_PAGE_SCRIPT_SOURCES.joinToString(" ")}; style-src 'self'; font-src 'self'; " +
        "img-src 'self'${if (allowBlobImages) " blob:" else ""}; form-action 'self'${if (formActionSource != null) " $formActionSource" else ""}; " +
        "frame-ancestors 'none'; base-uri 'none'"

/**
 * Writes an identity page. [formActionSource] widens `form-action` for exactly one more target: the app sign-in's
 * confirm page, whose post redirects to the app's callback (ui-login.md §3: Chrome applies `form-action` to that
 * redirect). [retryAfter] sets `Retry-After` (429).
 */
internal suspend fun ApplicationCall.respondAuthPage(
    page: AuthHtml,
    status: HttpStatusCode = HttpStatusCode.OK,
    formActionSource: String? = null,
    retryAfter: Duration? = null,
) {
    response.header("Content-Security-Policy", authPagePolicy(formActionSource, page.allowBlobImages))
    response.header("X-Frame-Options", "DENY")
    response.header("X-Content-Type-Options", "nosniff")
    // same-origin, not no-referrer: under no-referrer browsers send `Origin: null` with form posts, which the Origin rule
    // (A35) refuses. Other sites still get no Referer, so token paths (A6) never leave the server.
    response.header("Referrer-Policy", "same-origin")
    response.header(HttpHeaders.CacheControl, "no-store")
    retryAfter?.let { response.header(HttpHeaders.RetryAfter, it.inWholeSeconds.coerceAtLeast(1).toString()) }
    respondText(page.html, ContentType.Text.Html.withParameter("charset", "utf-8"), status)
}

/**
 * The generic 404 page ([AuthPages.notFound]), knowing who is signed in on this browser so a signed-in visitor can
 * switch accounts. [returnTo] is where "Switch account" / "Go to sign-in" come back to; callers pass it only for paths
 * without secrets (never a token path, A6).
 */
internal suspend fun ApplicationCall.respondNotFoundPage(context: AuthPages.Context, security: ServerSecurity, returnTo: String? = null) {
    val signedIn = security.browserSession(this)?.let { AuthPages.SignedIn(it.user, it.session.csrfToken) }
    respondAuthPage(AuthPages.notFound(context, signedIn, returnTo), HttpStatusCode.NotFound)
}

/** This request's path (no query) when it is a GET (a page worth coming back to after signing in), else null. */
internal val ApplicationCall.returnPath: String?
    get() = if (request.local.method == HttpMethod.Get) request.local.uri.substringBefore('?') else null

internal val authJson =Json { encodeDefaults = true; explicitNulls = false; ignoreUnknownKeys = true }

/** Writes an identity JSON body ([serializer] of a type in this package). */
internal suspend fun <Body> ApplicationCall.respondAuthJson(serializer: KSerializer<Body>, body: Body, status: HttpStatusCode = HttpStatusCode.OK) {
    response.header(HttpHeaders.CacheControl, "no-store")
    respondText(authJson.encodeToString(serializer, body), ContentType.Application.Json, status)
}

/**
 * A static file of the served pages ([AuthAssets]: the stylesheet, the one script, the fonts): public, no data,
 * content-hashed names, so a year-long immutable cache. An empty [asset] with [status] 404 answers unknown names.
 */
internal suspend fun ApplicationCall.respondAuthAsset(asset: AuthAssets.Asset, status: HttpStatusCode = HttpStatusCode.OK) {
    response.header(HttpHeaders.CacheControl, if (status == HttpStatusCode.OK) "public, max-age=31536000, immutable" else "no-store")
    response.header("X-Content-Type-Options", "nosniff")
    response.header("Cross-Origin-Resource-Policy", "same-origin")
    respondBytes(asset.bytes, asset.contentType, status)
}

/**
 * The server image (`GET /server-icon`, ui-login.md "Server image"): our own 256 × 256 PNG (written from prepared pixels, deploy.md D1), public (it shows
 * before anyone signs in), `nosniff`. [immutable] for `?v=<the current hash>`; otherwise 5 minutes with the `ETag`.
 */
internal suspend fun ApplicationCall.respondServerIcon(png: ByteArray, hash: String, immutable: Boolean) {
    response.header(HttpHeaders.CacheControl, if (immutable) "public, max-age=31536000, immutable" else "public, max-age=300")
    response.header(HttpHeaders.ETag, "\"$hash\"")
    response.header("X-Content-Type-Options", "nosniff")
    response.header("Content-Security-Policy", "default-src 'none'; sandbox")
    response.header(HttpHeaders.ContentDisposition, "inline; filename=\"server-icon.png\"")
    respondBytes(png, ContentType.Image.PNG)
}

/** 304 Not Modified for a matching `If-None-Match` of [respondServerIcon]. */
internal suspend fun ApplicationCall.respondNotModified(hash: String) {
    response.header(HttpHeaders.ETag, "\"$hash\"")
    response.header(HttpHeaders.CacheControl, "public, max-age=300")
    respondText("", status = HttpStatusCode.NotModified)
}

/** 303 See Other to [location] (a path of this server or a validated app callback), with an empty body. */
internal suspend fun ApplicationCall.respondSeeOther(location: String) {
    response.header(HttpHeaders.Location, location)
    response.header(HttpHeaders.CacheControl, "no-store")
    response.header("Referrer-Policy", "no-referrer")
    respondText("", status = HttpStatusCode.SeeOther)
}

/** 401 `sessionRevoked` for an ended session, with its reason when [SessionService.explainEndedSessions] is on. */
/**
 * 401 `sessionRevoked` with reason `anotherAccount` (gap G-W1): the request's session is valid but belongs to another
 * user than its `Hiki-Expect-User`. Always with the reason (the switch of [respondSessionEnded] hides why a session
 * ended; here nothing ended, and the app must tell "another account signed in" from "signed out").
 */
internal suspend fun ApplicationCall.respondAnotherAccount() {
    respondAuthJson(SessionEndedBody.serializer(), SessionEndedBody(reason = SessionEndReasons.ANOTHER_ACCOUNT), HttpStatusCode.Unauthorized)
}

/**
 * 401 `sessionRevoked` with reason `adminAccountOnly` (M9.7): the admin account's session outside `/admin` (the app, the
 * API, sync). Nothing is served; the app shows the account signed out with "only administers the server".
 */
internal suspend fun ApplicationCall.respondAdminAccountOnly() {
    respondAuthJson(SessionEndedBody.serializer(), SessionEndedBody(reason = SessionEndReasons.ADMIN_ACCOUNT_ONLY), HttpStatusCode.Unauthorized)
}

internal suspend fun ApplicationCall.respondSessionEnded(lookup: SessionLookup.Ended) {
    respondAuthJson(
        SessionEndedBody.serializer(),
        if (!lookup.explained) {
            SessionEndedBody()
        } else {
            SessionEndedBody(reason = lookup.reason.code, endedAt = lookup.endedAt?.toEpochMilliseconds(), endedByDevice = lookup.endedByDevice)
        },
        HttpStatusCode.Unauthorized,
    )
}
