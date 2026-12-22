package io.hiki.app.fonts

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hiki.app.icons.FontSymbols
import io.hiki.app.identity.RowIconCircle
import io.hiki.app.identity.SegmentMetrics
import io.hiki.app.identity.fullSlide
import io.hiki.app.identity.FlowStep
import io.hiki.app.identity.segmentShape
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.properties.focusRing
import kotlinx.coroutines.delay

// The font theme dialogs (ui-settings.md §2.1.1): Choose different theme, Create custom theme (four steps, with the
// Interface font, Weights and Installed fonts dialogs over it) and setup ("Pick a look"). They form a stack drawn over
// the whole window, Settings included ([FontThemeDialogHost]); everything goes through [FontThemeBackend].

/** What a layer of the stack shows. */
sealed interface FontThemeDialogKind {
    /** Choose different theme: picking applies and closes. */
    data object Choose : FontThemeDialogKind

    /**
     * Setup on the first open of an account that hasn't chosen: its current theme preselected (Default for every new
     * account), picks applied live.
     */
    class Setup(val firstName: String?, val initial: String?) : FontThemeDialogKind {
        var selected: String? by mutableStateOf(initial)
    }

    /** Create (or edit) the custom theme; over [setup] when Customize… opened it. */
    class Custom(val flow: CustomThemeFlowState, val setup: Setup?) : FontThemeDialogKind {
        /** Installed fonts picked in this flow (desktop), for the steps' "On this computer" groups. */
        val installed = mutableStateListOf<String>().apply {
            listOf(flow.draft.heading, flow.draft.body, flow.draft.interfaceFont).filterIsInstance<FontChoice.System>().forEach { add(it.familyName) }
        }
    }

    class InterfaceFont(val custom: Custom) : FontThemeDialogKind {
        var choice: FontChoice? by mutableStateOf(custom.flow.draft.interfaceFont)
    }

    class Weights(val custom: Custom) : FontThemeDialogKind {
        val draft = WeightsDraftState(custom.flow.draft)
    }

    /** Installed fonts (desktop): [onPick] gets the family's name. */
    class InstalledFonts(val onPick: (String) -> Unit) : FontThemeDialogKind {
        var query: String by mutableStateOf("")
    }
}

/** One open dialog; [closing] fades it out before it leaves the stack. */
@Stable
class FontThemeLayer internal constructor(val kind: FontThemeDialogKind, internal val id: Int) {
    var closing: Boolean by mutableStateOf(false)
        internal set
}

/**
 * The open font theme dialogs, top last. Settings, the command palette and setup open them; [FontThemeDialogHost]
 * draws them.
 */
@Stable
class FontThemeDialogs(val backend: FontThemeBackend) {
    private var nextId = 0
    val layers = mutableStateListOf<FontThemeLayer>()

    val isOpen: Boolean get() = layers.any { !it.closing }

    private fun push(kind: FontThemeDialogKind) {
        layers.add(FontThemeLayer(kind, nextId++))
    }

    /** Choose different theme. */
    fun chooseTheme() {
        if (layers.none { it.kind is FontThemeDialogKind.Choose && !it.closing }) push(FontThemeDialogKind.Choose)
    }

    /**
     * Create custom theme (from the applied theme) or, once a custom theme exists, Edit custom theme (from it, at
     * Summary). [setup]: Customize… of setup, over it.
     */
    fun customTheme(setup: FontThemeDialogKind.Setup? = null) {
        val custom = backend.customThemeOrApplied()
        val start = if (setup == null && custom != null) custom else backend.current.value.selection
        push(FontThemeDialogKind.Custom(CustomThemeFlowState(start, startAtSummary = setup == null && custom != null), setup))
    }

    /**
     * Setup ("Pick a look") for the open account ([FontThemeBackend.needsThemeChoice]): the applied theme is preselected
     * (Default for a new account; an upgraded device's Classic stays Classic), so Skip changes nothing.
     */
    fun setup(firstName: String?) {
        if (layers.any { it.kind is FontThemeDialogKind.Setup }) return
        push(FontThemeDialogKind.Setup(firstName, backend.current.value.presetId))
    }

    internal fun open(kind: FontThemeDialogKind) = push(kind)

    /** Closes [layer] (fading out). */
    fun close(layer: FontThemeLayer) {
        layer.closing = true
    }

    /** Closes the top layer (Escape). */
    fun closeTop() {
        layers.lastOrNull { !it.closing }?.let(::close)
    }

    /** Closes every layer (Done over setup, Continue). */
    fun closeAll() {
        layers.forEach { it.closing = true }
    }

    internal fun remove(layer: FontThemeLayer) {
        layers.remove(layer)
    }
}

/**
 * The custom theme: the stored one, or the applied theme when it is custom (one synced from another device, or made
 * before the custom theme was kept apart).
 */
internal fun FontThemeBackend.customThemeOrApplied(): FontSelection? =
    customTheme.value ?: current.value.takeIf { it.presetId == null }?.selection

