package io.hiki.server

import io.hiki.core.access.WorkspaceRole
import io.hiki.core.files.FileAccess
import io.hiki.core.files.FileEntry
import io.hiki.core.files.FileList
import io.hiki.core.files.FileUse
import io.hiki.core.model.Block
import io.hiki.core.model.Page
import io.hiki.core.model.PagePreviewOverride
import io.hiki.core.model.PropertyDefinition
import io.hiki.core.model.PropertyValueRow
import io.hiki.core.model.Row
import io.hiki.core.model.SavedView
import io.hiki.core.model.TypeDefinition
import io.hiki.core.model.TypeMembership
import io.hiki.core.notifications.InboxChanged
import io.hiki.core.notifications.InboxDelta
import io.hiki.core.notifications.InboxQueryPage
import io.hiki.core.notifications.InboxWireItem
import io.hiki.core.operations.CoreProtocol
import io.hiki.core.operations.HikiJson
import io.hiki.core.operations.RejectionReason
import io.hiki.core.operations.RowKey
import io.hiki.core.reminders.ReminderItem
import io.hiki.core.reminders.RemindersResponse
import io.hiki.core.reminders.ValueReminderResponse
import io.hiki.core.sync.FeedAccess
import io.hiki.core.sync.FeedEnd
import io.hiki.core.sync.FeedLevel
import io.hiki.core.sync.FeedNotification
import io.hiki.core.sync.FeedNudge
import io.hiki.core.sync.FeedRemoval
import io.hiki.core.sync.FeedRowRemoval
import io.hiki.core.sync.FeedScope
import io.hiki.core.sync.FeedVisibility
import io.hiki.core.sync.PushResponse
import io.hiki.core.sync.PushResult
import io.hiki.core.sync.ScopeLevel
import io.hiki.core.sync.SocketAccess
import io.hiki.core.sync.SocketAccessStatus
import io.hiki.core.sync.SocketPage
import io.hiki.core.sync.SocketServerMessage
import io.hiki.core.sync.SocketSessionStatus
import io.hiki.core.sync.wireName
import io.hiki.server.files.FileFacts
import io.hiki.server.files.isUnused
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonPrimitive

/**
 * Bytes on their way to a device, made only by a [DeviceGate] (or, for the few messages that carry no workspace data,
 * by [DeviceGate.Companion]). The HTTP and socket code writes nothing else to a device: `OutgoingPathsTest` fails when
 * a response is written any other way.
 */
class Outgoing internal constructor(val bytes: ByteArray) {
    val text: String get() = bytes.decodeToString()
}

/**
 * **The one choke point between a workspace's data and a device** (accounts.md A18, A35; the top rule of the sync
 * design: a device never receives data its principal may not view). Every byte the sync API sends to a device is an
 * [Outgoing] made here: feed lines (access, rows, removals, levels, end with the sealed cursor), push responses and
 * socket nudges; error bodies through [errorBody], which carries constants only. Nothing else in the server writes to a
 * device (enforced by `OutgoingPathsTest`).
 *
 * A gate is built for one principal from its [FeedVisibility] at one access snapshot ([forVisibility], M8.3). What it
 * guarantees:
 * - **Rows**: [rowLine] admits a row only if its scope is visible to the principal; anything else is dropped here,
 *   whatever the caller computed. A **page** row is projected here (A15): under a parent the principal can't see it
 *   becomes a top-level page, so the hidden parent's id never leaves.
 * - **Removals** name only scopes and rows the replica already held (they were sent to it before), never anything else.
 * - **Levels** ([levelLine]) are the principal's own, on scopes it may hold.
 * - **Metadata** reveals nothing about rows the principal can't see: the cursor is sealed and of fixed length, the end
 *   line counts only the lines this device received, errors are constants (and the server's own workspace id),
 *   nudges carry no sequence, no count and no detail, the header only the principal's own role and rights.
 * - **Rejections** (push responses, the feed's `rejected` list): a principal who isn't complete never gets a detail,
 *   and apply's reasons that could be about a hidden row (`alreadyExists`, `cycle`, `treeTooDeep`) read `notPossible`
 *   (A19 (35)). The writer stores them that way already; the gate applies the rule again.
 */
