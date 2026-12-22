package io.hiki.app.sharing

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonGroupDefaults
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.ToggleButton
import androidx.compose.material3.ToggleButtonDefaults
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.layout.layout
import io.hiki.app.icons.SearchSymbols
import io.hiki.app.icons.ShareSymbols
import io.hiki.app.identity.IdentityText
import io.hiki.app.identity.isDarkScheme
import io.hiki.app.icons.PropertySymbols
import io.hiki.app.settings.OverlayScrollbar
import io.hiki.app.theme.withThemeFontFamily

/*
 * The building blocks of the sharing screens (hiki/docs/ui-share.md; the approved reference Protiki/share/share.html):
 * the zone tones, the connected list rows (56 dp min, 40 dp leads, 8 × 16 dp padding), tags, avatars, level buttons,
 * group heads, notes, banners, the connected button group and the switch. Every measure here is the reference's.
 */

/** Sizes of the share dialog (ui-share.md §1.1, §1.1a). */
internal object ShareMetrics {
    /** The scrim's padding around the card: the card is at most the window minus 40 dp on each side. */
    val WindowMargin: Dp = 40.dp

    /** The card height whose centred position fixes the card's top edge ([shareCardTop]). */
    val AnchorHeight: Dp = 640.dp

    /** Split (top zone, People | Links side by side) from this window width. */
    val SplitFrom: Dp = 882.dp

    /** Stacked (one 560 dp card with the People | Links group) from this width; full screen below. */
    val StackedFrom: Dp = 600.dp
    val CardMaxWidth: Dp = 960.dp
    val StackedWidth: Dp = 560.dp
    val LinksWidth: Dp = 400.dp
    val PeopleMinWidth: Dp = 400.dp
    val ZoneGap: Dp = 2.dp
    val OuterCorner: Dp = 28.dp
    val InnerCorner: Dp = 8.dp
    val ZonePadding: Dp = 24.dp

    /** Below this window height the top zone compacts (16 dp padding, 32 dp tile, 16/24 title). */
    val ShortHeight: Dp = 720.dp

    /** Below this window height the path line hides. */
    val TinyHeight: Dp = 560.dp

    /** The gap a pinned part carries above a scroll area (round 4: the gaps belong to the pinned parts). */
    val PinnedGap: Dp = 16.dp

    /** How much of the third row a shrunk list keeps visible (§1.1a step 2). */
    val ThirdRowPeek: Dp = 24.dp

    /** Small dialogs: at most the window minus 24 dp at the top and bottom; 440 dp wide, What changes 560 dp. */
    val SmallDialogMargin: Dp = 24.dp
    val SmallDialogWidth: Dp = 440.dp
    val WideDialogWidth: Dp = 560.dp

    val RowMinHeight: Dp = 56.dp
    val TallRowMinHeight: Dp = 72.dp
    val RowCorner: Dp = 16.dp
    val RowInnerCorner: Dp = 4.dp
    val RowHoverCorner: Dp = 12.dp
}

/** Light: a yellow warning container; the reference's `--warn-container` (ui-admin.md "warning tone"). */
private val WarnContainerLight = Color(0xFFFFE08A)
private val OnWarnContainerLight = Color(0xFF3D2F00)
private val WarnContainerDark = Color(0xFF574500)
private val OnWarnContainerDark = Color(0xFFFFE08A)
private val OkContainerLight = Color(0xFFC8F0C0)
private val OnOkContainerLight = Color(0xFF0B3A10)
private val OkContainerDark = Color(0xFF1D4F20)
private val OnOkContainerDark = Color(0xFFC8F0C0)

/** The tones of the share dialog (§1.1 "Tones": the login card's calm pair, admin variant A). */
internal object ShareTones {
    /** The top zone: `surfaceContainerLow` light, `surfaceContainerHighest` dark. */
    @Composable
    fun topZone(): Color = if (isDarkScheme()) MaterialTheme.colorScheme.surfaceContainerHighest else MaterialTheme.colorScheme.surfaceContainerLow

    /** The People and Links zones: `surfaceContainerLowest` light, `surfaceContainerHigh` dark. */
    @Composable
    fun zone(): Color = if (isDarkScheme()) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.surfaceContainerLowest

