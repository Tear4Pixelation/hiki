@file:OptIn(ExperimentalWasmJsInterop::class)

package io.hiki.app.platform

import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.ime
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.max

// The keyboard's cover of the window bottom in CSS px, from the visual viewport: what is below its visible part
// (Safari shrinks the visual viewport for the keyboard and pans it, the layout viewport keeps its height).
private fun visualViewportKeyboardInset(): Double = js(
    """(() => {
        const viewport = window.visualViewport;
        if (!viewport) return 0;
        return Math.max(0, window.innerHeight - viewport.height - viewport.offsetTop);
    })()""",
)

private fun devicePixelRatio(): Double = js("window.devicePixelRatio || 1")

// Compose's own inset listens to `resize` only (WebWindowInsetsManager); Safari's pan fires `scroll`.
private fun addVisualViewportListener(onChange: () -> Unit): JsAny = js(
    """{
        const listener = () => onChange();
        const viewport = window.visualViewport;
        if (viewport) {
            viewport.addEventListener('resize', listener);
            viewport.addEventListener('scroll', listener);
        }
        window.addEventListener('resize', listener);
        return listener;
    }""",
)

private fun removeVisualViewportListener(listener: JsAny): Unit = js(
    """{
        const viewport = window.visualViewport;
        if (viewport) {
            viewport.removeEventListener('resize', listener);
            viewport.removeEventListener('scroll', listener);
        }
        window.removeEventListener('resize', listener);
    }""",
)

@Composable
internal actual fun onScreenKeyboardBottomInset(): Dp {
    val density = LocalDensity.current
    val composeInsetPixels = WindowInsets.ime.getBottom(density)
    var viewportInsetCssPixels by remember { mutableFloatStateOf(visualViewportKeyboardInset().toFloat()) }
    DisposableEffect(Unit) {
        val listener = addVisualViewportListener { viewportInsetCssPixels = visualViewportKeyboardInset().toFloat() }
        onDispose { removeVisualViewportListener(listener) }
    }
    // CSS px to device px, then to the app's dp (the UI scale setting changes LocalDensity, not the browser's px).
    val viewportInset = with(density) { (viewportInsetCssPixels * devicePixelRatio().toFloat()).toDp() }
    val composeInset = with(density) { composeInsetPixels.toDp() }
    if (imeDebugEnabled) {
        LaunchedEffect(composeInset, viewportInset) {
            imeDebugStatus("inset", "ime=${composeInset.value.toInt()}dp vv=${viewportInset.value.toInt()}dp")
        }
    }
    return max(composeInset, viewportInset)
}

internal actual val showsKeyboardFromTap: Boolean = true

