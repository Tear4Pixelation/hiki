package io.hiki.server.favicons

import io.hiki.server.accounts.ClientAddresses
import io.hiki.server.accounts.PinnedMetadataTransport
import io.hiki.server.accounts.SpecialUseAddresses
import io.hiki.server.accounts.metadataFetchUnavailableReason
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * The network seam of the favicon fetch (docs/links.md §3.2), shaped like the OAuth metadata fetch's: [resolve] answers
 * every address of a host, the caller checks them all ([SpecialUseAddresses]), then [get] connects **only to the
 * address it was given**, sends `Host`/SNI for the URL's host, verifies the certificate, follows **no redirects**, reads
 * at most `maxBytes` + 1 and gives up after `timeout`. Tests use a fake.
 */
interface FaviconTransport {
    suspend fun resolve(host: String): List<String>

    suspend fun get(url: String, address: String, maxBytes: Int, timeout: Duration): FaviconHttpResponse?
}

/** One HTTP answer; [truncated] if the body was longer than allowed. */
class FaviconHttpResponse(
    val status: Int,
    val contentType: String?,
    val location: String?,
    val body: ByteArray,
    val truncated: Boolean = false,
)

/** The production transport: [PinnedMetadataTransport]'s pinned `CONNECT` tunnel with an image `Accept` header. */
class PinnedFaviconTransport(private val pinned: PinnedMetadataTransport = PinnedMetadataTransport()) : FaviconTransport {
    override suspend fun resolve(host: String): List<String> = pinned.resolve(host)

    override suspend fun get(url: String, address: String, maxBytes: Int, timeout: Duration): FaviconHttpResponse? =
        pinned.get(url, address, maxBytes, timeout, accept = ACCEPT)?.let { response ->
            FaviconHttpResponse(response.status, response.contentType, response.location, response.body, response.truncated)
        }

    private companion object {
        const val ACCEPT = "image/png,image/x-icon,image/vnd.microsoft.icon;q=0.9,text/html;q=0.5,*/*;q=0.1"
    }
}

/** The platform's transport, or null where the server has no TLS client (then favicons are off). */
fun platformFaviconTransport(): FaviconTransport? =
    if (metadataFetchUnavailableReason() == null) PinnedFaviconTransport() else null

/** An `https` URL on port 443 split into what the fetcher needs; [path] starts with `/` and includes the query. */
internal data class HttpsUrl(val host: String, val path: String) {
    override fun toString(): String = "https://$host$path"
}

/**
 * Host names and URLs the favicon fetch accepts (docs/links.md §3.1–§3.2). Hosts are lowercase ASCII (IDNs arrive as
 * Punycode), at most 253 characters, at least two labels of letters, digits, `-` and `_` (no `-` at either end of a
 * label), or an IPv4 / bracketed IPv6 literal outside [SpecialUseAddresses]. Names under `localhost`, `local`,
 * `internal`, `lan`, `home.arpa` and `in-addr.arpa`/`ip6.arpa` are refused before any lookup (the address check would
 * refuse most of them anyway).
 */
internal object FaviconHosts {
    private val label = Regex("[a-z0-9_]([a-z0-9_-]{0,61}[a-z0-9_])?")
    private val refusedSuffixes = listOf("localhost", "local", "internal", "lan", "home.arpa", "in-addr.arpa", "ip6.arpa", "onion")

    /** [input] as a canonical host, or null if it isn't one we fetch for. A trailing `:443` and `.` are dropped. */
    fun normalize(input: String): String? {
        var host = input.trim().lowercase()
        if (host.isEmpty() || host.length > 260) return null
        if (host.endsWith(":443")) host = host.removeSuffix(":443")
        if (host.startsWith("[")) {
            if (!host.endsWith("]")) return null
            val address = host.removeSurrounding("[", "]")
            if (ClientAddresses.parseIpv6(address) == null || SpecialUseAddresses.isForbidden(address)) return null
            return host
        }
        host = host.removeSuffix(".")
        if (host.length > 253) return null
        if (ClientAddresses.parseIpv4(host) != null) return if (SpecialUseAddresses.isForbidden(host)) null else host
        val labels = host.split('.')
        if (labels.size < 2 || labels.any { !label.matches(it) }) return null
        // A numeric last label is an IPv4 form the parser didn't take (e.g. 127.1): never a name.
        if (labels.last().all { it.isDigit() }) return null
        if (refusedSuffixes.any { suffix -> host == suffix || host.endsWith(".$suffix") }) return null
        return host
    }

