package io.hiki.app.sync

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Whether the app's window can be seen (accounts.md A28): presence is withdrawn while it is hidden, so a tab in the
 * background doesn't keep the user "on" a page. The web app reports `visibilitychange`, the desktop app a minimized
 * window (`WindowState.isMinimized`), the Android app `onStop` / `onStart` (ui-presence.md, decision 6).
 */
object AppVisibility {
    private val mutableVisible = MutableStateFlow(true)

    val visible: StateFlow<Boolean> = mutableVisible.asStateFlow()

    fun report(visible: Boolean) {
        mutableVisible.value = visible
    }
}
