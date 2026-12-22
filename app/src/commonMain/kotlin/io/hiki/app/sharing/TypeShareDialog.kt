package io.hiki.app.sharing

import androidx.compose.animation.animateContentSize
import androidx.compose.animation.AnimatedContent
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
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.ShareSymbols
import io.hiki.app.identity.IdentityText
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.app.ui.snackbar.HikiSnackbarHost
import io.hiki.core.access.AccessLevel
import io.hiki.core.accounts.LinkAudiences
import io.hiki.core.accounts.TypeShareDialogResponse
import io.hiki.core.accounts.TypeShareRow

/*
 * The type share dialog (hiki/docs/ui-share.md §2): the card of §1.1 with the type in the top zone. Split: a button
 * group Its pages | As a template at the end of the type's row, the zones below change with it. Stacked and compact:
 * the choice is a first step (two 72 dp rows), the chosen view slides in with a back arrow. Non-admins see the lock
 * banner and disabled choices.
 */

/**
 * The type share dialog for [state] (built with `typeId`). [onClose] closes it; [snackbars] is its own snackbar host.
 *
 * Example: `TypeShareDialog(ShareDialogState(backend, SharedPageInfo(typeId, "Budget line", "Type · 24 pages"), host, scope, titleOf, typeId = typeId).also { it.load() }, onClose, snackbars)`.
 */
@Composable
fun TypeShareDialog(state: ShareDialogState, onClose: () -> Unit, snackbars: SnackbarHostState, modifier: Modifier = Modifier) {
    // The reference's buttons are 40 dp (M3 would pad them to a 48 dp touch target and grow the zones).
    CompositionLocalProvider(androidx.compose.material3.LocalMinimumInteractiveComponentSize provides 0.dp) {
        TypeShareDialogBody(state, onClose, snackbars, modifier)
    }
}

@Composable
private fun TypeShareDialogBody(state: ShareDialogState, onClose: () -> Unit, snackbars: SnackbarHostState, modifier: Modifier) {
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
    // Whether the split card shows (Escape then closes instead of going back a step).
    val splitShown = remember { booleanArrayOf(true) }
    BoxWithConstraints(
        modifier
            .fillMaxSize()
            .focusRequester(focus)
            .focusable()
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown || event.key != Key.Escape) return@onPreviewKeyEvent false
                when {
                    state.smallDialog != null -> state.closeSmallDialog()
                    // Its pages and As a template alike: the link editor goes back to the links list.
                    state.linkEditor != null -> state.closeLinkEditor()
                    state.typeStepChosen && !splitShown[0] -> state.typeStepChosen = false
                    else -> onClose()
                }
                true
            }
            .testTag("type-share-host"),
    ) {
        val mode = shareLayoutMode(maxWidth)
        splitShown[0] = mode == ShareLayoutMode.Split
        val compaction = topZoneCompaction(maxHeight)
        if (mode != ShareLayoutMode.Compact) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.32f))
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClose),
            )
        }
        // The zones and their rows enter one after another (ShareEntry.kt), as in the page dialog.
        ShareEntryHost(loaded = state.load !is ShareLoad.Loading) {
            TypeShareCard(
                state = state,
                mode = mode,
                compaction = if (mode == ShareLayoutMode.Compact) TopZoneCompaction(short = false, tiny = false) else compaction,
                windowWidth = maxWidth,
                windowHeight = maxHeight,
                onClose = onClose,
                modifier = if (mode == ShareLayoutMode.Compact) Modifier.align(Alignment.Center) else Modifier.align(Alignment.TopCenter).padding(top = shareCardTop(maxHeight)),
            )
        }
        ShareSmallDialogHost(state)
        HikiSnackbarHost(snackbars, modifier = Modifier.align(Alignment.BottomCenter))
    }
}

private object TypeZoneShapes {
    val top: Shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp, bottomEnd = 8.dp, bottomStart = 8.dp)
    val left: Shape = RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp, bottomEnd = 8.dp, bottomStart = 28.dp)
    val right: Shape = RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp, bottomEnd = 28.dp, bottomStart = 8.dp)
    val bottom: Shape = RoundedCornerShape(topStart = 8.dp, topEnd = 8.dp, bottomEnd = 28.dp, bottomStart = 28.dp)
}