// ime-web-research.md F2c and F1b: the keyboard bridge. Compose web makes one hidden DOM input per text-input session
// (BackingDomInput) and a new session for every block field, so moving the caret to another block means: the old
// session ends (Compose focuses its canvas, then removes the old input), the new block's field is composed a frame
// later, and its new input is put at (0, 0) and focused at once (register() then focus()). On iOS WebKit that
//  - closes the keyboard: the focus went to a non-editable canvas, and the next focus is outside a user gesture (#2);
//  - scrolls the page up: Safari reveals the newly focused input at the top-left; once its real position arrives a
//    frame later, the next keystroke scrolls back down to the caret (#1, Enter).
// The bridge, installed once at start:
//  - a hidden textarea ("holder") takes the focus in between, so the keyboard stays up: during a tap that activates a
//    block (holdKeyboardForTap, inside the user gesture), and when a block's field ends its session while the keyboard
//    is up (Enter, Backspace into the previous block, arrows): Compose's canvas.focus() then focuses the holder
//    instead. The next field's focus is a direct editable-to-editable move, which iOS allows with the keyboard up.
//    Keys typed in between are kept by TypingHold (WebLifecycle.kt) and replayed to the new field. The hold ends when
//    the holder loses the focus (the new field took it) or after a time limit (then the canvas gets the focus).
//  - on a touch device every focus() of a Compose input runs with preventScroll, and a new input still at (0, 0) is
//    first moved to where the caret was (the old field, or the tap): no jump to the top-left. Hiki keeps the caret
//    above the keyboard itself (list bottom padding, scrollBlockIntoView), so Safari's reveal-on-focus is not needed.
// Nothing here edits a field's text (RTC: never during an IME composition): Compose's inputs are only focused.
private fun installKeyboardBridgeInBrowser(): Unit = js(
    """{
        if (window.hikiKeyboardHold) return;
        // Debug: `?keyboardBridge=0` turns the bridge off, to compare on the device.
        if (new URLSearchParams(window.location.search).get('keyboardBridge') === '0') return;
        const debug = (message) => { if (window.hikiImeDebug) window.hikiImeDebug.log(message); };
        const touchDevice = (navigator.maxTouchPoints || 0) > 0 || window.matchMedia('(pointer: coarse)').matches;
        const isComposeInput = (element) => !!(element && element.classList && element.classList.contains('compose-backing-field'));
        const deepActive = () => {
            let element = document.activeElement;
            while (element && element.shadowRoot && element.shadowRoot.activeElement) element = element.shadowRoot.activeElement;
            return element;
        };
        // The on-screen keyboard covers more than an iPad's shortcut bar with a hardware keyboard (about 55 CSS px).
        const keyboardUp = () => {
            const viewport = window.visualViewport;
            return !!viewport && window.innerHeight - viewport.height - viewport.offsetTop > 120;
        };
        const holder = document.createElement('textarea');
        holder.setAttribute('aria-hidden', 'true');
        holder.setAttribute('autocomplete', 'off');
        holder.setAttribute('autocorrect', 'off');
        holder.setAttribute('autocapitalize', 'off');
        holder.spellcheck = false;
        holder.tabIndex = -1;
        // 16px: iOS zooms into a focused field with a smaller font.
        holder.style.cssText = 'position:fixed;left:0;top:0;width:1px;height:20px;margin:0;padding:0;border:0;' +
            'opacity:0;font-size:16px;color:transparent;caret-color:transparent;background:transparent;' +
            'resize:none;pointer-events:none;z-index:-1;';
        (document.body || document.documentElement).appendChild(holder);
        // box: where the caret was when the hold started (viewport px), for the next Compose input; at: when.
        const hold = window.hikiKeyboardHold = { holder: holder, active: false, timer: 0, box: null, at: 0 };

        const elementFocus = HTMLElement.prototype.focus;
        const canvasFocus = HTMLCanvasElement.prototype.focus;
        const findCanvas = () => {
            for (const element of document.querySelectorAll('*')) {
                const canvas = element.shadowRoot && element.shadowRoot.querySelector('canvas');
                if (canvas) return canvas;
            }
            return null;
        };
        hold.release = (reason) => {
            if (!hold.active) return;
            hold.active = false;
            clearTimeout(hold.timer);
            holder.value = '';
            debug('hold: released (' + reason + ')');
            if (document.activeElement === holder) {
                // No text field took over (the tap or the key opened none): give the focus back to Compose's canvas.
                const canvas = findCanvas();
                if (canvas) canvasFocus.call(canvas, { preventScroll: true }); else holder.blur();
            }
        };
        holder.addEventListener('blur', () => hold.release('blur'));
        // Keys typed while the holder has the focus go to the next field (TypingHold), not into the holder.
        const holdTyping = () => {
            const typing = window.hikiTypingHold;
            if (!typing || typing.active) return;
            typing.active = true;
            typing.keys = [];
            typing.timer = setTimeout(() => typing.replay(), 300);
        };
        hold.start = (x, y, limitMillis, reason) => {
            // ComposeViewport replaces the body's children when it starts: put the holder back.
            if (!holder.isConnected) document.body.appendChild(holder);
            const left = Math.max(0, Math.min(window.innerWidth - 2, x));
            const top = Math.max(0, Math.min(window.innerHeight - 22, y));
            holder.style.left = left + 'px';
            holder.style.top = top + 'px';
            hold.box = { left: left, top: top };
            hold.at = performance.now();
            clearTimeout(hold.timer);
            hold.active = true;
            elementFocus.call(holder, { preventScroll: true });
            const focused = document.activeElement === holder;
            if (focused) holdTyping();
            hold.timer = setTimeout(() => hold.release('timeout'), limitMillis);
            debug('hold: ' + reason + ' at ' + Math.round(left) + ',' + Math.round(top) + ' focused=' + focused);
            return focused;
        };

        // A Compose input's focus: no scroll, and not from (0, 0) (see above). Touch devices only.
        if (touchDevice) {
            HTMLElement.prototype.focus = function (options) {
                if (!isComposeInput(this)) return elementFocus.call(this, options);
                const container = this.parentElement;
                const box = hold.box;
                if (container && box && performance.now() - hold.at < 1500) {
                    const style = container.style;
                    const at = (name) => parseFloat(style.getPropertyValue('--compose-internal-web-backing-input-' + name) || '0');
                    if (at('left') === 0 && at('top') === 0) {
                        // Compose sets the real box a frame later (WebTextInputSession's focused-rect flow).
                        const origin = container.getBoundingClientRect();
                        style.setProperty('--compose-internal-web-backing-input-left', String(Math.max(0, box.left - origin.left)));
                        style.setProperty('--compose-internal-web-backing-input-top', String(Math.max(0, box.top - origin.top)));
                        style.setProperty('--compose-internal-web-backing-input-width', '1');
                        style.setProperty('--compose-internal-web-backing-input-height', '20');
                        debug('input: placed at ' + Math.round(box.left) + ',' + Math.round(box.top));
                    }
                }
                return elementFocus.call(this, Object.assign({}, options || {}, { preventScroll: true }));
            };
        }

        HTMLCanvasElement.prototype.focus = function (options) {
            if (hold.active) {
                debug('hold: canvas.focus() skipped');
                return;
            }
            // A block's field ends its session while the keyboard is up (Enter, Backspace, arrows into another block):
            // the holder keeps the keyboard until the next field takes the focus, a frame or two later.
            const active = deepActive();
            if (touchDevice && isComposeInput(active) && keyboardUp()) {
                const rect = active.getBoundingClientRect();
                if (hold.start(rect.left, rect.top, 400, 'field switch')) return;
                hold.release('holder refused');
            }
            return canvasFocus.call(this, options);
        };
    }""",
)

