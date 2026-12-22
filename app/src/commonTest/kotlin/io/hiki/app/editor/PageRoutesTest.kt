package io.hiki.app.editor

import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Routes to a place on a page (a block's Copy link): parsed, recognised as links in text, pasted over a selection. */
class PageRoutesTest {
    private val page = PageId("0193a3c0-7c1e-7d2a-9f0e-3b2d4c5e6f70")
    private val block = BlockId("0193a3c0-7c1e-7d2a-9f0e-3b2d4c5e6f71")

    @Test
    fun aBlockRouteRoundTrips() {
        val route = PageRoutes.parse(PageRoutes.blockRoute(page, block))!!
        assertEquals(page, route.pageId)
        assertEquals(block, route.blockId)
        assertTrue(route.hasTarget)
        assertEquals("c1", PageRoutes.parse("hiki:page/${page.value}?thread=t1&comment=c1")!!.commentId)
        assertNull(PageRoutes.parse("https://example.com"))
        assertNull(PageRoutes.parse("hiki:page/?block=x"))
    }

    @Test
    fun aRouteInTextIsALinkAndAPlainPageLinkStaysAPageLink() {
        val route = PageRoutes.blockRoute(page, block)
        val links = EditorLinks.of("See [the list]($route) and [Plan](hiki:page/${page.value})")
        assertEquals(listOf(EditorLinkKind.Web, EditorLinkKind.Page), links.map { it.kind })
        assertEquals(route, links[0].url)
        // Pasted over selected text, a copied route links it.
        assertEquals(route, EditorLinks.urlOf(route))
    }
}
