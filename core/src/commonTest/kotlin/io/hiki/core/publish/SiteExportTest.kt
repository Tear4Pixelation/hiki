package io.hiki.core.publish

import io.hiki.core.export.SiteExport
import io.hiki.core.files.FileId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * docs/publish.md §6.1: the published HTML is crawlable. For a fixture site: all text is in the HTML and survives
 * removing scripts, one `<h1>`, `lang`, `<title>`, a description, a canonical link once served; every `<a href>` resolves
 * and a crawl by `href` alone reaches every page; images have alt text and dimensions; math keeps its LaTeX; links to
 * unpublished pages are no links and leak neither id nor address.
 */
class SiteExportTest {
    private val rootId = "0192a000-0000-7000-8000-000000000001"
    private val installId = "0192a000-0000-7000-8000-000000000002"
    private val syncId = "0192a000-0000-7000-8000-000000000003"
    private val deepId = "0192a000-0000-7000-8000-000000000004"
    private val secretId = "0192a000-0000-7000-8000-0000000000ff"
    private val imageId = FileId("0123456789abcdef0123456789abcdef")

    private val bundle = PublishBundle(
        scope = PublishScopes.PAGE_AND_SUBPAGES,
        rootPageId = rootId,
        siteName = "Hiki docs",
        language = "en",
        asOf = 1_795_000_000_000L,
        pages = listOf(
            BundlePage(
                id = rootId,
                title = "Hiki docs",
                blocks = listOf(
                    BundleBlock("Welcome to the **Hiki** handbook, a wiki that works offline."),
                    BundleBlock("# Getting started"),
                    BundleBlock("Read [Installation](hiki:page/$installId) first, then [internal roadmap](hiki:page/$secretId)."),
                    BundleBlock("- First item with \$e^{i\\pi}+1=0\$"),
                    BundleBlock("- Second item"),
                    BundleBlock("![The sync diagram](hiki:file/${imageId.value})"),
                    BundleBlock("```kotlin\nval answer = 42 // the answer\n```"),
                    BundleBlock("$$\n\\frac{a}{b} = \\sqrt{c}\n$$"),
                    BundleBlock("| Name | Value |\n| --- | ---: |\n| alpha | 1 |\n| beta | 2 |"),
                    BundleBlock(database = BundleDatabase("Tasks", listOf("start", "start"), listOf(listOf("Task", "Status"), listOf("Install", "Done"), listOf("Plan", "Open")), listOf(installId, secretId))),
                ),
            ),
            BundlePage(id = installId, parentId = rootId, title = "Installation", description = "How to install Hiki on every platform.", blocks = listOf(BundleBlock("Download the app. See [Sync and offline](hiki:page/$syncId)."))),
            BundlePage(id = syncId, parentId = rootId, title = "Sync and offline", blocks = listOf(BundleBlock("Changes sync when you are back online."))),
            BundlePage(id = deepId, parentId = syncId, title = "Conflicts", blocks = listOf(BundleBlock("> [!NOTE] Heads up"), BundleBlock("> Conflicts merge per character."))),
        ),
    )

    private val slugs = SiteSlugs.assign(bundle.pages.map { it.id to it.title }, rootId)

    private fun generate(): SiteExport.Output = SiteExport.generate(
        SiteExport.Input(
            bundle = bundle,
            pageSlugs = slugs,
            versionLabel = "v1.0",
            images = mapOf(imageId to SiteExport.SiteImage("_f/abc.png", 1600, 900, "image/png", listOf("_f/abc-800.png" to 800))),
            mathMl = ::fakeMathMl,
        ),
    )

    /** The shape of the server's converter (the real one is server-only: `io.hiki.server.publish.MathMl`). */
    private fun fakeMathMl(latex: String, display: Boolean): String {
        val source = latex.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        return "<math" + (if (display) " display=\"block\"" else "") + "><semantics><mrow></mrow>" +
            "<annotation encoding=\"application/x-tex\">$source</annotation></semantics></math>"
    }

