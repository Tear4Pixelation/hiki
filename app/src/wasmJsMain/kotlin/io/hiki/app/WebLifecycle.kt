@file:OptIn(ExperimentalWasmJsInterop::class)

package io.hiki.app

/**
 * Calls [onHide] when the page is hidden (`visibilitychange` → hidden, and `pagehide`): the last moments
 * a browser reliably gives a page (docs/operations.md §5.3; mobile browsers may kill a hidden tab without
 * `beforeunload`).
 */
internal fun onPageHidden(onHide: () -> Unit): Unit = js(
    """{
        document.addEventListener('visibilitychange', () => { if (document.visibilityState === 'hidden') onHide(); });
        window.addEventListener('pagehide', () => onHide());
    }""",
)

/** Calls [onChange] with true or false whenever the tab becomes visible or hidden (`visibilitychange`; presence, A28). */
internal fun onVisibilityChange(onChange: (Boolean) -> Unit): Unit = js(
    """{
        document.addEventListener('visibilitychange', () => onChange(document.visibilityState === 'visible'));
        onChange(document.visibilityState === 'visible');
    }""",
)

/**
 * Asks the browser to confirm leaving the page while [hasUnflushedWrites] is true, and only then: a page
 * without pending writes closes without a prompt.
 */
internal fun promptBeforeUnloadWhile(hasUnflushedWrites: () -> Boolean): Unit = js(
    """window.addEventListener('beforeunload', (event) => {
        if (hasUnflushedWrites()) { event.preventDefault(); event.returnValue = ''; }
    })""",
)

/**
 * Lets hiki-loader.js ask before it reloads a tab onto a new build (docs/deploy.md "Offline web app", docs/update-flow.md
 * §4.2): `window.hikiPrepareReload(done)` calls [prepare] with `done`, which answers through [answerPrepareReload]
 * whether reloading now loses nothing (everything flushed).
 */
internal fun exposePrepareReload(prepare: (JsAny) -> Unit): Unit = js("window.hikiPrepareReload = (done) => prepare(done)")

internal fun answerPrepareReload(done: JsAny, safe: Boolean): Unit = js("done(safe)")

/**
 * The server needs a newer app: hiki-loader.js fetches the new build (telling its progress through [onAppUpdateState]),
 * activates it and reloads once it controls the page (at most once per 10 minutes per tab, so a server without a newer
 * build can't loop). Without the loader (a development server): a plain reload. False if it declined (too soon).
 */
internal fun requestAppUpdate(): Boolean =
    js("(typeof window.hikiUpdateNow === 'function') ? window.hikiUpdateNow() : (window.location.reload(), true)")

/** Try again: forgets hiki-loader.js's "updated a moment ago", so [requestAppUpdate] goes ahead. */
internal fun forgetRecentAppUpdate(): Unit = js("{ try { window.sessionStorage.removeItem('hiki.update.forcedAt'); } catch (unavailable) {} }")

/**
 * hiki-loader.js's new-build state: [onChange] gets (phase: idle, downloading, ready, failed; loaded and total bytes)
 * now and on every change. Without the loader: nothing.
 */
internal fun onAppUpdateState(onChange: (String, Double, Double) -> Unit): Unit = js(
    """{
        if (typeof window.hikiOnUpdate === 'function') window.hikiOnUpdate((phase, loaded, total) => onChange(String(phase), Number(loaded), Number(total)));
    }""",
)

/** The toast's Reload: the downloaded build takes over (after hiki-loader.js asked the app to flush), or a plain reload. */
internal fun reloadIntoDownloadedBuild(): Unit =
    js("{ if (typeof window.hikiReloadNow === 'function') window.hikiReloadNow(); else window.location.reload(); }")

/** The server's web build changed (the sync socket's hello): ask the server for the new sw.js now. */
internal fun checkForNewBuild(): Unit = js("{ if (typeof window.hikiCheckForUpdate === 'function') window.hikiCheckForUpdate(); }")

