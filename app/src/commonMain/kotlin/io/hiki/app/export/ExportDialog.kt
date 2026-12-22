package io.hiki.app.export

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.offset
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.clipToBounds
import io.hiki.app.fonts.displayName
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.app.ui.menu.HikiMenuPlacement
import io.hiki.core.export.PdfSlot
import io.hiki.core.export.TocDepth
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.ScrollState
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.min
import androidx.compose.ui.unit.sp
import io.hiki.app.icons.FontSymbols
import io.hiki.app.icons.ShareSymbols
import io.hiki.app.identity.ConnectedRow
import io.hiki.app.identity.segmentShape
import androidx.compose.ui.text.style.TextAlign
import io.hiki.app.identity.GroupHeader
import io.hiki.app.identity.SegmentedGroup
import io.hiki.app.identity.SegmentedTextField
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.settings.LocalDevicePreferences
import io.hiki.app.sharing.DialogTextButton
import io.hiki.app.sharing.GroupOption
import io.hiki.app.sharing.ShareButtonGroup
import io.hiki.app.sharing.ShareIconButton
import io.hiki.app.sharing.ShareScrollbar
import io.hiki.app.sharing.ShareSwitch
import io.hiki.app.sharing.ShareText
import io.hiki.app.theme.appTitle
import io.hiki.app.theme.withThemeFontFamily
import io.hiki.app.ui.snackbar.HikiSnackbarHost
import io.hiki.core.export.ExportFormat
import io.hiki.core.export.PaperSize
import io.hiki.core.model.PageId
import kotlinx.coroutines.launch

// The Export dialog (docs/export.md "Export dialog: approved 2026-11-20"; reference Protiki/export/export.html, layout A,
// header 1). Desktop: a 880 × 600 dialog, the options on the left as segmented groups and the live preview on the right
// in a connected `surfaceContainerLowest` zone. Below 600 dp: a full-screen dialog with the preview on top (260 dp), the
// options below and the actions pinned at the bottom. Option changes never re-animate the dialog: only the options and
// the preview update (a cross-fade between formats, heights animate).

/** The dialog's sizes. */
private object ExportMetrics {
    val MaxWidth: Dp = 880.dp
    val Height: Dp = 600.dp
    val WindowMargin: Dp = 24.dp
    val OptionsWidth: Dp = 360.dp
    val OptionsMinWidth: Dp = 280.dp
    val PreviewGap: Dp = 24.dp
    val CompactBelow: Dp = 600.dp
    val PhonePreviewHeight: Dp = 260.dp
    val PhonePaperWidth: Dp = 200.dp
}

/**
 * The Export dialog for [pageId] over the window, exporting with [exporter] and saving with [LocalFileSaver]. The last
 * used format and options are kept per device ([LocalDevicePreferences]). [subpageCount] counts every subpage.
 */
@Composable
fun ExportOverlay(
    exporter: PageExporter,
    pageId: PageId,
    pageTitle: String,
    subpageCount: Int,
    onClose: () -> Unit,
    /** The server the PDF's Organization slot names; null when the user isn't a full member (a guest, local use). */
    organization: (suspend () -> ExportOrganization?)? = null,
) {
    val scope = rememberCoroutineScope()
    val snackbars = remember { SnackbarHostState() }
    val saver = LocalFileSaver.current
    val preferences = LocalDevicePreferences.current?.export
    val fontThemes = io.hiki.app.fonts.LocalFontThemeBackend.current
    // The LaTeX renderer (KaTeX fonts) loads with the dialog, not at app start.
    val math = rememberExportMathRenderer()
    val found = remember { mutableStateOf<ExportOrganization?>(null) }
    val state = remember(pageId, exporter, math) {
        val withSlots = exporter.withMath(math).withSlots(
            organization = { found.value ?: organization?.invoke()?.also { found.value = it } },
            today = { io.hiki.app.properties.formatDate(io.hiki.app.platform.localToday()) },
        )
        ExportDialogState(
            pageTitle = pageTitle,
            subpageCount = subpageCount,
            source = withSlots.pageExportSource(pageId),
            scope = scope,
            saver = saver,
            preferences = preferences,
            onExported = onClose,
            onFailed = { message ->
                scope.launch {
                    snackbars.currentSnackbarData?.dismiss()
                    snackbars.showSnackbar(message)
                }
            },
            editorTheme = { fontThemes?.current?.value ?: io.hiki.app.fonts.FontThemeSetting.Default },
        )
    }
    LaunchedEffect(state) {
        state.organizationAvailable = runCatching { organization?.invoke() }.getOrNull()?.also { found.value = it } != null
        state.start()
    }
    ExportDialog(state, onClose, snackbars)
}

/** The dialog for [state]; [onClose] closes it (Cancel, the close button, Escape, the scrim). */
@Composable
fun ExportDialog(state: ExportDialogState, onClose: () -> Unit, snackbars: SnackbarHostState, modifier: Modifier = Modifier) {
    // 40 dp buttons stay 40 dp (as the Share dialog: M3 would pad them to a 48 dp touch target).
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
        val reducedMotion = LocalReducedMotion.current
        val focus = remember { FocusRequester() }
        LaunchedEffect(Unit) { runCatching { focus.requestFocus() } }
        BoxWithConstraints(
            modifier
                .fillMaxSize()
                .focusRequester(focus)
                .focusable()
                .onPreviewKeyEvent { event ->
                    if (event.type != KeyEventType.KeyDown || event.key != Key.Escape) return@onPreviewKeyEvent false
                    // Escape leaves a submenu first, then closes.
                    if (!state.back()) onClose()
                    true
                }
                .testTag("export-dialog-host"),
        ) {
            if (maxWidth < ExportMetrics.CompactBelow) {
                CompactExportDialog(state, onClose)
            } else {
                Box(
                    Modifier
                        .fillMaxSize()
                        .background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.32f))
                        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onClose)
                        .testTag("export-scrim"),
                )
                val appear = remember { Animatable(if (reducedMotion) 1f else 0f) }
                val spec = MaterialTheme.motionScheme.defaultSpatialSpec<Float>()
                LaunchedEffect(Unit) { appear.animateTo(1f, spec) }
                val width = min(ExportMetrics.MaxWidth, maxWidth - ExportMetrics.WindowMargin * 2)
                val height = min(ExportMetrics.Height, maxHeight - ExportMetrics.WindowMargin * 2)
                ExportCard(
                    state = state,
                    onClose = onClose,
                    modifier = Modifier
                        .align(Alignment.Center)
                        .width(width)
                        .height(height)
                        .graphicsLayer {
                            alpha = appear.value
                            val scale = if (reducedMotion) 1f else 0.95f + 0.05f * appear.value
                            scaleX = scale
                            scaleY = scale
                        },
                )
            }
            HikiSnackbarHost(snackbars, modifier = Modifier.align(Alignment.BottomCenter))
        }
    }
}

