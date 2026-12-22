package io.hiki.app.canvas

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.setValue
import io.hiki.core.canvas.CanvasDefaults
import io.hiki.core.canvas.PlaneRect
import io.hiki.core.model.BlockId
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.round

/**
 * The view onto the plane (docs/canvas.md §6.1, canvas-c0-spike.md §9): `screen = plane × zoom × density + pan` (pan in
 * px). Items are measured once in plane units and only the plane's layer scales (no re-layout per zoom). Private per
 * device (decided 10): never synced, not undone.
 */
@Stable
class CanvasCamera(density: Float = 1f) {
    var density: Float = density
    var zoom by mutableFloatStateOf(1f)
        private set
    var panX by mutableFloatStateOf(0f)
    var panY by mutableFloatStateOf(0f)

    fun zoomTo(value: Float) {
        zoom = value.coerceIn(MIN_ZOOM, MAX_ZOOM)
    }

    /** Zoom by [factor] keeping the plane point under the screen point ([screenX], [screenY]) where it is. */
    fun zoomAt(factor: Float, screenX: Float, screenY: Float) {
        val before = zoom
        zoomTo(before * factor)
        val applied = zoom / before
        panX = screenX - (screenX - panX) * applied
        panY = screenY - (screenY - panY) * applied
    }

    fun planeX(screenX: Float): Double = ((screenX - panX) / (zoom * density)).toDouble()
    fun planeY(screenY: Float): Double = ((screenY - panY) / (zoom * density)).toDouble()
    fun screenX(planeX: Double): Float = (planeX * zoom * density).toFloat() + panX
    fun screenY(planeY: Double): Float = (planeY * zoom * density).toFloat() + panY

    /** Pixels per plane dp. */
    val scale: Float get() = zoom * density

    /** The plane rectangle a viewport of [width] × [height] px shows. */
    fun visibleRect(width: Int, height: Int): PlaneRect =
        PlaneRect(planeX(0f), planeY(0f), width / scale.toDouble(), height / scale.toDouble())

    /** Shows [rect] in the viewport with [paddingPx] around it, at most at [maxZoom]. */
    fun fit(rect: PlaneRect, width: Int, height: Int, paddingPx: Float = 48f, maxZoom: Float = 1f) {
        if (width <= 0 || height <= 0) return
        val availableWidth = (width - 2 * paddingPx).coerceAtLeast(1f)
        val availableHeight = (height - 2 * paddingPx).coerceAtLeast(1f)
        val fitted = minOf(availableWidth / (rect.width.toFloat() * density), availableHeight / (rect.height.toFloat() * density), maxZoom)
        zoomTo(fitted)
        centreOn(rect.centerX, rect.centerY, width, height)
    }

    fun centreOn(planeX: Double, planeY: Double, width: Int, height: Int) {
        panX = width / 2f - (planeX * scale).toFloat()
        panY = height / 2f - (planeY * scale).toFloat()
    }

    /** The viewport as text, for the per-device memory of [CanvasViewports]. */
    fun snapshot(): CanvasViewport = CanvasViewport(zoom, panX, panY)

    fun restore(viewport: CanvasViewport) {
        zoomTo(viewport.zoom)
        panX = viewport.panX
        panY = viewport.panY
    }

    companion object {
        const val MIN_ZOOM: Float = 0.05f
        const val MAX_ZOOM: Float = 4f

        /** The zoom steps of Ctrl+= / Ctrl+− and the zoom control's ± (§6.4). */
        val STEPS: List<Float> = listOf(0.1f, 0.15f, 0.25f, 0.33f, 0.5f, 0.67f, 0.8f, 1f, 1.25f, 1.5f, 2f, 3f, 4f)

        fun nextStep(zoom: Float, up: Boolean): Float =
            if (up) STEPS.firstOrNull { it > zoom + 0.001f } ?: MAX_ZOOM else STEPS.lastOrNull { it < zoom - 0.001f } ?: MIN_ZOOM
    }
}

/**
 * Wheel and trackpad deltas made proportional (review round 1: "zoom steps of ~400 %"): desktop and Android report
 * lines (a wheel notch is 1, a trackpad a fraction), the web reports pixels (a notch about 100, a trackpad a few). Each
 * becomes notches: a notch zooms by about 11 % and pans 48 dp; a trackpad's small deltas zoom and pan smoothly.
 */
object CanvasWheel {
    fun notches(delta: Float, web: Boolean): Float = if (web) delta / 100f else delta