/** The zones a type dialog shows at once (each measures its own natural height). */
private class TypeZones {
    val people = ZoneSizes()
    val links = ZoneSizes()
    val editor = ZoneSizes()
    val included = ZoneSizes()
    val template = ZoneSizes()
    val choice = ZoneSizes()
    val stackedTemplate = ZoneSizes()
}

@Composable
private fun TypeShareCard(
    state: ShareDialogState,
    mode: ShareLayoutMode,
    compaction: TopZoneCompaction,
    windowWidth: Dp,
    windowHeight: Dp,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val density = LocalDensity.current
    val compact = mode == ShareLayoutMode.Compact
    val zones = remember { TypeZones() }
    var topHeight by remember { mutableStateOf(0) }
    val response = state.typeResponse
    val choice = state.typeChoice
    val stepChosen = state.typeStepChosen || mode == ShareLayoutMode.Split
    val shown = when {
        mode == ShareLayoutMode.Split && choice == TypeShareChoice.Pages -> listOf(zones.people, if (state.linkEditor != null) zones.editor else zones.links)
        mode == ShareLayoutMode.Split -> listOf(zones.included, zones.template)
        !stepChosen -> listOf(zones.choice)
        choice == TypeShareChoice.Template -> listOf(zones.stackedTemplate)
        state.tab == ShareTab.Links -> listOf(if (state.linkEditor != null) zones.editor else zones.links)
        else -> listOf(zones.people)
    }
    val cap = with(density) { (if (compact) windowHeight else windowHeight - shareCardTop(windowHeight) - ShareMetrics.WindowMargin).toPx() }
    val gap = with(density) { ShareMetrics.ZoneGap.toPx() }
    val natural = shown.maxOf { it.natural }.toFloat()
    val bottomTarget = if (compact) cap - topHeight else minOf(natural, cap - topHeight - gap).coerceAtLeast(0f)
    val reducedMotion = LocalReducedMotion.current
    // As the page dialog: zones at their target height, the visible height animated in layout (animateContentSize).
    val sizeSpec = MaterialTheme.motionScheme.defaultSpatialSpec<androidx.compose.ui.unit.IntSize>()
    val bottomHeight = with(density) { bottomTarget.toDp() }
    // Not while opening: the zones enter at their final height (ShareEntry.kt).
    val animatedSize = if (reducedMotion || compact || !shareOpeningSettled()) Modifier else Modifier.animateContentSize(sizeSpec)
    val zoneTone = if (compact) MaterialTheme.colorScheme.surface else ShareTones.zone()
    val rowTone = if (compact) MaterialTheme.colorScheme.surfaceContainer else ShareTones.zoneRow()
    Column(
        modifier
            .width(if (compact) windowWidth else shareCardWidth(windowWidth, mode))
            .then(if (compact) Modifier.fillMaxHeight().background(MaterialTheme.colorScheme.surface) else Modifier)
            .pointerInput(Unit) { detectTapGestures { } }
            .semantics { paneTitle = "Share ${state.page.title}" }
            .testTag("type-share-card"),
        verticalArrangement = Arrangement.spacedBy(if (compact) 0.dp else ShareMetrics.ZoneGap),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .then(if (compact) Modifier else Modifier.shareZoneEntry(0).shadow(3.dp, TypeZoneShapes.top).clip(TypeZoneShapes.top).background(ShareTones.topZone()))
                .onSizeChanged { topHeight = it.height }
                .testTag("type-share-top"),
        ) {
            ShareZoneEntryScope(0) { TypeTopZone(state, response, mode, compaction, stepChosen, onClose) }
        }
        CompositionLocalProvider(LocalShareRowTone provides rowTone) {
            when {
                mode == ShareLayoutMode.Split -> Row(Modifier.fillMaxWidth().then(animatedSize).height(bottomHeight), horizontalArrangement = Arrangement.spacedBy(ShareMetrics.ZoneGap)) {
                    Box(Modifier.weight(1f).widthIn(min = ShareMetrics.PeopleMinWidth).fillMaxHeight().shareZoneEntry(1).shadow(3.dp, TypeZoneShapes.left).clip(TypeZoneShapes.left)) {
                        ShareZoneEntryScope(1) {
                            if (choice == TypeShareChoice.Pages) TypePeopleZone(state, response, bottomHeight, zones.people, zoneTone, compact)
                            else TemplateIncludedZone(state, response, bottomHeight, zones.included, zoneTone, compact)
                        }
                    }
                    Box(Modifier.width(ShareMetrics.LinksWidth).fillMaxHeight().shareZoneEntry(2).shadow(3.dp, TypeZoneShapes.right).clip(TypeZoneShapes.right)) {
                        ShareZoneEntryScope(2) {
                            if (choice == TypeShareChoice.Pages) TypeLinksZone(state, bottomHeight, zones, zoneTone, compact)
                            else TemplateLinkZone(state, bottomHeight, zones.template, zoneTone, compact, withIncluded = null)
                        }
                    }
                }
                else -> Box(
                    Modifier.fillMaxWidth().then(animatedSize).height(bottomHeight)
                        .then(if (compact) Modifier else Modifier.shareZoneEntry(1).shadow(3.dp, TypeZoneShapes.bottom).clip(TypeZoneShapes.bottom)),
                ) {
                    ShareZoneEntryScope(1) {
                        val reduced = LocalReducedMotion.current
                        val motion = MaterialTheme.motionScheme
                        val shift = with(density) { 30.dp.roundToPx() }
                        AnimatedContent(
                            targetState = if (!stepChosen) null else choice,
                            transitionSpec = {
                                if (reduced) {
                                    ContentTransform(fadeIn(motion.fastEffectsSpec()), fadeOut(motion.fastEffectsSpec()))
                                } else {
                                    val forward = targetState != null
                                    (slideInHorizontally(motion.defaultSpatialSpec()) { if (forward) shift else -shift } + fadeIn(motion.defaultEffectsSpec()))
                                        .togetherWith(slideOutHorizontally(motion.defaultSpatialSpec()) { if (forward) -shift else shift } + fadeOut(motion.fastEffectsSpec()))
                                }
                            },
                            label = "type-share-step",
                        ) { chosen ->
                            when (chosen) {
                                null -> TypeChoiceZone(state, response, bottomHeight, zones.choice, zoneTone)
                                TypeShareChoice.Template -> TemplateLinkZone(state, bottomHeight, zones.stackedTemplate, zoneTone, compact, withIncluded = response)
                                TypeShareChoice.Pages -> if (state.tab == ShareTab.Links) TypeLinksZone(state, bottomHeight, zones, zoneTone, compact)
                                else TypePeopleZone(state, response, bottomHeight, zones.people, zoneTone, compact)
                            }
                        }
                    }
                }
            }
        }
    }
}

