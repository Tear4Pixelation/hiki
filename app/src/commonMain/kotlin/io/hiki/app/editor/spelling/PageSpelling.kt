package io.hiki.app.editor.spelling

import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.PageEditorState
import io.hiki.app.settings.EditorSettings
import io.hiki.app.shell.LocalShellSpelling
import io.hiki.app.spelling.LocalSpellChecking
import io.hiki.app.spelling.PageSpellEntry
import io.hiki.app.spelling.PageSpellIssue
import io.hiki.app.spelling.SpellBlock
import io.hiki.app.spelling.SpellCaret
import io.hiki.app.spelling.SpellCheckSession
import io.hiki.app.spelling.SpellChecking
import io.hiki.app.spelling.SpellIssueKind
import io.hiki.core.embeds.EmbedConfigCodec
import io.hiki.core.find.FindUnitKey
import io.hiki.core.markdown.BlockSyntax
import io.hiki.core.markdown.ImageMarkdown
import io.hiki.core.markdown.TableMarkdown
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId

/** A mistake of the page: it stays the same while its text moves ([PageSpellIssue.id]). */
internal data class SpellMistake(val key: FindUnitKey, val id: Long)

internal val PageSpellEntry.mistake: SpellMistake get() = SpellMistake(key, issue.id)

/**
 * Spelling and grammar in one open page (docs/ui-spelling.md): the page's [SpellCheckSession] together with its
 * [editor], and what the marks, the Fixes chip, the corrections menu and the sidebar share. [close] it with the page.
 */
@Stable
class PageSpelling internal constructor(internal val editor: PageEditorState, internal val checking: SpellChecking) {
    internal val session: SpellCheckSession = checking.openPage(editor.readOnly)

    /** The mistake whose corrections are open. */
    internal var opened: SpellMistake? by mutableStateOf(null)

    /** The mistake selected in the sidebar; null while that is closed. */
    internal var selected: SpellMistake? by mutableStateOf(null)

    /** Counts the requests to bring [selected] into view. */
    internal var revealRequest: Int by mutableIntStateOf(0)
        private set

    /** Counts the requests to open the corrections at the caret or of the next mistake (Ctrl+.). */
    internal var correctionsRequest: Int by mutableIntStateOf(0)
        private set

    /** How much of the page's bottom the phone's sheet covers. */
    internal var bottomClearance: Dp by mutableStateOf(0.dp)

    private val texts = SpellTexts()

    /** Where the title and the captions are on the screen. */
    internal val placedTexts = PlacedTexts()

    internal fun requestReveal() {
        revealRequest++
    }

    /** Ctrl+.: the corrections of the word the caret is in, else of the next mistake. */
    fun requestCorrections() {
        correctionsRequest++
    }

    /** Selects [entry] in the sidebar and brings it into view. */
    internal fun select(entry: PageSpellEntry?) {
        selected = entry?.mistake
        if (entry != null) requestReveal()
    }

    /** The sidebar opens with the page's first mistake. */
    internal fun selectFirst() = select(session.pageIssues.value.firstOrNull())

    /** [isAvailable] outside the composition. */
    internal fun isAvailableNow(): Boolean = checking.engine.languages.isNotEmpty() && checking.config.enabled && !editor.readOnly

    internal fun isPicked(key: FindUnitKey, issue: PageSpellIssue): Boolean =
        opened?.let { it.id == issue.id && it.key == key } == true || selected?.let { it.id == issue.id && it.key == key } == true

    internal fun currentIssue(mistake: SpellMistake): PageSpellIssue? = session.currentIssue(mistake.key, mistake.id)

    /** The caret in the page's text now (null: none, or a selection). */
    internal fun caret(): SpellCaret? {
        val activeId = editor.activeBlockId
        if (activeId != null) {
            val selection = editor.blockField.selection
            return if (selection.collapsed) SpellCaret(FindUnitKey.Block(activeId), selection.start) else null
        }
        val (key, field) = editedField() ?: return null
        return if (field.selection.collapsed) SpellCaret(key, field.selection.start) else null
    }

