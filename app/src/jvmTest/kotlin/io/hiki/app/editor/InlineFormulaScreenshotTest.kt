package io.hiki.app.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.code.CODE_FIELD_TAG
import io.hiki.app.databases.DatabasesFixture
import io.hiki.app.theme.HikiTheme
import io.hiki.core.editing.TextWithSelection
import io.hiki.core.embeds.InlineFormulas
import io.hiki.core.model.PageId
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Screenshots of inline formulas for visual review (light and dark) into build/editor-screenshots/: chips in inactive
 * and active blocks (linked, labelled, plain, broken), a linked chip's popover, the `{=` code field and the
 * `/link-property` picker. Only checks that the images were written.
 */
@OptIn(ExperimentalTestApi::class)
class InlineFormulaScreenshotTest {
    private val outputDirectory = File("build/editor-screenshots").apply { mkdirs() }

    private fun ComposeUiTest.save(name: String) {
        waitForIdle()
        val file = File(outputDirectory, "$name.png")
        ImageIO.write(onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage(), "png", file)
        assertTrue(file.length() > 0)
    }

    @Test
    fun light() = shots(dark = false)

    @Test
    fun dark() = shots(dark = true)

    private fun shots(dark: Boolean) = runComposeUiTest {
        val theme = if (dark) "dark" else "light"
        DatabasesFixture(withBlock = false).open().use { fixture ->
            val pages = fixture.pages.map { (title, id) -> LinkablePage(id, title) }
            setContent {
                HikiTheme(darkTheme = dark) {
                    Box(Modifier.size(820.dp, 560.dp).background(MaterialTheme.colorScheme.surface)) {
                        PageEditor(
                            editor = fixture.editor,
                            pageTitle = { id -> fixture.pages.entries.firstOrNull { it.value == id }?.key ?: "Grades".takeIf { id == fixture.hostPageId } },
                            onOpenPage = {},
                            onHistoryShortcut = { false },
                            contentPadding = PaddingValues(24.dp),
                            linkablePages = pages,
                            storedTitle = "Grades",
                            modifier = Modifier.size(820.dp, 560.dp),
                            header = {},
                        )
                    }
                }
            }
            val algebra = fixture.pages.getValue("Algebra test")
            val linked = InlineFormulas.linkPropertyText(null, algebra, listOf(fixture.grade))
            val labelled = InlineFormulas.linkPropertyText("Physics: ", fixture.pages.getValue("Physics quiz"), listOf(fixture.grade))
            val broken = InlineFormulas.linkPropertyText("Old grade", PageId.generate(), listOf(fixture.grade))
            val first = "My algebra grade is $linked, $labelled. We wrote {= pages(Assessment).count() } assessments so far; a deleted one: $broken."
            runOnIdle {
                fixture.editor.activate(fixture.firstBlockId, CaretPlacement.AtOffset(0))
                fixture.editor.editActiveText { TextWithSelection(first, first.length, first.length) }
                fixture.editor.deactivate()
            }
            waitUntil(timeoutMillis = 10_000) { InlineFormulas.of(first).all { fixture.editor.formulaValues[it.source] != null } }
            save("inline-formulas-$theme")

            // The active block shows chips too; the caret after the plain formula's chip.
            val plain = InlineFormulas.of(first)[2]
            runOnIdle { fixture.editor.activate(fixture.firstBlockId, CaretPlacement.AtOffset(plain.raw.end)) }
            save("inline-formulas-active-$theme")

            // A linked chip's popover: its value edited in place.
            runOnIdle { fixture.editor.openChipPopover(fixture.firstBlockId, InlineFormulas.of(first)[0]) }
            waitUntil(timeoutMillis = 5_000) { runCatching { onNodeWithTag(CHIP_POPOVER_TAG).assertExists() }.isSuccess }
            save("inline-formulas-popover-linked-$theme")
            runOnIdle { fixture.editor.closeChipPopover() }
            runOnIdle { fixture.editor.openChipPopover(fixture.firstBlockId, plain) }
            save("inline-formulas-popover-formula-$theme")
            runOnIdle { fixture.editor.closeChipPopover() }

            // Typing `{=` in the second block opens the code field.
            val second = fixture.editor.blocks[1]
            runOnIdle { fixture.editor.activate(second.id, CaretPlacement.AtOffset(second.text.length)) }
            waitForIdle()
            onNode(isFocused() and hasSetTextAction()).performTextInput(" Average: {=")
            waitForIdle()
            onNodeWithTag(CODE_FIELD_TAG).performTextInput("pages(Assessment).avg(it.grade)")
            save("inline-formulas-code-field-$theme")
            onNodeWithTag(FORMULA_FIELD_DONE_TAG).performClick()
            waitForIdle()

            // `/link-property`: the property step.
            onNode(isFocused() and hasSetTextAction()).performTextInput(" /link-prop")
            waitForIdle()
            onNode(isFocused()).performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            val pickerField = isFocused() and hasSetTextAction() and hasAnyAncestor(hasTestTag(LINK_PROPERTY_PICKER_TAG))
            onNode(pickerField).performTextInput("Essay")
            waitForIdle()
            onNode(pickerField).performKeyInput { pressKey(Key.Enter) }
            waitUntil(timeoutMillis = 10_000) { runCatching { onNodeWithText("grade").assertExists() }.isSuccess }
            save("inline-formulas-link-property-$theme")
        }
    }
}