/** Desktop: the title and page, options | preview, then the actions. */
@Composable
private fun ExportCard(state: ExportDialogState, onClose: () -> Unit, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(28.dp)
    Column(
        modifier
            .shadow(3.dp, shape)
            .clip(shape)
            .background(colors.surfaceContainerHigh)
            .pointerInput(Unit) { detectTapGestures { } }
            .semantics { paneTitle = "Export" }
            .testTag("export-dialog"),
    ) {
        // The headline and every text of the options sit 16 dp inside the 24 dp content edge (ui-share.md "One start
        // edge").
        Column(Modifier.fillMaxWidth().padding(start = 40.dp, end = 40.dp, top = 24.dp, bottom = 16.dp)) {
            Text("Export", style = MaterialTheme.typography.appTitle, color = colors.onSurface, modifier = Modifier.testTag("export-title"))
            Text(
                state.pageTitle.ifBlank { "Untitled" },
                style = TextStyle(fontSize = 14.sp, lineHeight = 20.sp).withThemeFontFamily(),
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("export-page-title"),
            )
        }
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f).padding(horizontal = 24.dp)) {
            val optionsWidth = ((maxWidth - ExportMetrics.PreviewGap) / 2).coerceIn(ExportMetrics.OptionsMinWidth, ExportMetrics.OptionsWidth)
            Row(Modifier.fillMaxSize()) {
                // Each level of the options scrolls on its own; the scroll area takes in the gap to the preview, so the
                // thumb runs in the gap's middle, not over the options' switches. Submenus slide within the pane.
                OptionsPanels(state, compact = false, modifier = Modifier.width(optionsWidth + ExportMetrics.PreviewGap).fillMaxHeight()) { content ->
                    ScrollArea(
                        Modifier.fillMaxSize(),
                        thumbEnd = (ExportMetrics.PreviewGap - ScrollThumbWidth) / 2 - ScrollThumbOwnPadding,
                    ) { scroll ->
                        Column(Modifier.fillMaxWidth().verticalScroll(scroll).padding(end = ExportMetrics.PreviewGap, bottom = 8.dp)) { content() }
                    }
                }
                PreviewZone(state, compact = false, modifier = Modifier.weight(1f).fillMaxHeight())
            }
        }
        ExportActions(state, onClose, Modifier.padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 24.dp))
    }
}

/** Phone: a full-screen dialog; close and "Export" on top, the preview and options scroll, the actions are pinned. */
@Composable
private fun CompactExportDialog(state: ExportDialogState, onClose: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(
        Modifier
            .fillMaxSize()
            .background(colors.surfaceContainerHigh)
            .pointerInput(Unit) { detectTapGestures { } }
            .semantics { paneTitle = "Export" }
            .testTag("export-dialog"),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            modifier = Modifier.fillMaxWidth().height(64.dp).padding(horizontal = 4.dp),
        ) {
            ShareIconButton(ShareSymbols.Close, "Close", onClose, size = 48.dp, modifier = Modifier.testTag("export-close"))
            Text("Export", style = MaterialTheme.typography.titleLarge, color = colors.onSurface, modifier = Modifier.weight(1f).padding(start = 4.dp).testTag("export-title"))
        }
        ScrollArea(Modifier.fillMaxWidth().weight(1f)) { scroll ->
            Column(Modifier.fillMaxWidth().verticalScroll(scroll).padding(horizontal = 16.dp).padding(bottom = 16.dp)) {
                PreviewZone(state, compact = true, modifier = Modifier.fillMaxWidth().height(ExportMetrics.PhonePreviewHeight))
                Spacer(Modifier.height(16.dp))
                OptionsPanels(state, compact = true, modifier = Modifier.fillMaxWidth()) { content -> Column(Modifier.fillMaxWidth()) { content() } }
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(colors.outlineVariant))
        ExportActions(state, onClose, Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 16.dp), compact = true)
    }
}

/** The overlay thumb's width, and the end padding [ShareScrollbar] adds of its own. */
private val ScrollThumbWidth: Dp = 6.dp
private val ScrollThumbOwnPadding: Dp = 4.dp

/** A scroll area with the app's overlay thumb (ui-share.md "Scrollbars"), shown while scrolling; [thumbEnd] moves it in. */
@Composable
private fun ScrollArea(modifier: Modifier, thumbEnd: Dp = 0.dp, content: @Composable (ScrollState) -> Unit) {
    val scroll = rememberScrollState()
    Box(modifier) {
        content(scroll)
        ShareScrollbar(scroll, trackInset = 12.dp, modifier = Modifier.align(Alignment.TopEnd).padding(end = thumbEnd))
    }
}

// ---------------------------------------------------------------------------------------------------------------
// The options: Format, Header, Content, and Layout for PDF; submenus (Custom font, a font family, Header & footer)
// replace them in the pane (docs/pdf-export-options.md "As decided").

