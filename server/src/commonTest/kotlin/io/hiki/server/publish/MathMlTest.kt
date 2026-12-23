package io.hiki.server.publish

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** LaTeX → MathML Core for published pages (docs/publish.md §4.2): the server-only converter. */
class MathMlTest {
    @Test
    fun formulasBecomeMathMlWithTheirSource() {
        val inline = assertNotNull(MathMl.convert("x^2 + y_i", display = false))
        assertTrue(inline.startsWith("<math><semantics>"), inline)
        assertTrue("<msup><mi>x</mi><mn>2</mn></msup>" in inline, inline)
        assertTrue("<msub><mi>y</mi><mi>i</mi></msub>" in inline, inline)
        assertTrue("<annotation encoding=\"application/x-tex\">x^2 + y_i</annotation>" in inline)
        val block = assertNotNull(MathMl.convert("\\frac{1}{2} \\le \\sqrt{x}", display = true))
        assertTrue(block.startsWith("<math display=\"block\">"))
        assertTrue("<mfrac><mn>1</mn><mn>2</mn></mfrac>" in block, block)
        assertTrue("<msqrt><mi>x</mi></msqrt>" in block, block)
        assertTrue("≤" in block)
        val sum = assertNotNull(MathMl.convert("\\sum_{i=1}^{n} i", display = true))
        assertTrue("<munderover><mo movablelimits=\"true\">∑</mo>" in sum, sum)
        assertTrue("<mi mathvariant=\"normal\">sin</mi>" in assertNotNull(MathMl.convert("\\sin x", false)))
        assertTrue("ℝ" in assertNotNull(MathMl.convert("\\mathbb{R}", false)))
        val matrix = assertNotNull(MathMl.convert("\\begin{pmatrix} a & b \\\\ c & d \\end{pmatrix}", true))
        assertTrue("<mtable>" in matrix && "<mtr><mtd><mi>a</mi></mtd><mtd><mi>b</mi></mtd></mtr>" in matrix, matrix)
        assertTrue("&lt;" in assertNotNull(MathMl.convert("a < b", false)), "escaped")
    }

    @Test
    fun alignmentAndSpacingWorkWithoutMathMlsAttributes() {
        val aligned = assertNotNull(MathMl.convert("\\begin{aligned} f(x) &= a - b \\\\ &= \\frac{1}{2} \\end{aligned}", true))
        assertTrue("<mtable columnalign=\"right left\" class=\"lines\"" in aligned, aligned)
        assertTrue("<mtr><mtd class=\"right\">" in aligned && "<mtd class=\"left\">" in aligned, aligned)
        assertTrue("<mo>−</mo>" in aligned, aligned)
        assertTrue("<mo form=\"prefix\" stretchy=\"false\">(</mo>" in aligned, aligned)
        val gather = assertNotNull(MathMl.convert("\\begin{gather} a \\\\ b \\end{gather}", true))
        assertTrue("class=\"lines\"" in gather && "<mtd class" !in gather, gather)
        assertTrue("<mtd class=\"left\">" in assertNotNull(MathMl.convert("\\begin{cases} 1 & x \\\\ 2 & y \\end{cases}", true)))
    }

    @Test
    fun unknownCommandsFallBack() {
        assertNull(MathMl.convert("\\someunknownmacro{x}", false))
        assertFalse(MathMl.isSupported("", false))
        assertTrue(MathMl.isSupported("e^{i\\pi}+1=0", false))
    }
}
