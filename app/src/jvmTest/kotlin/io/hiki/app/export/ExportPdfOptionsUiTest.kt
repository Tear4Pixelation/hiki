package io.hiki.app.export

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.theme.HikiTheme
import io.hiki.core.export.ExportBlock
import io.hiki.core.export.ExportFile
import io.hiki.core.export.ExportFormat
import io.hiki.core.export.ExportInput
import io.hiki.core.export.ExportPage
import io.hiki.core.export.PageExport
import io.hiki.core.export.PdfFonts
import io.hiki.core.export.PdfRendering
import io.hiki.core.export.PdfSlot
import io.hiki.core.export.TocDepth
import io.hiki.core.model.PageId
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The Export dialog's PDF options (docs/pdf-export-options.md "As decided"): Layout, Font menu, the submenus. */
@OptIn(ExperimentalTestApi::class)
class ExportPdfOptionsUiTest {
    /** Lays the page out for real (the bundled Inter and JetBrains Mono), as the app's [PageExporter] does. */
    private class RenderingSource : ExportSource {
        val fonts: PdfFonts by lazy {
            val resources = File("src/commonMain/composeResources")
            fun read(path: String) = File(resources, path).readBytes()
            PdfFonts(read("files/pdf/inter-400.ttf"), read("files/pdf/inter-600.ttf"), read("files/pdf/inter-700.ttf"), read("font/jetbrains_mono_regular.ttf"), read("font/jetbrains_mono_bold.ttf"))
        }
        var lastOptions: ExportOptions? = null

        override suspend fun page(options: ExportOptions): ExportPage = ExportPage(
            id = PageId("weekly"),
            title = "Weekly notes",
            blocks = (listOf("# This week", "Planning for the week.", "## Budget") + List(40) { "Paragraph $it " + "lorem ipsum ".repeat(12) } + listOf("# Next")).map { ExportBlock.Text(it) },
        )

        override suspend fun export(format: ExportFormat, options: ExportOptions): ExportFile =
            if (format == ExportFormat.Pdf) renderPdf(options).file else PageExport.export(ExportInput(page(options), header = options.header), format)

        override suspend fun renderPdf(options: ExportOptions): PdfRendering {
            lastOptions = options
            // As PageExporter: a chosen date, else "today".
            val pdf = options.pdf.options(options.pdf.date?.let { chosen -> io.hiki.app.properties.formatDate(chosen) } ?: "2 Dec 2026", null)
            return PageExport.renderPdf(ExportInput(page(options), paperSize = options.paperSize, header = options.header, pdf = pdf), fonts)
        }

        override suspend fun exportAndSave(format: ExportFormat, options: ExportOptions, saver: FileSaver): Boolean = true
    }

    private class Harness {
        val source = RenderingSource()
        var open by mutableStateOf(true)
        lateinit var state: ExportDialogState
    }

    private fun ComposeUiTest.show(): Harness {
        val harness = Harness()
        setContent {
            HikiTheme(darkTheme = false) {
                Box(Modifier.requiredSize(1100.dp, 760.dp)) {
                    val scope = rememberCoroutineScope()
                    val snackbars = remember { SnackbarHostState() }
                    val state = remember {
                        ExportDialogState("Weekly notes", 0, harness.source, scope, saver = null, estimateDelayMillis = 0).also { harness.state = it }
                    }
                    LaunchedEffect(state) { state.start() }
                    if (harness.open) ExportDialog(state, onClose = { harness.open = false }, snackbars = snackbars)
                }
            }
        }
        waitUntil(timeoutMillis = 10_000) { harness.state.rendering != null }
        return harness
    }

    private fun ComposeUiTest.exists(tag: String): Boolean = onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun ComposeUiTest.click(tag: String) {
        val node = onNodeWithTag(tag, useUnmergedTree = true)
        // Menu items sit in a popup, with nothing to scroll.
        runCatching { node.performScrollTo() }
        node.performClick()
        waitForIdle()
    }

    private fun ComposeUiTest.waitForRendering(harness: Harness, check: (PdfRendering) -> Boolean) =
        waitUntil(timeoutMillis = 10_000) { harness.state.rendering?.let(check) == true }

