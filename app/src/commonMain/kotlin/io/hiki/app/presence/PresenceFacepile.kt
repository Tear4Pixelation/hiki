package io.hiki.app.presence

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hiki.app.icons.ShareSymbols
import io.hiki.app.identity.isDarkScheme
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.sharing.ShareSwitch
import io.hiki.app.theme.withThemeFontFamily
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.app.ui.menu.HikiMenuColors
import io.hiki.app.ui.menu.HikiMenuDefaults
import io.hiki.app.ui.menu.HikiMenuPlacement
import io.hiki.app.ui.menu.HikiMenuScope

/*
 * The facepile (hiki/docs/ui-presence.md, alternative A, approved by the user 2026-11-18; reference
 * Protiki/presence/presence.html): in the content top bar before Share, 28 dp avatars overlapping by 6 dp in a 40 dp
 * button with equal 8 dp start and end insets (the user's fix); hover names a person, a click lists everyone (desktop:
 * the vibrant menu, end-aligned under the button; phone: a bottom sheet).
 */

/** The facepile's numbers (ui-presence.md, alternative A). */
object PresenceMetrics {
    val AvatarSize: Dp = 28.dp
    val Overlap: Dp = 6.dp
    val Ring: Dp = 2.dp
    val ButtonHeight: Dp = 40.dp
    val ButtonCorner: Dp = 20.dp

    /** The same at the start and the end (the user's review of 2026-11-18: was 12 / 6 in the mockup). */
    val HorizontalInset: Dp = 8.dp
    val GlyphSize: Dp = 20.dp
    val GlyphGap: Dp = 6.dp

    /** From the facepile to the next control (Share, or the sync icon). */
    val EndGap: Dp = 8.dp
    val MenuAvatarSize: Dp = 24.dp
    val SheetAvatarSize: Dp = 40.dp
    const val JOIN_MILLIS: Int = 250
}

/** Test tags of the facepile and its list. */
object PresenceTags {
    const val FACEPILE = "presence-facepile"
    const val OVERFLOW = "presence-overflow"
    const val SELF_HIDDEN = "presence-self-hidden"
    const val MENU = "presence-menu"
    const val SHEET = "presence-sheet"
    const val TOGGLE = "presence-toggle"

    fun avatar(index: Int): String = "presence-avatar-$index"

    /** RTC R4: a list row that goes to [viewerId]'s cursor. */
    fun goTo(viewerId: String): String = "presence-goto-$viewerId"
}

/**
 * The eight presence colours by `colorIndex` (fill to letter): tone 40 / 100 in light, 80 / 20 in dark. They stay
 * fixed under wallpaper colours: they tell people apart, they aren't the theme. Accent tones, not container tones
 * (2026-11-18 fix): tone 90 / 30 fills were ~1:1 against every M3 surface and container of the same tone (pink on the
 * vibrant `tertiaryContainer` menu vanished); tone 40 / 80 keep >= 3:1 (about 5:1) on all of them, wallpaper or not.
 */
object PresencePalette {
    private val light = listOf(
        0xFF6750A4 to 0xFFFFFFFF, 0xFF0B57D0 to 0xFFFFFFFF, 0xFF006A60 to 0xFFFFFFFF, 0xFF146C2E to 0xFFFFFFFF,
        0xFF735C00 to 0xFFFFFFFF, 0xFF8B5000 to 0xFFFFFFFF, 0xFFBA1A1A to 0xFFFFFFFF, 0xFF7D5260 to 0xFFFFFFFF,
    )
    private val dark = listOf(
        0xFFD0BCFF to 0xFF381E72, 0xFFA8C7FA to 0xFF062E6F, 0xFF80D5C8 to 0xFF003731, 0xFF6DD58C to 0xFF0A3818,
        0xFFE9C349 to 0xFF3C2F00, 0xFFFFB68B to 0xFF4F2500, 0xFFFFB4AB to 0xFF690005, 0xFFEFB8C8 to 0xFF492532,
    )

    fun colors(colorIndex: Int, darkTheme: Boolean): Pair<Color, Color> {
        val (container, content) = (if (darkTheme) dark else light)[colorIndex.mod(light.size)]
        return Color(container) to Color(content)
    }
}

