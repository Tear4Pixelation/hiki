package io.hiki.app.search

import androidx.compose.animation.animateColorAsState
import io.hiki.app.platform.rebindLostTextInput
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.runtime.key
import androidx.compose.ui.draw.drawBehind
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.updateTransition
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.KeyboardActionHandler
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.FirstBaseline
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.util.fastForEach
import io.hiki.app.icons.PropertySymbols
import io.hiki.app.icons.SearchSymbols
import io.hiki.app.shell.ShellShortcut
import io.hiki.app.shell.shellShortcutFor
import io.hiki.app.sidebar.InputKind
import io.hiki.app.sidebar.PageId
import io.hiki.app.sidebar.SidebarNode
import io.hiki.app.properties.typeIcon
import io.hiki.core.markdown.TextRange
import io.hiki.core.model.TypeId
import io.hiki.core.search.ActiveToken
import io.hiki.core.search.FilterKind
import io.hiki.core.search.QueryGrammar
import io.hiki.core.search.SearchQueries
import io.hiki.core.search.TextSearch
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/** Test tags of the search overlay (desktop UI tests). */
object SearchTestTags {
    const val FIELD = "search-field"
    const val BAR = "search-bar"
    const val RESULTS = "search-results"
    const val SCRIM = "search-scrim"
    const val CREATE_PAGE = "search-create-page"
    const val FILTER_CHIP = "search-filter-chip"
    const val FILTER_CHIP_REMOVE = "search-filter-chip-remove"
}

/** The measurements of hiki/docs/ui-search.md; everything the overlay draws comes from here. */
internal object SearchMetrics {
    val MaxWidth: Dp = 680.dp
    val SideMargin: Dp = 16.dp
    val Top: Dp = 72.dp
    val NarrowTop: Dp = 12.dp

    /** Windows narrower than this put search 12 dp from the top (spec "Structure"). */
    val NarrowWindowWidth: Dp = 760.dp
    val OuterCorner: Dp = 28.dp
    val InnerCorner: Dp = 4.dp
    val Gap: Dp = 2.dp
    const val LightScrimAlpha: Float = 0.32f
    const val DarkScrimAlpha: Float = 0.5f

    val BarHeight: Dp = 56.dp

    /** The bar's end inset, and the leading icon's distance from the start (the 40 dp button starts 4 dp in). */
    val BarInset: Dp = 12.dp
    val LeadingButtonSize: Dp = 40.dp
    val LeadingButtonStart: Dp = 4.dp
    val BarIconSize: Dp = 24.dp

    /** The bar's flex gap of the reference: between the button, the field, the Tab cap and the chips. */
    val BarItemGap: Dp = 4.dp
    val TabCapMargin: Dp = 4.dp
    const val TabCapAlpha: Float = 0.8f
    const val PlaceholderAlpha: Float = 0.72f
    const val StateLayerAlpha: Float = 0.08f

    val ChipHeight: Dp = 32.dp
    val ChipCorner: Dp = 8.dp
    val ChipGap: Dp = 4.dp
    val ChipPadding: Dp = 12.dp
    val SelectedChipStartPadding: Dp = 8.dp
    val ChipIconSize: Dp = 18.dp

    /** The check icon's slot when selected: the icon plus the 4 dp before the label (the reference's gap). */
    val ChipIconSlot: Dp = 22.dp

    // Filter chips (hiki/docs/ui-search-filters.md "Filter chips in the bar"): outlined M3 input chips.
    val FilterChipOutline: Dp = 1.dp
    const val FilterChipOutlineAlpha: Float = 0.38f
    val FilterChipStart: Dp = 8.dp
    val FilterChipIconGap: Dp = 4.dp
    val FilterChipCloseGap: Dp = 8.dp
    val FilterChipEnd: Dp = 8.dp

    /** The hover circle around the 18 dp `close` (7 dp beyond it on each side, as the reference). */
    val FilterChipCloseTarget: Dp = 32.dp

    /** From the last chip to the text. */
    val FilterTextGap: Dp = 8.dp

    /** The text keeps at least this width when chips fill the bar (they scroll away; proposed). */
    val FilterFieldMinWidth: Dp = 96.dp
    const val FilterChipEnterScale: Float = 0.8f

    const val SqueezeScale: Float = 0.97f
    const val SqueezeMillis: Int = 90

    /** The reference's fast effects curve (`cubic-bezier(.31,.94,.34,1)`), for the squeeze's timed 90 ms. */
    val FastEffectsEasing: CubicBezierEasing = CubicBezierEasing(0.31f, 0.94f, 0.34f, 1f)

    val ResultsPadding: Dp = 4.dp
    val MaxScrollHeight: Dp = 520.dp

    /** The scroll area never comes closer than this to the window's full height. */
    val ScrollHeightReserve: Dp = 240.dp

    val RowMinHeight: Dp = 56.dp
    val RowVerticalPadding: Dp = 8.dp
    val RowHorizontalPadding: Dp = 16.dp
    val RowGap: Dp = 2.dp
    val RowCorner: Dp = 4.dp
    val SelectedRowCorner: Dp = 12.dp
    val RowIconSize: Dp = 24.dp
    val RowIconGap: Dp = 16.dp
    val ReturnIconSize: Dp = 20.dp
    const val SelectedReturnAlpha: Float = 0.8f
    const val SelectedSecondaryAlpha: Float = 0.85f
    val MinimumPathWidth: Dp = 48.dp
    val UnderlineThickness: Dp = 2.dp
    val UnderlineOffset: Dp = 3.dp

    val HeaderTop: Dp = 12.dp
    val HeaderBottom: Dp = 6.dp
    val HeaderSide: Dp = 16.dp
    val HeaderCountGap: Dp = 8.dp
    const val HeaderCountAlpha: Float = 0.7f
    val MessageVerticalPadding: Dp = 28.dp
    val MessageHorizontalPadding: Dp = 16.dp

    const val ResultsDelayMillis: Long = 60
    const val RowsDelayMillis: Long = 120
    const val RowStaggerMillis: Long = 30
    const val BarStartScale: Float = 0.94f
    const val RowStartScale: Float = 0.88f
    const val ClosedScale: Float = 0.96f
    val ClosedOffset: Dp = (-8).dp
}

/**
 * Global page search over the whole app (hiki/docs/ui-search.md): the scrim, the search bar and the results, joined
 * like a split button. [onOpenPage] opens a page (search closes afterwards); [onDismiss] closes without opening one
 * (Esc, the scrim, `arrow_back`, Ctrl+K).
 */
