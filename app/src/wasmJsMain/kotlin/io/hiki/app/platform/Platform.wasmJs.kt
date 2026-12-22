package io.hiki.app.platform

import androidx.compose.ui.input.pointer.PointerIcon
import io.hiki.app.properties.CalendarDate
import io.hiki.app.sidebar.InputKind

@OptIn(ExperimentalWasmJsInterop::class)
private fun primaryPointerIsCoarse(): Boolean = js("window.matchMedia('(pointer: coarse)').matches")

internal actual fun primaryInputKind(): InputKind =
    if (primaryPointerIsCoarse()) InputKind.Touch else InputKind.Pointer

internal actual val horizontalResizePointerIcon: PointerIcon = PointerIcon("col-resize")

@OptIn(ExperimentalWasmJsInterop::class)
private fun browserIsApple(): Boolean = js("/Mac|iPhone|iPad|iPod/.test(navigator.platform || navigator.userAgent || '')")

internal actual fun isApplePlatform(): Boolean = browserIsApple()

internal actual fun isWebPlatform(): Boolean = true

@OptIn(ExperimentalWasmJsInterop::class)
private fun browserPrefersReducedMotion(): Boolean = js("window.matchMedia('(prefers-reduced-motion: reduce)').matches")

internal actual fun prefersReducedMotion(): Boolean = browserPrefersReducedMotion()

@OptIn(ExperimentalWasmJsInterop::class)
private fun browserTodayYear(): Int = js("new Date().getFullYear()")

@OptIn(ExperimentalWasmJsInterop::class)
private fun browserTodayMonth(): Int = js("new Date().getMonth() + 1")

@OptIn(ExperimentalWasmJsInterop::class)
private fun browserTodayDay(): Int = js("new Date().getDate()")

internal actual fun localToday(): CalendarDate = CalendarDate(browserTodayYear(), browserTodayMonth(), browserTodayDay())

@OptIn(ExperimentalWasmJsInterop::class)
private fun browserMillisUntilMidnight(): Double =
    js("(() => { const now = new Date(); return new Date(now.getFullYear(), now.getMonth(), now.getDate() + 1).getTime() - now.getTime(); })()")

internal actual fun millisUntilLocalMidnight(): Long = browserMillisUntilMidnight().toLong()

internal actual fun textInputHasDomFocus(): Boolean = browserTextInputHasFocus()

private fun browserTextInputHasFocus(): Boolean = js(
    """(() => {
        if (!document.hasFocus()) return true;
        let element = document.activeElement;
        while (element && element.shadowRoot && element.shadowRoot.activeElement) element = element.shadowRoot.activeElement;
        return !!(element && element.classList && element.classList.contains('compose-backing-field'));
    })()""",
)

internal actual fun focusComposeCanvas(): Unit = js(
    """{
        for (const element of document.querySelectorAll('*')) {
            const canvas = element.shadowRoot && element.shadowRoot.querySelector('canvas');
            if (canvas) { HTMLCanvasElement.prototype.focus.call(canvas, { preventScroll: true }); break; }
        }
    }""",
)

// Field key hold (startFieldKeyHold): a capture-phase keydown listener on window (installFieldKeyHold). Keys cross
// to Kotlin as one string: per key "key U+0001 code U+0001 flags" (s = Shift, p = Ctrl/Cmd), keys joined by U+0002.
@OptIn(ExperimentalWasmJsInterop::class)
private fun browserInstallFieldKeyHold(): Unit = js(
    """{
        let hold = window.hikiFieldKeyHold;
        if (!hold) {
            hold = { active: false, keys: [], timer: 0 };
            window.hikiFieldKeyHold = hold;
            const notKept = ['Shift', 'Control', 'Alt', 'AltGraph', 'Meta', 'CapsLock', 'Dead', 'Process', 'Unidentified', 'Compose'];
            hold.replay = (keys) => {
                const host = [...document.querySelectorAll('*')].find((element) => element.shadowRoot && element.shadowRoot.querySelector('canvas'));
                const canvas = host && host.shadowRoot.querySelector('canvas');
                if (!canvas) return;
                for (const init of keys) {
                    canvas.dispatchEvent(new KeyboardEvent('keydown', init));
                    canvas.dispatchEvent(new KeyboardEvent('keyup', init));
                }
            };
            hold.end = () => {
                clearTimeout(hold.timer);
                hold.timer = 0;
                hold.active = false;
                const keys = hold.keys;
                hold.keys = [];
                // The holder never keeps the focus after a hold: the canvas takes it back (then keys reach Compose).
                if (hold.holder && document.activeElement === hold.holder) {
                    const host = [...document.querySelectorAll('*')].find((element) => element.shadowRoot && element.shadowRoot.querySelector('canvas'));
                    const canvas = host && host.shadowRoot.querySelector('canvas');
                    if (canvas) HTMLCanvasElement.prototype.focus.call(canvas, { preventScroll: true });
                }
                return keys;
            };
            window.addEventListener('keydown', (event) => {
                if (!hold.active || !event.isTrusted || event.isComposing || event.altKey) return;
                if (typeof event.key !== 'string' || notKept.includes(event.key)) return;
                const primary = event.ctrlKey || event.metaKey;
                if (primary && !(event.code === 'KeyA' || event.key === 'a' || event.key === 'A')) return;
                event.preventDefault();
                event.stopImmediatePropagation();
                hold.keys.push({
                    key: event.key, code: event.code, location: event.location, shiftKey: event.shiftKey,
                    ctrlKey: event.ctrlKey, metaKey: event.metaKey, bubbles: true, cancelable: true, composed: true,
                });
            }, { capture: true });
            // Text that comes without key presses (an IME commit, dictation, an automation's insertText) goes to the
            // focused editable element; the canvas is none, so it would be lost. While holding, an invisible holder
            // takes it, and its text joins the kept keys, one character each (Backspace for a deletion).
            const holder = document.createElement('textarea');
            holder.setAttribute('aria-hidden', 'true');
            holder.tabIndex = -1;
            holder.style.cssText = 'position:fixed;left:0;top:0;width:1px;height:1px;opacity:0;border:0;padding:0;resize:none;pointer-events:none;';
            document.body.appendChild(holder);
            hold.holder = holder;
            holder.addEventListener('beforeinput', (event) => {
                event.preventDefault();
                if (!hold.active) return;
                if (event.inputType === 'deleteContentBackward') {
                    hold.keys.push({ key: 'Backspace', code: 'Backspace', bubbles: true, cancelable: true, composed: true });
                } else if (typeof event.data === 'string') {
                    for (const character of event.data) hold.keys.push({ key: character, code: '', bubbles: true, cancelable: true, composed: true });
                }
            });
            holder.addEventListener('input', () => { holder.value = ''; });
        }
    }""",
)

