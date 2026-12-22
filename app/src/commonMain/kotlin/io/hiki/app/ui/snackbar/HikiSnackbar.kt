package io.hiki.app.ui.snackbar

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarData
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarVisuals
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.MaterialSymbols
import io.hiki.app.ui.menu.HikiColorStyle
import io.hiki.app.ui.menu.HikiMenuDefaults

/*
 * The app's one snackbar (docs/ui-snackbar.md). User decision (VISION.md §3): snackbars look like a vibrant floating
 * toolbar, pill shaped and compact, instead of the M3 snackbar; app-wide, so the style changes here only.
 *
 * Sized like the M3 Expressive floating toolbar (FloatingToolbarTokens / FloatingToolbarDefaults in Compose Material3
 * 1.5: container 64 dp, full corners, 8 dp content padding, 4 dp between items, 48 dp items), elevation level 3, the
 * vibrant formatting bar's colours (the menus' vibrant colours, HikiMenuDefaults). Buttons are text-only (user
 * decision 2026-11-14). Queue, durations, enter/exit motion and accessibility semantics are M3's SnackbarHost and
 * SnackbarHostState: one at a time, a queued one waits; Short 4 s, Long 10 s, Indefinite (adjusted by the platform's
 * accessibility timeouts); fade with the theme's fast effects spec, scale from 0.8 with its fast spatial spec.
 */

/** Sizes and colours of [HikiSnackbar]; change the snackbar's look here. */
object HikiSnackbarDefaults {
    /** The floating toolbar's container height (FloatingToolbarTokens.ContainerHeight). */
    val Height = 64.dp

    /** Full corners (FloatingToolbarTokens.ContainerShape = CornerFull); two lines still fit in [Height]. */
    val CornerRadius = Height / 2

    /** The formatting bar's elevation (level 3), drawn as a 6 dp shadow there too. */
    val ShadowElevation = 6.dp

    /** Proposed: room for about 60 characters per line; narrower windows get their width minus [HorizontalMargin]. */
    val MaxWidth = 480.dp

    /** Distance to the window or content edges (FloatingToolbarTokens.ContainerExternalPadding). */
    val HorizontalMargin = 16.dp
    val BottomMargin = 16.dp

    /** Gap above something docked at the bottom (the touch formatting bar), see [HikiSnackbarPlacement]. */
    val GapAboveDocked = 8.dp

    /**
     * The message starts where a toolbar's first icon glyph would (8 dp padding + 4 dp touch slack + 8 dp inside the
     * 40 dp button). 12 dp above and below: one 20 dp line is centred in [Height], two lines fill it exactly.
     */
    val MessageStartPadding = 20.dp
    val MessageVerticalPadding = 12.dp

    /** Space after the message without a button (the same as before it). */
    val MessageEndPadding = 20.dp

    /** The toolbar's content padding (FloatingToolbarDefaults.ContentPadding, 8 dp) around the buttons. */
    val ContentPadding = 8.dp

    /** Between the message and the first button, and between buttons (FloatingToolbarTokens.ContainerBetweenSpace). */
    val ItemSpacing = 4.dp

    /**
     * Buttons: a 48 dp touch target (the toolbar's item size: 64 dp minus 2 × 8 dp) with the M3 small button's 40 dp
     * pill state layer centred in it, so the layer is 12 dp inside the pill, concentric with it (32 − 12 = 20 dp).
     */
    val ButtonTouchHeight = 48.dp
    val ButtonHeight = 40.dp
    val TextButtonHorizontalPadding = 16.dp
    val IconSize = 24.dp

    /** At most this many lines of message; the rest is ellipsized. */
    const val MessageMaxLines = 2

    @Composable
    fun colors(): HikiSnackbarColors {
        // Always the vibrant toolbar's colours (user decision), whatever the menus' colour style is.
        val vibrant = HikiMenuDefaults.colors(HikiColorStyle.Vibrant)
        return HikiSnackbarColors(
            container = vibrant.groupContainer,
            content = vibrant.itemText,
            // The spec's vibrant toolbar labels its buttons in the container's "on" colour
            // (FloatingToolbarTokens.VibrantButtonUnselectedTextColor = onPrimaryContainer): here onTertiaryContainer,
            // 7.2:1 on tertiaryContainer in light and dark (tertiary would be 5.0 / 5.5:1 and looks faded).
            action = vibrant.itemText,
        )
    }
}

