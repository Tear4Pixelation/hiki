package io.hiki.app.platform

import androidx.compose.foundation.ContextMenuRepresentation
import androidx.compose.foundation.ContextMenuState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import io.hiki.app.ui.menu.ContextMenuItem
import io.hiki.app.ui.menu.HikiContextMenuPopup
import io.hiki.app.ui.menu.HikiContextMenuState
import io.hiki.app.ui.menu.shortcutLabel
import kotlinx.coroutines.flow.first
import androidx.compose.foundation.ContextMenuItem as ComposeContextMenuItem

/**
 * Desktop: draws Compose's own context menus (its text fields' Cut/Copy/Paste/Select all, `ContextMenuArea`) with
 * Hiki's menu instead of Compose's default, which looks like an AWT list. Provided as `LocalContextMenuRepresentation`
 * for the window. Hiki's fields have their own menu (TextFieldContextMenuArea, the editor's) and never get here; this
 * covers any other field. Opened with the pointer only (Compose opens these menus on right-click).
 */
object HikiDesktopContextMenuRepresentation : ContextMenuRepresentation {
    @Composable
    override fun Representation(state: ContextMenuState, items: () -> List<ComposeContextMenuItem>) {
        val status = state.status as? ContextMenuState.Status.Open ?: return
        val groups = listOf(
            items().map { item ->
                ContextMenuItem(text = item.label, enabled = item.enabled, onClick = item.onClick, trailingText = shortcutFor(item.label))
            },
        )
        val menuState = remember(status) { HikiContextMenuState().apply { open(status.rect.center, fromKeyboard = false, groups) } }
        LaunchedEffect(menuState) {
            snapshotFlow { menuState.isOpen }.first { isOpen -> !isOpen }
            state.status = ContextMenuState.Status.Closed
        }
        HikiContextMenuPopup(menuState, groups)
    }

    /** Compose's English labels (its localization) mapped to the shortcuts Hiki shows. */
    private fun shortcutFor(label: String): String? = when (label) {
        "Cut" -> shortcutLabel("X")
        "Copy" -> shortcutLabel("C")
        "Paste" -> shortcutLabel("V")
        "Select All", "Select all" -> shortcutLabel("A")
        else -> null
    }
}
