package io.hiki.app.files

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import io.hiki.app.editor.CaretPlacement
import io.hiki.app.editor.PageEditorState
import io.hiki.app.images.ImageFile
import io.hiki.app.images.ImagePlatform
import io.hiki.core.files.FileStates
import io.hiki.core.markdown.FileLinkSyntax
import io.hiki.storage.files.UploadState
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** File chips in a real (headless) editor: editing around them, the details, `/file`, pasting (docs/ui-files.md). */
@OptIn(ExperimentalTestApi::class)
class FileChipUiTest {
    private val fixture = FilesFixture()
    private val controller = fixture.controller

    @AfterTest
    fun close() = fixture.close()

    private fun DesktopComposeUiTest.show(editor: PageEditorState) {
        setContent { fixture.Page(editor) }
        waitForIdle()
    }

    private fun onPage(vararg texts: String, width: Int = 1000, test: DesktopComposeUiTest.(PageEditorState) -> Unit) {
        val editor = fixture.openEditor(*texts)
        runDesktopComposeUiTest(width = width, height = 900) {
            show(editor)
            test(editor)
        }
    }

    private fun DesktopComposeUiTest.activate(editor: PageEditorState, block: Int, offset: Int): SemanticsNodeInteraction {
        runOnIdle { editor.activate(editor.blocks[block].id, CaretPlacement.AtOffset(offset)) }
        waitForIdle()
        return field()
    }

    private fun DesktopComposeUiTest.field() = onNode(isFocused() and hasSetTextAction())

    private fun DesktopComposeUiTest.awaitTrue(condition: () -> Boolean) {
        waitUntil(timeoutMillis = 10_000) { runOnIdle(condition) }
        waitForIdle()
    }

    /** Clicks the chip that shows [name] in the inactive block with that text. */
    private fun DesktopComposeUiTest.clickChip(name: String) {
        val node = onNode(hasText(name, substring = true))
        val layouts = ArrayList<TextLayoutResult>()
        node.fetchSemanticsNode().config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
        val layout = layouts.single()
        val box = layout.getBoundingBox(layout.layoutInput.text.text.indexOf(name) + 1)
        node.performMouseInput { click(Offset(box.center.x, box.center.y)) }
        waitForIdle()
    }

    // region Editing

    @Test
    fun aChipIsOneCharacterForCaretAndBackspaceAndUndoBringsItBack() {
        val chip = fixture.chip(fixture.script)
        val text = "See $chip for it"
        onPage(text) { editor ->
            val field = activate(editor, 0, 4)
            field.performKeyInput { pressKey(Key.DirectionRight) }
            waitForIdle()
            assertEquals(4 + chip.length, runOnIdle { editor.blockField.selection.start })
            field.performKeyInput { pressKey(Key.DirectionLeft) }
            waitForIdle()
            assertEquals(4, runOnIdle { editor.blockField.selection.start })
            // A caret can't stay inside its Markdown.
            runOnIdle { editor.blockField.edit { selection = TextRange(9) } }
            waitForIdle()
            assertTrue(runOnIdle { editor.blockField.selection.start } in setOf(4, 4 + chip.length))
            // Backspace selects it, a second one deletes it.
            runOnIdle { editor.blockField.edit { selection = TextRange(4 + chip.length) } }
            waitForIdle()
            field.performKeyInput { pressKey(Key.Backspace) }
            waitForIdle()
            assertEquals(TextRange(4, 4 + chip.length), runOnIdle { editor.blockField.selection.let { TextRange(it.min, it.max) } })
            field.performKeyInput { pressKey(Key.Backspace) }
            waitForIdle()
            assertEquals("See  for it", runOnIdle { editor.blockField.text.toString() })
            runBlocking { editor.undo() }
            waitForIdle()
            assertEquals(text, runOnIdle { editor.blocks[0].text })
        }
    }