    /** The zoom factor of [notches] (negative: zoom in), at most ×1.4 or ÷1.4 in one event. */
    fun zoomFactor(notches: Float): Float = kotlin.math.exp(-notches.coerceIn(-3f, 3f) * 0.11f)

    /** How far a wheel delta pans, in px: the web's pixels as they come, lines 48 dp each. */
    fun panPx(delta: Float, web: Boolean, density: Float): Float = if (web) delta * density else delta * 48f * density
}

/** A remembered viewport (zoom and pan in px). */
data class CanvasViewport(val zoom: Float, val panX: Float, val panY: Float)

/**
 * The viewport per canvas on this device (decided 10, §2.8: private per device, never synced): in the device's
 * key-value storage ([storage]; desktop: the properties file, Android: SharedPreferences, web: localStorage) as one
 * entry holding the [MAX_REMEMBERED] most recently left canvases, else for the session only. The first open of a canvas
 * without one fits it (§6.2 "First open").
 */
class CanvasViewportMemory(private val storage: io.hiki.app.data.KeyValueStorage? = null) {
    /** Page id → viewport, least recently remembered first. */
    private val viewports: LinkedHashMap<String, CanvasViewport> = LinkedHashMap<String, CanvasViewport>().apply { putAll(decode(storage?.read(KEY))) }

    fun of(pageId: io.hiki.core.model.PageId): CanvasViewport? = viewports[pageId.value]

    fun remember(pageId: io.hiki.core.model.PageId, viewport: CanvasViewport) {
        if (viewports[pageId.value] == viewport) return
        viewports.remove(pageId.value)
        viewports[pageId.value] = viewport
        while (viewports.size > MAX_REMEMBERED) viewports.remove(viewports.keys.first())
        storage?.write(KEY, encode(viewports))
    }

    companion object {
        const val KEY: String = "canvas.viewports"
        const val MAX_REMEMBERED: Int = 64

        /** `<pageId> <zoom> <panX> <panY>` a line. */
        fun encode(viewports: Map<String, CanvasViewport>): String =
            viewports.entries.joinToString("\n") { (pageId, viewport) -> "$pageId ${viewport.zoom} ${viewport.panX} ${viewport.panY}" }

        /** Lines that don't read (edited by hand, an older format) are left out. */
        fun decode(text: String?): Map<String, CanvasViewport> = text.orEmpty().lineSequence().mapNotNull { line ->
            val parts = line.trim().split(' ')
            if (parts.size != 4) return@mapNotNull null
            val zoom = parts[1].toFloatOrNull()?.takeIf { it.isFinite() && it > 0f } ?: return@mapNotNull null
            val panX = parts[2].toFloatOrNull()?.takeIf { it.isFinite() } ?: return@mapNotNull null
            val panY = parts[3].toFloatOrNull()?.takeIf { it.isFinite() } ?: return@mapNotNull null
            parts[0] to CanvasViewport(zoom, panX, panY)
        }.toMap()
    }
}

/** For the session only, where the app has no device storage (previews, tests). */
val CanvasViewports: CanvasViewportMemory = CanvasViewportMemory()

/** Levels of detail (§6.1, spike §9): Full ≥ 60 %, Compact 25–60 %, Overview < 25 %, with ±5 % hysteresis. */
enum class CanvasLod {
    Full, Compact, Overview;

    companion object {
        const val FULL_FROM: Float = 0.60f
        const val COMPACT_FROM: Float = 0.25f
        const val HYSTERESIS: Float = 0.05f

        /** The level at [zoom] coming from [previous]: a level is left only 5 % past its threshold. */
        fun of(zoom: Float, previous: CanvasLod? = null): CanvasLod {
            val plain = when {
                zoom >= FULL_FROM -> Full
                zoom >= COMPACT_FROM -> Compact
                else -> Overview
            }
            if (previous == null || previous == plain) return plain
            return when (previous) {
                Full -> if (zoom >= FULL_FROM - HYSTERESIS) Full else if (zoom >= COMPACT_FROM - HYSTERESIS) Compact else Overview
                Compact -> when {
                    zoom >= FULL_FROM + HYSTERESIS -> Full
                    zoom >= COMPACT_FROM - HYSTERESIS -> Compact
                    else -> Overview
                }
                Overview -> when {
                    zoom >= FULL_FROM + HYSTERESIS -> Full
                    zoom >= COMPACT_FROM + HYSTERESIS -> Compact
                    else -> Overview
                }
            }
        }
    }
}

