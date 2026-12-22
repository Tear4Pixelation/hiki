package io.hiki.app.sidebar

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.WideNavigationRailItem
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.MaterialSymbols
import io.hiki.app.icons.PageIcons

/** One destination of the collapsed rail. */
internal data class CollapsedRailEntry(val pageId: PageId, val title: String, val iconKey: String?)

/**
 * The entries of the collapsed rail (spec "Collapsed rail"): the current page if it is not pinned,
 * then the pinned pages. "All pages" is appended by the UI.
 */
internal fun collapsedRailEntries(
    tree: List<SidebarNode>,
    pinnedPageIds: List<PageId>,
    currentPageId: PageId?,
): List<CollapsedRailEntry> {
    val pinnedEntries = pinnedPageIds.distinct().mapNotNull { pageId ->
        PageTreeEdits.find(tree, pageId)?.let { CollapsedRailEntry(it.id, it.title, it.iconKey) }
    }
    val currentEntry = currentPageId
        ?.takeIf { pageId -> pinnedEntries.none { it.pageId == pageId } }
        ?.let { PageTreeEdits.find(tree, it) }
        ?.let { CollapsedRailEntry(it.id, it.title, it.iconKey) }
    return listOfNotNull(currentEntry) + pinnedEntries
}

/**
 * The collapsed (96 dp) rail's content: menu toggle, then standard M3 rail items (56 × 32 indicator,
 * 12 sp label) for the current and pinned pages, then "All pages", which expands the rail. The FAB is
 * drawn by the container.
 */
@Composable
internal fun CollapsedRailContent(
    entries: List<CollapsedRailEntry>,
    currentPageId: PageId?,
    onOpen: (PageId) -> Unit,
    onExpandRail: () -> Unit,
    modifier: Modifier = Modifier,
    /** The workspace icon under the toggle and the avatar at the bottom (ui-app-identity.md §1, §5 "Collapsed rail"). */
    identity: SidebarIdentity? = null,
    /** Items above the pinned pages: the "Inbox" item with its badge (ui-inbox.md "Collapsed rail / medium"). */
    topItems: @Composable () -> Unit = {},
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier
            .fillMaxSize()
            .padding(top = SidebarMetrics.RailPaddingTop, bottom = SidebarMetrics.RailPaddingBottom),
    ) {
        RailIconButton(icon = MaterialSymbols.Menu, contentDescription = "Expand sidebar", onClick = onExpandRail)
        if (identity != null) identity.CollapsedWorkspaceButton(Modifier)
        Spacer(Modifier.height(SidebarMetrics.TopBarBottomMargin))
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(SidebarMetrics.CollapsedItemSpacing),
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(bottom = SidebarMetrics.ListBottomPadding),
        ) {
            topItems()
            for (entry in entries) {
                val isSelected = entry.pageId == currentPageId
                CollapsedRailItem(
                    title = entry.title,
                    selected = isSelected,
                    icon = {
                        Icon(
                            imageVector = PageIcons.forKey(entry.iconKey, filled = isSelected),
                            contentDescription = null,
                            modifier = Modifier.size(SidebarMetrics.TopBarIconSize),
                        )
                    },
                    onClick = { onOpen(entry.pageId) },
                )
            }
            CollapsedRailItem(
                title = "All pages",
                selected = false,
                icon = {
                    Icon(
                        imageVector = MaterialSymbols.AccountTree,
                        contentDescription = null,
                        modifier = Modifier.size(SidebarMetrics.TopBarIconSize),
                    )
                },
                onClick = onExpandRail,
            )
        }
        if (identity != null) {
            Spacer(Modifier.height(8.dp))
            identity.CollapsedUserButton(Modifier)
        }
    }
}

@Composable
internal fun CollapsedRailItem(
    title: String,
    selected: Boolean,
    icon: @Composable () -> Unit,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    WideNavigationRailItem(
        selected = selected,
        onClick = onClick,
        icon = icon,
        label = {
            Text(
                text = title,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis,
                textAlign = TextAlign.Center,
                modifier = Modifier.widthIn(max = SidebarMetrics.CollapsedItemWidth),
            )
        },
        railExpanded = false,
        // The stock item insets its indicator by a fixed 20 dp, i.e. it expects the full rail width.
        modifier = modifier.requiredWidth(SidebarMetrics.CollapsedRailWidth),
    )
}
