package io.hiki.app.ui.snackbar

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.hiki.app.theme.HikiTheme
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Renders the snackbar headlessly (Skia, 2x) in light and dark into build/snackbar-screenshots/ for visual review.
 * Not a pixel comparison: it only checks that the images were written.
 */
class HikiSnackbarScreenshotTest {
    private val outputDirectory = File("build/snackbar-screenshots").apply { mkdirs() }

    @Test
    fun variants() {
        for (dark in listOf(false, true)) {
            render("variants-${themeName(dark)}", widthDp = 560, heightDp = 480, dark = dark) {
                Column(
                    Modifier.fillMaxSize().padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    HikiSnackbar("“Reading list” moved to trash", actionLabel = "Undo", onAction = {}, onDismiss = null)
                    HikiSnackbar("2 changes couldn't be saved", actionLabel = "Show", onAction = {}, onDismiss = {})
                    HikiSnackbar("Re-attached 3 values from Book", actionLabel = "Keep separate", onAction = {}, onDismiss = null)
                    HikiSnackbar(
                        "This browser doesn't keep data for sites that are not installed or bookmarked; your pages may be lost",
                        actionLabel = null,
                        onAction = {},
                        onDismiss = {},
                    )
                    HikiSnackbar("Debug: no remote edit simulated", actionLabel = null, onAction = {}, onDismiss = null)
                }
            }
        }
    }

    /** The action label's colour candidates side by side (the chosen one is `onTertiaryContainer`), for review. */
    @Test
    fun actionColourCandidates() {
        for (dark in listOf(false, true)) {
            render("action-colours-${themeName(dark)}", widthDp = 440, heightDp = 280, dark = dark) {
                val scheme = MaterialTheme.colorScheme
                val defaults = HikiSnackbarDefaults.colors()
                val candidates = listOf("tertiary" to scheme.tertiary, "onTertiaryContainer" to scheme.onTertiaryContainer, "primary" to scheme.primary)
                Column(
                    Modifier.fillMaxSize().padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    for ((name, color) in candidates) {
                        HikiSnackbar(
                            "Action in $name",
                            actionLabel = "Keep separate",
                            onAction = {},
                            onDismiss = null,
                            colors = HikiSnackbarColors(defaults.container, defaults.content, color),
                        )
                    }
                }
            }
        }
    }

    /** A phone-width window with page text behind, through the real host (placement, margins, max width). */
    @Test
    fun narrowWindow() {
        for (dark in listOf(false, true)) {
            for (docked in listOf(false, true)) {
                val name = "narrow-${themeName(dark)}" + if (docked) "-docked-bar" else ""
                render(name, widthDp = 360, heightDp = 320, dark = dark, frames = 40) {
                    val hostState = remember { SnackbarHostState() }
                    val placement = remember { HikiSnackbarPlacement().apply { if (docked) bottomClearance = 64.dp } }
                    LaunchedEffect(Unit) {
                        hostState.showSnackbar(
                            "“A rather long page title for a phone” moved to trash, subpages kept",
                            actionLabel = "Undo",
                            duration = SnackbarDuration.Indefinite,
                        )
                    }
                    Box(Modifier.fillMaxSize()) {
                        Text(
                            LOREM,
                            style = MaterialTheme.typography.bodyLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(16.dp),
                        )
                        if (docked) {
                            // Where the touch formatting bar is docked: 48 dp high, 16 dp from the bottom.
                            Box(
                                Modifier.align(Alignment.BottomCenter).padding(16.dp)
                                    .background(MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.extraLarge)
                                    .padding(horizontal = 120.dp, vertical = 24.dp),
                            )
                        }
                        HikiSnackbarHost(hostState, Modifier.align(Alignment.BottomCenter), placement)
                    }
                }
            }
        }
    }

    /** The pointer over the action, then over the close button: the pill-shaped hover state layers. */
    @Test
    fun hoverStates() {
        for (dark in listOf(false, true)) {
            for (target in listOf("action", "close")) {
                var snackbarBounds: Rect? = null
                val scale = 2f
                val scene = ImageComposeScene(width = (440 * scale).toInt(), height = (112 * scale).toInt(), density = Density(scale)) {
                    HikiTheme(darkTheme = dark) {
                        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface), contentAlignment = Alignment.Center) {
                            Box(Modifier.onGloballyPositioned { coordinates -> snackbarBounds = coordinates.boundsInRoot() }) {
                                HikiSnackbar("2 changes couldn't be saved", actionLabel = "Show", onAction = {}, onDismiss = {})
                            }
                        }
                    }
                }
                try {
                    scene.render(0)
                    val bounds = snackbarBounds!!
                    // The close button's 48 dp slot ends 8 dp before the pill's end; the action's slot is just before it.
                    val closeCenterX = bounds.right - (8 + 24) * scale
                    val pointerX = if (target == "close") closeCenterX else closeCenterX - (24 + 4 + 20) * scale
                    scene.sendPointerEvent(PointerEventType.Enter, Offset(pointerX, bounds.center.y))
                    scene.sendPointerEvent(PointerEventType.Move, Offset(pointerX, bounds.center.y))
                    var image = scene.render(16_000_000L)
                    for (frame in 2 until 40) {
                        image.close()
                        image = scene.render(frame * 16_000_000L)
                    }
                    File(outputDirectory, "hover-$target-${themeName(dark)}.png").writeBytes(image.encodeToData(EncodedImageFormat.PNG)!!.bytes)
                    image.close()
                } finally {
                    scene.close()
                }
            }
        }
    }

    private fun render(name: String, widthDp: Int, heightDp: Int, dark: Boolean, frames: Int = 1, content: @Composable () -> Unit) {
        val scale = 2f
        val scene = ImageComposeScene(
            width = (widthDp * scale).toInt(),
            height = (heightDp * scale).toInt(),
            density = Density(scale),
        ) {
            HikiTheme(darkTheme = dark) {
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) { content() }
            }
        }
        try {
            // Enough frames (16 ms apart) for the host's enter animation to settle.
            var image = scene.render(0)
            for (frame in 1 until frames) image = scene.render(frame * 16_000_000L)
            val png = image.encodeToData(EncodedImageFormat.PNG)!!.bytes
            val file = File(outputDirectory, "$name.png")
            file.writeBytes(png)
            assertTrue(file.length() > 0)
        } finally {
            scene.close()
        }
    }

    private fun themeName(dark: Boolean) = if (dark) "dark" else "light"

    private companion object {
        const val LOREM = "Snackbars sit at the bottom centre of the content, above the page. " +
            "They are pills like the formatting bar, in its vibrant colours, with the action as a text button. " +
            "Long messages wrap to two lines and are ellipsized after that."
    }
}