    @Test
    fun thePreviewDrawsTheRealSheetsAndTheLayoutGroupShowsForPdf() = runComposeUiTest {
        val harness = show()
        assertTrue(exists("export-preview-sheets"))
        assertTrue(exists("export-preview-sheet-1"), "a long page: more than one sheet")
        assertTrue(exists("export-font-row") && exists("export-smart-breaks-row") && exists("export-header-footer-row"))
        // Defaults: properties off, smart breaks on, page numbers in the footer's centre.
        val options = harness.state.options()
        assertFalse(options.includeProperties)
        assertTrue(options.pdf.smartBreaks)
        assertEquals(PdfSlot.PageNumber, options.pdf.footer.center)
        assertTrue(harness.state.rendering!!.sheets[0].texts.any { it == "1 / ${harness.state.rendering!!.sheets.size}" })
        click("export-format-md")
        assertFalse(exists("export-font-row"))
    }

    @Test
    fun oneLongPageHidesSmartBreaksAndLaysOutOneSheet() = runComposeUiTest {
        val harness = show()
        click("export-paper-long")
        assertFalse(exists("export-smart-breaks-row"))
        assertTrue(exists("export-one-page-note"))
        waitForRendering(harness) { it.sheets.size == 1 }
        assertTrue(harness.source.lastOptions!!.pdf.onePage)
    }

    @Test
    fun tableOfContentsShowsItsLevels() = runComposeUiTest {
        val harness = show()
        assertFalse(exists("export-contents-levels"))
        click("export-contents-row")
        assertTrue(exists("export-contents-levels"))
        click("export-levels-h3")
        assertEquals(TocDepth.H3, harness.state.options().pdf.tableOfContents)
        waitForRendering(harness) { rendering -> "Contents" in rendering.sheets[0].texts }
        click("export-contents-row")
        assertNull(harness.state.options().pdf.tableOfContents)
    }

    @Test
    fun linkedPagesAndImageDescriptionsAreSwitches() = runComposeUiTest {
        val harness = show()
        assertFalse(harness.state.options().includeLinkedPages)
        click("export-linked-row")
        assertTrue(harness.state.options().includeLinkedPages)
        assertTrue(harness.state.options().pdf.imageCaptions)
        click("export-captions-row")
        assertFalse(harness.state.options().pdf.imageCaptions)
    }

    @Test
    fun theFontMenuHasDefaultEditorThemeAndCustomWhichOpensItsSubmenu() = runComposeUiTest {
        val harness = show()
        click("export-font-row")
        assertTrue(exists("export-font-default") && exists("export-font-editor") && exists("export-font-custom"))
        onNode(hasText("Default"), useUnmergedTree = true).assertExists()
        onNode(hasText("Editor theme"), useUnmergedTree = true).assertExists()
        click("export-font-custom")
        waitUntil(timeoutMillis = 5_000) { exists("export-panel-customfont") && !exists("export-panel-main") }
        assertEquals(ExportPanel.CustomFont, harness.state.panel)
        assertTrue(exists("export-custom-theme") && exists("export-custom-own"))
        // Choose theme: the presets' cards.
        assertTrue(exists("export-font-themes"))
        click("export-font-theme-editorial")
        assertEquals("instrument-serif", (harness.state.fontSelection!!.heading as io.hiki.app.fonts.FontChoice.Catalog).id)
        // Custom theme: the three fonts and the weights; a font opens its own submenu.
        click("export-custom-own")
        assertTrue(exists("export-custom-heading") && exists("export-weight-body"))
        click("export-custom-heading")
        waitUntil(timeoutMillis = 5_000) { exists("export-panel-headingfont") }
        click("export-font-heading-space-grotesk")
        assertEquals("space-grotesk", (harness.state.customSelection.heading as io.hiki.app.fonts.FontChoice.Catalog).id)
        // Back twice: the main options.
        click("export-back")
        waitUntil(timeoutMillis = 5_000) { exists("export-panel-customfont") && !exists("export-panel-headingfont") }
        click("export-back")
        waitUntil(timeoutMillis = 5_000) { exists("export-panel-main") && !exists("export-panel-customfont") }
    }

