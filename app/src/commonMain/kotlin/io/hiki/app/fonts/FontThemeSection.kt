package io.hiki.app.fonts

import androidx.compose.animation.Crossfade
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hiki.app.icons.FontSymbols
import io.hiki.app.identity.ConnectedRow
import io.hiki.app.identity.IdentityText
import io.hiki.app.identity.RowIconCircle
import io.hiki.app.identity.SegmentedGroup
import io.hiki.app.identity.segmentShape
import io.hiki.app.settings.SettingIds
import io.hiki.app.settings.raisedPaneItemTone
import io.hiki.app.settings.settingAnchor

// Settings → Appearance → "Font theme" (ui-settings.md §2.1.1): the preview card, "Choose different theme" and
// "Create custom theme" ("Edit custom theme" once one exists). Both rows open dialogs (no chevrons).

/** The section after "Theme and colour"; its header notes that the theme follows the account. */
@Composable
internal fun FontThemeSection(dialogs: FontThemeDialogs) {
    val backend = dialogs.backend
    val current by backend.current.collectAsState()
    val custom = rememberCustomTheme(backend)
    // The section note (ui-settings-split.md §2.2): "On all your devices", or "On this computer" for a local workspace.
    io.hiki.app.settings.SectionHeader("Font theme", io.hiki.app.settings.SectionNote.Account)
    SegmentedGroup(Modifier.settingAnchor(SettingIds.FONT_THEME)) {
        FontThemePreview(current, index = 0, count = 3)
        val name = current.preset?.name ?: "Custom"
        ConnectedRow(
            1, 3, "Choose different theme",
            supporting = fontsLine(name, current.selection),
            leading = { RowIconCircle(FontSymbols.Style) },
            onClick = dialogs::chooseTheme,
            modifier = Modifier.testTag("settings-font-theme-choose"),
        )
        ConnectedRow(
            2, 3, if (custom != null) "Edit custom theme" else "Create custom theme",
            supporting = custom?.let { fontsLine(null, it) } ?: "Pick each font and its weights",
            leading = { RowIconCircle(FontSymbols.Tune) },
            onClick = { dialogs.customTheme() },
            modifier = Modifier.testTag("settings-font-theme-custom"),
        )
    }
}

/**
 * The preview card: Text size's preview segment (one tone up, 16 dp inset, centred) with the theme's name, "Reading
 * list" in the heading font at the page-title weight, and a body line with inline code. It cross-fades when the theme
 * changes; on the web, while an applied font is still loading, a ring and "Loading <font>…" show below.
 */
@Composable
private fun FontThemePreview(setting: FontThemeSetting, index: Int, count: Int) {
    val colors = MaterialTheme.colorScheme
    val loaded = rememberFacesLoaded(facesOf(setting.selection))
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier
            .fillMaxWidth()
            .clip(segmentShape(index, count))
            .background(raisedPaneItemTone())
            .padding(horizontal = 16.dp, vertical = 20.dp)
            .testTag("settings-font-theme-preview"),
    ) {
        Crossfade(setting, animationSpec = MaterialTheme.motionScheme.fastEffectsSpec(), label = "font-theme-preview") { shown ->
            val fonts = previewThemeFonts(shown.selection)
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                Text(
                    shown.preset?.name ?: "Custom",
                    style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp, lineHeight = 16.sp),
                    color = colors.onSurfaceVariant,
                    modifier = Modifier.testTag("settings-font-theme-name"),
                )
                Text(
                    "Reading list",
                    style = TextStyle(
                        fontFamily = fonts.heading,
                        fontWeight = FontWeight(fonts.weights.pageTitle),
                        fontSize = (28f * fonts.headingSizeScale).sp,
                        lineHeight = (28f * fonts.headingSizeScale * 1.25f).sp,
                    ),
                    color = colors.onSurface,
                )
                Text(
                    buildAnnotatedString {
                        append("Everything I want to read this winter, with notes as I go: ")
                        withStyle(SpanStyle(fontFamily = fonts.code, fontWeight = FontWeight(fonts.weights.code), fontSize = 14.sp, background = colors.surfaceContainerHighest)) {
                            append(" books.sortedBy { it.rating } ")
                        }
                    },
                    style = TextStyle(fontFamily = fonts.body, fontWeight = FontWeight(fonts.weights.body), fontSize = 16.sp, lineHeight = 24.sp),
                    color = colors.onSurface,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.widthIn(max = 560.dp),
                )
            }
        }
        if (!loaded) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(16.dp))
                Text("Loading ${setting.selection.heading.displayName}…", style = IdentityText.note(), color = colors.onSurfaceVariant)
            }
        }
    }
}

/**
 * Setup (ui-settings.md §2.1.1 "First-run setup"): opens "Pick a look" once the workspace is open and the account (or,
 * for local use, this device) hasn't chosen a font theme. [AccountFontThemeBackend.themeChoiceNeeded] turns true after
 * the account's first sync, so a second device of an account that has chosen never shows it.
 */
@Composable
fun FontThemeSetupTrigger(dialogs: FontThemeDialogs, workspaceKey: Any?, firstName: String?) {
    val backend = dialogs.backend
    val needed = (backend as? AccountFontThemeBackend)?.themeChoiceNeeded?.collectAsState()?.value ?: backend.needsThemeChoice()
    LaunchedEffect(workspaceKey, needed) {
        if (workspaceKey != null && needed && backend.needsThemeChoice()) dialogs.setup(firstName)
    }
}
