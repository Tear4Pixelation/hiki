package io.hiki.app.spelling

import io.hiki.app.data.InMemoryKeyValueStorage
import io.hiki.app.settings.EditorPreferences
import io.hiki.app.spelling.FakeSpellEngine.Companion.ENGLISH
import io.hiki.app.spelling.FakeSpellEngine.Companion.FRENCH
import io.hiki.app.spelling.FakeSpellEngine.Companion.GERMAN
import io.hiki.core.find.FindUnitKey
import io.hiki.core.model.BlockId
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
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

@OptIn(ExperimentalCoroutinesApi::class)
class SpellCheckSessionTest {
    private class Page(
        private val scope: TestScope,
        val engine: FakeSpellEngine,
        locales: List<String>,
        val storage: InMemoryKeyValueStorage = InMemoryKeyValueStorage(),
    ) {
        val preferences = EditorPreferences(storage)
        val languages = SpellLanguages(engine, preferences, storage, scope.backgroundScope, locales)
        val checking = SpellChecking(
            engine, preferences, storage, scope.backgroundScope,
            languages = languages, workDispatcher = StandardTestDispatcher(scope.testScheduler),
        )
        var session = checking.openPage()
        private var texts: List<Pair<String, String>> = emptyList()

        fun show(vararg blocks: Pair<String, String>, visible: Set<String>? = null, caret: Pair<String, Int>? = null) {
            texts = blocks.toList()
            session.update(
                texts.map { (id, text) -> SpellBlock(key(id), text) },
                (visible ?: texts.map { it.first }.toSet()).map(::key).toSet(),
                caret?.let { (id, offset) -> SpellCaret(key(id), offset) },
            )
        }

        fun moveCaret(caret: Pair<String, Int>?) = show(*texts.toTypedArray(), caret = caret)

        /** Long enough for the pause after typing and everything after it. */
        fun settle() {
            scope.advanceTimeBy(5_000)
            scope.runCurrent()
        }

        fun words(id: String = "a") = session.issues(key(id)).value.map { it.word }

        fun idOf(key: FindUnitKey) = (key as FindUnitKey.Block).blockId.value

        fun languageOf(text: String) = engine.checked.last { it.first == text }.second
    }

    private fun page(scope: TestScope, vararg locales: String = arrayOf("de"), engine: FakeSpellEngine = FakeSpellEngine()) = Page(scope, engine, locales.toList())

    // region Checking and typing

    @Test
    fun issuesAreRangesInTheRawText() = runTest {
        val page = page(this)
        page.show("a" to "so **wrng** hier")
        page.settle()
        val issue = page.session.issues(key("a")).value.single()
        assertEquals(5 to 9, issue.start to issue.end)
        assertEquals(issue, page.session.issueAt(key("a"), 7))
        assertNull(page.session.issueAt(key("a"), 1))
        assertEquals(listOf("wrong"), issue.replacements)
        val edit = assertNotNull(page.session.correct(key("a"), issue, "wrong"))
        assertEquals("so **wrong** hier", edit.applyTo("so **wrng** hier"))
        page.show("a" to edit.applyTo("so **wrng** hier"))
        assertNull(page.session.correct(key("a"), issue, "wrong"), "the text changed")
    }

    @Test
    fun checkingWaitsForAPauseInTyping() = runTest {
        val page = page(this)
        page.show("a" to "x")
        page.settle()
        page.engine.checked.clear()
        for (text in listOf("xy", "xyz", "xyz w", "xyz wr")) {
            page.show("a" to text, caret = "a" to text.length)
            advanceTimeBy(200)
        }
        assertEquals(emptyList(), page.engine.checked)
        page.settle()
        assertEquals(listOf("xyz wr" to "de"), page.engine.checked)
    }

    @Test
    fun aWordBeingTypedIsNotUnderlinedUntilItEnds() = runTest {
        val page = page(this)
        page.show("a" to "so ")
        page.settle()
        page.show("a" to "so wrng", caret = "a" to 7)
        page.settle()
        assertEquals(emptyList(), page.words())
        page.show("a" to "so wrng ", caret = "a" to 8)
        assertEquals(listOf("wrng"), page.words(), "at once, without another check")
        page.moveCaret("a" to 5)
        assertEquals(listOf("wrng"), page.words(), "only looking at it")
        page.show("a" to "so wrng", caret = "a" to 7)
        assertEquals(emptyList(), page.words())
        page.moveCaret("a" to 1)
        assertEquals(listOf("wrng"), page.words(), "the caret left")
    }