    /** Rows in the zones: `surfaceContainerLow` light, `surfaceContainerHighest` dark. */
    @Composable
    fun zoneRow(): Color = if (isDarkScheme()) MaterialTheme.colorScheme.surfaceContainerHighest else MaterialTheme.colorScheme.surfaceContainerLow

    /** Small dialogs over the card keep M3's `surfaceContainerHigh`. */
    @Composable
    fun smallDialog(): Color = MaterialTheme.colorScheme.surfaceContainerHigh

    /** Rows in small dialogs: `surfaceContainerLowest` light, `surfaceContainerHighest` dark. */
    @Composable
    fun smallDialogRow(): Color = if (isDarkScheme()) MaterialTheme.colorScheme.surfaceContainerHighest else MaterialTheme.colorScheme.surfaceContainerLowest

    @Composable
    fun warnContainer(): Color = if (isDarkScheme()) WarnContainerDark else WarnContainerLight

    @Composable
    fun onWarnContainer(): Color = if (isDarkScheme()) OnWarnContainerDark else OnWarnContainerLight

    @Composable
    fun okContainer(): Color = if (isDarkScheme()) OkContainerDark else OkContainerLight

    @Composable
    fun onOkContainer(): Color = if (isDarkScheme()) OnOkContainerDark else OnOkContainerLight
}

/** The tone of rows in the current container (zone rows, small dialog rows, phone rows `surfaceContainer`). */
internal val LocalShareRowTone = staticCompositionLocalOf<Color?> { null }

/** The tone of a button-group segment that isn't selected (the zone tone below the top zone, §1.1 "Tones"). */
internal val LocalShareSegmentTone = staticCompositionLocalOf<Color?> { null }

@Composable
internal fun shareRowTone(): Color = LocalShareRowTone.current ?: ShareTones.zoneRow()

private val NoTrim = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None)

/**
 * Text styles of the sharing screens, with full line heights as the reference lays them out. Titles are M3 styles:
 * "Share" and small dialog headlines `MaterialTheme.typography.appTitle` (headlineLarge), full-screen top bars
 * `titleLarge`.
 */
internal object ShareText {
    /** The page title in the top zone: 22/28 (16/24 medium on short windows). */
    @Composable
    fun pageTitle(short: Boolean): TextStyle =
        if (short) TextStyle(fontSize = 16.sp, lineHeight = 24.sp, fontWeight = FontWeight.Medium, lineHeightStyle = NoTrim).withThemeFontFamily()
        else TextStyle(fontSize = 22.sp, lineHeight = 28.sp, lineHeightStyle = NoTrim).withThemeFontFamily()

    /** Zone titles ("Links", "New link"): 16/24 medium. */
    @Composable
    fun zoneTitle(): TextStyle = TextStyle(fontSize = 16.sp, lineHeight = 24.sp, fontWeight = FontWeight.Medium, lineHeightStyle = NoTrim).withThemeFontFamily()

    /** Buttons and level buttons: 14/20 medium. */
    @Composable
    fun label(): TextStyle = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium, lineHeightStyle = NoTrim).withThemeFontFamily()

    /** Tags: 12/16 medium. */
    @Composable
    fun tag(): TextStyle = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium, lineHeightStyle = NoTrim).withThemeFontFamily()

    /** The URL segment: mono 14/20. */
    @Composable
    fun mono(): TextStyle = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontFamily = io.hiki.app.HikiFonts.monospace, lineHeightStyle = NoTrim)
}

/**
 * Text with **bold** parts, marked `**like this**` (the reference's `<b>`: 500 weight in `onSurface` on neutral
 * surfaces, [boldColor] elsewhere). Example: `boldMarked("Only **Budget** and its 2 subpages")`.
 */