/** Resolved colours of [HikiSnackbar]. */
@Immutable
class HikiSnackbarColors(
    /** The pill: the vibrant formatting bar's container (`tertiaryContainer`). */
    val container: Color,
    /** Message, close icon and its state layer (`onTertiaryContainer`). */
    val content: Color,
    /** The text buttons' label and state layer (`onTertiaryContainer`; set apart by Label Large's medium weight). */
    val action: Color,
)

/**
 * Something docked at the bottom of the content that the snackbar must stay above (today the formatting bar on
 * touch). The editor sets [bottomClearance] to the docked bar's top distance from the bottom; 0 when none.
 */
@Stable
class HikiSnackbarPlacement {
    var bottomClearance: Dp by mutableStateOf(0.dp)
}

/** The shell's [HikiSnackbarPlacement]; null outside the shell (previews, tests). */
val LocalHikiSnackbarPlacement = staticCompositionLocalOf<HikiSnackbarPlacement?> { null }

const val HIKI_SNACKBAR_TAG = "hiki-snackbar"

/**
 * Shows [hostState]'s snackbars as [HikiSnackbar]s at the bottom centre of the box it is placed in (align it with
 * `Alignment.BottomCenter`); above whatever [placement] reports as docked there.
 */
@Composable
fun HikiSnackbarHost(
    hostState: SnackbarHostState,
    modifier: Modifier = Modifier,
    placement: HikiSnackbarPlacement? = LocalHikiSnackbarPlacement.current,
) {
    val clearance = placement?.bottomClearance ?: 0.dp
    val bottomPadding by animateDpAsState(
        targetValue = if (clearance > 0.dp) {
            maxOf(HikiSnackbarDefaults.BottomMargin, clearance + HikiSnackbarDefaults.GapAboveDocked)
        } else {
            HikiSnackbarDefaults.BottomMargin
        },
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(),
    )
    SnackbarHost(
        hostState = hostState,
        modifier = modifier.padding(
            start = HikiSnackbarDefaults.HorizontalMargin,
            end = HikiSnackbarDefaults.HorizontalMargin,
            bottom = bottomPadding,
        ),
    ) { data -> HikiSnackbar(data) }
}

/**
 * A snackbar with a second text button before the action (the cross-workspace move's **Open** · **Undo**,
 * move-across-workspaces.md §7). [onSecondaryAction] runs and the snackbar is dismissed; the action works as usual.
 */
class HikiSnackbarVisuals(
    override val message: String,
    override val actionLabel: String?,
    val secondaryActionLabel: String,
    val onSecondaryAction: () -> Unit,
    override val withDismissAction: Boolean = false,
    override val duration: SnackbarDuration = SnackbarDuration.Long,
) : SnackbarVisuals

/** One snackbar of a [SnackbarHostState]: its message, action (if any) and close button (if asked for). */
@Composable
fun HikiSnackbar(data: SnackbarData, modifier: Modifier = Modifier) {
    val visuals = data.visuals
    val secondary = visuals as? HikiSnackbarVisuals
    HikiSnackbar(
        message = visuals.message,
        actionLabel = visuals.actionLabel,
        onAction = data::performAction,
        onDismiss = if (visuals.withDismissAction) data::dismiss else null,
        modifier = modifier,
        secondaryActionLabel = secondary?.secondaryActionLabel,
        onSecondaryAction = {
            secondary?.onSecondaryAction?.invoke()
            data.dismiss()
        },
    )
}

/**
 * The snackbar's look: a vibrant floating-toolbar pill with [message], an optional text button [actionLabel] (after an
 * optional [secondaryActionLabel]) and an optional close button ([onDismiss] non-null).
 */