@Composable
fun SearchOverlay(
    state: SearchState,
    source: PageSearchSource,
    tree: List<SidebarNode>,
    recentPageIds: List<PageId>,
    inputKind: InputKind,
    /** Visits per page on this device, for "Most visited". */
    visitCounts: Map<PageId, Int> = emptyMap(),
    onOpenPage: (PageId) -> Unit,
    onDismiss: () -> Unit,
    /** Ctrl+K and the other shell shortcuts typed in the field on platforms without a window-level key hook. */
    onShellShortcut: (ShellShortcut) -> Boolean = { false },
    /** Every live type for the Types scope and All's strong matches (hiki/docs/ui-types.md "Search"); null: no types. */
    typeSource: (suspend () -> List<TypeSearchEntry>)? = null,
    /** Opens a type's screen (search closes afterwards). */
    onOpenType: (TypeId) -> Unit = {},
    /**
     * "Create page “query”": creates a top-level page with that title, and the chips' tags and types
     * (hiki/docs/ui-search-filters.md), and opens it; null: no such row.
     */
    onCreatePage: ((title: String, filters: List<SearchFilter>) -> Unit)? = null,
    /** A content hit with its block (search closes afterwards); null: such hits open their page like any. */
    onOpenBlock: ((PageId, io.hiki.core.model.BlockId) -> Unit)? = null,
) {
    val actions = SearchActions(onOpenPage, onOpenType, onCreatePage, onSuggestion = state::commitSuggestion, filters = { state.filters }, onOpenBlock = onOpenBlock)
    val motionScheme = MaterialTheme.motionScheme
    val transition = updateTransition(state.isOpen, label = "search")
    // Closed, only the text field stays composed (zero-sized, clipped, without semantics), so opening can focus it at
    // once and the first keys typed after Ctrl+K land in it, not in the editor.
    val isVisible = transition.currentState || transition.targetState

    val index = remember(tree) { SearchTreeIndex(tree) }
    // The rows follow the query, the scope, the tree, the recent and the most visited pages; the newest query wins.
    // The tags and types filter tokens complete to (and the chips' labels), loaded on each opening.
    if (isVisible) LaunchedEffect(state, source, state.openCount) {
        state.vocabulary = FilterVocabulary(source.workspaceTags(), typeSource?.invoke().orEmpty())
    }
    // The rows follow the query, the chips, the scope, the tree, the recent and the most visited pages; the newest
    // query wins. While a filter token is typed the rows are its suggestions (hiki/docs/ui-search-filters.md, A).
    if (isVisible) LaunchedEffect(state, source, index, recentPageIds, visitCounts) {
        snapshotFlow { SearchInput(state.query.text.toString(), state.activeToken, state.scope, state.filters, state.vocabulary) }
            .distinctUntilChanged()
            .collectLatest { input ->
                val token = input.token
                if (token != null) {
                    val suggestions = filterSuggestions(token, input.vocabulary.tags, input.vocabulary.types, input.filters)
                    state.showItems(buildSuggestionList(token, suggestions))
                    return@collectLatest
                }
                val scope = input.scope
                val query = TextSearch.normalizeQuery(input.text)
                val parsedQuery = SearchQueries.parse(query, QueryGrammar.Search)
                val filters = if (scope == SearchScope.Types) emptyList() else input.filters
                // One store request (hiki/docs/ui-search-filters.md "Store"): the content terms and the chips (tags by
                // name, types by id); with chips it also lists the pages passing them, which narrow the title hits.
                val contentTerms = if (scope.includesContent) parsedQuery.contentTerms else emptyList()
                val hits = if (contentTerms.isEmpty() && filters.isEmpty()) SearchHits.None else source.search(pageSearchRequest(contentTerms, filters))
                val candidates = if (filters.isEmpty()) null else hits.filteredPages.orEmpty()
                val titleHits = if (scope.includesTitles && !parsedQuery.hasNoTerms) SearchRanking.titleHits(parsedQuery, index, candidates) else emptyList()
                // Pages no longer in the tree are dropped; title hits are dropped from content under All (buildSearchList).
                val contentHits = hits.contentHits.filter { it.pageId in index }
                val wantsTypes = scope == SearchScope.Types || (scope == SearchScope.All && query.isNotEmpty())
                val types = if (wantsTypes) typeSource?.invoke().orEmpty() else input.vocabulary.types
                // Saved views (D11): All only, by name (proposed).
                val savedViews = if (scope == SearchScope.All && query.isNotEmpty()) source.searchSavedViews(query) else emptyList()
                state.showItems(
                    buildSearchList(
                        query, scope, titleHits, contentHits, index, recentPageIds, visitCounts, types,
                        offerCreatePage = onCreatePage != null,
                        savedViews = savedViews,
                        filters = filters,
                        filteredPageIds = candidates,
                    ),
                )
            }
    }
    LaunchedEffect(state) {
        var previousText = state.query.text.toString()
        snapshotFlow { state.query.text.toString() }.distinctUntilChanged().collect { text ->
            if (text == previousText) return@collect
            // A space right after a full tag or type name, or pasted `#tag` / `type:Name` text, turns into chips (that
            // edit changes the text again).
            if (!state.commitOnSpace(previousText) && !state.commitPastedFilters(previousText)) state.onQueryChanged()
            previousText = state.query.text.toString()
        }
    }

    val isDark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val scrimAlpha by transition.animateFloat(transitionSpec = { motionScheme.fastEffectsSpec() }, label = "scrim") { open ->
        if (!open) 0f else if (isDark) SearchMetrics.DarkScrimAlpha else SearchMetrics.LightScrimAlpha
    }
    // Closing: the whole search fades, scales to 0.96 and moves 8 dp up. Opening has its own entry (below).
    val closingAlpha by transition.animateFloat(
        transitionSpec = { if (targetState) snap() else motionScheme.fastEffectsSpec() },
        label = "closing alpha",
    ) { open -> if (open) 1f else 0f }
    val closingProgress by transition.animateFloat(
        transitionSpec = { if (targetState) snap() else motionScheme.fastSpatialSpec() },
        label = "closing transform",
    ) { open -> if (open) 0f else 1f }

    Box(if (isVisible) Modifier.fillMaxSize() else Modifier.size(0.dp).clipToBounds().clearAndSetSemantics { }) {
        if (isVisible) {
            Box(
                Modifier
                    .fillMaxSize()
                    .testTag(SearchTestTags.SCRIM)
                    .graphicsLayer { alpha = scrimAlpha }
                    .background(Color.Black)
                    .then(if (state.isOpen) Modifier.blockingTap(onDismiss) else Modifier),
            )
        }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val width = minOf(SearchMetrics.MaxWidth, maxWidth - SearchMetrics.SideMargin * 2).coerceAtLeast(0.dp)
            val top = if (maxWidth < SearchMetrics.NarrowWindowWidth) SearchMetrics.NarrowTop else SearchMetrics.Top
            val maxScrollHeight = minOf(SearchMetrics.MaxScrollHeight, maxHeight - SearchMetrics.ScrollHeightReserve)
                .coerceAtLeast(SearchMetrics.RowMinHeight)
            Column(
                Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = top)
                    .width(width)
                    .graphicsLayer {
                        alpha = closingAlpha
                        val scale = 1f - (1f - SearchMetrics.ClosedScale) * closingProgress
                        scaleX = scale
                        scaleY = scale
                        translationY = SearchMetrics.ClosedOffset.toPx() * closingProgress
                        transformOrigin = TransformOrigin(0.5f, 0f)
                    },
            ) {
                SearchBar(state, inputKind, attached = state.items.isNotEmpty(), onDismiss, actions, onShellShortcut)
                if (isVisible) {
                    Spacer(Modifier.height(SearchMetrics.Gap))
                    SearchResults(state, maxScrollHeight, actions)
                }
            }
        }
    }
}

/** Consumes every pointer event (nothing below reacts) and calls [onTap] for a press released inside. */
internal fun Modifier.blockingTap(onTap: () -> Unit): Modifier = pointerInput(onTap) {
    awaitEachGesture {
        val down = awaitFirstDown(requireUnconsumed = false)
        down.consume()
        val up = waitForUpOrCancellation()
        if (up != null) {
            up.consume()
            onTap()
        }
    }
}

/** The fade + scale entry of the bar (0 ms) and the rows (120 ms + 30 ms per row), keyed by the opening. */
@Composable
internal fun rememberEntry(openCount: Int, plays: Boolean, delayMillis: Long, startScale: Float): Pair<Animatable<Float, *>, Animatable<Float, *>> {
    val motionScheme = MaterialTheme.motionScheme
    val alpha = remember(openCount) { Animatable(if (plays) 0f else 1f) }
    val scale = remember(openCount) { Animatable(if (plays) startScale else 1f) }
    if (plays) {
        LaunchedEffect(openCount) {
            delay(delayMillis)
            launch { alpha.animateTo(1f, motionScheme.fastEffectsSpec()) }
            scale.animateTo(1f, motionScheme.fastSpatialSpec())
        }
    }
    return alpha to scale
}

