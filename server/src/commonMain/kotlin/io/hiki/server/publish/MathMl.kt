package io.hiki.server.publish


import io.hiki.latex.parser.LatexParser
import io.hiki.latex.parser.model.LatexNode

/**
 * LaTeX → MathML Core (docs/publish.md §4.2), for published pages: the formula as `<math>` with the LaTeX kept in an
 * `<annotation encoding="application/x-tex">`, so crawlers index the source, screen readers read the MathML, and it
 * renders without JavaScript. It parses with the same parser the app renders with (`latex-parser`, vendored as
 * `io.hiki.latex` for every target).
 *
 * [convert] answers null for a formula it can't express faithfully (an unknown command, a parse error, an environment
 * MathML Core has no equivalent for): the app then renders that formula to an image (the fallback) while building the
 * bundle, and the site shows the image with the LaTeX as visually hidden text.
 */
object MathMl {
    /** The longest formula converted; longer ones fall back to an image. */
    const val MAX_LATEX_LENGTH: Int = 4_000

    /** Whether [convert] can express [latex] (the app asks this to decide which formulas need a fallback image). */
    fun isSupported(latex: String, display: Boolean): Boolean = convert(latex, display) != null

    /** `<math>…</math>` for [latex], or null when it is not supported. */
    fun convert(latex: String, display: Boolean): String? {
        val source = latex.trim()
        if (source.isEmpty() || source.length > MAX_LATEX_LENGTH) return null
        val document = try {
            LatexParser().parse(source)
        } catch (failure: Exception) {
            return null
        }
        val body = try {
            Writer().apply { row(document.children) }.result()
        } catch (unsupported: Unsupported) {
            return null
        }
        return buildString {
            append("<math")
            if (display) append(" display=\"block\"")
            append("><semantics><mrow>").append(body).append("</mrow>")
            append("<annotation encoding=\"application/x-tex\">").append(escapeXml(source)).append("</annotation>")
            append("</semantics></math>")
        }
    }

    private class Unsupported : RuntimeException()

    private class Writer {
        private val out = StringBuilder()

        fun result(): String = out.toString()

        fun row(nodes: List<LatexNode>) {
            for (node in nodes) node(node)
        }

        /** [node] as exactly one MathML element (wrapped in `<mrow>` when it is several). */
        fun single(node: LatexNode) {
            val children = (node as? LatexNode.Group)?.children
                ?.filterNot { it is LatexNode.Space && it.type == LatexNode.Space.SpaceType.SOURCE }
            if (children != null && children.size == 1) return single(children[0])
            if (children != null) {
                out.append("<mrow>")
                row(children)
                out.append("</mrow>")
                return
            }
            val inner = Writer().apply { node(node) }.result()
            if (countTopLevel(inner) == 1) out.append(inner) else out.append("<mrow>").append(inner).append("</mrow>")
        }

