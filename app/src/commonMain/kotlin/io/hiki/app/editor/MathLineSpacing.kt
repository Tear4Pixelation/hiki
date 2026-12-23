package io.hiki.app.editor

/**
 * More room between the lines of a formula. The renderer puts 0.2 em between the rows of `aligned` and its relatives
 * (LaTeX has 0.3 em on top of a full line's height) and offers no way to change it, not even with `\\[6pt]`. So the
 * LaTeX it is given gets empty rows between two lines, each 0.2 em more: one between plain lines, three beside a line with
 * something tall (a fraction, an integral), whose bars and limits otherwise nearly touch the next line. Only what is
 * drawn changes, never the stored text. Matrices, `cases` and `\substack` keep their rows close, as in LaTeX.
 */
internal object MathLineSpacing {
    private val SPACED_ENVIRONMENTS = setOf("align", "aligned", "alignat", "alignedat", "flalign", "gather", "gathered", "split", "eqnarray")

    private val TALL = Regex("""\\([dtc]?frac|d?binom|i*int|oint|sum|prod|bigcup|bigcap|left|begin|under\w+|over(?:brace|set)|substack)(?![a-z])""")
    private const val ROWS_BETWEEN_PLAIN_LINES = 1
    private const val ROWS_BESIDE_TALL_LINES = 3

    /** An open environment: whether its lines get more room, the depth of `{` it began at and where its line starts. */
    private class Environment(val spaced: Boolean, val braces: Int, var lineStart: Int)

    fun apply(latex: String): String {
        if ("\\\\" !in latex) return latex
        val result = StringBuilder(latex.length + 32)
        val environments = ArrayList<Environment>()
        environments += Environment(spaced = true, braces = 0, lineStart = 0)
        var braces = 0
        var index = 0
        while (index < latex.length) {
            val start = index
            when {
                latex.startsWith("\\\\", index) -> {
                    index = endOfLineBreak(latex, index + 2)
                    result.append(latex, start, index)
                    val environment = environments.last()
                    if (environment.spaced && environment.braces == braces) {
                        if (hasLineAfter(latex, index)) {
                            val nextBreak = latex.indexOf("\\\\", index).let { if (it < 0) latex.length else it }
                            val isTall = TALL.containsMatchIn(latex.substring(environment.lineStart, start)) || TALL.containsMatchIn(latex.substring(index, nextBreak))
                            repeat(if (isTall) ROWS_BESIDE_TALL_LINES else ROWS_BETWEEN_PLAIN_LINES) { result.append("\\\\") }
                        }
                        environment.lineStart = index
                    }
                    continue
                }
                latex.startsWith(BEGIN, index) || latex.startsWith(END, index) -> {
                    val isBegin = latex.startsWith(BEGIN, index)
                    val nameStart = index + if (isBegin) BEGIN.length else END.length
                    val nameEnd = latex.indexOf('}', nameStart)
                    if (nameEnd < 0) return latex
                    val name = latex.substring(nameStart, nameEnd).removeSuffix("*")
                    if (isBegin) {
                        environments += Environment(name in SPACED_ENVIRONMENTS, braces, lineStart = nameEnd + 1)
                    } else if (environments.size > 1) {
                        environments.removeAt(environments.lastIndex)
                    }
                    index = nameEnd + 1
                }
                latex[index] == '\\' -> index = (index + 2).coerceAtMost(latex.length)
                latex[index] == '%' -> index = latex.indexOf('\n', index).let { if (it < 0) latex.length else it }
                else -> {
                    if (latex[index] == '{') braces++ else if (latex[index] == '}') braces--
                    index++
                }
            }
            result.append(latex, start, index)
        }
        return result.toString()
    }

    /** After `\\`: past its `*` and `[6pt]`. */
    private fun endOfLineBreak(latex: String, start: Int): Int {
        var end = start
        if (latex.getOrNull(end) == '*') end++
        if (latex.getOrNull(end) == '[') {
            val close = latex.indexOf(']', end)
            if (close > 0) end = close + 1
        }
        return end
    }

    /** False at the formula's or the environment's end: a last `\\` starts no line. */
    private fun hasLineAfter(latex: String, index: Int): Boolean {
        val next = latex.substring(index).trimStart()
        return next.isNotEmpty() && !next.startsWith(END)
    }

    private const val BEGIN = "\\begin{"
    private const val END = "\\end{"
}
