package io.hiki.app.editor.spelling

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import io.hiki.app.editor.CaretPlacement
import io.hiki.app.spelling.FakeSpellEngine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

private const val BLOCK_COUNT = 1_000
private const val KEYSTROKES = 200

/** What spelling costs per keystroke on a page of 1,000 blocks. */
@OptIn(ExperimentalTestApi::class)
class SpellingTypingCostTest {
    private val texts = Array(BLOCK_COUNT) { index -> "Absatz $index hat hier wrng Wort und noch etwas mehr davon für die ganze Zeile" }

    private fun ComposeUiTest.typeInto(page: SpellingPageFixture, index: Int) {
        runOnIdle {
            page.editor.activate(page.editor.blocks[index].id, CaretPlacement.AtOffset(0))
            page.editor.requestFieldFocus()
        }
        page.settle(this)
    }

    /** The median milliseconds of a keystroke until the app is idle again. */
    private fun medianKeystroke(isChecked: Boolean): Double {
        var median = 0.0
        SpellingPageFixture(FakeSpellEngine()).use { page ->
            runComposeUiTest {
                page.open(*texts)
                page.show(this, isChecked = isChecked)
                typeInto(page, 3)
                val field = onNode(isFocused())
                repeat(100) { field.performTextInput("a") }
                val nanos = LongArray(KEYSTROKES) {
                    val start = System.nanoTime()
                    field.performTextInput("b")
                    waitForIdle()
                    System.nanoTime() - start
                }
                median = nanos.sorted()[KEYSTROKES / 2] / 1e6
            }
        }
        return median
    }

    @Test
    fun aKeystrokeChecksOnlyItsOwnBlockAndFeedingIsCheap() {
        val engine = FakeSpellEngine()
        SpellingPageFixture(engine).use { page ->
            runComposeUiTest {
                page.open(*texts)
                page.show(this)
                page.settle(this)
                assertEquals(BLOCK_COUNT, runOnIdle { page.spelling.session.pageIssues.value.size })
                typeInto(page, 3)
                engine.checked.clear()
                val untouched = runOnIdle { page.spelling.session.pageIssues.value.last() }
                onNode(isFocused()).performTextInput("neu ")
                page.settle(this)
                assertTrue(engine.checked.isNotEmpty() && engine.checked.all { (text, _) -> "Absatz 3 " in text }, engine.checked.take(5).toString())
                assertSame(untouched.issue, runOnIdle { page.spelling.session.pageIssues.value.last().issue })
                // The main thread's work per keystroke: giving the session the page.
                val nanos = runOnIdle {
                    LongArray(1_000) { round ->
                        page.editor.blockField.edit { replace(0, 1, if (round % 2 == 0) "x" else "y") }
                        val start = System.nanoTime()
                        page.spelling.feed(emptySet())
                        System.nanoTime() - start
                    }.sorted()
                }
                println("SPELLING feed of $BLOCK_COUNT blocks: median ${nanos[500] / 1e3} µs, p95 ${nanos[950] / 1e3} µs")
            }
        }
    }

    @Test
    fun typingWithAndWithoutSpelling() {
        // The first run warms up.
        medianKeystroke(isChecked = true)
        println("SPELLING keystroke on $BLOCK_COUNT blocks: without ${medianKeystroke(isChecked = false)} ms, with ${medianKeystroke(isChecked = true)} ms")
    }
}