/** A uniform grid over item rectangles (§6.1: cells of 1,024 dp) for culling and hit testing. */
class CanvasSpatialIndex(rects: Map<BlockId, PlaneRect>, private val cellSize: Double = 1024.0) {
    private val cells = HashMap<Long, MutableList<BlockId>>()
    private val rectsById = rects

    init {
        for ((id, rect) in rects) forEachCell(rect) { key -> cells.getOrPut(key) { ArrayList() } += id }
    }

    private inline fun forEachCell(rect: PlaneRect, action: (Long) -> Unit) {
        val firstColumn = floor(rect.x / cellSize).toInt()
        val lastColumn = floor(rect.right / cellSize).toInt()
        val firstRow = floor(rect.y / cellSize).toInt()
        val lastRow = floor(rect.bottom / cellSize).toInt()
        // A huge item (a frame of 10,000 dp) spans at most ~100 cells per side.
        for (column in firstColumn..lastColumn) for (row in firstRow..lastRow) action(key(column, row))
    }

    private fun key(column: Int, row: Int): Long = (column.toLong() shl 32) or (row.toLong() and 0xffffffffL)

    /** The ids whose rectangles intersect [area]. */
    fun query(area: PlaneRect): Set<BlockId> {
        val found = LinkedHashSet<BlockId>()
        forEachCell(area) { key ->
            for (id in cells[key].orEmpty()) if (rectsById.getValue(id).intersects(area)) found += id
        }
        return found
    }
}

/** A snapping guide (§6.2): a 1 dp `tertiary` line at plane x (vertical) or y (horizontal), between [from] and [to]. */
data class SnapGuide(val vertical: Boolean, val at: Double, val from: Double, val to: Double)

data class SnapResult(val dx: Double, val dy: Double, val guides: List<SnapGuide>)

/**
 * Snapping of a moved rectangle (§6.2): its edges and centre to the other items' edges and centres within [threshold]
 * plane units (6 screen px / zoom), else its top-left to the 8 dp grid. Each axis on its own.
 */
object CanvasSnapping {
    fun snap(moving: PlaneRect, others: Collection<PlaneRect>, threshold: Double, grid: Double = CanvasDefaults.GRID): SnapResult {
        val xs = listOf(moving.x, moving.centerX, moving.right)
        val ys = listOf(moving.y, moving.centerY, moving.bottom)
        var bestX: Pair<Double, Double>? = null
        var bestY: Pair<Double, Double>? = null
        for (other in others) {
            for (candidate in listOf(other.x, other.centerX, other.right)) for (edge in xs) {
                val delta = candidate - edge
                if (abs(delta) <= threshold && (bestX == null || abs(delta) < abs(bestX.first))) bestX = delta to candidate
            }
            for (candidate in listOf(other.y, other.centerY, other.bottom)) for (edge in ys) {
                val delta = candidate - edge
                if (abs(delta) <= threshold && (bestY == null || abs(delta) < abs(bestY.first))) bestY = delta to candidate
            }
        }
        val dx = bestX?.first ?: (round(moving.x / grid) * grid - moving.x)
        val dy = bestY?.first ?: (round(moving.y / grid) * grid - moving.y)
        val guides = ArrayList<SnapGuide>()
        val snapped = PlaneRect(moving.x + dx, moving.y + dy, moving.width, moving.height)
        bestX?.let { (_, at) ->
            val aligned = others.filter { other -> listOf(other.x, other.centerX, other.right).any { abs(it - at) < 0.5 } }
            val top = (aligned.map { it.y } + snapped.y).min()
            val bottom = (aligned.map { it.bottom } + snapped.bottom).max()
            guides += SnapGuide(vertical = true, at = at, from = top, to = bottom)
        }
        bestY?.let { (_, at) ->
            val aligned = others.filter { other -> listOf(other.y, other.centerY, other.bottom).any { abs(it - at) < 0.5 } }
            val left = (aligned.map { it.x } + snapped.x).min()
            val right = (aligned.map { it.right } + snapped.right).max()
            guides += SnapGuide(vertical = false, at = at, from = left, to = right)
        }
        return SnapResult(dx, dy, guides)
    }

    /** [value] on the 8 dp grid. */
    fun toGrid(value: Double, grid: Double = CanvasDefaults.GRID): Double = round(value / grid) * grid
}
