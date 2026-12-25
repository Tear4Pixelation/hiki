package io.hiki.app.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hiki.app.identity.PageTitle
import io.hiki.app.identity.SegmentedGroup
import io.hiki.app.identity.segmentShape
import io.hiki.app.theme.withThemeFontFamily
import io.hiki.app.ui.menu.HikiColorStyle
import io.hiki.app.spelling.currentSpellChecking
import io.hiki.app.ui.snackbar.LocalHikiSnackbars
import kotlinx.coroutines.launch

// Settings → Appearance and Editing (ui-settings.md §2.1, §2.3). Every control applies at once; the app reads the
// preference live (theme, colours and motion above the whole app, text size and page width around the page, the
// editor's settings in the editor).

/** Section spacing: 24 dp between sections. */
@Composable
internal fun SectionGap() = Spacer(Modifier.height(24.dp))

/**
 * The text size preview (ui-settings.md §2.1, the user's review 2026-11-17): a segment of its own above the size
 * buttons, one tone up from the rows ([raisedPaneItemTone]), the sample centred with a 16 dp inset all round.
 */
@Composable
internal fun TextSizePreview(textSize: TextSize, index: Int, count: Int) {
    val shape = segmentShape(index, count)
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("settings-text-size-preview-segment")
            .clip(shape)
            .background(raisedPaneItemTone())
            .padding(16.dp),
    ) {
        Text(
            "Pages look like this.",
            style = TextStyle(fontSize = 16.sp * textSize.scale, lineHeight = 24.sp * textSize.scale).withThemeFontFamily(),
            color = MaterialTheme.colorScheme.onSurface,
            textAlign = TextAlign.Center,
            modifier = Modifier.testTag("settings-text-size-preview"),
        )
    }
}

/**
 * The interface scale preview (ui-settings.md §2.1): the text size preview's segment (one tone up, 16 dp inset, centred)
 * with a sample of the chrome, an icon and a 14 sp label. The scale applies live to the whole app, this dialog included,
 * so the sample shows it as it is; Text size doesn't touch it (chrome).
 */
@Composable
internal fun InterfaceScalePreview(index: Int, count: Int) {
    val shape = segmentShape(index, count)
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("settings-interface-scale-preview-segment")
            .clip(shape)
            .background(raisedPaneItemTone())
            .padding(16.dp),
    ) {
        androidx.compose.foundation.layout.Row(verticalAlignment = Alignment.CenterVertically) {
            androidx.compose.material3.Icon(
                io.hiki.app.icons.MaterialSymbols.Palette, contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(24.dp),
            )
            Spacer(Modifier.width(12.dp))
            Text(
                "Menus and buttons look like this.",
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.testTag("settings-interface-scale-preview"),
            )
        }
    }
}

/**
 * Settings → Appearance (ui-settings-split.md §2.2): sections grouped so each holds one kind, with its note: Theme and
 * colour (device) · Font theme (account) · Text and layout (device) · Motion (device). [menuColors]: the Menu colours
 * row shows (two-pane windows, where the formatting bar and menus it colours are).
 */