/** Installs the keyboard bridge (see above). Called once from main, before Compose starts. */
fun installOnScreenKeyboardBridge() = installKeyboardBridgeInBrowser()

// During the tap's own event (a user gesture): the holder takes the focus at the touch point.
private fun holdKeyboardInBrowser(): Unit = js(
    """{
        const hold = window.hikiKeyboardHold;
        if (!hold) return;
        const event = window.event;
        const touch = event && event.changedTouches && event.changedTouches.length > 0 ? event.changedTouches[0] : null;
        const source = touch || event;
        const pointerX = source && typeof source.clientX === 'number' ? source.clientX : window.innerWidth / 2;
        const pointerY = source && typeof source.clientY === 'number' ? source.clientY : window.innerHeight / 2;
        hold.start(pointerX, pointerY, 1000, 'tap');
    }""",
)

internal actual fun holdKeyboardForTap() = holdKeyboardInBrowser()

private fun debugImeRequested(): Boolean = js("new URLSearchParams(window.location.search).get('debugIme') === '1'")

internal actual val imeDebugEnabled: Boolean by lazy { debugImeRequested() }

private fun browserImeDebugLog(message: String): Unit = js("window.hikiImeDebug && window.hikiImeDebug.log(message)")

private fun browserImeDebugStatus(key: String, value: String): Unit =
    js("window.hikiImeDebug && window.hikiImeDebug.status(key, value)")

internal actual fun imeDebugLog(message: String) {
    if (imeDebugEnabled) browserImeDebugLog(message)
}

/** A line of the overlay's status block that is replaced, not appended (current inset, active block). */
internal fun imeDebugStatus(key: String, value: String) {
    if (imeDebugEnabled) browserImeDebugStatus(key, value)
}

/** Installs the `?debugIme=1` overlay (docs/ime-web-research.md, "Debug instrumentation"). Nothing happens without the parameter. */
fun installImeDebugOverlayIfRequested() {
    if (imeDebugEnabled) installImeDebugOverlay()
}

