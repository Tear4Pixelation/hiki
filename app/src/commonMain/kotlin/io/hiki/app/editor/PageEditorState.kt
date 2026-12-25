package io.hiki.app.editor

import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Stable
import io.hiki.app.settings.EditorSettings
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.structuralEqualityPolicy
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.text.TextLayoutResult
import io.hiki.app.data.toSidebar
import io.hiki.app.sidebar.ChangedAspect
import io.hiki.app.sidebar.HistoryConflict
import io.hiki.app.sidebar.HistoryDirection
import io.hiki.app.sidebar.HistoryOutcome
import io.hiki.app.properties.PagePropertiesState
import io.hiki.app.sidebar.InMemoryPageTreeStore
import io.hiki.app.sidebar.RemoteChange
import io.hiki.core.editing.BlockEditResult
import io.hiki.core.editing.BlockFormatting
import io.hiki.app.properties.WorkspaceTag
import io.hiki.core.editing.BlockEditing
import io.hiki.core.editing.ContainerEditing
import io.hiki.core.markdown.CalloutFold
import io.hiki.core.markdown.CalloutType
import io.hiki.core.markdown.Callouts
import io.hiki.core.markdown.Container
import io.hiki.core.markdown.Containers
import io.hiki.core.markdown.HeadingSections
import io.hiki.core.editing.Caret
import io.hiki.core.editing.InlineFormat
import io.hiki.core.editing.InlineFormatting
import io.hiki.core.editing.InlineMenuKind
import io.hiki.core.editing.InlineMenus
import io.hiki.core.editing.MathBlockBody
import io.hiki.core.text.TextDiff
import io.hiki.core.editing.InlineTrigger
import io.hiki.core.editing.SlashCommand
import io.hiki.core.editing.SlashCommandGroup
import io.hiki.core.editing.SlashMenu
import io.hiki.core.editing.TextWithSelection
import io.hiki.core.embeds.EmbedConfigCodec
import io.hiki.core.embeds.InlineFormula
import io.hiki.core.embeds.InlineFormulas
import io.hiki.core.markdown.BlockKind
import io.hiki.core.markdown.BlockSyntax
import io.hiki.core.markdown.ListNumbering
import io.hiki.core.markdown.TextRange
import io.hiki.core.comments.CommentReanchoring
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.EntityKind
import io.hiki.core.model.OperationId
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.operations.Change
import io.hiki.core.operations.PageTitles
import io.hiki.core.operations.ConflictAspect
import io.hiki.core.operations.CompoundEdit
import io.hiki.core.operations.CompoundEdits
import io.hiki.core.operations.MoveEdits
import io.hiki.core.operations.OperationLimits
import io.hiki.core.operations.UndoConflict
import io.hiki.core.operations.UndoDirection
import io.hiki.core.operations.UndoGrouping
import io.hiki.core.operations.UndoManager
import io.hiki.core.operations.UndoOutcome
import io.hiki.core.operations.UndoPrecondition
import io.hiki.core.operations.UndoScope
import io.hiki.core.ordering.FractionalIndex
import io.hiki.app.presence.CaretRefs
import io.hiki.app.presence.CharRef
import io.hiki.core.text.BlockText
import io.hiki.core.text.TextDeleteRange
import io.hiki.core.text.TextRouting
import io.hiki.core.text.TextMoves
import io.hiki.core.text.CaretSide
import io.hiki.core.text.CharId
import io.hiki.core.text.Surrogates
import io.hiki.core.text.TextDelta
import io.hiki.core.text.TextDeltaResult
import io.hiki.storage.SubmitResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import androidx.compose.ui.text.TextRange as FieldRange

/** Where to put the caret once a block becomes active. */
sealed interface CaretPlacement {
    data class AtOffset(val offset: Int, val selectionEnd: Int = offset) : CaretPlacement

    /** Keep the horizontal position when moving between blocks with ↑/↓. */
    data class AtHorizontalPosition(val x: Float, val line: VerticalEdge) : CaretPlacement
}

enum class VerticalEdge { FirstLine, LastLine }

enum class SelectionDirection { Up, Down, Left, Right }

/** A selection across blocks (or, while dragging, inside one inactive block). Offsets are raw-text offsets. */
data class MultiBlockSelection(val anchor: Caret, val focus: Caret)

/** A [MultiBlockSelection] in document order, by block index. */
data class SelectionBounds(val startIndex: Int, val startOffset: Int, val endIndex: Int, val endOffset: Int)

/**
 * `/embed` or Edit range under way: the block it is for, and the embed's current source when editing its range.
 * [caretOffset]: where `/embed` was typed in the block (the page search menu opens at that caret).
 */
data class EmbedRequest(val blockId: BlockId, val editing: io.hiki.core.embeds.EmbedSource? = null, val caretOffset: Int = 0)

/** The UI's focus targets: the active block's text field, the hidden field behind a cross-block selection, the title. */
interface EditorFocusTarget {
    fun focusBlockField()

    fun focusSelectionField()

    /** The inline page title (scrolled into view first if needed). */
    fun focusTitle()
}

/**
 * The editing state of one open page (docs/editor.md), built on operations (docs/operations.md):
 *
 * - [blocks] is the page as the user sees it: the store's state plus the text typed since the last emitted edit.
 * - One persistent [blockField] holds the raw Markdown of the active block; activating another block replaces its
 *   content instead of creating a new field state. A second persistent field, [selectionField], stands in for a
 *   cross-block selection: it holds the selected Markdown, all selected, and stays focused, so the platform's own
 *   copy, cut, paste, typing and Backspace (also on the web, where these keys bypass Compose) arrive as edits of it.
 * - Typing is debounced into one `block.editText` per block (§3); structural commands are core compound operations.
 *   Everything goes through [EditorStore.enqueue] in order, and each committed operation is recorded in the page's
 *   undo scope of the shared [UndoManager] (§4).
 *
 * Not thread-safe: use it from the UI thread (its [scope] must run there too).
 */
