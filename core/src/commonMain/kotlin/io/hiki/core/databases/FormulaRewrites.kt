package io.hiki.core.databases

import io.hiki.core.embeds.InlineFormulas
import io.hiki.core.lang.FormulaPlace
import io.hiki.core.lang.HIKI_SYNTAX
import io.hiki.core.lang.LangContext
import io.hiki.core.lang.LangSchema
import io.hiki.core.lang.LangType
import io.hiki.core.lang.SchemaRename
import io.hiki.core.lang.Syntax
import io.hiki.core.lang.hikiLanguage
import io.hiki.core.lang.rewriteForRenames
import io.hiki.core.lang.textAndNamesOf
import io.hiki.core.markdown.InlineParser
import io.hiki.core.model.BlockId
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValueType
import io.hiki.core.operations.Change
import io.hiki.core.properties.TypeRegistry
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Where a formula lives, for `formula.rewrite` (G23): the change that renames apply to formula text. A rewrite is a
 * compare-and-set on the formula's text, so it never overwrites a concurrent edit; the rename is then re-applied to
 * the edited text by the follow-up ([planSiteFollowUps]).
 *
 * **D5 hook.** Computed property formulas get a target of their own here (`@SerialName("computed") data class
 * Computed(val propertyId: PropertyId) : FormulaTarget`), an apply branch (`ChangeApplier.rewriteFormula`: read the
 * property's formula, compare with `from`, write `to`), a [io.hiki.core.operations.UndoPrecondition.FormulaTextIs]
 * branch, and [FormulaSite]s for their formulas; the planners, the follow-up and the reference index then serve them
 * unchanged.
 */
@Serializable
sealed interface FormulaTarget {
    /**
     * A computed property's formula (D5, `PropertyDefinition.formula`). A property without a formula, or with another
     * text: the rewrite is a no-op.
     */
    @Serializable @SerialName("computed")
    data class Computed(val propertyId: io.hiki.core.model.PropertyId) : FormulaTarget
}

/**
 * The sites of computed formulas (D5): every property of [registry] with a formula (deleted ones too, so a restore
 * brings working code back), each checked in its place: `this` = an item of its type, itself the property being
 * written (it can't use itself).
 */
fun computedFormulaSites(registry: TypeRegistry): List<FormulaSite> =
    registry.allProperties.filter { it.formula?.text?.isNotBlank() == true }.sortedBy { it.id.value }.map { property ->
        FormulaSite(FormulaTarget.Computed(property.id), property.formula!!.text) { schema, _ ->
            LangContext(schema, setOf(property.typeId), editing = property.id, place = FormulaPlace.Computed)
        }
    }

/** A formula stored in a block's text: a database block's query or footer, or the inline formulas of a text block. */
@Serializable
sealed interface BlockFormulaTarget : FormulaTarget {
    val blockId: BlockId

    /** A local view's query. A saved slot, a missing slot or an unreadable config: the rewrite is a no-op. */
    @Serializable @SerialName("query")
    data class ViewQuery(override val blockId: BlockId, val slotId: ViewSlotId) : BlockFormulaTarget

    /** A local view's Custom… footer formula of column [key]. */
    @Serializable @SerialName("footer")
    data class FooterFormula(override val blockId: BlockId, val slotId: ViewSlotId, val key: FieldKey) : BlockFormulaTarget

    /** Every inline formula `{= from }` of the block's text (D9): all with exactly that code are rewritten. */
    @Serializable @SerialName("inline")
    data class Inline(override val blockId: BlockId) : BlockFormulaTarget
}

/** A formula stored in a saved view's config (D11): its query or a Custom… footer formula. */
@Serializable
sealed interface SavedViewFormulaTarget : FormulaTarget {
    val savedViewId: SavedViewId

    /** The saved view's query. A missing saved view or an unreadable config: the rewrite is a no-op. */
    @Serializable @SerialName("savedQuery")
    data class Query(override val savedViewId: SavedViewId) : SavedViewFormulaTarget

    /** The saved view's Custom… footer formula of column [key]. */
    @Serializable @SerialName("savedFooter")
    data class FooterFormula(override val savedViewId: SavedViewId, val key: FieldKey) : SavedViewFormulaTarget
}

/** The text of the formula at [target] in a saved view's [config] text, or null if there is none (or it's unreadable). */
fun savedViewFormulaTextAt(target: SavedViewFormulaTarget, config: String): String? {
    val view = parseSavedViewConfig(config) ?: return null
    return when (target) {
        is SavedViewFormulaTarget.Query -> view.query.text
        is SavedViewFormulaTarget.FooterFormula -> (view.footerCells[target.key] as? FooterCell.Custom)?.formula?.text
    }
}

/**
 * G23's compare-and-set on a saved view: its [config] text with [target]'s formula changed from [from] to [to]
 * (canonical), or null when it doesn't hold [from] now (a concurrent edit came first, the cell is gone, or the config
 * is unreadable): nothing is written then.
 */
fun rewriteFormulaInSavedView(target: SavedViewFormulaTarget, config: String, from: String, to: String): String? {
    val view = parseSavedViewConfig(config) ?: return null
    val rewritten = when (target) {
        is SavedViewFormulaTarget.Query -> {
            if (view.query.text != from) return null
            view.copy(query = view.query.copy(text = to))
        }
        is SavedViewFormulaTarget.FooterFormula -> {
            val cell = view.footerCells[target.key] as? FooterCell.Custom ?: return null
            if (cell.formula.text != from) return null
            view.copy(footerCells = view.footerCells + (target.key to cell.copy(formula = cell.formula.copy(text = to))))
        }
    }
    return renderSavedViewConfig(rewritten)
}

/** The text of the formula at [target] in a block's [text], or null if there is none ([BlockFormulaTarget.Inline]: never). */
fun formulaTextAt(target: BlockFormulaTarget, text: String): String? {
    val view = when (target) {
        is BlockFormulaTarget.ViewQuery -> localView(text, target.slotId)
        is BlockFormulaTarget.FooterFormula -> localView(text, target.slotId)
        is BlockFormulaTarget.Inline -> return null
    } ?: return null
    return when (target) {
        is BlockFormulaTarget.ViewQuery -> view.query.text
        is BlockFormulaTarget.FooterFormula -> (view.footerCells[target.key] as? FooterCell.Custom)?.formula?.text
        is BlockFormulaTarget.Inline -> null
    }
}

/** True if the block [text] holds [formula] at [target] (an inline target: at least one inline formula with that code). */
fun blockHoldsFormula(target: BlockFormulaTarget, text: String, formula: String): Boolean = when (target) {
    is BlockFormulaTarget.Inline -> InlineFormulas.of(text).any { it.source == formula }
    else -> formulaTextAt(target, text) == formula
}

/**
 * G23's compare-and-set: the block text with [target]'s formula changed from [from] to [to], or null when it doesn't
 * hold [from] now (a concurrent edit came first, or the view, cell or block text is gone): nothing is written then. A
 * database block is re-rendered canonically; inline formulas are replaced in place (the rest of the text untouched).
 */
fun rewriteFormulaInBlock(target: BlockFormulaTarget, text: String, from: String, to: String): String? {
    when (target) {
        is BlockFormulaTarget.Inline -> {
            val formulas = InlineFormulas.of(text).filter { it.source == from }
            if (formulas.isEmpty()) return null
            val builder = StringBuilder()
            var cursor = 0
            for (formula in formulas) {
                builder.append(text, cursor, formula.code.start).append(to)
                cursor = formula.code.end
            }
            return builder.append(text, cursor, text.length).toString()
        }
        is BlockFormulaTarget.ViewQuery, is BlockFormulaTarget.FooterFormula -> {
            val config = parseDatabaseBlock(text) ?: return null
            val slotId = if (target is BlockFormulaTarget.ViewQuery) target.slotId else (target as BlockFormulaTarget.FooterFormula).slotId
            val slot = config.views[slotId] as? ViewSlot.Local ?: return null
            val view = slot.view
            val rewritten = when (target) {
                is BlockFormulaTarget.ViewQuery -> {
                    if (view.query.text != from) return null
                    view.copy(query = view.query.copy(text = to))
                }
                is BlockFormulaTarget.FooterFormula -> {
                    val cell = view.footerCells[target.key] as? FooterCell.Custom ?: return null
                    if (cell.formula.text != from) return null
                    view.copy(footerCells = view.footerCells + (target.key to cell.copy(formula = cell.formula.copy(text = to))))
                }
                is BlockFormulaTarget.Inline -> return null
            }
            return renderDatabaseBlock(config.copy(views = config.views + (slotId to slot.copy(view = rewritten))))
        }
    }
}

/** True if [code] written as an inline formula is exactly one formula with that code (`formula.rewrite` validation). */
fun isWritableInlineCode(code: String): Boolean {
    if (code.isBlank()) return false
    val text = InlineParser.FORMULA_OPEN + code + InlineParser.FORMULA_CLOSE
    return InlineFormulas.of(text).singleOrNull()?.source == code
}

private fun localView(text: String, slotId: ViewSlotId): ViewConfig? =
    ((parseDatabaseBlock(text) ?: return null).views[slotId] as? ViewSlot.Local)?.view

// ---- Formula sites: one mechanism for every place a formula lives (G20, G23) ----

/**
 * One formula a rename may rewrite: its [target], its [text] now, and how to check it against a schema. [context]
 * gets the schema and the current text of any other site (a footer's `rows` depend on its view's query, which a
 * follow-up may have just rewritten).
 */
class FormulaSite(
    val target: FormulaTarget,
    val text: String,
    val context: (schema: LangSchema, textOf: (FormulaTarget) -> String?) -> LangContext,
)

/** A formula a rename could not rewrite fully: it has an error (rewritten up to it), or a new label can't be written. */
data class SkippedSite(val target: FormulaTarget, val reason: String)

data class SiteRewritePlan(val changes: List<Change.RewriteFormula>, val skipped: List<SkippedSite>)

/**
 * D12/G20 with G23: the `formula.rewrite`s that rewrite every site for [renames], to go into the same operation as the
 * renames (one undo step). [before] is the registry **before** the renames. Each is a compare-and-set from the text
 * the site holds now, so a concurrent edit that lands first is never overwritten.
 */
fun planSiteRewrites(sites: List<FormulaSite>, before: TypeRegistry, renames: List<SchemaRename>, syntax: Syntax = HIKI_SYNTAX): SiteRewritePlan {
    if (renames.isEmpty()) return SiteRewritePlan(emptyList(), emptyList())
    val schema = LangSchema(before)
    val texts = sites.associate { it.target to it.text }
    val changes = ArrayList<Change.RewriteFormula>()
    val skipped = ArrayList<SkippedSite>()
    for (site in sites) {
        val rewrite = rewriteForRenames(site.text, site.context(schema) { texts[it] }, renames, syntax)
        if (rewrite.changed) changes += Change.RewriteFormula(site.target, site.text, rewrite.text)
        if (!rewrite.complete) skipped += SkippedSite(site.target, "the formula has an error")
        if (rewrite.unwritable) skipped += SkippedSite(site.target, "a new name can’t be written in the formula")
    }
    return SiteRewritePlan(changes, skipped)
}

/**
 * D12 after a sync race, G23: for each site that has an error now, the rename of [pulled] is re-applied to its
 * current text (against the schema before the renames); kept only if the result checks now. Sites that check are
 * never touched, so every device that runs this plans the same compare-and-sets, and only the first to arrive writes.
 * Sites are handled in order: a footer sees its query as already rewritten.
 */
fun planSiteFollowUps(sites: List<FormulaSite>, current: TypeRegistry, pulled: PulledRenames, syntax: Syntax = HIKI_SYNTAX): List<Change.RewriteFormula> {
    val language = hikiLanguage(syntax)
    val now = LangSchema(current)
    val then = LangSchema(pulled.before)
    val texts = HashMap<FormulaTarget, String>().apply { for (site in sites) put(site.target, site.text) }
    val original = sites.associate { it.target to it.text }
    val changes = ArrayList<Change.RewriteFormula>()
    for (site in sites) {
        if (site.text.isBlank()) continue
        if (language.analyze(site.text, site.context(now) { texts[it] }).error == null) continue
        val rewrite = rewriteForRenames(site.text, site.context(then) { original[it] }, pulled.renames, syntax)
        if (!rewrite.changed || language.analyze(rewrite.text, site.context(now) { texts[it] }).error != null) continue
        texts[site.target] = rewrite.text
        changes += Change.RewriteFormula(site.target, site.text, rewrite.text)
    }
    return changes
}

/** The sites of a database block: each local view's query, then its Custom… footer formulas (tombstoned views too). */
fun databaseFormulaSites(block: DatabaseBlockSource, syntax: Syntax = HIKI_SYNTAX): List<FormulaSite> {
    val config = parseDatabaseBlock(block.text) ?: return emptyList()
    val language = hikiLanguage(syntax)
    val sites = ArrayList<FormulaSite>()
    for ((slotId, slot) in config.views.entries.sortedBy { it.key.value }) {
        val view = (slot as? ViewSlot.Local)?.view ?: continue
        val queryTarget = BlockFormulaTarget.ViewQuery(block.blockId, slotId)
        sites += FormulaSite(queryTarget, view.query.text) { schema, _ -> LangContext(schema, block.hostTypes, place = FormulaPlace.Query) }
        for ((key, cell) in view.footerCells.entries.sortedBy { it.key }) {
            if (cell !is FooterCell.Custom) continue
            sites += FormulaSite(BlockFormulaTarget.FooterFormula(block.blockId, slotId, key), cell.formula.text) { schema, textOf ->
                val query = textOf(queryTarget) ?: view.query.text
                val queryContext = LangContext(schema, block.hostTypes, place = FormulaPlace.Query)
                val rowTypes = (language.analyze(query, queryContext).resultType as? LangType.Items)?.types.orEmpty()
                LangContext(schema, block.hostTypes, predefined = mapOf(ROWS to LangType.Items(rowTypes)), place = FormulaPlace.FooterCustom)
            }
        }
    }
    return sites
}

/**
 * The sites of saved views (D11): each readable one's query, then its Custom… footer formulas; deleted ones too, so a
 * restore brings back working code. A saved view has many hosts, so `this` is checked with no host types: in a query,
 * `this.f` then resolves by name among all types (D2.7), which is what a rewrite needs.
 */
fun savedViewFormulaSites(savedViews: Collection<io.hiki.core.model.SavedView>, syntax: Syntax = HIKI_SYNTAX): List<FormulaSite> {
    val language = hikiLanguage(syntax)
    val sites = ArrayList<FormulaSite>()
    for (row in savedViews.sortedBy { it.id.value }) {
        val view = row.view ?: continue
        val queryTarget = SavedViewFormulaTarget.Query(row.id)
        sites += FormulaSite(queryTarget, view.query.text) { schema, _ -> LangContext(schema, emptySet<TypeId>(), place = FormulaPlace.Query) }
        for ((key, cell) in view.footerCells.entries.sortedBy { it.key }) {
            if (cell !is FooterCell.Custom) continue
            sites += FormulaSite(SavedViewFormulaTarget.FooterFormula(row.id, key), cell.formula.text) { schema, textOf ->
                val query = textOf(queryTarget) ?: view.query.text
                val queryContext = LangContext(schema, emptySet<TypeId>(), place = FormulaPlace.Query)
                val rowTypes = (language.analyze(query, queryContext).resultType as? LangType.Items)?.types.orEmpty()
                LangContext(schema, emptySet<TypeId>(), predefined = mapOf(ROWS to LangType.Items(rowTypes)), place = FormulaPlace.FooterCustom)
            }
        }
    }
    return sites
}

/** A block whose text holds inline formulas (D9), with its page's active types (`this`). */
data class InlineFormulaBlockSource(val blockId: BlockId, val text: String, val hostTypes: Set<TypeId>)

/** The sites of a text block's inline formulas: one per distinct code (a rewrite changes every copy of it). */
fun inlineFormulaSites(block: InlineFormulaBlockSource): List<FormulaSite> =
    InlineFormulas.of(block.text).map { it.source }.distinct().map { code ->
        FormulaSite(BlockFormulaTarget.Inline(block.blockId), code) { schema, _ ->
            LangContext(schema, block.hostTypes, place = FormulaPlace.InlineFormula)
        }
    }

/** D9 + G20: the `formula.rewrite`s for the inline formulas of [blocks], for [renames] ([before]: the old registry). */
fun planInlineFormulaRewrites(
    blocks: List<InlineFormulaBlockSource>,
    before: TypeRegistry,
    renames: List<SchemaRename>,
    syntax: Syntax = HIKI_SYNTAX,
): SiteRewritePlan = planSiteRewrites(blocks.flatMap(::inlineFormulaSites), before, renames, syntax)

// ---- The derived reference index (G20) ----

/**
 * The per-device, derived reference index of G20 (proposed 82): which blocks' formulas mention which names. Keyed by
 * the names and text literals as written, not by what they resolved to, so it never goes stale across schema changes
 * and finds a formula whose old name no longer resolves (the follow-up's case). A candidate is then checked and
 * rewritten precisely by [rewriteForRenames]. Never stored; rebuilt per session from the blocks.
 */
class FormulaReferenceIndex(private val syntax: Syntax = HIKI_SYNTAX) {
    private val namesOfBlock = HashMap<BlockId, Set<String>>()
    private val blocksOfName = HashMap<String, MutableSet<BlockId>>()

    val size: Int get() = namesOfBlock.size

    /** Records [blockId]'s current [text] (null: deleted); a block without formulas is forgotten. */
    fun update(blockId: BlockId, text: String?) {
        namesOfBlock.remove(blockId)?.forEach { name -> blocksOfName[name]?.let { it.remove(blockId); if (it.isEmpty()) blocksOfName.remove(name) } }
        val names = text?.let(::formulaNamesOf).orEmpty()
        if (names.isEmpty()) return
        namesOfBlock[blockId] = names
        for (name in names) blocksOfName.getOrPut(name) { LinkedHashSet() } += blockId
    }

    /** The blocks whose formulas mention any of [names]. */
    fun blocksMentioning(names: Set<String>): Set<BlockId> = names.flatMapTo(LinkedHashSet()) { blocksOfName[it].orEmpty() }

    /** The names and literals of every formula in a block's [text] (a database block's codes, or its inline formulas). */
    fun formulaNamesOf(text: String): Set<String> {
        val codes = if (isDatabaseBlockText(text)) {
            val config = parseDatabaseBlock(text) ?: return emptySet()
            config.views.values.mapNotNull { (it as? ViewSlot.Local)?.view }.flatMap { view ->
                listOf(view.query.text) + view.footerCells.values.mapNotNull { (it as? FooterCell.Custom)?.formula?.text }
            }
        } else {
            if (!text.contains(InlineParser.FORMULA_OPEN)) return emptySet()
            InlineFormulas.of(text).map { it.source }
        }
        return codes.flatMapTo(HashSet()) { textAndNamesOf(it, syntax) }
    }
}

/** The names [renames] take away (as they were in [before]): what the reference index is asked for. */
fun oldNamesOf(renames: List<SchemaRename>, before: TypeRegistry): Set<String> = renames.mapNotNullTo(LinkedHashSet()) { rename ->
    when (rename) {
        is SchemaRename.TypeRenamed -> before.type(rename.typeId)?.name
        is SchemaRename.PropertyRenamed -> before.property(rename.propertyId)?.name
        is SchemaRename.ChoiceRelabelled ->
            (before.property(rename.propertyId)?.valueType as? ValueType.Select)?.choices?.firstOrNull { it.id == rename.choiceId }?.label
    }
}
