package io.hiki.app.spelling

import androidx.compose.ui.text.intl.LocaleList
import io.hiki.app.data.KeyValueStorage
import io.hiki.app.settings.EditorPreferences
import io.hiki.app.settings.EditorSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch

/** What a [SpellLanguageQuestion] asks. */
enum class SpellQuestionKind {
    /** "Check spelling in English and German?": the user's languages. */
    Mine,

    /** "Check Dutch too?": found on a page. */
    Found,

    /** "Update spelling for German?" */
    Update,
}

/** One question about all of [languages], whose transfer takes [downloadBytes] together. */
data class SpellLanguageQuestion(val kind: SpellQuestionKind, val languages: List<SpellLanguage>, val downloadBytes: Long)

/** The download a question was answered with. [fraction] from 0 to 1, over all [languages]; [hasFailed]: these failed. */
data class SpellTransfer(val languages: List<SpellLanguage>, val fraction: Float, val hasFailed: Boolean = false)

/** Read once at the start: a change of the device's languages counts from the next start on. */
@Suppress("DEPRECATION")
private fun currentDeviceLocales(): List<String> = LocaleList.current.map { it.toLanguageTag() }

enum class SpellLanguageAnswer { Download, NotNow }

/**
 * "My languages": which ones the pages are checked in, and what happens with one that can't be checked yet. Everything
 * here belongs to the main thread.
 *
 * A language found on a page that is ready (always so in the apps) is added at once while "Detect new languages" is on.
 * On the web the user is asked first: from the first typing of a session on, at most once per language and device, and
 * once per version of an update. Whatever the user downloads or removes in Settings counts as answered.
 */
