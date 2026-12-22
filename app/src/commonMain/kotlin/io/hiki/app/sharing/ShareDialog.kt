package io.hiki.app.sharing

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import io.hiki.app.theme.appTitle
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.PageIcons
import io.hiki.app.icons.ShareSymbols
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.app.ui.snackbar.HikiSnackbarHost

/*
 * The page share dialog's frame (hiki/docs/ui-share.md §1.1, §1.1a, §1.2): the card of connected zones (split ≥ 882 dp,
 * stacked 600–881 dp), the full-screen dialog below 600 dp, the top zone, the People and Links zones fitted to the
 * window height, the link editor sliding in on the shared axis X, the small dialogs over it, and its snackbars.
 */

/**
 * The share dialog for [state]'s page over the whole window. [onClose] closes it (close button, Escape, the scrim).
 * [snackbars] is the dialog's own snackbar host (shown above its scrim). [onViewAsMenu] is unused by the caller and
 * kept for the type dialog's sibling API.
 */
@Composable
fun ShareDialog(state: ShareDialogState, onClose: () -> Unit, snackbars: SnackbarHostState, modifier: Modifier = Modifier) {
    // The reference's buttons are 40 dp (M3 would pad them to a 48 dp touch target and grow the zones).
    CompositionLocalProvider(androidx.compose.material3.LocalMinimumInteractiveComponentSize provides 0.dp) {
        ShareDialogBody(state, onClose, snackbars, modifier)
    }
}

@Composable
private fun ShareDialogBody(state: ShareDialogState, onClose: () -> Unit, snackbars: SnackbarHostState, modifier: Modifier) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    BoxWithConstraints(
        modifier
            .fillMaxSize()
            .focusRequester(focus)
            .focusable()
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown || event.key != Key.Escape) return@onPreviewKeyEvent false
                // Escape closes the topmost first: a small dialog, then the link editor (back), then the dialog.
                val publish = state.publish
                val publishShown = publish != null && state.tab == ShareTab.Publish
                when {
                    state.smallDialog != null -> state.closeSmallDialog()
                    publish?.dialog != null -> publish.closeDialog()
                    publishShown && publish.versionMenu != null -> publish.versionMenu = null
                    publishShown && publish.mode == PublishMode.Form && !publish.firstPublish -> publish.cancelForm()
                    state.linkEditor != null -> state.closeLinkEditor()
                    state.guestInvites.editor != null -> state.guestInvites.close()
                    state.agents.newAgent != null -> state.agents.closeNewAgent()
                    else -> onClose()
                }
                true
            }
            .testTag("share-dialog-host"),
    ) {
        val mode = shareLayoutMode(maxWidth)
        val compaction = topZoneCompaction(maxHeight)
        if (mode == ShareLayoutMode.Compact) {
            ShareEntryHost(loaded = state.load !is ShareLoad.Loading) {
                ShareZoneEntryScope(0) { CompactShareDialog(state, onClose, maxHeight) }
            }
        } else {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.32f))
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClose)
                    .testTag("share-scrim"),
            )
            // The zones and their rows enter one after another (ShareEntry.kt), not the card as one.
            ShareEntryHost(loaded = state.load !is ShareLoad.Loading) {
                ShareCard(
                    state = state,
                    mode = mode,
                    compaction = compaction,
                    windowWidth = maxWidth,
                    windowHeight = maxHeight,
                    onClose = onClose,
                    modifier = Modifier.align(Alignment.TopCenter).padding(top = shareCardTop(maxHeight)),
                )
            }
        }
        ShareSmallDialogHost(state)
        PublishDialogHost(state)
        HikiSnackbarHost(snackbars, modifier = Modifier.align(Alignment.BottomCenter))
    }
}

/** The card's zone shapes (§1.1 "Corners"). */
private object ZoneShapes {
    val top: Shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp, bottomEnd = 8.dp, bottomStart = 8.dp)
    val splitPeople: Shape = RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp, bottomEnd = 8.dp, bottomStart = 28.dp)
    val splitLinks: Shape = RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp, bottomEnd = 28.dp, bottomStart = 8.dp)
    val stackedBottom: Shape = RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp, bottomEnd = 28.dp, bottomStart = 28.dp)
}

