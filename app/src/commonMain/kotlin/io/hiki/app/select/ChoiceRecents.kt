package io.hiki.app.select

import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.remember
import io.hiki.app.data.KeyValueStorage
import io.hiki.app.settings.LocalDevicePreferences
import io.hiki.core.properties.ChoiceColors

/**
 * This device's recently picked emoji and recently used custom colours, newest first (ui-select.md "Recent"). Kept in
 * the device's local storage when there is one (so they survive restarts), never synced; without storage (previews,
 * tests) they live in memory.
 */
class ChoiceRecents(private val storage: KeyValueStorage? = null) {
    private val emoji = mutableStateListOf<String>().apply {
        addAll(storage?.read(EMOJI_KEY)?.split(' ')?.filter { it.isNotEmpty() }?.take(MAX_EMOJI) ?: DEFAULT_EMOJI)
    }
    private val colors = mutableStateListOf<String>().apply {
        addAll(storage?.read(COLORS_KEY)?.split(',')?.filter(ChoiceColors::isCustom)?.take(MAX_COLORS).orEmpty())
    }

    val recentEmoji: List<String> get() = emoji.take(MAX_EMOJI)

    val recentColors: List<String> get() = colors.toList()

    fun emojiUsed(glyph: String) {
        emoji.remove(glyph)
        emoji.add(0, glyph)
        while (emoji.size > MAX_EMOJI) emoji.removeAt(emoji.lastIndex)
        // Emoji hold no spaces, so a space separates them.
        storage?.write(EMOJI_KEY, emoji.joinToString(" "))
    }

    fun colorUsed(color: String) {
        colors.remove(color)
        colors.add(0, color)
        while (colors.size > MAX_COLORS) colors.removeAt(colors.lastIndex)
        storage?.write(COLORS_KEY, colors.joinToString(","))
    }

    companion object {
        const val EMOJI_KEY = "select.recentEmoji"
        const val COLORS_KEY = "select.recentColors"
        private const val MAX_EMOJI = 16
        private const val MAX_COLORS = 6
        private val DEFAULT_EMOJI = listOf("🔥", "✅", "👀", "📝", "⭐", "🚀", "⚠️", "💡")

        /** Without device preferences (previews, tests): one set in memory for the process. */
        private val InMemory = ChoiceRecents()

        internal fun forDevice(preferences: io.hiki.app.settings.DevicePreferences?): ChoiceRecents = preferences?.choiceRecents ?: InMemory
    }
}

/** The recents of the running app's device preferences. */
@Composable
internal fun rememberChoiceRecents(): ChoiceRecents {
    val preferences = LocalDevicePreferences.current
    return remember(preferences) { ChoiceRecents.forDevice(preferences) }
}