@Stable
class PageEditorState internal constructor(
    val pageId: PageId,
    initialBlocks: List<Block>,
    private val store: EditorStore,
    private val undoManager: UndoManager,
    private val scope: CoroutineScope,
    private val nowMillis: () -> Long,
    /** The current title of a page, or null if it is unknown or in the trash (links render as broken). */
    private val pageTitle: (PageId) -> String?,
    /** A position for a new last subpage of a page (`/page`, "Create page" in the `[[` picker). */
    private val subpagePosition: (PageId) -> FractionalIndex,
    /**
     * Shows the title being typed in the page tree before it is written (sidebar row, breadcrumbs), or stops showing
     * it (null); see StorePageTreeStore.previewTitle.
     */
    private val titlePreview: (PageId, String?) -> Unit = { _, _ -> },
    /**
     * A type's hidden description page (ui-types.md T1), not a page of the tree: no inline title (↑ stays in the
     * blocks), and nothing creates a subpage (`/page`, "Create page" in the `[[` picker): apply rejects them there.
     */
    val isTypeDescription: Boolean = false,
) {
    val undoScope: UndoScope = UndoScope.OnPage(pageId)

    /** Settings → Editing (smart quotes, menus while typing, the code indent); set by [PageEditor] from the device preferences. */
    var settings: EditorSettings by mutableStateOf(EditorSettings.Plain)

    /**
     * Read only (no Edit on the page: Can comment, Can view, View as, a page that became view-only): text can be
     * selected and copied, links and mentions followed, callouts folded (per viewer), comments opened; every text
     * change, block command, paste, drop and undo is refused. The fields are read-only too (PageEditor).
     */
    var readOnly: Boolean by mutableStateOf(false)

    /**
     * The in-page find & replace bar (docs/ui-find-replace.md), set by the page editor while it is shown (it knows the
     * device preferences and the embeds): the shell's Ctrl+F / Ctrl+H, F3 and the palette's "Page: Find" reach it here.
     */
    var findBar: io.hiki.app.editor.find.FindBarState? by mutableStateOf(null)

    /** Spelling and grammar of this page while it is open (docs/ui-spelling.md); null where nothing is checked. */
    var spelling: io.hiki.app.editor.spelling.PageSpelling? by mutableStateOf(null)

    /** The blocks in display order. Never empty: an empty page shows an unsaved draft block ([isDraft]). */
    var blocks: List<Block> by mutableStateOf(initialBlocks.ifEmpty { listOf(newDraft()) })
        private set

    /** The block being edited in [blockField], or null. */
    var activeBlockId: BlockId? by mutableStateOf(null)
        private set

    /** A selection across blocks, shown as highlights; null while a block is edited. */
    var multiSelection: MultiBlockSelection? by mutableStateOf(null)
        private set

    /** The raw Markdown of the active block. One instance for the editor's lifetime. */
    val blockField = TextFieldState()

    /** Holds the Markdown of [multiSelection], all selected (see the class comment). */
    val selectionField = TextFieldState()

    /**
     * The inline page title in the header (docs/editor.md, "Page title"): typing renames the page, debounced like block
     * text. Shows [PageTitleText.displayed] of the stored title. One instance for the editor's lifetime.
     */
    val titleField = TextFieldState(PageTitleText.displayed(pageTitle(pageId) ?: PageTitleText.UNTITLED))

    /** Whether [titleField] has focus. */
    var titleFocused: Boolean by mutableStateOf(false)
        private set

    /** Incremented to ask the UI to scroll the active block into view. */
    var scrollRequest: Int by mutableIntStateOf(0)
        private set

    var canUndo: Boolean by mutableStateOf(false)
        private set
    var canRedo: Boolean by mutableStateOf(false)
        private set

    /** Set by the UI while it is shown. */
    var focusTarget: EditorFocusTarget? = null

    /**
     * A new page: once shown, the caret goes into its (empty) title (user decision 2026-11-15, editor.md §11, the same
     * rule as new types in ui-types.md). Consumed by the UI.
     */
    var focusTitleWhenShown: Boolean = false

    /**
     * A new page that already has its title (search's "Create page “query”"): once shown, the caret goes to the end of
     * its body (proposed, ui-search.md). Consumed by the UI.
     */
    var focusBodyWhenShown: Boolean = false

    /** Called when one of the editor's fields gains focus (the shell routes undo by focus). */
    var onFocused: () -> Unit = {}

    /** Whether one of the editor's fields has input focus. */
    var hasFocus: Boolean by mutableStateOf(false)
        private set

    /** The slash menu or `[[` picker open in the active block, or null (docs/editor.md). */
    var inlineMenu: InlineMenuState? by mutableStateOf(null)
        private set

    /** The pages the `[[` picker offers; set by the UI from the page tree. */
    var linkCandidates: List<LinkablePage> by mutableStateOf(emptyList())

    /** Pages opened recently in this session, most recent first (the `[[` picker lists them first). */
    var recentPageIds: List<PageId> = emptyList()

    /** The workspace's tags the tag menu offers; loaded each time it opens (docs/editor.md §12). */
    private var tagCandidates: List<WorkspaceTag> by mutableStateOf(emptyList())
    private var tagCandidatesJob: Job? = null

    private var blockFieldFocused = false
    private var selectionFieldFocused = false

    /**
     * Title typed and not yet emitted (docs/operations.md §3, like [pendingTyping]): as a `page.titleDelta` from
     * [titleReplica], or as a `page.rename` without one. [titleBefore]: the stored title when the typing began.
     */
    private class PendingTitle(val firstKeystrokeMillis: Long, var lastKeystrokeMillis: Long, val titleBefore: String?)

    private var pendingTitle: PendingTitle? = null
    private var titleDebounceJob: Job? = null

    /**
     * The title's text CRDT replica (docs/rtc-r5.md §6), or null: before the store's page row was read, when it can't be
     * (a type's description, a store without rows), or after the editor wrote the title outside it (an undo, a rename)
     * until the next reload, which reads the store once it has caught up. Without one the title is typed as before live
     * titles (one `page.rename`, which the writer turns into a delta of this device, docs/rtc.md §2.4).
     */
    private var titleReplica: TitleReplica? = null

    /** The last character of the title this editor emitted: a stored state without it hasn't caught up. */
    private var lastEmittedTitleId: CharId? = null

    /** The title's state as last read from the store (the caret follows its characters when no replica holds typing). */
    private var loadedTitleState: BlockText? = null

    /** For tests (MultiEditorFuzzTest, PageEditorStateTest): what the title replica shows, with ids; null without one. */
    internal val titleReplicaShownForTests: BlockText? get() = titleReplica?.shown

    /** For tests: remote title edits are held back (an IME composition in the title). */
    internal val titleHoldsBackForTests: Boolean get() = titleReplica?.heldBack != null

    /** What [titleField] showed when the editor last looked (to tell typing from the editor's own updates). */
    private var observedTitleText: String = titleField.text.toString()

    /** The latest stored title the UI passed in ([onStoredTitle]). */
    private var latestStoredTitle: String? = null

    /** Latest layout of [titleField] (for ↑/↓ between the title and the first block). */
    private var titleLayout: TextLayoutResult? = null

    /** The block a never-saved draft stands for: created in the store on its first edit. */
    private var draftBlockId: BlockId? = if (initialBlocks.isEmpty()) blocks.single().id else null

    /** Latest layout of the active field and the block it belongs to (a new field has none for a frame). */
    private var fieldLayout: TextLayoutResult? = null
    private var fieldLayoutBlockId: BlockId? = null

    /** Raw offsets ↔ the field's layout (hidden list indentation, inline formula chips). */
    private var fieldMap: OffsetMap = OffsetMap.identity(0)
    private var pendingHorizontalPlacement: CaretPlacement.AtHorizontalPosition? = null

    /** What the field showed when the editor last looked (to tell typing from caret moves). */
    private var observedBlockId: BlockId? = null
    private var observedText: String = ""
    private var observedSelection: FieldRange = FieldRange.Zero

    /** Text typed in one block and not yet emitted as an operation (docs/operations.md §3). */
    private class PendingTyping(
        val blockId: BlockId,
        /** The block's text before the first keystroke: if typing ends where it began, nothing is emitted. */
        val textBefore: String,
        val caretBefore: Caret,
        val firstKeystrokeMillis: Long,
        var lastKeystrokeMillis: Long,
    )

    private var pendingTyping: PendingTyping? = null

    /** The last edit typed into a block since its undo group began; null once the group is broken ([TypingStep]). */
    private var lastTypingStep: TypingStep? = null
    private var debounceJob: Job? = null

    /**
     * The active block's in-memory text CRDT replica (docs/rtc.md §4.3). Typing becomes CRDT ops at once; the debounce
     * only decides when [unemitted] is written. Remote edits are integrated into it and patched into the field.
     */
    private class TextReplica(
        val blockId: BlockId,
        /** Exactly what [blockField] shows, with character ids. */
        var shown: BlockText,
        /** [shown] plus remote edits held back while an IME composition lasts; null when nothing is held back. */
        var heldBack: BlockText?,
        /** Text version of the stored block this replica was last brought up to. */
        var baseVersion: Long,
        /** The stored text [unemitted] was made on (to redo it as a diff if its ids cannot be integrated). */
        var confirmedText: String,
        /** Local edits not emitted yet, in order. Always part of [shown] (and [heldBack]): a clock is never reused. */
        var unemitted: TextDelta,
    )

    /**
     * Null when no replica matches what the field shows (no active block, or the store has not caught up with a
     * command or a full-text write yet): typing is then written as full text, as before RTC, until the next reload.
     */
    private var replica: TextReplica? = null

    /** For invariant tests (MultiEditorFuzzTest): what the active block's replica shows, with ids; null without one. */
    internal val replicaShownForTests: BlockText? get() = replica?.takeIf { it.blockId == activeBlockId }?.shown

    /** For invariant tests: remote edits are held back (an IME composition, or not released yet). */
    internal val replicaHoldsBackForTests: Boolean get() = replica?.heldBack != null

    /** One user edit of [blockField] as the field reported it: its [original] text and its changes, in order. */
    private class FieldEdit(val original: String, val hunks: List<RemoteTextPatch.Hunk>) {
        companion object {
            /** [text] with [edits] applied, or null when one of them was made on another text. */
            fun leadFrom(text: String, edits: List<FieldEdit>): String? {
                if (edits.isEmpty()) return null
                var current = text
                for (edit in edits) {
                    if (edit.original != current) return null
                    for (hunk in edit.hunks.asReversed()) {
                        if (hunk.start > hunk.end || hunk.end > current.length) return null
                        current = current.replaceRange(hunk.start, hunk.end, hunk.text)
                    }
                }
                return current
            }
        }
    }

    /** User edits of [blockField] since the last [syncFromField] (see [blockInputTransformation]). */
    private val fieldEdits = ArrayList<FieldEdit>()

    /**
     * Blocks this editor changed since [blocks] was last read from the store (every submit names its blocks): their
     * entries in [blocks] are local copies whose text state may lack this device's newest clocks, so no replica is
     * built on them until the next reload. [allBlocksUnloaded]: the same for every block (an undo or redo, a change
     * whose blocks are not known here).
     */
    private val unloadedBlocks = HashSet<BlockId>()
    private var allBlocksUnloaded = false

    /**
     * Per block, the last character this editor emitted: a stored state without it (not caught up yet) would hand out
     * this device's clocks again, so no replica is built on it.
     */
    private val lastEmittedIds = HashMap<BlockId, CharId>()
    private var anchorReload: Job? = null

    /**
     * Bumped by every local change that is not in the store yet when it happens (commands, emitted text); a reload
     * that started before one must read again. Typing is not counted: [reloadFromStore] keeps pending text anyway.
     */
    private var localRevision = 0L

    private val historyMutex = Mutex()
    private val pipeline = OperationPipeline()
    private val fieldInputs = Channel<FieldInput>(Channel.UNLIMITED)

    /** Edits that arrived as field input and run as commands, in order (see [blockInputTransformation]). */
    private sealed interface FieldInput {
        data class ReplaceSelection(val text: String) : FieldInput

        data object Enter : FieldInput

        data class Paste(val text: String) : FieldInput

        /** Enter from a soft keyboard in the title. */
        data object TitleEnter : FieldInput
    }

    init {
        scope.launch { for (input in fieldInputs) handleFieldInput(input) }
    }

    // region Derived state for rendering

    private val selectionBoundsState = derivedStateOf {
        val selection = multiSelection ?: return@derivedStateOf null
        val currentBlocks = blocks
        val anchorIndex = currentBlocks.indexOfFirst { it.id == selection.anchor.blockId }
        val focusIndex = currentBlocks.indexOfFirst { it.id == selection.focus.blockId }
        if (anchorIndex < 0 || focusIndex < 0) return@derivedStateOf null
        val anchorFirst = anchorIndex < focusIndex || (anchorIndex == focusIndex && selection.anchor.offset <= selection.focus.offset)
        val (start, startIndex) = if (anchorFirst) selection.anchor to anchorIndex else selection.focus to focusIndex
        val (end, endIndex) = if (anchorFirst) selection.focus to focusIndex else selection.anchor to anchorIndex
        SelectionBounds(startIndex, start.offset, endIndex, end.offset)
    }

    /** [multiSelection] in document order. */
    val selectionBounds: SelectionBounds? get() = selectionBoundsState.value

    private val displayNumbersState = derivedStateOf(structuralEqualityPolicy()) {
        ListNumbering.displayNumbers(blocks.map { BlockSyntax.of(it.text) })
    }

    /** The number shown in front of each numbered list item, by block index (ListNumbering). */
    val displayNumbers: List<Int> get() = displayNumbersState.value

    private val inlineMenuEntriesState = derivedStateOf {
        val menu = inlineMenu ?: return@derivedStateOf emptyList()
        when (menu.type) {
            InlineMenuType.Slash -> slashEntries(menu.query)
            InlineMenuType.PageLink -> PagePicker.entries(linkCandidates, menu.query, pageId, recentPageIds)
            InlineMenuType.Tag -> TagSuggestions.entries(tagCandidates, menu.query)
        }.let { entries -> if (isTypeDescription) entries.filterNot(::createsSubpage) else entries }
    }

    /** The slash commands matching [query] that this page offers. */
    private fun slashEntries(query: String): List<InlineMenuEntry> = slashMatches(query).filter { entry ->
        when {
            entry !is InlineMenuEntry.AppCommand -> true
            entry.command == AppSlashCommand.File -> takesFiles
            // Inside an embed (docs/embeds.md §5 A): images and databases show there as a pointer to the source
            // (v1), so they aren't inserted there; `/embed` is, through the host page's embeds (cycles refused).
            entry.command == AppSlashCommand.Image -> images != null && embedEdge == null
            // A canvas is a subpage of this page: not from inside an embed (that would be the source's).
            entry.command == AppSlashCommand.Canvas -> embedEdge == null
            entry.command == AppSlashCommand.Embed -> (embeds ?: embedEdge?.hostEmbeds)?.canCreateEmbeds == true
            // Inside an embed a comment is the source page's (§6.1): its own route, not this one.
            entry.command == AppSlashCommand.Comment -> canComment && embedEdge == null
            else -> !entry.command.needsDatabases || (databases != null && embedEdge == null)
        }
    }

    /** `/file text` goes on searching files: only File matches it. */
    private fun slashMatches(query: String): List<InlineMenuEntry> =
        if (takesFiles && AppSlashMenu.fileSearchIn(query) != null) listOf(InlineMenuEntry.AppCommand(AppSlashCommand.File)) else AppSlashMenu.entries(query)

    /**
     * The docked bar's + menu (docs/ui-formatting-bar.md "Insert"): the slash commands matching [query]; with nothing
     * typed, what is inserted comes first (the block kinds are in "Turn into" too).
     */
    fun insertMenuEntries(query: String): List<InlineMenuEntry> {
        val offered = slashEntries(query).let { entries -> if (isTypeDescription) entries.filterNot(::createsSubpage) else entries }
        return if (query.isBlank()) offered.sortedBy { it.slashGroup != SlashCommandGroup.Insert } else offered
    }

    /** Whether + can insert here: a block is being edited, and it isn't code or math (`/` opens nothing there either). */
    val canInsert: Boolean
        get() = !readOnly && activeBlockId?.let { blocks.getOrNull(indexOf(it)) }?.let { !BlockSyntax.of(it.text).kind.isFenced } == true

    /** `/page`, `/canvas` and "Create page": not offered on a type's description ([isTypeDescription]). */
    private fun createsSubpage(entry: InlineMenuEntry): Boolean =
        entry is InlineMenuEntry.CreatePage || (entry is InlineMenuEntry.Command && entry.command == SlashCommand.Page) ||
            (entry is InlineMenuEntry.AppCommand && entry.command == AppSlashCommand.Canvas)

    /** The entries of [inlineMenu] in display order ([InlineMenuState.highlighted] indexes them). */
    val inlineMenuEntries: List<InlineMenuEntry> get() = inlineMenuEntriesState.value

    /** Whether [inlineMenu] is on screen (and takes ↑/↓/Esc): a tag menu with no entries is not shown. */
    val isInlineMenuShown: Boolean
        get() {
            val menu = inlineMenu ?: return false
            return menu.type != InlineMenuType.Tag || inlineMenuEntries.isNotEmpty()
        }

    /** The selected raw range of block [blockIndex] under [multiSelection], or null. */
    fun selectedRawRange(blockIndex: Int): TextRange? {
        val bounds = selectionBounds ?: return null
        if (blockIndex !in bounds.startIndex..bounds.endIndex) return null
        val text = blocks.getOrNull(blockIndex)?.text ?: return null
        val start = if (blockIndex == bounds.startIndex) bounds.startOffset else 0
        val end = if (blockIndex == bounds.endIndex) bounds.endOffset else text.length
        return TextRange(start.coerceIn(0, text.length), end.coerceIn(start.coerceIn(0, text.length), text.length))
    }

    fun titleOf(pageId: PageId): String? = pageTitle(pageId)

    fun indexOf(blockId: BlockId): Int = blocks.indexOfFirst { it.id == blockId }

    /** True for a block that exists only in the editor so far (an empty page's first block). */
    fun isDraft(blockId: BlockId): Boolean = blockId == draftBlockId

    // endregion

    // region Activation and the active field

    /** The caret in the active block, or the focus end of a cross-block selection. */
    val caret: Caret?
        get() {
            activeBlockId?.let { return Caret(it, blockField.selection.start) }
            return multiSelection?.focus
        }

    /** Starts editing [blockId] with the caret at [placement]. Leaving another block emits its pending text first. */
    fun activate(blockId: BlockId, placement: CaretPlacement) {
        syncFromField()
        val index = indexOf(blockId)
        if (index < 0) return
        // The caret comes back to this page: an embed it was in stops editing its source (docs/embeds.md §5 A).
        embeds?.stopEditing()
        // A database block is atomic (databases.md D1.1, `BlockSyntax.isDatabase`): it never becomes a text field.
        // A table too (docs/ui-tables.md): it is edited cell by cell (the keyboard enters it with [tableFocusRequest]).
        if (isAtomicBlock(blocks[index].text) || isTableBlock(blocks[index].text)) {
            deactivate()
            return
        }
        // An image too (docs/images.md): it is selected as a whole (the caret never goes into its Markdown).
        if (isImageBlock(blocks[index].text)) {
            selectImage(blockId)
            return
        }
        selectedImageId = null
        if (activeBlockId != blockId) leaveTypingGroup()
        closeInlineMenu()
        multiSelection = null
        val text = blocks[index].text
        activeBlockId = blockId
        val selection = when (placement) {
            is CaretPlacement.AtOffset -> FieldRange(placement.offset.coerceIn(0, text.length), placement.selectionEnd.coerceIn(0, text.length))
            is CaretPlacement.AtHorizontalPosition -> FieldRange(if (placement.line == VerticalEdge.FirstLine) 0 else text.length)
        }
        pendingHorizontalPlacement = placement as? CaretPlacement.AtHorizontalPosition
        setFieldContent(text, selection)
        // The replica remote edits are integrated into, from now on (docs/rtc.md §4.3).
        replicaFor(blockId, text)
        if (fieldLayoutBlockId != blockId) fieldLayout = null
        blockField.undoState.clearHistory()
        focusTarget?.focusBlockField()
        scrollRequest++
    }

    /** Selects raw `[start, end)` in the active block if it is still [blockId] (a double-click's word, §4). */
    fun selectInActiveBlock(blockId: BlockId, start: Int, end: Int) {
        if (activeBlockId != blockId) return
        setFieldContent(blockField.text.toString(), FieldRange(start, end))
    }

    /**
     * The part of [blockField] the caret may be in ([caretRangeOf]): a code block's code between its hidden fences
     * (docs/editor.md §1, "Code block header"), a quote or callout block's text after its hidden `> ` prefix (a callout
     * header's title), else the whole text. Block-edge keys (Backspace at the start, ← at the start…) use it.
     */
    private fun fieldEditableRange(): TextRange =
        caretRangeOf(blockField.text.toString()) ?: TextRange(0, blockField.text.length)

    /**
     * The code block header's language field: writes [language] as the info string of the active code block
     * [blockId]'s opening fence (line breaks and backticks dropped, they would end or break the fence), as typing.
     */
    fun setCodeLanguage(blockId: BlockId, language: String) {
        if (readOnly) return
        if (activeBlockId != blockId) return
        val text = blockField.text.toString()
        val lineEnd = text.indexOf('\n')
        if (!text.startsWith(BlockSyntax.FENCE) || lineEnd < 0) return
        val cleaned = language.filter { it != '\n' && it != '`' }
        if (text.substring(BlockSyntax.FENCE.length, lineEnd) == cleaned) return
        blockField.edit { replace(BlockSyntax.FENCE.length, lineEnd, cleaned) }
        syncFromField()
    }

    /** Stops editing: the active block shows formatted again. */
    fun deactivate() {
        syncFromField()
        closeInlineMenu()
        leaveTypingGroup()
        activeBlockId = null
        replica = null
        multiSelection = null
    }

    /**
     * Called with each layout of the active field; resolves a pending ↑/↓ placement. [map]: raw offsets ↔ the layout
     * (the editor's output transformation hides list indentation and shows inline formulas as chips).
     */
    internal fun onFieldLayout(blockId: BlockId, layout: TextLayoutResult, map: OffsetMap = OffsetMap.identity(layout.layoutInput.text.length)) {
        if (blockId != activeBlockId) return
        fieldLayout = layout
        fieldLayoutBlockId = blockId
        fieldMap = map
        val placement = pendingHorizontalPlacement ?: return
        pendingHorizontalPlacement = null
        val line = if (placement.line == VerticalEdge.FirstLine) 0 else layout.lineCount - 1
        val lineMiddle = (layout.getLineTop(line) + layout.getLineBottom(line)) / 2
        val offset = map.toSource(layout.getOffsetForPosition(Offset(placement.x, lineMiddle)))
        setFieldContent(blockField.text.toString(), FieldRange(offset))
    }

    /** A raw offset of the active field in its layout's coordinates. */
    private fun layoutOffset(rawOffset: Int, layout: TextLayoutResult): Int =
        fieldMap.toOutput(rawOffset).coerceIn(0, layout.layoutInput.text.length)

    /** True while a block field has focus (the one for [activeBlockId], or the one it replaces). */
    val isBlockFieldFocused: Boolean get() = blockFieldFocused

    fun onBlockFieldFocusChanged(focused: Boolean) {
        blockFieldFocused = focused
        // Keys typed since the click that activated the block (TypingHold) go to the field now.
        if (focused) TypingHold.release()
        onFieldFocusChanged(focused)
    }

    fun onSelectionFieldFocusChanged(focused: Boolean) {
        selectionFieldFocused = focused
        onFieldFocusChanged(focused)
    }

    private fun onFieldFocusChanged(focused: Boolean) {
        if (focused) {
            hasFocus = true
            onFocused()
            return
        }
        // Moving to the next block recreates the field (focus moves within a frame): only a real blur counts.
        scope.launch {
            delay(BLUR_GRACE_MILLIS)
            if (!blockFieldFocused && !selectionFieldFocused && !titleFocused) {
                hasFocus = false
                // The `{=` code field or the `/link-property` picker took focus: the typed trigger stays unwritten.
                if (formulaEdit != null || linkPropertyAt != null || dateChipEdit != null || filePicker != null) return@launch
                syncFromField()
                closeInlineMenu()
                leaveTypingGroup()
            }
        }
    }

    /**
     * Picks up what the user changed in [blockField] (called by the UI on every change, and by each command first):
     * a text change is typing (debounced); a caret move without typing ends the typing group.
     *
     * [fieldChanged]: called for a change of the field itself (the UI, a reload). Remote edits held back during an IME
     * composition stay held back while it lasts (docs/rtc.md §4.3); any other caller (a command) writes them into the
     * field first, ending the composition.
     */
    fun syncFromField(fieldChanged: Boolean = false) {
        val edits = fieldEdits.toList()
        fieldEdits.clear()
        val blockId = activeBlockId ?: return
        val index = indexOf(blockId)
        if (index < 0) return
        var text = blockField.text.toString()
        var selection = blockField.selection
        val block = blocks[index]
        // Typing into a callout's title keeps the block a header (the input transformation does it for the field's own
        // input; this catches every other edit of the field).
        Callouts.titleFix(block.text, text)?.let { fix ->
            text = fix.applyTo(text)
            selection = FieldRange(fix.moved(selection.start), fix.moved(selection.end))
            val fixedSelection = selection
            blockField.edit {
                replace(fix.start, fix.end, fix.inserted)
                this.selection = fixedSelection
            }
        }
        // The caret never stops inside a chip, a selection takes whole chips (docs/editor.md §13).
        // A selection across rendered inline math takes it whole (ui-math.md).
        val snapped = snapToChips(text, selection).let { chipSnapped ->
            if (chipSnapped.collapsed || !text.contains('$')) return@let chipSnapped
            val (start, end) = InlineMath.snapSelection(text, chipSnapped.start, chipSnapped.end)
            FieldRange(start, end)
        }.let { chipSnapped ->
            // A code block's hidden fences (docs/editor.md §1, "Code block header"): the caret stays in the code.
            val code = caretRangeOf(text) ?: return@let chipSnapped
            FieldRange(chipSnapped.start.coerceIn(code.start, code.end), chipSnapped.end.coerceIn(code.start, code.end))
        }.let { onCodePoints(text, it) }
        if (snapped != selection) {
            blockField.edit { this.selection = snapped }
            selection = snapped
        }
        if (text != block.text) {
            val now = nowMillis()
            // A word after a typed space, Ctrl+Backspace or a deleted selection after typing, and typing after such a
            // delete each start a new undo step, as in other editors ([TypingStep]).
            val (step, startsNewStep) = TypingStep.of(blockId, block.text, text, lastTypingStep)
            if (startsNewStep) {
                emitPending()
                pipeline.breakTypingGroup()
            }
            lastTypingStep = step
            val pending = pendingTyping
            if (pending == null || pending.blockId != blockId) {
                if (pending != null) emitPending()
                recordTyping(blockId, before = block.text, after = text, edits = edits)
                val caretBefore = Caret(blockId, if (observedBlockId == blockId) observedSelection.min else selection.min)
                pendingTyping = PendingTyping(blockId, block.text, caretBefore, now, now)
            } else {
                recordTyping(blockId, before = block.text, after = text, edits = edits)
                pending.lastKeystrokeMillis = now
            }
            blocks = blocks.replacing(index, block.copy(text = text))
            // `[[` and `{=` typed with "Close brackets and quotes": the trigger reads as typed without the dropped closer.
            val triggerBefore = triggerTextFix?.takeIf { it.first == text }?.second ?: block.text
            triggerTextFix = null
            trackInlineMenu(blockId, before = triggerBefore, after = text, selection = selection)
            if (inlineMenu == null && formulaEdit == null && selection.collapsed) openFormulaField(blockId, before = triggerBefore, after = text, caret = selection.start)
            restartDebounce()
            updateHistoryFlags()
        } else if (observedBlockId == blockId && selection != observedSelection) {
            // The caret moved without typing (click, arrows): the next typing starts a new undo group.
            closeInlineMenu()
            if (pendingTyping != null) emitPending()
            pipeline.breakTypingGroup()
        }
        observedBlockId = blockId
        // What the field shows now: a tag that just ended (trackInlineMenu) took its `#word` out of the field already.
        observedText = blockField.text.toString()
        observedSelection = blockField.selection
        if (replica?.heldBack != null && (!fieldChanged || blockField.composition == null)) releaseHeldBack()
    }

    /**
     * [selection] with no end inside a surrogate pair of [text] (moved to the pair's start): a caret restored by number
     * (undo, a command's result) after other edits shifted the text could land between the halves of an emoji, and the
     * next Enter or typing would cut it in half (docs/rtc.md §2.3, "Surrogates"; found by MultiEditorFuzzTest).
     */
    private fun onCodePoints(text: String, selection: FieldRange): FieldRange {
        val start = if (Surrogates.splitsPair(text, selection.start)) selection.start - 1 else selection.start
        val end = if (Surrogates.splitsPair(text, selection.end)) selection.end - 1 else selection.end
        return if (start == selection.start && end == selection.end) selection else FieldRange(start, end)
    }

    private fun setFieldContent(text: String, selection: FieldRange) {
        // In a code block the caret stays between the hidden fences (docs/editor.md §1, "Code block header").
        val editable = caretRangeOf(text) ?: TextRange(0, text.length)
        val clamped = onCodePoints(text, FieldRange(selection.start.coerceIn(editable.start, editable.end), selection.end.coerceIn(editable.start, editable.end)))
        if (blockField.text.toString() != text || blockField.selection != clamped) {
            blockField.edit {
                if (asCharSequence().toString() != text) replace(0, length, text)
                this.selection = clamped
            }
        }
        observedBlockId = activeBlockId
        observedText = text
        observedSelection = clamped
    }

    /** The active block's text changed by a command: show it in the field, keeping the caret where it was if possible. */
    private fun refreshActiveField(caret: Caret? = null) {
        val blockId = activeBlockId ?: return
        val block = blocks.firstOrNull { it.id == blockId } ?: return
        val selection = if (caret != null && caret.blockId == blockId) FieldRange(caret.offset) else blockField.selection
        setFieldContent(block.text, selection)
    }

    // endregion

    // region The active block's text CRDT replica (docs/rtc.md §4.3)

    /**
     * The replica of [blockId] if it shows [localText] (the block's text in [blocks]), else a new one on the block's
     * stored state if that is safe now. Null otherwise: typed text the store does not have yet, or a state that has
     * not caught up (a reload is scheduled, which builds the replica on the store once it has).
     */
    private fun replicaFor(blockId: BlockId, localText: String): TextReplica? {
        replica?.let { current ->
            if (current.blockId == blockId && current.shown.text == localText) return current
            // Changed outside typing (a command) or another block: the next edits need a state that has that change.
            replica = null
        }
        if (pendingTyping?.blockId == blockId) {
            scheduleAnchorReload()
            return null
        }
        val block = blocks.firstOrNull { it.id == blockId }?.takeIf { it.text == localText } ?: return null
        if (allBlocksUnloaded || blockId in unloadedBlocks) {
            // [blocks] holds a local copy, not the store's row: its state may lack this device's newest clocks.
            scheduleAnchorReload()
            return null
        }
        val state = BlockTextSource.stateOf(block) ?: return null
        if (state.text != localText || lastEmittedIds[blockId]?.let(state::contains) == false) {
            scheduleAnchorReload()
            return null
        }
        return TextReplica(blockId, state, null, block.textVersion, localText, TextDelta(state.seedVersion)).also { replica = it }
    }

    /**
     * Typing changed [blockId] from [before] to [after]: the edit becomes CRDT ops of this device at once, from the
     * field's own change list when [edits] lead exactly from [before] to [after] (user input), else as a diff (a
     * programmatic replacement of the field).
     */
    private fun recordTyping(blockId: BlockId, before: String, after: String, edits: List<FieldEdit>) {
        val current = replicaFor(blockId, before) ?: return
        val held = current.heldBack
        if (held != null && held.seedVersion != current.shown.seedVersion) {
            // The block was reset (docs/rtc-r5.md §3.5) while an IME composed: ops on the shown, older epoch could never be
            // written. The old rule takes over: no replica, the typed text is written as full text, re-diffed by the writer.
            replica = null
            scheduleAnchorReload()
            return
        }
        val delta = if (FieldEdit.leadFrom(before, edits) == after) {
            var fromEdits = TextDelta(current.shown.seedVersion)
            for (edit in edits) {
                // Back to front, so earlier hunks' offsets (in the edit's original text) stay valid. Whole code points.
                for (hunk in CodePointHunks.of(edit.original, edit.hunks).asReversed()) {
                    if (hunk.end > hunk.start) fromEdits += current.shown.delete(hunk.start, hunk.end - hunk.start)
                    if (hunk.text.isNotEmpty()) fromEdits += current.shown.insert(store.deviceId, hunk.start, hunk.text, store.textClocks, afterVisible = true)
                }
            }
            fromEdits
        } else {
            typingDiff(current.shown, before, after)
        }
        if (held != null && held.applyDelta(delta) !is TextDeltaResult.Applied) {
            // Never for states of one block; the next reload brings the held-back edits again.
            current.heldBack = null
            scheduleAnchorReload()
        }
        current.unemitted += delta
    }

    /**
     * [before] → [after] without a change list (a programmatic replacement, an input path that reports none) as ops on
     * [shown]. A pure insertion or deletion can sit at several places when its neighbours repeat (two equal combining
     * marks, "aa"): the caret picks the place ([MinimalFieldChanges], as for titles), in whole code points. A plain diff
     * kept the first of two equal characters and deleted one the user never touched (the editor fuzz: replacing
     * "ñ**ñ" by "n" with decomposed ñ deleted the second tilde and kept the first). Anything else: the diff.
     */
    private fun typingDiff(shown: BlockText, before: String, after: String): TextDelta {
        val caret = blockField.selection.takeIf { it.collapsed && blockField.text.length == after.length }?.start
        val hunk = MinimalFieldChanges.narrow(before, RemoteTextPatch.Hunk(0, before.length, after), caret)
        if (caret == null || (hunk.start != hunk.end && hunk.text.isNotEmpty())) {
            return shown.diffToDelta(after, store.deviceId, clocks = store.textClocks, afterVisible = true)
        }
        var delta = TextDelta(shown.seedVersion)
        for (whole in CodePointHunks.of(before, listOf(hunk)).asReversed()) {
            if (whole.end > whole.start) delta += shown.delete(whole.start, whole.end - whole.start)
            if (whole.text.isNotEmpty()) delta += shown.insert(store.deviceId, whole.start, whole.text, store.textClocks, afterVisible = true)
        }
        return delta
    }

    /** Reloads once the store has caught up, which builds the active block's replica on its state. */
    private fun scheduleAnchorReload() {
        if (anchorReload?.isActive == true) return
        anchorReload = scope.launch { reloadFromStore() }
    }

    /**
     * Brings the active block up to [storedBlock] (after a reload): the store's state with the unemitted local edits
     * integrated on top, patched into the field (or held back while an IME composition lasts). Returns the block as
     * the editor now shows it, or null when typed text cannot be integrated (the old rule then applies: the local text
     * stays, on the version it was typed on, and is written as full text).
     */
    private fun followStore(storedBlock: Block): Block? {
        val blockId = storedBlock.id
        val localText = blocks.firstOrNull { it.id == blockId }?.text ?: return null
        val current = replica?.takeIf { it.blockId == blockId && it.shown.text == localText }
        val pending = pendingTyping?.takeIf { it.blockId == blockId }
        replica = null
        // Unreadable (never expected): no replica; typing is written as full text, as before RTC.
        var fresh = BlockTextSource.stateOf(storedBlock) ?: return null
        val unemitted: TextDelta
        val integrated = current != null && (current.unemitted.isEmpty || fresh.applyDelta(current.unemitted) is TextDeltaResult.Applied)
        // docs/rtc-r5.md §5.5: a move (someone's Enter or merge, relayed or from the feed) took characters the unemitted
        // ops name out of this block, or brought others in: the ops are anchored on what the block holds now (typed text
        // kept, nothing deleted that the user didn't), instead of the full-text rule overwriting the moved text.
        val anchored = if (!integrated && current != null && current.unemitted.seed == fresh.seedVersion) {
            io.hiki.core.text.TextRouting.anchoredIn(current.unemitted, fresh).takeIf { candidate ->
                fresh.copy().applyDelta(candidate) is TextDeltaResult.Applied
            }?.also { fresh.applyDelta(it) }
        } else {
            null
        }
        if (integrated) {
            // Nothing typed: the next ops start on the stored state's seed (an epoch reset changes it, docs/rtc-r5.md §3.1).
            unemitted = if (current!!.unemitted.isEmpty) TextDelta(fresh.seedVersion) else current.unemitted
        } else if (anchored != null) {
            unemitted = anchored
        } else {
            // No ids to integrate (typing before the store caught up) or they are lost: redo the local edits as a
            // diff if they were made on the stored text; with no local edits, simply follow the store.
            val madeOn = current?.confirmedText ?: pending?.textBefore
            if (madeOn != null && madeOn != storedBlock.text) return null
            fresh = BlockTextSource.stateOf(storedBlock) ?: return null
            if (lastEmittedIds[blockId]?.let(fresh::contains) == false) lastEmittedIds.remove(blockId)
            unemitted = if (madeOn == null || fresh.text == localText) TextDelta(fresh.seedVersion) else fresh.diffToDelta(localText, store.deviceId, clocks = store.textClocks, afterVisible = true)
        }
        val next = TextReplica(blockId, fresh, null, storedBlock.textVersion, storedBlock.text, unemitted)
        // What the field shows, with ids: the replica's, or (nothing typed into the block yet, so no replica) the
        // block's last loaded state, so the caret still follows its characters instead of keeping its number.
        val shownBefore = current?.shown ?: if (pending == null && blockField.text.toString() == localText) {
            blocks.firstOrNull { it.id == blockId }?.let(BlockTextSource::stateOf)?.takeIf { it.text == localText }
        } else {
            null
        }
        if (shownBefore != null && fresh.text != shownBefore.text) {
            if (blockField.composition != null) {
                // Any programmatic edit would end the composition (spike R0): the field waits for it to end.
                next.shown = shownBefore
                next.heldBack = fresh
            } else {
                patchField(shownBefore, fresh)
            }
        }
        replica = next
        return storedBlock.copy(text = next.shown.text)
    }

    /** Writes the remote edits held back during an IME composition into the field (it ended, or a command needs them). */
    private fun releaseHeldBack() {
        val current = replica ?: return
        val held = current.heldBack ?: return
        current.heldBack = null
        val index = indexOf(current.blockId)
        if (index < 0 || current.blockId != activeBlockId || blockField.text.toString() != current.shown.text) {
            replica = null
            scheduleAnchorReload()
            return
        }
        patchField(current.shown, held)
        current.shown = held
        blocks = blocks.replacing(index, blocks[index].copy(text = held.text))
        revalidateInlineMenu()
    }

    /**
     * Shows [to] in [blockField], which shows [from]: minimal replaces back to front in one edit, the selection set
     * from character ids (Compose's own adjustment would push a caret right on an insert exactly at it and drop the
     * selection's direction).
     */
    private fun patchField(from: BlockText, to: BlockText) {
        val text = to.text
        val hunks = if (blockField.text.toString() == from.text) RemoteTextPatch.hunks(from, to) else listOf(RemoteTextPatch.Hunk(0, blockField.text.length, text))
        val mapped = RemoteTextPatch.mapSelection(from, to, blockField.selection)
        // In a code block the caret stays between the hidden fences (docs/editor.md §1, "Code block header").
        val editable = caretRangeOf(text) ?: TextRange(0, text.length)
        val selection = FieldRange(mapped.start.coerceIn(editable.start, editable.end), mapped.end.coerceIn(editable.start, editable.end))
        blockField.edit {
            for (hunk in hunks.asReversed()) replace(hunk.start, hunk.end, hunk.text)
            this.selection = selection
        }
        // Someone else's edit is not the field's to undo (Hiki's undo is the real one).
        blockField.undoState.clearHistory()
        observedBlockId = activeBlockId
        observedText = text
        observedSelection = selection
    }

    // endregion

    // region Input from the fields

    /**
     * Input transformation of [blockField]. Ordinary typing passes through ([syncFromField] picks it up). A single
     * inserted line break (Enter from a soft keyboard) and pasted text that holds several blocks are reverted and run
     * as commands instead, after the field's own edit (soft-keyboard Enter and paste arrive as inserted text).
     */
    val blockInputTransformation: InputTransformation = InputTransformation {
        if (changes.changeCount == 0) return@InputTransformation
        // Read only: no text change gets in by any path (keys, IME, paste, cut, the web's input).
        if (readOnly) {
            revertAllChanges()
            return@InputTransformation
        }
        // First: everything below reads the keystroke where the user typed it (the web may place it at an older caret).
        StaleWebCaret.repair(this, composing = blockField.composition != null)
        transformBlockInput()
        keepCalloutTitle()
        // Last: the recorded change list includes what the transformations above changed.
        recordFieldEdit()
    }

    private fun TextFieldBuffer.transformBlockInput() {
        keepCodeFences()
        // Decided on what each change really changed: a platform keystroke arrives as a replace of the whole text
        // (docs/rtc.md §4.3), which would read as a paste of the whole block (pasted again: duplicated) and never as Enter.
        val narrowed = narrowedChanges()
        val inserted = narrowed.map { it.text }
        val isLineBreak = inserted.size == 1 && inserted[0] == "\n" && narrowed[0].start == narrowed[0].end
        if (isLineBreak) {
            revertAllChanges()
            fieldInputs.trySend(FieldInput.Enter)
            return
        }
        if (openMathByTyping()) return
        if (keepMathBody()) return
        val activeKind = activeBlockId?.let { id -> blocks.firstOrNull { it.id == id } }?.let { BlockSyntax.of(it.text).kind }
        // One typed character, decided on the narrowed change: the web delivers every keystroke as a replace of the whole
        // text (docs/rtc.md §4.3), which the field's own change list reports as one change over everything. Its offset is
        // the same in the original and the current text (nothing else changed before it).
        val typedAt = narrowed.singleOrNull()?.takeIf { it.start == it.end && it.text.length == 1 }?.start
        // Settings → Editing → Smart quotes and dashes: one typed quote outside code becomes a curly one, `--` an en dash.
        if (settings.smartQuotes && activeKind?.isFenced != true && typedAt != null) {
            val text = asCharSequence().toString()
            if (SmartQuotes.isDash(text, typedAt)) {
                replace(typedAt - 1, typedAt + 1, "–")
                return
            }
            val curly = SmartQuotes.replacementFor(text, typedAt)
            if (curly != null) {
                replace(typedAt, typedAt + 1, curly.toString())
                return
            }
        }
        // Settings → Editing → Close brackets and quotes ([AutoPairs]); not while an inline menu reads the typing.
        if (settings.autoPair && inlineMenu == null && formulaEdit == null) {
            if (typedAt != null && autoPair(activeKind, typedAt)) return
            if (deletesEmptyPair(narrowed)) return
        }
        // A URL pasted over selected text makes that text a link (docs/links.md; the approved mockup).
        // The narrowed change: a platform paste arrives as a replace of the whole text (docs/rtc.md §4.3).
        if (inserted.size == 1 && inserted[0].length > 1 && narrowed[0].end > narrowed[0].start && activeKind?.isFenced != true) {
            val url = EditorLinks.urlOf(inserted[0])
            val pastedOver = narrowed[0]
            val selected = originalText.substring(pastedOver.start, pastedOver.end)
            if (url != null && selected.isNotBlank() && EditorLinks.atomicRanges(selected).isEmpty() && !selected.contains('\n')) {
                // Done here, in the same edit, like any single-line paste (typing): handing it to a later command
                // raced with the field (the command ran against whatever the field held by then).
                val original = originalText.toString()
                val linked = EditorLinks.linkSelection(original, pastedOver.start, pastedOver.end, url = url)
                revertAllChanges()
                replace(0, length, linked.text)
                selection = androidx.compose.ui.text.TextRange(linked.caret)
                return
            }
        }
        // One copied block into an empty block: a paste of blocks too, so the "Paste as" menu can offer Embed (§1.3).
        val copiedBlock = inserted.singleOrNull()?.takeIf { pasted -> pasted.length > 1 && originalText.isBlank() && pasteAsCandidate(pasted) != null }
        if (copiedBlock != null && activeKind?.isFenced != true) {
            revertAllChanges()
            fieldInputs.trySend(FieldInput.Paste(copiedBlock))
            return
        }
        val pastedBlocks = inserted.firstOrNull { it.length > 1 && BlockEditing.containsBlockSeparator(it) }
        if (pastedBlocks != null && activeKind?.isFenced != true) {
            revertAllChanges()
            fieldInputs.trySend(FieldInput.Paste(pastedBlocks))
        }
    }

    /**
     * Keeps the field's exact change list of this user edit (typing, an IME update, a paste that stays in the block) for
     * [recordTyping]: a diff of the old and new text can't tell which of two equal neighbours the user typed next to.
     */
    private fun TextFieldBuffer.recordFieldEdit() {
        if (changes.changeCount == 0) return
        val current = asCharSequence()
        val original = originalText
        // The platform may report a keystroke as a replace of the whole text (web, desktop input methods): each change
        // is narrowed to what it really changed, or it would become a delta that deletes and re-inserts everything.
        val caretAfter = selection.takeIf { it.collapsed && changes.changeCount == 1 }?.start
        val hunks = (0 until changes.changeCount).map { change ->
            val originalRange = changes.getOriginalRange(change)
            val range = changes.getRange(change)
            val reported = RemoteTextPatch.Hunk(originalRange.min, originalRange.max, current.substring(range.min, range.max))
            MinimalFieldChanges.narrow(original, reported, caretAfter)
        }.sortedBy { it.start }
        fieldEdits += FieldEdit(original.toString(), hunks)
    }

    /**
     * A callout header's title is edited with its marker hidden: what is typed right after the marker gets the one space
     * that keeps the block a header, and a title emptied down to spaces loses them ([Callouts.titleFix]).
     */
    private fun TextFieldBuffer.keepCalloutTitle() {
        val fix = Callouts.titleFix(originalText.toString(), asCharSequence().toString()) ?: return
        val kept = selection
        replace(fix.start, fix.end, fix.inserted)
        selection = FieldRange(fix.moved(kept.start), fix.moved(kept.end))
    }

    /**
     * A code block's fences are hidden while it is edited (the header holds the language, docs/editor.md §1): input
     * never alters them, but typing must always work. The field maps an edit at the code's start or end (next to a
     * hidden fence, which is all of an empty code block) to a range that takes the hidden fence in — hardware keys and
     * the web's IME do — so each such edit is clamped to the code: its text goes in at the code's edge, the fence
     * stays. An edit that leaves both fences as they were (an IME rewriting the whole text) passes as it is; one that
     * only deletes fence characters becomes nothing. Clamped edits stay ordinary changes, so the rest of the
     * transformation (soft-keyboard Enter, pairs, smart quotes) reads them as typed.
     */
    private fun TextFieldBuffer.keepCodeFences() {
        val original = originalText.toString()
        val code = caretRangeOf(original) ?: return
        val current = asCharSequence().toString()
        // Each change as what it really changed: a platform edit arrives as a replace of the whole text (docs/rtc.md
        // §4.3, MinimalFieldChanges), which "touches" both fences; clamped as it is, the whole text went into the code.
        val edits = narrowedChanges()
        val touchesFence = edits.any { edit -> edit.start < code.start || edit.end > code.end }
        val prefix = original.substring(0, code.start)
        val suffix = original.substring(code.end)
        val fencesKept = current.length >= prefix.length + suffix.length && current.startsWith(prefix) && current.endsWith(suffix)
        if (touchesFence && !fencesKept) clampToCode(code, edits)
        // An empty code or math block (```` ```⏎``` ````, `$$⏎$$`) shares one line break between its fences: what is
        // typed into it gets a line of its own, or the closing fence would end up behind it and stop being one. (Not a
        // one-line math block `$$x$$`: its fences have no line breaks.)
        val syntax = BlockSyntax.of(original)
        val fence = syntax.kind.fence
        val closed = suffix.isNotEmpty() && !syntax.isSingleLineMathBlock && original.endsWith(fence)
        val now = asCharSequence()
        val fenceStart = now.length - fence.length
        if (closed && fenceStart > code.start && now.endsWith(fence) && now[fenceStart - 1] != '\n') {
            val kept = selection
            replace(fenceStart, fenceStart, "\n")
            selection = kept
        }
    }

    private fun TextFieldBuffer.clampToCode(code: TextRange, changed: List<RemoteTextPatch.Hunk>) {
        val edits = changed.map { hunk ->
            ClampedEdit(start = hunk.start.coerceIn(code.start, code.end), end = hunk.end.coerceIn(code.start, code.end), inserted = hunk.text)
        }
        revertAllChanges()
        // From the last edit back, so the earlier ones' offsets stay valid; the caret ends after the last one's text.
        var caret = -1
        for (edit in edits.sortedByDescending { it.start }) {
            replace(edit.start, edit.end, edit.inserted)
            caret = if (caret < 0) edit.start + edit.inserted.length else caret + edit.inserted.length - (edit.end - edit.start)
        }
        if (caret >= 0) selection = FieldRange(caret)
    }

    /**
     * A math block's body is edited without its `$$` fences (ui-math.md): a `$$` typed or pasted into it is dropped (not
     * doubled), and a one-line `$$x$$` that gets a line break or loses its LaTeX takes the fenced form
     * ([MathBlockBody.normalize]). Only the changed middle is replaced, the selection mapped. True if it changed the text.
     */
    /** `$$` then a typed character starts the math block like Enter, its fences hidden at once ([MathBlockBody.openByTyping]). */
    private fun TextFieldBuffer.openMathByTyping(): Boolean {
        val current = asCharSequence().toString()
        val opened = MathBlockBody.openByTyping(originalText.toString(), current) ?: return false
        replaceChangedMiddle(current, opened.text)
        selection = FieldRange(opened.selectionStart, opened.selectionEnd)
        return true
    }

    private fun TextFieldBuffer.keepMathBody(): Boolean {
        val current = asCharSequence().toString()
        val normalized = MathBlockBody.normalize(originalText.toString(), current, selection.start, selection.end) ?: return false
        replaceChangedMiddle(current, normalized.text)
        selection = FieldRange(normalized.selectionStart, normalized.selectionEnd)
        return true
    }

    /**
     * Turns [current] (this buffer's text) into [target] by replacing only what differs ([TextDiff], back to front). Not
     * one replace of the whole changed middle: `$$x` → `$$⏎x⏎$$` would delete the typed `x` and type a copy, and the
     * copy has new ids that no undo step of the typing names (undo left it behind; a redo put text typed after it in
     * front of it).
     */
    private fun TextFieldBuffer.replaceChangedMiddle(current: String, target: String) {
        for (hunk in TextDiff.hunks(current, target).asReversed()) {
            replace(hunk.start, hunk.start + hunk.deleteLength, hunk.insertText)
        }
    }

    /** An edit of [keepCodeFences], clamped to the code: `[start, end)` of the original text becomes [inserted]. */
    private class ClampedEdit(val start: Int, val end: Int, val inserted: String)

    /**
     * After [AutoPairs.Typing.DropCloser] (`[[`, `{=`): the field's text after that edit, and the text before it as if
     * the first character had brought no closer, so [syncFromField] reads the trigger as typed (a pure insertion).
     */
    private var triggerTextFix: Pair<String, String>? = null

    /**
     * "Close brackets and quotes" for the one character typed at [typedAt] (the narrowed change, so the web's whole-text
     * replaces count too; the offset is the same in the original and the current text); true if it changed the edit.
     */
    private fun TextFieldBuffer.autoPair(activeKind: BlockKind?, typedAt: Int): Boolean {
        val original = originalText.toString()
        val caret = typedAt
        val range = FieldRange(typedAt, typedAt + 1)
        val typed = asCharSequence()[range.start]
        val inCodeBlock = activeKind?.isFenced == true
        val context = AutoPairs.Context(
            inCodeBlock = inCodeBlock,
            smartQuotes = settings.smartQuotes,
            pageLinkMenu = settings.inlineMenus,
            formulaField = databases != null,
        )
        val insideInlineCode = typed == '"' && !inCodeBlock && SmartQuotes.isInsideOpaqueSyntax(asCharSequence().toString(), range.start)
        when (val action = AutoPairs.typing(original, caret, typed, context, insideInlineCode)) {
            AutoPairs.Typing.Plain -> return false
            is AutoPairs.Typing.Pair -> {
                replace(range.end, range.end, action.closer.toString())
                selection = FieldRange(range.end)
            }
            AutoPairs.Typing.TypeOver -> {
                replace(range.start, range.end, "")
                selection = FieldRange(range.start + 1)
            }
            AutoPairs.Typing.DropCloser -> {
                replace(range.end, range.end + 1, "")
                selection = FieldRange(range.end)
                triggerTextFix = asCharSequence().toString() to original.removeRange(caret, caret + 1)
            }
        }
        return true
    }

    /**
     * Backspace right after an opener whose closer follows the caret deletes both ([AutoPairs.deletesPair]). Decided on
     * the [narrowed] changes: on the web a Backspace arrives as a replace of the whole text.
     */
    private fun TextFieldBuffer.deletesEmptyPair(narrowed: List<RemoteTextPatch.Hunk>): Boolean {
        val deleted = narrowed.singleOrNull() ?: return false
        if (deleted.end - deleted.start != 1 || deleted.text.isNotEmpty()) return false
        val caretBefore = originalSelection
        if (!caretBefore.collapsed || caretBefore.start != deleted.end) return false
        if (!AutoPairs.deletesPair(originalText.toString(), deleted.end)) return false
        replace(deleted.start, deleted.start + 1, "")
        selection = FieldRange(deleted.start)
        return true
    }

    /** Input transformation of [selectionField]: any edit replaces the cross-block selection (empty text: deletes it). */
    val selectionInputTransformation: InputTransformation = InputTransformation {
        if (changes.changeCount == 0) return@InputTransformation
        // Read only: no text change gets in by any path (keys, IME, paste, cut, the web's input).
        if (readOnly) {
            revertAllChanges()
            return@InputTransformation
        }
        val original = originalText.toString()
        val result = asCharSequence().toString()
        // The whole field is selected, so normally the result is the replacement (typed or pasted text, or nothing
        // after Backspace or cut). Otherwise take what changed between the common start and end.
        val replacement = if (originalSelection.min == 0 && originalSelection.max == original.length) {
            result
        } else {
            insertedBetween(original, result)
        }
        revertAllChanges()
        fieldInputs.trySend(FieldInput.ReplaceSelection(replacement))
    }

    /** What [result] has in place of [original] between their common start and end. */
    private fun insertedBetween(original: String, result: String): String {
        var prefix = 0
        while (prefix < original.length && prefix < result.length && original[prefix] == result[prefix]) prefix++
        var suffix = 0
        while (suffix < original.length - prefix && suffix < result.length - prefix &&
            original[original.length - 1 - suffix] == result[result.length - 1 - suffix]
        ) {
            suffix++
        }
        return result.substring(prefix, result.length - suffix)
    }

    /**
     * The buffer's changes, each narrowed to what it really changed ([MinimalFieldChanges]), in the original text's
     * offsets: `[start, end)` replaced by `text`.
     */
    private fun TextFieldBuffer.narrowedChanges(): List<RemoteTextPatch.Hunk> {
        val original = originalText
        val current = asCharSequence()
        val caretAfter = selection.takeIf { it.collapsed && changes.changeCount == 1 }?.start
        return (0 until changes.changeCount).map { change ->
            val originalRange = changes.getOriginalRange(change)
            val range = changes.getRange(change)
            MinimalFieldChanges.narrow(original, RemoteTextPatch.Hunk(originalRange.min, originalRange.max, current.substring(range.min, range.max)), caretAfter)
        }
    }

    private fun TextFieldBuffer.insertedTexts(): List<String> = List(changes.changeCount) { changeIndex ->
        val range = changes.getRange(changeIndex)
        asCharSequence().substring(range.start, range.end)
    }

    private fun handleFieldInput(input: FieldInput) {
        when (input) {
            is FieldInput.ReplaceSelection -> when {
                multiSelection != null -> replaceSelection(input.text)
                activeBlockId != null -> insertAtCaret(input.text)
            }
            FieldInput.Enter -> if (multiSelection != null) replaceSelection("\n") else enter()
            is FieldInput.Paste -> if (multiSelection != null) replaceSelection(input.text) else paste(input.text)
            FieldInput.TitleEnter -> titleEnter()
        }
    }

    /** Inserts typed text at the caret of the active block (input that arrived while a selection was being replaced). */
    private fun insertAtCaret(text: String) {
        if (BlockEditing.containsBlockSeparator(text)) {
            paste(text)
            return
        }
        replaceFieldSelection(text)
        syncFromField()
    }

    // endregion

    // region Typing: debounce and emitting (docs/operations.md §3)

    /**
     * RTC R3 adaptive batching (docs/rtc.md §4.2): true while someone else has this page open (presence): typing is
     * then written every [LIVE_TEXT_INTERVAL_MILLIS] while it goes on, instead of after [TEXT_DEBOUNCE_MILLIS] of idle
     * time. Set by [PageEditing] from the socket's viewers. Undo grouping doesn't depend on it.
     */
    var othersPresent: Boolean = false

    private fun restartDebounce() {
        // While an inline menu (or the `{=` code field) is open its trigger and query stay unwritten, so that choosing
        // an entry writes the block once: the whole action is one undo group (closing without a choice restarts the wait).
        val mayWrite = inlineMenu == null && formulaEdit !is FormulaEdit.New && pendingTyping != null
        // Live: a running wait is kept (a throttle), so steady typing is written every interval, not only at a pause.
        if (othersPresent && mayWrite && debounceJob?.isActive == true) return
        debounceJob?.cancel()
        debounceJob = null
        if (!mayWrite) return
        val wait = if (othersPresent) LIVE_TEXT_INTERVAL_MILLIS else TEXT_DEBOUNCE_MILLIS
        debounceJob = scope.launch {
            delay(wait)
            emitPending()
        }
    }

    /** True while typed text waits for its debounced write (or the title for its `page.rename`). */
    val hasPendingText: Boolean get() = pendingTyping != null || pendingTitle != null

    /** Emits the pending text of the active block now (idle timeout, leaving the block, before commands, flush). */
    fun emitPending() {
        debounceJob?.cancel()
        debounceJob = null
        val pending = pendingTyping ?: return
        pendingTyping = null
        var block = blocks.firstOrNull { it.id == pending.blockId } ?: return
        val grouping = UndoGrouping.Typing(block.id, atMillis = pending.lastKeystrokeMillis, sinceMillis = pending.firstKeystrokeMillis)
        val current = replica?.takeIf { it.blockId == block.id && it.shown.text == block.text }
        // A page link whose title snapshot is out of date (docs/links.md) is refreshed by the full-text path below, which
        // the writer turns into a delta of this device's own ids (docs/rtc.md §2.4); not while remote text is held back
        // or an IME composes (a programmatic edit would end the composition): a later write refreshes it.
        val refreshesSnapshots = current != null && current.heldBack == null && blockField.composition == null &&
            block.text.contains("hiki:page/") && io.hiki.core.markdown.PageLinkSyntax.refreshSnapshots(block.text, pageTitle) != block.text
        if (current != null && block.id != draftBlockId && !refreshesSnapshots) {
            // The CRDT ops typed since the last emit (docs/rtc.md §4.3).
            if (current.unemitted.isEmpty) return
            val merged = current.heldBack ?: current.shown
            if (current.heldBack == null && merged.text == current.confirmedText) {
                // Typing ended where it began: nothing is written. The replica goes with its ops (later edits must not
                // use their ids as origins); their clocks were never sent and are simply skipped (the device's counter).
                replica = null
                replicaFor(block.id, block.text)
                return
            }
            localRevision++
            val delta = current.unemitted
            delta.inserts.lastOrNull()?.let { last -> lastEmittedIds[block.id] = CharId(last.id.replica, last.id.clock + last.text.length - 1) }
            current.unemitted = TextDelta(merged.seedVersion)
            val textBefore = current.confirmedText
            current.confirmedText = merged.text
            caretRevision++
            // docs/rtc-r5.md §3.5: if the store's block was reset meanwhile, the same edit as full text (made on the
            // replica's base version: a version moved only by the reset is no conflict, `reseededAt`).
            val fallback = listOf(Change.BlockEditText(block.id, merged.text, baseTextVersion = current.baseVersion)).takeIf { textBefore != merged.text }
            pipeline.submit(listOf(BlockTextSource.changeFor(block.id, delta)), grouping, pending.caretBefore, caret, staleTextFallback = fallback)
            updateHistoryFlags()
            return
        }
        // Full text: the store's state will have ids this replica does not know.
        if (replica?.blockId == block.id) replica = null
        if (block.text == pending.textBefore && block.id != draftBlockId) return
        // Default page links in the block take their targets' current titles as snapshots (docs/links.md).
        val isActive = block.id == activeBlockId && blockField.text.toString() == block.text
        // Not into a live IME composition (docs/rtc.md §4.3: a programmatic edit ends it); a later write refreshes.
        val (refreshed, refreshedSelection) = if (isActive && blockField.composition != null) {
            block.text to blockField.selection
        } else {
            refreshLinkSnapshots(block.text, if (isActive) blockField.selection else FieldRange(0))
        }
        if (refreshed != block.text) {
            block = block.copy(text = refreshed)
            blocks = blocks.replacing(indexOf(block.id), block)
            if (isActive) setFieldContent(refreshed, refreshedSelection)
        }
        localRevision++
        val change = if (block.id == draftBlockId) {
            draftBlockId = null
            Change.BlockCreate(block.id, pageId, block.position, block.text)
        } else {
            Change.BlockEditText(block.id, block.text, baseTextVersion = block.textVersion)
        }
        pipeline.submit(listOf(change), grouping, pending.caretBefore, caret)
        updateHistoryFlags()
    }

    /** Leaving a block or the editor: emit its text and start a new typing group next time. */
    private fun leaveTypingGroup() {
        emitPending()
        pipeline.breakTypingGroup()
    }

    /**
     * Flush (docs/operations.md §5.3): emits the pending text and waits until every operation of this editor is
     * committed and recorded for undo.
     */
    suspend fun flush() {
        syncFromField()
        emitPending()
        syncFromTitleField()
        emitPendingTitle()
        pipeline.awaitIdle()
        store.awaitIdle()
    }

    /**
     * Tests: [flush], then waits for the reload a command schedules ([scheduleAnchorReload]). Compose's desktop test
     * harness delivers key events on the test thread while the editor's scope runs elsewhere, so a key pressed while
     * that reload was still running could be undone by it; in the app both run on the UI thread.
     */
    internal suspend fun settleForTest() {
        flush()
        anchorReload?.join()
    }

    // endregion

    // region Commands on the active block

    /** Everything a structural command needs first: the field's latest text emitted, the draft block created. */
    private fun prepareCommand() {
        syncFromField()
        closeInlineMenu()
        emitPending()
        val draft = draftBlockId ?: return
        val block = blocks.firstOrNull { it.id == draft } ?: return
        draftBlockId = null
        // An empty draft is not worth an undo step: undoing the command after it leaves the empty block.
        pipeline.submit(listOf(Change.BlockCreate(block.id, pageId, block.position, block.text)), null, null, null)
    }

    /** Enter: split the active block (or the code-block rules), replacing the field's selection. */
    fun enter() {
        if (readOnly) return
        val blockId = activeBlockId ?: return
        if (inlineMenu != null && confirmInlineMenu()) return
        prepareCommand()
        val index = indexOf(blockId)
        if (index < 0) return
        // Enter in a collapsed title starts the body: the callout opens first (docs/callouts.md §3).
        calloutAt(index)?.takeIf(::isCollapsed)?.let { callout -> calloutFolds[blocks[callout.start].id] = false }
        // Enter in a collapsed heading: the new block would land in its folded section, so it opens first (§16).
        if (isHeadingCollapsed(index)) setHeadingFolded(index, false)
        val selection = blockField.selection
        val before = blocks
        val newBlockId = BlockId.generate()
        // docs/rtc-r5.md §5.5: the tail moves with its ids (comments follow them in the apply); else as before.
        moveEdit { MoveEdits.enter(blocks, index, selection.min, selection.max, newBlockId, ::movableStateOf, store.deviceId, store.textClocks) }?.let {
            // In an embed the new block stays inside its range (applyCompound: keptInEmbed).
            runMove(it, CompoundEdits.enter(blocks, index, selection.min, selection.max, newBlockId))
            return
        }
        val edit = CompoundEdits.enter(blocks, index, selection.min, selection.max, newBlockId)
        // The comments on the moved tail follow it into the new block, in the same undo step (docs/comments.md §4.2).
        runCompound(withCommentReanchors(edit) { threads -> CommentReanchoring.afterEnter(threads, before, edit, index, selection.min, selection.max, ::commentStateOf) })
    }

    /**
     * An edit while the caret is in an embed (this is the source's editor, docs/embeds.md §5 A): every block it creates
     * right after an embedded block (Enter at the end of the last one, a slash command's new block, a paste of several
     * blocks) goes before the embed's end bound, so it stays in the embed even when the block the bound was taken from is
     * gone. Blocks it creates elsewhere keep their place.
     */
    private fun keptInEmbed(edit: CompoundEdit): CompoundEdit {
        val edge = embedEdge ?: return edit
        if (edge.range.until == null) return withCreatedBlockChanges(edge, edit)
        val createdIds = edit.operations.flatten().mapNotNullTo(HashSet()) { change ->
            when (change) {
                is Change.BlockCreate -> change.blockId
                is Change.BlockSplit -> change.newBlockId
                else -> null
            }
        }
        if (createdIds.isEmpty()) return edit
        var kept = edit
        var previous: Block? = null
        for (block in edit.result.blocks) {
            val before = previous
            val position = if (block.id in createdIds && before != null && edge.contains(before)) edge.clampedPosition(before, block) else null
            if (position != null) {
                kept = kept.withCreatedPosition(block.id, position)
                previous = block.copy(position = position)
            } else {
                previous = block
            }
        }
        return withCreatedBlockChanges(edge, kept)
    }

    /**
     * [EmbedEdge.createdBlockChanges] for the blocks [edit] creates that end up inside [edge]: appended to the edit's
     * last operation (one undo step with it).
     */
    private fun withCreatedBlockChanges(edge: EmbedEdge, edit: CompoundEdit): CompoundEdit {
        val extra = edge.createdBlockChanges ?: return edit
        val created = edit.operations.flatten().mapNotNull { change ->
            when (change) {
                is Change.BlockCreate -> change.blockId
                is Change.BlockSplit -> change.newBlockId
                else -> null
            }
        }
        if (created.isEmpty() || edit.operations.isEmpty()) return edit
        val inside = created.filter { id -> edit.result.blocks.firstOrNull { it.id == id }?.let(edge::contains) ?: false }
        val changes = if (inside.isEmpty()) emptyList() else extra(inside)
        if (changes.isEmpty()) return edit
        return edit.copy(operations = edit.operations.dropLast(1) + listOf(edit.operations.last() + changes))
    }

    /**
     * Whether Enter, Backspace and Delete across blocks and cross-block delete write moves (`block.split`, `block.merge`,
     * docs/rtc-r5.md §5, OPS_VERSION 25). Off: delete + create as before (an app talking to an older server; tests of
     * OPS-24 behaviour).
     */
    var writesMoves: Boolean = true

    /** [plan] when moves are on, else null (the caller keeps the old path). */
    private inline fun moveEdit(plan: () -> CompoundEdit?): CompoundEdit? = if (writesMoves) plan() else null

    /**
     * A block's text CRDT state with the ids the store has (docs/rtc-r5.md §5.5): the active block's replica, or the
     * stored state of a block this editor hasn't changed since the last reload. Null when not known (a move then can't
     * name its characters and the command takes the old path).
     */
    private fun movableStateOf(block: Block): BlockText? {
        val current = replica
        if (current != null && current.blockId == block.id) {
            return current.shown.takeIf { it.text == block.text && current.heldBack == null && current.unemitted.isEmpty }
        }
        if (allBlocksUnloaded || block.id in unloadedBlocks || pendingTyping?.blockId == block.id) return null
        val state = BlockTextSource.stateOf(block) ?: return null
        if (state.text != block.text || lastEmittedIds[block.id]?.let(state::contains) == false) return null
        return state
    }

    /**
     * The page's comment threads as synced rows, for the comment re-anchoring of Enter and Backspace merges (set by the
     * comments layer while the page shows comments; docs/comments.md §4.2).
     */
    var commentThreads: () -> List<io.hiki.core.model.CommentThreadRow> = { emptyList() }

    /**
     * The workspace's record of the last cut across blocks (set by [PageEditing]): a paste of that cut re-attaches the
     * cut blocks' comment threads (docs/comments.md §4.2 "Cut and paste"). Null: cut and paste carry no comments.
     */
    var cutClipboard: CutClipboard? = null

    /**
     * The @ menu of page text (docs/comments.md §6), while it is open: gets the keys first (↑ ↓ Enter Tab Esc) and
     * returns true for those it used.
     */
    var mentionKeys: ((androidx.compose.ui.input.key.Key) -> Boolean)? = null

    /** [edit] with the `comment.reanchor` changes [reanchors] makes appended to its last operation (one undo step). */
    private fun withCommentReanchors(edit: CompoundEdit, reanchors: (List<io.hiki.core.model.CommentThreadRow>) -> List<Change>): CompoundEdit {
        val threads = commentThreads()
        if (threads.isEmpty() || edit.operations.isEmpty()) return edit
        val changes = reanchors(threads)
        if (changes.isEmpty()) return edit
        return edit.copy(operations = edit.operations.dropLast(1) + listOf(edit.operations.last() + changes))
    }

    /** A block's text state for re-anchoring: the active block's replica while it matches, else the stored state. */
    private fun commentStateOf(block: Block): BlockText? {
        val current = replica
        if (current != null && current.blockId == block.id && current.shown.text == block.text) return current.shown
        return BlockTextSource.stateOf(block)
    }

    /**
     * A click below the last block: continue at its end, or in a new paragraph after a code block or divider (their
     * end is not a place to type text).
     */
    fun focusEnd() {
        if (readOnly) return
        val last = blocks.last()
        val kind = BlockSyntax.of(last.text).kind
        if (kind.isFenced || kind == BlockKind.Divider || kind.isAtomic) {
            prepareCommand()
            runCompound(CompoundEdits.exitCodeBlock(blocks, blocks.lastIndex, BlockId.generate()))
        } else {
            activate(last.id, CaretPlacement.AtOffset(last.text.length))
        }
    }

    /** Shift+Enter: a line break inside the block (typing, not a command). */
    fun insertLineBreak() {
        if (readOnly) return
        // Titles are one line (docs/callouts.md §5.1): Shift+Enter in a callout header acts as Enter.
        val activeIndex = activeBlockId?.let(::indexOf) ?: -1
        if (activeIndex >= 0 && calloutAt(activeIndex) != null) {
            enter()
            return
        }
        syncFromField()
        val selection = blockField.selection
        blockField.edit {
            replace(selection.min, selection.max, "\n")
            this.selection = FieldRange(selection.min + 1)
        }
        syncFromField()
    }

    /** Ctrl+Enter: leaves a code or math block, ticks or unticks a checkbox item; false if neither applies. */
    fun controlEnter(): Boolean {
        if (readOnly) return true
        val blockId = activeBlockId ?: return false
        val kind = BlockSyntax.of(blockField.text.toString()).kind
        return when (kind) {
            BlockKind.CodeBlock, BlockKind.MathBlock -> {
                prepareCommand()
                runCompound(CompoundEdits.exitCodeBlock(blocks, indexOf(blockId), BlockId.generate()))
                true
            }
            BlockKind.Checkbox -> toggleCheckbox(blockId)
            // Ctrl/⌘+Enter in a foldable callout's title folds it (mockup); in a heading with a section, the heading.
            else -> {
                val index = indexOf(blockId)
                if (isHeadingFoldable(index)) {
                    toggleHeadingFold(blockId)
                    return true
                }
                val callout = calloutAt(indexOf(blockId))?.takeIf(::isFoldable) ?: return false
                toggleFold(blocks[callout.start].id)
                true
            }
        }
    }

    /** Backspace at offset 0 (web: from the Backspace interceptor). False if not at the start or nothing to merge. */
    fun backspaceAtStart(): Boolean {
        if (readOnly) return true
        val blockId = activeBlockId ?: return false
        if (!blockFieldFocused && focusTarget != null) return false
        val selection = blockField.selection
        if (!selection.collapsed || selection.start != fieldEditableRange().start) return false
        // The first block of an embed: nothing to merge into on this side of the embed's edge (docs/embeds.md §5 A).
        embedEdge?.let { edge -> if (blocks.getOrNull(indexOf(blockId) - 1)?.let(edge::contains) != true) return true }
        prepareCommand()
        if (backspaceInCallout(indexOf(blockId))) return true
        val before = blocks
        val index = indexOf(blockId)
        // Merging into a folded block shows it first (docs/editor.md §16).
        if (index > 0) unfoldHeadingsAround(index - 1)
        moveEdit { MoveEdits.mergeWithPrevious(blocks, index, ::movableStateOf) }?.let {
            runMove(it, CompoundEdits.mergeWithPrevious(blocks, index))
            return true
        }
        val edit = CompoundEdits.mergeWithPrevious(blocks, index) ?: return true
        // The merged block's threads move onto its text in the block before (docs/comments.md §4.2).
        runCompound(withCommentReanchors(edit) { threads -> CommentReanchoring.afterMerge(threads, before, edit, index, ::commentStateOf) })
        return true
    }

    /**
     * The word-delete chord (Ctrl+Backspace; Alt+Backspace and Cmd+Backspace on macOS) in an empty block: deletes the
     * block as Backspace does there ([backspaceAtStart]: merged into the one before, the caret at its end). False in a
     * block with text, where the field deletes the previous word.
     */
    fun wordBackspaceInEmptyBlock(): Boolean {
        if (readOnly) return true
        if (activeBlockId == null) return false
        // An empty code or math block looks empty: its fences are hidden.
        val looksEmpty = blockField.text.isEmpty() || BlockSyntax.of(blockField.text.toString()).let { it.kind.isFenced && it.isEmpty }
        if (!looksEmpty) return false
        return backspaceAtStart()
    }

    /** Delete at the end of the block. False if not at the end. */
    fun deleteAtEnd(): Boolean {
        if (readOnly) return true
        val blockId = activeBlockId ?: return false
        val selection = blockField.selection
        if (!selection.collapsed || selection.start != fieldEditableRange().end) return false
        // The last block of an embed: the block after it isn't in the embed (docs/embeds.md §5 A).
        embedEdge?.let { edge -> if (blocks.getOrNull(indexOf(blockId) + 1)?.let(edge::contains) != true) return true }
        prepareCommand()
        val before = blocks
        val index = indexOf(blockId)
        // The next block is folded away under this heading (or another): it shows before it merges (§16).
        if (isHeadingCollapsed(index)) setHeadingFolded(index, false)
        unfoldHeadingsAround(index + 1)
        moveEdit { MoveEdits.mergeWithNext(blocks, index, ::movableStateOf) }?.let {
            runMove(it, CompoundEdits.mergeWithNext(blocks, index))
            return true
        }
        val edit = CompoundEdits.mergeWithNext(blocks, index) ?: return true
        // Delete at the end merges the next block into this one: its threads follow (index + 1 is the merged block).
        runCompound(withCommentReanchors(edit) { threads -> CommentReanchoring.afterMerge(threads, before, edit, index + 1, ::commentStateOf) })
        return true
    }

    /**
     * Whether the active block, or a selected one, is indented: a list level, or inside a quote or callout (a callout's
     * own header is not inside it). The docked bar's Indent offers Outdent then.
     */
    val isIndented: Boolean
        get() {
            if (readOnly) return false
            selectionBounds?.takeIf { multiSelection != null }?.let { bounds ->
                return (bounds.startIndex..bounds.endIndex).any { index -> (blockSyntaxesState.value.getOrNull(index)?.indentLevel ?: 0) > 0 }
            }
            val index = activeBlockId?.let(::indexOf)?.takeIf { it >= 0 } ?: return false
            val syntax = blockSyntaxesState.value.getOrNull(index) ?: return false
            if (syntax.kind.isFenced) return false
            val around = containerStructure.getOrNull(index).orEmpty().filterNot { it.start == index && it.isCallout }
            return syntax.indentLevel > 0 || around.isNotEmpty()
        }

    /** Tab / Shift+Tab: indents the active list item or the selected ones (docs/editor.md). True if handled. */
    fun indent(outdent: Boolean): Boolean {
        if (readOnly) return true
        val selection = multiSelection
        if (selection != null) {
            val bounds = selectionBounds ?: return false
            prepareCommand()
            val edit = CompoundEdits.indent(blocks, bounds.startIndex..bounds.endIndex, outdent, null) ?: return true
            val before = blocks
            applyCompound(edit)
            setMultiSelection(selection.shiftedBy(before, blocks))
            return true
        }
        val blockId = activeBlockId ?: return false
        if (inlineMenu != null) {
            // Tab chooses like Enter; with nothing to choose it does nothing (it never indents under a menu).
            if (!outdent && !confirmInlineMenu()) closeInlineMenu()
            return true
        }
        prepareCommand()
        val index = indexOf(blockId)
        val kind = BlockSyntax.of(blocks[index].text).kind
        if (kind.isFenced) {
            if (!outdent) insertTextAsTyping(settings.codeTabWidth.text)
            return true
        }
        val caretInBlock = Caret(blockId, blockField.selection.start)
        // List levels first; otherwise the block moves out of or into a quote or callout (docs/callouts.md §3).
        (CompoundEdits.indent(blocks, index..index, outdent, caretInBlock) ?: containerStep(index, outdent, caretInBlock))?.let(::runCompound)
        return true
    }

    /**
     * Replaces the active field's selection with [text], the caret after it, as the field's own typing would (edits by
     * [TextFieldState.edit] skip [blockInputTransformation]): in a math block's body `$$` is not doubled ([keepMathBody]).
     */
    private fun replaceFieldSelection(text: String) {
        val selection = blockField.selection
        blockField.edit {
            val before = asCharSequence().toString()
            replace(selection.min, selection.max, text)
            this.selection = FieldRange(selection.min + text.length)
            MathBlockBody.normalize(before, asCharSequence().toString(), this.selection.start, this.selection.end)?.let { normalized ->
                replaceChangedMiddle(asCharSequence().toString(), normalized.text)
                this.selection = FieldRange(normalized.selectionStart, normalized.selectionEnd)
            }
        }
    }

    private fun insertTextAsTyping(text: String) {
        replaceFieldSelection(text)
        syncFromField()
    }

    /** Ctrl+B / Ctrl+I / Ctrl+E in the active block (Ctrl+I inserts `*`, VISION.md). */
    fun toggleFormat(format: InlineFormat) {
        if (readOnly) return
        editActiveText { input -> InlineFormatting.toggle(input, format) }
    }

    /**
     * Runs a text command on the active block's text and selection (formatting shortcuts, the formatting bar): one
     * `block.editText` in its own undo group.
     */
    fun editActiveText(transform: (TextWithSelection) -> TextWithSelection) {
        if (readOnly) return
        val cell = editingCell
        if (activeBlockId == null && cell != null) {
            editCellText(cell, transform)
            return
        }
        val blockId = activeBlockId ?: return
        prepareCommand()
        val selection = blockField.selection
        val before = TextWithSelection(blockField.text.toString(), selection.min, selection.max)
        val after = transform(before).let { transformed ->
            if (transformed.text == before.text) return@let transformed
            val (refreshed, selected) = refreshLinkSnapshots(transformed.text, FieldRange(transformed.selectionStart, transformed.selectionEnd))
            TextWithSelection(refreshed, selected.start, selected.end)
        }
        if (after == before) return
        if (after.text == before.text) {
            // Only the caret moves (a formatting shortcut at the edge of its span leaves it): no edit, no undo step.
            blockField.edit { this.selection = FieldRange(after.selectionStart, after.selectionEnd) }
            syncFromField()
            return
        }
        val index = indexOf(blockId)
        val edit = CompoundEdits.editText(blocks, index, after.text, Caret(blockId, after.selectionStart))
        applyCompound(edit)
        setFieldContent(after.text, FieldRange(after.selectionStart, after.selectionEnd))
    }

    /** Clicking a checkbox (or Ctrl+Enter in one): ticks or unticks it. */
    fun toggleCheckbox(blockId: BlockId): Boolean {
        if (readOnly) return false
        prepareCommand()
        val index = indexOf(blockId)
        if (index < 0) return false
        val edit = CompoundEdits.toggleCheckbox(blocks, index) ?: return false
        applyCompound(edit)
        if (activeBlockId == blockId) refreshActiveField()
        return true
    }

    /** Pastes [text] at the active block's selection; text with several blocks creates blocks. */
    fun paste(text: String) {
        if (readOnly) return
        val blockId = activeBlockId ?: return
        prepareCommand()
        val index = indexOf(blockId)
        val selection = blockField.selection
        val withoutSelection = if (selection.collapsed) {
            blocks
        } else {
            blocks.replacing(index, blocks[index].copy(text = blocks[index].text.removeRange(selection.min, selection.max)))
        }
        val at = Caret(blockId, selection.min)
        val result = BlockEditing.insertText(withoutSelection, at, text, BlockId::generate)
        val edit = withPastedCut(compoundOf(blocks, result), text, withoutSelection, at)
        val shownBefore = blocks.mapTo(HashSet()) { it.id }
        val submitted = applyCompound(edit)
        activate(edit.result.caret.blockId, CaretPlacement.AtOffset(edit.result.caret.offset))
        // Copied blocks of a page here (Hiki's clipboard flavour): the "Paste as" menu offers Embed (docs/embeds.md §1.3).
        pasteAsOffer = pasteAsCandidate(text)?.let { copied ->
            val created = edit.result.blocks.filter { it.id !in shownBefore }.map { it.id }
            PasteAsOffer(blockId, listOf(blockId) + created, copied, submitted)
        }
    }

    // region Paste as (docs/embeds.md §1.3)

    /** Hiki's clipboard flavour of copied blocks, shared by the workspace's editors (set by [PageEditing]). */
    var rangeClipboard: BlockRangeClipboard? = null

    /**
     * The "Paste as" menu below the blocks just pasted ([pastedBlockIds], into [targetBlockId]): Text (kept) or Embed of
     * the [copied] range. [submitted]: the paste's write (Embed undoes it, so the swap is one step with the paste).
     */
    class PasteAsOffer(
        val targetBlockId: BlockId,
        val pastedBlockIds: List<BlockId>,
        val copied: BlockRangeClipboard.Copied,
        val submitted: Deferred<SubmitResult>?,
    )

    /** The open "Paste as" menu, or null. Esc, typing or a click elsewhere closes it and keeps the text. */
    var pasteAsOffer: PasteAsOffer? by mutableStateOf(null)

    /** The highlighted item of the "Paste as" menu: 0 Text (the default, Enter), 1 Embed. */
    var pasteAsHighlight: Int by mutableIntStateOf(0)

    /** [text] is copied blocks this page may embed: another page of this workspace, a server that checks the source. */
    private fun pasteAsCandidate(text: String): BlockRangeClipboard.Copied? {
        if (readOnly || embedEdge != null || embeds?.canCreateEmbeds != true) return null
        return rangeClipboard?.match(text)?.takeIf { copied -> copied.pageId != pageId }
    }

    /** Select mode copied [blockIds] as [markdown]: remembered as a range when they are one stretch of this page. */
    fun recordBlocksCopy(blockIds: Collection<BlockId>, markdown: String) {
        val wanted = blockIds.toSet()
        val indices = blocks.indices.filter { blocks[it].id in wanted }
        if (indices.isEmpty() || indices.last() - indices.first() + 1 != indices.size) return
        rangeClipboard?.recordCopy(pageId, blocks, indices.first(), indices.last(), markdown)
    }

    /** Keeps the pasted text: the menu closes. */
    fun closePasteAs() {
        pasteAsOffer = null
        pasteAsHighlight = 0
    }

    /**
     * Embed in the "Paste as" menu: the pasted copy is undone and one embed of the copied range takes its place (the
     * block that held the caret becomes the embed when it was empty). Returns the embed's write (for "Pasted as embed ·
     * Undo"), or null when the paste could not be swapped (it is no longer the newest step).
     */
    suspend fun pasteAsEmbed(): Deferred<SubmitResult>? {
        val offer = pasteAsOffer ?: return null
        closePasteAs()
        val committed = offer.submitted?.await() as? SubmitResult.Committed ?: return null
        if (undoIfNewest(committed.operation.operationId) !is HistoryOutcome.Applied) return null
        val source = io.hiki.core.embeds.EmbedSource.of(offer.copied.pageId, offer.copied.source.range)
        val embedText = io.hiki.core.embeds.EmbedConfigCodec.render(io.hiki.core.embeds.EmbedConfig(source))
        return insertEmbedSubmitting(offer.targetBlockId, embedText)?.second
    }

    // endregion

    /**
     * [edit], a paste of [text] at [at] in [before], with the `comment.reanchor` changes that bring a cut's threads to
     * the pasted blocks when [text] is the last cut ([CutClipboard]), appended to its last operation (one undo step).
     */
    private fun withPastedCut(edit: CompoundEdit, text: String, before: List<Block>, at: Caret): CompoundEdit {
        val clipboard = cutClipboard ?: return edit
        if (edit.operations.isEmpty()) return edit
        val shownIds = blocks.mapTo(HashSet()) { it.id }
        val changes = clipboard.reanchorsForPaste(pageId, text, before, at, edit.result.blocks, commentThreads()) { it in shownIds }
        if (changes.isEmpty()) return edit
        return edit.copy(operations = edit.operations.dropLast(1) + listOf(edit.operations.last() + changes))
    }

    /** Remembers a cut of [selection] (or Backspace or Delete of it: the field can't tell) for a later paste ([CutClipboard]). */
    private fun recordCut(selection: MultiBlockSelection) {
        val clipboard = cutClipboard ?: return
        val anchorIndex = indexOf(selection.anchor.blockId)
        val focusIndex = indexOf(selection.focus.blockId)
        if (anchorIndex < 0 || focusIndex < 0) return
        val anchorFirst = anchorIndex < focusIndex || (anchorIndex == focusIndex && selection.anchor.offset <= selection.focus.offset)
        val start = if (anchorFirst) selection.anchor else selection.focus
        val end = if (anchorFirst) selection.focus else selection.anchor
        val markdown = BlockEditing.copyRange(blocks, selection.anchor, selection.focus)
        clipboard.recordCut(pageId, markdown, blocks, start, end, commentThreads(), ::commentStateOf)
    }

    /** Applies a compound edit to [blocks], queues its operations as one undo group and moves the caret. */
    private fun runCompound(edit: CompoundEdit, fallback: CompoundEdit? = null) {
        if (readOnly) return
        applyCompound(edit, requestedFallback = fallback)
        activate(edit.result.caret.blockId, CaretPlacement.AtOffset(edit.result.caret.offset))
    }

    /**
     * A move ([moveEdit]) with the old compound of the same command as the store's fallback (docs/rtc-r5.md §5.5): the
     * store writes it when the move names a character its block doesn't hold there (the ids came from a view of the block
     * that a full-text fallback or a feed changed meanwhile).
     */
    private fun runMove(move: CompoundEdit, legacy: CompoundEdit?) =
        runCompound(move, legacy?.takeIf { it.operations.size == 1 && move.operations.size == 1 && it.result.blocks.map { b -> b.text } == move.result.blocks.map { b -> b.text } })

    /** Applies [edit] and submits its operations (one undo step); returns the first operation's result. */
    private fun applyCompound(requested: CompoundEdit, caretBefore: Caret? = caret, requestedFallback: CompoundEdit? = null): Deferred<SubmitResult>? {
        if (readOnly) return null
        val edit = keptInEmbed(requested)
        val fallback = requestedFallback?.let(::keptInEmbed)
        blocks = edit.result.blocks
        localRevision++
        // The field must show the block's new text before anything compares the two again (syncFromField).
        val activeBlock = activeBlockId?.let { id -> blocks.firstOrNull { it.id == id } }
        if (activeBlock != null && activeBlock.text != blockField.text.toString()) setFieldContent(activeBlock.text, blockField.selection)
        var first: Deferred<SubmitResult>? = null
        edit.operations.forEachIndexed { index, changes ->
            val grouping = if (index == 0) UndoGrouping.Separate else UndoGrouping.ContinuePrevious
            val submitted = pipeline.submit(changes, grouping, caretBefore, edit.result.caret, staleTextFallback = fallback?.operations?.getOrNull(index))
            if (index == 0) first = submitted
        }
        updateHistoryFlags()
        return first
    }

    // endregion

    // region Moving between blocks

    /** ↑ on the first line or ↓ on the last line: activate the neighbouring block, keeping the x position. */
    fun moveVertically(up: Boolean): Boolean {
        val blockId = activeBlockId ?: return false
        val layout = fieldLayout.takeIf { fieldLayoutBlockId == blockId }
        val cursor = blockField.selection.start
        val x: Float
        if (layout == null) {
            // Activated by the previous key press and not laid out yet: keep going with the pending x position.
            x = pendingHorizontalPlacement?.x ?: 0f
        } else {
            val displayCursor = layoutOffset(cursor, layout)
            val line = layout.getLineForOffset(displayCursor)
            val atEdge = if (up) line == 0 else line == layout.lineCount - 1
            if (!atEdge) return false
            x = layout.getHorizontalPosition(displayCursor, usePrimaryDirection = true)
        }
        // Inside an embed: within its blocks, or out of it onto the host page (docs/embeds.md §5 A).
        embedEdge?.let { edge -> return moveWithinEmbed(edge, blockId, up, x) }
        return moveFromIndex(indexOf(blockId), up, x)
    }

    /**
     * The caret leaves block [fromIndex] (a text block, or an embed it was in) upwards or downwards at [x] (null: from
     * a ← or →, to the neighbour's end or start). False when there is nowhere to go.
     */
    private fun moveFromIndex(fromIndex: Int, up: Boolean, x: Float?): Boolean {
        // A database block is atomic (no caret inside): the caret skips over it to the next text block. An embed whose
        // source the user may edit takes the caret into its blocks instead (docs/embeds.md §5 A).
        val step = if (up) -1 else 1
        var targetIndex = fromIndex + step
        // Folded callout bodies are skipped too.
        while (targetIndex in blocks.indices && (isAtomicBlock(blocks[targetIndex].text) || isHidden(targetIndex))) {
            if (!isHidden(targetIndex) && embeds?.enter(blocks[targetIndex].id, fromAbove = !up, x = x) == true) {
                deactivate()
                return true
            }
            targetIndex += step
        }
        if (up && targetIndex < 0) {
            // A type's description has no title: the field moves the caret to the line's start itself.
            if (isTypeDescription) return false
            // ↑ on the first block's first line: into the title, keeping the x position (← from the start: its end).
            focusTitleFromFirstBlock(x ?: Float.MAX_VALUE)
            return true
        }
        val target = blocks.getOrNull(targetIndex) ?: return false
        if (isTableBlock(target.text)) {
            // ↑ into a table: its last row; ↓: its first (docs/ui-tables.md "Keys").
            deactivate()
            tableFocusRequest = TableFocusRequest(target.id, fromEnd = up)
            return true
        }
        if (isImageBlock(target.text)) {
            selectImage(target.id)
            return true
        }
        val placement = if (x != null) {
            CaretPlacement.AtHorizontalPosition(x, if (up) VerticalEdge.LastLine else VerticalEdge.FirstLine)
        } else {
            CaretPlacement.AtOffset(if (up) target.text.length else 0)
        }
        activate(target.id, placement)
        return true
    }

    /** ← at offset 0 or → at the end: continue in the neighbouring block. */
    fun moveHorizontally(left: Boolean): Boolean {
        val blockId = activeBlockId ?: return false
        val selection = blockField.selection
        if (!selection.collapsed) return false
        val editable = fieldEditableRange()
        val atEdge = if (left) selection.start == editable.start else selection.start == editable.end
        if (!atEdge) return false
        embedEdge?.let { edge -> return moveWithinEmbed(edge, blockId, up = left, x = null) }
        val step = if (left) -1 else 1
        var targetIndex = indexOf(blockId) + step
        while (isHidden(targetIndex)) targetIndex += step
        val target = blocks.getOrNull(targetIndex) ?: return false
        // An embed whose source the user may edit: into its last (←) or first (→) block.
        if (isEmbedBlock(target.text) && embeds?.enter(target.id, fromAbove = !left, x = null) == true) {
            deactivate()
            return true
        }
        // An image is selected instead (activate).
        activate(target.id, CaretPlacement.AtOffset(if (left) target.text.length else 0))
        return true
    }

    /**
     * The caret in an embed (this is the source's editor, [edge] the embed it is in) moves up/left ([up]) or down/right
     * from [blockId]: to the next embedded text block, or out of the embed onto the host page (never to a source block
     * outside the range; docs/embeds.md §5 A).
     */
    private fun moveWithinEmbed(edge: EmbedEdge, blockId: BlockId, up: Boolean, x: Float?): Boolean {
        val step = if (up) -1 else 1
        var targetIndex = indexOf(blockId) + step
        fun skipped(index: Int): Boolean {
            val text = blocks[index].text
            return isAtomicBlock(text) || isHidden(index) || isTableBlock(text) || isImageBlock(text)
        }
        while (targetIndex in blocks.indices && edge.contains(blocks[targetIndex]) && skipped(targetIndex)) targetIndex += step
        val target = blocks.getOrNull(targetIndex)
        if (target == null || !edge.contains(target)) {
            edge.leave(up, x)
            return true
        }
        val placement = if (x != null) {
            CaretPlacement.AtHorizontalPosition(x, if (up) VerticalEdge.LastLine else VerticalEdge.FirstLine)
        } else {
            CaretPlacement.AtOffset(if (up) target.text.length else 0)
        }
        activate(target.id, placement)
        return true
    }

    /**
     * The caret left the embed block [embedBlockId] of this (host) page upwards or downwards at [x] (null: by ← or →):
     * into the neighbouring block, the title, or the next editable embed. False (the caret stays in the embed) when
     * there is no block on that side.
     */
    fun leaveEmbed(embedBlockId: BlockId, up: Boolean, x: Float?): Boolean {
        val index = indexOf(embedBlockId)
        if (index < 0) return false
        val step = if (up) -1 else 1
        var targetIndex = index + step
        while (targetIndex in blocks.indices && isHidden(targetIndex)) targetIndex += step
        if (targetIndex !in blocks.indices && !(up && !isTypeDescription)) return false
        embeds?.stopEditing()
        return moveFromIndex(index, up, x)
    }

    // endregion

    // region Selection across blocks

    /** True if text is selected, in the active block or across blocks (formatting bar). */
    val hasSelection: Boolean get() = multiSelection != null || (activeBlockId != null && !blockField.selection.collapsed) ||
        (activeBlockId == null && editingCell?.field?.selection?.collapsed == false)

    /**
     * Ctrl+A: in a block, the field selects its text first; once the whole block is selected, Ctrl+A selects every
     * block. Returns true if it selected all blocks (the field should not handle the key).
     */
    fun selectAllBlocksIfBlockSelected(): Boolean {
        // Inside an embed the second Ctrl+A selects the embed's blocks only (selectAllBlocks).
        if (multiSelection == null) {
            val selection = blockField.selection
            val editable = fieldEditableRange()
            val wholeBlock = selection.min <= editable.start && selection.max >= editable.end
            if (activeBlockId != null && !wholeBlock) return false
        }
        selectAllBlocks()
        return true
    }

    fun selectAllBlocks() {
        // Inside an embed: its blocks, never the source's others (they aren't on the page shown, docs/embeds.md §5 A).
        val shown = embedEdge?.let { edge -> blocks.filter(edge::contains) }?.takeIf { it.isNotEmpty() } ?: blocks
        val first = shown.first()
        val last = shown.last()
        setMultiSelection(MultiBlockSelection(Caret(first.id, 0), Caret(last.id, last.text.length)))
    }

    /** Widens the selection to the whole block(s) it touches (formatting bar "Select block"). */
    fun selectBlock() {
        val bounds = selectionBounds
        if (bounds != null) {
            val last = blocks[bounds.endIndex]
            setMultiSelection(MultiBlockSelection(Caret(blocks[bounds.startIndex].id, 0), Caret(last.id, last.text.length)))
            return
        }
        val blockId = activeBlockId ?: return
        val editable = fieldEditableRange()
        setFieldContent(blockField.text.toString(), FieldRange(editable.start, editable.end))
        observedBlockId = blockId
    }

    /**
     * Shift+arrow at a block edge: start a cross-block selection. Returns true if it started one; within a block the
     * field handles Shift+arrows itself.
     */
    fun extendSelectionFromField(direction: SelectionDirection): Boolean {
        val blockId = activeBlockId ?: return false
        val selection = blockField.selection
        val focusOffset = selection.end
        val layout = fieldLayout.takeIf { fieldLayoutBlockId == blockId }
        val atEdge = when (direction) {
            SelectionDirection.Up -> layout == null || layout.getLineForOffset(layoutOffset(focusOffset, layout)) == 0
            SelectionDirection.Down -> layout == null || layout.getLineForOffset(layoutOffset(focusOffset, layout)) == layout.lineCount - 1
            SelectionDirection.Left -> focusOffset == fieldEditableRange().start
            SelectionDirection.Right -> focusOffset == fieldEditableRange().end
        }
        if (!atEdge) return false
        val anchor = Caret(blockId, selection.start)
        // Inside an embed a selection spans its blocks only, never across its edge (movedFocus): the key is used up there.
        val newFocus = movedFocus(Caret(blockId, focusOffset), direction) ?: return embedEdge != null
        if (newFocus.blockId == blockId) return false
        setMultiSelection(MultiBlockSelection(anchor, newFocus))
        return true
    }

    /** Shift+arrow while blocks are selected. */
    fun extendMultiSelection(direction: SelectionDirection) {
        val selection = multiSelection ?: return
        val newFocus = movedFocus(selection.focus, direction) ?: return
        setMultiSelection(selection.copy(focus = newFocus))
    }

    /** Shift+click: select from the caret (or the selection's anchor) to [target]. */
    fun extendSelectionTo(target: Caret) {
        syncFromField()
        val anchor = multiSelection?.anchor ?: activeBlockId?.let { Caret(it, blockField.selection.start) }
        if (anchor == null) {
            activate(target.blockId, CaretPlacement.AtOffset(target.offset))
            return
        }
        if (anchor.blockId == target.blockId) {
            activate(target.blockId, CaretPlacement.AtOffset(anchor.offset, target.offset))
            return
        }
        setMultiSelection(MultiBlockSelection(anchor, target))
    }

    /** Mouse drag-select: started at [anchor], now over [focus] (any block, also the anchor's). */
    fun dragSelectTo(anchor: Caret, focus: Caret) {
        if (multiSelection == MultiBlockSelection(anchor, focus)) return
        setMultiSelection(MultiBlockSelection(anchor, focus), focusField = false)
    }

    /** The drag ended: a selection inside one block continues as a text selection in that block. */
    fun endDragSelection() {
        val selection = multiSelection ?: return
        if (selection.anchor.blockId == selection.focus.blockId) {
            activate(selection.anchor.blockId, CaretPlacement.AtOffset(selection.anchor.offset, selection.focus.offset))
        } else {
            setMultiSelection(selection)
        }
    }

    /** Arrow keys or Esc while blocks are selected: continue editing at the selection's start, end or focus. */
    fun collapseMultiSelection(direction: SelectionDirection?) {
        val bounds = selectionBounds ?: return
        val selection = multiSelection ?: return
        val target = when (direction) {
            SelectionDirection.Left, SelectionDirection.Up -> Caret(blocks[bounds.startIndex].id, bounds.startOffset)
            SelectionDirection.Right, SelectionDirection.Down -> Caret(blocks[bounds.endIndex].id, bounds.endOffset)
            null -> selection.focus
        }
        activate(target.blockId, CaretPlacement.AtOffset(target.offset))
    }

    /** The selected text as Markdown (raw text, blocks separated by a blank line), or null without a selection. */
    fun selectionMarkdown(): String? {
        multiSelection?.let { return BlockEditing.copyRange(blocks, it.anchor, it.focus) }
        val field = if (activeBlockId != null) blockField else editingCell?.field ?: return null
        val selection = field.selection
        if (selection.collapsed) return null
        return field.text.substring(selection.min, selection.max)
    }

    /** True if [caret] is inside the selection (a right-click there keeps it). A collapsed caret contains nothing. */
    fun selectionContains(caret: Caret): Boolean {
        val bounds = selectionBounds
        if (multiSelection != null && bounds != null) {
            val index = indexOf(caret.blockId)
            return when {
                index < bounds.startIndex || index > bounds.endIndex -> false
                index == bounds.startIndex && caret.offset < bounds.startOffset -> false
                index == bounds.endIndex && caret.offset > bounds.endOffset -> false
                else -> true
            }
        }
        if (caret.blockId != activeBlockId) return false
        val selection = blockField.selection
        return !selection.collapsed && caret.offset in selection.min..selection.max
    }

    /** True if every block is selected (the context menu's "Select all" has nothing left to do). */
    val allBlocksSelected: Boolean
        get() {
            val bounds = selectionBounds ?: return false
            return multiSelection != null && bounds.startIndex == 0 && bounds.startOffset == 0 &&
                bounds.endIndex == blocks.lastIndex && bounds.endOffset == blocks.last().text.length
        }

    /** The context menu's "Select all", like Ctrl+A: the active block's text first, then every block. */
    fun selectAllStep() {
        if (selectAllBlocksIfBlockSelected()) return
        blockField.edit { selection = FieldRange(0, length) }
    }

    /**
     * The context menu's "Paste": what the field's own paste does ([blockInputTransformation]): text holding several
     * blocks creates blocks (not in a code block), other text is inserted at the caret; across blocks it replaces the
     * selection.
     */
    fun pasteText(text: String) {
        if (readOnly) return
        if (text.isEmpty()) return
        if (multiSelection != null) {
            replaceSelection(text)
            return
        }
        val blockId = activeBlockId ?: return
        val activeKind = blocks.firstOrNull { it.id == blockId }?.let { BlockSyntax.of(it.text).kind }
        if (BlockEditing.containsBlockSeparator(text) && activeKind?.isFenced != true) {
            paste(text)
            return
        }
        val selection = blockField.selection
        // A URL pasted over selected text makes it a link (docs/links.md).
        val url = if (selection.collapsed || activeKind?.isFenced == true) null else EditorLinks.urlOf(text)
        val selected = blockField.text.substring(selection.min, selection.max)
        if (url != null && selected.isNotBlank() && EditorLinks.atomicRanges(selected).isEmpty() && !selected.contains('\n')) {
            linkSelectionToUrl(url)
            return
        }
        replaceFieldSelection(text)
        syncFromField()
    }

    /** Deletes the selection: across blocks one compound operation, in a block a text edit. */
    fun deleteSelection() {
        if (readOnly) return
        if (multiSelection != null) {
            replaceSelection("")
            return
        }
        editActiveText { input ->
            TextWithSelection(input.text.removeRange(input.selectionStart, input.selectionEnd), input.selectionStart, input.selectionStart)
        }
    }

    /** Replaces the cross-block selection with [text] (typing, paste, "\n" for Enter): one undo group. */
    fun replaceSelection(text: String) {
        if (readOnly) return
        val selection = multiSelection ?: return
        prepareCommand()
        // A cut (the field's or a menu's) arrives as an empty replacement: Hiki's clipboard remembers the cut blocks.
        if (text.isEmpty()) recordCut(selection)
        // docs/rtc-r5.md §5.5: a delete across blocks merges the last block's rest into the first by ids.
        if (text.isEmpty()) {
            moveEdit { MoveEdits.deleteRange(blocks, selection.anchor, selection.focus, ::movableStateOf) }?.let {
                runMove(it, CompoundEdits.deleteRange(blocks, selection.anchor, selection.focus))
                return
            }
        }
        val deleted = BlockEditing.deleteRange(blocks, selection.anchor, selection.focus)
        val result = when (text) {
            "" -> deleted
            "\n" -> {
                val index = deleted.blocks.indexOfFirst { it.id == deleted.caret.blockId }
                BlockEditing.enter(deleted.blocks, index, deleted.caret.offset, deleted.caret.offset, BlockId.generate())
            }
            else -> BlockEditing.insertText(deleted.blocks, deleted.caret, text, BlockId::generate)
        }
        val edit = compoundOf(blocks, result)
        runCompound(if (text.isEmpty() || text == "\n") edit else withPastedCut(edit, text, deleted.blocks, deleted.caret))
    }

    /**
     * A cross-block selection that starts at the start of a callout's title (the caret can't go before it) takes the
     * header whole, hidden marker included: copying, cutting or deleting it takes the callout, not just its title.
     */
    private fun withWholeHeader(selection: MultiBlockSelection): MultiBlockSelection {
        val anchorIndex = indexOf(selection.anchor.blockId)
        val focusIndex = indexOf(selection.focus.blockId)
        if (anchorIndex < 0 || focusIndex < 0 || anchorIndex == focusIndex) return selection
        val startsAtAnchor = anchorIndex < focusIndex
        val start = if (startsAtAnchor) selection.anchor else selection.focus
        val header = Callouts.header(blocks[minOf(anchorIndex, focusIndex)].text) ?: return selection
        if (start.offset != header.titleStart) return selection
        val wholeStart = start.copy(offset = 0)
        return if (startsAtAnchor) selection.copy(anchor = wholeStart) else selection.copy(focus = wholeStart)
    }

    private fun setMultiSelection(requested: MultiBlockSelection, focusField: Boolean = true) {
        syncFromField()
        closeInlineMenu()
        if (activeBlockId != null) leaveTypingGroup()
        activeBlockId = null
        val selection = withWholeHeader(requested)
        multiSelection = selection
        val markdown = BlockEditing.copyRange(blocks, selection.anchor, selection.focus)
        // What a Ctrl+C of this selection copies: the blocks it touches, for "Paste as Embed" (docs/embeds.md §1.3).
        val anchorIndex = indexOf(selection.anchor.blockId)
        val focusIndex = indexOf(selection.focus.blockId)
        if (anchorIndex >= 0 && focusIndex >= 0 && !isTypeDescription) {
            rangeClipboard?.recordSelection(pageId, blocks, minOf(anchorIndex, focusIndex), maxOf(anchorIndex, focusIndex), markdown)
        }
        selectionField.edit {
            replace(0, length, markdown)
            this.selection = FieldRange(0, markdown.length)
        }
        if (focusField) focusTarget?.focusSelectionField()
    }

    private fun movedFocus(focus: Caret, direction: SelectionDirection): Caret? {
        val index = indexOf(focus.blockId)
        if (index < 0) return null
        val moved = when (direction) {
            SelectionDirection.Up -> blocks.getOrNull(index - 1)?.let { Caret(it.id, minOf(focus.offset, it.text.length)) }
            SelectionDirection.Down -> blocks.getOrNull(index + 1)?.let { Caret(it.id, minOf(focus.offset, it.text.length)) }
            SelectionDirection.Left ->
                if (focus.offset > 0) focus.copy(offset = focus.offset - 1) else blocks.getOrNull(index - 1)?.let { Caret(it.id, it.text.length) }
            SelectionDirection.Right ->
                if (focus.offset < blocks[index].text.length) focus.copy(offset = focus.offset + 1) else blocks.getOrNull(index + 1)?.let { Caret(it.id, 0) }
        } ?: return null
        // Inside an embed the focus stays within its blocks (docs/embeds.md §5 A: never across the embed's edge).
        val edge = embedEdge ?: return moved
        return moved.takeIf { caret -> blocks.getOrNull(indexOf(caret.blockId))?.let(edge::contains) == true }
    }

    // endregion

    // region Formatting bar (docs/ui-formatting-bar.md; ported from Protiki)

    private val activeTextWithSelection: TextWithSelection?
        get() {
            val field = if (activeBlockId != null) blockField else editingCell?.field ?: return null
            val selection = field.selection
            return TextWithSelection(field.text.toString(), selection.min, selection.max)
        }

    fun isFormatApplied(format: InlineFormat): Boolean =
        activeTextWithSelection?.let { InlineFormatting.isApplied(it, format) } ?: false

    fun isInsideLink(): Boolean = activeTextWithSelection?.let { InlineFormatting.enclosingLink(it) != null } ?: false

    /** The kind of the selected blocks, or null if they differ ("Mixed") or nothing is selected. */
    val selectedBlockKind: BlockKind?
        get() {
            if (activeBlockId != null) return BlockSyntax.of(blockField.text.toString()).kind
            val bounds = selectionBounds ?: return null
            return (bounds.startIndex..bounds.endIndex).map { BlockSyntax.of(blocks[it].text).kind }.distinct().singleOrNull()
        }

    /** "Turn into": changes the kind of the active block or of every selected block (one operation). */
    fun setBlockKind(kind: BlockKind) {
        if (readOnly) return
        if (activeBlockId != null) {
            editActiveText { input -> BlockFormatting.withKind(input, kind) }
            return
        }
        val bounds = selectionBounds ?: return
        prepareCommand()
        val updated = blocks.toMutableList()
        for (index in bounds.startIndex..bounds.endIndex) {
            val block = updated[index]
            updated[index] = block.copy(text = BlockFormatting.withKind(TextWithSelection(block.text, 0, 0), kind).text)
        }
        val first = updated[bounds.startIndex]
        val last = updated[bounds.endIndex]
        applyCompound(compoundOf(blocks, BlockEditResult(updated, Caret(first.id, 0))))
        setMultiSelection(MultiBlockSelection(Caret(first.id, 0), Caret(last.id, last.text.length)))
    }

    /** The kind of block [blockId] (the handle's menu, which leaves the caret where it is). */
    fun blockKind(blockId: BlockId): BlockKind? =
        if (blockId == activeBlockId) BlockSyntax.of(blockField.text.toString()).kind else blocks.firstOrNull { it.id == blockId }?.let { BlockSyntax.of(it.text).kind }

    /** "Turn into" from a block's handle: changes [blockId]'s kind (one operation); the caret stays where it is. */
    fun setBlockKind(blockId: BlockId, kind: BlockKind) {
        if (readOnly) return
        if (blockId == activeBlockId) {
            setBlockKind(kind)
            return
        }
        prepareCommand()
        val index = indexOf(blockId)
        if (index < 0) return
        val block = blocks[index]
        val updated = blocks.toMutableList()
        updated[index] = block.copy(text = BlockFormatting.withKind(TextWithSelection(block.text, 0, 0), kind).text)
        if (updated[index].text == block.text) return
        applyCompound(compoundOf(blocks, BlockEditResult(updated, caret ?: Caret(blockId, 0))))
    }

    fun clearFormatting() {
        if (readOnly) return
        editActiveText(InlineFormatting::clear)
    }

    /**
     * The selection made a link to [pageId]: its text stays the link's text (custom unless it is the page's title,
     * docs/links.md "Writing links"); inside a link, that link is retargeted.
     */
    fun linkSelection(pageId: PageId, pageTitle: String) {
        if (readOnly) return
        editActiveText { input ->
            if (InlineFormatting.enclosingLink(input) != null) return@editActiveText InlineFormatting.link(input, pageId, pageTitle)
            val result = EditorLinks.linkSelection(input.text, input.selectionStart, input.selectionEnd, page = pageId, pageTitle = pageTitle)
            TextWithSelection(result.text, result.caret, result.caret)
        }
    }

    fun unlinkSelection() {
        if (readOnly) return
        editActiveText(InlineFormatting::unlink)
    }

    /**
     * Set by [PageEditor] while the page is shown: inserts links to pages dragged from the sidebar at a window position
     * (ui-sidebar.md "Drag and drop"); false if no block is laid out there.
     */
    var pageLinkDrop: ((windowPosition: Offset, pages: List<Pair<PageId, String>>) -> Boolean)? = null
        internal set

    /**
     * Pages dropped from the sidebar: links to [pages] (id, title) at [at], separated by spaces (and from the text before
     * and after), as one undo step; the caret goes after the last link.
     */
    fun insertPageLinks(at: Caret, pages: List<Pair<PageId, String>>) {
        if (readOnly) return
        if (pages.isEmpty()) return
        val text = currentText(at.blockId) ?: return
        val offset = at.offset.coerceIn(0, text.length)
        val links = pages.joinToString(" ") { (pageId, title) -> io.hiki.core.markdown.InlineParser.pageLink(title, pageId) }
        val before = if (offset > 0 && !text[offset - 1].isWhitespace()) " " else ""
        val after = if (offset < text.length && !text[offset].isWhitespace()) " " else ""
        val inserted = before + links + after
        val caretOffset = offset + before.length + links.length
        val caretBefore = if (at.blockId == activeBlockId) prepareMenuCommand(at.blockId) else caret
        writeBlockText(at.blockId, TextWithSelection(text.substring(0, offset) + inserted + text.substring(offset), caretOffset, caretOffset), caretBefore)
        if (activeBlockId != at.blockId) activate(at.blockId, CaretPlacement.AtOffset(caretOffset))
        requestFieldFocus()
    }

    /** Gives the editor's field its input focus back (after a bar menu or the link picker closed). */
    fun requestFieldFocus() {
        when {
            activeBlockId != null -> focusTarget?.focusBlockField()
            multiSelection != null -> focusTarget?.focusSelectionField()
            editingCell != null -> editingCell?.focus?.invoke()
            editingCaption != null -> editingCaption?.focus?.invoke()
            titleFocused -> focusTarget?.focusTitle()
        }
    }

    // endregion

    // region Slash menu and `[[` picker (docs/editor.md)

    /**
     * After typing changed the active block from [before] to [after]: opens a menu whose trigger was just typed, or
     * follows the open menu's query, closing it when its trigger is gone, the caret left it or (slash menu) a space
     * ended a query without matches.
     */
    private fun trackInlineMenu(blockId: BlockId, before: String, after: String, selection: FieldRange) {
        val menu = inlineMenu
        if (menu != null && menu.type == InlineMenuType.Tag) {
            val state = if (selection.collapsed && menu.blockId == blockId) TagTyping.state(menu.start, after, selection.start) else TagWordState.Gone
            when (state) {
                is TagWordState.Typing -> if (state.query != menu.query) inlineMenu = menu.copy(query = state.query, highlighted = 0)
                is TagWordState.Ended -> endTagWord(blockId, menu.start, state.word, caretOffset = selection.start)
                TagWordState.Gone -> closeInlineMenu()
            }
            return
        }
        if (menu != null) {
            val query = if (selection.collapsed && menu.blockId == blockId) menuQuery(menu, after, selection.start) else null
            when {
                query == null -> closeInlineMenu()
                menu.type == InlineMenuType.Slash && SlashMenu.closesOn(query) -> closeInlineMenu()
                query != menu.query -> inlineMenu = menu.copy(query = query, highlighted = 0)
            }
            return
        }
        if (!selection.collapsed) return
        val trigger = InlineMenus.openedBy(before, after, selection.start)
        if (trigger == null) {
            openTagMenu(blockId, before, after, selection.start)
            return
        }
        // Settings → Editing → "Slash and link menus": off, "/" and "[[" stay text.
        // Inside an embed the host page draws the menus at this editor's blocks (docs/embeds.md §5 A).
        if (!settings.inlineMenus) return
        val query = InlineMenus.query(trigger, after, selection.start) ?: return
        if (trigger.kind == InlineMenuKind.Slash && SlashMenu.closesOn(query)) return
        startMenuTypingGroup(blockId, after.removeRange(trigger.start, selection.start), trigger.start)
        inlineMenu = InlineMenuState(blockId, trigger, query)
    }

    /** The open menu's query in [text] with the caret at [caret], or null if it should close. */
    private fun menuQuery(menu: InlineMenuState, text: String, caret: Int): String? = when (val trigger = menu.trigger) {
        null -> (TagTyping.state(menu.start, text, caret) as? TagWordState.Typing)?.query
        else -> InlineMenus.query(trigger, text, caret)
    }

    // Tags typed in the text (docs/editor.md §12)

    /**
     * Opens the tag menu when typing just started a `#word` ([TagTyping.openedBy]). Only on pages whose properties
     * have loaded: the tag is planned against the page's rows. A word typed with its ending space in one edit (keys
     * batched into one change) becomes a tag at once. Never on a type's description: it is not a page with tags.
     */
    private fun openTagMenu(blockId: BlockId, before: String, after: String, caret: Int) {
        if (isTypeDescription || properties?.snapshot == null) return
        val start = TagTyping.openedBy(before, after, caret) ?: return
        when (val state = TagTyping.state(start, after, caret)) {
            is TagWordState.Typing -> {
                inlineMenu = InlineMenuState(blockId, InlineMenuType.Tag, start, state.query)
                loadTagCandidates()
            }
            is TagWordState.Ended -> endTagWord(blockId, start, state.word, caretOffset = caret)
            TagWordState.Gone -> Unit
        }
    }

    private fun loadTagCandidates() {
        val properties = properties ?: return
        tagCandidatesJob?.cancel()
        tagCandidatesJob = scope.launch { tagCandidates = properties.workspaceTags() }
    }

    /**
     * A space ended the tag word at [start] (the caret after the space): it becomes a tag in the spelling the
     * workspace already uses, if any. A word that is not a tag (only digits) closes the menu and stays text.
     */
    private fun endTagWord(blockId: BlockId, start: Int, word: String, caretOffset: Int) {
        if (!TagTyping.isTag(word)) {
            closeInlineMenu()
            return
        }
        moveTagToTagsLine(blockId, start, removeEnd = caretOffset, tag = TagSuggestions.spelling(tagCandidates, word))
    }

    /** A tag menu entry was chosen (Enter, Tab, click): the whole word at the `#` becomes that tag. */
    private fun chooseTag(menu: InlineMenuState, entry: InlineMenuEntry) {
        val text = blockField.text.toString()
        val caretOffset = blockField.selection.start
        if (TagTyping.state(menu.start, text, caretOffset) !is TagWordState.Typing) {
            closeInlineMenu()
            return
        }
        val wordEnd = TagTyping.wordEnd(text, caretOffset)
        val tag = when (entry) {
            is InlineMenuEntry.Tag -> entry.name
            is InlineMenuEntry.CreateTag -> entry.name + text.substring(caretOffset, wordEnd)
            else -> return
        }
        moveTagToTagsLine(menu.blockId, menu.start, removeEnd = wordEnd, tag = tag)
    }

    /**
     * Moves the tag `text[start, removeEnd)` of the active block to the page's tags line: one operation (one undo
     * step) that adds [tag] to the tags (planSetTags: deduplicated, appended) and takes the `#word` out of the text
     * ([TagTyping.remove]: no double space left). The typed `#word` is written first as ordinary typing, so undo
     * brings the text back and removes the tag.
     */
    private fun moveTagToTagsLine(blockId: BlockId, start: Int, removeEnd: Int, tag: String) {
        val tagChanges = properties?.planAddTag(tag)
        if (tagChanges == null || activeBlockId != blockId) {
            closeInlineMenu()
            return
        }
        inlineMenu = null
        val caretOffset = blockField.selection.start
        emitPending()
        val index = indexOf(blockId)
        if (index < 0) return
        val block = blocks[index]
        val removal = TagTyping.remove(block.text, start, removeEnd.coerceAtMost(block.text.length))
        localRevision++
        blocks = blocks.replacing(index, block.copy(text = removal.text))
        setFieldContent(removal.text, FieldRange(removal.caret))
        val textChange = Change.BlockEditText(blockId, removal.text, baseTextVersion = block.textVersion)
        pipeline.submit(listOf(textChange) + tagChanges, UndoGrouping.Separate, Caret(blockId, caretOffset), Caret(blockId, removal.caret))
        updateHistoryFlags()
    }

    /**
     * Makes the pending typing start where the trigger was typed: text typed before it (in [textWithoutTrigger]) is
     * written now as its own typing edit, so choosing an entry later writes the trigger, query and result as one undo
     * group that goes back to [textWithoutTrigger].
     */
    private fun startMenuTypingGroup(blockId: BlockId, textWithoutTrigger: String, triggerStart: Int) {
        val pending = pendingTyping ?: return
        if (pending.blockId != blockId) return
        val caretAtTrigger = Caret(blockId, triggerStart)
        if (pending.textBefore != textWithoutTrigger) {
            val block = blocks.firstOrNull { it.id == blockId } ?: return
            // Written as full text: the replica is built again on the store's state once it has it.
            if (replica?.blockId == blockId) replica = null
            localRevision++
            val change = if (blockId == draftBlockId) {
                draftBlockId = null
                Change.BlockCreate(blockId, pageId, block.position, textWithoutTrigger)
            } else {
                Change.BlockEditText(blockId, textWithoutTrigger, baseTextVersion = block.textVersion)
            }
            val grouping = UndoGrouping.Typing(blockId, atMillis = pending.lastKeystrokeMillis, sinceMillis = pending.firstKeystrokeMillis)
            pipeline.submit(listOf(change), grouping, pending.caretBefore, caretAtTrigger)
        }
        val now = nowMillis()
        pendingTyping = PendingTyping(blockId, textWithoutTrigger, caretAtTrigger, now, now)
    }

    /** Esc, a click elsewhere, scrolling: closes the menu and leaves the typed text (it is written as typing). */
    fun closeInlineMenu() {
        if (inlineMenu == null) return
        inlineMenu = null
        restartDebounce()
    }

    /** ↑/↓ in an open menu: moves the highlight, wrapping around. */
    fun moveInlineMenuHighlight(step: Int) {
        val menu = inlineMenu ?: return
        val count = inlineMenuEntries.size
        if (count == 0) return
        inlineMenu = menu.copy(highlighted = ((menu.highlighted + step) % count + count) % count)
    }

    /** Pointer over an entry: it becomes the highlighted one. */
    fun highlightInlineMenuEntry(index: Int) {
        val menu = inlineMenu ?: return
        if (index in inlineMenuEntries.indices && index != menu.highlighted) inlineMenu = menu.copy(highlighted = index)
    }

    /** Enter or Tab in an open menu: runs the highlighted entry. False if there is none ("No results": Enter splits). */
    fun confirmInlineMenu(): Boolean {
        if (readOnly) return false
        syncFromField()
        val menu = inlineMenu ?: return false
        val entry = inlineMenuEntries.getOrNull(menu.highlighted)
        if (entry == null) {
            closeInlineMenu()
            return false
        }
        chooseInlineMenuEntry(entry)
        return true
    }

    /**
     * Runs [entry] of the open menu (click, Enter, Tab), replacing the typed trigger and query: a block kind turns the
     * block ("Turn into"), "Page" and "Create page" create a subpage and link it, a page inserts a link to it, and
     * "Link to page" swaps the `/query` for `[[` and opens the picker. One undo group each, together with the typed
     * trigger and query (see [startMenuTypingGroup]).
     */
    fun chooseInlineMenuEntry(entry: InlineMenuEntry) {
        if (readOnly) return
        syncFromField()
        val menu = inlineMenu ?: return
        val blockId = menu.blockId
        if (activeBlockId != blockId) return
        if (menu.type == InlineMenuType.Tag) {
            chooseTag(menu, entry)
            return
        }
        val caretOffset = blockField.selection.start
        val start = menu.start
        if (menuQuery(menu, blockField.text.toString(), caretOffset) == null) {
            closeInlineMenu()
            return
        }
        runMenuEntry(blockId, entry, start, caretOffset)
    }

    /**
     * Runs [entry] of the docked bar's + menu at [offset] of the active block: as the slash menu's, but nothing was typed
     * into the page for it, so there is no trigger or query to replace. One undo step of its own.
     */
    fun chooseInsertMenuEntry(entry: InlineMenuEntry, offset: Int) {
        if (!canInsert) return
        val blockId = activeBlockId ?: return
        prepareCommand()
        val caretOffset = offset.coerceIn(0, blockField.text.length)
        blockField.edit { selection = FieldRange(caretOffset) }
        syncFromField()
        runMenuEntry(blockId, entry, caretOffset, caretOffset)
    }

    /** Runs a menu's [entry] in [blockId], replacing `[start, caretOffset)` (the typed trigger and query, if any). */
    private fun runMenuEntry(blockId: BlockId, entry: InlineMenuEntry, start: Int, caretOffset: Int) {
        if (entry is InlineMenuEntry.Command && entry.command == SlashCommand.LinkToPage) {
            switchToPagePicker(blockId, start, caretOffset)
            return
        }
        if (entry is InlineMenuEntry.AppCommand && entry.command == AppSlashCommand.File) {
            startFilePicker(blockId, start, caretOffset)
            return
        }
        if (entry is InlineMenuEntry.AppCommand && entry.command == AppSlashCommand.LinkProperty) {
            startLinkProperty(blockId, start, caretOffset)
            return
        }
        if (entry is InlineMenuEntry.AppCommand && (entry.command == AppSlashCommand.Reminder || entry.command == AppSlashCommand.Date)) {
            startDateChip(blockId, start, caretOffset, reminder = entry.command == AppSlashCommand.Reminder)
            return
        }
        inlineMenu = null
        val caretBefore = prepareMenuCommand(blockId)
        val index = indexOf(blockId)
        if (index < 0) return
        val at = Caret(blockId, start)
        if (entry is InlineMenuEntry.AppCommand) {
            val callout = entry.command.callout
            when {
                callout != null -> insertCallout(index, start, caretOffset, callout, caretBefore)
                entry.command == AppSlashCommand.Database -> insertDatabaseBlock(index, start, caretOffset, caretBefore)
                entry.command == AppSlashCommand.Image -> insertImagePlaceholder(index, start, caretOffset, caretBefore)
                entry.command == AppSlashCommand.Embed -> startEmbed(index, start, caretOffset, caretBefore)
                entry.command == AppSlashCommand.Canvas -> insertCanvas(at, caretOffset, caretBefore)
                entry.command == AppSlashCommand.Comment -> startCommentFromSlash(index, start, caretOffset, caretBefore)
            }
            return
        }
        val edit = when (entry) {
            is InlineMenuEntry.AppCommand -> return
            is InlineMenuEntry.Command -> when (val kind = entry.command.blockKind) {
                null -> CompoundEdits.insertSubpage(
                    blocks, at, pageId, PageId.generate(), NEW_PAGE_TITLE, subpagePosition(pageId), replacedEnd = caretOffset,
                )
                else -> CompoundEdits.applySlashBlockKind(blocks, index, start, caretOffset, kind, BlockId.generate())
            }
            is InlineMenuEntry.Page -> CompoundEdits.insertPageLink(blocks, at, caretOffset, entry.page.id, entry.page.title)
            is InlineMenuEntry.CreatePage -> CompoundEdits.insertSubpage(
                blocks, at, pageId, PageId.generate(), entry.title, subpagePosition(pageId), replacedEnd = caretOffset,
            )
            // Only in the tag menu (handled above).
            is InlineMenuEntry.Tag, is InlineMenuEntry.CreateTag -> return
        }
        val insertedTable = (entry as? InlineMenuEntry.Command)?.takeIf { it.command == SlashCommand.Table }?.let {
            edit.result.blocks.firstOrNull { block -> isTableBlock(block.text) && blocks.none { old -> old.id == block.id && old.text == block.text } }
        }
        applyCompound(edit, caretBefore)
        if (insertedTable != null) {
            // A new table: the caret goes into its first header cell (docs/ui-tables.md "Inserting").
            deactivate()
            tableFocusRequest = TableFocusRequest(insertedTable.id, fromEnd = false)
            return
        }
        activate(edit.result.caret.blockId, CaretPlacement.AtOffset(edit.result.caret.offset))
    }

    /**
     * `/canvas` (docs/canvas.md §1): the typed `/query` becomes a link to a new canvas subpage (one undo step, as
     * `/page`), and the new canvas opens ([openPageRequest]).
     */
    private fun insertCanvas(at: Caret, queryEnd: Int, caretBefore: Caret?) {
        val canvasId = PageId.generate()
        val edit = CompoundEdits.insertSubpage(
            blocks, at, pageId, canvasId, NEW_CANVAS_TITLE, subpagePosition(pageId), replacedEnd = queryEnd,
            layout = io.hiki.core.canvas.PageLayout.Canvas,
        )
        applyCompound(edit, caretBefore)
        openPageRequest = canvasId
    }

    /**
     * A page the editor asks its host to open (a canvas just made with `/canvas`); the host opens it and clears this.
     */
    var openPageRequest: PageId? by mutableStateOf(null)

    /**
     * `/database` (ui-databases.md, VISION §4 G1): the `/query` goes; an otherwise empty block becomes the database block
     * (an empty paragraph follows for the caret), else the database block is inserted after it. One undo step. Its
     * settings dialog opens on Source ([io.hiki.app.databases.PageDatabases.markNew]).
     */
    private fun insertDatabaseBlock(index: Int, queryStart: Int, queryEnd: Int, caretBefore: Caret?) {
        val databaseBlocks = databases ?: return
        // One pending database at a time: an earlier one that was never created goes.
        pendingDatabaseId?.let { discardPendingDatabase(it) }
        val block = blocks[index]
        val withoutQuery = block.text.removeRange(queryStart, queryEnd)
        val updated = blocks.toMutableList()
        val empty = io.hiki.core.markdown.BlockSyntax.of(withoutQuery).isEmpty
        val databaseId = BlockId.generate()
        // An otherwise empty block stays (for the caret) and the database comes before it; else the database follows.
        // Not `between(…)` of the neighbours: concurrent inserts can leave two blocks with equal keys (FractionalIndex.nAfter).
        val positions = blocks.map { it.position }
        val position = if (empty) FractionalIndex.at(positions, index) else FractionalIndex.after(positions, index)
        updated[index] = block.copy(text = withoutQuery)
        val caretAfter = Caret(block.id, if (empty) 0 else queryStart)
        databaseBlocks.markNew(databaseId)
        // The `/query` goes like any typing; the database block is only shown (decided V9): nothing is written until
        // the editor's Create database ([createPendingDatabase]), and Cancel leaves no trace ([discardPendingDatabase]).
        val edit = CompoundEdit(BlockEditResult(updated, caretAfter), listOf(CompoundEdits.changesBetween(blocks, updated)))
        applyCompound(edit, caretBefore)
        val pending = Block(databaseId, pageId, position, io.hiki.app.databases.DatabaseBlockText.new(databaseId, pageId, position))
        pendingDatabaseId = databaseId
        blocks = withPending(blocks, pending)
        localRevision++
        activate(caretAfter.blockId, CaretPlacement.AtOffset(caretAfter.offset))
    }

    /** The block `/database` shows but hasn't written yet (ui-databases.md "Creating a database block"). */
    private var pendingDatabaseId: BlockId? = null

    /** [blocks] with [pending] in its place by position (once). */
    private fun withPending(blocks: List<Block>, pending: Block): List<Block> {
        val without = blocks.filter { it.id != pending.id }
        val at = without.indexOfFirst { it.position > pending.position }.let { if (it < 0) without.size else it }
        return without.toMutableList().also { it.add(at, pending) }
    }

    /**
     * Create database: writes the pending block with [text] (the editor's finished configuration) as one `block.create`,
     * one undo step named [label]. Null if [blockId] isn't pending.
     */
    fun createPendingDatabase(blockId: BlockId, text: String, label: String): Deferred<SubmitResult>? {
        if (readOnly) return null
        if (pendingDatabaseId != blockId) return null
        val index = indexOf(blockId)
        if (index < 0) return null
        pendingDatabaseId = null
        val block = blocks[index].copy(text = text)
        blocks = blocks.replacing(index, block)
        localRevision++
        return submitPropertyChanges(listOf(Change.BlockCreate(blockId, pageId, block.position, text)), label)
    }

    /** Cancel of a new database: the pending block goes without a write. False if [blockId] isn't pending. */
    private fun discardPendingDatabase(blockId: BlockId): Boolean {
        if (pendingDatabaseId != blockId) return false
        pendingDatabaseId = null
        blocks = blocks.filter { it.id != blockId }
        localRevision++
        return true
    }

    /**
     * Removes a database block (Cancel of its first settings dialog, the block menu's Delete database): one undo step.
     * Only the block goes; the pages it lists stay. Returns the operation's result (for the snackbar's Undo).
     */
    fun removeDatabaseBlock(blockId: BlockId): Deferred<SubmitResult>? {
        if (readOnly) return null
        if (discardPendingDatabase(blockId) || discardImagePlaceholder(blockId)) return null
        syncFromField()
        val index = indexOf(blockId)
        if (index < 0) return null
        val updated = blocks.toMutableList().also { it.removeAt(index) }
        if (updated.isEmpty()) updated += Block(blockId, pageId, blocks[index].position, "")
        val caretAfter = Caret(updated[(index - 1).coerceIn(0, updated.lastIndex)].id, 0)
        return applyCompound(CompoundEdit(BlockEditResult(updated, caretAfter), listOf(CompoundEdits.changesBetween(blocks, updated))), caret)
    }

    /**
     * The block menus' "Delete block" (every kind, docs/editor.md §14): removes [blockId], one undo step. Deleting the
     * block being edited moves the caret to the end of the block above (the one below for the first); returns the
     * operation's result (for the snackbar's Undo).
     */
    fun deleteBlock(blockId: BlockId): Deferred<SubmitResult>? {
        if (readOnly) return null
        val index = indexOf(blockId)
        if (index < 0) return null
        val wasActive = activeBlockId == blockId
        if (wasActive) deactivate()
        val result = removeDatabaseBlock(blockId)
        if (wasActive) {
            val neighbour = blocks.getOrNull((index - 1).coerceAtLeast(0)) ?: return result
            activate(neighbour.id, CaretPlacement.AtOffset(neighbour.text.length))
        }
        return result
    }

    /** The block menu's "Add block above": an empty text block above [blockId] with the caret in it, one undo step. */
    fun insertBlockAbove(blockId: BlockId) {
        if (readOnly) return
        syncFromField()
        val index = indexOf(blockId)
        if (index < 0) return
        val position = FractionalIndex.at(blocks.map { it.position }, index)
        val inserted = Block(BlockId.generate(), pageId, position, "")
        val updated = blocks.toMutableList().also { it.add(index, inserted) }
        val caretAfter = Caret(inserted.id, 0)
        applyCompound(CompoundEdit(BlockEditResult(updated, caretAfter), listOf(CompoundEdits.changesBetween(blocks, updated))), caret)
        activate(inserted.id, CaretPlacement.AtOffset(0))
    }

    /**
     * Drops [blockId] before the block at [slot] (the blocks' indices before the move; `blocks.size`: at the end), the
     * handle's drag: one `block.move` per moved block, one undo step. A callout's header (or a quote's first block)
     * takes the whole container along, body and nested containers included ([ContainerEditing.movedUnit]), and lands
     * at [dropSlotFor]. A slot next to the moved blocks changes nothing.
     */
    fun moveBlock(blockId: BlockId, slot: Int) {
        if (readOnly) return
        syncFromField()
        val from = indexOf(blockId)
        if (from < 0) return
        val moved = ContainerEditing.move(blocks, from, slot) ?: return
        val caretAfter = caret ?: Caret(blockId, 0)
        applyCompound(CompoundEdit(BlockEditResult(moved, caretAfter), listOf(CompoundEdits.changesBetween(blocks, moved))), caret)
    }

    /**
     * Where [blockId] dragged to [slot] would land ([ContainerEditing.dropSlot]): the drop indicator shows this slot. A
     * container never lands inside another one where it would swallow the blocks after it.
     */
    fun dropSlotFor(blockId: BlockId, slot: Int): Int {
        val from = indexOf(blockId)
        if (from < 0) return slot
        val texts = blocks.map { it.text }
        return ContainerEditing.dropSlot(texts, ContainerEditing.movedUnit(texts, from), slot)
    }

    /**
     * The block menu's "Duplicate" (and Ctrl/⌘+D): a copy of [blockId] directly below it, a callout or quote with its
     * whole body ([ContainerEditing.duplicate]); new ids, one undo step. The caret goes to the end of the copy (a
     * table, image or database copy is not a text field: the caret stays where it was).
     */
    fun duplicateBlock(blockId: BlockId): Boolean {
        if (readOnly) return false
        prepareCommand()
        val index = indexOf(blockId)
        if (index < 0 || isDatabaseBlock(blocks[index].text)) return false
        val caretBefore = caret
        val result = ContainerEditing.duplicate(blocks, index, BlockId::generate)
        val copy = result.blocks.first { it.id == result.caret.blockId }
        val textField = !isTableBlock(copy.text) && !isImageBlock(copy.text)
        val caretAfter = if (textField) result.caret else caretBefore ?: result.caret
        applyCompound(CompoundEdit(BlockEditResult(result.blocks, caretAfter), listOf(CompoundEdits.changesBetween(blocks, result.blocks))), caretBefore)
        if (textField) activate(copy.id, CaretPlacement.AtOffset(copy.text.length))
        return true
    }

    /** The indices of the blocks that move with [blockId] when it is dragged by its handle (a callout with its body). */
    fun movedUnitOf(blockId: BlockId): IntRange? {
        val from = indexOf(blockId)
        if (from < 0) return null
        return ContainerEditing.movedUnit(blocks.map { it.text }, from)
    }

    // region Embeds (docs/embeds.md)

    /** The page's embeds: their sources and resolution; null where embeds aren't offered (a type's description). */
    var embeds: io.hiki.app.embeds.PageEmbeds? by mutableStateOf(null)

    /**
     * Set while this editor is an embed's source editor with the caret in that embed (docs/embeds.md §5 A): its keys
     * keep the caret inside the embed's range ([EmbedEdge]).
     */
    var embedEdge: EmbedEdge? = null

    /**
     * Writes [embedText] (a `hiki-embed` block) in place of [blockId] (the block that held `/embed`): its text becomes
     * the embed when it is empty, else the embed goes right after it. One undo step.
     */
    fun insertEmbed(blockId: BlockId?, embedText: String): BlockId? = insertEmbedSubmitting(blockId, embedText)?.first

    /** [insertEmbed], with the write. */
    private fun insertEmbedSubmitting(blockId: BlockId?, embedText: String): Pair<BlockId, Deferred<SubmitResult>?>? {
        if (readOnly) return null
        prepareCommand()
        val index = blockId?.let(::indexOf)?.takeIf { it >= 0 } ?: blocks.lastIndex
        val target = blocks[index]
        val replaces = target.text.isBlank()
        val updated = blocks.toMutableList()
        val embedId: BlockId
        if (replaces) {
            embedId = target.id
            updated[index] = target.copy(text = embedText)
        } else {
            val position = FractionalIndex.between(target.position, blocks.getOrNull(index + 1)?.position)
            val created = Block(BlockId.generate(), pageId, position, embedText)
            embedId = created.id
            updated.add(index + 1, created)
        }
        if (activeBlockId == embedId) deactivate()
        val submitted = applyCompound(CompoundEdit(BlockEditResult(updated, Caret(embedId, 0)), listOf(CompoundEdits.changesBetween(blocks, updated))), caret)
        if (activeBlockId == embedId) deactivate()
        return embedId to submitted
    }

    /**
     * `/embed` is under way (docs/embeds.md §1.1): the page search, then the range picker, are open for this block (the
     * one that held `/embed`); null otherwise. [EmbedRequest.editing]: Edit range of that embed block.
     */
    var embedRequest: EmbedRequest? by mutableStateOf(null)

    /** Whether the viewer may comment on this page (set by the page; offers `/comment`). */
    var canComment: Boolean by mutableStateOf(false)

    /** `/comment` was chosen: the page opens the composer on this block, then clears it. */
    var commentRequest: BlockId? by mutableStateOf(null)

    /** `/comment`: the trigger and query go (one undo step with them); the page opens a block comment. */
    private fun startCommentFromSlash(index: Int, queryStart: Int, queryEnd: Int, caretBefore: Caret?) {
        val block = blocks[index]
        val updated = blocks.toMutableList()
        updated[index] = block.copy(text = block.text.removeRange(queryStart, queryEnd))
        applyCompound(CompoundEdit(BlockEditResult(updated, Caret(block.id, queryStart)), listOf(CompoundEdits.changesBetween(blocks, updated))), caretBefore)
        commentRequest = block.id
    }

    /** `/embed`: the query goes like any typing; the pickers open; [insertEmbed] writes the embed when one is chosen. */
    private fun startEmbed(index: Int, queryStart: Int, queryEnd: Int, caretBefore: Caret?) {
        val block = blocks[index]
        val updated = blocks.toMutableList()
        updated[index] = block.copy(text = block.text.removeRange(queryStart, queryEnd))
        applyCompound(CompoundEdit(BlockEditResult(updated, Caret(block.id, queryStart)), listOf(CompoundEdits.changesBetween(blocks, updated))), caretBefore)
        deactivate()
        embedRequest = EmbedRequest(block.id, caretOffset = queryStart)
    }

    /**
     * Where this page's blocks are embedded (docs/embeds.md §3.3, decided: a bracket in the margin): one bracket per
     * stretch covered by the same embeds, with the embedding pages this device holds (so only ones the viewer can see).
     */
    suspend fun embeddedInBrackets(): List<io.hiki.core.embeds.EmbedBracket> {
        val references = io.hiki.core.embeds.EmbeddedIn.index(store.embedBlocksOf(pageId))[pageId].orEmpty()
        return io.hiki.core.embeds.EmbeddedIn.bracketRanges(blocks, references)
    }

    /** Edit range: [blockId]'s config becomes [embedText] (one `block.editText`, one undo step). */
    fun replaceEmbed(blockId: BlockId, embedText: String) {
        rewriteBlocks(listOf(blockId)) { text -> if (isEmbedBlock(text)) embedText else text }
    }

    /**
     * Unembed ▸ Convert to copy (§3.2, §6.8): [copies] (the embed's resolved blocks) become ordinary blocks of this page
     * with new ids in place of the embed block; the source is untouched. One undo step.
     */
    fun convertEmbedToCopy(blockId: BlockId, copies: List<String>): Deferred<SubmitResult>? {
        if (readOnly || copies.isEmpty()) return null
        prepareCommand()
        val index = indexOf(blockId)
        if (index < 0) return null
        val positions = FractionalIndex.nBetween(blocks.getOrNull(index - 1)?.position, blocks.getOrNull(index + 1)?.position, copies.size)
        val created = copies.mapIndexed { i, text -> Block(BlockId.generate(), pageId, positions[i], text) }
        val updated = blocks.toMutableList().also {
            it.removeAt(index)
            it.addAll(index, created)
        }
        return applyCompound(CompoundEdit(BlockEditResult(updated, Caret(created.first().id, 0)), listOf(CompoundEdits.changesBetween(blocks, updated))), caret)
    }

    // endregion

    // region Select mode (docs/select-blocks.md)

    /** Select mode: blocks, not text, are selected (checkboxes, the select toolbar); null while it is off. */
    var blockSelect: io.hiki.app.editor.select.BlockSelectState? by mutableStateOf(null)
        private set

    /** A select state over this page's blocks for [purpose] (the range picker builds its own over a source page). */
    fun newBlockSelectState(purpose: io.hiki.app.editor.select.SelectPurpose): io.hiki.app.editor.select.BlockSelectState =
        io.hiki.app.editor.select.BlockSelectState(
            pageId = pageId,
            purpose = purpose,
            order = { blocks.map { it.id } },
            unitOf = { index -> ContainerEditing.movedUnit(blocks.map { it.text }, index) },
            topLevelOf = { index -> containerStructure.getOrNull(index)?.firstOrNull()?.let { it.start until it.end } ?: index..index },
        )

    /**
     * Enters select mode with [blockIds] selected (Shift+click on ⋮, a menu's Select, Esc in a block): the caret and
     * any text selection go; nothing on the page changes. A selection across blocks enters with every block it touches.
     */
    fun enterSelectMode(blockIds: Collection<BlockId> = emptyList()) {
        if (!readOnly) prepareCommand() else closeInlineMenu()
        val touched = selectionBounds?.takeIf { multiSelection != null }?.let { bounds -> (bounds.startIndex..bounds.endIndex).mapNotNull { blocks.getOrNull(it)?.id } }
            ?: listOfNotNull(activeBlockId)
        deactivate()
        selectedImageId = null
        val state = newBlockSelectState(io.hiki.app.editor.select.SelectPurpose.Free)
        state.selectOnly(blockIds.ifEmpty { touched })
        blockSelect = state
    }

    /** Select mode with a state built elsewhere (the range picker's Range purpose over a source page). */
    fun startBlockSelect(state: io.hiki.app.editor.select.BlockSelectState) {
        deactivate()
        blockSelect = state
    }

    /**
     * Embed elsewhere… (select-blocks.md §4, embeds.md §1.2): an embed of [blockIds] (contiguous) appended to the end of
     * [targetPageId] (`block.create` there; one undo step). Returns the result, or null for a gap or nothing selected.
     */
    suspend fun appendEmbedTo(blockIds: Collection<BlockId>, targetPageId: PageId): Deferred<SubmitResult>? {
        val text = embedTextOf(blockIds) ?: return null
        prepareCommand()
        val targetLast = if (targetPageId == pageId) blocks.lastOrNull() else store.loadBlocks(targetPageId).filter { !it.deleted }.sortedWith(io.hiki.core.model.blockOrder).lastOrNull()
        val position = FractionalIndex.between(targetLast?.position, null)
        val created = Block(BlockId.generate(), targetPageId, position, text)
        if (targetPageId == pageId) {
            blocks = blocks + created
            localRevision++
        }
        val result = pipeline.submit(listOf(Change.BlockCreate(created.id, targetPageId, position, text)), UndoGrouping.Separate, caretBefore = null, caretAfter = null)
        updateHistoryFlags()
        return result
    }

    /** The `hiki-embed` text of the contiguous stretch [blockIds] of this page; null with a gap or nothing. */
    fun embedTextOf(blockIds: Collection<BlockId>): String? {
        val wanted = blockIds.toSet()
        val indices = blocks.indices.filter { blocks[it].id in wanted }
        if (indices.isEmpty() || indices.last() - indices.first() + 1 != indices.size) return null
        val range = io.hiki.core.embeds.BlockRange.ofSelection(blocks, indices.first(), indices.last())
        return io.hiki.core.embeds.EmbedConfigCodec.render(io.hiki.core.embeds.EmbedConfig(io.hiki.core.embeds.EmbedSource.of(pageId, range)))
    }

    /** Leaves select mode (the selection is dropped); with [caretAt] the caret goes to the end of that block (Enter). */
    fun leaveSelectMode(caretAt: BlockId? = null) {
        blockSelect = null
        val block = caretAt?.let { id -> blocks.firstOrNull { it.id == id } } ?: return
        if (isDatabaseBlock(block.text) || isTableBlock(block.text) || isImageBlock(block.text) || isEmbedBlock(block.text)) return
        activate(block.id, CaretPlacement.AtOffset(block.text.length))
    }

    /** A database or embed block: never a text field (no caret, ↑/↓ skip it, no merge, no Turn into). */
    private fun isAtomicBlock(text: String): Boolean = isDatabaseBlock(text) || isEmbedBlock(text)

    /** Whether [blockId] is an embed block (its menu: Open source, Edit range, Unembed). */
    fun isEmbed(blockId: BlockId): Boolean = blocks.firstOrNull { it.id == blockId }?.let { isEmbedBlock(it.text) } == true

    /** Whether [text] is an embed block (docs/embeds.md §2.1): atomic like a database block. */
    internal fun isEmbedBlock(text: String): Boolean = io.hiki.core.embeds.EmbedConfigCodec.isEmbedText(text)

    /** [blockIds] that are still on the page, in page order. */
    private fun liveInOrder(blockIds: Collection<BlockId>): List<Block> {
        val wanted = blockIds.toSet()
        return blocks.filter { it.id in wanted }
    }

    /** The selected blocks as Markdown, separated as a copy across blocks is (editor.md §4). */
    fun blocksMarkdown(blockIds: Collection<BlockId>): String =
        io.hiki.core.markdown.MarkdownBlocks.join(liveInOrder(blockIds).map { it.text }, tightLists = false, skipBlank = false)

    /**
     * Select mode's Delete: removes every block of [blockIds] still on the page, one undo step. Returns the operation's
     * result (the snackbar's Undo) and how many blocks went.
     */
    fun deleteBlocks(blockIds: Collection<BlockId>): Pair<Deferred<SubmitResult>?, Int> {
        if (readOnly) return null to 0
        prepareCommand()
        val gone = liveInOrder(blockIds).map { it.id }.toSet()
        if (gone.isEmpty()) return null to 0
        val updated = blocks.filter { it.id !in gone }.toMutableList()
        if (updated.isEmpty()) updated += Block(BlockId.generate(), pageId, FractionalIndex.between(null, null), "")
        val firstGone = blocks.indexOfFirst { it.id in gone }
        val caretAfter = Caret(updated[(firstGone - 1).coerceIn(0, updated.lastIndex)].id, 0)
        val result = applyCompound(CompoundEdit(BlockEditResult(updated, caretAfter), listOf(CompoundEdits.changesBetween(blocks, updated))), null)
        return result to gone.size
    }

    /**
     * Select mode's Duplicate (and Ctrl/⌘+D): copies of [blockIds] right after the last of them, in order, with new
     * ids; one undo step. Returns the copies' ids (they become the selection).
     */
    fun duplicateBlocks(blockIds: Collection<BlockId>): List<BlockId> {
        if (readOnly) return emptyList()
        prepareCommand()
        val originals = liveInOrder(blockIds)
        if (originals.isEmpty()) return emptyList()
        val lastIndex = indexOf(originals.last().id)
        val positions = FractionalIndex.nBetween(blocks[lastIndex].position, blocks.getOrNull(lastIndex + 1)?.position, originals.size)
        val copies = originals.mapIndexed { i, original -> Block(BlockId.generate(), pageId, positions[i], original.text) }
        val updated = blocks.toMutableList().also { it.addAll(lastIndex + 1, copies) }
        applyCompound(CompoundEdit(BlockEditResult(updated, Caret(copies.last().id, 0)), listOf(CompoundEdits.changesBetween(blocks, updated))), null)
        return copies.map { it.id }
    }

    /** Whether [text] can take Turn into and Clear formatting (not a database, embed, table or image block). */
    private fun isTextBlock(text: String): Boolean =
        !isDatabaseBlock(text) && !isEmbedBlock(text) && !isTableBlock(text) && !isImageBlock(text)

    /** Select mode's Turn into: [kind] for each block of [blockIds] that can turn (editor.md §14), one undo step. */
    fun setBlocksKind(blockIds: Collection<BlockId>, kind: BlockKind): Int =
        rewriteBlocks(blockIds) { text -> if (isTextBlock(text)) BlockFormatting.withKind(TextWithSelection(text, 0, 0), kind).text else text }

    /**
     * Select mode's Clear formatting (select-blocks.md §4): inline marks go from every selected text block; links,
     * mentions, inline math and formulas stay, block kinds too. Code, math, divider, database, embed, table and image
     * blocks are skipped. One undo step; returns how many blocks changed.
     */
    fun clearBlocksFormatting(blockIds: Collection<BlockId>): Int =
        rewriteBlocks(blockIds) { text -> if (isTextBlock(text)) io.hiki.core.editing.InlineMarks.clear(text) else text }

    /** The kind every block of [blockIds] has (Turn into's check mark); null when they differ. */
    fun commonKind(blockIds: Collection<BlockId>): BlockKind? = liveInOrder(blockIds).map { BlockSyntax.of(it.text).kind }.distinct().singleOrNull()

    private fun rewriteBlocks(blockIds: Collection<BlockId>, rewrite: (String) -> String): Int {
        if (readOnly) return 0
        prepareCommand()
        val wanted = blockIds.toSet()
        var changed = 0
        val updated = blocks.map { block ->
            if (block.id !in wanted) return@map block
            val text = rewrite(block.text)
            if (text == block.text) block else block.copy(text = text).also { changed++ }
        }
        if (changed == 0) return 0
        applyCompound(compoundOf(blocks, BlockEditResult(updated, Caret(updated.first().id, 0))), null)
        return changed
    }

    /**
     * Select mode's Move to…: [blockIds] go to the end of [targetPageId] in order (`block.move`; comments go along), one
     * undo step. Returns the operation's result and how many blocks moved; nothing when the target is this page.
     */
    suspend fun moveBlocksToPage(blockIds: Collection<BlockId>, targetPageId: PageId): Pair<Deferred<SubmitResult>?, Int> {
        if (readOnly || targetPageId == pageId) return null to 0
        prepareCommand()
        val moving = liveInOrder(blockIds)
        if (moving.isEmpty()) return null to 0
        val targetLast = store.loadBlocks(targetPageId).filter { !it.deleted }.sortedWith(io.hiki.core.model.blockOrder).lastOrNull()
        val positions = FractionalIndex.nBetween(targetLast?.position, null, moving.size)
        val changes = moving.mapIndexed { i, block -> Change.BlockMove(block.id, targetPageId, positions[i]) }
        val gone = moving.map { it.id }.toSet()
        val remaining = blocks.filter { it.id !in gone }
        blocks = remaining.ifEmpty { listOf(newDraft().also { draftBlockId = it.id }) }
        localRevision++
        val result = pipeline.submit(changes, UndoGrouping.Separate, caretBefore = null, caretAfter = null)
        updateHistoryFlags()
        return result to moving.size
    }

    // endregion

    /** Whether [blockId] is a database block (no caret inside; its menu offers Delete database). */
    fun isDatabase(blockId: BlockId): Boolean = blocks.firstOrNull { it.id == blockId }?.let { isDatabaseBlock(it.text) } == true

    /** Whether [text] is a database block: atomic in the editor (no caret inside, ↑/↓ skip it). */
    private fun isDatabaseBlock(text: String): Boolean = io.hiki.core.markdown.BlockSyntax.of(text).isDatabase

    // region Tables (docs/ui-tables.md)

    private fun isTableBlock(text: String): Boolean = io.hiki.core.markdown.TableMarkdown.isTable(text)

    /** Whether [blockId] is a table block (no caret inside; edited cell by cell by [TableBlock]). */
    fun isTable(blockId: BlockId): Boolean = blocks.firstOrNull { it.id == blockId }?.let { isTableBlock(it.text) } == true

    /** A table whose first (or, [fromEnd], last) row should start editing: set by the keyboard and `/table`. */
    data class TableFocusRequest(val blockId: BlockId, val fromEnd: Boolean, val at: CellCaret? = null)

    /** A place in a table's text: the raw [offset] in the cell at [row] and [column]. */
    data class CellCaret(val row: Int, val column: Int, val offset: Int)

    /** Puts the caret [at] a place in the table [blockId]. */
    fun focusTableCell(blockId: BlockId, at: CellCaret) {
        tableFocusRequest = TableFocusRequest(blockId, fromEnd = false, at)
    }

    /** The pending [TableFocusRequest]; the table takes it with [takeTableFocusRequest]. */
    var tableFocusRequest: TableFocusRequest? by mutableStateOf(null)
        private set

    fun takeTableFocusRequest(blockId: BlockId): TableFocusRequest? =
        tableFocusRequest?.takeIf { it.blockId == blockId }?.also { tableFocusRequest = null }

    /** A table cell or the table took focus: the page's undo history is the one the shell uses (as for the fields). */
    fun onTableFocused() = onFocused()

    /**
     * The table cell being edited (ui-tables.md "Markdown in cells"): while no text block is active, the formatting
     * commands ([toggleFormat], the formatting bar, links, Copy) act on its text as on the active block's. Set and
     * cleared by the table ([TableBlock]).
     */
    internal var editingCell: TableCellText? by mutableStateOf(null)

    /** The image caption being edited. Set and cleared by the image. */
    internal var editingCaption: CaptionText? by mutableStateOf(null)

    /** The caption to edit next and where the caret goes; the image takes it. */
    internal var captionEditRequest: CaptionEditRequest? by mutableStateOf(null)

    /** Edits the caption of image [blockId] with the caret at [offset]. */
    internal fun editCaption(blockId: BlockId, offset: Int) {
        if (!readOnly && indexOf(blockId) >= 0) captionEditRequest = CaptionEditRequest(blockId, offset)
    }

    /** Whether a text is being edited that the inline formatting commands act on: the active block or a table cell. */
    internal val canFormatText: Boolean get() = activeBlockId != null || editingCell != null

    /** [transform] applied to the edited cell's text: one table edit, its own undo step (as [editActiveText]). */
    private fun editCellText(cell: TableCellText, transform: (TextWithSelection) -> TextWithSelection) {
        val selection = cell.field.selection
        val before = TextWithSelection(cell.field.text.toString(), selection.min, selection.max)
        val after = transform(before).let { transformed ->
            if (transformed.text == before.text) return@let transformed
            val (refreshed, selected) = refreshLinkSnapshots(transformed.text, FieldRange(transformed.selectionStart, transformed.selectionEnd))
            TextWithSelection(refreshed, selected.start, selected.end)
        }
        if (after == before) return
        cell.write(after)
    }

    /** A cell starts being edited: no text block is active any more (its typing is emitted). */
    fun startTableEditing() {
        if (readOnly) return
        if (activeBlockId != null || multiSelection != null) deactivate()
    }

    /**
     * Typing in a cell: [text] is the whole table's new Markdown. Debounced into one `block.editText` like typing in a
     * text block (one undo step per pause; [breakTableTyping] starts a new one).
     */
    fun typeInTable(blockId: BlockId, text: String) {
        if (readOnly) return
        val index = indexOf(blockId)
        if (index < 0) return
        val block = blocks[index]
        if (block.text == text) return
        val now = nowMillis()
        val pending = pendingTyping
        if (pending == null || pending.blockId != blockId) {
            if (pending != null) emitPending()
            pendingTyping = PendingTyping(blockId, block.text, Caret(blockId, 0), now, now)
        } else {
            pending.lastKeystrokeMillis = now
        }
        blocks = blocks.replacing(index, block.copy(text = text))
        restartDebounce()
        updateHistoryFlags()
    }

    /** Moving to another cell (or leaving the table): the typing so far is written and the next is a new undo step. */
    fun breakTableTyping() = leaveTypingGroup()

    /** A structural table edit (rows, columns, sort, alignment, source view): one `block.editText`, one undo step. */
    fun replaceTable(blockId: BlockId, text: String): Deferred<SubmitResult>? {
        if (readOnly) return null
        prepareCommand()
        val index = indexOf(blockId)
        if (index < 0 || blocks[index].text == text) return null
        val caretAt = Caret(blockId, 0)
        return applyCompound(CompoundEdits.editText(blocks, index, text, caretAt), caretAt)
    }

    /**
     * Writes a spelling correction: [edit] of the text of [key], which must still be [before]. One edit and one undo
     * step; where that text is being edited, the caret goes to the correction's end. False if the text is another one.
     */
    internal fun applyCorrection(key: io.hiki.core.find.FindUnitKey, before: String, edit: io.hiki.app.spelling.SpellEdit): Boolean {
        if (readOnly) return false
        val after = edit.applyTo(before)
        val cell = editingCell
        val isEdited = when (key) {
            is io.hiki.core.find.FindUnitKey.Block -> key.blockId == activeBlockId
            is io.hiki.core.find.FindUnitKey.TableCell -> activeBlockId == null && cell?.key() == key
            is io.hiki.core.find.FindUnitKey.ImageCaption -> return correctCaption(key.blockId, before, edit)
            io.hiki.core.find.FindUnitKey.Title -> return correctTitle(before, edit)
            is io.hiki.core.find.FindUnitKey.Embedded -> return false
        }
        if (isEdited) {
            val field = if (key is io.hiki.core.find.FindUnitKey.Block) blockField else cell?.field ?: return false
            if (field.text.toString() != before) return false
            editActiveText { TextWithSelection(after, edit.caret, edit.caret) }
            return true
        }
        val blockId = if (key is io.hiki.core.find.FindUnitKey.Block) key.blockId else (key as io.hiki.core.find.FindUnitKey.TableCell).blockId
        val stored = blocks.firstOrNull { it.id == blockId }?.text ?: return false
        if (key is io.hiki.core.find.FindUnitKey.Block) {
            if (stored != before) return false
            replaceTable(blockId, after)
            return true
        }
        key as io.hiki.core.find.FindUnitKey.TableCell
        val table = io.hiki.core.markdown.TableMarkdown.parse(stored) ?: return false
        if (key.row >= table.rowCount || key.column >= table.columnCount || table.cell(key.row, key.column) != before) return false
        replaceTable(blockId, io.hiki.core.markdown.TableMarkdown.render(table.withCell(key.row, key.column, after)))
        return true
    }

    private fun correctCaption(blockId: BlockId, before: String, edit: io.hiki.app.spelling.SpellEdit): Boolean {
        val caption = editingCaption?.takeIf { it.blockId == blockId }
        if (caption != null) {
            // Written with the rest of the caption when its editing ends.
            if (caption.field.text.toString() != before) return false
            caption.field.edit {
                replace(edit.start, edit.end, edit.replacement)
                selection = FieldRange(edit.caret)
            }
            return true
        }
        val stored = blocks.firstOrNull { it.id == blockId }?.text ?: return false
        if (io.hiki.core.markdown.ImageMarkdown.parse(stored)?.alt != before) return false
        replaceImage(blockId, io.hiki.core.markdown.ImageMarkdown.withAlt(stored, edit.applyTo(before)) ?: return false)
        return true
    }

    private fun correctTitle(before: String, edit: io.hiki.app.spelling.SpellEdit): Boolean {
        if (titleField.text.toString() != before || edit.applyTo(before).length > PageTitleText.MAX_LENGTH) return false
        // What was typed until now is an undo step of its own.
        leaveTitle()
        editTitleField(edit.start, edit.end, edit.caret, edit.replacement)
        leaveTitle()
        return true
    }

    /** Removes a table block (its block menu's Delete table): one undo step; returns the result for the snackbar. */
    fun removeTableBlock(blockId: BlockId): Deferred<SubmitResult>? = removeDatabaseBlock(blockId)

    /**
     * Leaves a table with the keyboard: ↑ in its first row ([up]) to the end of the block above (the title on top), ↓
     * in its last row or Ctrl+Enter to the start of the block below; a new empty paragraph when there is none.
     */
    fun leaveTable(blockId: BlockId, up: Boolean) {
        leaveTypingGroup()
        val index = indexOf(blockId)
        if (index < 0) return
        val step = if (up) -1 else 1
        var targetIndex = index + step
        // Folded callout bodies are skipped too.
        while (targetIndex in blocks.indices && (isAtomicBlock(blocks[targetIndex].text) || isHidden(targetIndex))) targetIndex += step
        val target = blocks.getOrNull(targetIndex)
        when {
            target == null && up -> if (!isTypeDescription) focusTitleFromFirstBlock(0f)
            target == null -> {
                prepareCommand()
                runCompound(CompoundEdits.exitCodeBlock(blocks, index, BlockId.generate()))
            }
            isTableBlock(target.text) -> tableFocusRequest = TableFocusRequest(target.id, fromEnd = up)
            isImageBlock(target.text) -> selectImage(target.id)
            else -> activate(target.id, CaretPlacement.AtOffset(if (up) target.text.length else 0))
        }
    }

    // endregion

    // region Images (docs/images.md, approved mockup Protiki/images/images.html)

    /** The workspace's files and the device's codec; null: no images (paste, drop and `/image` are not offered). */
    var images: io.hiki.app.images.PageImages? = null
        internal set

    private fun isImageBlock(text: String): Boolean = io.hiki.core.markdown.ImageMarkdown.parse(text) != null

    /** Whether [blockId] is an image block (or the `/image` placeholder): atomic, selected as a whole. */
    fun isImage(blockId: BlockId): Boolean = blocks.firstOrNull { it.id == blockId }?.let { isImageBlock(it.text) } == true

    /** The selected image block (the ring; its keys and handle work), or null. */
    var selectedImageId: BlockId? by mutableStateOf(null)
        private set

    /** An image block that should take focus (selected by the keyboard, inserted, …); [handle]: its height handle. */
    data class ImageFocusRequest(val blockId: BlockId, val handle: Boolean = false)

    var imageFocusRequest: ImageFocusRequest? by mutableStateOf(null)
        private set

    fun takeImageFocusRequest(blockId: BlockId): ImageFocusRequest? =
        imageFocusRequest?.takeIf { it.blockId == blockId }?.also { imageFocusRequest = null }

    /** Selects image [blockId] and gives it focus (no text block stays active). */
    fun selectImage(blockId: BlockId, handle: Boolean = false) {
        if (indexOf(blockId) < 0) return
        if (activeBlockId != null || multiSelection != null) deactivate()
        closeInlineMenu()
        selectedImageId = blockId
        imageFocusRequest = ImageFocusRequest(blockId, handle)
    }

    /** Image [blockId] (or its handle) took focus: it is the selected one, and the page's undo history is the shell's. */
    fun onImageFocused(blockId: BlockId) {
        if (activeBlockId != null || multiSelection != null) deactivate()
        selectedImageId = blockId
        onFocused()
    }

    /** Esc on a selected image, or focus went elsewhere: nothing is selected. */
    fun deselectImage(blockId: BlockId? = null) {
        if (blockId == null || selectedImageId == blockId) selectedImageId = null
    }

    /**
     * ↑ / ← ([up]) or ↓ / → on a selected image: the caret goes to the end of the block above (the start of the one
     * below), an image there is selected, a table entered; ↑ on the first block goes to the title.
     */
    fun leaveImage(blockId: BlockId, up: Boolean) {
        val index = indexOf(blockId)
        if (index < 0) return
        val step = if (up) -1 else 1
        var targetIndex = index + step
        while (targetIndex in blocks.indices && isAtomicBlock(blocks[targetIndex].text)) targetIndex += step
        val target = blocks.getOrNull(targetIndex)
        when {
            target == null -> if (up && !isTypeDescription) {
                deselectImage()
                focusTitleFromFirstBlock(0f)
            }
            isTableBlock(target.text) -> {
                deselectImage()
                tableFocusRequest = TableFocusRequest(target.id, fromEnd = up)
            }
            else -> activate(target.id, CaretPlacement.AtOffset(if (up) target.text.length else 0))
        }
    }

    /** The image's own edit (height, alt text, a replaced file): one `block.editText`, one undo step. */
    fun replaceImage(blockId: BlockId, text: String): Deferred<SubmitResult>? {
        if (readOnly) return null
        prepareCommand()
        val index = indexOf(blockId)
        if (index < 0 || blocks[index].text == text) return null
        val caretAt = Caret(blockId, 0)
        return applyCompound(CompoundEdits.editText(blocks, index, text, caretAt), caretAt)
    }

    /**
     * Backspace ([forward] false), Delete, Cut or the menu's Delete on image [blockId]: removes it (one undo step) and
     * goes on at the end of the block above (Delete: the start of the one below), an image there selected. Returns the
     * operation's result (for the snackbar's Undo); null for the `/image` placeholder, which was never written.
     */
    fun removeImageBlock(blockId: BlockId, forward: Boolean = false): Deferred<SubmitResult>? {
        if (readOnly) return null
        val index = indexOf(blockId)
        if (index < 0) return null
        deselectImage(blockId)
        val result = removeDatabaseBlock(blockId)
        val target = if (forward) {
            blocks.getOrNull(index)?.let { it to false } ?: blocks.getOrNull(index - 1)?.let { it to true }
        } else {
            blocks.getOrNull(index - 1)?.let { it to true } ?: blocks.getOrNull(index)?.let { it to false }
        }
        if (target != null) {
            val (block, atEnd) = target
            if (isImageBlock(block.text)) {
                selectImage(block.id)
            } else if (isTableBlock(block.text)) {
                tableFocusRequest = TableFocusRequest(block.id, fromEnd = atEnd)
            } else if (!isAtomicBlock(block.text)) {
                activate(block.id, CaretPlacement.AtOffset(if (atEnd) block.text.length else 0))
            }
        }
        return result
    }

    /** Enter on a selected image ([text] empty), or typing on it: a new paragraph after it with [text], the caret at its end. */
    fun insertParagraphAfterImage(blockId: BlockId, text: String = "") {
        if (readOnly) return
        prepareCommand()
        val index = indexOf(blockId)
        if (index < 0) return
        // Not `between(…)` of the neighbours: concurrent inserts can leave equal keys (FractionalIndex.nAfter).
        val position = FractionalIndex.after(blocks.map { it.position }, index)
        val inserted = Block(BlockId.generate(), pageId, position, text)
        val updated = blocks.toMutableList().also { it.add(index + 1, inserted) }
        val caretAfter = Caret(inserted.id, text.length)
        deselectImage(blockId)
        applyCompound(CompoundEdit(BlockEditResult(updated, caretAfter), listOf(CompoundEdits.changesBetween(blocks, updated))), Caret(blockId, 0))
        activate(inserted.id, CaretPlacement.AtOffset(text.length))
    }

    /** Where pasted, dropped or picked images go (approved mockup "Inserting"). */
    sealed interface ImageInsertTarget {
        /** Into the empty paragraph [blockId] (the image takes its place) or the `/image` placeholder. */
        data class Replace(val blockId: BlockId) : ImageInsertTarget

        /** After [blockId]. */
        data class After(val blockId: BlockId) : ImageInsertTarget

        /** Before the block at [slot] (`blocks.size`: at the end): a drop between blocks. */
        data class AtSlot(val slot: Int) : ImageInsertTarget
    }

    /**
     * Where a paste goes now: into an empty paragraph being edited or the selected placeholder, after the paragraph
     * being edited or the selected image; else at the end of the page.
     */
    fun imageInsertTarget(): ImageInsertTarget {
        val active = activeBlockId?.let { id -> blocks.firstOrNull { it.id == id } }
        if (active != null) {
            val text = if (active.id == activeBlockId) blockField.text.toString() else active.text
            return if (BlockSyntax.of(text).isEmpty && !BlockSyntax.of(text).kind.isFenced) ImageInsertTarget.Replace(active.id) else ImageInsertTarget.After(active.id)
        }
        selectedImageId?.let { selected ->
            if (indexOf(selected) >= 0) return if (selected == pendingImageId) ImageInsertTarget.Replace(selected) else ImageInsertTarget.After(selected)
        }
        return ImageInsertTarget.AtSlot(blocks.size)
    }

    /**
     * Writes new image blocks [markdowns] (from [io.hiki.storage.files.PageFiles.insert]) at [target], one undo step:
     * an empty paragraph or the placeholder becomes the first image; an empty paragraph follows when the images end
     * the page. The last image is selected. Returns its id.
     */
    fun insertImageBlocks(markdowns: List<String>, target: ImageInsertTarget): BlockId? {
        if (readOnly) return null
        if (markdowns.isEmpty()) return null
        val caretBefore = caret
        prepareCommand()
        val updated = blocks.toMutableList()
        val created = ArrayList<BlockId>()
        var insertAt: Int
        when (target) {
            is ImageInsertTarget.Replace -> {
                val index = indexOf(target.blockId)
                if (index < 0) return insertImageBlocks(markdowns, ImageInsertTarget.AtSlot(blocks.size))
                if (target.blockId == pendingImageId) {
                    // The placeholder is written now, as the first image (it never existed in the store).
                    pendingImageId = null
                    val placeholder = blocks[index]
                    updated.removeAt(index)
                    blocks = updated.toList()
                    updated.add(index, placeholder.copy(text = markdowns.first()))
                } else {
                    updated[index] = updated[index].copy(text = markdowns.first())
                }
                created += updated[index].id
                insertAt = index + 1
            }
            is ImageInsertTarget.After -> insertAt = indexOf(target.blockId).let { if (it < 0) updated.size else it + 1 }
            is ImageInsertTarget.AtSlot -> insertAt = target.slot.coerceIn(0, updated.size)
        }
        val remaining = if (target is ImageInsertTarget.Replace && created.isNotEmpty()) markdowns.drop(1) else markdowns
        for (markdown in remaining) {
            val position = FractionalIndex.at(updated.map { it.position }, insertAt)
            val block = Block(BlockId.generate(), pageId, position, markdown)
            updated.add(insertAt, block)
            created += block.id
            insertAt++
        }
        if (insertAt == updated.size) {
            // The images end the page: an empty paragraph after them, for the caret.
            updated.add(Block(BlockId.generate(), pageId, FractionalIndex.between(updated.last().position, null), ""))
        }
        val lastImage = created.last()
        applyCompound(CompoundEdit(BlockEditResult(updated, Caret(lastImage, 0)), listOf(CompoundEdits.changesBetween(blocks, updated))), caretBefore)
        selectImage(lastImage)
        return lastImage
    }

    /** The `/image` placeholder shown and not written (the database's pattern): filled by a file, or it goes. */
    var pendingImageId: BlockId? by mutableStateOf(null)
        private set

    /** Whether [blockId] is the `/image` placeholder ("Add an image": Upload, paste or drop). */
    fun isImagePlaceholder(blockId: BlockId): Boolean = blockId == pendingImageId

    /**
     * `/image`: the `/query` goes; the placeholder comes before an otherwise empty block (it stays for the caret), else
     * after the block. Nothing is written until an image fills it ([insertImageBlocks] with [ImageInsertTarget.Replace]).
     */
    private fun insertImagePlaceholder(index: Int, queryStart: Int, queryEnd: Int, caretBefore: Caret?) {
        pendingImageId?.let { discardImagePlaceholder(it) }
        val block = blocks[index]
        val withoutQuery = block.text.removeRange(queryStart, queryEnd)
        val updated = blocks.toMutableList()
        val empty = BlockSyntax.of(withoutQuery).isEmpty
        val positions = blocks.map { it.position }
        val position = if (empty) FractionalIndex.at(positions, index) else FractionalIndex.after(positions, index)
        updated[index] = block.copy(text = withoutQuery)
        val caretAfter = Caret(block.id, if (empty) 0 else queryStart)
        applyCompound(CompoundEdit(BlockEditResult(updated, caretAfter), listOf(CompoundEdits.changesBetween(blocks, updated))), caretBefore)
        val placeholderId = BlockId.generate()
        pendingImageId = placeholderId
        blocks = withPending(blocks, Block(placeholderId, pageId, position, io.hiki.app.images.ImagePlaceholder.TEXT))
        localRevision++
        selectImage(placeholderId)
    }

    /** The placeholder goes without a write (Delete, Esc on it, another `/image`). False if [blockId] isn't it. */
    fun discardImagePlaceholder(blockId: BlockId): Boolean {
        if (pendingImageId != blockId) return false
        pendingImageId = null
        deselectImage(blockId)
        blocks = blocks.filter { it.id != blockId }
        localRevision++
        return true
    }

    // endregion

    /** The page's database blocks (ui-databases.md); set by [PageEditing] when the store supports them. */
    var databases: io.hiki.app.databases.PageDatabases? = null
        internal set

    /** "Link to page": the `/query` becomes `[[` (still typing of the same group) and the page picker opens there. */
    private fun switchToPagePicker(blockId: BlockId, start: Int, caretOffset: Int) {
        inlineMenu = null
        blockField.edit {
            replace(start, caretOffset, InlineMenus.PAGE_LINK_TRIGGER)
            selection = FieldRange(start + InlineMenus.PAGE_LINK_TRIGGER.length)
        }
        syncFromField()
        inlineMenu = InlineMenuState(blockId, InlineTrigger(InlineMenuKind.PageLink, start), query = "")
        restartDebounce()
    }

    /**
     * Before a menu command: the pending typing (the trigger and query) is not written on its own; the command writes
     * the block's final text in its place. A never-saved draft is created first with the text before the trigger (no
     * undo step). Returns the caret before the trigger was typed, for the command's undo group.
     */
    private fun prepareMenuCommand(blockId: BlockId): Caret? {
        debounceJob?.cancel()
        debounceJob = null
        val pending = pendingTyping
        if (pending == null || pending.blockId != blockId) {
            prepareCommand()
            return caret
        }
        pendingTyping = null
        // The typed trigger and query are never written: their ops must not stay in the replica.
        if (replica?.blockId == blockId) replica = null
        if (blockId == draftBlockId) {
            val block = blocks.firstOrNull { it.id == blockId }
            draftBlockId = null
            if (block != null) pipeline.submit(listOf(Change.BlockCreate(blockId, pageId, block.position, pending.textBefore)), null, null, null)
        }
        return pending.caretBefore
    }

    /** After a reload: the open menu's trigger may have gone with the store's text. */
    private fun revalidateInlineMenu() {
        val menu = inlineMenu ?: return
        val selection = blockField.selection
        val query = if (menu.blockId == activeBlockId && selection.collapsed) {
            menuQuery(menu, blockField.text.toString(), selection.start)
        } else {
            null
        }
        if (query == null) closeInlineMenu() else if (query != menu.query) inlineMenu = menu.copy(query = query, highlighted = 0)
    }

    // endregion

    // region The inline page title (docs/editor.md, "Page title")

    /**
     * Input transformation of [titleField]: one line, at most [PageTitleText.MAX_LENGTH] characters. A single inserted
     * line break (Enter from a soft keyboard) moves into the first block instead; pasted line breaks become spaces.
     */
    val titleInputTransformation: InputTransformation = InputTransformation {
        if (changes.changeCount == 0) return@InputTransformation
        // Read only: no text change gets in by any path (keys, IME, paste, cut, the web's input).
        if (readOnly) {
            revertAllChanges()
            return@InputTransformation
        }
        // The web may place a keystroke at an older caret (StaleWebCaret).
        StaleWebCaret.repair(this, composing = titleField.composition != null)
        val inserted = insertedTexts()
        if (activeBlockId != null) {
            // Keys typed right after Enter or ↓, before the block's field has focus (it is composed a frame later, and
            // the web moves DOM focus later still): they belong to the block, not to the title.
            // What was added, as the difference of the whole text (the web's input may resend the field's whole text).
            val typed = insertedBetween(originalText.toString(), asCharSequence().toString())
            revertAllChanges()
            if (typed == "\n") fieldInputs.trySend(FieldInput.Enter) else if (typed.isNotEmpty()) fieldInputs.trySend(FieldInput.ReplaceSelection(typed))
            return@InputTransformation
        }
        if (inserted.size == 1 && inserted[0] == "\n" && changes.getOriginalRange(0).length == 0) {
            revertAllChanges()
            fieldInputs.trySend(FieldInput.TitleEnter)
            return@InputTransformation
        }
        val text = asCharSequence().toString()
        val (cleaned, caret) = PageTitleText.afterEdit(text, selection.end)
        if (cleaned != text) {
            replace(0, length, cleaned)
            selection = FieldRange(caret)
        }
    }

    /** The page's title as stored (via the page tree); the field follows it unless the user's own text is pending. */
    fun onStoredTitle(storedTitle: String) {
        latestStoredTitle = storedTitle
        // Live titles (docs/rtc-r5.md §6): the replica follows the store's row (with ids), not the page tree's text.
        val replicaNow = titleReplica
        if (replicaNow != null) {
            if (replicaNow.shown.text != storedTitle || replicaNow.heldBack != null) scheduleTitleReload()
            return
        }
        if (pendingTitle != null) return
        // The field already means this title (e.g. it shows "Hello " for "Hello" while the caret is after the space).
        if (PageTitleText.stored(titleField.text.toString()) == storedTitle) return
        val displayed = PageTitleText.displayed(storedTitle)
        setTitleFieldText(displayed, FieldRange(displayed.length))
    }

    /** Picks up typing in [titleField] (called by the UI on every change of its text). */
    fun syncFromTitleField() {
        val text = titleField.text.toString()
        if (text == observedTitleText) {
            // A composition that ended without changing the text: held-back remote edits go into the field now.
            if (titleReplica?.heldBack != null && titleField.composition == null) releaseTitleHeldBack()
            return
        }
        observedTitleText = text
        val now = nowMillis()
        val pending = pendingTitle
        if (pending == null) pendingTitle = PendingTitle(now, now, titleReplica?.confirmedTitle ?: pageTitle(pageId)) else pending.lastKeystrokeMillis = now
        // Live titles (docs/rtc-r5.md §6): the edit becomes ops of this device at once.
        titleReplica?.let { current ->
            val selection = titleField.selection
            if (!current.recordTyping(text, selection.end.takeIf { selection.collapsed }, store.deviceId, store.textClocks)) {
                titleReplica = null
                scheduleTitleReload()
            }
        }
        titlePreview(pageId, PageTitleText.stored(text))
        restartTitleDebounce()
        updateHistoryFlags()
        if (titleReplica?.heldBack != null && titleField.composition == null) releaseTitleHeldBack()
    }

    fun onTitleFocusChanged(focused: Boolean) {
        if (titleFocused == focused) return
        titleFocused = focused
        if (focused) {
            // The title and a block are never edited at once.
            if (activeBlockId != null || multiSelection != null) deactivate()
        } else {
            // Commit on blur, and show the title as it is stored ("Hello " becomes "Hello").
            syncFromTitleField()
            // Live titles (docs/rtc-r5.md §6): spaces at the ends go as an ordinary edit, end first, then start (two
            // deletions, never a replace of the whole title).
            if (titleReplica != null && !readOnly) {
                val text = titleField.text.toString()
                val trailing = text.length - text.trimEnd().length
                if (trailing > 0) editTitleField(text.length - trailing, text.length, caret = text.length - trailing)
                val leading = titleField.text.length - titleField.text.toString().trimStart().length
                if (leading > 0) editTitleField(0, leading, caret = 0)
            }
            emitPendingTitle()
            pipeline.breakTypingGroup()
            val displayed = PageTitleText.displayed(PageTitleText.stored(titleField.text.toString()))
            if (titleReplica == null && displayed != titleField.text.toString()) setTitleFieldText(displayed, FieldRange(displayed.length))
        }
        onFieldFocusChanged(focused)
    }

    fun onTitleLayout(layout: TextLayoutResult) {
        titleLayout = layout
    }

    /** Enter in the title: commit it and continue at the start of the first block (an empty page's draft block). */
    fun titleEnter() {
        if (readOnly) return
        leaveTitle()
        activate(blocks.first().id, CaretPlacement.AtOffset(0))
    }

    /** ↓ in the title: on its last line, continue in the first block's first line at the same x. False otherwise. */
    fun titleDown(): Boolean {
        val layout = titleLayout
        val caret = titleField.selection.start
        val x = if (layout == null) {
            0f
        } else {
            val offset = caret.coerceIn(0, layout.layoutInput.text.length)
            if (layout.getLineForOffset(offset) != layout.lineCount - 1) return false
            layout.getHorizontalPosition(offset, usePrimaryDirection = true)
        }
        leaveTitle()
        activate(blocks.first().id, CaretPlacement.AtHorizontalPosition(x, VerticalEdge.FirstLine))
        return true
    }

    /** ↑ on the first block's first line: the title's last line at [x] (its end if not laid out yet). */
    private fun focusTitleFromFirstBlock(x: Float) {
        deactivate()
        val text = titleField.text.toString()
        val layout = titleLayout?.takeIf { it.layoutInput.text.text == text }
        val offset = if (layout == null || text.isEmpty()) {
            text.length
        } else {
            val lastLine = layout.lineCount - 1
            layout.getOffsetForPosition(Offset(x, (layout.getLineTop(lastLine) + layout.getLineBottom(lastLine)) / 2))
        }
        setTitleFieldText(text, FieldRange(offset))
        focusTarget?.focusTitle()
    }

    /** Edits the title with the caret at [offset]. */
    internal fun focusTitleAt(offset: Int) {
        if (readOnly || isTypeDescription) return
        deactivate()
        val text = titleField.text.toString()
        setTitleFieldText(text, FieldRange(offset.coerceIn(0, text.length)))
        focusTarget?.focusTitle()
    }

    /** Moving from the title into the blocks: its text is written now and its typing group ends. */
    private fun leaveTitle() {
        syncFromTitleField()
        emitPendingTitle()
        pipeline.breakTypingGroup()
    }

    private fun setTitleFieldText(text: String, selection: FieldRange) {
        val clamped = FieldRange(selection.start.coerceIn(0, text.length), selection.end.coerceIn(0, text.length))
        if (titleField.text.toString() != text || titleField.selection != clamped) {
            titleField.edit {
                if (asCharSequence().toString() != text) replace(0, length, text)
                this.selection = clamped
            }
        }
        titleField.undoState.clearHistory()
        observedTitleText = text
    }

    private fun restartTitleDebounce() {
        titleDebounceJob?.cancel()
        titleDebounceJob = scope.launch {
            delay(TEXT_DEBOUNCE_MILLIS)
            emitPendingTitle()
        }
    }

    /** Emits the typed title as one `page.rename` in the page's undo scope (idle timeout, blur, Enter, undo, flush). */
    fun emitPendingTitle() {
        titleDebounceJob?.cancel()
        titleDebounceJob = null
        val pending = pendingTitle ?: return
        pendingTitle = null
        val grouping = UndoGrouping.TitleTyping(pageId, atMillis = pending.lastKeystrokeMillis, sinceMillis = pending.firstKeystrokeMillis)
        val current = titleReplica?.takeIf { it.shown.text == TitleReplica.storedTextOf(titleField.text.toString()) }
        if (current != null) {
            // Live titles (docs/rtc-r5.md §6): the ops typed since the last emit, as one `page.titleDelta`.
            if (!current.unemitted.isEmpty) {
                val merged = current.heldBack ?: current.shown
                if (current.heldBack == null && merged.text == current.confirmedTitle) {
                    // Typing ended where it began: nothing is written; the replica goes with its ops (as for blocks). The
                    // next one is the title as last read (the store has nothing newer of this editor), or the store's.
                    val loaded = loadedTitleState?.copy()?.takeIf { it.text == merged.text }
                    titleReplica = loaded?.let { TitleReplica(it, null, it.text, TextDelta(it.seedVersion)) }
                    if (titleReplica == null) scheduleTitleReload()
                } else {
                    val delta = current.unemitted
                    delta.inserts.lastOrNull()?.let { last -> lastEmittedTitleId = CharId(last.id.replica, last.id.clock + last.text.length - 1) }
                    current.unemitted = TextDelta(merged.seedVersion)
                    current.confirmedTitle = merged.text
                    pipeline.submit(listOf(Change.PageTitleDelta(pageId, delta)), grouping, caretBefore = null, caretAfter = null)
                }
            }
            updateHistoryFlags()
            return
        }
        // No replica: one rename (the writer turns it into a delta of this device's own ids, docs/rtc.md §2.4); the store
        // will then hold ids a replica built before it doesn't know.
        titleReplica = null
        val newTitle = PageTitleText.stored(titleField.text.toString())
        val currentTitle = pageTitle(pageId)
        if (currentTitle != null && newTitle != currentTitle) {
            pipeline.submit(listOf(Change.PageRename(pageId, newTitle)), grouping, caretBefore = null, caretAfter = null)
        }
        updateHistoryFlags()
    }

    /** Replaces `start until end` of the title field by [replacement], as the user's edit (recorded and debounced like typing). */
    private fun editTitleField(start: Int, end: Int, caret: Int, replacement: String = "") {
        titleField.edit {
            replace(start, end, replacement)
            selection = FieldRange(caret)
        }
        titleField.undoState.clearHistory()
        syncFromTitleField()
    }

    /** Follows the store's page row once it has caught up (see [followStoredTitle]). */
    private var titleReload: Job? = null

    private fun scheduleTitleReload() {
        if (titleReload?.isActive == true) return
        titleReload = scope.launch {
            store.awaitIdle()
            store.loadPage(pageId)?.let(::followStoredTitle)
        }
    }

    /**
     * Brings the title up to the store's [page] row (docs/rtc-r5.md §6, as [followStore] for the active block): its
     * title state with the unemitted local edits integrated on top, patched into the field (or held back while an IME
     * composition lasts). Without a readable state, or when typed text can't be integrated, the replica goes and the
     * title follows the page tree as before live titles.
     */
    private fun followStoredTitle(page: Page) {
        if (isTypeDescription) return
        var fresh = PageTitles.stateOf(page)
        if (fresh == null) {
            titleReplica = null
            loadedTitleState = null
            return
        }
        // The store hasn't caught up with this editor's last title write: wait for the next reload.
        if (lastEmittedTitleId?.let(fresh::contains) == false) return
        val fieldText = titleField.text.toString()
        val current = titleReplica?.takeIf { TitleReplica.shows(fieldText, it.shown.text) }
        val pending = pendingTitle
        titleReplica = null
        val unemitted: TextDelta
        if (current != null && (current.unemitted.isEmpty || fresh.applyDelta(current.unemitted) is TextDeltaResult.Applied)) {
            unemitted = current.unemitted
        } else {
            // No ids to integrate (typed before the replica existed) or they are lost: redo the typing as a diff if it was
            // made on the stored title; with no typing, simply follow the store. Otherwise the old rule: the typed title
            // stays and is written as a rename.
            val typedOn = current?.confirmedTitle ?: pending?.titleBefore
            val typed = pending != null || (current != null && !current.unemitted.isEmpty)
            if (typed && typedOn != page.title) {
                loadedTitleState = PageTitles.stateOf(page)
                return
            }
            fresh = PageTitles.stateOf(page) ?: return
            val local = TitleReplica.storedTextOf(fieldText)
            unemitted = if (!typed || fresh.text == local) TextDelta(fresh.seedVersion) else fresh.diffToDelta(local, store.deviceId, clocks = store.textClocks)
        }
        val next = TitleReplica(fresh, null, page.title, unemitted)
        // What the field shows, with ids: the replica's, or (nothing typed) the title as last loaded, so the caret follows
        // its characters instead of keeping its number.
        val shownBefore = current?.shown ?: loadedTitleState?.takeIf { pending == null && TitleReplica.shows(fieldText, it.text) }
        loadedTitleState = PageTitles.stateOf(page)
        if (TitleReplica.fieldTextOf(fresh.text) != fieldText) {
            if (titleField.composition != null && shownBefore != null) {
                // Any programmatic edit would end the composition (docs/rtc.md §4.3): the field waits for it to end.
                next.shown = shownBefore
                next.heldBack = fresh
            } else {
                patchTitleField(shownBefore, fresh)
            }
        }
        titleReplica = next
    }

    /** Writes the remote title edits held back during an IME composition into the field (it ended). */
    private fun releaseTitleHeldBack() {
        val current = titleReplica ?: return
        val held = current.heldBack ?: return
        current.heldBack = null
        if (TitleReplica.fieldTextOf(current.shown.text) != titleField.text.toString()) {
            titleReplica = null
            scheduleTitleReload()
            return
        }
        patchTitleField(current.shown, held)
        current.shown = held
    }

    /**
     * Shows [to] in the title field: minimal replaces back to front in one edit, the selection mapped by character ids
     * from [from] (what the field showed, null when unknown: the caret goes to the end), the field's own undo history
     * cleared (someone else's edit is not the field's to undo).
     */
    private fun patchTitleField(from: BlockText?, to: BlockText) {
        val fieldText = titleField.text.toString()
        val text = TitleReplica.fieldTextOf(to.text)
        val hunks = if (from != null) TitleReplica.hunks(from, to, fieldText) else listOf(RemoteTextPatch.Hunk(0, fieldText.length, text))
        val selection = if (from != null && TitleReplica.fieldTextOf(from.text) == fieldText) TitleReplica.mapSelection(from, to, titleField.selection) else FieldRange(text.length)
        titleField.edit {
            for (hunk in hunks.asReversed()) replace(hunk.start, hunk.end, hunk.text)
            if (asCharSequence().toString() != text) replace(0, length, text)
            this.selection = FieldRange(selection.start.coerceIn(0, text.length), selection.end.coerceIn(0, text.length))
        }
        titleField.undoState.clearHistory()
        observedTitleText = text
        // The page tree shows the title being typed until it is written (StorePageTreeStore.previewTitle).
        titlePreview(pageId, if (pendingTitle != null) PageTitleText.stored(text) else null)
    }

    // endregion

    // region Inline formulas (docs/editor.md §13, ui-databases.md "Properties and formulas in page text")

    /** The live values of this page's inline formulas, by code; filled by the editor while it is shown. */
    val formulaValues = InlineFormulaValues()

    /** The code field of an inline formula, open for a new formula (`{=` typed) or a chip's "Edit formula". */
    sealed interface FormulaEdit {
        val blockId: BlockId

        /** `{=` typed at [open] in the active block: Done turns it into `{= code }`, Esc leaves it as typed. */
        data class New(override val blockId: BlockId, val open: Int) : FormulaEdit

        /** A chip's Edit formula: Done replaces [formula]'s code. */
        data class Existing(override val blockId: BlockId, val formula: InlineFormula) : FormulaEdit
    }

    /** The open code field of an inline formula, or null. */
    var formulaEdit: FormulaEdit? by mutableStateOf(null)
        private set

    /** A chip whose popover is open: [formula] of block [blockId]. */
    data class OpenChip(val blockId: BlockId, val formula: InlineFormula)

    /** The chip popover that is open, or null. */
    var openChip: OpenChip? by mutableStateOf(null)
        private set

    /** Where `/link-property` inserts (its picker is open), or null. */
    var linkPropertyAt: Caret? by mutableStateOf(null)
        private set

    /** The text of block [blockId] as the user sees it (the field's for the active block). */
    private fun currentText(blockId: BlockId): String? =
        if (blockId == activeBlockId) blockField.text.toString() else blocks.firstOrNull { it.id == blockId }?.text

    /** [selection] of the active field moved out of chips: a caret to the chip's edge in its direction, a selection grown. */
    private fun snapToChips(text: String, selection: FieldRange): FieldRange {
        // Links are atomic like chips (docs/links.md): the caret skips them, a selection takes them whole.
        val ranges = EditorLinks.atomicRanges(text)
        if (ranges.isEmpty()) return selection
        if (selection.collapsed) {
            val forward = observedBlockId != activeBlockId || selection.start >= observedSelection.start
            return FieldRange(EditorLinks.snapCaret(ranges, selection.start, forward))
        }
        val (start, end) = EditorLinks.snapSelection(ranges, selection.min, selection.max)
        return if (selection.reversed) FieldRange(end, start) else FieldRange(start, end)
    }

    /** Typing `{=` (D9.2): the code field opens there; its `{=` stays unwritten until Done or Esc (one undo step). */
    private fun openFormulaField(blockId: BlockId, before: String, after: String, caret: Int) {
        // Values and the code field need the engine (databases); without it `{=` stays text.
        if (databases == null) return
        val open = InlineFormulas.openedBy(before, after, caret) ?: return
        startMenuTypingGroup(blockId, after.removeRange(open, caret), open)
        openChip = null
        formulaEdit = FormulaEdit.New(blockId, open)
    }

    /**
     * The code field's Done with [code]: a new formula replaces its `{=` (blank code removes it), an existing one gets
     * the new code (blank removes the chip). One undo step, with the typed `{=`.
     */
    fun submitFormula(code: String) {
        if (readOnly) return
        val edit = formulaEdit ?: return
        formulaEdit = null
        when (edit) {
            is FormulaEdit.New -> {
                if (activeBlockId != edit.blockId) {
                    restartDebounce()
                    return
                }
                val text = blockField.text.toString()
                val caretOffset = blockField.selection.start
                if (!text.startsWith(io.hiki.core.markdown.InlineParser.FORMULA_OPEN, edit.open)) {
                    restartDebounce()
                    return
                }
                val caretBefore = prepareMenuCommand(edit.blockId)
                val result = InlineFormulas.insert(text, edit.open, caretOffset.coerceAtLeast(edit.open + 2), code)
                writeBlockText(edit.blockId, result, caretBefore)
            }
            is FormulaEdit.Existing -> {
                val text = currentText(edit.blockId) ?: return
                val formula = InlineFormulas.of(text).firstOrNull { it.raw == edit.formula.raw && it.source == edit.formula.source } ?: return
                if (code.trim() == formula.source.trim()) return
                if (edit.blockId == activeBlockId) syncFromField()
                prepareCommand()
                writeBlockText(edit.blockId, InlineFormulas.replace(text, formula, code), caret)
            }
        }
        requestFieldFocus()
    }

    /** Esc in the code field: a new formula's `{=` stays as typed; an edit changes nothing. */
    fun cancelFormula() {
        val edit = formulaEdit ?: return
        formulaEdit = null
        if (edit is FormulaEdit.New) restartDebounce()
        requestFieldFocus()
    }

    /** Opens the code field on [formula] of [blockId] (a chip's Edit formula). */
    fun editFormula(blockId: BlockId, formula: InlineFormula) {
        if (readOnly) return
        openChip = null
        formulaEdit = FormulaEdit.Existing(blockId, formula)
    }

    /** One text command on [blockId]: [result] becomes its text (one undo step) and, if active, the field's. */
    private fun writeBlockText(blockId: BlockId, written: TextWithSelection, caretBefore: Caret?) {
        if (readOnly) return
        val index = indexOf(blockId)
        if (index < 0) return
        val result = refreshLinkSnapshots(written.text, FieldRange(written.selectionStart, written.selectionEnd)).let { (text, selection) ->
            TextWithSelection(text, selection.start, selection.end)
        }
        if (blocks[index].text == result.text) return
        val edit = CompoundEdits.editText(blocks, index, result.text, Caret(blockId, result.selectionStart))
        applyCompound(edit, caretBefore)
        if (blockId == activeBlockId) setFieldContent(result.text, FieldRange(result.selectionStart, result.selectionEnd))
    }

    /** Clicking a chip (or Enter with it selected): its popover opens. */
    fun openChipPopover(blockId: BlockId, formula: InlineFormula) {
        closeInlineMenu()
        openChip = OpenChip(blockId, formula)
    }

    fun closeChipPopover() {
        if (openChip == null) return
        openChip = null
        requestFieldFocus()
    }

    /** The chip the active field's selection is exactly (Enter opens it), or null. */
    fun selectedChip(): InlineFormula? {
        val selection = blockField.selection
        if (activeBlockId == null || selection.collapsed) return null
        return InlineFormulas.of(blockField.text.toString()).firstOrNull { it.raw.start == selection.min && it.raw.end == selection.max }
    }

    // region Links (docs/links.md; approved mockup Protiki/links/links.html)

    /** A link whose popover is open: [link] (raw, at opening) of block [blockId]. */
    data class OpenLink(val blockId: BlockId, val link: EditorLink)

    /** The link popover that is open, or null. */
    var openLink: OpenLink? by mutableStateOf(null)
        private set

    /** The link picker for the selection (Ctrl/Cmd+K with text selected) is open. */
    var isLinkPickerOpen: Boolean by mutableStateOf(false)
        private set

    /** A code block's language field has the focus: its Esc goes back to the code, not into select mode. */
    var isCodeLanguageFocused: Boolean by mutableStateOf(false)

    /** The current title of [pageId] for links (null: unknown or in the trash, a broken link). */
    fun linkTitle(pageId: PageId): String? = pageTitle(pageId)

    /** A click on a link (or Enter with it selected, or Ctrl/Cmd+K on it): its popover opens. */
    fun openLinkPopover(blockId: BlockId, link: EditorLink) {
        closeInlineMenu()
        openChip = null
        isLinkPickerOpen = false
        if (blockId == activeBlockId) syncFromField()
        openLink = OpenLink(blockId, link)
    }

    /** Esc in the popover: closes it without saving; the link is selected again (the mockup's one press). */
    fun closeLinkPopover() {
        val open = openLink ?: return
        openLink = null
        if (open.blockId == activeBlockId) {
            val link = currentLink(open) ?: return requestFieldFocus()
            blockField.edit { selection = FieldRange(link.raw.start, link.raw.end) }
            syncFromField()
        }
        requestFieldFocus()
    }

    /** The link of [open] in its block's current text (it may have moved), or null if it is gone. */
    fun currentLink(open: OpenLink): EditorLink? {
        val text = currentText(open.blockId) ?: return null
        val links = EditorLinks.of(text)
        return links.firstOrNull { it == open.link } ?: links.firstOrNull { it.raw.start == open.link.raw.start && it.kind == open.link.kind }
    }

    /**
     * The popover's Done (or a click outside): the link gets target [page] (or [url]) and the entered [text]; one undo
     * step, nothing when unchanged. The caret goes after the link.
     */
    fun submitLinkEdit(text: String, page: PageId? = null, url: String? = null) {
        if (readOnly) return
        val open = openLink ?: return
        openLink = null
        val link = currentLink(open)
        if (link != null) {
            val blockText = currentText(open.blockId)!!
            val result = EditorLinks.edit(blockText, link, text, page = page, pageTitle = page?.let(pageTitle), url = url)
            if (result.text != blockText) {
                if (open.blockId == activeBlockId) syncFromField()
                val caretBefore = if (open.blockId == activeBlockId) { prepareCommand(); caret } else caret
                writeBlockText(open.blockId, TextWithSelection(result.text, result.caret, result.caret), caretBefore)
            } else if (open.blockId == activeBlockId) {
                blockField.edit { selection = FieldRange(link.raw.end) }
                syncFromField()
            }
        }
        requestFieldFocus()
    }

    /** The popover's Remove link: the link becomes its shown text (one undo step). */
    fun removeOpenLink() {
        if (readOnly) return
        val open = openLink ?: return
        openLink = null
        val link = currentLink(open) ?: return requestFieldFocus()
        val blockText = currentText(open.blockId)!!
        val result = EditorLinks.unlink(blockText, link, EditorLinks.shownText(link, pageTitle))
        if (open.blockId == activeBlockId) {
            syncFromField()
            prepareCommand()
        }
        writeBlockText(open.blockId, TextWithSelection(result.text, result.caret, result.caret), caret)
        requestFieldFocus()
    }

    /** The link the active field's selection is exactly (Enter and Ctrl/Cmd+K open it), or null. */
    fun selectedLink(): EditorLink? {
        val selection = blockField.selection
        if (activeBlockId == null || selection.collapsed) return null
        return EditorLinks.of(blockField.text.toString()).firstOrNull { it.raw.start == selection.min && it.raw.end == selection.max }
    }

    /**
     * Ctrl/Cmd+K in the editor: on a selected link its popover, with text selected the link picker. False without a
     * selection (the shell's search opens, as before).
     */
    fun linkShortcut(): Boolean {
        // Inside an embed too: the host page draws the popover and picker at this editor's blocks (docs/embeds.md §5 A).
        val cell = editingCell
        if (activeBlockId == null && cell != null) {
            // A cell has no link popover; with text selected the picker links it (ui-tables.md "Markdown in cells").
            if (cell.field.selection.collapsed) return false
            closeInlineMenu()
            isLinkPickerOpen = true
            return true
        }
        val blockId = activeBlockId ?: return false
        selectedLink()?.let { link ->
            openLinkPopover(blockId, link)
            return true
        }
        if (blockField.selection.collapsed) return false
        syncFromField()
        closeInlineMenu()
        isLinkPickerOpen = true
        return true
    }

    fun closeLinkPicker() {
        isLinkPickerOpen = false
    }

    /** The selection made a web link to [url] (the picker's "Web address", a URL pasted over it). */
    fun linkSelectionToUrl(url: String) {
        if (readOnly) return
        editActiveText { input ->
            val result = EditorLinks.linkSelection(input.text, input.selectionStart, input.selectionEnd, url = url)
            TextWithSelection(result.text, result.caret, result.caret)
        }
    }

    /**
     * [text] with every default page link's snapshot label refreshed to its target's current title (docs/links.md
     * "Refreshed on edit"), and [selection] moved along; used whenever the editor writes a block anyway.
     */
    private fun refreshLinkSnapshots(text: String, selection: FieldRange): Pair<String, FieldRange> {
        val (withFiles, moved) = refreshFileSnapshots(text, selection)
        if (!withFiles.contains("hiki:page/")) return withFiles to moved
        val refreshed = io.hiki.core.markdown.PageLinkSyntax.refreshSnapshots(withFiles, pageTitle)
        if (refreshed == withFiles) return withFiles to moved
        return refreshed to shiftedBy(
            io.hiki.core.markdown.PageLinkSyntax.linksIn(withFiles).map { it.raw },
            io.hiki.core.markdown.PageLinkSyntax.linksIn(refreshed).map { it.raw },
            moved,
        )
    }

    /** The same for the names in file chips (docs/files.md §3). */
    private fun refreshFileSnapshots(text: String, selection: FieldRange): Pair<String, FieldRange> {
        val controller = files ?: return text to selection
        val before = io.hiki.core.markdown.FileLinkSyntax.linksIn(text)
        if (before.isEmpty()) return text to selection
        val refreshed = io.hiki.core.markdown.FileLinkSyntax.refreshSnapshots(text, controller::currentNameOf)
        if (refreshed == text) return text to selection
        return refreshed to shiftedBy(before.map { it.raw }, io.hiki.core.markdown.FileLinkSyntax.linksIn(refreshed).map { it.raw }, selection)
    }

    /** The caret is never inside a link: each end of [selection] moves by the length changes of the links before it. */
    private fun shiftedBy(before: List<TextRange>, after: List<TextRange>, selection: FieldRange): FieldRange {
        fun moved(offset: Int): Int {
            var delta = 0
            for (index in before.indices) {
                if (index >= after.size || before[index].end > offset) break
                delta += after[index].length - before[index].length
            }
            return offset + delta
        }
        return FieldRange(moved(selection.start), moved(selection.end))
    }

    // endregion

    /**
     * Backspace right after a chip or link selects it whole (approved links mockup: select, then delete); with exactly
     * such an item selected it goes (one undo step). False: an ordinary Backspace.
     */
    fun deleteChipBackward(): Boolean = if (readOnly) true else selectOrDeleteAtomic(backward = true)

    /** Delete right before a chip or link: selects it; a second Delete removes it. False: an ordinary Delete. */
    fun deleteChipForward(): Boolean = if (readOnly) true else selectOrDeleteAtomic(backward = false)

    private fun selectOrDeleteAtomic(backward: Boolean): Boolean {
        if (activeBlockId == null) return false
        syncFromField()
        val text = blockField.text.toString()
        val selection = blockField.selection
        val ranges = EditorLinks.atomicRanges(text)
        if (ranges.isEmpty()) return false
        if (!selection.collapsed) {
            if (ranges.none { it.start == selection.min && it.end == selection.max }) return false
            editActiveText { input -> TextWithSelection(input.text.removeRange(input.selectionStart, input.selectionEnd), input.selectionStart, input.selectionStart) }
            return true
        }
        val item = EditorLinks.itemToSelect(ranges, selection.start, backward) ?: return false
        blockField.edit { this.selection = if (backward) FieldRange(item.end, item.start) else FieldRange(item.start, item.end) }
        syncFromField()
        return true
    }

    /** A click on a rendered inline formula of the active field: the caret goes to [rawOffset] (in its source). */
    fun enterMath(rawOffset: Int) {
        if (readOnly) return
        if (activeBlockId == null) return
        blockField.edit { selection = FieldRange(rawOffset.coerceIn(0, length)) }
        syncFromField()
        requestFieldFocus()
    }

    /** ← right after inline math or → right before it: the caret steps into its source (ui-math.md). False if none. */
    fun stepIntoMath(left: Boolean): Boolean {
        val selection = blockField.selection
        if (activeBlockId == null || !selection.collapsed) return false
        val target = InlineMath.stepInto(blockField.text.toString(), selection.start, left) ?: return false
        blockField.edit { this.selection = FieldRange(target) }
        syncFromField()
        return true
    }

    /** ← right after a chip or → right before one: the caret jumps over it. False if there is none. */
    fun moveOverChip(left: Boolean): Boolean {
        val selection = blockField.selection
        if (activeBlockId == null || !selection.collapsed) return false
        val text = blockField.text.toString()
        val item = EditorLinks.atomicRanges(text).firstOrNull { if (left) it.end == selection.start else it.start == selection.start } ?: return false
        blockField.edit { this.selection = FieldRange(if (left) item.start else item.end) }
        syncFromField()
        return true
    }

    /** `/link-property` chosen: its `/query` goes (still the menu's typing) and the picker opens at the caret. */
    private fun startLinkProperty(blockId: BlockId, start: Int, caretOffset: Int) {
        inlineMenu = null
        blockField.edit {
            replace(start, caretOffset, "")
            selection = FieldRange(start)
        }
        syncFromField()
        linkPropertyAt = Caret(blockId, start)
    }

    /** The `/link-property` picker's last step: inserts `{= "label" + page(…).getProperty(…) }` (one undo step). */
    fun insertLinkedProperty(label: String?, pageId: PageId, path: List<io.hiki.core.model.PropertyId>) {
        if (readOnly) return
        val at = linkPropertyAt ?: return
        linkPropertyAt = null
        val text = currentText(at.blockId) ?: return
        val inserted = InlineFormulas.linkPropertyText(label, pageId, path)
        val offset = at.offset.coerceIn(0, text.length)
        val caretBefore = if (at.blockId == activeBlockId) prepareMenuCommand(at.blockId) else caret
        val after = offset + inserted.length
        writeBlockText(at.blockId, TextWithSelection(text.substring(0, offset) + inserted + text.substring(offset), after, after), caretBefore)
        if (activeBlockId != at.blockId) activate(at.blockId, CaretPlacement.AtOffset(after))
        requestFieldFocus()
    }

    // region File chips (docs/ui-files.md)

    /** The workspace's files (io.hiki.app.data.HikiSession); null: chips show their stored names and nothing adds files. */
    var files: io.hiki.app.files.FilesController? = null

    /** Whether files can be put into this page: not into a type's description or a read-only page. */
    val takesFiles: Boolean get() = files != null && !isTypeDescription && !readOnly

    /** The `/file` menu: at [at], searching [query] first (what was typed after `/file `). */
    data class FilePickerRequest(val at: Caret, val query: String)

    /** The open `/file` menu, or null. */
    var filePicker: FilePickerRequest? by mutableStateOf(null)
        private set

    private fun startFilePicker(blockId: BlockId, start: Int, caretOffset: Int) {
        inlineMenu = null
        val typed = blockField.text.substring(start.coerceAtMost(caretOffset), caretOffset).removePrefix("/")
        blockField.edit {
            replace(start, caretOffset, "")
            selection = FieldRange(start)
        }
        syncFromField()
        filePicker = FilePickerRequest(Caret(blockId, start), AppSlashMenu.fileSearchIn(typed).orEmpty())
        files?.reload()
    }

    /** The menu closed: without a choice the text goes on where the caret was. */
    fun closeFilePicker() {
        if (filePicker == null) return
        filePicker = null
        restartDebounce()
        requestFieldFocus()
    }

    /**
     * Puts the chips [markdowns] into the text at the caret (the block or table cell being edited, replacing a selection),
     * else at [fallback], else in a new paragraph at the end. A space follows, so typing goes on. One undo step.
     */
    fun insertFileChips(markdowns: List<String>, fallback: Caret? = null) {
        if (readOnly || markdowns.isEmpty()) return
        val chips = markdowns.joinToString(" ")
        fun insertedIn(text: String, start: Int, end: Int): TextWithSelection {
            val lead = if (start > 0 && !text[start - 1].isWhitespace() && text[start - 1] !in "([{“\"") " " else ""
            val inserted = lead + chips + if (text.getOrNull(end)?.isWhitespace() == true) "" else " "
            val after = start + inserted.length
            return TextWithSelection(text.substring(0, start) + inserted + text.substring(end), after, after)
        }
        val active = activeBlockId
        val holdsText = active != null && !BlockSyntax.of(blockField.text.toString()).kind.isFenced
        if (holdsText || (active == null && editingCell != null)) {
            editActiveText { input -> insertedIn(input.text, input.selectionStart, input.selectionEnd) }
            requestFieldFocus()
            return
        }
        val at = fallback?.takeIf { caret -> blocks.any { it.id == caret.blockId && holdsInlineText(it.text) } }
        if (at != null) {
            val text = currentText(at.blockId) ?: return
            val offset = at.offset.coerceIn(0, text.length)
            val written = insertedIn(text, offset, offset)
            prepareCommand()
            writeBlockText(at.blockId, written, caret)
            activate(at.blockId, CaretPlacement.AtOffset(written.selectionStart))
            return
        }
        insertFileParagraph(markdowns, slot = active?.let { indexOf(it) + 1 } ?: blocks.size)
    }

    /** The chips [markdowns] in a paragraph of their own before the block at [slot] (a drop between blocks). */
    fun insertFileParagraph(markdowns: List<String>, slot: Int) {
        if (readOnly || markdowns.isEmpty()) return
        val caretBefore = caret
        prepareCommand()
        val insertAt = slot.coerceIn(0, blocks.size)
        val block = Block(BlockId.generate(), pageId, FractionalIndex.at(blocks.map { it.position }, insertAt), markdowns.joinToString(" ") + " ")
        val updated = blocks.toMutableList().also { it.add(insertAt, block) }
        val after = Caret(block.id, block.text.length)
        applyCompound(CompoundEdit(BlockEditResult(updated, after), listOf(CompoundEdits.changesBetween(blocks, updated))), caretBefore)
        activate(block.id, CaretPlacement.AtOffset(after.offset))
    }

    private fun holdsInlineText(text: String): Boolean {
        val kind = BlockSyntax.of(text).kind
        return !kind.isFenced && kind != BlockKind.Divider && kind != BlockKind.Table && kind != BlockKind.Image && EmbedConfigCodec.parse(text) == null
    }

    /** The file chip that is exactly the field's selection, or null (Enter opens it, like a click). */
    internal fun selectedFile(): io.hiki.core.markdown.FileLinkInfo? {
        val selection = blockField.selection
        if (activeBlockId == null || selection.collapsed) return null
        return io.hiki.core.markdown.FileLinkSyntax.linksIn(blockField.text.toString()).firstOrNull { it.raw.start == selection.min && it.raw.end == selection.max }
    }

    /** A click on a file chip (or Enter with it selected): its details, under [anchor] in the window. */
    internal fun openFileChip(blockId: BlockId, link: io.hiki.core.markdown.FileLinkInfo, anchor: androidx.compose.ui.unit.IntRect) {
        closeInlineMenu()
        if (blockId == activeBlockId) syncFromField()
        files?.details = io.hiki.app.files.FileDetails(
            link.fileId, link.name, pageId, anchor, io.hiki.app.files.FileChipKey(blockId.value, link.raw.start),
            onRemove = if (readOnly) null else ({ removeFileChip(blockId, link.raw.start, link.fileId) }),
        )
    }

    /** "Remove from this page": the chip leaves the text, with the space after it when one is left over. */
    private fun removeFileChip(blockId: BlockId, start: Int, fileId: io.hiki.core.files.FileId) {
        if (readOnly) return
        val text = currentText(blockId) ?: return
        val removed = withoutFileChip(text, start, fileId) ?: return
        val caretBefore = if (blockId == activeBlockId) prepareMenuCommand(blockId) else caret
        writeBlockText(blockId, TextWithSelection(removed, start, start), caretBefore)
    }

    // endregion

    // region Date and reminder chips (docs/scheduler.md §2.1)

    /** The Remind me popover's subject: a new chip at a caret (`/remind`, `/date`), or a chip that was clicked. */
    sealed interface DateChipEdit {
        val blockId: BlockId

        /** `/remind` ([reminder]) or `/date` at [at]; the typed `/query` is already gone. */
        data class New(val at: Caret, val reminder: Boolean) : DateChipEdit {
            override val blockId: BlockId get() = at.blockId
        }

        /** The chip `[…](hiki:date/…)` at raw [sourceStart] until [sourceEnd] of [blockId]. */
        data class Existing(override val blockId: BlockId, val sourceStart: Int, val sourceEnd: Int, val link: io.hiki.core.reminders.DateLink) : DateChipEdit
    }

    /** The open Remind me popover's subject, or null. */
    var dateChipEdit: DateChipEdit? by mutableStateOf(null)
        private set

    private fun startDateChip(blockId: BlockId, start: Int, caretOffset: Int, reminder: Boolean) {
        inlineMenu = null
        blockField.edit {
            replace(start, caretOffset, "")
            selection = FieldRange(start)
        }
        syncFromField()
        dateChipEdit = DateChipEdit.New(Caret(blockId, start), reminder)
    }

    /** A click on a date chip: its popover (the block stays as it is). */
    internal fun openDateChip(blockId: BlockId, date: PlacedDate) {
        dateChipEdit = DateChipEdit.Existing(blockId, date.sourceStart, date.sourceEnd, date.link)
    }

    /**
     * The popover's choice: [markdown] (a `[label](hiki:date/…)` chip) is inserted at the new chip's place, or replaces
     * the clicked chip when its text is still there (one undo step). A space follows a new chip so typing goes on.
     */
    fun setDateChip(markdown: String) {
        val edit = dateChipEdit ?: return
        dateChipEdit = null
        if (readOnly) return
        val text = currentText(edit.blockId) ?: return
        val caretBefore = if (edit.blockId == activeBlockId) prepareMenuCommand(edit.blockId) else caret
        when (edit) {
            is DateChipEdit.New -> {
                val offset = edit.at.offset.coerceIn(0, text.length)
                val inserted = if (text.getOrNull(offset)?.isWhitespace() == true) markdown else "$markdown "
                val after = offset + inserted.length
                writeBlockText(edit.blockId, TextWithSelection(text.substring(0, offset) + inserted + text.substring(offset), after, after), caretBefore)
                if (activeBlockId != edit.blockId) activate(edit.blockId, CaretPlacement.AtOffset(after))
                requestFieldFocus()
            }
            is DateChipEdit.Existing -> {
                if (edit.sourceEnd > text.length || io.hiki.core.reminders.DateLinks.spansIn(text.substring(edit.sourceStart, edit.sourceEnd)).isEmpty()) return
                val after = edit.sourceStart + markdown.length
                writeBlockText(edit.blockId, TextWithSelection(text.substring(0, edit.sourceStart) + markdown + text.substring(edit.sourceEnd), after, after), caretBefore)
            }
        }
    }

    /** "Remove": the clicked chip leaves the text (its reminder is cancelled on the server by the commit). */
    fun removeDateChip() {
        val edit = dateChipEdit as? DateChipEdit.Existing ?: return
        dateChipEdit = null
        if (readOnly) return
        val text = currentText(edit.blockId) ?: return
        if (edit.sourceEnd > text.length) return
        val caretBefore = if (edit.blockId == activeBlockId) prepareMenuCommand(edit.blockId) else caret
        val removedEnd = if (text.getOrNull(edit.sourceEnd) == ' ' && (edit.sourceStart == 0 || text[edit.sourceStart - 1] == ' ')) edit.sourceEnd + 1 else edit.sourceEnd
        writeBlockText(edit.blockId, TextWithSelection(text.substring(0, edit.sourceStart) + text.substring(removedEnd), edit.sourceStart, edit.sourceStart), caretBefore)
    }

    /** The popover closed without a choice. */
    fun cancelDateChip() {
        val edit = dateChipEdit ?: return
        dateChipEdit = null
        if (edit is DateChipEdit.New) {
            restartDebounce()
            requestFieldFocus()
        }
    }

    // endregion

    /** The picker closed without a choice: the `/query` is gone, nothing else changes. */
    fun cancelLinkProperty() {
        if (linkPropertyAt == null) return
        linkPropertyAt = null
        restartDebounce()
        requestFieldFocus()
    }

    // endregion

    // region Page properties (properties/, docs/ui-properties.md)

    /** The page's properties under the title; set by [PageEditing] when the store supports them. */
    var properties: PagePropertiesState? = null
        internal set

    /**
     * Queues a properties operation in order with the editor's own, as one undo step of this page (so Ctrl+Z and the
     * undo buttons undo property edits too). The text being typed is emitted first, so it stays its own step.
     */
    fun submitPropertyChanges(changes: List<Change>, label: String? = null): Deferred<SubmitResult>? {
        if (readOnly) return null
        emitPending()
        emitPendingTitle()
        return pipeline.submit(changes, UndoGrouping.Separate, caretBefore = null, caretAfter = null, label = label)
    }

    /**
     * Submits a database block's changes (databases.md D1: `database.set`s, cell edits, + New) as one operation and one
     * undo step. Each `database.set` is applied to the block's text here at once (as core applies it), so the block
     * shows its new configuration before the store commits; undo and remote changes reload the text from the store.
     * [label] names the undo step ("Undone: Edit grade", databases.md D10.1 proposed 67).
     */
    fun submitDatabaseChanges(changes: List<Change>, label: String? = null): Deferred<SubmitResult>? {
        if (readOnly) return null
        val sets = changes.filterIsInstance<Change.DatabaseSet>()
        if (sets.isNotEmpty()) {
            var updated = blocks
            for (set in sets) {
                val index = updated.indexOfFirst { it.id == set.blockId }
                if (index < 0) continue
                val block = updated[index]
                val config = io.hiki.core.databases.parseDatabaseBlock(block.text) ?: continue
                val changed = runCatching { io.hiki.core.databases.withField(config, set.field, set.value) }.getOrNull() ?: continue
                updated = updated.replacing(index, block.copy(text = io.hiki.core.databases.renderDatabaseBlock(changed)))
            }
            blocks = updated
            localRevision++
        }
        return submitPropertyChanges(changes, label)
    }

    // region Iterations (docs/ui-iterations.md)

    /**
     * Set on the read-only editor of an old iteration (docs/ui-iterations.md §4): its frozen properties under the title
     * and its database blocks as frozen tables. Null on every live page.
     */
    var snapshotPresentation: io.hiki.app.iterations.SnapshotPresentation? = null

    /**
     * A restore (docs/iterations.md §9): the page's blocks become [target] (in that order, with those positions and
     * texts), the title [title] when given, together with [extraChanges] (property values, rows), as **one** undo step
     * labelled [label]. Blocks of [target] this page no longer has are created with new ids (TEMPORARY: core's
     * `IterationRestore.plan` revives them under their old ids with `block.restore`). Null when nothing changes.
     */
    fun restoreBlocks(target: List<Block>, title: String?, extraChanges: List<Change>, label: String): Deferred<SubmitResult>? {
        if (readOnly) return null
        prepareCommand()
        emitPendingTitle()
        deactivate()
        val currentById = blocks.associateBy { it.id }
        val restored = target.map { block ->
            val current = currentById[block.id]
            if (current != null) current.copy(text = block.text, position = block.position) else block.copy(id = BlockId.generate(), pageId = pageId, textVersion = 0, textState = null)
        }
        val blockChanges = io.hiki.core.operations.CompoundEdits.changesBetween(blocks, restored)
        val titleChange = title?.takeIf { it != pageTitle(pageId) }?.let { listOf(Change.PageRename(pageId, it)) }.orEmpty()
        val changes = titleChange + blockChanges + extraChanges
        if (changes.isEmpty()) return null
        if (blockChanges.isNotEmpty()) {
            blocks = restored.ifEmpty { listOf(newDraft().also { draft -> draftBlockId = draft.id }) }
            localRevision++
        }
        // Large pages: several operations, one undo step (as compound edits are chunked).
        var first: Deferred<SubmitResult>? = null
        changes.chunked(io.hiki.core.operations.OperationLimits.MAX_CHANGES_PER_OPERATION).forEachIndexed { index, chunk ->
            val grouping = if (index == 0) UndoGrouping.Separate else UndoGrouping.ContinuePrevious
            val submitted = pipeline.submit(chunk, grouping, caretBefore = null, caretAfter = null, label = label)
            if (index == 0) first = submitted
        }
        updateHistoryFlags()
        return first
    }

    // endregion

    // region Find & replace (docs/ui-find-replace.md §6)

    /**
     * The page as find sees it now: the title as the title field shows it (none on a type's description page), the
     * blocks with the text typed so far. Typing is not written by this (the search is read-only).
     */
    fun findPage(): io.hiki.core.find.FindPage {
        syncFromField()
        val title = if (isTypeDescription) null else PageTitleText.displayed(PageTitleText.stored(titleField.text.toString()))
        return io.hiki.core.find.FindPage(title, blocks.filter { it.id != draftBlockId || it.text.isNotEmpty() }, readOnly)
    }

    /**
     * Replace / Replace all (§6.2, §6.3): the typing in the active block and the title is written first (so it is in
     * the snapshot), then [plan] plans from the page **as it is now** (§6.4) and its edits go out as **one** compound
     * operation and **one** undo step labelled [label] (chunked like a large paste when it is big, still one group):
     * `block.editText` per changed block (full text on its text version: the writer turns it into a diff delta, so others'
     * concurrent typing merges, operations.md §1.2), a `page.rename` for the title, and the embedded blocks' source edits.
     * Refused (null) on a read-only page. Returns the plan with the first operation's result (for the snackbar's Undo).
     */
    fun replaceFound(label: String, plan: (io.hiki.core.find.FindPage) -> io.hiki.core.find.FindReplacePlan?): FindReplaceWrite? {
        if (readOnly) return null
        prepareCommand()
        syncFromTitleField()
        emitPendingTitle()
        val planned = plan(findPage()) ?: return null
        if (planned.isEmpty) return FindReplaceWrite(planned, null)
        val updated = blocks.map { block -> planned.blockTexts[block.id]?.let { text -> block.copy(text = text) } ?: block }
        val blockChanges = io.hiki.core.operations.CompoundEdits.changesBetween(blocks, updated)
        val storedTitle = pageTitle(pageId)
        val newTitle = planned.title?.let(PageTitleText::stored)?.take(PageTitleText.MAX_LENGTH)?.takeIf { it != storedTitle }
        val titleChange = newTitle?.let { listOf(Change.PageRename(pageId, it)) }.orEmpty()
        val embeddedChanges = planned.embeddedEdits.map { edit -> Change.BlockEditText(edit.blockId, edit.text, baseTextVersion = edit.baseTextVersion) }
        val changes = titleChange + blockChanges + embeddedChanges
        if (changes.isEmpty()) return FindReplaceWrite(planned, null)
        val caretBefore = caret
        if (blockChanges.isNotEmpty()) {
            val activeBefore = activeBlockId?.let { id -> blocks.firstOrNull { it.id == id } }
            blocks = updated
            localRevision++
            // The field shows the active block's new text, its caret mapped through the edit.
            val activeAfter = activeBefore?.let { before -> blocks.firstOrNull { it.id == before.id } }
            if (activeBefore != null && activeAfter != null && activeAfter.text != blockField.text.toString()) {
                val mapping = io.hiki.core.find.TextOffsetMapping(activeBefore.text, activeAfter.text)
                val selection = blockField.selection
                setFieldContent(activeAfter.text, FieldRange(mapping.map(selection.start), mapping.map(selection.end)))
            }
        }
        if (newTitle != null) {
            // The title is written outside its replica (as an undo or a rename): the next reload builds a new one.
            titleReplica = null
            val displayed = PageTitleText.displayed(newTitle)
            setTitleFieldText(displayed, FieldRange(displayed.length))
        }
        var first: Deferred<SubmitResult>? = null
        changes.chunked(io.hiki.core.operations.OperationLimits.MAX_CHANGES_PER_OPERATION).forEachIndexed { index, chunk ->
            val grouping = if (index == 0) UndoGrouping.Separate else UndoGrouping.ContinuePrevious
            val submitted = pipeline.submit(chunk, grouping, caretBefore = caretBefore, caretAfter = caret, label = label)
            if (index == 0) first = submitted
        }
        updateHistoryFlags()
        return FindReplaceWrite(planned, first)
    }

    // endregion

    /**
     * A snackbar's Undo for [operationId]: undoes the page's newest step only if it is still that operation (anything
     * done since, typing included, makes the snackbar's Undo stale).
     */
    suspend fun undoIfNewest(operationId: OperationId): HistoryOutcome {
        if (readOnly) return HistoryOutcome.Nothing
        pipeline.awaitIdle()
        if (pendingTyping != null || pendingTitle != null) return HistoryOutcome.Nothing
        val newest = undoManager.undoGroups(undoScope).lastOrNull() ?: return HistoryOutcome.Nothing
        if (newest.entries.none { it.sourceOperationId == operationId }) return HistoryOutcome.Nothing
        return undo()
    }

    // endregion

    // region Undo and redo (docs/operations.md §4)

    suspend fun undo(): HistoryOutcome = if (readOnly) HistoryOutcome.Nothing else runHistory(HistoryDirection.Undo, forcedConflict = null)

    suspend fun redo(): HistoryOutcome = if (readOnly) HistoryOutcome.Nothing else runHistory(HistoryDirection.Redo, forcedConflict = null)

    /** "Undo anyway" / "Redo anyway" after a [HistoryOutcome.Conflict] of this page. */
    suspend fun applyAnyway(conflict: HistoryConflict): HistoryOutcome = if (readOnly) HistoryOutcome.Nothing else runHistory(conflict.direction, conflict)

    private suspend fun runHistory(direction: HistoryDirection, forcedConflict: HistoryConflict?): HistoryOutcome =
        historyMutex.withLock {
            // Flush first: the pending text is the newest change and must be undoable (§4 step 1).
            syncFromField()
            closeInlineMenu()
            emitPending()
            emitPendingTitle()
            pipeline.awaitIdle()
            // The undo writes this device's ids into the store (text undo, docs/rtc.md §4.4): typing meanwhile must not
            // use a replica from before it, nor build one on [blocks] until the reload after it. (During an IME
            // composition the replica keeps the held-back remote edits; it stays.)
            if (blockField.composition == null) replica = null
            // The same for the title (an undo of title typing writes this device's ids into its state).
            if (titleField.composition == null) titleReplica = null
            // Typing after an undo or redo is a new step, whatever was typed before it.
            lastTypingStep = null
            allBlocksUnloaded = true
            localRevision++
            val coreDirection = if (direction == HistoryDirection.Undo) UndoDirection.Undo else UndoDirection.Redo
            val outcome = if (forcedConflict != null) {
                undoManager.force(UndoConflict(undoScope, coreDirection, forcedConflict.groupSerial, emptyList()), store.undoRunner)
            } else if (coreDirection == UndoDirection.Undo) {
                undoManager.undo(undoScope, store.undoRunner)
            } else {
                undoManager.redo(undoScope, store.undoRunner)
            }
            localRevision++
            val result = when (outcome) {
                is UndoOutcome.Done -> {
                    reloadFromStore(caretAfter = outcome.caret)
                    HistoryOutcome.Applied(direction, subjectPageId = null, label = outcome.label)
                }
                is UndoOutcome.Conflict -> {
                    val changes = describeConflict(outcome.conflict)
                    HistoryOutcome.Conflict(HistoryConflict(direction, changes, outcome.conflict.groupId, pageId.toSidebar()))
                }
                UndoOutcome.SubmitFailed -> {
                    reloadFromStore()
                    HistoryOutcome.Nothing
                }
                UndoOutcome.NothingToUndo, UndoOutcome.NothingApplicable, UndoOutcome.Stale -> HistoryOutcome.Nothing
            }
            updateHistoryFlags()
            result
        }

    /**
     * The dialog's lines for a conflict of this page's history: a title changed elsewhere (the inline title's renames
     * are in this scope) is named with both titles, block changes as one "was changed" line.
     */
    private fun describeConflict(conflict: UndoConflict): List<RemoteChange> {
        val currentTitle = pageTitle(pageId) ?: PageTitleText.UNTITLED
        val group = when (conflict.direction) {
            UndoDirection.Undo -> undoManager.undoGroups(undoScope)
            UndoDirection.Redo -> undoManager.redoGroups(undoScope)
        }.lastOrNull { it.groupId == conflict.groupId }
        val ourTitle = group?.entries.orEmpty()
            .firstNotNullOfOrNull { (it.undoChange.precondition as? UndoPrecondition.PageTitleIs)?.title }
        val titleChanged = conflict.conflicts.any { it.entityKind == EntityKind.Page && it.aspect == ConflictAspect.Title }
        val blocksChanged = conflict.conflicts.any { !(it.entityKind == EntityKind.Page && it.aspect == ConflictAspect.Title) }
        val changes = ArrayList<RemoteChange>(2)
        if (titleChanged) {
            changes.add(RemoteChange(pageId.toSidebar(), ourTitle ?: currentTitle, ChangedAspect.Title, newTitle = currentTitle))
        }
        if (blocksChanged || changes.isEmpty()) {
            changes.add(RemoteChange(pageId.toSidebar(), currentTitle, ChangedAspect.ContentEdited))
        }
        return changes
    }

    private fun updateHistoryFlags() {
        canUndo = undoManager.canUndo(undoScope) || pendingTyping != null || pendingTitle != null || pipeline.hasQueued
        canRedo = undoManager.canRedo(undoScope) && pendingTyping == null && pendingTitle == null
    }

    // endregion

    // region Carets of others and the user's own (RTC R4, docs/ui-rtc-carets.md)

    /** A stored block's text state, decoded once per row (the editor resolves carets several times a second). */
    private class CaretSource(val block: Block, val state: BlockText?)

    private val caretSources = HashMap<BlockId, CaretSource>()

    /**
     * Bumped when the active block's typing is written: the characters it typed become ones peers know, so the user's
     * caret is described again ([caretRefOf] skips characters not written yet).
     */
    var caretRevision: Int by mutableIntStateOf(0)
        private set

    /**
     * The text state the editor's [shownText] of [blockId] is described on, and which of its characters peers may know:
     * the active block's replica (exactly what the field shows; this device's unwritten typing unknown to peers), else
     * the block's stored state. Null when there is none.
     */
    private fun caretStateOf(blockId: BlockId, shownText: String): Pair<BlockText, (CharId) -> Boolean>? {
        replica?.takeIf { it.blockId == blockId && it.shown.text == shownText }?.let { current ->
            val unwritten = current.unemitted.inserts
            return current.shown to { id ->
                unwritten.none { insert -> insert.id.replica == id.replica && id.clock >= insert.id.clock && id.clock < insert.id.clock + insert.text.length }
            }
        }
        // A local copy of a row this editor just wrote (see [unloadedBlocks]) may carry the new text without its state:
        // its implicit seed would name characters that exist nowhere else, so no caret is described on it until the
        // next reload (a caret sent that way never resolved for anyone).
        if (allBlocksUnloaded || blockId in unloadedBlocks) return null
        val block = blocks.firstOrNull { it.id == blockId } ?: return null
        val source = caretSources[blockId]?.takeIf { it.block === block } ?: CaretSource(block, BlockTextSource.stateOf(block)).also { caretSources[blockId] = it }
        val state = source.state ?: return null
        return state to { _ -> true }
    }

    /**
     * The user's caret at raw [offset] of [shownText] (what the editor shows of [blockId]) as a character reference peers
     * can resolve ([CaretRefs.refAt]; [preferBefore] at the start of a visual line). Null without a text state.
     */
    internal fun caretRefOf(blockId: BlockId, shownText: String, offset: Int, preferBefore: Boolean): CharRef? {
        val (state, known) = caretStateOf(blockId, shownText) ?: return null
        return CaretRefs.refAt(state, CaretRefs.mapOffset(shownText, state.text, offset), preferBefore, known)
    }

    /** Someone's caret [ref] in [blockId] as a raw offset of [shownText]; null while its character hasn't arrived. */
    internal fun caretOffsetOf(blockId: BlockId, shownText: String, ref: CharRef): Int? {
        val (state, _) = caretStateOf(blockId, shownText) ?: return null
        val offset = CaretRefs.offsetOf(state, ref) ?: return null
        return CaretRefs.mapOffset(state.text, shownText, offset)
    }

    // endregion

    // region Remote changes

    /**
     * Reads the page again from the store (after a rebase, an undo, or a rejected write) and merges it with the
     * editor's state (docs/editor.md, "Remote changes"): blocks follow the store. The active block's text CRDT replica
     * integrates the store's state with the local edits not emitted yet on top, so text typed here and text from
     * elsewhere merge, and the field is patched with the caret mapped by character ids (docs/rtc.md §4.3); during an
     * IME composition the field waits until it ends. Only typed text that cannot be integrated (a table cell, typing
     * before the store caught up while another device edited the block) keeps the old rule: its local text and the
     * text version it was typed on, so the server makes a conflict copy (§6.5). [caretAfter] (undo) moves the caret.
     */
    /** Where [followMovedCaret] took the active block: [block] as the editor shows it now, the caret at [caret]. */
    private class FollowedMove(val block: Block, val caret: Int)

    /**
     * docs/rtc-r5.md §5.5 (R5.4 browser findings 1, 2, 4): someone else's `block.split` or `block.merge` (relayed or from
     * the feed) took the characters at the caret out of the active block. The character left of the caret that the store
     * knows is no longer shown by the active block but by another block on the page: the editor follows it there. Its
     * replica becomes that block's state with the unsent typing re-named (seed and `~diff` ids are qualified when they
     * move) and anchored on it, pending typing belongs to that block, and the caret sits on the same character. Without
     * this the field kept the text from before the move, and its next full-text write put the moved text back (and, its
     * base being stale, made a conflict copy per keystroke); a merge took the field away altogether. Null: nothing moved.
     */
    private fun followMovedCaret(stored: List<Block>): FollowedMove? {
        val activeId = activeBlockId ?: return null
        if (blockField.composition != null) return null
        val fieldText = blockField.text.toString()
        val current = replica?.takeIf { it.blockId == activeId && it.heldBack == null && it.shown.text == fieldText }
        // Without a matching replica (right after a write, before the next keystroke): the block's last loaded state,
        // when it shows what the field shows and nothing is typed on top of it.
        val shown = current?.shown
            ?: blocks.firstOrNull { it.id == activeId }?.takeIf { it.text == fieldText && pendingTyping?.blockId != activeId }?.let(BlockTextSource::stateOf)?.takeIf { it.text == fieldText }
            ?: return null
        val unemittedNow = current?.unemitted ?: TextDelta(shown.seedVersion)
        val storedActive = stored.firstOrNull { it.id == activeId }
        val storedState = storedActive?.let(BlockTextSource::stateOf)
        val shownIds = shown.visibleIds()
        val caret = blockField.selection.start.coerceIn(0, shownIds.size)
        // The nearest character left of the caret that the store has seen (typing not written yet is in no stored state).
        val unsent = HashSet<CharId>()
        for (insert in unemittedNow.inserts) for (offset in insert.text.indices) unsent += CharId(insert.id.replica, insert.id.clock + offset)
        fun visibleIn(state: BlockText, id: CharId): Boolean = state.contains(id) && state.indexOf(id, CaretSide.After) != state.indexOf(id, CaretSide.Before)
        // The anchor's name in another block: unchanged, qualified with this block (it moved out), or unqualified back.
        // A seed or `~diff` id names a character of this block only: elsewhere it is qualified (the target's own unqualified
        // id with the same clock is another character).
        fun namesIn(target: BlockId, id: CharId): List<CharId> =
            if (TextMoves.isBlockLocal(id.replica)) {
                listOf(CharId(TextMoves.qualified(id.replica, activeId), id.clock))
            } else {
                listOfNotNull(id, TextMoves.baseIn(id.replica, target)?.let { CharId(it, id.clock) })
            }
        // The nearest character left of the caret that the store has seen. Typing written after the move reached this
        // device was routed by the store to where the move took its neighbours (as the server routes it, R5.4 browser 1b, 2):
        // it is in a live block like the rest.
        val anchorIndex = (caret - 1 downTo 0).firstOrNull { shownIds[it] !in unsent } ?: return null
        val anchor = shownIds[anchorIndex]
        if (storedState != null && visibleIn(storedState, anchor)) return null
        for (candidate in stored) {
            if (candidate.id == activeId || candidate.deleted) continue
            val targetState = BlockTextSource.stateOf(candidate) ?: continue
            val anchorThere = namesIn(candidate.id, anchor).firstOrNull { visibleIn(targetState, it) } ?: continue
            // The unsent typing per block: what anchors on characters that moved goes along (named as the target names
            // them); what anchors on characters that stayed is written to this block now.
            fun movedName(id: CharId): CharId? {
                if (storedState != null && visibleIn(storedState, id)) return null
                return namesIn(candidate.id, id).firstOrNull(targetState::contains)
            }
            val unemitted = unemittedNow
            val goes = ArrayList<io.hiki.core.text.TextInsert>()
            val stays = ArrayList<io.hiki.core.text.TextInsert>()
            fun ownIn(list: List<io.hiki.core.text.TextInsert>, id: CharId) = list.any { it.id.replica == id.replica && id.clock - it.id.clock in 0 until it.text.length }
            for (insert in unemitted.inserts) {
                val left = insert.originLeft
                val right = insert.originRight
                val alongLeft = left != null && (ownIn(goes, left) || movedName(left) != null)
                val alongRight = left == null && right != null && (ownIn(goes, right) || movedName(right) != null)
                if (alongLeft || alongRight) {
                    goes += insert.copy(
                        originLeft = left?.let { if (ownIn(goes, it)) it else movedName(it) },
                        originRight = right?.let { if (ownIn(goes, it)) it else movedName(it) },
                    )
                } else {
                    stays += insert
                }
            }
            val goesDeletes = ArrayList<TextDeleteRange>()
            val staysDeletes = ArrayList<TextDeleteRange>()
            for (range in unemitted.deletes) for (offset in 0 until range.length) {
                val id = CharId(range.replica, range.clock + offset)
                val there = if (ownIn(goes, id)) id else movedName(id)
                if (there != null) goesDeletes += TextDeleteRange(there.replica, there.clock, 1) else staysDeletes += TextDeleteRange(id.replica, id.clock, 1)
            }
            val carried = TextDelta(targetState.seedVersion, goes, goesDeletes).coalesced()
            val anchored = if (carried.isEmpty) carried else TextRouting.anchoredIn(carried, targetState)
            if (!anchored.isEmpty && targetState.applyDelta(anchored) !is TextDeltaResult.Applied) continue
            // Typing that stays: written to this block at once, on its stored state (the move left those ids there).
            val staying = TextDelta(unemitted.seed, stays, staysDeletes).coalesced()
            if (!staying.isEmpty && storedActive != null) {
                pipeline.submit(listOf(BlockTextSource.changeFor(activeId, staying)), UndoGrouping.ContinuePrevious, null, null)
            }
            // The caret: after the anchor, plus the typing that followed it.
            val caretThere = targetState.indexOf(anchorThere, CaretSide.After)!! + (caret - 1 - anchorIndex)
            // The carried typing is written now, on the very state it was anchored on: kept unsent, a reset or another
            // edit of the target before the next write would leave it unable to integrate (live editor fuzz seed 40).
            val typing = pendingTyping?.takeIf { it.blockId == activeId }
            pendingTyping = null
            debounceJob?.cancel()
            debounceJob = null
            replica = TextReplica(candidate.id, targetState, null, candidate.textVersion, targetState.text, TextDelta(targetState.seedVersion))
            if (!anchored.isEmpty) {
                anchored.inserts.lastOrNull()?.let { last -> lastEmittedIds[candidate.id] = CharId(last.id.replica, last.id.clock + last.text.length - 1) }
                val grouping = typing?.let { UndoGrouping.Typing(candidate.id, atMillis = it.lastKeystrokeMillis, sinceMillis = it.firstKeystrokeMillis) }
                pipeline.submit(listOf(BlockTextSource.changeFor(candidate.id, anchored)), grouping, typing?.caretBefore, Caret(candidate.id, caretThere))
            }
            lastEmittedIds.remove(activeId)
            activeBlockId = candidate.id
            observedBlockId = candidate.id
            return FollowedMove(candidate.copy(text = targetState.text), caretThere.coerceIn(0, targetState.length))
        }
        return null
    }

    suspend fun reloadFromStore(caretAfter: Caret? = null) {
        var stored: List<Block>
        var storedPage: io.hiki.core.model.Page?
        // Every store read happens in this loop: after it nothing suspends until the replica is rebuilt. On the web a
        // suspension lets the debounced write and keystrokes run; a write after the blocks were read left them stale, and
        // the replica was rebuilt without the written characters (the field lost them, the caret jumped back, and the
        // next keystrokes anchored on the wrong neighbours: R5.4 browser findings 1a, 1b, 3).
        do {
            val revisionAtStart = localRevision
            store.awaitIdle()
            stored = store.loadBlocks(pageId)
            storedPage = if (isTypeDescription) null else store.loadPage(pageId)
        } while (revisionAtStart != localRevision)
        // [stored] holds everything this editor submitted so far: its rows are the store's again.
        unloadedBlocks.clear()
        allBlocksUnloaded = false
        syncFromField(fieldChanged = true)
        // Live titles (docs/rtc-r5.md §6): the title follows the store's row like the active block.
        if (!isTypeDescription) {
            syncFromTitleField()
            storedPage?.let(::followStoredTitle)
        }
        // docs/rtc-r5.md §5.5: someone's split or merge took the caret's characters to another block: follow them.
        val movedTo = followMovedCaret(stored)
        val pending = pendingTyping
        val localPending = pending?.let { typing -> blocks.firstOrNull { it.id == typing.blockId } }
        val activeStored = activeBlockId?.let { id -> stored.firstOrNull { it.id == id } }
        val followed = movedTo?.block ?: activeStored?.let(::followStore)
        var merged = stored.map { storedBlock ->
            when {
                followed != null && storedBlock.id == followed.id -> followed
                localPending != null && storedBlock.id == localPending.id ->
                    storedBlock.copy(text = localPending.text, textVersion = localPending.textVersion, textDeviceId = localPending.textDeviceId)
                else -> storedBlock
            }
        }
        val draft = draftBlockId?.let { id -> blocks.firstOrNull { it.id == id } }
        if (merged.isEmpty()) {
            merged = listOf(draft ?: newDraft().also { draftBlockId = it.id })
        } else if (draft != null) {
            // Another device gave the page blocks meanwhile: the empty draft is not needed any more.
            draftBlockId = null
            if (pending?.blockId == draft.id) pendingTyping = null
        }
        if (localPending != null && merged.none { it.id == localPending.id }) {
            // The block was deleted elsewhere; the typed text still goes to it (it sits in the trash with its page).
            emitPending()
        }
        // A database `/database` shows but hasn't written stays until Create or Cancel.
        val pendingDatabase = pendingDatabaseId?.let { id -> blocks.firstOrNull { it.id == id } }
        if (pendingDatabase != null && merged.none { it.id == pendingDatabase.id }) merged = withPending(merged, pendingDatabase)
        // So does the `/image` placeholder until a file fills it.
        val pendingImage = pendingImageId?.let { id -> blocks.firstOrNull { it.id == id } }
        if (pendingImage != null && merged.none { it.id == pendingImage.id }) merged = withPending(merged, pendingImage)
        blocks = merged
        // An undo that brings cut blocks back makes the cut no move any more (their threads are on them again).
        cutClipboard?.pageReloaded(pageId, merged)
        selectedImageId?.let { selected -> if (merged.none { it.id == selected }) selectedImageId = null }
        // First make the field agree with the merged text (it is the local text if typing is pending), so that
        // nothing below mistakes the store's text for typing.
        val activeId = activeBlockId
        if (activeId != null && merged.none { it.id == activeId }) {
            activeBlockId = null
            replica = null
            closeInlineMenu()
        } else if (movedTo != null) {
            // The field shows the block the characters went to, the caret on the same character, focus kept.
            setFieldContent(movedTo.block.text, FieldRange(movedTo.caret, movedTo.caret))
            fieldLayout = null
            blockField.undoState.clearHistory()
            focusTarget?.focusBlockField()
            scrollRequest++
            caretRevision++
        } else if (activeId != null) {
            // Even a selection-only edit would end an IME composition (docs/rtc.md §4.3).
            if (blockField.composition == null) refreshActiveField()
            revalidateInlineMenu()
        }
        if (caretAfter != null && merged.any { it.id == caretAfter.blockId }) {
            activate(caretAfter.blockId, CaretPlacement.AtOffset(caretAfter.offset))
        }
        multiSelection?.let { selection ->
            if (merged.none { it.id == selection.anchor.blockId } || merged.none { it.id == selection.focus.blockId }) {
                multiSelection = null
            }
        }
        updateHistoryFlags()
    }

    // endregion

    /** [changes] are on their way to the store: the blocks they write are local copies in [blocks] until a reload. */
    private fun markUnloaded(changes: List<Change>) {
        localRevision++
        for (change in changes) {
            when (change) {
                is Change.BlockEditText -> unloadedBlocks += change.blockId
                is Change.BlockTextDelta -> unloadedBlocks += change.blockId
                is Change.BlockCreate -> unloadedBlocks += change.blockId
                is Change.DatabaseSet -> unloadedBlocks += change.blockId
                // docs/rtc-r5.md §5: both blocks of a move hold other ids now (moved, tombstoned, qualified).
                is Change.BlockSplit -> {
                    unloadedBlocks += change.blockId
                    unloadedBlocks += change.newBlockId
                }
                is Change.BlockMerge -> {
                    unloadedBlocks += change.blockId
                    unloadedBlocks += change.into
                }
                is Change.RewriteFormula, is Change.RenameSharedField, is Change.Unknown -> allBlocksUnloaded = true
                else -> Unit
            }
        }
    }

    // region Quotes and callouts (docs/callouts.md; approved mockup Protiki/callouts/callouts.html)

    private val containerStructureState = derivedStateOf(structuralEqualityPolicy()) {
        Containers.structure(blocks.map { it.text })
    }

    /** For every block, the quotes and callouts it is in, outermost first ([Containers.structure]). */
    val containerStructure: List<List<Container>> get() = containerStructureState.value

    /**
     * This viewer's folds, by header block id: true collapsed, false expanded (user decision 2026-11-27: per viewer and
     * not stored). A callout without an entry shows as its marker says (`-` collapsed).
     */
    private val calloutFolds = mutableStateMapOf<BlockId, Boolean>()

    /** True if [container] is a callout that folds (`+` or `-` after a foldable type; WARNING and CAUTION never fold). */
    fun isFoldable(container: Container): Boolean = container.callout?.let { it.fold != CalloutFold.None } == true

    /** True if [container] is a foldable callout this viewer sees collapsed. */
    fun isCollapsed(container: Container): Boolean {
        val header = container.callout ?: return false
        if (header.fold == CalloutFold.None) return false
        val headerId = blocks.getOrNull(container.start)?.id ?: return false
        return calloutFolds[headerId] ?: header.startsCollapsed
    }

    private val blockSyntaxesState = derivedStateOf { blocks.map { BlockSyntax.of(it.text) } }

    /**
     * This device's collapsed headings (docs/editor.md §16), by block id: per viewer, remembered on the device, never
     * synced. Set by [PageEditing] to the session's shared memory. An id that is no longer a heading (or has nothing to
     * fold) does nothing.
     */
    var headingFolds: HeadingFoldMemory by mutableStateOf(HeadingFoldMemory())

    /** The blocks the heading at [index] folds (its section), or null if it is no heading or nothing follows it. */
    fun headingSectionOf(index: Int): IntRange? = HeadingSections.sectionOf(blockSyntaxesState.value, containerStructure, index)

    /** True if block [index] is a heading with a section, so it can fold. */
    fun isHeadingFoldable(index: Int): Boolean = headingSectionOf(index) != null

    /** True if the heading at [index] is collapsed for this viewer. */
    fun isHeadingCollapsed(index: Int): Boolean {
        val id = blocks.getOrNull(index)?.id ?: return false
        return headingFolds.isFolded(id) && isHeadingFoldable(index)
    }

    /** The collapsed headings whose sections hold block [index], outermost first (the outline unfolds them on a jump). */
    fun collapsedHeadingsAround(index: Int): List<BlockId> {
        if (headingFolds.isEmpty) return emptyList()
        return (0 until index).filter { heading -> headingFolds.isFolded(blocks[heading].id) && headingSectionOf(heading)?.contains(index) == true }
            .map { blocks[it].id }
    }

    /** The heading chevron (and Ctrl/⌘+Enter in a heading): folds or unfolds heading [headingId] for this viewer only. */
    fun toggleHeadingFold(headingId: BlockId) {
        val index = indexOf(headingId)
        if (!isHeadingFoldable(index)) return
        setHeadingFolded(index, !isHeadingCollapsed(index))
    }

    private fun setHeadingFolded(index: Int, collapsed: Boolean) {
        val heading = blocks.getOrNull(index) ?: return
        if (!collapsed) {
            headingFolds.set(heading.id, false)
            return
        }
        val section = headingSectionOf(index) ?: return
        headingFolds.set(heading.id, true)
        // The caret never stays in a folded section: it goes to the end of the heading.
        val activeIndex = activeBlockId?.let(::indexOf) ?: -1
        if (activeIndex in section) activate(heading.id, CaretPlacement.AtOffset(heading.text.length))
        multiSelection?.let { selection ->
            val ids = section.mapTo(HashSet()) { blocks[it].id }
            if (selection.anchor.blockId in ids || selection.focus.blockId in ids) multiSelection = null
        }
    }

    /** Opens every collapsed heading that hides block [index] (an edit is about to reach into it). */
    internal fun unfoldHeadingsAround(index: Int) {
        collapsedHeadingsAround(index).forEach { headingFolds.set(it, false) }
    }

    private val hiddenBlocksState = derivedStateOf {
        val inCallouts = Containers.hidden(containerStructure, ::isCollapsed)
        if (headingFolds.isEmpty) return@derivedStateOf inCallouts
        val ids = blocks
        val underHeadings = HeadingSections.hidden(blockSyntaxesState.value, containerStructure) { index -> headingFolds.isFolded(ids[index].id) }
        BooleanArray(inCallouts.size) { index -> inCallouts[index] || underHeadings.getOrElse(index) { false } }
    }

    /** True if block [index] is folded away (in the body of a collapsed callout or the section of a collapsed heading). */
    fun isHidden(index: Int): Boolean = hiddenBlocksState.value.getOrElse(index) { false }

    /** The callout whose header is block [index], or null. */
    fun calloutAt(index: Int): Container? = containerStructure.getOrNull(index)?.lastOrNull { it.start == index && it.isCallout }

    /** The chevron (and Ctrl/⌘+Enter in a title): folds or unfolds the callout [headerId] for this viewer only. */
    fun toggleFold(headerId: BlockId) {
        val index = indexOf(headerId)
        val container = calloutAt(index) ?: return
        if (!isFoldable(container)) return
        setFolded(container, !isCollapsed(container))
    }

    private fun setFolded(container: Container, collapsed: Boolean) {
        val header = blocks.getOrNull(container.start) ?: return
        calloutFolds[header.id] = collapsed
        if (!collapsed) return
        // The caret never stays in a folded body: it goes to the end of the title.
        val activeIndex = activeBlockId?.let(::indexOf) ?: -1
        if (activeIndex in container.start + 1 until container.end) activate(header.id, CaretPlacement.AtOffset(header.text.length))
        multiSelection?.let { selection ->
            val ids = blocks.subList(container.start + 1, container.end).mapTo(HashSet()) { it.id }
            if (selection.anchor.blockId in ids || selection.focus.blockId in ids) multiSelection = null
        }
    }

    /**
     * The outline's jump to a heading in a folded callout or collapsed heading (docs/ui-outline.md §5): opens [headerId]
     * for this viewer.
     */
    fun unfold(headerId: BlockId) {
        if (headingFolds.isFolded(headerId)) {
            headingFolds.set(headerId, false)
            return
        }
        val container = calloutAt(indexOf(headerId)) ?: return
        if (isCollapsed(container)) setFolded(container, false)
    }

    /** The heading the outline just jumped to, tinted briefly (PageEditor; null when none). */
    var outlineArrival: OutlineArrival? by mutableStateOf(null)

    /** The icon menu: the callout [headerId] becomes [type] (a fold marker goes for WARNING and CAUTION, in core). */
    fun setCalloutType(headerId: BlockId, type: CalloutType) {
        if (readOnly) return
        editHeader(headerId) { blocks, index -> ContainerEditing.setCalloutType(blocks, index, type) }
    }

    /** The icon menu's fold group: writes `+`, `-` or nothing; this viewer then sees what was written. */
    fun setCalloutFold(headerId: BlockId, fold: CalloutFold) {
        if (readOnly) return
        editHeader(headerId) { blocks, index -> ContainerEditing.setCalloutFold(blocks, index, fold) }
        calloutFolds.remove(headerId)
        val index = indexOf(headerId)
        val container = calloutAt(index) ?: return
        if (fold == CalloutFold.Collapsed) setFolded(container, true)
    }

    /** A rewrite of the header [headerId]'s text as one undo step, the caret keeping its place in the title. */
    private fun editHeader(headerId: BlockId, rewrite: (List<Block>, Int) -> List<Block>?) {
        prepareCommand()
        val index = indexOf(headerId)
        if (index < 0) return
        val updated = rewrite(blocks, index) ?: return
        val before = blocks[index].text
        val after = updated[index].text
        if (before == after) return
        val current = caret
        val newCaret = when {
            current == null -> Caret(headerId, after.length)
            current.blockId == headerId -> Caret(headerId, (current.offset + after.length - before.length).coerceIn(0, after.length))
            else -> current
        }
        applyCompound(compoundOf(blocks, BlockEditResult(updated, newCaret)))
        if (activeBlockId == headerId) refreshActiveField(newCaret)
    }

    /** "Remove callout" (and Backspace at the start of a title): its blocks stay, one level out; the title a paragraph. */
    fun removeCallout(headerId: BlockId) {
        if (readOnly) return
        prepareCommand()
        val index = indexOf(headerId)
        val container = calloutAt(index) ?: return
        val result = ContainerEditing.unwrap(blocks, index, container.level) ?: return
        calloutFolds.remove(headerId)
        runCompound(compoundOf(blocks, result))
    }

    /** "Delete callout": the header and its whole body go, one undo step. */
    fun deleteCallout(headerId: BlockId) {
        if (readOnly) return
        prepareCommand()
        val index = indexOf(headerId)
        val container = calloutAt(index) ?: return
        val updated = blocks.toMutableList()
        val caretAfter: Caret
        if (container.start == 0 && container.end == blocks.size) {
            // The page keeps one block: the header becomes an empty paragraph.
            updated.subList(1, updated.size).clear()
            updated[0] = blocks[0].copy(text = "")
            caretAfter = Caret(blocks[0].id, 0)
        } else {
            updated.subList(container.start, container.end).clear()
            val neighbour = blocks.getOrNull(container.end) ?: blocks[container.start - 1]
            caretAfter = if (neighbour == blocks.getOrNull(container.end)) Caret(neighbour.id, caretRangeOf(neighbour.text)?.start ?: 0) else Caret(neighbour.id, neighbour.text.length)
        }
        calloutFolds.remove(headerId)
        val edit = compoundOf(blocks, BlockEditResult(updated, caretAfter))
        if (activeBlockId != null) runCompound(edit) else applyCompound(edit)
    }

    /**
     * Shift+Tab / Tab on a block that is not a list item the list rules can move (callouts.md §3, user decision
     * 2026-11-27): Shift+Tab takes the block out of its innermost quote or callout together with every block after it
     * in there, so the order never changes (a header takes its whole callout out of the container around it; a
     * top-level callout stays). Tab moves the block into the quote or callout that ends right above it, as its last
     * block (a header takes its whole callout along); a collapsed callout opens. Null if nothing moves.
     */
    private fun containerStep(index: Int, outdent: Boolean, caretInBlock: Caret): CompoundEdit? {
        val structure = containerStructure
        val containers = structure.getOrNull(index) ?: return null
        val ownCallout = containers.lastOrNull()?.takeIf { it.start == index && it.isCallout }
        val updated = blocks.toMutableList()
        val marker = BlockSyntax.CONTAINER_MARKER
        val moved: IntRange
        if (outdent) {
            // The container the block leaves: its innermost one; for a header, the one around its callout.
            val left = (if (ownCallout != null) containers.getOrNull(containers.size - 2) else containers.lastOrNull()) ?: return null
            moved = index until left.end
            for (movedIndex in moved) updated[movedIndex] = blocks[movedIndex].copy(text = blocks[movedIndex].text.removePrefix(marker))
        } else {
            val depth = BlockSyntax.of(blocks[index].text).containerDepth
            val above = structure.getOrNull(index - 1) ?: return null
            // The container at the next level that ends right above this block (and is not this block's own).
            val target = above.firstOrNull { it.level == depth + 1 && it.end == index } ?: return null
            if (depth > 0 && containers.take(depth) != above.take(depth)) return null
            moved = if (ownCallout != null) index until ownCallout.end else index..index
            for (movedIndex in moved) updated[movedIndex] = blocks[movedIndex].copy(text = marker + blocks[movedIndex].text)
            if (target.isCallout && isCollapsed(target)) calloutFolds[blocks[target.start].id] = false
        }
        val shift = if (outdent) -marker.length else marker.length
        val newCaret = caretInBlock.copy(offset = (caretInBlock.offset + shift).coerceAtLeast(0))
        return compoundOf(blocks, BlockEditResult(updated, newCaret))
    }

    /**
     * Backspace at the content start of a header or a callout's first body line (mockup): at a title's start the
     * callout goes and its text stays (user decision 2026-11-27, one undo step); at the start of a non-empty first
     * body line the caret moves to the end of the title (no merge). False: the ordinary rules apply.
     */
    private fun backspaceInCallout(index: Int): Boolean {
        val containers = containerStructure.getOrNull(index) ?: return false
        val header = calloutAt(index)
        if (header != null) {
            removeCallout(blocks[index].id)
            return true
        }
        val above = blocks.getOrNull(index - 1) ?: return false
        if (containers.none { it.isCallout && it.start == index - 1 }) return false
        if (BlockSyntax.of(blocks[index].text).isEmpty) return false
        activate(above.id, CaretPlacement.AtOffset(above.text.length))
        return true
    }

    /**
     * `/callout` (a Note) and `/note`, `/tip`, … (user decision 2026-11-27): the `/query` goes; an otherwise empty
     * block becomes the header, else the callout follows it. An empty body line follows the header, with the caret in
     * it. One undo step with the typed trigger.
     */
    private fun insertCallout(index: Int, queryStart: Int, queryEnd: Int, type: CalloutType, caretBefore: Caret?) {
        val block = blocks[index]
        val withoutQuery = block.text.removeRange(queryStart, queryEnd)
        val syntax = BlockSyntax.of(withoutQuery)
        val withoutQueryBlocks = blocks.replacing(index, block.copy(text = withoutQuery))
        val result = if (syntax.isEmpty && syntax.innerKind == BlockKind.Paragraph && syntax.callout == null) {
            val depth = syntax.containerDepth + 1
            val headerText = Callouts.headerText(depth, type)
            val bodyText = Containers.prefix(depth)
            val bodyId = BlockId.generate()
            val position = FractionalIndex.after(blocks.map { it.position }, index)
            val updated = withoutQueryBlocks.toMutableList()
            updated[index] = block.copy(text = headerText)
            updated.add(index + 1, Block(bodyId, pageId, position, bodyText))
            BlockEditResult(updated, Caret(bodyId, bodyText.length))
        } else {
            ContainerEditing.insertCallout(withoutQueryBlocks, index, type, BlockId.generate(), BlockId.generate())
        }
        applyCompound(compoundOf(blocks, result), caretBefore)
        activate(result.caret.blockId, CaretPlacement.AtOffset(result.caret.offset))
    }

    // endregion

    private fun newDraft(): Block = Block(BlockId.generate(), pageId, FractionalIndex.between(null, null), "")

    private fun compoundOf(before: List<Block>, result: BlockEditResult): CompoundEdit =
        CompoundEdit(result, CompoundEdits.changesBetween(before, result.blocks).chunked(OperationLimits.MAX_CHANGES_PER_OPERATION))

    private fun MultiBlockSelection.shiftedBy(before: List<Block>, after: List<Block>): MultiBlockSelection {
        fun shifted(caret: Caret): Caret {
            val old = before.firstOrNull { it.id == caret.blockId } ?: return caret
            val new = after.firstOrNull { it.id == caret.blockId } ?: return caret
            return caret.copy(offset = (caret.offset + new.text.length - old.text.length).coerceIn(0, new.text.length))
        }
        return MultiBlockSelection(shifted(anchor), shifted(focus))
    }

    /**
     * Queues operations on the store's writer in order and records each committed one in the page's undo scope, in
     * the same order (a typing group must see the edits before it).
     */
    private inner class OperationPipeline {
        private inner class Submission(
            val result: Deferred<SubmitResult>,
            /** Null: not recorded for undo. */
            val grouping: UndoGrouping?,
            val caretBefore: Caret?,
            val caretAfter: Caret?,
            /** Names the undo step (D10.1); null for most edits. */
            val label: String? = null,
        )

        private val queue = Channel<Submission?>(Channel.UNLIMITED)
        private val queued = MutableStateFlow(0)

        val hasQueued: Boolean get() = queued.value > 0

        init {
            scope.launch {
                for (submission in queue) {
                    try {
                        if (submission == null) {
                            undoManager.breakTypingGroup(undoScope)
                        } else {
                            record(submission)
                        }
                    } finally {
                        queued.update { it - 1 }
                    }
                    updateHistoryFlags()
                }
            }
        }

        fun submit(
            changes: List<Change>,
            grouping: UndoGrouping?,
            caretBefore: Caret?,
            caretAfter: Caret?,
            label: String? = null,
            staleTextFallback: List<Change>? = null,
        ): Deferred<SubmitResult>? {
            if (changes.isEmpty()) return null
            // The last line of defence: nothing leaves a read-only editor; what the screen shows goes back to the store's.
            if (readOnly) {
                scope.launch { reloadFromStore() }
                return null
            }
            markUnloaded(changes)
            queued.update { it + 1 }
            val result = if (staleTextFallback != null) store.enqueue(changes, staleTextFallback) else store.enqueue(changes)
            queue.trySend(Submission(result, grouping, caretBefore, caretAfter, label))
            // A command changed the active block outside its replica: build the next one on the store's state now,
            // rather than at the next keystroke (typing until then is written as full text).
            val active = activeBlockId
            if (active != null && active in unloadedBlocks) {
                val activeText = blocks.firstOrNull { it.id == active }?.text
                if (replica?.let { it.blockId == active && it.shown.text == activeText } != true) scheduleAnchorReload()
            }
            return result
        }

        fun breakTypingGroup() {
            lastTypingStep = null
            queued.update { it + 1 }
            queue.trySend(null)
        }

        suspend fun awaitIdle() {
            queued.first { it == 0 }
        }

        private suspend fun record(submission: Submission) {
            when (val result = submission.result.await()) {
                is SubmitResult.Committed -> {
                    // The store wrote the full-text fallback (new ids): the replica's own ids for this text are in no
                    // state, and a move or the next typing must not name them (docs/rtc-r5.md §5.5).
                    if (result.wroteFallback) {
                        result.operation.changes.forEach { change -> (change as? Change.BlockTextDelta)?.blockId?.let { blockId -> lastEmittedIds.remove(blockId) } }
                        replica = null
                        scheduleAnchorReload()
                    }
                    val grouping = submission.grouping ?: return
                    undoManager.recordLocal(undoScope, result.asSubmitted(), grouping, submission.caretBefore, submission.caretAfter, submission.label)
                }
                is SubmitResult.Rejected -> {
                    // A bug (§5.2): the editor runs the same core logic first. Show the store's state again.
                    println("Hiki: the store rejected an editor operation ${result.changes}: ${result.rejection}")
                    if (result.changes.any { it is Change.PageRename || it is Change.PageTitleDelta }) {
                        titlePreview(pageId, null)
                        titleReplica = null
                    }
                    scope.launch { reloadFromStore() }
                }
            }
        }
    }

    init {
        // Last in the class, so every property is initialized before a rebase can reload. Undispatched: the
        // subscription is in place when the constructor returns, and [PageEditing] watches for rebases from before
        // the blocks were loaded until then (a rebase in between would otherwise be missed, leaving the page stale).
        // RTC R3: only rebases that may concern this page, conflated (live typing integrates ~10 times a second): a burst
        // that lands during one reload is read by the next. The collector subscribes at once (no channel operator).
        val reloads = Channel<Unit>(Channel.CONFLATED)
        scope.launch(start = CoroutineStart.UNDISPATCHED) { store.rebasesOf(pageId).collect { reloads.trySend(Unit) } }
        scope.launch { for (reload in reloads) reloadFromStore() }
        // Live titles (docs/rtc-r5.md §6): the title's replica is built on the store's page row once it is read.
        if (!isTypeDescription) scheduleTitleReload()
    }

    companion object {
        /** Typing is written (a `block.textDelta`, docs/rtc.md §4.3) after this much idle time (docs/operations.md §3). */
        const val TEXT_DEBOUNCE_MILLIS = 500L

        /** RTC R3: while someone else is on the page, typing is written this often (docs/rtc.md §4.2). */
        const val LIVE_TEXT_INTERVAL_MILLIS = 100L

        /** How long focus may be away (the field moving to another block) before it counts as leaving the editor. */
        private const val BLUR_GRACE_MILLIS = 100L

        /** Title of the subpage `/page` creates (the sidebar's); the link shows the page's title as it changes. */
        const val NEW_PAGE_TITLE = InMemoryPageTreeStore.UNTITLED

        /** A canvas made with `/canvas`, titled so its link reads as what it is. */
        const val NEW_CANVAS_TITLE = "Canvas"
    }
}

private fun List<Block>.replacing(index: Int, block: Block): List<Block> = toMutableList().also { it[index] = block }

/** The caption of image [blockId] while it is edited in [field]; [focus] gives the field its focus back. */
internal class CaptionText(val blockId: BlockId, val field: TextFieldState, val focus: () -> Unit)

/** See [PageEditorState.captionEditRequest]. */
internal data class CaptionEditRequest(val blockId: BlockId, val offset: Int)