/**
 * The card (§1.1a): as tall as its content, at most the window minus 40 dp at the top and bottom; the top zone keeps
 * its natural height (compacted on short windows) and the bottom row takes the rest, its zones always the same height.
 */
@Composable
private fun ShareCard(
    state: ShareDialogState,
    mode: ShareLayoutMode,
    compaction: TopZoneCompaction,
    windowWidth: Dp,
    windowHeight: Dp,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val width = shareCardWidth(windowWidth, mode)
    var topHeight by remember { mutableStateOf(0) }
    val peopleListSizes = rememberZoneSizes()
    val newAgentSizes = rememberZoneSizes()
    val linksSizes = rememberZoneSizes()
    val editorSizes = rememberZoneSizes()
    val readOnly = state.readOnly
    val editorOpen = state.linkEditor != null && !readOnly
    val linksZone = if (editorOpen) editorSizes else linksSizes
    // New agent (ui-agents.md §3) and Invite a guest (guest-accounts.md Q2) live in the People zone as the link editor
    // does in the Links zone.
    val guestInviteSizes = rememberZoneSizes()
    val peopleSizes = when {
        state.guestInvites.editor != null && state.pickerShown -> guestInviteSizes
        state.agents.newAgent != null && state.pickerShown -> newAgentSizes
        else -> peopleListSizes
    }
    // The Publish tab (docs/publish.md §1): its left zone (the site, or the form) and, split, its side.
    val publish = state.publish
    val publishStatusSizes = rememberZoneSizes()
    val publishFormSizes = rememberZoneSizes()
    val publishSideSizes = rememberZoneSizes()
    val publishLeft = if (publish?.mode == PublishMode.Form) publishFormSizes else publishStatusSizes
    val view = stackedView(state)
    val shown = when {
        publish != null && state.tab == ShareTab.Publish && mode == ShareLayoutMode.Split -> listOf(publishLeft, publishSideSizes)
        publish != null && state.tab == ShareTab.Publish -> listOf(publishLeft)
        mode == ShareLayoutMode.Split -> listOf(peopleSizes, linksZone)
        else -> listOf(if (view == ShareTab.Links) linksZone else peopleSizes)
    }
    val cap = with(density) { (windowHeight - shareCardTop(windowHeight) - ShareMetrics.WindowMargin).toPx() }
    val gap = with(density) { ShareMetrics.ZoneGap.toPx() }
    val natural = shown.maxOf { it.natural }.toFloat()
    val bottomTarget = minOf(natural, cap - topHeight - gap).coerceAtLeast(0f)
    val reducedMotion = LocalReducedMotion.current
    // Content-driven height (§1.1a): the zones lay out at their target height at once and the row's visible height
    // animates in the layout phase (`animateContentSize`, defaultSpatialSpec, as the spec says). An Animatable read in
    // composition recomposed without the web scheduling new frames, which left the card stuck mid-animation.
    val sizeSpec = MaterialTheme.motionScheme.defaultSpatialSpec<androidx.compose.ui.unit.IntSize>()
    val bottomHeight = with(density) { bottomTarget.toDp() }
    // Not while opening: the zones enter at their final height (ShareEntry.kt).
    val animatedSize = if (reducedMotion || !shareOpeningSettled()) Modifier else Modifier.animateContentSize(sizeSpec)
    Column(
        modifier
            .width(width)
            .pointerInput(Unit) { detectTapGestures { } }
            .semantics { paneTitle = "Share" }
            .testTag("share-card"),
        verticalArrangement = Arrangement.spacedBy(ShareMetrics.ZoneGap),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .shareZoneEntry(0)
                .shadow(3.dp, ZoneShapes.top)
                .clip(ZoneShapes.top)
                .background(ShareTones.topZone())
                .onSizeChanged { topHeight = it.height }
                .testTag("share-top-zone"),
        ) {
            ShareZoneEntryScope(0) { TopZone(state, mode, compaction, onClose) }
        }
        when (mode) {
            // Switching People and links | Publish never re-animates the card: the zones stay, their content cross-fades
            // on the zone's own tone, and the row's height animates (the user, 2026-11-27).
            ShareLayoutMode.Split -> Row(Modifier.fillMaxWidth().then(animatedSize).height(bottomHeight), horizontalArrangement = Arrangement.spacedBy(ShareMetrics.ZoneGap)) {
                val publishShown = publish != null && state.tab == ShareTab.Publish
                Box(Modifier.weight(1f).widthIn(min = ShareMetrics.PeopleMinWidth).fillMaxHeight().shareZoneEntry(1).shadow(3.dp, ZoneShapes.splitPeople).clip(ZoneShapes.splitPeople).background(ShareTones.zone())) {
                    ShareZoneEntryScope(1) {
                        TabCrossfade(publishShown, "share-split-left") { showsPublish ->
                            if (showsPublish && publish != null) PublishLeftZone(state, publish, bottomHeight, publishStatusSizes, publishFormSizes, compact = false, withSide = false)
                            else PeopleZone(state, bottomHeight, peopleListSizes, newAgentSizes, guestInviteSizes, compact = false)
                        }
                    }
                }
                Box(Modifier.width(ShareMetrics.LinksWidth).fillMaxHeight().shareZoneEntry(2).shadow(3.dp, ZoneShapes.splitLinks).clip(ZoneShapes.splitLinks).background(ShareTones.zone())) {
                    ShareZoneEntryScope(2) {
                        TabCrossfade(publishShown, "share-split-right") { showsPublish ->
                            if (showsPublish && publish != null) PublishSideZone(state, publish, bottomHeight, publishSideSizes)
                            else LinksZone(state, bottomHeight, linksSizes, editorSizes, compact = false)
                        }
                    }
                }
            }
            else -> Box(Modifier.fillMaxWidth().then(animatedSize).height(bottomHeight).shareZoneEntry(1).shadow(3.dp, ZoneShapes.stackedBottom).clip(ZoneShapes.stackedBottom).background(ShareTones.zone())) {
                ShareZoneEntryScope(1) {
                    TabCrossfade(view, "share-stacked-view") { shownTab ->
                        when {
                            shownTab == ShareTab.Publish && publish != null -> PublishLeftZone(state, publish, bottomHeight, publishStatusSizes, publishFormSizes, compact = false, withSide = true)
                            shownTab == ShareTab.Links -> LinksZone(state, bottomHeight, linksSizes, editorSizes, compact = false)
                            else -> PeopleZone(state, bottomHeight, peopleListSizes, newAgentSizes, guestInviteSizes, compact = false)
                        }
                    }
                }
            }
        }
    }
}