/** Material's emphasized curve (the join's scale-in). */
private val EmphasizedEasing = CubicBezierEasing(0.2f, 0f, 0f, 1f)

/**
 * A person in presence: a circle with one letter on their presence colour; a link guest the grey
 * `onSurfaceVariant` circle with a `surface` letter (an anonymous one with the `person` glyph; >= 3:1 on every surface,
 * unlike the earlier `surfaceContainerHighest`). [ring] draws the 2 dp ring that keeps overlapping circles apart.
 */
@Composable
fun PresenceAvatar(person: FacepilePerson, size: Dp, modifier: Modifier = Modifier, ring: Color? = null) {
    val colorScheme = MaterialTheme.colorScheme
    val (container, content) = if (person.guest) {
        colorScheme.onSurfaceVariant to colorScheme.surface
    } else {
        PresencePalette.colors(person.colorIndex, isDarkScheme())
    }
    val fontSize = when {
        size >= 40.dp -> 16.sp
        size >= 28.dp -> 12.sp
        else -> 11.sp
    }
    val ringModifier = if (ring == null) {
        Modifier
    } else {
        Modifier.drawBehind { drawCircle(ring, radius = this.size.minDimension / 2 + PresenceMetrics.Ring.toPx()) }
    }
    Box(
        contentAlignment = Alignment.Center,
        modifier = modifier.size(size).then(ringModifier).clip(CircleShape).background(container),
    ) {
        if (person.anonymous) {
            val glyph = when {
                size >= 40.dp -> 24.dp
                size >= 28.dp -> 18.dp
                else -> 16.dp
            }
            Icon(ShareSymbols.Person, contentDescription = null, tint = content, modifier = Modifier.size(glyph))
        } else {
            Text(
                text = person.letter,
                style = TextStyle(fontSize = fontSize, lineHeight = fontSize, fontWeight = FontWeight.SemiBold).withThemeFontFamily(),
                color = content,
                maxLines = 1,
                modifier = Modifier.clearAndSetSemantics {},
            )
        }
    }
}

/**
 * The facepile for [model] (null: nothing at all). [compact] is the phone layout (the list as a bottom sheet). [showMe]
 * and [onShowMeChange] are "Show others when I'm on a page" (null for link guests: no setting row).
 */
@Composable
fun PresenceFacepile(
    model: FacepileModel?,
    compact: Boolean,
    showMe: Boolean,
    onShowMeChange: ((Boolean) -> Unit)?,
    modifier: Modifier = Modifier,
) {
    if (model == null) return
    var listOpen by remember { mutableStateOf(false) }
    Box(modifier.padding(end = PresenceMetrics.EndGap)) {
        FacepileButton(model, onClick = { listOpen = true })
        if (!compact) {
            PresenceMenu(model, listOpen, showMe, onShowMeChange, onDismiss = { listOpen = false })
        }
    }
    if (compact && listOpen) {
        PresenceSheet(model, showMe, onShowMeChange, onDismiss = { listOpen = false })
    }
}