/** [customThemeOrApplied], live. */
@Composable
internal fun rememberCustomTheme(backend: FontThemeBackend): FontSelection? {
    val stored by backend.customTheme.collectAsState()
    val current by backend.current.collectAsState()
    return stored ?: current.takeIf { it.presetId == null }?.selection
}

/** The app's font theme dialogs (provided by `HikiApp`); null in previews without one. */
val LocalFontThemeDialogs = staticCompositionLocalOf<FontThemeDialogs?> { null }

/**
 * Draws [dialogs]' stack over the window. On the web each card loads its own fonts when it is shown
 * ([PreviewFacesLoaded]; docs/web-load-perf.md P8), so the theme grid never waits for the font picker's families.
 */
@Composable
fun FontThemeDialogHost(dialogs: FontThemeDialogs) {
    if (dialogs.layers.isEmpty()) return
    Box(Modifier.fillMaxSize()) {
        dialogs.layers.forEach { layer ->
            androidx.compose.runtime.key(layer.id) { FontThemeLayerView(dialogs, layer) }
        }
    }
}

@Composable
private fun FontThemeLayerView(dialogs: FontThemeDialogs, layer: FontThemeLayer) {
    val motion = MaterialTheme.motionScheme
    val reducedMotion = LocalReducedMotion.current
    val alpha = remember { Animatable(1f) }
    LaunchedEffect(layer.closing) {
        if (!layer.closing) return@LaunchedEffect
        if (!reducedMotion) alpha.animateTo(0f, motion.fastEffectsSpec()) else delay(16)
        dialogs.remove(layer)
    }
    Box(Modifier.fillMaxSize().graphicsLayer { this.alpha = alpha.value }) {
        val close = { dialogs.close(layer) }
        when (val kind = layer.kind) {
            FontThemeDialogKind.Choose -> ChooseThemeDialog(dialogs, close)
            is FontThemeDialogKind.Setup -> SetupDialog(dialogs, kind, layer)
            is FontThemeDialogKind.Custom -> CustomThemeDialog(dialogs, kind, layer)
            is FontThemeDialogKind.InterfaceFont -> InterfaceFontDialog(dialogs, kind, close)
            is FontThemeDialogKind.Weights -> WeightsDialog(kind, close)
            is FontThemeDialogKind.InstalledFonts -> InstalledFontsDialog(dialogs, kind, close)
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Choose different theme

private const val THEME_SUPPORTING = "Fonts for your pages and for Hiki itself. A theme applies as soon as you pick it."

@Composable
private fun ChooseThemeDialog(dialogs: FontThemeDialogs, onClose: () -> Unit) {
    val backend = dialogs.backend
    val current by backend.current.collectAsState()
    val custom = rememberCustomTheme(backend)
    FontThemeDialogFrame(
        width = 760.dp,
        title = "Font theme",
        onDismiss = onClose,
        testTag = "font-theme-dialog",
        actionsStart = {
            FontDialogTextButton(if (custom != null) "Edit custom theme" else "Create custom theme", {
                onClose()
                dialogs.customTheme()
            }, "font-theme-custom")
        },
        actionsEnd = { FontDialogTextButton("Cancel", onClose, "font-theme-cancel") },
    ) {
        FontDialogHeader("Font theme", THEME_SUPPORTING, titleTag = "font-theme-title")
        FontDialogBody(testTag = "font-theme-body") {
            ThemeGrid(
                presets = backend.presets,
                selectedId = current.presetId,
                custom = custom,
                onPick = { id ->
                    if (id == null) custom?.let(backend::apply) else backend.applyPreset(id)
                    onClose()
                },
            )
        }
    }
}

/** The eight theme cards (and Custom, when there is one); [selectedId] null selects Custom. */
@Composable
private fun ThemeGrid(presets: List<FontThemePreset>, selectedId: String?, custom: FontSelection?, onPick: (String?) -> Unit) {
    val items: List<String?> = presets.map { it.id } + listOfNotNull(custom?.let { null }).let { if (custom != null) listOf(null) else emptyList() }
    Box(Modifier.semantics { }.testTag("font-theme-grid")) {
        FontCardGridLayout(FontCardGrid.Themes, items) { id ->
            Box(Modifier.fontDialogEntry()) {
                if (id == null) {
                    ThemeCard("Custom", CUSTOM_BLURB, custom!!, selected = selectedId == null, onClick = { onPick(null) }, testTag = "font-theme-card-custom")
                } else {
                    val preset = presets.first { it.id == id }
                    ThemeCard(preset.name, ThemeBlurbs[id].orEmpty(), FontSelection.of(preset), selected = selectedId == id, onClick = { onPick(id) }, testTag = "font-theme-card-$id")
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Setup ("Pick a look")

@Composable
private fun SetupDialog(dialogs: FontThemeDialogs, setup: FontThemeDialogKind.Setup, layer: FontThemeLayer) {
    val backend = dialogs.backend
    fun finish() {
        backend.markThemeChosen()
        dialogs.close(layer)
    }
    FontThemeDialogFrame(
        width = 760.dp,
        title = "Pick a look",
        // Escape and the scrim: as Skip (nothing blocks on it; it never shows again).
        onDismiss = ::finish,
        testTag = "font-setup-dialog",
        actionsStart = { FontDialogTextButton("Customize…", { dialogs.customTheme(setup) }, "font-setup-customize") },
        actionsEnd = {
            // Skip keeps the preselected theme: a pick made here is undone first.
            FontDialogTextButton("Skip", {
                setup.initial?.let(backend::applyPreset)
                finish()
            }, "font-setup-skip")
            FontDialogTonalButton("Continue", ::finish, "font-setup-continue")
        },
    ) {
        FontDialogHeader(
            "Pick a look",
            "Fonts for your pages and for Hiki itself. You can change them any time in Settings → Appearance.",
            stepLabel = setup.firstName?.let { "Welcome to Hiki, $it" } ?: "Welcome to Hiki",
            titleTag = "font-setup-title",
        )
        FontDialogBody {
            ThemeGrid(backend.presets, setup.selected, custom = null) { id ->
                if (id != null) {
                    setup.selected = id
                    backend.applyPreset(id)
                }
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Create custom theme

private data class StepKey(val step: CustomThemeStep) : FlowStep {
    override val order: Int get() = step.ordinal
    override val key: Any get() = step
}

@Composable
private fun CustomThemeDialog(dialogs: FontThemeDialogs, custom: FontThemeDialogKind.Custom, layer: FontThemeLayer) {
    val backend = dialogs.backend
    val flow = custom.flow
    val motion = MaterialTheme.motionScheme
    val reducedMotion = LocalReducedMotion.current
    val desktop = backend.systemFonts is SystemFontsState.Supported
    val close = { dialogs.close(layer) }
    fun done() {
        flow.done(backend)
        if (custom.setup != null) {
            backend.markThemeChosen()
            dialogs.closeAll()
        } else {
            dialogs.close(layer)
        }
    }
    FontThemeDialogFrame(
        width = 840.dp,
        title = "Create custom theme",
        onDismiss = close,
        testTag = "font-custom-dialog",
        actionsStart = {
            // The row stays still; its labels cross-fade.
            Crossfade(flow.isFirst, animationSpec = motion.fastEffectsSpec()) { first ->
                FontDialogTextButton(if (first) "Cancel" else "Back", { if (first) close() else flow.back() }, "font-custom-back")
            }
        },
        actionsEnd = {
            Crossfade(flow.isLast, animationSpec = motion.fastEffectsSpec()) { last ->
                FontDialogTonalButton(if (last) "Done" else "Next", { if (last) done() else flow.next() }, "font-custom-next")
            }
        },
    ) {
        AnimatedContent(
            targetState = StepKey(flow.step),
            transitionSpec = { fullSlide(motion, reducedMotion) },
            contentKey = { it.key },
            modifier = Modifier.weight(1f, fill = LocalFontDialogCompact.current),
            label = "font-custom-step",
        ) { stepKey ->
            val step = stepKey.step
            Column {
                FontDialogHeader(step.title, step.supporting, stepLabel = step.label, titleTag = "font-custom-title")
                FontDialogBody(testTag = "font-custom-body-${step.name.lowercase()}") {
                    when (step) {
                        CustomThemeStep.Header -> HeaderStep(dialogs, custom, desktop)
                        CustomThemeStep.Body -> BodyStep(dialogs, custom, desktop)
                        CustomThemeStep.Code -> CodeStep(flow)
                        CustomThemeStep.Summary -> SummaryStep(dialogs, custom)
                    }
                }
            }
        }
    }
}

@Composable
private fun HeaderStep(dialogs: FontThemeDialogs, custom: FontThemeDialogKind.Custom, desktop: Boolean) {
    val flow = custom.flow
    val families = dialogs.backend.familiesFor(FontRole.Heading)
    val card: @Composable (FontChoice) -> Unit = { choice ->
        Box(Modifier.fontDialogEntry()) {
            HeaderFontCard(choice, flow.draft.heading == choice, { flow.pick(FontRole.Heading, choice) }, testTag = "font-head-${cardId(choice)}")
        }
    }
    FontDialogGroupHeader("For headings", first = true)
    FontCardGridLayout(FontCardGrid.Headers, families.filter { it.use == FontUse.HeadingsOnly }.map { FontChoice.Catalog(it.id) }, card = card)
    FontDialogGroupHeader("Also for text")
    FontCardGridLayout(FontCardGrid.Headers, families.filter { it.use == FontUse.AllRoles }.map { FontChoice.Catalog(it.id) }, card = card)
    if (desktop) InstalledGroup(dialogs, custom, FontRole.Heading, FontCardGrid.Headers, card)
}

@Composable
private fun BodyStep(dialogs: FontThemeDialogs, custom: FontThemeDialogKind.Custom, desktop: Boolean) {
    val flow = custom.flow
    val card: @Composable (FontChoice) -> Unit = { choice ->
        Box(Modifier.fontDialogEntry()) {
            BodyFontCard(choice, flow.draft.heading, flow.draft.body == choice, { flow.pick(FontRole.Body, choice) }, testTag = "font-body-${cardId(choice)}")
        }
    }
    FontDialogGroupHeader("Body fonts", first = true)
    FontCardGridLayout(FontCardGrid.Bodies, dialogs.backend.familiesFor(FontRole.Body).map { FontChoice.Catalog(it.id) }, card = card)
    if (desktop) InstalledGroup(dialogs, custom, FontRole.Body, FontCardGrid.Bodies, card)
}

@Composable
private fun CodeStep(flow: CustomThemeFlowState) {
    FontDialogGroupHeader("Code fonts", first = true)
    FontCardGridLayout(FontCardGrid.Codes, FontRegistry.familiesFor(FontRole.Code).map { FontChoice.Catalog(it.id) }) { choice ->
        Box(Modifier.fontDialogEntry()) {
            CodeFontCard(choice, flow.draft.code == choice, { flow.pick(FontRole.Code, choice) }, testTag = "font-code-${cardId(choice)}")
        }
    }
}

/** "On this computer" (desktop): installed fonts picked before, then the Installed fonts… card. */
@Composable
private fun InstalledGroup(dialogs: FontThemeDialogs, custom: FontThemeDialogKind.Custom, role: FontRole, grid: FontCardGrid, card: @Composable (FontChoice) -> Unit) {
    FontDialogGroupHeader("On this computer")
    val items: List<FontChoice?> = custom.installed.map { FontChoice.System(it) } + listOf(null)
    FontCardGridLayout(grid, items) { choice ->
        if (choice != null) {
            card(choice)
        } else {
            Box(Modifier.fontDialogEntry()) {
                InstalledFontsCard(grid, onClick = {
                    dialogs.open(FontThemeDialogKind.InstalledFonts { name ->
                        if (name !in custom.installed) custom.installed.add(name)
                        custom.flow.pick(role, FontChoice.System(name))
                    })
                }, testTag = "font-installed-${role.name.lowercase()}")
            }
        }
    }
}

private fun cardId(choice: FontChoice): String = when (choice) {
    is FontChoice.Catalog -> choice.id
    is FontChoice.System -> "system-" + choice.familyName.lowercase().replace(' ', '-')
}

/** The rows' tone in a dialog: `surfaceContainerHighest` (full screen: `surfaceContainer`). */
@Composable
private fun dialogRowTone(): Color =
    if (LocalFontDialogCompact.current) MaterialTheme.colorScheme.surfaceContainer else MaterialTheme.colorScheme.surfaceContainerHighest

@Composable
private fun SummaryStep(dialogs: FontThemeDialogs, custom: FontThemeDialogKind.Custom) {
    val flow = custom.flow
    val draft = flow.draft
    SummaryPreview(draft)
    FontDialogGroupHeader("Fonts")
    val rows = listOf(Triple("Headings", draft.heading, CustomThemeStep.Header), Triple("Body text", draft.body, CustomThemeStep.Body), Triple("Code", draft.code, CustomThemeStep.Code))
    Column(verticalArrangement = Arrangement.spacedBy(SegmentMetrics.Gap)) {
        rows.forEachIndexed { index, (label, choice, step) ->
            val family = previewFontFamily(choice, listOf(400))
            val missing = !isFontAvailable(choice)
            FontListRow(
                index, rows.size, headline = label,
                supporting = if (missing) "${choice.displayName} · Not on this device" else choice.displayName,
                supportingStyle = TextStyle(fontFamily = family, fontSize = 14.sp, lineHeight = 20.sp),
                trailing = { FontDialogTextButton("Change", { flow.goTo(step) }, "font-summary-change-${step.name.lowercase()}") },
                testTag = "font-summary-${step.name.lowercase()}",
            )
        }
    }
    FontDialogGroupHeader("Interface and weights")
    Column(verticalArrangement = Arrangement.spacedBy(SegmentMetrics.Gap)) {
        FontListRow(
            0, 2, headline = "Interface font",
            supporting = draft.interfaceFont?.displayName ?: "Same as body (${draft.body.displayName})",
            leading = { RowIconCircle(FontSymbols.WebAsset) },
            trailing = { Icon(FontSymbols.ChevronRight, contentDescription = null, modifier = Modifier.size(24.dp)) },
            onClick = { dialogs.open(FontThemeDialogKind.InterfaceFont(custom)) },
            testTag = "font-summary-interface",
        )
        FontListRow(
            1, 2, headline = "Weights",
            supporting = weightsLine(draft),
            leading = { RowIconCircle(FontSymbols.LineWeight) },
            trailing = { Icon(FontSymbols.ChevronRight, contentDescription = null, modifier = Modifier.size(24.dp)) },
            onClick = { dialogs.open(FontThemeDialogKind.Weights(custom)) },
            testTag = "font-summary-weights",
        )
    }
}

/** Summary's preview: a page in the draft (title, paragraph with a link and bold, H2, H3, code, an interface strip). */
@Composable
private fun SummaryPreview(draft: FontSelection) {
    val fonts = previewThemeFonts(draft)
    val colors = MaterialTheme.colorScheme
    val compact = LocalFontDialogCompact.current
    val heading = { size: Float, weight: Int -> TextStyle(fontFamily = fonts.heading, fontWeight = FontWeight(weight), fontSize = (size * fonts.headingSizeScale).sp, lineHeight = (size * fonts.headingSizeScale * 1.25f).sp) }
    val body = TextStyle(fontFamily = fonts.body, fontWeight = FontWeight(fonts.weights.body), fontSize = 16.sp, lineHeight = 24.sp)
    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp)
            .fontDialogEntry()
            .clip(RoundedCornerShape(20.dp))
            .background(fontCardTone(compact))
            .padding(horizontal = if (compact) 20.dp else 28.dp, vertical = 24.dp)
            .testTag("font-summary-preview"),
    ) {
        Text("Reading list", style = heading(28f, fonts.weights.pageTitle), color = colors.onSurface)
        Text(
            buildAnnotatedString {
                append("Everything I want to read this winter, with notes as I go. A ")
                withStyle(SpanStyle(color = colors.primary, textDecoration = TextDecoration.Underline)) { append("linked page") }
                append(" keeps the quotes, and ")
                withStyle(SpanStyle(fontWeight = fonts.bodyBold)) { append("bold text") }
                append(" stands out.")
            },
            style = body, color = colors.onSurface,
        )
        Text("Currently reading", style = heading(22f, fonts.weights.headingLarge), color = colors.onSurface)
        Text("Ursula K. Le Guin’s The Dispossessed, slow at first, then impossible to put down.", style = body, color = colors.onSurface)
        Text("Notes so far", style = heading(18f, fonts.weights.headingSmall), color = colors.onSurface)
        Text(
            "val next = books.filter { it.rating >= 4 } // => 3",
            style = TextStyle(fontFamily = fonts.code, fontWeight = FontWeight(fonts.weights.code), fontSize = 14.sp, lineHeight = 22.sp),
            color = colors.onSurface,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(colors.surfaceContainerHighest).padding(horizontal = 16.dp, vertical = 12.dp),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp)) {
            InterfaceSample(fonts)
        }
    }
}

/** A selected sidebar item, a tonal button and a tag in [fonts]' interface font and weights. */
@Composable
private fun InterfaceSample(fonts: ThemeFonts) {
    val colors = MaterialTheme.colorScheme
    val label = TextStyle(fontFamily = fonts.interfaceFamily, fontSize = 14.sp, lineHeight = 20.sp)
    SidebarSampleItem("Reading list", selected = true, fonts)
    Box(Modifier.heightIn(min = 36.dp).clip(RoundedCornerShape(18.dp)).background(colors.secondaryContainer).padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text("Share", style = label.copy(fontWeight = fonts.interfaceWeight(FontWeight.Medium)), color = colors.onSecondaryContainer)
    }
    Box(Modifier.clip(RoundedCornerShape(8.dp)).background(colors.surfaceContainerHighest).padding(horizontal = 8.dp, vertical = 4.dp)) {
        Text("Updated 25 Nov", style = label.copy(fontSize = 12.sp, lineHeight = 16.sp, fontWeight = fonts.interfaceWeight(FontWeight.Medium)), color = colors.onSurfaceVariant)
    }
}

/** A rail item: 36 dp, 18 dp corners; selected `secondaryContainer` at the interface weight +200, else +100. */
@Composable
private fun SidebarSampleItem(text: String, selected: Boolean, fonts: ThemeFonts, height: Dp = 36.dp) {
    val colors = MaterialTheme.colorScheme
    Box(
        contentAlignment = Alignment.CenterStart,
        modifier = Modifier
            .heightIn(min = height)
            .clip(RoundedCornerShape(height / 2))
            .background(if (selected) colors.secondaryContainer else Color.Transparent)
            .padding(horizontal = 12.dp),
    ) {
        Text(
            text,
            style = TextStyle(fontFamily = fonts.interfaceFamily, fontSize = 14.sp, lineHeight = 20.sp, fontWeight = fonts.interfaceWeight(if (selected) FontWeight.SemiBold else FontWeight.Medium)),
            color = if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant,
        )
    }
}

/**
 * A row of a connected list in a dialog (as ConnectedRow, ui-admin.md "Pane items"), with styles of its own for the
 * headline and supporting text (rows set in their own font) and an optional radio state.
 */
@Composable
private fun FontListRow(
    index: Int,
    count: Int,
    headline: String,
    supporting: String? = null,
    headlineStyle: TextStyle? = null,
    supportingStyle: TextStyle? = null,
    leading: (@Composable () -> Unit)? = null,
    trailing: (@Composable () -> Unit)? = null,
    onClick: (() -> Unit)? = null,
    selected: Boolean? = null,
    testTag: String? = null,
) {
    val colors = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    val active = onClick != null && hovered
    val shape = if (active) RoundedCornerShape(SegmentMetrics.HoverCorner) else segmentShape(index, count)
    val layer by animateFloatAsState(if (active) 0.08f else 0f, MaterialTheme.motionScheme.fastEffectsSpec())
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .fontDialogEntry()
            .heightIn(min = if (leading != null && supporting != null) 72.dp else 56.dp)
            .clip(shape)
            .background(dialogRowTone())
            .background(colors.onSurface.copy(alpha = layer))
            .then(
                if (onClick != null) {
                    Modifier.focusRing(interactionSource, shape).clickable(interactionSource, indication = null, role = if (selected != null) Role.RadioButton else Role.Button, onClick = onClick)
                } else {
                    Modifier
                },
            )
            .then(if (selected != null) Modifier.semantics { this.selected = selected } else Modifier)
            .then(if (testTag != null) Modifier.testTag(testTag) else Modifier)
            .padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        if (leading != null) {
            leading()
            Spacer(Modifier.width(16.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(headline, style = headlineStyle ?: MaterialTheme.typography.bodyLarge, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (supporting != null) {
                Text(supporting, style = supportingStyle ?: MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (trailing != null || selected != null) {
            Spacer(Modifier.width(16.dp))
            CompositionLocalProvider(LocalContentColor provides colors.onSurfaceVariant) {
                if (selected != null) RadioDot(selected) else trailing?.invoke()
            }
        }
    }
}

/** 20 dp, a 2 dp ring (`onSurfaceVariant`; `primary` with a 10 dp dot when selected). */
@Composable
private fun RadioDot(selected: Boolean) {
    val colors = MaterialTheme.colorScheme
    val color = if (selected) colors.primary else colors.onSurfaceVariant
    Box(Modifier.size(20.dp).border(2.dp, color, CircleShape), contentAlignment = Alignment.Center) {
        if (selected) Box(Modifier.size(10.dp).background(colors.primary, CircleShape))
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Interface font

@Composable
private fun InterfaceFontDialog(dialogs: FontThemeDialogs, dialog: FontThemeDialogKind.InterfaceFont, onClose: () -> Unit) {
    val flow = dialog.custom.flow
    val draft = flow.draft
    val desktop = dialogs.backend.systemFonts is SystemFontsState.Supported
    val preview = draft.withFont(FontRole.Interface, dialog.choice)
    FontThemeDialogFrame(
        width = 640.dp,
        title = "Interface font",
        onDismiss = onClose,
        testTag = "font-interface-dialog",
        actionsEnd = {
            FontDialogTextButton("Cancel", onClose, "font-interface-cancel")
            FontDialogTonalButton("Done", {
                flow.setInterface(dialog.choice)
                onClose()
            }, "font-interface-done")
        },
    ) {
        FontDialogHeader("Interface font", "Menus, the sidebar, buttons and dialogs.")
        FontDialogBody {
            InterfacePreview(preview)
            val choices: List<FontChoice?> = listOf(null) + FontRegistry.familiesFor(FontRole.Interface).map { FontChoice.Catalog(it.id) } +
                (if (desktop) dialog.custom.installed.map { FontChoice.System(it) } else emptyList())
            val count = choices.size + if (desktop) 1 else 0
            Column(verticalArrangement = Arrangement.spacedBy(SegmentMetrics.Gap), modifier = Modifier.semantics { }) {
                choices.forEachIndexed { index, choice ->
                    val shown = choice ?: draft.body
                    val family = previewFontFamily(shown, listOf(shown.weightOptions().snap((shown.family?.bodyWeight ?: 400).toFloat())))
                    FontListRow(
                        index, count,
                        headline = choice?.displayName ?: "Same as body",
                        headlineStyle = TextStyle(fontFamily = family, fontSize = 16.sp, lineHeight = 24.sp),
                        supporting = when (choice) {
                            null -> draft.body.displayName
                            is FontChoice.System -> "On this computer"
                            else -> null
                        },
                        selected = dialog.choice == choice,
                        onClick = { dialog.choice = choice },
                        testTag = "font-interface-${choice?.let(::cardId) ?: "same"}",
                    )
                }
                if (desktop) {
                    FontListRow(
                        count - 1, count, headline = "Installed fonts…", supporting = "Fonts on this computer",
                        trailing = { Icon(FontSymbols.ChevronRight, contentDescription = null, modifier = Modifier.size(24.dp)) },
                        onClick = {
                            dialogs.open(FontThemeDialogKind.InstalledFonts { name ->
                                if (name !in dialog.custom.installed) dialog.custom.installed.add(name)
                                dialog.choice = FontChoice.System(name)
                            })
                        },
                        testTag = "font-interface-installed",
                    )
                }
            }
        }
    }
}

/** The Interface font dialog's preview: three sidebar items (one selected), Filled / Tonal / Text buttons and a tag. */
@Composable
private fun InterfacePreview(selection: FontSelection) {
    val fonts = previewThemeFonts(selection)
    val colors = MaterialTheme.colorScheme
    val label = TextStyle(fontFamily = fonts.interfaceFamily, fontSize = 14.sp, lineHeight = 20.sp, fontWeight = fonts.interfaceWeight(FontWeight.Medium))
    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 12.dp)
            .fontDialogEntry()
            .clip(RoundedCornerShape(20.dp))
            .background(fontCardTone(LocalFontDialogCompact.current))
            .padding(horizontal = 20.dp, vertical = 16.dp)
            .testTag("font-interface-preview"),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp), modifier = Modifier.width(280.dp)) {
            SidebarSampleItem("Reading list", selected = true, fonts)
            SidebarSampleItem("This week", selected = false, fonts)
            SidebarSampleItem("Recipes", selected = false, fonts)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.clip(RoundedCornerShape(20.dp)).background(colors.primary).padding(horizontal = 16.dp, vertical = 10.dp)) { Text("Share", style = label, color = colors.onPrimary) }
            Box(Modifier.clip(RoundedCornerShape(20.dp)).background(colors.secondaryContainer).padding(horizontal = 16.dp, vertical = 10.dp)) { Text("Duplicate", style = label, color = colors.onSecondaryContainer) }
            Box(Modifier.padding(horizontal = 12.dp, vertical = 10.dp)) { Text("Cancel", style = label, color = colors.primary) }
            Box(Modifier.clip(RoundedCornerShape(8.dp)).background(colors.surfaceContainerHighest).padding(horizontal = 8.dp, vertical = 4.dp)) {
                Text("Updated 25 Nov", style = label.copy(fontSize = 12.sp, lineHeight = 16.sp), color = colors.onSurfaceVariant)
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Weights

@Composable
private fun WeightsDialog(dialog: FontThemeDialogKind.Weights, onClose: () -> Unit) {
    val flow = dialog.custom.flow
    val weightsDraft = dialog.draft
    val preview = flow.draft.copy(weights = weightsDraft.weights)
    FontThemeDialogFrame(
        width = 640.dp,
        title = "Weights",
        onDismiss = onClose,
        testTag = "font-weights-dialog",
        actionsStart = { FontDialogTextButton("Reset", weightsDraft::reset, "font-weights-reset") },
        actionsEnd = {
            FontDialogTextButton("Cancel", onClose, "font-weights-cancel")
            FontDialogTonalButton("Done", {
                flow.setWeights(weightsDraft.weights)
                onClose()
            }, "font-weights-done")
        },
    ) {
        FontDialogHeader("Weights", "How bold each kind of text is. Choosing another font resets its weights.")
        FontDialogBody {
            WeightsPreview(preview)
            listOf("Headings" to WeightRole.entries.take(3), "Text" to WeightRole.entries.drop(3)).forEachIndexed { groupIndex, (group, roles) ->
                FontDialogGroupHeader(group, first = groupIndex == 0)
                Column(verticalArrangement = Arrangement.spacedBy(SegmentMetrics.Gap)) {
                    roles.forEachIndexed { index, role -> WeightRow(role, index, roles.size, flow.draft, weightsDraft) }
                }
            }
        }
    }
}

/** One role: headline, the value (tabular), the slider, and what the font allows. */
@Composable
private fun WeightRow(role: WeightRole, index: Int, count: Int, selection: FontSelection, draft: WeightsDraftState) {
    val colors = MaterialTheme.colorScheme
    val options = draft.options(role)
    val choice = selection.choiceFor(role.font)
    val disabled = options is FontWeightOptions.Single
    val weight = draft.weights.of(role)
    val note = when (role) {
        WeightRole.Body -> "Bold text is this + 300"
        WeightRole.Interface -> "Labels + 100, the selected item + 200"
        else -> null
    }
    val supporting = when (options) {
        is FontWeightOptions.Single -> "${choice.displayName} has one weight (${options.weight})" +
            (choice.family?.sizeScale?.takeIf { it != 1f }?.let { scale -> "; headings are set ${kotlin.math.round((scale - 1f) * 100).toInt()} % larger instead" } ?: "")
        is FontWeightOptions.Stops -> "${choice.displayName}: ${if (choice is FontChoice.System) "on this computer" else "static"}, snaps to ${options.weights.joinToString(" · ")}"
        is FontWeightOptions.Continuous -> "${choice.displayName}: variable, ${options.min}–${options.max}"
    } + if (note != null && !disabled) " · $note" else ""
    Column(
        Modifier
            .fillMaxWidth()
            .fontDialogEntry()
            .clip(segmentShape(index, count))
            .background(dialogRowTone())
            .padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 8.dp)
            .testTag("font-weight-row-${role.name.lowercase()}"),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.graphicsLayer { alpha = if (disabled) 0.38f else 1f }) {
            Text(role.label, style = MaterialTheme.typography.bodyLarge, color = colors.onSurface, modifier = Modifier.weight(1f))
            Text(
                weight.toString(),
                style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                color = colors.onSurfaceVariant,
                textAlign = TextAlign.End,
                modifier = Modifier.width(40.dp).testTag("font-weight-value-${role.name.lowercase()}"),
            )
        }
        FontWeightSlider(
            label = role.label,
            weight = weight,
            options = options,
            onSet = { draft.set(role, it) },
            onStep = { direction, large -> draft.step(role, direction, large) },
            onEnd = { max -> draft.toEnd(role, max) },
            testTag = "font-weight-slider-${role.name.lowercase()}",
        )
        Text(supporting, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
    }
}

/** The Weights dialog's preview: each kind of text at its weight, labelled at the end. */
@Composable
private fun WeightsPreview(selection: FontSelection) {
    val fonts = previewThemeFonts(selection)
    val colors = MaterialTheme.colorScheme
    val weights = selection.weights
    val labelStyle = TextStyle(fontSize = 11.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium)
    val heading = { size: Float, weight: Int -> TextStyle(fontFamily = fonts.heading, fontWeight = FontWeight(weight), fontSize = (size * fonts.headingSizeScale).sp, lineHeight = (size * fonts.headingSizeScale * 1.25f).sp) }
    Column(
        verticalArrangement = Arrangement.spacedBy(2.dp),
        modifier = Modifier
            .fillMaxWidth()
            .padding(bottom = 12.dp)
            .fontDialogEntry()
            .clip(RoundedCornerShape(20.dp))
            .background(fontCardTone(LocalFontDialogCompact.current))
            .padding(horizontal = 20.dp, vertical = 16.dp)
            .testTag("font-weights-preview"),
    ) {
        @Composable
        fun line(label: String, sample: @Composable () -> Unit) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { sample() }
                Spacer(Modifier.width(16.dp))
                Text(label, style = labelStyle, color = colors.onSurfaceVariant, textAlign = TextAlign.End)
            }
        }
        line("Page title") { Text("Reading list", style = heading(28f, weights.pageTitle), color = colors.onSurface) }
        line("H1, H2") { Text("Currently reading", style = heading(22f, weights.headingLarge), color = colors.onSurface) }
        line("H3 and below") { Text("Notes so far", style = heading(18f, weights.headingSmall), color = colors.onSurface) }
        line("Body") {
            Text(
                buildAnnotatedString {
                    append("Slow at first, then ")
                    withStyle(SpanStyle(fontWeight = FontWeight((weights.body + 300).coerceAtMost(1000)))) { append("impossible to put down") }
                    append(".")
                },
                style = TextStyle(fontFamily = fonts.body, fontWeight = FontWeight(weights.body), fontSize = 15.sp, lineHeight = 22.sp),
                color = colors.onSurface,
            )
        }
        line("Interface") {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                SidebarSampleItem("Selected", selected = true, fonts, height = 32.dp)
                SidebarSampleItem("Label", selected = false, fonts, height = 32.dp)
                Box(Modifier.heightIn(min = 32.dp).padding(horizontal = 12.dp), contentAlignment = Alignment.CenterStart) {
                    Text("Text", style = TextStyle(fontFamily = fonts.interfaceFamily, fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight(weights.interfaceBase)), color = colors.onSurfaceVariant)
                }
            }
        }
        line("Code") { Text("books.sortedBy { it.rating }", style = TextStyle(fontFamily = fonts.code, fontWeight = FontWeight(weights.code), fontSize = 13.sp), color = colors.onSurface) }
    }
}

// ---------------------------------------------------------------------------------------------------------------
// Installed fonts (desktop)

@Composable
private fun InstalledFontsDialog(dialogs: FontThemeDialogs, dialog: FontThemeDialogKind.InstalledFonts, onClose: () -> Unit) {
    val families = (dialogs.backend.systemFonts as? SystemFontsState.Supported)?.families.orEmpty()
    val shown = families.filter { dialog.query.isBlank() || it.contains(dialog.query.trim(), ignoreCase = true) }
    FontThemeDialogFrame(
        width = 520.dp,
        title = "Installed fonts",
        onDismiss = onClose,
        testTag = "font-installed-dialog",
        actionsEnd = { FontDialogTextButton("Cancel", onClose, "font-installed-cancel") },
    ) {
        FontDialogHeader("Installed fonts", "Fonts on this computer. They stay on this computer; your other devices use the theme’s font instead.")
        FontDialogBody {
            TextField(
                value = dialog.query,
                onValueChange = { dialog.query = it },
                singleLine = true,
                placeholder = { Text("Search fonts") },
                leadingIcon = { Icon(io.hiki.app.icons.MaterialSymbols.Search, contentDescription = null) },
                shape = RoundedCornerShape(28.dp),
                colors = TextFieldDefaults.colors(focusedIndicatorColor = Color.Transparent, unfocusedIndicatorColor = Color.Transparent),
                modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp).fontDialogEntry().testTag("font-installed-search"),
            )
            Column(verticalArrangement = Arrangement.spacedBy(SegmentMetrics.Gap)) {
                // At most 200 rows at once: each draws in its own family.
                shown.take(200).forEachIndexed { index, name ->
                    val family = previewFontFamily(FontChoice.System(name), listOf(400))
                    FontListRow(
                        index, minOf(shown.size, 200),
                        headline = name,
                        headlineStyle = TextStyle(fontFamily = family, fontSize = 16.sp, lineHeight = 24.sp),
                        supporting = "The quick brown fox jumps over the lazy dog",
                        supportingStyle = TextStyle(fontFamily = family, fontSize = 14.sp, lineHeight = 20.sp),
                        onClick = {
                            dialog.onPick(name)
                            onClose()
                        },
                        testTag = "font-installed-row",
                    )
                }
            }
        }
    }
}