@Composable
private fun SearchBar(
    state: SearchState,
    inputKind: InputKind,
    attached: Boolean,
    onDismiss: () -> Unit,
    actions: SearchActions,
    onShellShortcut: (ShellShortcut) -> Boolean,
) {
    val colorScheme = MaterialTheme.colorScheme
    val motionScheme = MaterialTheme.motionScheme
    val (entryAlpha, entryScale) = rememberEntry(state.openCount, plays = true, delayMillis = 0, startScale = SearchMetrics.BarStartScale)
    val bottomCorner by animateDpAsState(
        targetValue = if (attached) SearchMetrics.InnerCorner else SearchMetrics.OuterCorner,
        animationSpec = motionScheme.fastSpatialSpec(),
    )
    val barShape = RoundedCornerShape(SearchMetrics.OuterCorner, SearchMetrics.OuterCorner, bottomCorner.coerceAtLeast(0.dp), bottomCorner.coerceAtLeast(0.dp))
    val chipFill = colorScheme.onPrimaryContainer.copy(alpha = SearchMetrics.StateLayerAlpha).compositeOver(colorScheme.primaryContainer)
    LaunchedEffect(state.openCount) { if (state.isOpen) state.focusField() }
    // Adding or removing a chip squeezes the whole bar to 0.97 (90 ms, fast effects), then it springs back (fast
    // spatial); a graphics layer, so the results don't move (hiki/docs/ui-search-filters.md "Bar squeeze").
    val squeeze = remember { Animatable(1f) }
    LaunchedEffect(state) {
        snapshotFlow { state.filterChangeCount }.drop(1).collectLatest {
            squeeze.animateTo(SearchMetrics.SqueezeScale, tween(SearchMetrics.SqueezeMillis, easing = SearchMetrics.FastEffectsEasing))
            squeeze.animateTo(1f, motionScheme.fastSpatialSpec())
        }
    }

    fun openSelected() {
        state.selectedRow?.let(actions::choose)
    }

    CompositionLocalProvider(LocalContentColor provides colorScheme.onPrimaryContainer) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(SearchMetrics.BarHeight)
                .testTag(SearchTestTags.BAR)
                .graphicsLayer {
                    alpha = entryAlpha.value
                    scaleX = entryScale.value
                    scaleY = entryScale.value
                    transformOrigin = TransformOrigin(0.5f, 1f)
                }
                .graphicsLayer {
                    scaleX = squeeze.value
                    scaleY = squeeze.value
                    transformOrigin = TransformOrigin.Center
                }
                .background(colorScheme.primaryContainer, barShape)
                .padding(start = SearchMetrics.LeadingButtonStart, end = SearchMetrics.BarInset),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LeadingButton(
                isClearing = state.hasQuery,
                onClose = onDismiss,
                onClear = { state.clearQuery() },
            )
            Spacer(Modifier.width(SearchMetrics.BarItemGap))
            ChipsAndField(state, Modifier.weight(1f).fillMaxHeight()) { fieldModifier ->
            BasicTextField(
                state = state.query,
                // Fast typing on the web can land a key at an older caret (StaleWebCaret): put back at the field's caret.
                inputTransformation = io.hiki.app.platform.StaleCaretRepair(state.query),
                modifier = fieldModifier
                    .rebindLostTextInput(state.query)
                    .fillMaxHeight()
                    .testTag(SearchTestTags.FIELD)
                    .focusRequester(state.fieldFocusRequester)
                    .focusProperties { canFocus = state.isOpen }
                    .onPreviewKeyEvent { event ->
                        if (event.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        shellShortcutFor(event)?.let { shortcut -> return@onPreviewKeyEvent onShellShortcut(shortcut) }
                        // A chip selected by the keyboard (hiki/docs/ui-search-filters.md "Keyboard").
                        if (state.selectedFilterIndex >= 0) {
                            when (event.key) {
                                Key.Backspace, Key.Delete -> state.removeFilter(state.selectedFilterIndex)
                                Key.DirectionLeft -> state.moveFilterSelection(forward = false)
                                Key.DirectionRight -> state.moveFilterSelection(forward = true)
                                Key.Escape -> {
                                    onDismiss()
                                }
                                // Typing (or any other key) deselects it and goes on as usual.
                                else -> {
                                    if (event.key !in ModifierKeys) state.deselectFilter()
                                    return@onPreviewKeyEvent handleFieldKey(event, state, onDismiss, actions)
                                }
                            }
                            return@onPreviewKeyEvent true
                        }
                        val selection = state.query.selection
                        val atStart = selection.collapsed && selection.start == 0
                        if (atStart && (event.key == Key.Backspace || event.key == Key.DirectionLeft) && state.selectLastFilter()) {
                            return@onPreviewKeyEvent true
                        }
                        handleFieldKey(event, state, onDismiss, actions)
                    },
                textStyle = MaterialTheme.typography.bodyLarge.copy(color = colorScheme.onPrimaryContainer),
                cursorBrush = SolidColor(colorScheme.primary),
                lineLimits = TextFieldLineLimits.SingleLine,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                onKeyboardAction = KeyboardActionHandler { openSelected() },
                decorator = { innerField ->
                    Box(Modifier.fillMaxHeight(), contentAlignment = Alignment.CenterStart) {
                        // The placeholder is hidden while there are chips.
                        if (state.query.text.isEmpty() && state.filters.isEmpty()) {
                            Text(
                                text = if (state.scope == SearchScope.Types) "Search types" else "Search pages",
                                style = MaterialTheme.typography.bodyLarge,
                                color = colorScheme.onPrimaryContainer.copy(alpha = SearchMetrics.PlaceholderAlpha),
                                maxLines = 1,
                            )
                        }
                        innerField()
                    }
                },
            )
            }
            if (inputKind == InputKind.Pointer) {
                Spacer(Modifier.width(SearchMetrics.BarItemGap + SearchMetrics.TabCapMargin))
                TabCap(chipFill)
                Spacer(Modifier.width(SearchMetrics.TabCapMargin + SearchMetrics.BarItemGap))
            } else {
                Spacer(Modifier.width(SearchMetrics.BarItemGap))
            }
            ScopeChips(state.scope, chipFill, onClick = { state.clickScope(it) })
        }
    }
}

/** Keys that only modify others: pressing one with a chip selected keeps it selected. */
private val ModifierKeys: Set<Key> = setOf(
    Key.ShiftLeft, Key.ShiftRight, Key.CtrlLeft, Key.CtrlRight, Key.AltLeft, Key.AltRight, Key.MetaLeft, Key.MetaRight,
)

/**
 * The field's keys without a selected chip: Esc closes in one press (also while suggesting); ↑/↓ move the selection;
 * Enter chooses the selected row (a suggestion makes a chip); Tab completes the selected suggestion while a token is
 * typed and otherwise cycles the scope (it never leaves the field).
 */
private fun handleFieldKey(event: androidx.compose.ui.input.key.KeyEvent, state: SearchState, onDismiss: () -> Unit, actions: SearchActions): Boolean {
    when (event.key) {
        Key.Escape -> onDismiss()
        Key.DirectionDown -> state.moveSelection(1)
        Key.DirectionUp -> state.moveSelection(-1)
        Key.Enter, Key.NumPadEnter -> state.selectedRow?.let(actions::choose)
        Key.Tab -> {
            val selected = state.selectedRow
            if (state.activeToken != null && selected is SearchListItem.Suggestion) actions.choose(selected) else state.cycleScope(forward = !event.isShiftPressed)
        }
        else -> return false
    }
    return true
}

/**
 * The chips, then the text field ([field], given the modifier for its width), scrolling sideways together when wider
 * than the bar. The field takes the room the chips leave (at least [SearchMetrics.FilterFieldMinWidth]) and scrolls
 * its own text, so the caret stays in view; a chip selected by the keyboard is scrolled into view.
 */
