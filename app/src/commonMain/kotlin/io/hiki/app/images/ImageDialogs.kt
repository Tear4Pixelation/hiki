package io.hiki.app.images

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.ShareSymbols

/** The insertion flow's dialog (approved mockup "Over 10 MB"): the confirm is FilledTonal, the others Text buttons. */
@Composable
internal fun ImageInsertionDialog(dialog: ImageDialog) {
    when (dialog) {
        is ImageDialog.Downscale -> DownscaleDialog(dialog)
        is ImageDialog.AnimatedWarning -> AlertDialog(
            onDismissRequest = { dialog.answer.complete(false) },
            title = { Text("Scale down an animation?") },
            text = {
                Text(
                    "“${dialog.name}” is an animated GIF of ${ImageInsertion.sizeText(dialog.byteSize)}. Images can be up to 10 MB, and a " +
                        "scaled-down copy keeps only its first frame.",
                )
            },
            confirmButton = { FilledTonalButton(onClick = { dialog.answer.complete(true) }) { Text("Continue") } },
            dismissButton = { TextButton(onClick = { dialog.answer.complete(false) }) { Text("Cancel") } },
            modifier = Modifier.testTag(IMAGE_ANIMATION_DIALOG_TAG),
        )
        is ImageDialog.SvgTooLarge -> AlertDialog(
            onDismissRequest = { dialog.answer.complete(Unit) },
            icon = { Icon(ShareSymbols.Error, contentDescription = null, tint = MaterialTheme.colorScheme.error) },
            title = { Text("This SVG is too large", textAlign = TextAlign.Center) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        buildAnnotatedString {
                            append("“${dialog.name}” is ")
                            withStyle(SpanStyle(color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.Medium)) { append(ImageInsertion.sizeText(dialog.byteSize)) }
                            append(". Images can be up to 10 MB, and an SVG drawing can't be scaled down like a photo.")
                        },
                    )
                    Text("Simplify the drawing, or export it as a PNG, then add it again.")
                }
            },
            confirmButton = { FilledTonalButton(onClick = { dialog.answer.complete(Unit) }) { Text("OK") } },
            modifier = Modifier.testTag(IMAGE_SVG_DIALOG_TAG),
        )
    }
}

@Composable
private fun DownscaleDialog(dialog: ImageDialog.Downscale) {
    val colors = MaterialTheme.colorScheme
    val chosen = dialog.options.firstOrNull { it.edge == dialog.choice && it.fits }
    AlertDialog(
        onDismissRequest = { dialog.answer.complete(null) },
        title = { Text("Scale the image down?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    buildAnnotatedString {
                        append("“${dialog.name}” is ")
                        withStyle(SpanStyle(color = colors.onSurface, fontWeight = FontWeight.Medium)) { append(ImageInsertion.sizeText(dialog.byteSize)) }
                        append(" (${dialog.info.width} × ${dialog.info.height} px). Images can be up to 10 MB, so Hiki can scale this one down on this device before uploading. The file on your device stays as it is.")
                    },
                )
                Text(
                    "Longest edge",
                    style = MaterialTheme.typography.titleSmall,
                    color = colors.onSurface,
                    modifier = Modifier.padding(top = 16.dp, bottom = 8.dp),
                )
                Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    dialog.options.forEachIndexed { index, option ->
                        val first = index == 0
                        val last = index == dialog.options.lastIndex
                        val shape = RoundedCornerShape(
                            topStart = if (first) 16.dp else 4.dp,
                            topEnd = if (first) 16.dp else 4.dp,
                            bottomStart = if (last) 16.dp else 4.dp,
                            bottomEnd = if (last) 16.dp else 4.dp,
                        )
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .heightIn(min = 56.dp)
                                .clip(shape)
                                .background(colors.surfaceContainerHighest)
                                .selectable(selected = option.edge == dialog.choice, enabled = option.fits, role = Role.RadioButton) { dialog.choice = option.edge }
                                .padding(start = 4.dp, end = 16.dp, top = 8.dp, bottom = 8.dp)
                                .testTag("$IMAGE_DOWNSCALE_OPTION_TAG-${option.edge}"),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(selected = option.edge == dialog.choice, onClick = null, enabled = option.fits, modifier = Modifier.padding(horizontal = 8.dp))
                            Text(
                                "${option.edge} px",
                                style = MaterialTheme.typography.bodyLarge,
                                color = colors.onSurface,
                                modifier = Modifier.weight(1f).alpha(if (option.fits) 1f else 0.38f),
                            )
                            Spacer(Modifier.width(12.dp))
                            Text(
                                "${option.width} × ${option.height} · ≈ ${ImageInsertion.sizeText(option.estimatedBytes)}" + if (option.fits) "" else "\nstill too large",
                                style = MaterialTheme.typography.bodyMedium,
                                color = if (option.fits) colors.onSurfaceVariant else colors.error,
                                textAlign = TextAlign.End,
                            )
                        }
                    }
                }
                if (dialog.batchCount > 1) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(top = 8.dp)
                            .toggleable(value = dialog.useForAll, role = Role.Checkbox) { dialog.useForAll = it }
                            .testTag(IMAGE_DOWNSCALE_ALL_TAG),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = dialog.useForAll, onCheckedChange = null, modifier = Modifier.padding(12.dp))
                        Text("Use for all ${dialog.batchCount} images", style = MaterialTheme.typography.bodyLarge, color = colors.onSurface)
                    }
                }
            }
        },
        confirmButton = {
            FilledTonalButton(
                onClick = { chosen?.let { dialog.answer.complete(DownscaleAnswer(it.edge, dialog.useForAll)) } },
                enabled = chosen != null,
                modifier = Modifier.testTag(IMAGE_DOWNSCALE_CONFIRM_TAG),
            ) { Text("Scale down") }
        },
        dismissButton = { TextButton(onClick = { dialog.answer.complete(null) }) { Text("Cancel") } },
        modifier = Modifier.testTag(IMAGE_DOWNSCALE_DIALOG_TAG),
    )
}

internal const val IMAGE_DOWNSCALE_DIALOG_TAG = "image-downscale-dialog"
internal const val IMAGE_DOWNSCALE_OPTION_TAG = "image-downscale-option"
internal const val IMAGE_DOWNSCALE_ALL_TAG = "image-downscale-all"
internal const val IMAGE_DOWNSCALE_CONFIRM_TAG = "image-downscale-confirm"
internal const val IMAGE_SVG_DIALOG_TAG = "image-svg-dialog"
internal const val IMAGE_ANIMATION_DIALOG_TAG = "image-animation-dialog"
