package io.hiki.core.markdown

import io.hiki.core.files.FileId
import io.hiki.core.operations.CONFLICT_COPY_PREFIX
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Image blocks (docs/images.md §2): the whole text is one image; round trips lose nothing. */
class ImageMarkdownTest {
    private val fileId = FileId("3f9a0c1e5b7d42a8c6e1f0b2a4d6c8e0")

    @Test
    fun parsesTheCanonicalForm() {
        val image = ImageMarkdown.parse("![A cat](hiki:file/${fileId.value}){height=480}")!!
        assertEquals("A cat", image.alt)
        assertEquals(ImageTarget.File(fileId), image.target)
        assertEquals(480, image.height)
        assertEquals(BlockKind.Image, BlockSyntax.of("![A cat](hiki:file/${fileId.value}){height=480}").kind)
    }

    @Test
    fun heightIsOptionalAndTitleIsKept() {
        val text = "![](hiki:file/${fileId.value} \"The \\\"title\\\"\")"
        val image = ImageMarkdown.parse(text)!!
        assertEquals("", image.alt)
        assertNull(image.height)
        assertEquals("The \"title\"", image.title)
        assertEquals(text, ImageMarkdown.format(image))
    }

    @Test
    fun otherAttributesSurviveARoundTrip() {
        val text = "![x](hiki:file/${fileId.value}){height=200 .wide #fig1 align=center}"
        val image = ImageMarkdown.parse(text)!!
        assertEquals(listOf(".wide", "#fig1", "align=center"), image.otherAttributes)
        assertEquals(text, ImageMarkdown.format(image))
        assertEquals("![x](hiki:file/${fileId.value}){height=320 .wide #fig1 align=center}", ImageMarkdown.withHeight(text, 320))
        assertEquals("![x](hiki:file/${fileId.value}){.wide #fig1 align=center}", ImageMarkdown.withHeight(text, null))
    }

    @Test
    fun invalidHeightsAreKeptAsWrittenNotApplied() {
        val image = ImageMarkdown.parse("![x](hiki:file/${fileId.value}){height=abc}")!!
        assertNull(image.height)
        assertEquals(listOf("height=abc"), image.otherAttributes)
        assertEquals("![x](hiki:file/${fileId.value}){height=90}", ImageMarkdown.withHeight("![x](hiki:file/${fileId.value}){height=abc}", 90))
        assertEquals(10_000, ImageMarkdown.parse(ImageMarkdown.withHeight("![x](a.png)", 99_999)!!)!!.height)
        // The size is the height (decided 2026-11-27); a width is another tool's attribute, kept as written.
        val withWidth = ImageMarkdown.parse("![x](a.png){width=480}")!!
        assertNull(withWidth.height)
        assertEquals(listOf("width=480"), withWidth.otherAttributes)
        assertEquals("![x](a.png){height=200 width=480}", ImageMarkdown.withHeight("![x](a.png){width=480}", 200))
    }

    @Test
    fun altTextEscapesBrackets() {
        val markdown = ImageMarkdown.of(fileId, alt = "a [b] c\\d")
        assertEquals("![a \\[b\\] c\\\\d](hiki:file/${fileId.value})", markdown)
        assertEquals("a [b] c\\d", ImageMarkdown.parse(markdown)!!.alt)
        assertEquals("![new](hiki:file/${fileId.value})", ImageMarkdown.withAlt(markdown, "new"))
    }

    @Test
    fun targetsAreClassified() {
        assertEquals(ImageTarget.External("https://example.com/cat.png"), ImageMarkdown.parse("![c](https://example.com/cat.png)")!!.target)
        assertEquals(ImageTarget.Other("cat.png"), ImageMarkdown.parse("![c](cat.png)")!!.target)
        assertEquals(ImageTarget.Other("hiki:file/short"), ImageMarkdown.parse("![c](hiki:file/short)")!!.target)
        assertEquals(ImageTarget.Other("my cat.png"), ImageMarkdown.parse("![c](<my cat.png>)")!!.target)
        assertEquals("![c](<my cat.png>)", ImageMarkdown.format(ImageMarkdown.parse("![c](<my cat.png>)")!!))
        assertEquals(ImageTarget.External("https://en.wikipedia.org/wiki/Cat_(disambiguation)"), ImageMarkdown.parse("![c](https://en.wikipedia.org/wiki/Cat_(disambiguation))")!!.target)
    }

    @Test
    fun anythingButExactlyOneImageIsAParagraph() {
        for (text in listOf(
            "![a](b.png) and text",
            "text ![a](b.png)",
            "![a](b.png)![c](d.png)",
            "![a](b.png)\n",
            "![a](b.png){height=1",
            "![a](b.png) {height=1}",
            "![a](b.png x)",
            "![a]",
            "![a](<b>",
            "![a](b.png",
            "![a](b(.png)",
            "![a [b]](c.png)",
            "![]()",
        )) {
            assertNull(ImageMarkdown.parse(text), text)
            assertEquals(BlockKind.Paragraph, BlockSyntax.of(text).kind, text)
        }
    }

    @Test
    fun imagesAreAtomicAndKeepTheirKindInAConflictCopy() {
        assertTrue(BlockKind.Image.isAtomic)
        val text = ImageMarkdown.of(fileId)
        // A prefixed copy would no longer start with `![`, so the conflict copy is a label block plus the image.
        assertEquals(BlockKind.Paragraph, BlockSyntax.of(CONFLICT_COPY_PREFIX + text).kind)
        val parsed = InlineParser.parse(text)
        assertTrue(parsed.spans.isEmpty())
    }
}
