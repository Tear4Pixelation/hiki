package io.hiki.app.spelling

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest

/** Keeps "files" as a set of paths, and checks that every checker is freed exactly once and never used afterwards. */
private class FakeSpelling : SpellingLibrary, SpellingFiles {
    val stored = mutableSetOf<String>()
    val storedOnce = mutableListOf<String>()
    val alive = mutableMapOf<Long, String>()
    val loads = mutableListOf<String>()
    var canStore = true
    private var lastChecker = 0L

    override fun store(source: String, part: Int, destination: String): Boolean {
        if (!canStore) return false
        assertEquals(if (part == 0) "tokenizer" else "rules", source.substringAfter('_').substringBefore('.'))
        storedOnce += destination
        return stored.add(destination)
    }

    override fun load(tokenizer: String, rules: String, code: String): Long {
        if (tokenizer !in stored || rules !in stored) return 0
        loads += code
        alive[++lastChecker] = code
        return lastChecker
    }

    override fun unload(checker: Long) {
        assertTrue(alive.remove(checker) != null, "freed twice")
    }

    override fun check(checker: Long, text: String): String {
        val code = alive.getValue(checker)
        return """[{"rule":"A/B/1","start":0,"end":1,"message":"$code","replacements":[],"new":1}]"""
    }

    override fun detect(text: String, candidates: String): String = candidates

    override fun withShippedFile(name: String, use: (path: String) -> Boolean): Boolean = use("shipped/$name")

    override fun prepareCache(version: String): String = "cache/$version"
}

@OptIn(ExperimentalCoroutinesApi::class)
class LocalSpellEngineTest {
    private val fake = FakeSpelling()

    private fun TestScope.engine(): LocalSpellEngine {
        val languages = listOf("de" to emptyList(), "en" to emptyList(), "pt" to listOf("pt-PT", "pt-BR")).map { (code, variants) ->
            SpellingManifest.Language(code, code, code, variants.map { SpellingManifest.Variant(it, it) }, file(code, "tokenizer"), file(code, "rules"))
        }
        return LocalSpellEngine(SpellingManifest("v1", languages), fake, fake, StandardTestDispatcher(testScheduler))
    }

    private fun file(code: String, part: String) =
        SpellingManifest.DataFile("languages/${code}_$part.bin", SpellingManifest.Compressed("languages/${code}_$part.bin.br"))

    private suspend fun LocalSpellEngine.checkedAs(code: String): String? = check("text", code).singleOrNull()?.message

    @Test
    fun keepsTheTwoMostRecentlyUsedLanguages() = runTest {
        val engine = engine()
        for (code in listOf("de", "en", "de", "pt", "de")) engine.checkedAs(code)
        assertEquals(listOf("de", "en", "pt-PT"), fake.loads)
        assertEquals(setOf("pt-PT", "de"), fake.alive.values.toSet())
        engine.release()
        assertTrue(fake.alive.isEmpty())
        assertEquals("de", engine.checkedAs("de"))
    }

    @Test
    fun variantsAreLoadedSeparatelyButStoredOnce() = runTest {
        val engine = engine()
        assertEquals("pt-PT", engine.checkedAs("pt"))
        assertEquals("pt-PT", engine.checkedAs("pt-PT"))
        assertEquals("pt-BR", engine.checkedAs("pt-BR"))
        assertEquals(listOf("pt-PT", "pt-BR"), fake.loads)
        assertEquals(listOf("cache/v1/pt_tokenizer.bin", "cache/v1/pt_rules.bin"), fake.storedOnce)
    }

    @Test
    fun missingFilesAreStoredAgain() = runTest {
        val engine = engine()
        engine.checkedAs("de")
        engine.release()
        fake.stored.clear()
        assertEquals("de", engine.checkedAs("de"))
        assertEquals(4, fake.storedOnce.size)
    }

    @Test
    fun aLanguageWhichCanNotBeLoadedIsTriedAgainAfterRelease() = runTest {
        val engine = engine()
        fake.canStore = false
        assertNull(engine.checkedAs("de"))
        fake.canStore = true
        assertNull(engine.checkedAs("de"))
        engine.release()
        assertEquals("de", engine.checkedAs("de"))
    }

    @Test
    fun unknownLanguagesAndBlankTextsAreNotChecked() = runTest {
        val engine = engine()
        assertNull(engine.checkedAs("fr"))
        assertNull(engine.checkedAs("en-GB"))
        assertEquals(emptyList(), engine.check(" ", "de"))
        assertTrue(fake.loads.isEmpty())
        assertEquals("de", engine.detect("text", setOf("de", "fr")))
        assertNull(engine.detect("text", setOf("fr")))
    }

    @Test
    fun ruleNames() {
        assertEquals("DE_AGREEMENT", stableRuleName("GRAMMAR/DE_AGREEMENT/3"))
        assertEquals("GERMAN_SPELLER_RULE", stableRuleName("GERMAN_SPELLER_RULE"))
        val spelling = listOf(
            "MORFOLOGIK_RULE_EN_US", "MORFOLOGIK_RULE_PT_BR_DIALECT", "HUNSPELL_RULE", "HUNSPELL_RULE_AR", "GERMAN_SPELLER_RULE",
            "AUSTRIAN_GERMAN_SPELLER_RULE", "FR_SPELLING_RULE", "OLD_SPELLING_RULE", "DE_MULTITOKEN_SPELLING_THREE",
        )
        for (rule in spelling) assertEquals(SpellIssueKind.Spelling, spellIssueKindOf(rule), rule)
        for (rule in listOf("DE_AGREEMENT", "ZUVIEL_SPELLING_RULE", "COMMA_COMPOUND_SENTENCE")) {
            assertEquals(SpellIssueKind.Grammar, spellIssueKindOf(rule), rule)
        }
    }
}