/** The top zone (§2 "Frame"): "Share", the type's `category` tile, name and "Type · 24 pages"; the choice where it fits. */
@Composable
private fun TypeTopZone(state: ShareDialogState, response: TypeShareDialogResponse?, mode: ShareLayoutMode, compaction: TopZoneCompaction, stepChosen: Boolean, onClose: () -> Unit) {
    val compact = mode == ShareLayoutMode.Compact
    val canShare = response?.canShare == true
    val pages = response?.pageCount ?: 0
    val path = when {
        mode == ShareLayoutMode.Split || !state.typeStepChosen -> "Type · ${pagesCount(pages)}"
        state.typeChoice == TypeShareChoice.Pages -> "Type · its ${pagesCount(pages)}"
        else -> "Type · as a template"
    }
    val back = mode != ShareLayoutMode.Split && state.typeStepChosen
    Column(Modifier.fillMaxWidth().then(if (compact) Modifier.padding(bottom = 16.dp) else Modifier.padding(horizontal = 24.dp, vertical = if (compaction.short) 16.dp else 24.dp))) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.shareRowEntry().fillMaxWidth().then(if (compact) Modifier.height(64.dp).padding(horizontal = 4.dp) else Modifier.heightIn(min = 40.dp)),
        ) {
            if (compact) {
                ShareIconButton(if (back) ShareSymbols.ArrowBack else ShareSymbols.Close, if (back) "Back" else "Close", { if (back) state.typeStepChosen = false else onClose() }, size = 48.dp, modifier = Modifier.testTag("type-share-close"))
                Text("Share", style = MaterialTheme.typography.titleLarge, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f).padding(start = 4.dp))
                if (back && state.typeChoice == TypeShareChoice.Template && canShare && state.linkEditor?.creating == true) {
                    // A new template link's Create, as the page dialog's compact editor bar; the list's Create link
                    // sits beside the Links heading.
                    FilledTonalButton(onClick = state::createLink, modifier = Modifier.padding(end = 8.dp).testTag("type-template-create")) {
                        Text("Create link", style = ShareText.label())
                    }
                }
            } else {
                if (back) ShareIconButton(ShareSymbols.ArrowBack, "Back", { state.typeStepChosen = false }, modifier = Modifier.padding(start = 8.dp).testTag("type-share-back"))
                Text("Share", style = MaterialTheme.typography.appTitle, color = MaterialTheme.colorScheme.onSurface, modifier = Modifier.weight(1f).padding(start = if (back) 4.dp else 16.dp, end = 16.dp))
                ShareIconButton(ShareSymbols.Close, "Close", onClose, modifier = Modifier.offset(x = 12.dp).testTag("type-share-close"))
            }
        }
        PageIdentity(
            state.page,
            compaction,
            modifier = Modifier.padding(top = if (compact) 0.dp else if (compaction.short) 8.dp else 16.dp).then(if (compact) Modifier.padding(horizontal = 16.dp) else Modifier).shareRowEntry(),
            iconOverride = ShareSymbols.Category,
            pathText = path,
            trailing = if (mode == ShareLayoutMode.Split) ({
                CompositionLocalProvider(LocalShareSegmentTone provides ShareTones.zone()) {
                    ShareButtonGroup(
                        options = listOf(
                            GroupOption(TypeShareChoice.Pages, "Its pages", ShareSymbols.TableView, "type-choice-pages", enabled = canShare),
                            // Anyone who sees the type may copy it (2026-11-24); only template links need Admin.
                            GroupOption(TypeShareChoice.Template, "As a template", ShareSymbols.ContentCopy, "type-choice-template", enabled = response != null),
                        ),
                        selected = state.typeChoice,
                        onSelect = { state.chooseTypeShare(it) },
                    )
                }
            }) else null,
        )
        if (mode != ShareLayoutMode.Split && state.typeStepChosen && state.typeChoice == TypeShareChoice.Pages && canShare) {
            val links = response?.links?.size ?: 0
            CompositionLocalProvider(LocalShareSegmentTone provides if (compact) null else ShareTones.zone()) {
                ShareButtonGroup(
                    options = listOf(
                        GroupOption(ShareTab.People, "People", ShareSymbols.Group, "share-tab-people"),
                        GroupOption(ShareTab.Links, "Links · $links", ShareSymbols.Link, "share-tab-links"),
                    ),
                    selected = state.tab,
                    onSelect = { state.tab = it },
                    fullWidth = true,
                    modifier = Modifier.padding(top = if (compact) 16.dp else if (compaction.short) 12.dp else 24.dp).then(if (compact) Modifier.padding(horizontal = 16.dp) else Modifier),
                )
            }
        }
    }
}

