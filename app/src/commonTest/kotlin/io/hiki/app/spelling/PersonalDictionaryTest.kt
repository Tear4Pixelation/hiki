package io.hiki.app.spelling

import io.hiki.app.data.InMemoryKeyValueStorage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PersonalDictionaryTest {
    @Test
    fun wordsAndRulesAreKeptPerAccount() {
        val storage = InMemoryKeyValueStorage()
        val entries = SpellingEntries(storage)
        val dictionary = PersonalDictionary(entries)
        entries.useAccount("server-1:jan")
        dictionary.addWord(" zebra ")
        dictionary.addWord("Apfel")
        dictionary.addWord("Apfel")
        dictionary.addWord(" ")
        dictionary.turnOffRule("COMMA", "Missing comma")
        assertEquals(listOf("Apfel", "zebra"), dictionary.entries.value.words)
        assertTrue(storage.read("account/server-1:jan/spelling.entries")!!.contains("zebra"))

        entries.useAccount("server-1:mira")
        assertEquals(PersonalDictionaryEntries(), dictionary.entries.value)

        val reloaded = PersonalDictionary(SpellingEntries(storage).also { it.useAccount("server-1:jan") })
        assertEquals(listOf(DisabledSpellRule("COMMA", "Missing comma")), reloaded.entries.value.disabledRules)
        reloaded.removeWord("zebra")
        reloaded.turnOnRule("COMMA")
        assertEquals(PersonalDictionaryEntries(listOf("Apfel")), reloaded.entries.value)
    }

    @Test
    fun anotherTabsWordsSurviveAndBrokenDataIsEmpty() {
        val storage = InMemoryKeyValueStorage()
        val first = PersonalDictionary(SpellingEntries(storage))
        val second = PersonalDictionary(SpellingEntries(storage))
        first.addWord("one")
        second.addWord("two")
        assertEquals(listOf("one", "two"), second.entries.value.words)
        storage.write("spelling.entries", "{broken")
        assertEquals(PersonalDictionaryEntries(), PersonalDictionary(SpellingEntries(storage)).entries.value)
    }

    @Test
    fun aLowerCaseWordMayStartASentence() {
        assertTrue(setOf("hiki").acceptWord("hiki", startsSentence = false))
        assertTrue(setOf("hiki").acceptWord("Hiki", startsSentence = true))
        assertFalse(setOf("hiki").acceptWord("Hiki", startsSentence = false))
        assertFalse(setOf("Hiki").acceptWord("hiki", startsSentence = true))
        assertTrue(setOf("geht's").acceptWord("geht’s", startsSentence = false))
    }
}