@Composable
private fun ChipsAndField(state: SearchState, modifier: Modifier, field: @Composable (Modifier) -> Unit) {
    val scrollState = rememberScrollState()
    val density = LocalDensity.current
    val chipOffsets = remember { HashMap<Int, IntRange>() }
    // Typing or a new chip: back to the text; a selected chip: into view.
    LaunchedEffect(state.selectedFilterIndex, state.filters.size) {
        withFrameNanos { }
        val selected = chipOffsets[state.selectedFilterIndex]
        when {
            selected == null -> scrollState.animateScrollTo(scrollState.maxValue)
            selected.first < scrollState.value -> scrollState.animateScrollTo(selected.first)
            selected.last > scrollState.value + scrollState.viewportSize -> scrollState.animateScrollTo(selected.last - scrollState.viewportSize)
        }
    }
    // The bar's room for chips and text, recorded while measuring (not BoxWithConstraints: subcomposing the field
    // would attach its focus requester too late for opening to focus it).
    val viewport = remember { IntArray(1) }
    Box(
        modifier.layout { measurable, constraints ->
            viewport[0] = constraints.maxWidth
            val placeable = measurable.measure(constraints)
            layout(placeable.width, placeable.height) { placeable.place(0, 0) }
        },
    ) {
        Layout(
            content = {
                val types = state.vocabulary.types
                state.filters.forEachIndexed { filterIndex, filter ->
                    key(filter) {
                        FilterChip(
                            label = SearchText.filterLabel(filter, types),
                            icon = when (filter) {
                                is SearchFilter.Tag -> PropertySymbols.Tag
                                is SearchFilter.Type -> typeIcon(types.firstOrNull { it.typeId == filter.typeId }?.icon)
                            },
                            isSelected = filterIndex == state.selectedFilterIndex,
                            isEntering = filter == state.enteringFilter,
                            onSelect = { state.selectFilter(filterIndex) },
                            onRemove = { state.removeFilter(filterIndex) },
                        )
                    }
                }
                field(Modifier)
            },
            modifier = Modifier.fillMaxHeight().horizontalScroll(scrollState),
        ) { measurables, constraints ->
            val chipGap = with(density) { SearchMetrics.ChipGap.roundToPx() }
            val textGap = with(density) { SearchMetrics.FilterTextGap.roundToPx() }
            val minField = with(density) { SearchMetrics.FilterFieldMinWidth.roundToPx() }
            val chipPlaceables = measurables.dropLast(1).map { it.measure(Constraints()) }
            var chipsWidth = chipPlaceables.sumOf { it.width } + chipGap * (chipPlaceables.size - 1).coerceAtLeast(0)
            if (chipPlaceables.isNotEmpty()) chipsWidth += textGap
            val fieldWidth = (viewport[0] - chipsWidth).coerceAtLeast(if (chipPlaceables.isEmpty()) 0 else minField)
            val height = constraints.maxHeight
            val fieldPlaceable = measurables.last().measure(Constraints.fixed(fieldWidth, height))
            layout(chipsWidth + fieldWidth, height) {
                var x = 0
                chipOffsets.clear()
                chipPlaceables.forEachIndexed { chipIndex, placeable ->
                    chipOffsets[chipIndex] = x..(x + placeable.width)
                    placeable.place(x, (height - placeable.height) / 2)
                    x += placeable.width + chipGap
                }
                fieldPlaceable.place(chipsWidth, 0)
            }
        }
    }
}

/**
 * A filter chip (hiki/docs/ui-search-filters.md): an outlined M3 input chip, 32 dp, 8 dp corners, 1 dp outline
 * (`onPrimaryContainer` 38 %), 18 dp leading icon, Label Large, 18 dp trailing `close` that removes it. Selected (by
 * the keyboard or a click): filled `secondaryContainer`, no outline. A new chip scales in from 0.8 and fades.
 */
@Composable
private fun FilterChip(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    isSelected: Boolean,
    isEntering: Boolean,
    onSelect: () -> Unit,
    onRemove: () -> Unit,
) {
    val colorScheme = MaterialTheme.colorScheme
    val motionScheme = MaterialTheme.motionScheme
    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()
    val closeInteraction = remember { MutableInteractionSource() }
    val isCloseHovered by closeInteraction.collectIsHoveredAsState()
    val restingContent = LocalContentColor.current
    val container by animateColorAsState(
        targetValue = when {
            isSelected -> colorScheme.secondaryContainer
            isHovered -> restingContent.copy(alpha = SearchMetrics.StateLayerAlpha)
            else -> restingContent.copy(alpha = 0f)
        },
        animationSpec = motionScheme.fastEffectsSpec(),
    )
    val content by animateColorAsState(if (isSelected) colorScheme.onSecondaryContainer else restingContent, motionScheme.fastEffectsSpec())
    val outline by animateColorAsState(
        targetValue = colorScheme.onPrimaryContainer.copy(alpha = if (isSelected) 0f else SearchMetrics.FilterChipOutlineAlpha),
        animationSpec = motionScheme.fastEffectsSpec(),
    )
    val enterScale = remember { Animatable(if (isEntering) SearchMetrics.FilterChipEnterScale else 1f) }
    val enterAlpha = remember { Animatable(if (isEntering) 0f else 1f) }
    if (isEntering) {
        LaunchedEffect(Unit) {
            launch { enterAlpha.animateTo(1f, motionScheme.fastEffectsSpec()) }
            enterScale.animateTo(1f, motionScheme.fastSpatialSpec())
        }
    }
    val shape = RoundedCornerShape(SearchMetrics.ChipCorner)
    Row(
        modifier = Modifier
            .graphicsLayer {
                alpha = enterAlpha.value
                scaleX = enterScale.value
                scaleY = enterScale.value
            }
            .height(SearchMetrics.ChipHeight)
            .background(container, shape)
            .border(SearchMetrics.FilterChipOutline, outline, shape)
            .hoverable(interactionSource)
            .pointerInput(onSelect) { tapWithoutFocus(onSelect) }
            .semantics(mergeDescendants = true) {
                role = Role.Button
                selected = isSelected
                onClick { onSelect(); true }
            }
            .testTag(SearchTestTags.FILTER_CHIP)
            .padding(start = SearchMetrics.FilterChipStart, end = SearchMetrics.FilterChipEnd),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, contentDescription = null, tint = content, modifier = Modifier.size(SearchMetrics.ChipIconSize))
        Spacer(Modifier.width(SearchMetrics.FilterChipIconGap))
        Text(text = label, style = MaterialTheme.typography.labelLarge, color = content, maxLines = 1, softWrap = false)
        Spacer(Modifier.width(SearchMetrics.FilterChipCloseGap))
        Box(
            modifier = Modifier
                .size(SearchMetrics.ChipIconSize)
                .drawBehind {
                    if (isCloseHovered) drawCircle(content.copy(alpha = SearchMetrics.StateLayerAlpha), radius = SearchMetrics.FilterChipCloseTarget.toPx() / 2)
                }
                .hoverable(closeInteraction)
                .pointerInput(onRemove) { tapWithoutFocus(onRemove) }
                // Its own node (not merged into the chip's), so the chip's click and this one stay apart.
                .testTag(SearchTestTags.FILTER_CHIP_REMOVE)
                .semantics(mergeDescendants = true) {
                    role = Role.Button
                    contentDescription = "Remove $label"
                    onClick { onRemove(); true }
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(PropertySymbols.Close, contentDescription = null, tint = content, modifier = Modifier.size(SearchMetrics.ChipIconSize))
        }
    }
}

/** `arrow_back` (empty query: closes) or filled `cancel` (clears), swapped with a rotate + scale (spec "Leading slot"). */
@Composable
internal fun LeadingButton(isClearing: Boolean, onClose: () -> Unit, onClear: () -> Unit, subject: String = "search") {
    val motionScheme = MaterialTheme.motionScheme
    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()
    val stateLayer by animateColorAsState(
        targetValue = LocalContentColor.current.copy(alpha = if (isHovered) SearchMetrics.StateLayerAlpha else 0f),
        animationSpec = motionScheme.fastEffectsSpec(),
    )
    val clearProgress by animateFloatAsState(if (isClearing) 1f else 0f, motionScheme.fastSpatialSpec())
    val clearAlpha by animateFloatAsState(if (isClearing) 1f else 0f, motionScheme.fastEffectsSpec())
    val action = if (isClearing) onClear else onClose
    Box(
        modifier = Modifier
            .size(SearchMetrics.LeadingButtonSize)
            .clip(CircleShape)
            .background(stateLayer)
            .hoverable(interactionSource)
            .pointerInput(action) { tapWithoutFocus(action) }
            .semantics {
                role = Role.Button
                contentDescription = if (isClearing) "Clear $subject" else "Close $subject"
                onClick { action(); true }
            },
        contentAlignment = Alignment.Center,
    ) {
        // The outgoing icon goes to 0 %, scale 0.5 and ±90°; the incoming one comes from the other side.
        Icon(
            imageVector = SearchSymbols.ArrowBack,
            contentDescription = null,
            modifier = Modifier.size(SearchMetrics.BarIconSize).graphicsLayer {
                alpha = 1f - clearAlpha
                rotationZ = -90f * clearProgress
                val scale = 1f - 0.5f * clearProgress
                scaleX = scale
                scaleY = scale
            },
        )
        Icon(
            imageVector = SearchSymbols.CancelFilled,
            contentDescription = null,
            modifier = Modifier.size(SearchMetrics.BarIconSize).graphicsLayer {
                alpha = clearAlpha
                rotationZ = 90f * (1f - clearProgress)
                val scale = 0.5f + 0.5f * clearProgress
                scaleX = scale
                scaleY = scale
            },
        )
    }
}

