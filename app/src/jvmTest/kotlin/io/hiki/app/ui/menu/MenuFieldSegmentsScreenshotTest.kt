package io.hiki.app.ui.menu

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.LinkablePage
import io.hiki.app.editor.select.PAGE_PICKER_FIELD_TAG
import io.hiki.app.editor.select.PagePickerMenu
import io.hiki.app.properties.PropertiesTestTags
import io.hiki.app.properties.TagPickerMenu
import io.hiki.app.properties.WorkspaceTag
import io.hiki.app.select.ChoicePalette
import io.hiki.app.select.SelectTestTags
import io.hiki.app.theme.HikiTheme
import io.hiki.core.model.PageId
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Menus with a text field, rendered headlessly into hiki/app/build/menu-field-segments-screenshots/ (light and dark):
 * the field is a stadium segment of its own above the item groups. The page picker (`/embed`, Move to…), the tag picker
 * with a query typed, and the colour palette's Custom colour… (the hex field segment). Remind me's are in
 * ReminderScreenshotTest (build/scheduler-review1-screenshots).
 */
@OptIn(ExperimentalTestApi::class)
class MenuFieldSegmentsScreenshotTest {
    private val outputDirectory = File("build/menu-field-segments-screenshots").apply { mkdirs() }

    private val pages = listOf(
        LinkablePage(PageId("physics"), "Physics", path = listOf("School")),
        LinkablePage(PageId("chemistry"), "Chemistry", path = listOf("School")),
        LinkablePage(PageId("plans"), "Plans for December"),
        LinkablePage(PageId("reading"), "Reading list"),
    )

    @Test
    fun pagePickerLight() = runDesktopComposeUiTest(width = 420, height = 520) { pagePicker(dark = false) }

    @Test
    fun pagePickerDark() = runDesktopComposeUiTest(width = 420, height = 520) { pagePicker(dark = true) }

    @Test
    fun tagPickerLight() = runDesktopComposeUiTest(width = 420, height = 420) { tagPicker(dark = false) }

    @Test
    fun tagPickerDark() = runDesktopComposeUiTest(width = 420, height = 420) { tagPicker(dark = true) }

    @Test
    fun customColourLight() = runDesktopComposeUiTest(width = 420, height = 560) { customColour(dark = false) }

    @Test
    fun customColourDark() = runDesktopComposeUiTest(width = 420, height = 560) { customColour(dark = true) }

    private fun DesktopComposeUiTest.pagePicker(dark: Boolean) {
        show(dark) {
            PagePickerMenu(title = "Embed blocks from", pages = pages, onPick = {}, onDismiss = {})
        }
        save("page-picker-${theme(dark)}")
        onNodeWithTag(PAGE_PICKER_FIELD_TAG).performTextInput("ph")
        save("page-picker-typed-${theme(dark)}")
    }

    private fun DesktopComposeUiTest.tagPicker(dark: Boolean) {
        show(dark) {
            TagPickerMenu(
                expanded = true,
                onDismiss = {},
                loadTags = { listOf(WorkspaceTag("physics", 4), WorkspaceTag("photos", 2), WorkspaceTag("plans", 7)) },
                onPick = {},
                selected = "plans",
            )
        }
        save("tag-picker-${theme(dark)}")
        onNodeWithTag(PropertiesTestTags.TAG_SEARCH).performTextInput("ph")
        save("tag-picker-typed-${theme(dark)}")
    }

    private fun DesktopComposeUiTest.customColour(dark: Boolean) {
        show(dark) {
            ChoicePalette(expanded = true, choiceLabel = "Physics", current = "#3b7dd8", onPick = {}, onDismiss = {})
        }
        onNodeWithTag(SelectTestTags.CUSTOM_COLOR).performClick()
        save("custom-colour-${theme(dark)}")
    }

    private fun theme(dark: Boolean) = if (dark) "dark" else "light"

    /** [menu] in a Box (its anchor) on the theme's surface, as in the app. */
    private fun DesktopComposeUiTest.show(dark: Boolean, menu: @Composable () -> Unit) {
        setContent {
            HikiTheme(darkTheme = dark) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).padding(16.dp)) {
                    Box(Modifier.size(width = 120.dp, height = 24.dp)) {
                        Text("Anchor", color = MaterialTheme.colorScheme.onSurface)
                        menu()
                    }
                }
            }
        }
        waitForIdle()
    }

    /** The window with every popup drawn over it at its place (as ReminderScreenshotTest). */
    private fun DesktopComposeUiTest.save(name: String) {
        waitForIdle()
        val roots = onAllNodes(isRoot())
        val count = roots.fetchSemanticsNodes().size
        val base = roots[0].captureToImage().toAwtImage()
        val image = BufferedImage(base.width, base.height, BufferedImage.TYPE_INT_ARGB)
        val graphics = image.createGraphics()
        graphics.drawImage(base, 0, 0, null)
        for (index in 1 until count) {
            val root = roots[index]
            val bounds = root.fetchSemanticsNode().boundsInWindow
            graphics.drawImage(root.captureToImage().toAwtImage(), bounds.left.toInt(), bounds.top.toInt(), null)
        }
        graphics.dispose()
        val file = File(outputDirectory, "$name.png")
        ImageIO.write(image, "png", file)
        assertTrue(file.length() > 0)
    }
}
