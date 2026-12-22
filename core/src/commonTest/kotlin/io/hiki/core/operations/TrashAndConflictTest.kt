package io.hiki.core.operations

import io.hiki.core.markdown.BlockKind
import io.hiki.core.markdown.BlockSyntax
import io.hiki.core.model.Block
import io.hiki.core.model.DeviceId
import io.hiki.core.operations.OperationFixtures.Companion.block
import io.hiki.core.operations.OperationFixtures.Companion.page
import io.hiki.core.operations.OperationFixtures.Companion.position
import io.hiki.core.operations.OperationFixtures.Companion.uuid
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TrashAndConflictTest {
    private val fixtures = OperationFixtures()
    private val top = page(fixtures.pageId(), key = "a0", title = "Top")
    private val middle = page(fixtures.pageId(), top.id, title = "Middle")
    private val leaf = page(fixtures.pageId(), middle.id, title = "Leaf")
    private val separatelyTrashed = page(fixtures.pageId(), middle.id, key = "a1", title = "Separately trashed", deleted = true)
    private val other = page(fixtures.pageId(), key = "a1", title = "Other")
    private val leafBlock = block(fixtures.blockId(), leaf.id)

    private fun tree() = InMemoryStateView(listOf(top, middle, leaf, separatelyTrashed, other), listOf(leafBlock))

    @Test
    fun deletingAPageHidesItsSubtree() = runTest {
        val view = tree()
        view.applyOrFail(fixtures.operation(Change.PageDelete(middle.id)))
        assertTrue(Trash.isPageVisible(view, top.id))
        assertFalse(Trash.isPageVisible(view, middle.id))
        assertFalse(Trash.isPageVisible(view, leaf.id))
        assertFalse(Trash.isBlockVisible(view, view.block(leafBlock.id)!!))
        val pages = view.snapshot().pages
        assertEquals(setOf(top.id, other.id), Trash.visiblePageIds(pages))
        assertEquals(listOf(middle.id), Trash.trashRoots(pages).map { it.id }, "only the top of a deleted subtree")
    }

    @Test
    fun restoringBringsTheSubtreeBackButNotSeparatelyTrashedPages() = runTest {
        val view = tree()
        view.applyOrFail(fixtures.operation(Change.PageDelete(middle.id)))
        view.applyOrFail(fixtures.operation(Change.PageRestore(middle.id)))
        assertTrue(Trash.isPageVisible(view, leaf.id))
        assertTrue(Trash.isBlockVisible(view, view.block(leafBlock.id)!!))
        assertFalse(Trash.isPageVisible(view, separatelyTrashed.id))
        assertEquals(listOf(separatelyTrashed.id), Trash.trashRoots(view.snapshot().pages).map { it.id })
    }

    @Test
    fun restoreWithATrashedAncestor() = runTest {
        val view = tree()
        view.applyOrFail(fixtures.operation(Change.PageDelete(leaf.id)))
        view.applyOrFail(fixtures.operation(Change.PageDelete(top.id)))
        // Restoring the leaf in place clears its flag, but it stays hidden: an ancestor is still in the trash.
        val inPlace = view.copy()
        inPlace.applyOrFail(fixtures.operation(Change.PageRestore(leaf.id)))
        assertTrue(Trash.hasDeletedAncestor(inPlace, leaf.id))
        assertFalse(Trash.isPageVisible(inPlace, leaf.id))
        // "Restore to top level" makes it visible.
        view.applyOrFail(fixtures.operation(Change.PageRestore(leaf.id, null, position("a5"))))
        assertTrue(Trash.isPageVisible(view, leaf.id))
        assertFalse(Trash.hasDeletedAncestor(view, leaf.id))
    }

    @Test
    fun aDeletedBlockIsHidden() = runTest {
        val view = tree()
        view.applyOrFail(fixtures.operation(Change.BlockDelete(leafBlock.id)))
        assertFalse(Trash.isBlockVisible(view, view.block(leafBlock.id)!!))
    }

    @Test
    fun aPageWithAMissingParentIsHidden() {
        val orphan = page(fixtures.pageId(), fixtures.pageId(), title = "Orphan")
        assertEquals(emptySet(), Trash.visiblePageIds(mapOf(orphan.id to orphan)))
    }

    // detectTextConflict truth table (§6.5): conflict iff textVersion > base AND last writer is another device.

    private val ownDevice = DeviceId(uuid(0xA1))
    private val otherDevice = DeviceId(uuid(0xB2))

    private fun confirmedBlock(textVersion: Long, writer: DeviceId?): Block =
        leafBlock.copy(textVersion = textVersion, textDeviceId = writer)

    @Test
    fun detectTextConflictTruthTable() {
        data class Case(val textVersion: Long, val writer: DeviceId?, val base: Long, val expected: Boolean)
        val cases = listOf(
            Case(textVersion = 5, writer = otherDevice, base = 3, expected = true),
            Case(textVersion = 5, writer = ownDevice, base = 3, expected = false),
            Case(textVersion = 5, writer = otherDevice, base = 5, expected = false),
            Case(textVersion = 5, writer = ownDevice, base = 5, expected = false),
            Case(textVersion = 3, writer = otherDevice, base = 5, expected = false),
            Case(textVersion = 0, writer = null, base = 0, expected = false),
            Case(textVersion = 4, writer = null, base = 0, expected = true),
        )
        for (case in cases) {
            val edit = Change.BlockEditText(leafBlock.id, "incoming", case.base)
            assertEquals(case.expected, detectTextConflict(confirmedBlock(case.textVersion, case.writer), edit, ownDevice), "$case")
        }
    }

    @Test
    fun conflictCopyGoesRightAfterTheOverwrittenBlock() = runTest {
        val first = block(fixtures.blockId(), leaf.id, key = "a0", text = "lost text")
        val second = block(fixtures.blockId(), leaf.id, key = "a1", text = "second")
        val view = InMemoryStateView(listOf(leaf), listOf(first, second))
        val copy = conflictCopyChanges(view, first, "Anna Novak", fixtures::blockId).single()
        assertEquals("⚠ Conflict copy from Anna Novak: lost text", copy.text)
        assertTrue(isConflictCopyText(copy.text))
        assertEquals("lost text", withoutConflictCopyPrefix(copy.text))
        assertTrue(copy.position > first.position && copy.position < second.position)
        assertEquals(leaf.id, copy.pageId)
    }

    @Test
    fun conflictCopyOfAFencedBlockKeepsTheFenceIntact() = runTest {
        val code = "```kotlin\nval lost = 1\n```"
        val first = block(fixtures.blockId(), leaf.id, key = "a0", text = code)
        val second = block(fixtures.blockId(), leaf.id, key = "a1", text = "second")
        val view = InMemoryStateView(listOf(leaf), listOf(first, second))
        val (label, copy) = conflictCopyChanges(view, first, "Anna", fixtures::blockId)
        // The label is a paragraph of its own; the copy is the overwritten text verbatim, so it is still a closed fence.
        assertEquals("⚠ Conflict copy from Anna:", label.text)
        assertEquals(BlockKind.Paragraph, BlockSyntax.of(label.text).kind)
        assertEquals(code, copy.text)
        val syntax = BlockSyntax.of(copy.text)
        assertEquals(BlockKind.CodeBlock, syntax.kind)
        assertTrue(syntax.isClosedCodeBlock)
        assertEquals("kotlin", syntax.codeLanguage)
        assertTrue(first.position < label.position && label.position < copy.position && copy.position < second.position)
        assertTrue(label.blockId != copy.blockId)
    }

    @Test
    fun conflictCopyOfAMathBlockKeepsTheFenceIntact() = runTest {
        for (math in listOf("\$\$\nx^2\n\$\$", "\$\$x^2\$\$")) {
            val first = block(fixtures.blockId(), leaf.id, key = "a0", text = math)
            val view = InMemoryStateView(listOf(leaf), listOf(first))
            // No name known (local mode): the unnamed label of before.
            val (label, copy) = conflictCopyChanges(view, first, null, fixtures::blockId)
            assertEquals(CONFLICT_COPY_PREFIX.trimEnd(), label.text)
            assertEquals(math, copy.text)
            assertTrue(BlockSyntax.of(copy.text).isClosedMathBlock)
        }
    }

    @Test
    fun conflictCopyLabelsNameTheAuthorOnOneLineAndBothFormsAreRecognised() {
        assertEquals("⚠ Conflict copy from Visitor: ", conflictCopyPrefix("Visitor"))
        assertEquals("⚠ Conflict copy from Lukas (visitor): ", conflictCopyPrefix("Lukas (visitor)"))
        assertEquals(CONFLICT_COPY_PREFIX, conflictCopyPrefix(null))
        assertEquals(CONFLICT_COPY_PREFIX, conflictCopyPrefix(" \n\t "), "a blank name is no name")
        assertEquals("⚠ Conflict copy from Anna Novak: ", conflictCopyPrefix("  Anna\n\u0007 Novak "), "one line")
        val long = conflictCopyPrefix("x".repeat(59) + "\uD83D\uDE00" + "tail")
        assertEquals("⚠ Conflict copy from " + "x".repeat(59) + "…: ", long, "shortened, never inside a surrogate pair")
        // Old copies (unnamed) and new ones (named), text and fenced labels alike.
        for (text in listOf("⚠ Conflict copy: old", "⚠ Conflict copy:", "⚠ Conflict copy from Anna: new", "⚠ Conflict copy from Anna:")) {
            assertTrue(isConflictCopyText(text), text)
        }
        assertFalse(isConflictCopyText("Conflict copy: not one"))
        assertEquals("old", withoutConflictCopyPrefix("⚠ Conflict copy: old"))
        assertEquals("new: still text", withoutConflictCopyPrefix("⚠ Conflict copy from Anna: new: still text"))
        assertEquals(null, withoutConflictCopyPrefix("plain"))
    }
}
