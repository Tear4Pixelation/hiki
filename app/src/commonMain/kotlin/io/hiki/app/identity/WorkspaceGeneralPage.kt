package io.hiki.app.identity

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PlainTooltip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TooltipAnchorPosition
import androidx.compose.material3.TooltipBox
import androidx.compose.material3.TooltipDefaults
import androidx.compose.material3.rememberTooltipState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import io.hiki.app.accounts.AccountBackend
import io.hiki.app.accounts.AccountCallResult
import io.hiki.app.accounts.AccountPage
import io.hiki.app.shell.iconQuotaText
import io.hiki.app.accounts.IconChange
import io.hiki.app.accounts.IconCrop
import io.hiki.app.accounts.IconProblem
import io.hiki.app.accounts.WorkspaceEntry
import io.hiki.app.accounts.initialsOf
import io.hiki.app.settings.SettingIds
import io.hiki.app.settings.settingAnchor
import io.hiki.app.icons.DatabaseSymbols
import io.hiki.app.icons.IdentitySymbols
import io.hiki.app.icons.PropertySymbols
import io.hiki.app.ui.snackbar.LocalHikiSnackbars
import androidx.compose.foundation.clickable
import io.hiki.core.accounts.SourceImages
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

// Workspace settings → General (ui-app-identity.md §3): the name and the workspace icon (upload, square crop, remove),
// with the server image's rules (1 MB, PNG/JPEG/WebP by magic bytes, no SVG). The app decodes the file, crops the
// square and scales it to 256 × 256 itself and uploads the pixels; the server writes the PNG (deploy.md D1,
// IconPreparation.kt).

/** An image chosen for the icon (upright), with the square crop's position along its longer side (0 = start, 1 = end). */
internal class ChosenImage(val name: String, val bytes: ByteArray, val bitmap: ImageBitmap) {
    var cropFraction by mutableFloatStateOf(0.5f)

    /** The square crop in the image's pixels. */
    fun crop(): IconCrop {
        val side = minOf(bitmap.width, bitmap.height)
        val travel = maxOf(bitmap.width, bitmap.height) - side
        val along = (travel * cropFraction).roundToInt()
        return if (bitmap.width >= bitmap.height) IconCrop(along, 0, side) else IconCrop(0, along, side)
    }
}

/** The error line for a refused icon (ui-app-identity.md §3 "Errors", the server's refusals). */
internal fun iconProblemText(problem: IconProblem, bytes: Long?): String = when (problem) {
    IconProblem.TooLarge -> "That file is ${bytes?.let(::fileSizeText) ?: "over 1 MB"}. Use an image up to 1 MB"
    IconProblem.Svg -> "Use a PNG, JPEG or WebP image (that was an SVG)"
    IconProblem.UnsupportedType -> "Use a PNG, JPEG or WebP image"
    IconProblem.TooManyPixels -> "That image is too large. Use one up to 8000 × 8000 pixels"
    IconProblem.Undecodable -> "That file isn't a readable image"
    // The page itself names the workspace (iconQuotaText); this is the fallback without a name.
    IconProblem.QuotaExceeded -> "This workspace is full, so the image can\u2019t be uploaded."
    IconProblem.Unknown -> "That image couldn't be used. Try another"
}

