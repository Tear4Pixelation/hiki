package io.hiki.app.files

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.IntRect
import io.hiki.app.editor.CaretPlacement
import io.hiki.app.export.LocalFileSaver
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.shell.AppShell
import io.hiki.app.shell.ShellShortcuts
import io.hiki.app.sidebar.PageId
import io.hiki.app.theme.HikiTheme
import io.hiki.app.types.TypeNavigation
import io.hiki.app.types.TypesFixture
import io.hiki.core.files.FileId
import io.hiki.core.files.FileStates
import io.hiki.core.markdown.FileLinkSyntax
import io.hiki.storage.files.UploadState
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Files rendered headlessly into build/files-screenshots/ for review against Protiki/files/files.html: chips and their
 * states, details, preview, the `/file` menu, the dialogs and the Files page, light, dark and phone. Only checks that
 * the images were written.
 */
@OptIn(ExperimentalTestApi::class)
class FilesScreenshotTest {
    private val fixture = FilesFixture()
    private val controller = fixture.controller
    private val outputDirectory = File("build/files-screenshots").apply { mkdirs() }

    @AfterTest
    fun close() = fixture.close()

    /** Every window layer (popups, dialogs, sheets) over the first one. */
    private fun DesktopComposeUiTest.save(name: String) {
        waitForIdle()
        val roots = onAllNodes(isRoot())
        val images = List(roots.fetchSemanticsNodes().size) { index -> roots[index].captureToImage().toAwtImage() }
        val whole = BufferedImage(images[0].width, images[0].height, BufferedImage.TYPE_INT_ARGB)
        val graphics = whole.createGraphics()
        images.forEach { graphics.drawImage(it, 0, 0, null) }
        graphics.dispose()
        val file = File(outputDirectory, "$name.png")
        ImageIO.write(whole, "png", file)
        assertTrue(file.length() > 0)
    }

    private fun DesktopComposeUiTest.awaitTrue(condition: () -> Boolean) {
        waitUntil(timeoutMillis = 10_000) { runOnIdle(condition) }
        waitForIdle()
    }

    private fun page(suffix: String, dark: Boolean, width: Int, height: Int = 900) {
        fun chip(name: String, change: (FileId) -> Unit): String {
            val id = io.hiki.core.files.FileIds.derive(io.hiki.core.files.FileIds.newNonce(), name.encodeToByteArray())
            change(id)
            return FileLinkSyntax.write(id, name)
        }
        fun uploading(state: UploadState): (FileId) -> Unit = { id -> fixture.pageFiles.uploads.value += id to state }
        fun known(state: String): (FileId) -> Unit = { id -> fixture.files.setInfo(id) { it.copy(state = state, name = "") } }
        val states = listOf(
            chip("Presentation.pptx", uploading(UploadState.Uploading)), chip("Marie notes.docx", known(FileStates.PENDING)),
            chip("scan.pdf", uploading(UploadState.Waiting)), chip("video.mp4", uploading(UploadState.WorkspaceFull)),
            chip("model.stl", uploading(UploadState.Failed)), chip("old plan.pdf", known(FileStates.DELETED)),
        )
        val editor = fixture.openEditor(
            "# Jura excursion",
            "The track of the day is ${fixture.chip(fixture.track)} and the analysis ${fixture.chip(fixture.script)}, run it before the lab.",
            "- Worksheet: ${fixture.chip(fixture.worksheet)}",
            "- [ ] Hand in ${fixture.chip(fixture.archive)}",
            states.joinToString(" "),
            "| Run | File |\n| --- | --- |\n| 1 | ${fixture.chip(fixture.script)} |\n| 2 | ${fixture.chip(fixture.photo)} |",
            "The end",
        )
        runDesktopComposeUiTest(width = width, height = height) {
            setContent { fixture.Page(editor, dark) }
            awaitTrue { controller.stateOf(FileLinkSyntax.linksIn(states.last()).single().fileId) == FileState.Deleted }
            save("page-$suffix")
            val last = editor.blocks.last()
            runOnIdle { editor.activate(editor.blocks[1].id, CaretPlacement.AtOffset(0)) }
            save("page-active-$suffix")
            runOnIdle {
                editor.deactivate()
                editor.openFileChip(editor.blocks[1].id, FileLinkSyntax.linksIn(editor.blocks[1].text)[1], IntRect(300, 90, 420, 114))
            }
            awaitTrue { controller.listing != null }
            Thread.sleep(400)
            save("details-text-$suffix")
            onNodeWithTag(FileTestTags.PREVIEW).performClick()
            waitUntil(timeoutMillis = 10_000) { onAllNodesWithTag(FileTestTags.VIEWER_LINES).fetchSemanticsNodes().isNotEmpty() }
            Thread.sleep(300)
            save("viewer-$suffix")
            runOnIdle {
                controller.dialog = null
                editor.openFileChip(editor.blocks[1].id, FileLinkSyntax.linksIn(editor.blocks[1].text)[0], IntRect(200, 90, 400, 114))
            }
            Thread.sleep(400)
            save("details-pages-$suffix")
            runOnIdle {
                controller.details = null
                editor.activate(last.id, CaretPlacement.AtOffset(last.text.length))
            }
            waitForIdle()
            runOnIdle { controller.dialog = FileDialog.TooBig("video.mp4", 48_000_000) {} }
            save("too-big-$suffix")
            runOnIdle { controller.dialog = FileDialog.Delete(fixture.idOf(fixture.track), "jura-track.gpx") }
            save("delete-$suffix")
            runOnIdle { controller.dialog = FileDialog.Rename(fixture.idOf(fixture.script), "measure.py") }
            save("rename-$suffix")
        }
    }

