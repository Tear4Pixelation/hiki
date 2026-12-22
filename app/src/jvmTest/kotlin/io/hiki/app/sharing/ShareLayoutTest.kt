package io.hiki.app.sharing

import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage

import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.assertTextEquals
import kotlin.test.assertEquals
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.hiki.core.access.AccessLevel
import io.hiki.core.accounts.PersonKinds
import io.hiki.core.accounts.PersonSummary
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The share dialog measured in the running UI (headless desktop, 1 px = 1 dp) against hiki/docs/ui-share.md §1.1,
 * §1.1a and the reference Protiki/share/share.html: widths, start edges (16 dp inside each zone's content edge), the
 * top zone's heights (152 dp tall, 112 dp short), the window fit (≥ 40 dp from the window's edges), the 16 dp gap the
 * pinned picker carries. Screenshots of every case go to the directory in the `HIKI_SHARE_SHOTS` environment variable
 * (default build/share-screenshots) for the visual comparison; the table goes to build/share-layout.md.
 */
@OptIn(ExperimentalTestApi::class)
class ShareLayoutTest {
    private val shots = File(System.getenv("HIKI_SHARE_SHOTS") ?: "build/share-screenshots").apply { mkdirs() }
    private val rows = mutableListOf<String>()

    private fun ComposeUiTest.save(name: String) {
        waitForIdle()
        ImageIO.write(onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage(), "png", File(shots, "compose-$name.png"))
    }

    private fun row(what: String, spec: Float, measured: Float, tolerance: Float = 0.5f) {
        rows += "| $what | ${format(spec)} | ${format(measured)} |"
        assertTrue(abs(spec - measured) <= tolerance, "$what: expected $spec dp, measured $measured dp")
    }

    private fun atLeast(what: String, minimum: Float, measured: Float) {
        rows += "| $what | ≥ ${format(minimum)} | ${format(measured)} |"
        assertTrue(measured >= minimum - 0.5f, "$what: expected at least $minimum dp, measured $measured dp")
    }

    private fun format(value: Float): String = if (value == value.toInt().toFloat()) value.toInt().toString() else "%.1f".format(value)

    private fun writeTable(title: String) {
        val text = "\n## $title\n\n| Measure (dp) | Spec / reference | Measured |\n|---|---|---|\n" + rows.joinToString("\n") + "\n"
        File("build/share-layout.md").appendText(text)
        println(text)
        rows.clear()
    }

    @Test
    fun splitTall() = runDesktopComposeUiTest(width = 1440, height = 900) {
        // The reference (Protiki/share/share.html) predates agents: measured without the agents' grants. The Agents row
        // (ui-agents.md §3) is always there in a shared workspace: one row, 62 dp, more than the reference.
        val state = stubDialogState(StubShareBackend(seedAgents = false))
        setContent { ShareDialogForTest(state, dark = false) }
        waitForIdle()
        val card = boundsOf("share-card")
        val top = boundsOf("share-top-zone")
        val people = boundsOf("share-people-zone")
        val links = boundsOf("share-links-zone")
        row("card width", 960f, card.width)
        row("people zone width", 558f, people.width)
        row("links zone width", 400f, links.width)
        row("people and links the same height", people.height, links.height)
        row("top zone height (tall)", 152f, top.height)
        // + the property access note under the list (ui-share.md §1.10, Protiki/property-access/): two lines, 36 dp.
        row("card height (reference 632 + the Agents row 62 + the property note 36)", 730f, card.height, tolerance = 1f)
        row("people zone height (reference 478 + the Agents row 62 + the property note 36)", 576f, people.height, tolerance = 1f)
        row("first row 26 below the list top (group head)", 26f, boundsOf("share-row-you").top - boundsOf("share-people-zone-list").top)
        atLeast("card from the window top", 40f, card.top)
        atLeast("card from the window bottom", 40f, 900f - card.bottom)
        row("title start (on the 24 dp content edge, like the zones below; user 2026-11-25)", top.left + 24f, boundsOf("share-title").left)
        // The title is headlineLarge: its 40 sp line box fills the 40 dp header row, centred on the close button.
        val title = boundsOf("share-title")
        val close = boundsOf("share-close")
        row("title line box height (headlineLarge)", 40f, title.height)
        row("title line box from the zone top (24 padding)", top.top + 24f, title.top)
        row("title centred on the close button", (close.top + close.bottom) / 2f, (title.top + title.bottom) / 2f)
        row("page tile start (on the 24 dp content edge)", top.left + 24f, boundsOf("share-page-tile").left)
        row("close button end (12 from the zone end)", top.right - 12f, boundsOf("share-close").right)
        row("picker field start (zone content edge)", people.left + 24f, boundsOf("share-picker-field").left)
        row("you row start (zone content edge)", people.left + 24f, boundsOf("share-row-you").left)
        row("gap under the pinned picker", 16f, boundsOf("share-people-zone-list").top - boundsOf("share-picker").bottom)
        writeTable("Split 1440 × 900, light")
        save("split-1440x900-light")
    }