/** The 40 dp button: avatars, "+N", the `visibility_off` glyph; one accessible label, avatars not separately focusable. */
@Composable
private fun FacepileButton(model: FacepileModel, onClick: () -> Unit) {
    val colorScheme = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val pressed by interactionSource.collectIsPressedAsState()
    val stateAlpha = when {
        pressed -> 0.10f
        hovered -> 0.08f
        else -> 0f
    }
    val ring = colorScheme.surface
    val reducedMotion = LocalReducedMotion.current
    // Only people who join after the facepile appeared scale in (not everyone on the first frame).
    val initialIds = remember { model.everyone.map { it.id }.toSet() }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .height(PresenceMetrics.ButtonHeight)
            .testTag(PresenceTags.FACEPILE)
            .clip(RoundedCornerShape(PresenceMetrics.ButtonCorner))
            .background(colorScheme.onSurface.copy(alpha = stateAlpha))
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .semantics(mergeDescendants = true) {
                contentDescription = model.label
                role = Role.Button
            }
            .padding(horizontal = PresenceMetrics.HorizontalInset),
    ) {
        model.shown.forEachIndexed { index, person ->
            key(person.id) {
                val scale = remember { Animatable(if (person.id in initialIds || reducedMotion) 1f else 0.4f) }
                LaunchedEffect(Unit) {
                    if (scale.value < 1f) scale.animateTo(1f, tween(PresenceMetrics.JOIN_MILLIS, easing = EmphasizedEasing))
                }
                // RTC R4: hovering a face spotlights that person's caret (ui-rtc-carets.md "The facepile links to carets").
                val faceHover = remember { MutableInteractionSource() }
                val faceHovered by faceHover.collectIsHoveredAsState()
                val pageCarets = LocalPageCarets.current
                LaunchedEffect(faceHovered, pageCarets) {
                    if (pageCarets == null) return@LaunchedEffect
                    if (faceHovered) {
                        pageCarets.hoveredViewer = person.id
                    } else if (pageCarets.hoveredViewer == person.id) {
                        pageCarets.hoveredViewer = null
                    }
                }
                PresenceTooltip(person.name, Modifier.overlapPrevious(index > 0).hoverable(faceHover)) {
                    PresenceAvatar(
                        person = person,
                        size = PresenceMetrics.AvatarSize,
                        ring = ring,
                        modifier = Modifier
                            .graphicsLayer {
                                scaleX = scale.value
                                scaleY = scale.value
                                alpha = scale.value.coerceIn(0f, 1f)
                            }
                            .testTag(PresenceTags.avatar(index)),
                    )
                }
            }
        }
        if (model.overflow > 0) {
            PresenceTooltip(model.overflowNames.joinToString(", "), Modifier.overlapPrevious(true)) {
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .size(PresenceMetrics.AvatarSize)
                        .drawBehind { drawCircle(ring, radius = size.minDimension / 2 + PresenceMetrics.Ring.toPx()) }
                        .clip(CircleShape)
                        .background(colorScheme.surfaceContainerHighest)
                        .testTag(PresenceTags.OVERFLOW),
                ) {
                    Text(
                        text = "+${model.overflow}",
                        style = TextStyle(fontSize = 12.sp, lineHeight = 12.sp, fontWeight = FontWeight.Medium).withThemeFontFamily(),
                        color = colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        modifier = Modifier.clearAndSetSemantics {},
                    )
                }
            }
        }
        if (model.selfHidden) {
            PresenceTooltip("Others don't see you or your cursor", Modifier.padding(start = PresenceMetrics.GlyphGap)) {
                Icon(
                    ShareSymbols.VisibilityOff,
                    contentDescription = null,
                    tint = colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(PresenceMetrics.GlyphSize).testTag(PresenceTags.SELF_HIDDEN),
                )
            }
        }
    }
}

/** Every circle after the first overlaps the one before by 6 dp (and is drawn over it, its ring keeping them apart). */
private fun Modifier.overlapPrevious(overlaps: Boolean): Modifier = if (!overlaps) {
    this
} else {
    layout { measurable, constraints ->
        val overlap = PresenceMetrics.Overlap.roundToPx()
        val placeable = measurable.measure(constraints)
        layout((placeable.width - overlap).coerceAtLeast(0), placeable.height) { placeable.place(-overlap, 0) }
    }
}

/** An M3 plain tooltip below its anchor (hover on desktop, long press on touch). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PresenceTooltip(text: String, modifier: Modifier, content: @Composable () -> Unit) {
    TooltipBox(
        positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Below),
        tooltip = { PlainTooltip { Text(text) } },
        state = rememberTooltipState(),
        modifier = modifier,
        content = content,
    )
}

/** The desktop list: the vibrant menu, end-aligned 4 dp under the button. */
@Composable
private fun PresenceMenu(model: FacepileModel, expanded: Boolean, showMe: Boolean, onShowMeChange: ((Boolean) -> Unit)?, onDismiss: () -> Unit) {
    val targets = presenceTargets(model)
    HikiMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        placement = HikiMenuPlacement.BelowEndWithGap,
        leadingSlotWidth = PresenceMetrics.MenuAvatarSize,
        modifier = Modifier.testTag(PresenceTags.MENU),
    ) { presenceGroups(model, targets, showMe, onShowMeChange, onDismiss) }
}