    @Test
    fun pageLight() = page("light", dark = false, width = 900)

    @Test
    fun pageDark() = page("dark", dark = true, width = 900)

    @Test
    fun pagePhone() = page("phone", dark = false, width = 400)

    private fun picker(suffix: String, dark: Boolean) {
        val editor = fixture.openEditor("Hand in this one: ", "Other")
        runDesktopComposeUiTest(width = 900, height = 800) {
            setContent {
                fixture.Themed(dark) {
                    FilePickerMenu(controller, "", io.hiki.app.editor.select.PagePickerLine(120, 60, 84), onUpload = {}, onPick = {}, onDismiss = {})
                }
            }
            runOnIdle { controller.reload() }
            awaitTrue { controller.listing != null }
            save("picker-$suffix")
            onNodeWithTag(FileTestTags.PICKER_FIELD).performTextInput("lab")
            save("picker-weak-$suffix")
        }
        assertTrue(editor.blocks.isNotEmpty())
    }

    @Test
    fun pickerLight() = picker("light", dark = false)

    @Test
    fun pickerDark() = picker("dark", dark = true)

    private fun filesPage(suffix: String, dark: Boolean, width: Int, isRailExpanded: Boolean = true) = TypesFixture().open().use { types ->
        val session = types.session
        val navigation = TypeNavigation().apply { showFiles() }
        session.editing.files = controller
        session.controller.open(PageId(types.hobbit.value))
        // The shell reads page titles from its tree: the files are on its pages here.
        val hobbitId = types.hobbit.value
        session.settings.setRailExpanded(isRailExpanded)
        runDesktopComposeUiTest(width = width, height = 900) {
            setContent {
                HikiTheme(darkTheme = dark) {
                    CompositionLocalProvider(LocalReducedMotion provides true, LocalFileSaver provides fixture.saver) {
                        Box(Modifier.fillMaxSize()) {
                            AppShell(
                                store = session.pageTree, settings = session.settings, actions = session.controller, workspaceName = "School",
                                shortcuts = ShellShortcuts(), sync = session.sync, editing = session.editing, search = session.search,
                                searchSettings = session.searchSettings, types = session.types, typeNavigation = navigation,
                            )
                        }
                    }
                }
            }
            waitForIdle()
            awaitTrue { controller.listing != null }
            fixture.files.list.value = fixture.files.list.value!!.let { listing ->
                listing.copy(files = listing.files.map { entry -> if (entry.pageIds.isEmpty()) entry else entry.copy(pageIds = listOf(hobbitId), onOtherPages = entry.pageIds.size > 1) })
            }
            awaitTrue { controller.listing?.files?.any { hobbitId in it.pageIds } == true }
            // The shell knows this session's person, not the mockup's.
            runOnIdle { controller.selfUserId = "u-jan" }
            save("files-$suffix")
            onNodeWithTag(FileTestTags.more(fixture.oldTable.id)).performClick()
            save("files-menu-$suffix")
        }
    }

    @Test
    fun filesLight() = filesPage("light", dark = false, width = 1280)

    @Test
    fun filesDarkRail() = filesPage("dark-rail", dark = true, width = 1100, isRailExpanded = false)

    @Test
    fun filesPhone() = filesPage("phone", dark = false, width = 400)
}