/**
 * Switches Its pages / As a template. Both open on their links list, as every other Links zone does (the user,
 * 2026-12-02: the template used to open straight in a new link's editor, hiding the existing links); Create link beside
 * the Links heading opens the editor.
 */
fun ShareDialogState.chooseTypeShare(choice: TypeShareChoice) {
    typeChoice = choice
    typeStepChosen = true
    closeLinkEditor()
    if (choice == TypeShareChoice.Template) loadTemplateTargets()
}

/** Stacked and compact, the first step: Share a view of its pages / Share the type as a template (two 72 dp rows). */
@Composable
private fun TypeChoiceZone(state: ShareDialogState, response: TypeShareDialogResponse?, height: Dp, sizes: ZoneSizes, tone: androidx.compose.ui.graphics.Color) {
    val canShare = response?.canShare == true
    ShareZone(height = height, sizes = sizes, listScroll = remember { androidx.compose.foundation.ScrollState(0) }, tone = tone, testTag = "type-choice-zone") {
        Column(Modifier.padding(start = 24.dp, end = 24.dp, top = 24.dp, bottom = 24.dp)) {
            if (response != null && !canShare) LockBanner(response, Modifier.padding(bottom = 16.dp))
            ConnectedList {
                ShareListRow(
                    index = 0,
                    count = 2,
                    tall = true,
                    headline = "Share a view of its pages",
                    supporting = AnnotatedString("Every ${state.page.title} page, live, as a table"),
                    leading = { LeadTile(ShareSymbols.TableView) },
                    trailing = { Icon(ShareSymbols.ChevronRight, contentDescription = null, modifier = Modifier.size(20.dp)) },
                    onClick = { state.chooseTypeShare(TypeShareChoice.Pages) },
                    enabled = canShare,
                    modifier = Modifier.testTag("type-step-pages"),
                )
                ShareListRow(
                    index = 1,
                    count = 2,
                    tall = true,
                    headline = "Share the type as a template",
                    supporting = AnnotatedString("Its properties, formulas and views, to copy. No pages"),
                    leading = { LeadTile(ShareSymbols.ContentCopy, TileTone.Tertiary) },
                    trailing = { Icon(ShareSymbols.ChevronRight, contentDescription = null, modifier = Modifier.size(20.dp)) },
                    onClick = { state.chooseTypeShare(TypeShareChoice.Template) },
                    enabled = response != null,
                    modifier = Modifier.testTag("type-step-template"),
                )
            }
        }
    }
}

