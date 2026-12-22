package io.hiki.server

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.URLDecodeException
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.hooks.CallFailed
import io.ktor.server.application.log
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.NotFoundException
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.plugins.UnsupportedMediaTypeException
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.response.header
import kotlinx.coroutines.CancellationException

class ResponseHardeningConfiguration {
    /** [ServerConfig.publicOrigin]: `Strict-Transport-Security` is sent when it is `https://`. */
    var publicOrigin: String? = null
}

/**
 * Baseline headers on **every** response and a safe answer for every unhandled failure (accounts.md A35; deploy.md S3,
 * S6). Routes keep setting their own, stricter headers (the served pages' CSP, the static files' immutable cache, the
 * icons' private cache); this plugin only fills in what a response left out:
 *
 * - `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, `Referrer-Policy: same-origin` (A6: token paths never
 *   reach another site; not `no-referrer`, see AuthResponses), `Cross-Origin-Resource-Policy: same-origin`,
 *   `Cross-Origin-Opener-Policy: same-origin`, a `Permissions-Policy` that turns off powerful features nothing uses;
 * - `Cache-Control: no-store`: JSON answers carry account and workspace data, and an error must not be cached either;
 * - a `Content-Security-Policy` where none was set: `default-src 'none'; frame-ancestors 'none'; sandbox` for anything
 *   that isn't HTML (a JSON body opened as a page runs nothing), and `frame-ancestors 'none'` for HTML without its own
 *   (every served page sets its own: the auth pages theirs, the web app's files [WebAppPolicy]);
 * - `Strict-Transport-Security: max-age=31536000` when the public origin is `https://` (the server is reached only
 *   through its TLS proxy then; browsers ignore the header on plain http).
 *
 * **Failures:** an exception that escapes a route is answered with a constant body (`DeviceGate.errorBody`): 400
 * `invalidBody` for malformed requests (a bad percent escape, a broken multipart body), 413/415/404 for Ktor's own,
 * else 500 `internal`. Nothing of the exception reaches the client (Ktor's default echoed the message, which quotes
 * the request body). The log gets the method, the path with one-time tokens redacted ([redactedPath], A6) and, for a
 * 500 only, the exception: a malformed request's exception quotes its body (a password, a token), so it is never logged.
 */
val ResponseHardening = createApplicationPlugin("ResponseHardening", ::ResponseHardeningConfiguration) {
    val strictTransport = pluginConfig.publicOrigin?.startsWith("https://") == true

    onCallRespond { call, body ->
        fun default(name: String, value: String) {
            if (call.response.headers[name] == null) call.response.header(name, value)
        }
        default("X-Content-Type-Options", "nosniff")
        default("X-Frame-Options", "DENY")
        default("Referrer-Policy", "same-origin")
        default("Cross-Origin-Resource-Policy", "same-origin")
        default("Cross-Origin-Opener-Policy", "same-origin")
        default("Permissions-Policy", PERMISSIONS_POLICY)
        default(HttpHeaders.CacheControl, "no-store")
        val contentType = (body as? OutgoingContent)?.contentType
        val isHtml = contentType != null && contentType.match(ContentType.Text.Html)
        default("Content-Security-Policy", if (isHtml) "frame-ancestors 'none'" else "default-src 'none'; frame-ancestors 'none'; sandbox")
        if (strictTransport) default("Strict-Transport-Security", "max-age=31536000")
    }

    on(CallFailed) { call, cause ->
        if (cause is CancellationException) throw cause
        if (call.response.isCommitted) return@on
        val status = statusFor(cause)
        val code = when (status) {
            HttpStatusCode.BadRequest -> "invalidBody"
            HttpStatusCode.PayloadTooLarge -> "tooLarge"
            HttpStatusCode.UnsupportedMediaType -> "unsupportedMediaType"
            HttpStatusCode.NotFound -> "notFound"
            else -> "internal"
        }
        val where = "${call.request.httpMethod.value} ${redactedPath(call.request.path())}"
        if (status == HttpStatusCode.InternalServerError) {
            call.application.log.error("Unhandled ${cause::class.simpleName} on $where", cause)
        } else {
            call.application.log.info("Refused a malformed request ($status, ${cause::class.simpleName}) on $where")
        }
        call.respondError(status, code)
    }
}

/** Turns off browser features the served pages and the web app never use (RTC will need `microphone`, A29, later). */
internal const val PERMISSIONS_POLICY: String =
    "camera=(), microphone=(), geolocation=(), payment=(), usb=(), serial=(), bluetooth=(), hid=(), browsing-topics=()"

private fun statusFor(cause: Throwable): HttpStatusCode = when (cause) {
    is PayloadTooLargeException -> HttpStatusCode.PayloadTooLarge
    is UnsupportedMediaTypeException -> HttpStatusCode.UnsupportedMediaType
    is NotFoundException -> HttpStatusCode.NotFound
    is BadRequestException, is URLDecodeException -> HttpStatusCode.BadRequest
    // A request body that ends early (a truncated multipart upload): the client's fault, not the server's.
    is kotlinx.io.EOFException -> HttpStatusCode.BadRequest
    else -> HttpStatusCode.InternalServerError
}

/**
 * [path] with the one-time token of `/setup/…`, `/invite/…`, `/reset/…`, `/s/…` and `/join/…` (invite links, §7a GR6) replaced (A6: the server never logs
 * them); query strings are never passed in.
 */
internal fun redactedPath(path: String): String =
    TOKEN_PATH.replace(path) { match ->
        // `/setup/server` and `/setup/done` are setup's later steps, not tokens.
        if (match.groupValues[1] == "setup" && match.value.substringAfterLast('/') in setOf("server", "done")) match.value
        else "/${match.groupValues[1]}/REDACTED"
    }

private val TOKEN_PATH = Regex("^/(setup|invite|reset|s|join)/[^/]+")