@Composable
internal fun boldMarked(text: String, boldColor: Color = Color.Unspecified): AnnotatedString = buildAnnotatedString {
    val parts = text.split("**")
    parts.forEachIndexed { index, part ->
        if (index % 2 == 1) withStyle(SpanStyle(fontWeight = FontWeight.Medium, color = boldColor)) { append(part) } else append(part)
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Avatars and tiles (ui-app-identity.md: places are rounded squares, people are circles).

/** The four avatar tones of the reference (`uav`, `.c1`, `.c2`, `.c3`). */
internal enum class AvatarTone { Primary, Secondary, Tertiary, Ok }

/** A stable avatar tone for a person, so one person keeps one colour in every list. */
internal fun avatarToneOf(key: String): AvatarTone = AvatarTone.entries[(key.hashCode() and 0x7fffffff) % AvatarTone.entries.size]

@Composable
private fun avatarColors(tone: AvatarTone): Pair<Color, Color> {
    val colors = MaterialTheme.colorScheme
    return when (tone) {
        AvatarTone.Primary -> colors.primaryContainer to colors.onPrimaryContainer
        AvatarTone.Secondary -> colors.secondaryContainer to colors.onSecondaryContainer
        AvatarTone.Tertiary -> colors.tertiaryContainer to colors.onTertiaryContainer
        AvatarTone.Ok -> ShareTones.okContainer() to ShareTones.onOkContainer()
    }
}

/**
 * A person: a circle with the first letter (40 dp, 16 sp 600; 24 dp, 11 sp in chips and menus; 28 dp in presence).
 * [anonymous] draws the link guest's `surfaceContainerHighest` circle with a `person` glyph.
 */
@Composable
internal fun PersonAvatar(
    name: String,
    modifier: Modifier = Modifier,
    size: Dp = 40.dp,
    tone: AvatarTone = avatarToneOf(name),
    anonymous: Boolean = false,
    /** Container and content colours in place of the tone's (the Inbox's unread rows: `primary` / `onPrimary`). */
    colorsOverride: Pair<Color, Color>? = null,
) {
    val colors = MaterialTheme.colorScheme
    val (container, content) = colorsOverride ?: if (anonymous) colors.surfaceContainerHighest to colors.onSurfaceVariant else avatarColors(tone)
    val fontSize = when {
        size >= 40.dp -> 16.sp
        size >= 32.dp -> 13.sp
        size >= 28.dp -> 12.sp
        else -> 11.sp
    }
    Box(contentAlignment = Alignment.Center, modifier = modifier.size(size).clip(CircleShape).background(container)) {
        if (anonymous && name.isBlank()) {
            Icon(ShareSymbols.Person, contentDescription = null, tint = content, modifier = Modifier.size(20.dp))
        } else {
            Text(
                text = io.hiki.app.accounts.initialsOf(name),
                style = TextStyle(fontSize = fontSize, lineHeight = fontSize, fontWeight = FontWeight.SemiBold).withThemeFontFamily(),
                color = content,
                maxLines = 1,
            )
        }
    }
}

/** A place (workspace `primaryContainer`, organization `tertiaryContainer`): a rounded square, 40/12 or 24/7. */
@Composable
internal fun PlaceAvatar(name: String, modifier: Modifier = Modifier, size: Dp = 40.dp, organization: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    val corner = if (size >= 40.dp) 12.dp else if (size >= 32.dp) 10.dp else 7.dp
    val fontSize = if (size >= 40.dp) 15.sp else if (size >= 32.dp) 13.sp else 10.sp
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier.size(size).clip(RoundedCornerShape(corner)).background(if (organization) colors.tertiaryContainer else colors.primaryContainer),
    ) {
        Text(
            text = io.hiki.app.accounts.initialsOf(name),
            style = TextStyle(fontSize = fontSize, lineHeight = fontSize, fontWeight = FontWeight.SemiBold).withThemeFontFamily(),
            color = if (organization) colors.onTertiaryContainer else colors.onPrimaryContainer,
            maxLines = 1,
        )
    }
}

/** The tones of a 40 dp lead tile (`lead-tile`): secondary, tertiary, error, warning. */
internal enum class TileTone { Secondary, Tertiary, Error, Warning }

/** A 40 dp circle with a 20 dp glyph (reasons, link rows, Manage rows). */
@Composable
internal fun LeadTile(icon: ImageVector, tone: TileTone = TileTone.Secondary, modifier: Modifier = Modifier, size: Dp = 40.dp, corner: Dp = size / 2) {
    val colors = MaterialTheme.colorScheme
    val (container, content) = when (tone) {
        TileTone.Secondary -> colors.secondaryContainer to colors.onSecondaryContainer
        TileTone.Tertiary -> colors.tertiaryContainer to colors.onTertiaryContainer
        TileTone.Error -> colors.errorContainer to colors.onErrorContainer
        TileTone.Warning -> ShareTones.warnContainer() to ShareTones.onWarnContainer()
    }
    Box(contentAlignment = Alignment.Center, modifier = modifier.size(size).clip(RoundedCornerShape(corner)).background(container)) {
        Icon(icon, contentDescription = null, tint = content, modifier = Modifier.size(if (size >= 56.dp) 28.dp else 20.dp))
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Tags.

/** Tag tones: neutral (`surfaceContainerHighest`), primary, secondary (the Agent tag), tertiary, error, warning. */
internal enum class TagTone { Neutral, Primary, Secondary, Tertiary, Error, Warning }

/** A 24 dp tag with 8 dp corners, 12/16 medium, 8 dp side padding ("You", "Guest", "Decides", the level tag). */
@Composable
internal fun ShareTag(text: String, tone: TagTone = TagTone.Neutral, icon: ImageVector? = null, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val (container, content) = when (tone) {
        TagTone.Neutral -> colors.surfaceContainerHighest to colors.onSurfaceVariant
        TagTone.Primary -> colors.primaryContainer to colors.onPrimaryContainer
        TagTone.Secondary -> colors.secondaryContainer to colors.onSecondaryContainer
        TagTone.Tertiary -> colors.tertiaryContainer to colors.onTertiaryContainer
        TagTone.Error -> colors.errorContainer to colors.onErrorContainer
        TagTone.Warning -> ShareTones.warnContainer() to ShareTones.onWarnContainer()
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        modifier = modifier.height(24.dp).clip(RoundedCornerShape(8.dp)).background(container).padding(horizontal = 8.dp),
    ) {
        if (icon != null) Icon(icon, contentDescription = null, tint = content, modifier = Modifier.size(16.dp))
        Text(text, style = ShareText.tag(), color = content, maxLines = 1)
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Connected list rows.

/** The shape of row [index] of [count] in a connected list: 16 dp outer, 4 dp inner corners; 12 dp while active. */
internal fun rowShape(index: Int, count: Int, active: Boolean = false, topCorner: Dp? = null, bottomCorner: Dp? = null): RoundedCornerShape {
    val top = topCorner ?: if (active) ShareMetrics.RowHoverCorner else if (index == 0) ShareMetrics.RowCorner else ShareMetrics.RowInnerCorner
    val bottom = bottomCorner ?: if (active) ShareMetrics.RowHoverCorner else if (index == count - 1) ShareMetrics.RowCorner else ShareMetrics.RowInnerCorner
    return RoundedCornerShape(topStart = top, topEnd = top, bottomEnd = bottom, bottomStart = bottom)
}

/** A connected list: rows with 2 dp gaps. */
@Composable
internal fun ConnectedList(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(2.dp), content = content)
}

/**
 * One row of a connected list (the reference's `citem`): min 56 dp (72 dp [tall]), 8 × 16 dp padding (12 × 16 tall),
 * 16 dp gaps; headline 16/24 with [tags] 8 dp after it; supporting 14/20 that wraps. With [onClick] the whole row is a
 * button (Enter or Space): hover rounds its corners to 12 dp and shows the 8 % state layer. [enabled] false dims the
 * text, the lead and the trailing part to 38 % (the reference's `dis`).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ShareListRow(
    index: Int,
    count: Int,
    headline: String,
    modifier: Modifier = Modifier,
    supporting: AnnotatedString? = null,
    tags: (@Composable RowScope.() -> Unit)? = null,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
    onClick: (() -> Unit)? = null,
    tone: Color = shareRowTone(),
    contentColor: Color = MaterialTheme.colorScheme.onSurface,
    supportingColor: Color = if (contentColor == MaterialTheme.colorScheme.onSurface) MaterialTheme.colorScheme.onSurfaceVariant else contentColor,
    enabled: Boolean = true,
    tall: Boolean = false,
    role: Role = Role.Button,
    headlineStyle: TextStyle = IdentityText.headline(),
    /** The trailing part goes under the text, on the end edge, when the row is too narrow for both (two dropdowns). */
    wrapTrailing: Boolean = false,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val pressed by interactionSource.collectIsPressedAsState()
    val focused by interactionSource.collectIsFocusedAsState()
    val clickable = onClick != null && enabled
    val active = clickable && (hovered || pressed || focused)
    val motion = MaterialTheme.motionScheme
    val topCorner by animateDpAsState(if (active) ShareMetrics.RowHoverCorner else if (index == 0) ShareMetrics.RowCorner else ShareMetrics.RowInnerCorner, motion.fastSpatialSpec())
    val bottomCorner by animateDpAsState(if (active) ShareMetrics.RowHoverCorner else if (index == count - 1) ShareMetrics.RowCorner else ShareMetrics.RowInnerCorner, motion.fastSpatialSpec())
    val layerAlpha by animateFloatAsState(
        when {
            !clickable -> 0f
            pressed || focused -> 0.10f
            hovered -> 0.08f
            else -> 0f
        },
        motion.fastEffectsSpec(),
    )
    val shape = RoundedCornerShape(topStart = topCorner, topEnd = topCorner, bottomEnd = bottomCorner, bottomStart = bottomCorner)
    val dim = if (enabled) 1f else 0.38f
    val rowModifier = modifier
        .shareRowEntry()
        .zoneRow()
        .fillMaxWidth()
        .heightIn(min = if (tall) ShareMetrics.TallRowMinHeight else ShareMetrics.RowMinHeight)
        .clip(shape)
        .background(tone)
        .background(contentColor.copy(alpha = layerAlpha))
        .then(if (clickable) Modifier.hoverable(interactionSource).clickable(interactionSource, indication = null, role = role, onClick = onClick!!) else Modifier)
        .padding(horizontal = 16.dp, vertical = if (tall) 12.dp else 8.dp)
    val text: @Composable (Modifier) -> Unit = { textModifier ->
        Column(textModifier.alpha(dim)) {
            if (tags != null) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.Center, itemVerticalAlignment = Alignment.CenterVertically) {
                    Text(headline, style = headlineStyle, color = contentColor)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically, content = tags)
                }
            } else {
                Text(headline, style = headlineStyle, color = contentColor)
            }
            if (supporting != null) Text(supporting, style = IdentityText.supporting(), color = supportingColor)
        }
    }
    val trailingColor = if (contentColor == MaterialTheme.colorScheme.onSurface) MaterialTheme.colorScheme.onSurfaceVariant else contentColor
    if (wrapTrailing && trailing != null) {
        // Two dropdowns (level and agents) take room: when the text would get less than WrapTextMinWidth beside them,
        // they move to a line of their own under it, on the end edge (the reference's phone `two-dd`).
        androidx.compose.ui.layout.Layout(
            contents = listOf(
                {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (leading != null) {
                            Box(Modifier.alpha(dim)) { leading() }
                            Spacer(Modifier.width(16.dp))
                        }
                        text(Modifier.weight(1f))
                    }
                },
                {
                    CompositionLocalProvider(LocalContentColor provides trailingColor) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.alpha(dim), content = trailing)
                    }
                },
            ),
            modifier = rowModifier,
        ) { (mainMeasurables, trailingMeasurables), constraints ->
            val gap = 16.dp.roundToPx()
            val loose = constraints.copy(minWidth = 0, minHeight = 0)
            val trailingPlaceable = trailingMeasurables.first().measure(loose)
            val width = constraints.maxWidth
            val minText = WrapTextMinWidth.roundToPx() + if (leading != null) 56.dp.roundToPx() else 0
            val wraps = trailingPlaceable.width + gap + minText > width
            val mainWidth = if (wraps) width else (width - trailingPlaceable.width - gap).coerceAtLeast(0)
            val mainPlaceable = mainMeasurables.first().measure(loose.copy(minWidth = mainWidth, maxWidth = mainWidth))
            val contentHeight = if (wraps) mainPlaceable.height + trailingPlaceable.height else maxOf(mainPlaceable.height, trailingPlaceable.height)
            val height = contentHeight.coerceIn(constraints.minHeight, constraints.maxHeight)
            layout(width, height) {
                if (wraps) {
                    val top = (height - contentHeight) / 2
                    mainPlaceable.placeRelative(0, top)
                    trailingPlaceable.placeRelative(width - trailingPlaceable.width, top + mainPlaceable.height)
                } else {
                    mainPlaceable.placeRelative(0, (height - mainPlaceable.height) / 2)
                    trailingPlaceable.placeRelative(width - trailingPlaceable.width, (height - trailingPlaceable.height) / 2)
                }
            }
        }
        return
    }
    Row(verticalAlignment = Alignment.CenterVertically, modifier = rowModifier) {
        if (leading != null) {
            Box(Modifier.alpha(dim)) { leading() }
            Spacer(Modifier.width(16.dp))
        }
        text(Modifier.weight(1f))
        if (trailing != null) {
            Spacer(Modifier.width(16.dp))
            CompositionLocalProvider(LocalContentColor provides trailingColor) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.alpha(dim), content = trailing)
            }
        }
    }
}

