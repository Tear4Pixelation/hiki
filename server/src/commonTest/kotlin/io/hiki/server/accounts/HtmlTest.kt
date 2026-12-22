package io.hiki.server.accounts

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The templating layer of the served pages: everything escaped by default. */
class HtmlTest {
    @Test
    fun textAndAttributesAreEscaped() {
        val fragment = html {
            element("p", "class" to "lede", "title" to "\"><script>x</script>", "hidden" to true, "data-none" to null, "data-off" to false) {
                text("Mallory <b>&</b> 'co'")
            }
        }
        assertEquals(
            """<p class="lede" title="&quot;&gt;&lt;script&gt;x&lt;/script&gt;" hidden>Mallory &lt;b&gt;&amp;&lt;/b&gt; &#39;co&#39;</p>""",
            fragment.markup,
        )
    }

    @Test
    fun onlyHtmlValuesGoInAsMarkupAndNamesAreChecked() {
        val inner = html { element("b") { text("<i>") } }
        assertEquals("<span><b>&lt;i&gt;</b></span>", html { element("span") { append(inner) } }.markup)
        assertFailsWith<IllegalArgumentException> { html { element("p onclick") } }
        assertFailsWith<IllegalArgumentException> { html { element("p", "on\"click" to "x") } }
    }

    @Test
    fun initialsSkipSmallWords() {
        assertEquals("HH", AuthKit.initials("Hiki at home"))
        assertEquals("NH", AuthKit.initials("New Hiki server"))
        assertEquals("H", AuthKit.initials("hiki.test"))
    }

    @Test
    fun datesAreWrittenInUtc() {
        val instant = kotlin.time.Instant.parse("2026-11-23T14:32:10Z")
        assertEquals("23 November", AuthDates.dayMonth(instant))
        assertEquals("14:32 UTC", AuthDates.clock(instant))
        assertEquals("5 min ago", AuthDates.relative(instant, instant + kotlin.time.Duration.parse("5m")))
        assertEquals("29 February", AuthDates.dayMonth(kotlin.time.Instant.parse("2028-02-29T00:00:00Z")))
    }
}