    /** [url] if it is `https://<host>[:443]/…` with an acceptable host and no userinfo; null otherwise. */
    fun parseHttps(url: String): HttpsUrl? {
        if (url.length > 2048 || url.any { it.isISOControl() || it == ' ' }) return null
        if (!url.startsWith("https://", ignoreCase = true)) return null
        val rest = url.substring("https://".length)
        val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }.let { if (it < 0) rest.length else it }
        val authority = rest.substring(0, authorityEnd)
        if ('@' in authority || '\\' in authority) return null
        val hostPart = when {
            authority.startsWith("[") -> {
                val close = authority.indexOf(']')
                if (close < 0) return null
                val port = authority.substring(close + 1)
                if (port.isNotEmpty() && port != ":443") return null
                authority.substring(0, close + 1)
            }
            ':' in authority -> {
                if (authority.substringAfter(':') != "443") return null
                authority.substringBefore(':')
            }
            else -> authority
        }
        val host = normalize(hostPart) ?: return null
        var path = rest.substring(authorityEnd).substringBefore('#')
        if (path.isEmpty() || path.startsWith("?")) path = "/$path"
        return HttpsUrl(host, path)
    }

    /** [reference] (an href or a `Location`) resolved against [base], if the result is an acceptable https URL. */
    fun resolve(base: HttpsUrl, reference: String): HttpsUrl? {
        val trimmed = reference.trim()
        if (trimmed.isEmpty()) return null
        return when {
            trimmed.contains("://") -> parseHttps(trimmed)
            trimmed.startsWith("//") -> parseHttps("https:$trimmed")
            trimmed.startsWith("/") -> parseHttps("https://${base.host}$trimmed")
            trimmed.startsWith("?") -> parseHttps("https://${base.host}${base.path.substringBefore('?')}$trimmed")
            ':' in trimmed.substringBefore('/') -> null // another scheme (data:, javascript:, http:…)
            else -> {
                val directory = base.path.substringBefore('?').substringBeforeLast('/') + "/"
                parseHttps("https://${base.host}${normalizeDots(directory + trimmed)}")
            }
        }
    }

    private fun normalizeDots(path: String): String {
        val query = path.substringAfter('?', "")
        val segments = ArrayList<String>()
        val parts = path.substringBefore('?').split('/')
        for ((index, segment) in parts.withIndex()) {
            when (segment) {
                "." -> if (index == parts.lastIndex) segments.add("")
                ".." -> {
                    if (segments.size > 1) segments.removeAt(segments.lastIndex)
                    if (index == parts.lastIndex) segments.add("")
                }
                else -> segments.add(segment)
            }
        }
        val joined = segments.joinToString("/").let { if (it.startsWith("/")) it else "/$it" }
        return if (query.isEmpty()) joined else "$joined?$query"
    }
}

/**
 * Fetches one host's favicon (docs/links.md §3.2): `https://<host>/favicon.ico`, else the `<link rel=icon>` candidates
 * of the host's start page. Every request — candidate or redirect hop — is checked again: https on 443, an acceptable
 * host, **every** resolved address outside [SpecialUseAddresses], and the connection pinned to the checked address.
 * Answers the site's bytes with their sniffed [FaviconFormat] (never decoded, deploy.md D1), or null (no usable icon,
 * or any failure).
 */