@Composable
fun HikiSnackbar(
    message: String,
    actionLabel: String?,
    onAction: () -> Unit,
    onDismiss: (() -> Unit)?,
    modifier: Modifier = Modifier,
    colors: HikiSnackbarColors = HikiSnackbarDefaults.colors(),
    secondaryActionLabel: String? = null,
    onSecondaryAction: () -> Unit = {},
) {
    val shape = RoundedCornerShape(HikiSnackbarDefaults.CornerRadius)
    val hasButton = actionLabel != null || onDismiss != null || secondaryActionLabel != null
    Row(
        modifier = modifier
            .testTag(HIKI_SNACKBAR_TAG)
            .widthIn(max = HikiSnackbarDefaults.MaxWidth)
            .heightIn(min = HikiSnackbarDefaults.Height)
            .shadow(HikiSnackbarDefaults.ShadowElevation, shape)
            .background(colors.container, shape)
            .padding(
                start = HikiSnackbarDefaults.MessageStartPadding,
                end = if (hasButton) HikiSnackbarDefaults.ContentPadding else HikiSnackbarDefaults.MessageEndPadding,
            ),
        horizontalArrangement = Arrangement.spacedBy(HikiSnackbarDefaults.ItemSpacing),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = message,
            color = colors.content,
            style = MaterialTheme.typography.bodyMedium,
            maxLines = HikiSnackbarDefaults.MessageMaxLines,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .weight(1f, fill = false)
                .padding(vertical = HikiSnackbarDefaults.MessageVerticalPadding),
        )
        if (secondaryActionLabel != null) {
            SnackbarTextButton(secondaryActionLabel, colors, onSecondaryAction)
        }
        if (actionLabel != null) {
            SnackbarTextButton(actionLabel, colors, onAction)
        }
        if (onDismiss != null) {
            SnackbarCloseButton(colors, onDismiss)
        }
    }
}

/** A text button (no container): Label Large in [HikiSnackbarColors.action], 40 dp pill state layer, 48 dp target. */
@Composable
private fun SnackbarTextButton(label: String, colors: HikiSnackbarColors, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val stateLayerAlpha by stateLayerAlpha(interaction)
    Box(
        modifier = Modifier
            .height(HikiSnackbarDefaults.ButtonTouchHeight)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .height(HikiSnackbarDefaults.ButtonHeight)
                .clip(CircleShape)
                .background(colors.action.copy(alpha = stateLayerAlpha))
                .padding(horizontal = HikiSnackbarDefaults.TextButtonHorizontalPadding),
            contentAlignment = Alignment.Center,
        ) {
            Text(label, color = colors.action, style = MaterialTheme.typography.labelLarge, maxLines = 1)
        }
    }
}

/** The close button: an M3 icon button (48 dp target, 40 dp round state layer, no container, 24 dp symbol). */
@Composable
private fun SnackbarCloseButton(colors: HikiSnackbarColors, onClick: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val stateLayerAlpha by stateLayerAlpha(interaction)
    Box(
        modifier = Modifier
            .size(HikiSnackbarDefaults.ButtonTouchHeight)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Box(
            modifier = Modifier
                .size(HikiSnackbarDefaults.ButtonHeight)
                .clip(CircleShape)
                .background(colors.content.copy(alpha = stateLayerAlpha)),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                MaterialSymbols.CloseSize24,
                contentDescription = "Dismiss",
                tint = colors.content,
                modifier = Modifier.size(HikiSnackbarDefaults.IconSize),
            )
        }
    }
}

/** The bar's flat state layer: hover 8 %, keyboard focus and press 10 %, animated with the fast effects spec. */
@Composable
private fun stateLayerAlpha(interaction: MutableInteractionSource): State<Float> {
    val pressed by interaction.collectIsPressedAsState()
    val focused by interaction.collectIsFocusedAsState()
    val hovered by interaction.collectIsHoveredAsState()
    return animateFloatAsState(
        when {
            pressed -> HikiMenuDefaults.PressedAlpha
            focused -> HikiMenuDefaults.FocusAlpha
            hovered -> HikiMenuDefaults.HoverAlpha
            else -> 0f
        },
        MaterialTheme.motionScheme.fastEffectsSpec(),
    )
}
