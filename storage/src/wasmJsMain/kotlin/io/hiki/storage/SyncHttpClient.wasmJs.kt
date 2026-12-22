package io.hiki.storage

import io.ktor.client.HttpClient
import io.ktor.client.engine.js.Js
import io.ktor.client.engine.js.JsError
import io.ktor.client.plugins.HttpResponseValidator
import kotlinx.io.IOException

/**
 * fetch and the browser's WebSocket. Same-origin requests carry the HttpOnly session cookie by themselves, so the web
 * app uses [SyncCredentials.BrowserSession] and never sees a token.
 *
 * A failed `fetch` (offline, the server down) reaches Ktor as `Error("Fail to fetch")` caused by a [JsError]: both
 * [Throwable]s but not [Exception]s, so the callers' `catch (failure: Exception)` (an unreachable server, as on the
 * other platforms) would miss them and the coroutine would fail. It becomes an [IOException] here, once for every
 * request.
 */
actual fun createSyncHttpClient(): HttpClient = HttpClient(Js) {
    configureForSync()
    HttpResponseValidator {
        handleResponseExceptionWithRequest { cause, _ ->
            if (cause !is Exception && generateSequence(cause) { it.cause }.any { it is JsError }) {
                throw IOException("The server could not be reached: ${cause.message}", cause)
            }
        }
    }
}
