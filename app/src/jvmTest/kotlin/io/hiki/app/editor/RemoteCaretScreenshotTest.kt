package io.hiki.app.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.hiki.app.presence.LocalPageCarets
import io.hiki.app.theme.HikiTheme
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Screenshots of others' carets (RTC R4, ui-rtc-carets.md alternative A) for review against the frozen reference
 * Protiki/rtc-carets/rtc-carets.html, into build/editor-screenshots/rtc-carets-*.png: desktop light and dark, and a
 * phone-width page (flags growing towards the start at the end of the pane). Flags on active carets, dots on idle
 * ones, Sam and Tomás side by side with the later flag moved aside, Ben's selection tint in a list item, a caret in the
 * code block and two in the table.
 */
@OptIn(ExperimentalTestApi::class)
class RemoteCaretScreenshotTest {
    private val outputDirectory = File("build/editor-screenshots").apply { mkdirs() }

    private fun ComposeUiTest.save(name: String) {
        waitForIdle()
        val file = File(outputDirectory, "$name.png")
        ImageIO.write(onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage(), "png", file)
        assertTrue(file.length() > 0)
    }

    @Test
    fun desktopLight() = shot("rtc-carets-light", dark = false, width = 820.dp)

    @Test
    fun desktopDark() = shot("rtc-carets-dark", dark = true, width = 820.dp)

    @Test
    fun phoneLight() = shot("rtc-carets-phone-light", dark = false, width = 390.dp)

    /**
     * Carets next to rendered inline math (rtc-carets-math.png): text-sized like the local caret, not as tall as the
     * line the fraction makes taller. Anna right after the formula, Ben (idle) inside the plain text of the same line,
     * Sam in a plain paragraph below for comparison.
     */
    @Test
    fun inlineMath() = shot("rtc-carets-math", dark = false, width = 820.dp, texts = MATH_TEXTS) { fixture ->
        val blocks = fixture.editor.blocks
        val math = blocks[0]
        val afterFormula = math.text.indexOf("$ stays") + 1
        fixture.setCarets {
            caret("anna", math, afterFormula, typing = true)
            caret("ben", math, math.text.indexOf("ratio") + 5, active = false)
            caret("sam", blocks[1], blocks[1].text.indexOf("line"))
        }
    }

    private fun shot(
        name: String,
        dark: Boolean,
        width: Dp,
        texts: List<String> = RemoteCaretFixture.TEXTS,
        placeCarets: (RemoteCaretFixture) -> Unit = {},
    ) = runComposeUiTest {
        val fixture = RemoteCaretFixture.open(texts)
        placeCarets(fixture)
        try {
            setContent {
                HikiTheme(darkTheme = dark) {
                    CompositionLocalProvider(LocalPageCarets provides fixture.pageCarets) {
                        Box(Modifier.size(width, 620.dp).background(MaterialTheme.colorScheme.surface)) {
                            PageEditor(
                                editor = fixture.editor,
                                pageTitle = { "Launch plan" },
                                onOpenPage = {},
                                onHistoryShortcut = { false },
                                contentPadding = PaddingValues(if (width < 600.dp) 16.dp else 24.dp),
                                linkablePages = emptyList(),
                                storedTitle = "Launch plan",
                                modifier = Modifier.size(width, 620.dp),
                                header = {},
                            )
                        }
                    }
                }
            }
            save(name)
            if (width >= 600.dp && texts == RemoteCaretFixture.TEXTS) {
                // Yuki's face hovered in the facepile: her idle caret is spotlit (the flag back, the halo behind it).
                runOnIdle { fixture.pageCarets.hoveredViewer = "yuki" }
                save("$name-spotlight")
            }
        } finally {
            fixture.close()
        }
    }

    private companion object {
        val MATH_TEXTS = listOf(
            "The ratio \$\\frac{a+b}{c}\$ stays fixed while the team types more text next to it.",
            "A plain line for comparison.",
        )
    }
}
