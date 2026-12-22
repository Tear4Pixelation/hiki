package io.hiki.core.publish

/**
 * Addresses of published sites (docs/publish.md §3.1): the site slug (`/p/<slug>`), page slugs (`/p/<slug>/<page>`)
 * and version labels (`/p/<slug>/v/<label>`).
 */
object SiteSlugs {
    const val MIN_SITE_SLUG_LENGTH: Int = 3
    const val MAX_SITE_SLUG_LENGTH: Int = 50
    const val MAX_PAGE_SLUG_LENGTH: Int = 60
    const val MAX_LABEL_LENGTH: Int = 40

    /** Page slugs that would collide with the site's own paths. */
    val RESERVED_PAGE_SLUGS: Set<String> = setOf("v", "search", "sitemap.xml", "robots.txt", "search-index.json", "_f", "_hiki", "index")

    private val SITE_SLUG = Regex("[a-z0-9](?:[a-z0-9-]*[a-z0-9])?")

    /** A site slug: 3–50 lowercase ASCII letters, digits and inner hyphens. */
    fun isValidSiteSlug(slug: String): Boolean =
        slug.length in MIN_SITE_SLUG_LENGTH..MAX_SITE_SLUG_LENGTH && SITE_SLUG.matches(slug) && "--" !in slug

    /** A suggestion for a new site's slug from its name: the page slug rules, padded or cut to the site limits. */
    fun suggestSiteSlug(name: String): String {
        val base = slugOf(name).take(MAX_SITE_SLUG_LENGTH).trimEnd('-')
        return if (base.length >= MIN_SITE_SLUG_LENGTH) base else (base + "-site").trimStart('-').take(MAX_SITE_SLUG_LENGTH)
    }

    /**
     * A page slug from its title: lowercase ASCII, accents folded, every other character a hyphen, runs collapsed
     * ("Sync and offline" → `sync-and-offline`, "Über uns" → `uber-uns`). Never empty (`page`).
     */
    fun slugOf(title: String): String {
        val folded = StringBuilder()
        for (character in title.lowercase()) {
            val replacement = FOLDS[character]
            when {
                replacement != null -> folded.append(replacement)
                character in 'a'..'z' || character in '0'..'9' -> folded.append(character)
                else -> folded.append('-')
            }
        }
        val collapsed = folded.toString().replace(HYPHENS, "-").trim('-')
        val cut = collapsed.take(MAX_PAGE_SLUG_LENGTH).trimEnd('-')
        return cut.ifEmpty { "page" }
    }

    /**
     * A previously published page: its slug and the title it was made from. [pinned]: the address was edited by hand
     * (docs/publish.md §11.2, 11.8.3), so it stays when the title changes.
     */
    data class Previous(val slug: String, val title: String, val pinned: Boolean = false)

    /**
     * Slugs for [pages] (in site order, the root first): the root is `""`; a page keeps its [previous] slug while its
     * title is unchanged (or always, when it is pinned), else gets one from its title. Slugs are unique within the site
     * and never [RESERVED_PAGE_SLUGS] nor [blocked] (a site path on the same address, §11.2).
     *
     * A clash (docs/publish.md §11.8.1): with [parents] known, the later page nests under its parent's address
     * (`chapter-2/results`); only when that clashes too (or the parent is the root) does it fall back to `-2`, `-3`, ….
     * Without [parents] (sites published before §11) the old rule holds: `-2` at once.
     */
    fun assign(
        pages: List<Pair<String, String>>,
        rootPageId: String?,
        previous: Map<String, Previous> = emptyMap(),
        parents: Map<String, String?>? = null,
        blocked: (String) -> Boolean = { false },
    ): Map<String, String> {
        val result = LinkedHashMap<String, String>()
        val taken = HashSet<String>()
        val pending = ArrayList<Pair<String, String>>()
        // Within one site a nested address sits below its parent's on purpose: only equal addresses clash.
        fun free(candidate: String) = candidate !in taken && candidate.substringBefore('/') !in RESERVED_PAGE_SLUGS && !blocked(candidate)
        for ((pageId, title) in pages) {
            if (pageId == rootPageId) {
                result[pageId] = ""
                continue
            }
            val earlier = previous[pageId]
            if (earlier != null && (earlier.title == title || earlier.pinned) && earlier.slug.isNotEmpty() && free(earlier.slug)) {
                result[pageId] = earlier.slug
                taken += earlier.slug
            } else {
                pending += pageId to title
            }
        }
        for ((pageId, title) in pending) {
            val base = slugOf(title)
            var candidate = base
            if (!free(candidate) && parents != null) {
                val parentSlug = parents[pageId]?.let { result[it] }
                if (!parentSlug.isNullOrEmpty()) {
                    val nested = "$parentSlug/$base"
                    if (nested.length <= MAX_PAGE_ADDRESS_LENGTH && free(nested)) candidate = nested
                }
            }
            var number = 2
            while (!free(candidate)) {
                candidate = "${base.take(MAX_PAGE_SLUG_LENGTH - 4)}-$number"
                number++
            }
            result[pageId] = candidate
            taken += candidate
        }
        // Keep site order.
        return pages.associate { (pageId, _) -> pageId to result.getValue(pageId) }
    }

    // ---- Custom addresses (docs/publish.md §11) ----

