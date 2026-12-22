package io.hiki.app.canvas

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.CanvasSymbols
import io.hiki.app.properties.LocalReducedMotion
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sin

/*
 * The pie menu for adding items (user 2026-12-05, mockups/canvas-pie.html, ★ choices): Blender-like pills on eight
 * directions, picked by direction. Hold C: opens at the pointer, releasing C makes the highlighted item at the pie's
 * centre (in the dead-zone: cancel). A desktop double-click on empty plane: the same pie in click mode (click a pill,
 * flick past 130 dp, press its letter; cancel with the centre ×, Esc or a click outside). Phones and touch keep the
 * double-tap Add list.
 */

/** One item of the pie: its tool, label, letter and direction (degrees, 0 = east, counter-clockwise). */
internal data class CanvasPieSlot(val tool: CanvasTool, val label: String, val key: Char, val degrees: Double)

internal enum class CanvasPieMode { Hold, Click }

internal object CanvasPieGeometry {
    const val DEAD_ZONE_DP = 22f
    const val FLICK_DP = 130f
    const val SECTOR_DEGREES = 45.0
    const val HYSTERESIS_DEGREES = 8.0
    const val SLOT_RADIUS_DP = 112f

    /** Text N, Image NE, Page E, Frame S, Embed W; NW, SW and SE stay empty. */
    val slots = listOf(
        CanvasPieSlot(CanvasTool.Text, "Text card", 'T', 90.0),
        CanvasPieSlot(CanvasTool.Image, "Image", 'I', 45.0),
        CanvasPieSlot(CanvasTool.Page, "Page card", 'P', 0.0),
        CanvasPieSlot(CanvasTool.Frame, "Frame", 'F', 270.0),
        CanvasPieSlot(CanvasTool.Embed, "Embed card", 'E', 180.0),
    )

    /** The pointer's direction in degrees (0 = east, counter-clockwise) for a screen offset (y grows downwards). */
    fun degreesOf(dx: Float, dy: Float): Double = (atan2(-dy.toDouble(), dx.toDouble()) * 180 / PI + 360) % 360

    private fun gap(degrees: Double, slot: CanvasPieSlot): Double = abs(((degrees - slot.degrees + 540) % 360) - 180)

    /**
     * The slot toward a pointer [dxDp], [dyDp] from the centre: nothing inside the dead-zone, else the nearest slot within
     * 45°. The [current] slot stays until another is 8° nearer or the pointer leaves its sector by 8° (no flicker at a
     * boundary).
     */
    fun toward(dxDp: Float, dyDp: Float, current: CanvasPieSlot?): CanvasPieSlot? {
        if (hypot(dxDp, dyDp) < DEAD_ZONE_DP) return null
        val degrees = degreesOf(dxDp, dyDp)
        val nearest = slots.minBy { gap(degrees, it) }
        val nearestGap = gap(degrees, nearest)
        if (current != null) {
            val currentGap = gap(degrees, current)
            if (currentGap <= SECTOR_DEGREES + HYSTERESIS_DEGREES && currentGap < nearestGap + HYSTERESIS_DEGREES) return current
        }
        return nearest.takeIf { nearestGap <= SECTOR_DEGREES }
    }

    fun slotFor(key: Char): CanvasPieSlot? = slots.firstOrNull { it.key.equals(key, ignoreCase = true) }
}

/**
 * An open pie. [centre] is in the canvas's px. [pointer] changes on every move but is read only while drawing (the
 * wedge, the line, the needle), so moving never recomposes; [highlighted] changes only when the direction's slot does.
 */
@Stable
internal class CanvasPieState(val centre: Offset, val mode: CanvasPieMode, private val density: Float) {
    var pointer by mutableStateOf(centre)
        private set
    var highlighted by mutableStateOf<CanvasPieSlot?>(null)
        private set

    fun move(to: Offset) {
        pointer = to
        val next = CanvasPieGeometry.toward((to.x - centre.x) / density, (to.y - centre.y) / density, highlighted)
        if (next != highlighted) highlighted = next
    }

    /** The pointer's distance from the centre in dp. */
    val distanceDp: Float get() = hypot(pointer.x - centre.x, pointer.y - centre.y) / density

    companion object {
        /** A pie at [at], moved inside [viewportWidth] × [viewportHeight] so its pills stay on screen. */
        fun open(at: Offset, mode: CanvasPieMode, density: Float, viewportWidth: Int, viewportHeight: Int): CanvasPieState {
            val margin = 150f * density
            fun clamp(value: Float, size: Int) = if (size > 2 * margin) value.coerceIn(margin, size - margin) else size / 2f
            val centre = Offset(clamp(at.x, viewportWidth), clamp(at.y, viewportHeight))
            return CanvasPieState(centre, mode, density).also { it.move(at) }
        }
    }
}