    /** The cell, caption or title being edited, while no block is. */
    private fun editedField(): Pair<FindUnitKey, TextFieldState>? {
        val cell = editor.editingCell
        val caption = editor.editingCaption
        return when {
            cell != null -> cell.key()?.let { it to cell.field }
            caption != null -> FindUnitKey.ImageCaption(caption.blockId) to caption.field
            editor.titleFocused -> FindUnitKey.Title to editor.titleField
            else -> null
        }
    }

    /** Gives the session the page as it is now; reads the text and the caret of the same moment. */
    internal fun feed(visibleBlocks: Set<String>) {
        session.setReadOnly(editor.readOnly)
        val activeId = editor.activeBlockId
        val edited = if (activeId != null) FindUnitKey.Block(activeId) to editor.blockField else editedField()
        // A type's description has no title of its own.
        val title = if (editor.isTypeDescription) null else editor.titleField.text.toString()
        val blocks = texts.of(editor.blocks, edited?.first, edited?.second?.text?.toString(), title)
        val hasOwnFocus = activeId == null && (editor.editingCell != null || editor.editingCaption != null)
        session.update(blocks, texts.visible(visibleBlocks), caret()?.takeIf { hasOwnFocus || editor.hasFocus })
    }

    internal fun textOf(key: FindUnitKey): String? = texts.textOf(key)

    /**
     * Writes [replacement] in place of the mistake: one edit, one undo step, the caret at its end if its text is being
     * edited. False if the mistake is gone.
     */
    internal fun correct(key: FindUnitKey, issue: PageSpellIssue, replacement: String): Boolean {
        val before = texts.textOf(key) ?: return false
        val edit = session.correct(key, issue, replacement) ?: return false
        return editor.applyCorrection(key, before, edit)
    }

    /** "Add to dictionary" (a word) or "Turn off this rule" (grammar). */
    internal fun acceptForever(issue: PageSpellIssue) = when (issue.kind) {
        SpellIssueKind.Spelling -> session.addToDictionary(issue)
        SpellIssueKind.Grammar -> session.turnOffRule(issue)
    }

    internal fun close() {
        opened = null
        selected = null
        session.close()
    }
}

/** Whether [settings] ask for any check. */
internal fun isSpellingOn(settings: EditorSettings): Boolean = settings.spellCheck || settings.grammarCheck

/**
 * The page's texts for the session. A text that didn't change is the same [SpellBlock] as before, so that typing costs
 * one pass over the blocks and nothing more.
 */
internal class SpellTexts {
    private var blocks: List<Block> = emptyList()
    private var units: List<List<SpellBlock>> = emptyList()
    private var edited: SpellBlock? = null
    private var shown: List<SpellBlock> = emptyList()
    private var visibleIds: Set<String> = emptySet()
    private var visibleKeys: Set<FindUnitKey> = emptySet()
    private var title: SpellBlock? = null

    /** The [title] (null: there is none) and the texts of [blocks], that of [editedKey] as it is in its field. */
    fun of(blocks: List<Block>, editedKey: FindUnitKey?, editedText: String?, title: String? = null): List<SpellBlock> {
        val former = this.blocks
        val areBlocksSame = blocks === former
        if (!areBlocksSame) {
            val formerUnits = units
            val byId by lazy(LazyThreadSafetyMode.NONE) { former.indices.associateBy { former[it].id } }
            units = blocks.mapIndexed { index, block ->
                val at = if (former.getOrNull(index)?.id == block.id) index else byId[block.id]
                when {
                    at == null -> unitsOf(block, emptyList())
                    former[at] === block || former[at].text == block.text -> formerUnits[at]
                    else -> unitsOf(block, formerUnits[at])
                }
            }
            this.blocks = blocks
            visibleIds = emptySet()
        }
        val formerEdited = edited
        val nextEdited = when {
            editedKey == null || editedText == null -> null
            formerEdited != null && formerEdited.key == editedKey && formerEdited.text == editedText -> formerEdited
            else -> SpellBlock(editedKey, editedText)
        }
        val isTitleSame = title == this.title?.text
        if (areBlocksSame && isTitleSame && nextEdited === formerEdited) return shown
        edited = nextEdited
        if (!isTitleSame) this.title = title?.let { SpellBlock(FindUnitKey.Title, it) }
        val next = ArrayList<SpellBlock>(blocks.size + 1)
        this.title?.let { next += it }
        for (unit in units) {
            for (text in unit) next += if (nextEdited != null && text.key == nextEdited.key && text.text != nextEdited.text) nextEdited else text
        }
        shown = next
        return next
    }

