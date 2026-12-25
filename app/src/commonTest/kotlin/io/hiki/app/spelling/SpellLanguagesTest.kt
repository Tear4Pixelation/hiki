package io.hiki.app.spelling

import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.settings.EditorPreferences
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The question, its download, the updates and the user's list. */
@OptIn(ExperimentalCoroutinesApi::class)
class SpellLanguagesTest {
    private class Device(
        private val scope: TestScope,
        val engine: FakeSpellEngine,
        locales: List<String>,
        storage: InMemoryKeyValueStorage = InMemoryKeyValueStorage(),
    ) {
        val preferences = EditorPreferences(storage)
        val languages = SpellLanguages(engine, preferences, storage, scope.backgroundScope, locales)

        init {
            SpellChecking(engine, preferences, storage, scope.backgroundScope, languages = languages)
            settle()
        }

        fun settle() {
            scope.advanceTimeBy(1_000)
            scope.runCurrent()
        }

        val asked: Pair<SpellQuestionKind, List<String>>?
            get() = languages.question.value?.let { question -> question.kind to question.languages.map { it.code } }
    }

    private val storage = InMemoryKeyValueStorage()

    private fun TestScope.device(vararg locales: String = arrayOf("en-GB", "de"), engine: FakeSpellEngine = FakeSpellEngine(notDownloaded = setOf("en", "fr", "de"))) =
        Device(this, engine, locales.toList(), storage)

    // region The question

    @Test
    fun oneQuestionAtTheFirstTypingForAllOfTheUsersLanguages() = runTest {
        val device = device()
        assertNull(device.asked, "nobody who only reads is asked")
        device.languages.userTyped()
        assertEquals(SpellQuestionKind.Mine to listOf("en", "de"), device.asked)
        assertEquals(1_800, device.languages.question.value?.downloadBytes, "the engine counts once")
    }

    @Test
    fun onlyTheMissingLanguagesAreAskedAbout() = runTest {
        val device = device(engine = FakeSpellEngine(notDownloaded = setOf("de")))
        device.languages.userTyped()
        assertEquals(SpellQuestionKind.Mine to listOf("de"), device.asked)
    }

    @Test
    fun notNowIsTheAnswerForThisDevice() = runTest {
        val device = device()
        device.languages.userTyped()
        device.languages.answer(SpellLanguageAnswer.NotNow)
        assertNull(device.asked)
        assertEquals(listOf("en", "de"), device.languages.mine.value)
        assertEquals(emptyList(), device.engine.downloads)
        val nextSession = device()
        nextSession.languages.userTyped()
        assertNull(nextSession.asked)
    }

    @Test
    fun ignoringTheQuestionIsAnAnswerToo() = runTest {
        val device = device()
        device.languages.userTyped()
        val unseen = device()
        unseen.languages.userTyped()
        assertNotNull(unseen.asked, "never on the screen: asked again")
        unseen.languages.questionShown()
        assertNotNull(unseen.asked, "it stays until it is answered")
        val nextSession = device()
        nextSession.languages.userTyped()
        assertNull(nextSession.asked)
        // One more language: only that one.
        val withFrench = device("en-GB", "fr", "de")
        withFrench.languages.userTyped()
        assertEquals(SpellQuestionKind.Mine to listOf("fr"), withFrench.asked)
    }

    @Test
    fun aFoundLanguageIsAskedAboutAfterTheUsersOwn() = runTest {
        val device = device("de")
        device.languages.pageWrittenIn("page", listOf("fr"))
        device.languages.userTyped()
        assertEquals(SpellQuestionKind.Mine to listOf("de"), device.asked)
        device.languages.answer(SpellLanguageAnswer.Download)
        assertNull(device.asked, "not beside the download")
        device.settle()
        assertEquals(SpellQuestionKind.Found to listOf("fr"), device.asked)
        device.languages.questionShown()
        device.languages.answer(SpellLanguageAnswer.Download)
        device.settle()
        assertEquals(listOf("de", "fr"), device.languages.mine.value)
        assertNull(device.asked)
        assertNull(device.languages.transfer.value)
    }

