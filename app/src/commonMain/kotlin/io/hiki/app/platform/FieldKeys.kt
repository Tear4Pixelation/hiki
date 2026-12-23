package io.hiki.app.platform

import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusEventModifierNode
import androidx.compose.ui.focus.FocusState
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyInputModifierNode
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.node.CompositionLocalConsumerModifierNode
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.node.TraversableNode
import androidx.compose.ui.node.currentValueOf
import androidx.compose.ui.node.traverseAncestors
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalFocusManager

/*
 * Enter and Backspace in text fields on iOS.
 *
 * Compose for iOS swallows the key-down of Enter and Backspace while a text field is focused, and the on-screen
 * keyboard sends no key events at all: both arrive as edits (UIKit's insertText("\n") and deleteBackward()). So a key
 * handler on or around a field never sees them, and Enter picked nothing in a menu's field and Backspace in an empty
 * block did nothing. The iOS app turns those edits back into key events (AppKeysTextInput.kt) and [FieldKeys] gives them
 * to the handlers of the focused field. Everywhere else the handlers get the real events, as with Compose's own modifier.
 *
 * App code imports this onPreviewKeyEvent instead of Compose's.
 */

/** Compose's `onPreviewKeyEvent`, whose handler also gets the Enter and Backspace that iOS delivers as edits. */
fun Modifier.onPreviewKeyEvent(onPreviewKeyEvent: (KeyEvent) -> Boolean): Modifier = this then FieldKeyElement(onPreviewKeyEvent)

/** The key handlers around the focus, most recently focused last. Main thread only. */
internal object FieldKeys {
    private val focused = ArrayList<FieldKeyNode>()

    /** Whether Shift was down at the last real key event (an external keyboard): Shift+Enter arrives as a plain edit. */
    var shiftPressed: Boolean = false
        internal set

    fun onFocus(node: FieldKeyNode, hasFocus: Boolean) {
        focused.remove(node)
        if (hasFocus) focused.add(node)
    }

    /**
     * Gives [event] to the handlers around the focused field, outermost first, until one takes it. A popup has a focus of
     * its own while the page's field under it keeps the page's: only the handlers of the latest one get the event.
     */
    fun dispatch(event: KeyEvent): Boolean {
        val focusOwner = focused.lastOrNull()?.focusOwner() ?: return false
        val innermostFirst = focused.filter { it.focusOwner() === focusOwner }.map { it.withAncestors() }.maxBy { it.size }
        return innermostFirst.asReversed().any { it.isAttached && it.handler(event) }
    }
}

private data class FieldKeyElement(val handler: (KeyEvent) -> Boolean) : ModifierNodeElement<FieldKeyNode>() {
    override fun create() = FieldKeyNode(handler)

    override fun update(node: FieldKeyNode) {
        node.handler = handler
    }

    override fun InspectorInfo.inspectableProperties() {
        name = "onPreviewKeyEvent"
        properties["onPreviewKeyEvent"] = handler
    }
}

internal class FieldKeyNode(var handler: (KeyEvent) -> Boolean) :
    Modifier.Node(), KeyInputModifierNode, FocusEventModifierNode, TraversableNode, CompositionLocalConsumerModifierNode {
    override val traverseKey: Any get() = FieldKeys

    override fun onPreKeyEvent(event: KeyEvent): Boolean {
        FieldKeys.shiftPressed = event.isShiftPressed
        return handler(event)
    }

    override fun onKeyEvent(event: KeyEvent): Boolean = false

    override fun onFocusEvent(focusState: FocusState) = FieldKeys.onFocus(this, focusState.hasFocus)

    override fun onDetach() = FieldKeys.onFocus(this, hasFocus = false)

    fun focusOwner(): Any = currentValueOf(LocalFocusManager)

    fun withAncestors(): List<FieldKeyNode> = buildList {
        add(this@FieldKeyNode)
        traverseAncestors(FieldKeys) { ancestor ->
            add(ancestor as FieldKeyNode)
            true
        }
    }
}
