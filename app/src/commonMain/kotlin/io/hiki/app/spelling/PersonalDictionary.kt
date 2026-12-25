package io.hiki.app.spelling

import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable

/** A rule the user turned off, with the [message] it was turned off at, for the list in Settings. */
@Serializable
data class DisabledSpellRule(val rule: String, val message: String)

/** What the user taught the checker; [words] in alphabetical order. */
@Serializable
data class PersonalDictionaryEntries(
    val words: List<String> = emptyList(),
    val disabledRules: List<DisabledSpellRule> = emptyList(),
)

/** The words the user added and the rules they turned off, for the account [stored] has. */
class PersonalDictionary(private val stored: SpellingEntries) {
    val entries: StateFlow<PersonalDictionaryEntries> get() = stored.dictionary

    fun addWord(word: String) {
        val added = normalizedWord(word)
        if (added.isNotEmpty()) stored.addWord(added)
    }

    fun removeWord(word: String) = stored.removeWord(normalizedWord(word))

    fun turnOffRule(rule: String, message: String) = stored.turnOffRule(rule, message)

    fun turnOnRule(rule: String) = stored.turnOnRule(rule)
}

internal fun normalizedWord(word: String): String =
    composedText(word.filterNot { it.isInvisible() }).trim().replace('’', '\'')

/**
 * Whether these words (as [normalizedWord]) accept [word]: written exactly so, or a lower-case one with a capital
 * where a sentence starts. "Hiki" doesn't accept "hiki".
 */
internal fun Set<String>.acceptWord(word: String, startsSentence: Boolean): Boolean {
    if (isEmpty()) return false
    val normalized = normalizedWord(word)
    if (normalized in this) return true
    if (!startsSentence || normalized.firstOrNull()?.isUpperCase() != true) return false
    return normalized.replaceFirstChar { it.lowercase() } in this
}
