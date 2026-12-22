package io.hiki.app.comments

import androidx.compose.ui.text.TextRange
import io.hiki.app.editor.AppSlashCommand
import io.hiki.app.editor.CaretPlacement
import io.hiki.app.editor.InlineMenuEntry
import io.hiki.app.editor.PageEditorState
import io.hiki.app.embeds.EmbedFixture
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `/comment` (docs/comments.md §2): offered only to people who may comment; it drops its text and asks for a block comment. */
class SlashCommentTest {
    private val fixture = EmbedFixture("slash-comment")

    @AfterTest
    fun cleanUp() = fixture.close()

    private fun PageEditorState.type(text: String) {
        val selection = blockField.selection
        blockField.edit {
            replace(selection.min, selection.max, text)
            this.selection = TextRange(selection.min + text.length)
        }
        syncFromField()
    }

    private fun PageEditorState.commentEntry(): InlineMenuEntry? =
        inlineMenuEntries.firstOrNull { entry -> entry is InlineMenuEntry.AppCommand && entry.command == AppSlashCommand.Comment }

    @Test
    fun slashCommentIsOfferedOnlyWhenTheViewerMayComment() {
        val editor = fixture.open { listOf("Hello") }
        runBlocking { editor.activate(editor.blocks[0].id, CaretPlacement.AtOffset(5)) }
        editor.type(" /comm")
        assertNull(editor.commentEntry(), "no comment right: not offered")
        editor.canComment = true
        assertTrue(editor.commentEntry() != null)
    }

    @Test
    fun choosingItRemovesTheCommandAndRequestsABlockComment() {
        val editor = fixture.open { listOf("Hello") }
        editor.canComment = true
        val blockId = editor.blocks[0].id
        runBlocking { editor.activate(blockId, CaretPlacement.AtOffset(5)) }
        editor.type(" /comment")
        editor.chooseInlineMenuEntry(editor.commentEntry()!!)
        assertEquals("Hello ", editor.blocks[0].text)
        assertEquals(blockId, editor.commentRequest)
        assertFalse(editor.isInlineMenuShown)
    }
}
