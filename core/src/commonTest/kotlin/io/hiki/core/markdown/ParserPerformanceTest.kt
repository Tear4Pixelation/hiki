package io.hiki.core.markdown

import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.time.measureTime

/**
 * Smoke test for editor performance: the work done per keystroke (parse the active block) and
 * per page render (parse + project every visible block) must stay far below one frame.
 * The bound is generous to avoid flaky failures; the printed numbers go into the step report.
 */
class ParserPerformanceTest {
    private val words = listOf("**bold**", "*italic*", "`code`", "~~struck~~", "plain", "text", "editor", "block")

    private fun sampleBlocks(count: Int): List<String> = List(count) { index ->
        List(5 + index % 30) { wordIndex -> words[(index * 7 + wordIndex * 3) % words.size] }.joinToString(" ")
    }

    @Test
    fun parsingAndProjectingThousandBlocksIsFast() {
        val blocks = sampleBlocks(1000)
        repeat(3) { blocks.forEach { text -> DisplayProjection.project(InlineParser.parse(text)) { null } } } // warm-up
        val allBlocks = measureTime {
            blocks.forEach { text -> DisplayProjection.project(InlineParser.parse(text)) { null } }
        }
        val longest = blocks.maxBy { it.length }
        val perKeystroke = measureTime { repeat(100) { InlineParser.parse(longest) } } / 100
        println("PERF parse+project 1000 blocks: $allBlocks; parse one block (${longest.length} chars): $perKeystroke")
        assertTrue(allBlocks.inWholeMilliseconds < 500, "1000 blocks took $allBlocks")
    }
}
