package io.hiki.app.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.spelling.FakeSpellEngine
import io.hiki.app.spelling.LocalSpellChecking
import io.hiki.app.spelling.SpellChecking
import io.hiki.app.spelling.SpellEngine
import io.hiki.app.spelling.SpellLanguage
import io.hiki.app.spelling.SpellLanguages
import io.hiki.app.spelling.SpellVariant
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

/** Settings and a spelling checker around [engine]; everything runs at once, on the calling thread. */
internal class SpellingFixture(
    val engine: FakeSpellEngine = FakeSpellEngine(notDownloaded = setOf("en", "fr", "de")),
    locales: List<String> = listOf("en-GB", "de"),
    destination: SettingsDestination = SettingsDestination.Spelling,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val storage = InMemoryKeyValueStorage()
    val host = testSettingsHost(destination)
    val preferences = host.preferences.editor
    private val sized: SpellEngine = SizedEngine(engine)
    val languages = SpellLanguages(sized, preferences, storage, scope, locales)
    val checking = SpellChecking(sized, preferences, storage, scope, languages = languages)

    init {
        engine.holdsDownloads = true
    }

    @Composable
    fun Provide(content: @Composable () -> Unit) = CompositionLocalProvider(LocalSpellChecking provides checking, content = content)

    /** The sizes of real languages: 3.8 MB each, 0.9 MB of which is the engine. */
    private class SizedEngine(private val fake: FakeSpellEngine) : SpellEngine by fake {
        override fun downloadBytes(codes: Collection<String>) = fake.downloadBytes(codes) * 3_800
        override fun storedBytes(code: String) = fake.storedBytes(code)?.let { it * 3_800 }
    }

    companion object {
        val MANY = listOf(
            SpellLanguage("ar", "العربية", "Arabic"), SpellLanguage("ast", "Asturianu", "Asturian"), SpellLanguage("be", "Беларуская", "Belarusian"),
            SpellLanguage("br", "Brezhoneg", "Breton"), SpellLanguage("ca", "Català", "Catalan"), SpellLanguage("da", "Dansk", "Danish"),
            SpellLanguage("nl", "Nederlands", "Dutch"),
            SpellLanguage("en", "English", "English", listOf(SpellVariant("en-US", "American"), SpellVariant("en-GB", "British"))),
            SpellLanguage("fr", "Français", "French"),
            SpellLanguage("de", "Deutsch", "German", listOf(SpellVariant("de-DE", "Germany"), SpellVariant("de-CH", "Switzerland"))),
        )
    }
}