/** A click that never moves the focus (the text field keeps it, as the reference's `mousedown` preventDefault). */
internal suspend fun androidx.compose.ui.input.pointer.PointerInputScope.tapWithoutFocus(onTap: () -> Unit) {
    awaitEachGesture {
        val down = awaitFirstDown()
        down.consume()
        val up = waitForUpOrCancellation()
        if (up != null) {
            up.consume()
            onTap()
        }
    }
}

/** The "Tab" key cap before the chips (pointer devices only). */
@Composable
private fun TabCap(fill: Color) {
    Text(
        text = "Tab",
        style = MaterialTheme.typography.labelSmall.copy(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium, letterSpacing = 0.5.sp),
        maxLines = 1,
        modifier = Modifier
            .graphicsLayer { alpha = SearchMetrics.TabCapAlpha }
            .background(fill, RoundedCornerShape(4.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

@Composable
private fun ScopeChips(selected: SearchScope, chipFill: Color, onClick: (SearchScope) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        SearchScope.entries.forEachIndexed { chipIndex, scope ->
            if (chipIndex > 0) Spacer(Modifier.width(SearchMetrics.ChipGap))
            ScopeChip(scope.label, isSelected = scope == selected, chipFill = chipFill, onClick = { onClick(scope) })
        }
    }
}

/** A filter chip: 32 dp, 8 dp corners; selected shows the check icon, whose slot grows in (fast spatial). */
@Composable
private fun ScopeChip(label: String, isSelected: Boolean, chipFill: Color, onClick: () -> Unit) {
    val colorScheme = MaterialTheme.colorScheme
    val motionScheme = MaterialTheme.motionScheme
    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()
    val restingContent = LocalContentColor.current
    val selectedFraction by animateFloatAsState(if (isSelected) 1f else 0f, motionScheme.fastSpatialSpec())
    val hoverFill = restingContent.copy(alpha = SearchMetrics.StateLayerAlpha).compositeOver(chipFill)
    val container by animateColorAsState(
        targetValue = when {
            isSelected -> colorScheme.secondaryContainer
            isHovered -> hoverFill
            else -> chipFill
        },
        animationSpec = motionScheme.fastEffectsSpec(),
    )
    val content by animateColorAsState(
        targetValue = if (isSelected) colorScheme.onSecondaryContainer else restingContent,
        animationSpec = motionScheme.fastEffectsSpec(),
    )
    val startPadding = lerp(SearchMetrics.ChipPadding, SearchMetrics.SelectedChipStartPadding, selectedFraction)
    val slotWidth = (SearchMetrics.ChipIconSlot * selectedFraction).coerceAtLeast(0.dp)
    Row(
        modifier = Modifier
            .height(SearchMetrics.ChipHeight)
            .background(container, RoundedCornerShape(SearchMetrics.ChipCorner))
            .hoverable(interactionSource)
            .pointerInput(onClick) { tapWithoutFocus(onClick) }
            .semantics(mergeDescendants = true) {
                role = Role.RadioButton
                selected = isSelected
                onClick { onClick(); true }
            }
            .padding(start = startPadding.coerceAtLeast(0.dp), end = SearchMetrics.ChipPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(slotWidth).clipToBounds()) {
            Icon(
                imageVector = SearchSymbols.Check,
                contentDescription = null,
                tint = content,
                modifier = Modifier.wrapContentWidth(Alignment.Start, unbounded = true).size(SearchMetrics.ChipIconSize),
            )
        }
        Text(text = label, style = MaterialTheme.typography.labelLarge, color = content, maxLines = 1)
    }
}

@Composable
private fun SearchResults(state: SearchState, maxScrollHeight: Dp, actions: SearchActions) {
    val colorScheme = MaterialTheme.colorScheme
    val motionScheme = MaterialTheme.motionScheme
    val density = LocalDensity.current
    val listState = rememberLazyListState()
    val openCount = state.openCount
    // The results start 60 ms after the bar: fade in and unroll downwards (a clip of the surface's own shape).
    val resultsAlpha = remember(openCount) { Animatable(0f) }
    val unroll = remember(openCount) { Animatable(0f) }
    LaunchedEffect(openCount) {
        listState.scrollToItem(0)
        delay(SearchMetrics.ResultsDelayMillis)
        launch { resultsAlpha.animateTo(1f, motionScheme.fastEffectsSpec()) }
        unroll.animateTo(1f, motionScheme.defaultSpatialSpec())
    }
    // Scrolling, keyboard selection: later rows appear without the entry.
    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }.collect { scrolling -> if (scrolling) state.onUserScroll() }
    }
    LaunchedEffect(state.keyboardSelectionCount) {
        if (state.keyboardSelectionCount == 0) return@LaunchedEffect
        // After the frame that shows the new selection: scrolling forces a measure, which must not run while that
        // recomposition is still pending.
        withFrameNanos { }
        scrollIntoView(listState, state.selectedItemIndex, isFirstRow = state.selectedIndex == 0)
    }
    val pointer = remember { PointerTracker() }

    val outerCorner = with(density) { SearchMetrics.OuterCorner.toPx() }
    val innerCorner = with(density) { SearchMetrics.InnerCorner.toPx() }
    val shape = RoundedCornerShape(SearchMetrics.InnerCorner, SearchMetrics.InnerCorner, SearchMetrics.OuterCorner, SearchMetrics.OuterCorner)
    Box(
        Modifier
            .fillMaxWidth()
            .testTag(SearchTestTags.RESULTS)
            .graphicsLayer { alpha = resultsAlpha.value }
            .drawWithContent {
                val visibleHeight = (size.height * unroll.value).coerceAtLeast(0f)
                val clip = Path().apply {
                    addRoundRect(
                        RoundRect(
                            left = 0f,
                            top = 0f,
                            right = size.width,
                            bottom = visibleHeight,
                            topLeftCornerRadius = CornerRadius(innerCorner),
                            topRightCornerRadius = CornerRadius(innerCorner),
                            bottomRightCornerRadius = CornerRadius(outerCorner),
                            bottomLeftCornerRadius = CornerRadius(outerCorner),
                        ),
                    )
                }
                clipPath(clip) { this@drawWithContent.drawContent() }
            }
            .background(colorScheme.surfaceContainer, shape)
            // Only a real pointer move selects a row, not rows scrolling under a resting pointer.
            .pointerInput(pointer) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent(PointerEventPass.Initial)
                        val position = event.changes.firstOrNull()?.position ?: continue
                        pointer.moved = event.type == PointerEventType.Move && position != pointer.lastPosition
                        pointer.lastPosition = position
                    }
                }
            },
    ) {
        CompositionLocalProvider(LocalContentColor provides colorScheme.onSurface) {
            Box(Modifier.padding(SearchMetrics.ResultsPadding)) {
                val scrollShape = RoundedCornerShape(
                    topStart = (SearchMetrics.InnerCorner - SearchMetrics.ResultsPadding).coerceAtLeast(0.dp),
                    topEnd = (SearchMetrics.InnerCorner - SearchMetrics.ResultsPadding).coerceAtLeast(0.dp),
                    bottomEnd = SearchMetrics.OuterCorner - SearchMetrics.ResultsPadding,
                    bottomStart = SearchMetrics.OuterCorner - SearchMetrics.ResultsPadding,
                )
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxWidth().heightIn(max = maxScrollHeight).clip(scrollShape),
                ) {
                    val pageRowIndexByItem = HashMap<Int, Int>()
                    var pageRowCount = 0
                    state.items.forEachIndexed { itemIndex, item -> if (item.isSelectable) pageRowIndexByItem[itemIndex] = pageRowCount++ }
                    itemsIndexed(state.items, key = { _, item -> item.key }) { itemIndex, item ->
                        val isAfterRow = item.isSelectable && state.items.getOrNull(itemIndex - 1)?.isSelectable == true
                        val (entryAlpha, entryScale) = rememberEntry(
                            openCount = openCount,
                            plays = state.isEntering,
                            delayMillis = SearchMetrics.RowsDelayMillis + SearchMetrics.RowStaggerMillis * itemIndex,
                            startScale = SearchMetrics.RowStartScale,
                        )
                        Box(
                            Modifier
                                .padding(top = if (isAfterRow) SearchMetrics.RowGap else 0.dp)
                                .graphicsLayer {
                                    alpha = entryAlpha.value
                                    scaleX = entryScale.value
                                    scaleY = entryScale.value
                                    transformOrigin = TransformOrigin(0.5f, 0f)
                                },
                        ) {
                            when (item) {
                                is SearchListItem.Header -> SectionHeader(item)
                                is SearchListItem.Message -> MessageLine(item.text)
                                is SearchListItem.Page -> {
                                    val pageRowIndex = pageRowIndexByItem[itemIndex] ?: 0
                                    ResultRow(
                                        row = item,
                                        isSelected = pageRowIndex == state.selectedIndex,
                                        onPointerMoved = { if (pointer.moved) state.selectByPointer(pageRowIndex) },
                                        onClick = { actions.choose(item) },
                                    )
                                }
                                is SearchListItem.Type -> {
                                    val rowIndex = pageRowIndexByItem[itemIndex] ?: 0
                                    TypeResultRow(
                                        row = item,
                                        isSelected = rowIndex == state.selectedIndex,
                                        onPointerMoved = { if (pointer.moved) state.selectByPointer(rowIndex) },
                                        onClick = { actions.choose(item) },
                                    )
                                }
                                is SearchListItem.SavedView -> {
                                    val rowIndex = pageRowIndexByItem[itemIndex] ?: 0
                                    SavedViewResultRow(
                                        row = item,
                                        isSelected = rowIndex == state.selectedIndex,
                                        onPointerMoved = { if (pointer.moved) state.selectByPointer(rowIndex) },
                                        onClick = { actions.choose(item) },
                                    )
                                }
                                is SearchListItem.Suggestion -> {
                                    val rowIndex = pageRowIndexByItem[itemIndex] ?: 0
                                    SuggestionRow(
                                        row = item,
                                        isSelected = rowIndex == state.selectedIndex,
                                        onPointerMoved = { if (pointer.moved) state.selectByPointer(rowIndex) },
                                        onClick = { actions.choose(item) },
                                    )
                                }
                                is SearchListItem.CreatePage -> {
                                    val rowIndex = pageRowIndexByItem[itemIndex] ?: 0
                                    CreatePageRow(
                                        row = item,
                                        isSelected = rowIndex == state.selectedIndex,
                                        onPointerMoved = { if (pointer.moved) state.selectByPointer(rowIndex) },
                                        onClick = { actions.choose(item) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
            SearchScrollbar(listState, modifier = Modifier.matchParentSize())
        }
    }
}

/** What choosing a row does (Enter on the selected row, or a click). */
private class SearchActions(
    val onOpenPage: (PageId) -> Unit,
    val onOpenType: (TypeId) -> Unit,
    val onCreatePage: ((String, List<SearchFilter>) -> Unit)?,
    /** A suggestion row: its tag or type becomes a chip. */
    val onSuggestion: (FilterSuggestion) -> Unit,
    val filters: () -> List<SearchFilter>,
    val onOpenBlock: ((PageId, io.hiki.core.model.BlockId) -> Unit)? = null,
) {
    fun choose(row: SearchListItem) {
        when (row) {
            is SearchListItem.Page -> {
                val blockId = row.blockId
                if (blockId != null && onOpenBlock != null) onOpenBlock.invoke(row.pageId, blockId) else onOpenPage(row.pageId)
            }
            is SearchListItem.Type -> onOpenType(row.entry.typeId)
            is SearchListItem.SavedView -> onOpenPage(row.entry.pageId)
            is SearchListItem.CreatePage -> onCreatePage?.invoke(row.title, filters())
            is SearchListItem.Suggestion -> onSuggestion(row.suggestion)
            is SearchListItem.Header, is SearchListItem.Message -> Unit
        }
    }
}

/** Everything the rows depend on, compared as a whole so only real changes rebuild them. */
private data class SearchInput(
    val text: String,
    val token: ActiveToken?,
    val scope: SearchScope,
    val filters: List<SearchFilter>,
    val vocabulary: FilterVocabulary,
)

/**
 * "Create page “query”": a row like a page's (same height, padding, colours, selection and trailing return icon) with
 * `add` in the icon slot and the query in quotes, one line, ellipsized.
 */
@Composable
private fun CreatePageRow(row: SearchListItem.CreatePage, isSelected: Boolean, onPointerMoved: () -> Unit, onClick: () -> Unit) {
    val colorScheme = MaterialTheme.colorScheme
    val motionScheme = MaterialTheme.motionScheme
    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()
    val corner by animateDpAsState(if (isSelected) SearchMetrics.SelectedRowCorner else SearchMetrics.RowCorner, motionScheme.fastSpatialSpec())
    val container by animateColorAsState(
        targetValue = when {
            isSelected -> colorScheme.secondaryContainer
            isHovered -> colorScheme.onSurface.copy(alpha = SearchMetrics.StateLayerAlpha)
            else -> colorScheme.onSurface.copy(alpha = 0f)
        },
        animationSpec = motionScheme.fastEffectsSpec(),
    )
    val content by animateColorAsState(if (isSelected) colorScheme.onSecondaryContainer else colorScheme.onSurface, motionScheme.fastEffectsSpec())
    val returnAlpha by animateFloatAsState(if (isSelected) SearchMetrics.SelectedReturnAlpha else 0f, motionScheme.fastEffectsSpec())
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = SearchMetrics.RowMinHeight)
            .background(container, RoundedCornerShape(corner.coerceAtLeast(0.dp)))
            .hoverable(interactionSource)
            .pointerInput(onPointerMoved) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        if (event.type == PointerEventType.Move) onPointerMoved()
                    }
                }
            }
            .pointerInput(onClick) { tapWithoutFocus(onClick) }
            .semantics(mergeDescendants = true) {
                role = Role.Button
                selected = isSelected
                onClick { onClick(); true }
            }
            .testTag(SearchTestTags.CREATE_PAGE)
            .padding(horizontal = SearchMetrics.RowHorizontalPadding, vertical = SearchMetrics.RowVerticalPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = PropertySymbols.Add,
            contentDescription = null,
            tint = if (isSelected) content else colorScheme.onSurfaceVariant,
            modifier = Modifier.size(SearchMetrics.RowIconSize),
        )
        Spacer(Modifier.width(SearchMetrics.RowIconGap))
        Column(Modifier.weight(1f)) {
            Text(
                text = "Create page “${row.title}”",
                style = MaterialTheme.typography.bodyLarge,
                color = content,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            // With chips: "with #hiki, Book" — the new page gets those tags and types.
            if (row.filterLine != null) {
                Text(
                    text = row.filterLine,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (isSelected) content.copy(alpha = SearchMetrics.SelectedSecondaryAlpha) else colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        Spacer(Modifier.width(SearchMetrics.RowIconGap))
        Icon(
            imageVector = SearchSymbols.KeyboardReturn,
            contentDescription = null,
            tint = content,
            modifier = Modifier.size(SearchMetrics.ReturnIconSize).graphicsLayer { alpha = returnAlpha },
        )
    }
}

/** Whether the last pointer event was a real move (not content moving under a resting pointer). */
internal class PointerTracker {
    var lastPosition: Offset = Offset.Unspecified
    var moved: Boolean = false
}

/** Scrolls the selected row into view, the least distance needed ("nearest"); the first row shows its header too. */
internal suspend fun scrollIntoView(listState: LazyListState, itemIndex: Int, isFirstRow: Boolean) {
    if (itemIndex < 0) return
    if (isFirstRow) {
        listState.scrollToItem(0)
        return
    }
    val info = listState.layoutInfo
    val viewportStart = info.viewportStartOffset
    val viewportEnd = info.viewportEndOffset
    val item = info.visibleItemsInfo.firstOrNull { it.index == itemIndex }
    when {
        item == null && itemIndex < (info.visibleItemsInfo.firstOrNull()?.index ?: 0) -> listState.scrollToItem(itemIndex)
        item == null -> {
            listState.scrollToItem(itemIndex)
            // Below the view: from the top (or as far as the list goes), back until it sits at the bottom edge.
            val placed = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == itemIndex } ?: return
            val delta = placed.offset + placed.size - viewportEnd
            if (delta < 0) listState.scrollBy(delta.toFloat())
        }
        item.offset < viewportStart -> listState.scrollBy((item.offset - viewportStart).toFloat())
        item.offset + item.size > viewportEnd -> listState.scrollBy((item.offset + item.size - viewportEnd).toFloat())
    }
}

@Composable
internal fun SectionHeader(header: SearchListItem.Header) {
    val colorScheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(
                start = SearchMetrics.HeaderSide,
                end = SearchMetrics.HeaderSide,
                top = SearchMetrics.HeaderTop,
                bottom = SearchMetrics.HeaderBottom,
            ),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(header.label, style = MaterialTheme.typography.titleSmall, color = colorScheme.onSurfaceVariant, maxLines = 1)
        if (header.count != null) {
            Spacer(Modifier.width(SearchMetrics.HeaderCountGap))
            Text(
                text = header.count.toString(),
                style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Normal),
                color = colorScheme.onSurfaceVariant.copy(alpha = colorScheme.onSurfaceVariant.alpha * SearchMetrics.HeaderCountAlpha),
                maxLines = 1,
            )
        }
    }
}

@Composable
internal fun MessageLine(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = SearchMetrics.MessageHorizontalPadding, vertical = SearchMetrics.MessageVerticalPadding),
    )
}

