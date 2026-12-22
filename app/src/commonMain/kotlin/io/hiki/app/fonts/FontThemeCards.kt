package io.hiki.app.fonts

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsPropertyKey
import androidx.compose.ui.semantics.SemanticsPropertyReceiver
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.hiki.app.icons.FontSymbols
import io.hiki.app.identity.isDarkScheme
import io.hiki.app.properties.focusRing

// The cards of every font theme grid (ui-settings.md §2.1.1 "Card shape"; the user's review, 2026-11-25): the theme
// dialog, the custom flow's three card steps and setup. One inset on all sides for the text, the check and the web's
// ring; corners concentric with the check; the same radius selected or not.

/** The cards' measurements (ui-settings.md §2.1.1 "Cards"); tests measure against these. */
internal object FontCardMetrics {
    /** The one inset: text, check and ring (16 dp on phones). */
    val Inset: Dp = 20.dp
    val PhoneInset: Dp = 16.dp

    /** The check circle (`secondary`, top end on the inset). */
    val Check: Dp = 24.dp

    /** The text stays this far from the end inset on the check's line: the check and an 8 dp gap. */
    val CheckClearance: Dp = 32.dp

    /** The web's loading ring (centred where the check sits; to its start when the check shows). */
    val Ring: Dp = 20.dp

    /** A press tightens the corners by this much while held. */
    val PressShrink: Dp = 8.dp

    /** The gap between cards. */
    val Gap: Dp = 8.dp

    fun inset(compact: Boolean): Dp = if (compact) PhoneInset else Inset

    /** Concentric with the check: its radius plus the inset (32 dp, 28 dp on phones). */
    fun corner(compact: Boolean): Dp = Check / 2 + inset(compact)
}

/** A card grid's kind: its card height and minimum column width (and phone columns), as the mockup's `.cgrid` classes. */
internal enum class FontCardGrid(val height: Dp, val phoneHeight: Dp, val minColumn: Dp, val phoneColumns: Int) {
    Themes(140.dp, 124.dp, 200.dp, 2),
    Headers(120.dp, 120.dp, 220.dp, 2),
    Bodies(164.dp, 164.dp, 260.dp, 1),
    Codes(120.dp, 120.dp, 260.dp, 1),
    ;

    fun height(compact: Boolean): Dp = if (compact) phoneHeight else height

    /** Columns for [width]: as many [minColumn]-wide columns as fit (CSS `repeat(auto-fill, minmax(…, 1fr))`). */
    fun columns(width: Dp, compact: Boolean): Int =
        if (compact) phoneColumns else maxOf(1, ((width + FontCardMetrics.Gap) / (minColumn + FontCardMetrics.Gap)).toInt())
}

/** The card's corner radius, for tests (the shape itself isn't in the semantics tree). */
internal val FontCardCornerKey = SemanticsPropertyKey<Dp>("FontCardCorner")
private var SemanticsPropertyReceiver.fontCardCorner by FontCardCornerKey

/** Whether this card's fonts are there (web: [PreviewFacesLoaded]); false shows the card's loading state. */
internal val LocalPreviewFontsLoaded = compositionLocalOf { true }

/**
 * [content] (one card) with [LocalPreviewFontsLoaded] true once [faces] are loaded (web: they load when the card is
 * shown; desktop and Android: at once). Per card, so a card never waits for fonts it doesn't draw with
 * (docs/web-load-perf.md P8); the card keeps its fixed size and draws in the interface font until then.
 */
@Composable
internal fun PreviewFacesLoaded(faces: List<FontFace>, content: @Composable () -> Unit) {
    val loaded = rememberFacesLoaded(faces)
    CompositionLocalProvider(LocalPreviewFontsLoaded provides loaded, content = content)
}

/** Whether the grids lay out for phones (full-screen dialogs: 2 or 1 columns, the 16 dp inset). */
internal val LocalFontDialogCompact = compositionLocalOf { false }

/** The page tone the cards sit on, so each reads as a little page (`surfaceContainerLowest` light, `Low` dark and full screen). */
@Composable
internal fun fontCardTone(compact: Boolean): Color =
    if (compact || isDarkScheme()) MaterialTheme.colorScheme.surfaceContainerLow else MaterialTheme.colorScheme.surfaceContainerLowest

