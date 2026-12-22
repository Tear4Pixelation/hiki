package io.hiki.app.select

import androidx.compose.material3.Text
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import io.hiki.app.theme.HikiTheme
import io.hiki.core.model.ChoiceId
import io.hiki.core.model.SelectChoice
import io.hiki.core.properties.ChoiceColors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The choices editor (ui-select.md): palette, icon picker, keyboard move; and the colour rules it draws with. */
@OptIn(ExperimentalTestApi::class)
class ChoiceEditorUiTest {
    private val low = SelectChoice(ChoiceId("00000000-0000-7000-8000-000000000001"), "Low")
    private val high = SelectChoice(ChoiceId("00000000-0000-7000-8000-000000000002"), "High", color = "red", icon = "🔥")

    private class Recorder : ChoiceEditorActions {
        val calls = mutableListOf<String>()
        override fun move(fromIndex: Int, toIndex: Int) { calls += "move $fromIndex→$toIndex" }
        override fun setColor(choiceId: ChoiceId, color: String?) { calls += "color $color" }
        override fun setIcon(choiceId: ChoiceId, icon: String?) { calls += "icon $icon" }
        override fun rename(choiceId: ChoiceId, label: String) { calls += "rename $label" }
        override fun remove(choiceId: ChoiceId) { calls += "remove" }
    }

    @Test
    fun paletteIconPickerAndKeyboardMoveCallTheActions() = runComposeUiTest {
        val recorder = Recorder()
        setContent { HikiTheme { ChoiceEditor(listOf(low, high), recorder) { Text("add") } } }
        onNodeWithTag(SelectTestTags.colorButton("Low")).performClick()
        onNodeWithTag(SelectTestTags.swatch("blue")).performClick()
        onNodeWithTag(SelectTestTags.iconButton("Low")).performClick()
        onNodeWithTag(SelectTestTags.ICON_SEARCH).performTextInput("rocket")
        onNodeWithTag(SelectTestTags.cell("🚀")).performClick()
        // The Icons tab offers Material Symbols, stored by name.
        onNodeWithTag(SelectTestTags.iconButton("High")).performClick()
        onNodeWithTag(SelectTestTags.tab("Icons")).performClick()
        onNodeWithTag(SelectTestTags.ICON_SEARCH).performTextInput("flag")
        onNodeWithTag(SelectTestTags.cell("flag")).performClick()
        onNodeWithTag(SelectTestTags.chip("Low")).requestFocus()
        onNodeWithTag(SelectTestTags.chip("Low")).performKeyInput { withKeyDown(Key.AltLeft) { pressKey(Key.DirectionRight) } }
        assertEquals(listOf("color blue", "icon 🚀", "icon flag", "move 0→1"), recorder.calls)
    }

    /**
     * Regression (reported 2026-11-25): after dragging a chip and letting go the chips froze until the section was
     * collapsed and expanded again. The drop and later edits (the echo, an added choice, a rename) must show.
     */
    @Test
    fun afterADragTheChipsStillFollowTheChoices() = runComposeUiTest {
        val choices = androidx.compose.runtime.mutableStateListOf(
            low,
            high,
            SelectChoice(ChoiceId("00000000-0000-7000-8000-000000000003"), "Mid"),
        )
        val moves = mutableListOf<String>()
        val actions = object : ChoiceEditorActions {
            override fun move(fromIndex: Int, toIndex: Int) {
                moves += "move $fromIndex→$toIndex"
                choices.add(toIndex, choices.removeAt(fromIndex))
            }
            override fun setColor(choiceId: ChoiceId, color: String?) {}
            override fun setIcon(choiceId: ChoiceId, icon: String?) {}
            override fun rename(choiceId: ChoiceId, label: String) {
                val index = choices.indexOfFirst { it.id == choiceId }
                choices[index] = choices[index].copy(label = label)
            }
            override fun remove(choiceId: ChoiceId) { choices.removeAll { it.id == choiceId } }
        }
        setContent { HikiTheme { ChoiceEditor(choices.toList(), actions) { Text("add") } } }
        fun chipOrder(): List<String> = listOf("Low", "High", "Mid", "Top", "Lowest")
            .mapNotNull { label -> onAllNodesWithTag(SelectTestTags.chip(label)).fetchSemanticsNodes().singleOrNull()?.let { label to it.boundsInRoot } }
            .sortedWith(compareBy({ it.second.top }, { it.second.left }))
            .map { it.first }
        // Drags a chip by its right part (root coordinates) until the pointer is past [past]'s right edge, then lets go.
        fun dragPast(label: String, past: String) {
            val from = onNodeWithTag(SelectTestTags.chip(label)).fetchSemanticsNode().boundsInRoot
            val target = onNodeWithTag(SelectTestTags.chip(past)).fetchSemanticsNode().boundsInRoot
            val start = androidx.compose.ui.geometry.Offset(from.right - 6f, from.center.y)
            val distance = target.right + 12f - start.x
            onRoot().performMouseInput {
                moveTo(start)
                press()
            }
            // A frame between moves, as with a real mouse (the chips make room while the pointer passes).
            for (step in 1..20) {
                onRoot().performMouseInput { moveTo(start + androidx.compose.ui.geometry.Offset(distance * step / 20f, 0f)) }
                waitForIdle()
            }
            onRoot().performMouseInput { release() }
            waitForIdle()
        }
        dragPast("Low", past = "Mid")
        assertEquals(listOf("move 0→2"), moves)
        assertEquals(listOf("High", "Mid", "Low"), chipOrder())
        // Later changes still show without a recompose forced from outside.
        choices.add(SelectChoice(ChoiceId("00000000-0000-7000-8000-000000000004"), "Top"))
        waitForIdle()
        assertEquals(listOf("High", "Mid", "Low", "Top"), chipOrder())
        actions.rename(low.id, "Lowest")
        waitForIdle()
        assertEquals(listOf("High", "Mid", "Lowest", "Top"), chipOrder())
        // And a second drag works too.
        dragPast("High", past = "Top")
        assertEquals(listOf("Mid", "Lowest", "Top", "High"), chipOrder())
    }

