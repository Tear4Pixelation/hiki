package io.hiki.app.export

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.hiki.app.theme.HikiTheme
import io.hiki.core.export.ExportBlock
import io.hiki.core.export.ExportFile
import io.hiki.core.export.ExportFormat
import io.hiki.core.export.ExportInput
import io.hiki.core.export.ExportPage
import io.hiki.core.export.ExportProperty
import io.hiki.core.export.PageExport
import io.hiki.core.export.PdfFonts
import io.hiki.core.export.PdfOrganization
import io.hiki.core.export.PdfRendering
import io.hiki.core.model.PageId
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Review screenshots of the Export dialog's PDF options (docs/pdf-export-options.md "As decided"): the main options
 * with the real-layout preview (light, dark, phone), the Font menu, the Custom font submenu (both halves) and Header &
 * footer with a slot's menu; plus a sample PDF. Written to hiki/build/pdf-export-screenshots/.
 */
@OptIn(ExperimentalTestApi::class)
class ExportPdfOptionsScreenshotTest {
    private val output = File("../build/pdf-export-screenshots").also { it.mkdirs() }

    private class Source : ExportSource {
        val fonts: PdfFonts by lazy {
            val resources = File("src/commonMain/composeResources")
            fun read(path: String) = File(resources, path).readBytes()
            PdfFonts(read("files/pdf/inter-400.ttf"), read("files/pdf/inter-600.ttf"), read("files/pdf/inter-700.ttf"), read("font/jetbrains_mono_regular.ttf"), read("font/jetbrains_mono_bold.ttf"))
        }

        override suspend fun page(options: ExportOptions): ExportPage = ExportPage(
            id = PageId("offsite"),
            title = "Team offsite 2027",
            properties = if (options.includeProperties) listOf(ExportProperty("Status", "Planning"), ExportProperty("Owner", "Ana Smith")) else emptyList(),
            blocks = listOf(
                "# Goals", "Three days away from the office to plan the next year of Hiki. We want a shared roadmap, a clear owner for every milestone and time to talk.",
                "- Agree on the 2027 roadmap", "- Pick owners for M9 to M12", "- Decide the pricing model",
                "# Venue", "![The lake behind the venue](hiki:file/$LAKE){height=240}",
                "Seehaus Hiddensee: twelve rooms, a meeting barn and a lake that is warm enough to swim in until September. Lunch and dinner are included; breakfast is at eight. The barn has a projector, two whiteboards and enough tables for three teams to work at once.",
                "## Schedule", "| Day | Morning | Afternoon |\n| --- | --- | --- |\n| Mon | Arrival | Kick-off |\n| Tue | Roadmap | Prototypes |\n| Wed | Pricing | Retro, travel |",
            ).map { ExportBlock.Text(it) } + List(18) { ExportBlock.Text("Notes $it: " + "the budget covers travel, rooms and food for nine people. ".repeat(3)) } +
                listOf("# Budget", "Anything above € 400 per person needs Ana’s approval.", "# Next steps", "Ana books the venue this week.").map { ExportBlock.Text(it) },
        )

        override suspend fun export(format: ExportFormat, options: ExportOptions): ExportFile =
            if (format == ExportFormat.Pdf) renderPdf(options).file else PageExport.export(ExportInput(page(options), header = options.header), format)

        override suspend fun renderPdf(options: ExportOptions): PdfRendering {
            val pdf = options.pdf.options("2 Dec 2026", PdfOrganization("Ontic Labs"))
            return PageExport.renderPdf(ExportInput(page(options), paperSize = options.paperSize, header = options.header, pdf = pdf, images = mapOf(io.hiki.core.files.FileId(LAKE) to lake)), fonts)
        }

        override suspend fun exportAndSave(format: ExportFormat, options: ExportOptions, saver: FileSaver): Boolean = true
    }

    private lateinit var state: ExportDialogState

    private companion object {
        const val LAKE = "0123456789abcdef0123456789abcdef"

        /** A 427 × 240 sky-over-water gradient standing in for a photo. */
        val lake: io.hiki.core.export.ExportImage by lazy {
            val width = 427
            val height = 240
            val pixels = IntArray(width * height) { index ->
                val row = index / width
                if (row < height * 2 / 5) 0xFFBCD6EE.toInt() else if (row < height / 2) 0xFF6F8F5A.toInt() else 0xFF5B87AD.toInt()
            }
            io.hiki.core.export.ExportImage(ByteArray(1), io.hiki.core.files.ImageInfo(io.hiki.core.files.ImageFormat.Png, width, height), io.hiki.core.export.RasterImage(width, height, pixels))
        }
    }

    private fun ComposeUiTest.show(dark: Boolean, configure: ExportDialogState.() -> Unit = {}) {
        setContent {
            HikiTheme(darkTheme = dark) {
                Box(Modifier.fillMaxSize()) {
                    val scope = rememberCoroutineScope()
                    val snackbars = remember { SnackbarHostState() }
                    val dialogState = remember {
                        ExportDialogState("Team offsite 2027", 0, Source(), scope, saver = null, estimateDelayMillis = 0).also {
                            it.organizationAvailable = true
                            it.configure()
                            state = it
                        }
                    }
                    LaunchedEffect(dialogState) { dialogState.start() }
                    ExportDialog(dialogState, onClose = {}, snackbars = snackbars)
                }
            }
        }
        waitUntil(timeoutMillis = 15_000) { ::state.isInitialized && state.rendering != null }
        waitForIdle()
    }

