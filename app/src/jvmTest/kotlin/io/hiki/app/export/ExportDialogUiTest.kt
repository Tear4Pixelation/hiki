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
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.theme.HikiTheme
import io.hiki.core.export.ExportBlock
import io.hiki.core.export.ExportFile
import io.hiki.core.export.ExportFormat
import io.hiki.core.export.ExportInput
import io.hiki.core.export.ExportPage
import io.hiki.core.export.ExportProperty
import io.hiki.core.export.PageExport
import io.hiki.core.model.PageId
import kotlinx.coroutines.CompletableDeferred
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The Export dialog (docs/export.md "Export dialog: approved 2026-11-20") over a fake page source and file saver. */
@OptIn(ExperimentalTestApi::class)
class ExportDialogUiTest {
    private class FakeSource : ExportSource {
        val pageLoads = mutableListOf<ExportOptions>()

        override suspend fun page(options: ExportOptions): ExportPage {
            pageLoads += options
            return ExportPage(
                id = PageId("weekly"),
                title = "Weekly notes",
                properties = if (options.includeProperties) listOf(ExportProperty("Status", "Done"), ExportProperty("Owner", "Ana Smith")) else emptyList(),
                blocks = listOf(
                    ExportBlock.Text("## This week"),
                    ExportBlock.Text(if (options.inlineFormulaValues) "Budget left: € 1,240" else "Budget left: {= sum(budget) }"),
                    ExportBlock.Text("- [x] Order coffee\n- [ ] Plan the offsite"),
                ),
                subpages = if (options.includeSubpages) {
                    listOf(ExportPage(PageId("recipes"), "Recipes"), ExportPage(PageId("budget"), "Budget"))
                } else {
                    emptyList()
                },
            )
        }

        override suspend fun export(format: ExportFormat, options: ExportOptions): ExportFile {
            // PDF needs the bundled fonts; the dialog only needs a size and the sheet count from it.
            if (format == ExportFormat.Pdf) return ExportFile("Weekly notes.pdf", format.mimeType, "%PDF /Type /Page /Type /Page".encodeToByteArray())
            return PageExport.export(ExportInput(page(options), header = options.header), format)
        }

        override suspend fun exportAndSave(format: ExportFormat, options: ExportOptions, saver: FileSaver): Boolean {
            val file = export(format, options)
            return saver.save(file.name, file.mimeType, file.bytes)
        }
    }

    private class Saved(val name: String, val mimeType: String, val text: String)

    private class Harness {
        val source = FakeSource()
        val saved = mutableListOf<Saved>()
        var saveResult = true
        var gate: CompletableDeferred<Unit>? = null
        var open by mutableStateOf(true)
        lateinit var state: ExportDialogState
    }

    private fun ComposeUiTest.show(subpageCount: Int = 2): Harness {
        val harness = Harness()
        current = harness
        val saver = FileSaver { name, mimeType, bytes ->
            harness.gate?.await()
            harness.saved += Saved(name, mimeType, bytes.decodeToString())
            harness.saveResult
        }
        setContent {
            HikiTheme(darkTheme = false) {
                Box(Modifier.requiredSize(1100.dp, 760.dp)) {
                    val scope = rememberCoroutineScope()
                    val snackbars = remember { SnackbarHostState() }
                    val state = remember {
                        ExportDialogState(
                            pageTitle = "Weekly notes",
                            subpageCount = subpageCount,
                            source = harness.source,
                            scope = scope,
                            saver = saver,
                            onExported = { harness.open = false },
                        ).also { harness.state = it }
                    }
                    LaunchedEffect(state) { state.start() }
                    if (harness.open) ExportDialog(state, onClose = { harness.open = false }, snackbars = snackbars)
                }
            }
        }
        waitUntil(timeoutMillis = 5_000) { harness.state.page != null }
        return harness
    }

