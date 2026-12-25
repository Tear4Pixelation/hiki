package io.hiki.app.spelling

import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.settings.EditorPreferences
import io.hiki.core.accounts.SpellingAccountData
import io.hiki.core.accounts.SpellingEntry
import io.hiki.core.accounts.SpellingPatch
import io.hiki.core.accounts.SpellingResponse
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Words, rules and languages follow the account (ui-settings.md §8.2a): several devices of one user, and one server. */
@OptIn(ExperimentalCoroutinesApi::class)
class SpellingSyncTest {
    /** The server's rules in short: per entry the latest change wins, and at most [maxWords] words. */
    private class FakeServer(val maxWords: Int = 1_000) {
        private val users = HashMap<String, LinkedHashMap<String, SpellingEntry>>()
        var changes = 0

        fun entriesOf(user: String) = users.getOrPut(user) { LinkedHashMap() }

        fun wordsOf(user: String) = entriesOf(user).values.filter { it.kind == SpellingAccountData.WORD && !it.removed }.map { it.name }.sorted()

        fun apply(user: String, patch: SpellingPatch) {
            changes++
            assertTrue(patch.changes.size <= SpellingAccountData.MAX_CHANGES)
            for (change in patch.changes) {
                assertTrue(SpellingAccountData.isValid(change), "the app sends only what a server keeps")
                val previous = entriesOf(user)[change.key]
                if (previous != null && previous.changedAt >= change.changedAt) continue
                if (change.kind == SpellingAccountData.WORD && !change.removed && wordsOf(user).size >= maxWords) continue
                entriesOf(user)[change.key] = change
            }
        }
    }

    /** A device; [signIn] opens a workspace of the given user. */
    private class Device(
        private val test: TestScope,
        private val server: FakeServer,
        val storage: InMemoryKeyValueStorage = InMemoryKeyValueStorage(),
    ) : SpellingRemote {
        var isOnline = true
        var losesAnswers = false
        var beforeAnswer: (suspend () -> Unit)? = null
        var clock = 1_000L
        val entries = SpellingEntries(storage) { clock }
        val preferences = EditorPreferences(storage, entries)
        val dictionary = PersonalDictionary(entries)
        private val sync = SpellingSync(entries, this, test.backgroundScope)

        override suspend fun fetch(accountKey: String): SpellingResponse? = answer(accountKey)

        override suspend fun change(accountKey: String, patch: SpellingPatch): SpellingResponse? {
            if (isOnline) server.apply(accountKey, patch)
            return answer(accountKey)
        }

        private suspend fun answer(user: String): SpellingResponse? {
            if (!isOnline || losesAnswers) return null
            return SpellingResponse(server.entriesOf(user).values.toList()).also { beforeAnswer?.invoke() }
        }

        fun signIn(user: String? = "jan") {
            preferences.useAccount(user?.let { "server:$it" })
            sync.useAccount(user?.let { "server:$it" }, user)
            test.runCurrent()
        }

        val words get() = dictionary.entries.value.words
        val rules get() = dictionary.entries.value.disabledRules.map { it.rule }
        val settings get() = preferences.settings.value
    }

    @Test
    fun wordsAddedOnTwoDevicesWhileOfflineAreAllKept() = runTest {
        val server = FakeServer()
        val laptop = Device(this, server).also { it.signIn() }
        val phone = Device(this, server).also { it.signIn() }
        laptop.isOnline = false
        phone.isOnline = false
        laptop.dictionary.addWord("Hiki")
        laptop.dictionary.turnOffRule("COMMA", "Missing comma")
        phone.dictionary.addWord("Ontic")
        phone.dictionary.turnOffRule("REPEATED", "Repeated word")
        runCurrent()
        assertEquals(listOf("Hiki"), laptop.words, "at once, without the server")
        assertEquals(0, server.changes)

        for (device in listOf(laptop, phone, laptop)) {
            device.isOnline = true
            device.signIn()
        }
        for (device in listOf(laptop, phone)) {
            assertEquals(listOf("Hiki", "Ontic"), device.words)
            assertEquals(setOf("COMMA", "REPEATED"), device.rules.toSet())
        }
        assertEquals("Missing comma", phone.dictionary.entries.value.disabledRules.first { it.rule == "COMMA" }.message)
    }

