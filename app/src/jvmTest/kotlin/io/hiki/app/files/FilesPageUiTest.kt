package io.hiki.app.files

import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.images.ImageFile
import io.hiki.core.files.FileEntry
import io.hiki.storage.files.UploadState
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** The Files page (docs/ui-files.md "The Files page"): what it lists, who may do what, the warning, its states. */
@OptIn(ExperimentalTestApi::class)
class FilesPageUiTest {
    private val fixture = FilesFixture()
    private val controller = fixture.controller

    @AfterTest
    fun close() = fixture.close()

    private fun onFiles(waitsForList: Boolean = true, test: DesktopComposeUiTest.() -> Unit) = runDesktopComposeUiTest(width = 1100, height = 1000) {
        setContent { fixture.Themed(dark = false) { FilesPage(controller, horizontalPadding = 24.dp, topPadding = 24.dp, showTitle = true) } }
        waitForIdle()
        if (waitsForList) awaitTrue { controller.listing != null }
        test()
    }

    private fun DesktopComposeUiTest.awaitTrue(condition: () -> Boolean) {
        waitUntil(timeoutMillis = 10_000) { runOnIdle(condition) }
        waitForIdle()
    }

    private fun DesktopComposeUiTest.row(entry: FileEntry) = onNodeWithTag(FileTestTags.row(entry.id))

    private fun DesktopComposeUiTest.openMenu(entry: FileEntry) {
        onNodeWithTag(FileTestTags.more(entry.id)).performClick()
        waitForIdle()
    }

    @Test
    fun listsTheFilesAndFiltersThem() = onFiles {
        onNodeWithText("6 files, 18.7 MB").assertExists()
        row(fixture.track).assertExists()
        onNode(hasText("Images") and hasClickAction()).performClick()
        waitForIdle()
        row(fixture.photo).assertExists()
        row(fixture.track).assertDoesNotExist()
        onNode(hasSetTextAction()).performTextInput("nothing like it")
        waitForIdle()
        onNodeWithText("No files match.").assertExists()
    }

    @Test
    fun theRowMenuOnlyHasWhatThePersonMayDo() = onFiles {
        openMenu(fixture.track)
        onNodeWithText("Download").assertExists()
        onNodeWithText("Copy").assertExists()
        onNodeWithText("Rename").assertDoesNotExist()
        onNodeWithText("Delete…").assertDoesNotExist()
        onNodeWithText("Keep").assertDoesNotExist()
        onNodeWithText("Download").performClick()
        awaitTrue { fixture.savedFiles.isNotEmpty() }
        openMenu(fixture.oldTable)
        onNodeWithText("Rename").assertExists()
        onNodeWithText("Keep").performClick()
        awaitTrue { controller.entryOf(fixture.idOf(fixture.oldTable))?.warn == false }
        assertEquals(listOf("results-old.xlsx is kept. No reminder for 90 days."), fixture.messages.toList())
        onNodeWithText("1 file isn’t on any page").assertExists()
    }

    @Test
    fun deletingAsksWithTheConsequences() = onFiles {
        openMenu(fixture.worksheet)
        onNodeWithText("Delete…").performClick()
        waitForIdle()
        onNodeWithText("Worksheet electrolysis.pdf is on the page Lab notes. Its chip stays there, marked as deleted. It’s also gone from saved versions. You can’t undo this.").assertExists()
        onNode(hasText("Delete file") and hasClickAction() and hasAnyAncestor(hasTestTag(FileTestTags.DELETE))).performClick()
        awaitTrue { controller.entryOf(fixture.idOf(fixture.worksheet)) == null }
        row(fixture.worksheet).assertDoesNotExist()
        assertEquals(listOf("File deleted"), fixture.messages.toList())
    }

    @Test
    fun theWarningLeadsToTheFilesOnNoPage() = onFiles {
        onNodeWithText("2 files aren’t on any page").assertExists()
        onNodeWithText("On no page since 3 Dec").assertExists()
        onNodeWithText("Review").performClick()
        waitForIdle()
        row(fixture.track).assertDoesNotExist()
        row(fixture.archive).assertExists()
        onNodeWithTag(FileTestTags.WARNING).assertDoesNotExist()
    }

    @Test
    fun aViewerCannotUpload() {
        fixture.files.mayUpload = false
        onFiles { onNodeWithTag(FileTestTags.UPLOAD).assertDoesNotExist() }
    }

    @Test
    fun offlineSaysSoAndTriesAgain() {
        fixture.files.isOffline = true
        onFiles(waitsForList = false) {
            awaitTrue { controller.listState == FileListState.Offline }
            onNodeWithText("You’re offline").assertExists()
            fixture.files.isOffline = false
            onNodeWithText("Try again").performClick()
            awaitTrue { controller.listing != null }
            row(fixture.track).assertExists()
        }
    }

    @Test
    fun anUploadIsListedWithItsStateUntilTheServerHasIt() = onFiles {
        runOnIdle { controller.uploadToFiles(listOf(ImageFile("notes.txt", "hello".encodeToByteArray()))) }
        awaitTrue { controller.listing?.files?.any { it.name == "notes.txt" } == true }
        // The stub lists it at once; the server only would once it is there.
        val uploaded = controller.listing!!.files.first { it.name == "notes.txt" }
        val fileId = fixture.idOf(uploaded)
        fixture.files.list.value = fixture.files.list.value!!.copy(files = fixture.entries)
        fixture.pageFiles.uploads.value = mapOf(fileId to UploadState.Failed)
        awaitTrue { controller.unlistedUploads.size == 1 }
        onNodeWithText("The upload didn’t finish").assertExists()
        onNodeWithText("Try again").performClick()
        awaitTrue { fixture.pageFiles.retries == 1 }
        onNodeWithContentDescription("Remove").performClick()
        awaitTrue { controller.unlistedUploads.isEmpty() }
        assertEquals(listOf(fileId), fixture.pageFiles.discarded.toList())
    }

    @Test
    fun aClickOnARowOpensItsDetailsWithDelete() = onFiles {
        row(fixture.archive).performClick()
        waitForIdle()
        onNodeWithTag(FileTestTags.DETAILS).assertExists()
        onNodeWithText("Visible to everyone in School").assertExists()
        onNodeWithContentDescription("Remove from this page").assertDoesNotExist()
        onNodeWithContentDescription("Delete file").performClick()
        waitForIdle()
        onNodeWithTag(FileTestTags.DELETE).assertExists()
    }
}
