package io.hiki.core.sync

import io.hiki.core.model.Block
import io.hiki.core.model.OperationId
import io.hiki.core.model.Page
import io.hiki.core.model.PagePreviewOverride
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.Row
import io.hiki.core.model.SavedView
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.TypeMembership
import io.hiki.core.operations.Operation
import io.hiki.core.operations.RejectionReason
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonClassDiscriminator

/**
 * Wire types of the sync API (docs/operations.md §6.2, accounts.md A18), shared by the server and the clients. All
 * paths live under [SyncApi.PREFIX].
 *
 * Since OPS_VERSION 14 a device pushes operations and receives **rows**: the row feed replaces the pull of confirmed
 * operations and the snapshot. No server sequence ever reaches a client; the feed's position is an opaque, sealed
 * cursor.
 */
object SyncApi {
    const val PREFIX: String = "/api/v1"
    const val OPERATIONS_PATH: String = "$PREFIX/operations"

    /** `GET` the row feed (A18): NDJSON [FeedLine]s from one consistent read. */
    const val FEED_PATH: String = "$PREFIX/feed"
    const val SYNC_SOCKET_PATH: String = "$PREFIX/sync"
    const val HEALTH_PATH: String = "$PREFIX/health"

    /**
     * The app's release (`HikiRelease.VERSION`) on sync requests (docs/update-flow.md §4.1), so the server can tell
     * which old apps still turn up; informative only, never a gate (the gate is the ops version).
     */
    const val APP_VERSION_HEADER: String = "Hiki-App-Version"

    /**
     * The app files a server offers for "Update Hiki" (docs/update-flow.md §4.4), when its admin put them in the data
     * directory's `downloads/`; `/api/v1/health`'s `downloads` names the ones present.
     */
    const val ANDROID_DOWNLOAD_PATH: String = "/download/android"
    const val DESKTOP_LINUX_DOWNLOAD_PATH: String = "/download/desktop-linux"

    /** The removed endpoints of OPS_VERSION ≤ 13; they answer 426 [SyncErrors.UPGRADE_REQUIRED] so old clients stop. */
    const val REMOVED_SNAPSHOT_PATH: String = "$PREFIX/snapshot"

    /** Query parameter of [FEED_PATH]: the cursor of the last feed this device applied (absent or empty: none). */
    const val CURSOR_PARAMETER: String = "cursor"

    /**
     * Prefix of everything inside one workspace (accounts.md A27, §11.3, M8.4b): `/api/v1/w/{workspaceId}/…`. The
     * single-workspace paths [OPERATIONS_PATH] and [FEED_PATH] remain only on a local-mode server, mapped to its one
     * workspace through the same code (proposal (51)); a hosted server answers them 404.
     */
    const val WORKSPACE_PREFIX: String = "$PREFIX/w"

    /** `GET` the signed-in user's workspaces ([io.hiki.core.accounts.WorkspacesResponse]); `POST` creates one. */
    const val WORKSPACES_PATH: String = "$PREFIX/workspaces"

    /** `POST` [PushRequest] to workspace [workspaceId] (A27). Same body, headers and answers as [OPERATIONS_PATH]. */
    fun workspaceOperationsPath(workspaceId: String): String = "$WORKSPACE_PREFIX/$workspaceId/operations"

    /** `GET` workspace [workspaceId]'s row feed (A27). Same headers, parameters and stream as [FEED_PATH]. */
    fun workspaceFeedPath(workspaceId: String): String = "$WORKSPACE_PREFIX/$workspaceId/feed"

    /** `GET` workspace [workspaceId]'s members ([io.hiki.core.accounts.MembersResponse]); `POST` adds one. */
    fun workspaceMembersPath(workspaceId: String): String = "$WORKSPACE_PREFIX/$workspaceId/members"

    /** `GET` workspace [workspaceId]'s [io.hiki.core.accounts.WorkspaceMetadata]. */
    fun workspacePath(workspaceId: String): String = "$WORKSPACE_PREFIX/$workspaceId"

    /**
     * `GET` the icon (PNG; members only), `PUT` a new one (Admins; the raw image as the body, PNG, JPEG or WebP up to
     * 1 MB, optional query `x`, `y`, `size` for the square crop), `DELETE` it (Admins).
     */
    fun workspaceIconPath(workspaceId: String): String = "$WORKSPACE_PREFIX/$workspaceId/icon"