    @Test
    fun typingRightBeforeAWordDoesNotHideIt() = runTest {
        val page = page(this)
        page.show("a" to "wrng")
        page.settle()
        page.show("a" to "so wrng", caret = "a" to 3)
        assertEquals(listOf("wrng"), page.words())
    }

    @Test
    fun issuesMoveAtOnceInsteadOfFlickering() = runTest {
        val page = page(this)
        page.show("a" to "so wrng")
        page.settle()
        page.show("a" to "also so wrng", caret = "a" to 5)
        assertEquals(8, page.session.issues(key("a")).value.single().start)
        page.settle()
        assertEquals(8, page.session.issues(key("a")).value.single().start)
    }

    @Test
    fun visibleBlocksComeFirst() = runTest {
        val page = page(this)
        page.engine.checkMillis = 10
        page.show("a" to "eins", "b" to "zwei", "c" to "drei", visible = setOf("c"))
        page.settle()
        assertEquals(listOf("drei", "eins", "zwei"), page.engine.checked.map { it.first })
    }

    @Test
    fun scrollingChangesTheOrderWithoutStoppingTheRunningCheck() = runTest {
        val page = page(this)
        page.engine.checkMillis = 100
        val blocks = arrayOf("a" to "eins", "b" to "zwei", "c" to "drei")
        page.show(*blocks, visible = setOf("a"))
        advanceTimeBy(50)
        page.show(*blocks, visible = setOf("c"))
        page.settle()
        assertEquals(listOf("eins", "drei", "zwei"), page.engine.completed)
        assertEquals(3, page.engine.checked.size)
    }

    @Test
    fun knownTextsAreNotCheckedAgain() = runTest {
        val page = page(this)
        page.show("a" to "so wrng")
        page.settle()
        page.session.close()
        page.session = page.checking.openPage()
        page.show("a" to "so wrng")
        page.settle()
        assertEquals(listOf("wrng"), page.words())
        assertEquals(1, page.engine.checked.size)
    }

    @Test
    fun theCacheIsBounded() {
        val cache = SpellResultCache(limit = 2)
        cache.put("a", "de", "de", emptyList())
        cache.put("b", "de", "de", emptyList())
        cache.get("a", "de", "de")
        cache.put("c", "de", "de", emptyList())
        assertEquals(2, cache.size)
        assertNotNull(cache.get("a", "de", "de"))
        assertNull(cache.get("b", "de", "de"))
        assertNull(cache.get("a", "de", "de-AT"))
    }

    @Test
    fun aFailingEngineDoesNotStopTheRest() = runTest {
        val page = page(this)
        page.engine.failsNextCheck = true
        page.show("a" to "so wrng", "b" to "auch wrng")
        page.settle()
        assertEquals(listOf(emptyList(), listOf("wrng")), listOf(page.words("a"), page.words("b")))
        assertEquals(2, page.engine.checked.size)
    }

    // endregion

    // region The whole page

    @Test
    fun thePageListIsInOrderAndKeepsItsIds() = runTest {
        val page = page(this)
        page.show("a" to "so wrng", "b" to "gut", "c" to "hiki und wrng", visible = setOf("c"))
        page.settle()
        val before = page.session.pageIssues.value
        assertEquals(listOf("a" to "wrng", "c" to "hiki", "c" to "wrng"), before.map { it.key to it.issue.word }.map { (key, word) -> page.idOf(key) to word })
        assertEquals(3, before.map { it.issue.id }.toSet().size)

        page.show("a" to "also so wrng", "b" to "gut", "c" to "wrng hiki und wrng", caret = "c" to 5)
        page.settle()
        val after = page.session.pageIssues.value
        assertEquals(before.map { it.issue.id }, listOf(after[0], after[2], after[3]).map { it.issue.id })
        assertFalse(after[1].issue.id in before.map { it.issue.id }, "a new one")
        assertNotNull(page.session.correct(key("a"), before[0].issue, "wrong"), "an entry from before the edit still works")
    }

