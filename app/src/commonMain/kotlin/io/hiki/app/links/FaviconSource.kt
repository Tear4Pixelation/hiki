package io.hiki.app.links

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** A web link's favicon for the UI (docs/links.md §3.5). */
sealed interface FaviconResult {
    /** The site's icon bytes as the server passed them through (PNG, ICO, GIF, JPEG, WebP or BMP); the UI decodes them. */
    class Icon(val bytes: ByteArray) : FaviconResult

    /** The site has no usable icon: show the generic globe. */
    data object None : FaviconResult

    /** No answer right now (offline, rate-limited, signed out, the server has favicons off): the globe, ask again later. */
    data object Unavailable : FaviconResult
}

/**
 * **The app seam of the favicon proxy** (docs/links.md §3.5). The device never contacts the linked site: a hosted
 * workspace asks its own server ([ServerFaviconSource]); an "On this computer" workspace has no server to ask and always
 * shows the globe ([LocalFaviconSource]). Hosts come from [FaviconHosts.hostOf].
 */
interface FaviconSource {
    suspend fun favicon(host: String): FaviconResult
}

/** "On this computer" workspaces: never fetches anything, always the globe. */
object LocalFaviconSource : FaviconSource {
    override suspend fun favicon(host: String): FaviconResult = FaviconResult.None
}

/** One answer of the server's `GET /api/v1/favicon` as the caller's HTTP layer saw it ([bytes] null on network failure). */
class FaviconHttpAnswer(val status: Int, val bytes: ByteArray?)

/**
 * A hosted workspace's favicons: `GET` [FaviconHosts.pathFor] through [get] (the account's authenticated client, wired
 * by the UI, e.g. `AccountApi`'s byte fetch), remembered for this session per host (icons and "none"; failures are
 * asked again after [retryAfterMillis]). At most [maxEntries] hosts are kept (the oldest are forgotten).
 */
class ServerFaviconSource(
    private val get: suspend (path: String) -> FaviconHttpAnswer,
    private val nowMillis: () -> Long,
    private val retryAfterMillis: Long = 5 * 60_000L,
    private val maxEntries: Int = 500,
) : FaviconSource {
    private class Remembered(val result: FaviconResult, val atMillis: Long)

    private val lock = Mutex()
    private val remembered = LinkedHashMap<String, Remembered>()

    override suspend fun favicon(host: String): FaviconResult {
        val key = host.lowercase()
        lock.withLock { remembered[key] }?.let { entry ->
            val isFresh = entry.result != FaviconResult.Unavailable || nowMillis() - entry.atMillis < retryAfterMillis
            if (isFresh) return entry.result
        }
        val answer = get(FaviconHosts.pathFor(key))
        val result = when {
            answer.status == 200 && answer.bytes != null && answer.bytes.isNotEmpty() -> FaviconResult.Icon(answer.bytes)
            answer.status == 404 || answer.status == 400 -> FaviconResult.None
            else -> FaviconResult.Unavailable
        }
        lock.withLock {
            remembered.remove(key)
            remembered[key] = Remembered(result, nowMillis())
            while (remembered.size > maxEntries) remembered.remove(remembered.keys.first())
        }
        return result
    }
}

/** The host part the proxy is asked about (docs/links.md §3.1). */
object FaviconHosts {
    /** The server route. */
    const val PATH = "/api/v1/favicon"

    /**
     * The host of an `http(s)://` URL or a bare `www.` link, lowercase, without port 443, userinfo or a trailing dot;
     * null for other schemes, other ports and non-ASCII hosts (IDNs need Punycode first: they show the globe for now).
     */
    fun hostOf(url: String): String? {
        val trimmed = url.trim()
        val rest = when {
            trimmed.startsWith("https://", ignoreCase = true) -> trimmed.substring(8)
            trimmed.startsWith("http://", ignoreCase = true) -> trimmed.substring(7)
            trimmed.startsWith("www.", ignoreCase = true) -> trimmed
            else -> return null
        }
        val authority = rest.substringBefore('/').substringBefore('?').substringBefore('#').substringAfterLast('@')
        val host = when {
            authority.startsWith("[") -> authority.substringBefore(']') + "]"
            else -> {
                val port = authority.substringAfter(':', "")
                if (port.isNotEmpty() && port != "443" && port != "80") return null
                authority.substringBefore(':')
            }
        }.lowercase().removeSuffix(".")
        if (host.isEmpty() || host.any { it.code > 127 || it.isWhitespace() }) return null
        return host
    }

    /** `/api/v1/favicon?host=<host>`, the host percent-encoded where needed (IPv6 brackets and colons). */
    fun pathFor(host: String): String = "$PATH?host=" + buildString {
        for (character in host) {
            if (character.isLetterOrDigit() || character in ".-_") append(character) else append('%').append(character.code.toString(16).uppercase().padStart(2, '0'))
        }
    }
}
