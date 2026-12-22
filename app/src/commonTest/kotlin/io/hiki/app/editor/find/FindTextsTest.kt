package io.hiki.app.editor.find

import io.hiki.core.model.PageId
import kotlin.test.Test
import kotlin.test.assertEquals

/** The Replace all snackbar (docs/ui-find-replace.md §6.3, Q19). */
class FindTextsTest {
    private val titles = mapOf(PageId("deploy") to "Deploy guide")

    @Test
    fun countsAndNamesTheOtherPages() {
        assertEquals("Replaced 17", FindTexts.replacedAll(ReplaceAllOutcome(17, 0, emptyMap(), null), titles::get))
        assertEquals("Replaced 17 (3 in Deploy guide)", FindTexts.replacedAll(ReplaceAllOutcome(17, 0, mapOf(PageId("deploy") to 3), null), titles::get))
        assertEquals("Replaced 5 · 2 skipped", FindTexts.replacedAll(ReplaceAllOutcome(5, 2, emptyMap(), null), titles::get))
    }
}