    @Test
    fun aRemovedWordDoesNotComeBack() = runTest {
        val server = FakeServer()
        val laptop = Device(this, server).also { it.signIn() }
        val phone = Device(this, server)
        // The server takes the word, but its answer is lost: the laptop will send it again.
        laptop.losesAnswers = true
        laptop.dictionary.addWord("tpyo")
        runCurrent()
        phone.signIn()
        phone.dictionary.removeWord("tpyo")
        runCurrent()
        laptop.losesAnswers = false
        laptop.signIn()
        assertEquals(emptyList(), laptop.words)
        assertEquals(emptyList(), server.wordsOf("jan"))

        // A device that had it from before its first sync doesn't bring it back either.
        val former = InMemoryKeyValueStorage(mapOf("account/server:jan/spelling.dictionary" to """{"words":["tpyo","Hiki"]}"""))
        assertEquals(listOf("Hiki"), Device(this, server, former).also { it.signIn() }.words)

        // Added again on purpose, it is back, although this device's clock is behind.
        laptop.clock = 5
        laptop.dictionary.addWord("tpyo")
        runCurrent()
        phone.signIn()
        assertEquals(listOf("Hiki", "tpyo"), phone.words)
    }

    @Test
    fun theLaterOfAddingAndRemovingWinsWhateverArrivesFirst() = runTest {
        for (isAddedLater in listOf(true, false)) for (isLaptopFirst in listOf(true, false)) {
            val server = FakeServer()
            val laptop = Device(this, server).also { it.signIn() }
            laptop.dictionary.addWord("Hiki")
            laptop.dictionary.turnOffRule("COMMA", "Missing comma")
            runCurrent()
            val phone = Device(this, server).also { it.signIn() }
            laptop.isOnline = false
            phone.isOnline = false
            laptop.clock = 2_000
            laptop.dictionary.removeWord("Hiki")
            laptop.dictionary.turnOnRule("COMMA")
            phone.clock = if (isAddedLater) 3_000 else 1_500
            phone.dictionary.removeWord("Hiki")
            phone.dictionary.addWord("Hiki")
            phone.dictionary.turnOnRule("COMMA")
            phone.dictionary.turnOffRule("COMMA", "Missing comma")
            val order = if (isLaptopFirst) listOf(laptop, phone, laptop) else listOf(phone, laptop, phone)
            for (device in order) {
                device.isOnline = true
                device.signIn()
            }
            for (device in listOf(laptop, phone)) {
                assertEquals(if (isAddedLater) listOf("Hiki") else emptyList(), device.words)
                assertEquals(if (isAddedLater) listOf("COMMA") else emptyList(), device.rules)
            }
        }
    }

    @Test
    fun offlineChangesSurviveARestart() = runTest {
        val server = FakeServer()
        val storage = InMemoryKeyValueStorage()
        val laptop = Device(this, server, storage)
        laptop.isOnline = false
        laptop.signIn()
        laptop.dictionary.addWord("Hiki")
        runCurrent()
        assertEquals(emptyList(), server.wordsOf("jan"))
        val restarted = Device(this, server, storage)
        restarted.signIn()
        assertEquals(listOf("Hiki"), server.wordsOf("jan"))
        val changes = server.changes
        restarted.signIn()
        assertEquals(changes, server.changes, "nothing left to send")
    }

    @Test
    fun aChangeMadeWhileTheServerAnswersIsKeptAndSent() = runTest {
        val server = FakeServer()
        val laptop = Device(this, server).also { it.signIn() }
        val answer = CompletableDeferred<Unit>()
        laptop.beforeAnswer = { answer.await() }
        laptop.dictionary.addWord("one")
        runCurrent()
        laptop.dictionary.addWord("two")
        laptop.dictionary.removeWord("one")
        laptop.beforeAnswer = null
        answer.complete(Unit)
        runCurrent()
        assertEquals(listOf("two"), laptop.words)
        assertEquals(listOf("two"), server.wordsOf("jan"))
    }