    @Test
    fun checkingIsRunningUntilTheLastBlock() = runTest {
        val page = page(this)
        page.engine.checkMillis = 100
        assertFalse(page.session.isChecking.value)
        page.show("a" to "eins", "b" to "zwei", "c" to "drei wrng", visible = setOf("a"))
        advanceTimeBy(250)
        assertTrue(page.session.isChecking.value)
        page.settle()
        assertFalse(page.session.isChecking.value)
        page.show("a" to "eins und", "b" to "zwei", "c" to "drei wrng", visible = setOf("a"), caret = "a" to 8)
        assertTrue(page.session.isChecking.value)
        page.preferences.setSpellCheck(false)
        page.preferences.setGrammarCheck(false)
        page.settle()
        assertFalse(page.session.isChecking.value)
        assertEquals(emptyList(), page.session.pageIssues.value)
    }

    @Test
    fun theRestOfThePageWaitsWhileTheUserTypes() = runTest {
        val page = page(this)
        page.engine.checkMillis = 100
        val rest = (1..20).map { "r$it" to "rest $it" }.toTypedArray()
        page.show("a" to "x", *rest, visible = setOf("a"))
        advanceTimeBy(150)
        var text = "x"
        repeat(10) {
            text += "y"
            page.show("a" to text, *rest, visible = setOf("a"), caret = "a" to text.length)
            advanceTimeBy(200)
        }
        assertTrue(page.engine.checked.size <= 2, "${page.engine.checked}")
        page.settle()
        assertEquals(22, page.engine.checked.map { it.first }.toSet().size)
    }

    @Test
    fun othersTypingDoesNotHoldUpTheCheck() = runTest {
        val page = page(this)
        page.show("a" to "x", "b" to "gut", caret = "b" to 1)
        page.settle()
        var text = "x"
        repeat(10) {
            text += "y"
            page.show("a" to text, "b" to "gut", caret = "b" to 1)
            advanceTimeBy(200)
        }
        assertTrue(page.engine.checked.size > 3, "${page.engine.checked}")
    }

    @Test
    fun aLongPageIsCheckedCompletely() = runTest {
        val page = page(this, "de", "en")
        val blocks = Array(3_000) { "b$it" to "$GERMAN wrng $it" }
        page.show(*blocks, visible = setOf("b10"))
        page.settle()
        advanceTimeBy(60_000)
        assertEquals(3_000, page.session.pageIssues.value.size)
        assertEquals("$GERMAN wrng 10" to "de", page.engine.checked.first())
        assertEquals(500, page.checking.cache.size)
        assertFalse(page.session.isChecking.value)
    }

    @Test
    fun theCaretsIssueCountsOnlyAfterAMoveWithoutAnEdit() = runTest {
        val page = page(this)
        page.show("a" to "so ")
        page.settle()
        page.show("a" to "so wrng", caret = "a" to 7)
        page.settle()
        assertNull(page.session.caretIssue.value)
        page.moveCaret("a" to 5)
        assertEquals("wrng", page.session.caretIssue.value?.issue?.word)
        page.moveCaret("a" to 7)
        assertNotNull(page.session.caretIssue.value, "its end belongs to it")
        page.moveCaret("a" to 3)
        assertNotNull(page.session.caretIssue.value, "so does its start")
        page.moveCaret("a" to 2)
        assertNull(page.session.caretIssue.value)
        page.moveCaret("a" to 7)
        page.show("a" to "so wrng ", caret = "a" to 8)
        page.show("a" to "so wrng", caret = "a" to 7)
        assertNull(page.session.caretIssue.value, "typing again")
        page.moveCaret(null)
        assertNull(page.session.caretIssue.value)
    }

    @Test
    fun theWordBeingTypedHasCorrectionsForWhoAsks() = runTest {
        val page = page(this)
        page.show("a" to "so ", caret = "a" to 3)
        page.settle()
        page.show("a" to "so wrng", caret = "a" to 7)
        assertTrue(page.session.isWaiting(key("a")))
        page.settle()
        assertFalse(page.session.isWaiting(key("a")))
        assertNull(page.session.issueAt(key("a"), 7))
        val issue = assertNotNull(page.session.correctableAt(key("a"), 7))
        assertEquals("wrng", issue.word)
        assertEquals(issue, page.session.currentIssue(key("a"), issue.id))
        page.session.ignore(issue)
        assertNull(page.session.correctableAt(key("a"), 7))
        assertNull(page.session.currentIssue(key("a"), issue.id))
    }

    @Test
    fun anotherPersonsEditLeavesTheCaretsIssue() = runTest {
        val page = page(this)
        page.show("a" to "so wrng", caret = "a" to 7)
        page.settle()
        assertNotNull(page.session.caretIssue.value)
        page.show("a" to "also so wrng", caret = "a" to 12)
        assertEquals(8, page.session.caretIssue.value?.issue?.start)
    }

