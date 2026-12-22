package io.hiki.app.shell

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.test.DesktopComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.canvas.CanvasFixture
import io.hiki.app.editor.CaretPlacement
import io.hiki.app.editor.INLINE_MENU_TAG
import io.hiki.app.editor.PageEditor
import io.hiki.app.icons.PageIcons
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.sidebar.InMemoryPageTreeStore
import io.hiki.app.sidebar.InMemorySidebarLocalSettings
import io.hiki.app.sidebar.NewButtonTags
import io.hiki.app.sidebar.PageId
import io.hiki.app.sidebar.SidebarController
import io.hiki.app.theme.HikiTheme
import io.hiki.app.ui.TrackInputModality
import io.hiki.core.canvas.PageLayout
import io.hiki.core.model.BlockId
import io.hiki.core.operations.Change
import io.hiki.core.ordering.FractionalIndex
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Making a canvas (docs/canvas.md §1, user 2026-12-05): the sidebar's New split button ("+" one click New page, the
 * chevron's menu with New page and New canvas) and `/canvas` in a page (a canvas subpage, linked, opened at once).
 */
@OptIn(ExperimentalTestApi::class)
class NewCanvasEntryUiTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val outputDirectory = File("build/canvas-screenshots").apply { mkdirs() }

    @AfterTest
    fun cancelScope() = scope.cancel()

    private val store = InMemoryPageTreeStore(revealedPathTree())
    private val settings = InMemorySidebarLocalSettings()
    private lateinit var controller: SidebarController

    private fun DesktopComposeUiTest.shell(dark: Boolean = false) {
        controller = SidebarController(store, settings, initialPageId = PageId("inbox"), scope = scope)
        setContent {
            HikiTheme(darkTheme = dark) {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    TrackInputModality {
                        AppShell(store, settings, controller, workspaceName = "Acme", shortcuts = remember { ShellShortcuts() })
                    }
                }
            }
        }
        waitForIdle()
    }

    private fun newNodes(before: Set<PageId>) = flatten(store.tree.value).filter { it.id !in before }

    private fun flatten(nodes: List<io.hiki.app.sidebar.SidebarNode>): List<io.hiki.app.sidebar.SidebarNode> = nodes.flatMap { listOf(it) + flatten(it.children) }

    @Test
    fun thePagesHeaderHasOneClickNewPageAndNewCanvas() = runDesktopComposeUiTest(width = 1000, height = 700) {
        shell()
        val before = flatten(store.tree.value).mapTo(HashSet()) { it.id }
        onNodeWithTag(NewButtonTags.NEW_PAGE).performClick()
        waitUntil(timeoutMillis = 5_000) { newNodes(before).size == 1 }
        val page = newNodes(before).single()
        assertNull(page.iconKey, "a plain page")
        waitUntil(timeoutMillis = 5_000) { controller.currentPageId.value == page.id }
        // Beside it, one click: a canvas, opened.
        val beforeCanvas = flatten(store.tree.value).mapTo(HashSet()) { it.id }
        onNodeWithTag(NewButtonTags.NEW_CANVAS, useUnmergedTree = true).performClick()
        waitUntil(timeoutMillis = 5_000) { newNodes(beforeCanvas).size == 1 }
        val canvas = newNodes(beforeCanvas).single()
        assertEquals(PageIcons.CANVAS_KEY, canvas.iconKey)
        waitUntil(timeoutMillis = 5_000) { controller.currentPageId.value == canvas.id }
    }

    /** Hovers the "Roadmap" row and opens its "+" menu (New page / New canvas). */
    private fun DesktopComposeUiTest.openRowAddMenu() {
        val roadmap = onAllNodes(androidx.compose.ui.test.hasText("Roadmap"), useUnmergedTree = true).fetchSemanticsNodes().first().boundsInRoot
        onAllNodes(isRoot()).onFirst().performMouseInput { moveTo(roadmap.center) }
        waitForIdle()
        Thread.sleep(400)
        waitForIdle()
        val adds = onAllNodes(androidx.compose.ui.test.hasTestTag("tree-row-add"), useUnmergedTree = true)
        val index = adds.fetchSemanticsNodes().indexOfFirst { node -> node.boundsInRoot.width > 0f && roadmap.center.y in node.boundsInRoot.top..node.boundsInRoot.bottom }
        adds[index].performClick()
        waitForIdle()
    }

    @Test
    fun aPageRowsPlusOffersANewSubpageOrSubcanvas() = runDesktopComposeUiTest(width = 1000, height = 700) {
        shell()
        val roadmap = PageId("roadmap")
        val childrenBefore = store.tree.value.first { it.id == roadmap }.children.size
        openRowAddMenu()
        onNodeWithTag("tree-row-add-page").assertExists()
        onNodeWithTag("tree-row-add-canvas").performClick()
        waitUntil(timeoutMillis = 5_000) { store.tree.value.first { it.id == roadmap }.children.size == childrenBefore + 1 }
        val created = store.tree.value.first { it.id == roadmap }.children.last()
        assertEquals(PageIcons.CANVAS_KEY, created.iconKey, "a subcanvas of Roadmap")
        waitUntil(timeoutMillis = 5_000) { controller.currentPageId.value == created.id }
    }

    private fun DesktopComposeUiTest.rowMenuShot(dark: Boolean) {
        shell(dark)
        openRowAddMenu()
        Thread.sleep(300)
        waitForIdle()
        val window = onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage()
        val menuRoot = onAllNodes(isRoot()).onLast()
        val menu = menuRoot.captureToImage().toAwtImage()
        val bounds = menuRoot.fetchSemanticsNode().boundsInWindow
        val picture = java.awt.image.BufferedImage(window.getWidth(null), window.getHeight(null), java.awt.image.BufferedImage.TYPE_INT_ARGB)
        val graphics = picture.createGraphics()
        graphics.drawImage(window, 0, 0, null)
        graphics.drawImage(menu, bounds.left.toInt(), bounds.top.toInt(), null)
        graphics.dispose()
        val crop = picture.getSubimage(0, 0, minOf(picture.width, 560), minOf(picture.height, 360))
        ImageIO.write(crop, "png", File(outputDirectory, "sidebar-row-add-menu-${if (dark) "dark" else "light"}.png"))
    }

    @Test
    fun rowMenuLight() = runDesktopComposeUiTest(width = 1000, height = 700) { rowMenuShot(dark = false) }

    @Test
    fun rowMenuDark() = runDesktopComposeUiTest(width = 1000, height = 700) { rowMenuShot(dark = true) }

    private fun DesktopComposeUiTest.headerShot(dark: Boolean) {
        shell(dark)
        Thread.sleep(300)
        waitForIdle()
        val window = onAllNodes(isRoot()).onFirst().captureToImage().toAwtImage()
        val picture = java.awt.image.BufferedImage(window.getWidth(null), window.getHeight(null), java.awt.image.BufferedImage.TYPE_INT_ARGB)
        val graphics = picture.createGraphics()
        graphics.drawImage(window, 0, 0, null)
        graphics.dispose()
        // The sidebar's corner with the Pages header.
        val crop = picture.getSubimage(0, 0, minOf(picture.width, 520), minOf(picture.height, 300))
        ImageIO.write(crop, "png", File(outputDirectory, "sidebar-new-buttons-${if (dark) "dark" else "light"}.png"))
    }

    @Test
    fun headerLight() = runDesktopComposeUiTest(width = 1000, height = 700) { headerShot(dark = false) }

    @Test
    fun headerDark() = runDesktopComposeUiTest(width = 1000, height = 700) { headerShot(dark = true) }

    @Test
    fun slashCanvasMakesALinkedCanvasSubpageAndOpensIt() = runComposeUiTest {
        val fixture = CanvasFixture("slash-canvas")
        try {
            fixture.open()
            val block = BlockId.generate()
            runBlocking { fixture.store.writer.submit(listOf(Change.BlockCreate(block, fixture.linkedId, FractionalIndex("a0"), ""))) }
            val editor = runBlocking { fixture.editing.open(fixture.linkedId) }
            waitUntil(timeoutMillis = 5_000) { editor.blocks.any { it.id == block } }
            var opened: io.hiki.core.model.PageId? = null
            setContent {
                HikiTheme {
                    PageEditor(
                        editor = editor,
                        pageTitle = { fixture.titles[it] },
                        onOpenPage = { opened = it },
                        onHistoryShortcut = { false },
                        contentPadding = PaddingValues(16.dp),
                        linkablePages = emptyList(),
                        storedTitle = "Onboarding flow",
                        modifier = Modifier.size(900.dp, 700.dp),
                        header = {},
                    )
                }
            }
            waitForIdle()
            runOnIdle { editor.activate(block, CaretPlacement.AtOffset(0)) }
            waitForIdle()
            onNode(isFocused() and hasSetTextAction()).performTextInput("/canvas")
            waitUntil(timeoutMillis = 5_000) { onAllNodes(androidx.compose.ui.test.hasTestTag(INLINE_MENU_TAG)).fetchSemanticsNodes().isNotEmpty() }
            onNode(isFocused() and hasSetTextAction()).performKeyInput { pressKey(androidx.compose.ui.input.key.Key.Enter) }
            waitUntil(timeoutMillis = 5_000) { opened != null }
            val canvasId = assertNotNull(opened)
            val page = assertNotNull(runBlocking { fixture.store.stateView.page(canvasId) })
            assertEquals(PageLayout.Canvas, page.layout)
            assertEquals(fixture.linkedId, page.parentId)
            assertTrue(editor.blocks.single { it.id == block }.text.contains("hiki:page/${canvasId.value}"), editor.blocks.single { it.id == block }.text)
        } finally {
            fixture.close()
        }
    }
}