/** "Only admins of Ontic Labs share types. Ask Jan to share Budget line." */
@Composable
private fun LockBanner(response: TypeShareDialogResponse, modifier: Modifier = Modifier) {
    ShareBanner(
        "Only admins of ${response.workspaceName} share types." + (response.adminName?.let { " Ask $it to share ${response.name}." } ?: ""),
        ShareSymbols.Lock,
        ShareBannerTone.Info,
        modifier = modifier.testTag("type-lock-banner"),
    )
}

/** Its pages, People zone: the picker pinned; the warning banner, Who sees every <type>, the notes. */
@Composable
private fun TypePeopleZone(state: ShareDialogState, response: TypeShareDialogResponse?, height: Dp, sizes: ZoneSizes, tone: androidx.compose.ui.graphics.Color, compact: Boolean) {
    val canShare = response?.canShare == true
    ShareZone(
        height = height,
        sizes = sizes,
        listScroll = state.peopleScroll,
        tone = tone,
        testTag = "type-people-zone",
        pinned = if (canShare) ({ SharePicker(state, Modifier.zonePinnedPadding(compact)) }) else null,
    ) {
        Column(Modifier.zoneListPadding(compact, footFollows = false, topPadding = if (canShare) 0.dp else if (compact) 0.dp else 24.dp)) {
            if (response == null) return@Column
            if (!canShare) {
                LockBanner(response)
                return@Column
            }
            ShareBanner("Shares whole pages, including properties of other types", ShareSymbols.Warning, ShareBannerTone.Warning, modifier = Modifier.padding(bottom = 16.dp).testTag("type-warning"))
            GroupHead("Who sees every ${response.name}")
            val count = 1 + response.grants.size
            ConnectedList {
                ShareListRow(
                    index = 0,
                    count = count,
                    headline = response.you.name,
                    tags = { ShareTag("You") },
                    supporting = AnnotatedString(if (response.you.reason == "orgAdmin") "Admin via ${response.you.organizationName ?: ""}".trim() else "${response.you.roleName ?: "Admin"} in ${response.workspaceName}"),
                    leading = { PersonAvatar(response.you.name) },
                    trailing = { LevelButton("Full access", onClick = null, tooltip = "Organization admins always have full access", modifier = Modifier.overhangEnd(4.dp)) },
                )
                response.grants.forEachIndexed { index, grant -> GrantRow(state, response, grant, index + 1, count) }
            }
            ShareNote(AnnotatedString("Members already see every ${response.name} they can reach in the page tree"), ShareSymbols.Info)
            ShareNote(
                boldMarked("Guests and link holders also see the types these pages use: **${response.name}**${response.dependsOn.take(1).joinToString("") { ", **${it.name}**" }}", MaterialTheme.colorScheme.onSurface),
                ShareSymbols.Category,
            )
        }
    }
}

