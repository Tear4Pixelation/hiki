package io.hiki.app.identity

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hiki.app.icons.DatabaseSymbols
import io.hiki.app.theme.withThemeFontFamily
import io.hiki.app.theme.appTitle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// Shared parts of the identity screens (hiki/docs/ui-app-identity.md, ui-login.md "Page layout", "Text fields and
// groups"): the avatars (places are rounded squares, people are circles), the calm tones, the segmented field with
// indicator (a), connected rows, the server identity and the search-style entrance of items.

// ---------------------------------------------------------------------------------------------------------------
// Tones (ui-login.md "Tones": primary only as an accent).

/** True when the current scheme is dark (the tone tables differ between light and dark). */
@Composable
internal fun isDarkScheme(): Boolean = MaterialTheme.colorScheme.surface.luminance() < 0.5f

/** The card or pane: `surfaceContainerLowest` light, `surfaceContainerHigh` dark. */
@Composable
internal fun paneTone(): Color = if (isDarkScheme()) MaterialTheme.colorScheme.surfaceContainerHigh else MaterialTheme.colorScheme.surfaceContainerLowest

/** Rows inside the pane: `surfaceContainerLow` light, `surfaceContainerHighest` dark. */
@Composable
internal fun paneItemTone(): Color = LocalPaneItemTone.current ?: if (isDarkScheme()) MaterialTheme.colorScheme.surfaceContainerHighest else MaterialTheme.colorScheme.surfaceContainerLow

/** Overrides [paneItemTone] for a subtree (Settings on phones: rows in `surfaceContainer` on `surface`, ui-settings.md §4). */
internal val LocalPaneItemTone = androidx.compose.runtime.staticCompositionLocalOf<Color?> { null }

/** Rows on a phone page (no card): `surfaceContainer` (ui-login.md "Compact"). */
@Composable
internal fun phoneRowTone(): Color = MaterialTheme.colorScheme.surfaceContainer

// ---------------------------------------------------------------------------------------------------------------
// Text styles.

/** Full line heights, as CSS lays them out (Compose trims the first and last line's leading by default). */
private val NoTrim = androidx.compose.ui.text.style.LineHeightStyle(
    androidx.compose.ui.text.style.LineHeightStyle.Alignment.Center,
    androidx.compose.ui.text.style.LineHeightStyle.Trim.None,
)

internal object IdentityText {
    /**
     * Page and card titles. [headingFont]: a big title (the account cards, Settings' own title on phones) is the app
     * title ([appTitle], headlineLarge on every width). Otherwise a page title in the interface font (Settings'
     * "Appearance", Groups, a workspace's General page; ui-settings.md §2.1.1 keeps them out of the heading font):
     * the headlineLarge size (headlineMedium on phones) at SemiBold. That one stays a hand-written style because M3
     * has no interface-font headline role; its size and line height still come from the type scale.
     */
    @Composable
    fun title(compact: Boolean, headingFont: Boolean = true): TextStyle {
        val typography = MaterialTheme.typography
        if (headingFont) return typography.appTitle
        val level = if (compact) typography.headlineMedium else typography.headlineLarge
        return TextStyle(fontSize = level.fontSize, lineHeight = level.lineHeight, letterSpacing = level.letterSpacing, fontWeight = FontWeight.Medium, lineHeightStyle = NoTrim).withThemeFontFamily()
    }