    /**
     * `GET` workspace [workspaceId]'s [io.hiki.core.accounts.WorkspaceStorage] (usage and quota): only for callers who
     * see everything in it (workspace Admins, server admins); other members 403, everyone else 404 (ui-storage.md).
     */
    fun workspaceStoragePath(workspaceId: String): String = "$WORKSPACE_PREFIX/$workspaceId/storage"

    /** `PATCH` (role) or `DELETE` member [userId] of workspace [workspaceId]. */
    fun workspaceMemberPath(workspaceId: String, userId: String): String = "${workspaceMembersPath(workspaceId)}/$userId"

    /**
     * Push and feed header: the workspace the client's data belongs to. A server with another workspace answers 409
     * [SyncErrors.WORKSPACE_CHANGED] and applies or sends nothing, so a client never mixes a reset or different
     * server's data with its own before the user confirmed it (§7). Fresh clients omit it.
     */
    const val WORKSPACE_HEADER: String = "Hiki-Workspace-Id"

    /**
     * Feed header: the requesting device. A replica (A18) is bound to its device; the feed's
     * [FeedEnd.confirmedDeviceSequence] and [FeedEnd.rejected] are about this device's operations.
     */
    const val DEVICE_HEADER: String = "Hiki-Device-Id"

    /**
     * Hosted mode, every web request (gap G-W1): the user id the web app's open account expects its session cookie to
     * belong to. The cookie is one per browser, so a different user signing in in another tab changes it under an open
     * tab; a request whose session belongs to another user is refused with 401 `sessionRevoked` and reason
     * `io.hiki.core.accounts.SessionEndReasons.ANOTHER_ACCOUNT`, and is never served as that other user. Not a
     * credential: a user id names nobody's session.
     */
    const val EXPECT_USER_HEADER: String = "Hiki-Expect-User"

    /**
     * The same for the sync socket's upgrade, as a query parameter (browsers can't set headers on a WebSocket). A
     * mismatch gets `{"session":"revoked"}` and the socket closes.
     */
    const val EXPECT_USER_PARAMETER: String = "expectUser"

    /** Request body limit of every endpoint (§7). Pushes are cut into batches below it. */
    const val MAX_BODY_BYTES: Long = 1L * 1024 * 1024

    /** Operations per push (§6.2). */
    const val MAX_OPERATIONS_PER_PUSH: Int = 100
}

/** `POST /operations` body. */
@Serializable
data class PushRequest(val operations: List<Operation>)

/**
 * One result per pushed operation, in request order (§6.2). Since OPS_VERSION 14 no result carries a server sequence
 * (A18): the device learns the effect of its operations from the feed's rows, and which of them are settled from
 * [FeedEnd.confirmedDeviceSequence].
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@JsonClassDiscriminator("status")
sealed interface PushResult {
    /** Applied and appended to the server's log. */
    @Serializable
    @SerialName("accepted")
    data object Accepted : PushResult

    /** Already known (a resend after a lost response); its effect is in the rows. */
    @Serializable
    @SerialName("duplicate")
    data object Duplicate : PushResult

    /** Validation failed; nothing was applied. The same answer is given if it is pushed again. */
    @Serializable
    @SerialName("rejected")
    data class Rejected(val reason: RejectionReason, val detail: String) : PushResult

    /** A gap or a reordering in the device's sequence: resend from the start of the outbox (§6.1). */
    @Serializable
    @SerialName("outOfOrder")
    data class OutOfOrder(val expectedDeviceSequence: Long) : PushResult
}

@Serializable
data class PushResponse(val results: List<PushResult>)

/**
 * The WebSocket notification (A18): something this device may see changed; fetch the feed. It carries no sequence
 * and no detail, so it reveals nothing but "now". Notifications are conflated.
 */
@Serializable
data class FeedNotification(val feed: FeedNudge)

@Serializable
data class FeedNudge(val workspaceId: String)

/** The first WebSocket message of a client that has no cookie (§8): never a URL parameter. */
@Serializable
data class SocketAuthentication(val token: String)

/**
 * One line of the `GET /feed` NDJSON stream (A18). Exactly one field is set: the [access] header first, then the
 * removals ([remove], [removeRow]), then rows of any kind (current rows, tombstones included, as upserts), then [end].
 * A stream without [end] was cut off and must be discarded; nothing of it may be applied.
 */