/** A type grant row: "@ben.h · can change the type", its level button and menu (§2 "Who sees every"). */
@Composable
private fun GrantRow(state: ShareDialogState, response: TypeShareDialogResponse, grant: TypeShareRow, index: Int, count: Int) {
    ShareListRow(
        index = index,
        count = count,
        headline = grant.name,
        tags = if (grant.guest) ({ ShareTag("Guest", TagTone.Tertiary) }) else null,
        supporting = AnnotatedString(listOfNotNull(grant.username?.let { "@$it" }, "can change the type".takeIf { grant.canChangeType }).joinToString(" · ")),
        leading = { PersonAvatar(grant.name) },
        trailing = {
            Box(Modifier.overhangEnd(4.dp)) {
                LevelButton(levelLabel(grant.pages), onClick = { state.openMenu = OpenMenu.Person(grant.subject) }, testTag = "type-grant-level-${grant.subject.id}")
                HikiMenu(expanded = state.openMenu == OpenMenu.Person(grant.subject), onDismissRequest = { state.openMenu = null }) {
                    group(label = "Every ${response.name} page") {
                        listOf(AccessLevel.Edit, AccessLevel.View, AccessLevel.Comment).forEach { level ->
                            item(
                                text = levelLabel(level),
                                selected = levelOfWire(grant.pages) == level,
                                enabled = level != AccessLevel.Comment,
                                supportingText = if (level == AccessLevel.Comment) "Later" else null,
                                onClick = { state.setGrantLevel(grant, level) },
                            )
                        }
                    }
                    group(label = "The type itself") {
                        item(
                            text = "Can change the type",
                            supportingText = "Properties, choices and formulas",
                            selected = grant.canChangeType,
                            leadingIcon = if (grant.canChangeType) ({ Icon(io.hiki.app.icons.SearchSymbols.Check, contentDescription = null, modifier = Modifier.size(20.dp)) }) else null,
                            onClick = { state.toggleCanChangeType(grant) },
                            modifier = Modifier.testTag("type-grant-schema-${grant.subject.id}"),
                        )
                    }
                    group {
                        item(text = "Remove", danger = true, onClick = { state.removeGrant(grant) }, modifier = Modifier.testTag("type-grant-remove-${grant.subject.id}"))
                    }
                }
            }
        },
        modifier = Modifier.testTag("type-grant-${grant.subject.id}"),
    )
}

/** Its pages, Links zone: type links ("Opens as a table") with the link editor of §1.7. */
@Composable
private fun TypeLinksZone(state: ShareDialogState, height: Dp, zones: TypeZones, tone: androidx.compose.ui.graphics.Color, compact: Boolean) {
    val response = state.response
    val editor = state.linkEditor
    if (editor == null) {
        ShareZone(
            height = height,
            sizes = zones.links,
            listScroll = state.linksScroll,
            tone = tone,
            testTag = "type-links-zone",
            pinned = { LinksHeader(state, readOnly = response?.canShare != true, modifier = Modifier.zonePinnedPadding(compact)) },
        ) {
            Box(Modifier.zoneListPadding(compact, footFollows = false)) {
                if (response != null) LinksList(state, response.copy(links = response.links))
            }
        }
    } else {
        ShareZone(
            height = height,
            sizes = zones.editor,
            listScroll = editor.scroll,
            tone = tone,
            testTag = "type-editor-zone",
            pinned = { LinksHeader(state, readOnly = false, modifier = Modifier.zonePinnedPadding(compact)) },
            foot = if (editor.hasActions()) ({ LinkEditorActions(state, editor, Modifier.zoneFootPadding(compact)) }) else null,
        ) {
            Box(Modifier.zoneListPadding(compact, footFollows = editor.hasActions())) { LinkEditorContent(state, editor, response) }
        }
    }
}

/**
 * As a template, left zone: the info banner, Included, Types it uses (no pinned part: its 24 dp top padding scrolls);
 * Add to workspace pinned at the bottom, always visible (the user, 2026-11-24).
 */
@Composable
private fun TemplateIncludedZone(state: ShareDialogState, response: TypeShareDialogResponse?, height: Dp, sizes: ZoneSizes, tone: androidx.compose.ui.graphics.Color, compact: Boolean) {
    val adds = templateAddShown(state, response)
    ShareZone(
        height = height,
        sizes = sizes,
        listScroll = state.peopleScroll,
        tone = tone,
        testTag = "type-included-zone",
        foot = if (adds) ({ TemplateAddBar(state, Modifier.zoneFootPadding(compact)) }) else null,
    ) {
        Column(Modifier.zoneListPadding(compact, footFollows = adds, topPadding = 24.dp)) { TemplateIncluded(state, response) }
    }
}

/** Add to workspace shows for Admins once the server named at least one workspace they may create types in. */
private fun templateAddShown(state: ShareDialogState, response: TypeShareDialogResponse?): Boolean =
    response != null && !state.templateTargets.isNullOrEmpty()

