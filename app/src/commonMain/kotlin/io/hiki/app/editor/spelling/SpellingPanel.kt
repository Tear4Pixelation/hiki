package io.hiki.app.editor.spelling

import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import io.hiki.app.comments.SmallIconButton
import io.hiki.app.editor.isOnScreenKeyboardShown
import io.hiki.app.icons.CommentSymbols
import io.hiki.app.icons.DatabaseSymbols
import io.hiki.app.icons.FontSymbols
import io.hiki.app.icons.InboxSymbols
import io.hiki.app.icons.PublishSymbols
import io.hiki.app.icons.ShareSymbols
import io.hiki.app.spelling.PageSpellEntry
import io.hiki.app.spelling.SpellEngine
import io.hiki.app.spelling.SpellIssueKind
import io.hiki.app.spelling.SpellLanguage
import io.hiki.app.spelling.SpellLanguageState
import io.hiki.app.spelling.spellDownloadSize
import io.hiki.app.spelling.spellLanguageNames
import kotlin.math.roundToInt

/** The sidebar's sizes (docs/ui-spelling.md "Sidebar"). */
internal object SpellingPanelMetrics {
    val Width = 320.dp
    val Margin = 8.dp

    /** The page keeps at least this much beside a docked sidebar; narrower, the sidebar floats over it. */
    val InlineMinWidth = 640.dp + Width + Margin * 2

    /** The phone's sheet, of the content's height. */
    const val SHEET_HEIGHT_FRACTION = 0.46f
}

internal object SpellingPanelTestTags {
    const val PANEL = "spelling-panel"
    const val SHEET = "spelling-sheet"
    const val LIST = "spelling-list"
    const val DOWNLOAD = "spelling-download"

    fun row(word: String) = "spelling-row-$word"
    fun open(word: String) = "spelling-open-$word"
    fun take(word: String) = "spelling-take-$word"
}

/** The sidebar on wide windows: docked beside the page, or [isFloating] over it. */
@Composable
internal fun SpellingSidebar(spelling: PageSpelling, isFloating: Boolean, onClose: () -> Unit, onSettings: (() -> Unit)?, modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shadowElevation = if (isFloating) 6.dp else 0.dp,
        modifier = modifier.padding(SpellingPanelMetrics.Margin).width(SpellingPanelMetrics.Width).fillMaxHeight().testTag(SpellingPanelTestTags.PANEL),
    ) {
        SpellingPanelContent(spelling, onClose, onSettings)
    }
}

/**
 * The sidebar on phones: a sheet at the bottom without a scrim, so the text above stays visible and usable. A drag down
 * closes it, and so does the on-screen keyboard, which needs its place.
 */
@Composable
internal fun SpellingSheet(spelling: PageSpelling, height: Dp, onClose: (returnFocus: Boolean) -> Unit, onSettings: (() -> Unit)?, modifier: Modifier = Modifier) {
    DisposableEffect(spelling, height) {
        spelling.bottomClearance = height
        onDispose { spelling.bottomClearance = 0.dp }
    }
    // The keyboard may still be going away when the sheet opens: only one that opens again counts.
    val isKeyboardShown = isOnScreenKeyboardShown()
    val keyboard = remember { KeyboardMemory(isKeyboardShown) }
    LaunchedEffect(isKeyboardShown) { if (keyboard.hasOpened(isKeyboardShown)) onClose(false) }
    var dragged by remember { mutableFloatStateOf(0f) }
    val closeDistance = with(LocalDensity.current) { (height / 4).toPx() }
    Surface(
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shadowElevation = 1.dp,
        modifier = modifier.fillMaxWidth().height(height).offset { IntOffset(0, dragged.roundToInt()) }.testTag(SpellingPanelTestTags.SHEET),
    ) {
        Column(Modifier.fillMaxSize()) {
            Box(
                Modifier.fillMaxWidth().height(20.dp).draggable(
                    rememberDraggableState { delta -> dragged = (dragged + delta).coerceAtLeast(0f) },
                    Orientation.Vertical,
                    onDragStopped = { velocity ->
                        if (dragged > closeDistance || (velocity > closeDistance * 4 && dragged > 0f)) onClose(true) else dragged = 0f
                    },
                ),
                contentAlignment = Alignment.Center,
            ) {
                Box(Modifier.size(32.dp, 4.dp).clip(RoundedCornerShape(2.dp)).drawBehindColor(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.4f)))
            }
            SpellingPanelContent(spelling, { onClose(true) }, onSettings)
        }
    }
}

