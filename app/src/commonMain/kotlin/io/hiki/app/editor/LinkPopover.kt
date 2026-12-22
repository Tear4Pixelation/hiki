package io.hiki.app.editor

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.text.input.setTextAndPlaceCursorAtEnd
import androidx.compose.foundation.text.input.setTextAndSelectAll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.PointerType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.EditorSymbols
import io.hiki.app.icons.SearchSymbols
import io.hiki.app.icons.ShareSymbols
import io.hiki.app.links.LocalFaviconImages
import io.hiki.app.platform.writeClipboardText
import io.hiki.app.settings.LocalDevicePreferences
import io.hiki.app.ui.menu.HikiMenuContent
import io.hiki.app.ui.snackbar.LocalHikiSnackbars
import io.hiki.core.model.PageId
import kotlinx.coroutines.launch

/*
 * The link popover (approved mockup Protiki/links/links.html, "Editor directly"): a click on a link opens it straight
 * into editing, like the formula chip popover's surface (surfaceContainerHigh, 20 dp, level 3, 460 dp) under the link;
 * a bottom sheet on phones. "Links to" searches pages or takes a URL, "Text" is the link's text (typed back to the
 * title: a default link again). Copy link, Remove link, Open (Text buttons), Done (FilledTonal). Esc closes without
 * saving (one press); a click outside saves, like the formula popover.
 */

internal const val LINK_POPOVER_TAG = "link-popover"
internal const val LINK_TARGET_FIELD_TAG = "link-popover-target"
internal const val LINK_TEXT_FIELD_TAG = "link-popover-text"
internal const val LINK_DONE_TAG = "link-popover-done"
internal const val LINK_REMOVE_TAG = "link-popover-remove"
internal const val LINK_OPEN_TAG = "link-popover-open"
internal const val LINK_COPY_TAG = "link-popover-copy"
internal const val LINK_RESTORE_TAG = "link-popover-restore"
internal const val LINK_CHOOSE_TAG = "link-popover-choose"

/** Where a link being edited points: a page or a web address. */
private sealed interface LinkTarget {
    data class Page(val id: PageId) : LinkTarget

    data class Web(val url: String) : LinkTarget
}

/** Narrower than this, the popover is a bottom sheet (phones). */
private val SheetBelowWidth = 600.dp

/** The popover of [editor]'s open link, anchored under the link ([linkAnchor]); nothing when none is open. */
@Composable
internal fun LinkPopoverOverlay(
    editor: PageEditorState,
    geometry: EditorGeometry,
    box: LayoutCoordinates?,
    pages: List<LinkablePage>,
    onOpenPage: (PageId) -> Unit,
) {
    val open = editor.openLink ?: return
    val anchor = linkAnchor(geometry, box, open) ?: caretAnchor(geometry, box, open.blockId, open.link.raw.end) ?: IntRect.Zero
    val windowWidth = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() }
    val asSheet = windowWidth > 0.dp && windowWidth < SheetBelowWidth
    LinkPopover(editor, open, anchor, pages, onOpenPage, asSheet)
}

