package io.hiki.app.editor.spelling

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.graphics.toAwtImage
import io.hiki.app.shell.PHONE_PAGE_MENU_TAG
import io.hiki.app.shell.SPELLING_BUTTON_TAG
import io.hiki.app.spelling.FakeSpellEngine
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test

/** Pictures of spelling in the page (docs/ui-spelling.md), to compare with Protiki/spelling/spelling.html. Written to build/spelling/. */
@OptIn(ExperimentalTestApi::class)
class SpellingScreenshotTest {
    private val outputDirectory = File("build/spelling").also { it.mkdirs() }

    private val texts = arrayOf(
        "Der erste Tag war wrng geplant, und danach kam alles anders als gedacht, weil der Zug zu spät war und wir ein wcihtig langes Stück laufen mussten.",
        "# Eine Überschrift mit wrng",
        "- Ein Punkt mit **wcihtig** und the the Wort",
        "- [ ] Aufgabe hiki",
        "> Ein Zitat mit wrng darin",
        "> [!tip] Hinweis\n> Im Kasten steht wcihtig",
        "Eine Formel \$a^2 + b^2\$ vor wrng und danach",
        "| Ort | Notiz |\n| --- | --- |\n| Kyoto | sehr wcihtig |\n| Nara | gut |",
    )

    private fun ComposeUiTest.screenshot(name: String) {
        waitForIdle()
        // A popup is a second root over the window.
        val layers = onAllNodes(isRoot()).fetchSemanticsNodes().indices.map { index -> onAllNodes(isRoot())[index].captureToImage().toAwtImage() }
        val image = BufferedImage(layers.first().width, layers.first().height, BufferedImage.TYPE_INT_ARGB)
        val graphics = image.createGraphics()
        layers.forEach { graphics.drawImage(it, 0, 0, null) }
        graphics.dispose()
        ImageIO.write(image, "png", File(outputDirectory, "$name.png"))
    }

    private fun wide(name: String, isDark: Boolean) = runDesktopComposeUiTest(width = 1280, height = 800) {
        SpellingShellFixture(FakeSpellEngine()).use { app ->
            app.open(*texts)
            app.show(this, isDark = isDark, firstText = "Der erste")
            screenshot("$name-marks")
            onNodeWithText("Ein Zitat", substring = true).performClick()
            app.settle(this)
            repeat(30) { onNode(isFocused()).performKeyInput { pressKey(Key.DirectionRight) } }
            onNode(isFocused()).performKeyInput { pressKey(Key.MoveEnd) }
            repeat(6) { onNode(isFocused()).performKeyInput { pressKey(Key.DirectionLeft) } }
            app.settle(this)
            screenshot("$name-chip")
            onNodeWithTag(SpellingTestTags.CHIP).performClick()
            app.settle(this)
            screenshot("$name-menu")
            onNode(isFocused()).performKeyInput { pressKey(Key.Escape) }
            onNodeWithTag(SPELLING_BUTTON_TAG).performClick()
            app.settle(this)
            screenshot("$name-sidebar")
        }
    }

    @Test
    fun light() = wide("light", isDark = false)

    @Test
    fun dark() = wide("dark", isDark = true)

    @Test
    fun phone() = runDesktopComposeUiTest(width = 390, height = 780) {
        SpellingShellFixture(FakeSpellEngine()).use { app ->
            app.open(*texts)
            app.show(this, width = 390, height = 780, firstText = "Der erste")
            onNodeWithText("Aufgabe hiki", substring = true).performTouchInput { click(centerRight.copy(x = 90f)) }
            app.settle(this)
            screenshot("phone-menu")
            onNode(isFocused()).performKeyInput { pressKey(Key.Escape) }
            onNodeWithTag(PHONE_PAGE_MENU_TAG).performClick()
            waitForIdle()
            screenshot("phone-page-menu")
            onNodeWithText("Spelling").performClick()
            app.settle(this)
            screenshot("phone-sheet")
        }
    }
}
