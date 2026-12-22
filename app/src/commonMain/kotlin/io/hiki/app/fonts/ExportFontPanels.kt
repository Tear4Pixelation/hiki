package io.hiki.app.fonts

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import io.hiki.app.identity.segmentShape

// The Export dialog's Custom font submenu (docs/pdf-export-options.md "As decided": Choose theme, Custom theme): the
// font theme dialogs' cards and weight sliders, laid out in the options pane. Only bundled catalogue families: a PDF
// embeds the font file, so system fonts aren't offered.

/** The theme presets as cards; [selectedId] is ticked. */
@Composable
internal fun ExportThemeCards(selectedId: String, onPick: (String) -> Unit) {
    FontCardGridLayout(FontCardGrid.Themes, FontRegistry.presets, modifier = Modifier.testTag("export-font-themes")) { preset ->
        ThemeCard(preset.name, ThemeBlurbs[preset.id].orEmpty(), FontSelection.of(preset), selected = preset.id == selectedId, onClick = { onPick(preset.id) }, testTag = "export-font-theme-${preset.id}")
    }
}

/** The families [role] can use (bundled ones) as the custom theme dialog's cards; [selection]'s is ticked. */
@Composable
internal fun ExportFamilyCards(role: FontRole, selection: FontSelection, onPick: (FontChoice) -> Unit) {
    val choices = FontRegistry.familiesFor(role).filter { FontResources.isBundled(it.id) }.map { FontChoice.Catalog(it.id) }
    val grid = when (role) {
        FontRole.Heading -> FontCardGrid.Headers
        FontRole.Code -> FontCardGrid.Codes
        else -> FontCardGrid.Bodies
    }
    FontCardGridLayout(grid, choices, modifier = Modifier.testTag("export-font-cards-${role.name.lowercase()}")) { choice ->
        val selected = selection.choiceFor(role) == choice
        val tag = "export-font-${role.name.lowercase()}-${choice.id}"
        when (role) {
            FontRole.Heading -> HeaderFontCard(choice, selected, { onPick(choice) }, testTag = tag)
            FontRole.Code -> CodeFontCard(choice, selected, { onPick(choice) }, testTag = tag)
            else -> BodyFontCard(choice, selection.heading, selected, { onPick(choice) }, testTag = tag)
        }
    }
}

/** The weights a PDF uses: headings (title and every heading level), body text (bold is this + 300) and code. */
internal val ExportWeightRoles: List<Pair<WeightRole, String>> = listOf(
    WeightRole.HeadingLarge to "Headings",
    WeightRole.Body to "Body text",
    WeightRole.Code to "Code",
)

/** One weight row (the Weights dialog's): label, value and slider, as segment [index] of [count]. */
@Composable
internal fun ExportWeightRow(role: WeightRole, label: String, index: Int, count: Int, selection: FontSelection, onChange: (FontSelection) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val choice = selection.choiceFor(role.font)
    val options = choice.weightOptions()
    val weight = selection.weights.of(role)
    val disabled = options is FontWeightOptions.Single
    fun set(value: Int) {
        val snapped = options.snap(value.toFloat())
        val weights = selection.weights.with(role, snapped).let { if (role == WeightRole.HeadingLarge) it.with(WeightRole.PageTitle, snapped).with(WeightRole.HeadingSmall, snapped) else it }
        onChange(selection.copy(weights = weights))
    }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(segmentShape(index, count))
            .background(colors.surfaceContainerHighest)
            .padding(start = 16.dp, end = 16.dp, top = 10.dp, bottom = 8.dp)
            .testTag("export-weight-${role.name.lowercase()}"),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.graphicsLayer { alpha = if (disabled) 0.38f else 1f }) {
            Text(label, style = MaterialTheme.typography.bodyLarge, color = colors.onSurface, modifier = Modifier.weight(1f))
            Text(
                weight.toString(),
                style = MaterialTheme.typography.labelLarge.copy(fontFeatureSettings = "tnum"),
                color = colors.onSurfaceVariant,
                textAlign = TextAlign.End,
                modifier = Modifier.width(40.dp),
            )
        }
        FontWeightSlider(
            label = label,
            weight = weight,
            options = options,
            onSet = { set(it.toInt()) },
            onStep = { direction, large -> set(weight + direction * if (large) 100 else 10) },
            onEnd = { max -> set(if (max) options.max else options.min) },
        )
        Text("${choice.displayName}${if (disabled) " has one weight" else ""}", style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
    }
}

/** A family's name in its own face ("Aa" samples in the Custom theme rows). */
@Composable
internal fun ExportFontSample(choice: FontChoice, weight: Int, modifier: Modifier = Modifier) {
    Box(modifier, contentAlignment = Alignment.Center) {
        Text(
            "Aa",
            style = MaterialTheme.typography.titleMedium.copy(fontFamily = previewFontFamily(choice, listOf(weight)), fontWeight = androidx.compose.ui.text.font.FontWeight(weight)),
            color = MaterialTheme.colorScheme.onSurface,
        )
    }
}

private val FontChoice.id: String
    get() = when (this) {
        is FontChoice.Catalog -> id
        is FontChoice.System -> "system-" + familyName.lowercase().replace(' ', '-')
    }
