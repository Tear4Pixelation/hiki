package io.hiki.core.publish

import io.hiki.core.export.HtmlBlockWriter
import io.hiki.core.export.SiteExport
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * What a stored page gets at serve time (docs/publish.md §3.7, §3.9, §3.10, §3.12): everything that depends on the
 * address it is served at and on the site's current state, so the stored HTML never goes stale.
 * - The live page (at its unversioned address, and the identical copy at `/v/<live label>/`): `<link rel="canonical">`
 *   to the unversioned address, and `og:url` the same.
 * - An older version: `noindex, follow`, no canonical.
 * - An unlisted site: `noindex, nofollow` everywhere (also in `X-Robots-Tag`, set by the server).
 * - Absolute `og:image`, `article:modified_time`, the JSON-LD `BreadcrumbList` and `TechArticle`, the stylesheet link,
 *   and the version switcher in the header.
 */
object SiteHead {
    const val HEAD_MARKER: String = "<!--hiki:head-->"
    const val VERSIONS_MARKER: String = "<!--hiki:versions-->"

    /** A page of the served version, for breadcrumbs. */
    data class Crumb(val slug: String, val title: String)

    /** One version for the switcher: [address] its root. */
    data class VersionLink(val label: String, val address: String, val live: Boolean)

    data class Context(
        /** The site's live address, `https://hronopik.de/p/hiki-docs/`. */
        val siteUrl: String,
        /** The address the version is served at: [siteUrl], or `<siteUrl>v/<label>/`. */
        val servedBase: String,
        val slug: String,
        val title: String,
        val siteName: String,
        val language: String,
        val description: String?,
        /** Relative to the site (`_f/<hash>.png`). */
        val firstImage: String?,
        /** Root first, the page itself excluded. */
        val crumbs: List<Crumb>,
        /** The served version is the live one. */
        val live: Boolean,
        val listed: Boolean,
        val lastModified: Long?,
        val stylesheetHref: String,
        val versions: List<VersionLink> = emptyList(),
        val currentLabel: String = "",
    )

    /** The robots value of a page, or null for none (the live page of a listed site). */
    fun robots(listed: Boolean, live: Boolean): String? = when {
        !listed -> "noindex, nofollow"
        !live -> "noindex, follow"
        else -> null
    }

    fun inject(html: String, context: Context): String {
        val headStart = html.indexOf(HEAD_MARKER)
        val withHead = if (headStart < 0) html else html.replaceRange(headStart, headStart + HEAD_MARKER.length, head(context))
        val versionsStart = withHead.indexOf(VERSIONS_MARKER)
        return if (versionsStart < 0) withHead else withHead.replaceRange(versionsStart, versionsStart + VERSIONS_MARKER.length, versions(context))
    }

    fun head(context: Context): String = buildString {
        val escape = HtmlBlockWriter::escape
        append("<link rel=\"stylesheet\" href=\"").append(escape(context.stylesheetHref)).append("\">\n")
        val canonical = context.siteUrl + context.slug
        val served = context.servedBase + context.slug
        if (context.live && context.listed) append("<link rel=\"canonical\" href=\"").append(escape(canonical)).append("\">\n")
        robots(context.listed, context.live)?.let { append("<meta name=\"robots\" content=\"").append(it).append("\">\n") }
        append("<meta property=\"og:url\" content=\"").append(escape(if (context.live) canonical else served)).append("\">\n")
        context.firstImage?.let { append("<meta property=\"og:image\" content=\"").append(escape(context.servedBase + it)).append("\">\n") }
        context.lastModified?.let {
            append("<meta property=\"article:modified_time\" content=\"").append(SiteExport.isoDate(it)).append("\">\n")
        }
        append("<script type=\"application/ld+json\">").append(jsonLd(context)).append("</script>")
    }

    private fun versions(context: Context): String {
        if (context.versions.size < 2) return ""
        return buildString {
            val escape = HtmlBlockWriter::escape
            append("<details class=\"site-versions\"><summary>Versions</summary><ul>")
            for (version in context.versions) {
                append("<li><a href=\"").append(escape(version.address)).append('"')
                if (version.label == context.currentLabel) append(" aria-current=\"page\"")
                append('>').append(escape(version.label))
                if (version.live) append(" <span class=\"live\">(current)</span>")
                append("</a></li>")
            }
            append("</ul></details>")
        }
    }

    /** `BreadcrumbList` (site › parents › page) and `TechArticle`, with `<` escaped so it can't end the element. */
    private fun jsonLd(context: Context): String {
        val base = if (context.live) context.siteUrl else context.servedBase
        val crumbs = buildJsonArray {
            val chain = context.crumbs + Crumb(context.slug, context.title)
            chain.forEachIndexed { index, crumb ->
                add(
                    buildJsonObject {
                        put("@type", "ListItem")
                        put("position", index + 1)
                        put("name", crumb.title)
                        put("item", base + crumb.slug)
                    },
                )
            }
        }
        val article = buildJsonObject {
            put("@type", "TechArticle")
            put("headline", context.title)
            context.description?.let { put("description", it) }
            context.lastModified?.let { put("dateModified", SiteExport.isoDate(it)) }
            put("inLanguage", context.language)
            context.firstImage?.let { put("image", context.servedBase + it) }
            put("isPartOf", buildJsonObject { put("@type", "WebSite"); put("name", context.siteName); put("url", context.siteUrl) })
        }
        val graph = JsonObject(
            mapOf(
                "@context" to JsonPrimitive("https://schema.org"),
                "@graph" to JsonArray(listOf(buildJsonObject { put("@type", "BreadcrumbList"); put("itemListElement", crumbs) }, article)),
            ),
        )
        return graph.toString().replace("<", "\\u003c")
    }
}

/**
 * Site-wide files the server writes at serve time (§3.8, §3.9): the sitemap of a listed site and the host's
 * robots.txt.
 */
object SiteMaps {
    data class Entry(val address: String, val lastModified: Long?)

    fun sitemap(entries: List<Entry>): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n")
        append("<urlset xmlns=\"http://www.sitemaps.org/schemas/sitemap/0.9\">\n")
        for (entry in entries) {
            append("<url><loc>").append(HtmlBlockWriter.escape(entry.address)).append("</loc>")
            entry.lastModified?.let { append("<lastmod>").append(SiteExport.isoDate(it)).append("</lastmod>") }
            append("</url>\n")
        }
        append("</urlset>\n")
    }

    /**
     * `User-agent: *`, `Allow: /p/`, `Disallow: /` (the app, links, the API and /admin stay out) and one `Sitemap:` line
     * per listed site. Unlisted sites are never named here (that would reveal their address); they send `noindex`.
     */
    fun robots(sitemaps: List<String>): String = buildString {
        append("User-agent: *\nAllow: /p/\nDisallow: /\n")
        for (sitemap in sitemaps) append("Sitemap: ").append(sitemap).append('\n')
    }

    /**
     * A custom address's `robots.txt` (docs/publish.md §11.7): only published sites live there, so `Allow: /`, and one
     * `Sitemap:` line per listed site on it (unlisted ones never named).
     */
    fun addressRobots(sitemaps: List<String>): String = buildString {
        append("User-agent: *\nAllow: /\n")
        for (sitemap in sitemaps) append("Sitemap: ").append(sitemap).append('\n')
    }
}
