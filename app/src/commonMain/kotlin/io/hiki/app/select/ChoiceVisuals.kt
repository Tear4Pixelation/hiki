package io.hiki.app.select

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hiki.app.icons.TypeSymbols
import io.hiki.core.model.SelectChoice

/** Sizes of ui-select.md "Values" and "Select menus". */
object SelectMetrics {
    val ChipHeight = 24.dp
    val ChipHeightLarge = 28.dp
    val ChipCorner = 8.dp
    val ChipPadding = 8.dp
    val ChipPaddingLarge = 10.dp
    val ChipGap = 4.dp

    /** The select menus' leading slot: a 20 dp icon slot, 8 dp, a 10 dp dot. */
    val MenuLeadingWidth = 20.dp
    val MenuIconSlot = 20.dp
    val MenuDot = 10.dp
    val MenuGap = 8.dp
}

/** Whether a stored icon is a Material Symbols name (else an emoji). Symbol names are ASCII only (properties.md §1.11). */
fun isSymbolIcon(icon: String): Boolean = icon.all { it in 'a'..'z' || it in '0'..'9' || it == '_' }

/** The vector of a symbol icon the app knows, or null (an unknown name shows nothing rather than a wrong glyph). */
fun symbolVector(icon: String): ImageVector? = TypeSymbols.byName(icon)

/** A choice's icon: an emoji at [emojiSize] or a symbol at [symbolSize] in the content colour. Nothing for none. */
@Composable
fun ChoiceIcon(icon: String?, emojiSize: TextUnit, symbolSize: Dp, tint: Color = LocalContentColor.current) {
    if (icon == null) return
    if (isSymbolIcon(icon)) {
        val vector = symbolVector(icon) ?: return
        Icon(vector, contentDescription = null, tint = tint, modifier = Modifier.size(symbolSize))
    } else {
        Text(icon, fontSize = emojiSize, lineHeight = emojiSize, maxLines = 1)
    }
}

/**
 * A value chip (ui-select.md "Values"): 24 dp (28 dp [large]), 8 dp corners, the choice's tonal pair, its icon 4 dp
 * before the label, Label Medium (14 sp when large), ellipsized.
 */
@Composable
fun ValueChip(choice: SelectChoice, modifier: Modifier = Modifier, large: Boolean = false, label: String = choice.label) {
    val tones = rememberChoiceTones(choice.color)
    val textStyle = if (large) MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium) else MaterialTheme.typography.labelMedium
    Row(
        modifier
            .height(if (large) SelectMetrics.ChipHeightLarge else SelectMetrics.ChipHeight)
            .background(tones.container, RoundedCornerShape(SelectMetrics.ChipCorner))
            .padding(horizontal = if (large) SelectMetrics.ChipPaddingLarge else SelectMetrics.ChipPadding),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(SelectMetrics.ChipGap),
    ) {
        ChoiceIcon(choice.icon, emojiSize = if (large) 16.sp else 14.sp, symbolSize = if (large) 18.dp else 16.dp, tint = tones.content)
        Text(label, style = textStyle, color = tones.content, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** The 10 dp dot of a choice's colour; "no colour" is a ring in the content colour at 60 %. */
@Composable
fun ChoiceDot(color: String?, size: Dp = SelectMetrics.MenuDot) {
    val tones = rememberChoiceTones(color)
    val modifier = Modifier.size(size)
    if (tones.neutral) {
        Box(modifier.border(1.5.dp, LocalContentColor.current.copy(alpha = 0.6f), CircleShape))
    } else {
        Box(modifier.background(tones.dot, CircleShape))
    }
}

/**
 * A select menu item's leading content (ui-select.md "Select menus"): the colour's dot, centred in the 20 dp leading
 * slot ([SelectMetrics.MenuLeadingWidth]). The choice's icon is trailing ([choiceMenuTrailing]), so a choice without
 * one leaves no gap and every label starts at the same edge.
 */
@Composable
fun ChoiceMenuLeading(choice: SelectChoice) {
    Box(Modifier.width(SelectMetrics.MenuLeadingWidth), contentAlignment = Alignment.Center) {
        ChoiceDot(choice.color)
    }
}

/** A select menu item's trailing content: the choice's icon (emoji 18 sp or symbol 20 dp); null without one. */
fun choiceMenuTrailing(choice: SelectChoice): (@Composable () -> Unit)? {
    val icon = choice.icon ?: return null
    return { ChoiceIcon(icon, emojiSize = 18.sp, symbolSize = 20.dp) }
}

/** Another item of a select menu ("Empty"): its icon in the same 20 dp slot, so labels line up. */
@Composable
fun SelectMenuIconLeading(icon: ImageVector) {
    Row(Modifier.width(SelectMetrics.MenuLeadingWidth), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(SelectMetrics.MenuIconSlot))
    }
}
