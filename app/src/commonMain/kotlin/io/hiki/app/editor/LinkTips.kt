package io.hiki.app.editor

import androidx.compose.runtime.staticCompositionLocalOf
import io.hiki.app.data.KeyValueStorage
import io.hiki.core.model.PageId

/**
 * Pages in the trash that a broken link's popover offers to restore ("Restore page"): the tops of the trash's entries
 * by id (their titles) and the trash's own restore (to the original place). [canRestore] is the Trash dialog's and the
 * server's check (`PageChangeAccess.canRestore`): without it "Restore page" is hidden.
 */
class LinkTrash(
    val trashedTitles: Map<PageId, String>,
    val canRestore: (PageId) -> Boolean = { true },
    val restore: (PageId) -> Unit,
)

/** Provided by the shell; null where there is no trash (previews, tests): no "Restore page". */
val LocalLinkTrash = staticCompositionLocalOf<LinkTrash?> { null }

/**
 * The tip after a link's Open in its popover (approved links mockup): "Tip: Use Ctrl+Click on links to jump directly"
 * (⌘ on Apple platforms, never on touch). At most once per app session, never again once "Don't show again" was used
 * ([hide], kept in the device's storage like [io.hiki.app.databases.DatabaseTips]; in memory without one).
 */
class LinkTips(private val storage: KeyValueStorage? = null) {
    private var hidden: Boolean = storage?.read(HIDDEN_KEY) == "true"

    /** True once per session unless hidden; counts the showing. */
    fun takeOpenTip(): Boolean {
        if (hidden || shownThisSession) return false
        shownThisSession = true
        return true
    }

    /** "Don't show again". */
    fun hide() {
        hidden = true
        storage?.write(HIDDEN_KEY, "true")
    }

    companion object {
        const val HIDDEN_KEY = "editor.linkClickTipHidden"
        const val HIDE_ACTION = "Don't show again"

        /** Shown once per app process (a session), whichever device storage is used. */
        private var shownThisSession = false

        fun tip(isApple: Boolean): String = "Tip: Use ${if (isApple) "⌘" else "Ctrl"}+Click on links to jump directly"

        internal fun resetSessionForTests() {
            shownThisSession = false
        }

        private val InMemory = LinkTips()

        internal fun forDevice(preferences: io.hiki.app.settings.DevicePreferences?): LinkTips = preferences?.linkTips ?: InMemory
    }
}