/**
 * The options pane's levels: the current one, sliding in from the right over the one before (which slides out to the
 * left) and back the other way (the motion scheme's default spatial spring; no slide with reduced motion). [frame]
 * wraps each level (desktop: its own scroll area).
 */
@Composable
private fun OptionsPanels(state: ExportDialogState, compact: Boolean, modifier: Modifier, frame: @Composable (content: @Composable () -> Unit) -> Unit) {
    val motion = MaterialTheme.motionScheme
    val reducedMotion = LocalReducedMotion.current
    AnimatedContent(
        targetState = state.panels,
        contentKey = { it.last() },
        transitionSpec = {
            val forward = targetState.size > initialState.size
            if (reducedMotion) {
                fadeIn(motion.fastEffectsSpec()) togetherWith fadeOut(motion.fastEffectsSpec())
            } else {
                (slideInHorizontally(motion.defaultSpatialSpec()) { width -> if (forward) width else -width } + fadeIn(motion.fastEffectsSpec())) togetherWith
                    (slideOutHorizontally(motion.defaultSpatialSpec()) { width -> if (forward) -width else width } + fadeOut(motion.fastEffectsSpec()))
            }
        },
        modifier = modifier.clipToBounds().testTag("export-options"),
        label = "export-options-panels",
    ) { panels ->
        val panel = panels.last()
        frame {
            Column(Modifier.fillMaxWidth().testTag("export-panel-${panel.name.lowercase()}")) {
                when (panel) {
                    ExportPanel.Main -> MainOptions(state, compact)
                    ExportPanel.CustomFont -> CustomFontOptions(state)
                    ExportPanel.HeadingFont -> FamilyOptions(state, io.hiki.app.fonts.FontRole.Heading, panel.title)
                    ExportPanel.BodyFont -> FamilyOptions(state, io.hiki.app.fonts.FontRole.Body, panel.title)
                    ExportPanel.CodeFont -> FamilyOptions(state, io.hiki.app.fonts.FontRole.Code, panel.title)
                    ExportPanel.HeaderFooter -> HeaderFooterOptions(state)
                    ExportPanel.Images -> ImagesOptions(state)
                }
            }
        }
    }
}

/** A submenu's top row: ← (back) and its title, the arrow's glyph on the groups' start edge. */
@Composable
private fun PanelHeader(state: ExportDialogState, title: String) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().height(48.dp).padding(bottom = 4.dp)) {
        ShareIconButton(FontSymbols.ArrowBack, "Back", { state.back() }, size = 48.dp, modifier = Modifier.offset(x = (-12).dp).testTag("export-back"))
        Text(
            title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.offset(x = (-8).dp).testTag("export-panel-title"),
        )
    }
}