/** The one view of the stacked card and the phone: Links only for Full holders, Publish only with a publish backend. */
internal fun stackedView(state: ShareDialogState): ShareTab = when (state.tab) {
    ShareTab.Publish -> if (state.publish != null) ShareTab.Publish else ShareTab.People
    ShareTab.Links -> if (state.readOnly) ShareTab.People else ShareTab.Links
    ShareTab.People -> ShareTab.People
}

/** Cross-fades a zone's content when the tab changes (fast effects); the zone around it stays put. */
@Composable
private fun <Key> TabCrossfade(target: Key, label: String, content: @Composable (Key) -> Unit) {
    val fade = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
    AnimatedContent(
        targetState = target,
        transitionSpec = { ContentTransform(fadeIn(fade), fadeOut(fade), sizeTransform = null) },
        label = label,
    ) { content(it) }
}

/**
 * The top zone (§1.1): "Share" with View as and close (40 dp); the page's tile, title and path; on the stacked card the
 * People | Links button group. Short windows compact it (§1.1a).
 */
@Composable
private fun TopZone(state: ShareDialogState, mode: ShareLayoutMode, compaction: TopZoneCompaction, onClose: () -> Unit) {
    val readOnly = state.readOnly
    val vertical = if (compaction.short) 16.dp else 24.dp
    Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = vertical)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.shareRowEntry().fillMaxWidth().heightIn(min = 40.dp)) {
            Text("Share", style = MaterialTheme.typography.appTitle, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f).padding(end = 16.dp).testTag("share-title"))
            if (!readOnly && state.response != null) ViewAsButton(state, compact = false)
            // Close button A (ui-settings.md): its edge 12 dp from the zone's end.
            ShareIconButton(ShareSymbols.Close, "Close", onClose, modifier = Modifier.offset(x = 12.dp).testTag("share-close"))
        }
        // Split with a Publish tab: "People and links | Publish" next to the page (docs/publish.md §1).
        val publishGroup: (@Composable () -> Unit)? = if (mode == ShareLayoutMode.Split && state.publish != null) ({
            CompositionLocalProvider(LocalShareSegmentTone provides ShareTones.zone()) { SharePublishGroup(state) }
        }) else null
        PageIdentity(state.page, compaction, modifier = Modifier.padding(top = if (compaction.short) 8.dp else 16.dp).shareRowEntry(), pathText = pagePathText(state), trailing = publishGroup)
        if (mode == ShareLayoutMode.Stacked && (!readOnly || state.publish != null)) {
            CompositionLocalProvider(LocalShareSegmentTone provides ShareTones.zone()) {
                PeopleLinksGroup(state, Modifier.padding(top = if (compaction.short) 12.dp else 24.dp).shareRowEntry())
            }
        }
    }
}

