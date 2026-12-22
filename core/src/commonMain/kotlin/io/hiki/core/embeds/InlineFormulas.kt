package io.hiki.core.embeds

import io.hiki.core.editing.TextWithSelection
import io.hiki.core.lang.BinaryNode
import io.hiki.core.lang.BinaryOperator
import io.hiki.core.lang.BuiltinFunction
import io.hiki.core.lang.BuiltinMethod
import io.hiki.core.lang.CallNode
import io.hiki.core.lang.HIKI_SYNTAX
import io.hiki.core.lang.LangError
import io.hiki.core.lang.MethodNode
import io.hiki.core.lang.Node
import io.hiki.core.lang.Syntax
import io.hiki.core.lang.TextLiteral
import io.hiki.core.lang.parse
import io.hiki.core.markdown.BlockKind
import io.hiki.core.markdown.BlockSyntax
import io.hiki.core.markdown.InlineParser
import io.hiki.core.markdown.InlineStyle
import io.hiki.core.markdown.TextRange
import io.hiki.core.markdown.isAtomic
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyId
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValueType
import io.hiki.core.model.isValidUuid
import io.hiki.core.properties.TypeRegistry

/**
 * One inline formula in a block's text (docs/databases.md D9): [raw] is `{= … }` with its markers, [code] the code
 * between them as written (spaces included), [source] that code.
 */
data class InlineFormula(val raw: TextRange, val code: TextRange, val source: String)

/** A block's text for the editor: plain text, and inline formulas the editor shows as chips. */
sealed interface BlockRun {
    val range: TextRange

    data class Text(override val range: TextRange) : BlockRun
    data class Formula(val formula: InlineFormula) : BlockRun {
        override val range: TextRange get() = formula.raw
    }
}

/**
 * A `/link-property` embed (D9.1): `{= "label" + page("<pageId>").getProperty("<id>", …) }`, the label optional. [path]
 * is one property id per nesting level (a subproperty of a group: the group's id, then its own).
 */
data class LinkedProperty(val label: String?, val pageId: PageId, val path: List<PropertyId>)

/** A property `/link-property` offers for a page (its second step): [path] as stored, [names] for the menu. */
data class LinkableProperty(val typeId: TypeId, val path: List<PropertyId>, val names: List<String>, val valueType: ValueType)

/**
 * The editor side of D9: parsing a block's text into runs and chips, the `{=` and `/link-property` flows, atomic chips
 * (proposed 34: Backspace deletes a whole chip, the caret never stops inside one), and what search and export see.
 * Pure functions over the block's raw text; offsets are raw offsets.
 */
object InlineFormulas {
    /** The inline formulas of [text], in order (none in code blocks and dividers; none inside code spans or links). */
    fun of(text: String): List<InlineFormula> =
        InlineParser.parse(text).spans.filter { it.style == InlineStyle.Formula }.map { span ->
            InlineFormula(span.raw, span.content, text.substring(span.content.start, span.content.end))
        }

    /** [text] cut into plain runs and formula runs, covering all of it (the block prefix is in the first plain run). */
    fun runs(text: String): List<BlockRun> {
        val runs = ArrayList<BlockRun>()
        var cursor = 0
        for (formula in of(text)) {
            if (formula.raw.start > cursor) runs += BlockRun.Text(TextRange(cursor, formula.raw.start))
            runs += BlockRun.Formula(formula)
            cursor = formula.raw.end
        }
        if (cursor < text.length || runs.isEmpty()) runs += BlockRun.Text(TextRange(cursor, text.length))
        return runs
    }

    /** The formula whose chip is at [offset]: strictly inside its raw text (its edges are outside). */
    fun at(text: String, offset: Int): InlineFormula? = of(text).firstOrNull { offset > it.raw.start && offset < it.raw.end }

    /** True if [offset] lies strictly inside an inline formula: `/`, `[[` and `#tag` don't open menus there. */
    fun isInside(text: String, offset: Int): Boolean = at(text, offset) != null

    /** The stored text of an inline formula with [code]: `{= code }` (surrounding blanks of [code] trimmed). */
    fun formulaText(code: String): String = "${InlineParser.FORMULA_OPEN} ${code.trim()} ${InlineParser.FORMULA_CLOSE}"

    // ---- /link-property (D9.1) ----

