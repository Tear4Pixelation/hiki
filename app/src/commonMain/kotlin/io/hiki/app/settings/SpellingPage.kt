package io.hiki.app.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.hiki.app.icons.ShareSymbols
import io.hiki.app.identity.ConnectedRow
import io.hiki.app.identity.IdentityText
import io.hiki.app.identity.PageTitle
import io.hiki.app.identity.SegmentedGroup
import io.hiki.app.identity.SegmentedTextField
import io.hiki.app.identity.paneItemTone
import io.hiki.app.identity.segmentShape
import io.hiki.app.platform.primaryInputKind
import io.hiki.app.sharing.LinksSearchField
import io.hiki.app.sharing.ShareIconButton
import io.hiki.app.sidebar.InputKind
import io.hiki.app.spelling.PersonalDictionary
import io.hiki.app.spelling.SpellChecking
import io.hiki.app.spelling.SpellLanguage
import io.hiki.app.spelling.SpellLanguageState
import io.hiki.app.spelling.SpellLanguageUpdate
import io.hiki.app.spelling.spellDownloadSize
import io.hiki.app.spelling.spellLanguageNames
import io.hiki.app.theme.appTitle

// Settings → Spelling (docs/ui-spelling.md "Settings"): what is checked, in which languages, and the user's words.

@Composable
internal fun SpellingPage(checking: SpellChecking, preferences: EditorPreferences, compact: Boolean, hasKeyboardAutocorrect: Boolean = supportsAutocorrect()) {
    val settings by preferences.settings.collectAsState()
    PageTitle(title = "Spelling", subtitle = null, compact = compact)
    SectionGap()

    val checkingRows = if (hasKeyboardAutocorrect) 3 else 2
    SectionHeader("Checking", SectionNote.Device)
    SegmentedGroup {
        SwitchRow(SettingIds.SPELL_CHECK, 0, checkingRows, "Spelling", settings.spellCheck, preferences::setSpellCheck, testTag = "settings-spelling")
        SwitchRow(SettingIds.GRAMMAR_CHECK, 1, checkingRows, "Grammar", settings.grammarCheck, preferences::setGrammarCheck, testTag = "settings-grammar")
        if (hasKeyboardAutocorrect) KeyboardAutocorrectRow(preferences, settings, 2, checkingRows)
    }
    SectionGap()

    LanguagesSection(checking, preferences, settings, compact)
    SectionGap()

    WordsSection(checking.dictionary)

    val rules = checking.dictionary.entries.collectAsState().value.disabledRules
    if (rules.isNotEmpty()) {
        SectionGap()
        SectionHeader("Rules turned off", SectionNote.Account)
        SegmentedGroup {
            rules.forEachIndexed { i, rule ->
                TrailingRow(i, rules.size, rule.message, testTag = "settings-rule-${rule.rule}", endPadding = 8.dp) {
                    TextButton(onClick = { checking.dictionary.turnOnRule(rule.rule) }) { Text("Turn on") }
                }
            }
        }
    }
}

/** Editing → Typing's last row: the way to this page. */
@Composable
internal fun SpellingLinkRow(checking: SpellChecking, settings: EditorSettings, index: Int, count: Int, onOpen: () -> Unit) {
    val languages = languagesOf(checking)
    val supporting = when {
        !settings.spellCheck && !settings.grammarCheck -> "Off"
        languages.isEmpty() -> "No languages"
        else -> spellLanguageNames(languages)
    }
    TrailingRow(index, count, "Spelling", testTag = "settings-spelling-link", settingId = SettingIds.SPELLING_LINK, supporting = supporting, onClick = onOpen) {
        Icon(ShareSymbols.ChevronRight, contentDescription = null, modifier = Modifier.size(20.dp))
    }
}

/** What the keyboard corrects by itself while typing (Android, iOS). */
@Composable
internal fun KeyboardAutocorrectRow(preferences: EditorPreferences, settings: EditorSettings, index: Int, count: Int) {
    SwitchRow(SettingIds.KEYBOARD_AUTOCORRECT, index, count, "Keyboard autocorrect", settings.keyboardAutocorrect, preferences::setKeyboardAutocorrect, testTag = "settings-keyboard-autocorrect")
}

/** The user's languages, in their order. */
@Composable
private fun languagesOf(checking: SpellChecking): List<SpellLanguage> {
    val mine by checking.languages.mine.collectAsState()
    return mine.mapNotNull { code -> checking.engine.languages.firstOrNull { it.code == code } }
}

