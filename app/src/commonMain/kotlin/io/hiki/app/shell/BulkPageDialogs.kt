package io.hiki.app.shell

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.MaterialSymbols
import io.hiki.app.icons.PageIcons
import io.hiki.app.icons.SearchSymbols
import io.hiki.app.sharing.GroupOption
import io.hiki.app.sharing.ShareButtonGroup
import io.hiki.app.sidebar.BulkPageRules
import io.hiki.app.sidebar.DeleteMode
import io.hiki.app.sidebar.PageChangeAccess
import io.hiki.app.sidebar.PageId
import io.hiki.app.sidebar.PageTreeEdits
import io.hiki.app.sidebar.SidebarNode
import io.hiki.app.sidebar.pagesText

// The multiselect's dialogs (docs/ui-sidebar.md "Multiselect"; mockups/sidebar-multiselect sections 4 and 6).

/**
 * "Delete N pages?" (variant B, decided 2026-11-18): every picked page with subpages gets its own connected button group
 * (With subpages / Flatten, M3 ToggleButtons); "Apply to all" sets every row and shows their common choice (neither
 * pressed when mixed). Default: With subpages, as for one page. A page whose picked ancestor goes "With subpages" goes
 * along and has no choice; Flatten is off where the subpages could not move up (no edit access to the parent). Picks
 * the user may not trash are named first (decision 4). One Move to trash commits all, as one undo group.
 */
@Composable
internal fun DeletePagesDialog(
    tree: List<SidebarNode>,
    pageIds: Set<PageId>,
    access: PageChangeAccess,
    onConfirm: (Map<PageId, DeleteMode>) -> Unit,
    onDismiss: () -> Unit,
) {
    val plan = remember(tree, pageIds, access) { BulkPageRules.planDelete(tree, pageIds, access) }
    val choices = remember(pageIds) { mutableStateMapOf<PageId, DeleteMode>() }
    fun choiceOf(pageId: PageId) = choices[pageId] ?: DeleteMode.WithSubpages
    val choosable = plan.questions.filter { BulkPageRules.carriedBy(tree, plan.deletable, choices, it.pageId) == null }
    val common = choosable.map { question -> choiceOf(question.pageId) }.distinct().singleOrNull()
    val withoutSubpages = plan.deletable.filter { pageId -> plan.questions.none { it.pageId == pageId } }
        .mapNotNull { PageTreeEdits.find(tree, it)?.title }
    val defaultActionFocus = rememberDefaultActionFocus()
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(MaterialSymbols.DeleteSize24, contentDescription = null) },
        title = { Text("Delete ${pagesText(plan.deletable.size)}?", textAlign = TextAlign.Center) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                BulkPageRules.skipNotice(plan.skipped, plan.pickedCount)?.let { notice ->
                    Text(notice, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
                }
                Text(
                    "${if (plan.questions.size == 1) "1 of them has" else "${plan.questions.size} of them have"} subpages. Move their " +
                        "subpages to the trash too, or flatten: only the page goes to the trash and its subpages move up to its place.",
                )
                if (choosable.size > 1) {
                    DeleteChoiceRow(
                        title = "Apply to all",
                        supporting = null,
                        iconKey = null,
                        choice = common,
                        flattenAllowed = choosable.any { it.flattenAllowed },
                        enabled = true,
                        onChoose = { mode -> choosable.forEach { question -> if (mode == DeleteMode.WithSubpages || question.flattenAllowed) choices[question.pageId] = mode } },
                    )
                    HorizontalDivider()
                }
                LazyColumn(Modifier.heightIn(max = 280.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(plan.questions, key = { it.pageId.value }) { question ->
                        val carrier = BulkPageRules.carriedBy(tree, plan.deletable, choices, question.pageId)
                        val subpages = if (question.subpageCount == 1) "1 subpage" else "${question.subpageCount} subpages"
                        DeleteChoiceRow(
                            title = question.title,
                            supporting = when {
                                carrier != null -> "Goes with “${PageTreeEdits.find(tree, carrier)?.title.orEmpty()}”"
                                !question.flattenAllowed -> "$subpages · Flatten needs edit access to its parent"
                                else -> subpages
                            },
                            iconKey = question.iconKey,
                            choice = if (carrier != null) null else choiceOf(question.pageId),
                            flattenAllowed = question.flattenAllowed,
                            enabled = carrier == null,
                            onChoose = { mode -> choices[question.pageId] = mode },
                        )
                    }
                }
                if (withoutSubpages.isNotEmpty()) {
                    Text(
                        "${namesText(withoutSubpages)} ${if (withoutSubpages.size == 1) "has" else "have"} no subpages.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
        confirmButton = {
            FilledTonalButton(
                onClick = { onConfirm(choices.toMap()) },
                enabled = plan.deletable.isNotEmpty(),
                modifier = Modifier.focusRequester(defaultActionFocus),
            ) { Text("Move to trash") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** One row of [DeletePagesDialog]: the page (icon, title, supporting text) and its With subpages / Flatten group. */
@Composable
private fun DeleteChoiceRow(
    title: String,
    supporting: String?,
    iconKey: String?,
    choice: DeleteMode?,
    flattenAllowed: Boolean,
    enabled: Boolean,
    onChoose: (DeleteMode) -> Unit,
) {
    val colorScheme = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        if (iconKey != null || supporting != null) {
            Icon(PageIcons.forKey(iconKey, filled = false), contentDescription = null, tint = colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(12.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = colorScheme.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (supporting != null) {
                Text(supporting, style = MaterialTheme.typography.bodySmall, color = colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        Spacer(Modifier.width(12.dp))
        ShareButtonGroup(
            options = listOf(
                GroupOption<DeleteMode?>(DeleteMode.WithSubpages, "With subpages", icon = if (choice == DeleteMode.WithSubpages) SearchSymbols.Check else null, enabled = enabled),
                GroupOption<DeleteMode?>(DeleteMode.Flatten, "Flatten", icon = if (choice == DeleteMode.Flatten) SearchSymbols.Check else null, enabled = enabled && flattenAllowed),
            ),
            selected = choice,
            onSelect = { mode -> if (mode != null) onChoose(mode) },
        )
    }
}

/** "Inbox and Reading list", "Inbox, Roadmap and 3 more". */
private fun namesText(titles: List<String>): String {
    val quoted = titles.map { "“$it”" }
    return when {
        quoted.size == 1 -> quoted.single()
        quoted.size <= 3 -> quoted.dropLast(1).joinToString(", ") + " and " + quoted.last()
        else -> quoted.take(2).joinToString(", ") + " and ${quoted.size - 2} more"
    }
}
