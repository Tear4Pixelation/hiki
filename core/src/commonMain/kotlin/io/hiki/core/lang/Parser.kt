package io.hiki.core.lang

/** Parser limits (D3.6): untrusted formulas arrive by sync, so neither size nor nesting may exhaust a stack. */
object LanguageLimits {
    const val MAX_SOURCE_LENGTH: Int = 10_000

    /** Expressions inside each other: brackets, blocks, calls, `if` branches, `!` and unary `-`. */
    const val MAX_NESTING: Int = 64

    /** Height of the syntax tree (`a.b.c…` and `1 + 2 + …` nest without brackets). */
    const val MAX_TREE_HEIGHT: Int = 256
}

internal class LangError(message: String, val range: SourceRange, val suggestion: String? = null) : Exception(message)

internal fun langError(message: String, range: SourceRange, suggestion: String? = null): Nothing = throw LangError(message, range, suggestion)

/**
 * Recursive descent over the lexemes (ui-code-field.md "Grammar"). Stops at the first syntax error (D3.4). Checks the
 * nesting depth before recursing, so a hostile formula can't overflow the stack (also on wasm).
 */
internal class Parser(private val source: String, private val syntax: Syntax) {
    private val all = lex(source, syntax)
    private val lexemes: List<Lexeme> = all.filter { it.kind != LexKind.Space && it.kind != LexKind.Comment } +
        Lexeme(LexKind.Bad, source.length, source.length, "") // end marker, recognised by position
    private val endIndex = lexemes.lastIndex
    private var position = 0
    private var nesting = 0

    /**
     * The extent of a bracketed expression, brackets included (`(a == b)`). A node keeps its own range (diagnostics
     * point inside the brackets); a parent's range covers the brackets (G26: `!(it.kind == "oral")` lost its `)`).
     */
    private val bracketed = HashMap<Node, SourceRange>()
    private val Node.outerStart: Int get() = (bracketed[this] ?: range).start
    private val Node.outerEnd: Int get() = (bracketed[this] ?: range).end

    fun parseProgram(): Program {
        if (source.length > LanguageLimits.MAX_SOURCE_LENGTH) {
            langError("This formula is too long (${source.length} characters; at most ${LanguageLimits.MAX_SOURCE_LENGTH})", SourceRange(0, source.length))
        }
        val bad = lexemes.subList(0, endIndex).firstOrNull { it.kind == LexKind.Bad || it.unclosed }
        if (bad != null) {
            when {
                bad.kind == LexKind.Text -> langError("Missing closing quote", bad.range)
                bad.kind == LexKind.QuotedName -> langError("Missing closing ${syntax.nameQuote}", bad.range)
                else -> langError("Unexpected “${bad.text}”", bad.range)
            }
        }
        val (bindings, body) = statements(atBlockEnd = false)
        return Program(bindings, body, all.any { it.kind == LexKind.Comment }, source)
    }

    private fun peek(ahead: Int = 0): Lexeme = lexemes[minOf(position + ahead, endIndex)]
    private fun atEnd(ahead: Int = 0): Boolean = position + ahead >= endIndex
    private fun next(): Lexeme = lexemes[minOf(position++, endIndex)]
    private fun isOperator(operator: Operator, ahead: Int = 0): Boolean = !atEnd(ahead) && peek(ahead).isOperator(operator)
    private fun isKeyword(keyword: Keyword): Boolean = !atEnd() && peek().isKeyword(keyword)
    private fun describe(lexeme: Lexeme): String = if (lexeme === lexemes[endIndex]) "the end" else "“${lexeme.text}”"
    private fun op(operator: Operator) = syntax.operator(operator)
    private fun kw(keyword: Keyword) = syntax.keyword(keyword)

    private fun expectOperator(operator: Operator, message: String = "Expected “${op(operator)}”"): Lexeme {
        if (isOperator(operator)) return next()
        langError(message, peek().range)
    }

    private fun <T> nested(start: Int, parse: () -> T): T {
        if (++nesting > LanguageLimits.MAX_NESTING) langError("This formula is nested too deeply (at most ${LanguageLimits.MAX_NESTING} levels)", SourceRange(start, start + 1))
        try {
            return parse()
        } finally {
            nesting--
        }
    }

    private fun <T : Node> sized(node: T, vararg children: Node): T {
        node.height = 1 + (children.maxOfOrNull { it.height } ?: 0)
        if (node.height > LanguageLimits.MAX_TREE_HEIGHT) langError("This formula is nested too deeply", node.range)
        return node
    }

