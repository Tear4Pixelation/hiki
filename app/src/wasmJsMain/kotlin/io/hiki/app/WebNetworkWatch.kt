@file:OptIn(ExperimentalWasmJsInterop::class)

package io.hiki.app

import io.hiki.app.sync.SessionSync
import io.hiki.core.sync.SyncApi
import kotlinx.coroutines.await
import kotlinx.coroutines.delay
import kotlin.js.Promise
import kotlin.time.Duration.Companion.seconds

/** How often a visible tab checks that its server still answers while it counts as online. */
private val LIVENESS_INTERVAL = 20.seconds

/** How long the liveness check waits for the server's answer. */
private const val LIVENESS_TIMEOUT_MILLIS = 5_000

private const val NO_INTERNET = "No internet connection"
private const val NO_ANSWER = "The server didn't answer within 5 seconds"

/** Calls [onChange] with true on the browser's `online` event and false on `offline`. */
private fun onBrowserNetworkChange(onChange: (Boolean) -> Unit): Unit = js(
    """{
        window.addEventListener('online', () => onChange(true));
        window.addEventListener('offline', () => onChange(false));
    }""",
)

/** False when the browser knows it has no network (Wi-Fi off, flight mode); true can still mean "no internet". */
private fun isBrowserOnline(): Boolean = js("navigator.onLine !== false")

private fun isPageVisible(): Boolean = js("document.visibilityState === 'visible'")

/** True if the server answered [path] (below 500) within [timeoutMillis]; a proxy's 5xx means the server is down. */
private fun serverAnswers(path: String, timeoutMillis: Int): Promise<JsBoolean> = js(
    """fetch(path, Object.assign({ cache: 'no-store', credentials: 'same-origin' },
            (window.AbortSignal && AbortSignal.timeout) ? { signal: AbortSignal.timeout(timeoutMillis) } : {}))
        .then((response) => response.status < 500)
        .catch(() => false)""",
)

/**
 * Tells the open session's sync when the network goes and comes back, faster than a failing request would
 * (docs/ui-sync.md "Offline"):
 * - the browser's `offline` event (Wi-Fi off, flight mode, cable out): offline at once, the dead socket closed;
 *   `online`: reconnect and sync now, without waiting out the backoff;
 * - "connected, but no internet" (Wi-Fi without upstream, a captive portal, a dead socket that still looks open): while
 *   the tab is visible and counts as online, the server's health check every [LIVENESS_INTERVAL]; no answer within
 *   5 s counts as offline, an answer while offline as back.
 * Runs until cancelled; [currentSync] is the open session's sync (null while none is open).
 */
internal suspend fun watchNetwork(currentSync: () -> SessionSync?) {
    onBrowserNetworkChange { online ->
        val sync = currentSync()?.takeUnless { it.isLocalOnly } ?: return@onBrowserNetworkChange
        if (online) sync.networkBack() else sync.networkLost(NO_INTERNET)
    }
    while (true) {
        val sync = currentSync()?.takeUnless { it.isLocalOnly }
        if (sync != null && isPageVisible()) {
            if (!isBrowserOnline()) {
                if (!sync.isUnreachable) sync.networkLost(NO_INTERNET)
            } else {
                val answered = serverAnswers(SyncApi.HEALTH_PATH, LIVENESS_TIMEOUT_MILLIS).await<JsBoolean>().toBoolean()
                if (!answered && !sync.isUnreachable) sync.networkLost(NO_ANSWER)
                if (answered && sync.isUnreachable) sync.networkBack()
            }
        }
        delay(LIVENESS_INTERVAL)
    }
}
