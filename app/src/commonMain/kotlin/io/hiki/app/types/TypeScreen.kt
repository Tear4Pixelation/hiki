package io.hiki.app.types

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.DisposableEffect
import io.hiki.app.editor.HistoryArea
import io.hiki.app.editor.PageEditor
import io.hiki.app.editor.PageEditorState
import io.hiki.core.model.descriptionPageIdOf
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hiki.app.icons.PropertySymbols
import io.hiki.app.icons.TypeEditorSymbols
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.properties.focusRing
import io.hiki.app.properties.hoverLayer
import io.hiki.app.properties.typeIcon
import io.hiki.app.theme.withThemeFontFamily
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.app.ui.menu.HikiMenuDefaults
import io.hiki.core.model.PageId
import io.hiki.core.model.TypeId
import io.hiki.storage.TypePage
import kotlinx.coroutines.launch

/**
 * A type's screen (spec "Type screen"): page-like but clearly a type. The header (icon button, editable name, the
 * "Type" label, "Used by N pages", ⋮), the properties, the type description and "Used by". [focusName]: a new type,
 * the caret goes into its empty name. [onGone] runs once the type no longer exists (deleted, its creation undone).
 *
 * The description is the session's block editor on the type's hidden description page (T1). The editor is a lazy list,
 * so the whole screen is that one list: the header, the properties and the description's heading are its header item,
 * "Used by" its footer item, the description's blocks the items in between (one scroll, and the editor keeps its
 * caret, drag-select, slash menu, formatting bar and undo). Without [description] (no session) and while it opens, the
 * screen is a plain column with the description's empty, read-only placeholder.
 */
@Composable
internal fun TypeScreen(
    state: TypeScreenState,
    focusName: Boolean,
    onOpenPage: (PageId) -> Unit,
    onOpenType: (TypeId) -> Unit,
    onGone: () -> Unit,
    horizontalPadding: Dp,
    topPadding: Dp,
    compact: Boolean,
    touch: Boolean,
    description: TypeDescriptionHost? = null,
    header: @Composable () -> Unit = {},
) {
    val registryLoaded = state.registry != null
    val type = state.type
    LaunchedEffect(registryLoaded, type == null) {
        if (registryLoaded && type == null) onGone()
    }
    if (type == null) return
    val coroutineScope = rememberCoroutineScope()
    var editor by remember { mutableStateOf<PageEditorState?>(null) }
    if (description != null) {
        LaunchedEffect(Unit) {
            val opened = description.editing.openTypeDescription(descriptionPageIdOf(state.typeId), state.editing.source.descriptionStore(state.typeId))
            // The screen opens with the workspace's history (the type's own changes); the description's once edited.
            description.editing.historyArea = HistoryArea.PageTree
            editor = opened
        }
        DisposableEffect(Unit) { onDispose { editor?.let(description.editing::close) } }
    }
    // ⋮ → Duplicate copies the description as stored: its pending text is written first.
    state.flushDescription = { editor?.flush() }
    // Working on the type itself (name, icon, properties, Used by) undoes in the workspace's history again.
    val workspaceFocus = Modifier.onFocusChanged { focus -> if (focus.hasFocus) description?.editing?.historyArea = HistoryArea.PageTree }
    val openEditor = editor
    // The Functions side sheet (ui-types.md "Functions reference"): it pushes the content on wide windows (its width as
    // the content's end margin) and overlays it at 900 dp and below; it slides in from the end.
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
        val sheetPushes = maxWidth > TypeMetrics.FunctionsSheetPushMinWidth
        val sheetInset = if (state.functionsOpen && sheetPushes) TypeMetrics.FunctionsSheetWidth else 0.dp
        Box(Modifier.fillMaxSize().padding(end = sheetInset).testTag(TypesTestTags.SCREEN)) {
            if (openEditor == null || description == null) {
                val usedByRequester = remember { BringIntoViewRequester() }
                Column(
                    Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(start = horizontalPadding, end = horizontalPadding, top = topPadding, bottom = TypeMetrics.ContentBottom),
                ) {
                    Column(Modifier.widthIn(max = TypeMetrics.ContentMaxWidth).fillMaxWidth()) {
                        TypeScreenTop(state, focusName, compact, touch, onOpenType, header, onUsedBy = { coroutineScope.launch { usedByRequester.bringIntoView() } })
                        DescriptionPlaceholder()
                        Spacer(Modifier.height(TypeMetrics.SectionTop))
                        UsedBySection(state, onOpenPage, Modifier.bringIntoViewRequester(usedByRequester))
                    }
                }
            } else {
                val listState = remember(openEditor) { LazyListState() }
                PageEditor(
                    editor = openEditor,
                    pageTitle = description.pageTitle,
                    onOpenPage = onOpenPage,
                    onHistoryShortcut = description.onHistoryShortcut,
                    contentPadding = PaddingValues(start = horizontalPadding, end = horizontalPadding, top = topPadding, bottom = TypeMetrics.ContentBottom),
                    linkablePages = description.linkablePages,
                    storedTitle = "",
                    header = {
                        Column(workspaceFocus) {
                            TypeScreenTop(
                                state, focusName, compact, touch, onOpenType, header,
                                onUsedBy = { coroutineScope.launch { listState.animateScrollToItem(listState.layoutInfo.totalItemsCount - 1) } },
                            )
                            Spacer(Modifier.height(TypeMetrics.DescriptionBlocksTop))
                        }
                    },
                    footer = { UsedBySection(state, onOpenPage, workspaceFocus) },
                    listState = listState,
                    endSpacing = TypeMetrics.DescriptionEndArea,
                    placeholder = TypeTexts.DESCRIPTION_PLACEHOLDER,
                    modifier = Modifier.testTag(TypesTestTags.DESCRIPTION_EDITOR),
                )
            }
        }
        val reducedMotion = LocalReducedMotion.current
        val motionScheme = MaterialTheme.motionScheme
        androidx.compose.animation.AnimatedVisibility(
            visible = state.functionsOpen,
            modifier = Modifier.align(Alignment.CenterEnd),
            enter = if (reducedMotion) androidx.compose.animation.EnterTransition.None else androidx.compose.animation.slideInHorizontally(motionScheme.defaultSpatialSpec()) { it },
            exit = if (reducedMotion) androidx.compose.animation.ExitTransition.None else androidx.compose.animation.slideOutHorizontally(motionScheme.fastSpatialSpec()) { it },
        ) {
            FunctionsSheet(state)
        }
    }
    TypeDialogs(state)
}