private fun Modifier.drawBehindColor(color: Color): Modifier = drawBehind { drawRect(color) }

private class KeyboardMemory(private var wasShown: Boolean) {
    fun hasOpened(isShown: Boolean): Boolean = (isShown && !wasShown).also { wasShown = isShown }
}

@Composable
private fun SpellingPanelContent(spelling: PageSpelling, onClose: () -> Unit, onSettings: (() -> Unit)?) {
    val session = spelling.session
    val entries by session.pageIssues.collectAsState()
    val isChecking by session.isChecking.collectAsState()
    val states by spelling.checking.engine.states.collectAsState()
    val mine by spelling.checking.languages.mine.collectAsState()
    val missing = remember(states, mine) { MissingLanguages.of(spelling.checking.engine, states, mine) }
    val listState = rememberLazyListState()
    val focus = remember { FocusRequester() }
    // The keys work at once: ↑/↓ and Enter.
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    val selectedIndex = entries.indexOfFirst { it.mistake == spelling.selected }
    LaunchedEffect(entries) {
        // Typed away or gone with its block: nothing is selected then, the page stays where it is.
        spelling.selected?.let { if (spelling.currentIssue(it) == null) spelling.selected = null }
    }
    LaunchedEffect(spelling.selected) {
        if (selectedIndex < 0) return@LaunchedEffect
        val item = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == selectedIndex }
        val isInView = item != null && item.offset >= 0 && item.offset + item.size <= listState.layoutInfo.viewportEndOffset
        if (!isInView) listState.scrollToItem(selectedIndex)
    }

    fun act(entry: PageSpellEntry, isDoneToo: (PageSpellEntry) -> Boolean, action: () -> Unit) {
        val next = nextAfter(entries, entry, isDoneToo)
        action()
        spelling.select(next)
        runCatching { focus.requestFocus() }
    }

    fun take(entry: PageSpellEntry, replacement: String) = act(entry, isDoneToo = { false }) { spelling.correct(entry.key, entry.issue, replacement) }
    Column(
        Modifier
            .fillMaxSize()
            .semantics { paneTitle = "Spelling" }
            .onKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onKeyEvent false
                when (event.key) {
                    Key.Escape -> onClose()
                    Key.DirectionDown -> if (entries.isNotEmpty()) spelling.select(entries[(selectedIndex + 1).coerceAtMost(entries.lastIndex)])
                    Key.DirectionUp -> if (entries.isNotEmpty()) spelling.select(entries[(selectedIndex - 1).coerceAtLeast(0)])
                    Key.Enter, Key.NumPadEnter -> entries.getOrNull(selectedIndex)?.let { entry -> entry.issue.replacements.firstOrNull()?.let { take(entry, it) } }
                    else -> return@onKeyEvent false
                }
                true
            }
            .focusRequester(focus)
            .focusable(),
    ) {
        Row(Modifier.fillMaxWidth().height(56.dp).padding(start = 20.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Spelling", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f).semantics { heading() })
            if (onSettings != null) SmallIconButton(DatabaseSymbols.Settings, "Spelling settings", size = 40.dp, onClick = onSettings)
            SmallIconButton(CommentSymbols.Close, "Close", size = 40.dp, onClick = onClose)
        }
        if (entries.isNotEmpty()) {
            LazyColumn(
                state = listState,
                contentPadding = PaddingValues(start = 8.dp, end = 8.dp, bottom = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
                modifier = Modifier.weight(1f, fill = false).fillMaxWidth().testTag(SpellingPanelTestTags.LIST),
            ) {
                itemsIndexed(entries, key = { _, entry -> entry.issue.id }) { index, entry ->
                    MistakeCard(
                        entry = entry,
                        isOpen = index == selectedIndex,
                        shape = cardShape(isFirst = index == 0, isLast = index == entries.lastIndex, isOpen = index == selectedIndex),
                        onOpen = {
                            spelling.select(entry)
                            runCatching { focus.requestFocus() }
                        },
                        onTake = { replacement -> take(entry, replacement) },
                        onAccept = { act(entry, isDoneToo = { it.isAcceptedWith(entry) }) { spelling.acceptForever(entry.issue) } },
                        onIgnore = { act(entry, isDoneToo = { it.isIgnoredWith(entry) }) { session.ignore(entry.issue) } },
                    )
                }
            }
        }
        when {
            missing != null -> DownloadNotice(spelling, missing)
            // While the page is still being checked nothing is claimed about it.
            entries.isEmpty() && !isChecking -> Notice(InboxSymbols.DoneAll) { Text("No mistakes", style = MaterialTheme.typography.bodyMedium) }
        }
    }
}

/** The mistake to go on with after [entry]: the next one that [isDoneToo] leaves, else the one before. */
internal fun nextAfter(entries: List<PageSpellEntry>, entry: PageSpellEntry, isDoneToo: (PageSpellEntry) -> Boolean): PageSpellEntry? {
    val index = entries.indexOfFirst { it.mistake == entry.mistake }
    if (index < 0) return entries.firstOrNull()
    return entries.drop(index + 1).firstOrNull { !isDoneToo(it) } ?: entries.take(index).lastOrNull { !isDoneToo(it) }
}

private fun PageSpellEntry.isAcceptedWith(other: PageSpellEntry): Boolean = when (other.issue.kind) {
    SpellIssueKind.Spelling -> issue.kind == SpellIssueKind.Spelling && issue.word.equals(other.issue.word, ignoreCase = true)
    SpellIssueKind.Grammar -> issue.rule == other.issue.rule
}

private fun PageSpellEntry.isIgnoredWith(other: PageSpellEntry): Boolean =
    issue.kind == other.issue.kind && issue.word.equals(other.issue.word, ignoreCase = true) && (issue.kind == SpellIssueKind.Spelling || issue.rule == other.issue.rule)

private fun cardShape(isFirst: Boolean, isLast: Boolean, isOpen: Boolean): RoundedCornerShape {
    val top = if (isFirst || isOpen) 12.dp else 4.dp
    val bottom = if (isLast || isOpen) 12.dp else 4.dp
    return RoundedCornerShape(topStart = top, topEnd = top, bottomStart = bottom, bottomEnd = bottom)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MistakeCard(
    entry: PageSpellEntry,
    isOpen: Boolean,
    shape: RoundedCornerShape,
    onOpen: () -> Unit,
    onTake: (String) -> Unit,
    onAccept: () -> Unit,
    onIgnore: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val issue = entry.issue
    val markColor = spellMarkColors().of(issue.kind)
    val first = issue.replacements.firstOrNull()
    if (!isOpen) {
        Surface(shape = shape, color = colors.surfaceContainer, contentColor = colors.onSurface, modifier = Modifier.fillMaxWidth()) {
            Row(
                Modifier
                    .clickable(role = Role.Button, onClickLabel = "Show corrections", onClick = onOpen)
                    .testTag(SpellingPanelTestTags.row(issue.word))
                    .heightIn(min = 48.dp)
                    .padding(start = 12.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    WrongText(issue.word, markColor, Modifier.weight(1f, fill = false))
                    if (first != null) {
                        Icon(FontSymbols.ArrowForward, contentDescription = "to", tint = colors.onSurfaceVariant, modifier = Modifier.size(16.dp))
                        Text(correctionLabel(first), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                    }
                }
                if (first != null) {
                    IconButton(onClick = { onTake(first) }, modifier = Modifier.size(40.dp).testTag(SpellingPanelTestTags.take(issue.word))) {
                        Icon(PublishSymbols.Check, contentDescription = "Correct “${issue.word}” to “$first”", tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
                    }
                }
            }
        }
        return
    }
    Surface(shape = shape, color = colors.surfaceContainerHighest, contentColor = colors.onSurface, modifier = Modifier.fillMaxWidth().testTag(SpellingPanelTestTags.open(issue.word))) {
        Column(Modifier.padding(start = 12.dp, end = 12.dp, top = 4.dp, bottom = 4.dp)) {
            Box(Modifier.heightIn(min = 40.dp), contentAlignment = Alignment.CenterStart) { WrongText(issue.word, markColor) }
            if (issue.message.isNotBlank() && issue.kind == SpellIssueKind.Grammar) {
                Text(issue.message, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, modifier = Modifier.padding(bottom = 8.dp))
            }
            if (issue.replacements.isEmpty()) {
                Text("No corrections", style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant, modifier = Modifier.padding(bottom = 4.dp))
            } else {
                // The chips are 32 dp high, 8 dp apart.
                CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(bottom = 4.dp)) {
                        issue.replacements.forEachIndexed { index, replacement ->
                            CorrectionChip(correctionLabel(replacement), isFirst = index == 0) { onTake(replacement) }
                        }
                    }
                }
            }
            Row(Modifier.offset(x = (-12).dp)) {
                CardButton(if (issue.kind == SpellIssueKind.Spelling) "Add to dictionary" else "Turn off rule", onAccept)
                CardButton("Ignore", onIgnore)
            }
        }
    }
}

@Composable
private fun CardButton(text: String, onClick: () -> Unit) {
    TextButton(onClick = onClick, modifier = Modifier.height(40.dp), contentPadding = PaddingValues(horizontal = 12.dp)) { Text(text, style = MaterialTheme.typography.labelLarge) }
}

@Composable
private fun CorrectionChip(text: String, isFirst: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(8.dp),
        color = if (isFirst) colors.secondaryContainer else colors.surfaceContainerLow,
        contentColor = if (isFirst) colors.onSecondaryContainer else colors.onSurface,
        modifier = Modifier.semantics { contentDescription = "Correct to $text" },
    ) {
        Box(Modifier.heightIn(min = 32.dp).padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
            Text(text, style = MaterialTheme.typography.labelLarge, modifier = Modifier.clearAndSetSemantics { })
        }
    }
}

/** The wrong text with its wavy line. */
@Composable
private fun WrongText(word: String, color: Color, modifier: Modifier = Modifier) {
    Text(
        word,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier.drawBehind { drawWave(color, 0f, size.width, size.height - 2.dp.toPx()) },
    )
}

// region Languages that are not downloaded (web)

/** The user's languages that can't be checked yet. */
internal class MissingLanguages(val languages: List<SpellLanguage>, val bytes: Long, val progress: Float?, val isFailed: Boolean) {
    companion object {
        fun of(engine: SpellEngine, states: Map<String, SpellLanguageState>, mine: List<String>): MissingLanguages? {
            val missing = mine.mapNotNull { code -> engine.languages.firstOrNull { it.code == code } }.filter { language -> states[language.code].let { it != null && it != SpellLanguageState.Ready } }
            if (missing.isEmpty()) return null
            val missingStates = missing.map { states.getValue(it.code) }
            val downloading = missingStates.filterIsInstance<SpellLanguageState.Downloading>()
            return MissingLanguages(missing, engine.downloadBytes(missing.map { it.code }), if (downloading.isEmpty()) null else downloading.map { it.fraction }.average().toFloat(), missingStates.any { it is SpellLanguageState.Failed })
        }
    }

    val names: String get() = spellLanguageNames(languages)
}

@Composable
private fun DownloadNotice(spelling: PageSpelling, missing: MissingLanguages) {
    val progress = missing.progress
    Notice(ShareSymbols.Download) {
        Text(
            when {
                progress != null -> "Downloading ${missing.names}…"
                missing.isFailed -> "${missing.names} couldn’t be downloaded"
                else -> "${missing.names} ${if (missing.languages.size > 1) "aren’t" else "isn’t"} downloaded"
            },
            style = MaterialTheme.typography.bodyMedium,
        )
        // The same place for the button and the progress: nothing moves.
        Box(Modifier.height(40.dp), contentAlignment = Alignment.Center) {
            if (progress != null) {
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.width(160.dp))
            } else {
                FilledTonalButton(
                    onClick = { missing.languages.forEach { spelling.checking.languages.download(it.code) } },
                    modifier = Modifier.testTag(SpellingPanelTestTags.DOWNLOAD),
                ) {
                    Text(if (missing.isFailed) "Try again" else "Download ${spellDownloadSize(missing.bytes)}")
                }
            }
        }
    }
}

// endregion

/** An icon with a text below it, in the middle of the sidebar. */
@Composable
private fun Notice(icon: ImageVector, content: @Composable () -> Unit) {
    CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides MaterialTheme.colorScheme.onSurfaceVariant) {
        Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(icon, contentDescription = null, modifier = Modifier.size(24.dp))
            content()
        }
    }
}