    /** The line under a title: 14/20, `onSurfaceVariant`. */
    @Composable
    fun line(): TextStyle = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, lineHeightStyle = NoTrim).withThemeFontFamily()

    /** Overlines and step labels: 12/16 medium. */
    @Composable
    fun overline(): TextStyle = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium, lineHeightStyle = NoTrim).withThemeFontFamily()

    /** Notes and group intros: 12/16. */
    @Composable
    fun note(): TextStyle = TextStyle(fontSize = 12.sp, lineHeight = 16.sp, lineHeightStyle = NoTrim).withThemeFontFamily()

    /** Group headers: 14/20 medium, `onSurfaceVariant`. */
    @Composable
    fun groupHeader(): TextStyle = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.Medium, lineHeightStyle = NoTrim).withThemeFontFamily()

    /** Row headline: 16/24. */
    @Composable
    fun headline(): TextStyle = TextStyle(fontSize = 16.sp, lineHeight = 24.sp, lineHeightStyle = NoTrim).withThemeFontFamily()

    /** Row supporting text: 14/20. */
    @Composable
    fun supporting(): TextStyle = TextStyle(fontSize = 14.sp, lineHeight = 20.sp, lineHeightStyle = NoTrim).withThemeFontFamily()

    /** The server's name in its identity: 22/28. */
    @Composable
    fun serverName(): TextStyle = TextStyle(fontSize = 22.sp, lineHeight = 28.sp, lineHeightStyle = NoTrim).withThemeFontFamily()
}

// ---------------------------------------------------------------------------------------------------------------
// Avatars.

/** A rounded-square avatar (servers, workspaces): [image] cropped square, or [initials] in `primaryContainer`. */
@Composable
internal fun SquareAvatar(
    initials: String,
    image: ImageBitmap?,
    size: Dp,
    corner: Dp,
    initialsSize: TextUnit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier
            .size(size)
            .clip(RoundedCornerShape(corner))
            .background(if (image != null) colors.surfaceContainerHighest else colors.primaryContainer),
    ) {
        if (image != null) {
            Image(image, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        } else {
            Text(
                text = initials,
                style = TextStyle(fontSize = initialsSize, lineHeight = initialsSize, fontWeight = FontWeight.SemiBold).withThemeFontFamily(),
                color = colors.onPrimaryContainer,
                maxLines = 1,
            )
        }
    }
}

/** Workspace avatar sizes (ui-app-identity.md "Shapes"): 32/10 header, 24/7 menus, 64/16 upload row, 48/14 preview. */
internal enum class WorkspaceAvatarSize(val size: Dp, val corner: Dp, val initials: TextUnit) {
    Menu(24.dp, 7.dp, 10.sp),
    Header(32.dp, 10.dp, 13.sp),
    Large(64.dp, 16.dp, 22.sp),
}

@Composable
internal fun WorkspaceAvatar(initials: String, image: ImageBitmap?, size: WorkspaceAvatarSize, modifier: Modifier = Modifier) =
    SquareAvatar(initials, image, size.size, size.corner, size.initials, modifier)

/** Server avatar sizes (ui-login.md "Server image"): 48/14 identity, 40/12 list rows, 64/16 upload row. */
internal enum class ServerAvatarSize(val size: Dp, val corner: Dp, val initials: TextUnit) {
    Row(40.dp, 12.dp, 16.sp),
    Identity(48.dp, 14.dp, 18.sp),
}

@Composable
internal fun ServerAvatar(initials: String, size: ServerAvatarSize = ServerAvatarSize.Identity, image: ImageBitmap? = null, modifier: Modifier = Modifier) =
    SquareAvatar(initials, image, size.size, size.corner, size.initials, modifier)