        fun node(node: LatexNode) {
            when (node) {
                is LatexNode.Document -> row(node.children)
                is LatexNode.Group -> {
                    out.append("<mrow>")
                    row(node.children)
                    out.append("</mrow>")
                }
                is LatexNode.InlineMath -> row(node.children)
                is LatexNode.DisplayMath -> row(node.children)
                is LatexNode.Text -> text(node.content)
                is LatexNode.Symbol -> symbol(node)
                is LatexNode.Operator -> element("mi", node.op, " mathvariant=\"normal\"").also { applyFunction() }
                is LatexNode.OperatorName -> element("mi", node.name, " mathvariant=\"normal\"").also { applyFunction() }
                is LatexNode.Superscript -> scripts(node.base, sub = null, sup = node.exponent)
                is LatexNode.Subscript -> {
                    // `x_i^2` parses as Superscript(Subscript(x, i), 2) or Subscript(Superscript(..)); merge the first.
                    scripts(node.base, sub = node.index, sup = null)
                }
                is LatexNode.Fraction -> fraction(node)
                is LatexNode.Binomial -> {
                    out.append("<mrow><mo stretchy=\"true\">(</mo><mfrac linethickness=\"0\">")
                    single(node.top)
                    single(node.bottom)
                    out.append("</mfrac><mo stretchy=\"true\">)</mo></mrow>")
                }
                is LatexNode.Root -> {
                    val index = node.index
                    if (index == null) {
                        out.append("<msqrt>")
                        single(node.content)
                        out.append("</msqrt>")
                    } else {
                        out.append("<mroot>")
                        single(node.content)
                        single(index)
                        out.append("</mroot>")
                    }
                }
                is LatexNode.Space -> space(node.type)
                is LatexNode.HSpace -> out.append("<mspace width=\"").append(cssLength(node.dimension)).append("\"></mspace>")
                is LatexNode.NewLine -> throw Unsupported()
                is LatexNode.Delimited -> delimited(node.left, node.right, node.content)
                is LatexNode.ManualSizedDelimiter -> {
                    val size = "${node.size}em"
                    element("mo", delimiterText(node.delimiter), " stretchy=\"true\" symmetric=\"true\" minsize=\"$size\" maxsize=\"$size\"")
                }
                is LatexNode.Accent -> accent(node)
                is LatexNode.TextAccent -> {
                    val content = (node.content as? LatexNode.Text)?.content ?: throw Unsupported()
                    element("mtext", content + node.accent.combining)
                }
                is LatexNode.BigOperator -> bigOperator(node)
                is LatexNode.Matrix -> matrix(node)
                is LatexNode.Array -> table(node.rows, node.alignment)
                is LatexNode.Aligned -> table(node.rows, alignment = if (node.envName?.startsWith("gather") == true) "c" else null, aligned = true)
                is LatexNode.Split -> table(node.rows, alignment = null, aligned = true)
                is LatexNode.Cases -> {
                    out.append("<mrow><mo stretchy=\"true\">{</mo><mtable columnalign=\"left left\">")
                    for ((value, condition) in node.cases) {
                        out.append("<mtr><mtd class=\"left\">")
                        single(value)
                        out.append("</mtd><mtd class=\"left\">")
                        single(condition)
                        out.append("</mtd></mtr>")
                    }
                    out.append("</mtable></mrow>")
                }
                is LatexNode.Style -> style(node)
                is LatexNode.TextMode -> {
                    if (node.content.isNotEmpty() && node.content.any { it !is LatexNode.Text && it !is LatexNode.Space }) throw Unsupported()
                    val text = if (node.content.isEmpty()) node.text else node.content.joinToString("") { (it as? LatexNode.Text)?.content ?: " " }
                    element("mtext", text.replace(' ', ' '))
                }
                is LatexNode.MathClass -> {
                    out.append("<mrow>")
                    row(node.content)
                    out.append("</mrow>")
                }
                is LatexNode.Color -> {
                    val color = safeColor(node.color) ?: throw Unsupported()
                    out.append("<mstyle mathcolor=\"").append(color).append("\">")
                    row(node.content)
                    out.append("</mstyle>")
                }
                is LatexNode.MathStyle -> {
                    val displayStyle = when (node.mathStyleType) {
                        LatexNode.MathStyle.MathStyleType.DISPLAY, LatexNode.MathStyle.MathStyleType.CRAMPED_DISPLAY -> "true"
                        else -> "false"
                    }
                    out.append("<mstyle displaystyle=\"").append(displayStyle).append("\">")
                    row(node.content)
                    out.append("</mstyle>")
                }
                is LatexNode.Boxed -> {
                    out.append("<mrow class=\"boxed\">")
                    row(node.content)
                    out.append("</mrow>")
                }
                is LatexNode.Phantom -> {
                    out.append("<mphantom>")
                    row(node.content)
                    out.append("</mphantom>")
                }
                is LatexNode.ExtensibleArrow -> extensibleArrow(node)
                is LatexNode.Stack -> stack(node)
                is LatexNode.Negation -> {
                    out.append("<mrow>")
                    single(node.content)
                    out.append("<mo≯</mo></mrow>")
                }
                is LatexNode.ModOperator -> {
                    val content = node.content
                    when (node.modStyle) {
                        LatexNode.ModOperator.ModStyle.BMOD -> element("mo", "mod", " lspace=\"0.2222em\" rspace=\"0.2222em\"")
                        LatexNode.ModOperator.ModStyle.PMOD -> {
                            out.append("<mrow><mo lspace=\"1em\">(</mo><mi mathvariant=\"normal\">mod</mi><mspace width=\"0.3333em\"></mspace>")
                            if (content != null) single(content)
                            out.append("<mo>)</mo></mrow>")
                        }
                        LatexNode.ModOperator.ModStyle.MOD -> {
                            out.append("<mrow><mspace width=\"1em\"></mspace><mi mathvariant=\"normal\">mod</mi><mspace width=\"0.3333em\"></mspace>")
                            if (content != null) single(content)
                            out.append("</mrow>")
                        }
                    }
                }
                is LatexNode.Smash -> row(node.content)
                is LatexNode.Label -> Unit
                else -> throw Unsupported()
            }
        }