    private fun ComposeUiTest.screenshot(name: String) {
        waitForIdle()
        Thread.sleep(700) // the slide and the menu's entrance settle
        waitForIdle()
        val layers = onAllNodes(isRoot()).fetchSemanticsNodes().indices.map { index -> onAllNodes(isRoot())[index].captureToImage().toAwtImage() }
        val image = java.awt.image.BufferedImage(layers.first().width, layers.first().height, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        val graphics = image.createGraphics()
        layers.forEach { layer -> graphics.drawImage(layer, 0, 0, null) }
        graphics.dispose()
        val file = File(output, "$name.png")
        ImageIO.write(image, "png", file)
        assertTrue(file.length() > 0)
    }

    private fun ComposeUiTest.click(tag: String) {
        val node = onNodeWithTag(tag, useUnmergedTree = true)
        runCatching { node.performScrollTo() }
        node.performClick()
        waitForIdle()
    }

    private fun ComposeUiTest.waitForTag(tag: String) =
        waitUntil(timeoutMillis = 10_000) { onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }

    @Test
    fun desktopLight() = runDesktopComposeUiTest(width = 1200, height = 800) {
        show(dark = false) {
            showContents(true)
            setHeaderSlot(0, io.hiki.core.export.PdfSlot.Organization)
            setHeaderSlot(2, io.hiki.core.export.PdfSlot.Text)
            editSlotText("Team offsite 2027")
            setFooterSlot(0, io.hiki.core.export.PdfSlot.Date)
        }
        waitUntil(timeoutMillis = 15_000) { state.rendering?.sheets?.firstOrNull()?.texts?.contains("Contents") == true }
        screenshot("dialog-light")
        onNodeWithTag("export-font-row", useUnmergedTree = true).performScrollTo()
        screenshot("dialog-light-layout")
        click("export-font-row")
        screenshot("font-menu")
        click("export-font-custom")
        waitForTag("export-panel-customfont")
        screenshot("custom-font-choose-theme")
        click("export-custom-own")
        screenshot("custom-font-custom-theme")
        click("export-back")
        waitForTag("export-panel-main")
        click("export-header-footer-row")
        waitForTag("export-panel-headerfooter")
        screenshot("header-footer")
        click("export-footer-right")
        screenshot("header-footer-slot-menu")
        click("export-footer-right-none")
        click("export-slot-date")
        screenshot("header-footer-date-menu")
        click("export-slot-date-choose")
        waitForTag(io.hiki.app.properties.DATE_PICKER_TAG)
        screenshot("header-footer-date-picker")
    }

    @Test
    fun imagesSubmenu() = runDesktopComposeUiTest(width = 1200, height = 800) {
        show(dark = false) {
            changeImagePercent(75)
            useWrapText(true)
        }
        click("export-images-row")
        waitForTag("export-panel-images")
        waitUntil(timeoutMillis = 15_000) { state.rendering?.sheets?.any { sheet -> sheet.ops.any { it is io.hiki.core.export.PdfSheetOp.Image } } == true }
        onNodeWithTag("export-preview-sheet-0", useUnmergedTree = true).performScrollTo()
        screenshot("images-submenu")
    }

    @Test
    fun desktopDark() = runDesktopComposeUiTest(width = 1200, height = 800) {
        show(dark = true) { showContents(true) }
        screenshot("dialog-dark")
        click("export-header-footer-row")
        waitForTag("export-panel-headerfooter")
        screenshot("header-footer-dark")
    }

    @Test
    fun phone() = runDesktopComposeUiTest(width = 400, height = 860) {
        show(dark = false) {
            setHeaderSlot(2, io.hiki.core.export.PdfSlot.Text)
            editSlotText("Team offsite 2027")
        }
        screenshot("phone")
        click("export-header-footer-row")
        waitForTag("export-panel-headerfooter")
        screenshot("phone-header-footer")
    }

    @Test
    fun aSamplePdf() {
        val source = Source()
        val options = ExportOptions(
            pdf = PdfExportSettings(
                tableOfContents = io.hiki.core.export.TocDepth.H2,
                header = io.hiki.core.export.PdfBand(start = io.hiki.core.export.PdfSlot.Organization, end = io.hiki.core.export.PdfSlot.Text),
                footer = io.hiki.core.export.PdfBand(start = io.hiki.core.export.PdfSlot.Date, end = io.hiki.core.export.PdfSlot.PageNumber),
                slotText = "Team offsite 2027",
                fonts = io.hiki.app.fonts.FontThemeSetting.preset("editorial").selection,
            ),
        )
        // The Editorial theme instanced from the bundled files (as ExportFonts does).
        val resources = File("src/commonMain/composeResources")
        fun read(path: String) = File(resources, path).readBytes()
        val themed = PdfFonts(
            regular = io.hiki.core.export.PdfFontFile(read("font/raleway.ttf"), 500f),
            semibold = io.hiki.core.export.PdfFontFile(read("font/raleway.ttf"), 700f),
            bold = io.hiki.core.export.PdfFontFile(read("font/raleway.ttf"), 800f),
            mono = io.hiki.core.export.PdfFontFile(read("font/ibm_plex_mono_regular.ttf")),
            monoBold = io.hiki.core.export.PdfFontFile(read("font/ibm_plex_mono_bold.ttf")),
            heading = io.hiki.core.export.PdfFontFile(read("font/instrument_serif.ttf"), null, 1.12f),
            fallback = io.hiki.core.export.PdfFontFile(read("files/pdf/inter-400.ttf")),
        )
        val page = kotlinx.coroutines.runBlocking { source.page(options) }
        val pdf = options.pdf.options("2 Dec 2026", PdfOrganization("Ontic Labs"))
        File(output, "sample-inter.pdf").writeBytes(PageExport.renderPdf(ExportInput(page, pdf = pdf), source.fonts).file.bytes)
        File(output, "sample-editorial.pdf").writeBytes(PageExport.renderPdf(ExportInput(page, pdf = pdf), themed).file.bytes)
    }
}