/** A person: a 40 dp circle with the first letter in `primaryContainer` (16 sp 600). */
@Composable
internal fun UserAvatar(
    initials: String,
    modifier: Modifier = Modifier,
    size: Dp = 40.dp,
    icon: ImageVector? = null,
    /** The letter's style at other sizes than 40 dp (Settings' 20 dp item and 64 dp account head). */
    initialsStyle: TextStyle? = null,
) {
    val colors = MaterialTheme.colorScheme
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier.size(size).clip(CircleShape).background(if (icon != null) colors.secondaryContainer else colors.primaryContainer),
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = colors.onSecondaryContainer, modifier = Modifier.size(20.dp))
        } else {
            Text(
                text = initials.take(1),
                style = initialsStyle ?: TextStyle(fontSize = 16.sp, lineHeight = 16.sp, fontWeight = FontWeight.SemiBold).withThemeFontFamily(),
                color = colors.onPrimaryContainer,
            )
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Connected groups (ui-admin.md "Connected list"): 16 dp outer corners, 4 dp inner, 2 dp gaps.

internal object SegmentMetrics {
    val OuterCorner = 16.dp
    val InnerCorner = 4.dp
    val HoverCorner = 12.dp
    val Gap = 2.dp
}

/** The shape of item [index] of [count] in a connected group. */
internal fun segmentShape(index: Int, count: Int, outer: Dp = SegmentMetrics.OuterCorner, inner: Dp = SegmentMetrics.InnerCorner): RoundedCornerShape {
    val top = if (index == 0) outer else inner
    val bottom = if (index == count - 1) outer else inner
    return RoundedCornerShape(topStart = top, topEnd = top, bottomEnd = bottom, bottomStart = bottom)
}

/** A connected group: [content] items with 2 dp gaps. */
@Composable
internal fun SegmentedGroup(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(SegmentMetrics.Gap), content = content)
}

/** A group header (14 sp medium, `onSurfaceVariant`, 16 dp start, 6 dp below) and its optional intro line. */
@Composable
internal fun GroupHeader(text: String, intro: String? = null, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 6.dp)) {
        Text(text, style = IdentityText.groupHeader(), color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (intro != null) Text(intro, style = IdentityText.note(), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

/** A note after a group (12/16, 8 dp below, 16 dp in). */
@Composable
internal fun GroupNote(text: String, modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Text(text, style = IdentityText.note(), color = color, modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = 8.dp))
}

/** One line below a group in `error`, with the error icon (ui-login.md errors). */
@Composable
internal fun GroupError(text: String, modifier: Modifier = Modifier) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(top = 8.dp).semantics { error(text) },
    ) {
        Icon(DatabaseSymbols.Error, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(8.dp))
        Text(text, style = IdentityText.note(), color = MaterialTheme.colorScheme.error)
    }
}

/**
 * [GroupError] with a text button at the end of the line (a full workspace's "Make room", ui-storage.md): the button is
 * vertically centred on the line, with equal space above and below it.
 */
@Composable
internal fun GroupErrorWithAction(text: String, actionLabel: String, onAction: () -> Unit, modifier: Modifier = Modifier) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp).padding(top = 4.dp).semantics { error(text) },
    ) {
        Icon(DatabaseSymbols.Error, contentDescription = null, tint = MaterialTheme.colorScheme.error, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(8.dp))
        Text(text, style = IdentityText.note(), color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
        androidx.compose.material3.TextButton(onClick = onAction, modifier = Modifier.testTag("icon-error-action")) { Text(actionLabel) }
    }
}

/**
 * A row of a connected group (ui-admin.md "Pane items"): min 56 dp (72 dp with a 40 dp leading element), 16 dp
 * padding, headline 16 sp and supporting 14 sp; whole row clickable when [onClick] is set. Hover rounds the corners to
 * 12 dp and shows the `onSurface` state layer at 8 %.
 */