/** [compact] (phone): the format buttons drop their icons so "Markdown" fits next to HTML and PDF. */
@Composable
private fun MainOptions(state: ExportDialogState, compact: Boolean = false) {
    val motion = MaterialTheme.motionScheme
    val pdf = state.format == ExportFormat.Pdf
    GroupHeader("Format")
    ShareButtonGroup(
        options = listOf(
            GroupOption(ExportFormat.Markdown, "Markdown", FontSymbols.Markdown.takeUnless { compact }, testTag = "export-format-md"),
            GroupOption(ExportFormat.Html, "HTML", FontSymbols.Html.takeUnless { compact }, testTag = "export-format-html"),
            GroupOption(ExportFormat.Pdf, "PDF", FontSymbols.PictureAsPdf.takeUnless { compact }, testTag = "export-format-pdf"),
        ),
        selected = state.format,
        onSelect = state::selectFormat,
        fullWidth = true,
    )

    GroupHeader("Header", modifier = Modifier.padding(top = 16.dp))
    SegmentedGroup {
        val count = if (state.titleShown) 2 else 1
        SwitchRow(
            index = 0,
            count = count,
            icon = FontSymbols.Title,
            headline = "Title",
            supporting = if (state.titleShown) "At the top of the file" else "Left out",
            checked = state.titleShown,
            onCheckedChange = state::showTitle,
            testTag = "export-title-row",
        )
        AnimatedVisibility(
            visible = state.titleShown,
            enter = expandVertically(motion.fastSpatialSpec()) + fadeIn(motion.fastEffectsSpec()),
            exit = shrinkVertically(motion.fastSpatialSpec()) + fadeOut(motion.fastEffectsSpec()),
        ) {
            SegmentedTextField(
                value = state.titleText,
                onValueChange = state::editTitle,
                label = "Title text",
                index = 1,
                count = 2,
                placeholder = state.pageTitle,
                trailing = if (state.titleEdited) {
                    { ShareIconButton(FontSymbols.Undo, "Use the page title", state::resetTitle, modifier = Modifier.testTag("export-title-undo")) }
                } else {
                    null
                },
                fieldModifier = Modifier.testTag("export-title-field"),
            )
        }
    }

    GroupHeader("Content", modifier = Modifier.padding(top = 16.dp))
    SegmentedGroup {
        val rows = buildList {
            add(ContentRow.Properties)
            if (state.subpageCount > 0) add(ContentRow.Subpages)
            add(ContentRow.LinkedPages)
            add(ContentRow.Formulas)
            if (pdf) add(ContentRow.Contents)
            if (pdf) add(ContentRow.ImageCaptions)
        }
        rows.forEachIndexed { index, row ->
            when (row) {
                ContentRow.Properties -> SwitchRow(
                    index, rows.size, FontSymbols.ListAlt, "Properties",
                    supporting = propertiesSupport(state),
                    checked = state.includeProperties,
                    onCheckedChange = state::setProperties,
                    testTag = "export-properties-row",
                )
                ContentRow.Subpages -> SwitchRow(
                    index, rows.size, FontSymbols.AccountTree, "Subpages",
                    supporting = subpagesSupport(state.subpageCount, state.includeSubpages, state.format),
                    checked = state.includeSubpages,
                    onCheckedChange = state::setSubpages,
                    testTag = "export-subpages-row",
                )
                ContentRow.LinkedPages -> SwitchRow(
                    index, rows.size, FontSymbols.Link, "Linked pages",
                    supporting = if (state.includeLinkedPages) "At the end, each once" else "Left out",
                    checked = state.includeLinkedPages,
                    onCheckedChange = state::setLinkedPages,
                    testTag = "export-linked-row",
                )
                ContentRow.Formulas -> SwitchRow(
                    index, rows.size, FontSymbols.Function, "Formulas as values",
                    supporting = if (state.formulaValues) "Today’s values" else "The formulas’ code",
                    checked = state.formulaValues,
                    onCheckedChange = state::useFormulaValues,
                    testTag = "export-formulas-row",
                )
                ContentRow.Contents -> SwitchRow(
                    index, rows.size, FontSymbols.Toc, "Table of contents",
                    supporting = contentsSupport(state),
                    checked = state.contents,
                    onCheckedChange = state::showContents,
                    testTag = "export-contents-row",
                )
                ContentRow.ImageCaptions -> SwitchRow(
                    index, rows.size, FontSymbols.Image, "Image descriptions",
                    supporting = if (state.imageCaptions) "Alt text under each image" else "Left out",
                    checked = state.imageCaptions,
                    onCheckedChange = state::showImageCaptions,
                    testTag = "export-captions-row",
                )
            }
        }
    }
    AnimatedVisibility(
        visible = pdf && state.contents,
        enter = expandVertically(motion.fastSpatialSpec()) + fadeIn(motion.fastEffectsSpec()),
        exit = shrinkVertically(motion.fastSpatialSpec()) + fadeOut(motion.fastEffectsSpec()),
    ) {
        Column(Modifier.fillMaxWidth().testTag("export-contents-levels")) {
            GroupHeader("Contents levels", modifier = Modifier.padding(top = 16.dp))
            ShareButtonGroup(
                options = listOf(
                    GroupOption(TocDepth.H1, "H1", testTag = "export-levels-h1"),
                    GroupOption(TocDepth.H2, "H1–H2", testTag = "export-levels-h2"),
                    GroupOption(TocDepth.H3, "H1–H3", testTag = "export-levels-h3"),
                    GroupOption(TocDepth.All, "All", testTag = "export-levels-all"),
                ),
                selected = state.contentsDepth,
                onSelect = state::selectContentsDepth,
                fullWidth = true,
            )
        }
    }

    AnimatedVisibility(
        visible = pdf,
        enter = expandVertically(motion.fastSpatialSpec()) + fadeIn(motion.fastEffectsSpec()),
        exit = shrinkVertically(motion.fastSpatialSpec()) + fadeOut(motion.fastEffectsSpec()),
    ) {
        Column(Modifier.fillMaxWidth().testTag("export-paper-group")) {
            GroupHeader("Layout", modifier = Modifier.padding(top = 16.dp))
            ShareButtonGroup(
                options = listOf(
                    GroupOption(ExportPaper.A4, "A4", testTag = "export-paper-a4"),
                    GroupOption(ExportPaper.Letter, "Letter", testTag = "export-paper-letter"),
                    GroupOption(ExportPaper.OnePage, if (compact) "One page" else "One long page", testTag = "export-paper-long"),
                ),
                selected = state.paper,
                onSelect = { state.selectPaper(it) },
                fullWidth = true,
            )
            Spacer(Modifier.height(8.dp))
            SegmentedGroup {
                val onePage = state.paper == ExportPaper.OnePage
                val count = if (onePage) 3 else 4
                FontRow(state, index = 0, count = count)
                if (!onePage) {
                    SwitchRow(
                        1, count, FontSymbols.AutoAwesomeMotion, "Smart page breaks",
                        supporting = if (state.smartBreaks) "Headings stay with their text" else "Fill every page to the end",
                        checked = state.smartBreaks,
                        onCheckedChange = state::useSmartBreaks,
                        testTag = "export-smart-breaks-row",
                    )
                }
                NavigationRow(
                    count - 2, count, FontSymbols.CallToAction, "Header & footer",
                    supporting = bandsSupport(state),
                    onClick = { state.open(ExportPanel.HeaderFooter) },
                    testTag = "export-header-footer-row",
                )
                NavigationRow(
                    count - 1, count, FontSymbols.PhotoSizeSelectLarge, "Images",
                    supporting = imagesSupport(state),
                    onClick = { state.open(ExportPanel.Images) },
                    testTag = "export-images-row",
                )
            }
            if (onePageNote(state)) {
                Text(
                    "The whole page on one sheet, as wide as A4. No page numbers.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp).testTag("export-one-page-note"),
                )
            }
        }
    }
}

private fun onePageNote(state: ExportDialogState): Boolean = state.paper == ExportPaper.OnePage

private enum class ContentRow { Properties, Subpages, LinkedPages, Formulas, Contents, ImageCaptions }

/** "Headings 1–2, with page numbers" / "…, as links" (one long page) / "None". */
internal fun contentsSupport(state: ExportDialogState): String {
    if (!state.contents) return "None"
    val levels = when (state.contentsDepth) {
        TocDepth.H1 -> "Headings 1"
        TocDepth.H2 -> "Headings 1–2"
        TocDepth.H3 -> "Headings 1–3"
        TocDepth.All -> "All headings"
    }
    return if (state.paper == ExportPaper.OnePage) "$levels, as links" else "$levels, with page numbers"
}

