@file:OptIn(ExperimentalWasmJsInterop::class)

package io.hiki.app

import io.hiki.app.shell.PlatformNavigationHistory
import io.hiki.app.shell.ShellShortcut
import io.hiki.app.shell.ShellShortcuts

/*
 * Back and forward through visited pages on the web (roadmap "Navigating page history"): the shell's NavigationHistory
 * mirrored into the browser's history with pushState, so the browser's back and forward buttons, the mouse's side
 * buttons and Alt+← / Alt+→ (⌘[ / ⌘] on macOS) all move through pages. The address never changes: the web app has no
 * page URLs, and `/`, `/s/l/<linkId>` and the query string stay as they are (deep and share links keep working).
 */

/** Makes [shortcuts]' shell mirror page navigation into the browser's history; once per tab, before the shell shows. */
internal fun ShellShortcuts.useBrowserNavigationHistory() {
    if (platformHistory != null) return
    platformHistory = BrowserNavigationHistory()
    interceptNavigationKeys(io.hiki.app.platform.isApplePlatform()) { back ->
        dispatch(if (back) ShellShortcut.NavigateBack else ShellShortcut.NavigateForward)
    }
    // Where the canvas cancelled a side button's default (no browser navigation follows), the app goes itself.
    interceptCancelledSideButtons { back ->
        dispatch(if (back) ShellShortcut.NavigateBack else ShellShortcut.NavigateForward)
    }
}

/**
 * The browser's history entries of one session carry `{hikiNav: <session token>, hikiIndex: <n>}`; entries of an earlier
 * session (another workspace, before a reload) have another token and are passed over.
 */
private class BrowserNavigationHistory : PlatformNavigationHistory {
    private var session = ""
    private var index = 0
    private var onBack: (() -> Unit)? = null
    private var onForward: (() -> Unit)? = null

    init {
        listenPopState { token, stateIndex -> popped(token, stateIndex) }
    }

    override fun reset() {
        session = newSessionToken()
        index = 0
        replaceHistoryState(session, index)
    }

    override fun pushed() {
        index++
        pushHistoryState(session, index)
    }

    override fun requestBack() {
        // The session's first entry: going further back in the browser would leave Hiki.
        if (index > 0) historyBack() else onBack?.invoke()
    }

    override fun requestForward() = historyForward()

    override fun listen(onBack: () -> Unit, onForward: () -> Unit): () -> Unit {
        this.onBack = onBack
        this.onForward = onForward
        return {
            if (this.onBack === onBack) this.onBack = null
            if (this.onForward === onForward) this.onForward = null
        }
    }

    private fun popped(token: String, stateIndex: Int) {
        if (token != session || stateIndex < 0) return
        val steps = stateIndex - index
        index = stateIndex
        repeat(-steps) { onBack?.invoke() }
        repeat(steps) { onForward?.invoke() }
    }
}

private fun newSessionToken(): String = js("Date.now().toString(36) + Math.random().toString(36).slice(2)")

private fun replaceHistoryState(token: String, stateIndex: Int): Unit = js("window.history.replaceState({ hikiNav: token, hikiIndex: stateIndex }, '')")

private fun pushHistoryState(token: String, stateIndex: Int): Unit = js("window.history.pushState({ hikiNav: token, hikiIndex: stateIndex }, '')")

private fun historyBack(): Unit = js("window.history.back()")

private fun historyForward(): Unit = js("window.history.forward()")

private fun listenPopState(handle: (String, Int) -> Unit): Unit = js(
    """window.addEventListener('popstate', (event) => {
        const state = event.state;
        if (state && typeof state.hikiNav === 'string' && typeof state.hikiIndex === 'number') handle(state.hikiNav, state.hikiIndex);
    })""",
)

/**
 * Alt+← / Alt+→ (Windows, Linux) and ⌘[ / ⌘] (macOS), whatever has focus: always kept from the browser (its own back
 * would also go through popstate, even under a dialog) and handed to [handle] (true: back).
 */
private fun interceptNavigationKeys(isApple: Boolean, handle: (Boolean) -> Unit): Unit = js(
    """window.addEventListener('keydown', (event) => {
        if (event.isComposing || event.shiftKey) return;
        let direction = 0;
        if (isApple) {
            if (event.metaKey && !event.ctrlKey && !event.altKey) {
                if (event.code === 'BracketLeft' || event.key === '[') direction = -1;
                else if (event.code === 'BracketRight' || event.key === ']') direction = 1;
            }
        } else if (event.altKey && !event.ctrlKey && !event.metaKey) {
            if (event.key === 'ArrowLeft') direction = -1;
            else if (event.key === 'ArrowRight') direction = 1;
        }
        if (direction === 0) return;
        event.preventDefault();
        event.stopImmediatePropagation();
        handle(direction < 0);
    }, { capture: true })""",
)

/**
 * The mouse's Back (button 3) and Forward (4) buttons normally make the browser go back (popstate does the rest). If the
 * canvas cancelled the release's default, no navigation follows, so [handle] (true: back) goes instead.
 */
private fun interceptCancelledSideButtons(handle: (Boolean) -> Unit): Unit = js(
    """window.addEventListener('mouseup', (event) => {
        if ((event.button === 3 || event.button === 4) && event.defaultPrevented) handle(event.button === 3);
    })""",
)