    @Test
    fun theNextIssueWrapsAround() = runTest {
        val page = page(this)
        assertNull(page.session.nextIssue(null))
        page.show("a" to "wrng so hiki", "b" to "gut", "c" to "so wrng")
        page.settle()
        fun next(id: String, offset: Int) = page.session.nextIssue(SpellCaret(key(id), offset))?.let { page.idOf(it.key) to it.issue.start }
        assertEquals("a" to 0, next("a", 0))
        assertEquals("a" to 8, next("a", 4))
        assertEquals("c" to 3, next("a", 12))
        assertEquals("c" to 3, next("b", 1))
        assertEquals("a" to 0, next("c", 7))
        assertEquals("a", page.session.nextIssue(null)?.let { page.idOf(it.key) })
    }

    // endregion

    // region Races

    @Test
    fun anEditCancelsTheRunningCheckOfItsBlock() = runTest {
        val page = page(this)
        page.engine.checkMillis = 1_000
        page.show("a" to "so wrng")
        advanceTimeBy(500)
        page.show("a" to "gut")
        page.settle()
        assertEquals(listOf("gut"), page.engine.completed)
        assertEquals(emptyList(), page.words())
    }

    @Test
    fun aDeletedBlockGetsNoIssues() = runTest {
        val page = page(this)
        page.engine.checkMillis = 1_000
        page.show("a" to "so wrng", "b" to "gut")
        advanceTimeBy(500)
        page.show("b" to "gut")
        page.settle()
        assertEquals(emptyList(), page.words("a"))
        assertEquals(listOf("gut"), page.engine.completed)
    }

    @Test
    fun aBlocksIssuesGoWithIt() = runTest {
        val page = page(this)
        page.show("a" to "so wrng", "b" to "gut")
        page.settle()
        assertEquals(1, page.session.pageIssues.value.size)
        page.show("b" to "gut")
        assertEquals(emptyList(), page.words("a"))
        page.show("a" to "so wrng", "b" to "gut")
        page.settle()
        assertEquals(listOf("wrng"), page.words("a"), "back by undo")
    }

    @Test
    fun aClosedPageGetsNothingMore() = runTest {
        val page = page(this)
        page.engine.gate = CompletableDeferred()
        page.show("a" to "so wrng")
        runCurrent()
        val former = page.session
        former.close()
        page.session = page.checking.openPage()
        page.show("a" to "auch wrng")
        page.engine.gate?.complete(Unit)
        page.settle()
        assertEquals(emptyList(), former.issues(key("a")).value)
        assertEquals(listOf("wrng"), page.words())
        former.update(listOf(SpellBlock(key("a"), "so wrng")), setOf(key("a")), null)
        page.settle()
        assertEquals(emptyList(), former.issues(key("a")).value)
    }

    @Test
    fun aLanguageRemovedDuringACheckLeavesNoIssues() = runTest {
        val page = page(this, "de", "en")
        page.engine.checkMillis = 1_000
        page.show("a" to "kurz wrng")
        advanceTimeBy(500)
        page.languages.remove("de")
        page.settle()
        assertEquals("en-US", page.engine.checked.last().second)
        page.languages.remove("en")
        page.settle()
        assertEquals(emptyList(), page.words())
        assertEquals(emptyList(), page.languages.mine.value, "removed languages are not found again")
    }

    @Test
    fun aDeletedDownloadClearsItsIssuesAndResults() = runTest {
        val page = page(this)
        page.show("a" to "so wrng")
        page.settle()
        page.engine.remove("de")
        page.settle()
        assertEquals(emptyList(), page.words())
        assertEquals(0, page.checking.cache.size)
        page.engine.setState("de", SpellLanguageState.Ready)
        page.settle()
        assertEquals(listOf("wrng"), page.words())
    }

    // endregion

    // region Switches and dictionary

