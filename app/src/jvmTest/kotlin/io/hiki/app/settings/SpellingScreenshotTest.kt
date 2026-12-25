package io.hiki.app.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Density
import io.hiki.app.properties.LocalReducedMotion
import io.hiki.app.spelling.FakeSpellEngine
import io.hiki.app.spelling.SpellLanguageAnswer
import io.hiki.app.spelling.SpellLanguageState
import io.hiki.app.spelling.SpellLanguageUpdate
import io.hiki.app.spelling.spellDownloadSnackbar
import io.hiki.app.theme.HikiTheme
import io.hiki.app.ui.TrackInputModality
import io.hiki.app.ui.snackbar.HikiSnackbarHost
import org.jetbrains.skia.EncodedImageFormat
import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/** Settings → Spelling and the download question into build/spelling-screenshots/, light and dark, desktop and phone. */
class SpellingScreenshotTest {
    private val outputDirectory = File("build/spelling-screenshots").also { it.mkdirs() }

    @Test
    fun theWebsPage() = everywhere("page-web", height = 1000) { webFixture() }

    @Test
    fun theWebsStates() = everywhere("page-web-states", height = 1100) {
        val engine = FakeSpellEngine(languages = SpellingFixture.MANY, notDownloaded = setOf("ar", "ast", "be", "br", "ca", "da", "nl", "fr"))
        SpellingFixture(engine, locales = listOf("en-GB", "de", "fr", "nl", "ca")).also { fixture ->
            engine.setUpdate("en", SpellLanguageUpdate("2", 4_400_000))
            engine.setState("fr", SpellLanguageState.Downloading(0.45f))
            engine.setState("nl", SpellLanguageState.Failed(6_500_000))
            engine.setState("ca", SpellLanguageState.NotDownloaded(4_200_000))
            fixture.checking.dictionary.addWord("Hiki")
            fixture.checking.dictionary.addWord("Ontic")
            fixture.checking.dictionary.turnOffRule("REPEATED", "Possible typo: you repeated a word")
        }
    }

    @Test
    fun theAppsPage() = everywhere("page-app", height = 900) {
        SpellingFixture(FakeSpellEngine(languages = SpellingFixture.MANY)).also { it.checking.dictionary.addWord("Hiki") }
    }

    @Test
    fun withoutALanguage() = everywhere("page-empty", height = 800) { SpellingFixture(FakeSpellEngine(languages = SpellingFixture.MANY), locales = listOf("ja")) }

    @Test
    fun theRowInEditing() = everywhere("editing", height = 900) { SpellingFixture(FakeSpellEngine(), destination = SettingsDestination.Editing) }

    @Test
    fun theAddLanguageDialog() {
        for (dark in listOf(false, true)) for ((device, width, height) in DEVICES) {
            render("add-language-$device-${theme(dark)}", width, height, dark) {
                val fixture = remember { webFixture() }
                fixture.Provide {
                    AddLanguageDialog(SpellingFixture.MANY, sizeOf = { if (it.code == "en") "3.8 MB" else "0.9 MB" }, onAdd = {}, onDismiss = {})
                }
            }
        }
    }

    @Test
    fun theSnackbars() {
        val states = mapOf<String, (SpellingFixture) -> Unit>(
            "question" to {},
            "downloading" to { fixture ->
                fixture.languages.answer(SpellLanguageAnswer.Download)
                fixture.engine.setState("en", SpellLanguageState.Downloading(0.8f))
            },
            "failed" to { fixture ->
                fixture.languages.answer(SpellLanguageAnswer.Download)
                fixture.engine.finish("en", isInstalled = false)
                fixture.engine.finish("de", isInstalled = false)
            },
        )
        for (dark in listOf(false, true)) for ((device, width) in listOf("desktop" to 720, "phone" to 360)) {
            for ((name, change) in states) {
                snackbar("snackbar-$name-$device-${theme(dark)}", width, dark) { webFixture().also { it.languages.userTyped() }.also(change) }
            }
            snackbar("snackbar-update-$device-${theme(dark)}", width, dark) {
                SpellingFixture(FakeSpellEngine(downloadsLanguages = true)).also { it.engine.offerUpdate("de") }.also { it.languages.userTyped() }
            }
            snackbar("snackbar-found-$device-${theme(dark)}", width, dark) {
                SpellingFixture(FakeSpellEngine(notDownloaded = setOf("fr"))).also { it.languages.pageWrittenIn("page", listOf("fr")) }.also { it.languages.userTyped() }
            }
        }
    }

    private fun webFixture(): SpellingFixture {
        val engine = FakeSpellEngine(languages = SpellingFixture.MANY, notDownloaded = SpellingFixture.MANY.map { it.code }.toSet())
        return SpellingFixture(engine).also { fixture ->
            engine.setState("en", SpellLanguageState.NotDownloaded(3_800_000))
            engine.setState("de", SpellLanguageState.NotDownloaded(5_600_000))
            fixture.checking.dictionary.addWord("Hiki")
            fixture.checking.dictionary.addWord("Ontic")
        }
    }

    private fun everywhere(name: String, height: Int, fixture: () -> SpellingFixture) {
        for (dark in listOf(false, true)) for ((device, width) in listOf("desktop" to 1280, "phone" to 412)) {
            render("$name-$device-${theme(dark)}", width, height, dark) {
                val shown = remember { fixture() }
                shown.Provide { SettingsOverApp(shown.host, backend = null) }
            }
        }
    }

    private fun snackbar(name: String, width: Int, dark: Boolean, fixture: () -> SpellingFixture) = render(name, width, 160, dark) {
        val shown = remember { fixture() }
        val hostState = remember { SnackbarHostState() }
        shown.Provide {
            Box(Modifier.fillMaxSize()) {
                HikiSnackbarHost(hostState, Modifier.align(Alignment.BottomCenter), standing = spellDownloadSnackbar(compact = width < 600))
            }
        }
    }

    private fun theme(dark: Boolean) = if (dark) "dark" else "light"

    private fun render(name: String, widthDp: Int, heightDp: Int, dark: Boolean, content: @Composable () -> Unit) {
        val scale = 1.5f
        val scene = ImageComposeScene(width = (widthDp * scale).toInt(), height = (heightDp * scale).toInt(), density = Density(scale)) {
            HikiTheme(darkTheme = dark) {
                CompositionLocalProvider(LocalReducedMotion provides true) {
                    TrackInputModality { Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface)) { content() } }
                }
            }
        }
        try {
            for (frame in 0 until 24) {
                scene.render(frame * 50_000_000L).close()
                Thread.sleep(20)
            }
            val image = scene.render(24 * 50_000_000L)
            val data = image.encodeToData(EncodedImageFormat.PNG)!!
            val file = File(outputDirectory, "$name.png")
            file.writeBytes(data.bytes)
            data.close()
            image.close()
            assertTrue(file.length() > 0)
        } finally {
            scene.close()
        }
    }

    private companion object {
        val DEVICES = listOf(Triple("desktop", 1280, 800), Triple("phone", 412, 800))
    }
}