/** Above the description's text: the header, the properties and the description's heading. */
@Composable
private fun TypeScreenTop(
    state: TypeScreenState,
    focusName: Boolean,
    compact: Boolean,
    touch: Boolean,
    onOpenType: (TypeId) -> Unit,
    header: @Composable () -> Unit,
    onUsedBy: () -> Unit,
) {
    header()
    TypeHeader(state = state, focusName = focusName, onUsedBy = onUsedBy, onOpenType = onOpenType)
    Spacer(Modifier.height(TypeMetrics.PropertiesTop))
    PropertiesContainer(state, compact = compact, touch = touch, onOpenType = onOpenType)
    Spacer(Modifier.height(TypeMetrics.SectionTop))
    DescriptionHeading()
}

// region Header

@Composable
private fun TypeHeader(state: TypeScreenState, focusName: Boolean, onUsedBy: () -> Unit, onOpenType: (TypeId) -> Unit) {
    val type = state.type ?: return
    val colorScheme = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(TypeMetrics.HeadGap)) {
        Box(Modifier.padding(top = TypeMetrics.IconButtonTop)) {
            IconButtonBig(icon = type.icon, open = state.iconPickerOpen, onClick = { state.iconPickerOpen = !state.iconPickerOpen })
            if (state.iconPickerOpen) {
                IconPicker(
                    typeName = type.name,
                    current = type.icon,
                    onPick = state::setIcon,
                    onDismiss = { state.iconPickerOpen = false },
                )
            }
        }
        Column(Modifier.weight(1f)) {
            NameField(state, type.name, focusName)
            Spacer(Modifier.height(TypeMetrics.MetaTop))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(TypeMetrics.MetaGap),
                verticalArrangement = Arrangement.spacedBy(TypeMetrics.MetaGap),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                TypeLabel()
                val pageCount = state.pages?.size
                if (pageCount != null) UsedByLink(pageCount, onUsedBy)
            }
        }
        // The type's Share action (ui-share.md §2): opens the type share dialog where the app shares.
        io.hiki.app.sharing.LocalShareType.current?.let { shareType ->
            Box(Modifier.padding(top = TypeMetrics.MoreTop)) {
                io.hiki.app.sharing.ShareTopBarButton(compact = false, onClick = { shareType(state.typeId.value, type.name, state.pages?.size ?: 0) })
            }
        }
        Box(Modifier.padding(top = TypeMetrics.MoreTop)) { MoreMenu(state, onOpenType) }
    }
}

