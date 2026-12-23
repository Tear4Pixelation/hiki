package io.hiki.app.editor

import kotlin.test.Test
import kotlin.test.assertEquals

class MathLineSpacingTest {
    private fun assertSpaced(expected: String, latex: String) = assertEquals(expected, MathLineSpacing.apply(latex))

    @Test
    fun linesOfAnEquationGetAnEmptyRowBetween() {
        assertSpaced("""\begin{aligned} a &= b \\\\ c &= d \\\\ e &= f \end{aligned}""", """\begin{aligned} a &= b \\ c &= d \\ e &= f \end{aligned}""")
        assertSpaced("""\begin{align*} a \\[6pt]\\ b \\ \end{align*}""", """\begin{align*} a \\[6pt] b \\ \end{align*}""")
        assertSpaced("""a = b \\\\ c = d \\""", """a = b \\ c = d \\""")
    }

    @Test
    fun linesBesideAFractionGetMore() {
        assertSpaced(
            """\begin{aligned} a &= \frac{1}{2} \\\\\\\\ &= b \\\\ &= c \\\\\\\\ &= \int_0^1 x \end{aligned}""",
            """\begin{aligned} a &= \frac{1}{2} \\ &= b \\ &= c \\ &= \int_0^1 x \end{aligned}""",
        )
    }

    @Test
    fun matricesCasesAndNestedRowsStayAsTheyAre() {
        for (latex in listOf(
            """x^2""",
            """\begin{pmatrix} 1 & 0 \\ 0 & 1 \end{pmatrix}""",
            """f = \begin{cases} 1 \\ 2 \end{cases}""",
            """\sum_{\substack{i \\ j}} x""",
            """a % \\ b""",
        )) assertSpaced(latex, latex)
        assertSpaced(
            """\begin{aligned} A &= \begin{pmatrix} 1 \\ 2 \end{pmatrix} \\\\\\\\ B &= \sum_{\substack{i \\ j}} \end{aligned}""",
            """\begin{aligned} A &= \begin{pmatrix} 1 \\ 2 \end{pmatrix} \\ B &= \sum_{\substack{i \\ j}} \end{aligned}""",
        )
    }
}