    /** `val`/`let`/bare `x = …` lines, then the value; [atBlockEnd]: inside `{ … }`. */
    private fun statements(atBlockEnd: Boolean): Pair<List<Binding>, Node> {
        val bindings = ArrayList<Binding>()
        while (isKeyword(Keyword.Val) || (peek().isName && isOperator(Operator.Assign, 1))) {
            val first = peek()
            if (isKeyword(Keyword.Val)) next()
            val name = peek()
            if (atEnd() || !name.isName) langError("Expected a name after “${first.text}”", name.range)
            next()
            val written = if (first === name) name.text else "${first.text} ${name.text}"
            expectOperator(Operator.Assign, "Expected “${op(Operator.Assign)}” after “$written”")
            val value = expression()
            bindings += Binding(SourceRange(first.start, value.outerEnd), name.value, name.range, value)
        }
        val ended = if (atBlockEnd) isOperator(Operator.BlockClose) else atEnd()
        if (ended) {
            val message = when {
                bindings.isNotEmpty() -> "The last line must be the value to compute, not a “${kw(Keyword.Val)}”"
                atBlockEnd -> "An empty block"
                else -> "Empty formula"
            }
            langError(message, peek().range)
        }
        val body = expression()
        if (!atBlockEnd && !atEnd()) {
            val lexeme = peek()
            if (lexeme.isKeyword(Keyword.Val)) langError("“${lexeme.text}” must come before the value it’s used in", lexeme.range)
            if (lexeme.isName && isOperator(Operator.Assign, 1)) langError("“${lexeme.text} ${op(Operator.Assign)} …” must come before the value it’s used in", lexeme.range)
            langError("Unexpected ${describe(lexeme)}: missing an operator?", lexeme.range)
        }
        return bindings to body
    }

    private fun expression(): Node = nested(peek().start) {
        if (isKeyword(Keyword.If)) ifExpression() else binaryLevel(Keyword.Or) { binaryLevel(Keyword.And, ::notLevel) }
    }

    private fun ifExpression(): Node {
        val start = next().start
        expectOperator(Operator.Open, "Write the condition in brackets: ${kw(Keyword.If)} (…)")
        val condition = expression()
        expectOperator(Operator.Close, "Missing “${op(Operator.Close)}” after the condition")
        val whenTrue = expression()
        if (!isKeyword(Keyword.Else)) langError("An “${kw(Keyword.If)}” needs an “${kw(Keyword.Else)}”", peek().range)
        next()
        val whenFalse = expression()
        return sized(IfNode(SourceRange(start, whenFalse.outerEnd), condition, whenTrue, whenFalse), condition, whenTrue, whenFalse)
    }

    private fun binaryLevel(keyword: Keyword, inner: () -> Node): Node {
        var left = inner()
        while (isKeyword(keyword)) {
            val operatorRange = next().range
            val right = inner()
            val operator = if (keyword == Keyword.Or) BinaryOperator.Or else BinaryOperator.And
            left = sized(BinaryNode(SourceRange(left.outerStart, right.outerEnd), operator, left, right, operatorRange), left, right)
        }
        return left
    }

    private fun notLevel(): Node {
        if (isKeyword(Keyword.Not)) {
            val start = next().start
            val operand = nested(start) { notLevel() }
            return sized(UnaryNode(SourceRange(start, operand.outerEnd), UnaryOperator.Not, operand), operand)
        }
        return comparison()
    }

    private val comparisons = mapOf(
        Operator.Eq to BinaryOperator.Eq, Operator.Ne to BinaryOperator.Ne, Operator.Lt to BinaryOperator.Lt,
        Operator.Le to BinaryOperator.Le, Operator.Gt to BinaryOperator.Gt, Operator.Ge to BinaryOperator.Ge,
    )

    private fun comparison(): Node {
        val left = elvis()
        if (isOperator(Operator.Assign) && op(Operator.Assign) != op(Operator.Eq)) {
            langError("Did you mean “${op(Operator.Eq)}”? A single “${op(Operator.Assign)}” only names a value", peek().range, op(Operator.Eq))
        }
        val compare = comparisons.entries.firstOrNull { isOperator(it.key) }
        val operator = when {
            compare != null -> compare.value
            isKeyword(Keyword.In) -> BinaryOperator.In
            isKeyword(Keyword.NotIn) -> BinaryOperator.NotIn
            else -> return left
        }
        val operatorRange = next().range
        val right = elvis()
        return sized(BinaryNode(SourceRange(left.outerStart, right.outerEnd), operator, left, right, operatorRange), left, right)
    }

    private fun elvis(): Node = leftAssociative(mapOf(Operator.Elvis to BinaryOperator.Elvis), ::additive)

    private fun additive(): Node = leftAssociative(mapOf(Operator.Plus to BinaryOperator.Plus, Operator.Minus to BinaryOperator.Minus), ::multiplicative)

    private fun multiplicative(): Node = leftAssociative(mapOf(Operator.Times to BinaryOperator.Times, Operator.Divide to BinaryOperator.Divide), ::unary)