/**
 * The General page of the open workspace: "Workspace" (the Name field, saved on blur or Enter) and "Icon" (no image /
 * crop / uploading / image set, errors below the group, the preview row last). Read-only for non-admins.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun WorkspaceGeneralPage(
    backend: AccountBackend,
    platform: IdentityPlatform?,
    compact: Boolean,
    /** Tests and previews: start with this image chosen (the crop state) or this error line. */
    initialChosen: ChosenImage? = null,
    initialIconError: String? = null,
    initialMakeRoomUrl: String? = null,
) {
    val identity by backend.currentIdentity.collectAsState()
    val switcher by backend.switcher.collectAsState()
    val servers by backend.servers.collectAsState()
    val current = identity ?: return
    val workspaceId = current.workspace.id
    val entry: WorkspaceEntry? = switcher.firstOrNull { it.server.accountKey == current.accountKey }?.let { section ->
        section.listedWorkspaces.firstOrNull { it.id == workspaceId }
    }
    val server = servers.firstOrNull { it.accountKey == current.accountKey }
    // Every kind of server serves the name and icon routes: hosted and web accounts for the workspace's Admins, local
    // mode (this computer's built-in server, a `sync.properties` one) for its owner, who is the Admin.
    val canEdit = workspaceId != null && entry?.role == "admin" && server != null
    val scope = rememberCoroutineScope()
    val snackbars = LocalHikiSnackbars.current
    val name = current.workspace.name

    var nameText by remember(workspaceId, name) { mutableStateOf(name) }
    var nameError by remember(workspaceId) { mutableStateOf<String?>(null) }
    var nameFocused by remember { mutableStateOf(false) }
    fun saveName() {
        val trimmed = nameText.trim()
        if (!canEdit || workspaceId == null || trimmed == name) return
        if (trimmed.isEmpty()) {
            nameError = "Enter a name"
            return
        }
        scope.launch {
            nameError = when (val result = backend.renameWorkspace(current.accountKey, workspaceId, trimmed)) {
                is AccountCallResult.Done -> null
                is AccountCallResult.Refused -> if (result.error == "invalidName") "Use up to 100 characters, without line breaks" else "Only workspace admins can rename it"
                is AccountCallResult.SignedOut -> "Sign in again to rename it"
                AccountCallResult.Unavailable -> "Can't reach ${current.serverName} right now"
                AccountCallResult.NoAccount -> "This workspace can't be renamed here"
            }
        }
    }

    var chosen by remember(workspaceId) { mutableStateOf(initialChosen) }
    var uploading by remember(workspaceId) { mutableStateOf(false) }
    var iconError by remember(workspaceId) { mutableStateOf(initialIconError) }
    // A full workspace (ui-storage.md): server admins get "Make room" (the admin panel's storage page) beside the error.
    var makeRoomUrl by remember(workspaceId) { mutableStateOf(initialMakeRoomUrl) }
    val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
    val savedImage = rememberWorkspaceImage(backend, current.accountKey, workspaceId, current.workspace.iconHash)
    val hasIcon = current.workspace.iconHash != null

    fun choose() {
        val picker = platform ?: return
        scope.launch {
            val picked = picker.pickImage() ?: return@launch
            iconError = null
            makeRoomUrl = null
            // The header first (size, type, pixel budget): a decompression bomb never reaches the decoder.
            val refusal = SourceImages.refusalOf(picked.bytes, picked.size)
            if (refusal != null) {
                iconError = iconProblemText(IconProblem.of(refusal), picked.size)
            } else {
                val bitmap = withContext(Dispatchers.Default) { decodePickedImage(picked.bytes) }
                if (bitmap == null) iconError = iconProblemText(IconProblem.Undecodable, null) else chosen = ChosenImage(picked.name, picked.bytes, bitmap)
            }
        }
    }

    fun upload() {
        val image = chosen ?: return
        if (workspaceId == null) return
        scope.launch {
            uploading = true
            iconError = null
            makeRoomUrl = null
            val result = try {
                val upload = withContext(Dispatchers.Default) { prepareIconUpload(image.bitmap, image.crop()) }
                backend.setWorkspaceIcon(current.accountKey, workspaceId, upload)
            } finally {
                uploading = false
            }
            when (result) {
                is IconChange.Done -> chosen = null
                // Quota: the crop stays open (Cancel / Use image) so the same image can go once there's room.
                is IconChange.Refused -> if (result.problem == IconProblem.QuotaExceeded) {
                    val serverAdmin = server?.account?.isServerAdmin == true
                    iconError = iconQuotaText(name, serverAdmin)
                    makeRoomUrl = if (serverAdmin) backend.browserPageUrl(current.accountKey, AccountPage.AdminStorage) else null
                } else {
                    iconError = iconProblemText(result.problem, result.bytes)
                }
                IconChange.NotAllowed -> iconError = "Only workspace admins can change the icon"
                is IconChange.SignedOut -> iconError = "Sign in again to change the icon"
                IconChange.Unavailable -> iconError = "Can't reach ${current.serverName} right now. Try again"
            }
        }
    }

    fun remove() {
        if (workspaceId == null) return
        scope.launch {
            uploading = true
            val result = try {
                backend.removeWorkspaceIcon(current.accountKey, workspaceId)
            } finally {
                uploading = false
            }
            when (result) {
                is IconChange.Done -> snackbars?.show("Icon removed. The initials stand in", actionLabel = null)
                IconChange.Unavailable -> iconError = "Can't reach ${current.serverName} right now. Try again"
                else -> iconError = "The icon couldn't be removed"
            }
        }
    }

    // ui-settings-split.md §2.4: a workspace on this computer (local mode) has no members, storage or Sharing page.
    val local = server?.kind == io.hiki.app.accounts.ServerKind.Embedded || server?.kind == io.hiki.app.accounts.ServerKind.Local
    Column(Modifier.fillMaxWidth().testTag("workspace-general")) {
        PageTitle(
            title = "General",
            subtitle = "$name · " + when {
                local -> "on this computer"
                current.organizationName != null -> "workspace in ${current.organizationName}"
                else -> "personal workspace"
            },
            compact = compact,
        )
        Spacer(Modifier.height(24.dp))
        GroupHeader("Workspace")
        if (canEdit) {
            SegmentedTextField(
                value = nameText,
                onValueChange = {
                    nameText = it
                    nameError = null
                },
                label = "Name",
                index = 0, count = 1,
                modifier = Modifier.settingAnchor(SettingIds.WORKSPACE_NAME),
                error = nameError,
                onSubmit = ::saveName,
                fieldModifier = Modifier
                    .onFocusChanged { focus ->
                        if (nameFocused && !focus.isFocused) saveName()
                        nameFocused = focus.isFocused
                    }
                    .testTag("workspace-name"),
            )
        } else {
            // Not an admin (§2.3): the name is plain text, the row's trailing text.
            ConnectedRow(
                index = 0, count = 1,
                headline = "Name",
                trailing = { Text(name, style = IdentityText.supporting(), color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, modifier = Modifier.testTag("workspace-name-text")) },
                modifier = Modifier.settingAnchor(SettingIds.WORKSPACE_NAME).testTag("workspace-name-row"),
            )
        }
        Spacer(Modifier.height(24.dp))
        GroupHeader("Icon", intro = if (canEdit) "PNG, JPEG or WebP, up to 1 MB." else null)
        val image = chosen
        val rowCount = 2 + (if (image != null) 1 else 0)
        SegmentedGroup(Modifier.settingAnchor(SettingIds.WORKSPACE_ICON)) {
            // The icon row.
            IconRow(
                index = 0, count = rowCount, compact = compact,
                avatar = {
                    if (image != null) {
                        CroppedAvatar(image, 64.dp, 16.dp)
                    } else {
                        WorkspaceAvatar(initialsOf(name), savedImage, WorkspaceAvatarSize.Large)
                    }
                },
                headline = when {
                    image != null -> image.name
                    hasIcon -> "Workspace image"
                    else -> "No image"
                },
                supporting = when {
                    image != null -> "${fileSizeText(image.bytes.size.toLong())} · shown as a square"
                    hasIcon -> "Shown as a square"
                    else -> "The initials stand in"
                },
                actions = {
                    when {
                        !canEdit -> TooltipBox(
                            positionProvider = TooltipDefaults.rememberTooltipPositionProvider(TooltipAnchorPosition.Above),
                            tooltip = { PlainTooltip { Text("Only workspace admins can change the icon") } },
                            state = rememberTooltipState(),
                        ) {
                            IconButton(onClick = {}, modifier = Modifier.semantics { contentDescription = "Only workspace admins can change the icon" }) {
                                Icon(DatabaseSymbols.Info, contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(20.dp))
                            }
                        }
                        image != null -> {
                            TextButton(onClick = { chosen = null; iconError = null; makeRoomUrl = null }, enabled = !uploading) { Text("Cancel") }
                            FilledTonalButton(onClick = ::upload, enabled = !uploading, modifier = Modifier.testTag("use-image")) { Text("Use image") }
                        }
                        hasIcon -> {
                            TextButton(onClick = ::remove, enabled = !uploading, modifier = Modifier.testTag("remove-icon")) { Text("Remove") }
                            FilledTonalButton(onClick = ::choose, enabled = !uploading) { Text("Replace") }
                        }
                        else -> FilledTonalButton(onClick = ::choose, enabled = !uploading && platform != null, modifier = Modifier.testTag("upload-image")) {
                            Icon(IdentitySymbols.Upload, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Upload image")
                        }
                    }
                },
            )
            if (image != null) CropPreview(image, index = 1, count = rowCount, enabled = !uploading)
            // The preview row: the 48 dp header and the 24 dp menu avatar exactly as they will look.
            PreviewRow(
                index = rowCount - 1, count = rowCount, name = name,
                avatar = { size -> if (image != null) CroppedAvatar(image, size.size, size.corner) else WorkspaceAvatar(initialsOf(name), savedImage, size) },
            )
        }
        if (uploading) {
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = 16.dp).testTag("icon-uploading"))
        }
        iconError?.let { error ->
            val roomUrl = makeRoomUrl
            if (roomUrl != null) {
                GroupErrorWithAction(error, "Make room", onAction = { uriHandler.openUri(roomUrl) }, modifier = Modifier.testTag("icon-error"))
            } else {
                GroupError(error, Modifier.testTag("icon-error"))
            }
        }
        // Storage (§2.3, ui-storage.md): workspace Admins and server admins, the only people the server tells.
        val serverAdmin = server?.account?.isServerAdmin == true
        if (!local && workspaceId != null && entry?.isGuest != true && (canEdit || serverAdmin)) {
            WorkspaceStorageSection(backend, current.accountKey, workspaceId, adminStorageUrl = if (serverAdmin) backend.browserPageUrl(current.accountKey, AccountPage.AdminStorage) else null)
        }
        // Organization (§2.3): the organization workspace's organization, a link for its Owners and Admins.
        val organization = switcher.firstOrNull { it.server.accountKey == current.accountKey }?.shared
        val organizationName = current.organizationName
        if (!local && organizationName != null) {
            Spacer(Modifier.height(24.dp))
            GroupHeader("Organization")
            val adminUrl = organization?.takeIf { it.administers }?.organizationId?.let { backend.organizationAdminUrl(current.accountKey, it) }
            ConnectedRow(
                index = 0, count = 1,
                headline = "Part of $organizationName",
                supporting = if (adminUrl != null) "Organization settings" else "Its Owners and Admins manage it",
                leading = { WorkspaceAvatar(initialsOf(organizationName), null, WorkspaceAvatarSize.Menu) },
                trailing = if (adminUrl != null) {
                    { Icon(PropertySymbols.ChevronRight, contentDescription = null, modifier = Modifier.size(20.dp)) }
                } else {
                    null
                },
                onClick = adminUrl?.let { url -> { uriHandler.openUri(url) } },
                modifier = Modifier.settingAnchor(SettingIds.WORKSPACE_ORGANIZATION).testTag("workspace-organization"),
            )
        }
        if (local) {
            // §2.4: sharing a local workspace means moving it to a server (accounts.md "Local mode"), later.
            Spacer(Modifier.height(24.dp))
            GroupHeader("Sharing")
            ConnectedRow(
                index = 0, count = 1,
                headline = "Share this workspace",
                supporting = "Move these pages to a server to share them",
                leading = { RowIconCircle(io.hiki.app.icons.ImageSymbols.CloudUpload) },
                trailing = { Tag("Later", MaterialTheme.colorScheme.tertiaryContainer, MaterialTheme.colorScheme.onTertiaryContainer) },
                modifier = Modifier.settingAnchor(SettingIds.WORKSPACE_SHARE_LOCAL).testTag("workspace-share-local"),
            )
        }
    }
}