/** [ShareListRow]'s `wrapTrailing`: the least room its text keeps beside the trailing part before that wraps. */
private val WrapTextMinWidth = 136.dp

/**
 * The level button (the reference's `lvl`): a 40 dp text button with the level (14/20 medium, `onSurfaceVariant`) and
 * `arrow_drop_down`, 12 dp start and 4 dp end padding; in a row its end sits 12 dp from the row's end (−4 dp). With
 * [onClick] null it is static: no arrow, with [tooltip] saying why it can't change.
 */
@Composable
internal fun LevelButton(text: String, onClick: (() -> Unit)?, modifier: Modifier = Modifier, tooltip: String? = null, testTag: String? = null) {
    val content: @Composable () -> Unit = {
        val interactionSource = remember { MutableInteractionSource() }
        val hovered by interactionSource.collectIsHoveredAsState()
        val color = MaterialTheme.colorScheme.onSurfaceVariant
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            modifier = modifier
                .height(40.dp)
                .clip(RoundedCornerShape(20.dp))
                .then(
                    if (onClick != null) {
                        Modifier.hoverable(interactionSource).background(color.copy(alpha = if (hovered) 0.08f else 0f))
                            .clickable(interactionSource, indication = null, role = Role.DropdownList, onClick = onClick)
                    } else Modifier,
                )
                .padding(start = 12.dp, end = 4.dp)
                .then(if (testTag != null) Modifier.testTag(testTag) else Modifier),
        ) {
            // One line; only a label wider than the space it has is ellipsized, and the arrow always stays.
            Text(
                text, style = ShareText.label(), color = color, maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f, fill = false),
            )
            if (onClick != null) Icon(PropertySymbols.ArrowDropDown, contentDescription = null, tint = color, modifier = Modifier.size(20.dp))
        }
    }
    if (tooltip != null) ShareTooltip(tooltip) { content() } else content()
}