    /** The longest page address (several words joined by `/`) and site path. */
    const val MAX_PAGE_ADDRESS_LENGTH: Int = 200
    const val MAX_SITE_PATH_LENGTH: Int = 200
    private const val MAX_WORD_LENGTH: Int = 60
    private const val MAX_WORDS: Int = 8
    private val WORD = Regex("[a-z0-9](?:[a-z0-9-]*[a-z0-9])?")

    /** One word of a site path or page address: lowercase ASCII letters, digits and inner hyphens (no `--`). */
    fun isValidWord(word: String): Boolean = word.length in 1..MAX_WORD_LENGTH && WORD.matches(word) && "--" !in word

    /**
     * A site path on a custom address (§11.2, 11.8.2): empty (the bare host) or one or more [isValidWord]s joined by
     * `/` (`one`, `labs/one`); its first word may not be one of the address's own paths (`_hiki`, `robots.txt`, …) nor
     * one a site uses for itself (`v`, `search`, `_f`, …), so every URL belongs to exactly one site.
     */
    fun isValidSitePath(path: String): Boolean {
        if (path.isEmpty()) return true
        if (path.length > MAX_SITE_PATH_LENGTH) return false
        val words = path.split('/')
        return words.size <= MAX_WORDS && words.all(::isValidWord) && words.first() !in RESERVED_PAGE_SLUGS
    }

    /** A page address edited by hand: like a site path, never empty (the top page is the site path itself). */
    fun isValidPageAddress(address: String): Boolean =
        address.isNotEmpty() && address.length <= MAX_PAGE_ADDRESS_LENGTH && isValidSitePath(address)

    /** The site path or page address the user typed, made canonical: trimmed, lowercase, no outer or doubled `/`. */
    fun normalizePath(typed: String): String =
        typed.trim().lowercase().split('/').map { it.trim() }.filter { it.isNotEmpty() }.joinToString("/")

    /**
     * Whether two non-empty paths claim the same URLs: equal, or one a word-wise prefix of the other (`labs` and
     * `labs/one`; not `lab` and `labs`).
     */
    fun pathsOverlap(first: String, second: String): Boolean {
        if (first.isEmpty() || second.isEmpty()) return false
        return first == second || second.startsWith("$first/") || first.startsWith("$second/")
    }

    /**
     * A host the server admin may add (§11.3): a lowercase DNS name of at least two labels, letters, digits and inner
     * hyphens, no port, path, IP address or trailing dot.
     */
    fun isValidHost(host: String): Boolean {
        if (host.length !in 4..253 || host != host.lowercase()) return false
        val labels = host.split('.')
        if (labels.size < 2) return false
        if (labels.last().all { it.isDigit() }) return false
        return labels.all { label -> label.length in 1..63 && HOST_LABEL.matches(label) }
    }

    private val HOST_LABEL = Regex("[a-z0-9](?:[a-z0-9-]*[a-z0-9])?")

    /**
     * The prefix that makes a site-relative path (`installation`, `_f/<hash>.png`, `search`) work from a page at
     * [pageSlug]: `../` per extra word of a nested address (`chapter-2/results` → `../`), else empty.
     */
    fun relativePrefix(pageSlug: String): String = "../".repeat(pageSlug.count { it == '/' })

    /** A version label: 1–40 characters, trimmed, no `/`, `\`, `?`, `#`, `%` or control characters. */
    fun isValidLabel(label: String): Boolean =
        label.isNotEmpty() && label.length <= MAX_LABEL_LENGTH && label == label.trim() &&
            label.none { it.isISOControl() || it in "/\\?#%" } && label != "." && label != ".."

    /** [label] as one URL path segment (`Beta 3` → `Beta%203`). */
    fun labelSegment(label: String): String = buildString {
        for (byte in label.encodeToByteArray()) {
            val character = byte.toInt().toChar()
            if (byte >= 0 && (character.isLetterOrDigit() || character in "-._~")) {
                append(character)
            } else {
                append('%').append(HEX[(byte.toInt() shr 4) and 0xF]).append(HEX[byte.toInt() and 0xF])
            }
        }
    }

    private const val HEX = "0123456789ABCDEF"
    private val HYPHENS = Regex("-+")

    private val FOLDS: Map<Char, String> = buildMap {
        fun fold(characters: String, replacement: String) = characters.forEach { put(it, replacement) }
        fold("àáâãäåāăąǎ", "a")
        fold("çćĉċč", "c")
        fold("ďđ", "d")
        fold("èéêëēĕėęěə", "e")
        fold("ĝğġģ", "g")
        fold("ĥħ", "h")
        fold("ìíîïĩīĭįıǐ", "i")
        fold("ĵ", "j")
        fold("ķ", "k")
        fold("ĺļľŀł", "l")
        fold("ñńņňŉ", "n")
        fold("òóôõöøōŏőǒ", "o")
        fold("ŕŗř", "r")
        fold("śŝşšș", "s")
        fold("ţťŧț", "t")
        fold("ùúûüũūŭůűųǔ", "u")
        fold("ŵ", "w")
        fold("ýÿŷ", "y")
        fold("źżž", "z")
        put('ß', "ss")
        put('æ', "ae")
        put('œ', "oe")
        put('þ', "th")
        put('ð', "d")
    }
}
