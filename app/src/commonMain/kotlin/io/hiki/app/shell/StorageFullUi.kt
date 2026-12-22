package io.hiki.app.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.hiki.app.icons.MaterialSymbols

// A full workspace (hiki/docs/ui-storage.md, approved 2026-11-18, alternative A): the banner at the top of the content
// pane, the sync indicator's "Workspace full" state and its details, per role. The texts live here so the banner, the
// details dialog and the icon upload say the same thing.

/** Who looks at a full workspace (ui-storage.md "Roles"). Workspace admins can't change quotas: they are members here. */
enum class StorageFullRole { Member, ServerAdmin, Guest }

/** What the identity knows for the notice: the [role], and the admin panel's storage page for server admins. */
data class StorageFullViewer(val role: StorageFullRole, val adminStorageUrl: String? = null) {
    companion object {
        val Member = StorageFullViewer(StorageFullRole.Member)
    }
}

/** The notice's actions, in the order they show. */
enum class StorageFullAction(val label: String) {
    /** The "Free up space" dialog (largest pages, Empty trash); see [FREE_UP_SPACE_AVAILABLE]. */
    FreeUpSpace("Free up space"),

    /** Copies [askAdminMessage] and says so in a snackbar ([ASK_ADMIN_COPIED_TEXT]); nobody is notified. */
    AskAdmin("Ask an admin"),

    /** Opens `/admin/storage` in the browser (server admins; an in-app dialog later). */
    MakeRoom("Make room"),

    /** The sync details dialog (guests: their only action). */
    Details("Details"),
}

/**
 * "Free up space" is offered since trash purging exists ("Empty trash" / "Delete forever", `page.purge`, which a full
 * workspace accepts and which lowers its usage). For now it opens the trash, where both live; the dialog with the
 * largest pages (ui-storage.md) comes later.
 */
internal const val FREE_UP_SPACE_AVAILABLE: Boolean = true

/** The actions [role] gets (ui-storage.md "Roles", with "Free up space" behind [freeUpSpaceAvailable]). */
internal fun storageFullActions(role: StorageFullRole, freeUpSpaceAvailable: Boolean = FREE_UP_SPACE_AVAILABLE): List<StorageFullAction> =
    when (role) {
        StorageFullRole.Guest -> listOf(StorageFullAction.Details)
        StorageFullRole.ServerAdmin -> listOfNotNull(StorageFullAction.FreeUpSpace.takeIf { freeUpSpaceAvailable }, StorageFullAction.MakeRoom)
        StorageFullRole.Member -> listOfNotNull(StorageFullAction.FreeUpSpace.takeIf { freeUpSpaceAvailable }, StorageFullAction.AskAdmin)
    }

/** "Ontic Labs is full". */
internal fun storageFullTitle(workspaceName: String): String = "$workspaceName is full"

/** "Your 4 changes stay on this device and sync once there's room. Deleting still syncs." (guests: no deleting). */
internal fun storageFullBody(pendingChanges: Int, role: StorageFullRole): String {
    val kept = when (pendingChanges) {
        0 -> "Changes stay on this device and sync once there’s room."
        1 -> "Your 1 change stays on this device and syncs once there’s room."
        else -> "Your $pendingChanges changes stay on this device and sync once there’s room."
    }
    return if (role == StorageFullRole.Guest) kept else "$kept Deleting still syncs."
}

/** The sync indicator's tooltip in the full state. */
internal fun storageFullTooltip(workspaceName: String): String = "$workspaceName is full: changes are kept on this device"

/** The details dialog's sentence. */
internal fun storageFullDetailsText(workspaceName: String, pendingChanges: Int, role: StorageFullRole): String =
    "$workspaceName has reached its storage limit. ${storageFullBody(pendingChanges, role)}"

/** The message "Ask an admin" copies. */
internal fun askAdminMessage(workspaceName: String, serverHost: String?): String =
    (if (serverHost != null) "$workspaceName on $serverHost" else workspaceName) + " is full; could you raise its storage limit?"

/** The snackbar after "Ask an admin": copying notifies nobody, and the text says so (the user, 2026-11-18). */
internal const val ASK_ADMIN_COPIED_TEXT = "Message for an admin copied. No admin has been notified — send it to one yourself"

/** The icon upload's inline error when the workspace is full (server admins get a "Make room" button beside it). */
internal fun iconQuotaText(workspaceName: String, serverAdmin: Boolean): String =
    if (serverAdmin) {
        "$workspaceName is full, so the image can’t be uploaded."
    } else {
        // "Free up space or ask a server admin." once Free up space ships (FREE_UP_SPACE_AVAILABLE).
        "$workspaceName is full, so the image can’t be uploaded. Ask a server admin to make room."
    }

/**
 * The details dialog's **Storage** row (ui-storage.md): "1.02 GB of 1 GB"; with the workspace's own No limit
 * "88 MB · No limit"; with storage limits off the usage alone ("1.02 GB"). The server sends the numbers only to
 * workspace Admins and server admins, so members and guests never get a row.
 */
