package io.hiki.app.editor.spelling

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.text.TextLayoutResult
import io.hiki.app.editor.PageEditorState
import io.hiki.core.find.FindUnitKey

/** Where a plain text of the page, its title or a caption, is on the screen. The layout has the same offsets as the text. */
internal class PlacedText {
    /** Of the layout's top left corner, wherever the text is scrolled to. */
    var coordinates: LayoutCoordinates? = null
    var layout: TextLayoutResult? = null
}

/** The plain texts that are composed now. */
internal class PlacedTexts {
    private val placed = HashMap<FindUnitKey, PlacedText>()

    fun find(key: FindUnitKey): PlacedText? = placed[key]

    fun add(key: FindUnitKey, text: PlacedText) {
        placed[key] = text
    }

    fun remove(key: FindUnitKey, text: PlacedText) {
        if (placed[key] === text) placed.remove(key)
    }
}

/** The place of the text [key], known to the page's spelling while this is composed. */
@Composable
internal fun rememberPlacedText(editor: PageEditorState, key: FindUnitKey): PlacedText {
    val text = remember(key) { PlacedText() }
    val spelling = editor.spelling
    DisposableEffect(spelling, key, text) {
        spelling?.placedTexts?.add(key, text)
        onDispose { spelling?.placedTexts?.remove(key, text) }
    }
    return text
}