/**
 * The open pie over the whole canvas: a transparent layer that follows the pointer (also over the pills), cancels on a
 * press outside them and picks on a flick in click mode; the wedge and the line drawn under the pills; the centre with
 * the needle (× in click mode); the pills, which spring in once when the pie opens.
 */
@Composable
internal fun CanvasPie(pie: CanvasPieState, onPick: (CanvasPieSlot) -> Unit, onCancel: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val reducedMotion = LocalReducedMotion.current
    val currentPick by rememberUpdatedState(onPick)
    val currentCancel by rememberUpdatedState(onCancel)
    val wedgeColor = colors.primary.copy(alpha = 0.10f)
    val lineColor = colors.primary.copy(alpha = 0.7f)
    Layout(
        modifier = Modifier
            .fillMaxSize()
            .testTag("canvas-pie")
            .pointerInput(pie) {
                awaitPointerEventScope {
                    while (true) {
                        // The Initial pass sees the moves over the pills too.
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val change = event.changes.firstOrNull() ?: continue
                        pie.move(change.position)
                        val flicked = pie.mode == CanvasPieMode.Click && pie.distanceDp > CanvasPieGeometry.FLICK_DP
                        if (event.type == PointerEventType.Move && flicked) pie.highlighted?.let { currentPick(it) }
                    }
                }
            }
            .pointerInput(pie) {
                awaitPointerEventScope {
                    while (true) {
                        // A press the pills and the × did not take: outside, so cancel.
                        val event = awaitPointerEvent(PointerEventPass.Main)
                        if (event.type != PointerEventType.Press) continue
                        val change = event.changes.firstOrNull() ?: continue
                        if (change.isConsumed) continue
                        change.consume()
                        currentCancel()
                    }
                }
            }
            .drawBehind {
                val dx = pie.pointer.x - pie.centre.x
                val dy = pie.pointer.y - pie.centre.y
                val distance = hypot(dx, dy)
                if (distance < CanvasPieGeometry.DEAD_ZONE_DP * density.density) return@drawBehind
                val reach = 150.dp.toPx()
                pie.highlighted?.let { slot ->
                    val middle = slot.degrees * PI / 180
                    val spread = PI / 8
                    val wedge = Path().apply {
                        moveTo(pie.centre.x, pie.centre.y)
                        val steps = 12
                        for (step in 0..steps) {
                            val angle = middle - spread + 2 * spread * step / steps
                            lineTo(pie.centre.x + (cos(angle) * reach).toFloat(), pie.centre.y - (sin(angle) * reach).toFloat())
                        }
                        close()
                    }
                    drawPath(wedge, wedgeColor)
                }
                val start = 24.dp.toPx()
                val length = minOf(distance, reach)
                drawLine(
                    lineColor,
                    Offset(pie.centre.x + dx / distance * start, pie.centre.y + dy / distance * start),
                    Offset(pie.centre.x + dx / distance * length, pie.centre.y + dy / distance * length),
                    strokeWidth = 2.dp.toPx(),
                    cap = StrokeCap.Round,
                )
            },
        content = {
            PieCentre(pie, reducedMotion, onCancel)
            CanvasPieGeometry.slots.forEachIndexed { index, slot -> PiePill(pie, slot, index, reducedMotion) { onPick(slot) } }
        },
    ) { measurables, constraints ->
        val loose = Constraints()
        val placeables = measurables.map { it.measure(loose) }
        val radius = CanvasPieGeometry.SLOT_RADIUS_DP * density.density
        val overlap = 20.dp.roundToPx()
        layout(constraints.maxWidth, constraints.maxHeight) {
            val centre = placeables.first()
            centre.place((pie.centre.x - centre.width / 2f).roundToInt(), (pie.centre.y - centre.height / 2f).roundToInt())
            CanvasPieGeometry.slots.forEachIndexed { index, slot ->
                val pill = placeables[index + 1]
                val angle = slot.degrees * PI / 180
                val x = (cos(angle) * radius).toFloat()
                val y = (-sin(angle) * radius * 0.95).toFloat()
                // Blender anchors pills by side: east ones grow rightward, west ones leftward, north and south centred.
                val left = when {
                    x > 1f -> pie.centre.x + x - overlap
                    x < -1f -> pie.centre.x + x - pill.width + overlap
                    else -> pie.centre.x + x - pill.width / 2f
                }
                pill.place(left.roundToInt(), (pie.centre.y + y - pill.height / 2f).roundToInt())
            }
        }
    }
}

