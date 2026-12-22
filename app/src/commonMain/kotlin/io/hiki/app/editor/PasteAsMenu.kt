package io.hiki.app.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import io.hiki.app.icons.EmbedSymbols

const val PASTE_AS_MENU_TAG = "paste-as-menu"
const val PASTE_AS_TEXT_TAG = "paste-as-text"
const val PASTE_AS_EMBED_TAG = "paste-as-embed"

/**
 * The inline "Paste as" menu right below blocks just pasted (docs/embeds.md §1.3, mockup Screen "Paste"), start-aligned
 * with them: **Text** (a copy, the default: Enter) and **Embed** (stays in sync with [sourceTitle]). It never takes focus:
 * the caret stays in the pasted text, the editor routes ↑/↓/Enter/Esc here, and typing closes it.
 */
@Composable
internal fun PasteAsMenu(sourceTitle: String, highlighted: Int, onText: () -> Unit, onEmbed: () -> Unit) {
    val gap = with(LocalDensity.current) { 4.dp.roundToPx() }
    val below = androidx.compose.runtime.remember(gap) {
        object : PopupPositionProvider {
            override fun calculatePosition(anchorBounds: IntRect, windowSize: IntSize, layoutDirection: LayoutDirection, popupContentSize: IntSize): IntOffset {
                val x = anchorBounds.left.coerceAtMost((windowSize.width - popupContentSize.width).coerceAtLeast(0))
                // Below the blocks; above them when the window ends first.
                val y = if (anchorBounds.bottom + gap + popupContentSize.height <= windowSize.height) anchorBounds.bottom + gap else anchorBounds.top - gap - popupContentSize.height
                return IntOffset(x, y.coerceAtLeast(0))
            }
        }
    }
    Popup(popupPositionProvider = below, properties = PopupProperties(focusable = false)) {
        Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            shadowElevation = 3.dp,
            modifier = Modifier.width(300.dp).testTag(PASTE_AS_MENU_TAG),
        ) {
            Column(Modifier.padding(vertical = 4.dp)) {
                Text(
                    "Paste as",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp),
                )
                Column(Modifier.padding(horizontal = 4.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    PasteAsItem(EmbedSymbols.ContentPaste, "Text", "A copy. Edits stay here.", selected = highlighted == 0, trailing = "Enter", tag = PASTE_AS_TEXT_TAG, onClick = onText)
                    PasteAsItem(EmbedSymbols.Stacks, "Embed", "Stays in sync with $sourceTitle", selected = highlighted == 1, trailing = null, tag = PASTE_AS_EMBED_TAG, onClick = onEmbed)
                }
            }
        }
    }
}

@Composable
private fun PasteAsItem(icon: ImageVector, title: String, supporting: String, selected: Boolean, trailing: String?, tag: String, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(if (selected) colors.secondaryContainer else colors.surfaceContainer)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .testTag(tag),
    ) {
        Icon(icon, contentDescription = null, tint = if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = if (selected) colors.onSecondaryContainer else colors.onSurface)
            Text(supporting, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, maxLines = 1)
        }
        if (trailing != null) {
            Spacer(Modifier.width(8.dp))
            Text(trailing, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant)
        }
    }
}
