package io.hiki.app.settings

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runDesktopComposeUiTest
import io.hiki.app.identity.paneTone
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.theme.HikiTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import java.io.File
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Settings measured in the running UI (headless desktop, 1 px = 1 dp) against the admin panel's frame (ui-admin.md,
 * Protiki/admin/admin.html) and ui-settings.md: sizes, start edges, the pane's inset and corners. Writes the table to
 * build/settings-layout.md.
 */
@OptIn(ExperimentalTestApi::class)
class SettingsLayoutTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val rows = mutableListOf<String>()

    @AfterTest
    fun cleanUp() = scope.cancel()

    private fun ComposeUiTest.bounds(tag: String): Rect = onNodeWithTag(tag, useUnmergedTree = true).getUnclippedBoundsInRoot().let {
        Rect(it.left.value, it.top.value, it.right.value, it.bottom.value)
    }

    private fun ComposeUiTest.textBounds(text: String, insideTag: String): Rect =
        onNode(hasText(text) and hasAnyAncestor(hasTestTag(insideTag)), useUnmergedTree = true).getUnclippedBoundsInRoot().let {
            Rect(it.left.value, it.top.value, it.right.value, it.bottom.value)
        }

    /** One row of the table: what, the admin reference (or "—"), the Settings spec, the measurement; asserts spec ≈ measured. */
    private fun row(what: String, admin: String, spec: Float, measured: Float) {
        rows += "| $what | $admin | ${format(spec)} | ${format(measured)} |"
        assertTrue(abs(spec - measured) <= 0.5f, "$what: expected $spec dp, measured $measured dp")
    }

    private fun format(value: Float): String = if (value == value.toInt().toFloat()) value.toInt().toString() else "%.1f".format(value)

    private fun writeTable(title: String) {
        val file = File("build/settings-layout.md")
        val header = "\n## $title\n\n| Measure (dp) | Admin reference | Settings spec | Measured |\n|---|---|---|---|\n"
        file.appendText(header + rows.joinToString("\n") + "\n")
        println(header + rows.joinToString("\n"))
        rows.clear()
    }

    @Test
    fun desktopModalDialog() = runDesktopComposeUiTest(width = 1280, height = 800) {
        val backend = signedInSettingsStub(scope)
        var paneColor = 0
        setContent {
            HikiTheme(darkTheme = false) {
                androidx.compose.runtime.CompositionLocalProvider(LocalReducedMotion provides true) {
                    paneColor = paneTone().toArgb()
                    SettingsOverApp(androidx.compose.runtime.remember { testSettingsHost(SettingsDestination.Appearance) }, backend)
                }
            }
        }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasTestTag("settings-theme"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        waitForIdle()

        val dialog = bounds("settings-dialog")
        row("Dialog width (1280 window)", "— (full window)", 1120f, dialog.width)
        row("Dialog height (800 window)", "—", 720f, dialog.height)
        row("Dialog left (centred)", "—", 80f, dialog.left)
        row("Dialog top (centred)", "—", 40f, dialog.top)

        val sidebar = bounds("settings-sidebar")
        row("Sidebar width", "304", 304f, sidebar.width)
        val title = bounds("settings-title")
        // The title is the small app title (headlineMedium, 36 sp line box), centred both ways in a 56 dp bar at the top of
        // the sidebar's content (its tag sits inside the 12 dp top padding): 10 dp above and below (the user, 2026-11-25).
        row("Sidebar title centre, from the sidebar's centre", "0 (centred; user 2026-11-25)", 0f, (title.left + title.width / 2) - (sidebar.left + sidebar.width / 2))
        row("Sidebar title line box height (headlineMedium)", "—", 36f, title.height)
        row("Sidebar title line box, from the bar's top (centred in 56)", "—", 10f, title.top - sidebar.top)
        val search = bounds("settings-search-field")
        row("Search field top, from the bar's top (56 bar + 4)", "—", 60f, search.top - sidebar.top)
        row("Search field, from the sidebar's edge", "12", 12f, search.left - sidebar.left)
        row("Search field height", "48", 48f, search.height)
        row("Search field width", "280", 280f, search.width)
        val searchText = bounds("settings-search")
        row("Search text, from the sidebar's edge", "60 (icon 28 + 20 + 12)", 60f, searchText.left - sidebar.left)
        val groupHeader = bounds("settings-group-Preferences")
        row("Group header text, from the sidebar's edge", "28", 28f, groupHeader.left - sidebar.left)
        val item = bounds("settings-area-appearance")
        row("Item, from the sidebar's edge", "12", 12f, item.left - sidebar.left)
        row("Item height", "48", 48f, item.height)
        row("Item width", "280", 280f, item.width)
        val itemLabel = textBounds("Appearance", "settings-area-appearance")
        row("Item label, from the sidebar's edge", "60", 60f, itemLabel.left - sidebar.left)

        val pane = bounds("settings-pane")
        row("Pane top inset", "8", 8f, pane.top - dialog.top)
        row("Pane end inset", "8", 8f, dialog.right - pane.right)
        row("Pane bottom inset", "8", 8f, dialog.bottom - pane.bottom)
        row("Pane starts at the sidebar's end", "0", 0f, pane.left - sidebar.right)
        // The pane's corner radius: at (8, 8) from its corner a 20 dp corner is inside the pane, a 28 dp one outside.
        val image = onNodeWithTag("settings-pane", useUnmergedTree = true).captureToImage().toPixelMap()
        val insideAt8 = image[8, 8].toArgb() == paneColor
        val outsideAt3 = image[3, 3].toArgb() != paneColor
        row("Pane corner radius (20: (8,8) inside, (3,3) outside)", "28", 20f, if (insideAt8 && outsideAt3) 20f else -1f)

        val column = bounds("settings-page-column")
        row("Page column width (max 720)", "920 (max)", minOf(720f, pane.width - 80f), column.width)
        row("Page column centred (left gap − right gap)", "— (start-aligned)", 0f, (column.left - pane.left) - (pane.right - column.right))
        row("Page column top, from the pane's top", "32", 32f, column.top - pane.top)
        val pageTitle = textBounds("Appearance", "settings-pane")
        row("Page title text, from the column", "0", 16f, pageTitle.left - column.left)
        row("Page title line height (32/40)", "40", 40f, pageTitle.height)
        val sectionHeader = textBounds("Theme and colour", "settings-pane")
        row("Section header text, from the column", "16", 16f, sectionHeader.left - column.left)
        val headline = textBounds("Theme", "settings-pane")
        row("Row headline text, from the column", "16", 16f, headline.left - column.left)
        // Text size (the user's review, 2026-11-17): the preview is a segment above the buttons, 16 dp inside, centred.
        val previewSegment = bounds("settings-text-size-preview-segment")
        val previewText = bounds("settings-text-size-preview")
        val textSizeRow = bounds("settings-text-size")
        row("Text size preview: its segment's bottom + 2 dp gap = the Text size row's top", "—", 0f, textSizeRow.top - (previewSegment.bottom + 2f))
        row("Text size preview segment width (the column)", "—", column.width, previewSegment.width)
        row("Text size preview segment, from the column", "—", 0f, previewSegment.left - column.left)
        row("Text size preview: top inset", "—", 16f, previewText.top - previewSegment.top)
        row("Text size preview: bottom inset", "—", 16f, previewSegment.bottom - previewText.bottom)
        row("Text size preview: centred (left gap − right gap)", "—", 0f, (previewText.left - previewSegment.left) - (previewSegment.right - previewText.right))
        assertTrue(previewText.left - previewSegment.left >= 16f, "the sample keeps at least 16 dp from the segment's start")
        val close = bounds("settings-close")
        row("Close button size", "—", 40f, close.width)
        row("Close button from the pane's top", "—", 12f, close.top - pane.top)
        row("Close button from the pane's end", "—", 12f, pane.right - close.right)
        writeTable("Desktop, 1280 × 800 (modal dialog), Appearance")
    }

    @Test
    fun phoneListAndPage() = runDesktopComposeUiTest(width = 412, height = 915) {
        val backend = signedInSettingsStub(scope)
        val host = testSettingsHost()
        setContent {
            HikiTheme(darkTheme = false) {
                androidx.compose.runtime.CompositionLocalProvider(LocalReducedMotion provides true) { SettingsOverApp(host, backend) }
            }
        }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasTestTag("settings-list"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        waitForIdle()
        val dialog = bounds("settings-dialog")
        row("Dialog (full screen) width", "412", 412f, dialog.width)
        val close = bounds("settings-close")
        row("Close glyph, from the screen's edge (40 dp button, 24 dp glyph)", "16", 16f, close.left + 8f)
        row("List title text, from the screen's edge", "32", 32f, bounds("settings-title").left)
        row("List title line box height (headlineMedium)", "—", 36f, bounds("settings-title").height)
        row("List title, under the 64 dp close bar (16 gap)", "—", 64f + 16f, bounds("settings-title").top - dialog.top)
        row("Search field, from the screen's edge", "16", 16f, bounds("settings-search-field").left)
        row("Group header text, from the screen's edge", "32", 32f, bounds("settings-group-Preferences").left)
        row("Item, from the screen's edge", "16", 16f, bounds("settings-area-appearance").left)
        row("Item label, from the screen's edge", "64", 64f, textBounds("Appearance", "settings-area-appearance").left)

        runOnIdle { host.controller.navigate(SettingsDestination.Editing) }
        waitUntil(timeoutMillis = 5_000) { onAllNodes(hasTestTag("settings-page"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        waitForIdle()
        val column = bounds("settings-page-column")
        row("Page column, from the screen's edge", "16", 16f, column.left)
        row("Page title text, from the screen's edge", "32", 32f, textBounds("Editing", "settings-page").left)
        row("Section header text, from the screen's edge", "32", 32f, textBounds("Typing", "settings-page").left)
        row("Row headline text, from the screen's edge", "32", 32f, textBounds("Smart quotes and dashes", "settings-page").left)
        writeTable("Phone, 412 × 915 (list, then Editing)")
    }

}