/** The Font menu's three items: label and supporting line. */
internal fun fontMenuLabel(state: ExportDialogState, mode: ExportFontMode): Pair<String, String> = when (mode) {
    ExportFontMode.Default -> "Default" to "Inter"
    ExportFontMode.Editor -> {
        val theme = state.editorThemeSetting
        val name = theme.preset?.name ?: "Custom"
        val systemFonts = listOf(theme.selection.heading, theme.selection.body).any { !ExportFonts.isEmbeddable(it) }
        "Editor theme" to (name + " · " + themeFamilies(theme.selection) + if (systemFonts) " · Inter for system fonts" else "")
    }
    ExportFontMode.Custom -> "Custom" to when (state.customFontMode) {
        CustomFontMode.Theme -> (io.hiki.app.fonts.FontRegistry.preset(state.customPreset)?.name ?: "Theme") + " · " +
            themeFamilies(io.hiki.app.fonts.FontThemeSetting.preset(state.customPreset).selection)
        CustomFontMode.Custom -> themeFamilies(state.customSelection)
    }
}

/** "Space Grotesk + Inter" (headings and body; one name when they are the same family). */
internal fun themeFamilies(selection: io.hiki.app.fonts.FontSelection): String =
    listOf(selection.heading, selection.body).map { it.displayName }.distinct().joinToString(" + ")

/** The Font row's supporting line: the chosen item and its fonts. */
internal fun fontSupport(state: ExportDialogState): String {
    val (label, detail) = fontMenuLabel(state, state.fontMode)
    return "$label · $detail"
}

/** The Font row: opens the Font menu (Default, Editor theme, Custom) below it. */
@Composable
private fun FontRow(state: ExportDialogState, index: Int, count: Int) {
    val colors = MaterialTheme.colorScheme
    var open by remember { mutableStateOf(false) }
    Box {
        ConnectedRow(
            index = index,
            count = count,
            headline = "Font",
            supporting = fontSupport(state),
            supportingMaxLines = 1,
            tone = colors.surfaceContainerHighest,
            onClick = { open = true },
            leading = { Icon(FontSymbols.MatchCase, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(24.dp)) },
            trailing = { Icon(FontSymbols.ArrowDropDown, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(24.dp)) },
            modifier = Modifier.testTag("export-font-row"),
        )
        HikiMenu(expanded = open, onDismissRequest = { open = false }, placement = HikiMenuPlacement.BelowWithGap) {
            group {
                for (mode in listOf(ExportFontMode.Default, ExportFontMode.Editor)) {
                    val (label, detail) = fontMenuLabel(state, mode)
                    item(label, onClick = { open = false; state.selectFontMode(mode) }, supportingText = detail, selected = state.fontMode == mode, modifier = Modifier.testTag("export-font-${mode.name.lowercase()}"))
                }
            }
            group {
                val (label, detail) = fontMenuLabel(state, ExportFontMode.Custom)
                item(label, onClick = { open = false; state.selectFontMode(ExportFontMode.Custom) }, supportingText = detail, selected = state.fontMode == ExportFontMode.Custom, trailingIcon = FontSymbols.ChevronRight, modifier = Modifier.testTag("export-font-custom"))
            }
        }
    }
}

/** Custom font: Choose theme (a preset's cards) or Custom theme (headings, body and code fonts and their weights). */
@Composable
private fun CustomFontOptions(state: ExportDialogState) {
    PanelHeader(state, ExportPanel.CustomFont.title)
    ShareButtonGroup(
        options = listOf(
            GroupOption(CustomFontMode.Theme, "Choose theme", FontSymbols.Palette, testTag = "export-custom-theme"),
            GroupOption(CustomFontMode.Custom, "Custom theme", FontSymbols.Tune, testTag = "export-custom-own"),
        ),
        selected = state.customFontMode,
        onSelect = state::selectCustomFontMode,
        fullWidth = true,
    )
    Spacer(Modifier.height(16.dp))
    when (state.customFontMode) {
        CustomFontMode.Theme -> io.hiki.app.fonts.ExportThemeCards(state.customPreset, state::selectCustomPreset)
        CustomFontMode.Custom -> {
            val selection = state.customSelection
            GroupHeader("Fonts")
            SegmentedGroup {
                val roles = listOf(
                    Triple(io.hiki.app.fonts.FontRole.Heading, "Headings", ExportPanel.HeadingFont),
                    Triple(io.hiki.app.fonts.FontRole.Body, "Body", ExportPanel.BodyFont),
                    Triple(io.hiki.app.fonts.FontRole.Code, "Code", ExportPanel.CodeFont),
                )
                roles.forEachIndexed { index, (role, label, panel) ->
                    val choice = selection.choiceFor(role)
                    val weight = when (role) {
                        io.hiki.app.fonts.FontRole.Heading -> selection.weights.headingLarge
                        io.hiki.app.fonts.FontRole.Code -> selection.weights.code
                        else -> selection.weights.body
                    }
                    NavigationRow(
                        index, roles.size, null, label,
                        supporting = choice.displayName + if (ExportFonts.isEmbeddable(choice)) "" else " · Inter in the PDF",
                        onClick = { state.open(panel) },
                        testTag = "export-custom-${role.name.lowercase()}",
                        leadingContent = { io.hiki.app.fonts.ExportFontSample(choice, weight, Modifier.size(24.dp)) },
                    )
                }
            }
            GroupHeader("Weights", modifier = Modifier.padding(top = 16.dp))
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                val roles = io.hiki.app.fonts.ExportWeightRoles
                roles.forEachIndexed { index, (role, label) ->
                    io.hiki.app.fonts.ExportWeightRow(role, label, index, roles.size, selection, state::changeCustomSelection)
                }
            }
        }
    }
}

/** One role's families as cards (the custom theme dialog's); a pick goes back to Custom font. */
@Composable
private fun FamilyOptions(state: ExportDialogState, role: io.hiki.app.fonts.FontRole, title: String) {
    PanelHeader(state, title)
    io.hiki.app.fonts.ExportFamilyCards(role, state.customSelection) { choice ->
        state.changeCustomSelection(state.customSelection.withFont(role, choice))
    }
}