        private fun applyFunction() {
            out.append("<mo>⁡</mo>")
        }

        private fun element(tag: String, text: String, attributes: String = "") {
            out.append('<').append(tag).append(attributes).append('>').append(escapeXml(text)).append("</").append(tag).append('>')
        }

        /** Plain math text: digits (with a decimal point) as numbers, letters as identifiers, the rest as operators. */
        private fun text(content: String) {
            var index = 0
            while (index < content.length) {
                val character = content[index]
                when {
                    character.isDigit() -> {
                        val end = numberEnd(content, index)
                        element("mn", content.substring(index, end))
                        index = end
                        continue
                    }
                    character.isLetter() -> element("mi", character.toString())
                    character.isWhitespace() -> Unit
                    // Chrome draws a hyphen as it is, and spaces a bracket like an operator unless told what it is.
                    character == '-' -> element("mo", "−")
                    character == '(' || character == '[' -> element("mo", character.toString(), " form=\"prefix\" stretchy=\"false\"")
                    character == ')' || character == ']' -> element("mo", character.toString(), " form=\"postfix\" stretchy=\"false\"")
                    else -> element("mo", character.toString())
                }
                index++
            }
        }

        private fun numberEnd(content: String, start: Int): Int {
            var end = start
            while (end < content.length && (content[end].isDigit() || (content[end] == '.' && end + 1 < content.length && content[end + 1].isDigit()))) end++
            return end
        }

        private fun symbol(node: LatexNode.Symbol) {
            val glyph = node.unicode
            if (glyph.isEmpty()) throw Unsupported()
            val single = glyph.singleOrNull()
            val isLetter = single != null && (single.isLetter() || single in "∂∞∅ℏℓ℘ℜℑℵ") ||
                (glyph.length == 2 && glyph[0].isHighSurrogate()) // mathematical alphanumerics
            if (isLetter) element("mi", glyph) else element("mo", glyph)
        }

        private fun scripts(base: LatexNode, sub: LatexNode?, sup: LatexNode?) {
            // Merge `x_i^2` (Superscript(Subscript(x, i), 2)) into one msubsup.
            var actualBase = base
            var actualSub = sub
            var actualSup = sup
            if (sup != null && sub == null && base is LatexNode.Subscript) {
                actualBase = base.base
                actualSub = base.index
            } else if (sub != null && sup == null && base is LatexNode.Superscript) {
                actualBase = base.base
                actualSup = base.exponent
            }
            if (actualBase is LatexNode.BigOperator && actualBase.subscript == null && actualBase.superscript == null) {
                bigOperator(actualBase.copy(subscript = actualSub, superscript = actualSup))
                return
            }
            val tag = when {
                actualSub != null && actualSup != null -> "msubsup"
                actualSub != null -> "msub"
                else -> "msup"
            }
            out.append('<').append(tag).append('>')
            if (actualBase is LatexNode.Text && actualBase.content.isEmpty()) out.append("<mrow></mrow>") else single(actualBase)
            actualSub?.let(::single)
            actualSup?.let(::single)
            out.append("</").append(tag).append('>')
        }

