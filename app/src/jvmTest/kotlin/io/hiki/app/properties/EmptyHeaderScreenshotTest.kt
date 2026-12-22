package io.hiki.app.properties

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.PageEditor
import io.hiki.app.theme.HikiTheme
import io.hiki.core.model.BlockId
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * The empty page header (ui-properties.md "Empty header", decided 2026-11-17) in the real page editor, rendered
 * headlessly (Skia, 2x) into build/properties-screenshots/empty-header-*.png: a page without tags, types or properties
 * at rest, with the title hovered and with the title focused, on desktop (760 dp) and phone (360 dp), light and dark;
 * and a page with types and tags for comparison (unchanged). Only checks that the images were written.
 */
class EmptyHeaderScreenshotTest {
    private val outputDirectory = File("build/properties-screenshots").apply { mkdirs() }

    private enum class State { Rest, Hovered, Focused }

    @Test
    fun emptyPageDesktop() = forBothThemes { dark ->
        for (state in State.entries) shoot(PropertiesFixture.Content.Bare, "desktop", widthDp = 760, heightDp = 260, dark, state)
    }

    @Test
    fun emptyPagePhone() = forBothThemes { dark ->
        // Touch has no hover: the chips show while the title is focused.
        for (state in listOf(State.Rest, State.Focused)) shoot(PropertiesFixture.Content.Bare, "phone", widthDp = 360, heightDp = 300, dark, state)
    }

    @Test
    fun pageWithTypesAndTags() = forBothThemes { dark ->
        shoot(PropertiesFixture.Content.Full, "full-desktop", widthDp = 760, heightDp = 420, dark, State.Rest)
    }

    private fun shoot(content: PropertiesFixture.Content, form: String, widthDp: Int, heightDp: Int, dark: Boolean, state: State) {
        val fixture = PropertiesFixture(
            content = content,
            extraChanges = { opened ->
                listOf(Change.BlockCreate(BlockId.generate(), opened.pageId, FractionalIndex.between(null, null), FIRST_BLOCK))
            },
        ).open()
        val name = "empty-header-$form-${state.name.lowercase()}-${if (dark) "dark" else "light"}"
        val scale = 2f
        val scene = ImageComposeScene(width = (widthDp * scale).toInt(), height = (heightDp * scale).toInt(), density = Density(scale)) {
            HikiTheme(darkTheme = dark) {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
                        PageEditor(
                            editor = fixture.editor,
                            pageTitle = { "The Hobbit" },
                            onOpenPage = {},
                            onHistoryShortcut = { false },
                            contentPadding = PaddingValues(horizontal = if (widthDp < 600) 16.dp else 40.dp, vertical = 24.dp),
                            linkablePages = emptyList(),
                            storedTitle = "The Hobbit",
                            modifier = Modifier.fillMaxSize(),
                            header = { Text("Library / Fantasy", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) },
                        )
                    }
                }
            }
        }
        try {
            var image = scene.render(0)
            when (state) {
                State.Rest -> Unit
                // Over the title's text.
                State.Hovered -> scene.sendPointerEvent(PointerEventType.Move, Offset(120f * scale, 60f * scale))
                State.Focused -> fixture.editor.focusTarget!!.focusTitle()
            }
            for (frame in 1 until 20) {
                Thread.sleep(5)
                image.close()
                image = scene.render(frame * 16_000_000L)
            }
            val file = File(outputDirectory, "$name.png")
            file.writeBytes(image.encodeToData(EncodedImageFormat.PNG)!!.bytes)
            image.close()
            assertTrue(file.length() > 0)
        } finally {
            scene.close()
            fixture.close()
        }
    }

    private fun forBothThemes(block: (dark: Boolean) -> Unit) {
        block(false)
        block(true)
    }

    private companion object {
        const val FIRST_BLOCK = "In a hole in the ground there lived a hobbit."
    }
}
