package io.hiki.app

/** What the web app's start learned from its origin's health check ([io.hiki.core.sync.SyncApi.HEALTH_PATH]). */
internal sealed interface HealthProbe {
    /** A Hiki server answered with its `mode` (`local` or `hosted`). */
    data class Answered(val mode: String) : HealthProbe

    /** The origin answered, but not as a Hiki server (a development server): the web app runs local only. */
    data object NotHiki : HealthProbe

    /** No answer: the device is offline, or the server is down behind its proxy (a 5xx). */
    data object Unreachable : HealthProbe
}

/**
 * The server mode the web app starts in, or null to start local only on the legacy database. Offline (the app itself
 * comes from the service worker's cache), the mode remembered from the last start that reached the server
 * ([rememberedMode], the accounts registry's) opens the user's workspace database as online, instead of the legacy
 * one; a browser that never reached its server remembers none.
 */
internal fun webStartMode(probe: HealthProbe, rememberedMode: String?): String? = when (probe) {
    is HealthProbe.Answered -> probe.mode
    HealthProbe.NotHiki -> null
    HealthProbe.Unreachable -> rememberedMode
}