    @Test
    fun spellingAndGrammarAreSwitchedSeparately() = runTest {
        val page = page(this)
        page.show("a" to "wrng the the")
        page.settle()
        assertEquals(listOf("wrng", "the the"), page.words())
        page.preferences.setSpellCheck(false)
        page.settle()
        assertEquals(listOf("the the"), page.words())
        assertEquals(0, page.engine.releases)
        page.preferences.setGrammarCheck(false)
        page.settle()
        assertEquals(emptyList(), page.words())
        assertEquals(1, page.engine.releases)
        page.show("a" to "wrng wrng")
        page.settle()
        assertEquals(1, page.engine.checked.size, "nothing is checked while both are off")
        page.preferences.setSpellCheck(true)
        page.settle()
        assertEquals(listOf("wrng", "wrng"), page.words())
    }

    @Test
    fun theEngineIsReleasedAfterTheRunningCheckStopped() = runTest {
        val page = page(this)
        page.engine.checkMillis = 1_000
        page.show("a" to "so wrng")
        advanceTimeBy(500)
        page.preferences.setSpellCheck(false)
        page.preferences.setGrammarCheck(false)
        page.settle()
        assertEquals(emptyList(), page.engine.completed)
        assertEquals(1, page.engine.releases)
    }

    @Test
    fun readOnlyPagesAreNotChecked() = runTest {
        val page = page(this)
        page.session = page.checking.openPage(readOnly = true)
        page.show("a" to "so wrng")
        page.settle()
        assertEquals(emptyList(), page.engine.checked)
        page.session.setReadOnly(false)
        page.settle()
        assertEquals(listOf("wrng"), page.words())
        page.session.setReadOnly(true)
        assertEquals(emptyList(), page.words())
    }

    @Test
    fun ownWordsAndRulesApplyAtOnceWithoutANewCheck() = runTest {
        val page = page(this)
        page.show("a" to "Hiki und hiki und wrng und the the")
        page.settle()
        assertEquals(listOf("Hiki", "hiki", "wrng", "the the"), page.words())
        page.session.addToDictionary(page.session.issues(key("a")).value[1])
        page.settle()
        assertEquals(listOf("wrng", "the the"), page.words())
        page.session.turnOffRule(page.session.issues(key("a")).value.last())
        page.settle()
        assertEquals(listOf("wrng"), page.words())
        assertEquals("Repeated word", page.checking.dictionary.entries.value.disabledRules.single().message)
        page.checking.dictionary.removeWord("hiki")
        page.settle()
        assertEquals(listOf("Hiki", "hiki", "wrng"), page.words())
        assertEquals(1, page.engine.checked.size)
    }

    @Test
    fun ignoringLastsUntilThePageIsClosed() = runTest {
        val page = page(this)
        page.show("a" to "so wrng", "b" to "wrng the the")
        page.settle()
        page.session.issues(key("b")).value.forEach(page.session::ignore)
        assertEquals(emptyList(), page.session.pageIssues.value)
        page.session.close()
        page.session = page.checking.openPage()
        page.show("a" to "so wrng")
        page.settle()
        assertEquals(listOf("wrng"), page.words())
    }

    // endregion

    // region Languages

    @Test
    fun eachBlockIsCheckedInItsLanguage() = runTest {
        val page = page(this, "de", "en")
        page.show("a" to GERMAN, "b" to ENGLISH, "c" to "kurz", "d" to "z", "e" to GERMAN + " mit")
        page.settle()
        assertEquals(listOf("de", "en-US", "en-US", "de"), listOf(GERMAN, ENGLISH, "kurz", "z").map(page::languageOf))
        assertEquals(emptyList(), page.session.pageIssues.value)
    }

    @Test
    fun withoutAClearBlockTheFirstLanguageIsUsed() = runTest {
        val page = page(this, "en", "de")
        page.show("a" to "kurz")
        page.settle()
        assertEquals("en-US", page.languageOf("kurz"))
    }

    @Test
    fun anUnclearVisibleBlockWaitsForTheNearestClearOne() = runTest {
        val page = page(this, "en", "de")
        page.show("a" to "kurz", "b" to GERMAN, visible = setOf("a"))
        page.settle()
        assertEquals(listOf("kurz" to "de"), page.engine.checked.filter { it.first == "kurz" })
    }

    @Test
    fun typingDoesNotFlipTheLanguage() = runTest {
        val page = page(this, "de", "en")
        page.show("a" to "das ist ein satz")
        page.settle()
        // More English than German words by now, but still the same text.
        page.show("a" to "das ist ein satz this is an text with")
        page.settle()
        assertEquals("en-US", page.engine.checked.last().second, "more than doubled: decided anew")
        page.show("a" to "das ist ein satz mit ein this is an text with")
        page.settle()
        page.show("a" to "das ist ein satz mit ein ein this is an text with")
        page.settle()
        assertEquals(listOf("en-US", "en-US"), page.engine.checked.takeLast(2).map { it.second }, "now German has more words, but it stays")
        page.show("a" to FRENCH.replace("est", "ist") + " " + GERMAN)
        page.settle()
        assertEquals("de", page.engine.checked.last().second, "another text")
    }