    @Test
    fun splitDarkAndEditor() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val state = stubDialogState()
        setContent { ShareDialogForTest(state, dark = true) }
        waitForIdle()
        save("split-1440x900-dark")
        state.openNewLink()
        waitForIdle()
        save("split-1440x900-dark-editor")
        val editor = boundsOf("share-editor-zone")
        val people = boundsOf("share-people-zone")
        row("editor keeps the people zone's height", people.height, editor.height)
        atLeast("card from the window bottom", 40f, 900f - boundsOf("share-card").bottom)
        writeTable("Split 1440 × 900, dark, link editor")
    }

    @Test
    fun splitShortAndTiny() {
        for ((height, topHeight) in listOf(640 to 124f, 480 to 112f)) {
            runDesktopComposeUiTest(width = 1440, height = height) {
                val state = stubDialogState()
                setContent { ShareDialogForTest(state, dark = false) }
                waitForIdle()
                val card = boundsOf("share-card")
                row("top zone at $height", topHeight, boundsOf("share-top-zone").height)
                atLeast("card from the window top at $height", 40f, card.top)
                atLeast("card from the window bottom at $height", 40f, height - card.bottom)
                if (height == 480) row("card height at 480", 400f, card.height)
                if (height == 640) row("card height at 640 (reference 560)", 560f, card.height, tolerance = 1f)
                save("split-1440x$height-light")
                // A picked guest at 480: the picker never squashes; the whole zone scrolls instead.
                state.pick(PersonSummary(StubShareBackend.SAM, "sam.reed", "Sam Reed", PersonKinds.USER))
                waitForIdle()
                save("split-1440x$height-light-guest")
                writeTable("Split 1440 × $height, light")
            }
        }
    }

    @Test
    fun stackedAndCompact() {
        for ((width, height) in listOf(760 to 900, 390 to 844)) {
            runDesktopComposeUiTest(width = width, height = height) {
                val state = stubDialogState()
                setContent { ShareDialogForTest(state, dark = false) }
                waitForIdle()
                val name = if (width == 760) "stacked" else "phone"
                if (width == 760) {
                    row("stacked card width", 560f, boundsOf("share-card").width)
                } else {
                    row("full-screen width", width.toFloat(), boundsOf("share-fullscreen").width)
                    row("phone picker field start (16 + 16)", 16f, boundsOf("share-picker-field").left)
                }
                save("$name-${width}x$height-light")
                state.tab = ShareTab.Links
                waitForIdle()
                save("$name-${width}x$height-light-links")
                writeTable("${name.replaceFirstChar { it.uppercase() }} $width × $height")
            }
        }
    }

    @Test
    fun smallDialogs() = runDesktopComposeUiTest(width = 1440, height = 480) {
        val backend = StubShareBackend(callerId = StubShareBackend.MIRA)
        val state = stubDialogState(backend)
        setContent { ShareDialogForTest(state, dark = false) }
        waitForIdle()
        state.setMembersCap(AccessLevel.None)
        waitForIdle()
        val dialog = boundsOf("share-what-changes")
        // The tagged node is inside the dialog's 24 dp top and bottom padding: its outer edges are 24 dp further out.
        row("What changes from the window top at 480 (reference 24)", 24f, dialog.top - 24f)
        row("What changes from the window bottom at 480 (reference 24)", 24f, 480f - dialog.bottom - 24f)
        row("What changes height at 480 (reference 432)", 432f, dialog.height + 48f)
        row("What changes width", 560f, dialog.width)
        save("what-changes-lockout-1440x480-light")
        state.closeSmallDialog()
        val ben = state.response!!.people.first { it.subject.id == StubShareBackend.BEN }
        state.openWhy(ben.subject, whyTitle(ben.name, ben.level))
        waitForIdle()
        row("Why width", 440f, boundsOf("share-why").width)
        save("why-ben-1440x480-light")
        writeTable("Small dialogs at 480")
    }

    @Test
    fun readOnly() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val state = stubDialogState(StubShareBackend(callerId = StubShareBackend.ANNA))
        setContent { ShareDialogForTest(state, dark = false) }
        waitForIdle()
        save("readonly-1440x900-light")
    }

    @Test
    fun linkEditorAndTypeDialog() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val state = stubDialogState()
        setContent { ShareDialogForTest(state, dark = false) }
        waitForIdle()
        state.openNewLink()
        waitForIdle()
        save("split-1440x900-light-link-new")
        state.openLinkSettings(state.response!!.links.first { it.linkId == "l1" })
        waitForIdle()
        save("split-1440x900-light-link-edit")
    }

    @Test
    fun typeDialog() {
        for ((width, choice) in listOf(1440 to TypeShareChoice.Pages, 1440 to TypeShareChoice.Template, 760 to null)) {
            runDesktopComposeUiTest(width = width, height = 900) {
                val state = ShareDialogState(
                    StubShareBackend(), SharedPageInfo(StubShareBackend.BUDGET_LINE, "Budget line", "Type · 24 pages"), RecordingShareHost(),
                    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined), { null }, typeId = StubShareBackend.BUDGET_LINE,
                ).also { it.load() }
                if (choice != null) state.chooseTypeShare(choice)
                setContent {
                    io.hiki.app.theme.HikiTheme(darkTheme = false) {
                        androidx.compose.runtime.CompositionLocalProvider(io.hiki.app.properties.LocalReducedMotion provides true) {
                            androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize()) {
                                TypeShareDialog(state, onClose = {}, snackbars = androidx.compose.runtime.remember { androidx.compose.material3.SnackbarHostState() })
                            }
                        }
                    }
                }
                waitForIdle()
                save("type-${width}x900-light-${choice?.name?.lowercase() ?: "choice"}")
            }
        }
    }

    /**
     * As a template, split (the user, 2026-11-24): Add to workspace is pinned to the Included zone's bottom; the
     * workspace's text sits on the group heads' text inset and the button's end on the zone's 24 dp content edge, as the
     * link editor's actions. The link zone opens on its list with the page dialog's header, "Links" and Create link
     * (the user, 2026-12-02); Create link opens the editor with the back arrow, and back returns to the list.
     */
    @Test
    fun templateAddBarIsPinnedAndAligned() = runDesktopComposeUiTest(width = 1440, height = 900) {
        val state = ShareDialogState(
            StubShareBackend(), SharedPageInfo(StubShareBackend.BUDGET_LINE, "Budget line", "Type · 24 pages"), RecordingShareHost(),
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Unconfined), { null }, typeId = StubShareBackend.BUDGET_LINE,
        ).also { it.load() }
        state.chooseTypeShare(TypeShareChoice.Template)
        setContent {
            io.hiki.app.theme.HikiTheme(darkTheme = false) {
                androidx.compose.runtime.CompositionLocalProvider(io.hiki.app.properties.LocalReducedMotion provides true) {
                    androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize()) {
                        TypeShareDialog(state, onClose = {}, snackbars = androidx.compose.runtime.remember { androidx.compose.material3.SnackbarHostState() })
                    }
                }
            }
        }
        waitForIdle()
        val zone = boundsOf("type-included-zone")
        val bar = boundsOf("type-template-add")
        val button = boundsOf("type-template-add-button")
        val heading = onNodeWithText("Included", useUnmergedTree = true).getUnclippedBoundsInRoot()
        val workspaceText = onNodeWithText("Personal", useUnmergedTree = true).getUnclippedBoundsInRoot()
        println("Measure template add bar: zone ${zone.left}..${zone.right} × ${zone.top}..${zone.bottom}; bar bottom ${bar.bottom}; button end ${button.right}; heading text ${heading.left.value}; workspace text ${workspaceText.left.value}")
        assertEquals(zone.bottom - 24f, bar.bottom, 0.5f, "pinned: the foot's 24 dp bottom padding")
        assertEquals(zone.right - 24f, button.right, 0.5f, "the button's end on the 24 dp content edge")
        assertEquals(heading.left.value, workspaceText.left.value, 0.5f, "the workspace's text on the group heads' inset")
        // Opens on the list: "Links" with Create link on its right, no editor.
        onNodeWithTag("type-template-links", useUnmergedTree = true).assertExists()
        onNodeWithTag("share-editor-back", useUnmergedTree = true).assertDoesNotExist()
        val header = boundsOf("share-links-header")
        val create = boundsOf("share-create-link")
        val title = onNodeWithText("Links", useUnmergedTree = true).getUnclippedBoundsInRoot()
        assertTrue(create.left > title.right.value, "Create link on the right of Links")
        assertEquals(header.top, title.top.value, 12f, "in the header row")
        // Create link opens the editor (back arrow, "New link"); back returns to the list.
        onNodeWithTag("share-create-link", useUnmergedTree = true).performClick()
        waitForIdle()
        onNodeWithTag("share-editor-title", useUnmergedTree = true).assertTextEquals("New link")
        onNodeWithTag("type-template-links", useUnmergedTree = true).assertDoesNotExist()
        onNodeWithTag("share-editor-back", useUnmergedTree = true).performClick()
        waitForIdle()
        onNodeWithTag("type-template-links", useUnmergedTree = true).assertExists()
        onNodeWithTag("share-create-link", useUnmergedTree = true).assertExists()
    }
}