@OptIn(ExperimentalWasmJsInterop::class)
private fun browserStartFieldKeyHold(): Unit = js(
    """{
        const hold = window.hikiFieldKeyHold;
        if (!hold || hold.active) return;
        hold.active = true;
        hold.keys = [];
        hold.timer = setTimeout(() => hold.replay(hold.end()), 1500);
        // Only when no editable element has the focus (a field with a running session keeps it).
        let focused = document.activeElement;
        while (focused && focused.shadowRoot && focused.shadowRoot.activeElement) focused = focused.shadowRoot.activeElement;
        const editable = focused && (focused.isContentEditable || focused.tagName === 'INPUT' || focused.tagName === 'TEXTAREA');
        if (!editable) hold.holder.focus({ preventScroll: true });
    }""",
)

@OptIn(ExperimentalWasmJsInterop::class)
private fun browserTakeHeldFieldKeys(): String = js(
    """(() => {
        const hold = window.hikiFieldKeyHold;
        if (!hold || !hold.active) return '';
        return hold.end().map((init) => init.key + '\u0001' + init.code + '\u0001' + (init.shiftKey ? 's' : '') + (init.ctrlKey || init.metaKey ? 'p' : '')).join('\u0002');
    })()""",
)

@OptIn(ExperimentalWasmJsInterop::class)
private fun browserReplayKeys(encoded: String): Unit = js(
    """{
        const hold = window.hikiFieldKeyHold;
        if (!hold || !encoded) return;
        const apple = /Mac|iPhone|iPad/.test(navigator.platform || '');
        hold.replay(encoded.split('\u0002').map((entry) => {
            const [key, code, flags] = entry.split('\u0001');
            const primary = flags.includes('p');
            return { key, code, shiftKey: flags.includes('s'), ctrlKey: primary && !apple, metaKey: primary && apple, bubbles: true, cancelable: true, composed: true };
        }));
    }""",
)

/**
 * Installs the [startFieldKeyHold] listener. The web's main calls it before [io.hiki.app.installTypingHold]: listeners
 * on window run in the order they were added, and a field hold must see its keys before the editor's TypingHold does.
 */
internal fun installFieldKeyHold() = browserInstallFieldKeyHold()

internal actual fun startFieldKeyHold() {
    browserInstallFieldKeyHold()
    browserStartFieldKeyHold()
}

internal actual fun takeHeldFieldKeys(): List<HeldKey> {
    val encoded = browserTakeHeldFieldKeys()
    if (encoded.isEmpty()) return emptyList()
    return encoded.split('\u0002').map { entry ->
        val parts = entry.split('\u0001')
        val flags = parts.getOrElse(2) { "" }
        HeldKey(key = parts[0], code = parts.getOrElse(1) { "" }, shift = 's' in flags, primary = 'p' in flags)
    }
}

internal actual fun replayKeysToPage(keys: List<HeldKey>) {
    if (keys.isEmpty()) return
    browserReplayKeys(
        keys.joinToString("\u0002") { heldKey ->
            heldKey.key + "\u0001" + heldKey.code + "\u0001" + (if (heldKey.shift) "s" else "") + (if (heldKey.primary) "p" else "")
        },
    )
}