    private fun html(output: SiteExport.Output, file: String): String = output.files.single { it.path == file }.bytes.decodeToString()

    /** docs/publish.md §11.8.1: a nested page address still links its site relatively (one `../` per extra word). */
    @Test
    fun aNestedPageLinksRelativeToItsDepth() {
        val nested = slugs + (deepId to "sync-and-offline/conflicts")
        val output = SiteExport.generate(SiteExport.Input(bundle, nested, "v1.0", mathMl = ::fakeMathMl))
        val page = html(output, "sync-and-offline/conflicts.html")
        assertTrue("<a class=\"site-name\" href=\"../\">" in page, page)
        assertTrue("action=\"../search\"" in page, page)
        assertTrue("href=\"../installation\"" in page, page)
        assertTrue("href=\"../sync-and-offline/conflicts\" aria-current=\"page\"" in page, page)
        // A top-level page keeps the plain relative links.
        val top = html(output, "installation.html")
        assertTrue("href=\"sync-and-offline/conflicts\"" in top, top)
        assertTrue("action=\"search\"" in top, top)
    }

    @Test
    fun slugsComeFromTitles() {
        assertEquals(mapOf(rootId to "", installId to "installation", syncId to "sync-and-offline", deepId to "conflicts"), slugs)
    }

    @Test
    fun everyPageHasItsTitleAndAllItsText() {
        val output = generate()
        assertEquals(setOf("index.html", "installation.html", "sync-and-offline.html", "conflicts.html", "search-index.json"), output.files.map { it.path }.toSet())
        val expected = mapOf(
            "index.html" to listOf("Hiki docs", "Welcome to the", "Hiki", "handbook, a wiki that works offline.", "Getting started", "Installation", "internal roadmap",
                "First item with", "e^{i\\pi}+1=0", "Second item", "val answer = 42 // the answer", "\\frac{a}{b} = \\sqrt{c}", "alpha", "beta", "Tasks", "Install", "Done", "Plan", "Open"),
            "installation.html" to listOf("Installation", "Download the app. See", "Sync and offline"),
            "sync-and-offline.html" to listOf("Sync and offline", "Changes sync when you are back online."),
            "conflicts.html" to listOf("Conflicts", "Conflicts merge per character."),
        )
        for ((file, texts) in expected) {
            val text = HtmlText.extract(html(output, file))
            for (piece in texts) assertTrue(piece in text, "$file lacks \"$piece\": $text")
        }
    }

    @Test
    fun removingScriptsLeavesTheTextUnchanged() {
        val output = generate()
        for (file in output.files.filter { it.path.endsWith(".html") }) {
            val page = file.bytes.decodeToString()
            assertTrue("<script>" in page, "the enhancement script is there")
            assertEquals(HtmlText.extract(page), HtmlText.extract(HtmlText.removeScripts(page)), file.path)
        }
    }

    @Test
    fun oneH1LangTitleAndDescription() {
        val output = generate()
        for (page in output.pages) {
            val html = html(output, page.file)
            assertEquals(1, Regex("<h1[ >]").findAll(html).count(), page.file)
            assertTrue("<html lang=\"en\">" in html, page.file)
            assertTrue(Regex("<title>[^<]+</title>").containsMatchIn(html), page.file)
            assertTrue("<meta name=\"description\" content=\"" in html, page.file)
            assertEquals(1, Regex("<main[ >]").findAll(html).count())
        }
        assertTrue("<title>Installation · Hiki docs</title>" in html(output, "installation.html"))
        assertTrue("<title>Hiki docs</title>" in html(output, "index.html"))
        assertTrue("content=\"How to install Hiki on every platform.\"" in html(output, "installation.html"), "the Description property wins")
        assertTrue("content=\"Changes sync when you are back online.\"" in html(output, "sync-and-offline.html"), "else the first paragraph")
    }

