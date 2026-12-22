package io.hiki.app.editor.find

import io.hiki.core.model.PageId

/** The texts of the bar's feedback (docs/ui-find-replace.md §6.3, Q19). */
internal object FindTexts {
    /**
     * The snackbar after Replace all: "Replaced 17", the other pages written to in brackets ("Replaced 17 (3 in Deploy
     * guide)"), and " · 2 skipped" when page links, chips or view-only embeds matched.
     */
    fun replacedAll(outcome: ReplaceAllOutcome, pageTitle: (PageId) -> String?): String = buildString {
        append("Replaced ").append(outcome.replaced)
        if (outcome.replacedInOtherPages.isNotEmpty()) {
            val pages = outcome.replacedInOtherPages.entries.joinToString(", ") { (pageId, count) -> "$count in ${pageTitle(pageId) ?: "Untitled"}" }
            append(" (").append(pages).append(')')
        }
        if (outcome.skipped > 0) append(" · ").append(outcome.skipped).append(" skipped")
    }
}
