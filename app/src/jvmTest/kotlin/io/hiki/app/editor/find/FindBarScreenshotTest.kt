package io.hiki.app.editor.find

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.FindReplaceWrite
import io.hiki.app.theme.HikiTheme
import io.hiki.app.ui.menu.HikiColorStyle
import io.hiki.app.ui.menu.LocalHikiColorStyle
import io.hiki.core.find.FindContext
import io.hiki.core.find.FindPage
import io.hiki.core.find.FindReplacePlan
import io.hiki.core.find.FindScope
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.ordering.FractionalIndex
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Renders the find bar headlessly (Skia, 2x) into build/find-bar-screenshots/ for visual review against
 * mockups/find-replace.html: wide and compact, collapsed and expanded, invalid regex, view-only, both colour styles,
 * light and dark. Not a pixel comparison.
 */
class FindBarScreenshotTest {
    private val outputDirectory = File("build/find-bar-screenshots").apply { mkdirs() }

    private class StaticPage(override val readOnly: Boolean = false) : FindTarget {
        private val texts = listOf("The **release** is ready.", "Release day: deploy the release.", "\$\\alpha + 1\$ release math")
        override fun findPage() = FindPage("Release notes", texts.mapIndexed { index, text -> Block(BlockId("b$index"), PageId("p"), FractionalIndex("a$index"), text) }, readOnly)
        override fun replace(label: String, plan: (FindPage) -> FindReplacePlan?): FindReplaceWrite? = null
        override fun focusOrigin(): FindFocusOrigin = FindFocusOrigin.Elsewhere
        override fun restoreFocus(origin: FindFocusOrigin) = Unit
    }

    private fun state(query: String, expanded: Boolean, regex: Boolean = false, readOnly: Boolean = false, scope: FindScope = FindScope.Default): FindBarState {
        val bar = FindBarState(FindReplaceState(StaticPage(readOnly), FindContext(pageTitle = { null }), InMemoryFindScopeStore(scope), FindSessionMemory()))
        bar.open(replace = expanded)
        if (regex) bar.options { toggleRegex() }
        bar.findField.edit { replace(0, length, query) }
        bar.onQueryTextChanged(query)
        if (expanded) bar.replaceField.edit { replace(0, length, "launch") }
        bar.next()
        return bar
    }

    @Test
    fun wide() {
        for (dark in listOf(false, true)) {
            for (style in HikiColorStyle.entries) {
                val suffix = "${theme(dark)}-${style.name.lowercase()}"
                render("wide-collapsed-$suffix", 1000, dark, style) { FindBar(state("release", expanded = false), 1000.dp, searchRowOnly = false, onReplaceAll = {}) }
                render("wide-expanded-$suffix", 1000, dark, style) { FindBar(state("release", expanded = true, scope = FindScope(codeBlocks = false)), 1000.dp, searchRowOnly = false, onReplaceAll = {}) }
            }
            render("wide-invalid-${theme(dark)}", 1000, dark) { FindBar(state("(release", expanded = false, regex = true), 1000.dp, searchRowOnly = false, onReplaceAll = {}) }
            render("wide-view-only-${theme(dark)}", 1000, dark) { FindBar(state("nothing to see", expanded = false, readOnly = true), 1000.dp, searchRowOnly = false, onReplaceAll = {}) }
            render("narrow-720-${theme(dark)}", 720, dark) { FindBar(state("release", expanded = true), 720.dp, searchRowOnly = false, onReplaceAll = {}) }
        }
    }

    @Test
    fun compact() {
        for (dark in listOf(false, true)) {
            for (width in listOf(412, 360, 320)) {
                render("compact-$width-${theme(dark)}", width, dark) { FindBar(state("release", expanded = true), width.dp, searchRowOnly = false, onReplaceAll = {}) }
            }
            render("compact-search-row-only-${theme(dark)}", 412, dark) { FindBar(state("release", expanded = true), 412.dp, searchRowOnly = true, onReplaceAll = {}) }
        }
    }

    private fun render(name: String, widthDp: Int, dark: Boolean, style: HikiColorStyle = HikiColorStyle.Vibrant, content: @Composable () -> Unit) {
        val scale = 2f
        val heightDp = 240
        val scene = ImageComposeScene(width = (widthDp * scale).toInt(), height = (heightDp * scale).toInt(), density = Density(scale)) {
            HikiTheme(darkTheme = dark) {
                CompositionLocalProvider(LocalHikiColorStyle provides style) {
                    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).padding(bottom = 16.dp), contentAlignment = Alignment.BottomCenter) { content() }
                }
            }
        }
        try {
            var image = scene.render(0)
            for (frame in 1 until 40) image = scene.render(frame * 16_000_000L)
            val file = File(outputDirectory, "$name.png")
            file.writeBytes(image.encodeToData(EncodedImageFormat.PNG)!!.bytes)
            assertTrue(file.length() > 0)
        } finally {
            scene.close()
        }
    }

    private fun theme(dark: Boolean) = if (dark) "dark" else "light"
}