@Composable
internal fun ConnectedRow(
    index: Int,
    count: Int,
    headline: String,
    modifier: Modifier = Modifier,
    supporting: String? = null,
    tone: Color = paneItemTone(),
    onClick: (() -> Unit)? = null,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
    headlineColor: Color = MaterialTheme.colorScheme.onSurface,
    /** The supporting line's maximum lines, ellipsized (the Export dialog's property names: one line). */
    supportingMaxLines: Int = Int.MAX_VALUE,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val pressed by interactionSource.collectIsPressedAsState()
    val focused by interactionSource.collectIsFocusedAsState()
    val active = onClick != null && (hovered || pressed || focused)
    val motion = MaterialTheme.motionScheme
    val outer = SegmentMetrics.OuterCorner
    val inner = SegmentMetrics.InnerCorner
    val topCorner by animateDpAsState(if (active) SegmentMetrics.HoverCorner else if (index == 0) outer else inner, motion.fastSpatialSpec())
    val bottomCorner by animateDpAsState(if (active) SegmentMetrics.HoverCorner else if (index == count - 1) outer else inner, motion.fastSpatialSpec())
    val shape = RoundedCornerShape(topStart = topCorner, topEnd = topCorner, bottomEnd = bottomCorner, bottomStart = bottomCorner)
    val layerAlpha by animateFloatAsState(
        when {
            onClick == null -> 0f
            pressed || focused -> 0.10f
            hovered -> 0.08f
            else -> 0f
        },
        motion.fastEffectsSpec(),
    )
    val stateLayer = MaterialTheme.colorScheme.onSurface.copy(alpha = layerAlpha)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = if (leading != null && supporting != null) 72.dp else 56.dp)
            .clip(shape)
            .background(tone)
            .background(stateLayer)
            .then(
                if (onClick != null) {
                    Modifier.hoverable(interactionSource).clickable(interactionSource, indication = null, role = Role.Button, onClick = onClick)
                } else {
                    Modifier
                },
            )
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        if (leading != null) {
            leading()
            Spacer(Modifier.width(16.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(headline, style = IdentityText.headline(), color = headlineColor)
            if (supporting != null) {
                Text(
                    supporting,
                    style = IdentityText.supporting(),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = supportingMaxLines,
                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                )
            }
        }
        if (trailing != null) {
            Spacer(Modifier.width(16.dp))
            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurfaceVariant) { trailing() }
        }
    }
}

/** A 40 dp circle with a 20 dp icon in `secondaryContainer`: the leading element of first-run and action rows. */
@Composable
internal fun RowIconCircle(icon: ImageVector) {
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.size(40.dp).clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer),
    ) {
        Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.size(20.dp))
    }
}

// ---------------------------------------------------------------------------------------------------------------
// The segmented field (ui-login.md "The field: an M3 filled text field shaped as a segment", indicator (a)).

/**
 * An M3 filled text field shaped as segment [index] of [count]: no indicator at rest, a 2 dp `primary` line along the
 * straight bottom edge on focus (inset by the bottom corner radius, growing from the centre), `error` at rest in the
 * error state. The [error] line sits inside the segment, under the input. Read-only fields draw the input in
 * `onSurfaceVariant` and have no hover.
 */
