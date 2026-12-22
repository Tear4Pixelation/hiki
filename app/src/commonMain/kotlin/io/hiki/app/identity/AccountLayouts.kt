package io.hiki.app.identity

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.Crossfade
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.SearchSymbols

// The page layouts of the app's account screens (ui-login.md "Page layout", ui-app-identity.md §4):
// - expanded (≥ 840 dp): one card split into two connected zones (360 + 2 + 440 dp), or the simple 440 dp card;
// - medium (600–839 dp): the zones stacked in a 440 dp card, the server identity 24 dp below it;
// - compact (< 600 dp): a plain page with a pinned bottom column (server container and actions).

/** The window size class of the account screens. */
internal enum class AccountWidth {
    Compact,
    Medium,
    Expanded;

    companion object {
        fun of(width: Dp): AccountWidth = when {
            width < 600.dp -> Compact
            width < 840.dp -> Medium
            else -> Expanded
        }
    }
}

internal object AccountLayoutMetrics {
    val LeftZoneWidth = 360.dp
    val RightZoneWidth = 440.dp
    val ZoneGap = 2.dp
    val OuterCorner = 28.dp
    val InnerCorner = 8.dp
    val MinCardHeight = 480.dp
    val PaddingVertical = 40.dp
    val PaddingHorizontal = 24.dp
    val IdentityGap = 24.dp

    /** The left zone keeps 128 dp at top and bottom (40 edge + 64 identity + 24 gap) so the centring can't shift. */
    val LeftZoneReserve = 128.dp
    val PhoneMargin = 16.dp
}

/** A step of a flow, for the slide direction: a higher [order] slides in from the right, a lower one from the left. */
internal interface FlowStep {
    val order: Int

    /** Equal keys are the same step (no animation, e.g. the same step with an error). */
    val key: Any
}

/** The full slide between steps (defaultSpatialSpec), clipped; the height moves straight to the new one. */
internal fun <Step : FlowStep> AnimatedContentTransitionScope<Step>.fullSlide(motion: MotionScheme, reducedMotion: Boolean): ContentTransform {
    if (reducedMotion) return EnterTransition.None togetherWith ExitTransition.None using SizeTransform(clip = true) { _, _ -> androidx.compose.animation.core.snap() }
    val direction = if (targetState.order >= initialState.order) 1 else -1
    return slideInHorizontally(motion.defaultSpatialSpec()) { full -> full * direction } togetherWith
        slideOutHorizontally(motion.defaultSpatialSpec()) { full -> -full * direction } using
        SizeTransform(clip = true) { _, _ -> motion.defaultSpatialSpec() }
}

/** The right zone: the old form fades out in place; the new one's items enter like search results (no slide). */
internal fun <Step> AnimatedContentTransitionScope<Step>.fadeOutForEntrance(motion: MotionScheme, reducedMotion: Boolean): ContentTransform {
    if (reducedMotion) return EnterTransition.None togetherWith ExitTransition.None using SizeTransform(clip = true) { _, _ -> androidx.compose.animation.core.snap() }
    return EnterTransition.None togetherWith fadeOut(motion.fastEffectsSpec()) using SizeTransform(clip = true) { _, _ -> motion.defaultSpatialSpec() }
}

/** A text block with the shared 16 dp text inset: title (heading), then the line. */
@Composable
internal fun TitleBlock(
    title: String,
    line: AnnotatedString?,
    compact: Boolean,
    modifier: Modifier = Modifier,
    stepLabel: String? = null,
    entranceKey: Any? = null,
    /** False for Settings' page titles ("Appearance"), which stay in the interface font. */
    headingFont: Boolean = true,
) {
    val colors = MaterialTheme.colorScheme
    Column(modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        if (stepLabel != null) {
            Text(stepLabel, style = IdentityText.overline(), color = colors.onSurfaceVariant)
            Spacer(Modifier.height(8.dp))
        }
        Text(
            title,
            style = IdentityText.title(compact, headingFont),
            color = colors.onSurface,
            modifier = Modifier.semantics { heading() }.testTag("account-title"),
        )
        if (line != null) {
            Spacer(Modifier.height(8.dp))
            Text(line, style = IdentityText.line(), color = colors.onSurfaceVariant, modifier = Modifier.testTag("account-line"))
        }
    }
}

/** The action row: [start] (a text button, offset 4 dp so its label lands on the text edge) and [end] (the main one). */
@Composable
internal fun ActionRow(
    modifier: Modifier = Modifier,
    start: (@Composable RowScope.() -> Unit)? = null,
    end: @Composable RowScope.() -> Unit,
) {
    // Buttons are 40 dp (ui-admin.md "Components"). With a pointer the row is exactly that tall, as in the mockup;
    // touch keeps M3's 48 dp minimum touch target.
    val touch = remember { io.hiki.app.platform.primaryInputKind() == io.hiki.app.sidebar.InputKind.Touch }
    androidx.compose.runtime.CompositionLocalProvider(
        androidx.compose.material3.LocalMinimumInteractiveComponentSize provides if (touch) 48.dp else 0.dp,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = modifier.fillMaxWidth()) {
            if (start != null) {
                Row(Modifier.offset(x = 4.dp), verticalAlignment = Alignment.CenterVertically) { start() }
            }
            Spacer(Modifier.weight(1f))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) { end() }
        }
    }
}

