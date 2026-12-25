package io.hiki.app.spelling

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Knows a few wrong words and phrases per language, and tells a language by its words. Checking takes
 * [checkMillis] of virtual time.
 */
internal class FakeSpellEngine(
    override var languages: List<SpellLanguage> = listOf(
        SpellLanguage("en", "English", "English", listOf(SpellVariant("en-US", "American"), SpellVariant("en-GB", "British"))),
        SpellLanguage("fr", "Français", "French"),
        SpellLanguage("de", "Deutsch", "German"),
    ),
    notDownloaded: Set<String> = emptySet(),
    override val downloadsLanguages: Boolean = notDownloaded.isNotEmpty(),
) : SpellEngine {
    override val states = MutableStateFlow<Map<String, SpellLanguageState>>(
        languages.associate { it.code to if (it.code in notDownloaded) SpellLanguageState.NotDownloaded(1_000) else SpellLanguageState.Ready },
    )
    override val updates = MutableStateFlow<Map<String, SpellLanguageUpdate>>(emptyMap())

    /** While true, [download] and [update] stay where [setState] and [setUpdate] put them, until [finish]. */
    var holdsDownloads = false
    private val held = HashMap<String, CompletableDeferred<Boolean>>()
    val cancelled = ArrayList<String>()
    val updated = ArrayList<String>()
    val removed = ArrayList<String>()

    /** Words the updated data accepts. */
    private val learned = HashSet<String>()
    var checkMillis = 0L
    var failsNextCheck = false

    /** While set, checks wait for it. */
    var gate: CompletableDeferred<Unit>? = null
    val checked = ArrayList<Pair<String, String>>()
    val completed = ArrayList<String>()
    val detected = ArrayList<String>()
    val detectedAmong = ArrayList<Set<String>>()
    val downloads = ArrayList<String>()
    var releases = 0

    fun setState(code: String, state: SpellLanguageState) {
        states.value = states.value + (code to state)
    }

    override suspend fun download(code: String): Boolean {
        downloads += code
        setState(code, SpellLanguageState.Downloading(0f))
        val isInstalled = if (holdsDownloads) CompletableDeferred<Boolean>().also { held[code] = it }.await() else true.also { delay(100) }
        if (isInstalled) setState(code, SpellLanguageState.Ready)
        return isInstalled
    }

    fun offerUpdate(code: String, version: String = "2") = setUpdate(code, SpellLanguageUpdate(version, 700))

    fun setUpdate(code: String, update: SpellLanguageUpdate?) {
        updates.value = if (update == null) updates.value - code else updates.value + (code to update)
    }

    override suspend fun update(code: String): Boolean {
        updated += code
        setUpdate(code, updates.value.getValue(code).copy(fraction = 0f, hasFailed = false))
        val isInstalled = if (holdsDownloads) CompletableDeferred<Boolean>().also { held[code] = it }.await() else true.also { delay(100) }
        if (isInstalled) {
            learned += "wrng"
            setUpdate(code, null)
        }
        return isInstalled
    }

    /** Ends a held download or update. */
    fun finish(code: String, isInstalled: Boolean = true) {
        if (!isInstalled) {
            val update = updates.value[code]
            if (update != null) setUpdate(code, update.copy(fraction = null, hasFailed = true)) else setState(code, SpellLanguageState.Failed(1_000))
        }
        held.remove(code)?.complete(isInstalled)
    }

    override suspend fun cancel(code: String) {
        cancelled += code
        val update = updates.value[code]
        if (update != null) setUpdate(code, update.copy(fraction = null))
        else if (states.value[code] is SpellLanguageState.Downloading) setState(code, SpellLanguageState.NotDownloaded(1_000))
        held.remove(code)?.complete(false)
    }

    /** 1,000 for each language and 200 for the engine. */
    override fun downloadBytes(codes: Collection<String>): Long =
        if (codes.isEmpty()) 0 else codes.sumOf { updates.value[it]?.downloadBytes ?: 800 } + (if (codes.all { it in updates.value }) 0 else 200)

    override fun storedBytes(code: String): Long? = if (downloadsLanguages && states.value[code] == SpellLanguageState.Ready) 800 else null

    override suspend fun remove(code: String) {
        removed += code
        setState(code, SpellLanguageState.NotDownloaded(1_000))
    }

    override suspend fun check(text: String, code: String): List<SpellIssue> {
        checked += text to code
        delay(checkMillis)
        gate?.await()
        completed += text
        if (failsNextCheck) {
            failsNextCheck = false
            throw IllegalStateException("broken")
        }
        if (states.value[code.substringBefore('-')] != SpellLanguageState.Ready) return emptyList()
        val issues = ArrayList<SpellIssue>()
        for (word in Regex("""[\p{L}\p{Mn}\d]+""").findAll(text)) {
            val isWrong = (word.value in WRONG && word.value !in learned) || WORDS.any { (language, words) -> language != code.substringBefore('-') && word.value.lowercase() in words } ||
                (code == "en-US" && word.value == "colour")
            if (isWrong) issues += SpellIssue(word.range.first, word.range.last + 1, SpellIssueKind.Spelling, "SPELLING", "Unknown word", listOf(WRONG[word.value] ?: "x"))
        }
        for (repeated in Regex("the the").findAll(text)) {
            issues += SpellIssue(repeated.range.first, repeated.range.last + 1, SpellIssueKind.Grammar, "REPEATED", "Repeated word", listOf("the"))
        }
        return issues
    }

    override suspend fun detect(text: String, candidates: Set<String>): String? {
        detected += text
        detectedAmong += candidates
        val words = text.lowercase().split(' ', '.', ',')
        val scores = WORDS.filterKeys { it in candidates }.mapValues { (_, known) -> words.count { it in known } }
        val best = scores.maxByOrNull { it.value } ?: return null
        return best.key.takeIf { best.value >= 3 && scores.count { it.value == best.value } == 1 }
    }

    override suspend fun release() {
        releases++
    }

    companion object {
        val WRONG = mapOf("wrng" to "wrong", "wcihtig" to "wichtig", "hiki" to "hike", "Hiki" to "Hike", "HTTPX" to "x", "ab1" to "x")
        val WORDS = mapOf(
            "en" to setOf("this", "is", "an", "english", "text", "with", "words"),
            "de" to setOf("das", "ist", "ein", "deutscher", "satz", "mit", "wörtern"),
            "fr" to setOf("ceci", "est", "une", "phrase", "avec", "des", "mots"),
        )
        const val ENGLISH = "this is an english text with words"
        const val GERMAN = "das ist ein deutscher satz mit wörtern"
        const val FRENCH = "ceci est une phrase avec des mots"
    }
}