class DeviceGate private constructor(
    /** Whom the bytes are for (`u:<userId>`, `l:<linkId>`; [LOCAL_OWNER_PRINCIPAL] for the access token's owner). */
    val principalKey: String,
    private val visibility: FeedVisibility,
) {
    /** True if the principal may view the rows of [scope]. */
    fun admits(scope: FeedScope): Boolean = visibility.admits(scope)

    /**
     * True if the principal is complete (the feed's `complete`, [io.hiki.core.access.AccessDisclosure.COMPLETE_MEANS_ADMIN]):
     * then the closed-world note never shows and rejections keep their detail.
     */
    val isComplete: Boolean get() = visibility.complete

    /** The feed's header. Its fields are about the principal and the server, never about rows. */
    fun accessLine(workspaceId: String, replace: Boolean): Outgoing = line(
        "access",
        HikiJson.server.encodeToString(
            FeedAccess.serializer(),
            FeedAccess(
                workspaceId, CoreProtocol.OPS_VERSION, isComplete, replace,
                role = visibility.role?.wireName,
                capabilities = visibility.capabilities.map { it.wireName },
                feedCompatibleSince = CoreProtocol.FEED_COMPATIBLE_SINCE,
            ),
        ),
    )

    /** A row of [scope], or null if the principal may not view it: the only way a row reaches a device. */
    fun rowLine(scope: FeedScope, row: Row): Outgoing? {
        if (!admits(scope)) return null
        return when (row) {
            is Page -> line("page", HikiJson.server.encodeToString(Page.serializer(), visibility.project(row)))
            is Block -> line("block", HikiJson.server.encodeToString(Block.serializer(), row))
            is TypeDefinition -> line("type", HikiJson.server.encodeToString(TypeDefinition.serializer(), row))
            is PropertyDefinition -> line("property", HikiJson.server.encodeToString(PropertyDefinition.serializer(), row))
            is TypeMembership -> line("membership", HikiJson.server.encodeToString(TypeMembership.serializer(), row))
            is PropertyValueRow -> line("value", HikiJson.server.encodeToString(PropertyValueRow.serializer(), row))
            is PagePreviewOverride -> line("preview", HikiJson.server.encodeToString(PagePreviewOverride.serializer(), row))
            is SavedView -> line("savedView", HikiJson.server.encodeToString(SavedView.serializer(), row))
            is io.hiki.core.model.CommentThreadRow ->
                line("commentThread", HikiJson.server.encodeToString(io.hiki.core.model.CommentThreadRow.serializer(), row))
            is io.hiki.core.model.CommentRow -> line("comment", HikiJson.server.encodeToString(io.hiki.core.model.CommentRow.serializer(), row))
            is io.hiki.core.model.PageIterationRow ->
                line("pageIteration", HikiJson.server.encodeToString(io.hiki.core.model.PageIterationRow.serializer(), row))
        }
    }

    /** The principal's level on [scope], or null if it can't see it. */
    fun levelOf(scope: FeedScope): ScopeLevel? = visibility.levels[scope]

    /** The principal's own level on a scope it may hold; null for any other scope. */
    fun levelLine(scope: FeedScope): Outgoing? {
        val level = levelOf(scope) ?: return null
        return line("level", HikiJson.server.encodeToString(FeedLevel.serializer(), FeedLevel(scope, level.storageName)))
    }

    /**
     * "Delete everything of [scope]", only for a scope the replica held ([held]); null otherwise. [targetWorkspaceId]
     * (a moved page, §2.5) is the caller's word that this principal can view the page there now; it goes only on a page
     * scope's removal.
     */
    fun removalLine(scope: FeedScope, held: Set<FeedScope>, targetWorkspaceId: String? = null): Outgoing? {
        if (scope !in held) return null
        val target = targetWorkspaceId?.takeIf { scope.kind == io.hiki.core.sync.FeedScopeKind.Page }
        return line("remove", HikiJson.server.encodeToString(FeedRemoval.serializer(), FeedRemoval(scope, target)))
    }

    /** "Delete this row", only for a row that was in a scope the replica held ([fromScope] ∈ [held]); null otherwise. */
    fun rowRemovalLine(key: RowKey, fromScope: FeedScope, held: Set<FeedScope>): Outgoing? {
        if (fromScope !in held) return null
        return line("removeRow", HikiJson.server.encodeToString(FeedRowRemoval.serializer(), FeedRowRemoval(key.entityKind.storageName, key.entityId)))
    }

    /** The feed's last line: the sealed cursor, the device's own settled sequence and rejections, its own line counts. */
    fun endLine(end: FeedEnd): Outgoing = line(
        "end",
        HikiJson.server.encodeToString(
            FeedEnd.serializer(),
            end.copy(rejected = end.rejected.map { it.copy(reason = rejectionReasonName(it.reason), detail = rejectionDetail(it.detail)) }),
        ),
    )

    /** The answer to a push: one result per operation of this device. */
    fun pushResponse(results: List<PushResult>): Outgoing =
        Outgoing(HikiJson.server.encodeToString(PushResponse.serializer(), PushResponse(redactedResults(results))).encodeToByteArray())

    /** A push's [results] as the principal may see them, for the HTTP push and the socket's `{"ack"}` alike. */
    private fun redactedResults(results: List<PushResult>): List<PushResult> = results.map { result ->
        when {
            // `moved`'s detail (the target workspace) is set by the push route only for a principal who can view the
            // page there (move-across-workspaces.md §2.6): it passes as it is.
            result is PushResult.Rejected && result.reason == RejectionReason.Moved -> result
            result is PushResult.Rejected -> PushResult.Rejected(rejectionReason(result.reason), rejectionDetail(result.detail))
            else -> result
        }
    }

    /** A rejection's detail as the principal may see it (A19 (35)): none unless it is complete. */
    private fun rejectionDetail(detail: String): String = if (isComplete) detail else ""

    private fun rejectionReason(reason: RejectionReason): RejectionReason = WriterAuthorizer.redact(reason, "", isComplete).first

    /** [rejectionReason] for a stored reason name (an unknown name is kept: it can't be about a hidden row). */
    private fun rejectionReasonName(name: String): String {
        val reason = RejectionReason.entries.firstOrNull { reasonName(it) == name } ?: return name
        return reasonName(rejectionReason(reason))
    }

    private fun reasonName(reason: RejectionReason): String =
        HikiJson.server.encodeToJsonElement(RejectionReason.serializer(), reason).jsonPrimitive.content

    /** A socket nudge: "fetch the feed". No sequence, no count, no detail. */
    fun nudge(workspaceId: String): Outgoing =
        Outgoing(HikiJson.server.encodeToString(FeedNotification.serializer(), FeedNotification(FeedNudge(workspaceId))).encodeToByteArray())

    /**
     * `{"presence":{"workspaceId","pageId","viewers"}}` (A28) for this principal, or null when it can't view page
     * [pageId] at this gate's snapshot: presence goes only to current viewers of the page. [viewers] are checked by the
     * caller ([PresenceRegistry]: each can view the page now, none is the recipient, none hid themselves); the message
     * carries only the page's id (which the client opened itself), and the viewers' ids, names and colours.
     */
    fun presence(workspaceId: String, pageId: String, viewers: List<io.hiki.core.sync.PresenceViewer>): Outgoing? {
        if (!admits(FeedScope.page(io.hiki.core.model.PageId(pageId)))) return null
        return socketMessage(SocketServerMessage(presence = io.hiki.core.sync.SocketPresenceList(workspaceId, pageId, viewers)))
    }

    /**
     * `{"carets":{"workspaceId","pageId","carets"}}` (RTC R4) for this principal, or null when it can't view page
     * [pageId] now: the same rule as [presence]. [carets] are checked by the caller ([PresenceRegistry]: each of a
     * viewer who can view the page now and is listed in presence, none of the recipient's own devices).
     */
    fun carets(workspaceId: String, pageId: String, carets: List<io.hiki.core.sync.PresenceCaret>): Outgoing? {
        if (!admits(FeedScope.page(io.hiki.core.model.PageId(pageId)))) return null
        return socketMessage(SocketServerMessage(carets = io.hiki.core.sync.SocketCaretList(workspaceId, pageId, carets)))
    }

    /**
     * RTC R3 `{"live":{"workspaceId","pageId","operation"}}`: a committed operation on page [pageId] (its encoded JSON,
     * [operationJson]) for this principal, or null when it can't view the page at this gate's snapshot. The writer
     * relays only operations whose rows are all the page's blocks (`LiveRelayRule`), so the page's visibility is the
     * rows' visibility: it reveals nothing the feed wouldn't.
     */
    fun liveOperation(workspaceId: String, pageId: String, operationJson: String): Outgoing? {
        if (!admits(FeedScope.page(io.hiki.core.model.PageId(pageId)))) return null
        val workspace = Json.encodeToString(String.serializer(), workspaceId)
        val page = Json.encodeToString(String.serializer(), pageId)
        return Outgoing("{\"live\":{\"workspaceId\":$workspace,\"pageId\":$page,\"operation\":$operationJson}}".encodeToByteArray())
    }

    /** RTC R3 `{"ack":{"workspaceId","results"}}`: the answer to a socket push, redacted like [pushResponse]. */
    fun socketAck(workspaceId: String, results: List<PushResult>): Outgoing =
        socketMessage(SocketServerMessage(ack = io.hiki.core.sync.SocketAck(workspaceId, redactedResults(results))))

    /**
     * An uploaded file's bytes (docs/images.md §6), or null when this principal can't view page [pageId] at this
     * gate's snapshot. The caller ([io.hiki.server.files.fileRoutes]) checked that a block of [pageId] references the
     * file (or that the principal uploaded it within a day); the gate admits only for a page the principal sees, so a
     * file never reaches a device through a page its principal can't read.
     */
    fun fileBytes(pageId: io.hiki.core.model.PageId, bytes: ByteArray): Outgoing? =
        if (admits(FeedScope.page(pageId))) Outgoing(bytes) else null

    /** A file's [io.hiki.core.files.FileInfo] (size, type, state, uploader's user id), on the terms of [fileBytes]. */
    fun fileInfo(pageId: io.hiki.core.model.PageId, info: io.hiki.core.files.FileInfo): Outgoing? =
        if (admits(FeedScope.page(pageId))) Outgoing(HikiJson.server.encodeToString(io.hiki.core.files.FileInfo.serializer(), info).encodeToByteArray()) else null

    /** This principal's standing to a file (docs/files.md §4), from its own visibility: hidden pages count as "not every". */
    internal fun fileUse(facts: FileFacts): FileUse {
        val levels = facts.pages.map { visibility.levels[it.scope] }
        return FileUse(
            onPages = levels.isNotEmpty(),
            viewOnSomePage = levels.any { it != null },
            editOnEveryPage = levels.all { it != null && it >= ScopeLevel.Edit },
            fullOnEveryPage = levels.all { it != null && it >= ScopeLevel.Full },
            viewOnHome = if (facts.file.onFiles) visibility.role != null else facts.home?.let { admits(it.scope) } == true,
            isUploader = facts.file.createdBy == principalKey && seesAnything,
            workspaceFull = visibility.role == WorkspaceRole.Admin,
        )
    }

    /** False for a principal that lost the workspace: it has no role there and no page. */
    private val seesAnything: Boolean get() = visibility.role != null || visibility.levels.isNotEmpty()

    /** True if this principal may upload on Files: a workspace role of Editor or higher. */
    internal val mayUploadOnFiles: Boolean get() = visibility.role == WorkspaceRole.Admin || visibility.role == WorkspaceRole.Editor

    /** A file's bytes by the rights of docs/files.md §4, without a page; null when this principal may not see it. */
    internal fun fileBytes(facts: FileFacts, bytes: ByteArray): Outgoing? = if (FileAccess.maySee(fileUse(facts))) Outgoing(bytes) else null

    /** A file's [io.hiki.core.files.FileInfo] on the terms of [fileBytes] without a page. */
    internal fun fileInfo(facts: FileFacts, info: io.hiki.core.files.FileInfo): Outgoing? =
        if (FileAccess.maySee(fileUse(facts))) Outgoing(HikiJson.server.encodeToString(io.hiki.core.files.FileInfo.serializer(), info).encodeToByteArray()) else null

    /** The chips' names on page [pageId] ([io.hiki.core.files.FileNamesAnswer]), on the terms of [fileInfo] for that page. */
    fun fileNames(pageId: io.hiki.core.model.PageId, answer: io.hiki.core.files.FileNamesAnswer): Outgoing? =
        if (admits(FeedScope.page(pageId))) Outgoing(HikiJson.server.encodeToString(io.hiki.core.files.FileNamesAnswer.serializer(), answer).encodeToByteArray()) else null

    /** One file as this principal may see it, or null when it may not. */
    internal fun fileEntry(facts: FileFacts, now: Long): Outgoing? =
        entryOf(facts, now)?.let { Outgoing(HikiJson.server.encodeToString(FileEntry.serializer(), it).encodeToByteArray()) }

    /** `GET files`: those of [files] this principal may see, in their order; the rest leave no trace. */
    internal fun fileList(files: List<FileFacts>, now: Long): Outgoing {
        val list = FileList(files.mapNotNull { entryOf(it, now) }, mayUpload = mayUploadOnFiles)
        return Outgoing(HikiJson.server.encodeToString(FileList.serializer(), list).encodeToByteArray())
    }

    /**
     * [facts] with only what this principal may know: the pages it can open, never which others there are, only that
     * there are some ([FileEntry.onOtherPages], the reason a right is missing).
     */
    private fun entryOf(facts: FileFacts, now: Long): FileEntry? {
        val use = fileUse(facts)
        if (!FileAccess.maySee(use)) return null
        val file = facts.file
        val shown = facts.pages.filter { !it.trashed && it.scope.kind == io.hiki.core.sync.FeedScopeKind.Page && admits(it.scope) }
        val mayDelete = FileAccess.mayDelete(use)
        val unusedSince = if (use.onPages) null else file.unusedSince(now)
        return FileEntry(
            id = file.id.value,
            name = file.listedName,
            byteSize = file.byteSize,
            mimeType = file.servedType,
            uploaderUserId = file.uploaderUserId,
            uploadedAt = file.createdAt,
            pageIds = shown.map { it.id.value },
            onOtherPages = shown.size < facts.pages.size,
            inSavedVersion = facts.inSavedVersion && !use.onPages,
            homePageId = facts.home?.takeIf { !it.trashed && it.scope.kind == io.hiki.core.sync.FeedScopeKind.Page && admits(it.scope) }?.id?.value,
            onFilesHome = file.onFiles,
            unusedSince = unusedSince,
            warn = mayDelete && facts.isUnused(now),
            mayRename = FileAccess.mayRename(use),
            mayDelete = mayDelete,
        )
    }

    /**
     * An iteration answer of page [pageId] (docs/iterations.md §13: the list, a snapshot, a diff), or null when this
     * principal can't view the page at this gate's snapshot. The caller ([io.hiki.server.iterations.IterationReads])
     * already redacted it for the principal (property access, frozen rows of pages it can't view).
     */
    fun <Body> iterationBody(pageId: io.hiki.core.model.PageId, serializer: kotlinx.serialization.KSerializer<Body>, body: Body): Outgoing? =
        if (admits(FeedScope.page(pageId))) Outgoing(HikiJson.server.encodeToString(serializer, body).encodeToByteArray()) else null

    private fun line(field: String, json: String): Outgoing = Outgoing("{\"$field\":$json}\n".encodeToByteArray())

    companion object {
        /** The gate of a principal with [visibility] at one access snapshot (M8.3). */
        fun forVisibility(principalKey: String, visibility: FeedVisibility): DeviceGate = DeviceGate(principalKey, visibility)

        /** The gate of a principal that sees exactly [scopes] at level View (the gate's own tests). */
        internal fun forScopes(principalKey: String, scopes: Set<FeedScope>, complete: Boolean = false): DeviceGate =
            DeviceGate(principalKey, FeedVisibility(complete, null, emptySet(), scopes.associateWith { ScopeLevel.View }))

        /**
         * Socket messages of the multiplexed socket (A27) that carry no workspace data: only ids the client itself sent
         * (a workspace it subscribed to, a page it asked to open) and constants. A hidden page and a missing one get the
         * same [socketPageLost], so the answer never confirms that a page exists.
         */
        fun socketPageLost(workspaceId: String, pageId: String): Outgoing =
            socketMessage(SocketServerMessage(access = SocketAccess(workspaceId, pageId, SocketAccessStatus.LOST)))

        /**
         * [socketPageLost] for a page that moved to [targetWorkspaceId] (§2.8). The caller has checked that the
         * principal can view the page there now; everyone else gets the plain [socketPageLost].
         */
        fun socketPageMoved(workspaceId: String, pageId: String, targetWorkspaceId: String): Outgoing =
            socketMessage(SocketServerMessage(access = SocketAccess(workspaceId, pageId, SocketAccessStatus.LOST, targetWorkspaceId)))

        /** The level on an open page changed (still visible): `{"access":{…,"status":"changed"}}`. */
        fun socketPageChanged(workspaceId: String, pageId: String): Outgoing =
            socketMessage(SocketServerMessage(access = SocketAccess(workspaceId, pageId, SocketAccessStatus.CHANGED)))

        /** The principal lost a workspace it subscribed to (removed, its last grant revoked): no page id. */
        fun socketWorkspaceLost(workspaceId: String): Outgoing =
            socketMessage(SocketServerMessage(access = SocketAccess(workspaceId, null, SocketAccessStatus.LOST)))

        /** A followed workspace's metadata (its icon) changed: refetch it. Sent only to members. */
        fun socketWorkspaceChanged(workspaceId: String): Outgoing =
            socketMessage(SocketServerMessage(workspace = io.hiki.core.sync.SocketWorkspace(workspaceId)))

        /**
         * docs/files.md §6: a file was renamed or deleted; `{"files":{"workspaceId"}}`, no ids. Sent only to sockets whose
         * principal may see that file ([fileUse]), so nobody hears of files they can't see.
         */
        fun socketFilesChanged(workspaceId: String): Outgoing =
            socketMessage(SocketServerMessage(files = io.hiki.core.sync.SocketFiles(workspaceId)))

        /**
         * The socket owner's own hidden set changed on another device (§7a GR5): `{"me":{"hiddenChanged":<version>}}`.
         * About the user only (their own counter), never about a workspace's content or anyone else.
         */
        fun socketHiddenChanged(version: Long): Outgoing =
            socketMessage(SocketServerMessage(me = io.hiki.core.sync.SocketMe(hiddenChanged = version)))

        /** The socket owner's inbox changed (notifications-api.md §8): `{"me":{"inboxChanged":<version>}}`. About the user only. */
        fun socketInboxChanged(version: Long): Outgoing =
            socketMessage(SocketServerMessage(me = io.hiki.core.sync.SocketMe(inboxChanged = version)))

        /** A page subscription is open. */
        fun socketPageOpened(workspaceId: String, pageId: String): Outgoing =
            socketMessage(SocketServerMessage(opened = SocketPage(workspaceId, pageId)))

        /** The session ended; the socket closes right after. */
        fun socketSessionRevoked(): Outgoing = socketMessage(SocketServerMessage(session = SocketSessionStatus.REVOKED))

        /** A refused socket message: [code] is one of [io.hiki.core.sync.SocketErrors]. */
        fun socketError(code: String): Outgoing = socketMessage(SocketServerMessage(error = code))

        /**
         * RTC R3: a refused socket push (nothing applied): [error] is a constant, [workspaceId] the id the client sent,
         * [retryAfterSeconds] only with `rateLimited`.
         */
        fun socketAckRefused(workspaceId: String, error: String, retryAfterSeconds: Int? = null): Outgoing =
            socketMessage(SocketServerMessage(ack = io.hiki.core.sync.SocketAck(workspaceId, error = error, retryAfterSeconds = retryAfterSeconds)))

        /**
         * RTC R3: the answer to `hello` (or "live is on again"): whether this socket gets live operations, and the web
         * build the server serves ([webBuild], public: the hash in its `sw.js`; docs/update-flow.md §4.2).
         */
        fun socketHello(live: Boolean, webBuild: String? = null): Outgoing =
            socketMessage(SocketServerMessage(hello = io.hiki.core.sync.SocketHelloReply(live, webBuild)))

        /** RTC R3: the live relay was switched off. */
        fun socketLiveOff(): Outgoing = socketMessage(SocketServerMessage(liveOff = io.hiki.core.sync.SocketLiveOff()))

        private fun socketMessage(message: SocketServerMessage): Outgoing =
            Outgoing(socketJson.encodeToString(SocketServerMessage.serializer(), message).encodeToByteArray())

        /** Exactly one field per socket message: unset fields are left out, not sent as `null`. */
        private val socketJson = Json { encodeDefaults = false; explicitNulls = false }

        /**
         * The Inbox's delta (`GET /api/v1/me/inbox`, notifications-api.md §8) for a signed-in user about their own items.
         * An item of a page goes only when the user's gate in the page's workspace ([gates], made at the access snapshot
         * the item's titles were read from) admits the page; any other is dropped here, whatever the caller resolved (in
         * an incremental delta it is named in `removed`, so the device forgets it). Items without a page (account items,
         * invitations) are about the user only. Ids, counts, the version and the access hash are the user's own.
         */
        fun inboxDelta(delta: InboxDelta, gates: Map<String, DeviceGate>): Outgoing {
            val (admitted, dropped) = delta.items.partition { inboxAdmits(it, gates) }
            val removed = if (delta.full || dropped.isEmpty()) delta.removed else delta.removed + dropped.map { it.id }
            return inboxBody(InboxDelta.serializer(), delta.copy(items = admitted, removed = removed))
        }

        /** One page of the Inbox's search (`GET /api/v1/me/inbox/query`), its items admitted as in [inboxDelta]. */
        fun inboxQueryPage(page: InboxQueryPage, gates: Map<String, DeviceGate>): Outgoing =
            inboxBody(InboxQueryPage.serializer(), page.copy(items = page.items.filter { inboxAdmits(it, gates) }))

        /** The answer to an Inbox state change: the user's own change counter, nothing else. */
        fun inboxChanged(version: Long): Outgoing = inboxBody(InboxChanged.serializer(), InboxChanged(version))

        private fun inboxAdmits(item: InboxWireItem, gates: Map<String, DeviceGate>): Boolean {
            // An item about a file has no page: its workspace's gate must have been asked about it (docs/files.md §5).
            if (item.kind == io.hiki.core.notifications.NotificationKind.FileCheck.name) return gates[item.workspaceId]?.seesAnything == true
            val pageId = item.pageId ?: return true
            val workspaceId = item.workspaceId ?: return false
            return gates[workspaceId]?.admits(FeedScope.page(io.hiki.core.model.PageId(pageId))) == true
        }

        private fun <Body> inboxBody(serializer: kotlinx.serialization.KSerializer<Body>, body: Body): Outgoing =
            Outgoing(inboxJson.encodeToString(serializer, body).encodeToByteArray())

        /** The identity JSON's settings (defaults written, nulls left out), as the Inbox answered before it went through the gate. */
        private val inboxJson = Json { encodeDefaults = true; explicitNulls = false; ignoreUnknownKeys = true }

        /**
         * The user's own reminders (`GET /api/v1/me/reminders`, docs/scheduler.md §2.6). A reminder goes only when the
         * user's gate in its workspace ([gates], made at the access snapshot its page title was read from) admits its
         * page; any other (a page or workspace the user lost) is dropped here, whatever the caller resolved, so neither
         * its excerpt nor its workspace's or page's ids leave. The tag is the user's own.
         */
        fun reminders(response: RemindersResponse, gates: Map<String, DeviceGate>): Outgoing =
            reminderBody(RemindersResponse.serializer(), response.copy(items = response.items.filter { gates[it.workspaceId]?.admitsReminder(it) == true }))

        /** One of the user's reminders after a change (snooze, done, undone), or null when [gate] doesn't admit its page. */
        fun reminderItem(item: ReminderItem, gate: DeviceGate): Outgoing? =
            if (gate.admitsReminder(item)) reminderBody(ReminderItem.serializer(), item) else null

        /**
         * The answer to a date property's reminder switch: no item (off) carries nothing; an item only when [gate] (the
         * user's in its workspace) admits its page, else null.
         */
        fun valueReminder(item: ReminderItem?, gate: DeviceGate?): Outgoing? = when {
            item == null -> reminderBody(ValueReminderResponse.serializer(), ValueReminderResponse(null))
            gate != null && gate.admitsReminder(item) -> reminderBody(ValueReminderResponse.serializer(), ValueReminderResponse(item))
            else -> null
        }

        private fun DeviceGate.admitsReminder(item: ReminderItem): Boolean = admits(FeedScope.page(io.hiki.core.model.PageId(item.pageId)))

        private fun <Body> reminderBody(serializer: kotlinx.serialization.KSerializer<Body>, body: Body): Outgoing =
            Outgoing(reminderJson.encodeToString(serializer, body).encodeToByteArray())

        /** The reminders' JSON as the routes wrote it before they went through the gate (defaults left out). */
        private val reminderJson = Json { encodeDefaults = false }

        /** An empty body (201 / 204 of the file routes): no bytes at all. */
        fun emptyBody(): Outgoing = Outgoing(ByteArray(0))

        /**
         * A sync error body (`{"error", "serverOpsVersion", "workspaceId"?}`): [error] is one of our constants and
         * [workspaceId] the server's own workspace, so it reveals nothing about rows.
         */
        fun errorBody(error: String, workspaceId: String? = null): Outgoing {
            val workspaceField = if (workspaceId != null) ""","workspaceId":"$workspaceId"""" else ""
            return Outgoing("""{"error":"$error","serverOpsVersion":${CoreProtocol.OPS_VERSION}$workspaceField}""".encodeToByteArray())
        }

        /**
         * The 426 body (docs/update-flow.md §4.1): [errorBody]'s fields plus the server's release, its date and the oldest
         * ops version it syncs with: constants of the build, public in `/api/v1/health` too.
         */
        fun upgradeRequiredBody(minOpsVersion: Int): Outgoing = Outgoing(
            (
                """{"error":"${io.hiki.core.sync.SyncErrors.UPGRADE_REQUIRED}","serverOpsVersion":${CoreProtocol.OPS_VERSION},""" +
                    """"serverVersion":"$SERVER_VERSION","serverReleaseDate":"$SERVER_RELEASE_DATE","minOpsVersion":$minOpsVersion}"""
                ).encodeToByteArray(),
        )
    }
}