    @Test
    fun servedPagesGetCanonicalOrNoindex() {
        val output = generate()
        val page = output.pages.single { it.slug == "installation" }
        val stored = html(output, page.file)
        fun served(live: Boolean, listed: Boolean) = SiteHead.inject(
            stored,
            SiteHead.Context(
                siteUrl = "https://hronopik.de/p/hiki-docs/",
                servedBase = if (live) "https://hronopik.de/p/hiki-docs/" else "https://hronopik.de/p/hiki-docs/v/v0.9/",
                slug = page.slug, title = page.title, siteName = "Hiki docs", language = "en", description = page.description,
                firstImage = page.firstImage, crumbs = listOf(SiteHead.Crumb("", "Hiki docs")), live = live, listed = listed,
                lastModified = 1_795_000_000_000L, stylesheetHref = "/_hiki/site/hiki-site.1.css",
            ),
        )
        val live = served(live = true, listed = true)
        assertTrue("<link rel=\"canonical\" href=\"https://hronopik.de/p/hiki-docs/installation\">" in live)
        assertFalse("name=\"robots\"" in live)
        val old = served(live = false, listed = true)
        assertFalse("rel=\"canonical\"" in old)
        assertTrue("<meta name=\"robots\" content=\"noindex, follow\">" in old)
        val unlisted = served(live = true, listed = false)
        assertTrue("<meta name=\"robots\" content=\"noindex, nofollow\">" in unlisted)
        assertFalse(SiteHead.HEAD_MARKER in live)
        assertTrue("application/ld+json" in live && "BreadcrumbList" in live && "TechArticle" in live)
    }

    @Test
    fun crawlingByHrefReachesEveryPage() {
        val output = generate()
        val byFile = output.files.associateBy { it.path }
        fun fileOf(href: String): String? = when {
            href == "./" -> "index.html"
            href.contains('/') || href.contains(':') -> null
            else -> "$href.html"
        }
        val seen = LinkedHashSet<String>()
        val queue = ArrayDeque(listOf("index.html"))
        while (queue.isNotEmpty()) {
            val file = queue.removeFirst()
            if (!seen.add(file)) continue
            val html = byFile.getValue(file).bytes.decodeToString()
            for (href in Regex("<a [^>]*href=\"([^\"]*)\"").findAll(html).map { it.groupValues[1] }) {
                if (href.startsWith("#")) continue
                val target = fileOf(href)
                assertNotNull(target, "$file links outside the site: $href")
                assertTrue(target in byFile, "$file links to a missing $href")
                queue += target
            }
        }
        assertEquals(output.pages.map { it.file }.toSet(), seen)
    }

    @Test
    fun unpublishedLinksAreTextWithoutAddressOrId() {
        val output = generate()
        val root = html(output, "index.html")
        assertTrue(
            "<span class=\"unpublished\" tabindex=\"0\" data-tip=\"Not published\" aria-description=\"Not published\">internal roadmap</span>" in root,
            root,
        )
        for (file in output.files) {
            val text = file.bytes.decodeToString()
            assertFalse(secretId in text, "${file.path} leaks the unpublished page's id")
            assertFalse("hiki:page/" in text, "${file.path} leaks a page link target")
        }
        assertFalse("Not published" in HtmlText.extract(root), "the tooltip is not page text")
        // A database row whose page is published links to it; the other is plain text.
        assertTrue("<a href=\"installation\">Install</a>" in root)
        assertTrue(">Plan</span>" in root && "<a href=\"installation\">Plan" !in root)
    }

    @Test
    fun imagesHaveAltAndSizeAndMathKeepsItsSource() {
        val output = generate()
        val root = html(output, "index.html")
        for (image in Regex("<img [^>]*>").findAll(root).map { it.value }) {
            assertTrue(" alt=\"" in image, image)
            assertTrue(" width=\"" in image && " height=\"" in image, image)
        }
        assertTrue("alt=\"The sync diagram\"" in root)
        assertTrue("srcset=\"_f/abc-800.png 800w, _f/abc.png 1600w\"" in root)
        assertEquals(2, Regex("<annotation encoding=\"application/x-tex\">").findAll(root).count())
        assertTrue("<math display=\"block\">" in root)
        assertTrue("<span class=\"tok-keyword\">val</span>" in root, "code is highlighted statically")
        assertTrue("<span class=\"tok-comment\">// the answer</span>" in root)
        assertTrue("As of <time datetime=\"2026-11-18\">2026-11-18</time> · 2 rows" in root)
    }