/**
 * A capture-phase `keydown` listener on `window` for the shell shortcuts (Ctrl/Cmd + Z, Shift+Z, Y, K, comma (Settings), slash (the command palette), F (Settings' search, else the page's find bar: the browser's find can't see the canvas), H and ⌥⌘F (the find bar's replace row), G and F3 without modifiers (next / previous match, only while the find bar is open, else the browser keeps them; F3 arrives as the letter "F3"), Shift+O (the outline: Chrome's bookmark manager and Firefox's library are not reserved keys, so preventDefault keeps them from the browser), Shift+S (Share, before the editor or the browser — Firefox's screenshot — sees it), and the
 * TEMPORARY Ctrl+Shift+Alt+D). [handle] gets the letter (layout-aware `event.key`, falling back to the
 * physical `event.code` on non-Latin layouts), the primary modifier (Ctrl or Cmd), Shift and Alt, and returns
 * true if it used the key: then the event is stopped before Compose sees it, so nothing handles it twice.
 * When [handle] returns false (a dialog is open, or a text field claimed undo) the key goes on as usual.
 */
internal fun interceptShortcutKeys(handle: (String, Boolean, Boolean, Boolean) -> Boolean): Unit = js(
    """window.addEventListener('keydown', (event) => {
        if (event.isComposing) return;
        // F7: the Spelling sidebar (else Firefox's caret browsing). Ctrl+. on every system: the corrections.
        const isSpellingKey = event.key === 'F7' && !event.ctrlKey && !event.metaKey && !event.altKey && !event.shiftKey;
        const isCorrectionsKey = event.key === '.' && event.ctrlKey && !event.metaKey && !event.altKey && !event.shiftKey;
        if (isSpellingKey || isCorrectionsKey) {
            if (handle(isSpellingKey ? 'F7' : 'Ctrl+.', isCorrectionsKey, false, false)) {
                event.preventDefault();
                event.stopImmediatePropagation();
            }
            return;
        }
        // F3 / Shift+F3: the find bar's next / previous match while it is open (else the browser's find next).
        if (event.key === 'F3' && !event.ctrlKey && !event.metaKey && !event.altKey) {
            if (handle('F3', false, event.shiftKey, false)) {
                event.preventDefault();
                event.stopImmediatePropagation();
            }
            return;
        }
        // Alt+C / W / R (⌥⌘ on Apple): the find bar's options while it is open. By the physical key: Option changes
        // event.key on a Mac ("ç"), and Compose's hidden text input takes Alt + a letter as typed text, so the bar's
        // own key handler never sees it.
        if (event.altKey && !event.ctrlKey && !event.shiftKey && typeof event.code === 'string' && /^Key[CWR]$/.test(event.code)) {
            if (handle(event.code.charAt(3).toLowerCase(), event.metaKey, false, true)) {
                event.preventDefault();
                event.stopImmediatePropagation();
            }
            return;
        }
        if (!(event.ctrlKey || event.metaKey)) return;
        let letter = (typeof event.key === 'string' && /^[a-zA-Z]$/.test(event.key)) ? event.key.toLowerCase() : '';
        if (!letter && typeof event.code === 'string' && /^Key[A-Z]$/.test(event.code)) letter = event.code.charAt(3).toLowerCase();
        if (!letter && (event.key === ',' || event.code === 'Comma')) letter = ',';
        if (!letter && (event.key === '/' || event.code === 'Slash')) letter = '/';
        if (letter !== 'z' && letter !== 'y' && letter !== 'd' && letter !== 'k' && letter !== ',' && letter !== 'f' && letter !== 'h' && letter !== 'g' && letter !== '/' && !((letter === 'o' || letter === 's') && event.shiftKey)) return;
        // Ctrl/Cmd+D is the editor's Duplicate block: not the browser's bookmark (Compose still gets the key).
        if (letter === 'd' && !event.shiftKey && !event.altKey) event.preventDefault();
        if (handle(letter, true, event.shiftKey, event.altKey)) {
            event.preventDefault();
            event.stopImmediatePropagation();
        }
    }, { capture: true })""",
)

/**
 * Guards Compose's hidden text input (the `compose-backing-field` element, one per focused text field): its
 * `Selection.setBaseAndExtent` calls clamp the offsets to the node's length instead of throwing.
 *
 * Why: Compose copies a field's selection to the element a frame after it changes. After Ctrl/Cmd+A (the browser and
 * Compose both select all), a key typed before that frame already replaced the text, so Compose set its stale
 * selection (0..old length) on the shorter text, `setBaseAndExtent` threw, the text input session died and keys
 * reached nothing (find bar, search field, every text field). Clamped, the copy lands on the new text and Compose's
 * next sync puts the right selection back. Preventing the browser's own select-all is no fix: then a key typed before
 * Compose's frame goes in at the old caret and the select-all is lost.
 */