@Composable
internal fun SegmentedTextField(
    value: String,
    onValueChange: (String) -> Unit,
    label: String,
    index: Int,
    count: Int,
    modifier: Modifier = Modifier,
    placeholder: String? = null,
    error: String? = null,
    readOnly: Boolean = false,
    enabled: Boolean = true,
    keyboardType: KeyboardType = KeyboardType.Text,
    imeAction: ImeAction = ImeAction.Done,
    onSubmit: (() -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    /** Applied to the text field itself (focus requesters, focus listeners, test tags); [modifier] is the segment's. */
    fieldModifier: Modifier = Modifier,
    /** Masks the input (`PasswordVisualTransformation()` for passwords, e.g. a share link's password). */
    visualTransformation: VisualTransformation = VisualTransformation.None,
    /** A multi-line field ("What's new"): [minLines] rows growing to [maxLines]; 1 and 1 (the default) is single-line. */
    minLines: Int = 1,
    maxLines: Int = 1,
) {
    val singleLine = maxLines == 1
    val colors = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    val hovered by interactionSource.collectIsHoveredAsState()
    val motion = MaterialTheme.motionScheme
    val shape = segmentShape(index, count)
    val bottomCorner = if (index == count - 1) SegmentMetrics.OuterCorner else SegmentMetrics.InnerCorner
    val showsLine = error != null || (focused && !readOnly)
    val lineFraction by animateFloatAsState(if (showsLine) 1f else 0f, motion.fastSpatialSpec())
    val lineColor by animateColorAsState(if (error != null) colors.error else colors.primary, motion.fastEffectsSpec())
    val hoverAlpha by animateFloatAsState(if (hovered && !readOnly && enabled) 0.08f else 0f, motion.fastEffectsSpec())
    val textColor = if (readOnly) colors.onSurfaceVariant else colors.onSurface
    val textStyle = MaterialTheme.typography.bodyLarge.copy(color = textColor)
    val fieldColors = TextFieldDefaults.colors(
        focusedContainerColor = Color.Transparent,
        unfocusedContainerColor = Color.Transparent,
        disabledContainerColor = Color.Transparent,
        errorContainerColor = Color.Transparent,
        focusedIndicatorColor = Color.Transparent,
        unfocusedIndicatorColor = Color.Transparent,
        disabledIndicatorColor = Color.Transparent,
        errorIndicatorColor = Color.Transparent,
        focusedLabelColor = if (readOnly) colors.onSurfaceVariant else colors.primary,
        errorLabelColor = colors.error,
        errorTrailingIconColor = colors.error,
    )
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(colors.surfaceContainerHighest)
            .background(colors.onSurface.copy(alpha = hoverAlpha))
            .hoverable(interactionSource, enabled = !readOnly)
            .drawBehind {
                if (lineFraction > 0f) {
                    val thickness = 2.dp.toPx()
                    val inset = bottomCorner.toPx()
                    val fullLength = size.width - 2 * inset
                    val length = fullLength * lineFraction
                    val start = inset + (fullLength - length) / 2f
                    val y = size.height - thickness / 2f
                    drawLine(lineColor, Offset(start, y), Offset(start + length, y), strokeWidth = thickness)
                }
            },
    ) {
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            readOnly = readOnly,
            enabled = enabled,
            singleLine = singleLine,
            minLines = minLines,
            maxLines = maxLines,
            textStyle = textStyle,
            cursorBrush = SolidColor(if (error != null) colors.error else colors.primary),
            interactionSource = interactionSource,
            visualTransformation = visualTransformation,
            keyboardOptions = KeyboardOptions(keyboardType = keyboardType, imeAction = imeAction),
            keyboardActions = KeyboardActions(onDone = { onSubmit?.invoke() }, onGo = { onSubmit?.invoke() }),
            modifier = fieldModifier.fillMaxWidth().heightIn(min = if (error != null) 48.dp else 56.dp).semantics { if (error != null) error(error) },
            decorationBox = { innerTextField ->
                TextFieldDefaults.DecorationBox(
                    value = value,
                    innerTextField = innerTextField,
                    enabled = enabled,
                    singleLine = singleLine,
                    visualTransformation = visualTransformation,
                    interactionSource = interactionSource,
                    isError = error != null,
                    label = { Text(label) },
                    placeholder = placeholder?.let { text -> { Text(text, color = colors.onSurfaceVariant) } },
                    trailingIcon = when {
                        error != null -> {
                            { Icon(DatabaseSymbols.Error, contentDescription = null, tint = colors.error, modifier = Modifier.size(20.dp)) }
                        }
                        trailing != null -> trailing
                        else -> null
                    },
                    colors = fieldColors,
                    contentPadding = TextFieldDefaults.contentPaddingWithLabel(top = 8.dp, bottom = if (error != null) 4.dp else 8.dp),
                    container = {},
                )
            },
        )
        if (error != null) {
            Text(
                text = error,
                style = IdentityText.note(),
                color = colors.error,
                modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
            )
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------
// The server identity (ui-login.md "Left zone contents", ui-app-identity.md §4).

/** The plain server identity: 48 dp avatar, overline, name 22/28, host 14 sp, and a trailing Change. */
@Composable
internal fun ServerIdentity(
    overline: String,
    name: String,
    host: String,
    modifier: Modifier = Modifier,
    image: ImageBitmap? = null,
    onChange: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically, modifier = modifier.fillMaxWidth().testTag("server-identity")) {
        ServerAvatar(io.hiki.app.accounts.initialsOf(name), image = image)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(overline, style = IdentityText.overline(), color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(name, style = IdentityText.serverName(), color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(host, style = IdentityText.supporting(), color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (onChange != null) {
            TextButton(onClick = onChange, contentPadding = PaddingValues(horizontal = 12.dp)) { Text("Change") }
        }
    }
}

/**
 * The phone's server container (ui-login.md "Phone: the pinned bottom column"): one lone 88 dp segment,
 * `surfaceContainerLow`, 16 dp corners, 12 × 16 dp padding; with [onChange] the whole container is the Change row.
 */
@Composable
internal fun ServerContainer(
    overline: String,
    name: String,
    host: String,
    modifier: Modifier = Modifier,
    image: ImageBitmap? = null,
    onChange: (() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .height(88.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(colors.surfaceContainerLow)
            .then(if (onChange != null) Modifier.clickable(role = Role.Button, onClickLabel = "Change server", onClick = onChange) else Modifier)
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .testTag("server-container"),
    ) {
        ServerAvatar(io.hiki.app.accounts.initialsOf(name), image = image)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(overline, style = IdentityText.overline(), color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(name, style = IdentityText.serverName(), color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(host, style = IdentityText.supporting(), color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (onChange != null) Text("Change", style = MaterialTheme.typography.labelLarge, color = colors.primary)
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Banners (16 dp corners; errors in errorContainer, information in secondaryContainer).

internal enum class BannerTone { Error, Warning, Info }

@Composable
internal fun IdentityBanner(
    text: String,
    tone: BannerTone,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    actions: (@Composable RowScope.() -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    val (container, content) = when (tone) {
        BannerTone.Error -> colors.errorContainer to colors.onErrorContainer
        BannerTone.Warning -> colors.tertiaryContainer to colors.onTertiaryContainer
        BannerTone.Info -> colors.secondaryContainer to colors.onSecondaryContainer
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(container)
            .padding(start = 16.dp, end = if (actions != null) 8.dp else 16.dp, top = 8.dp, bottom = 8.dp)
            .heightIn(min = 40.dp)
            .semantics(mergeDescendants = false) { contentDescription = text },
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = content, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(12.dp))
        }
        Text(text, style = MaterialTheme.typography.bodyMedium, color = content, modifier = Modifier.weight(1f).padding(vertical = 4.dp))
        if (actions != null) {
            Spacer(Modifier.width(8.dp))
            CompositionLocalProvider(LocalContentColor provides content) { actions() }
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Motion: the search entrance (search_spec.md "Motion"; ui-login.md "Entrance of the right zone's items").

/**
 * The search-result entrance for item [index]: invisible until 120 ms + 30 ms × index, then fades in
 * (`fastEffectsSpec`) and scales from 0.88 with the origin at the top centre (`fastSpatialSpec`). Replays when [key]
 * changes. Nothing moves under reduced motion.
 */
@Composable
internal fun Modifier.searchEntrance(index: Int, key: Any?): Modifier {
    if (io.hiki.app.properties.LocalReducedMotion.current) return this
    val alpha = remember(key) { Animatable(0f) }
    val scale = remember(key) { Animatable(0.88f) }
    val motion = MaterialTheme.motionScheme
    val fadeSpec = motion.fastEffectsSpec<Float>()
    val scaleSpec = motion.fastSpatialSpec<Float>()
    LaunchedEffect(key) {
        delay(120L + 30L * index)
        launch { alpha.animateTo(1f, fadeSpec) }
        scale.animateTo(1f, scaleSpec)
    }
    return graphicsLayer {
        this.alpha = alpha.value
        scaleX = scale.value
        scaleY = scale.value
        transformOrigin = TransformOrigin(0.5f, 0f)
    }
}

/** Lays out [content] as one shape-clipped segment ([Shape]) of [tone], e.g. the account row in the card. */
@Composable
internal fun Segment(shape: Shape, tone: Color, modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier.fillMaxWidth().clip(shape).background(tone).padding(horizontal = 16.dp, vertical = 8.dp),
        content = content,
    )
}
