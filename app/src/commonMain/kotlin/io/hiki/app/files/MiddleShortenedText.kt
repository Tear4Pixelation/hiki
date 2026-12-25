package io.hiki.app.files

import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.rememberTextMeasurer
import io.hiki.core.files.FileNames

/** A file's [name] on one line, shortened in the middle to the width there is: its ending always stays. */
@Composable
internal fun FileNameText(name: String, style: TextStyle, color: Color, modifier: Modifier = Modifier) {
    BoxWithConstraints(modifier) {
        val measurer = rememberTextMeasurer()
        val room = constraints.maxWidth
        val shown = remember(name, style, room) {
            fun fits(text: String) = measurer.measure(text, style, softWrap = false, maxLines = 1).size.width <= room
            if (fits(name)) {
                name
            } else {
                var shortest = MIN_SHOWN
                var tooLong = name.length
                while (tooLong - shortest > 1) {
                    val middle = (shortest + tooLong) / 2
                    if (fits(FileNames.shortened(name, middle))) shortest = middle else tooLong = middle
                }
                FileNames.shortened(name, shortest)
            }
        }
        // A screen reader hears the whole name.
        Text(shown, style = style, color = color, maxLines = 1, softWrap = false, modifier = if (shown == name) Modifier else Modifier.semantics { contentDescription = name })
    }
}

private const val MIN_SHOWN = 8