    @Test
    fun aChipShowsTheCurrentNameAndItsState() = onPage("See ${fixture.chip(fixture.script)}", "Other") {
        onNode(hasText("measure.py", substring = true)).assertTextContains("2 KB".replace(' ', '\u00A0'), substring = true)
        fixture.files.setInfo(fixture.idOf(fixture.script)) { it.copy(name = "voltage.py") }
        awaitTrue { controller.currentNameOf(fixture.idOf(fixture.script)) == "voltage.py" }
        onNode(hasText("voltage.py", substring = true)).assertExists()
        fixture.files.setInfo(fixture.idOf(fixture.script)) { it.copy(state = FileStates.DELETED) }
        awaitTrue { controller.stateOf(fixture.idOf(fixture.script)) == FileState.Deleted }
        onNode(hasText("Deleted", substring = true)).assertExists()
    }

    @Test
    fun typingAfterAChipKeepsItsMarkdown() {
        val chip = fixture.chip(fixture.track)
        onPage("$chip ") { editor ->
            activate(editor, 0, chip.length + 1).performTextInput("shows the way")
            waitForIdle()
            assertEquals("$chip shows the way", runOnIdle { editor.blockField.text.toString() })
        }
    }

    // endregion
    // region Details

    @Test
    fun aClickOpensTheDetailsAndRemoveTakesTheChipOut() = onPage("See ${fixture.chip(fixture.track)} for it", "Other") { editor ->
        clickChip("track.gpx")
        onNodeWithTag(FileTestTags.DETAILS).assertExists()
        awaitTrue { controller.listing != null }
        onNodeWithText("Code · 1.4 MB · Marie, 22 Dec").assertExists()
        onNodeWithText("On 2 pages").assertExists()
        onNodeWithText("You’re here").assertExists()
        // Marie's file: this person may copy, download and remove its chip, not rename or delete it.
        onNodeWithContentDescription("Rename").assertDoesNotExist()
        onNodeWithContentDescription("Delete file").assertDoesNotExist()
        onNodeWithText("Download").performClick()
        awaitTrue { fixture.savedFiles.isNotEmpty() }
        assertEquals("jura-track.gpx", fixture.savedFiles.single().first)
        onNodeWithContentDescription("Remove from this page").performClick()
        waitForIdle()
        onNodeWithTag(FileTestTags.DETAILS).assertDoesNotExist()
        assertEquals("See for it", runOnIdle { editor.blocks[0].text })
    }

    @Test
    fun aPageInTheDetailsOpens() = onPage("See ${fixture.chip(fixture.track)}", "Other") {
        clickChip("track.gpx")
        awaitTrue { controller.listing != null }
        onNodeWithText("Lab notes").performClick()
        waitForIdle()
        assertEquals(listOf(fixture.labPage), fixture.openedPages.toList())
        assertNull(controller.details)
    }