/**
 * The 56 dp icon button: 16 dp corners, 28 dp hovered or while the picker is open (fast spatial),
 * `secondaryContainer`, the type's icon at 32 dp.
 */
@Composable
private fun IconButtonBig(icon: String?, open: Boolean, onClick: () -> Unit) {
    val colorScheme = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val corner by animateDpAsState(
        if (hovered || open) TypeMetrics.IconButtonOpenCorner else TypeMetrics.IconButtonCorner,
        if (LocalReducedMotion.current) snap() else MaterialTheme.motionScheme.fastSpatialSpec(),
    )
    val shape = RoundedCornerShape(corner)
    Box(
        Modifier
            .size(TypeMetrics.IconButtonSize)
            .background(colorScheme.secondaryContainer, shape)
            .hoverLayer(interactionSource, shape, colorScheme.onSecondaryContainer, forced = open)
            .focusRing(interactionSource, shape)
            .clickable(interactionSource, indication = null, role = Role.Button, onClickLabel = "Change icon", onClick = onClick)
            .semantics { contentDescription = "Change icon" }
            .testTag(TypesTestTags.ICON_BUTTON),
        contentAlignment = Alignment.Center,
    ) {
        Icon(typeIcon(icon), null, tint = colorScheme.onSecondaryContainer, modifier = Modifier.size(TypeMetrics.IconButtonIcon))
    }
}

/**
 * The type's name as the editable title (32/40 SemiBold, caret `primary`); the stored name is the placeholder, so a new
 * type's empty field shows "Untitled type". Enter or blur renames; empty keeps the name.
 */
@Composable
private fun NameField(state: TypeScreenState, storedName: String, focusName: Boolean) {
    val colorScheme = MaterialTheme.colorScheme
    val focusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val interactionSource = remember { MutableInteractionSource() }
    val focused by interactionSource.collectIsFocusedAsState()
    var hadFocus by remember { mutableStateOf(false) }
    // The stored name changed elsewhere (undo, another device): the field follows unless it is being edited.
    LaunchedEffect(storedName) { if (!focused) state.resetName() }
    LaunchedEffect(Unit) {
        if (!focusName) return@LaunchedEffect
        withFrameNanos { }
        focusRequester.requestFocus()
    }
    val titleStyle = io.hiki.app.editor.pageTitleTextStyle()
    BasicTextField(
        state = state.nameField,
        textStyle = titleStyle.copy(color = colorScheme.onSurface),
        cursorBrush = SolidColor(colorScheme.primary),
        lineLimits = TextFieldLineLimits.SingleLine,
        interactionSource = interactionSource,
        modifier = Modifier
            .fillMaxWidth()
            .focusRequester(focusRequester)
            .testTag(TypesTestTags.NAME)
            .semantics { contentDescription = "Type name" }
            .onFocusChanged { focus ->
                if (focus.isFocused) {
                    hadFocus = true
                } else if (hadFocus) {
                    hadFocus = false
                    state.commitName()
                }
            }
            .onPreviewKeyEvent { event ->
                if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (event.key) {
                    Key.Enter, Key.NumPadEnter -> {
                        focusManager.clearFocus()
                        true
                    }
                    Key.Escape -> {
                        state.resetName()
                        focusManager.clearFocus()
                        true
                    }
                    else -> false
                }
            },
        decorator = { innerTextField ->
            Box {
                Text(
                    storedName,
                    style = titleStyle,
                    color = colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.alpha(if (state.nameField.text.isEmpty()) 1f else 0f).clearAndSetSemantics { },
                )
                innerTextField()
            }
        },
    )
}