/** [items] as a grid of [grid] cards on the full width (the dialog's 24 dp content edge), [FontCardMetrics.Gap] apart. */
@Composable
internal fun <Item> FontCardGridLayout(grid: FontCardGrid, items: List<Item>, modifier: Modifier = Modifier, card: @Composable (Item) -> Unit) {
    val compact = LocalFontDialogCompact.current
    BoxWithConstraints(modifier.fillMaxWidth()) {
        val columns = grid.columns(maxWidth, compact)
        Column(verticalArrangement = Arrangement.spacedBy(FontCardMetrics.Gap)) {
            items.chunked(columns).forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(FontCardMetrics.Gap)) {
                    row.forEach { item -> Box(Modifier.weight(1f)) { card(item) } }
                    repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }
    }
}

/**
 * One card: [grid]'s height, the page tone (`secondaryContainer` when [selected], with the check), 8 % hover layer,
 * corners tightened by 8 dp while pressed. [loading] (web, fonts not there yet) shows the 20 dp ring. [content] lays
 * out its own lines; the first line keeps [FontCardMetrics.CheckClearance] from the end.
 */
@Composable
internal fun FontCard(
    grid: FontCardGrid,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    testTag: String? = null,
    description: String? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val compact = LocalFontDialogCompact.current
    val loading = !LocalPreviewFontsLoaded.current
    val colors = MaterialTheme.colorScheme
    val motion = MaterialTheme.motionScheme
    val inset = FontCardMetrics.inset(compact)
    val corner = FontCardMetrics.corner(compact)
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val hovered by interactionSource.collectIsHoveredAsState()
    val radius by animateDpAsState(if (pressed) corner - FontCardMetrics.PressShrink else corner, motion.fastSpatialSpec())
    val shape = RoundedCornerShape(radius)
    val layerAlpha by animateFloatAsState(if (hovered || pressed) 0.08f else 0f, motion.fastEffectsSpec())
    val contentColor = if (selected) colors.onSecondaryContainer else colors.onSurface
    Box(
        modifier
            .fillMaxWidth()
            .height(grid.height(compact))
            .clip(shape)
            .background(if (selected) colors.secondaryContainer else fontCardTone(compact))
            .background(contentColor.copy(alpha = layerAlpha))
            .focusRing(interactionSource, shape)
            .clickable(interactionSource, indication = null, role = Role.RadioButton, onClick = onClick)
            .semantics {
                this.selected = selected
                fontCardCorner = corner
                if (loading) stateDescription = "Loading"
                if (description != null) contentDescription = description
            }
            .then(if (testTag != null) Modifier.testTag(testTag) else Modifier),
    ) {
        CompositionLocalProvider(androidx.compose.material3.LocalContentColor provides contentColor) {
            Column(Modifier.fillMaxSize().padding(inset), verticalArrangement = Arrangement.spacedBy(4.dp), content = content)
        }
        val checkScale by animateFloatAsState(if (selected) 1f else 0f, motion.fastSpatialSpec())
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = inset, end = inset)
                .size(FontCardMetrics.Check)
                .graphicsLayer {
                    scaleX = checkScale
                    scaleY = checkScale
                }
                .clip(CircleShape)
                .background(colors.secondary)
                .then(if (testTag != null) Modifier.testTag("$testTag-check") else Modifier),
        ) {
            Icon(FontSymbols.Check, contentDescription = null, tint = colors.onSecondary, modifier = Modifier.size(18.dp))
        }
        if (loading) {
            val ringInset = inset + (FontCardMetrics.Check - FontCardMetrics.Ring) / 2
            CircularProgressIndicator(
                strokeWidth = 2.dp,
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .padding(top = ringInset, end = if (selected) ringInset + FontCardMetrics.Check + 8.dp else ringInset)
                    .size(FontCardMetrics.Ring)
                    .then(if (testTag != null) Modifier.testTag("$testTag-loading") else Modifier),
            )
        }
    }
}

/**
 * A line of a card in [family] at [weight]; while the fonts load (web) it draws in the interface font, `onSurfaceVariant`
 * (`onSecondaryContainer` when selected), as the mockup's `.wait`.
 */