    /**
     * The code of a `/link-property` embed: `"label" + page("<pageId>").getProperty("<id>", …)`, or without the label
     * part when [label] is null or blank. A label can't hold the language's quote or a line break (text literals have
     * no escapes): a `"` becomes `”` and line breaks become spaces (proposed 81).
     */
    fun linkPropertyCode(label: String?, pageId: PageId, path: List<PropertyId>, syntax: Syntax = HIKI_SYNTAX): String {
        require(path.isNotEmpty()) { "A linked property needs a property id" }
        val page = syntax.function(BuiltinFunction.Page)
        val getProperty = syntax.method(BuiltinMethod.GetProperty)
        val dot = syntax.operator(io.hiki.core.lang.Operator.Dot)
        val ids = path.joinToString(", ") { syntax.textLiteral(it.value)!! }
        val reference = "$page(${syntax.textLiteral(pageId.value)})$dot$getProperty($ids)"
        val cleaned = label?.replace(syntax.quote.toString(), "”")?.replace("\r\n", " ")?.replace('\n', ' ')?.replace('\r', ' ')
        if (cleaned.isNullOrBlank()) return reference
        return "${syntax.textLiteral(cleaned)} ${syntax.operator(io.hiki.core.lang.Operator.Plus)} $reference"
    }

    /** The whole `{= … }` that `/link-property` inserts. */
    fun linkPropertyText(label: String?, pageId: PageId, path: List<PropertyId>, syntax: Syntax = HIKI_SYNTAX): String =
        formulaText(linkPropertyCode(label, pageId, path, syntax))

    /**
     * [code] as a `/link-property` embed, or null if it is any other formula (the chip then shows only `fx` and the
     * value). Recognised by shape: an optional text literal `+`, then `page("<uuid>").getProperty("<uuid>", …)`.
     */
    fun linkedPropertyOf(code: String, syntax: Syntax = HIKI_SYNTAX): LinkedProperty? {
        val program = try {
            parse(code, syntax)
        } catch (error: LangError) {
            return null
        }
        if (program.bindings.isNotEmpty() || program.hasComments) return null
        val body = program.body
        return when {
            body is BinaryNode && body.operator == BinaryOperator.Plus && body.left is TextLiteral ->
                reference(body.right, syntax)?.copy(label = (body.left as TextLiteral).value)
            else -> reference(body, syntax)
        }
    }

    private fun reference(node: Node, syntax: Syntax): LinkedProperty? {
        val method = node as? MethodNode ?: return null
        if (syntax.methodsByName[method.name] != BuiltinMethod.GetProperty || method.arguments.isEmpty()) return null
        val call = method.target as? CallNode ?: return null
        if (syntax.functionsByName[call.name] != BuiltinFunction.Page) return null
        val pageId = (call.arguments.singleOrNull() as? TextLiteral)?.value?.takeIf(::isValidUuid) ?: return null
        val path = method.arguments.map { argument -> (argument as? TextLiteral)?.value?.takeIf(::isValidUuid) ?: return null }
        return LinkedProperty(null, PageId(pageId), path.map(::PropertyId))
    }

    /**
     * What `/link-property` lists for a page implementing [pageTypes] (its second step): each live property of each
     * active type, then the subproperties of groups (one id per level), in the type editor's order.
     */
    fun linkableProperties(registry: TypeRegistry, pageTypes: List<TypeId>): List<LinkableProperty> {
        val result = ArrayList<LinkableProperty>()
        fun add(typeId: TypeId, property: PropertyDefinition, path: List<PropertyId>, names: List<String>) {
            val ownPath = path + property.id
            val ownNames = names + property.name
            result += LinkableProperty(typeId, ownPath, ownNames, property.valueType)
            if (property.valueType == ValueType.Group) {
                for (child in registry.liveChildren(property.id)) add(typeId, child, ownPath, ownNames)
            }
        }
        for (typeId in pageTypes.distinct()) {
            if (!registry.isActive(typeId)) continue
            for (property in registry.liveProperties(typeId)) add(typeId, property, emptyList(), emptyList())
        }
        return result
    }

    // ---- Typing `{=` (D9.2, G9) ----