    @Test
    fun withoutCheckingOrDetectionNothingIsAsked() = runTest {
        val device = device("de")
        device.preferences.setSpellCheck(false)
        device.preferences.setGrammarCheck(false)
        device.languages.userTyped()
        assertNull(device.asked)
        device.preferences.setGrammarCheck(true)
        device.settle()
        assertEquals(SpellQuestionKind.Mine to listOf("de"), device.asked)
        device.languages.answer(SpellLanguageAnswer.NotNow)
        device.preferences.setDetectSpellLanguages(false)
        device.languages.pageWrittenIn("page", listOf("fr"))
        assertNull(device.asked)
    }

    @Test
    fun whatIsDownloadedOrRemovedInSettingsIsNotAskedAbout() = runTest {
        val device = device("en", "de", "fr")
        device.languages.userTyped()
        device.languages.questionShown()
        device.languages.download("en")
        device.languages.remove("fr")
        device.settle()
        assertEquals(SpellQuestionKind.Mine to listOf("de"), device.asked)
        assertNull(device.languages.transfer.value, "Settings shows its own progress")
        device.languages.download("de")
        device.settle()
        assertNull(device.asked)
    }

    @Test
    fun theAppsNeverAsk() = runTest {
        val device = device(engine = FakeSpellEngine())
        device.languages.userTyped()
        device.languages.pageWrittenIn("page", listOf("fr"))
        assertNull(device.asked)
        assertEquals(listOf("en", "de", "fr"), device.preferences.settings.value.spellLanguages)
    }

    // endregion

    // region The question's download

    @Test
    fun theProgressIsThatOfAllLanguagesTogether() = runTest {
        val device = device()
        device.engine.holdsDownloads = true
        device.languages.userTyped()
        device.languages.answer(SpellLanguageAnswer.Download)
        device.settle()
        assertEquals(listOf("en", "de"), device.engine.downloads)
        device.engine.setState("en", SpellLanguageState.Downloading(0.5f))
        device.settle()
        assertEquals(500f / 1_800, device.languages.transfer.value!!.fraction, 0.001f)
        device.engine.finish("en")
        device.settle()
        assertEquals(1_000f / 1_800, device.languages.transfer.value!!.fraction, 0.001f)
        device.engine.finish("de")
        device.settle()
        assertNull(device.languages.transfer.value)
    }

    @Test
    fun cancelStopsWhatIsRunningAndIsNotAskedAgain() = runTest {
        val device = device()
        device.engine.holdsDownloads = true
        device.languages.userTyped()
        device.languages.answer(SpellLanguageAnswer.Download)
        device.settle()
        device.engine.finish("en")
        device.settle()
        device.languages.cancelTransfer()
        assertNull(device.languages.transfer.value)
        device.settle()
        assertTrue("de" in device.engine.cancelled)
        assertEquals(SpellLanguageState.Ready, device.engine.states.value["en"])
        assertTrue(device.engine.states.value["de"] is SpellLanguageState.NotDownloaded)
        assertNull(device.asked)
    }

    @Test
    fun afterAFailureOnlyTheFailedLanguagesAreTriedAgain() = runTest {
        val device = device()
        device.engine.holdsDownloads = true
        device.languages.userTyped()
        device.languages.answer(SpellLanguageAnswer.Download)
        device.settle()
        device.engine.finish("en")
        device.engine.finish("de", isInstalled = false)
        device.settle()
        val failed = device.languages.transfer.value!!
        assertTrue(failed.hasFailed)
        assertEquals(listOf("de"), failed.languages.map { it.code })
        device.languages.retryTransfer()
        device.settle()
        assertEquals(listOf("en", "de", "de"), device.engine.downloads)
        assertFalse(device.languages.transfer.value!!.hasFailed)
        device.engine.finish("de", isInstalled = false)
        device.settle()
        device.languages.dismissTransfer()
        assertNull(device.languages.transfer.value)
        assertNull(device.asked, "Later: not asked again")
    }

    @Test
    fun aFailureGoesWhenSettingsRepairsIt() = runTest {
        val device = device("de")
        device.engine.holdsDownloads = true
        device.languages.userTyped()
        device.languages.answer(SpellLanguageAnswer.Download)
        device.settle()
        device.engine.finish("de", isInstalled = false)
        device.settle()
        assertNotNull(device.languages.transfer.value)
        device.languages.remove("de")
        device.settle()
        assertNull(device.languages.transfer.value)
    }