/** Where each person's cursor is, by person id (null: no caret on the page). */
@Composable
internal fun presenceTargets(model: FacepileModel): Map<String, CursorTarget?> =
    model.everyone.associate { person -> person.id to personCaret(person) }

/** Who is on the page and the "Show others" setting, as menu groups (the facepile's menu, the phone's ⋮). */
internal fun HikiMenuScope.presenceGroups(
    model: FacepileModel,
    targets: Map<String, CursorTarget?>,
    showMe: Boolean,
    onShowMeChange: ((Boolean) -> Unit)?,
    onDismiss: () -> Unit,
) {
    group(label = model.listLabel) {
        model.everyone.forEach { person ->
            val target = targets[person.id]
            if (target == null) {
                custom { colors -> PresenceMenuRow(person, colors) }
            } else {
                // RTC R4: a person with a caret is an action, "go to their cursor".
                item(
                    text = person.name,
                    supportingText = target.where,
                    leadingIcon = { PresenceAvatar(person, PresenceMetrics.MenuAvatarSize) },
                    onClick = {
                        onDismiss()
                        target.go()
                    },
                    modifier = Modifier.semantics { contentDescription = target.label }.testTag(PresenceTags.goTo(person.id)),
                )
            }
        }
    }
    group {
        if (onShowMeChange != null) {
            item(
                text = if (showMe) "They can see you're here" else "You're hidden",
                supportingText = if (showMe) "Show others when I'm on a page" else "Others don't see you or your cursor",
                leadingIcon = { Icon(if (showMe) ShareSymbols.Visibility else ShareSymbols.VisibilityOff, contentDescription = null, modifier = Modifier.size(HikiMenuDefaults.IconSize)) },
                onClick = {
                    onShowMeChange(!showMe)
                    onDismiss()
                },
                modifier = Modifier.testTag(PresenceTags.TOGGLE),
            )
        }
        custom { colors ->
            Text(
                text = if (LocalPageCarets.current != null) PRESENCE_MENU_NOTE else PRESENCE_NOTE,
                style = MaterialTheme.typography.bodySmall,
                color = colors.itemIcon,
                modifier = Modifier.padding(start = HikiMenuDefaults.ItemHorizontalPadding, end = HikiMenuDefaults.ItemHorizontalPadding, top = 6.dp, bottom = 8.dp),
            )
        }
    }
}

/** "Only people who can open this page see who's here." */
const val PRESENCE_NOTE = "Only people who can open this page see who's here."

/** The menu's note with carets (RTC R4, the approved reference): who's here and where they are. */
const val PRESENCE_MENU_NOTE = "Only people who can open this page see who's here and where they are."

/** The sheet's lede with carets (ui-rtc-carets.md "The list"). */
const val PRESENCE_SHEET_LEDE = "Tap someone to go to their cursor. Only people who can open this page see who's here."

/** A list row's way to a person's cursor (RTC R4): the subline, the accessible label, and the action. */
internal class CursorTarget(val where: String, val label: String, val go: () -> Unit)

/** [person]'s cursor if they have a caret on the page (null: a static row, "Viewing now"). */
@Composable
private fun personCaret(person: FacepilePerson): CursorTarget? {
    val pageCarets = LocalPageCarets.current ?: return null
    val shown = pageCarets.caretOf(person.id) ?: return null
    val where = whereText(shown.caret, pageCarets.places[person.id] ?: CaretPlace.Paragraph, person.guest, pageCarets.clock())
    val caretPerson = shown.person.copy(fullName = person.name)
    return CursorTarget(where, goToLabel(caretPerson, where)) { pageCarets.requestGoTo(person.id) }
}

