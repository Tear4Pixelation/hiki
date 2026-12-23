package io.hiki.app.shell

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import io.hiki.app.theme.HikiTheme
import kotlin.test.Test
import kotlin.test.assertEquals

/** ⋮ of the phone's top bar: only what the page offers, each entry closing the menu. */
@OptIn(ExperimentalTestApi::class)
class PhonePageMenuUiTest {
    @Test
    fun offersThePagesActionsAndRunsThem() = runComposeUiTest {
        val ran = mutableListOf<String>()
        setContent {
            HikiTheme(darkTheme = false) {
                PhonePageMenu(
                    PhonePageActions(
                        onShare = { ran += "share" },
                        levelText = null,
                        comments = PhoneComments(3) { ran += "comments" },
                        onIterations = null,
                        people = null,
                    ),
                    UndoRedoState(canUndo = true, canRedo = false, onUndo = { ran += "undo" }, onRedo = { ran += "redo" }),
                )
            }
        }
        for (label in listOf("Share", "Comments", "Undo")) {
            onNodeWithTag(PHONE_PAGE_MENU_TAG).performClick()
            if (label == "Share") {
                onNodeWithText("3", useUnmergedTree = true).assertExists()
                onNodeWithText("Iterations").assertDoesNotExist()
                onNodeWithText("Redo").assertIsNotEnabled()
            }
            onNodeWithText(label).performClick()
            onNodeWithText("Redo").assertDoesNotExist()
        }
        assertEquals(listOf("share", "comments", "undo"), ran)
    }
}
