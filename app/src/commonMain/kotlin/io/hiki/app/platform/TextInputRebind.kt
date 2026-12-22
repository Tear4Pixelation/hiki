package io.hiki.app.platform

import androidx.compose.foundation.text.input.InputTransformation
import androidx.compose.foundation.text.input.TextFieldBuffer
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.delete
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusManager
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.utf16CodePoint
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextRange
import kotlinx.coroutines.launch

/**
 * A key press kept while a text field's input session starts ([startFieldKeyHold]): the DOM `key` value ("a", "A",
 * "Backspace", "Enter"), the physical `code`, Shift, and the primary modifier (Ctrl, or Cmd on Apple).
 */
internal data class HeldKey(val key: String, val code: String = "", val shift: Boolean = false, val primary: Boolean = false)

/**
 * A single-line field's [InputTransformation] that puts a keystroke the web's input session placed at an older caret
 * back at the field's caret ([io.hiki.app.editor.StaleWebCaret]; fast typing scrambled "Find test page" into
 * "Find agetest p" in the Ctrl+K field). Nothing off the web.
 */
internal class StaleCaretRepair(private val field: TextFieldState) : InputTransformation {
    override fun TextFieldBuffer.transformInput() {
        if (changes.changeCount > 0) io.hiki.app.editor.StaleWebCaret.repair(this, composing = field.composition != null)
    }
}

/** Where kept keys come from and go to: the platform's [startFieldKeyHold] functions, or a test's stand-in. */
internal interface FieldKeyHold {
    fun start()
    fun take(): List<HeldKey>
    fun replay(keys: List<HeldKey>)
}

internal object PlatformFieldKeyHold : FieldKeyHold {
    override fun start() = startFieldKeyHold()
    override fun take(): List<HeldKey> = takeHeldFieldKeys()
    override fun replay(keys: List<HeldKey>) = replayKeysToPage(keys)
}

/**
 * Types [keys] into [field] in order, as the field would: characters replace the selection, Ctrl/Cmd+A selects all,
 * Backspace and Delete delete the selection or one character. Returns the keys from the first one it can't type
 * (Enter, Escape, arrows, Tab: the field's own handlers decide), to be replayed as key presses.
 */
internal fun applyHeldKeys(field: TextFieldState, keys: List<HeldKey>): List<HeldKey> {
    for ((index, heldKey) in keys.withIndex()) {
        val typed = when {
            heldKey.primary && heldKey.key.equals("a", ignoreCase = true) -> {
                field.edit { selection = TextRange(0, length) }
                true
            }
            heldKey.primary -> false
            heldKey.key == "Backspace" || heldKey.key == "Delete" -> {
                field.edit {
                    val start = selection.min
                    val end = selection.max
                    when {
                        start != end -> {
                            delete(start, end)
                            selection = TextRange(start)
                        }
                        heldKey.key == "Backspace" && start > 0 -> {
                            val from = previousCharacterStart(this.toString(), start)
                            delete(from, start)
                            selection = TextRange(from)
                        }
                        heldKey.key == "Delete" && end < length -> {
                            delete(end, nextCharacterEnd(this.toString(), end))
                            selection = TextRange(end)
                        }
                    }
                }
                true
            }
            isTypedCharacter(heldKey.key) -> {
                field.edit {
                    val start = selection.min
                    replace(start, selection.max, heldKey.key)
                    selection = TextRange(start + heldKey.key.length)
                }
                true
            }
            else -> false
        }
        if (!typed) return keys.subList(index, keys.size)
    }
    return emptyList()
}

/**
 * Types [kept] into [field] ([applyHeldKeys], the rest replayed), then holds for two more frames and types what came
 * meanwhile: a key right behind the kept ones would reach Compose's hidden input before it shows the typed text, and
 * get lost ("callout" became "calout" after Ctrl+H).
 */
internal suspend fun typeHeldKeys(field: TextFieldState, keyHold: FieldKeyHold, kept: List<HeldKey>) {
    if (kept.isEmpty()) return
    keyHold.replay(applyHeldKeys(field, kept))
    keyHold.start()
    try {
        repeat(2) { withFrameNanos { } }
    } finally {
        keyHold.replay(applyHeldKeys(field, keyHold.take()))
    }
}

/** A DOM `key` value that is one character (one UTF-16 unit, or a surrogate pair), not a named key like "Enter". */
private fun isTypedCharacter(key: String): Boolean = when (key.length) {
    1 -> key[0].code >= ' '.code && key[0].code != 0x7f
    2 -> key[0].isHighSurrogate() && key[1].isLowSurrogate()
    else -> false
}

private fun previousCharacterStart(text: String, offset: Int): Int =
    if (offset >= 2 && text[offset - 1].isLowSurrogate() && text[offset - 2].isHighSurrogate()) offset - 2 else offset - 1

private fun nextCharacterEnd(text: String, offset: Int): Int =
    if (offset + 1 < text.length && text[offset].isHighSurrogate() && text[offset + 1].isLowSurrogate()) offset + 2 else offset + 1

/**
 * Waits until the field behind [focusRequester] has the focus and, on the web, its hidden DOM input (the text input
 * session; Compose starts it a frame or two after the focus). When the field holds the focus without one after a few
 * frames, it is started again ([rebindTextInput]). Gives up after about a second.
 */
