package io.hiki.app.editor

/**
 * Keys typed between the click that activates a block and the moment its field has focus. The block's field is composed
 * a frame after the click, so on the web a key pressed within that frame reached no field and was lost (seen in a
 * headless browser: a click into a body block followed at once by a key lost it in about a third of the tries; 60 ms
 * later, never). The editor calls [start] when it asks for the block field's focus while no block field has it, and
 * [release] once it has; the web root installs a [Holder] that keeps those keys and replays them to the field then.
 * Elsewhere there is no holder (keys go through the platform's event queue in order).
 */
object TypingHold {
    interface Holder {
        /** Keep the keys typed from now on (with a time limit of its own, so nothing is held for long). */
        fun start()

        /** The field has focus: hand it the kept keys, in order, and stop keeping. */
        fun release()
    }

    var holder: Holder? = null

    fun start() {
        holder?.start()
    }

    fun release() {
        holder?.release()
    }
}