@Serializable
data class FeedLine(
    val access: FeedAccess? = null,
    /**
     * Every row of this scope leaves the device (A21: purge): the principal lost access to it (M8.3). Names only scopes
     * the device was sent before.
     */
    val remove: FeedRemoval? = null,
    /** This one row leaves the device: it moved into a scope the device doesn't hold (A18 "kept"). */
    val removeRow: FeedRowRemoval? = null,
    /**
     * The principal's level on a scope it holds (M8.3): sent for every added scope and whenever the level on a kept scope
     * changes. The device keeps them (`access_levels`) and decides locally what may be edited (offline-first).
     */
    val level: FeedLevel? = null,
    val page: Page? = null,
    val block: Block? = null,
    val type: TypeDefinition? = null,
    val property: PropertyDefinition? = null,
    val membership: TypeMembership? = null,
    val value: PropertyValueRow? = null,
    val preview: PagePreviewOverride? = null,
    val savedView: SavedView? = null,
    /** A comment thread (docs/comments.md §7, OPS_VERSION 22). */
    val commentThread: io.hiki.core.model.CommentThreadRow? = null,
    /** A comment (docs/comments.md §7, OPS_VERSION 22). */
    val comment: io.hiki.core.model.CommentRow? = null,
    /** An iteration's metadata row (docs/iterations.md §7.4, OPS_VERSION 27). */
    val pageIteration: io.hiki.core.model.PageIterationRow? = null,
    val end: FeedEnd? = null,
) {
    /** The row this line carries, if it is a row line. */
    val row: Row?
        get() = page ?: block ?: type ?: property ?: membership ?: value ?: preview ?: savedView ?: commentThread ?: comment ?: pageIteration

    companion object {
        fun of(row: Row): FeedLine = when (row) {
            is Page -> FeedLine(page = row)
            is Block -> FeedLine(block = row)
            is TypeDefinition -> FeedLine(type = row)
            is PropertyDefinition -> FeedLine(property = row)
            is TypeMembership -> FeedLine(membership = row)
            is PropertyValueRow -> FeedLine(value = row)
            is PagePreviewOverride -> FeedLine(preview = row)
            is SavedView -> FeedLine(savedView = row)
            is io.hiki.core.model.CommentThreadRow -> FeedLine(commentThread = row)
            is io.hiki.core.model.CommentRow -> FeedLine(comment = row)
            is io.hiki.core.model.PageIterationRow -> FeedLine(pageIteration = row)
        }
    }
}

/**
 * The feed's header (A18 step 4): what the principal may do here. [complete]: it sees everything by role (a workspace
 * Admin, `AccessDisclosure.COMPLETE_MEANS_ADMIN`); otherwise the UI shows "Calculated from pages you can see" on
 * computed values (A23). [role] and [capabilities] are the principal's own (M8.3). [serverOpsVersion] lets a client
 * refuse rows of a newer server it could not store faithfully ("Update Hiki to keep syncing").
 *
 * [replace]: this feed is the replica's whole state, not a diff (no cursor, or one the server can't use: a new
 * device, a lost secret, a restored workspace whose incarnation changed). The client drops every confirmed row the
 * feed doesn't carry and keeps its outbox, which is re-applied on top (offline-first: nothing pending is lost).
 */
@Serializable
data class FeedAccess(
    val workspaceId: String,
    val serverOpsVersion: Int,
    val complete: Boolean,
    val replace: Boolean = false,
    /** The principal's own workspace role (`admin`, `editor`, `commenter`, `viewer`), null for guests and link holders. */
    val role: String? = null,
    /** The principal's own workspace rights (`createTopLevel`, `editSchema`, `editSavedViews`), M8.3. */
    val capabilities: List<String> = emptyList(),
    /**
     * The lowest operations version that can store these rows faithfully ([io.hiki.core.operations.CoreProtocol.FEED_COMPATIBLE_SINCE],
     * docs/rtc.md §3, since OPS_VERSION 21). A client refuses the feed only if this is above its own version; null (a
     * server before 17) means [serverOpsVersion]. Clients before 17 ignore it and compare [serverOpsVersion].
     */
    val feedCompatibleSince: Int? = null,
) {
    /** The operations version a client needs at least to accept this feed. */
    val requiredOpsVersion: Int get() = feedCompatibleSince ?: serverOpsVersion
}

/** One scope's level for this principal ([FeedLine.level]). [level] is a [ScopeLevel.storageName]. */
@Serializable
data class FeedLevel(val scope: FeedScope, val level: String)