internal fun installTextInputGuards(): Unit = js(
    """{
        if (window.hikiTextInputGuards) return;
        window.hikiTextInputGuards = true;
        const insideBackingField = (node) => {
            let element = node && node.nodeType === 1 ? node : node && node.parentElement;
            return !!(element && element.closest && element.closest('.compose-backing-field'));
        };
        const setBaseAndExtent = Selection.prototype.setBaseAndExtent;
        const nodeLength = (node) => node.nodeType === 3 || node.nodeType === 8 ? node.length : node.childNodes.length;
        Selection.prototype.setBaseAndExtent = function (anchorNode, anchorOffset, focusNode, focusOffset) {
            if (!insideBackingField(anchorNode) && !insideBackingField(focusNode)) {
                return setBaseAndExtent.call(this, anchorNode, anchorOffset, focusNode, focusOffset);
            }
            const clampedAnchor = Math.max(0, Math.min(anchorOffset, nodeLength(anchorNode)));
            const clampedFocus = Math.max(0, Math.min(focusOffset, nodeLength(focusNode)));
            try {
                setBaseAndExtent.call(this, anchorNode, clampedAnchor, focusNode, clampedFocus);
            } catch (error) {
                console.warn('Hiki: text field selection not copied to the page', error);
            }
        };
    }""",
)

/**
 * Installs the web's [io.hiki.app.editor.TypingHold]: a capture-phase `keydown` listener on `window` that, while a hold
 * is on, keeps every real key press without Ctrl/Cmd (typed characters, Backspace, Enter, arrows; not lone modifiers,
 * dead keys or IME composition) from reaching anything. [releaseTypingHold] (the block field has focus) replays them,
 * in order and after the current task, as `keydown`/`keyup` events on the Compose canvas, which hands them to the
 * focused field like any key; keys pressed meanwhile join the queue. A hold also ends by itself after 300 ms, replaying
 * what it kept: the field may never ask (read only, a dialog took focus), and nothing is held for longer.
 */
internal fun installTypingHold(): Unit = js(
    """{
        if (window.hikiTypingHold) return;
        const hold = { active: false, keys: [], timer: 0 };
        window.hikiTypingHold = hold;
        const notKept = ['Shift', 'Control', 'Alt', 'AltGraph', 'Meta', 'CapsLock', 'Dead', 'Process', 'Unidentified', 'Compose'];
        hold.replay = () => {
            clearTimeout(hold.timer);
            hold.timer = 0;
            if (!hold.active) return;
            hold.active = false;
            const keys = hold.keys;
            hold.keys = [];
            if (keys.length === 0) return;
            const host = [...document.querySelectorAll('*')].find((element) => element.shadowRoot && element.shadowRoot.querySelector('canvas'));
            const canvas = host && host.shadowRoot.querySelector('canvas');
            if (!canvas) return;
            for (const init of keys) {
                canvas.dispatchEvent(new KeyboardEvent('keydown', init));
                canvas.dispatchEvent(new KeyboardEvent('keyup', init));
            }
        };
        window.addEventListener('keydown', (event) => {
            if (!hold.active || !event.isTrusted || event.isComposing || event.ctrlKey || event.metaKey) return;
            if (typeof event.key !== 'string' || notKept.includes(event.key)) return;
            event.preventDefault();
            event.stopImmediatePropagation();
            hold.keys.push({
                key: event.key, code: event.code, location: event.location, repeat: event.repeat,
                shiftKey: event.shiftKey, altKey: event.altKey, bubbles: true, cancelable: true, composed: true,
            });
        }, { capture: true });
    }""",
)

/** Starts a [installTypingHold] hold (nothing while one is on). */
internal fun startTypingHold(): Unit = js(
    """{
        const hold = window.hikiTypingHold;
        if (!hold || hold.active) return;
        hold.active = true;
        hold.keys = [];
        hold.timer = setTimeout(() => hold.replay(), 300);
    }""",
)

/** Ends the hold after the current task (the field's focus change runs inside Compose's frame), replaying the kept keys. */
internal fun releaseTypingHold(): Unit = js(
    """{
        const hold = window.hikiTypingHold;
        if (!hold || !hold.active) return;
        clearTimeout(hold.timer);
        hold.timer = setTimeout(() => hold.replay(), 0);
    }""",
)
