package io.hiki.app.editor

import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.Clipboard
import io.hiki.app.icons.EditorSymbols
import io.hiki.app.icons.MaterialSymbols
import io.hiki.app.platform.readClipboardText
import io.hiki.app.platform.writeClipboardText
import io.hiki.app.ui.menu.ContextMenuGroups
import io.hiki.app.ui.menu.ContextMenuItem
import io.hiki.app.ui.menu.clipboardMenuGroup
import io.hiki.app.ui.menu.contextMenuIcon
import io.hiki.app.ui.menu.shortcutLabel
import io.hiki.core.editing.InlineFormat
import io.hiki.core.markdown.BlockKind
import io.hiki.core.model.BlockId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/*
 * The editor's context menu (docs/ui-formatting-bar.md, "Context menu"; proposed — for user review), three groups:
 *  - Edit: Cut, Copy, Paste, Select all (as Ctrl+X/C/V/A: Markdown across blocks, Select all widens from the block to
 *    the page);
 *  - Format, while a block is being edited: Bold, Italic, Strikethrough, Inline code with their shortcuts, Link…
 *    (the formatting bar's page picker, at the menu's place), Remove link inside a link, Clear formatting;
 *  - Block, while a block is edited or blocks are selected: Turn into ▸, a submenu of the bar's block kinds with the
 *    current kind selected (none for "Mixed", which the item's trailing text shows like the bar's label); Add block
 *    above and Duplicate (Ctrl/⌘+D, a callout with its body) while a block is edited;
 *  - Delete block (danger, a group of its own at the end) while a block is edited — every block's menu has it.
 * Every action is the formatting bar's own command on [PageEditorState].
 * A database block (right-click, long press or its handle) has a menu of its own: Add block above, Delete database.
 * A text block's handle: Turn into, Add block above, Duplicate, then Delete block.
 */

/**
 * The groups of the editor's context menu for the current selection; [onOpenLinkPicker] opens the bar's page picker.
 * [database]: the menu is that database block's (Add block above, Delete database → [onDeleteDatabase]).
 */