internal fun storageUsageText(storage: io.hiki.core.accounts.WorkspaceStorage): String {
    val used = formatStorageBytes(storage.usedBytes)
    return when {
        !storage.limitsOn -> used
        storage.quotaBytes <= 0 -> "$used · No limit"
        else -> "$used of ${formatStorageBytes(storage.quotaBytes)}"
    }
}

/** "1.02 GB", "1 GB", "88 MB", "512 KB", "0 B": decimal units as `/admin/storage`, two decimals at most for GB and TB. */
internal fun formatStorageBytes(bytes: Long): String {
    if (bytes < 1_000) return "$bytes B"
    val units = listOf("KB" to 1e3, "MB" to 1e6, "GB" to 1e9, "TB" to 1e12)
    val (unit, size) = units.last { (_, unitSize) -> bytes >= unitSize }
    val value = bytes / size
    if (unit == "KB" || unit == "MB") return "${kotlin.math.round(value).toLong()} $unit"
    val hundredths = kotlin.math.round(value * 100).toLong()
    val decimals = (hundredths % 100).toString().padStart(2, '0').trimEnd('0')
    return "${hundredths / 100}${if (decimals.isEmpty()) "" else ".$decimals"} $unit"
}

/** The account menu's "Workspace full" item's trailing text: "4 changes waiting on this device" (null: none waiting). */
internal fun workspaceFullMenuText(pendingChanges: Int): String? = when (pendingChanges) {
    0 -> null
    1 -> "1 change waiting on this device"
    else -> "$pendingChanges changes waiting on this device"
}

/** "https://hiki.onticlabs.io/" → "hiki.onticlabs.io" (for the copied message). */
internal fun serverHostOf(serverUrl: String?): String? =
    serverUrl?.substringAfter("://")?.substringBefore('/')?.takeIf { it.isNotBlank() }

/** The storage-full state the shell provides to its content panes (null: not full). */
internal class StorageFullNotice(
    val workspaceName: String,
    val pendingChanges: Int,
    val viewer: StorageFullViewer,
    /** The details' **Storage** figure ([storageUsageText]); null for viewers the server doesn't give it to. */
    val storageUsage: String? = null,
    val onAction: (StorageFullAction) -> Unit,
) {
    val actions: List<StorageFullAction> get() = storageFullActions(viewer.role)
}

internal val LocalStorageFullNotice = compositionLocalOf<StorageFullNotice?> { null }

/** The banner under the content's top bar while the workspace is full; nothing otherwise. */
@Composable
internal fun StorageFullBannerSlot(horizontalPadding: Dp, stacked: Boolean) {
    val notice = LocalStorageFullNotice.current ?: return
    StorageFullBanner(
        title = storageFullTitle(notice.workspaceName),
        body = storageFullBody(notice.pendingChanges, notice.viewer.role),
        actions = notice.actions,
        onAction = notice.onAction,
        stacked = stacked,
        modifier = Modifier.padding(horizontal = horizontalPadding).padding(top = 4.dp, bottom = 8.dp),
    )
}

/**
 * The banner (alternative A): `errorContainer`, 16 dp corners, `cloud_off` 24 dp, the title (16/24 medium) and the
 * sentence, the actions as text buttons at the end. The actions are **vertically centred in the surface** (the user,
 * 2026-11-18); on phones ([stacked]) they stack in a column that is itself centred. Not dismissible: it leaves by
 * itself when there's room.
 */
@Composable
internal fun StorageFullBanner(
    title: String,
    body: String,
    actions: List<StorageFullAction>,
    onAction: (StorageFullAction) -> Unit,
    stacked: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val content = colors.onErrorContainer
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(colors.errorContainer)
            .padding(start = if (stacked) 16.dp else 20.dp, end = 12.dp, top = 12.dp, bottom = 12.dp)
            .semantics { liveRegion = LiveRegionMode.Polite }
            .testTag("storage-full-banner"),
    ) {
        Row(Modifier.weight(1f)) {
            // The icon sits on the title's line.
            Icon(MaterialSymbols.CloudOffSize24, contentDescription = null, tint = content, modifier = Modifier.padding(top = 4.dp).size(24.dp))
            Spacer(Modifier.width(if (stacked) 12.dp else 16.dp))
            Column(Modifier.weight(1f).padding(vertical = 4.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Medium), color = content)
                Text(body, style = MaterialTheme.typography.bodyMedium, color = content)
            }
        }
        if (actions.isNotEmpty()) {
            Spacer(Modifier.width(if (stacked) 12.dp else 16.dp))
            val buttonColors = ButtonDefaults.textButtonColors(contentColor = content)
            val buttons: @Composable () -> Unit = {
                actions.forEach { action ->
                    TextButton(onClick = { onAction(action) }, colors = buttonColors, modifier = Modifier.testTag("storage-full-action-${action.name}")) {
                        Text(action.label)
                    }
                }
            }
            if (stacked) {
                Column(horizontalAlignment = Alignment.End, modifier = Modifier.testTag("storage-full-actions")) { buttons() }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically, modifier = Modifier.testTag("storage-full-actions")) { buttons() }
            }
        }
    }
}