        private fun fraction(node: LatexNode.Fraction) {
            val attributes = when (node.style) {
                LatexNode.Fraction.FractionStyle.RULELESS -> " linethickness=\"0\""
                else -> ""
            }
            val styled = when (node.style) {
                LatexNode.Fraction.FractionStyle.DISPLAY, LatexNode.Fraction.FractionStyle.CONTINUED -> "true"
                LatexNode.Fraction.FractionStyle.TEXT -> "false"
                else -> null
            }
            if (styled != null) out.append("<mstyle displaystyle=\"").append(styled).append("\">")
            out.append("<mfrac").append(attributes).append('>')
            single(node.numerator)
            single(node.denominator)
            out.append("</mfrac>")
            if (styled != null) out.append("</mstyle>")
        }

        private fun space(type: LatexNode.Space.SpaceType) {
            val width = when (type) {
                LatexNode.Space.SpaceType.THIN -> "0.1667em"
                LatexNode.Space.SpaceType.MEDIUM -> "0.2222em"
                LatexNode.Space.SpaceType.THICK -> "0.2778em"
                LatexNode.Space.SpaceType.QUAD -> "1em"
                LatexNode.Space.SpaceType.QQUAD -> "2em"
                // Whitespace typed in the source has no width in math mode.
                LatexNode.Space.SpaceType.SOURCE -> return
                LatexNode.Space.SpaceType.NORMAL, LatexNode.Space.SpaceType.NON_BREAKING -> "0.25em"
                LatexNode.Space.SpaceType.NEGATIVE_THIN -> "-0.1667em"
            }
            out.append("<mspace width=\"").append(width).append("\"></mspace>")
        }

        private fun delimited(left: String, right: String, content: List<LatexNode>) {
            out.append("<mrow>")
            if (left.isNotEmpty()) element("mo", delimiterText(left), " fence=\"true\" stretchy=\"true\"")
            row(content)
            if (right.isNotEmpty()) element("mo", delimiterText(right), " fence=\"true\" stretchy=\"true\"")
            out.append("</mrow>")
        }

        private fun delimiterText(delimiter: String): String = when (delimiter) {
            "\\{", "lbrace", "{" -> "{"
            "\\}", "rbrace", "}" -> "}"
            "langle" -> "⟨"
            "rangle" -> "⟩"
            "lfloor" -> "⌊"
            "rfloor" -> "⌋"
            "lceil" -> "⌈"
            "rceil" -> "⌉"
            "vert", "|", "lvert", "rvert" -> "|"
            "Vert", "\\|", "lVert", "rVert" -> "‖"
            "." -> ""
            else -> if (delimiter.length <= 2 && delimiter.none { it.isLetter() }) delimiter else throw Unsupported()
        }

