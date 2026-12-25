package io.hiki.app.spelling

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** What a [SpellIssue] is about: it decides the colour of the underline and which of the two switches hides it. */
enum class SpellIssueKind { Spelling, Grammar }

/**
 * One questionable stretch of a checked text. [start] and [end] (exclusive) are UTF-16 offsets into the text given to
 * [SpellEngine.check], so they are Kotlin string offsets. [rule] is the engine's stable name of the rule, for "Ignore
 * this rule". [replacements] is best first and may be empty.
 */
data class SpellIssue(
    val start: Int,
    val end: Int,
    val kind: SpellIssueKind,
    val rule: String,
    val message: String,
    val replacements: List<String>,
)

/** Whether a language can be checked on this device. The apps ship every language, so there it is always [Ready]. */
sealed interface SpellLanguageState {
    /** Web only. [downloadBytes] is what the transfer costs, including the engine if that is missing as well. */
    data class NotDownloaded(val downloadBytes: Long) : SpellLanguageState

    /** [fraction] from 0 to 1. */
    data class Downloading(val fraction: Float) : SpellLanguageState

    data object Ready : SpellLanguageState

    /** The last download failed; [downloadBytes] as in [NotDownloaded]. */
    data class Failed(val downloadBytes: Long) : SpellLanguageState
}

/**
 * Newer data for a language which is [SpellLanguageState.Ready] and stays so, with the stored data, until the update is
 * complete (web). [version] is another one whenever this language's data or its engine is. [fraction] is the progress, or
 * null while it isn't running; [hasFailed]: the last attempt.
 */
data class SpellLanguageUpdate(val version: String, val downloadBytes: Long, val fraction: Float? = null, val hasFailed: Boolean = false)

/** A variant of a language which spells some words differently, such as "en-GB", with a short name ("British"). */
data class SpellVariant(val code: String, val englishName: String)

/**
 * A language Hiki can check. [code] is an ISO 639-1 (or 639-3) code such as "de"; [name] is its own name ("Deutsch").
 * [variants] come in one download and share one state; the first one is the default. Empty if there are none.
 */
data class SpellLanguage(val code: String, val name: String, val englishName: String, val variants: List<SpellVariant> = emptyList())

/**
 * Checks texts on this device (hiki/docs/spellcheck.md). No text ever leaves it. Everything runs off the main thread,
 * and every function may be called from the main thread.
 */
interface SpellEngine {
    /** The languages this build offers, sorted by [SpellLanguage.englishName]. */
    val languages: List<SpellLanguage>

    /** The state of every language in [languages], by code. */
    val states: StateFlow<Map<String, SpellLanguageState>>

    /** Whether languages have to be downloaded (web). Where not, all of them are always [SpellLanguageState.Ready]. */
    val downloadsLanguages: Boolean get() = false

    /** The updates there are, by language (web). Nothing is updated without [update]. */
    val updates: StateFlow<Map<String, SpellLanguageUpdate>> get() = NO_UPDATES

    /** What downloading or updating [codes] together transfers; what they share counts once. */
    fun downloadBytes(codes: Collection<String>): Long = 0

    /** The size of the stored language [code] (web), or null. */
    fun storedBytes(code: String): Long? = null

    /** Downloads and stores [code] (web); returns at once where it is [SpellLanguageState.Ready]. True if it is ready. */
    suspend fun download(code: String): Boolean

    /** Replaces the stored data of [code] by that of its [updates]. True if the new one is in use. */
    suspend fun update(code: String): Boolean = false

    /** Stops the running download or update of [code], which then returns false. */
    suspend fun cancel(code: String) = Unit

    /** Deletes the stored files of [code] (web); does nothing in the apps. */
    suspend fun remove(code: String)

    /**
     * The mistakes in the plain text [text], one paragraph, checked as [code], which is the code of a language or of
     * one of its variants ("en-GB"). Loads the language if needed, which can
     * take a few seconds the first time. Never downloads: a language which is not ready gives an empty list.
     */
    suspend fun check(text: String, code: String): List<SpellIssue>

    /**
     * The language [text] is written in, only out of [candidates], or null if the text is too short or unclear. On the
     * web, null as long as the engine is not downloaded. With [OTHER_LANGUAGE] among the candidates, the text could
     * also be in a language which isn't one of them: then only a clear text has a language.
     */
    suspend fun detect(text: String, candidates: Set<String>): String?

    /** Frees the memory of the loaded languages, for example when checking is switched off. */
    suspend fun release()
}

private val NO_UPDATES: StateFlow<Map<String, SpellLanguageUpdate>> = MutableStateFlow(emptyMap())

/** The engine of this platform, or null where there is none. One instance for the whole app. */
internal expect fun createSpellEngine(): SpellEngine?

/** For [SpellEngine.detect]: a language outside the candidates. Never returned. */
const val OTHER_LANGUAGE = "other"

/**
 * Languages [SpellEngine.detect] never returns. As candidates they also hide the ones they look like, which are French,
 * Spanish, Portuguese, Italian, Catalan, Tagalog and all in Cyrillic: only useful for who writes in them.
 */
val UNDETECTABLE_LANGUAGES = setOf("ast", "br", "crh", "gl")
