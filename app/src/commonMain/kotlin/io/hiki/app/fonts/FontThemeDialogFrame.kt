package io.hiki.app.fonts

import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.sp
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.sharing.ShareIconButton
import io.hiki.app.icons.ShareSymbols
import io.hiki.app.sharing.ShareText
import io.hiki.app.theme.appTitle
import io.hiki.app.theme.withThemeFontFamily
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// The dialogs of the font theme (ui-settings.md §2.1.1 "Motion", "Phones"): a modal M3 dialog over a 32 % scrim, or a
// full-screen dialog below 600 dp. Opening: the scrim and the dialog on the click (fade; the dialog scales from 0.95,
// full screen slides up 24 dp), then the content staggers in (from 120 ms, +30 ms each, at most 14 steps; fade + scale
// from 0.88 at the top centre). The dialog has its final size from the first frame: cards have fixed heights.

internal object FontDialogMetrics {
    /** Below this window width the dialogs are full screen (phones). */
    val CompactBelow: Dp = 600.dp

    /** The modal dialog's margin to the window and its corners. */
    val WindowMargin: Dp = 40.dp
    val Corner: Dp = 28.dp

    /** The content edge: header, grids and rows start here (16 dp on phones). */
    val ContentEdge: Dp = 24.dp
    val PhoneContentEdge: Dp = 16.dp

    const val EntryDelayMillis: Long = 120
    const val EntryStaggerMillis: Long = 30
    const val EntryStaggerCap: Int = 14
    const val DialogStartScale: Float = 0.95f
    const val ItemStartScale: Float = 0.88f
}

/** The opening of one dialog: items composed while [open] get the next stagger slot; later ones appear at once. */
@Stable
internal class FontDialogEntry(plays: Boolean) {
    var open: Boolean by mutableStateOf(plays)
    var nextSlot: Int = 0
}

internal val LocalFontDialogEntry = compositionLocalOf { FontDialogEntry(plays = false) }

/** The staggered entry of a header line, card, group header, row or the action row. */
@Composable
internal fun Modifier.fontDialogEntry(): Modifier {
    val entry = LocalFontDialogEntry.current
    val plays = remember { entry.open }
    val slot = remember { if (plays) entry.nextSlot++ else 0 }
    val alpha = remember { Animatable(if (plays) 0f else 1f) }
    val scale = remember { Animatable(if (plays) FontDialogMetrics.ItemStartScale else 1f) }
    val motion = MaterialTheme.motionScheme
    if (plays) {
        LaunchedEffect(Unit) {
            delay(FontDialogMetrics.EntryDelayMillis + FontDialogMetrics.EntryStaggerMillis * minOf(slot, FontDialogMetrics.EntryStaggerCap))
            launch { alpha.animateTo(1f, motion.fastEffectsSpec()) }
            scale.animateTo(1f, motion.fastSpatialSpec())
        }
    }
    return graphicsLayer {
        this.alpha = alpha.value
        scaleX = scale.value
        scaleY = scale.value
        transformOrigin = TransformOrigin(0.5f, 0f)
    }
}

/**
 * A font theme dialog over the window: [width] wide (at most the window − 80 dp), or full screen on phones. [content]
 * is the header and the scrolling body ([FontDialogHeader], [FontDialogBody]); [actionsStart] and [actionsEnd] the pinned
 * action row. Escape, the scrim and the phone's close button call [onDismiss].
 */
@Composable
internal fun FontThemeDialogFrame(
    width: Dp,
    title: String,
    onDismiss: () -> Unit,
    testTag: String,
    actionsEnd: @Composable RowScope.() -> Unit,
    actionsStart: (@Composable RowScope.() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val reducedMotion = LocalReducedMotion.current
    val motion = MaterialTheme.motionScheme
    val colors = MaterialTheme.colorScheme
    val entry = remember { FontDialogEntry(plays = !reducedMotion) }
    LaunchedEffect(entry) {
        withFrameNanos { }
        entry.open = false
    }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    // 40 dp buttons stay 40 dp with a pointer (as the Share and Export dialogs).
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp, LocalFontDialogEntry provides entry) {
        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .focusRequester(focus)
                .focusable()
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown || event.key != Key.Escape) return@onPreviewKeyEvent false
                    onDismiss()
                    true
                },
        ) {
            val compact = maxWidth < FontDialogMetrics.CompactBelow
            val appear = remember { Animatable(if (reducedMotion) 1f else 0f) }
            LaunchedEffect(Unit) { appear.animateTo(1f, motion.defaultSpatialSpec()) }
            val fade = remember { Animatable(if (reducedMotion) 1f else 0f) }
            LaunchedEffect(Unit) { fade.animateTo(1f, motion.fastEffectsSpec()) }
            CompositionLocalProvider(LocalFontDialogCompact provides compact) {
                if (!compact) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .graphicsLayer { alpha = fade.value }
                            .background(colors.scrim.copy(alpha = 0.32f))
                            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onDismiss)
                            .testTag("$testTag-scrim"),
                    )
                    val shape = RoundedCornerShape(FontDialogMetrics.Corner)
                    Column(
                        Modifier
                            .align(Alignment.Center)
                            .width(min(width, maxWidth - FontDialogMetrics.WindowMargin * 2))
                            .heightIn(max = maxHeight - FontDialogMetrics.WindowMargin * 2)
                            .graphicsLayer {
                                alpha = fade.value
                                val scale = FontDialogMetrics.DialogStartScale + (1f - FontDialogMetrics.DialogStartScale) * appear.value
                                scaleX = scale
                                scaleY = scale
                            }
                            .shadow(6.dp, shape)
                            .clip(shape)
                            .background(colors.surfaceContainerHigh)
                            .pointerInput(Unit) { detectTapGestures { } }
                            .semantics { paneTitle = title }
                            .testTag(testTag),
                    ) {
                        Column(Modifier.weight(1f, fill = false)) { content() }
                        FontDialogActions(compact = false, actionsStart, actionsEnd)
                    }
                } else {
                    val shift = with(LocalDensity.current) { 24.dp.toPx() }
                    Column(
                        Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                alpha = fade.value
                                translationY = shift * (1f - appear.value)
                            }
                            .background(colors.surface)
                            .pointerInput(Unit) { detectTapGestures { } }
                            .semantics { paneTitle = title }
                            .testTag(testTag),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 4.dp)) {
                            ShareIconButton(ShareSymbols.Close, "Close", onDismiss, size = 48.dp, modifier = Modifier.testTag("$testTag-close"))
                        }
                        Column(Modifier.weight(1f)) { content() }
                        FontDialogActions(compact = true, actionsStart, actionsEnd)
                    }
                }
            }
        }
    }
}

