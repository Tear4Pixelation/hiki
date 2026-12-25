package io.hiki.app.shell

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.hiki.app.editor.menuIcon
import io.hiki.app.icons.CommentSymbols
import io.hiki.app.icons.EditorSymbols
import io.hiki.app.iterations.IterationSymbols
import io.hiki.app.icons.ShareSymbols
import io.hiki.app.icons.SpellingSymbols
import io.hiki.app.presence.FacepileModel
import io.hiki.app.presence.presenceGroups
import io.hiki.app.presence.presenceTargets
import io.hiki.app.ui.menu.HikiMenu
import io.hiki.app.ui.menu.HikiMenuPlacement

const val PHONE_PAGE_MENU_TAG = "phone-page-menu"

/** The people on the page and "Show others when I'm on a page" ([io.hiki.app.presence.PresenceFacepile]'s arguments). */
internal class PhonePeople(val model: FacepileModel, val showMe: Boolean, val onShowMeChange: ((Boolean) -> Unit)?)

/** The comments panel: how many threads are open, and opening or closing it. */
internal class PhoneComments(val openCount: Int, val onClick: () -> Unit)

/** Spelling's sheet: how many mistakes the page has, and opening it. */
internal class PhoneSpelling(val count: Int, val onClick: () -> Unit)

/** What the open page puts in the phone's ⋮; null entries aren't offered. [levelText]: "View only", "Can edit" (View as). */
internal class PhonePageActions(
    val onShare: (() -> Unit)?,
    val levelText: String?,
    val comments: PhoneComments?,
    val onIterations: (() -> Unit)?,
    val people: PhonePeople?,
    val spelling: PhoneSpelling? = null,
)

/**
 * ⋮ of the phone's top bar (docs/ui-formatting-bar.md "The phone's top bar"; mockup phone-bars.html, 2026-12-23):
 * everything but Sync, so the page's title has room.
 */
@Composable
internal fun PhonePageMenu(page: PhonePageActions, undoRedo: UndoRedoState) {
    var open by remember { mutableStateOf(false) }
    val targets = page.people?.let { presenceTargets(it.model) }.orEmpty()
    fun run(action: () -> Unit): () -> Unit = {
        open = false
        action()
    }
    Box {
        IconButton(onClick = { open = true }, modifier = Modifier.testTag(PHONE_PAGE_MENU_TAG)) {
            Icon(EditorSymbols.MoreVert, contentDescription = "More", modifier = Modifier.size(24.dp))
        }
        HikiMenu(expanded = open, onDismissRequest = { open = false }, placement = HikiMenuPlacement.BelowEndWithGap) {
            if (page.levelText != null || page.onShare != null || page.comments != null || page.onIterations != null || page.spelling != null) {
                group {
                    if (page.levelText != null) item(text = page.levelText, leadingIcon = menuIcon(ShareSymbols.Visibility), enabled = false, onClick = {})
                    if (page.onShare != null) item(text = "Share", leadingIcon = menuIcon(ShareSymbols.PersonAdd), onClick = run(page.onShare))
                    if (page.comments != null) {
                        item(
                            text = "Comments",
                            leadingIcon = menuIcon(CommentSymbols.Comment),
                            trailingText = page.comments.openCount.takeIf { it > 0 }?.toString(),
                            onClick = run(page.comments.onClick),
                        )
                    }
                    if (page.spelling != null) {
                        item(
                            text = "Spelling",
                            leadingIcon = menuIcon(SpellingSymbols.Spellcheck),
                            trailingText = page.spelling.count.takeIf { it > 0 }?.toString(),
                            onClick = run(page.spelling.onClick),
                        )
                    }
                    if (page.onIterations != null) item(text = "Iterations", leadingIcon = menuIcon(IterationSymbols.History), onClick = run(page.onIterations))
                }
            }
            group {
                item(text = "Undo", leadingIcon = menuIcon(EditorSymbols.Undo), enabled = undoRedo.canUndo, onClick = run(undoRedo.onUndo))
                item(text = "Redo", leadingIcon = menuIcon(EditorSymbols.Redo), enabled = undoRedo.canRedo, onClick = run(undoRedo.onRedo))
            }
            if (page.people != null) {
                presenceGroups(page.people.model, targets, page.people.showMe, page.people.onShowMeChange, onDismiss = { open = false })
            }
        }
    }
}
