package io.hiki.app.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.presence.LocalPageCarets
import io.hiki.app.presence.PresenceFacepile
import io.hiki.app.presence.PresenceTags
import io.hiki.app.presence.facepileModel
import io.hiki.app.theme.HikiTheme
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * RTC R4 in Compose: the caret layer is decorative (no semantics for screen readers), the facepile's list makes a
 * person with a caret an action ("Go to Anna Novak's cursor, typing in a paragraph") that closes the list and
 * spotlights their caret; people without a caret stay static rows.
 */
@OptIn(ExperimentalTestApi::class)
class RemoteCaretUiTest {
    @Test
    fun theListGoesToAPersonsCursorAndTheLayerIsSilent() = runComposeUiTest {
        val fixture = RemoteCaretFixture.open()
        try {
            // Mira has no caret here: "Viewing now".
            fixture.pageCarets.carets = fixture.pageCarets.carets.filter { it.person.viewerId != "mira" }
            setContent {
                HikiTheme {
                    CompositionLocalProvider(LocalPageCarets provides fixture.pageCarets) {
                        Column(Modifier.size(820.dp, 700.dp).background(MaterialTheme.colorScheme.surface)) {
                            PresenceFacepile(
                                model = facepileModel(fixture.viewers, compact = false, showMe = true),
                                compact = false,
                                showMe = true,
                                onShowMeChange = {},
                            )
                            PageEditor(
                                editor = fixture.editor,
                                pageTitle = { "Launch plan" },
                                onOpenPage = {},
                                onHistoryShortcut = { false },
                                contentPadding = PaddingValues(24.dp),
                                linkablePages = emptyList(),
                                storedTitle = "Launch plan",
                                modifier = Modifier.size(820.dp, 600.dp),
                                header = {},
                            )
                        }
                    }
                }
            }
            waitForIdle()
            // Decorative: the layer has no content description, text or children in the semantics tree.
            val layer = onNodeWithTag(REMOTE_CARET_LAYER_TAG).fetchSemanticsNode()
            assertTrue(layer.children.isEmpty() && layer.config.none { it.key.name == "ContentDescription" || it.key.name == "Text" })

            onNodeWithTag(PresenceTags.FACEPILE).performClick()
            waitForIdle()
            val goToAnna = hasContentDescription("Go to Anna Novak’s cursor, typing in a paragraph")
            onAllNodes(goToAnna).assertCountEquals(1)
            onAllNodes(hasTestTag(PresenceTags.goTo("mira"))).assertCountEquals(0)
            onAllNodes(hasTestTag(PresenceTags.goTo("ben")) and SemanticsMatcher.keyIsDefined(androidx.compose.ui.semantics.SemanticsProperties.ContentDescription)).assertCountEquals(1)

            onAllNodes(goToAnna)[0].performClick()
            waitForIdle()
            waitUntil(timeoutMillis = 5_000) { fixture.pageCarets.spotlight != null }
            assertEquals("anna", fixture.pageCarets.spotlight?.viewerId)
            assertEquals(null, fixture.pageCarets.goTo, "handled")
            onAllNodes(hasTestTag(PresenceTags.MENU)).assertCountEquals(0)
            // Where everyone is, for the list's sublines.
            assertEquals(io.hiki.app.presence.CaretPlace.ListItem, fixture.pageCarets.places["ben"])
            assertEquals(io.hiki.app.presence.CaretPlace.Heading("Timeline"), fixture.pageCarets.places["sam"])
            assertEquals(io.hiki.app.presence.CaretPlace.Table, fixture.pageCarets.places["lea"])
        } finally {
            fixture.close()
        }
    }
}