    // endregion

    // region Updates

    @Test
    fun anUpdateIsAskedAboutOncePerVersionAndNeverStartsByItself() = runTest {
        val engine = FakeSpellEngine(downloadsLanguages = true)
        engine.offerUpdate("de", "2")
        val device = device("de", engine = engine)
        assertNull(device.asked)
        device.languages.userTyped()
        assertEquals(SpellQuestionKind.Update to listOf("de"), device.asked)
        assertEquals(700, device.languages.question.value?.downloadBytes)
        device.languages.questionShown()
        device.languages.answer(SpellLanguageAnswer.NotNow)
        assertNull(device.asked)
        val nextSession = device("de", engine = engine)
        nextSession.languages.userTyped()
        assertNull(nextSession.asked)
        engine.offerUpdate("de", "3")
        nextSession.settle()
        assertEquals(SpellQuestionKind.Update to listOf("de"), nextSession.asked)
        assertEquals(emptyList(), engine.updated)
        nextSession.languages.answer(SpellLanguageAnswer.Download)
        nextSession.settle()
        assertEquals(listOf("de"), engine.updated)
        assertEquals(emptyList(), engine.downloads)
        assertNull(nextSession.asked)
    }

    @Test
    fun aLanguageWhichIsNotTheUsersIsNotUpdated() = runTest {
        val engine = FakeSpellEngine(downloadsLanguages = true)
        engine.offerUpdate("fr")
        val device = device("de", engine = engine)
        device.languages.userTyped()
        assertNull(device.asked)
    }

    @Test
    fun aFailedUpdateIsReportedAndTheLanguageStaysReady() = runTest {
        val engine = FakeSpellEngine(downloadsLanguages = true)
        engine.offerUpdate("de")
        engine.holdsDownloads = true
        val device = device("de", engine = engine)
        device.languages.userTyped()
        device.languages.answer(SpellLanguageAnswer.Download)
        device.settle()
        assertEquals(0f, device.languages.transfer.value?.fraction)
        engine.finish("de", isInstalled = false)
        device.settle()
        assertEquals(true, device.languages.transfer.value?.hasFailed)
        assertEquals(SpellLanguageState.Ready, engine.states.value["de"])
    }

    // endregion

    // region The user's list

    @Test
    fun languagesWhichArriveLaterFillTheList() = runTest {
        val all = FakeSpellEngine().languages
        val engine = FakeSpellEngine(languages = emptyList(), downloadsLanguages = true)
        val device = device("de-AT", engine = engine)
        assertEquals(emptyList(), device.languages.mine.value)
        device.languages.userTyped()
        assertNull(device.asked)
        engine.languages = all
        engine.states.value = all.associate { it.code to SpellLanguageState.NotDownloaded(1_000) }
        device.settle()
        assertEquals(listOf("de"), device.languages.mine.value)
        assertEquals(SpellQuestionKind.Mine to listOf("de"), device.asked, "typed before the languages were known")
    }

    @Test
    fun aDeviceWithoutASupportedLanguageStartsEmpty() = runTest {
        val device = device("ja")
        device.languages.userTyped()
        assertEquals(emptyList(), device.languages.mine.value)
        assertNull(device.asked)
        device.languages.add("fr")
        device.settle()
        assertEquals(listOf("fr"), device.languages.mine.value)
    }

    @Test
    fun theLastLanguageCanBeRemovedWithItsFiles() = runTest {
        val device = device("de", engine = FakeSpellEngine(downloadsLanguages = true))
        device.languages.remove("de")
        device.settle()
        assertEquals(emptyList(), device.languages.mine.value)
        assertEquals(listOf("de"), device.engine.removed)
        assertEquals(emptyList(), device().languages.mine.value, "it stays empty")
    }

    @Test
    fun aLanguageThisEngineDoesNotHaveStaysInTheList() = runTest {
        val device = device("de")
        device.preferences.spelling.addLanguage("de", shown = listOf("xx"))
        device.languages.add("fr")
        assertEquals(listOf("xx", "de", "fr"), device.preferences.settings.value.spellLanguages)
        device.languages.remove("de")
        assertEquals(listOf("xx", "fr"), device.preferences.settings.value.spellLanguages)
    }

    // endregion
}
