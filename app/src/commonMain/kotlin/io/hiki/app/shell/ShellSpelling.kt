package io.hiki.app.shell

import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.dp
import io.hiki.app.comments.CommentsTooltip
import io.hiki.app.editor.spelling.PageSpelling
import io.hiki.app.editor.spelling.currentEditorSettings
import io.hiki.app.editor.spelling.isAvailable
import io.hiki.app.icons.SpellingSymbols

/** The shell's side of spelling (docs/ui-spelling.md "Sidebar"): the open page's, and whether its sidebar is open. */
@Stable
class ShellSpelling {
    /** The open page's spelling, registered by the page while it shows. */
    var current: PageSpelling? by mutableStateOf(null)
        internal set

    var panelOpen: Boolean by mutableStateOf(false)
        private set

    /** Opens the settings of spelling; null where there are none. */
    var openSettings: (() -> Unit)? by mutableStateOf(null)

    /** The last page's number: the button keeps its place while the next page opens. */
    internal var lastCount: Int? = null

    /** F7, the button, the palette and the phone's ⋮. False if the open page isn't checked. */
    fun toggle(): Boolean {
        if (panelOpen) {
            close()
            return true
        }
        val spelling = current?.takeIf { it.isAvailableNow() } ?: return false
        spelling.selectFirst()
        panelOpen = true
        return true
    }

    fun close(returnFocus: Boolean = true) {
        if (!panelOpen) return
        panelOpen = false
        val spelling = current ?: return
        spelling.selected = null
        if (returnFocus) spelling.editor.requestFieldFocus()
    }
}

val LocalShellSpelling = staticCompositionLocalOf<ShellSpelling?> { null }

internal const val SPELLING_BUTTON_TAG = "spelling-top-bar-button"

/** The open page's spelling while the page is checked, else null. */
@Composable
internal fun ShellSpelling.available(): PageSpelling? = current?.let { spelling -> spelling.takeIf { it.isAvailable(currentEditorSettings(it.editor)) } }

/** What a screen reader says for the button and the phone's entry. */
internal fun spellingLabel(count: Int): String = "Spelling, " + if (count == 1) "1 mistake" else "$count mistakes"

/**
 * The top bar's `spellcheck` with the number of mistakes on the whole page (none at 0). [keepsPlace]: the next page is
 * still opening, so the last number stays.
 */
@Composable
internal fun SpellingTopBarButton(shell: ShellSpelling, keepsPlace: Boolean) {
    val spelling = shell.available()
    val count = spelling?.session?.pageIssues?.collectAsState()?.value?.size ?: shell.lastCount?.takeIf { keepsPlace && shell.current == null } ?: return
    SideEffect { shell.lastCount = count }
    val colors = MaterialTheme.colorScheme
    CommentsTooltip("Spelling (F7)") {
        TextButton(
            onClick = { shell.toggle() },
            modifier = Modifier.padding(end = 4.dp).height(40.dp).testTag(SPELLING_BUTTON_TAG).semantics {
                contentDescription = spellingLabel(count)
                stateDescription = if (shell.panelOpen) "Open" else "Closed"
            },
            contentPadding = PaddingValues(horizontal = 12.dp),
            colors = ButtonDefaults.textButtonColors(
                containerColor = if (shell.panelOpen) colors.secondaryContainer else Color.Transparent,
                contentColor = if (shell.panelOpen) colors.onSecondaryContainer else colors.onSurfaceVariant,
            ),
        ) {
            Icon(SpellingSymbols.Spellcheck, contentDescription = null, modifier = Modifier.size(20.dp))
            if (count > 0) Text(count.toString(), style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(start = 8.dp).clearAndSetSemantics { })
        }
    }
}
