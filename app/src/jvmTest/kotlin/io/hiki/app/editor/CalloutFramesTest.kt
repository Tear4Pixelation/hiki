package io.hiki.app.editor

import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import io.hiki.core.markdown.CalloutFold
import io.hiki.core.markdown.CalloutType
import io.hiki.core.markdown.Container
import io.hiki.core.markdown.Containers
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** The container frames' geometry and the callout colours (approved mockup Protiki/callouts/callouts.html). */
class CalloutFramesTest {
    private fun frames(texts: List<String>, index: Int, collapsed: Set<Int> = emptySet()): BlockFrames {
        val structure = Containers.structure(texts)
        return BlockFrames.of(
            structure[index],
            index,
            isFoldable = { container -> container.callout?.let { it.fold != CalloutFold.None } == true },
            isCollapsed = { container: Container -> container.start in collapsed },
        )
    }

    @Test
    fun aQuoteIsABarPerLevel() {
        val texts = listOf("> a", "> > b", "c")
        assertTrue(frames(texts, 2).isEmpty)
        val nested = frames(texts, 1)
        assertEquals(2, nested.outer.size)
        assertTrue(nested.outer.none { it.isCallout })
        assertTrue(nested.outer.all { it.start == 15.dp })
        assertTrue(nested.outer[1].isFirst && nested.outer[1].isLast)
    }

    @Test
    fun aCalloutSliceRoundsItsEndsAndInsetsTheHeaderAndBody() {
        val texts = listOf("> [!NOTE] Title", "> one", "> two")
        val header = frames(texts, 0).outer.single()
        assertTrue(header.isFirst && !header.isLast)
        assertEquals(20.dp, header.cornerRadius)
        assertEquals(5.dp, header.top)
        val first = frames(texts, 1).outer.single()
        assertEquals(1.dp, first.animatedTop)
        val last = frames(texts, 2).outer.single()
        assertTrue(last.isLast)
        assertEquals(5.dp + 3.dp, last.bottom + last.animatedBottom)
    }

    @Test
    fun innerCornersAreConcentric() {
        val texts = listOf("> [!NOTE]", "> > [!TIP]", "> > > [!IMPORTANT]", "> > > body")
        val radii = frames(texts, 3).outer.map { it.cornerRadius }
        assertEquals(listOf(20.dp, 8.dp, 4.dp), radii)
    }

    @Test
    fun codeAndMathBlocksInsideCalloutsHaveConcentricCorners() {
        assertEquals(20.dp, nestedBlockCorner(0, CodeBlockOuterCorner))
        assertEquals(8.dp, nestedBlockCorner(1, CodeBlockOuterCorner))
        assertEquals(4.dp, nestedBlockCorner(2, CodeBlockOuterCorner))
        assertEquals(4.dp, nestedBlockCorner(3, 8.dp))
        assertEquals(8.dp, nestedBlockCorner(0, 8.dp))
    }

    @Test
    fun aFoldingCalloutSplitsItsBodyInside() {
        val texts = listOf("> [!NOTE]- Title", "> body")
        val body = frames(texts, 1, collapsed = setOf(0))
        // The callout's box stays outside the fold; its folding insets go inside with the body.
        assertEquals(1, body.outer.size)
        assertEquals(0.dp, body.outer.single().animatedTop)
        assertEquals(1.dp, body.inner.single().top)
        assertTrue(body.inner.single().isSpacer)
        // A collapsed callout is 40 dp tall: 5 + 3 + 24 + 3 + the last body block's 5 outside.
        assertEquals(5.dp, body.outer.single().bottom)
    }

    @Test
    fun harmonizeMovesHalfwayAtMostFifteenDegrees() {
        assertEquals(270.0, CalloutPalette.harmonize(255.0, 285.0), 0.001)
        assertEquals(240.0, CalloutPalette.harmonize(255.0, 200.0), 0.001)
        assertEquals(262.0, CalloutPalette.harmonize(255.0, 269.0), 0.001)
        assertEquals(355.0, CalloutPalette.harmonize(5.0, 345.0), 0.001)
    }

    @Test
    fun oklchRoundTrips() {
        val color = Color(0.4f, 0.3f, 0.65f)
        val back = Oklch.of(color).toColor()
        assertTrue(abs(color.red - back.red) < 0.01f && abs(color.green - back.green) < 0.01f && abs(color.blue - back.blue) < 0.01f)
    }

    @Test
    fun theFiveTypesAreDistinctInLightAndDarkAndCautionUsesError() {
        for (scheme in listOf(lightColorScheme(), darkColorScheme())) {
            val containers = CalloutType.entries.map { CalloutPalette.colors(it, scheme).container }
            assertEquals(containers.size, containers.toSet().size)
            assertEquals(scheme.errorContainer, CalloutPalette.colors(CalloutType.Caution, scheme).container)
            val note = CalloutPalette.colors(CalloutType.Note, scheme)
            assertNotEquals(note.container, note.onContainer)
        }
        // Light containers are light, dark ones dark.
        assertTrue(CalloutPalette.colors(CalloutType.Tip, lightColorScheme()).container.red > 0.8f)
        assertTrue(CalloutPalette.colors(CalloutType.Tip, darkColorScheme()).container.green < 0.4f)
    }
}