/** A plain M3 tooltip on hover or long press (the reference's `tip`). */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
internal fun ShareTooltip(text: String, content: @Composable () -> Unit) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above, 4.dp),
        tooltip = { PlainTooltip { Text(text) } },
        state = rememberTooltipState(),
    ) { content() }
}

/** A group head (the reference's `ghead`): 14/20 medium `onSurfaceVariant`, 16 dp in, 6 dp below, min 26 dp. */
@Composable
internal fun GroupHead(text: String, modifier: Modifier = Modifier, trailing: (@Composable RowScope.() -> Unit)? = null) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier.shareRowEntry().fillMaxWidth().heightIn(min = 26.dp).padding(start = 16.dp, end = 16.dp, bottom = 6.dp),
    ) {
        Text(text, style = IdentityText.groupHeader(), color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
        trailing?.invoke(this)
    }
}

/** A note under a group (the reference's `gnote`): 12/16 with a 16 dp icon on the start edge, 8 dp below the group. */
@Composable
internal fun ShareNote(text: AnnotatedString, icon: ImageVector, modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier.shareRowEntry().fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp),
    ) {
        Icon(icon, contentDescription = null, tint = color, modifier = Modifier.size(16.dp))
        Text(text, style = IdentityText.note(), color = color)
    }
}

