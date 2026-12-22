package io.hiki.app.presence

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.sharing.ShareTopBarButton
import io.hiki.app.sharing.boundsOf
import io.hiki.app.theme.HikiTheme
import io.hiki.core.sync.PresenceViewer
import io.hiki.core.sync.linkGuestName
import java.io.File
import javax.imageio.ImageIO
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The facepile measured in the running UI (headless desktop, 1 px = 1 dp) against the approved reference
 * Protiki/presence/presence.html, alternative A (measured in headless Chromium after the user's padding fix): the
 * button's size, **equal start and end insets** (8 dp each), the avatars' 22 dp step (28 dp overlapping by 6), the
 * `visibility_off` glyph, the 8 dp gap to Share. Desktop and phone, light and dark. Screenshots go to the directory in
 * `HIKI_PRESENCE_SHOTS` (default build/presence-screenshots); the table to build/presence-layout.md.
 */
@OptIn(ExperimentalTestApi::class)
class PresenceLayoutTest {
    private val shots = File(System.getenv("HIKI_PRESENCE_SHOTS") ?: "build/presence-screenshots").apply { mkdirs() }
    private val rows = mutableListOf<String>()

    private val anna = PresenceViewer("u-anna", "Anna Novak", 2)
    private val ben = PresenceViewer("u-ben", "Ben Hartmann", 5)
    private val mira = PresenceViewer("u-mira", "Mira Okafor", 1)
    private val seven = listOf(
        anna, ben, mira, PresenceViewer("u-sam", "Sam Reed", 6), PresenceViewer("u-tomas", "Tomás Ruiz", 3),
        PresenceViewer("u-yuki", "Yuki Tanaka", 7), PresenceViewer("u-lea", "Lea Braun", 4),
    )
    private val guests = listOf(anna, PresenceViewer("link-1", linkGuestName(null), 4, guest = true), PresenceViewer("link-2", linkGuestName("Lukas"), 1, guest = true))

    /** One case of the reference: what it shows and what Chromium measured there (px = dp). */
    private class Reference(
        val name: String,
        val viewers: List<PresenceViewer>,
        val compact: Boolean,
        val showMe: Boolean,
        val width: Float,
        val childStarts: List<Float>,
        val childWidths: List<Float>,
        val nextWidth: Float,
    )

    private val references = listOf(
        Reference("desktop-three", listOf(anna, ben, mira), compact = false, showMe = true, 88f, listOf(8f, 30f, 52f), listOf(28f, 28f, 28f), 70.8f),
        Reference("desktop-seven", seven, compact = false, showMe = true, 110f, listOf(8f, 30f, 52f, 74f), listOf(28f, 28f, 28f, 28f), 70.8f),
        Reference("desktop-hidden", listOf(anna, ben, mira), compact = false, showMe = false, 114f, listOf(8f, 30f, 52f, 86f), listOf(28f, 28f, 28f, 20f), 70.8f),
        Reference("desktop-guests", guests, compact = false, showMe = true, 88f, listOf(8f, 30f, 52f), listOf(28f, 28f, 28f), 70.8f),
        Reference("phone-three", listOf(anna, ben, mira), compact = true, showMe = true, 88f, listOf(8f, 30f, 52f), listOf(28f, 28f, 28f), 48f),
        Reference("phone-seven", seven, compact = true, showMe = true, 88f, listOf(8f, 30f, 52f), listOf(28f, 28f, 28f), 48f),
        Reference("phone-hidden", listOf(anna, ben, mira), compact = true, showMe = false, 114f, listOf(8f, 30f, 52f, 86f), listOf(28f, 28f, 28f, 20f), 48f),
    )

    private fun row(what: String, spec: Float, measured: Float, tolerance: Float = 0.5f) {
        rows += "| $what | ${format(spec)} | ${format(measured)} |"
        assertTrue(abs(spec - measured) <= tolerance, "$what: expected $spec dp, measured $measured dp")
    }

    private fun format(value: Float): String = if (value == value.toInt().toFloat()) value.toInt().toString() else "%.1f".format(value)

    private fun ComposeUiTest.save(name: String) {
        waitForIdle()
        ImageIO.write(onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage(), "png", File(shots, "compose-$name.png"))
    }

    /** The content top bar's end: the facepile, then Share (tonal "Share", or the 48 dp `person_add` on phones). */
    private fun ComposeUiTest.showBar(reference: Reference, dark: Boolean, onShowMeChange: (Boolean) -> Unit = {}) {
        setContent {
            HikiTheme(darkTheme = dark) {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
                        Row(Modifier.fillMaxWidth().height(if (reference.compact) 64.dp else 48.dp), verticalAlignment = Alignment.CenterVertically) {
                            Spacer(Modifier.weight(1f))
                            PresenceFacepile(facepileModel(reference.viewers, reference.compact, reference.showMe), reference.compact, reference.showMe, onShowMeChange)
                            ShareTopBarButton(compact = reference.compact, onClick = {})
                        }
                    }
                }
            }
        }
        waitForIdle()
    }

    private fun ComposeUiTest.measure(reference: Reference, theme: String) {
        val pile = boundsOf(PresenceTags.FACEPILE)
        val children = buildList {
            reference.viewers.indices.forEach { index ->
                runCatching { boundsOf(PresenceTags.avatar(index)) }.getOrNull()?.let(::add)
            }
            runCatching { boundsOf(PresenceTags.OVERFLOW) }.getOrNull()?.let(::add)
            runCatching { boundsOf(PresenceTags.SELF_HIDDEN) }.getOrNull()?.let(::add)
        }
        val label = "${reference.name} $theme"
        row("$label: width", reference.width, pile.width)
        row("$label: height", 40f, pile.height)
        val startInset = children.first().left - pile.left
        val endInset = pile.right - children.last().right
        row("$label: start inset", 8f, startInset)
        row("$label: end inset", 8f, endInset)
        row("$label: start inset = end inset", startInset, endInset)
        assertEquals(reference.childStarts.size, children.size, "$label: circles and glyph")
        children.forEachIndexed { index, child ->
            row("$label: item ${index + 1} start", reference.childStarts[index], child.left - pile.left)
            row("$label: item ${index + 1} width", reference.childWidths[index], child.width)
        }
        row("$label: first circle top", 6f, children.first().top - pile.top)
        val share = boundsOf("share-button")
        row("$label: gap to Share", 8f, share.left - pile.right)
        row("$label: Share width", reference.nextWidth, share.width, tolerance = 2f)
    }

    private fun writeTable(title: String) {
        val text = "\n## $title\n\n| Measure (dp) | Reference | Compose |\n|---|---|---|\n" + rows.joinToString("\n") + "\n"
        File("build/presence-layout.md").appendText(text)
        println(text)
        rows.clear()
    }

    @Test
    fun desktopLight() = measureAll(compact = false, dark = false)

    @Test
    fun desktopDark() = measureAll(compact = false, dark = true)

    @Test
    fun phoneLight() = measureAll(compact = true, dark = false)

    @Test
    fun phoneDark() = measureAll(compact = true, dark = true)

    private fun measureAll(compact: Boolean, dark: Boolean) {
        val theme = if (dark) "dark" else "light"
        references.filter { it.compact == compact }.forEach { reference ->
            runDesktopComposeUiTest(width = if (compact) 412 else 1280, height = if (compact) 400 else 300) {
                showBar(reference, dark)
                measure(reference, theme)
                save("${reference.name}-$theme")
            }
        }
        writeTable("${if (compact) "Phone" else "Desktop"}, $theme")
    }

    @Test
    fun oneLabelForTheButton() = runDesktopComposeUiTest(width = 1280, height = 300) {
        showBar(references.first(), dark = false)
        onNodeWithTag(PresenceTags.FACEPILE).assertContentDescriptionEquals("On this page: Anna Novak, Ben Hartmann, Mira Okafor")
    }

    @Test
    fun desktopMenuListsEveryoneAndFlipsTheSetting() = runDesktopComposeUiTest(width = 1280, height = 600) {
        var showMe by mutableStateOf(true)
        val changes = mutableListOf<Boolean>()
        showBar(references[1], dark = false) { enabled ->
            changes += enabled
            showMe = enabled
        }
        onNodeWithTag(PresenceTags.FACEPILE).performClick()
        waitForIdle()
        onNodeWithText("On this page · 7").assertExists()
        onNodeWithText("Lea Braun").assertExists()
        onNodeWithText("They can see you're here").assertExists()
        onNodeWithText("Only people who can open this page see who's here.").assertExists()
        save("desktop-menu-light")
        onNodeWithTag(PresenceTags.TOGGLE).performClick()
        waitForIdle()
        assertEquals(listOf(false), changes)
        onNodeWithTag(PresenceTags.MENU).assertDoesNotExist()
    }

    @Test
    fun phoneSheetListsEveryoneWithTheSwitch() = runDesktopComposeUiTest(width = 412, height = 800) {
        val changes = mutableListOf<Boolean>()
        showBar(references[5], dark = false) { enabled -> changes += enabled }
        onNodeWithTag(PresenceTags.FACEPILE).performClick()
        waitForIdle()
        onNodeWithText("On this page").assertExists()
        onNodeWithText("Show others when I'm on a page").assertExists()
        onNodeWithText("Yuki Tanaka").assertExists()
        save("phone-sheet-light")
        onNodeWithTag(PresenceTags.TOGGLE).performClick()
        waitForIdle()
        assertEquals(listOf(false), changes)
    }

    @Test
    fun aJoiningPersonAppears() = runDesktopComposeUiTest(width = 1280, height = 300) {
        var viewers by mutableStateOf(listOf(anna))
        setContent {
            HikiTheme(darkTheme = false) {
                PresenceFacepile(remember(viewers) { facepileModel(viewers, compact = false, showMe = true) }, compact = false, showMe = true, onShowMeChange = null)
            }
        }
        waitForIdle()
        onNodeWithTag(PresenceTags.avatar(1), useUnmergedTree = true).assertDoesNotExist()
        viewers = listOf(anna, ben)
        waitForIdle()
        onNodeWithTag(PresenceTags.avatar(1), useUnmergedTree = true).assertExists()
        viewers = emptyList()
        waitForIdle()
        onNodeWithTag(PresenceTags.FACEPILE).assertDoesNotExist()
    }
}
