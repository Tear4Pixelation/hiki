package io.hiki.app.spelling

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext

/** The engine's library (tools/spelling/native/nlprule.h). Its functions block, and can be called from any thread. */
internal interface SpellingLibrary {
    /** Unpacks the file [source], a tokenizer ([part] 0) or rules (1), to [destination] in one step. */
    fun store(source: String, part: Int, destination: String): Boolean

    /** A checker for two stored files, to be freed with [unload], or 0 if they are missing or damaged. */
    fun load(tokenizer: String, rules: String, code: String): Long

    fun unload(checker: Long)

    /** The matches as JSON, or null if checking failed. */
    fun check(checker: Long, text: String): String?

    fun detect(text: String, candidates: String): String?
}

/** The languages which come with the app, and where they are stored when they are unpacked. All functions block. */
internal interface SpellingFiles {
    /** Calls [use] with the path of a file of the manifest, or returns false if there is none. */
    fun withShippedFile(name: String, use: (path: String) -> Boolean): Boolean

    /** Creates the cache directory for this version of the data and deletes those of others. Returns its path. */
    fun prepareCache(version: String): String
}

/**
 * The engine of the apps, which ship every language. The files are packed, and loading them takes seconds. So the first
 * load stores them unpacked in the cache directory, from where they load in less than 0.1 s.
 */
internal class LocalSpellEngine(
    private val manifest: SpellingManifest,
    private val library: SpellingLibrary,
    private val files: SpellingFiles,
    private val dispatcher: CoroutineDispatcher,
) : SpellEngine {
    /**
     * Everything with a checker runs here, one after the other, in blocks which don't suspend. So nobody can free a
     * checker while it is used, and cancelling waits for a running block instead of losing its result.
     */
    private val checkers = dispatcher.limitedParallelism(1)

    /** The loaded checkers by code (a variant's, if there are any), the least recently used first. Only used in [checkers]. */
    private val loaded = LinkedHashMap<String, Long>()

    /** Languages which could not be loaded, for example because the disk is full. Not tried again until [release]. */
    private val failed = HashSet<String>()

    private var cacheDirectory: String? = null

    override val languages: List<SpellLanguage> = manifest.spellLanguages()

    override val states: StateFlow<Map<String, SpellLanguageState>> =
        MutableStateFlow(languages.associate { language -> language.code to SpellLanguageState.Ready })

    override suspend fun download(code: String): Boolean = languages.any { language -> language.code == code }

    override suspend fun remove(code: String) = Unit

    override suspend fun check(text: String, code: String): List<SpellIssue> {
        val language = manifest.languages.find { language -> language.code == code || language.variants.any { it.code == code } }
        if (language == null || text.isBlank()) return emptyList()
        // "pt" and its first variant are the same
        val variant = if (language.code == code) language.variants.firstOrNull()?.code ?: code else code
        return withContext(checkers) {
            val checker = checkerOf(language, variant) ?: return@withContext emptyList()
            coroutineContext.ensureActive()
            library.check(checker, text)?.let(::parseSpellIssues).orEmpty()
        }
    }

    override suspend fun detect(text: String, candidates: Set<String>): String? {
        val known = candidates.filter { candidate -> languages.any { language -> language.code == candidate } }
        if (known.isEmpty() || text.isBlank()) return null
        return withContext(dispatcher) { library.detect(text, (known + candidates.filter { it == OTHER_LANGUAGE }).joinToString(",")) }
    }

    override suspend fun release() = withContext(NonCancellable + checkers) {
        while (loaded.isNotEmpty()) unloadOldest()
        failed.clear()
    }

    private fun checkerOf(language: SpellingManifest.Language, variant: String): Long? {
        loaded.remove(variant)?.let { checker ->
            loaded[variant] = checker
            return checker
        }
        if (variant in failed) return null
        // before loading, so there are never more in memory
        while (loaded.size >= MAXIMUM_LOADED) unloadOldest()
        val checker = load(language, variant)
        if (checker == 0L) {
            failed += variant
            return null
        }
        loaded[variant] = checker
        return checker
    }

    private fun unloadOldest() {
        val oldest = loaded.keys.first()
        library.unload(loaded.remove(oldest)!!)
    }

    private fun load(language: SpellingManifest.Language, variant: String): Long {
        val directory = cacheDirectory ?: files.prepareCache(manifest.version).also { cacheDirectory = it }
        val parts = listOf(language.tokenizer, language.rules)
        // The stored files have all variants of the language.
        val (tokenizer, rules) = parts.map { part -> "$directory/${part.file.substringAfterLast('/')}" }
        val checker = library.load(tokenizer, rules, variant)
        if (checker != 0L) return checker
        // Not stored yet, damaged, or deleted by the system.
        files.prepareCache(manifest.version)
        val destinations = listOf(tokenizer, rules)
        val stored = parts.withIndex().all { (i, part) ->
            files.withShippedFile(part.brotli.file) { source -> library.store(source, i, destinations[i]) }
        }
        return if (stored) library.load(tokenizer, rules, variant) else 0L
    }

    private companion object {
        /** A language needs up to about 100 MB. */
        const val MAXIMUM_LOADED = 2
    }
}