// A fixed box outside the canvas, top right, following the visual viewport so it stays in view while Safari pans.
// Logs focus moves (with the target inside Compose's shadow root and whether a user gesture is active), Compose's
// hidden input elements being added and removed, visual viewport resize/scroll, pointer and key events (the key name,
// never typed text), and lines from Kotlin. DOM text only (the page's Trusted Types policy forbids innerHTML).
private fun installImeDebugOverlay(): Unit = js(
    """{
        if (window.hikiImeDebug) return;
        const started = performance.now();
        const history = [];
        const statusValues = {};
        const box = document.createElement('div');
        box.style.cssText = 'position:fixed;top:4px;right:4px;z-index:2147483647;width:min(92vw,420px);' +
            'background:rgba(0,0,0,0.75);color:#d8ffd8;font:11px/1.35 ui-monospace,Menlo,monospace;' +
            'padding:4px 6px;border-radius:6px;transform-origin:top right;';
        const buttons = document.createElement('div');
        buttons.style.cssText = 'display:flex;gap:6px;margin-bottom:3px;';
        const statusBlock = document.createElement('pre');
        statusBlock.style.cssText = 'margin:0 0 3px 0;white-space:pre-wrap;color:#fff6c0;pointer-events:none;';
        const logBlock = document.createElement('pre');
        logBlock.style.cssText = 'margin:0;white-space:pre-wrap;word-break:break-all;max-height:42vh;overflow:hidden;pointer-events:none;';
        const makeButton = (label, action) => {
            const button = document.createElement('button');
            button.textContent = label;
            button.style.cssText = 'font:11px ui-monospace,Menlo,monospace;padding:2px 8px;border-radius:4px;border:0;';
            // Keep the focus where it is: the buttons must not take it from the text field.
            button.addEventListener('pointerdown', (event) => event.preventDefault());
            button.addEventListener('mousedown', (event) => event.preventDefault());
            button.addEventListener('click', (event) => { event.preventDefault(); action(button); });
            buttons.appendChild(button);
            return button;
        };
        let collapsed = false;
        makeButton('hide', (button) => {
            collapsed = !collapsed;
            statusBlock.style.display = logBlock.style.display = collapsed ? 'none' : '';
            button.textContent = collapsed ? 'IME log' : 'hide';
        });
        makeButton('clear', () => { history.length = 0; render(); });
        makeButton('copy', (button) => {
            const text = Object.keys(statusValues).map((key) => key + ': ' + statusValues[key]).join('\n') + '\n\n' + history.join('\n');
            const done = (ok) => { button.textContent = ok ? 'copied' : 'copy failed'; setTimeout(() => { button.textContent = 'copy'; }, 1500); };
            if (navigator.clipboard && window.isSecureContext) {
                navigator.clipboard.writeText(text).then(() => done(true), () => done(false));
            } else {
                const previous = document.activeElement;
                const area = document.createElement('textarea');
                area.value = text;
                area.style.cssText = 'position:fixed;top:0;left:0;opacity:0;font-size:16px;';
                document.body.appendChild(area);
                area.select();
                let ok = false;
                try { ok = document.execCommand('copy'); } catch (error) { ok = false; }
                area.remove();
                if (previous && previous.focus) previous.focus({ preventScroll: true });
                done(ok);
            }
        });
        box.appendChild(buttons);
        box.appendChild(statusBlock);
        box.appendChild(logBlock);
        document.body.appendChild(box);

        const render = () => {
            // ComposeViewport replaces the body's children when it starts: put the box back.
            if (!box.isConnected && document.body) document.body.appendChild(box);
            statusBlock.textContent = Object.keys(statusValues).map((key) => key + ': ' + statusValues[key]).join('\n');
            logBlock.textContent = history.slice(-16).join('\n');
        };
        const stamp = () => ((performance.now() - started) / 1000).toFixed(3);
        let lastKind = null;
        let repeatCount = 0;
        // Consecutive lines of the same kind (viewport scroll during a pan) replace each other, with a count.
        const log = (message, kind) => {
            if (kind && kind === lastKind && history.length > 0) {
                repeatCount += 1;
                history[history.length - 1] = stamp() + ' ' + message + ' (x' + (repeatCount + 1) + ')';
            } else {
                repeatCount = 0;
                history.push(stamp() + ' ' + message);
                if (history.length > 300) history.splice(0, history.length - 300);
            }
            lastKind = kind || null;
            render();
        };
        const status = (key, value) => { statusValues[key] = value; render(); };
        const gesture = () => (navigator.userActivation ? (navigator.userActivation.isActive ? ' gesture' : ' no-gesture') : '');
        const describe = (element) => {
            if (!element) return 'null';
            if (element === document.body) return 'body';
            if (window.hikiKeyboardHold && element === window.hikiKeyboardHold.holder) return 'holder';
            let name = (element.tagName || '?').toLowerCase();
            if (element.classList && element.classList.contains('compose-backing-field')) {
                const rect = element.getBoundingClientRect();
                name = 'field(' + name + ')@' + Math.round(rect.left) + ',' + Math.round(rect.top);
            }
            return name;
        };
        const deepActive = () => {
            let element = document.activeElement;
            while (element && element.shadowRoot && element.shadowRoot.activeElement) element = element.shadowRoot.activeElement;
            return element;
        };
        document.addEventListener('focusin', (event) => {
            log('focusin ' + describe(event.composedPath()[0]) + ' from ' + describe(event.relatedTarget) + gesture());
            status('focus', describe(deepActive()));
        }, true);
        document.addEventListener('focusout', (event) => {
            log('focusout ' + describe(event.composedPath()[0]) + ' to ' + describe(event.relatedTarget) + gesture());
            setTimeout(() => status('focus', describe(deepActive())), 0);
        }, true);
        document.addEventListener('pointerdown', (event) => log('pointerdown ' + event.pointerType + ' ' + Math.round(event.clientX) + ',' + Math.round(event.clientY)), true);
        document.addEventListener('pointerup', (event) => log('pointerup ' + event.pointerType + gesture()), true);
        document.addEventListener('keydown', (event) => {
            const key = event.key && event.key.length === 1 ? 'char' : event.key;
            log('keydown ' + key + (event.isComposing ? ' composing' : ''), 'key-' + key);
        }, true);
        document.addEventListener('beforeinput', (event) => log('beforeinput ' + event.inputType, 'input-' + event.inputType), true);
        const viewportLine = () => {
            const viewport = window.visualViewport;
            const scrolling = document.scrollingElement ? document.scrollingElement.scrollTop : 0;
            if (!viewport) return 'innerH=' + window.innerHeight + ' scrollTop=' + scrolling;
            return 'vv h=' + Math.round(viewport.height) + ' top=' + Math.round(viewport.offsetTop) +
                ' pageTop=' + Math.round(viewport.pageTop) + ' innerH=' + window.innerHeight + ' scrollTop=' + Math.round(scrolling);
        };
        status('viewport', viewportLine());
        if (window.visualViewport) {
            window.visualViewport.addEventListener('resize', () => { status('viewport', viewportLine()); log('vv resize ' + viewportLine(), 'vv-resize'); });
            window.visualViewport.addEventListener('scroll', () => { status('viewport', viewportLine()); log('vv scroll ' + viewportLine(), 'vv-scroll'); });
            // Follow the visual viewport, so the box stays on screen while Safari pans or zooms.
            const follow = () => {
                const viewport = window.visualViewport;
                box.style.transform = 'translate(' + (viewport.offsetLeft + viewport.width - window.innerWidth) + 'px,' + viewport.offsetTop + 'px) scale(' + (1 / viewport.scale) + ')';
            };
            window.visualViewport.addEventListener('resize', follow);
            window.visualViewport.addEventListener('scroll', follow);
        }
        window.addEventListener('scroll', () => log('window scroll ' + viewportLine(), 'window-scroll'), true);
        // Compose's hidden input elements, inside the shadow root of the canvas host (found once Compose has made it).
        const observeShadowRoot = () => {
            for (const element of document.querySelectorAll('*')) {
                const root = element.shadowRoot;
                if (!root || !root.querySelector('canvas')) continue;
                new MutationObserver((mutations) => {
                    for (const mutation of mutations) {
                        mutation.addedNodes.forEach((node) => {
                            if (node.classList && node.classList.contains('compose-backing-field')) log('+ field ' + describe(node) + gesture());
                        });
                        mutation.removedNodes.forEach((node) => {
                            if (node.classList && node.classList.contains('compose-backing-field')) log('- field ' + (node.tagName || '').toLowerCase());
                        });
                    }
                }).observe(root, { childList: true, subtree: true });
                // Focus moves inside the shadow root (canvas to input) do not reach the document's listeners.
                root.addEventListener('focusin', (event) => {
                    log('focusin(shadow) ' + describe(event.target) + ' from ' + describe(event.relatedTarget) + gesture());
                    status('focus', describe(deepActive()));
                }, true);
                root.addEventListener('focusout', (event) => {
                    log('focusout(shadow) ' + describe(event.target) + ' to ' + describe(event.relatedTarget) + gesture());
                }, true);
                log('watching compose shadow root');
                return true;
            }
            return false;
        };
        const poll = setInterval(() => { if (observeShadowRoot()) clearInterval(poll); }, 500);
        window.hikiImeDebug = { log: log, status: status };
        log('IME debug on, ' + navigator.userAgent.replace(/^Mozilla\/5\.0 /, '').slice(0, 90));
    }""",
)

@Composable
internal actual fun isExternalKeyboardConnected(): Boolean = false
