package io.hiki.app.sharing

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.ShareSymbols
import io.hiki.app.ui.menu.HikiMenu

/*
 * A link row's ⋮ (ui-share.md §1.7 "Row menus", the user 2026-12-02): every link row, in the share dialog, the type
 * dialog and Workspace settings → Sharing → Share links, ends with a ⋮ icon button right after its level button. The
 * level button holds only levels (and, for an inherited link, Exclude / Include again: they are access); the ⋮ holds
 * everything else in this order: Link settings, Copy link, Open page, Open sharing of <page>, Reset link, and Revoke
 * (danger, in its own last group). Each place lists the items that apply there.
 */

/** One item of a link row's ⋮ menu. */
internal data class LinkMoreAction(
    val text: String,
    val onClick: () -> Unit,
    val supportingText: String? = null,
    val danger: Boolean = false,
    val testTag: String? = null,
)

/** The ⋮ icon button (40 dp, a 20 dp glyph, as the row's Copy) and its menu: [actions] in two groups, the danger one last. */
@Composable
internal fun LinkMoreButton(linkId: String, expanded: Boolean, onOpen: () -> Unit, onDismiss: () -> Unit, actions: List<LinkMoreAction>, modifier: Modifier = Modifier) {
    Box(modifier) {
        ShareIconButton(ShareSymbols.MoreVert, "More", onOpen, glyph = 20.dp, modifier = Modifier.testTag("share-link-more-$linkId"))
        HikiMenu(expanded = expanded, onDismissRequest = onDismiss) {
            val plain = actions.filterNot { it.danger }
            val dangerous = actions.filter { it.danger }
            if (plain.isNotEmpty()) {
                group {
                    plain.forEach { action ->
                        item(text = action.text, supportingText = action.supportingText, onClick = action.onClick, modifier = action.testTag?.let { Modifier.testTag(it) } ?: Modifier)
                    }
                }
            }
            if (dangerous.isNotEmpty()) {
                group {
                    dangerous.forEach { action ->
                        item(text = action.text, supportingText = action.supportingText, danger = true, onClick = action.onClick, modifier = action.testTag?.let { Modifier.testTag(it) } ?: Modifier)
                    }
                }
            }
        }
    }
}

/** "Reset link"'s supporting line, the same everywhere. */
internal const val RESET_LINK_SUPPORT = "New address; the old one stops working"