/**
 * Header & footer: three slots each (start, centre, end), each a menu; the header on the first page; the Date slot's date
 * (current or chosen) and the Text slot's custom text, each shown while a slot uses it.
 */
@Composable
private fun HeaderFooterOptions(state: ExportDialogState) {
    PanelHeader(state, ExportPanel.HeaderFooter.title)
    val motion = MaterialTheme.motionScheme
    GroupHeader("Header")
    SegmentedGroup {
        SlotRow(state, header = true, position = 0, index = 0, count = 4)
        SlotRow(state, header = true, position = 1, index = 1, count = 4)
        SlotRow(state, header = true, position = 2, index = 2, count = 4)
        SwitchRow(
            3, 4, FontSymbols.FirstPage, "On the first page",
            supporting = if (state.headerOnFirstPage) "Every page has it" else "From page 2",
            checked = state.headerOnFirstPage,
            onCheckedChange = state::showHeaderOnFirstPage,
            testTag = "export-header-first-row",
        )
    }
    GroupHeader("Footer", modifier = Modifier.padding(top = 16.dp))
    SegmentedGroup {
        SlotRow(state, header = false, position = 0, index = 0, count = 3)
        SlotRow(state, header = false, position = 1, index = 1, count = 3)
        SlotRow(state, header = false, position = 2, index = 2, count = 3)
    }
    AnimatedVisibility(
        visible = state.usesDateSlot,
        enter = expandVertically(motion.fastSpatialSpec()) + fadeIn(motion.fastEffectsSpec()),
        exit = shrinkVertically(motion.fastSpatialSpec()) + fadeOut(motion.fastEffectsSpec()),
    ) {
        Column(Modifier.fillMaxWidth()) {
            GroupHeader("Date", modifier = Modifier.padding(top = 16.dp))
            SegmentedGroup { SlotDateRow(state) }
        }
    }
    AnimatedVisibility(
        visible = state.usesTextSlot,
        enter = expandVertically(motion.fastSpatialSpec()) + fadeIn(motion.fastEffectsSpec()),
        exit = shrinkVertically(motion.fastSpatialSpec()) + fadeOut(motion.fastEffectsSpec()),
    ) {
        Column(Modifier.fillMaxWidth()) {
            GroupHeader("Text", modifier = Modifier.padding(top = 16.dp))
            SegmentedGroup {
                SegmentedTextField(
                    value = state.slotText,
                    onValueChange = state::editSlotText,
                    label = "Custom text",
                    index = 0,
                    count = 1,
                    fieldModifier = Modifier.testTag("export-slot-text-field"),
                )
            }
        }
    }
    val organizationUsed = PdfSlot.Organization in state.header.slots + state.footer.slots
    if (organizationUsed && !state.organizationAvailable) {
        Text(
            "The organization shows for members of the server only.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp).testTag("export-organization-note"),
        )
    }
}

/** The Images row: "As in Hiki · No wrapping", "75 % · Text wraps". */
internal fun imagesSupport(state: ExportDialogState): String =
    imageSizeLabel(state.imagePercent) + " · " + if (state.wrapText) "Text wraps" else "No wrapping"

/** "As in Hiki" at 100 %, else "75 %". */
internal fun imageSizeLabel(percent: Int): String = if (percent == 100) "As in Hiki" else "$percent %"

/**
 * Images: their size (an M3 Expressive slider, 25–200 % of the size in Hiki, continuous; it settles on 100 % near it)
 * and text wrapping around narrow images.
 */
@Composable
private fun ImagesOptions(state: ExportDialogState) {
    PanelHeader(state, ExportPanel.Images.title)
    val colors = MaterialTheme.colorScheme
    GroupHeader("Size")
    val percent = state.imagePercent
    fun set(value: Float) {
        val rounded = kotlin.math.round(value).toInt()
        // A gentle catch at "as in Hiki", so it can be found again without being a step.
        state.changeImagePercent(if (kotlin.math.abs(rounded - 100) <= IMAGE_PERCENT_CATCH) 100 else rounded)
    }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(segmentShape(0, 1))
            .background(colors.surfaceContainerHighest)
            .padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 8.dp)
            .testTag("export-image-size"),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Image size", style = MaterialTheme.typography.bodyLarge, color = colors.onSurface, modifier = Modifier.weight(1f))
            Text(
                "$percent %",
                style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                color = colors.onSurfaceVariant,
                textAlign = TextAlign.End,
                modifier = Modifier.testTag("export-image-size-value"),
            )
        }
        io.hiki.app.fonts.FontWeightSlider(
            label = "Image size",
            weight = percent,
            options = io.hiki.app.fonts.FontWeightOptions.Continuous(ExportDialogState.MIN_IMAGE_PERCENT..ExportDialogState.MAX_IMAGE_PERCENT),
            onSet = ::set,
            onStep = { direction, large -> state.changeImagePercent(percent + direction * if (large) 25 else 5) },
            onEnd = { max -> state.changeImagePercent(if (max) ExportDialogState.MAX_IMAGE_PERCENT else ExportDialogState.MIN_IMAGE_PERCENT) },
            testTag = "export-image-size-slider",
            description = "Image size, percent of the size in Hiki",
        )
        Text(
            if (percent == 100) "As in Hiki" else "$percent % of the size in Hiki",
            style = MaterialTheme.typography.bodyMedium,
            color = colors.onSurfaceVariant,
        )
    }
    Text(
        "At 100 % each image takes the same share of the width as in Hiki, at most half a page tall. Never wider than the text.",
        style = MaterialTheme.typography.bodySmall,
        color = colors.onSurfaceVariant,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp),
    )
    GroupHeader("Text", modifier = Modifier.padding(top = 16.dp))
    SegmentedGroup {
        SwitchRow(
            0, 1, FontSymbols.WrapText, "Wrap text around images",
            supporting = if (state.wrapText) "Beside narrow images" else "Images on their own lines",
            checked = state.wrapText,
            onCheckedChange = state::useWrapText,
            testTag = "export-wrap-row",
        )
    }
    if (state.wrapText) {
        Text(
            "Wider images keep their own lines. The paragraph after an image flows beside it, then under it.",
            style = MaterialTheme.typography.bodySmall,
            color = colors.onSurfaceVariant,
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp).testTag("export-wrap-note"),
        )
    }
}

