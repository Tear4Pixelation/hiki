package io.hiki.app.databases

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import io.hiki.app.data.KeyValueStorage
import io.hiki.app.settings.LocalDevicePreferences
import io.hiki.core.model.PageId

/**
 * The tip that follows coming back from a page "+ New" opened (ui-databases.md "+ New opens the page"): "Shift+click
 * New to add without opening the page". Shown at most [MAX_SHOWN] times per device, so it never nags, and never again
 * once "Don't show again" was used ([hideShiftNewTip]); kept in the device's local storage when there is one, in memory
 * otherwise (previews, tests).
 */
class DatabaseTips(private val storage: KeyValueStorage? = null) {
    private var shown: Int = storage?.read(SHIFT_NEW_KEY)?.toIntOrNull() ?: 0
    private var hidden: Boolean = storage?.read(SHIFT_NEW_HIDDEN_KEY) == "true"

    /** True (and counts) while the tip has been shown fewer than [MAX_SHOWN] times and wasn't hidden for good. */
    fun takeShiftNewTip(): Boolean {
        if (hidden || shown >= MAX_SHOWN) return false
        shown += 1
        storage?.write(SHIFT_NEW_KEY, shown.toString())
        return true
    }

    /** The tip's "Don't show again": it never shows on this device again. */
    fun hideShiftNewTip() {
        hidden = true
        storage?.write(SHIFT_NEW_HIDDEN_KEY, "true")
    }

    companion object {
        const val SHIFT_NEW_KEY = "databases.shiftNewTipShown"
        const val SHIFT_NEW_HIDDEN_KEY = "databases.shiftNewTipHidden"
        const val HIDE_ACTION = "Don't show again"
        const val MAX_SHOWN = 3
        const val TIP = "Tip: Shift+click New to add without opening the page"

        private val InMemory = DatabaseTips()

        internal fun forDevice(preferences: io.hiki.app.settings.DevicePreferences?): DatabaseTips = preferences?.databaseTips ?: InMemory
    }
}

@Composable
internal fun rememberDatabaseTips(): DatabaseTips {
    val preferences = LocalDevicePreferences.current
    return remember(preferences) { DatabaseTips.forDevice(preferences) }
}

/**
 * Remembers that "+ New" opened a page from the database on [hostPageId]: the next time that page shows its database
 * within [WINDOW_MILLIS] (the snackbar's Go back, or back navigation), the tip is due, unless the new page got body
 * content meanwhile (the caller checks [newPageId]). One process-wide slot: only the latest opening matters.
 */
internal object NewPageOpening {
    const val WINDOW_MILLIS = 120_000L

    private var hostPageId: PageId? = null
    private var openedAt: Long = 0

    /** The page the latest opening created; stays after [returnedTo] cleared the slot, until the next opening. */
    var newPageId: PageId? = null
        private set

    fun opened(hostPage: PageId, now: Long, newPage: PageId? = null) {
        hostPageId = hostPage
        openedAt = now
        newPageId = newPage
    }

    /** True once for a return to [hostPage] soon after an opening; clears the slot either way when it matches. */
    fun returnedTo(hostPage: PageId, now: Long): Boolean {
        if (hostPageId != hostPage) return false
        hostPageId = null
        return now - openedAt <= WINDOW_MILLIS
    }

    fun reset() {
        hostPageId = null
        newPageId = null
    }
}
