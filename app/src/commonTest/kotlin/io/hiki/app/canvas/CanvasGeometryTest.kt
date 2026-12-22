package io.hiki.app.canvas

import io.hiki.core.canvas.PlaneRect
import io.hiki.core.model.BlockId
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Camera, levels of detail with hysteresis, the spatial index and snapping (docs/canvas.md §6.1, §6.2, spike §9). */
class CanvasGeometryTest {
    @Test
    fun zoomKeepsThePointUnderThePointer() {
        val camera = CanvasCamera(density = 2f)
        camera.panX = 100f
        camera.panY = 50f
        val planeX = camera.planeX(400f)
        val planeY = camera.planeY(300f)
        camera.zoomAt(1.7f, 400f, 300f)
        assertTrue(abs(camera.planeX(400f) - planeX) < 1e-3 && abs(camera.planeY(300f) - planeY) < 1e-3)
        camera.zoomAt(1000f, 0f, 0f)
        assertEquals(CanvasCamera.MAX_ZOOM, camera.zoom)
        assertEquals(1.25f, CanvasCamera.nextStep(1f, up = true))
        assertEquals(0.8f, CanvasCamera.nextStep(1f, up = false))
    }

    @Test
    fun fitShowsTheRectangle() {
        val camera = CanvasCamera(density = 1f)
        camera.fit(PlaneRect(0.0, 0.0, 2000.0, 1000.0), 1096, 596, paddingPx = 48f)
        assertEquals(0.5f, camera.zoom)
        assertEquals(1000.0, camera.planeX(548f), 1e-3)
    }

    @Test
    fun levelsOfDetailHaveHysteresis() {
        assertEquals(CanvasLod.Full, CanvasLod.of(0.6f))
        assertEquals(CanvasLod.Compact, CanvasLod.of(0.59f))
        assertEquals(CanvasLod.Overview, CanvasLod.of(0.2f))
        // Coming from Full, a pinch to 57 % stays Full; below 55 % it goes Compact.
        assertEquals(CanvasLod.Full, CanvasLod.of(0.57f, CanvasLod.Full))
        assertEquals(CanvasLod.Compact, CanvasLod.of(0.54f, CanvasLod.Full))
        // Coming from Compact, 62 % stays Compact; 66 % is Full again.
        assertEquals(CanvasLod.Compact, CanvasLod.of(0.62f, CanvasLod.Compact))
        assertEquals(CanvasLod.Full, CanvasLod.of(0.66f, CanvasLod.Compact))
        assertEquals(CanvasLod.Overview, CanvasLod.of(0.27f, CanvasLod.Overview))
        assertEquals(CanvasLod.Compact, CanvasLod.of(0.31f, CanvasLod.Overview))
        assertEquals(CanvasLod.Compact, CanvasLod.of(0.22f, CanvasLod.Compact))
    }

    @Test
    fun theIndexFindsWhatIntersects() {
        val first = BlockId("0190f0f0-0000-7000-8000-000000000001")
        val second = BlockId("0190f0f0-0000-7000-8000-000000000002")
        val huge = BlockId("0190f0f0-0000-7000-8000-000000000003")
        val index = CanvasSpatialIndex(
            mapOf(
                first to PlaneRect(10.0, 10.0, 100.0, 100.0),
                second to PlaneRect(5000.0, -3000.0, 200.0, 50.0),
                huge to PlaneRect(-4000.0, -4000.0, 9000.0, 9000.0),
            ),
        )
        assertEquals(setOf(first, huge), index.query(PlaneRect(0.0, 0.0, 50.0, 50.0)))
        assertEquals(setOf(second), index.query(PlaneRect(5100.0, -2990.0, 10.0, 10.0)))
        assertEquals(emptySet(), index.query(PlaneRect(20_000.0, 20_000.0, 10.0, 10.0)))
    }

    @Test
    fun snappingPrefersEdgesThenTheGrid() {
        val other = PlaneRect(100.0, 100.0, 200.0, 100.0)
        // Left edge 3 dp from the other's left: snaps to it, with a vertical guide.
        val snapped = CanvasSnapping.snap(PlaneRect(103.0, 413.0, 50.0, 50.0), listOf(other), threshold = 6.0)
        assertEquals(-3.0, snapped.dx)
        assertTrue(snapped.guides.any { it.vertical && it.at == 100.0 })
        // Nothing near on y: the grid (413 → 416).
        assertEquals(3.0, snapped.dy)
        val free = CanvasSnapping.snap(PlaneRect(1003.0, 1005.0, 50.0, 50.0), listOf(other), threshold = 6.0)
        assertEquals(-3.0, free.dx)
        assertEquals(3.0, free.dy)
        assertTrue(free.guides.isEmpty())
    }

    @Test
    fun wheelZoomAndPanAreProportional() {
        // A web wheel notch (100 px) and a desktop notch (1 line) both zoom about 11 %, a trackpad's 3 px barely.
        val webNotch = CanvasWheel.zoomFactor(CanvasWheel.notches(-100f, web = true))
        val desktopNotch = CanvasWheel.zoomFactor(CanvasWheel.notches(-1f, web = false))
        assertTrue(abs(webNotch - desktopNotch) < 0.0001f && webNotch in 1.1f..1.13f, "$webNotch / $desktopNotch")
        assertTrue(CanvasWheel.zoomFactor(CanvasWheel.notches(-3f, web = true)) < 1.01f)
        // Never more than ×1.4 in one event, whatever the delta.
        assertTrue(CanvasWheel.zoomFactor(CanvasWheel.notches(-5000f, web = true)) < 1.4f)
        assertEquals(100f * 2f, CanvasWheel.panPx(100f, web = true, density = 2f))
        assertEquals(48f * 2f, CanvasWheel.panPx(1f, web = false, density = 2f))
    }

    @Test
    fun viewportsAreRememberedPerDeviceAndTheOldestGoFirst() {
        val storage = io.hiki.app.data.InMemoryKeyValueStorage()
        val memory = CanvasViewportMemory(storage)
        val first = io.hiki.core.model.PageId("p-1")
        memory.remember(first, CanvasViewport(0.5f, 10f, -20f))
        // A new memory over the same storage (the app started again) has it.
        assertEquals(CanvasViewport(0.5f, 10f, -20f), CanvasViewportMemory(storage).of(first))
        repeat(CanvasViewportMemory.MAX_REMEMBERED) { index -> memory.remember(io.hiki.core.model.PageId("q-$index"), CanvasViewport(1f, 0f, 0f)) }
        assertEquals(null, CanvasViewportMemory(storage).of(first), "the least recently left canvas goes first")
        assertEquals(emptyMap(), CanvasViewportMemory.decode("garbage\np 0 1 2\n"))
    }
}