@Composable
private fun LanguagesSection(checking: SpellChecking, preferences: EditorPreferences, settings: EditorSettings, compact: Boolean) {
    val engine = checking.engine
    val languages = languagesOf(checking)
    val states by engine.states.collectAsState()
    val updates by engine.updates.collectAsState()
    val left = engine.languages - languages.toSet()
    var isAdding by remember { mutableStateOf(false) }

    val count = languages.size + (if (left.isEmpty()) 0 else 1) + 1
    SectionHeader("Languages", SectionNote.Account)
    SegmentedGroup {
        languages.forEachIndexed { i, language ->
            // A removed language's row must not hand its menu to the next one.
            androidx.compose.runtime.key(language.code) {
                LanguageRow(checking, language, states[language.code], updates[language.code], i, count, compact)
            }
        }
        if (left.isNotEmpty()) {
            TrailingRow(languages.size, count, "Add language", testTag = "settings-add-language", settingId = SettingIds.ADD_SPELL_LANGUAGE, onClick = { isAdding = true }) {
                Icon(ShareSymbols.Add, contentDescription = null, modifier = Modifier.size(20.dp))
            }
        }
        SwitchRow(
            SettingIds.DETECT_SPELL_LANGUAGES, count - 1, count, "Detect new languages", settings.detectSpellLanguages, preferences::setDetectSpellLanguages,
            testTag = "settings-detect-languages",
            supporting = if (engine.downloadsLanguages) "Asks before it downloads one" else "Adds a language when you write in it",
        )
    }
    if (isAdding) {
        AddLanguageDialog(
            languages = left,
            sizeOf = if (engine.downloadsLanguages) { language -> spellDownloadSize(engine.downloadBytes(listOf(language.code))) } else null,
            onAdd = { language ->
                isAdding = false
                checking.languages.add(language.code)
                if (engine.states.value[language.code] != SpellLanguageState.Ready) checking.languages.download(language.code)
            },
            onDismiss = { isAdding = false },
        )
    }
}

@Composable
private fun LanguageRow(
    checking: SpellChecking,
    language: SpellLanguage,
    state: SpellLanguageState?,
    update: SpellLanguageUpdate?,
    index: Int,
    count: Int,
    compact: Boolean,
) {
    val name = language.englishName
    val updateFraction = update?.fraction
    val fraction = (state as? SpellLanguageState.Downloading)?.fraction ?: updateFraction
    val isReady = state == SpellLanguageState.Ready
    val hasFailed = state is SpellLanguageState.Failed || (fraction == null && update?.hasFailed == true)
    val download = { checking.languages.download(language.code) }
    val button: (@Composable () -> Unit)? = when {
        fraction != null -> null
        hasFailed -> {
            { DownloadButton("Try again", null, "Try again to download $name", language.code, download) }
        }
        state is SpellLanguageState.NotDownloaded -> {
            { spellDownloadSize(state.downloadBytes).let { DownloadButton(it, ShareSymbols.Download, "Download $name, $it", language.code, download) } }
        }
        update != null -> {
            { spellDownloadSize(update.downloadBytes).let { DownloadButton("Update $it", null, "Update $name, $it", language.code, download) } }
        }
        else -> null
    }
    // On phones the variant and an update don't fit beside each other.
    val isButtonBelow = compact && isReady && button != null
    TrailingRow(
        index, count, name,
        testTag = "settings-language-${language.code}",
        supporting = when {
            fraction != null -> (if (updateFraction != null) "Updating" else "Downloading") + ", ${(fraction * 100).toInt()} %"
            hasFailed -> if (update != null) "The update failed" else "The download failed"
            state is SpellLanguageState.NotDownloaded -> "Not downloaded"
            else -> checking.engine.storedBytes(language.code)?.let(::spellDownloadSize)
        },
        supportingIsError = hasFailed,
        endPadding = 8.dp,
        // A button's touch target and the padding: the same height with and without one.
        minHeight = 64.dp,
        below = if (isButtonBelow) button else null,
    ) {
        if (isReady && language.variants.isNotEmpty()) VariantField(checking, language)
        if (fraction != null) {
            CircularProgressIndicator(
                progress = { fraction },
                strokeWidth = 2.5.dp,
                modifier = Modifier.size(20.dp).semantics { contentDescription = "Downloading $name" },
            )
        }
        if (!isButtonBelow) button?.invoke()
        ShareIconButton(
            ShareSymbols.Close, "Remove $name", { checking.languages.remove(language.code) },
            modifier = Modifier.testTag("settings-remove-language-${language.code}"), glyph = 20.dp,
        )
    }
}

/** A tonal button with [icon] after its text; [description] also names the language. */
@Composable
private fun DownloadButton(text: String, icon: ImageVector?, description: String, code: String, onClick: () -> Unit) {
    FilledTonalButton(
        onClick = onClick,
        contentPadding = PaddingValues(start = 16.dp, end = if (icon == null) 16.dp else 12.dp),
        modifier = Modifier.semantics { contentDescription = description }.testTag("settings-download-$code"),
    ) {
        Text(text, maxLines = 1)
        if (icon != null) Icon(icon, contentDescription = null, modifier = Modifier.padding(start = 8.dp).size(18.dp))
    }
}