/** Within this many percent of 100 the image size slider settles on 100 (as in Hiki). */
private const val IMAGE_PERCENT_CATCH = 3

/** What a slot shows, as its row and menu name it. */
internal fun slotLabel(slot: PdfSlot): String = when (slot) {
    PdfSlot.None -> "None"
    PdfSlot.Date -> "Date"
    PdfSlot.Text -> "Custom text"
    PdfSlot.Organization -> "Organization"
    PdfSlot.PageNumber -> "Page number"
}

/** "Organization · Text · Page number" (the slots in use, header first), or "None". */
internal fun bandsSupport(state: ExportDialogState): String {
    val used = (state.header.slots + state.footer.slots).filter { it != PdfSlot.None }.distinct()
    return if (used.isEmpty()) "None" else used.joinToString(" · ") { slotLabel(it) }
}

/** One slot (Left, Centre, Right) of the header or footer: its content, chosen in a menu. */
@Composable
private fun SlotRow(state: ExportDialogState, header: Boolean, position: Int, index: Int, count: Int) {
    val colors = MaterialTheme.colorScheme
    val band = if (header) state.header else state.footer
    val slot = band.slots[position]
    var open by remember { mutableStateOf(false) }
    val place = listOf("Left", "Centre", "Right")[position]
    val tag = "export-${if (header) "header" else "footer"}-${place.lowercase()}"
    Box {
        ConnectedRow(
            index = index,
            count = count,
            headline = place,
            supporting = slotLabel(slot),
            supportingMaxLines = 1,
            tone = colors.surfaceContainerHighest,
            onClick = { open = true },
            trailing = { Icon(FontSymbols.ArrowDropDown, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(24.dp)) },
            modifier = Modifier.testTag(tag),
        )
        HikiMenu(expanded = open, onDismissRequest = { open = false }, placement = HikiMenuPlacement.BelowWithGap) {
            group {
                val options = buildList {
                    add(PdfSlot.None to FontSymbols.Block)
                    add(PdfSlot.Date to FontSymbols.CalendarToday)
                    add(PdfSlot.Text to FontSymbols.ShortText)
                    if (state.organizationAvailable || slot == PdfSlot.Organization) add(PdfSlot.Organization to FontSymbols.Apartment)
                    add(PdfSlot.PageNumber to FontSymbols.Tag)
                }
                for ((option, icon) in options) {
                    item(
                        slotLabel(option),
                        onClick = {
                            open = false
                            if (header) state.setHeaderSlot(position, option) else state.setFooterSlot(position, option)
                        },
                        leadingIcon = { Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp)) },
                        selected = option == slot,
                        modifier = Modifier.testTag("$tag-${option.name.lowercase()}"),
                    )
                }
            }
        }
    }
}

/** The Date slot's date: the current date (the day of the export) or a chosen one, from a menu; Choose a date… opens the picker. */
@Composable
private fun SlotDateRow(state: ExportDialogState) {
    val colors = MaterialTheme.colorScheme
    var menuOpen by remember { mutableStateOf(false) }
    var pickerOpen by remember { mutableStateOf(false) }
    val today = remember { io.hiki.app.platform.localToday() }
    val chosen = state.slotDate
    Box {
        ConnectedRow(
            index = 0,
            count = 1,
            headline = if (chosen == null) "Current date" else io.hiki.app.properties.formatDate(chosen),
            supporting = if (chosen == null) "${io.hiki.app.properties.formatDate(today)}, the day of the export" else "Chosen date",
            supportingMaxLines = 1,
            tone = colors.surfaceContainerHighest,
            onClick = { menuOpen = true },
            leading = { Icon(FontSymbols.CalendarToday, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(24.dp)) },
            trailing = { Icon(FontSymbols.ArrowDropDown, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(24.dp)) },
            modifier = Modifier.testTag("export-slot-date"),
        )
        HikiMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }, placement = HikiMenuPlacement.BelowWithGap) {
            group {
                item(
                    "Current date",
                    onClick = {
                        menuOpen = false
                        state.chooseSlotDate(null)
                    },
                    leadingIcon = { Icon(FontSymbols.CalendarToday, contentDescription = null, modifier = Modifier.size(20.dp)) },
                    selected = chosen == null,
                    modifier = Modifier.testTag("export-slot-date-current"),
                )
                item(
                    "Choose a date…",
                    onClick = {
                        menuOpen = false
                        pickerOpen = true
                    },
                    leadingIcon = { Icon(io.hiki.app.icons.ReminderSymbols.EditCalendar, contentDescription = null, modifier = Modifier.size(20.dp)) },
                    selected = chosen != null,
                    modifier = Modifier.testTag("export-slot-date-choose"),
                )
            }
        }
        if (pickerOpen) {
            io.hiki.app.properties.DockedDatePicker(
                selected = chosen ?: today,
                allowsEmpty = false,
                onPick = { picked ->
                    pickerOpen = false
                    if (picked != null) state.chooseSlotDate(picked)
                },
                onDismiss = { pickerOpen = false },
                today = today,
            )
        }
    }
}