    @Test
    fun theSearchIndexHoldsEveryPage() {
        val output = generate()
        val index = output.files.single { it.path == "search-index.json" }.bytes.decodeToString()
        val hits = SitePages.search(index, "back online")
        assertEquals(listOf("sync-and-offline"), hits.map { it.slug })
        assertEquals(listOf("installation"), SitePages.search(index, "INSTALLATION").map { it.slug }.take(1))
        val page = SitePages.searchResults("Hiki docs", "en", "/s.css", "back online", hits)
        assertTrue("<a href=\"sync-and-offline\">Sync and offline</a>" in page)
        assertTrue("noindex" in page)
    }

    @Test
    fun theSitemapListsExactlyTheLivePages() {
        val output = generate()
        val sitemap = SiteMaps.sitemap(output.pages.map { SiteMaps.Entry("https://hronopik.de/p/hiki-docs/" + it.slug, 1_795_000_000_000L) })
        val locations = Regex("<loc>([^<]*)</loc>").findAll(sitemap).map { it.groupValues[1] }.toList()
        assertEquals(listOf("", "installation", "sync-and-offline", "conflicts").map { "https://hronopik.de/p/hiki-docs/$it" }, locations)
        assertTrue(sitemap.startsWith("<?xml"))
        val robots = SiteMaps.robots(listOf("https://hronopik.de/p/hiki-docs/sitemap.xml"))
        assertEquals("User-agent: *\nAllow: /p/\nDisallow: /\nSitemap: https://hronopik.de/p/hiki-docs/sitemap.xml\n", robots)
    }

    @Test
    fun aWorkspaceSiteHasAnIndexRoot() {
        val workspace = bundle.copy(scope = PublishScopes.WORKSPACE, rootPageId = null, siteName = "Team space", pages = bundle.pages.map { if (it.id == rootId) it.copy(parentId = null) else it })
        val workspaceSlugs = SiteSlugs.assign(workspace.pages.map { it.id to it.title }, null)
        val output = SiteExport.generate(SiteExport.Input(workspace, workspaceSlugs, "1"))
        val index = output.files.single { it.path == "index.html" }.bytes.decodeToString()
        assertTrue("<h1>Team space</h1>" in index)
        assertTrue("<ul class=\"site-index\"><li><a href=\"hiki-docs\">Hiki docs</a></li></ul>" in index, index)
        assertNull(output.pages.first().parentId)
    }

    @Test
    fun propertiesAppearOnlyWhenTheBundleHasThem() {
        val withProperties = bundle.copy(
            propertiesShown = true,
            pages = bundle.pages.map { if (it.id == installId) it.copy(properties = listOf(BundleProperty("Status", "Done"))) else it },
        )
        val shown = SiteExport.generate(SiteExport.Input(withProperties, slugs, "v1")).files.single { it.path == "installation.html" }.bytes.decodeToString()
        assertTrue("<dt>Status</dt><dd>Done</dd>" in shown)
        assertFalse("<dl class=\"properties\">" in html(generate(), "installation.html"))
    }
}

/** Text extraction as a text-only crawler sees it: scripts, styles and tags removed, entities decoded. */
internal object HtmlText {
    fun removeScripts(html: String): String = html.replace(Regex("<script[^>]*>[\\s\\S]*?</script>"), "")

    fun extract(html: String): String {
        val body = html.replace(Regex("<script[^>]*>[\\s\\S]*?</script>"), " ")
            .replace(Regex("<style[^>]*>[\\s\\S]*?</style>"), " ")
            .replace(Regex("<head>[\\s\\S]*?</head>"), " ")
            .replace(Regex("<[^>]+>"), " ")
        return body.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&amp;", "&")
            .replace(Regex("\\s+"), " ").trim()
    }
}
