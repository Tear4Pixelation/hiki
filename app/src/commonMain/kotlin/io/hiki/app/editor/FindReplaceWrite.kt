package io.hiki.app.editor

import io.hiki.core.find.FindReplacePlan
import io.hiki.storage.SubmitResult
import kotlinx.coroutines.Deferred

/**
 * What [PageEditorState.replaceFound] wrote: the [plan] (counts for the snackbar, "Replaced 17 · 2 skipped") and the
 * first operation's result, null when nothing changed (for the snackbar's Undo, [PageEditorState.undoIfNewest]).
 */
class FindReplaceWrite(val plan: FindReplacePlan, val submitted: Deferred<SubmitResult>?)