    @Test
    fun theImagesSubmenuSetsTheSizeWithASliderAndSwitchesWrapping() = runComposeUiTest {
        val harness = show()
        assertEquals(1f, harness.state.options().pdf.options("", null).imageScale)
        click("export-images-row")
        waitUntil(timeoutMillis = 5_000) { exists("export-panel-images") && !exists("export-panel-main") }
        // The slider is continuous: the arrow keys move it by 5 %, Home goes to 25 %.
        onNodeWithTag("export-image-size-slider").requestFocus()
        onNodeWithTag("export-image-size-slider").performKeyInput { pressKey(Key.MoveHome) }
        assertEquals(25, harness.state.imagePercent)
        onNodeWithTag("export-image-size-slider").performKeyInput { pressKey(Key.DirectionRight) }
        assertEquals(30, harness.state.imagePercent)
        assertEquals(0.3f, harness.state.options().pdf.options("", null).imageScale, 0.001f)
        assertFalse(harness.state.options().pdf.wrapText)
        click("export-wrap-row")
        assertTrue(harness.state.options().pdf.wrapText)
        assertTrue(exists("export-wrap-note"))
        click("export-back")
        waitUntil(timeoutMillis = 5_000) { exists("export-panel-main") }
        assertEquals("30 % · Text wraps", imagesSupport(harness.state))
    }

    @Test
    fun headerAndFooterSlotsAreMenusAndEscapeGoesBackFirst() = runComposeUiTest {
        val harness = show()
        click("export-header-footer-row")
        waitUntil(timeoutMillis = 5_000) { exists("export-panel-headerfooter") && !exists("export-panel-main") }
        click("export-header-left")
        // Not a member here: no Organization item.
        assertFalse(exists("export-header-left-organization"))
        click("export-header-left-date")
        assertEquals(PdfSlot.Date, harness.state.header.start)
        click("export-header-right")
        click("export-header-right-text")
        assertTrue(exists("export-slot-text-field"))
        // Custom text: empty until written, never the page title.
        assertNull(harness.state.options().pdf.slotText)
        onNodeWithTag("export-slot-text-field", useUnmergedTree = true).performTextInput("Draft for review")
        waitForRendering(harness) { rendering -> "2 Dec 2026" in rendering.sheets[0].texts && "Draft for review" in rendering.sheets[0].texts }
        click("export-header-first-row")
        assertFalse(harness.state.options().pdf.headerOnFirstSheet)
        // Escape leaves the submenu; the dialog stays open.
        onNodeWithTag("export-dialog-host", useUnmergedTree = true).performKeyInput { pressKey(Key.Escape) }
        waitUntil(timeoutMillis = 5_000) { exists("export-panel-main") && !exists("export-panel-headerfooter") }
        assertTrue(harness.open)
    }

    @Test
    fun theDateRowOffersTheCurrentDateOrAChosenOne() = runComposeUiTest {
        val harness = show()
        click("export-header-footer-row")
        waitUntil(timeoutMillis = 5_000) { exists("export-panel-headerfooter") }
        // No Date slot yet: no Date row.
        assertFalse(exists("export-slot-date"))
        click("export-footer-left")
        click("export-footer-left-date")
        waitUntil(timeoutMillis = 5_000) { exists("export-slot-date") }
        assertNull(harness.state.options().pdf.date, "the current date by default")
        click("export-slot-date")
        click("export-slot-date-choose")
        waitUntil(timeoutMillis = 5_000) { exists(io.hiki.app.properties.DATE_PICKER_TAG) }
        // The picker opens on this month: the 15th.
        val today = io.hiki.app.platform.localToday()
        val picked = io.hiki.app.properties.CalendarDate(today.year, today.month, 15)
        onNode(hasText("15") and hasAnyAncestor(hasTestTag(io.hiki.app.properties.DATE_PICKER_TAG)), useUnmergedTree = true).performClick()
        waitUntil(timeoutMillis = 5_000) { !exists(io.hiki.app.properties.DATE_PICKER_TAG) }
        assertEquals(picked, harness.state.options().pdf.date)
        val chosen = io.hiki.app.properties.formatDate(picked)
        waitForRendering(harness) { rendering -> chosen in rendering.sheets[0].texts }
        // Back to the current date from the same menu.
        click("export-slot-date")
        click("export-slot-date-current")
        assertNull(harness.state.options().pdf.date)
        waitForRendering(harness) { rendering -> "2 Dec 2026" in rendering.sheets[0].texts }
    }
}
