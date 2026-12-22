package io.hiki.app.sharing

import androidx.compose.animation.core.Animatable
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import io.hiki.app.properties.LocalReducedMotion
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/*
 * Opening (the user, 2026-11-21): the zones enter one after another, then each zone's rows from the top, staggered like
 * the Ctrl+K results and the Properties segments (fade + scale, fast effects/spatial). The top zone needs no data and
 * enters on the click; the zones below wait for the first load, so they enter at their final height (the card's height
 * animation stays off until the opening has settled) and, the card's top edge being fixed, nothing above them moves. Only what the first load shows plays; rows that appear
 * later (a share, a tab switch) appear at once. Reduced motion switches at once.
 */

internal object ShareEntryMetrics {
    const val ZoneStaggerMillis: Long = 60
    const val ZoneStartScale: Float = 0.95f
    const val RowsDelayMillis: Long = 120
    const val RowStaggerMillis: Long = 30

    /** After the load: the last zone's start, its rows and their animations, before the height animates again. */
    const val SettleMillis: Long = 700
    const val RowStartScale: Float = 0.88f
}

/** The dialog's opening: whether entries still start ([open]), the first load is in ([loaded]), and it has [settled]. */
@Stable
internal class ShareOpening(plays: Boolean) {
    var open: Boolean by mutableStateOf(plays)
    var loaded: Boolean by mutableStateOf(false)
    var settled: Boolean by mutableStateOf(!plays)
}

internal val LocalShareOpening = compositionLocalOf { ShareOpening(plays = false) }

/** One zone's entry: its place in the card, whether it waits for the load, and the next free row slot. */
internal class ShareZoneEntry(val zoneIndex: Int) {
    val waitsForLoad: Boolean get() = zoneIndex > 0
    var nextRow: Int = 0
}

internal val LocalShareZoneEntry = compositionLocalOf<ShareZoneEntry?> { null }

/** Hosts the opening of [content]; [loaded] turns true once the response (or its error) is in. */
@Composable
internal fun ShareEntryHost(loaded: Boolean, content: @Composable () -> Unit) {
    val reducedMotion = LocalReducedMotion.current
    val opening = remember { ShareOpening(plays = !reducedMotion) }
    LaunchedEffect(loaded) {
        if (!loaded) return@LaunchedEffect
        opening.loaded = true
        withFrameNanos { }
        opening.open = false
        delay(ShareEntryMetrics.SettleMillis)
        opening.settled = true
    }
    CompositionLocalProvider(LocalShareOpening provides opening, content = content)
}

/** The card's height animates only once the opening has settled. */
@Composable
internal fun shareOpeningSettled(): Boolean = LocalShareOpening.current.settled

/** A zone of the card: its rows enter after it. */
@Composable
internal fun ShareZoneEntryScope(zoneIndex: Int, content: @Composable () -> Unit) {
    val zone = remember(zoneIndex) { ShareZoneEntry(zoneIndex) }
    CompositionLocalProvider(LocalShareZoneEntry provides zone, content = content)
}

/** The zone's own entry (fade + scale from 0.95): the top zone on the click, the others [zoneIndex] × 60 ms after the load. */
@Composable
internal fun Modifier.shareZoneEntry(zoneIndex: Int): Modifier =
    shareEntry(waitsForLoad = zoneIndex > 0, ShareEntryMetrics.ZoneStaggerMillis * zoneIndex, ShareEntryMetrics.ZoneStartScale)

/** A row's entry inside the current zone: 120 ms + the zone's offset + 30 ms per row above it. Outside a zone: none. */
@Composable
internal fun Modifier.shareRowEntry(): Modifier {
    val zone = LocalShareZoneEntry.current ?: return this
    val rowIndex = remember(zone) { zone.nextRow++ }
    val delayMillis = ShareEntryMetrics.RowsDelayMillis + ShareEntryMetrics.ZoneStaggerMillis * zone.zoneIndex + ShareEntryMetrics.RowStaggerMillis * rowIndex
    return shareEntry(zone.waitsForLoad, delayMillis, ShareEntryMetrics.RowStartScale)
}

/** Fade + scale (origin top centre) starting [delayMillis] after the opening, or after the first load if [waitsForLoad]. */
@Composable
private fun Modifier.shareEntry(waitsForLoad: Boolean, delayMillis: Long, startScale: Float): Modifier {
    val opening = LocalShareOpening.current
    val plays = remember { opening.open }
    val alpha = remember { Animatable(if (plays) 0f else 1f) }
    val scale = remember { Animatable(if (plays) startScale else 1f) }
    val scheme = MaterialTheme.motionScheme
    if (plays) {
        val ready = !waitsForLoad || opening.loaded
        LaunchedEffect(ready) {
            if (!ready) return@LaunchedEffect
            delay(delayMillis)
            launch { alpha.animateTo(1f, scheme.fastEffectsSpec()) }
            scale.animateTo(1f, scheme.fastSpatialSpec())
        }
    }
    return graphicsLayer {
        this.alpha = alpha.value
        scaleX = scale.value
        scaleY = scale.value
        transformOrigin = TransformOrigin(0.5f, 0f)
    }
}