    private fun ComposeUiTest.markdownPreview(): String {
        waitForIdle()
        val node = onNodeWithTag("export-preview-markdown", useUnmergedTree = true).fetchSemanticsNode()
        return node.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }.orEmpty()
    }

    private fun ComposeUiTest.exists(tag: String): Boolean = onAllNodes(tag).isNotEmpty()

    private fun ComposeUiTest.onAllNodes(tag: String) =
        onNodeWithTag(tag, useUnmergedTree = true).let { runCatching { it.fetchSemanticsNode() }.getOrNull() }?.let { listOf(it) }.orEmpty()

    private fun ComposeUiTest.hasText(text: String): Boolean =
        onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun formatSwitchesThePreviewAndPaperShowsOnlyForPdf() = runComposeUiTest {
        show()
        // PDF by default: an A4 sheet, the Paper group, the file name.
        assertTrue(exists("export-preview-pdf-a4"))
        assertTrue(exists("export-paper-group"))
        onNodeWithTag("export-paper-letter", useUnmergedTree = true).performScrollTo().performClick()
        waitForIdle()
        assertTrue(exists("export-preview-pdf-letter"))
        waitUntil(timeoutMillis = 5_000) { hasText("Weekly notes.pdf · about 1 KB") }

        onNodeWithTag("export-format-md", useUnmergedTree = true).performScrollTo().performClick()
        waitForIdle()
        assertFalse(exists("export-paper-group"))
        assertTrue(hasText("Weekly notes.md"))
        val markdown = markdownPreview()
        assertTrue("# Weekly notes" in markdown, markdown)
        // Properties are off by default (docs/pdf-export-options.md "As decided").
        assertFalse("Status" in markdown, markdown)
        assertTrue("- [x] Order coffee" in markdown, markdown)

        onNodeWithTag("export-format-html", useUnmergedTree = true).performScrollTo().performClick()
        waitForIdle()
        assertTrue(exists("export-preview-html"))
        assertFalse(exists("export-paper-group"))
    }

    @Test
    fun titleOffHidesTheTitleFieldAndLeavesTheTitleOut() = runComposeUiTest {
        show()
        onNodeWithTag("export-format-md", useUnmergedTree = true).performScrollTo().performClick()
        assertTrue(exists("export-title-field"))
        assertTrue(hasText("At the top of the file"))

        // An edited title shows the undo button, which goes back to the page title.
        onNodeWithTag("export-title-field", useUnmergedTree = true).performTextReplacement("Week 47")
        waitForIdle()
        assertTrue("# Week 47" in markdownPreview())
        onNodeWithTag("export-title-undo", useUnmergedTree = true).performScrollTo().performClick()
        waitForIdle()
        assertFalse(exists("export-title-undo"))
        assertTrue("# Weekly notes" in markdownPreview())

        onNodeWithTag("export-title-row", useUnmergedTree = true).performScrollTo().performClick()
        waitForIdle()
        assertFalse(exists("export-title-field"))
        assertTrue(hasText("Left out"))
        assertFalse("# Weekly notes" in markdownPreview())
        assertEquals(null, harness().header())
    }

    @Test
    fun propertiesAreOffByDefaultAndOnShowsThem() = runComposeUiTest {
        show()
        onNodeWithTag("export-format-md", useUnmergedTree = true).performScrollTo().performClick()
        // Off by default; on, the preview shows them.
        assertTrue(hasText("Removed"))
        assertFalse("Status" in markdownPreview())
        assertFalse(harness().options().includeProperties)
        onNodeWithTag("export-properties-row", useUnmergedTree = true).performScrollTo().performClick()
        waitForIdle()
        assertTrue(hasText("Status, Owner"))
        assertTrue("Status" in markdownPreview())
        assertTrue(harness().options().includeProperties)
    }

    @Test
    fun subpagesRowDescribesTheExportAndHidesWithoutSubpages() = runComposeUiTest {
        show()
        assertTrue(hasText("2 subpages, left out"))
        onNodeWithTag("export-subpages-row", useUnmergedTree = true).performScrollTo().performClick()
        waitForIdle()
        assertTrue(hasText("2 subpages, after the page"))
        onNodeWithTag("export-format-md", useUnmergedTree = true).performScrollTo().performClick()
        waitForIdle()
        assertTrue(hasText("2 subpages, as a ZIP"))
        assertEquals("Weekly notes.zip", harness().fileName)
        waitUntil(timeoutMillis = 5_000) { "Weekly notes/Recipes.md" in markdownPreview() }
    }

    @Test
    fun noSubpagesNoRow() = runComposeUiTest {
        show(subpageCount = 0)
        assertFalse(exists("export-subpages-row"))
        assertTrue(exists("export-formulas-row"))
    }

    @Test
    fun formulasSwitchRebuildsThePage() = runComposeUiTest {
        val harness = show()
        onNodeWithTag("export-format-md", useUnmergedTree = true).performScrollTo().performClick()
        assertTrue(hasText("Today’s values"))
        onNodeWithTag("export-formulas-row", useUnmergedTree = true).performScrollTo().performClick()
        waitUntil(timeoutMillis = 5_000) { "{= sum(budget) }" in markdownPreview() }
        assertTrue(hasText("The formulas’ code"))
        assertFalse(harness.source.pageLoads.last().inlineFormulaValues)
    }

    @Test
    fun exportSavesTheFileAndCloses() = runComposeUiTest {
        val harness = show()
        onNodeWithTag("export-format-md", useUnmergedTree = true).performScrollTo().performClick()
        onNodeWithTag("export-confirm", useUnmergedTree = true).performClick()
        waitUntil(timeoutMillis = 5_000) { !harness.open }
        assertEquals(1, harness.saved.size)
        assertEquals("Weekly notes.md", harness.saved.single().name)
        assertEquals("text/markdown", harness.saved.single().mimeType)
        assertTrue(harness.saved.single().text.startsWith("# Weekly notes"))
    }

    @Test
    fun aCancelledSaveDialogKeepsTheDialogOpen() = runComposeUiTest {
        val harness = show()
        harness.saveResult = false
        onNodeWithTag("export-format-html", useUnmergedTree = true).performScrollTo().performClick()
        onNodeWithTag("export-confirm", useUnmergedTree = true).performClick()
        waitUntil(timeoutMillis = 5_000) { harness.saved.isNotEmpty() }
        waitForIdle()
        assertTrue(harness.open)
        assertEquals("Weekly notes.html", harness.saved.single().name)
        assertTrue(harness.saved.single().mimeType.startsWith("text/html"))
    }

    @Test
    fun exportShowsProgressWhileRunning() = runComposeUiTest {
        val harness = show()
        val gate = CompletableDeferred<Unit>().also { harness.gate = it }
        onNodeWithTag("export-confirm", useUnmergedTree = true).performClick()
        waitUntil(timeoutMillis = 5_000) { harness.state.exporting }
        waitForIdle()
        onNodeWithTag("export-confirm", useUnmergedTree = true).assertIsNotEnabled()
        assertTrue(exists("export-progress"))
        gate.complete(Unit)
        waitUntil(timeoutMillis = 5_000) { !harness.open }
    }

    @Test
    fun cancelCloses() = runComposeUiTest {
        val harness = show()
        onNodeWithTag("export-cancel", useUnmergedTree = true).performClick()
        waitForIdle()
        assertFalse(harness.open)
        assertTrue(harness.saved.isEmpty())
    }

    private var current: Harness? = null

    private fun harness(): ExportDialogState = current!!.state
}