/** The centre: a 44 dp circle with the needle dot toward the pointer, the × in click mode, + while C is held. */
@Composable
private fun PieCentre(pie: CanvasPieState, reducedMotion: Boolean, onCancel: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val appear = remember(pie) { Animatable(if (reducedMotion) 1f else 0.4f) }
    LaunchedEffect(pie) { if (!reducedMotion) appear.animateTo(1f, spring(dampingRatio = 0.6f, stiffness = Spring.StiffnessMedium)) }
    Box(
        Modifier
            .size(44.dp)
            .graphicsLayer {
                scaleX = appear.value
                scaleY = appear.value
                alpha = ((appear.value - 0.4f) / 0.6f).coerceIn(0f, 1f)
            }
            .shadow(3.dp, CircleShape)
            .background(colors.surfaceContainerHigh, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        // The needle: a dot on the rim, turned toward the pointer (rotation read while drawing only).
        Box(
            Modifier
                .size(44.dp)
                .graphicsLayer {
                    val dx = pie.pointer.x - pie.centre.x
                    val dy = pie.pointer.y - pie.centre.y
                    val outside = hypot(dx, dy) >= CanvasPieGeometry.DEAD_ZONE_DP * density
                    alpha = if (outside) 1f else 0f
                    rotationZ = if (outside) (90 - CanvasPieGeometry.degreesOf(dx, dy)).toFloat() else 0f
                },
        ) {
            Box(Modifier.align(Alignment.TopCenter).offset(y = (-1).dp).size(10.dp).background(colors.primary, CircleShape))
        }
        if (pie.mode == CanvasPieMode.Click) {
            Box(
                Modifier
                    .size(32.dp)
                    .clip(CircleShape)
                    .clickable(role = Role.Button, onClick = onCancel)
                    .semantics { contentDescription = "Cancel" }
                    .testTag("canvas-pie-close"),
                contentAlignment = Alignment.Center,
            ) {
                Icon(CanvasSymbols.Close, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
            }
        } else {
            Icon(CanvasSymbols.Add, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(18.dp))
        }
    }
}

/**
 * A pill: icon, label and its letter on a 40 dp tonal stadium; highlighted, primary-container with tighter corners
 * (shape morph) and slightly larger. Springs in from the centre once, one after another.
 */
@Composable
private fun PiePill(pie: CanvasPieState, slot: CanvasPieSlot, index: Int, reducedMotion: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val on = pie.highlighted == slot
    val appear = remember(pie) { Animatable(if (reducedMotion) 1f else 0f) }
    LaunchedEffect(pie) {
        if (reducedMotion) return@LaunchedEffect
        kotlinx.coroutines.delay(index * 18L)
        appear.animateTo(1f, spring(dampingRatio = 0.6f, stiffness = Spring.StiffnessMediumLow))
    }
    val morph = if (reducedMotion) snap<androidx.compose.ui.unit.Dp>() else spring(dampingRatio = 0.6f, stiffness = Spring.StiffnessMedium)
    val corner by animateDpAsState(if (on) 12.dp else 20.dp, morph, label = "pie pill corner")
    val scale by animateFloatAsState(if (on) 1.06f else 1f, if (reducedMotion) snap() else spring(dampingRatio = 0.6f, stiffness = Spring.StiffnessMedium), label = "pie pill scale")
    val container by animateColorAsState(if (on) colors.primaryContainer else colors.surfaceContainerHigh, if (reducedMotion) snap() else spring(stiffness = Spring.StiffnessHigh), label = "pie pill colour")
    val content = if (on) colors.onPrimaryContainer else colors.onSurface
    val shape = RoundedCornerShape(corner)
    val angle = slot.degrees * PI / 180
    val fromX = (-cos(angle) * CanvasPieGeometry.SLOT_RADIUS_DP * 0.6).toFloat()
    val fromY = (sin(angle) * CanvasPieGeometry.SLOT_RADIUS_DP * 0.6).toFloat()
    Row(
        Modifier
            .graphicsLayer {
                val progress = appear.value
                translationX = fromX * density * (1 - progress)
                translationY = fromY * density * (1 - progress)
                scaleX = (0.5f + 0.5f * progress) * scale
                scaleY = (0.5f + 0.5f * progress) * scale
                alpha = progress.coerceIn(0f, 1f)
            }
            .height(40.dp)
            .shadow(3.dp, shape)
            .clip(shape)
            .background(container)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { selected = on }
            .testTag("canvas-pie-${slot.tool.name.lowercase()}")
            .padding(start = 10.dp, end = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(slot.tool.icon, contentDescription = null, tint = if (on) colors.onPrimaryContainer else colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
        Text(slot.label, style = typography.labelLarge, color = content, modifier = Modifier.padding(start = 8.dp, end = 8.dp))
        Box(
            Modifier
                .widthIn(min = 18.dp)
                .height(18.dp)
                .background(if (on) colors.primary else colors.surfaceContainerHighest, RoundedCornerShape(5.dp))
                .padding(horizontal = 4.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(slot.key.toString(), style = typography.labelSmall, color = if (on) colors.onPrimary else colors.onSurfaceVariant)
        }
    }
}