    @Test
    fun aTextFileHasASnippetAndAWholePreview() = onPage("See ${fixture.chip(fixture.script)}", "Other") {
        clickChip("measure.py")
        awaitTrue { controller.listing != null }
        onNodeWithTag(FileTestTags.PREVIEW).performClick()
        waitUntil(timeoutMillis = 10_000) { onAllNodesWithTag(FileTestTags.VIEWER_LINES).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag(FileTestTags.VIEWER).assertExists()
        onNode(hasText("def read_runs(path):") and hasAnyAncestor(hasTestTag(FileTestTags.VIEWER))).assertExists()
        onNodeWithText("10 lines", substring = true).assertExists()
        onNodeWithTag(FileTestTags.VIEWER).performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        onNodeWithTag(FileTestTags.VIEWER).assertDoesNotExist()
    }

    @Test
    fun aFileThatIsNoTextHasNoSnippet() = onPage("See ${fixture.chip(fixture.worksheet)}", "Other") {
        clickChip("Worksheet")
        awaitTrue { controller.listing != null }
        onNodeWithTag(FileTestTags.PREVIEW).assertDoesNotExist()
        onNodeWithContentDescription("Rename").assertExists()
    }

    @Test
    fun renamingKeepsTheEnding() = onPage("See ${fixture.chip(fixture.script)}", "Other") {
        clickChip("measure.py")
        awaitTrue { controller.listing != null }
        onNodeWithContentDescription("Rename").performClick()
        waitForIdle()
        onNodeWithTag(FileTestTags.RENAME_FIELD).performTextReplacement("Voltage runs")
        onNode(hasText("Rename") and hasAnyAncestor(hasTestTag(FileTestTags.RENAME)) and androidx.compose.ui.test.hasClickAction()).performClick()
        awaitTrue { controller.currentNameOf(fixture.idOf(fixture.script)) == "Voltage runs.py" }
        onNode(hasText("runs.py", substring = true)).assertExists()
    }

    @Test
    fun anUploadThatFailedOffersToTryAgainAndRemovingDropsIt() {
        val id = fixture.idOf(fixture.script)
        fixture.pageFiles.uploads.value = mapOf(id to UploadState.Failed)
        onPage("See ${fixture.chip(fixture.script)}", "Other") { editor ->
            awaitTrue { controller.stateOf(id) == FileState.NotUploaded }
            clickChip("measure.py")
            onNodeWithText("The upload didn’t finish.").assertExists()
            onNodeWithText("Download").assertDoesNotExist()
            onNodeWithText("Try again").performClick()
            awaitTrue { fixture.pageFiles.retries == 1 }
            onNodeWithContentDescription("Remove from this page").performClick()
            awaitTrue { fixture.pageFiles.discarded == listOf(id) }
            assertEquals("See ", runOnIdle { editor.blocks[0].text })
        }
    }

    @Test
    fun aPhoneShowsTheDetailsInASheet() = onPage("See ${fixture.chip(fixture.script)}", "Other", width = 400) {
        clickChip("measure.py")
        awaitTrue { controller.listing != null }
        onNodeWithTag(FileTestTags.DETAILS).assertExists()
        val bounds = onNodeWithTag(FileTestTags.DETAILS).fetchSemanticsNode().boundsInWindow
        assertTrue(bounds.width >= 390, "the sheet fills the width: $bounds")
    }

    @Test
    fun aChipInATableCellOpensToo() = onPage("| Run | File |\n| --- | --- |\n| 1 | ${fixture.chip(fixture.script)} |", "Other") { editor ->
        clickChip("measure.py")
        onNodeWithTag(FileTestTags.DETAILS).assertExists()
        onNodeWithContentDescription("Remove from this page").performClick()
        waitForIdle()
        assertTrue(FileLinkSyntax.linksIn(runOnIdle { editor.blocks[0].text }).isEmpty())
    }

    // endregion
    // region /file

    private fun DesktopComposeUiTest.openPicker(editor: PageEditorState, typed: String = "/file") {
        val at = runOnIdle { editor.blocks[0].text.length }
        val field = activate(editor, 0, at)
        for (character in typed) {
            field().performTextInput(character.toString())
            waitForIdle()
        }
        field.performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        onNodeWithTag(FileTestTags.PICKER_FIELD).assertIsFocused()
        awaitTrue { controller.listing != null }
    }

    @Test
    fun slashFileInsertsAnExistingFileWithEnter() = onPage("See ", "Other") { editor ->
        openPicker(editor)
        assertEquals("See ", runOnIdle { editor.blockField.text.toString() })
        onNodeWithText("Upload from this device…").assertExists()
        onNodeWithText("Recent files").assertExists()
        onNodeWithTag(FileTestTags.PICKER_FIELD).performTextInput("measure")
        waitForIdle()
        onNodeWithTag(FileTestTags.PICKER_FIELD).performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        onNodeWithTag(FileTestTags.PICKER).assertDoesNotExist()
        assertEquals("See ${fixture.chip(fixture.script)} ", runOnIdle { editor.blockField.text.toString() })
        // Typing goes on right after it.
        field().performTextInput("now")
        waitForIdle()
        assertEquals("See ${fixture.chip(fixture.script)} now", runOnIdle { editor.blockField.text.toString() })
    }

    @Test
    fun arrowsMoveTheHighlightAndEscapeGoesBackToTheText() = onPage("See ", "Other") { editor ->
        openPicker(editor)
        val search = onNodeWithTag(FileTestTags.PICKER_FIELD)
        // Down twice: upload, jura-track.gpx, Worksheet; up once: jura-track.gpx.
        search.performKeyInput { pressKey(Key.DirectionDown); pressKey(Key.DirectionDown); pressKey(Key.DirectionUp) }
        waitForIdle()
        search.performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        assertEquals("See ${fixture.chip(fixture.track)} ", runOnIdle { editor.blockField.text.toString() })
        openPicker(editor)
        onNodeWithTag(FileTestTags.PICKER_FIELD).performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        onNodeWithTag(FileTestTags.PICKER).assertDoesNotExist()
        assertNotNull(runOnIdle { editor.activeBlockId })
        field().assertExists()
    }

    @Test
    fun aNameNobodyHasOffersToUploadUnderIt() = onPage("See ", "Other") { editor ->
        openPicker(editor)
        onNodeWithTag(FileTestTags.PICKER_FIELD).performTextInput("lab report")
        waitForIdle()
        onNodeWithText("Upload as “lab report”…").assertExists()
        onNodeWithText("Files").assertDoesNotExist()
    }

    // endregion
    // region Adding

    private class PickingPlatform(private val picked: List<ImageFile>) : ImagePlatform {
        var asked = 0

        override suspend fun pickImages(multiple: Boolean): List<ImageFile> = emptyList()

        override suspend fun pickFiles(multiple: Boolean): List<ImageFile> {
            asked++
            return picked
        }

        override fun clipboardImages(): List<ImageFile>? = null

        override suspend fun copyPng(png: ByteArray): Boolean = false
    }

    private fun insertion(platform: ImagePlatform = PickingPlatform(emptyList())) = FileInsertion(controller, pictures = null, platform, fixture.scope)

    @Test
    fun pastedFilesBecomeChipsAtTheCaretInOneUndoStep() = onPage("See here", "Other") { editor ->
        activate(editor, 0, 4)
        runOnIdle { insertion().paste(listOf(ImageFile("a.pdf", "%PDF-1.7".encodeToByteArray()), ImageFile("b.txt", "text".encodeToByteArray())), editor, takesPictures = true) }
        awaitTrue { FileLinkSyntax.linksIn(editor.blockField.text.toString()).size == 2 }
        val links = FileLinkSyntax.linksIn(runOnIdle { editor.blockField.text.toString() })
        assertEquals(listOf("a.pdf", "b.txt"), links.map { it.name })
        assertTrue(runOnIdle { editor.blockField.text.toString() }.let { it.startsWith("See [") && it.endsWith(" here") })
        runBlocking { editor.undo() }
        waitForIdle()
        assertEquals("See here", runOnIdle { editor.blocks[0].text })
    }

    @Test
    fun aDropBetweenBlocksIsAParagraphOfItsOwn() = onPage("One", "Two") { editor ->
        runOnIdle { insertion().drop(listOf(ImageFile("a.pdf", "%PDF-1.7".encodeToByteArray())), editor, slot = 1, placeholder = null) }
        awaitTrue { editor.blocks.size == 3 }
        assertEquals("a.pdf", FileLinkSyntax.linksIn(runOnIdle { editor.blocks[1].text }).single().name)
    }

    @Test
    fun uploadAsGivesThePickedFileTheTypedNameWithItsEnding() = onPage("See ", "Other") { editor ->
        activate(editor, 0, 4)
        val platform = PickingPlatform(listOf(ImageFile("scan0001.pdf", "%PDF-1.7".encodeToByteArray())))
        runOnIdle { insertion(platform).pick(editor, io.hiki.core.editing.Caret(editor.blocks[0].id, 4), "lab report") }
        // The picker opens within the click (the browser asks for that).
        assertEquals(1, platform.asked)
        awaitTrue { FileLinkSyntax.linksIn(editor.blockField.text.toString()).isNotEmpty() }
        assertEquals("lab report.pdf", FileLinkSyntax.linksIn(runOnIdle { editor.blockField.text.toString() }).single().name)
    }

    @Test
    fun aFileOverTheLimitOpensTheDialogAndAnotherCanBeChosen() = onPage("See ", "Other") { editor ->
        val platform = PickingPlatform(listOf(ImageFile("video.mp4", ByteArray(0), byteSize = 48_000_000)))
        runOnIdle { insertion(platform).pick(editor, io.hiki.core.editing.Caret(editor.blocks[0].id, 4), null) }
        awaitTrue { controller.dialog != null }
        assertIs<FileDialog.TooBig>(controller.dialog)
        onNodeWithText("File is too big").assertExists()
        onNode(hasText("video.mp4 is 48 MB. Files can be up to 20 MB.")).assertExists()
        onNodeWithText("Choose another file").performClick()
        awaitTrue { platform.asked == 2 }
        assertEquals("See ", runOnIdle { editor.blocks[0].text })
    }

    // endregion
}
