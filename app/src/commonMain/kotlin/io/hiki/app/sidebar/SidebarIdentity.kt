package io.hiki.app.sidebar

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp

/**
 * The identity parts of the sidebar and the content area (hiki/docs/ui-app-identity.md): the workspace button in the
 * header (its icon top left, header order A), the user row at the bottom, their collapsed-rail forms, and the
 * signed-out banner under the content's top bar. The app builds one from the accounts backend; previews and tests
 * without accounts use [PlainSidebarIdentity].
 */
interface SidebarIdentity {
    /** The header's workspace button (icon, name, `unfold_more`) and its switcher. [railContentWidth]: for the menu. */
    @Composable
    fun WorkspaceButton(railContentWidth: Dp, modifier: Modifier)

    /** The collapsed rail's workspace icon as a 48 dp round button (its switcher opens beside the rail). */
    @Composable
    fun CollapsedWorkspaceButton(modifier: Modifier)

    /** The footer's user row (pinned below the pages; nothing without an account backend). */
    @Composable
    fun UserRow(modifier: Modifier)

    /** The collapsed rail's avatar button with its badge. */
    @Composable
    fun CollapsedUserButton(modifier: Modifier)

    /** The "Sync stopped" banner under the content's top bar, or nothing. */
    @Composable
    fun ColumnScope.ContentBanner(horizontalPadding: Dp)

    /** Dialogs the identity parts open (sign out, sign in again, new workspace), drawn by the shell over everything. */
    @Composable
    fun Overlays()

    /**
     * The rail's pages section title: "Pages", or "Shared with you" in the scoped link view (ui-share.md §4, M8.5).
     */
    val pagesSectionTitle: String get() = "Pages"

    /** False in the scoped link view (§4): no Trash row and no "+" for a new top-level page. */
    val showsWorkspaceActions: Boolean get() = true

    /**
     * The rail's **Shared with me** section under the pages (ui-groups.md §5.4, ui-share.md §4 "Signed-in holder"):
     * shared workspaces, kept links and "1 hidden"; nothing when there are none. Default: nothing.
     */
    @Composable
    fun SharedWithMe() = Unit

    /**
     * The server a PDF export's Organization slot names (docs/pdf-export-options.md "As decided" 10): its name and
     * icon, for a full member of the open workspace only; null for guests, local use and no server. Default: none.
     */
    suspend fun exportOrganization(): io.hiki.app.export.ExportOrganization? = null

    /**
     * Who the viewer is for the "workspace full" notice (ui-storage.md "Roles"): member, server admin (with the admin
     * panel's storage page for **Make room**) or guest. Default: a member.
     */
    @Composable
    fun storageFullViewer(): io.hiki.app.shell.StorageFullViewer = io.hiki.app.shell.StorageFullViewer.Member

    /**
     * The full workspace's **Storage** figure ("1.02 GB of 1 GB") while [workspaceFull], for viewers the server gives it
     * to (workspace Admins and server admins: they see everything in it); null for everyone else, and by default.
     */
    @Composable
    fun workspaceStorageText(workspaceFull: Boolean): String? = null

    /**
     * The admin panel's address for a server admin of the open workspace's server ("The server needs an update" →
     * Open admin panel, docs/update-flow.md §4.4); null for everyone else, and by default.
     */
    @Composable
    fun serverAdminPanelUrl(): String? = null
}

/** Opens the sync indicator's details dialog (the account menu's status item, the banner's Details); set by the shell. */
val LocalOpenSyncDetails = staticCompositionLocalOf<(() -> Unit)?> { null }

/** No accounts (previews, tests, the web app for now): the workspace's [name] with its initials, no menus, no footer. */
class PlainSidebarIdentity(private val name: String) : SidebarIdentity {
    @Composable
    override fun WorkspaceButton(railContentWidth: Dp, modifier: Modifier) {
        WorkspaceHeaderButton(name = name, image = null, onClick = null, expanded = false, modifier = modifier)
    }

    @Composable
    override fun CollapsedWorkspaceButton(modifier: Modifier) {
        CollapsedWorkspaceIcon(name = name, image = null, onClick = null, modifier = modifier)
    }

    @Composable
    override fun UserRow(modifier: Modifier) = Box(modifier)

    @Composable
    override fun CollapsedUserButton(modifier: Modifier) = Box(modifier)

    @Composable
    override fun ColumnScope.ContentBanner(horizontalPadding: Dp) = Unit

    @Composable
    override fun Overlays() = Unit
}