    @Test
    fun theFirstSyncUploadsWhatTheDeviceHadAndTakesTheRest() = runTest {
        val server = FakeServer()
        Device(this, server).also { it.signIn() }.dictionary.addWord("Ontic")
        runCurrent()
        val storage = InMemoryKeyValueStorage(
            mapOf(
                "account/server:jan/spelling.dictionary" to """{"words":["Hiki"],"disabledRules":[{"rule":"COMMA","message":"Missing comma"}]}""",
                "account/server:jan/editor.spellLanguages" to "de,en",
                "account/server:jan/editor.removedSpellLanguages" to "fr",
                "account/server:jan/editor.spellVariants" to "en:en-GB",
                "account/server:jan/editor.detectSpellLanguages" to "false",
            ),
        )
        val laptop = Device(this, server, storage)
        laptop.isOnline = false
        laptop.signIn()
        assertEquals(listOf("Hiki"), laptop.words)
        laptop.isOnline = true
        laptop.signIn()
        assertEquals(listOf("Hiki", "Ontic"), laptop.words)
        assertNull(storage.read("account/server:jan/spelling.dictionary"), "kept only once")

        val phone = Device(this, server).also { it.signIn() }
        assertEquals(listOf("Hiki", "Ontic"), phone.words)
        assertEquals(listOf("COMMA"), phone.rules)
        assertEquals(listOf("de", "en"), phone.settings.spellLanguages)
        assertEquals(setOf("fr"), phone.settings.removedSpellLanguages)
        assertEquals(mapOf("en" to "en-GB"), phone.settings.spellVariants)
        assertEquals(false, phone.settings.detectSpellLanguages)
    }

    @Test
    fun languagesOfTwoDevicesComeTogetherAndARemovedOneStaysRemoved() = runTest {
        val server = FakeServer()
        val laptop = Device(this, server).also { it.signIn() }
        val phone = Device(this, server).also { it.signIn() }
        laptop.isOnline = false
        phone.isOnline = false
        laptop.entries.removeLanguage("en", shown = listOf("de", "en"))
        laptop.entries.addLanguage("fr", shown = listOf("de"))
        laptop.entries.removeLanguage("fr", shown = listOf("de", "fr"))
        // Later, but English is only the phone's own language, and French was only found on a page.
        phone.clock = 9_000
        phone.entries.addLanguage("nl", shown = listOf("en", "de"))
        phone.entries.addLanguage("fr", shown = listOf("en", "de", "nl"), isAutomatic = true)
        assertEquals(listOf("en", "de", "nl", "fr"), phone.settings.spellLanguages)
        for (device in listOf(phone, laptop, phone)) {
            device.isOnline = true
            device.signIn()
        }
        for (device in listOf(laptop, phone)) {
            assertEquals(setOf("de", "nl"), device.settings.spellLanguages?.toSet())
            assertEquals(setOf("en", "fr"), device.settings.removedSpellLanguages)
        }
        assertEquals(laptop.settings.spellLanguages, phone.settings.spellLanguages, "the same order")
        phone.entries.addLanguage("en", shown = listOf("de", "nl"))
        runCurrent()
        laptop.signIn()
        assertEquals("en", laptop.settings.spellLanguages?.last(), "chosen again")
    }

    @Test
    fun aLanguageFromAnotherDeviceIsAskedAboutAndNotDownloaded() = runTest {
        val server = FakeServer()
        Device(this, server).also { it.signIn() }.entries.addLanguage("fr", shown = listOf("de"))
        runCurrent()
        val browser = Device(this, server)
        val engine = FakeSpellEngine(notDownloaded = setOf("fr"))
        val languages = SpellLanguages(engine, browser.preferences, browser.storage, backgroundScope, listOf("de"))
        SpellChecking(engine, browser.preferences, browser.storage, backgroundScope, languages = languages)
        languages.userTyped()
        runCurrent()
        assertNull(languages.question.value)
        browser.signIn()
        assertEquals(listOf("de", "fr"), languages.mine.value)
        assertEquals(SpellQuestionKind.Mine to listOf("fr"), languages.question.value?.let { question -> question.kind to question.languages.map { it.code } })
        assertTrue(engine.states.value["fr"] is SpellLanguageState.NotDownloaded)
        assertNull(languages.transfer.value)
    }

    @Test
    fun anOlderServerChangesNothing() = runTest {
        val server = FakeServer()
        val storage = InMemoryKeyValueStorage(mapOf("account/server:jan/spelling.dictionary" to """{"words":["Hiki"]}"""))
        // An unknown address is no answer, like being offline (AccountBackend.spellingRemote).
        val laptop = Device(this, server, storage).also { it.isOnline = false }
        laptop.signIn()
        laptop.dictionary.addWord("Ontic")
        laptop.dictionary.removeWord("Hiki")
        runCurrent()
        assertEquals(listOf("Ontic"), laptop.words)
        laptop.isOnline = true
        laptop.signIn()
        assertEquals(listOf("Ontic"), laptop.words)
        assertEquals(listOf("Ontic"), server.wordsOf("jan"), "sent once the server knows it")
    }

