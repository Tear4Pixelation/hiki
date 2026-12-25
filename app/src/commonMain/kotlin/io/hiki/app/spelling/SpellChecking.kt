package io.hiki.app.spelling

import io.hiki.app.data.KeyValueStorage
import io.hiki.app.settings.EditorPreferences
import io.hiki.app.settings.EditorSettings
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

/** What the sessions check with, computed whenever a setting, a language's state or the dictionary changes. */
internal data class SpellConfig(
    val spelling: Boolean,
    val grammar: Boolean,
    val mine: List<String>,
    /** The languages that can be checked right now. */
    val ready: Set<String>,
    /** The code for the engine by language: the language or its variant. */
    val checkCodes: Map<String, String>,
    /** Whether to look for languages other than [mine]. */
    val findsLanguages: Boolean,
    val words: Set<String>,
    val disabledRules: Set<String>,
) {
    val enabled: Boolean get() = spelling || grammar
}

/**
 * Spelling and grammar checking for the whole app: one instance per engine. [openPage] gives each open page its
 * [SpellCheckSession]. [scope] is the app's, on the main thread, where everything here must be called; texts are
 * projected on [workDispatcher] and checked by the engine's own threads.
 */
class SpellChecking(
    internal val engine: SpellEngine,
    private val preferences: EditorPreferences,
    storage: KeyValueStorage,
    private val scope: CoroutineScope,
    val dictionary: PersonalDictionary = PersonalDictionary(preferences.spelling),
    val languages: SpellLanguages = SpellLanguages(engine, preferences, storage, scope),
    internal val workDispatcher: CoroutineDispatcher = Dispatchers.Default,
) {
    internal val cache = SpellResultCache()
    private val sessions = LinkedHashSet<SpellCheckSession>()

    internal var config: SpellConfig = configOf(preferences.settings.value, engine.states.value, dictionary.entries.value)
        private set

    init {
        scope.launch {
            combine(preferences.settings, engine.states, dictionary.entries, ::configOf).collect(::apply)
        }
        scope.launch {
            var previous = engine.updates.value
            engine.updates.collect { updates ->
                // An update that is gone was installed (or its language removed, which is seen above).
                val updated = previous.keys - updates.keys
                // The new data may have other variants.
                if (updated.isNotEmpty()) apply(configOf(preferences.settings.value, engine.states.value, dictionary.entries.value))
                updated.forEach { code ->
                    cache.removeAll(code)
                    sessions.toList().forEach { it.languageUpdated(code) }
                }
                previous = updates
                languages.evaluate()
            }
        }
    }

    /** The session of a page that was just opened; to be [closed][SpellCheckSession.close] with it. */
    fun openPage(readOnly: Boolean = false): SpellCheckSession =
        SpellCheckSession(this, scope, readOnly, onClose = { sessions -= it }).also { sessions += it }

    private suspend fun apply(next: SpellConfig) {
        val previous = config
        config = next
        // Downloaded again, a language may be a newer version.
        (previous.ready - next.ready).forEach { code -> cache.removeAll(code) }
        if (next != previous) sessions.toList().forEach { it.configChanged(previous) }
        languages.evaluate()
        if (previous.enabled && !next.enabled) {
            sessions.toList().forEach { it.awaitStopped() }
            engine.release()
        }
    }

    private fun configOf(settings: EditorSettings, states: Map<String, SpellLanguageState>, entries: PersonalDictionaryEntries): SpellConfig {
        val mine = languages.mineIn(settings)
        val ready = states.filterValues { it == SpellLanguageState.Ready }.keys
        return SpellConfig(
            spelling = settings.spellCheck,
            grammar = settings.grammarCheck,
            mine = mine,
            ready = ready,
            checkCodes = mine.associateWith { languages.checkCodeIn(settings, it) },
            findsLanguages = settings.detectSpellLanguages || !ready.containsAll(mine),
            words = entries.words.toSet(),
            disabledRules = entries.disabledRules.mapTo(HashSet()) { it.rule },
        )
    }
}

/**
 * The engine's latest results by plain text and check code, for all pages. Switches and the personal dictionary are
 * applied afterwards, so changing them needs no new check.
 */
internal class SpellResultCache(private val limit: Int = 500, private val characterLimit: Int = 500_000) {
    private data class Key(val text: String, val language: String, val checkCode: String)

    private val results = LinkedHashMap<Key, List<SpellIssue>>()

    private var characters = 0

    val size: Int get() = results.size

    fun get(text: String, language: String, checkCode: String): List<SpellIssue>? {
        val key = Key(text, language, checkCode)
        val found = results.remove(key) ?: return null
        results[key] = found
        return found
    }

    fun put(text: String, language: String, checkCode: String, issues: List<SpellIssue>) {
        val key = Key(text, language, checkCode)
        if (results.remove(key) == null) characters += text.length
        results[key] = issues
        while (results.size > limit || (characters > characterLimit && results.size > 1)) remove(results.keys.first())
    }

    fun removeAll(language: String) {
        results.keys.filter { it.language == language }.forEach(::remove)
    }

    private fun remove(key: Key) {
        if (results.remove(key) != null) characters -= key.text.length
    }
}
