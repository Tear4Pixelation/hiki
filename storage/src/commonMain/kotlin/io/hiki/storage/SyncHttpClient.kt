package io.hiki.storage

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.websocket.WebSockets
import kotlin.time.Duration.Companion.seconds

/** An [HttpClient] with this platform's engine (CIO on desktop, OkHttp on Android, fetch on web), set up for sync. */
expect fun createSyncHttpClient(): HttpClient

/** Shared configuration: WebSockets with pings, a connect timeout; per-request timeouts are set by the transport. */
internal fun HttpClientConfig<*>.configureForSync() {
    expectSuccess = false
    install(WebSockets) { pingIntervalMillis = 30.seconds.inWholeMilliseconds }
    install(HttpTimeout) { connectTimeoutMillis = 10.seconds.inWholeMilliseconds }
}