    @Test
    fun onPhonesThePaletteAndTheIconPickerAreBottomSheets() = runComposeUiTest {
        val recorder = Recorder()
        setContent {
            androidx.compose.runtime.CompositionLocalProvider(LocalChoicePickersAsSheets provides true) {
                HikiTheme { ChoiceEditor(listOf(low), recorder) { Text("add") } }
            }
        }
        onNodeWithTag(SelectTestTags.colorButton("Low")).performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag(SelectTestTags.SHEET).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag(SelectTestTags.PALETTE).assertExists()
        onNodeWithTag(SelectTestTags.swatch("blue")).performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag(SelectTestTags.SHEET).fetchSemanticsNodes().isEmpty() }
        onNodeWithTag(SelectTestTags.iconButton("Low")).performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTag(SelectTestTags.SHEET).fetchSemanticsNodes().isNotEmpty() }
        onNodeWithTag(SelectTestTags.ICON_PICKER).assertExists()
        onNodeWithTag(SelectTestTags.ICON_SEARCH).performTextInput("rocket")
        onNodeWithTag(SelectTestTags.cell("🚀")).performClick()
        assertEquals(listOf("color blue", "icon 🚀"), recorder.calls)
    }

    @Test
    fun theCustomColourPanelAppliesAHexColour()= runComposeUiTest {
        val recorder = Recorder()
        setContent { HikiTheme { ChoiceEditor(listOf(low), recorder) { Text("add") } } }
        onNodeWithTag(SelectTestTags.colorButton("Low")).performClick()
        onNodeWithTag(SelectTestTags.CUSTOM_COLOR).performClick()
        onNodeWithTag(SelectTestTags.HUE_SLIDER).assertExists()
        onNode(hasText("Apply")).performClick()
        val applied = recorder.calls.single().removePrefix("color ")
        assertTrue(ChoiceColors.isCustom(applied), applied)
    }

    @Test
    fun tonesFollowTheThemeAndCustomColoursKeepTheirHue() {
        val light = androidx.compose.material3.lightColorScheme()
        val dark = androidx.compose.material3.darkColorScheme()
        val lightRed = choiceTones("red", light)
        val darkRed = choiceTones("red", dark)
        assertFalse(lightRed.neutral)
        assertTrue(lightRed.container.luminance() > 0.7f && lightRed.content.luminance() < 0.2f, "light: pale container, dark text")
        assertTrue(darkRed.container.luminance() < 0.2f && darkRed.content.luminance() > 0.7f, "dark: deep container, light text")
        assertTrue(choiceTones(null, light).neutral)
        assertEquals(light.surfaceContainerHighest, choiceTones(null, light).container)
        // A custom colour keeps its hue; the slider's colour is a valid stored custom colour.
        val custom = customColorForHue(200.0)
        assertTrue(ChoiceColors.isCustom(custom), custom)
        assertEquals(200.0, hueOf(custom)!!, 2.0)
        assertEquals("Blue", colorName("blue"))
        assertEquals("No colour", colorName(null))
    }

    @Test
    fun selectMenuLabelsShareOneStartEdgeAndTheIconTrails() = runComposeUiTest {
        setContent {
            HikiTheme {
                io.hiki.app.ui.menu.HikiMenu(
                    expanded = true,
                    onDismissRequest = {},
                    leadingSlotWidth = SelectMetrics.MenuLeadingWidth,
                ) {
                    group {
                        for (choice in listOf(low, high)) {
                            item(
                                choice.label,
                                leadingIcon = { ChoiceMenuLeading(choice) },
                                trailingContent = choiceMenuTrailing(choice)?.let { trailing ->
                                    { androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.testTag("trailing-${choice.label}")) { trailing() } }
                                },
                                onClick = {},
                            )
                        }
                    }
                }
            }
        }
        val lowStart = onNodeWithText("Low").fetchSemanticsNode().boundsInRoot.left
        val highStart = onNodeWithText("High").fetchSemanticsNode().boundsInRoot.left
        assertEquals(lowStart, highStart)
        onNodeWithTag("trailing-High", useUnmergedTree = true).assertExists()
        onAllNodesWithTag("trailing-Low", useUnmergedTree = true).assertCountEquals(0)
        assertTrue(onNodeWithTag("trailing-High", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.left > highStart)
    }
}