/** The Saved views row's supporting text: "By course, This quarter · 2 views use other types". */
internal fun templateSavedViewsText(included: List<String>, leftOut: Int): String {
    val parts = ArrayList<String>()
    if (included.isNotEmpty()) parts += included.joinToString(", ")
    if (leftOut > 0) parts += if (leftOut == 1) "1 view uses other types" else "$leftOut views use other types"
    return parts.joinToString(" · ").ifEmpty { "This type has no saved views" }
}

/**
 * Add to workspace (§2 "As a template"; the same import as a template link): the workspace (a level-button menu, its
 * text on the rows' 16 dp text inset) and **Add to workspace** (FilledTonal) at the end, as the editor's actions.
 */
@Composable
private fun TemplateAddBar(state: ShareDialogState, modifier: Modifier = Modifier) {
    val targets = state.templateTargets.orEmpty()
    val target = state.templateTarget
    var menuOpen by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = modifier.fillMaxWidth().testTag("type-template-add")) {
        // LevelButton pads its text 12 dp: 4 dp more puts it on the rows' 16 dp text inset.
        // The one weighted part: the button keeps its end on the content edge, a long workspace name ellipsizes first.
        Box(Modifier.weight(1f).padding(start = 4.dp)) {
            LevelButton(
                target?.name ?: "Choose a workspace",
                onClick = if (targets.size > 1) ({ menuOpen = true }) else null,
                tooltip = "The workspace to copy it into",
                testTag = "type-template-target",
            )
            HikiMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                group(label = "Add a copy to") {
                    targets.forEach { option ->
                        item(
                            text = option.name,
                            supportingText = when {
                                option.personal -> "Personal"
                                option.workspaceId == state.backend.workspaceId -> "This workspace"
                                else -> option.organizationName
                            },
                            selected = option.workspaceId == target?.workspaceId,
                            onClick = {
                                state.templateTarget = option
                                menuOpen = false
                            },
                            modifier = Modifier.testTag("type-template-target-${option.workspaceId}"),
                        )
                    }
                }
            }
        }
        FilledTonalButton(onClick = state::addTemplateToWorkspace, enabled = target != null && !state.templateImporting, modifier = Modifier.testTag("type-template-add-button")) {
            Text(if (state.templateImporting) "Adding…" else "Add to workspace", style = ShareText.label())
        }
    }
}

@Composable
private fun TemplateIncluded(state: ShareDialogState, response: TypeShareDialogResponse?) {
    if (response == null) return
    ShareBanner("People import a copy into a workspace of their own. Nothing stays connected.", ShareSymbols.Info, ShareBannerTone.Info, modifier = Modifier.padding(bottom = 16.dp).testTag("type-template-info"))
    GroupHead("Included")
    ConnectedList {
        SwitchListRow(0, 3, "Properties and formulas", true, {}, supporting = "${response.propertyCount} properties, ${response.formulaCount} formulas", enabled = false)
        // The description page and the self-contained saved views travel when on (the user, 2026-11-24).
        SwitchListRow(
            1, 3, "Description page", state.templateDescription && response.hasDescription, { state.templateDescription = it },
            supporting = if (response.hasDescription) "Copied to the new type" else "This type has no description",
            enabled = response.hasDescription, testTag = "type-template-description",
        )
        val included = state.templateViewsIncluded
        SwitchListRow(
            2, 3, "Saved views", state.templateSavedViews && included.isNotEmpty(), { state.templateSavedViews = it },
            supporting = templateSavedViewsText(included, state.templateViewsLeftOut),
            enabled = included.isNotEmpty(), testTag = "type-template-views",
        )
    }
    if (response.dependsOn.isNotEmpty()) {
        Column(Modifier.padding(top = 24.dp)) {
            GroupHead("Types it uses")
            ConnectedList {
                response.dependsOn.forEachIndexed { index, dependency ->
                    val on = dependency.typeId in state.templateDependencies
                    SwitchListRow(index, response.dependsOn.size, dependency.name, on, { checked ->
                        if (checked) state.templateDependencies.add(dependency.typeId) else state.templateDependencies.remove(dependency.typeId)
                    }, supporting = dependency.usedBy, testTag = "type-dependency-${dependency.typeId}")
                }
            }
        }
    }
}

/**
 * As a template, right zone (or the one stacked view with [withIncluded]): the page dialog's Links header ("Links" and
 * Create link; in the editor, the back arrow and the editor's title) over the template links list, or the editor (the
 * URL after creation, Who can import, Conditions; its actions pinned at the bottom, compact: Create in the top bar).
 */