        private fun accent(node: LatexNode.Accent) {
            val type = node.accentType
            val (mark, under) = when (type) {
                LatexNode.Accent.AccentType.HAT -> "^" to false
                LatexNode.Accent.AccentType.WIDEHAT -> "^" to false
                LatexNode.Accent.AccentType.TILDE -> "~" to false
                LatexNode.Accent.AccentType.BAR, LatexNode.Accent.AccentType.OVERLINE -> "‾" to false
                LatexNode.Accent.AccentType.UNDERLINE -> "_" to true
                LatexNode.Accent.AccentType.DOT -> "˙" to false
                LatexNode.Accent.AccentType.DDOT -> "¨" to false
                LatexNode.Accent.AccentType.DDDOT -> "⃛" to false
                LatexNode.Accent.AccentType.VEC, LatexNode.Accent.AccentType.OVERRIGHTARROW -> "→" to false
                LatexNode.Accent.AccentType.OVERLEFTARROW -> "←" to false
                LatexNode.Accent.AccentType.OVERLEFTRIGHTARROW -> "↔" to false
                LatexNode.Accent.AccentType.UNDERLEFTARROW -> "←" to true
                LatexNode.Accent.AccentType.UNDERRIGHTARROW -> "→" to true
                LatexNode.Accent.AccentType.OVERBRACE -> "⏞" to false
                LatexNode.Accent.AccentType.UNDERBRACE -> "⏟" to true
                LatexNode.Accent.AccentType.OVERBRACKET -> "⎴" to false
                LatexNode.Accent.AccentType.UNDERBRACKET -> "⎵" to true
                LatexNode.Accent.AccentType.OVERPAREN -> "⏜" to false
                LatexNode.Accent.AccentType.UNDERPAREN -> "⏝" to true
                LatexNode.Accent.AccentType.GRAVE -> "`" to false
                LatexNode.Accent.AccentType.ACUTE -> "´" to false
                LatexNode.Accent.AccentType.CHECK, LatexNode.Accent.AccentType.WIDECHECK -> "ˇ" to false
                LatexNode.Accent.AccentType.BREVE -> "˘" to false
                LatexNode.Accent.AccentType.RING -> "˚" to false
                LatexNode.Accent.AccentType.CANCEL, LatexNode.Accent.AccentType.BCANCEL, LatexNode.Accent.AccentType.XCANCEL -> throw Unsupported()
            }
            val tag = if (under) "munder" else "mover"
            out.append('<').append(tag).append(if (under) " accentunder=\"true\"" else " accent=\"true\"").append('>')
            single(node.content)
            element("mo", mark, " stretchy=\"true\"")
            out.append("</").append(tag).append('>')
        }

        private fun bigOperator(node: LatexNode.BigOperator) {
            val glyph = BIG_OPERATORS[node.operator]
            val sub = node.subscript
            val sup = node.superscript
            val limits = when (node.limitsMode) {
                LatexNode.BigOperator.LimitsMode.LIMITS -> true
                LatexNode.BigOperator.LimitsMode.NOLIMITS -> false
                LatexNode.BigOperator.LimitsMode.AUTO -> node.limitsInDisplay
            }
            val tag = when {
                sub == null && sup == null -> null
                limits -> if (sub != null && sup != null) "munderover" else if (sub != null) "munder" else "mover"
                else -> if (sub != null && sup != null) "msubsup" else if (sub != null) "msub" else "msup"
            }
            if (tag != null) out.append('<').append(tag).append('>')
            if (glyph != null) {
                element("mo", glyph, if (limits) " movablelimits=\"true\"" else "")
            } else if (node.operator.all { it.isLetter() || it == ' ' }) {
                element("mo", node.operator, " movablelimits=\"true\" form=\"prefix\"")
            } else {
                throw Unsupported()
            }
            sub?.let(::single)
            sup?.let(::single)
            if (tag != null) out.append("</").append(tag).append('>')
        }

        private fun matrix(node: LatexNode.Matrix) {
            val (left, right) = when (node.type) {
                LatexNode.Matrix.MatrixType.PLAIN -> "" to ""
                LatexNode.Matrix.MatrixType.PAREN -> "(" to ")"
                LatexNode.Matrix.MatrixType.BRACKET -> "[" to "]"
                LatexNode.Matrix.MatrixType.BRACE -> "{" to "}"
                LatexNode.Matrix.MatrixType.VBAR -> "|" to "|"
                LatexNode.Matrix.MatrixType.DOUBLE_VBAR -> "‖" to "‖"
            }
            out.append("<mrow>")
            if (left.isNotEmpty()) element("mo", left, " fence=\"true\" stretchy=\"true\"")
            table(node.rows, alignment = null)
            if (right.isNotEmpty()) element("mo", right, " fence=\"true\" stretchy=\"true\"")
            out.append("</mrow>")
        }

