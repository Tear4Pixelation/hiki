package io.hiki.app.ui.snackbar

import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.staticCompositionLocalOf
import io.hiki.app.sidebar.HistoryOutcome
import kotlinx.coroutines.launch

/**
 * How content deeper in the tree (the page properties) shows a snackbar through the shell's one host
 * (docs/ui-snackbar.md) and runs an Undo through the shell's history handling (conflict dialog included).
 */
interface HikiSnackbars {
    /** Dismisses the current snackbar, shows [message] and returns true if its action was used. */
    suspend fun show(message: String, actionLabel: String?, duration: SnackbarDuration = SnackbarDuration.Long): Boolean

    /**
     * Shows [message] from the shell's own scope, so it outlives the content that asked (a page that navigates away at
     * once); [onAction] runs if [actionLabel]'s action is used. Nothing happens where there is no shell.
     */
    fun post(message: String, actionLabel: String?, onAction: () -> Unit = {}) = Unit

    /** Runs an undo or redo the way Ctrl+Z does (a conflict opens the "Changed on another device" dialog). */
    fun runHistoryStep(step: suspend () -> HistoryOutcome)
}

/** Provided by the shell; null in previews and tests that don't need snackbars. */
val LocalHikiSnackbars = staticCompositionLocalOf<HikiSnackbars?> { null }

/** [HikiSnackbars] on a [SnackbarHostState]; [runHistoryStep] is the shell's own. */
class HostStateSnackbars(
    private val hostState: SnackbarHostState,
    /** The shell's scope for [post]; null where there is no shell. */
    private val scope: kotlinx.coroutines.CoroutineScope? = null,
    private val historyStep: (suspend () -> HistoryOutcome) -> Unit,
) : HikiSnackbars {
    override fun post(message: String, actionLabel: String?, onAction: () -> Unit) {
        scope?.launch { if (show(message, actionLabel)) onAction() }
    }

    override suspend fun show(message: String, actionLabel: String?, duration: SnackbarDuration): Boolean {
        hostState.currentSnackbarData?.dismiss()
        return hostState.showSnackbar(message, actionLabel, duration = duration) == SnackbarResult.ActionPerformed
    }

    override fun runHistoryStep(step: suspend () -> HistoryOutcome) = historyStep(step)
}

/**
 * The snackbar after Ctrl+Z / Ctrl+Shift+Z of a step with a label (database edits, databases.md D10.1): message and
 * action, "Undone: Edit grade" + "Redo" or "Redone: …" + "Undo" (ui-databases.md "Undo and redo", proposed). Null for
 * anything else.
 */
fun labelledHistorySnackbar(outcome: HistoryOutcome): Pair<String, String>? {
    val applied = outcome as? HistoryOutcome.Applied ?: return null
    val label = applied.label ?: return null
    return if (applied.direction == io.hiki.app.sidebar.HistoryDirection.Undo) "Undone: $label" to "Redo" else "Redone: $label" to "Undo"
}