/** Banner tones: information (`secondaryContainer`), warning, error, tertiary (View as). */
internal enum class ShareBannerTone { Info, Warning, Error, Tertiary }

/**
 * A banner (the reference's `banner`): 16 dp corners, 12 × 16 dp padding, a 20 dp icon on the start edge, 14/20 text
 * with **bold** parts; [actions] are text buttons in the content colour under the text.
 */
@Composable
internal fun ShareBanner(
    text: String,
    icon: ImageVector,
    tone: ShareBannerTone,
    modifier: Modifier = Modifier,
    actions: (@Composable RowScope.() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val (container, content) = when (tone) {
        ShareBannerTone.Info -> colors.secondaryContainer to colors.onSecondaryContainer
        ShareBannerTone.Warning -> ShareTones.warnContainer() to ShareTones.onWarnContainer()
        ShareBannerTone.Error -> colors.errorContainer to colors.onErrorContainer
        ShareBannerTone.Tertiary -> colors.tertiaryContainer to colors.onTertiaryContainer
    }
    Row(
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        modifier = modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(container).padding(horizontal = 16.dp, vertical = 12.dp),
    ) {
        Icon(icon, contentDescription = null, tint = content, modifier = Modifier.size(20.dp))
        Column(Modifier.weight(1f)) {
            Text(boldMarked(text), style = IdentityText.supporting(), color = content)
            if (actions != null) {
                CompositionLocalProvider(LocalContentColor provides content) {
                    // The reference's `.banner .acts{margin: 6px 0 -6px -12px}`: the buttons reach 6 dp into the bottom padding.
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        modifier = Modifier.padding(top = 6.dp).offset(x = (-12).dp, y = 0.dp).bottomOverhang(6.dp),
                        content = actions,
                    )
                }
            }
        }
    }
}

