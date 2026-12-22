package io.hiki.app.databases

import androidx.compose.runtime.staticCompositionLocalOf
import io.hiki.core.databases.ViewConfig
import io.hiki.core.model.PageId
import io.hiki.core.model.TypeId

/**
 * What the viewer may edit, from the device's `AccessPolicy` (the shell provides it): the host page (a board's own view
 * lives in the block on it) and a type's definition (its choices and their order). Local workspaces and previews:
 * [Unrestricted].
 */
interface BoardEditRights {
    fun canEditPage(pageId: PageId): Boolean

    fun canEditType(typeId: TypeId): Boolean

    companion object {
        val Unrestricted: BoardEditRights = object : BoardEditRights {
            override fun canEditPage(pageId: PageId) = true

            override fun canEditType(typeId: TypeId) = true
        }
    }
}

val LocalBoardEditRights = staticCompositionLocalOf { BoardEditRights.Unrestricted }

/**
 * Whether a board's columns may be dragged (ui-select.md "Reordering columns"): a board that follows the choice order
 * moves the choice itself, which needs the right to edit the type; a board with its own order changes only the view,
 * which needs the right to edit the page that holds it. Mirrors the branches of [rememberBoardColumnReorder].
 */
internal fun boardColumnDragAllowed(rights: BoardEditRights, view: ViewConfig, groupField: CatalogueField, hostPageId: PageId): Boolean {
    val definition = groupField.definition
    val movesChoice = view.boardColumnOrder == null && definition != null
    return if (movesChoice) rights.canEditType(definition!!.typeId) else rights.canEditPage(hostPageId)
}
