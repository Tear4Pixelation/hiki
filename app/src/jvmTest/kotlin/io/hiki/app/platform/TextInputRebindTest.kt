package io.hiki.app.platform

import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.text.input.setTextAndSelectAll
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.runComposeUiTest
import kotlin.test.Test
import kotlin.test.assertEquals

/** [rebindLostTextInput]: a focused field whose web text input session is gone gets one again on the next key press. */
@OptIn(ExperimentalTestApi::class)
class TextInputRebindTest {

    @Test
    fun aKeyPressWithoutTheHiddenInputRebindsTheFieldAndKeepsTheTypedCharacter() = runComposeUiTest {
        val field = TextFieldState("tues")
        var hiddenInputPresent = true
        var canvasFocusCalls = 0
        setContent {
            BasicTextField(
                state = field,
                modifier = Modifier
                    .rebindLostTextInput(field, hasDomInput = { hiddenInputPresent }, focusCanvas = { canvasFocusCalls++ })
                    .testTag("field"),
            )
        }
        onNodeWithTag("field").performClick()
        waitForIdle()
        onNodeWithTag("field").assertIsFocused()
        field.setTextAndSelectAll("tues")
        waitForIdle()

        // The session died (Ctrl+A raced a typed key on the web): the next key rebinds and still types.
        hiddenInputPresent = false
        onNodeWithTag("field").performKeyInput { pressKey(Key.R) }
        hiddenInputPresent = true
        waitForIdle()

        assertEquals(1, canvasFocusCalls)
        onNodeWithTag("field").assertIsFocused()
        assertEquals("r", field.text.toString())

        // With the hidden input back, typing reaches the field as usual and nothing rebinds.
        onNodeWithTag("field").performTextInput("e")
        waitForIdle()
        assertEquals(1, canvasFocusCalls)
        assertEquals("re", field.text.toString())
    }

    @Test
    fun theKeyThatTriggersARebindAndTheKeysAfterItAreAllTyped() = runComposeUiTest {
        // The session is gone; Ctrl+A arrives first, "ship" right behind it (kept by the hold while the field rebinds).
        val field = TextFieldState("tues")
        var hiddenInputPresent = false
        val hold = object : FieldKeyHold {
            var starts = 0
            var held = "ship".map { letter -> HeldKey(letter.toString()) }
            override fun start() { starts++ }
            override fun take(): List<HeldKey> = held.also { held = emptyList() }
            override fun replay(keys: List<HeldKey>) { check(keys.isEmpty()) { "nothing to replay: $keys" } }
        }
        setContent {
            BasicTextField(
                state = field,
                modifier = Modifier
                    .rebindLostTextInput(field, hasDomInput = { hiddenInputPresent }, focusCanvas = { hiddenInputPresent = true }, keyHold = hold)
                    .testTag("field"),
            )
        }
        onNodeWithTag("field").performClick()
        waitForIdle()
        onNodeWithTag("field").performKeyInput {
            keyDown(Key.CtrlLeft)
            pressKey(Key.A)
            keyUp(Key.CtrlLeft)
        }
        waitForIdle()
        assertEquals(2, hold.starts)
        assertEquals("ship", field.text.toString())
        onNodeWithTag("field").assertIsFocused()
    }

    @Test
    fun selectAllKeepsTheKeysRightBehindItUntilTheFieldHasCaughtUp() = runComposeUiTest {
        // Ctrl+A, then "release" at once: the keys behind Ctrl+A are kept and typed over the selection, none lost.
        val field = TextFieldState("shipay")
        val hold = object : FieldKeyHold {
            var starts = 0
            var held = "release".map { letter -> HeldKey(letter.toString()) }
            override fun start() { starts++ }
            override fun take(): List<HeldKey> = held.also { held = emptyList() }
            override fun replay(keys: List<HeldKey>) { check(keys.isEmpty()) { "nothing to replay: $keys" } }
        }
        setContent {
            BasicTextField(
                state = field,
                modifier = Modifier.rebindLostTextInput(field, hasDomInput = { true }, focusCanvas = { error("no rebind") }, keyHold = hold).testTag("field"),
            )
        }
        onNodeWithTag("field").performClick()
        waitForIdle()
        onNodeWithTag("field").performKeyInput {
            keyDown(Key.CtrlLeft)
            pressKey(Key.A)
            keyUp(Key.CtrlLeft)
        }
        waitForIdle()
        assertEquals(2, hold.starts)
        assertEquals("release", field.text.toString())
    }

    @Test
    fun heldKeysTypeLikeTheFieldWould() {
        val field = TextFieldState("")
        val rest = applyHeldKeys(
            field,
            listOf(
                HeldKey("t"), HeldKey("u"), HeldKey("e"), HeldKey("s"),
                HeldKey("a", "KeyA", primary = true), HeldKey("S", shift = true), HeldKey("h"), HeldKey("x"),
                HeldKey("Backspace"), HeldKey("i"), HeldKey("p"), HeldKey("😀"), HeldKey("Backspace"),
                HeldKey("Enter"), HeldKey("z"),
            ),
        )
        assertEquals("Ship", field.text.toString())
        assertEquals(androidx.compose.ui.text.TextRange(4), field.selection)
        // From the first key it can't type, the rest is replayed in order.
        assertEquals(listOf(HeldKey("Enter"), HeldKey("z")), rest)
    }

    @Test
    fun withTheHiddenInputPresentNothingChanges() = runComposeUiTest {
        val field = TextFieldState("")
        var canvasFocusCalls = 0
        val keysReachingTheField = mutableListOf<Key>()
        setContent {
            BasicTextField(
                state = field,
                modifier = Modifier
                    .rebindLostTextInput(field, hasDomInput = { true }, focusCanvas = { canvasFocusCalls++ })
                    .onPreviewKeyEvent { event -> if (event.type == KeyEventType.KeyDown) keysReachingTheField += event.key; false }
                    .testTag("field"),
            )
        }
        onNodeWithTag("field").performClick()
        waitForIdle()
        onNodeWithTag("field").performKeyInput { pressKey(Key.S) }
        waitForIdle()
        assertEquals(0, canvasFocusCalls)
        assertEquals(listOf(Key.S), keysReachingTheField)
        assertEquals("", field.text.toString())
    }
}