/** A person in the menu: not an action (nothing to do with a person yet), laid out like a two-line menu item. */
@Composable
private fun PresenceMenuRow(person: FacepilePerson, colors: HikiMenuColors) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = HikiMenuDefaults.ItemHeight)
            .padding(horizontal = HikiMenuDefaults.ItemHorizontalPadding, vertical = HikiMenuDefaults.TwoLineItemVerticalPadding),
    ) {
        PresenceAvatar(person, PresenceMetrics.MenuAvatarSize)
        Spacer(Modifier.width(HikiMenuDefaults.IconLabelGap))
        Column(Modifier.weight(1f)) {
            Text(person.name, style = MaterialTheme.typography.bodyLarge, color = colors.itemText, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(person.subline, style = MaterialTheme.typography.bodySmall, color = colors.itemIcon, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/**
 * The phone list: a modal bottom sheet "On this page", the note as its lede, 56 dp rows with 40 dp avatars, and the
 * setting as a switch row at the bottom ("You still see them either way").
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun PresenceSheet(model: FacepileModel, showMe: Boolean, onShowMeChange: ((Boolean) -> Unit)?, onDismiss: () -> Unit) {
    val colorScheme = MaterialTheme.colorScheme
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        // Hidden first (the sheet animates up), then only fully expanded: no half-open state for a short list.
        sheetState = rememberBottomSheetState(SheetValue.Hidden, setOf(SheetValue.Hidden, SheetValue.Expanded)),
        containerColor = colorScheme.surfaceContainerLow,
        modifier = Modifier.semantics { paneTitle = "On this page" }.testTag(PresenceTags.SHEET),
    ) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding().padding(bottom = 16.dp)) {
            Text(
                "On this page",
                style = MaterialTheme.typography.titleLarge,
                color = colorScheme.onSurface,
                modifier = Modifier.padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 4.dp),
            )
            Text(
                if (LocalPageCarets.current != null) PRESENCE_SHEET_LEDE else PRESENCE_NOTE,
                style = MaterialTheme.typography.bodyMedium,
                color = colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 12.dp),
            )
            Column(Modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                model.everyone.forEachIndexed { index, person ->
                    val target = personCaret(person)
                    val rowAction = target?.let { cursor ->
                        Modifier
                            .clickable {
                                onDismiss()
                                cursor.go()
                            }
                            .semantics(mergeDescendants = true) {
                                contentDescription = cursor.label
                                role = Role.Button
                            }
                            .testTag(PresenceTags.goTo(person.id))
                    } ?: Modifier
                    SheetRow(first = index == 0, last = index == model.everyone.lastIndex, modifier = rowAction) {
                        PresenceAvatar(person, PresenceMetrics.SheetAvatarSize)
                        Column(Modifier.weight(1f)) {
                            Text(person.name, style = MaterialTheme.typography.bodyLarge, color = colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(target?.where ?: person.subline, style = MaterialTheme.typography.bodyMedium, color = colorScheme.onSurfaceVariant, maxLines = 1)
                        }
                    }
                }
            }
            if (onShowMeChange != null) {
                Box(Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp)) {
                    SheetRow(first = true, last = true) {
                        Column(Modifier.weight(1f)) {
                            Text("Show others when I'm on a page", style = MaterialTheme.typography.bodyLarge, color = colorScheme.onSurface)
                            Text("Includes your cursor. You still see theirs.", style = MaterialTheme.typography.bodyMedium, color = colorScheme.onSurfaceVariant)
                        }
                        ShareSwitch(checked = showMe, onCheckedChange = onShowMeChange, modifier = Modifier.testTag(PresenceTags.TOGGLE))
                    }
                }
            }
        }
    }
}

/** A row of the sheet's segmented list: `surfaceContainer`, 16 dp outer and 4 dp inner corners, 56 dp. */
@Composable
private fun SheetRow(first: Boolean, last: Boolean, modifier: Modifier = Modifier, content: @Composable androidx.compose.foundation.layout.RowScope.() -> Unit) {
    val outer = 16.dp
    val inner = 4.dp
    val shape = RoundedCornerShape(
        topStart = if (first) outer else inner,
        topEnd = if (first) outer else inner,
        bottomEnd = if (last) outer else inner,
        bottomStart = if (last) outer else inner,
    )
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(16.dp),
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 56.dp)
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainer)
            .then(modifier)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        content = content,
    )
}
