package io.hiki.app.select

import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.settings.DevicePreferences
import kotlin.test.Test
import kotlin.test.assertEquals

/** Recent emoji and custom colours are per device and survive a restart (a new instance over the same storage). */
class ChoiceRecentsTest {
    @Test
    fun recentEmojiAndColoursSurviveARestart() {
        val storage = InMemoryKeyValueStorage()
        val first = DevicePreferences(storage).choiceRecents
        first.emojiUsed("🦊")
        first.emojiUsed("🐢")
        first.emojiUsed("🦊")
        first.colorUsed("#112233")
        first.colorUsed("#445566")

        val restarted = DevicePreferences(storage).choiceRecents
        assertEquals(listOf("🦊", "🐢"), restarted.recentEmoji.take(2))
        assertEquals(listOf("#445566", "#112233"), restarted.recentColors)
    }

    @Test
    fun withoutStoredValuesTheEmojiStartWithTheDefaultsAndNoColours() {
        val recents = ChoiceRecents(InMemoryKeyValueStorage())
        assertEquals("🔥", recents.recentEmoji.first())
        assertEquals(emptyList(), recents.recentColors)
    }

    @Test
    fun theListsAreCapped() {
        val recents = ChoiceRecents(InMemoryKeyValueStorage())
        repeat(10) { index -> recents.colorUsed("#0000%02x".format(index)) }
        assertEquals(6, recents.recentColors.size)
        assertEquals("#000009", recents.recentColors.first())
    }
}