/**
 * A type's row (hiki/docs/ui-types.md "Search"): like a page's, with the type's icon, its name (matches highlighted) and
 * "Type · 6 properties · 6 pages"; opening it opens the type's screen.
 */
@Composable
private fun TypeResultRow(row: SearchListItem.Type, isSelected: Boolean, onPointerMoved: () -> Unit, onClick: () -> Unit) =
    EntityResultRow(typeIcon(row.entry.icon), row.entry.name, row.nameHighlights, row.entry.detail, "search-type-${row.entry.name}", isSelected, onPointerMoved, onClick)

/**
 * A saved view (D11, **proposed**: ui-databases.md "Ctrl+K search finds saved views by name"; ui-search.md has no row
 * for it): `dataset_linked` (`view_kanban` for a board), its name and "Saved view · on 2 pages", like a type's row.
 */
@Composable
private fun SavedViewResultRow(row: SearchListItem.SavedView, isSelected: Boolean, onPointerMoved: () -> Unit, onClick: () -> Unit) =
    EntityResultRow(
        if (row.entry.isBoard) io.hiki.app.icons.DatabaseSymbols.ViewKanban else io.hiki.app.icons.DatabaseSymbols.DatasetLinked,
        row.entry.name, row.nameHighlights, row.entry.detail, "search-saved-view-${row.entry.name}", isSelected, onPointerMoved, onClick,
    )

