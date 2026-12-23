@file:OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)

package io.hiki.app.platform

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.platform.PlatformTextInputMethodRequest
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextEditingScope
import androidx.compose.ui.text.input.TextEditorState
import androidx.compose.ui.text.input.TextFieldValue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

/*
 * iOS only (see FieldKeys.kt). The file has a source folder of its own so that the desktop tests compile it too: they
 * send a field the same edits as Compose's TextInputConnection does for UIKit.
 */

/** Text fields in [content] offer Enter and Backspace to the app's key handlers before they apply them as edits. */
@Composable
internal fun AppKeysTextInput(content: @Composable () -> Unit) {
    val interceptor = remember {
        PlatformTextInputInterceptor { request, nextHandler ->
            coroutineScope { nextHandler.startInputMethod(AppKeysRequest(request, this)) }
        }
    }
    InterceptPlatformTextInput(interceptor, content)
}

private class AppKeysRequest(
    private val original: PlatformTextInputMethodRequest,
    private val scope: CoroutineScope,
) : PlatformTextInputMethodRequest by original {
    /**
     * What UIKit is told the field contains until a handled key's edit is over: Compose doesn't report changes made
     * during an edit to UIKit's keyboard, which would then autocorrect against the text of the block just left.
     */
    private var contentBeforeKey by mutableStateOf<TextFieldValue?>(null)

    override val value: () -> TextFieldValue = { contentBeforeKey ?: original.value() }

    override val state: TextEditorState = object : TextEditorState {
        override val text: String get() = contentBeforeKey?.text ?: original.state.text
        override val selection: TextRange get() = contentBeforeKey?.selection ?: original.state.selection
        override val composition: TextRange? get() = contentBeforeKey.let { before -> if (before != null) before.composition else original.state.composition }
        override val length: Int get() = text.length

        override fun get(index: Int): Char = text[index]

        override fun subSequence(startIndex: Int, endIndex: Int): CharSequence = text.subSequence(startIndex, endIndex)
    }

    /** Enter in a one-line field: its keyboard action, unless a handler takes the key. */
    override val onImeAction: ((ImeAction) -> Unit)? = original.onImeAction?.let { action ->
        { imeAction -> if (!FieldKeys.dispatch(keyDown(Key.Enter, '\n'))) action(imeAction) }
    }

    override val editText: (TextEditingScope.() -> Unit) -> Unit = { edit ->
        val key = if (original.state.composition == null) keyOf(edit) else null
        val before = TextFieldValue(original.state.text, original.state.selection, original.state.composition)
        if (key != null && FieldKeys.dispatch(key)) {
            contentBeforeKey = before
            scope.launch { contentBeforeKey = null }
        } else {
            original.editText(edit)
        }
    }

    /** The key that [edit] stands for: the exact edits of UIKit's deleteBackward() and insertText("\n"), else null. */
    private fun keyOf(edit: TextEditingScope.() -> Unit): KeyEvent? {
        val recorder = EditRecorder()
        recorder.edit()
        return when (recorder.calls.singleOrNull()) {
            DELETE_BEFORE_CARET, DELETE_SELECTION -> keyDown(Key.Backspace, '\b')
            LINE_BREAK -> keyDown(Key.Enter, '\n')
            else -> null
        }
    }

    private fun keyDown(key: Key, character: Char): KeyEvent =
        KeyEvent(key, KeyEventType.KeyDown, character.code, isShiftPressed = key == Key.Enter && FieldKeys.shiftPressed)
}

private const val DELETE_BEFORE_CARET = "delete 1 0"
private const val DELETE_SELECTION = "commit  0"
private const val LINE_BREAK = "commit \n 1"

/** Notes an edit's calls without applying them. */
private class EditRecorder : TextEditingScope {
    val calls = ArrayList<String>()

    override fun deleteSurroundingTextInCodePoints(lengthBeforeCursor: Int, lengthAfterCursor: Int) {
        calls += "delete $lengthBeforeCursor $lengthAfterCursor"
    }

    override fun commitText(text: CharSequence, newCursorPosition: Int) {
        calls += "commit $text $newCursorPosition"
    }

    override fun setComposingText(text: CharSequence, newCursorPosition: Int) {
        calls += "composing text"
    }

    override fun setSelection(start: Int, end: Int) {
        calls += "selection"
    }

    override fun setComposingRegion(start: Int, end: Int) {
        calls += "composing region"
    }

    override fun finishComposingText() {
        calls += "finish composing"
    }
}
