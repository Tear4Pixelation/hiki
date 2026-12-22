package io.hiki.app.databases

import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.DatabaseSymbols
import io.hiki.app.select.ReorderState
import io.hiki.app.ui.snackbar.LocalHikiSnackbars
import io.hiki.core.databases.ViewConfig
import io.hiki.core.databases.orderedByBoard
import io.hiki.core.model.ChoiceId
import io.hiki.core.operations.Change
import io.hiki.core.properties.choiceBefore

import kotlinx.coroutines.launch

/** The board's groups in column order (ui-select.md "Board"): the view's own order or the choices', "No value" last. */
internal fun boardColumnsInOrder(groups: List<RowGroup>, view: ViewConfig): List<RowGroup> {
    val (choices, others) = groups.partition { !it.noValue && it.choiceId != null }
    return orderedByBoard(choices, { it.choiceId!! }, view.boardColumnOrder) + others
}

/**
 * Dragging a column by its header (ui-select.md "Reordering columns", user decision 2026-11-24). In sync (the view has
 * no own order) the drag moves the choice for every board and menu (`property.moveChoice`); the snackbar's "Only this
 * board" moves it back and keeps this board's order, in one operation. Out of sync the drag changes only this board;
 * "Use choice order" syncs it again.
 */
@Composable
internal fun rememberBoardColumnReorder(state: DatabaseBlockState, view: ViewConfig, groupField: CatalogueField, columnIds: List<ChoiceId>): ReorderState<ChoiceId> {
    val snackbars = LocalHikiSnackbars.current
    val scope = rememberCoroutineScope()
    val currentView by rememberUpdatedState(view)
    val currentField by rememberUpdatedState(groupField)
    val reorder = remember(state) {
        ReorderState<ChoiceId>(horizontal = true) { choiceId, fromIndex, toIndex ->
            val before = currentView.boardColumnOrder?.let { own -> orderedByBoard(currentField.choices.map { it.id }, { it }, own) }
                ?: currentField.choices.map { it.id }
            if (fromIndex !in before.indices) return@ReorderState
            val moved = before.toMutableList().apply {
                removeAt(fromIndex)
                add(toIndex.coerceIn(0, size), choiceId)
            }
            val label = currentField.choices.firstOrNull { it.id == choiceId }?.label ?: return@ReorderState
            val propertyId = currentField.definition?.id
            if (currentView.boardColumnOrder == null && propertyId != null) {
                val oldAnchor = choiceBefore(currentField.choices, choiceId)
                val newAnchor = moved.getOrNull(moved.indexOf(choiceId) - 1)
                state.host.submit(listOf(Change.PropertyMoveChoice(propertyId, choiceId, newAnchor)), "Move “$label”")
                scope.launch {
                    if (snackbars?.show("Moved “$label” for every board and menu", "Only this board") == true) {
                        // One operation: the choice goes back, this board keeps the order as dragged.
                        state.updateView(label = "Column order of this board", extraChanges = listOf(Change.PropertyMoveChoice(propertyId, choiceId, oldAnchor))) {
                            it.copy(boardColumnOrder = moved)
                        }
                    }
                }
            } else {
                state.updateView(label = "Column order of this board") { it.copy(boardColumnOrder = moved) }
                scope.launch {
                    if (snackbars?.show("Moved “$label” on this board only", "Use choice order") == true) {
                        state.updateView(label = "Use choice order") { it.copy(boardColumnOrder = null) }
                    }
                }
            }
        }
    }
    reorder.sync(columnIds)
    return reorder
}

/**
 * Above the columns while the board has its own order: "This board has its own column order." and the assist chip
 * "Use choice order" (`sync`, 32 dp, 8 dp corners, 1 dp `outlineVariant`). Nothing while in sync.
 */
@Composable
internal fun BoardOrderBar(state: DatabaseBlockState, view: ViewConfig) {
    if (view.boardColumnOrder == null) return
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("This board has its own column order.", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        Row(
            Modifier
                .height(32.dp)
                .border(1.dp, colors.outlineVariant, RoundedCornerShape(8.dp))
                .clickable(role = Role.Button) { state.updateView(label = "Use choice order") { it.copy(boardColumnOrder = null) } }
                .padding(start = 8.dp, end = 12.dp)
                .testTag(USE_CHOICE_ORDER_TAG),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Icon(DatabaseSymbols.Sync, null, tint = colors.primary, modifier = Modifier.size(18.dp))
            Text("Use choice order", style = MaterialTheme.typography.labelLarge, color = colors.onSurface)
        }
    }
}

internal const val USE_CHOICE_ORDER_TAG = "board-use-choice-order"