internal fun editorContextMenuGroups(
    editor: PageEditorState,
    clipboard: Clipboard,
    scope: CoroutineScope,
    pasteAvailable: Boolean,
    onOpenLinkPicker: () -> Unit,
    database: BlockId? = null,
    onDeleteDatabase: (BlockId) -> Unit = {},
    /** Delete block (any block but a database, which has [onDeleteDatabase]). */
    onDeleteBlock: (BlockId) -> Unit = {},
    /** The menu of this text block's handle: Turn into and Add block above for it; the caret is left alone. */
    handleBlock: BlockId? = null,
    /**
     * Comments (docs/comments.md §2): "Comment" on the block (the handle's menu) or on the selection / the caret's
     * block (the context menu), with [commentShortcut]; null where the page has no comments.
     */
    onComment: ((BlockId) -> Unit)? = null,
    commentShortcut: String = "",
    /**
     * Select mode (docs/select-blocks.md §1): "Select" enters it with the block (the handle's menu), or with the caret's
     * block or every block a selection across blocks touches (the context menu); null: not offered (already in it).
     */
    onSelect: ((BlockId?) -> Unit)? = null,
): ContextMenuGroups {
    fun selectItem(blockId: BlockId?) = ContextMenuItem(
        text = "Select",
        enabled = true,
        onClick = { onSelect?.invoke(blockId) },
        leadingIcon = contextMenuIcon(io.hiki.app.icons.EmbedSymbols.CheckBox),
        trailingText = if (blockId != null) "Shift+click" else null,
    )
    val selectGroup: (BlockId?) -> List<ContextMenuItem>? = { blockId -> if (onSelect != null) listOf(selectItem(blockId)) else null }
    fun commentItem(blockId: BlockId) = ContextMenuItem(
        text = "Comment",
        enabled = true,
        onClick = { onComment?.invoke(blockId) },
        leadingIcon = contextMenuIcon(io.hiki.app.icons.CommentSymbols.AddComment),
        trailingText = commentShortcut,
    )
    if (editor.readOnly) {
        return readOnlyMenuGroups(editor, clipboard, scope, menuBlock = handleBlock ?: database, commentItem = if (onComment != null) ::commentItem else null, selectItem = if (onSelect != null) ::selectItem else null)
    }
    fun addBlockAbove(blockId: BlockId) = ContextMenuItem(
        text = "Add block above",
        enabled = true,
        onClick = {
            editor.insertBlockAbove(blockId)
            editor.requestFieldFocus()
        },
        leadingIcon = contextMenuIcon(MaterialSymbols.Add),
    )
    fun duplicateBlock(blockId: BlockId) = ContextMenuItem(
        text = "Duplicate",
        enabled = true,
        onClick = {
            editor.duplicateBlock(blockId)
            editor.requestFieldFocus()
        },
        leadingIcon = contextMenuIcon(EditorSymbols.ContentCopy),
        trailingText = shortcutLabel("D"),
    )
    fun deleteBlock(blockId: BlockId) = ContextMenuItem(
        text = "Delete block",
        enabled = true,
        onClick = { onDeleteBlock(blockId) },
        leadingIcon = contextMenuIcon(EditorSymbols.Delete),
        danger = true,
    )
    if (database != null) {
        val delete = ContextMenuItem(
            text = "Delete database",
            enabled = true,
            onClick = { onDeleteDatabase(database) },
            leadingIcon = contextMenuIcon(EditorSymbols.Delete),
            danger = true,
        )
        return listOfNotNull(listOf(addBlockAbove(database)), selectGroup(database), listOf(delete))
    }
    if (handleBlock != null) {
        val currentKind = editor.blockKind(handleBlock)
        val kinds = turnIntoKinds.map { kind ->
            ContextMenuItem(
                text = kind.label,
                enabled = true,
                onClick = {
                    editor.setBlockKind(handleBlock, kind)
                    editor.requestFieldFocus()
                },
                leadingIcon = contextMenuIcon(kind.icon),
                trailingText = kind.markdownHint,
                selected = kind == currentKind,
            )
        }
        val turnInto = ContextMenuItem(
            text = "Turn into",
            enabled = true,
            onClick = {},
            leadingIcon = contextMenuIcon(EditorSymbols.Title),
            trailingText = currentKind?.label,
            submenu = kinds,
        )
        // An embed is one atomic block: no Turn into (embeds.md §2.1).
        val blockItems = if (editor.isEmbed(handleBlock)) listOf(addBlockAbove(handleBlock), duplicateBlock(handleBlock)) else listOf(turnInto, addBlockAbove(handleBlock), duplicateBlock(handleBlock))
        return listOfNotNull(
            blockItems,
            if (onComment != null) listOf(commentItem(handleBlock)) else null,
            selectGroup(handleBlock),
            listOf(deleteBlock(handleBlock)),
        )
    }
    val editing = editor.activeBlockId != null
    val hasSelection = editor.hasSelection
    val canChangeBlocks = editing || editor.multiSelection != null

    fun run(action: () -> Unit) {
        action()
        editor.requestFieldFocus()
    }

    fun copySelection(): Boolean {
        val markdown = editor.selectionMarkdown() ?: return false
        scope.launch { writeClipboardText(clipboard, markdown) }
        return true
    }

    val editGroup = clipboardMenuGroup(
        canCut = hasSelection,
        canCopy = hasSelection,
        canPaste = pasteAvailable && canChangeBlocks,
        canSelectAll = !editor.allBlocksSelected,
        onCut = { if (copySelection()) run(editor::deleteSelection) },
        onCopy = { run { copySelection() } },
        onPaste = {
            scope.launch {
                val text = readClipboardText(clipboard) ?: return@launch
                run { editor.pasteText(text) }
            }
        },
        onSelectAll = { run(editor::selectAllStep) },
    )

    val formatGroup = if (editing) {
        fun formatItem(format: InlineFormat, text: String, icon: ImageVector, shortcut: String) =
            ContextMenuItem(text, enabled = true, onClick = { run { editor.toggleFormat(format) } }, leadingIcon = contextMenuIcon(icon), trailingText = shortcut)

        val insideLink = editor.isInsideLink()
        buildList {
            add(formatItem(InlineFormat.Bold, "Bold", EditorSymbols.FormatBold, shortcutLabel("B")))
            add(formatItem(InlineFormat.Italic, "Italic", EditorSymbols.FormatItalic, shortcutLabel("I")))
            add(formatItem(InlineFormat.Strikethrough, "Strikethrough", EditorSymbols.FormatStrikethrough, shortcutLabel("X", shift = true)))
            add(formatItem(InlineFormat.Code, "Inline code", EditorSymbols.Code, shortcutLabel("E")))
            // The bar's Link button: enabled with a selection or inside a link.
            add(ContextMenuItem("Link…", enabled = hasSelection || insideLink, onClick = onOpenLinkPicker, leadingIcon = contextMenuIcon(EditorSymbols.Link)))
            if (insideLink) {
                add(ContextMenuItem("Remove link", enabled = true, onClick = { run(editor::unlinkSelection) }, leadingIcon = contextMenuIcon(EditorSymbols.LinkOff)))
            }
            // As in the bar's More menu.
            add(ContextMenuItem("Clear formatting", enabled = hasSelection, onClick = { run(editor::clearFormatting) }, leadingIcon = contextMenuIcon(EditorSymbols.FormatClear)))
        }
    } else {
        emptyList()
    }

    val blockGroup = if (canChangeBlocks) {
        val currentKind = editor.selectedBlockKind
        val kinds = turnIntoKinds.map { kind ->
            ContextMenuItem(
                text = kind.label,
                enabled = true,
                onClick = { run { editor.setBlockKind(kind) } },
                leadingIcon = contextMenuIcon(kind.icon),
                trailingText = kind.markdownHint,
                selected = kind == currentKind,
            )
        }
        listOfNotNull(
            ContextMenuItem(
                text = "Turn into",
                enabled = true,
                onClick = {},
                leadingIcon = contextMenuIcon(EditorSymbols.Title),
                trailingText = currentKind?.label ?: "Mixed",
                submenu = kinds,
            ),
            editor.activeBlockId?.let(::addBlockAbove),
            editor.activeBlockId?.let(::duplicateBlock),
        )
    } else {
        emptyList()
    }
    val commentGroup = listOfNotNull(editor.activeBlockId?.takeIf { onComment != null }?.let(::commentItem))
    val selectBlocksGroup = if (canChangeBlocks) selectGroup(null).orEmpty() else emptyList()
    val deleteGroup = listOfNotNull(editor.activeBlockId?.let(::deleteBlock))
    return listOf(editGroup, formatGroup, blockGroup, commentGroup, selectBlocksGroup, deleteGroup)
}

