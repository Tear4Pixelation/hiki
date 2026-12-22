package io.hiki.core.databases

import io.hiki.core.lang.HIKI_SYNTAX
import io.hiki.core.lang.SchemaRename
import io.hiki.core.lang.Syntax
import io.hiki.core.model.PropertyId
import io.hiki.core.operations.Change
import io.hiki.core.properties.TypeRegistry

/**
 * D12 (G20, G23) for computed formulas (D5), through the formula sites of D12.4: the `formula.rewrite`s
 * ([FormulaTarget.Computed], compare-and-sets) that rewrite every stored formula of [before] for [renames], to go into
 * the same operation as the renames (one undo step), next to [planFormulaRewrites] and [planInlineFormulaRewrites].
 * [before] is the registry **before** the renames. Formulas of deleted properties are rewritten too.
 */
fun planComputedFormulaRewrites(before: TypeRegistry, renames: List<SchemaRename>, syntax: Syntax = HIKI_SYNTAX): SiteRewritePlan =
    planSiteRewrites(computedFormulaSites(before), before, renames, syntax)

/**
 * D12 after a sync race (G23) for computed formulas: as [planRenameFollowUps] (whose `computedSites` it fills), for
 * the formulas of [current] (only those in [among], if given) that have an error now.
 */
fun planComputedRenameFollowUps(
    current: TypeRegistry,
    pulled: PulledRenames,
    among: Set<PropertyId>? = null,
    syntax: Syntax = HIKI_SYNTAX,
): List<Change.RewriteFormula> {
    val sites = computedFormulaSites(current).filter { among == null || (it.target as FormulaTarget.Computed).propertyId in among }
    return planSiteFollowUps(sites, current, pulled, syntax)
}