/** A negative bottom margin of [amount]: the element reports [amount] less height (drawn where it is). */
internal fun Modifier.bottomOverhang(amount: Dp): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints)
    layout(placeable.width, (placeable.height - amount.roundToPx()).coerceAtLeast(0)) { placeable.place(0, 0) }
}

/** A text button in the current content colour (inside banners and snackbars-like bars). */
@Composable
internal fun InlineTextButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, color: Color = LocalContentColor.current) {
    androidx.compose.material3.TextButton(onClick = onClick, modifier = modifier.height(40.dp), contentPadding = PaddingValues(horizontal = 12.dp)) {
        Text(text, style = ShareText.label(), color = color)
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Connected button group (ui-admin.md; M3 Expressive): 40 dp, 2 dp gaps, 8 dp inner corners, 20 dp outer ends, the
// selected segment fully round in `secondary`.

/** One option of a [ShareButtonGroup]. */
internal data class GroupOption<Value>(val value: Value, val label: String, val icon: ImageVector? = null, val testTag: String? = null, val enabled: Boolean = true)

/**
 * A connected button group of [options] with [selected] (M3 ToggleButtons, as the settings' ChoiceRow). [fullWidth]
 * gives each option an equal share. Unselected segments use [LocalShareSegmentTone] (the zone tone below the top zone)
 * or `surfaceContainerHighest`. ← and → move between segments (the group is a radio group).
 */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
internal fun <Value> ShareButtonGroup(
    options: List<GroupOption<Value>>,
    selected: Value,
    onSelect: (Value) -> Unit,
    modifier: Modifier = Modifier,
    fullWidth: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val unselected = LocalShareSegmentTone.current ?: colors.surfaceContainerHighest
    Row(
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        modifier = modifier.then(if (fullWidth) Modifier.fillMaxWidth() else Modifier).semantics { role = Role.RadioButton },
    ) {
        options.forEachIndexed { index, option ->
            val isSelected = option.value == selected
            ToggleButton(
                checked = isSelected,
                onCheckedChange = { if (!isSelected) onSelect(option.value) },
                enabled = option.enabled,
                shapes = when (index) {
                    0 -> ButtonGroupDefaults.connectedLeadingButtonShapes()
                    options.lastIndex -> ButtonGroupDefaults.connectedTrailingButtonShapes()
                    else -> ButtonGroupDefaults.connectedMiddleButtonShapes()
                },
                colors = ToggleButtonDefaults.colors(
                    containerColor = unselected,
                    contentColor = colors.onSurfaceVariant,
                    checkedContainerColor = colors.secondary,
                    checkedContentColor = colors.onSecondary,
                ),
                contentPadding = PaddingValues(horizontal = if (fullWidth) 8.dp else 16.dp),
                modifier = Modifier
                    .height(40.dp)
                    .then(if (fullWidth) Modifier.weight(1f) else Modifier)
                    .semantics { role = Role.RadioButton }
                    .then(if (option.testTag != null) Modifier.testTag(option.testTag) else Modifier),
            ) {
                if (option.icon != null) {
                    Icon(option.icon, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                }
                Text(option.label, style = ShareText.label(), maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** The M3 switch with a check when on (52 × 32), as the settings' SwitchRow. */
@Composable
internal fun ShareSwitch(checked: Boolean, onCheckedChange: ((Boolean) -> Unit)?, enabled: Boolean = true, modifier: Modifier = Modifier) {
    Switch(
        checked = checked,
        onCheckedChange = onCheckedChange,
        enabled = enabled,
        thumbContent = if (checked) {
            { Icon(SearchSymbols.Check, contentDescription = null, modifier = Modifier.size(SwitchDefaults.IconSize)) }
        } else {
            null
        },
        modifier = modifier,
    )
}

/** A 40 dp standard icon button with a 24 dp glyph (close, back, View as on phones). */
@Composable
internal fun ShareIconButton(icon: ImageVector, contentDescription: String, onClick: () -> Unit, modifier: Modifier = Modifier, size: Dp = 40.dp, glyph: Dp = 24.dp) {
    IconButton(onClick = onClick, modifier = modifier.size(size)) {
        Icon(icon, contentDescription = contentDescription, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(glyph))
    }
}

/**
 * The overlay thumb of a scroll area (ui-admin.md "Scrollbars"): 6 dp, 4 dp from the zone's end, [trackInset] from the
 * area's top and bottom (2 dp inside a list that starts at a clip edge, 12 dp for a whole zone). Place it in a Box over
 * the scroll area, aligned to the top end.
 */
@Composable
internal fun ShareScrollbar(state: ScrollState, trackInset: Dp, modifier: Modifier = Modifier) {
    OverlayScrollbar(state, modifier.padding(end = 4.dp), trackInset = trackInset)
}

/** An outlined input chip (32 dp, 8 dp corners, a 24 dp avatar and a remove ×), as a picked person in the picker. */
@Composable
internal fun PersonChip(name: String, onRemove: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = modifier
            .height(32.dp)
            .clip(RoundedCornerShape(8.dp))
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(8.dp))
            .padding(horizontal = 4.dp),
    ) {
        PersonAvatar(name, size = 24.dp)
        Text(name, style = ShareText.label(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.size(24.dp).clip(CircleShape).clickable(role = Role.Button, onClickLabel = "Remove $name", onClick = onRemove),
        ) {
            Icon(ShareSymbols.Close, contentDescription = "Remove $name", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
        }
    }
}

/** The colour animation of a selectable surface (radio rows). */
@Composable
internal fun animatedTone(target: Color): Color = animateColorAsState(target, MaterialTheme.motionScheme.fastEffectsSpec()).value

/**
 * A negative end margin (the reference's `margin-right: -4px` on a row's trailing level button): the element reports
 * [amount] less width, so the text before it gets that room, and it is drawn [amount] into the row's end padding.
 */
internal fun Modifier.overhangEnd(amount: Dp): Modifier = layout { measurable, constraints ->
    val overhang = amount.roundToPx()
    val placeable = measurable.measure(constraints)
    layout((placeable.width - overhang).coerceAtLeast(0), placeable.height) { placeable.place(overhang, 0) }
}