@Composable
internal fun CardLine(
    text: String,
    family: FontFamily,
    weight: Int,
    fontSize: TextUnit,
    lineHeight: TextUnit,
    modifier: Modifier = Modifier,
    maxLines: Int = 1,
    clearCheck: Boolean = false,
    color: Color = Color.Unspecified,
    softWrap: Boolean = maxLines > 1,
) {
    val loading = !LocalPreviewFontsLoaded.current
    val interfaceFamily = LocalThemeFonts.current?.interfaceFamily ?: FontFamily.Default
    Text(
        text,
        style = TextStyle(
            fontFamily = if (loading) interfaceFamily else family,
            fontWeight = FontWeight(weight.coerceIn(1, 1000)),
            fontSize = fontSize,
            lineHeight = lineHeight,
        ),
        color = if (loading && color == Color.Unspecified) MaterialTheme.colorScheme.onSurfaceVariant else color,
        maxLines = maxLines,
        softWrap = softWrap,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.fillMaxWidth().padding(end = if (clearCheck) FontCardMetrics.CheckClearance else 0.dp).then(modifier),
    )
}

/** A card's caption (12/16, the interface font at label weight, `onSurfaceVariant`; `onSecondaryContainer` selected). */
@Composable
internal fun CardCaption(text: String, selected: Boolean, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Text(
        text,
        style = MaterialTheme.typography.labelMedium.copy(fontSize = 12.sp, lineHeight = 16.sp),
        color = if (selected) colors.onSecondaryContainer else colors.onSurfaceVariant,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}

/** The theme cards' one-line descriptions (ui-settings.md §2.1.1, the mockup's). */
internal val ThemeBlurbs: Map<String, String> = mapOf(
    "default" to "Friendly and round. The Hiki look.",
    "classic" to "Neutral and compact, as Hiki was.",
    "editorial" to "Quiet serif headlines, an elegant text face.",
    "playful" to "High-contrast headlines over clean text.",
    "modern" to "Geometric headings with small quirks.",
    "quantum" to "Bold display headings, product-site sharp.",
    "readable" to "Every letter distinct, for long reads.",
    "expressive" to "Warm, quirky headings, soft text.",
)

internal const val CUSTOM_BLURB = "Your own mix of fonts and weights."

/** A theme card: its name in its heading font, a line in its body font, the font names as the caption. */
@Composable
internal fun ThemeCard(name: String, blurb: String, selection: FontSelection, selected: Boolean, onClick: () -> Unit, testTag: String) {
    val compact = LocalFontDialogCompact.current
    val fonts = previewThemeFonts(selection)
    val caption = if (selection.heading == selection.body) selection.heading.displayName else "${selection.heading.displayName} · ${selection.body.displayName}"
    val nameSize = if (compact) 20f else 24f
    PreviewFacesLoaded(remember(selection) { facesOf(selection) }) {
        FontCard(FontCardGrid.Themes, selected, onClick, testTag = testTag, description = name) {
            CardLine(
                name, fonts.heading, fonts.weights.headingLarge,
                fontSize = (nameSize * fonts.headingSizeScale).sp, lineHeight = if (compact) 28.sp else 32.sp,
                clearCheck = true, modifier = Modifier.testTag("$testTag-name"),
            )
            CardLine(blurb, fonts.body, fonts.weights.body, fontSize = if (compact) 13.sp else 14.sp, lineHeight = if (compact) 18.sp else 20.sp, maxLines = 2)
            Spacer(Modifier.weight(1f))
            CardCaption(caption, selected)
        }
    }
}

/** Step 1: "Recipes" at the font's H1/H2 weight and the font's name, both in that font only. */
@Composable
internal fun HeaderFontCard(choice: FontChoice, selected: Boolean, onClick: () -> Unit, testTag: String) {
    val compact = LocalFontDialogCompact.current
    val options = choice.weightOptions()
    val sampleWeight = options.snap(700f)
    val nameWeight = options.snap(500f)
    val family = previewFontFamily(choice, listOf(sampleWeight, nameWeight))
    val scale = choice.family?.sizeScale ?: 1f
    PreviewFacesLoaded(remember(choice, sampleWeight, nameWeight) { previewFaces(choice, listOf(sampleWeight, nameWeight)) }) {
        FontCard(FontCardGrid.Headers, selected, onClick, testTag = testTag, description = choice.displayName) {
            CardLine("Recipes", family, sampleWeight, fontSize = ((if (compact) 24f else 28f) * scale).sp, lineHeight = ((if (compact) 24f else 28f) * scale * 1.2f).sp, clearCheck = true, modifier = Modifier.testTag("$testTag-name"))
            Spacer(Modifier.weight(1f))
            CardLine(choice.displayName, family, nameWeight, fontSize = 14.sp, lineHeight = 20.sp)
        }
    }
}

/** Step 2: "Currently reading" in the chosen header font, then body text and the name in the candidate font. */
@Composable
internal fun BodyFontCard(choice: FontChoice, header: FontChoice, selected: Boolean, onClick: () -> Unit, testTag: String) {
    val headerOptions = header.weightOptions()
    val headerWeight = headerOptions.snap(700f)
    val headerFamily = previewFontFamily(header, listOf(headerWeight))
    val bodyWeight = choice.weightOptions().snap((choice.family?.bodyWeight ?: 400).toFloat())
    val family = previewFontFamily(choice, listOf(bodyWeight))
    val scale = header.family?.sizeScale ?: 1f
    val faces = remember(choice, header, headerWeight, bodyWeight) { (previewFaces(header, listOf(headerWeight)) + previewFaces(choice, listOf(bodyWeight))).distinct() }
    PreviewFacesLoaded(faces) {
        FontCard(FontCardGrid.Bodies, selected, onClick, testTag = testTag, description = choice.displayName) {
            CardLine("Currently reading", headerFamily, headerWeight, fontSize = (20f * scale).sp, lineHeight = (28f * scale).sp, clearCheck = true, modifier = Modifier.testTag("$testTag-name"))
            CardLine("Everything I want to read this winter, with notes as I go. The list sorts itself by status.", family, bodyWeight, fontSize = 15.sp, lineHeight = 22.sp, maxLines = 2)
            Spacer(Modifier.weight(1f))
            CardLine(choice.nameWithBodyWeight(), family, bodyWeight, fontSize = 14.sp, lineHeight = 20.sp)
        }
    }
}

/** Step 3: two lines of Kotlin and the name ("JetBrains Mono · ligatures"), in that font. */
@Composable
internal fun CodeFontCard(choice: FontChoice, selected: Boolean, onClick: () -> Unit, testTag: String) {
    val family = previewFontFamily(choice, listOf(400))
    val name = if (choice.family?.ligatures == true) "${choice.displayName} · ligatures" else choice.displayName
    PreviewFacesLoaded(remember(choice) { previewFaces(choice, listOf(400)) }) {
        FontCard(FontCardGrid.Codes, selected, onClick, testTag = testTag, description = choice.displayName) {
            CardLine("val next = books\n  .filter { it.rating >= 4 } // => 3", family, 400, fontSize = 14.sp, lineHeight = 22.sp, maxLines = 2, softWrap = false, clearCheck = true, modifier = Modifier.testTag("$testTag-name"))
            Spacer(Modifier.weight(1f))
            CardLine(name, family, 400, fontSize = 14.sp, lineHeight = 20.sp)
        }
    }
}

/** "Installed fonts…" (desktop): an outlined card with a 40 dp tile, opening the installed fonts dialog. */
@Composable
internal fun InstalledFontsCard(grid: FontCardGrid, onClick: () -> Unit, testTag: String) {
    val compact = LocalFontDialogCompact.current
    val colors = MaterialTheme.colorScheme
    val corner = FontCardMetrics.corner(compact)
    val shape = RoundedCornerShape(corner)
    val interactionSource = remember { MutableInteractionSource() }
    val hovered by interactionSource.collectIsHoveredAsState()
    Column(
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
        modifier = Modifier
            .fillMaxWidth()
            .height(grid.height(compact))
            .clip(shape)
            .border(1.dp, colors.outlineVariant, shape)
            .background(colors.onSurface.copy(alpha = if (hovered) 0.08f else 0f))
            .focusRing(interactionSource, shape)
            .clickable(interactionSource, indication = null, role = Role.Button, onClick = onClick)
            .semantics { fontCardCorner = corner }
            .testTag(testTag)
            .padding(FontCardMetrics.inset(compact)),
    ) {
        io.hiki.app.identity.RowIconCircle(FontSymbols.Add)
        Text("Installed fonts…", style = MaterialTheme.typography.bodyLarge, color = colors.onSurface)
        CardCaption("Fonts on this computer", selected = false)
    }
}