/**
 * A tag or type for the typed token (hiki/docs/ui-search-filters.md "Autocomplete", A): `tag` or the type's icon, the
 * name with the match highlighted, "Tag · 8 pages"; selected, a `Tab` key cap before the return icon.
 */
@Composable
private fun SuggestionRow(row: SearchListItem.Suggestion, isSelected: Boolean, onPointerMoved: () -> Unit, onClick: () -> Unit) {
    val suggestion = row.suggestion
    val icon = if (suggestion.kind == FilterKind.Tag) PropertySymbols.Tag else typeIcon(suggestion.icon)
    EntityResultRow(
        icon, suggestion.name, row.nameHighlights, SearchText.suggestionDetail(suggestion.kind, suggestion.pageCount),
        "search-suggestion-${suggestion.name}", isSelected, onPointerMoved, onClick, showsTabCap = true,
    )
}

/** A row that isn't a page (a type, a saved view): icon, highlighted name, one detail line, the return key when selected. */
@Composable
private fun EntityResultRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    name: String,
    nameHighlights: List<TextRange>,
    detail: String,
    testTag: String,
    isSelected: Boolean,
    onPointerMoved: () -> Unit,
    onClick: () -> Unit,
    /** Suggestions: Tab completes the selected one, so it shows a `Tab` key cap before the return icon. */
    showsTabCap: Boolean = false,
) {
    val colorScheme = MaterialTheme.colorScheme
    val motionScheme = MaterialTheme.motionScheme
    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()
    val corner by animateDpAsState(if (isSelected) SearchMetrics.SelectedRowCorner else SearchMetrics.RowCorner, motionScheme.fastSpatialSpec())
    val container by animateColorAsState(
        targetValue = when {
            isSelected -> colorScheme.secondaryContainer
            isHovered -> colorScheme.onSurface.copy(alpha = SearchMetrics.StateLayerAlpha)
            else -> colorScheme.onSurface.copy(alpha = 0f)
        },
        animationSpec = motionScheme.fastEffectsSpec(),
    )
    val content by animateColorAsState(if (isSelected) colorScheme.onSecondaryContainer else colorScheme.onSurface, motionScheme.fastEffectsSpec())
    val returnAlpha by animateFloatAsState(if (isSelected) SearchMetrics.SelectedReturnAlpha else 0f, motionScheme.fastEffectsSpec())
    val secondary = if (isSelected) content.copy(alpha = SearchMetrics.SelectedSecondaryAlpha) else colorScheme.onSurfaceVariant
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = SearchMetrics.RowMinHeight)
            .background(container, RoundedCornerShape(corner.coerceAtLeast(0.dp)))
            .hoverable(interactionSource)
            .pointerInput(onPointerMoved) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        if (event.type == PointerEventType.Move) onPointerMoved()
                    }
                }
            }
            .pointerInput(onClick) { tapWithoutFocus(onClick) }
            .semantics(mergeDescendants = true) {
                role = Role.Button
                selected = isSelected
                onClick { onClick(); true }
            }
            .testTag(testTag)
            .padding(horizontal = SearchMetrics.RowHorizontalPadding, vertical = SearchMetrics.RowVerticalPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = if (isSelected) content else colorScheme.onSurfaceVariant,
            modifier = Modifier.size(SearchMetrics.RowIconSize),
        )
        Spacer(Modifier.width(SearchMetrics.RowIconGap))
        Column(Modifier.weight(1f)) {
            HighlightedText(
                text = name,
                highlights = nameHighlights,
                style = MaterialTheme.typography.bodyLarge,
                color = content,
                highlightColor = if (isSelected) null else colorScheme.primary,
                underline = isSelected,
                underlineColor = content,
            )
            Text(detail, style = MaterialTheme.typography.bodyMedium, color = secondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.width(SearchMetrics.RowIconGap))
        if (showsTabCap && isSelected) {
            Box(Modifier.graphicsLayer { alpha = returnAlpha / SearchMetrics.SelectedReturnAlpha }) {
                TabCap(content.copy(alpha = SearchMetrics.StateLayerAlpha).compositeOver(container))
            }
            Spacer(Modifier.width(SearchMetrics.TabCapMargin + SearchMetrics.BarItemGap))
        }
        Icon(
            imageVector = SearchSymbols.KeyboardReturn,
            contentDescription = null,
            tint = content,
            modifier = Modifier.size(SearchMetrics.ReturnIconSize).graphicsLayer { alpha = returnAlpha },
        )
    }
}