@Composable
internal fun AppearancePage(preferences: DevicePreferences, menuColors: Boolean, compact: Boolean) {
    val theme by preferences.theme.collectAsState()
    val dynamicColor by preferences.dynamicColor.collectAsState()
    val textSize by preferences.textSize.collectAsState()
    val interfaceScale by preferences.interfaceScale.collectAsState()
    val motion by preferences.motion.collectAsState()
    val fontThemes = io.hiki.app.fonts.LocalFontThemeDialogs.current
    PageTitle(title = "Appearance", subtitle = "How Hiki looks.", compact = compact)
    SectionGap()

    SectionHeader("Theme and colour", SectionNote.Device)
    val hasDynamic = supportsDynamicColor()
    val colourRows = 1 + (if (hasDynamic) 1 else 0) + (if (menuColors) 1 else 0)
    var row = 0
    SegmentedGroup {
        ChoiceRow(SettingIds.THEME, row++, colourRows, "Theme", ThemeMode.entries, theme, { it.label }, preferences::setTheme, testTag = "settings-theme")
        if (hasDynamic) {
            SwitchRow(SettingIds.DYNAMIC_COLOR, row++, colourRows, "Wallpaper colours", dynamicColor, preferences::setDynamicColor, testTag = "settings-dynamic-color", supporting = "Use colours from your wallpaper")
        }
        if (menuColors) {
            // Once per device (ui-settings-split.md #3; it used to follow the open workspace).
            val colorStyle by preferences.colorStyle.collectAsState()
            ChoiceRow(
                SettingIds.MENU_COLORS, row++, colourRows, "Menu colours", HikiColorStyle.entries, colorStyle,
                { if (it == HikiColorStyle.Vibrant) "Vibrant" else "Standard" },
                preferences::setColorStyle,
                testTag = "settings-menu-colors",
                supporting = "Menus and the formatting bar",
            )
        }
    }
    SectionGap()

    // Font theme (ui-settings.md §2.1.1): the preview card and the two dialogs.
    if (fontThemes != null) {
        io.hiki.app.fonts.FontThemeSection(fontThemes)
        SectionGap()
    }

    SectionHeader("Text and layout", SectionNote.Device)
    SegmentedGroup {
        // The preview first (user, 2026-11-17): its own segment one tone up, 16 dp inset, the sample centred; then
        // the size buttons. "Pages look like this." at 16 sp × the scale (ui-settings.md §2.1).
        TextSizePreview(textSize, index = 0, count = 4)
        ChoiceRow(
            SettingIds.TEXT_SIZE, 1, 4, "Text size", TextSize.entries, textSize, { it.label }, preferences::setTextSize,
            testTag = "settings-text-size",
        )
        // Interface scale (the user's roadmap, 2026-11-25): the whole app's density, for screens whose reported density
        // is off. Nine steps, so a menu field (§1 "Menu field") with the same preview segment above it.
        InterfaceScalePreview(index = 2, count = 4)
        val isApple = androidx.compose.runtime.remember { io.hiki.app.platform.isApplePlatform() }
        MenuRow(
            SettingIds.INTERFACE_SCALE, 3, 4, "Interface scale", InterfaceScale.steps, interfaceScale,
            { percent -> if (percent == InterfaceScale.DEFAULT) "${InterfaceScale.label(percent)} · Default" else InterfaceScale.label(percent) },
            preferences::setInterfaceScale,
            testTag = "settings-interface-scale",
            supporting = when {
                !hasInterfaceScaleKeys() -> "Menus, the sidebar and pages"
                isApple -> "⌘= and ⌘− change it, ⌘0 resets it"
                else -> "Ctrl+= and Ctrl+− change it, Ctrl+0 resets it"
            },
            valueText = InterfaceScale.label(interfaceScale),
        )
    }
    SectionGap()

    SectionHeader("Motion", SectionNote.Device)
    SegmentedGroup {
        ChoiceRow(
            SettingIds.ANIMATIONS, 0, 1, "Animations", MotionPreference.entries, motion, { it.label }, preferences::setMotion,
            testTag = "settings-animations",
            supporting = when (motion) {
                MotionPreference.System -> "Follows this device's reduce-motion setting"
                MotionPreference.Reduced -> "Fades instead of movement"
                MotionPreference.Full -> "Every animation, whatever the device says"
            },
        )
    }
}

/**
 * Settings → Editing (ui-settings-split.md §2.2): Pages, Typing, Code blocks, Dates and times follow the account;
 * Spelling and Comments stay on this device. [inlineComments]: the device's Inline comments preference (the same one as
 * the comments sidebar's ⋮ menu), null where comments don't exist.
 */