/** The pinned action row: 16 dp above, 24 dp sides and bottom (phones: 8 dp above, 16 dp sides, 12 dp + the navigation inset below). */
@Composable
private fun FontDialogActions(compact: Boolean, start: (@Composable RowScope.() -> Unit)?, end: @Composable RowScope.() -> Unit) {
    val padding = if (compact) {
        val navigation = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
        Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 12.dp + navigation)
    } else {
        Modifier.padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 24.dp)
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier.fillMaxWidth().then(padding).fontDialogEntry().testTag("font-dialog-actions"),
    ) {
        if (start != null) {
            // Phones: the leading text button's label sits on the 16 dp edge (its own 12 dp padding pulled in).
            Row(Modifier.offset(x = if (compact) (-12).dp else 0.dp), verticalAlignment = Alignment.CenterVertically) { start() }
        }
        Spacer(Modifier.weight(1f))
        end()
    }
}

/** The header block: the step label (12 sp medium, `primary`), the title (24/32) and one supporting line. */
@Composable
internal fun FontDialogHeader(title: String, supporting: String?, stepLabel: String? = null, titleTag: String? = null) {
    val compact = LocalFontDialogCompact.current
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier
            .fillMaxWidth()
            .padding(
                start = if (compact) FontDialogMetrics.PhoneContentEdge else FontDialogMetrics.ContentEdge,
                end = if (compact) FontDialogMetrics.PhoneContentEdge else FontDialogMetrics.ContentEdge,
                top = if (compact) 0.dp else 24.dp,
                bottom = 16.dp,
            ),
    ) {
        if (stepLabel != null) {
            Text(
                stepLabel,
                style = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium).withThemeFontFamily(),
                color = colors.primary,
                modifier = Modifier.padding(bottom = 4.dp).fontDialogEntry().testTag("font-dialog-step"),
            )
        }
        Text(title, style = MaterialTheme.typography.appTitle, color = colors.onSurface, modifier = Modifier.fontDialogEntry().then(if (titleTag != null) Modifier.testTag(titleTag) else Modifier))
        if (supporting != null) {
            Text(
                supporting,
                style = MaterialTheme.typography.bodyMedium,
                color = colors.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp).fontDialogEntry(),
            )
        }
    }
}

/** The scrolling body on the content edge (24 dp; 16 dp on phones), 8 dp at the bottom. */
@Composable
internal fun ColumnScope.FontDialogBody(modifier: Modifier = Modifier, testTag: String? = null, content: @Composable ColumnScope.() -> Unit) {
    val compact = LocalFontDialogCompact.current
    val edge = if (compact) FontDialogMetrics.PhoneContentEdge else FontDialogMetrics.ContentEdge
    Column(
        modifier
            .weight(1f, fill = compact)
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(start = edge, end = edge, bottom = if (compact) 16.dp else 8.dp)
            .then(if (testTag != null) Modifier.testTag(testTag) else Modifier),
        content = content,
    )
}

/** A group header inside a dialog body (14 sp medium, `onSurfaceVariant`, 16 dp in, 6 dp below), 16 dp above unless first. */
@Composable
internal fun FontDialogGroupHeader(text: String, first: Boolean = false) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = if (first) 0.dp else 16.dp).padding(start = 16.dp, bottom = 6.dp).fontDialogEntry(),
    )
}

/** A text action of the dialogs. */
@Composable
internal fun FontDialogTextButton(text: String, onClick: () -> Unit, testTag: String) {
    TextButton(onClick = onClick, shapes = ButtonDefaults.shapes(), modifier = Modifier.heightIn(min = 40.dp).testTag(testTag)) { Text(text) }
}

/** The confirming action: a filled tonal button (Next, Done, Continue). */
@Composable
internal fun FontDialogTonalButton(text: String, onClick: () -> Unit, testTag: String) {
    FilledTonalButton(onClick = onClick, shapes = ButtonDefaults.shapes(), modifier = Modifier.heightIn(min = 40.dp).testTag(testTag)) { Text(text) }
}