@Composable
private fun ResultRow(row: SearchListItem.Page, isSelected: Boolean, onPointerMoved: () -> Unit, onClick: () -> Unit) {
    val colorScheme = MaterialTheme.colorScheme
    val motionScheme = MaterialTheme.motionScheme
    val interactionSource = remember { MutableInteractionSource() }
    val isHovered by interactionSource.collectIsHoveredAsState()
    val corner by animateDpAsState(if (isSelected) SearchMetrics.SelectedRowCorner else SearchMetrics.RowCorner, motionScheme.fastSpatialSpec())
    val container by animateColorAsState(
        targetValue = when {
            isSelected -> colorScheme.secondaryContainer
            isHovered -> colorScheme.onSurface.copy(alpha = SearchMetrics.StateLayerAlpha)
            else -> colorScheme.onSurface.copy(alpha = 0f)
        },
        animationSpec = motionScheme.fastEffectsSpec(),
    )
    val content by animateColorAsState(if (isSelected) colorScheme.onSecondaryContainer else colorScheme.onSurface, motionScheme.fastEffectsSpec())
    val returnAlpha by animateFloatAsState(if (isSelected) SearchMetrics.SelectedReturnAlpha else 0f, motionScheme.fastEffectsSpec())
    val secondary = if (isSelected) content.copy(alpha = SearchMetrics.SelectedSecondaryAlpha) else colorScheme.onSurfaceVariant
    val highlight = if (isSelected) null else colorScheme.primary
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = SearchMetrics.RowMinHeight)
            .background(container, RoundedCornerShape(corner.coerceAtLeast(0.dp)))
            .hoverable(interactionSource)
            .pointerInput(onPointerMoved) {
                awaitPointerEventScope {
                    while (true) {
                        val event = awaitPointerEvent()
                        if (event.type == PointerEventType.Move) onPointerMoved()
                    }
                }
            }
            .pointerInput(onClick) { tapWithoutFocus(onClick) }
            .semantics(mergeDescendants = true) {
                role = Role.Button
                selected = isSelected
                onClick { onClick(); true }
            }
            .padding(horizontal = SearchMetrics.RowHorizontalPadding, vertical = SearchMetrics.RowVerticalPadding),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = SearchSymbols.pageIcon(row.iconKey, filled = isSelected),
            contentDescription = null,
            tint = if (isSelected) content else colorScheme.onSurfaceVariant,
            modifier = Modifier.size(SearchMetrics.RowIconSize),
        )
        Spacer(Modifier.width(SearchMetrics.RowIconGap))
        Column(Modifier.weight(1f)) {
            Headline(row, content, secondary, highlight, underline = isSelected)
            if (row.snippet != null) {
                HighlightedText(
                    text = row.snippet.text,
                    highlights = row.snippet.highlights,
                    style = MaterialTheme.typography.bodyMedium,
                    color = secondary,
                    highlightColor = highlight,
                    underline = isSelected,
                    underlineColor = content,
                )
            }
        }
        Spacer(Modifier.width(SearchMetrics.RowIconGap))
        Icon(
            imageVector = SearchSymbols.KeyboardReturn,
            contentDescription = null,
            tint = content,
            modifier = Modifier.size(SearchMetrics.ReturnIconSize).graphicsLayer { alpha = returnAlpha },
        )
    }
}

/**
 * Title, then a centred dot and the path (`Design · Projects / Hiki`), baselines aligned. When space runs out the path
 * is ellipsized before the title is, keeping at least 48 dp ([headlineWidths]).
 */
/** The length of the dot and its two spaces before a row's path. */
private const val PATH_DOT_LENGTH: Int = 3

@Composable
private fun Headline(row: SearchListItem.Page, titleColor: Color, pathColor: Color, highlight: Color?, underline: Boolean) {
    val minimumPath = with(LocalDensity.current) { SearchMetrics.MinimumPathWidth.roundToPx() }
    Layout(
        content = {
            HighlightedText(
                text = row.title,
                highlights = row.titleHighlights,
                style = MaterialTheme.typography.bodyLarge,
                color = titleColor,
                highlightColor = highlight,
                underline = underline,
                underlineColor = titleColor,
            )
            if (row.path.isNotEmpty()) {
                // The query's words in the path too (a parent that matched shows why the page is listed), after the
                // dot and its two spaces.
                HighlightedText(
                    highlights = row.pathHighlights.map { TextRange(it.start + PATH_DOT_LENGTH, it.end + PATH_DOT_LENGTH) },
                    text = " · " + row.path,
                    style = MaterialTheme.typography.bodyMedium,
                    color = pathColor,
                    highlightColor = highlight,
                    underline = underline,
                    underlineColor = pathColor,
                )
            }
        },
    ) { measurables, constraints ->
        val titleMeasurable = measurables[0]
        val pathMeasurable = measurables.getOrNull(1)
        val titleNatural = titleMeasurable.maxIntrinsicWidth(Constraints.Infinity)
        val pathNatural = pathMeasurable?.maxIntrinsicWidth(Constraints.Infinity) ?: 0
        val widths = headlineWidths(constraints.maxWidth, titleNatural, pathNatural, minimumPath)
        val titlePlaceable = titleMeasurable.measure(Constraints.fixedWidth(widths.title))
        val pathPlaceable = pathMeasurable?.measure(Constraints.fixedWidth(widths.path))
        val titleBaseline = titlePlaceable[FirstBaseline]
        val pathBaseline = pathPlaceable?.get(FirstBaseline) ?: 0
        val baseline = maxOf(titleBaseline, pathBaseline)
        val titleTop = baseline - titleBaseline
        val pathTop = baseline - pathBaseline
        val height = maxOf(titleTop + titlePlaceable.height, pathPlaceable?.let { pathTop + it.height } ?: 0)
        layout(constraints.maxWidth, height) {
            titlePlaceable.place(0, titleTop)
            pathPlaceable?.place(widths.title, pathTop)
        }
    }
}

/**
 * One line of text with the matched characters highlighted: `primary`, weight 600; on the selected row
 * ([underline]) the content colour with a 2 dp underline 3 dp below the baseline instead.
 */
@Composable
internal fun HighlightedText(
    text: String,
    highlights: List<TextRange>,
    style: TextStyle,
    color: Color,
    highlightColor: Color?,
    underline: Boolean,
    underlineColor: Color,
) {
    val annotated = remember(text, highlights, highlightColor) { highlighted(text, highlights, highlightColor) }
    val layoutHolder = remember { arrayOfNulls<TextLayoutResult>(1) }
    val density = LocalDensity.current
    Text(
        text = annotated,
        style = style,
        color = color,
        maxLines = 1,
        softWrap = false,
        overflow = TextOverflow.Ellipsis,
        onTextLayout = { layoutHolder[0] = it },
        modifier = if (!underline || highlights.isEmpty()) {
            Modifier
        } else {
            Modifier.drawWithContent {
                drawContent()
                val layout = layoutHolder[0] ?: return@drawWithContent
                val visibleEnd = layout.getLineEnd(0, visibleEnd = true)
                val thickness = with(density) { SearchMetrics.UnderlineThickness.toPx() }
                val top = layout.getLineBaseline(0) + with(density) { SearchMetrics.UnderlineOffset.toPx() }
                highlights.fastForEach { range ->
                    val end = minOf(range.end, visibleEnd)
                    if (end <= range.start) return@fastForEach
                    val left = layout.getHorizontalPosition(range.start, usePrimaryDirection = true)
                    val right = layout.getHorizontalPosition(end, usePrimaryDirection = true)
                    drawRect(underlineColor, topLeft = Offset(minOf(left, right), top), size = Size(kotlin.math.abs(right - left), thickness))
                }
            }
        },
    )
}

private fun highlighted(text: String, highlights: List<TextRange>, highlightColor: Color?): AnnotatedString = buildAnnotatedString {
    append(text)
    val style = if (highlightColor != null) {
        SpanStyle(color = highlightColor, fontWeight = FontWeight.SemiBold)
    } else {
        SpanStyle(fontWeight = FontWeight.SemiBold)
    }
    for (range in highlights) {
        if (range.end <= text.length) addStyle(style, range.start, range.end)
    }
}