    fun visible(blockIds: Set<String>): Set<FindUnitKey> {
        if (blockIds == visibleIds) return visibleKeys
        visibleIds = blockIds
        visibleKeys = blocks.indices.filter { blocks[it].id.value in blockIds }.flatMapTo(LinkedHashSet<FindUnitKey>(setOf(FindUnitKey.Title))) { index -> units[index].map { it.key } }
        return visibleKeys
    }

    fun textOf(key: FindUnitKey): String? = shown.firstOrNull { it.key == key }?.text

    private fun unitsOf(block: Block, former: List<SpellBlock>): List<SpellBlock> {
        if (BlockSyntax.of(block.text).isDatabase || EmbedConfigCodec.isEmbedText(block.text)) return emptyList()
        ImageMarkdown.parse(block.text)?.let { image -> return listOf(SpellBlock(FindUnitKey.ImageCaption(block.id), image.alt)) }
        val table = if (TableMarkdown.isTable(block.text)) TableMarkdown.parse(block.text) else null
        if (table == null) return listOf(SpellBlock(FindUnitKey.Block(block.id), block.text))
        return (0 until table.rowCount).flatMap { row ->
            (0 until table.columnCount).map { column ->
                val key = FindUnitKey.TableCell(block.id, row, column)
                val text = table.cell(row, column)
                former.getOrNull(row * table.columnCount + column)?.takeIf { it.key == key && it.text == text } ?: SpellBlock(key, text)
            }
        }
    }
}

/** The block a text of the page is in; null for the title. */
internal fun FindUnitKey.blockId(): BlockId? = when (this) {
    FindUnitKey.Title -> null
    is FindUnitKey.Block -> blockId
    is FindUnitKey.TableCell -> blockId
    is FindUnitKey.ImageCaption -> blockId
    is FindUnitKey.Embedded -> embedBlockId
}

/**
 * Feeds the session. A composable of its own, so that a keystroke recomposes nothing else, and with the composition's
 * end: marks that move with the text are drawn in the same frame as the text.
 */
@Composable
internal fun PageSpellingFeed(spelling: PageSpelling, listState: LazyListState) {
    val editor = spelling.editor
    val visibleBlocks by remember(listState) {
        derivedStateOf { listState.layoutInfo.visibleItemsInfo.mapNotNullTo(LinkedHashSet<String>()) { it.key as? String } }
    }
    // Read here for the recomposition; the effect reads them again.
    editor.blocks
    editor.readOnly
    editor.hasFocus
    if (editor.activeBlockId != null) {
        editor.blockField.text
        editor.blockField.selection
    } else {
        editor.editingCell?.let { cell ->
            cell.key()
            cell.field.text
            cell.field.selection
        }
        editor.editingCaption?.let { caption ->
            caption.field.text
            caption.field.selection
        }
        if (editor.titleFocused) editor.titleField.selection
    }
    editor.titleField.text
    val seen = visibleBlocks
    SideEffect { spelling.feed(seen) }
}

/** Checks the page of [editor] for as long as it is open (docs/ui-spelling.md). Before the page's editor in the composition. */
@Composable
internal fun AttachPageSpelling(editor: PageEditorState) {
    val checking = LocalSpellChecking.current ?: return
    val shell = LocalShellSpelling.current
    val spelling = remember(editor, checking) { PageSpelling(editor, checking) }
    DisposableEffect(spelling, shell) {
        editor.spelling = spelling
        shell?.current = spelling
        onDispose {
            if (shell?.current === spelling) shell.current = null
            if (editor.spelling === spelling) editor.spelling = null
            spelling.close()
        }
    }
}

/** Whether the page can be checked at all: a language exists, a switch is on, and the page can be edited. */
@Composable
internal fun PageSpelling.isAvailable(settings: EditorSettings): Boolean {
    // Which languages there are may be known only later (web); the states change with them.
    checking.engine.states.collectAsState().value
    return checking.engine.languages.isNotEmpty() && isSpellingOn(settings) && !editor.readOnly
}