/**
 * General → **Storage** (ui-settings-split.md §2.3, ui-storage.md): "Storage used · 412 MB of 1 GB" with a 4 dp linear
 * bar, `error` from 90 %; server admins get Free up space (the admin panel's storage page) there. Shown only when the
 * server answers (it answers workspace Admins and server admins).
 */
@Composable
private fun WorkspaceStorageSection(backend: AccountBackend, accountKey: String, workspaceId: String, adminStorageUrl: String?) {
    val storage by androidx.compose.runtime.produceState<io.hiki.core.accounts.WorkspaceStorage?>(null, accountKey, workspaceId) {
        value = (backend.workspaceStorage(accountKey, workspaceId) as? AccountCallResult.Done)?.value
    }
    val shown = storage ?: return
    val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
    val fraction = if (shown.limitsOn && shown.quotaBytes > 0) (shown.usedBytes.toFloat() / shown.quotaBytes).coerceIn(0f, 1f) else null
    val nearlyFull = fraction != null && fraction >= 0.9f
    Spacer(Modifier.height(24.dp))
    GroupHeader("Storage")
    Column(
        Modifier
            .fillMaxWidth()
            .settingAnchor(SettingIds.WORKSPACE_STORAGE)
            .clip(segmentShape(0, 1))
            .background(paneItemTone())
            .then(if (nearlyFull && adminStorageUrl != null) Modifier.clickable { uriHandler.openUri(adminStorageUrl) } else Modifier)
            .padding(16.dp)
            .testTag("workspace-storage"),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Storage used", style = IdentityText.headline(), color = MaterialTheme.colorScheme.onSurface)
                Text(
                    io.hiki.app.shell.storageUsageText(shown),
                    style = IdentityText.supporting(),
                    color = if (nearlyFull) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (nearlyFull && adminStorageUrl != null) {
                Text("Free up space", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
            }
        }
        if (fraction != null) {
            Spacer(Modifier.height(12.dp))
            LinearProgressIndicator(
                progress = { fraction },
                color = if (nearlyFull) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                modifier = Modifier.fillMaxWidth().height(4.dp).testTag("workspace-storage-bar"),
            )
        }
    }
}

/**
 * Workspace settings → **Sharing** (ui-settings-split.md §2.3, decided ★): Publishing (Allow publishing, the Public site
 * row, publish.md §11.5) and Agents (Agents allowed). Readable by every member; only workspace Admins change it.
 */
@Composable
internal fun WorkspaceSharingPage(backend: AccountBackend, compact: Boolean) {
    val identity by backend.currentIdentity.collectAsState()
    val switcher by backend.switcher.collectAsState()
    val servers by backend.servers.collectAsState()
    val current = identity ?: return
    val workspaceId = current.workspace.id
    val entry = switcher.firstOrNull { it.server.accountKey == current.accountKey }?.listedWorkspaces?.firstOrNull { it.id == workspaceId }
    val canEdit = workspaceId != null && entry?.role == "admin" && servers.any { it.accountKey == current.accountKey }
    val name = current.workspace.name
    Column(Modifier.fillMaxWidth().testTag("workspace-sharing")) {
        val settingsController = io.hiki.app.settings.LocalSettingsHost.current?.controller
        val linksShown = workspaceId != null && settingsController != null && settingsController.hints.workspaceHasMembers
        PageTitle(title = "Sharing", subtitle = if (linksShown) "$name · links, publishing and agents" else "$name · publishing and agents", compact = compact)
        if (linksShown && settingsController != null) {
            // ui-share.md §7: Share links, one level deeper (as a group under Members & Groups).
            Spacer(Modifier.height(24.dp))
            io.hiki.app.sharing.GroupHead("Links")
            io.hiki.app.sharing.ConnectedList {
                io.hiki.app.sharing.ShareListRow(
                    index = 0,
                    count = 1,
                    headline = "Share links",
                    supporting = androidx.compose.ui.text.AnnotatedString(if (canEdit) "Every link in $name, yours first" else "The links you created in $name"),
                    leading = { io.hiki.app.sharing.LeadTile(io.hiki.app.icons.ShareSymbols.Link, io.hiki.app.sharing.TileTone.Tertiary) },
                    trailing = { androidx.compose.material3.Icon(io.hiki.app.icons.ShareSymbols.ChevronRight, contentDescription = null, modifier = Modifier.size(20.dp)) },
                    onClick = { settingsController.navigate(io.hiki.app.settings.SettingsDestination.WorkspaceLinks) },
                    tall = true,
                    modifier = Modifier.testTag("workspace-sharing-links"),
                )
            }
            Spacer(Modifier.height(24.dp))
        }
        if (workspaceId != null) {
            AllowPublishingGroup(
                key = "${current.accountKey}/$workspaceId",
                canEdit = canEdit,
                workspaceName = name,
                organizationName = current.organizationName,
                load = { backend.publishingSetting(current.accountKey, workspaceId) },
                save = { allowed -> backend.setPublishingAllowed(current.accountKey, workspaceId, allowed) },
                serverName = current.serverName,
                publicSiteRow = true,
            )
        }
        val moveBackend = io.hiki.app.move.LocalMoveBackend.current
        if (moveBackend != null && workspaceId != null) {
            Spacer(Modifier.height(24.dp))
            AgentsAllowedGroup(moveBackend, workspaceId, canEdit, name)
        }
    }
}

/**
 * The workspace's **Allow publishing** switch (docs/publish.md §1 "Who may publish"; off by default, decided
 * 2026-11-28): workspace Admins turn it on; others see it read-only. When the server or the organization doesn't
 * allow publishing, the row is disabled and says why. Hidden where there's no publishing (servers without accounts).
 */
@Composable
internal fun AllowPublishingGroup(
    key: String,
    canEdit: Boolean,
    workspaceName: String,
    organizationName: String?,
    load: suspend () -> AccountCallResult<io.hiki.app.accounts.PublishingSetting>,
    save: suspend (Boolean) -> AccountCallResult<Unit>,
    serverName: String = "the server",
    /** Workspace settings → Sharing: the "Public site" row under the switch, opening Public site (publish.md §11.5). */
    publicSiteRow: Boolean = false,
) {
    // null: loading (nothing shown yet); NoAccount hides the group.
    var loaded by remember(key) { mutableStateOf<AccountCallResult<io.hiki.app.accounts.PublishingSetting>?>(null) }
    var error by remember(key) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(key) { loaded = load() }
    val result = loaded ?: return
    if (result is AccountCallResult.NoAccount) return
    val setting = (result as? AccountCallResult.Done)?.value
    Spacer(Modifier.height(24.dp))
    GroupHeader("Publishing")
    val rows = if (publicSiteRow) 2 else 1
    SegmentedGroup {
        io.hiki.app.settings.SwitchRow(
            settingId = SettingIds.WORKSPACE_ALLOW_PUBLISHING,
            index = 0,
            count = rows,
            headline = "Allow publishing",
            checked = setting?.allowed ?: false,
            onCheckedChange = onToggle@{ on ->
                val before = setting ?: return@onToggle
                loaded = AccountCallResult.Done(before.copy(allowed = on))
                error = null
                scope.launch {
                    val saved = save(on)
                    if (saved !is AccountCallResult.Done) {
                        loaded = AccountCallResult.Done(before)
                        error = when (saved) {
                            AccountCallResult.Unavailable -> "Can't reach $serverName right now. Try again"
                            is AccountCallResult.SignedOut -> "Sign in again to change this"
                            is AccountCallResult.Refused -> if (saved.error == "needsAdmin") "Only workspace admins can change this" else "Allow publishing couldn't be changed"
                            else -> "Allow publishing couldn't be changed"
                        }
                    }
                }
            },
            testTag = "workspace-allow-publishing",
            supporting = allowPublishingSupport(setting, canEdit, workspaceName, organizationName),
            enabled = canEdit && setting != null && setting.overruledBy == null,
        )
        if (publicSiteRow) {
            // docs/publish.md §11.5: the workspace's sites by address, one level deeper.
            val publicSite = io.hiki.app.settings.LocalPublicSite.current
            LaunchedEffect(publicSite) { publicSite?.ensureLoaded() }
            val sites = publicSite?.sites
            val defaultAddress = sites?.let { io.hiki.app.publish.defaultAddressLabel(it.defaultHost) }
            val controller = io.hiki.app.settings.LocalSettingsHost.current?.controller
            ConnectedRow(
                index = 1, count = rows,
                headline = "Public site",
                supporting = when {
                    sites == null || defaultAddress == null -> "Your published sites and their addresses"
                    sites.granted.isEmpty() -> "Published at $defaultAddress"
                    else -> "Published at ${sites.granted.joinToString(", ") { it.host }} and $defaultAddress"
                },
                leading = { RowIconCircle(IdentitySymbols.Public) },
                trailing = if (publicSite != null) ({ Icon(PropertySymbols.ChevronRight, contentDescription = null, modifier = Modifier.size(20.dp)) }) else null,
                onClick = if (publicSite != null && controller != null) ({ controller.navigate(io.hiki.app.settings.SettingsDestination.WorkspacePublicSite) }) else null,
                modifier = Modifier.settingAnchor(SettingIds.WORKSPACE_PUBLIC_SITE).testTag("workspace-public-site"),
            )
        }
    }
    error?.let { GroupError(it, Modifier.testTag("allow-publishing-error")) }
}

/** The switch's supporting line: what it means, why it's disabled (server, organization) and who may change it. */
internal fun allowPublishingSupport(setting: io.hiki.app.accounts.PublishingSetting?, canEdit: Boolean, workspaceName: String, organizationName: String?): String {
    if (setting == null) return "Can't load this setting right now."
    when (setting.overruledBy) {
        io.hiki.core.publish.PublishAvailabilities.SERVER_OFF ->
            return "This server doesn't allow publishing. Its administrators can turn on Allow publishing."
        io.hiki.core.publish.PublishAvailabilities.ORGANIZATION_OFF ->
            return "${organizationName ?: "Your organization"} doesn't allow publishing. Its Admins can turn on Allow publishing."
    }
    val meaning = if (setting.allowed) {
        "Members with full access can publish pages to the web."
    } else {
        "Nobody can publish pages from $workspaceName. Sites already published stay online until they're unpublished."
    }
    return if (canEdit) meaning else "$meaning Only workspace admins can change this."
}

/**
 * The workspace's **Agents allowed** switch (move-across-workspaces.md §4.4, D4, decided 2026-11-24): a cap above every
 * page's entries, so no page can let an agent in while it is off. Admins change it; others see it read-only.
 */
@Composable
private fun AgentsAllowedGroup(backend: io.hiki.app.move.MoveBackend, workspaceId: String, canEdit: Boolean, workspaceName: String) {
    var allowed by remember(workspaceId) { mutableStateOf<Boolean?>(null) }
    var error by remember(workspaceId) { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(workspaceId) { allowed = backend.agentsAllowed(workspaceId) }
    GroupHeader("Agents")
    io.hiki.app.settings.SwitchRow(
        settingId = SettingIds.WORKSPACE_AGENTS_ALLOWED,
        index = 0,
        count = 1,
        headline = "Agents allowed",
        checked = allowed ?: true,
        onCheckedChange = { on ->
            val before = allowed
            allowed = on
            error = null
            scope.launch {
                val result = backend.setAgentsAllowed(workspaceId, on)
                if (result !is io.hiki.app.move.MoveCall.Done) {
                    allowed = before
                    error = when (result) {
                        io.hiki.app.move.MoveCall.Offline -> "Can't reach the server right now. Try again"
                        is io.hiki.app.move.MoveCall.Refused -> result.message
                        else -> "Agents allowed couldn't be changed"
                    }
                }
            }
        },
        testTag = "workspace-agents-allowed",
        supporting = agentsAllowedSupport(allowed, canEdit, workspaceName),
        enabled = canEdit && allowed != null,
    )
    error?.let { GroupError(it, Modifier.testTag("agents-allowed-error")) }
}

/** The switch's supporting line: what on and off mean, and who may change it. */
internal fun agentsAllowedSupport(allowed: Boolean?, canEdit: Boolean, workspaceName: String): String {
    val meaning = when (allowed) {
        null -> "Can't load this setting right now."
        true -> "People who may add agents can invite their own agents to pages they can edit in $workspaceName."
        false -> "No agent can open pages in $workspaceName, whatever a page is shared with. Pages moved here leave their agents behind."
    }
    return if (canEdit || allowed == null) meaning else "$meaning Only workspace admins can change this."
}

/** A page title (32/40 SemiBold, 28/36 on phones) and subtitle (14 sp, `onSurfaceVariant`), on the text edge. */
/** Extra space at the end of a page head (Settings: clear of the pane's close button, ui-settings.md §1). */
internal val LocalPageHeadEndInset = androidx.compose.runtime.staticCompositionLocalOf { 0.dp }

@Composable
internal fun PageTitle(title: String, subtitle: String?, compact: Boolean, breadcrumb: (@Composable () -> Unit)? = null, action: (@Composable () -> Unit)? = null) {
    Row(verticalAlignment = Alignment.Bottom, modifier = Modifier.fillMaxWidth().padding(end = LocalPageHeadEndInset.current)) {
        Column(Modifier.weight(1f)) {
            breadcrumb?.invoke()
            TitleBlock(title, subtitle?.let { androidx.compose.ui.text.AnnotatedString(it) }, compact = compact, headingFont = false)
        }
        action?.invoke()
    }
}

/** The icon row: the 64 dp avatar, two lines, and the buttons (on their own line, aligned to the end, on phones). */
@Composable
private fun IconRow(
    index: Int,
    count: Int,
    compact: Boolean,
    avatar: @Composable () -> Unit,
    headline: String,
    supporting: String,
    actions: @Composable () -> Unit,
) {
    val shape = segmentShape(index, count)
    Column(Modifier.fillMaxWidth().clip(shape).background(paneItemTone()).padding(16.dp).testTag("icon-row")) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            avatar()
            Spacer(Modifier.width(16.dp))
            Column(Modifier.weight(1f)) {
                Text(headline, style = IdentityText.headline(), color = MaterialTheme.colorScheme.onSurface, maxLines = 1)
                Text(supporting, style = IdentityText.supporting(), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (!compact) {
                Spacer(Modifier.width(16.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) { actions() }
            }
        }
        if (compact) {
            Spacer(Modifier.height(12.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End), modifier = Modifier.fillMaxWidth()) { actions() }
        }
    }
}

/** The chosen image drawn through its square crop, as an avatar of [size] with [corner] corners. */
@Composable
internal fun CroppedAvatar(image: ChosenImage, size: Dp, corner: Dp) {
    val crop = image.crop()
    Canvas(Modifier.size(size).clip(RoundedCornerShape(corner)).background(MaterialTheme.colorScheme.surfaceContainerHighest)) {
        drawImage(
            image.bitmap,
            srcOffset = IntOffset(crop.x, crop.y),
            srcSize = IntSize(crop.size, crop.size),
            dstSize = IntSize(this.size.width.roundToInt(), this.size.height.roundToInt()),
        )
    }
}

/**
 * The square crop preview: the whole image (at most 240 dp tall) with the square outlined in white and the outside
 * dimmed. The square is dragged along the longer side, or moved with ←/→ (↑/↓ for a tall image) like a slider.
 */
@Composable
private fun CropPreview(image: ChosenImage, index: Int, count: Int, enabled: Boolean) {
    val shape = segmentShape(index, count)
    val bitmap = image.bitmap
    val horizontal = bitmap.width >= bitmap.height
    BoxWithConstraints(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(Color.Black.copy(alpha = 0.85f))
            .padding(vertical = 16.dp)
            .testTag("crop-preview"),
    ) {
        val maxHeight = 240.dp
        val aspect = bitmap.width.toFloat() / bitmap.height
        val width = minOf(maxWidth - 32.dp, maxHeight * aspect)
        val height = width / aspect
        Canvas(
            Modifier
                .size(width, height)
                .focusable(enabled)
                .semantics {
                    contentDescription = "Square crop"
                    progressBarRangeInfo = ProgressBarRangeInfo(image.cropFraction, 0f..1f)
                    setProgress { value ->
                        image.cropFraction = value.coerceIn(0f, 1f)
                        true
                    }
                }
                .onKeyEvent { event ->
                    if (!enabled || event.type != KeyEventType.KeyDown) return@onKeyEvent false
                    val step = 0.05f
                    val delta = when (event.key) {
                        Key.DirectionLeft, Key.DirectionUp -> -step
                        Key.DirectionRight, Key.DirectionDown -> step
                        else -> return@onKeyEvent false
                    }
                    image.cropFraction = (image.cropFraction + delta).coerceIn(0f, 1f)
                    true
                }
                .pointerInput(image, enabled) {
                    if (!enabled) return@pointerInput
                    detectDragGestures { change, dragAmount ->
                        change.consume()
                        val travelPx = if (horizontal) size.width - size.height else size.height - size.width
                        if (travelPx > 0) {
                            val delta = (if (horizontal) dragAmount.x else dragAmount.y) / travelPx
                            image.cropFraction = (image.cropFraction + delta).coerceIn(0f, 1f)
                        }
                    }
                },
        ) {
            drawImage(bitmap, dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()))
            val side = minOf(size.width, size.height)
            val travel = maxOf(size.width, size.height) - side
            val along = travel * image.cropFraction
            val square = if (horizontal) Rect(Offset(along, 0f), Size(side, side)) else Rect(Offset(0f, along), Size(side, side))
            val dim = Path().apply {
                fillType = PathFillType.EvenOdd
                addRect(Rect(Offset.Zero, size))
                addRoundRect(androidx.compose.ui.geometry.RoundRect(square, CornerRadius(12.dp.toPx())))
            }
            drawPath(dim, Color.Black.copy(alpha = 0.55f))
            drawRoundRect(Color.White, square.topLeft, square.size, CornerRadius(12.dp.toPx()), style = Stroke(width = 2.dp.toPx()))
        }
    }
}

/** The preview row: the 48 dp sidebar header and the 24 dp menu avatar ("Sidebar and switcher"). */
@Composable
private fun PreviewRow(index: Int, count: Int, name: String, avatar: @Composable (WorkspaceAvatarSize) -> Unit) {
    val shape = segmentShape(index, count)
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().clip(shape).background(paneItemTone()).padding(horizontal = 16.dp, vertical = 8.dp).testTag("icon-preview"),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.height(48.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surfaceContainer).padding(start = 8.dp, end = 16.dp),
        ) {
            avatar(WorkspaceAvatarSize.Header)
            Spacer(Modifier.width(12.dp))
            Text(name, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurface, maxLines = 1)
        }
        Spacer(Modifier.width(16.dp))
        avatar(WorkspaceAvatarSize.Menu)
        Spacer(Modifier.width(12.dp))
        Text("Sidebar and switcher", style = IdentityText.supporting(), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