@Composable
private fun TemplateLinkZone(state: ShareDialogState, height: Dp, sizes: ZoneSizes, tone: androidx.compose.ui.graphics.Color, compact: Boolean, withIncluded: TypeShareDialogResponse?) {
    val editor = state.linkEditor
    val response = state.response
    val typeResponse = state.typeResponse
    val stacked = withIncluded != null
    val canShare = typeResponse?.canShare == true
    // Exactly the page dialog's Links header (the user, 2026-12-02): Create link beside "Links"; in the editor (a new
    // link or an existing one's settings) the back arrow to the list and the editor's title.
    val header: @Composable (Modifier) -> Unit = { modifier -> LinksHeader(state, readOnly = !canShare, modifier = modifier, onCreate = state::openTemplateLinkEditor) }
    val editorActions = editor != null && !compact && editor.hasActions()
    val adds = stacked && templateAddShown(state, typeResponse)
    ShareZone(
        height = height,
        sizes = sizes,
        listScroll = editor?.scroll ?: state.linksScroll,
        tone = tone,
        testTag = "type-template-zone",
        pinned = if (!stacked) ({ header(Modifier.zonePinnedPadding(compact)) }) else null,
        // Stacked and compact: Add to workspace stays pinned at the bottom too, above the editor's actions.
        foot = if (editorActions || adds) ({
            Column(Modifier.zoneFootPadding(compact), verticalArrangement = Arrangement.spacedBy(ShareMetrics.PinnedGap)) {
                if (adds) TemplateAddBar(state)
                if (editorActions && editor != null) LinkEditorActions(state, editor)
            }
        }) else null,
    ) {
        Column(Modifier.zoneListPadding(compact, footFollows = editorActions || adds, topPadding = if (stacked && !compact) 24.dp else 0.dp)) {
            if (stacked) {
                TemplateIncluded(state, withIncluded)
                Spacer(Modifier.height(24.dp))
                // The header's own 16 dp start padding puts its title on the group heads' inset; the gap below as pinned.
                header(Modifier.padding(bottom = ShareMetrics.PinnedGap))
            }
            when {
                editor != null && response != null -> LinkEditorContent(state, editor, response, showAccess = false, audienceTitle = "Who can import")
                typeResponse != null -> TemplateLinksList(state, typeResponse)
            }
        }
    }
}

/** The type's template links (editor closed): audience, conditions, Copy and a menu; "No template links yet." */
@Composable
private fun TemplateLinksList(state: ShareDialogState, response: TypeShareDialogResponse) {
    Column(Modifier.fillMaxWidth().testTag("type-template-links")) {
        state.linksError?.let { error -> ShareBanner(error, ShareSymbols.Error, ShareBannerTone.Error, modifier = Modifier.padding(bottom = 16.dp)) }
        val shown = orderedLinks(response.templateLinks)
        if (shown.isEmpty()) {
            Text("No template links yet.", style = IdentityText.supporting(), color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.shareRowEntry().padding(horizontal = 16.dp))
            return@Column
        }
        ConnectedList {
            shown.forEachIndexed { index, link ->
                val conditions = listOfNotNull("Password".takeIf { link.hasPassword }, link.expiresAt?.let { "Until ${dayMonth(it)}" })
                ShareListRow(
                    index = index,
                    count = shown.size,
                    headline = audienceShort(link.audience, state.organizationName),
                    supporting = AnnotatedString(conditions.ifEmpty { listOf("Created ${dayMonth(link.createdAt)}") }.joinToString(" · ")),
                    tags = linkStatusTag(link.status)?.let { label -> { ShareTag(label, TagTone.Warning) } },
                    leading = { LeadTile(audienceIcon(link.audience), TileTone.Tertiary) },
                    trailing = {
                        // A template link has no level: its row ends with the ⋮ alone (§1.7 "Row menus").
                        LinkMoreButton(
                            linkId = link.linkId,
                            expanded = state.openMenu == OpenMenu.LinkMore(link.linkId),
                            onOpen = { state.openMenu = OpenMenu.LinkMore(link.linkId) },
                            onDismiss = { state.openMenu = null },
                            actions = linkMoreActions(state, link),
                            modifier = Modifier.overhangEnd(4.dp),
                        )
                    },
                    onClick = { state.openLinkSettings(link) },
                    modifier = Modifier.testTag("type-template-link-${link.linkId}"),
                )
            }
        }
    }
}