/** The "Type" label: 24 dp, 6 dp corners, `tertiaryContainer`, `category` 16 dp + Label Small 12 sp medium. */
@Composable
private fun TypeLabel() {
    val colorScheme = MaterialTheme.colorScheme
    Row(
        Modifier
            .height(TypeMetrics.TypeLabelHeight)
            .background(colorScheme.tertiaryContainer, RoundedCornerShape(TypeMetrics.TypeLabelCorner))
            .padding(start = TypeMetrics.TypeLabelPaddingStart, end = TypeMetrics.TypeLabelPaddingEnd),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(TypeMetrics.TypeLabelGap),
    ) {
        Icon(PropertySymbols.Category, null, tint = colorScheme.onTertiaryContainer, modifier = Modifier.size(TypeMetrics.TypeLabelIcon))
        Text(
            "Type",
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.5.sp),
            color = colorScheme.onTertiaryContainer,
            maxLines = 1,
        )
    }
}

/** "Used by N pages" in `primary`, underlined on hover; scrolls to the "Used by" section. */
@Composable
private fun UsedByLink(pageCount: Int, onClick: () -> Unit) {
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val shape = RoundedCornerShape(4.dp)
    Text(
        TypeTexts.usedBy(pageCount),
        style = MaterialTheme.typography.bodyMedium.copy(textDecoration = if (hovered) TextDecoration.Underline else null),
        color = MaterialTheme.colorScheme.primary,
        maxLines = 1,
        modifier = Modifier
            .hoverable(interactionSource)
            .focusRing(interactionSource, shape)
            .clickable(interactionSource, indication = null, role = Role.Button, onClick = onClick)
            .testTag(TypesTestTags.USED_BY_LINK),
    )
}

/** ⋮: Duplicate (T5) and, in its own group, Delete type…. */
@Composable
private fun MoreMenu(state: TypeScreenState, onOpenType: (TypeId) -> Unit) {
    val colorScheme = MaterialTheme.colorScheme
    var open by remember { mutableStateOf(false) }
    val coroutineScope = rememberCoroutineScope()
    val interactionSource = remember { MutableInteractionSource() }
    Box {
        Box(
            Modifier
                .size(TypeMetrics.MoreButton)
                .hoverLayer(interactionSource, CircleShape, forced = open)
                .focusRing(interactionSource, CircleShape)
                .clickable(interactionSource, indication = null, role = Role.Button) { open = true }
                .semantics { contentDescription = "More" }
                .testTag(TypesTestTags.MORE),
            contentAlignment = Alignment.Center,
        ) {
            Icon(PropertySymbols.MoreVert, null, tint = colorScheme.onSurfaceVariant, modifier = Modifier.size(TypeMetrics.MoreIcon))
        }
        HikiMenu(expanded = open, onDismissRequest = { open = false }) {
            group {
                item(
                    "Duplicate",
                    leadingIcon = { Icon(TypeEditorSymbols.ContentCopy, null, modifier = Modifier.size(HikiMenuDefaults.IconSize)) },
                    onClick = {
                        open = false
                        coroutineScope.launch { state.duplicate()?.let(onOpenType) }
                    },
                )
            }
            group {
                item(
                    "Delete type…",
                    leadingIcon = { Icon(PropertySymbols.Delete, null, modifier = Modifier.size(HikiMenuDefaults.IconSize)) },
                    danger = true,
                    onClick = {
                        open = false
                        state.requestDelete()
                    },
                )
            }
        }
    }
}

// endregion

// region Description and "Used by"

/** A section's header: a 20 dp icon and Title Small `onSurfaceVariant`, 8 dp gap. */
@Composable
private fun SectionHeader(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, trailing: @Composable () -> Unit = {}) {
    val colorScheme = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth().padding(bottom = TypeMetrics.SectionHeaderPaddingBottom),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(TypeMetrics.SectionHeaderGap),
    ) {
        Icon(icon, null, tint = colorScheme.onSurfaceVariant, modifier = Modifier.size(TypeMetrics.SectionHeaderIcon))
        Text(title, style = MaterialTheme.typography.titleSmall, color = colorScheme.onSurfaceVariant, maxLines = 1)
        trailing()
    }
}