/**
 * The menu of a read-only page (no Edit: Can comment, Can view): Copy and Select all for the selection (not on a
 * handle), then Comment (when the viewer may comment) and Copy link for the block. No editing items.
 */
private fun readOnlyMenuGroups(
    editor: PageEditorState,
    clipboard: Clipboard,
    scope: CoroutineScope,
    /** The handle's (or a database's) block; null: the context menu of the selection or the caret. */
    menuBlock: BlockId?,
    commentItem: ((BlockId) -> ContextMenuItem)?,
    selectItem: ((BlockId?) -> ContextMenuItem)? = null,
): ContextMenuGroups {
    val block = menuBlock ?: editor.activeBlockId ?: editor.multiSelection?.focus?.blockId
    val selectionGroup = if (menuBlock != null) {
        emptyList()
    } else {
        listOf(
            ContextMenuItem(
                text = "Copy",
                enabled = editor.hasSelection,
                onClick = {
                    val markdown = editor.selectionMarkdown()
                    if (markdown != null) scope.launch { writeClipboardText(clipboard, markdown) }
                },
                leadingIcon = contextMenuIcon(EditorSymbols.ContentCopy),
                trailingText = shortcutLabel("C"),
            ),
            ContextMenuItem(
                text = "Select all",
                enabled = !editor.allBlocksSelected,
                onClick = editor::selectAllStep,
                leadingIcon = contextMenuIcon(EditorSymbols.SelectAll),
                trailingText = shortcutLabel("A"),
            ),
        )
    }
    val blockGroup = if (block == null) {
        emptyList()
    } else {
        listOfNotNull(
            commentItem?.invoke(block),
            selectItem?.invoke(menuBlock),
            ContextMenuItem(
                text = "Copy link",
                enabled = true,
                onClick = { scope.launch { writeClipboardText(clipboard, blockLink(editor.pageId, block)) } },
                leadingIcon = contextMenuIcon(EditorSymbols.Link),
            ),
        )
    }
    return listOf(selectionGroup, blockGroup)
}

/** A link to [blockId] on [pageId]: the page's link with the block (the app's route, as the Inbox opens it). */
internal fun blockLink(pageId: io.hiki.core.model.PageId, blockId: BlockId): String = PageRoutes.blockRoute(pageId, blockId)
