package io.hiki.app.types

import io.hiki.app.editor.EditorStore
import io.hiki.app.editor.LinkablePage
import io.hiki.app.editor.PageEditing
import io.hiki.app.shell.ShellShortcut
import io.hiki.core.model.Block
import io.hiki.core.model.DeviceId
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.model.TypeId
import io.hiki.core.operations.Change
import io.hiki.core.operations.TreeReader
import io.hiki.core.operations.UndoSubmitter
import io.hiki.core.operations.UndoTransactionRunner
import io.hiki.core.properties.planDescriptionPage
import io.hiki.storage.SubmitResult
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.onEach

/**
 * The description editor's store (ui-types.md T1): [base], except that a write starts with
 * [planDescriptionPage]'s `type.createDescription` while the hidden description page is not known to be live. That is
 * the first write of a type without a description, and the first write after an undo or a rebase (an undone creation
 * hides the page again). Creating it again when it is live changes nothing (apply treats it as idempotent, and its
 * undo is empty), so not knowing only costs a change that does nothing. Use it from the UI thread, like the editor.
 */
internal class TypeDescriptionStore(
    private val base: EditorStore,
    private val typeId: TypeId,
    /** The description page as read when the editor opened (`loadTypeDescriptionPage`), null if it never existed. */
    page: Page?,
) : EditorStore {
    private var pageLive = planDescriptionPage(typeId, page).isEmpty()

    override val deviceId: DeviceId get() = base.deviceId

    override val textClocks: io.hiki.core.text.TextClocks get() = base.textClocks

    override suspend fun loadBlocks(pageId: PageId): List<Block> = base.loadBlocks(pageId)

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun enqueue(changes: List<Change>): Deferred<SubmitResult> {
        if (pageLive || changes.isEmpty()) return base.enqueue(changes)
        pageLive = true
        // Not live as far as this editor knows: plan as for a missing page (the creation brings back a hidden one too).
        val result = base.enqueue(planDescriptionPage(typeId, existing = null) + changes)
        // Refused (a bug: the editor runs the same rules first): the next write tries the creation again.
        result.invokeOnCompletion { failure -> if (failure != null || result.getCompleted() !is SubmitResult.Committed) pageLive = false }
        return result
    }

    override suspend fun awaitIdle() = base.awaitIdle()

    override val undoRunner: UndoTransactionRunner = object : UndoTransactionRunner {
        override suspend fun <Result> inTransaction(body: suspend (view: TreeReader, submit: UndoSubmitter) -> Result): Result =
            try {
                base.undoRunner.inTransaction(body)
            } finally {
                pageLive = false
            }
    }

    override val rebases: Flow<Unit> = base.rebases.onEach { pageLive = false }
}

/**
 * What the type screen needs to edit its description in the session's block editor (ui-types.md T1); null where there
 * is no session (the description is then shown as its empty, read-only placeholder).
 */
class TypeDescriptionHost(
    val editing: PageEditing,
    /** Pages the description's `[[` picker and formatting bar can link to (the tree's, as on a page). */
    val linkablePages: List<LinkablePage>,
    /** The current title of a linked page; null: a broken link. */
    val pageTitle: (PageId) -> String?,
    /** Undo/redo through the shell, which routes them by focus (the description's history while editing it). */
    val onHistoryShortcut: (ShellShortcut) -> Boolean,
)