/** "Type description" (spec): the header with a 1 dp `outlineVariant` line under it; the block editor follows (T1). */
@Composable
private fun DescriptionHeading() {
    Column(Modifier.fillMaxWidth().testTag(TypesTestTags.DESCRIPTION)) {
        SectionHeader(PropertySymbols.Description, "Type description")
        HorizontalDivider(thickness = TypeMetrics.DividerThickness, color = MaterialTheme.colorScheme.outlineVariant)
    }
}

/** The description while its editor opens (or without a session): its placeholder, where the editor's text will be. */
@Composable
private fun DescriptionPlaceholder() {
    Box(Modifier.fillMaxWidth().heightIn(min = TypeMetrics.BlocksMinHeight).padding(vertical = TypeMetrics.BlocksPaddingVertical)) {
        Text(TypeTexts.DESCRIPTION_PLACEHOLDER, style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.outline)
    }
}

/**
 * "Used by N pages" (spec): `link`, the count and `⚠ K incomplete` in `error`; a segmented list of the pages
 * (`surfaceContainerLow`, 16 / 4 dp corners, 44 dp rows), incomplete ones marked; a click opens the page.
 */
@Composable
private fun UsedBySection(state: TypeScreenState, onOpenPage: (PageId) -> Unit, modifier: Modifier) {
    val colorScheme = MaterialTheme.colorScheme
    val pages = state.pages ?: return
    val incomplete = pages.count { it.incomplete }
    Column(modifier.fillMaxWidth().testTag(TypesTestTags.USED_BY)) {
        SectionHeader(TypeEditorSymbols.Link, TypeTexts.usedBy(pages.size)) {
            if (incomplete > 0) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(TypeMetrics.WarnGap)) {
                    Icon(PropertySymbols.Warning, null, tint = colorScheme.error, modifier = Modifier.size(TypeMetrics.WarnIcon))
                    Text(TypeTexts.incomplete(incomplete), style = MaterialTheme.typography.titleSmall, color = colorScheme.error, maxLines = 1)
                }
            }
        }
        if (pages.isEmpty()) {
            Text(TypeTexts.NOT_USED, style = MaterialTheme.typography.bodySmall, color = colorScheme.onSurfaceVariant)
            return@Column
        }
        Column(verticalArrangement = Arrangement.spacedBy(TypeMetrics.ListGap)) {
            pages.forEachIndexed { index, page ->
                UsedByRow(page, segmentShape(index, pages.size, TypeMetrics.ListOuterCorner, TypeMetrics.ListInnerCorner)) { onOpenPage(page.pageId) }
            }
        }
    }
}

@Composable
private fun UsedByRow(page: TypePage, shape: RoundedCornerShape, onClick: () -> Unit) {
    val colorScheme = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = TypeMetrics.UsedRowMinHeight)
            .background(colorScheme.surfaceContainerLow, shape)
            .hoverLayer(interactionSource, shape)
            .focusRing(interactionSource, shape)
            .clickable(interactionSource, indication = null, role = Role.Button, onClick = onClick)
            .padding(horizontal = TypeMetrics.UsedRowPaddingHorizontal)
            .testTag(TypesTestTags.usedByRow(page.title)),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(TypeMetrics.UsedRowGap),
    ) {
        Icon(PropertySymbols.Description, null, tint = colorScheme.onSurfaceVariant, modifier = Modifier.size(TypeMetrics.UsedRowIcon))
        Text(page.title, style = MaterialTheme.typography.bodyMedium, color = colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
        if (page.incomplete) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(TypeMetrics.WarnGap)) {
                Icon(PropertySymbols.Warning, null, tint = colorScheme.error, modifier = Modifier.size(TypeMetrics.BadIcon))
                Text("missing required properties", style = MaterialTheme.typography.bodySmall, color = colorScheme.error, maxLines = 1)
            }
        }
    }
}

// endregion
