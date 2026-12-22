package io.hiki.app.images

import io.hiki.core.files.ImageFormat
import io.hiki.core.files.ImageInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The image block's size rules (approved mockup: the handle edits the height) and the downscale options. */
class ImageLayoutTest {
    @Test
    fun theWidthFollowsTheHeightAndNeverExceedsTheColumn() {
        // An 800 × 400 image at its own height in a 600 dp column: narrowed to the column, keeping its ratio.
        assertEquals(DisplaySize(600f, 300f), ImageLayout.displaySize(null, 800, 400, 600f))
        // A stored height of 200: 400 wide, narrower than the column.
        assertEquals(DisplaySize(400f, 200f), ImageLayout.displaySize(200, 800, 400, 600f))
        // A small image keeps its own size.
        assertEquals(DisplaySize(160f, 120f), ImageLayout.displaySize(null, 160, 120, 600f))
    }

    @Test
    fun theDragSnapsToTheOwnHeightAndToFullWidth() {
        // 400 × 300 in a 800 dp column: the own height (300) is in reach; full width is at 600.
        val own = ImageLayout.dragHeight(startHeight = 280f, deltaY = 25f, naturalWidth = 400, naturalHeight = 300, columnWidth = 800f)
        assertEquals(ImageLayout.DragHeight(300f, ImageLayout.Snap.OwnHeight), own)
        assertNull(ImageLayout.storedAfterDrag(own, 400, 300, 800f), "the own height removes {height}")
        val full = ImageLayout.dragHeight(startHeight = 500f, deltaY = 95f, naturalWidth = 400, naturalHeight = 300, columnWidth = 800f)
        assertEquals(ImageLayout.DragHeight(600f, ImageLayout.Snap.FullWidth), full)
        assertEquals(600, ImageLayout.storedAfterDrag(full, 400, 300, 800f), "a small image at full width keeps its height")
        val free = ImageLayout.dragHeight(startHeight = 300f, deltaY = -120f, naturalWidth = 400, naturalHeight = 300, columnWidth = 800f)
        assertEquals(ImageLayout.DragHeight(180f, null), free)
        assertEquals(180, ImageLayout.storedAfterDrag(free, 400, 300, 800f))
        assertEquals("180 px", ImageLayout.dragLabel(free))
        assertEquals("300 px · own height", ImageLayout.dragLabel(own))
    }

    @Test
    fun aLargeImageAtFullWidthStoresNothing() {
        // 4000 × 2000 in a 600 dp column: full width is at 300, below its own height.
        val full = ImageLayout.dragHeight(startHeight = 250f, deltaY = 100f, naturalWidth = 4000, naturalHeight = 2000, columnWidth = 600f)
        assertEquals(ImageLayout.DragHeight(300f, ImageLayout.Snap.FullWidth), full)
        assertNull(ImageLayout.storedAfterDrag(full, 4000, 2000, 600f))
        // Never below the minimum.
        assertEquals(ImageLayout.MIN_HEIGHT.toFloat(), ImageLayout.dragHeight(100f, -500f, 4000, 2000, 600f).height)
    }

    @Test
    fun keysChangeTheHeightBy40WithinTheColumn() {
        assertEquals(260, ImageLayout.steppedHeight(null, 800, 400, 600f, down = false))
        assertNull(ImageLayout.steppedHeight(null, 800, 400, 600f, down = true), "already as tall as the column allows")
        assertEquals(240, ImageLayout.steppedHeight(200, 800, 400, 600f, down = true))
        assertEquals(ImageLayout.MIN_HEIGHT, ImageLayout.steppedHeight(60, 800, 400, 600f, down = false))
    }

    @Test
    fun theDownscaleDialogOffersTheEdgesBelowTheImage() {
        val photo = ImageInfo(ImageFormat.Jpeg, 6000, 4000)
        val options = ImageDownscale.options(photo, byteSize = 18_400_000)
        assertEquals(listOf(3840, 2560, 1920, 1280), options.map { it.edge })
        assertEquals(3840 to 2560, options.first().width to options.first().height)
        assertTrue(options.all { it.fits }, "a JPEG at quality 90 of 3840 px fits")
        assertEquals(2560, ImageDownscale.preferred(options))
        // A PNG keeps its rate: the large sizes are still too large and disabled.
        val screenshot = ImageInfo(ImageFormat.Png, 5000, 5000)
        val pngOptions = ImageDownscale.options(screenshot, byteSize = 60_000_000)
        assertTrue(!pngOptions.first { it.edge == 3840 }.fits)
        assertTrue(pngOptions.first { it.edge == 1280 }.fits)
        assertEquals(1920, ImageDownscale.preferred(pngOptions))
        assertEquals(ImageFormat.Png, ImageDownscale.outputFormat(ImageFormat.Png))
        assertEquals(ImageFormat.WebP, ImageDownscale.outputFormat(ImageFormat.WebP))
        assertEquals(ImageFormat.Jpeg, ImageDownscale.outputFormat(ImageFormat.Gif))
        // Smaller than every edge: 70 % and 50 % of it.
        assertEquals(listOf(840, 600), ImageDownscale.options(ImageInfo(ImageFormat.Png, 1200, 900), 12_000_000).map { it.edge })
    }

    @Test
    fun hostsOfExternalImages() {
        assertEquals("fossils.example.org", hostOf("https://fossils.example.org/collections/jura/perisphinctes-03.jpg"))
        assertEquals("example.org:8080", hostOf("http://user@example.org:8080?x=1"))
    }
}
