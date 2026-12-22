package io.hiki.app.settings

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.IdentitySymbols
import io.hiki.app.icons.TypeSymbols
import io.hiki.app.identity.IdentityText

// Section notes (ui-settings-split.md §2.2 "Which rows follow the account", decided ★ "Section notes"): every section of
// your Settings says at its end whether it follows the account or stays on this device, the pattern the Font theme
// section started.

/** What a section's trailing note says. */
internal enum class SectionNote {
    /** Follows the account: "On all your devices" (`cloud`); "On this computer" (`computer`) with a local workspace open. */
    Account,

    /** "Only on this device" (`devices`). */
    Device,

    /** Rows that open the account pages in the browser: "Opens in your browser" (`open_in_new`). */
    Browser,
}

/**
 * True while a local workspace ("On this computer", §2.4) is open: account-following preferences are stored on this
 * device, so [SectionNote.Account] reads "On this computer". Settings provides it.
 */
internal val LocalAccountPreferencesAreLocal = staticCompositionLocalOf { false }

/** The note's icon and text as it shows now. */
@Composable
internal fun SectionNote.iconAndText(): Pair<ImageVector, String> = when (this) {
    SectionNote.Account -> if (LocalAccountPreferencesAreLocal.current) {
        IdentitySymbols.Computer to "On this computer"
    } else {
        (TypeSymbols.byName("cloud") ?: IdentitySymbols.CloudDone) to "On all your devices"
    }
    SectionNote.Device -> (TypeSymbols.byName("devices") ?: IdentitySymbols.Computer) to "Only on this device"
    SectionNote.Browser -> io.hiki.app.icons.ShareSymbols.OpenInNew to "Opens in your browser"
}

/**
 * A section header (ui-settings.md §1 "Group header": 14/20 medium, `onSurfaceVariant`, 16 dp in, 6 dp below) with the
 * trailing [note]: a 14 dp icon and 12 sp text in `onSurfaceVariant`, on the header's end.
 */
@Composable
internal fun SectionHeader(text: String, note: SectionNote?, modifier: Modifier = Modifier) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 6.dp)) {
        Text(text, style = IdentityText.groupHeader(), color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f))
        if (note != null) {
            val (icon, label) = note.iconAndText()
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.testTag("settings-section-note")) {
                Icon(icon, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(14.dp))
                Spacer(Modifier.width(4.dp))
                Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
            }
        }
    }
}
