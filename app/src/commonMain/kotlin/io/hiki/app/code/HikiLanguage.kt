package io.hiki.app.code

import io.hiki.core.lang.Analysis
import io.hiki.core.lang.HikiLanguage
import io.hiki.core.lang.hikiLanguage

/*
 * The language the code field reads (hiki/docs/ui-code-field.md, "Three separate layers"): D3's
 * `io.hiki.core.lang.HikiLanguage` (databases.md D3.10). The component knows nothing about the language: tokens,
 * diagnostics, completions, type labels and the Functions reference all come from it.
 */

/** The app's one language instance (the default syntax). */
val AppLanguage: HikiLanguage = hikiLanguage()

/** The analysis of blank text (and of a field that has no context yet). */
val EmptyAnalysis: Analysis = Analysis(empty = true, diagnostics = emptyList(), resultType = null, program = null)