internal suspend fun awaitTextInput(
    fieldFocused: () -> Boolean,
    focusRequester: FocusRequester,
    focusManager: FocusManager,
    hasDomInput: () -> Boolean = ::textInputHasDomFocus,
    focusCanvas: () -> Unit = ::focusComposeCanvas,
) {
    var framesWithoutInput = 0
    repeat(60) {
        if (fieldFocused() && hasDomInput()) return
        withFrameNanos { }
        if (fieldFocused() && !hasDomInput()) {
            framesWithoutInput++
            if (framesWithoutInput == 3) rebindTextInput(focusRequester, focusManager, focusCanvas)
        }
    }
}

/**
 * Web: Compose can keep a text field focused after its hidden DOM input (the text input session) is gone, for example
 * when the session's coroutine died on a selection sync. Typed keys then reach the canvas and nothing types. Put this
 * outermost on a text field: on a key press while the field is focused and the hidden input is missing, that key and
 * the ones after it are kept ([FieldKeyHold]), the field gives up the focus and takes it again (a new session), and
 * then the kept keys are typed into [field] in order ([applyHeldKeys]); nothing is lost. Keys the field types itself
 * (Enter, arrows) go on to its handlers. On the desktop and Android [hasDomInput] is always true: nothing happens.
 */
@Composable
internal fun Modifier.rebindLostTextInput(
    field: TextFieldState,
    hasDomInput: () -> Boolean = ::textInputHasDomFocus,
    focusCanvas: () -> Unit = ::focusComposeCanvas,
    keyHold: FieldKeyHold = PlatformFieldKeyHold,
): Modifier {
    val focusRequester = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val coroutineScope = rememberCoroutineScope()
    val fieldFocused = remember { booleanArrayOf(false) }
    val rebinding = remember { booleanArrayOf(false) }
    return this
        .focusRequester(focusRequester)
        .onFocusChanged { focusState -> fieldFocused[0] = focusState.isFocused }
        .onPreviewKeyEvent { event ->
            if (event.type != KeyEventType.KeyDown || !fieldFocused[0] || rebinding[0]) return@onPreviewKeyEvent false
            if (hasDomInput()) {
                if (!isSelectAll(event)) return@onPreviewKeyEvent false
                // Ctrl/Cmd+A: Compose copies the new selection to its hidden input a frame later, and on the web a key
                // typed before that went in at the old caret or lost letters ("release" became "ease"). So the
                // field selects all itself and keeps the next keys until the copy is done, then types them.
                rebinding[0] = true
                keyHold.start()
                field.edit { selection = TextRange(0, length) }
                coroutineScope.launch {
                    try {
                        repeat(2) { withFrameNanos { } }
                    } finally {
                        rebinding[0] = false
                        typeHeldKeys(field, keyHold, keyHold.take())
                    }
                }
                return@onPreviewKeyEvent true
            }
            val trigger = heldKeyOf(event) ?: return@onPreviewKeyEvent false
            rebinding[0] = true
            keyHold.start()
            // Taking the focus again can move the caret (to the end); the keys type at the selection they were typed at.
            val textAtTrigger = field.text.toString()
            val selectionAtTrigger = field.selection
            coroutineScope.launch {
                try {
                    rebindTextInput(focusRequester, focusManager, focusCanvas)
                    awaitTextInput({ fieldFocused[0] }, focusRequester, focusManager, hasDomInput, focusCanvas)
                } finally {
                    rebinding[0] = false
                    if (field.text.toString() == textAtTrigger) field.edit { selection = selectionAtTrigger }
                    typeHeldKeys(field, keyHold, listOf(trigger) + keyHold.take())
                }
            }
            true
        }
}

/**
 * Starts a new text input session for the field behind [focusRequester]: the canvas takes the browser's focus, the
 * field gives up Compose's focus and, a frame later, takes it again.
 */
internal suspend fun rebindTextInput(focusRequester: FocusRequester, focusManager: FocusManager, focusCanvas: () -> Unit = ::focusComposeCanvas) {
    focusCanvas()
    focusManager.clearFocus(force = true)
    withFrameNanos { }
    runCatching { focusRequester.requestFocus() }
}

/** Select all: Cmd+A on Apple (Ctrl+A goes to the line start there), else Ctrl+A. */
private fun isSelectAll(event: KeyEvent): Boolean {
    val primary = if (isApplePlatform()) event.isMetaPressed && !event.isCtrlPressed else event.isCtrlPressed && !event.isMetaPressed
    return primary && !event.isAltPressed && !event.isShiftPressed && event.key == Key.A
}

/** The key press as a [HeldKey] that [applyHeldKeys] can type (a character, Ctrl/Cmd+A, Backspace, Delete), or null. */
private fun heldKeyOf(event: KeyEvent): HeldKey? {
    val primary = event.isCtrlPressed || event.isMetaPressed
    if (event.isAltPressed) return null
    return when {
        primary && event.key == Key.A -> HeldKey("a", "KeyA", event.isShiftPressed, primary = true)
        primary -> null
        event.key == Key.Backspace -> HeldKey("Backspace", "Backspace")
        event.key == Key.Delete -> HeldKey("Delete", "Delete")
        event.utf16CodePoint >= ' '.code && event.utf16CodePoint != 0x7f -> HeldKey(event.utf16CodePoint.toChar().toString(), shift = event.isShiftPressed)
        else -> null
    }
}
