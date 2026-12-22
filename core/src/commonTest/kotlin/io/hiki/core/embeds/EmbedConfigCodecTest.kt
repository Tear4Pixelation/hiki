package io.hiki.core.embeds

import io.hiki.core.markdown.BlockSyntax
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.search.TextSearch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** docs/embeds.md §2.1: the text format, canonical JSON, strict reading and limits. */
class EmbedConfigCodecTest {
    private val pageId = PageId("0193a000-0000-7000-8000-000000000001")
    private val firstBlock = BlockId("0193a000-0000-7000-8000-0000000000a1")
    private val untilBlock = BlockId("0193a000-0000-7000-8000-0000000000a2")
    private val range = BlockRange(RangeBound(FractionalIndex("a3"), firstBlock), RangeBound(FractionalIndex("a7"), untilBlock))
    private val config = EmbedConfig(EmbedSource.of(pageId, range))

    private fun fenced(body: String) = "```hiki-embed\n$body\n```"

    @Test
    fun theTextIsTheFenceAndCanonicalJson() {
        val expected = fenced(
            """{"src":{"from":{"block":"${firstBlock.value}","pos":"a3"},"page":"${pageId.value}",""" +
                """"until":{"block":"${untilBlock.value}","pos":"a7"}},"v":1}""",
        )
        assertEquals(expected, EmbedConfigCodec.render(config))
        assertEquals(config, EmbedConfigCodec.parse(expected))
    }

    @Test
    fun absentBoundsAreLeftOutAndBothAbsentIsTheWholePage() {
        val whole = EmbedConfig(EmbedSource.of(pageId, BlockRange.WHOLE_PAGE))
        assertEquals(EmbedSource.WholePage(pageId), whole.source)
        assertEquals(fenced("""{"src":{"page":"${pageId.value}"},"v":1}"""), EmbedConfigCodec.render(whole))
        // A Range source whose range is open renders the same text and reads back canonical.
        assertEquals(EmbedConfigCodec.render(whole), EmbedConfigCodec.render(EmbedConfig(EmbedSource.Range(pageId, BlockRange.WHOLE_PAGE))))
        val toEnd = EmbedConfig(EmbedSource.of(pageId, BlockRange(range.from, null)))
        val text = EmbedConfigCodec.render(toEnd)
        assertFalse("until" in text)
        assertEquals(toEnd, EmbedConfigCodec.parse(text))
        val fromStart = EmbedConfig(EmbedSource.of(pageId, BlockRange(null, range.until)))
        assertEquals(fromStart, EmbedConfigCodec.parse(EmbedConfigCodec.render(fromStart)))
    }

    @Test
    fun anyKeyOrderAndWhitespaceReadsAndRendersCanonical() {
        val loose = fenced(
            """{ "v": 1, "src": { "until": {"pos":"a7","block":"${untilBlock.value}"}, "page": "${pageId.value}",""" +
                """ "from": {"pos":"a3","block":"${firstBlock.value}"} } }""",
        )
        val parsed = EmbedConfigCodec.parse(loose)
        assertEquals(config, parsed)
        assertEquals(EmbedConfigCodec.render(config), EmbedConfigCodec.render(parsed!!))
        assertEquals(config, EmbedConfigCodec.parse(EmbedConfigCodec.render(config) + "  \n"), "trailing whitespace after the fence")
    }

    @Test
    fun malformedUnknownAndOversizedConfigsReadAsNull() {
        val page = pageId.value
        val bad = listOf(
            fenced("""{"src":{"page":"$page"},"v":2}"""),
            fenced("""{"src":{"page":"$page"},"v":"1"}"""),
            fenced("""{"src":{"page":"$page"}}"""),
            fenced("""{"src":{"page":"$page"},"v":1,"title":"Release notes"}"""),
            fenced("""{"src":{"page":"$page","extra":1},"v":1}"""),
            fenced("""{"src":{},"v":1}"""),
            fenced("""{"src":{"page":"not-a-uuid"},"v":1}"""),
            fenced("""{"src":{"page":"$page","from":{"pos":"","block":"${firstBlock.value}"}},"v":1}"""),
            fenced("""{"src":{"page":"$page","from":{"pos":"a3"}},"v":1}"""),
            fenced("""{"src":{"page":"$page","from":{"pos":"!!","block":"${firstBlock.value}"}},"v":1}"""),
            fenced("""{"src":{"page":"$page","from":null},"v":1}"""),
            fenced("""[1,2]"""),
            fenced("""{"src":"""),
            "```hiki-embed\n{\"src\":{\"page\":\"$page\"},\"v\":1}",
            "```hiki-embedded\n{\"src\":{\"page\":\"$page\"},\"v\":1}\n```",
            "plain text",
        )
        for (text in bad) assertNull(EmbedConfigCodec.parse(text), text)
        val padding = " ".repeat(EmbedConfigCodec.MAX_CONFIG_LENGTH)
        assertNull(EmbedConfigCodec.parse(fenced("""{"src":{"page":"$page"},$padding"v":1}""")), "over 1,000 characters")
        assertEquals(EmbedSource.WholePage(pageId), EmbedConfigCodec.parse(fenced("""{"src":{"page":"$page"},"v":1}"""))?.source)
    }

    @Test
    fun embedTextIsAnAtomicCodeBlockNotADatabaseAndIsNotSearched() {
        val text = EmbedConfigCodec.render(config)
        assertTrue(EmbedConfigCodec.isEmbedText(text))
        assertTrue(EmbedConfigCodec.isEmbedText("```hiki-embed"), "readable or not, by its first line")
        assertFalse(EmbedConfigCodec.isEmbedText("```hiki-embedded\n{}\n```"))
        val syntax = BlockSyntax.of(text)
        assertTrue(syntax.isEmbed)
        assertFalse(syntax.isDatabase)
        assertFalse(BlockSyntax.of("> $text").isEmbed, "only outside containers")
        assertFalse(BlockSyntax.of("```kotlin\nval x = 1\n```").isEmbed)
        assertEquals(pageId, EmbedConfigCodec.sourcePageOf(text))
        assertNull(EmbedConfigCodec.sourcePageOf("```kotlin\nx\n```"))
        assertEquals("", TextSearch.searchableBlockText(text))
    }
}