@Composable
private fun VariantField(checking: SpellChecking, language: SpellLanguage) {
    val selected = checking.languages.variantOf(language.code) ?: return
    var open by remember { mutableStateOf(false) }
    MenuField(
        options = language.variants,
        selected = selected,
        label = { it.englishName },
        onSelect = { checking.languages.chooseVariant(language.code, it.code) },
        testTag = "settings-variant-${language.code}",
        open = open,
        onOpenChange = { open = it },
        modifier = Modifier
            .clip(CircleShape)
            .clickable(role = Role.DropdownList, onClickLabel = "Choose the variant of ${language.englishName}") { open = true }
            .testTag("settings-variant-${language.code}"),
    )
}

/** Input chips and the field "Add word"; Enter adds, also several words at once. */
@Composable
private fun WordsSection(dictionary: PersonalDictionary) {
    val words = dictionary.entries.collectAsState().value.words
    var newWord by remember { mutableStateOf("") }
    val count = if (words.isEmpty()) 1 else 2
    SectionHeader("Your words", SectionNote.Account)
    Box(Modifier.settingAnchor(SettingIds.SPELL_WORDS)) {
        SegmentedGroup {
            if (words.isNotEmpty()) {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth().clip(segmentShape(0, count)).background(paneItemTone()).padding(horizontal = 16.dp, vertical = 12.dp).testTag("settings-words"),
                ) {
                    words.forEach { word -> WordChip(word, onRemove = { dictionary.removeWord(word) }) }
                }
            }
            SegmentedTextField(
                value = newWord,
                onValueChange = { newWord = it },
                label = "Add word",
                index = count - 1,
                count = count,
                fieldModifier = Modifier.testTag("settings-add-word"),
                onSubmit = {
                    newWord.split(Regex("\\s+")).filter { it.isNotEmpty() }.forEach(dictionary::addWord)
                    newWord = ""
                },
            )
        }
    }
}

/** An M3 input chip: 32 dp, 8 dp corners, and a remove button. */
@Composable
private fun WordChip(word: String, onRemove: () -> Unit) {
    val shape = RoundedCornerShape(8.dp)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        modifier = Modifier.height(32.dp).clip(shape).border(1.dp, MaterialTheme.colorScheme.outlineVariant, shape).padding(start = 12.dp, end = 4.dp),
    ) {
        Text(word, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.size(24.dp).clip(CircleShape).clickable(role = Role.Button, onClick = onRemove),
        ) {
            Icon(ShareSymbols.Close, contentDescription = "Remove $word", tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
        }
    }
}

/** "Add language": [languages] with their own names, and on the web ([sizeOf]) what the download takes. */
@Composable
internal fun AddLanguageDialog(languages: List<SpellLanguage>, sizeOf: ((SpellLanguage) -> String)?, onAdd: (SpellLanguage) -> Unit, onDismiss: () -> Unit) {
    var query by remember { mutableStateOf("") }
    val found = remember(languages, query) {
        val words = searchWords(query)
        if (words.isEmpty()) languages else languages.filter { matchesSearch(words, listOf(it.englishName, it.name)) }
    }
    val searchFocus = remember { FocusRequester() }
    LaunchedEffect(Unit) { if (primaryInputKind() != InputKind.Touch) runCatching { searchFocus.requestFocus() } }
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(
            shape = MaterialTheme.shapes.extraLarge,
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            // The same height however many are found.
            modifier = Modifier.padding(24.dp).widthIn(max = 440.dp).fillMaxWidth().heightIn(max = 600.dp).fillMaxHeight()
                .semantics { paneTitle = "Add language" }.testTag("add-language-dialog"),
        ) {
            Column(Modifier.padding(top = 24.dp, bottom = 16.dp)) {
                Text("Add language", style = MaterialTheme.typography.appTitle, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.padding(horizontal = 24.dp))
                Spacer(Modifier.height(16.dp))
                Box(Modifier.padding(horizontal = 16.dp)) {
                    LinksSearchField(query, { query = it }, "Search", testTag = "add-language-search", fieldModifier = Modifier.focusRequester(searchFocus))
                }
                Spacer(Modifier.height(12.dp))
                Box(Modifier.weight(1f).padding(horizontal = 16.dp).clip(RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp))) {
                    if (found.isEmpty()) {
                        Text("No language found", style = IdentityText.supporting(), color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp))
                    }
                    LazyColumn(verticalArrangement = Arrangement.spacedBy(2.dp), modifier = Modifier.testTag("add-language-list")) {
                        itemsIndexed(found, key = { _, language -> language.code }) { i, language ->
                            ConnectedRow(
                                index = i,
                                count = found.size,
                                headline = language.englishName,
                                supporting = language.name.takeIf { it != language.englishName },
                                tone = MaterialTheme.colorScheme.surfaceContainerHighest,
                                onClick = { onAdd(language) },
                                trailing = sizeOf?.let { size -> { Text(size(language), style = IdentityText.supporting()) } },
                                modifier = Modifier.testTag("add-language-${language.code}"),
                            )
                        }
                    }
                }
                Row(Modifier.align(Alignment.End).padding(top = 8.dp, end = 16.dp)) {
                    TextButton(onClick = onDismiss) { Text("Cancel") }
                }
            }
        }
    }
}