/**
 * [targetWorkspaceId] (move-across-workspaces.md §2.5): the page of this page scope moved to that workspace, set
 * **only** for a signed-in principal who can view it there now, so the app can say "Moved to …" and open it there.
 * Absent for everyone else (the plain removal, which reveals nothing about the target). Carried on the removal rather
 * than a line of its own: clients that don't know it ignore the field (an unknown line kind would end their sync).
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class FeedRemoval(
    val scope: FeedScope,
    @kotlinx.serialization.EncodeDefault(kotlinx.serialization.EncodeDefault.Mode.NEVER)
    val targetWorkspaceId: String? = null,
)

/** [entityKind] is an [io.hiki.core.model.EntityKind.storageName]. */
@Serializable
data class FeedRowRemoval(val entityKind: String, val entityId: String)

/**
 * The feed's last line (A18 step 4). [cursor]: present it on the next feed. [confirmedDeviceSequence]: every operation
 * of the requesting device up to this device sequence was committed (accepted or rejected) at or before the state the
 * rows show, so those outbox entries leave the outbox. [rejected]: which of them were rejected, and why (those the
 * device may not have heard of, e.g. after a lost push response). [rowCount] and [removalCount] let the client check
 * it received the whole stream.
 */
@Serializable
data class FeedEnd(
    val cursor: String,
    val confirmedDeviceSequence: Long,
    val rejected: List<FeedRejection> = emptyList(),
    val rowCount: Long,
    val removalCount: Long,
    /** The number of [FeedLine.level] lines (M8.3). */
    val levelCount: Long = 0,
)

/** One rejected operation of the requesting device. [reason] is a [RejectionReason]'s wire name (unknown ones kept). */
@Serializable
data class FeedRejection(val operationId: OperationId, val deviceSequence: Long, val reason: String, val detail: String)

/**
 * Body of non-2xx sync responses: `{"error": "...", "serverOpsVersion": n, "workspaceId": "..."?}`. A 426
 * [SyncErrors.UPGRADE_REQUIRED] also names the server's release and the oldest ops version it syncs with
 * (docs/update-flow.md §4.1: "x days out of date").
 */
@Serializable
data class SyncErrorBody(
    val error: String,
    val serverOpsVersion: Int? = null,
    val workspaceId: String? = null,
    val serverVersion: String? = null,
    val serverReleaseDate: String? = null,
    val minOpsVersion: Int? = null,
)

/** The `error` values of [SyncErrorBody] that a client acts on. */
object SyncErrors {
    /** 409 on push: the client's `Hiki-Ops-Version` is newer than the server's; update the server. */
    const val SERVER_TOO_OLD: String = "serverTooOld"

    /** 409 on push or feed: [SyncApi.WORKSPACE_HEADER] names another workspace; the body's `workspaceId` is the server's. */
    const val WORKSPACE_CHANGED: String = "workspaceChanged"

    /**
     * 426: the client's `Hiki-Ops-Version` is older than 14 (it pulls operations and snapshots, which no longer exist),
     * or it called a removed endpoint. The client must be updated.
     */
    const val UPGRADE_REQUIRED: String = "upgradeRequired"

    /** 400 on feed: the [SyncApi.DEVICE_HEADER] is missing or not a device id. */
    const val DEVICE_REQUIRED: String = "deviceRequired"

    /**
     * 404 on any `/w/{id}/…` route (A21, proposal (93)): the workspace doesn't exist **or** the caller isn't listed for
     * it (not a member, no visible page). Both read the same. A device that gets it for a workspace it synced has lost
     * the workspace entirely: it offers "Export my changes" if its outbox isn't empty, then deletes the local database.
     */
    const val NOT_FOUND: String = "notFound"

    /**
     * 401 with an `io.hiki.core.accounts.SessionEndedBody`: the session ended (expired, signed out elsewhere, password
     * changed, possible theft). The app shows the signed-out state with the reason; local data stays and syncs after
     * signing in again.
     */
    const val SESSION_REVOKED: String = "sessionRevoked"

    /** 503: the server's caps are reached (e.g. 32 open workspaces, all in use); retry with backoff. */
    const val BUSY: String = "busy"

    /**
     * 429 with `Retry-After` (seconds): a DoS limit of A35 (pushes, feeds, access commands). Nothing was applied; the
     * client waits at least that long before the next request of the same kind.
     */
    const val RATE_LIMITED: String = "rateLimited"

    /**
     * 413 on push or upload: the workspace is over its storage quota (A35, 1 GB by default, set by the server admin).
     * Nothing was applied; the operations stay in the outbox. The body names no size (members may not see everything).
     */
    const val QUOTA_EXCEEDED: String = "quotaExceeded"
}
