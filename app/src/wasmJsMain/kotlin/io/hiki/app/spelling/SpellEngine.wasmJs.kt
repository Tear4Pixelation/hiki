@file:OptIn(ExperimentalWasmJsInterop::class)

package io.hiki.app.spelling

import kotlinx.coroutines.await
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

private fun languagesJson(client: SpellingClient): String = js("JSON.stringify(client.languages)")

private fun statesJson(client: SpellingClient): String = js("JSON.stringify(client.states)")

private fun updatesJson(client: SpellingClient): String = js("JSON.stringify(client.updates)")

@Serializable
private data class WebVariant(val code: String, val englishName: String)

@Serializable
private data class WebLanguage(val code: String, val name: String, val englishName: String, val variants: List<WebVariant>)

@Serializable
private data class WebLanguageState(val state: String, val bytes: Long, val fraction: Float) {
    fun toSpellLanguageState(): SpellLanguageState = when (state) {
        "ready" -> SpellLanguageState.Ready
        "downloading" -> SpellLanguageState.Downloading(fraction)
        "failed" -> SpellLanguageState.Failed(bytes)
        else -> SpellLanguageState.NotDownloaded(bytes)
    }
}

@Serializable
private data class WebLanguageUpdate(val version: String, val bytes: Long, val fraction: Float?, val hasFailed: Boolean)

private val engineJson = Json { ignoreUnknownKeys = true }

/**
 * The web's engine (docs/spellcheck.md "Web"): nlprule as WebAssembly in a worker, with the server's language files.
 *
 * Which languages the server has is only known after reading its small manifest, so [languages] is empty at first and
 * is filled together with [states], which emits then: read [languages] again on every emission. A server without
 * spelling files leaves both empty.
 */
private class WebSpellEngine : SpellEngine {
    private val mutableStates = MutableStateFlow<Map<String, SpellLanguageState>>(emptyMap())
    override val states: StateFlow<Map<String, SpellLanguageState>> = mutableStates.asStateFlow()

    private val mutableUpdates = MutableStateFlow<Map<String, SpellLanguageUpdate>>(emptyMap())
    override val updates: StateFlow<Map<String, SpellLanguageUpdate>> = mutableUpdates.asStateFlow()

    override val downloadsLanguages: Boolean get() = true

    private var storedSizes: Map<String, Long> = emptyMap()

    override var languages: List<SpellLanguage> = emptyList()
        private set

    private var languagesText = "[]"

    // The client calls back later at the earliest, never from its constructor.
    private val client: SpellingClient = SpellingClient(::readChanges)

    private fun readChanges() {
        val text = languagesJson(client)
        if (text != languagesText) {
            languagesText = text
            languages = engineJson.decodeFromString<List<WebLanguage>>(text).map { language ->
                val variants = language.variants.map { SpellVariant(it.code, it.englishName) }
                SpellLanguage(language.code, language.name, language.englishName, variants)
            }
        }
        val webStates = engineJson.decodeFromString<Map<String, WebLanguageState>>(statesJson(client))
        storedSizes = webStates.filterValues { it.state == "ready" }.mapValues { (_, state) -> state.bytes }
        mutableUpdates.value = engineJson.decodeFromString<Map<String, WebLanguageUpdate>>(updatesJson(client))
            .mapValues { (_, update) -> SpellLanguageUpdate(update.version, update.bytes, update.fraction, update.hasFailed) }
        mutableStates.value = webStates.mapValues { (_, state) -> state.toSpellLanguageState() }
    }

    override suspend fun download(code: String): Boolean = client.download(code).await<JsBoolean>().toBoolean()

    override suspend fun update(code: String): Boolean = client.update(code).await<JsBoolean>().toBoolean()

    override suspend fun cancel(code: String) {
        client.cancel(code).await<JsAny?>()
    }

    override fun downloadBytes(codes: Collection<String>): Long = client.downloadBytes(codes.map { it.toJsString() }.toJsArray()).toLong()

    override fun storedBytes(code: String): Long? = storedSizes[code]

    override suspend fun remove(code: String) {
        client.remove(code).await<JsAny?>()
    }

    override suspend fun check(text: String, code: String): List<SpellIssue> {
        if (text.isBlank()) return emptyList()
        return parseSpellIssues(client.check(text, code).await<JsString>().toString())
    }

    override suspend fun detect(text: String, candidates: Set<String>): String? =
        client.detect(text, candidates.map { it.toJsString() }.toJsArray()).await<JsString?>()?.toString()

    override suspend fun release() = client.release()
}

/** Always an engine; without spelling files on the server it has no languages (see [WebSpellEngine]). */
internal actual fun createSpellEngine(): SpellEngine? = WebSpellEngine()
