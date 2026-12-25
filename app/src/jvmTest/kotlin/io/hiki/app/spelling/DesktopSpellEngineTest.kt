package io.hiki.app.spelling

import java.io.File
import java.nio.file.Files
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.measureTimedValue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue

/** With the real engine and data. Skipped without them (tools/spelling/README.md). */
class DesktopSpellEngineTest {
    private val data = File(System.getProperty("hiki.spelling.testDirectory") ?: "missing")
    private val cache: File = Files.createTempDirectory("spelling").toFile()

    private fun engine(): SpellEngine {
        assumeTrue("No spelling data in $data", File(data, "manifest.json").exists())
        return assertNotNull(desktopSpellEngine(data, cache))
    }

    @AfterTest
    fun deleteCache() {
        cache.deleteRecursively()
    }

    @Test
    fun checksGermanAndEnglish() = runBlocking {
        val engine = engine()
        for (prefix in listOf("", "👩‍👩‍👧 Schön! ")) {
            val text = "${prefix}Ich sehe den Frau."
            val issue = engine.check(text, "de").single()
            assertEquals("den Frau", text.substring(issue.start, issue.end))
            assertEquals("die Frau", issue.replacements.first())
            assertEquals(SpellIssueKind.Grammar, issue.kind)
        }
        val text = "🙂 This is a mistaek."
        val issue = engine.check(text, "en").single()
        assertEquals("mistaek", text.substring(issue.start, issue.end))
        assertEquals("mistake", issue.replacements.first())
        assertEquals(SpellIssueKind.Spelling, issue.kind)
        assertEquals("MORFOLOGIK_RULE_EN_US", issue.rule)

        // half of an emoji, as when a text is cut
        val cut = "\uD83D Ich sehe den Frau.".let { cut -> cut to engine.check(cut, "de").single { it.kind == SpellIssueKind.Grammar } }
        assertEquals("den Frau", cut.first.substring(cut.second.start, cut.second.end))

        assertEquals("de", engine.detect("Das Wetter ist heute wirklich schön.", setOf("de", "en")))
        assertNull(engine.detect("Hallo", setOf("de", "en")))
        val all = engine.languages.map { it.code }.toSet() - UNDETECTABLE_LANGUAGES + OTHER_LANGUAGE
        for ((language, sentence) in listOf(
            "de" to "Ich sehe den Frau und das ist wirklich wcihtig.",
            "fr" to "Demain, nous allons acheter une nouvelle voiture pour toute la famille.",
            "es" to "Mañana vamos a comprar un coche nuevo para la familia.",
            "it" to "Domani andiamo a comprare una macchina nuova per tutta la famiglia.",
            "ru" to "Вчера мы купили новый автомобиль для всей семьи.",
        )) assertEquals(language, engine.detect(sentence, all))
        engine.release()
    }

    @Test
    fun variantsHaveTheirOwnSpelling() = runBlocking {
        val engine = engine()
        suspend fun wrongWords(text: String, code: String) = engine.check(text, code).map { text.substring(it.start, it.end) to it.replacements.first() }
        val colours = "The colour is a color."
        for (code in listOf("en", "en-US")) assertEquals(listOf("colour" to "color"), wrongWords(colours, code))
        for (code in listOf("en-GB", "en-CA", "en-AU")) assertEquals(listOf("color" to "colour"), wrongWords(colours, code))
        // Britain and Australia write both "organise" and "organize".
        for (text in listOf("They organise the organisation.", "They organize the organization.")) {
            for (code in listOf("en-GB", "en-AU")) assertEquals(emptyList(), wrongWords(text, code))
        }
        for (code in listOf("en-US", "en-CA")) assertEquals("organise", wrongWords("They organise it.", code).single().first)
        for (code in listOf("en-GB", "en-AU")) assertEquals(listOf("organizd" to "organize"), wrongWords("They organizd it.", code))
        val streets = "Die Strasse ist eine Straße."
        for (code in listOf("de", "de-DE", "de-AT")) assertEquals(listOf("Strasse" to "Straße"), wrongWords(streets, code))
        assertEquals(listOf("Straße" to "Strasse"), wrongWords(streets, "de-CH"))
        assertEquals(emptyList(), wrongWords("Im Erdgeschoß steht ein Jausenbrot.", "de-AT"))
        // All variants share the stored files of their language.
        assertEquals(4, cache.walk().count { it.isFile })
        engine.release()
    }

    @Test
    fun manyChecksAtOnceWithCancellationAndRelease() = runBlocking(Dispatchers.Default) {
        val engine = engine()
        val sentences = mapOf("de" to "Ich sehe den Frau.", "en" to "This is a mistaek.", "pt-BR" to "Isto é um errro.")
        val expected = sentences.mapValues { (code, text) -> engine.check(text, code) }
        assertTrue(expected.values.all { it.isNotEmpty() })
        val random = Random(1)
        val cancelled = (1..200).map {
            val code = sentences.keys.random(random)
            val pause = random.nextLong(200)
            launch { engine.check(sentences.getValue(code), code) }.also { check -> launch { delay(pause); check.cancel() } }
        }
        val releases = launch { repeat(5) { delay(40); engine.release() } }
        val results = (1..300).map { i -> sentences.keys.elementAt(i % 3).let { code -> async { code to engine.check(sentences.getValue(code), code) } } }
        for ((code, issues) in results.awaitAll()) assertEquals(expected[code], issues)
        (cancelled + releases).forEach { it.join() }
        engine.release()
    }

    @Test
    fun storesUnpackedFilesAndRepairsThem() = runBlocking {
        File(cache, "outdated").mkdirs()
        suspend fun checkNewEngine() = measureTimedValue {
            engine().run { check("Ich sehe den Frau.", "de").also { release() } }
        }.also { (issues, _) -> assertEquals("die Frau", issues.single().replacements.first()) }.duration

        val first = checkNewEngine()
        assertFalse(File(cache, "outdated").exists())
        val stored = cache.walk().filter { it.isFile }.toList()
        assertEquals(setOf("de_tokenizer.bin", "de_rules.bin"), stored.map { it.name }.toSet())
        val second = checkNewEngine()
        println("German: first check $first, later $second, ${stored.sumOf { it.length() }} bytes stored")

        for (file in stored) {
            val content = file.readBytes()
            val changed = content.copyOf().also { bytes -> bytes[bytes.size / 2] = (bytes[bytes.size / 2] + 1).toByte() }
            for (damaged in listOf(changed, content.copyOf(content.size / 2), ByteArray(0))) {
                file.writeBytes(damaged)
                checkNewEngine()
                // Not the same bytes: the order of some entries is random. But it is complete, and used from now on.
                val repaired = file.readBytes()
                assertFalse(damaged.contentEquals(repaired), "${file.name} was not repaired")
                assertEquals(content.size, repaired.size)
                checkNewEngine()
                assertTrue(repaired.contentEquals(file.readBytes()), "${file.name} was stored again")
            }
        }
    }
}