    private fun leftAssociative(operators: Map<Operator, BinaryOperator>, inner: () -> Node): Node {
        var left = inner()
        while (true) {
            val match = operators.entries.firstOrNull { isOperator(it.key) } ?: return left
            val operatorRange = next().range
            val right = inner()
            left = sized(BinaryNode(SourceRange(left.outerStart, right.outerEnd), match.value, left, right, operatorRange), left, right)
        }
    }

    private fun unary(): Node {
        if (isOperator(Operator.Minus)) {
            val start = next().start
            val operand = nested(start) { unary() }
            return sized(UnaryNode(SourceRange(start, operand.outerEnd), UnaryOperator.Negate, operand), operand)
        }
        return postfix()
    }

    private fun postfix(): Node {
        var target = primary()
        while (isOperator(Operator.Dot)) {
            val dot = next()
            val name = peek()
            if (atEnd() || !name.isName) langError("Expected a property or function after “${op(Operator.Dot)}”", SourceRange(dot.start, maxOf(dot.end, name.end)))
            next()
            target = if (isOperator(Operator.Open)) {
                next()
                val arguments = argumentList()
                val close = expectOperator(Operator.Close, "Missing “${op(Operator.Close)}”")
                sized(MethodNode(SourceRange(target.outerStart, close.end), target, name.value, name.range, arguments), target, *arguments.toTypedArray())
            } else {
                sized(MemberNode(SourceRange(target.outerStart, name.end), target, name.value, name.range), target)
            }
        }
        return target
    }

    private fun argumentList(): List<Node> = argumentsInner()

    private fun argumentsInner(): List<Node> {
        if (isOperator(Operator.Close)) return emptyList()
        val arguments = arrayListOf(argument())
        while (isOperator(Operator.Comma)) {
            next()
            arguments += argument()
        }
        return arguments
    }

    /** An argument: an expression, or a lambda with a named element (`s -> …`). */
    private fun argument(): Node {
        if (peek().isName && isOperator(Operator.Arrow, 1)) {
            val parameter = next()
            next()
            val body = expression()
            return sized(LambdaNode(SourceRange(parameter.start, body.outerEnd), parameter.value, parameter.range, body), body)
        }
        return expression()
    }

    private fun primary(): Node {
        val lexeme = peek()
        if (atEnd()) langError("The formula ends too early", lexeme.range)
        when {
            lexeme.kind == LexKind.Number -> {
                next()
                return NumberLiteral(lexeme.range, lexeme.text.toDouble(), lexeme.text)
            }
            lexeme.kind == LexKind.Text -> {
                next()
                return TextLiteral(lexeme.range, lexeme.value)
            }
            lexeme.isKeyword(Keyword.True) || lexeme.isKeyword(Keyword.False) -> {
                next()
                return BooleanLiteral(lexeme.range, lexeme.keyword == Keyword.True)
            }
            lexeme.isKeyword(Keyword.Null) -> {
                next()
                return NullLiteral(lexeme.range)
            }
            lexeme.isKeyword(Keyword.This) -> {
                next()
                return ThisNode(lexeme.range)
            }
            lexeme.isKeyword(Keyword.It) -> {
                next()
                return ItNode(lexeme.range)
            }
            lexeme.isName -> {
                next()
                if (isOperator(Operator.Open)) {
                    next()
                    val arguments = argumentList()
                    val close = expectOperator(Operator.Close, "Missing “${op(Operator.Close)}”")
                    return sized(CallNode(SourceRange(lexeme.start, close.end), lexeme.value, lexeme.range, arguments), *arguments.toTypedArray())
                }
                if (isOperator(Operator.Arrow)) langError("A named element (“${lexeme.text} ${op(Operator.Arrow)} …”) only works as the argument of a method like ${op(Operator.Dot)}${syntax.method(BuiltinMethod.Filter)}(…)", lexeme.range)
                return NameNode(lexeme.range, lexeme.value)
            }
            lexeme.isOperator(Operator.Open) -> {
                val open = next()
                val inner = expression()
                val close = expectOperator(Operator.Close, "Missing “${op(Operator.Close)}”")
                bracketed[inner] = SourceRange(open.start, close.end)
                return inner
            }
            lexeme.isOperator(Operator.BlockOpen) -> {
                val open = next()
                val (bindings, body) = statements(atBlockEnd = true)
                val close = expectOperator(Operator.BlockClose, "Missing “${op(Operator.BlockClose)}”")
                return sized(BlockNode(SourceRange(open.start, close.end), bindings, body), body, *bindings.map { it.value }.toTypedArray())
            }
        }
        langError("Unexpected ${describe(lexeme)}", lexeme.range)
    }
}

/** Parses [source]; throws [LangError] at the first syntax error. */
internal fun parse(source: String, syntax: Syntax): Program = Parser(source, syntax).parseProgram()