        /**
         * A grid; [alignment] an `array` column spec (`lcr`, `|` ignored). [aligned]: the lines of an equation (`align`),
         * columns alternately right and left. Chrome ignores MathML's own alignment and spacing attributes, so the
         * site's style sheet sets both by class (SiteStyles); the attributes stay for readers without it (feeds), and
         * Firefox's own row gap goes, or it would add to the style sheet's.
         */
        private fun table(rows: List<List<LatexNode>>, alignment: String?, aligned: Boolean = false) {
            out.append("<mtable")
            val columns = rows.maxOfOrNull { it.size } ?: 0
            val alignments = when {
                alignment != null -> alignment.filter { it in "lcr" }.map { if (it == 'l') "left" else if (it == 'r') "right" else "center" }
                aligned -> (0 until columns).map { if (it % 2 == 0) "right" else "left" }
                else -> emptyList()
            }
            if (alignments.isNotEmpty()) out.append(" columnalign=\"").append(alignments.joinToString(" ")).append('"')
            if (aligned) out.append(" class=\"lines\" displaystyle=\"true\" columnspacing=\"0\" rowspacing=\"0\"")
            out.append('>')
            for (row in rows) {
                out.append("<mtr>")
                for ((column, cell) in row.withIndex()) {
                    val side = alignments.getOrNull(column)?.takeIf { it != "center" }
                    out.append(if (side == null) "<mtd>" else "<mtd class=\"$side\">")
                    single(cell)
                    out.append("</mtd>")
                }
                out.append("</mtr>")
            }
            out.append("</mtable>")
        }

        private fun style(node: LatexNode.Style) {
            val variant = when (node.styleType) {
                LatexNode.Style.StyleType.BOLD, LatexNode.Style.StyleType.LEGACY_BOLD, LatexNode.Style.StyleType.TEXT_BOLD -> "bold"
                LatexNode.Style.StyleType.BOLD_SYMBOL -> "bold-italic"
                LatexNode.Style.StyleType.ITALIC, LatexNode.Style.StyleType.LEGACY_ITALIC, LatexNode.Style.StyleType.TEXT_ITALIC -> "italic"
                LatexNode.Style.StyleType.ROMAN, LatexNode.Style.StyleType.LEGACY_ROMAN, LatexNode.Style.StyleType.TEXT_ROMAN,
                LatexNode.Style.StyleType.TEXT_UPRIGHT, LatexNode.Style.StyleType.TEXT_NORMAL -> "normal"
                LatexNode.Style.StyleType.SANS_SERIF, LatexNode.Style.StyleType.LEGACY_SANS_SERIF, LatexNode.Style.StyleType.TEXT_SANS_SERIF -> "sans-serif"
                LatexNode.Style.StyleType.MONOSPACE, LatexNode.Style.StyleType.LEGACY_MONOSPACE, LatexNode.Style.StyleType.TEXT_MONOSPACE -> "monospace"
                LatexNode.Style.StyleType.BLACKBOARD_BOLD -> "double-struck"
                LatexNode.Style.StyleType.FRAKTUR -> "fraktur"
                LatexNode.Style.StyleType.SCRIPT, LatexNode.Style.StyleType.CALLIGRAPHIC -> "script"
                else -> throw Unsupported()
            }
            val mapped = Writer()
            mapped.row(node.content)
            out.append("<mrow>").append(MathAlphabets.apply(mapped.result(), variant)).append("</mrow>")
        }