/** The page being shared: a 40 dp rounded-square tile (32 dp short), the title 22/28 (16/24 medium short), the path. */
@Composable
internal fun PageIdentity(page: SharedPageInfo, compaction: TopZoneCompaction, modifier: Modifier = Modifier, trailing: (@Composable () -> Unit)? = null, iconOverride: androidx.compose.ui.graphics.vector.ImageVector? = null, pathText: String = page.path) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp), modifier = modifier.fillMaxWidth().padding(end = 16.dp).testTag("share-page")) {
        val tile = if (compaction.short) 32.dp else 40.dp
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.size(tile).clip(RoundedCornerShape(if (compaction.short) 10.dp else 12.dp)).background(MaterialTheme.colorScheme.secondaryContainer).testTag("share-page-tile"),
        ) {
            Icon(iconOverride ?: PageIcons.forKey(page.iconKey, filled = false), contentDescription = null, tint = MaterialTheme.colorScheme.onSecondaryContainer, modifier = Modifier.size(if (compaction.short) 18.dp else 20.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(page.title, style = ShareText.pageTitle(compaction.short), color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("share-page-title"))
            if (!compaction.tiny) {
                Text(pathText, style = io.hiki.app.identity.IdentityText.supporting(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("share-page-path"))
            }
        }
        trailing?.invoke()
    }
}

/**
 * The People | Links · n connected button group (§1.2), full width; with a publish backend People | Links | Publish
 * (docs/publish.md §1), and People | Publish for callers who don't manage links.
 */
@Composable
private fun PeopleLinksGroup(state: ShareDialogState, modifier: Modifier = Modifier) {
    val links = state.response?.links?.size ?: 0
    ShareButtonGroup(
        options = buildList {
            add(GroupOption(ShareTab.People, "People", ShareSymbols.Group, testTag = "share-tab-people"))
            if (!state.readOnly) add(GroupOption(ShareTab.Links, if (state.publish != null) "Links" else "Links · $links", ShareSymbols.Link, testTag = "share-tab-links"))
            if (state.publish != null) add(GroupOption(ShareTab.Publish, "Publish", ShareSymbols.Public, testTag = "share-tab-publish"))
        },
        selected = stackedView(state),
        onSelect = state::selectTab,
        fullWidth = true,
        modifier = modifier,
    )
}

/** The split card's "People and links | Publish" group beside the page (docs/publish.md §1). */
@Composable
private fun SharePublishGroup(state: ShareDialogState) {
    ShareButtonGroup(
        options = listOf(
            GroupOption(ShareTab.People, "People and links", ShareSymbols.Group, testTag = "share-tab-share"),
            GroupOption(ShareTab.Publish, "Publish", ShareSymbols.Public, testTag = "share-tab-publish"),
        ),
        selected = if (state.tab == ShareTab.Publish) ShareTab.Publish else ShareTab.People,
        onSelect = { chosen -> state.selectTab(if (chosen == ShareTab.Publish) ShareTab.Publish else state.lastShareTab) },
    )
}

/** View as (§1.8): a TextButton with `visibility` (compact: the icon button), opening "See this page as". */
@Composable
private fun ViewAsButton(state: ShareDialogState, compact: Boolean) {
    Box {
        if (compact) {
            ShareIconButton(ShareSymbols.Visibility, "View as", { state.openMenu = OpenMenu.ViewAs }, size = 48.dp, modifier = Modifier.testTag("share-view-as"))
        } else {
            TextButton(onClick = { state.openMenu = OpenMenu.ViewAs }, contentPadding = PaddingValues(start = 12.dp, end = 12.dp), modifier = Modifier.testTag("share-view-as")) {
                Icon(ShareSymbols.Visibility, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("View as", style = ShareText.label())
            }
        }
        val options = state.viewAsOptions()
        HikiMenu(expanded = state.openMenu == OpenMenu.ViewAs, onDismissRequest = { state.openMenu = null }, leadingSlotWidth = 24.dp) {
            val people = options.filter { it.kind != ViewAsKind.Link }
            val links = options.filter { it.kind == ViewAsKind.Link }
            group(label = "See this page as") {
                people.forEach { option ->
                    item(
                        text = option.name,
                        supportingText = option.description,
                        leadingIcon = {
                            when (option.kind) {
                                ViewAsKind.Person -> PersonAvatar(option.name, size = 24.dp)
                                ViewAsKind.Group -> GroupAvatar(size = 24.dp)
                                else -> PlaceAvatar(state.response?.members?.workspaceName ?: "", size = 24.dp)
                            }
                        },
                        onClick = { state.viewAs(option) },
                        modifier = Modifier.testTag("share-view-as-${option.subject}"),
                    )
                }
            }
            if (links.isNotEmpty()) {
                group {
                    links.forEach { option ->
                        item(
                            text = option.name,
                            supportingText = option.description,
                            leadingIcon = { Icon(audienceIcon(option.audience ?: ""), contentDescription = null, modifier = Modifier.size(20.dp)) },
                            onClick = { state.viewAs(option) },
                            modifier = Modifier.testTag("share-view-as-${option.subject}"),
                        )
                    }
                }
            }
        }
    }
}

/**
 * The People zone (or view): the picker pinned, Who has access scrolling (§1.1, §1.3, §1.4); New agent (ui-agents.md
 * §3) slides in over it on the shared axis X, as the link editor does in the Links zone.
 */
@Composable
private fun PeopleZone(state: ShareDialogState, height: Dp, sizes: ZoneSizes, newAgentSizes: ZoneSizes, guestInviteSizes: ZoneSizes, compact: Boolean) {
    val response = state.response
    val readOnly = state.readOnly
    val reducedMotion = LocalReducedMotion.current
    val motion = MaterialTheme.motionScheme
    val shift = with(LocalDensity.current) { 30.dp.roundToPx() }
    CompositionLocalProvider(LocalShareRowTone provides if (compact) MaterialTheme.colorScheme.surfaceContainer else ShareTones.zoneRow()) {
        AnimatedContent(
            // The list, New agent, or Invite a guest (guest-accounts.md Q2).
            targetState = (state.guestInvites.editor ?: state.agents.newAgent).takeIf { state.pickerShown },
            transitionSpec = {
                // Invite a guest only cross-fades: the dialog never re-animates, only the zone's content changes.
                if (reducedMotion || initialState is GuestInviteEditor || targetState is GuestInviteEditor) {
                    ContentTransform(fadeIn(motion.fastEffectsSpec()), fadeOut(motion.fastEffectsSpec()))
                } else {
                    val forward = targetState != null
                    (slideInHorizontally(motion.defaultSpatialSpec()) { if (forward) shift else -shift } + fadeIn(motion.defaultEffectsSpec()))
                        .togetherWith(slideOutHorizontally(motion.defaultSpatialSpec()) { if (forward) -shift else shift } + fadeOut(motion.fastEffectsSpec()))
                }
            },
            label = "share-new-agent",
        ) { view ->
            if (view is GuestInviteEditor) {
                ShareZone(
                    height = height,
                    sizes = guestInviteSizes,
                    listScroll = view.scroll,
                    tone = if (compact) MaterialTheme.colorScheme.surface else ShareTones.zone(),
                    testTag = "share-invite-zone",
                    pinned = { GuestInviteHeader(state, view, Modifier.zonePinnedPadding(compact)) },
                    foot = { GuestInviteActions(state, view, Modifier.zoneFootPadding(compact)) },
                    list = { Box(Modifier.zoneListPadding(compact, footFollows = true)) { GuestInviteContent(state, view) } },
                )
                return@AnimatedContent
            }
            val newAgent = view as? NewAgentEditor
            if (newAgent != null) {
                ShareZone(
                    height = height,
                    sizes = newAgentSizes,
                    listScroll = newAgent.scroll,
                    tone = if (compact) MaterialTheme.colorScheme.surface else ShareTones.zone(),
                    testTag = "share-new-agent-zone",
                    pinned = { NewAgentHeader(state, Modifier.zonePinnedPadding(compact)) },
                    foot = { NewAgentActions(state, newAgent, Modifier.zoneFootPadding(compact)) },
                    list = { Box(Modifier.zoneListPadding(compact, footFollows = true)) { NewAgentContent(state, newAgent) } },
                )
                return@AnimatedContent
            }
            ShareZone(
                height = height,
                sizes = sizes,
                listScroll = state.peopleScroll,
                tone = if (compact) MaterialTheme.colorScheme.surface else ShareTones.zone(),
                testTag = "share-people-zone",
                pinned = if (state.pickerShown && response != null) ({ SharePicker(state, Modifier.zonePinnedPadding(compact), compact = compact) }) else null,
                // "You're offline. Sharing needs a connection." sits in the middle of the zone, not at its top.
                centerList = state.load is ShareLoad.Failed,
                list = {
                    Box(Modifier.zoneListPadding(compact, footFollows = false, topPadding = if (state.load is ShareLoad.Failed || !state.pickerShown && !compact) 24.dp else 0.dp)) {
                        when (val load = state.load) {
                            is ShareLoad.Loaded -> WhoHasAccess(state, load.response)
                            is ShareLoad.Failed -> Text(
                                load.message,
                                style = io.hiki.app.identity.IdentityText.supporting(),
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).testTag("share-load-error"),
                            )
                            ShareLoad.Loading -> Spacer(Modifier.height(1.dp))
                        }
                    }
                },
            )
        }
    }
}

/** The Links zone (or view): its header pinned, the list or the link editor (sliding in on the shared axis X). */
@Composable
private fun LinksZone(state: ShareDialogState, height: Dp, listSizes: ZoneSizes, editorSizes: ZoneSizes, compact: Boolean) {
    val response = state.response
    val readOnly = state.readOnly
    val reducedMotion = LocalReducedMotion.current
    val motion = MaterialTheme.motionScheme
    val density = LocalDensity.current
    val shift = with(density) { 30.dp.roundToPx() }
    CompositionLocalProvider(LocalShareRowTone provides if (compact) MaterialTheme.colorScheme.surfaceContainer else ShareTones.zoneRow()) {
        AnimatedContent(
            targetState = state.linkEditor.takeIf { !readOnly },
            transitionSpec = {
                if (reducedMotion) {
                    ContentTransform(fadeIn(motion.fastEffectsSpec()), fadeOut(motion.fastEffectsSpec()))
                } else {
                    val forward = targetState != null
                    (slideInHorizontally(motion.defaultSpatialSpec()) { if (forward) shift else -shift } + fadeIn(motion.defaultEffectsSpec()))
                        .togetherWith(slideOutHorizontally(motion.defaultSpatialSpec()) { if (forward) -shift else shift } + fadeOut(motion.fastEffectsSpec()))
                }
            },
            label = "share-links-editor",
        ) { editor ->
            if (editor == null) {
                ShareZone(
                    height = height,
                    sizes = listSizes,
                    listScroll = state.linksScroll,
                    tone = if (compact) MaterialTheme.colorScheme.surface else ShareTones.zone(),
                    testTag = "share-links-zone",
                    pinned = { LinksHeader(state, readOnly, Modifier.zonePinnedPadding(compact)) },
                    list = { Box(Modifier.zoneListPadding(compact, footFollows = false)) { response?.let { LinksList(state, it) } } },
                )
            } else {
                ShareZone(
                    height = height,
                    sizes = editorSizes,
                    listScroll = editor.scroll,
                    tone = if (compact) MaterialTheme.colorScheme.surface else ShareTones.zone(),
                    testTag = "share-editor-zone",
                    pinned = { LinksHeader(state, readOnly, Modifier.zonePinnedPadding(compact)) },
                    foot = if (editor.hasActions()) ({ LinkEditorActions(state, editor, Modifier.zoneFootPadding(compact)) }) else null,
                    list = { Box(Modifier.zoneListPadding(compact, footFollows = editor.hasActions())) { LinkEditorContent(state, editor, response) } },
                )
            }
        }
    }
}

/**
 * The full-screen dialog (§1.2, < 600 dp) on `surface`: a 64 dp top bar (close, "Share", View as), the page section,
 * the People | Links group, and one view. The link editor replaces the whole screen (back, title, Create in the bar).
 */
@Composable
private fun CompactShareDialog(state: ShareDialogState, onClose: () -> Unit, windowHeight: Dp) {
    val readOnly = state.readOnly
    val editor = state.linkEditor.takeIf { !readOnly }
    val peopleSizes = rememberZoneSizes()
    val linksSizes = rememberZoneSizes()
    val publishStatusSizes = rememberZoneSizes()
    val publishFormSizes = rememberZoneSizes()
    val compaction = TopZoneCompaction(short = false, tiny = false)
    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.surface)
            .pointerInput(Unit) { detectTapGestures { } }
            .semantics { paneTitle = "Share" }
            .testTag("share-fullscreen"),
    ) {
        if (editor != null) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 4.dp)) {
                ShareIconButton(ShareSymbols.ArrowBack, "Back", state::closeLinkEditor, size = 48.dp, modifier = Modifier.testTag("share-editor-back"))
                Text(editor.title(state.organizationName), style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(start = 4.dp).testTag("share-editor-title"))
                if (editor.creating) {
                    FilledTonalButton(onClick = state::createLink, modifier = Modifier.padding(end = 8.dp).testTag("share-editor-create")) { Text("Create", style = ShareText.label()) }
                }
            }
            // The fixed 16 dp gap under the top bar (§1.1a round 4, phone), outside the scroll area.
            Spacer(Modifier.height(16.dp))
            BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
                val sizes = rememberZoneSizes()
                CompositionLocalProvider(LocalShareRowTone provides MaterialTheme.colorScheme.surfaceContainer) {
                    ShareZone(
                        height = maxHeight,
                        sizes = sizes,
                        listScroll = editor.scroll,
                        tone = MaterialTheme.colorScheme.surface,
                        testTag = "share-editor-zone",
                        foot = if (editor.createdUrl != null) ({ LinkEditorActions(state, editor, Modifier.zoneFootPadding(compact = true)) }) else null,
                        list = { Box(Modifier.zoneListPadding(compact = true, footFollows = editor.createdUrl != null)) { LinkEditorContent(state, editor, state.response) } },
                    )
                }
            }
            return@Column
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp), modifier = Modifier.shareRowEntry().fillMaxWidth().height(64.dp).padding(horizontal = 4.dp)) {
            ShareIconButton(ShareSymbols.Close, "Close", onClose, size = 48.dp, modifier = Modifier.testTag("share-close"))
            Text("Share", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f).padding(start = 4.dp).testTag("share-title"))
            if (!readOnly && state.response != null) ViewAsButton(state, compact = true)
        }
        Column(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
            PageIdentity(state.page, compaction, modifier = Modifier.shareRowEntry(), pathText = pagePathText(state))
            if (!readOnly || state.publish != null) PeopleLinksGroup(state, Modifier.padding(top = 16.dp).shareRowEntry())
        }
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            val height = maxHeight
            val fade = MaterialTheme.motionScheme.fastEffectsSpec<Float>()
            val publish = state.publish
            // Each view keeps its scroll position; switching cross-fades (the group stays put).
            AnimatedContent(
                targetState = stackedView(state),
                transitionSpec = { ContentTransform(fadeIn(fade), fadeOut(fade)) },
                label = "share-compact-view",
            ) { tab ->
                when {
                    tab == ShareTab.Publish && publish != null -> PublishLeftZone(state, publish, height, publishStatusSizes, publishFormSizes, compact = true, withSide = true)
                    tab == ShareTab.Links -> LinksZone(state, height, linksSizes, rememberZoneSizes(), compact = true)
                    else -> PeopleZone(state, height, peopleSizes, rememberZoneSizes(), rememberZoneSizes(), compact = true)
                }
            }
        }
    }
}

/** The page's path line: "Ontic Labs › Projects"; a personal page: "Personal · only the people you share with". */
internal fun pagePathText(state: ShareDialogState): String = if (state.personal) PERSONAL_PAGE_LINE else state.page.path