class FaviconFetcher(
    private val transport: FaviconTransport,
    private val limits: FaviconFetchLimits = FaviconFetchLimits(),
) {
    /** The favicon of [host] (already [FaviconHosts.normalize]d), or null. */
    suspend fun fetch(host: String): FaviconImage? {
        val budget = RequestBudget(limits.maxRequestsPerHost)
        return try {
            withTimeoutOrNull(limits.totalTimeout) { fetchWithin(host, budget) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            null
        }
    }

    private suspend fun fetchWithin(host: String, budget: RequestBudget): FaviconImage? {
        val origin = HttpsUrl(host, "/favicon.ico")
        fetchFollowing(origin, budget)?.let { (_, response) -> iconOf(response)?.let { return it } }
        val page = fetchFollowing(HttpsUrl(host, "/"), budget, limits.maxPageBytes) ?: return null
        val (pageUrl, pageResponse) = page
        if (!isHtml(pageResponse.contentType)) return null
        val html = pageResponse.body.decodeToString()
        for (candidate in IconLinks.candidates(html, pageUrl).take(limits.maxCandidates)) {
            if (candidate == origin) continue
            val response = fetchFollowing(candidate, budget)?.second ?: continue
            iconOf(response)?.let { return it }
        }
        return null
    }

    /** GET [start], following at most [FaviconFetchLimits.maxRedirects] redirects, each hop checked; the final URL and a 200. */
    private suspend fun fetchFollowing(start: HttpsUrl, budget: RequestBudget, maxBytes: Int = limits.maxBytes): Pair<HttpsUrl, FaviconHttpResponse>? {
        var url = start
        repeat(limits.maxRedirects + 1) {
            if (!budget.take()) return null
            val response = getChecked(url, maxBytes) ?: return null
            when (response.status) {
                200 -> return if (response.truncated) null else url to response
                301, 302, 303, 307, 308 -> url = response.location?.let { FaviconHosts.resolve(url, it) } ?: return null
                else -> return null
            }
        }
        return null
    }

    /** One request to [url]'s host, only if every address it resolves to is allowed; pinned to the first of them. */
    private suspend fun getChecked(url: HttpsUrl, maxBytes: Int): FaviconHttpResponse? {
        val bareHost = url.host.removeSurrounding("[", "]")
        val isLiteral = ClientAddresses.parseIpv4(bareHost) != null || url.host.startsWith("[")
        val addresses = if (isLiteral) listOf(bareHost) else transport.resolve(url.host)
        if (addresses.isEmpty() || addresses.any { SpecialUseAddresses.isForbidden(it) }) return null
        return transport.get(url.toString(), addresses.first(), maxBytes, limits.requestTimeout)
    }

    /** The body as an icon: a declared type that is an image other than SVG (or none, or octet-stream), and a sniffed format. */
    private fun iconOf(response: FaviconHttpResponse): FaviconImage? {
        val type = response.contentType?.substringBefore(';')?.trim()?.lowercase()
        val typeAllowed = type == null || type == "application/octet-stream" || (type.startsWith("image/") && "svg" !in type)
        if (!typeAllowed) return null
        val format = FaviconFormat.sniff(response.body) ?: return null
        return FaviconImage(format, response.body)
    }

    private fun isHtml(contentType: String?): Boolean {
        val type = contentType?.substringBefore(';')?.trim()?.lowercase() ?: return false
        return type == "text/html" || type == "application/xhtml+xml"
    }

    private class RequestBudget(private var left: Int) {
        fun take(): Boolean = if (left > 0) { left--; true } else false
    }

}

/** The fetch's caps (docs/links.md §3.2). */
data class FaviconFetchLimits(
    val requestTimeout: Duration = 5.seconds,
    val totalTimeout: Duration = 15.seconds,
    /** Icons; a start page may be larger ([maxPageBytes]). */
    val maxBytes: Int = 100 * 1024,
    val maxPageBytes: Int = 256 * 1024,
    val maxRedirects: Int = 3,
    val maxRequestsPerHost: Int = 8,
    val maxCandidates: Int = 3,
)

/** `<link rel="icon">` candidates of a start page, best first (docs/links.md §3.2). */
internal object IconLinks {
    /** The icon size the apps draw at most (16 dp at up to 4x). */
    private const val PREFERRED_SIZE = 64

    /** A `<link>` tag longer than this is skipped (security review F1: no unbounded scanning of attacker HTML). */
    internal const val MAX_TAG_CHARS = 2048

    /** At most this many `<link>` tags are looked at. */
    internal const val MAX_TAGS = 50

    private const val LINK = "<link"
    private const val HEAD_END = "</head>"

    /**
     * The `<link …>` tags of [html] before `</head>`, each without its `<link` and `>`: at most [MAX_TAGS], none longer
     * than [MAX_TAG_CHARS]. A linear `indexOf` scan, no regexes: these backtracked quadratically on attacker pages.
     */
    internal fun linkTags(html: String): List<String> {
        val headEnd = html.indexOf(HEAD_END, ignoreCase = true)
        val end = if (headEnd >= 0) headEnd else html.length
        val tags = ArrayList<String>()
        var from = 0
        var examined = 0
        while (examined < MAX_TAGS) {
            val start = html.indexOf(LINK, from, ignoreCase = true)
            if (start < 0 || start >= end) break
            val afterName = start + LINK.length
            from = afterName
            // `<link` must end there (`<linkfoo>` is another tag).
            if (afterName < html.length && isWordChar(html[afterName])) continue
            examined++
            val close = html.indexOf('>', afterName)
            if (close < 0) break
            if (close - start > MAX_TAG_CHARS) {
                from = close + 1
                continue
            }
            tags += html.substring(afterName, close)
            from = close + 1
        }
        return tags
    }

    /** The `name=value` attributes of one tag's inside (names lowercased, `&amp;` decoded; a later duplicate wins). */
    internal fun attributes(tag: String): Map<String, String> {
        val result = HashMap<String, String>()
        var index = 0
        while (index < tag.length) {
            if (!isNameChar(tag[index])) {
                index++
                continue
            }
            val nameStart = index
            while (index < tag.length && isNameChar(tag[index])) index++
            val name = tag.substring(nameStart, index)
            var cursor = index
            while (cursor < tag.length && tag[cursor].isWhitespace()) cursor++
            if (cursor >= tag.length || tag[cursor] != '=') continue
            cursor++
            while (cursor < tag.length && tag[cursor].isWhitespace()) cursor++
            if (cursor >= tag.length) break
            val quote = tag[cursor]
            val value: String
            if (quote == '"' || quote == '\'') {
                val closing = tag.indexOf(quote, cursor + 1)
                if (closing < 0) {
                    index = cursor + 1
                    continue
                }
                value = tag.substring(cursor + 1, closing)
                index = closing + 1
            } else {
                val valueStart = cursor
                while (cursor < tag.length && !tag[cursor].isWhitespace() && tag[cursor] != '"' && tag[cursor] != '\'' && tag[cursor] != '>') cursor++
                if (cursor == valueStart) {
                    index = cursor
                    continue
                }
                value = tag.substring(valueStart, cursor)
                index = cursor
            }
            result[name.lowercase()] = value.replace("&amp;", "&")
        }
        return result
    }

    private fun isNameChar(char: Char): Boolean =
        char in 'a'..'z' || char in 'A'..'Z' || char == '_' || char == ':' || char == '-'

    private fun isWordChar(char: Char): Boolean = char.isLetterOrDigit() || char == '_'

    fun candidates(html: String, pageUrl: HttpsUrl): List<HttpsUrl> {
        class Candidate(val url: HttpsUrl, val preferredType: Boolean, val size: Int, val order: Int)
        val found = ArrayList<Candidate>()
        for ((order, tag) in linkTags(html).withIndex()) {
            val attributes = attributes(tag)
            val rel = attributes["rel"]?.lowercase()?.split(' ', '\t', '\n')?.filter { it.isNotEmpty() } ?: continue
            if (rel.none { it == "icon" || it == "apple-touch-icon" || it == "apple-touch-icon-precomposed" }) continue
            val href = attributes["href"] ?: continue
            val type = attributes["type"]?.lowercase()
            val path = href.substringBefore('?').substringBefore('#').lowercase()
            if (type == "image/svg+xml" || path.endsWith(".svg") || path.endsWith(".svgz")) continue
            val url = FaviconHosts.resolve(pageUrl, href) ?: continue
            val preferredType = type in setOf("image/png", "image/x-icon", "image/vnd.microsoft.icon") ||
                path.endsWith(".png") || path.endsWith(".ico")
            val size = attributes["sizes"]?.lowercase()?.split(' ')?.mapNotNull { it.substringBefore('x').toIntOrNull() }?.maxOrNull() ?: 0
            found.add(Candidate(url, preferredType, size, order))
        }
        return found.sortedWith(
            compareBy<Candidate> { if (it.preferredType) 0 else 1 }
                .thenBy { if (it.size == 0) 1 else 0 }
                .thenBy { kotlin.math.abs(it.size - PREFERRED_SIZE) + (if (it.size < PREFERRED_SIZE) 1 else 0) }
                .thenBy { it.order },
        ).map { it.url }.distinct()
    }
}