@Composable
internal fun EditingPage(
    preferences: EditorPreferences,
    compact: Boolean,
    inlineComments: io.hiki.app.comments.InlineCommentsPreference? = null,
    onOpenSpelling: () -> Unit = {},
    hasKeyboardAutocorrect: Boolean = supportsAutocorrect(),
) {
    val settings by preferences.settings.collectAsState()
    val snackbars = LocalHikiSnackbars.current
    val scope = rememberCoroutineScope()
    PageTitle(title = "Editing", subtitle = "How pages behave while you write.", compact = compact)
    SectionGap()

    SectionHeader("Pages", SectionNote.Account)
    SegmentedGroup {
        ChoiceRow(SettingIds.PAGE_WIDTH, 0, 1, "Page width", PageWidth.entries, settings.pageWidth, { it.label }, preferences::setPageWidth, testTag = "settings-page-width")
    }
    SectionGap()

    val spelling = currentSpellChecking()
    val typingRows = if (spelling != null) 4 else 3
    SectionHeader("Typing", SectionNote.Account)
    SegmentedGroup {
        SwitchRow(
            SettingIds.SMART_QUOTES, 0, typingRows, "Smart quotes and dashes", settings.smartQuotes, preferences::setSmartQuotes,
            testTag = "settings-smart-quotes", supporting = "Turns \"…\" into “…” and -- into –",
        )
        SwitchRow(
            SettingIds.AUTO_PAIR, 1, typingRows, "Close brackets and quotes", settings.autoPair, preferences::setAutoPair,
            testTag = "settings-auto-pair", supporting = "Typing a closing ) or ** moves past the one already there",
        )
        SwitchRow(
            SettingIds.INLINE_MENUS, 2, typingRows, "Slash and link menus", settings.inlineMenus, preferences::setInlineMenus,
            testTag = "settings-inline-menus", supporting = "/ opens the block menu, [[ the page picker",
        )
        if (spelling != null) SpellingLinkRow(spelling, settings, 3, typingRows, onOpenSpelling)
    }
    SectionGap()

    SectionHeader("Code blocks", SectionNote.Account)
    SegmentedGroup {
        ChoiceRow(
            SettingIds.TAB_WIDTH, 0, 2, "Tab width", CodeTabWidth.entries, settings.codeTabWidth, { it.label },
            { width ->
                preferences.setCodeTabWidth(width)
                // Not visible until the next Tab in a code block: say it was kept (ui-settings.md §1 "Rows").
                scope.launch { snackbars?.show("Saved", actionLabel = null, duration = androidx.compose.material3.SnackbarDuration.Short) }
            },
            testTag = "settings-tab-width",
            supporting = "Spaces that Tab inserts",
        )
        SwitchRow(
            SettingIds.CODE_LIGATURES, 1, 2, "Ligatures", settings.codeLigatures, preferences::setCodeLigatures,
            testTag = "settings-code-ligatures", supporting = "Joins -> and != into one symbol",
        )
    }
    SectionGap()

    // Dates and times (approved 2026-11-17): every date and time the app writes ([HikiDateTime]); the menu shows each
    // format by today's date.
    SectionHeader("Dates and times", SectionNote.Account)
    val today = androidx.compose.runtime.remember { HikiDateTime.dayOf(kotlin.time.Clock.System.now().toEpochMilliseconds()) }
    fun dateLabel(format: DateFormat): String = if (format == DateFormat.System) "System (${format.example(today)})" else format.example(today)
    SegmentedGroup {
        MenuRow(
            SettingIds.DATE_FORMAT, 0, 2, "Date format", DateFormat.entries, settings.dateFormat, ::dateLabel, preferences::setDateFormat,
            testTag = "settings-date-format",
            valueText = settings.dateFormat.example(today),
        )
        ChoiceRow(
            SettingIds.TIME_FORMAT, 1, 2, "Time format", TimeFormat.entries, settings.timeFormat, { it.label }, preferences::setTimeFormat,
            testTag = "settings-time-format",
        )
    }
    // Without Hiki's own checker; else it is on the Spelling page.
    if (spelling == null && hasKeyboardAutocorrect) {
        SectionGap()
        SectionHeader("Keyboard", SectionNote.Device)
        SegmentedGroup { KeyboardAutocorrectRow(preferences, settings, 0, 1) }
    }

    if (inlineComments != null) {
        SectionGap()
        // ui-settings-split.md #18: the comments sidebar's ⋮ choice, here too.
        SectionHeader("Comments", SectionNote.Device)
        val inline by inlineComments.inline.collectAsState()
        SegmentedGroup {
            ChoiceRow(
                SettingIds.INLINE_COMMENTS, 0, 1, "Inline comments", io.hiki.app.comments.InlineComments.entries, inline, { it.label }, inlineComments::setInline,
                testTag = "settings-inline-comments",
            )
        }
    }
}