/** The last box of [open]'s link in [box] coordinates (the mockup places the popover under the link's last line). */
internal fun linkAnchor(geometry: EditorGeometry, box: LayoutCoordinates?, open: PageEditorState.OpenLink): IntRect? {
    val container = box?.takeIf { it.isAttached } ?: return null
    val entry = geometry.find(open.blockId) ?: return null
    val layout = entry.layout ?: return null
    val text = entry.text?.takeIf { it.isAttached } ?: return null
    val placed = entry.shown.links.firstOrNull { it.link.raw == open.link.raw } ?: entry.shown.links.firstOrNull { it.link.raw.start == open.link.raw.start } ?: return null
    val rect = linkBoxes(layout, placed).lastOrNull() ?: return null
    val origin = container.localPositionOf(text, Offset.Zero)
    return IntRect((rect.left + origin.x).toInt(), (rect.top + origin.y).toInt(), (rect.right + origin.x).toInt(), (rect.bottom + origin.y).toInt())
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LinkPopover(
    editor: PageEditorState,
    open: PageEditorState.OpenLink,
    anchor: IntRect,
    pages: List<LinkablePage>,
    onOpenPage: (PageId) -> Unit,
    asSheet: Boolean,
) {
    val link = open.link
    val titleOf = editor::linkTitle
    val initialTarget: LinkTarget = link.page?.let { LinkTarget.Page(it) } ?: LinkTarget.Web(link.openUrl ?: link.url.orEmpty())
    var target by remember(open) { mutableStateOf(initialTarget) }
    // Null: the field shows the target; text: the person is searching (or typing a URL).
    var query by remember(open) { mutableStateOf<String?>(null) }
    var highlighted by remember(open) { mutableStateOf(0) }
    var targetFocused by remember(open) { mutableStateOf(false) }
    var lastPointer by remember { mutableStateOf<PointerType?>(null) }
    val trash = LocalLinkTrash.current
    val snackbars = LocalHikiSnackbars.current
    val clipboard = LocalClipboard.current
    val uriHandler = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    val preferences = LocalDevicePreferences.current
    val isApple = remember { io.hiki.app.platform.isApplePlatform() }

    fun defaultText(of: LinkTarget): String = when (of) {
        is LinkTarget.Page -> titleOf(of.id)?.ifBlank { "Untitled" } ?: if (of.id == link.page) link.label else ""
        is LinkTarget.Web -> EditorLinks.displayUrl(of.url)
    }
    val initialText = EditorLinks.shownText(link, titleOf)
    val textState = rememberTextFieldState(initialText)
    val targetState = rememberTextFieldState()
    val isBroken = (target as? LinkTarget.Page)?.let { titleOf(it.id) == null } ?: false
    val isTrashed = (target as? LinkTarget.Page)?.let { trash?.trashedTitles?.containsKey(it.id) } ?: false

    fun targetShown(): String = when (val current = target) {
        is LinkTarget.Page -> titleOf(current.id)?.ifBlank { "Untitled" } ?: link.label
        is LinkTarget.Web -> current.url
    }
    LaunchedEffect(open, target, query == null) {
        if (query == null) targetState.setTextAndPlaceCursorAtEnd(targetShown())
    }
    LaunchedEffect(targetState) {
        snapshotFlow { targetState.text.toString() }.collect { typed ->
            if (typed != targetShown() || query != null) {
                if (targetFocused) {
                    query = typed
                    highlighted = 0
                }
            }
        }
    }
    val follows = textState.text.toString().let { it.isBlank() || it.trim() == defaultText(target) }

    val urlInQuery = query?.let(EditorLinks::urlOf)
    val suggestions: List<Pair<LinkTarget, LinkablePage?>> = run {
        val currentQuery = query ?: return@run emptyList()
        buildList {
            if (urlInQuery != null) add(LinkTarget.Web(urlInQuery) to null)
            filterPages(pages.filter { it.id != editor.pageId }, currentQuery).take(6).forEach { page -> add(LinkTarget.Page(page.id) to page) }
        }
    }

    fun choose(choice: LinkTarget) {
        val wasFollowing = follows
        target = choice
        query = null
        if (wasFollowing) textState.setTextAndPlaceCursorAtEnd(defaultText(choice))
    }

    fun done() {
        val chosen = urlInQuery?.let { LinkTarget.Web(it) } ?: target
        val entered = textState.text.toString()
        when (chosen) {
            is LinkTarget.Page -> editor.submitLinkEdit(entered, page = chosen.id)
            is LinkTarget.Web -> editor.submitLinkEdit(entered, url = chosen.url)
        }
    }

    fun openTarget() {
        val current = target
        editor.closeLinkPopover()
        when (current) {
            is LinkTarget.Page -> onOpenPage(current.id)
            // A route to a place on a page (a block's Copy link) opens in the app.
            is LinkTarget.Web -> PageRoutes.parse(current.url)?.let { route -> PageRoutes.open(route, onOpenPage) } ?: runCatching { uriHandler.openUri(current.url) }
        }
        // The Ctrl/Cmd+click tip: at most once per session, never on touch, "Don't show again" for good.
        val tips = LinkTips.forDevice(preferences)
        if (lastPointer != PointerType.Touch && !asSheet && tips.takeOpenTip()) {
            snackbars?.post(LinkTips.tip(isApple), LinkTips.HIDE_ACTION) { tips.hide() }
        }
    }

    fun copyLink() {
        // A page link copies its Markdown (`[Title](hiki:page/<id>)`), as Done would write it: it pastes back into Hiki
        // as a link, and plain-text consumers get readable Markdown instead of a bare `hiki:` address (docs/links.md).
        val address = when (val current = target) {
            is LinkTarget.Page -> {
                val fallback = if (current.id == link.page) link.label else ""
                EditorLinks.copiedPageLink(current.id, textState.text.toString(), titleOf(current.id), fallback)
            }
            is LinkTarget.Web -> current.url
        }
        scope.launch {
            runCatching { writeClipboardText(clipboard, address) }
            snackbars?.show("Link copied", null)
        }
    }

    val targetFocus = remember { FocusRequester() }
    val textFocus = remember { FocusRequester() }
    LaunchedEffect(open) {
        textFocus.requestFocus()
        textState.setTextAndSelectAll(textState.text.toString())
    }

    val keys = Modifier.onPreviewKeyEvent { event ->
        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
        when (event.key) {
            // One press closes everything, without saving.
            Key.Escape -> { editor.closeLinkPopover(); true }
            Key.DirectionDown, Key.DirectionUp -> if (query != null && suggestions.isNotEmpty()) {
                val step = if (event.key == Key.DirectionDown) 1 else -1
                highlighted = (highlighted + step + suggestions.size) % suggestions.size
                true
            } else {
                false
            }
            Key.Enter, Key.NumPadEnter, Key.Tab -> when {
                query != null && suggestions.isNotEmpty() && (event.key != Key.Tab || targetFocused) -> {
                    choose(suggestions[highlighted.coerceIn(0, suggestions.size - 1)].first)
                    textFocus.requestFocus()
                    true
                }
                event.key == Key.Tab -> false
                else -> { done(); true }
            }
            else -> false
        }
    }
    val pointerKind = Modifier.pointerInput(Unit) {
        awaitPointerEventScope {
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Initial)
                if (event.type == PointerEventType.Press) lastPointer = event.changes.firstOrNull()?.type
            }
        }
    }

    val content: @Composable ColumnScope.() -> Unit = {
        val colors = MaterialTheme.colorScheme
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(if (isBroken) EditorSymbols.LinkOff else EditorSymbols.Link, contentDescription = null, tint = if (isBroken) colors.error else colors.primary, modifier = Modifier.size(20.dp))
            Text(
                if (target is LinkTarget.Page) "Page link" else "Web link",
                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                color = colors.onSurface,
            )
        }
        val favicons = LocalFaviconImages.current
        TextField(
            state = targetState,
            lineLimits = TextFieldLineLimits.SingleLine,
            label = { Text("Links to") },
            isError = isBroken && query == null,
            leadingIcon = {
                val current = target
                when {
                    query != null -> Icon(EditorSymbols.Search, contentDescription = null)
                    isBroken -> Icon(EditorSymbols.LinkOff, contentDescription = null, tint = colors.error)
                    current is LinkTarget.Page -> Icon(SearchSymbols.pageIcon(null, filled = false), contentDescription = null, tint = colors.primary)
                    current is LinkTarget.Web -> {
                        val favicon = favicons?.imageFor(current.url)
                        if (favicon != null) Icon(BitmapPainter(favicon), contentDescription = null, tint = androidx.compose.ui.graphics.Color.Unspecified, modifier = Modifier.size(20.dp))
                        else Icon(ShareSymbols.Public, contentDescription = null)
                    }
                }
            },
            trailingIcon = {
                IconButton(onClick = {
                    query = ""
                    targetFocus.requestFocus()
                }) { Icon(EditorSymbols.ArrowDropDown, contentDescription = "Choose a page") }
            },
            supportingText = {
                val support = when (val current = target) {
                    is LinkTarget.Page -> when {
                        !isBroken -> pages.firstOrNull { it.id == current.id }?.path?.takeIf { it.isNotEmpty() }?.let { "Page in " + it.joinToString(" / ") } ?: "Top-level page"
                        isTrashed -> "This page is in the trash. Choose another page or remove the link."
                        else -> "This page was deleted. Choose another page or remove the link."
                    }
                    is LinkTarget.Web -> "Web address"
                }
                Text(support)
            },
            colors = TextFieldDefaults.colors(focusedContainerColor = colors.surfaceContainerHighest, unfocusedContainerColor = colors.surfaceContainerHighest, errorContainerColor = colors.surfaceContainerHighest),
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 14.dp)
                .focusRequester(targetFocus)
                .onFocusChanged { state ->
                    targetFocused = state.isFocused
                    if (!state.isFocused && query != null && urlInQuery == null) query = null
                }
                .testTag(LINK_TARGET_FIELD_TAG),
        )
        if (query != null) {
            HikiMenuContent(arrowKeysMoveFocus = false, modifier = Modifier.fillMaxWidth().padding(top = 4.dp)) {
                group {
                    if (suggestions.isEmpty()) {
                        custom { menuColors ->
                            Text("No pages found", style = MaterialTheme.typography.bodyMedium, color = menuColors.itemIcon, modifier = Modifier.padding(horizontal = 12.dp, vertical = 14.dp))
                        }
                    }
                    suggestions.forEachIndexed { index, (choice, page) ->
                        when (choice) {
                            is LinkTarget.Web -> item(
                                text = "Web address",
                                supportingText = choice.url,
                                leadingIcon = menuIcon(ShareSymbols.Public),
                                selected = index == highlighted,
                                onClick = { choose(choice); textFocus.requestFocus() },
                            )
                            is LinkTarget.Page -> item(
                                text = page?.title?.ifBlank { "Untitled" } ?: "",
                                supportingText = page?.path?.takeIf { it.isNotEmpty() }?.joinToString(" / "),
                                leadingIcon = menuIcon(EditorSymbols.Description),
                                selected = index == highlighted,
                                onClick = { choose(choice); textFocus.requestFocus() },
                            )
                        }
                    }
                }
            }
        }
        TextField(
            state = textState,
            lineLimits = TextFieldLineLimits.SingleLine,
            label = { Text("Text") },
            trailingIcon = if (follows) null else {
                {
                    IconButton(onClick = { textState.setTextAndPlaceCursorAtEnd(defaultText(target)) }) {
                        Icon(ShareSymbols.RestartAlt, contentDescription = if (target is LinkTarget.Page) "Use the page’s title" else "Show the web address")
                    }
                }
            },
            supportingText = {
                val page = target is LinkTarget.Page
                Text(
                    when {
                        follows && page -> "The page’s title. Follows the page when it is renamed."
                        follows -> "The web address. Type to show your own text."
                        page -> "Custom text. The page is called “${defaultText(target)}”."
                        else -> "Custom text."
                    },
                )
            },
            colors = TextFieldDefaults.colors(focusedContainerColor = colors.surfaceContainerHighest, unfocusedContainerColor = colors.surfaceContainerHighest),
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp).focusRequester(textFocus).testTag(LINK_TEXT_FIELD_TAG),
        )
        Row(
            Modifier.fillMaxWidth().padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.End),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isBroken) {
                TextButton(onClick = { query = ""; targetFocus.requestFocus() }, modifier = Modifier.testTag(LINK_CHOOSE_TAG)) { Text("Choose another page") }
            } else {
                TextButton(onClick = ::copyLink, modifier = Modifier.testTag(LINK_COPY_TAG)) { Text("Copy link") }
            }
            TextButton(onClick = editor::removeOpenLink, modifier = Modifier.testTag(LINK_REMOVE_TAG)) { Text("Remove link") }
            Spacer(Modifier.weight(1f))
            // Only when the viewer may restore it (the Trash dialog's and the server's check).
            val restorable = (target as? LinkTarget.Page)?.id?.takeIf { isTrashed && trash?.canRestore(it) == true }
            if (restorable != null && trash != null) {
                TextButton(onClick = { trash.restore(restorable) }, modifier = Modifier.testTag(LINK_RESTORE_TAG)) { Text("Restore page") }
            }
            if (!isBroken) TextButton(onClick = ::openTarget, modifier = Modifier.testTag(LINK_OPEN_TAG)) { Text("Open") }
            FilledTonalButton(onClick = ::done, modifier = Modifier.testTag(LINK_DONE_TAG)) { Text("Done") }
        }
    }

    if (asSheet) {
        ModalBottomSheet(onDismissRequest = ::done, containerColor = MaterialTheme.colorScheme.surfaceContainerLow) {
            Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp).then(keys).then(pointerKind).testTag(LINK_POPOVER_TAG), content = content)
        }
    } else {
        // A click outside saves (like the formula popover); Esc is handled above, before the popup's own dismissal.
        EditorPopover(anchor, 460.dp, LINK_POPOVER_TAG, onDismiss = ::done) {
            Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 14.dp, bottom = 8.dp).then(keys).then(pointerKind), content = content)
        }
    }
}