    @Test
    fun theVariantIsTheDevicesThenTheChosenOne() = runTest {
        val page = page(this, "en-GB")
        page.show("a" to "a colour")
        page.settle()
        assertEquals("en-GB", page.languageOf("a colour"))
        assertEquals(emptyList(), page.words())
        page.languages.chooseVariant("en", "en-US")
        page.settle()
        assertEquals("en-US", page.languageOf("a colour"))
        assertEquals(listOf("colour"), page.words())
        assertEquals("en-US", page.session.issues(key("a")).value.single().language)
        assertEquals("en-US", page(this, "en-ZA").languages.variantOf("en")?.code, "a region without a variant: the first")
        assertNull(page.languages.variantOf("de"))
    }

    @Test
    fun aNewLanguageIsAddedWithoutAQuestionWhereItIsReady() = runTest {
        val page = page(this)
        page.show("a" to GERMAN, "b" to FRENCH, "c" to FRENCH)
        page.settle()
        assertEquals(listOf("de"), page.languages.mine.value, "two quoted sentences are not enough")
        page.show("a" to GERMAN, "b" to FRENCH, "c" to FRENCH, "d" to "$FRENCH wrng")
        page.settle()
        assertEquals(listOf("de", "fr"), page.languages.mine.value)
        assertNull(page.languages.question.value)
        assertEquals(listOf("wrng"), page.words("d"))
        page.languages.remove("fr")
        page.settle()
        assertEquals(listOf("de"), page.languages.mine.value, "taken off: it doesn't come back")
        page.languages.add("fr")
        assertEquals(emptySet(), page.preferences.settings.value.removedSpellLanguages)
    }

    @Test
    fun aLongTextIsEnoughForANewLanguage() = runTest {
        val page = page(this)
        page.show("a" to List(10) { FRENCH }.joinToString(" "))
        page.settle()
        assertEquals(listOf("de", "fr"), page.languages.mine.value)
    }

    @Test
    fun aQuoteInAnotherLanguageIsNotCheckedNorAdded() = runTest {
        val page = page(this)
        page.show("a" to GERMAN, "b" to "$FRENCH wrng", "c" to "kurz")
        page.settle()
        assertEquals(listOf("de"), page.languages.mine.value)
        assertEquals(emptyList(), page.session.pageIssues.value)
        assertEquals(setOf(GERMAN, "kurz"), page.engine.checked.map { it.first }.toSet())
    }

    @Test
    fun oneSentenceIsEnoughOnAPageThatWasJustBegun() = runTest {
        val sentence = "$FRENCH avec des mots"
        val page = page(this)
        page.show("a" to sentence, "b" to "kurz")
        page.settle()
        assertEquals(listOf("de", "fr"), page.languages.mine.value)
        val longer = page(this)
        longer.show("a" to sentence, "b" to "unklar ".repeat(20))
        longer.settle()
        assertEquals(listOf("de"), longer.languages.mine.value, "a quote in a long page")
    }

    @Test
    fun languagesThatHideOthersAreNoCandidates() = runTest {
        fun engine() = FakeSpellEngine(FakeSpellEngine().languages + SpellLanguage("gl", "Galego", "Galician"))
        suspend fun candidates(vararg locales: String): Set<String> {
            val page = page(this, *locales, engine = engine())
            page.show("a" to GERMAN)
            page.settle()
            return page.engine.detectedAmong.first()
        }
        assertEquals(setOf("en", "fr", "de", OTHER_LANGUAGE), candidates("de"))
        assertEquals(setOf("en", "fr", "de", "gl", OTHER_LANGUAGE), candidates("gl"), "who writes in it")
    }

    @Test
    fun withoutDetectionNoLanguageIsAdded() = runTest {
        val page = page(this)
        page.preferences.setDetectSpellLanguages(false)
        page.settle()
        page.show("a" to FRENCH, "b" to FRENCH, "c" to FRENCH)
        page.settle()
        assertEquals(listOf("de"), page.languages.mine.value)
        assertEquals(emptyList(), page.engine.detected)
    }