    /**
     * The offset of the `{` of a `{=` that the edit from [before] to [after] just typed (caret at [caret], right after
     * the `=`), or null. The editor then opens the code field there (`this` = the host page). Only a pure insertion
     * counts; not in a code or math block or divider, inside inline code, inline math, a link or another formula, or
     * after `\`.
     */
    fun openedBy(before: String, after: String, caret: Int): Int? {
        val inserted = after.length - before.length
        if (inserted <= 0 || caret !in inserted..after.length || caret < 2) return null
        val insertStart = caret - inserted
        val pure = after.regionMatches(0, before, 0, insertStart) && after.regionMatches(caret, before, insertStart, before.length - insertStart)
        if (!pure || !after.startsWith(InlineParser.FORMULA_OPEN, caret - 2)) return null
        val open = caret - 2
        val syntax = BlockSyntax.of(after)
        if (syntax.kind.isFenced || syntax.kind == BlockKind.Divider || open < syntax.prefixEnd) return null
        val parsed = InlineParser.parse(after)
        if (open in parsed.escapes.map { it + 1 }) return null
        // The new `{=` may itself parse as a formula (a `}` further on): only spans that start before it count.
        val covered = parsed.spans.any { span ->
            (span.style == InlineStyle.Code || span.style == InlineStyle.PageLink || span.style.isAtomic) &&
                open > span.raw.start && open < span.raw.end
        }
        return if (covered) null else open
    }

    /**
     * The code field's Done after `{=` at [open] (D9.2): the `{=` (and anything typed between it and [caret]) becomes
     * the formula `{= code }`; the caret goes right after the chip. Blank [code] just removes the `{=`.
     */
    fun insert(text: String, open: Int, caret: Int, code: String): TextWithSelection {
        val end = caret.coerceIn(open, text.length)
        val inserted = if (code.isBlank()) "" else formulaText(code)
        val newText = text.substring(0, open) + inserted + text.substring(end)
        val after = open + inserted.length
        return TextWithSelection(newText, after, after)
    }

    /** The chip's "Edit formula" Done: [formula]'s code becomes [code] (blank removes the chip). */
    fun replace(text: String, formula: InlineFormula, code: String): TextWithSelection = insert(text, formula.raw.start, formula.raw.end, code)

    /** Backspace with the caret right after a chip (no selection): the whole chip goes. Null: an ordinary Backspace. */
    fun deleteBackward(text: String, caret: Int): TextWithSelection? {
        val formula = of(text).firstOrNull { it.raw.end == caret } ?: return null
        return TextWithSelection(text.removeRange(formula.raw.start, formula.raw.end), formula.raw.start, formula.raw.start)
    }

    /** Delete with the caret right before a chip. Null: an ordinary Delete. */
    fun deleteForward(text: String, caret: Int): TextWithSelection? {
        val formula = of(text).firstOrNull { it.raw.start == caret } ?: return null
        return TextWithSelection(text.removeRange(formula.raw.start, formula.raw.end), caret, caret)
    }

    /** A caret inside a chip moves to its end when moving [forward], else to its start (chips are atomic). */
    fun snapCaret(text: String, offset: Int, forward: Boolean): Int {
        val formula = at(text, offset) ?: return offset
        return if (forward) formula.raw.end else formula.raw.start
    }

    /** A selection that cuts into a chip grows to take the whole chip. */
    fun snapSelection(text: String, start: Int, end: Int): TextWithSelection {
        var from = start
        var to = end
        for (formula in of(text)) {
            if (from > formula.raw.start && from < formula.raw.end) from = formula.raw.start
            if (to > formula.raw.start && to < formula.raw.end) to = formula.raw.end
        }
        return TextWithSelection(text, from, to)
    }

    // ---- Search and export (D9.1) ----

    /**
     * What page search sees of an inline formula (proposed 81): a `/link-property` embed by its label (never its ids;
     * no label: nothing), any other formula by its code as written (names, not values: values are live and not
     * indexed).
     */
    fun searchText(code: String): String {
        val linked = linkedPropertyOf(code) ?: return code.trim()
        return linked.label?.trim().orEmpty()
    }

    /**
     * Markdown export of a block's [text] (D9.1, G18): every `{= … }` as is (plain, readable text), or, with
     * [valueOf], replaced by the value it returns for that formula (an export option; null keeps the formula).
     */
    fun export(text: String, valueOf: ((InlineFormula) -> String?)? = null): String {
        if (valueOf == null) return text
        val builder = StringBuilder()
        var cursor = 0
        for (formula in of(text)) {
            val value = valueOf(formula) ?: continue
            builder.append(text, cursor, formula.raw.start).append(value)
            cursor = formula.raw.end
        }
        return builder.append(text, cursor, text.length).toString()
    }
}