/** The main action: a filled 40 dp button, optionally with a trailing icon (`open_in_new`). */
@Composable
internal fun MainActionButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, trailingIcon: ImageVector? = null, enabled: Boolean = true) {
    Button(
        onClick = onClick,
        enabled = enabled,
        shapes = ButtonDefaults.shapes(),
        contentPadding = if (trailingIcon != null) ButtonDefaults.ButtonWithIconContentPadding else ButtonDefaults.ContentPadding,
        modifier = modifier.heightIn(min = 40.dp),
    ) {
        Text(text)
        if (trailingIcon != null) {
            Spacer(Modifier.width(8.dp))
            Icon(trailingIcon, contentDescription = null, modifier = Modifier.size(18.dp))
        }
    }
}

/** A text button, optionally with a leading icon ("Open browser again"). */
@Composable
internal fun QuietButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, leadingIcon: ImageVector? = null, enabled: Boolean = true) {
    TextButton(onClick = onClick, enabled = enabled, shapes = ButtonDefaults.shapes(), modifier = modifier.heightIn(min = 40.dp)) {
        if (leadingIcon != null) {
            Icon(leadingIcon, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
        }
        Text(text)
    }
}

/**
 * The window of an account screen: `surfaceContainer` (`surface` on phones), the content centred and scrolling when
 * taller than the window (starting 24 dp from the top then).
 */
@Composable
internal fun AccountWindow(compact: Boolean, content: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier
            .fillMaxSize()
            .background(if (compact) colors.surface else colors.surfaceContainer)
            .testTag("account-window"),
    ) {
        androidx.compose.runtime.CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides colors.onSurfaceVariant) { content() }
    }
}

/** Centres [content] in the window, scrolling it (24 dp margin) when it doesn't fit. */
@Composable
internal fun CenteredScroll(content: @Composable ColumnScope.() -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val minHeight = maxHeight
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .heightIn(min = minHeight)
                .padding(24.dp),
            content = content,
        )
    }
}

/**
 * The simple card (ui-app-identity.md §4 alternative A): 440 dp, pane tone, 28 dp corners, 40 dp top and bottom and
 * 24 dp side padding; [content] is the card's step content.
 */
@Composable
internal fun SimpleCard(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Box(
        modifier
            .width(AccountLayoutMetrics.RightZoneWidth)
            .clip(RoundedCornerShape(AccountLayoutMetrics.OuterCorner))
            .background(paneTone())
            .testTag("account-card"),
    ) { content() }
}

/**
 * The two connected zones (expanded): left 360 dp (`surfaceContainerLow` light, `surfaceContainerHighest` dark; header
 * block centred on the full height, [identity] pinned 40 dp from the bottom), 2 dp gap, right 440 dp (pane tone; the
 * form vertically centred). Both zones share the taller height, at least 480 dp. Corners 28 dp outside, 8 dp inside.
 */
@Composable
internal fun TwoZoneCard(
    header: @Composable () -> Unit,
    identity: (@Composable () -> Unit)?,
    form: @Composable () -> Unit,
) {
    val outer = AccountLayoutMetrics.OuterCorner
    val inner = AccountLayoutMetrics.InnerCorner
    val leftTone = if (isDarkScheme()) MaterialTheme.colorScheme.surfaceContainerHighest else MaterialTheme.colorScheme.surfaceContainerLow
    Row(Modifier.height(IntrinsicSize.Max).heightIn(min = AccountLayoutMetrics.MinCardHeight).testTag("account-card")) {
        Box(
            Modifier
                .width(AccountLayoutMetrics.LeftZoneWidth)
                .fillMaxHeight()
                .clip(RoundedCornerShape(topStart = outer, bottomStart = outer, topEnd = inner, bottomEnd = inner))
                .background(leftTone)
                .testTag("left-zone"),
        ) {
            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = AccountLayoutMetrics.PaddingHorizontal)
                    .padding(vertical = AccountLayoutMetrics.LeftZoneReserve),
            ) { header() }
            if (identity != null) {
                Box(
                    Modifier
                        .align(Alignment.BottomStart)
                        .fillMaxWidth()
                        .padding(start = AccountLayoutMetrics.PaddingHorizontal + 16.dp, end = AccountLayoutMetrics.PaddingHorizontal, bottom = AccountLayoutMetrics.PaddingVertical),
                ) { identity() }
            }
        }
        Spacer(Modifier.width(AccountLayoutMetrics.ZoneGap))
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .width(AccountLayoutMetrics.RightZoneWidth)
                .fillMaxHeight()
                .clip(RoundedCornerShape(topStart = inner, bottomStart = inner, topEnd = outer, bottomEnd = outer))
                .background(paneTone())
                .padding(horizontal = AccountLayoutMetrics.PaddingHorizontal, vertical = AccountLayoutMetrics.PaddingVertical)
                .testTag("right-zone"),
        ) { form() }
    }
}