/** A row that opens a submenu: leading icon (or [leadingContent]), headline, one supporting line and a chevron. */
@Composable
private fun NavigationRow(
    index: Int,
    count: Int,
    icon: ImageVector?,
    headline: String,
    supporting: String,
    onClick: () -> Unit,
    testTag: String,
    leadingContent: (@Composable () -> Unit)? = null,
) {
    val colors = MaterialTheme.colorScheme
    ConnectedRow(
        index = index,
        count = count,
        headline = headline,
        supporting = supporting,
        supportingMaxLines = 1,
        tone = colors.surfaceContainerHighest,
        onClick = onClick,
        leading = leadingContent ?: icon?.let { { Icon(it, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(24.dp)) } },
        trailing = { Icon(FontSymbols.ChevronRight, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(24.dp)) },
        modifier = Modifier.testTag(testTag),
    )
}

/** "Status, Owner, Due, Tags" (the page's top-level properties), "None on this page", or "Removed". */
internal fun propertiesSupport(state: ExportDialogState): String {
    if (!state.includeProperties) return "Removed"
    val properties = state.page?.properties ?: return "Kept"
    return if (properties.isEmpty()) "None on this page" else properties.joinToString(", ") { it.name }
}

/** "2 subpages, left out" / "…, after the page" (HTML, PDF) / "…, as a ZIP" (Markdown). */
internal fun subpagesSupport(count: Int, included: Boolean, format: ExportFormat): String {
    val pages = if (count == 1) "1 subpage" else "$count subpages"
    return when {
        !included -> "$pages, left out"
        format == ExportFormat.Markdown -> "$pages, as a ZIP"
        else -> "$pages, after the page"
    }
}

/**
 * A row of a segmented group with a 24 dp leading icon, headline and one supporting line, and a trailing M3 switch;
 * the whole row toggles it.
 */
@Composable
private fun SwitchRow(
    index: Int,
    count: Int,
    icon: ImageVector,
    headline: String,
    supporting: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String,
) {
    val colors = MaterialTheme.colorScheme
    ConnectedRow(
        index = index,
        count = count,
        headline = headline,
        supporting = supporting,
        supportingMaxLines = 1,
        tone = colors.surfaceContainerHighest,
        onClick = { onCheckedChange(!checked) },
        leading = { Icon(icon, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(24.dp)) },
        trailing = { ShareSwitch(checked, onCheckedChange, modifier = Modifier.testTag("$testTag-switch")) },
        modifier = Modifier.semantics { stateDescription = if (checked) "On" else "Off" }.testTag(testTag),
    )
}

// ---------------------------------------------------------------------------------------------------------------
// The preview zone: connected to the options, `surfaceContainerLowest`, 16 dp corners; a 40 dp bar ("Preview" and the
// file name), then the file, scrolling.

@Composable
private fun PreviewZone(state: ExportDialogState, compact: Boolean, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val small = TextStyle(fontSize = 12.sp, lineHeight = 16.sp).withThemeFontFamily()
    Column(modifier.clip(RoundedCornerShape(16.dp)).background(colors.surfaceContainerLowest).testTag("export-preview")) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.fillMaxWidth().height(40.dp).padding(horizontal = 16.dp),
        ) {
            Icon(ShareSymbols.Visibility, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(20.dp))
            Text("Preview", style = small, color = colors.onSurfaceVariant)
            Spacer(Modifier.weight(1f))
            Text(previewBarText(state), style = small, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.testTag("export-preview-file"))
        }
        BoxWithConstraints(Modifier.fillMaxWidth().weight(1f)) {
            val reference = if (compact) ExportMetrics.PhonePaperWidth else ReferencePaperWidth
            val paperWidth = min(reference, maxWidth - 48.dp).coerceAtLeast(120.dp)
            ScrollArea(Modifier.fillMaxSize()) { scroll ->
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.fillMaxWidth().verticalScroll(scroll).padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 24.dp),
                ) {
                    ExportPreviewContent(state, paperWidth, compact)
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Actions: the file name and its size estimate at the start, Cancel (Text) and Export (FilledTonal, `download`).

/** [compact] (phone): only the size at the start; the preview bar above already names the file. */
@Composable
private fun ExportActions(state: ExportDialogState, onClose: () -> Unit, modifier: Modifier = Modifier, compact: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier.fillMaxWidth(),
    ) {
        val size = state.sizeBytes?.let(::exportSizeText) ?: "…"
        Text(
            if (compact) size else "${state.fileName} · $size",
            style = TextStyle(fontSize = 12.sp, lineHeight = 16.sp).withThemeFontFamily(),
            color = colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(start = 16.dp).testTag("export-size"),
        )
        DialogTextButton("Cancel", onClose, modifier = Modifier.testTag("export-cancel"))
        ExportButton(state)
    }
}

/** Export: FilledTonal with `download`; while exporting it is disabled and the icon is a small progress indicator. */
@Composable
private fun ExportButton(state: ExportDialogState) {
    FilledTonalButton(
        onClick = state::export,
        enabled = !state.exporting,
        contentPadding = PaddingValues(start = 12.dp, end = 16.dp),
        modifier = Modifier.testTag("export-confirm"),
    ) {
        if (state.exporting) {
            CircularProgressIndicator(strokeWidth = 2.dp, modifier = Modifier.size(18.dp).testTag("export-progress"))
        } else {
            Icon(ShareSymbols.Download, contentDescription = null, modifier = Modifier.size(18.dp))
        }
        Spacer(Modifier.width(8.dp))
        Text("Export", style = ShareText.label())
    }
}

/** The preview bar: the file name, and for a PDF its pages ("3 pages", "One long page"). */
internal fun previewBarText(state: ExportDialogState): String {
    val rendering = state.rendering
    if (state.format != ExportFormat.Pdf || rendering == null) return state.fileName
    return "${state.fileName} · ${sheetsLabel(rendering, state.paper == ExportPaper.OnePage)}"
}
