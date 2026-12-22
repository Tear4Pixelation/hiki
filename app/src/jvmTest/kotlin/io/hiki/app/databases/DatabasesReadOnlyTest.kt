package io.hiki.app.databases

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A database block on a read-only page (the editor's read-only mode): no cell editor, picker, filter or settings
 * opens and nothing is written; the view menu (switching views, the viewer's own) still opens.
 */
class DatabasesReadOnlyTest {
    @Test
    fun aReadOnlyHostOpensNoEditorAndWritesNothing() {
        DatabasesFixture().open().use { fixture ->
            fixture.primeBlock()
            val block = fixture.block
            val before = fixture.storedConfig()
            fixture.editor.readOnly = true
            assertTrue(block.readOnly)

            val field: io.hiki.core.databases.FieldRef = io.hiki.core.databases.FieldRef.Title
            block.cellEditor = CellEditor(rowKey = "row", field = field, itemIndex = 0)
            assertNull(block.cellEditor, "no cell editor opens")
            for (refused in listOf(DatabaseOverlay.FilterMenu, DatabaseOverlay.NewMenu, DatabaseOverlay.AddViewMenu, DatabaseOverlay.HeaderMenu(field))) {
                block.overlay = refused
                assertNull(block.overlay, "$refused must not open")
            }
            block.overlay = DatabaseOverlay.ViewMenu
            assertEquals(DatabaseOverlay.ViewMenu, block.overlay)
            block.overlay = null

            // Sorting, filtering and the view's settings are the view's shared config: refused.
            block.updateView { it.copy(showIncomplete = !it.showIncomplete) }
            block.openSettings()
            block.beginDraft()
            assertNull(block.commitDraft("Filter"))
            assertNull(block.host.submit(emptyList(), "Nothing"))
            fixture.awaitWrites()
            assertEquals(before, fixture.storedConfig())
        }
    }
}