/**
 * The stacked zones (medium): the header zone on top (28/8 corners), the form zone below (8/28), 2 dp gap, 440 dp;
 * the identity follows below the card.
 */
@Composable
internal fun StackedCard(header: @Composable () -> Unit, form: @Composable () -> Unit) {
    val outer = AccountLayoutMetrics.OuterCorner
    val inner = AccountLayoutMetrics.InnerCorner
    val headerTone = if (isDarkScheme()) MaterialTheme.colorScheme.surfaceContainerHighest else MaterialTheme.colorScheme.surfaceContainerLow
    Column(Modifier.width(AccountLayoutMetrics.RightZoneWidth).testTag("account-card")) {
        Box(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(topStart = outer, topEnd = outer, bottomStart = inner, bottomEnd = inner))
                .background(headerTone)
                .padding(AccountLayoutMetrics.PaddingHorizontal),
        ) { header() }
        Spacer(Modifier.height(AccountLayoutMetrics.ZoneGap))
        Box(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(topStart = inner, topEnd = inner, bottomStart = outer, bottomEnd = outer))
                .background(paneTone())
                .padding(AccountLayoutMetrics.PaddingHorizontal),
        ) { form() }
    }
}

/**
 * The phone page (ui-login.md "Phone: the pinned bottom column"): a scroll area (16 dp margins, content 16 dp from the
 * top, an optional back arrow above the title) over a pinned column on `surface` (8 dp top, 16 dp sides, 12 dp bottom
 * plus the navigation bar, above the keyboard) holding [container] and, 12 dp below it, the [actions] row, which
 * cross-fades when its labels change ([actionsKey]).
 */
@Composable
internal fun PhonePage(
    onBack: (() -> Unit)?,
    container: (@Composable () -> Unit)?,
    actionsKey: Any?,
    actions: (@Composable () -> Unit)?,
    content: @Composable () -> Unit,
) {
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) {
        Column(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = AccountLayoutMetrics.PhoneMargin)
                .padding(top = if (onBack != null) 4.dp else 16.dp, bottom = 16.dp),
        ) {
            if (onBack != null) {
                IconButton(onClick = onBack, modifier = Modifier.offset(x = 4.dp)) {
                    Icon(SearchSymbols.ArrowBack, contentDescription = "Back", modifier = Modifier.size(24.dp))
                }
                Spacer(Modifier.height(8.dp))
            }
            content()
        }
        if (container != null || actions != null) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surface)
                    .windowInsetsPadding(WindowInsets.navigationBars)
                    .imePadding()
                    .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 12.dp)
                    .testTag("bottom-column"),
            ) {
                container?.invoke()
                if (container != null && actions != null) Spacer(Modifier.height(12.dp))
                if (actions != null) {
                    val motion = MaterialTheme.motionScheme
                    Crossfade(targetState = actionsKey, animationSpec = motion.fastEffectsSpec(), label = "phone actions") { _ -> actions() }
                }
            }
        }
    }
}

/** Remembers whether [width] is compact, medium or expanded. */
@Composable
internal fun rememberAccountWidth(width: Dp): AccountWidth = remember(width) { AccountWidth.of(width) }

/** Animates [content] keyed by [step] with the full slide. */
@Composable
internal fun <Step : FlowStep> SlidingContent(step: Step, modifier: Modifier = Modifier, content: @Composable (Step) -> Unit) {
    val motion = MaterialTheme.motionScheme
    val reducedMotion = io.hiki.app.properties.LocalReducedMotion.current
    AnimatedContent(
        targetState = step,
        transitionSpec = { fullSlide(motion, reducedMotion) },
        contentKey = { it.key },
        contentAlignment = Alignment.TopStart,
        modifier = modifier,
        label = "account step",
    ) { target -> content(target) }
}

/** Animates [content] keyed by [step]: old fades out, new items enter with [searchEntrance] (keyed by the step). */
@Composable
internal fun <Step : FlowStep> EnteringContent(step: Step, modifier: Modifier = Modifier, content: @Composable (Step) -> Unit) {
    val motion = MaterialTheme.motionScheme
    val reducedMotion = io.hiki.app.properties.LocalReducedMotion.current
    AnimatedContent(
        targetState = step,
        transitionSpec = { fadeOutForEntrance(motion, reducedMotion) },
        contentKey = { it.key },
        contentAlignment = Alignment.Center,
        modifier = modifier,
        label = "account form",
    ) { target -> content(target) }
}