        private fun extensibleArrow(node: LatexNode.ExtensibleArrow) {
            val arrow = when (node.direction) {
                LatexNode.ExtensibleArrow.Direction.RIGHT -> "→"
                LatexNode.ExtensibleArrow.Direction.LEFT -> "←"
                LatexNode.ExtensibleArrow.Direction.BOTH -> "↔"
                LatexNode.ExtensibleArrow.Direction.HOOK_RIGHT -> "↪"
                LatexNode.ExtensibleArrow.Direction.HOOK_LEFT -> "↩"
                LatexNode.ExtensibleArrow.Direction.RIGHT_DOUBLE -> "⇒"
                LatexNode.ExtensibleArrow.Direction.LEFT_DOUBLE -> "⇐"
                LatexNode.ExtensibleArrow.Direction.BOTH_DOUBLE -> "⇔"
                LatexNode.ExtensibleArrow.Direction.MAPSTO -> "↦"
                LatexNode.ExtensibleArrow.Direction.EQUAL -> "="
                LatexNode.ExtensibleArrow.Direction.RIGHT_HARPOON_UP -> "⇀"
                LatexNode.ExtensibleArrow.Direction.RIGHT_HARPOON_DOWN -> "⇁"
                LatexNode.ExtensibleArrow.Direction.LEFT_HARPOON_UP -> "↼"
                LatexNode.ExtensibleArrow.Direction.LEFT_HARPOON_DOWN -> "↽"
                LatexNode.ExtensibleArrow.Direction.RIGHT_LEFT_HARPOONS -> "⇌"
                LatexNode.ExtensibleArrow.Direction.LEFT_RIGHT_HARPOONS -> "⇋"
                LatexNode.ExtensibleArrow.Direction.TWO_HEAD_RIGHT -> "↠"
                LatexNode.ExtensibleArrow.Direction.TWO_HEAD_LEFT -> "↞"
            }
            val below = node.below
            out.append(if (below != null) "<munderover>" else "<mover>")
            element("mo", arrow, " stretchy=\"true\"")
            if (below != null) single(below)
            single(node.content)
            out.append(if (below != null) "</munderover>" else "</mover>")
        }

        private fun stack(node: LatexNode.Stack) {
            val above = node.above
            val below = node.below
            val tag = when {
                above != null && below != null -> "munderover"
                below != null -> "munder"
                else -> "mover"
            }
            out.append('<').append(tag).append('>')
            single(node.base)
            below?.let(::single)
            above?.let(::single)
            out.append("</").append(tag).append('>')
        }

        private fun cssLength(dimension: String): String {
            val match = LENGTH.matchEntire(dimension.trim()) ?: throw Unsupported()
            val number = match.groupValues[1]
            return when (val unit = match.groupValues[2]) {
                "em", "ex", "pt", "px", "cm", "mm", "in" -> number + unit
                "mu" -> "${(number.toDoubleOrNull() ?: throw Unsupported()) / 18}em"
                else -> throw Unsupported()
            }
        }

        private fun safeColor(color: String): String? {
            val trimmed = color.trim()
            return when {
                NAMED_COLOR.matches(trimmed) -> trimmed.lowercase()
                HEX_COLOR.matches(trimmed) -> if (trimmed.startsWith("#")) trimmed else "#$trimmed"
                else -> null
            }
        }

        private fun countTopLevel(markup: String): Int {
            var depth = 0
            var count = 0
            var index = 0
            while (index < markup.length) {
                if (markup[index] == '<') {
                    val closing = markup.getOrNull(index + 1) == '/'
                    val end = markup.indexOf('>', index)
                    if (end < 0) break
                    if (closing) depth-- else {
                        if (depth == 0) count++
                        depth++
                    }
                    index = end + 1
                } else {
                    index++
                }
            }
            return count
        }

        companion object {
            private val LENGTH = Regex("(-?[0-9]*\\.?[0-9]+)\\s*([a-z]{2})")
            private val NAMED_COLOR = Regex("[A-Za-z]{3,20}")
            private val HEX_COLOR = Regex("#?[0-9A-Fa-f]{6}")

            private val BIG_OPERATORS = mapOf(
                "sum" to "∑", "prod" to "∏", "coprod" to "∐", "int" to "∫", "iint" to "∬", "iiint" to "∭",
                "iiiint" to "⨌", "oint" to "∮", "oiint" to "∯", "oiiint" to "∰", "smallint" to "∫", "intop" to "∫",
                "ointop" to "∮", "bigcup" to "⋃", "bigcap" to "⋂", "bigvee" to "⋁", "bigwedge" to "⋀",
                "bigoplus" to "⨁", "bigotimes" to "⨂", "bigodot" to "⨀", "bigsqcup" to "⨆", "biguplus" to "⨄",
            )
        }
    }
}