class SpellLanguages(
    private val engine: SpellEngine,
    private val preferences: EditorPreferences,
    private val storage: KeyValueStorage,
    private val scope: CoroutineScope,
    /** The device's languages as tags ("de-AT"), the preferred one first. */
    private val deviceLocales: List<String> = currentDeviceLocales(),
) {
    /** The user's languages as codes, the preferred one first. */
    val mine: StateFlow<List<String>> =
        // The web's engine knows its languages only later.
        combine(preferences.settings, engine.states) { settings, _ -> mineIn(settings) }
            .stateIn(scope, SharingStarted.Eagerly, mineIn(preferences.settings.value))

    private val mutableQuestion = MutableStateFlow<SpellLanguageQuestion?>(null)

    /** What to ask the user now; null: nothing. The UI calls [questionShown] when it is on the screen. */
    val question: StateFlow<SpellLanguageQuestion?> = mutableQuestion.asStateFlow()

    private val mutableTransfer = MutableStateFlow<SpellTransfer?>(null)

    /** The question's download while it runs or after it failed. Downloads started in Settings are not here. */
    val transfer: StateFlow<SpellTransfer?> = mutableTransfer.asStateFlow()

    private var transferJob: Job? = null

    /** The languages found on each open page. */
    private val foundOnPages = LinkedHashMap<Any, List<String>>()

    /** Nobody who only reads is asked. */
    private var hasTyped = false

    /** The user edited a page. [SpellCheckSession.update] calls it. */
    fun userTyped() {
        if (hasTyped) return
        hasTyped = true
        evaluate()
    }

    fun add(code: String) = add(code, isAutomatic = false)

    private fun add(code: String, isAutomatic: Boolean) {
        if (languageOf(code) == null || code in mineNow()) return
        preferences.spelling.addLanguage(code, shown = codesIn(preferences.settings.value), isAutomatic = isAutomatic)
    }

    /** Takes [code] off the list and off this device; it won't come back by itself. */
    fun remove(code: String) {
        if (code !in mineNow()) return
        preferences.spelling.removeLanguage(code, shown = codesIn(preferences.settings.value))
        if (engine.downloadsLanguages) scope.launch { engine.remove(code) }
    }

    /** Downloads [code], or its update if it is ready: the buttons in Settings. Its state shows the progress. */
    fun download(code: String) {
        val update = engine.updates.value[code]
        if (update == null) storeAnswer(code, SpellLanguageAnswer.Download.name) else storeAskedUpdate(code, update.version)
        evaluate()
        scope.launch { fetch(code) }
    }

    /** The variant [code] is checked as: the chosen one, else the one of the device's region, else the first; or null. */
    fun variantOf(code: String): SpellVariant? = variantIn(preferences.settings.value, code)

    fun chooseVariant(code: String, variantCode: String) {
        if (languageOf(code)?.variants.orEmpty().any { it.code == variantCode }) preferences.setSpellVariant(code, variantCode)
    }

    // region The question

    /** From now on the question's languages count as asked about, even if the user never answers. */
    fun questionShown() {
        val question = mutableQuestion.value ?: return
        for (language in question.languages) {
            if (question.kind == SpellQuestionKind.Update) {
                engine.updates.value[language.code]?.let { storeAskedUpdate(language.code, it.version) }
            } else if (language.code !in answers()) {
                storeAnswer(language.code, ASKED)
            }
        }
    }

    fun answer(answer: SpellLanguageAnswer) {
        val question = mutableQuestion.value ?: return
        questionShown()
        val codes = question.languages.map { it.code }
        if (question.kind != SpellQuestionKind.Update) codes.forEach { storeAnswer(it, answer.name) }
        mutableQuestion.value = null
        if (answer == SpellLanguageAnswer.Download) {
            startTransfer(question.languages)
            codes.forEach { add(it) }
        }
        evaluate()
    }

    /** What the user answered about [code] on this device, or null. */
    fun answerFor(code: String): SpellLanguageAnswer? = answers()[code]?.let { stored -> SpellLanguageAnswer.entries.firstOrNull { it.name == stored } }

    /** "Cancel": stops the [transfer]. Languages which are complete already stay. */
    fun cancelTransfer() {
        val codes = mutableTransfer.value?.languages.orEmpty().map { it.code }
        endTransfer()
        codes.forEach { code -> scope.launch { engine.cancel(code) } }
    }

    /** "Later", after a failure. */
    fun dismissTransfer() = endTransfer()

    fun retryTransfer() {
        val failed = mutableTransfer.value?.takeIf { it.hasFailed } ?: return
        startTransfer(failed.languages)
    }

    private fun endTransfer() {
        transferJob?.cancel()
        mutableTransfer.value = null
        evaluate()
    }

    private fun startTransfer(languages: List<SpellLanguage>) {
        transferJob?.cancel()
        // Each language's share of the bytes; the first one brings what they share.
        val upTo = languages.indices.map { i -> engine.downloadBytes(languages.take(i + 1).map { it.code }) }
        val shares = upTo.mapIndexed { i, bytes -> (bytes - (upTo.getOrNull(i - 1) ?: 0L)).coerceAtLeast(1L) }
        var fraction = 0f
        mutableTransfer.value = SpellTransfer(languages, fraction)
        transferJob = scope.launch {
            val downloads = languages.map { language -> launch(start = CoroutineStart.UNDISPATCHED) { fetch(language.code) } }
            val progress = launch {
                combine(engine.states, engine.updates) { states, updates ->
                    languages.withIndex().sumOf { (i, language) -> fractionOf(language.code, states, updates).toDouble() * shares[i] } / shares.sum()
                }.collect { now ->
                    // Never back, also when one of them fails.
                    fraction = maxOf(fraction, now.toFloat())
                    mutableTransfer.value = SpellTransfer(languages, fraction)
                }
            }
            downloads.joinAll()
            progress.cancel()
            val failed = languages.filter { hasFailed(it.code) }
            mutableTransfer.value = if (failed.isEmpty()) null else SpellTransfer(failed, 0f, hasFailed = true)
            evaluate()
        }
    }

    private suspend fun fetch(code: String): Boolean = if (code in engine.updates.value) engine.update(code) else engine.download(code)

    private fun fractionOf(code: String, states: Map<String, SpellLanguageState>, updates: Map<String, SpellLanguageUpdate>): Float =
        when (val state = states[code]) {
            SpellLanguageState.Ready -> updates[code]?.let { it.fraction ?: 0f } ?: 1f
            is SpellLanguageState.Downloading -> state.fraction
            else -> 0f
        }

    private fun hasFailed(code: String): Boolean =
        engine.states.value[code] is SpellLanguageState.Failed || engine.updates.value[code]?.hasFailed == true

    // endregion

    internal fun mineNow(): List<String> = mineIn(preferences.settings.value)

    internal fun mineIn(settings: EditorSettings): List<String> = codesIn(settings).filter { languageOf(it) != null }.distinct()

    /** The list as stored, also with languages which this engine doesn't have (or doesn't know yet). */
    private fun codesIn(settings: EditorSettings): List<String> =
        settings.spellLanguages ?: deviceLocales.mapNotNull { supportedCode(languagePart(it)) }.distinct()

    /** What [SpellEngine.check] gets for [code]. */
    internal fun checkCodeIn(settings: EditorSettings, code: String): String = variantIn(settings, code)?.code ?: code

    /** The page [page] is written in [codes] (more than a quoted sentence of each). */
    internal fun pageWrittenIn(page: Any, codes: List<String>) {
        if (foundOnPages[page].orEmpty() == codes) return
        if (codes.isEmpty()) foundOnPages.remove(page) else foundOnPages[page] = codes
        evaluate()
    }

    /** Adds or asks about languages; also after a change of the settings or the engine's states and updates. */
    internal fun evaluate() {
        for (code in foundLanguages()) {
            if (engine.states.value[code] == SpellLanguageState.Ready && answerFor(code) != SpellLanguageAnswer.NotNow) add(code, isAutomatic = true)
        }
        // Downloaded or removed in Settings meanwhile.
        mutableTransfer.value?.let { if (it.hasFailed && it.languages.none { language -> hasFailed(language.code) }) mutableTransfer.value = null }
        mutableQuestion.value = nextQuestion()
    }

    /** The languages on the open pages which are not the user's, but may become so. */
    private fun foundLanguages(): List<String> {
        val settings = preferences.settings.value
        if (!settings.detectSpellLanguages) return emptyList()
        return foundOnPages.values.flatten().distinct().filter { languageOf(it) != null && it !in mineNow() && it !in settings.removedSpellLanguages }
    }

    private fun nextQuestion(): SpellLanguageQuestion? {
        val settings = preferences.settings.value
        if (!hasTyped || mutableTransfer.value != null || !(settings.spellCheck || settings.grammarCheck)) return null
        val candidates = mapOf(
            SpellQuestionKind.Mine to mineNow().filter(::needsDownload),
            SpellQuestionKind.Found to foundLanguages().filter(::needsDownload),
            SpellQuestionKind.Update to mineNow().filter { engine.updates.value[it]?.fraction == null && it in engine.updates.value },
        )
        // The current one stays although it counts as asked about by now, but gets no more languages.
        mutableQuestion.value?.let { current ->
            val left = current.languages.map { it.code }.filter { it in candidates.getValue(current.kind) }
            if (left.isNotEmpty()) return questionOf(current.kind, left)
        }
        val answers = answers()
        val askedUpdates = stored(UPDATES_KEY)
        return candidates.firstNotNullOfOrNull { (kind, codes) ->
            val unasked = codes.filter { code ->
                if (kind == SpellQuestionKind.Update) askedUpdates[code] != engine.updates.value[code]?.version else code !in answers
            }
            if (unasked.isEmpty()) null else questionOf(kind, unasked)
        }
    }

    private fun questionOf(kind: SpellQuestionKind, codes: List<String>) =
        SpellLanguageQuestion(kind, codes.mapNotNull(::languageOf), engine.downloadBytes(codes))

    private fun needsDownload(code: String): Boolean =
        engine.states.value[code].let { it is SpellLanguageState.NotDownloaded || it is SpellLanguageState.Failed }

    private fun variantIn(settings: EditorSettings, code: String): SpellVariant? {
        val variants = languageOf(code)?.variants.orEmpty()
        return variants.firstOrNull { it.code == settings.spellVariants[code] }
            ?: deviceLocales.filter { supportedCode(languagePart(it)) == code }.firstNotNullOfOrNull { locale ->
                variants.firstOrNull { variant -> regionPart(variant.code).let { it != null && it == regionPart(locale) } }
            }
            ?: variants.firstOrNull()
    }

    private fun languageOf(code: String): SpellLanguage? = engine.languages.firstOrNull { it.code == code }

    /** The engine's code for the device's [language]: Norwegian and some old codes have several. */
    private fun supportedCode(language: String): String? =
        (listOf(language) + (SAME_LANGUAGE.firstOrNull { language in it } ?: emptyList())).firstOrNull { languageOf(it) != null }

    private fun languagePart(tag: String): String = tag.split('-', '_').first().lowercase()

    private fun regionPart(tag: String): String? =
        tag.split('-', '_').drop(1).firstOrNull { part -> part.length == 2 || (part.length == 3 && part.all { it.isDigit() }) }?.uppercase()

    private fun answers(): Map<String, String> = stored(ANSWERS_KEY)

    private fun storeAnswer(code: String, answer: String) = store(ANSWERS_KEY, code, answer)

    private fun storeAskedUpdate(code: String, version: String) = store(UPDATES_KEY, code, version)

    private fun stored(key: String): Map<String, String> =
        storage.read(key)?.split(',')?.filter { ':' in it }?.associate { it.substringBefore(':') to it.substringAfter(':') }.orEmpty()

    private fun store(key: String, code: String, value: String) =
        storage.write(key, (stored(key) + (code to value)).entries.joinToString(",") { "${it.key}:${it.value}" })

    private companion object {
        /** Per device: what was asked and answered, by language. */
        const val ANSWERS_KEY = "spelling.languageAnswers"

        /** Per device: the last version of each language whose update was asked about. */
        const val UPDATES_KEY = "spelling.askedUpdates"
        const val ASKED = "Asked"
        val SAME_LANGUAGE = listOf(listOf("no", "nb", "nn"), listOf("he", "iw"), listOf("id", "in"), listOf("tl", "fil"))
    }
}