    @Test
    fun whatALaterVersionAddsIsIgnored() = runTest {
        val server = FakeServer()
        server.entriesOf("jan")["phrase/a b"] = SpellingEntry("phrase", "a b", changedAt = 5)
        server.entriesOf("jan")["word/Hiki"] = SpellingEntry(SpellingAccountData.WORD, "Hiki", changedAt = 5)
        assertEquals(listOf("Hiki"), Device(this, server).also { it.signIn() }.words)
    }

    @Test
    fun wordsBeyondTheLimitsStayOnTheDevice() = runTest {
        val server = FakeServer(maxWords = 2)
        val laptop = Device(this, server).also { it.signIn() }
        val long = "x".repeat(SpellingAccountData.MAX_WORD_LENGTH + 1)
        for (word in listOf("a", "b", "c", long)) {
            laptop.clock++
            laptop.dictionary.addWord(word)
            runCurrent()
        }
        assertEquals(listOf("a", "b", "c", long), laptop.words)
        assertEquals(listOf("a", "b"), server.wordsOf("jan"))
        laptop.signIn()
        assertEquals(listOf("a", "b", "c", long), laptop.words, "still there after another sync")
        laptop.dictionary.turnOffRule("COMMA", "One\n" + "x".repeat(2 * SpellingAccountData.MAX_MESSAGE_LENGTH))
        laptop.dictionary.removeWord("a")
        laptop.dictionary.removeWord(long)
        runCurrent()
        assertEquals(listOf("b", "c"), laptop.words)
        assertEquals(listOf("b", "c"), server.wordsOf("jan"), "there is room again")
        assertEquals(listOf("COMMA"), Device(this, server).also { it.signIn() }.rules)
    }

    @Test
    fun aLongDictionaryIsSentInPartsAndOnlyAsFarAsItFits() = runTest {
        val limit = SpellingAccountData.MAX_ENTRIES.getValue(SpellingAccountData.WORD)
        val server = FakeServer(maxWords = 2 * limit)
        val words = List(limit + 50) { i -> "word" + (10_000 + i) }
        val stored = words.joinToString(",", "{\"words\":[", "]}") { "\"" + it + "\"" }
        val laptop = Device(this, server, InMemoryKeyValueStorage(mapOf("account/server:jan/spelling.dictionary" to stored)))
        laptop.signIn()
        assertEquals(limit, server.wordsOf("jan").size)
        assertEquals(words, laptop.words)
        assertEquals(limit / SpellingAccountData.MAX_CHANGES, server.changes)
        laptop.signIn()
        assertEquals(limit / SpellingAccountData.MAX_CHANGES, server.changes, "a full server isn't asked again")
    }

    @Test
    fun accountsAndLocalUseAreKeptApart() = runTest {
        val server = FakeServer()
        val laptop = Device(this, server)
        laptop.dictionary.addWord("local")
        laptop.dictionary.addWord("gone")
        laptop.dictionary.removeWord("gone")
        runCurrent()
        laptop.signIn("jan")
        assertEquals(emptyList(), laptop.words)
        laptop.isOnline = false
        laptop.dictionary.addWord("jans")
        laptop.entries.setDetect(false)
        laptop.signIn("mira")
        assertEquals(emptyList(), laptop.words)
        assertEquals(true, laptop.settings.detectSpellLanguages)
        laptop.isOnline = true
        laptop.dictionary.addWord("miras")
        runCurrent()
        assertEquals(listOf("miras"), server.wordsOf("mira"))
        assertEquals(emptyList(), server.wordsOf("jan"), "Jan's word waits for Jan")
        laptop.signIn(null)
        assertEquals(listOf("local"), laptop.words)
        val changes = server.changes
        laptop.dictionary.addWord("local too")
        runCurrent()
        assertEquals(changes, server.changes, "without an account nothing is sent")
        laptop.signIn("jan")
        assertEquals(listOf("jans"), server.wordsOf("jan"))
        assertEquals(listOf("jans"), laptop.words)
    }

    @Test
    fun anAnswerForTheFormerAccountDoesNotShowInTheNextOne() = runTest {
        val server = FakeServer()
        server.entriesOf("jan")["word/Hiki"] = SpellingEntry(SpellingAccountData.WORD, "Hiki", changedAt = 5)
        val laptop = Device(this, server)
        val answer = CompletableDeferred<Unit>()
        laptop.beforeAnswer = { answer.await() }
        laptop.signIn("jan")
        laptop.signIn("mira")
        laptop.beforeAnswer = null
        answer.complete(Unit)
        runCurrent()
        assertEquals(emptyList(), laptop.words)
        laptop.isOnline = false
        laptop.signIn("jan")
        assertEquals(listOf("Hiki"), laptop.words, "kept for Jan")
    }
}