/** Text and attribute escaping for MathML (the same four characters the site's HTML escapes). */
private fun escapeXml(text: String): String = buildString(text.length) {
    for (character in text) {
        when (character) {
            '&' -> append("&amp;")
            '<' -> append("&lt;")
            '>' -> append("&gt;")
            '"' -> append("&quot;")
            else -> append(character)
        }
    }
}

/**
 * `mathvariant` for identifiers. MathML Core only honours `mathvariant="normal"`, so other alphabets are written as the
 * Unicode mathematical alphanumeric characters themselves (bold, italic, double-struck, …), which every math font has.
 */
internal object MathAlphabets {
    fun apply(markup: String, variant: String): String {
        if (variant == "normal") return markup.replace("<mi>", "<mi mathvariant=\"normal\">")
        if (variant == "italic") return markup
        val offsets = OFFSETS[variant] ?: return markup
        return TOKEN.replace(markup) { match ->
            val tag = match.groupValues[1]
            val text = match.groupValues[2]
            val mapped = buildString {
                for (character in text) append(map(character, offsets, variant))
            }
            val attributes = if (tag == "mi" && mapped.length > 2) " mathvariant=\"normal\"" else ""
            "<$tag$attributes>$mapped</$tag>"
        }
    }

    private fun map(character: Char, offsets: IntArray, variant: String): String {
        val code = when (character) {
            in 'A'..'Z' -> offsets[0] + (character - 'A')
            in 'a'..'z' -> if (offsets[1] < 0) return character.toString() else offsets[1] + (character - 'a')
            in '0'..'9' -> if (offsets[2] < 0) return character.toString() else offsets[2] + (character - '0')
            else -> return character.toString()
        }
        HOLES[variant]?.get(character)?.let { return it.toString() }
        return codePointToString(code)
    }

    private fun codePointToString(codePoint: Int): String {
        if (codePoint < 0x10000) return codePoint.toChar().toString()
        val shifted = codePoint - 0x10000
        return charArrayOf((0xD800 + (shifted shr 10)).toChar(), (0xDC00 + (shifted and 0x3FF)).toChar()).concatToString()
    }

    private val TOKEN = Regex("<(mi|mn)>([A-Za-z0-9]+)</(?:mi|mn)>")

    /** Upper, lower, digits (−1: unchanged). */
    private val OFFSETS = mapOf(
        "bold" to intArrayOf(0x1D400, 0x1D41A, 0x1D7CE),
        "bold-italic" to intArrayOf(0x1D468, 0x1D482, 0x1D7CE),
        "sans-serif" to intArrayOf(0x1D5A0, 0x1D5BA, 0x1D7E2),
        "monospace" to intArrayOf(0x1D670, 0x1D68A, 0x1D7F6),
        "double-struck" to intArrayOf(0x1D538, 0x1D552, 0x1D7D8),
        "fraktur" to intArrayOf(0x1D504, 0x1D51E, -1),
        "script" to intArrayOf(0x1D49C, 0x1D4B6, -1),
    )

    /** Letters that live in the Letterlike Symbols block instead of their alphabet's run. */
    private val HOLES = mapOf(
        "double-struck" to mapOf('C' to 'ℂ', 'H' to 'ℍ', 'N' to 'ℕ', 'P' to 'ℙ', 'Q' to 'ℚ', 'R' to 'ℝ', 'Z' to 'ℤ'),
        "fraktur" to mapOf('C' to 'ℭ', 'H' to 'ℌ', 'I' to 'ℑ', 'R' to 'ℜ', 'Z' to 'ℨ'),
        "script" to mapOf('B' to 'ℬ', 'E' to 'ℰ', 'F' to 'ℱ', 'H' to 'ℋ', 'I' to 'ℐ', 'L' to 'ℒ', 'M' to 'ℳ', 'R' to 'ℛ', 'e' to 'ℯ', 'g' to 'ℊ', 'o' to 'ℴ'),
    )
}
