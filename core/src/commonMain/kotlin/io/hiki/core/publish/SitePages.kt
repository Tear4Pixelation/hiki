package io.hiki.core.publish

import io.hiki.core.export.HtmlBlockWriter
import io.hiki.core.export.SiteExport
import kotlinx.serialization.json.Json

/**
 * Pages the server writes per request for a published site (docs/publish.md §3.13, §3.15): the script-free search
 * results (`noindex`) and the small status pages (404, 410), in the site's style.
 */
object SitePages {
    private val json = Json { ignoreUnknownKeys = true }

    /** One search hit: [slug] relative to the site, a [snippet] around the first match. */
    data class Hit(val slug: String, val title: String, val snippet: String)

    /** The most hits a results page lists. */
    const val MAX_HITS: Int = 50

    /** Case-insensitive substring search over a stored `search-index.json` (titles first, then text). */
    fun search(indexJson: String, query: String): List<Hit> {
        val needle = query.trim().lowercase()
        if (needle.isEmpty()) return emptyList()
        val entries = try {
            json.decodeFromString<List<SiteExport.SearchEntry>>(indexJson)
        } catch (failure: Exception) {
            return emptyList()
        }
        val inTitle = entries.filter { needle in it.t.lowercase() }
        val inText = entries.filter { it !in inTitle && needle in it.x.lowercase() }
        return (inTitle + inText).take(MAX_HITS).map { entry ->
            val position = entry.x.lowercase().indexOf(needle)
            val snippet = if (position < 0) entry.x.take(160) else {
                val start = (position - 60).coerceAtLeast(0)
                val end = (position + needle.length + 100).coerceAtMost(entry.x.length)
                (if (start > 0) "…" else "") + entry.x.substring(start, end).replace('\n', ' ') + (if (end < entry.x.length) "…" else "")
            }
            Hit(entry.s, entry.t, snippet)
        }
    }

    /** The results page for [query] (served at `<site>/search?q=…`, links relative to it). */
    fun searchResults(siteName: String, language: String, stylesheetHref: String, query: String, hits: List<Hit>): String =
        frame(siteName, language, stylesheetHref, "Search · $siteName", robots = "noindex, follow") {
            val escape = HtmlBlockWriter::escape
            append("<main id=\"content\" class=\"status-page search-page\">")
            append("<h1>Search</h1>")
            append("<form class=\"site-search\" action=\"search\" method=\"get\" role=\"search\"><input type=\"search\" name=\"q\" value=\"")
                .append(escape(query)).append("\" aria-label=\"Search this site\"><button type=\"submit\">Search</button></form>")
            when {
                query.isBlank() -> Unit
                hits.isEmpty() -> append("<p>No pages match “").append(escape(query.trim())).append("”.</p>")
                else -> {
                    append("<p>").append(hits.size).append(if (hits.size == 1) " page" else " pages").append(" match “").append(escape(query.trim())).append("”.</p><ol>")
                    for (hit in hits) {
                        append("<li><a href=\"").append(escape(SiteExport.href(hit.slug))).append("\">").append(escape(hit.title)).append("</a>")
                        append("<span class=\"snippet\">").append(escape(hit.snippet)).append("</span></li>")
                    }
                    append("</ol>")
                }
            }
            append("</main>")
        }

    /** A 404 or 410 page: [heading] and one line, `noindex`. */
    fun status(siteName: String?, language: String, stylesheetHref: String, heading: String, message: String): String =
        frame(siteName, language, stylesheetHref, heading, robots = "noindex") {
            val escape = HtmlBlockWriter::escape
            append("<main id=\"content\" class=\"status-page\"><h1>").append(escape(heading)).append("</h1><p>").append(escape(message)).append("</p></main>")
        }

    private fun frame(siteName: String?, language: String, stylesheetHref: String, title: String, robots: String, body: StringBuilder.() -> Unit): String = buildString {
        val escape = HtmlBlockWriter::escape
        append("<!DOCTYPE html>\n<html lang=\"").append(escape(language.ifBlank { "en" })).append("\">\n<head>\n<meta charset=\"utf-8\">\n")
        append("<meta name=\"viewport\" content=\"width=device-width, initial-scale=1\">\n<title>").append(escape(title)).append("</title>\n")
        append("<meta name=\"robots\" content=\"").append(robots).append("\">\n")
        append("<link rel=\"stylesheet\" href=\"").append(escape(stylesheetHref)).append("\">\n</head>\n<body>\n")
        if (siteName != null) {
            append("<header class=\"site-header\"><a class=\"site-name\" href=\"./\">").append(escape(siteName)).append("</a></header>\n")
        }
        body()
        append("\n</body>\n</html>\n")
    }
}