    @Test
    fun aLanguageToDownloadIsAskedAboutOnce() = runTest {
        val page = page(this, engine = FakeSpellEngine(notDownloaded = setOf("fr")))
        page.show("a" to FRENCH, "b" to FRENCH, "c" to FRENCH)
        page.settle()
        assertNull(page.languages.question.value, "only read so far")
        page.languages.userTyped()
        assertEquals(SpellQuestionKind.Found to listOf("fr"), page.languages.question.value?.let { question -> question.kind to question.languages.map { it.code } })
        assertEquals(1_000, page.languages.question.value?.downloadBytes)
        assertEquals(emptyList(), page.session.pageIssues.value, "not checked as German")
        page.languages.questionShown()
        assertNotNull(page.languages.question.value)
        page.languages.answer(SpellLanguageAnswer.NotNow)
        page.settle()
        assertNull(page.languages.question.value)
        val again = Page(this, FakeSpellEngine(notDownloaded = setOf("fr")), listOf("de"), page.storage)
        again.show("a" to FRENCH, "b" to FRENCH, "c" to FRENCH)
        again.settle()
        again.languages.userTyped()
        assertNull(again.languages.question.value)
        assertEquals(SpellLanguageAnswer.NotNow, again.languages.answerFor("fr"))
    }

    @Test
    fun downloadingAddsAndChecksTheLanguage() = runTest {
        val page = page(this, engine = FakeSpellEngine(notDownloaded = setOf("fr")))
        page.show("a" to FRENCH, "b" to FRENCH, "c" to "$FRENCH wrng")
        page.settle()
        page.languages.userTyped()
        page.languages.answer(SpellLanguageAnswer.Download)
        page.settle()
        assertEquals(listOf("fr"), page.engine.downloads)
        assertEquals(listOf("de", "fr"), page.languages.mine.value)
        assertEquals(listOf("wrng"), page.words("c"))
    }

    @Test
    fun theFirstTypingAsksForTheUsersLanguagesEvenInAnEmptyPage() = runTest {
        val page = page(this, engine = FakeSpellEngine(notDownloaded = setOf("de")))
        page.show("a" to "", caret = "a" to 0)
        page.settle()
        page.moveCaret(null)
        assertNull(page.languages.question.value, "opening a page and moving the caret is not typing")
        page.show("a" to "H", caret = "a" to 1)
        assertEquals(listOf("de"), page.languages.question.value?.languages?.map { it.code })
        assertEquals(emptyList(), page.engine.checked)
        page.session.close()
        assertNotNull(page.languages.question.value, "it is not about this page")
    }

    @Test
    fun anotherPersonsTypingAsksNothing() = runTest {
        val page = page(this, engine = FakeSpellEngine(notDownloaded = setOf("de")))
        page.show("a" to "Hallo", "b" to "Welt", caret = "a" to 0)
        page.show("a" to "Hallo", "b" to "Welt!", caret = "a" to 0)
        page.show("a" to "Hallo alle zusammen", "b" to "Welt!", caret = "a" to 0)
        page.settle()
        assertNull(page.languages.question.value)
    }

    @Test
    fun anUpdatedLanguageIsCheckedAgainAndKeepsItsIssuesUntilThen() = runTest {
        val page = page(this, engine = FakeSpellEngine(notDownloaded = setOf("fr")))
        page.engine.offerUpdate("de")
        page.show("a" to "das ist wrng")
        page.settle()
        assertEquals(listOf("wrng"), page.words())
        page.engine.holdsDownloads = true
        page.languages.download("de")
        page.settle()
        assertEquals(listOf("de"), page.engine.updated)
        assertEquals(listOf("wrng"), page.words(), "the stored version stays in use")
        page.show("a" to "das ist wrng und wcihtig")
        page.settle()
        assertEquals(listOf("wrng", "wcihtig"), page.words())
        page.engine.finish("de")
        page.settle()
        assertEquals(listOf("wcihtig"), page.words())
    }

    @Test
    fun theDevicesLanguagesAreTheDefault() = runTest {
        assertEquals(listOf("en", "de"), page(this, "en-GB", "ja", "de-AT", "en-US").languages.mine.value)
        assertFalse(page(this, "ja").languages.mine.value.isNotEmpty())
    }

    // endregion

    private companion object {
        fun key(id: String): FindUnitKey = FindUnitKey.Block(BlockId(id))
    }
}
