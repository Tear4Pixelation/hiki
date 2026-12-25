package io.hiki.app.spelling

import io.hiki.app.data.KeyValueStorage
import io.hiki.core.accounts.SpellingAccountData
import io.hiki.core.accounts.SpellingEntry
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Clock

/** The languages as the user set them; see the same names in [io.hiki.app.settings.EditorSettings]. */
data class SpellLanguageSettings(
    val mine: List<String>? = null,
    val removed: Set<String> = emptySet(),
    val variants: Map<String, String> = emptyMap(),
    val detect: Boolean = true,
)

/**
 * The user's words, turned-off rules and languages, per account (null: no account, only on this device): the store
 * behind [PersonalDictionary] and the language settings of [io.hiki.app.settings.EditorPreferences]. Every word, rule
 * and language is a [SpellingEntry] with the time of its last change, and a removed one stays as an entry, so that
 * [SpellingSync] can bring several devices together. [now] is the clock in milliseconds.
 */
class SpellingEntries(
    private val storage: KeyValueStorage,
    private val now: () -> Long = { Clock.System.now().toEpochMilliseconds() },
) {
    /** [isPending]: the account's server doesn't have it yet, or can't keep it. */
    @Serializable
    private data class StoredEntry(val entry: SpellingEntry, val isPending: Boolean)

    private var accountKey: String? = null
    private val mutableDictionary = MutableStateFlow(PersonalDictionaryEntries())
    private val mutableLanguages = MutableStateFlow(SpellLanguageSettings())

    val dictionary: StateFlow<PersonalDictionaryEntries> = mutableDictionary.asStateFlow()
    val languages: StateFlow<SpellLanguageSettings> = mutableLanguages.asStateFlow()

    /** Called at once after every change of [languages]. */
    internal var onLanguagesChanged: () -> Unit = {}

    /** The user changed something on this device. */
    internal var onUserChange: () -> Unit = {}

    init {
        show(load(null))
    }

    fun useAccount(accountKey: String?) {
        this.accountKey = accountKey
        show(load(accountKey))
    }

    // region The user's changes

    fun addWord(word: String) = change { it.put(SpellingAccountData.WORD, word) }

    fun removeWord(word: String) = change { it.remove(SpellingAccountData.WORD, word) }

    fun turnOffRule(rule: String, message: String) = change { it.put(SpellingAccountData.RULE, rule, shortMessage(message)) }

    fun turnOnRule(rule: String) = change { it.remove(SpellingAccountData.RULE, rule) }

    /**
     * Adds [code] to the languages. [shown] is the list the user sees: before their first change it is the device's and
     * stored nowhere. [isAutomatic]: found on a page, not chosen, so it doesn't undo a removal on another device.
     */
    fun addLanguage(code: String, shown: List<String>, isAutomatic: Boolean = false) = change { entries ->
        entries.putShownLanguages(shown)
        val previous = entries[SpellingEntry(SpellingAccountData.LANGUAGE, code, changedAt = 0).key]?.entry
        if (previous != null && (!previous.removed || isAutomatic)) return@change
        val place = (languagesIn(entries).maxOfOrNull(::placeOf) ?: -1) + 1
        entries.put(SpellingAccountData.LANGUAGE, code, place.toString(), isUndated = isAutomatic)
    }

    fun removeLanguage(code: String, shown: List<String>) = change { entries ->
        entries.putShownLanguages(shown)
        entries.remove(SpellingAccountData.LANGUAGE, code)
    }

    fun chooseVariant(code: String, variant: String) = change { it.put(SpellingAccountData.VARIANT, code, variant) }

    fun setDetect(enabled: Boolean) = change { it.put(SpellingAccountData.SWITCH, SpellingAccountData.DETECT, enabled.toString()) }

    private fun change(action: (MutableMap<String, StoredEntry>) -> Unit) {
        // The stored entries, not the ones in memory: another browser tab may have changed them.
        val stored = load(accountKey)
        val changed = LinkedHashMap(stored).also(action)
        if (changed != stored) save(accountKey, changed)
        show(changed)
        if (changed != stored) onUserChange()
    }

    private fun MutableMap<String, StoredEntry>.put(kind: String, name: String, value: String = "", isUndated: Boolean = false) {
        val entry = SpellingEntry(kind, name, value, changedAt = 0)
        val previous = this[entry.key]?.entry
        if (previous != null && !previous.removed && previous.value == value) return
        this[entry.key] = StoredEntry(entry.copy(changedAt = if (isUndated) SpellingAccountData.UNDATED else timeAfter(previous)), isPending = true)
    }

    private fun MutableMap<String, StoredEntry>.remove(kind: String, name: String) {
        val key = SpellingEntry(kind, name, changedAt = 0).key
        val previous = this[key]?.entry ?: return
        if (previous.removed) return
        val removed = previous.copy(value = "", removed = true, changedAt = timeAfter(previous))
        // What no server ever sees needs no trace; a removed language is not to be found again, though.
        val needsTrace = SpellingAccountData.isValid(removed) && (accountKey != null || kind == SpellingAccountData.LANGUAGE)
        if (needsTrace) this[key] = StoredEntry(removed, isPending = true) else this.remove(key)
    }

    /** The device's languages become entries with the first change, but nobody has decided on them. */
    private fun MutableMap<String, StoredEntry>.putShownLanguages(shown: List<String>) {
        if (values.any { it.entry.kind == SpellingAccountData.LANGUAGE }) return
        shown.forEachIndexed { i, code -> put(SpellingAccountData.LANGUAGE, code, i.toString(), isUndated = true) }
    }

    /** Later than [previous] also when the clocks of the user's devices differ. */
    private fun timeAfter(previous: SpellingEntry?): Long = maxOf(now(), (previous?.changedAt ?: SpellingAccountData.UNDATED) + 1)

    /** [message] so that the server keeps it. */
    private fun shortMessage(message: String): String =
        message.map { if (it.code < 0x20 || it.code == 0x7F) ' ' else it }.joinToString("")
            .take(SpellingAccountData.MAX_MESSAGE_LENGTH).let { if (it.lastOrNull()?.isHighSurrogate() == true) it.dropLast(1) else it }

    // endregion

    // region For SpellingSync

    /** What [accountKey]'s server doesn't have and could keep, the oldest first. Additions beyond the limits stay here. */
    internal fun pendingOf(accountKey: String): List<SpellingEntry> {
        val stored = load(accountKey).values
        val room = SpellingAccountData.MAX_ENTRIES.mapValuesTo(HashMap()) { (kind, limit) ->
            limit - stored.count { !it.isPending && !it.entry.removed && it.entry.kind == kind }
        }
        val pending = stored.filter { it.isPending && SpellingAccountData.isValid(it.entry) }.map { it.entry }.sortedBy { it.changedAt }
        // Removals first: they make room.
        return pending.filter { it.removed } + pending.filter { entry ->
            !entry.removed && (room[entry.kind] ?: 0).let { left -> room[entry.kind] = left - 1; left > 0 }
        }
    }

    /**
     * Takes over the server's [answer] for [accountKey]. A change of this device that is later than the server's entry
     * stays pending: it was made meanwhile, or the server had no room for it. [sent] is what the answer already regards.
     */
    internal fun adopt(accountKey: String, answer: List<SpellingEntry>, sent: List<SpellingEntry> = emptyList()) {
        val stored = load(accountKey)
        val adopted = LinkedHashMap<String, StoredEntry>()
        // A newer server may have kinds this app doesn't know.
        for (entry in answer) if (SpellingAccountData.isValid(entry)) adopted[entry.key] = StoredEntry(entry, isPending = false)
        for ((key, own) in stored) {
            if (!own.isPending) continue
            val onServer = adopted[key]?.entry
            // The server forgets the oldest removals.
            val isForgotten = onServer == null && own.entry.removed && own.entry in sent
            if (!isForgotten && (onServer == null || onServer.changedAt < own.entry.changedAt)) adopted[key] = own
        }
        if (adopted != stored || storage.read(keyOf(accountKey, KEY)) == null) save(accountKey, adopted)
        if (accountKey == this.accountKey) show(adopted)
    }

    // endregion

    private fun show(entries: Map<String, StoredEntry>) {
        fun present(kind: String) = entries.values.map { it.entry }.filter { it.kind == kind && !it.removed }
        mutableDictionary.value = PersonalDictionaryEntries(
            words = present(SpellingAccountData.WORD).map { it.name }.sortedWith(compareBy({ it.lowercase() }, { it })),
            disabledRules = present(SpellingAccountData.RULE).sortedWith(compareBy({ it.changedAt }, { it.name })).map { DisabledSpellRule(it.name, it.value) },
        )
        val languages = SpellLanguageSettings(
            mine = if (entries.values.none { it.entry.kind == SpellingAccountData.LANGUAGE }) null else languagesIn(entries).map { it.name },
            removed = entries.values.map { it.entry }.filter { it.kind == SpellingAccountData.LANGUAGE && it.removed }.mapTo(LinkedHashSet()) { it.name },
            variants = present(SpellingAccountData.VARIANT).associate { it.name to it.value },
            detect = present(SpellingAccountData.SWITCH).firstOrNull { it.name == SpellingAccountData.DETECT }?.value != "false",
        )
        if (languages == mutableLanguages.value) return
        mutableLanguages.value = languages
        onLanguagesChanged()
    }

    private fun languagesIn(entries: Map<String, StoredEntry>): List<SpellingEntry> =
        entries.values.map { it.entry }.filter { it.kind == SpellingAccountData.LANGUAGE && !it.removed }
            .sortedWith(compareBy({ placeOf(it) }, { it.changedAt }, { it.name }))

    private fun placeOf(language: SpellingEntry): Int = language.value.toIntOrNull() ?: 0

    private fun load(accountKey: String?): Map<String, StoredEntry> {
        val stored = storage.read(keyOf(accountKey, KEY)) ?: return formerEntries(accountKey)
        return decoded(stored) { json.decodeFromString(STORED_FORM, it) }.orEmpty().associateBy { it.entry.key }
    }

    private fun save(accountKey: String?, entries: Map<String, StoredEntry>) {
        storage.write(keyOf(accountKey, KEY), json.encodeToString(STORED_FORM, entries.values.toList()))
        FORMER_KEYS.forEach { if (storage.read(keyOf(accountKey, it)) != null) storage.write(keyOf(accountKey, it), null) }
    }

    /** What this device stored before the entries existed: without a time, so it doesn't undo what the account knows. */
    private fun formerEntries(accountKey: String?): Map<String, StoredEntry> {
        fun read(key: String) = storage.read(keyOf(accountKey, key))
        fun codes(key: String) = read(key)?.split(',')?.filter { it.isNotBlank() }
        val entries = LinkedHashMap<String, StoredEntry>()
        fun put(kind: String, name: String, value: String = "", removed: Boolean = false) {
            val entry = SpellingEntry(kind, name, value, removed, SpellingAccountData.UNDATED)
            entries[entry.key] = StoredEntry(entry, isPending = true)
        }
        val dictionary = read(FORMER_DICTIONARY)?.let { stored -> decoded(stored) { json.decodeFromString(PersonalDictionaryEntries.serializer(), it) } }
        dictionary?.words?.forEach { put(SpellingAccountData.WORD, it) }
        dictionary?.disabledRules?.forEach { put(SpellingAccountData.RULE, it.rule, shortMessage(it.message)) }
        codes(FORMER_REMOVED_LANGUAGES)?.forEach { put(SpellingAccountData.LANGUAGE, it, removed = true) }
        codes(FORMER_LANGUAGES)?.forEachIndexed { i, code -> put(SpellingAccountData.LANGUAGE, code, i.toString()) }
        codes(FORMER_VARIANTS)?.filter { ':' in it }?.forEach { put(SpellingAccountData.VARIANT, it.substringBefore(':'), it.substringAfter(':')) }
        read(FORMER_DETECT)?.toBooleanStrictOrNull()?.let { put(SpellingAccountData.SWITCH, SpellingAccountData.DETECT, it.toString()) }
        return entries
    }

    private fun <Value> decoded(stored: String, decode: (String) -> Value): Value? = try {
        decode(stored)
    } catch (_: SerializationException) {
        null
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun keyOf(accountKey: String?, key: String): String = accountKey?.let { "account/$it/$key" } ?: key

    private companion object {
        const val KEY = "spelling.entries"
        const val FORMER_DICTIONARY = "spelling.dictionary"
        const val FORMER_LANGUAGES = "editor.spellLanguages"
        const val FORMER_REMOVED_LANGUAGES = "editor.removedSpellLanguages"
        const val FORMER_VARIANTS = "editor.spellVariants"
        const val FORMER_DETECT = "editor.detectSpellLanguages"
        val FORMER_KEYS = listOf(FORMER_DICTIONARY, FORMER_LANGUAGES, FORMER_REMOVED_LANGUAGES, FORMER_VARIANTS, FORMER_DETECT)
        val STORED_FORM = kotlinx.serialization.builtins.ListSerializer(StoredEntry.serializer())
        val json = Json { ignoreUnknownKeys = true }
    }
}
