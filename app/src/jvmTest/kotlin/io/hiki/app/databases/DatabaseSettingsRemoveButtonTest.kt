package io.hiki.app.databases

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.PageEditor
import io.hiki.app.theme.HikiTheme
import io.hiki.core.databases.SortKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The settings dialog's remove (X) buttons keep their full size inside the dialog, even on a narrow window. */
@OptIn(ExperimentalTestApi::class)
class DatabaseSettingsRemoveButtonTest {

    @Test
    fun sortRemoveButtonIsAlwaysFullyVisibleOnAPhoneWidth() = runComposeUiTest {
        DatabasesFixture().open().use { fixture ->
            setContent {
                HikiTheme(darkTheme = false) {
                    PageEditor(
                        editor = fixture.editor,
                        pageTitle = { "Grades" },
                        onOpenPage = {},
                        onHistoryShortcut = { false },
                        contentPadding = PaddingValues(16.dp),
                        linkablePages = emptyList(),
                        storedTitle = "Grades",
                        modifier = Modifier.size(380.dp, 1000.dp),
                        header = {},
                    )
                }
            }
            waitUntil(timeoutMillis = 10_000) { fixture.block.result.rows.size == 5 }
            runOnIdle {
                fixture.block.updateQuery { it.copy(sorts = listOf(SortKey(fixture.field(fixture.assessment, fixture.grade)))) }
                fixture.block.openSettings(SettingsSection.Top)
            }
            waitForIdle()
            val dialog = onNodeWithTag(SETTINGS_DIALOG_TAG).getBoundsInRoot()
            val remove = onAllNodesWithContentDescription("Remove sort")[0].getBoundsInRoot()
            assertEquals(32.dp, remove.right - remove.left,"remove button keeps its 32 dp width")
            assertTrue(remove.right <= dialog.right, "X inside the dialog: ${remove.right} <= ${dialog.right}")
        }
    }
}
