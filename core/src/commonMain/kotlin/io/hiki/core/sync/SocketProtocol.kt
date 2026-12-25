package io.hiki.core.sync

import kotlinx.serialization.Serializable

/**
 * The multiplexed sync socket `WS /api/v1/sync` (docs/accounts.md A27, M8.4b): **one socket per device and server**
 * (one per tab on the web), carrying feed nudges for every workspace the device syncs, page subscriptions, presence
 * (A28) and, since RTC R3, socket pushes and live operations (A29; see [SocketHello] for those messages).
 *
 * **Authentication** is the upgrade request's bearer header or session cookie, else a first message
 * [SocketAuthentication] within 5 s; never a URL parameter. A revoked session gets `{"session":"revoked"}` and the
 * socket closes at once.
 *
 * **Client → server**, one [SocketClientMessage] per frame with exactly one field set:
 * - `{"subscribe":{"workspaces":["…","…"]}}` replaces the set of workspaces the socket gets feed nudges for. Ids the
 *   principal isn't listed for (unknown, not a member, no visible page) are **left out silently**, so the answer never
 *   confirms that a workspace exists. At most [SocketLimits.MAX_SUBSCRIBE_IDS] ids. A local-mode server subscribes a
 *   socket to its one workspace on connect (old clients never send `subscribe`).
 * - `{"open":{"workspaceId","pageId"}}` opens a **page subscription**: authorized with the principal's level ≥ View at
 *   that moment, re-checked on every access change, dropped at once on loss (`{"access":…,"status":"lost"}`). At most
 *   [SocketLimits.MAX_OPEN_PAGES] per socket. Answered `{"opened":{…}}`, or `{"access":{…,"status":"lost"}}` when the
 *   page isn't visible (hidden and missing read the same), or `{"error":"tooManyOpenPages"}`.
 * - `{"close":{"workspaceId","pageId"}}` ends one.
 * - `{"presence":{"workspaceId","pageId"}}` (A28, M8.9): the page in view (accepted only for an open page
 *   subscription), or `pageId` null when the window is hidden or the user hides themselves ("Show others when I'm on a
 *   page" off). Sent when it changes and as a heartbeat every [PresenceTiming.HEARTBEAT_SECONDS] s while visible, at most
 *   one per [PresenceTiming.MIN_INTERVAL_MILLIS] ms. Presence is **per socket** (one page in view per socket).
 *   **RTC R4** (docs/rtc.md §5, docs/ui-rtc-carets.md): an optional `caret` ([SocketCaret]: the block and the anchor
 *   and focus as **character ids with a side**, never offsets) says where the socket's caret or selection is; every
 *   presence message carries the current one (absent: no caret, e.g. the focus is outside the page's text). Caret
 *   changes may be sent faster than presence, up to one per [CaretTiming.MIN_INTERVAL_MILLIS] ms (conflated, latest
 *   wins); they count against their own budget ([SocketLimits.CARET_BURST]) before the control limit.
 *
 * **Server → client**, one [SocketServerMessage] per frame:
 * - `{"feed":{"workspaceId"}}`: fetch that workspace's feed (no sequence, no detail; conflated).
 * - `{"access":{"workspaceId","pageId"?,"status":"lost"|"changed"}}`: an open page is no longer visible (`lost`, the
 *   subscription is gone), or its level changed (`changed`); without `pageId`, the whole workspace was lost (the next
 *   feed answers 404 [SyncErrors.NOT_FOUND]).
 * - `{"opened":{"workspaceId","pageId"}}`: the page subscription is open.
 * - `{"session":"revoked"}`, then the socket closes: the session ended (the next request answers 401 with the reason).
 * - `{"error":"…"}`: a refused message ([SocketErrors]); the socket stays open unless the limits were exceeded.
 * - `{"presence":{"workspaceId","pageId","viewers":[{"id","displayName","colorIndex","guest"?}]}}` (A28): who else
 *   is on an open page, sent when that changes (conflated to one per second). Only to sockets whose principal can view
 *   the page **now**, listing only viewers who can view it now; never the receiving user's own devices, never anyone
 *   who hid themselves. An empty list clears the page.
 * - `{"carets":{"workspaceId","pageId","carets":[{"viewerId","sessionId","blockId","anchor","focus",…}]}}` (RTC R4):
 *   the carets of the page's other viewers, one per socket, with the same gate as `presence` (only to sockets that can
 *   view the page now, only of viewers who can view it now and did not hide themselves, never the receiver's own
 *   devices). Sent when they change, conflated to one per [CaretTiming.RELAY_INTERVAL_MILLIS] ms. Names and colours
 *   come from the `presence` list ([PresenceCaret.viewerId] is a [PresenceViewer.id]); an empty list clears the page.
 *
 * Limits: [SocketLimits.MESSAGE_BURST] inbound messages per [SocketLimits.MESSAGE_WINDOW_SECONDS] s (more closes the
 * socket), 16 sockets per session, 64 per user, a server-wide cap.
 */
@Serializable
data class SocketClientMessage(
    val subscribe: SocketSubscribe? = null,
    val open: SocketPage? = null,
    val close: SocketPage? = null,
    val presence: SocketPresence? = null,
    /** RTC R3 (docs/rtc.md §4.1): the version handshake; see [SocketHello]. */
    val hello: SocketHello? = null,
    /** RTC R3: a batch of outbox operations pushed over the socket; see [SocketOperations]. */
    val op: SocketOperations? = null,
)

/**
 * **Live path (RTC R3, docs/rtc.md §4.1, accounts.md A27, A29).** Additions to the socket, all optional for both sides:
 *
 * - client → server `{"hello":{"opsVersion":21,"live":true}}` ([SocketHello]): the first message after authentication,
 *   sent only to a server whose ops version is at least [LiveProtocol.MIN_OPS_VERSION]. The server answers
 *   `{"hello":{"live":true|false}}` ([SocketHelloReply]): whether it relays live operations to this socket (false: the
 *   kill switch is off, or the client asked for no relay). The server may repeat `{"hello":{"live":true}}` later when an
 *   admin switches live editing back on.
 * - client → server `{"op":{"workspaceId","operations":[…]}}` ([SocketOperations]): outbox operations, in device
 *   sequence order, exactly as an HTTP push (`POST …/operations`): the same limits ([SyncApi.MAX_OPERATIONS_PER_PUSH]),
 *   DoS limits, storage quota, authorization and single writer. A frame is at most [LiveProtocol.MAX_OP_FRAME_BYTES].
 *   At most [LiveProtocol.OP_MESSAGES_PER_SECOND] op messages per second per socket (more closes it); they don't count
 *   towards the [SocketLimits.MESSAGE_BURST] of control messages.
 * - server → client `{"ack":{"workspaceId","results":[…]}}` ([SocketAck]): one per `op`, in order, with the same
 *   [PushResult]s as the HTTP push; or `error` ([SyncErrors.RATE_LIMITED] with `retryAfterSeconds`,
 *   [SyncErrors.QUOTA_EXCEEDED], [SyncErrors.NOT_FOUND] for a workspace the socket doesn't follow,
 *   [LiveProtocol.TOO_MANY_OPERATIONS], [SocketErrors.INVALID_MESSAGE]) with nothing applied.
 * - server → client `{"live":{"workspaceId","pageId","operation"}}` ([SocketLive]): an operation another device
 *   committed on a page this socket has open (a page subscription), relayed in commit order when every change is
 *   relayable ([LiveProtocol.RELAYABLE_KINDS]) and it touches only that page; made by the recipient's device gate at
 *   the commit's access snapshot. Never to the socket that pushed it.
 * - server → client `{"liveOff":{}}` ([SocketLiveOff]): the relay was switched off; the client pushes over HTTP again.
 *
 * The live path is an accelerator only: the outbox and the row feed stay the durable path. Anything lost on the socket
 * arrives with the feed; a socket that received every row of a commit live gets a lazy feed nudge instead of an
 * immediate one ([LiveProtocol.LAZY_NUDGE_QUIET_MILLIS]).
 */
@Serializable
data class SocketHello(val opsVersion: Int, val live: Boolean)

/** The server's answer to [SocketHello] (and its later "live is on again"). */
@Serializable
data class SocketHelloReply(
    val live: Boolean,
    /**
     * The web build the server serves (its `sw.js` version; docs/update-flow.md §4.2), null without a web app. A web
     * tab that sees it change (a deploy restarted the server and the socket came back) checks for the new build.
     */
    val webBuild: String? = null,
)

/**
 * Outbox operations pushed over the socket ([SocketHello]'s list): the same JSON objects as an HTTP push's
 * `operations`. Typed as [io.hiki.core.operations.Operation] so the server decodes them strictly.
 */
@Serializable
data class SocketOperations(val workspaceId: String, val operations: List<io.hiki.core.operations.Operation>)

/** The answer to one [SocketOperations]: [results] (one per operation), or [error] with nothing applied. */
@Serializable
data class SocketAck(
    val workspaceId: String,
    val results: List<PushResult> = emptyList(),
    val error: String? = null,
    /** With [SyncErrors.RATE_LIMITED]: wait this long (whole seconds, at least 1). */
    val retryAfterSeconds: Int? = null,
)

/** A committed operation of another device on an open page ([SocketHello]'s list). */
@Serializable
data class SocketLive(val workspaceId: String, val pageId: String, val operation: io.hiki.core.operations.Operation)

/** `{"liveOff":{}}`: the live relay is switched off (kill switch). */
@Serializable
class SocketLiveOff

/** Constants of the live path (RTC R3). */
object LiveProtocol {
    /** The first ops version whose server understands `hello`, `op` and relays `live`. */
    const val MIN_OPS_VERSION: Int = 21

    /** Change kinds that may be relayed live (A29): page-local block edits. `block.editText` is not one (see rtc.md R3). */
    val RELAYABLE_KINDS: Set<String> = setOf(
        "block.textDelta", "block.create", "block.delete", "block.restore", "block.move", "page.titleDelta", "block.split", "block.merge", "canvas.set",
    )

    /**
     * The lowest `hello` ops version a socket needs to receive [operation] live: [io.hiki.core.operations.CoreProtocol.MOVES_OPS_VERSION]
     * for an operation with a `block.split` or `block.merge` (docs/rtc-r5.md §5.1), [io.hiki.core.operations.CoreProtocol.LIVE_TITLES_OPS_VERSION]
     * for one with a `page.titleDelta` (§6, §7: an older client doesn't know the kind; it gets the feed nudge instead),
     * else [MIN_OPS_VERSION].
     */
    fun minOpsVersionOf(operation: io.hiki.core.operations.Operation): Int = when {
        operation.changes.any { it is io.hiki.core.operations.Change.CanvasSet } -> io.hiki.core.operations.CoreProtocol.CANVAS_OPS_VERSION
        operation.changes.any { it is io.hiki.core.operations.Change.BlockSplit || it is io.hiki.core.operations.Change.BlockMerge } ->
            io.hiki.core.operations.CoreProtocol.MOVES_OPS_VERSION
        operation.changes.any { it is io.hiki.core.operations.Change.PageTitleDelta } -> io.hiki.core.operations.CoreProtocol.LIVE_TITLES_OPS_VERSION
        else -> MIN_OPS_VERSION
    }

    /** `op` messages per second per socket; more closes the socket (the client paces below it). */
    const val OP_MESSAGES_PER_SECOND: Int = 30

    /** `block.textDelta` operations per minute per session over the socket (a token bucket; more: `rateLimited`). */
    const val TEXT_OPERATIONS_PER_MINUTE: Int = 1_500

    /** The largest `op` frame the server reads (its WebSocket frame limit is 64 KiB); bigger batches go over HTTP. */
    const val MAX_OP_FRAME_BYTES: Int = 60_000

    /** A socket that got a commit live is nudged this long after the last such commit… */
    const val LAZY_NUDGE_QUIET_MILLIS: Long = 2_000

    /** …but at least this often while commits keep coming, so its cursor advances and its outbox is confirmed. */
    const val LAZY_NUDGE_MAX_MILLIS: Long = 10_000

    /** [SocketAck.error] for more than [SyncApi.MAX_OPERATIONS_PER_PUSH] operations. */
    const val TOO_MANY_OPERATIONS: String = "tooManyOperations"
}

/** The workspaces a socket wants feed nudges for (replaces the previous set). */
@Serializable
data class SocketSubscribe(val workspaces: List<String>)

/** One page of one workspace: a page subscription's key. */
@Serializable
data class SocketPage(val workspaceId: String, val pageId: String)

/** Presence (A28): the page in view, or null when the window is hidden. Accepted only for an open page subscription. */
@Serializable
data class SocketPresence(
    val workspaceId: String,
    val pageId: String? = null,
    /** RTC R4: where the caret or selection is on [pageId]; null when the focus is not in the page's text. */
    val caret: SocketCaret? = null,
)

/**
 * A caret or selection in one block (docs/rtc.md §5): [anchor] and [focus] are characters of block [blockId] with a
 * side, so the caret stays on its characters while others type. A selection across blocks (docs/editor.md §4) names
 * its anchor's block in [anchorBlockId] (null: the same block). [typing]: the sender changed the text since its
 * previous caret message (shows "Typing in …").
 */
@Serializable
data class SocketCaret(
    val blockId: String,
    val anchor: SocketCharRef,
    val focus: SocketCharRef,
    val anchorBlockId: String? = null,
    val typing: Boolean = false,
) {
    /** Bounded ids and known sides: what the server relays (anything else is dropped as no caret). */
    fun isWellFormed(): Boolean =
        isBoundedId(blockId) && anchorBlockId?.let(::isBoundedId) != false && anchor.isWellFormed() && focus.isWellFormed()

    private fun isBoundedId(id: String): Boolean = id.isNotEmpty() && id.length <= CaretLimits.MAX_ID_LENGTH
}

/**
 * One end of a [SocketCaret]: character [id] (`"<replica>@<clock>"`, core/text `CharId.toString()`) and the [side]
 * ([CaretSides]) the caret sticks to. A null [id] is the start of the block (an empty block has no characters).
 */
@Serializable
data class SocketCharRef(val id: String? = null, val side: String = CaretSides.BEFORE) {
    fun isWellFormed(): Boolean =
        (side == CaretSides.BEFORE || side == CaretSides.AFTER) && (id == null || (id.length <= CaretLimits.MAX_ID_LENGTH && '@' in id))
}

/** Values of [SocketCharRef.side]. */
object CaretSides {
    const val BEFORE: String = "before"
    const val AFTER: String = "after"
}

/** Bounds of a relayed caret (RTC R4). */
object CaretLimits {
    /** A block id or a character id longer than this is not relayed. */
    const val MAX_ID_LENGTH: Int = 96
}

/** Caret timing (RTC R4, docs/rtc.md §5). */
object CaretTiming {
    /** The client sends at most one caret change per this interval (10 per second), conflated. */
    const val MIN_INTERVAL_MILLIS: Long = 100

    /** The server relays caret changes at most once per this interval per page (conflated). */
    const val RELAY_INTERVAL_MILLIS: Long = 100

    /** Without movement or typing for this long, a caret is idle (its flag shrinks to a dot). Local receive time. */
    const val IDLE_MILLIS: Long = 3_000
}

/** One server message; exactly one field is set. */
@Serializable
data class SocketServerMessage(
    val feed: FeedNudge? = null,
    val access: SocketAccess? = null,
    val opened: SocketPage? = null,
    /** [SocketSessionStatus.REVOKED]; the socket closes right after. */
    val session: String? = null,
    /**
     * `{"workspace":{"workspaceId"}}`: the workspace's metadata changed (its icon, later its name): refetch
     * `GET /api/v1/w/{id}` or the workspace list. Sent to members following the workspace.
     */
    val workspace: SocketWorkspace? = null,
    /** A [SocketErrors] value. */
    val error: String? = null,
    /**
     * `{"me":{"hiddenChanged":<version>}}` (docs/accounts.md §7a GR4, GR5): the user's hidden set changed on another
     * device: refetch `GET /api/v1/me/hidden` and the workspace list. Sent to every socket of the user, about the user only.
     */
    val me: SocketMe? = null,
    /** `{"presence":{"workspaceId","pageId","viewers":[…]}}` (A28): the other viewers of an open page. */
    val presence: SocketPresenceList? = null,
    /** RTC R3: the answer to `hello` ([SocketHelloReply]). */
    val hello: SocketHelloReply? = null,
    /** RTC R3: the answer to one `op` ([SocketAck]). */
    val ack: SocketAck? = null,
    /** RTC R3: another device's committed operation on an open page ([SocketLive]). */
    val live: SocketLive? = null,
    /** RTC R3: the live relay was switched off ([SocketLiveOff]). */
    val liveOff: SocketLiveOff? = null,
    /** `{"carets":{"workspaceId","pageId","carets":[…]}}` (RTC R4): the other viewers' carets on an open page. */
    val carets: SocketCaretList? = null,
    /**
     * `{"files":{"workspaceId"}}` (docs/files.md §6): a file the receiver may see was renamed or deleted. Ask again for
     * the names shown and the list. Older apps ignore it.
     */
    val files: SocketFiles? = null,
)

/** The workspace whose files changed; deliberately no ids. */
@Serializable
data class SocketFiles(val workspaceId: String)

/**
 * The carets of one open page's other viewers (RTC R4), as the receiving socket may see them: one per socket (a person
 * on two devices has two). The client joins them with the `presence` list by [PresenceCaret.viewerId] for names and
 * colours.
 */
@Serializable
data class SocketCaretList(val workspaceId: String, val pageId: String, val carets: List<PresenceCaret>)

/**
 * One other viewer's caret (RTC R4): [viewerId] is their [PresenceViewer.id]; [sessionId] an opaque random id of their
 * socket (stable while it stays connected, never a server id); the rest as in [SocketCaret].
 */
@Serializable
data class PresenceCaret(
    val viewerId: String,
    val sessionId: String,
    val blockId: String,
    val anchor: SocketCharRef,
    val focus: SocketCharRef,
    val anchorBlockId: String? = null,
    val typing: Boolean = false,
)

/**
 * The viewers of one open page (A28), as the receiving socket may see them. Shaped for growth: RTC (A29) adds each
 * viewer's block and selection to [PresenceViewer] without changing this message.
 */
@Serializable
data class SocketPresenceList(val workspaceId: String, val pageId: String, val viewers: List<PresenceViewer>)

/**
 * One other viewer of a page (A28). [id] is the user's id, or an opaque id of one link session for a link guest
 * ([guest] true; [displayName] is "Visitor" or the name the visitor typed, with " (visitor)"; [linkGuestName]). [colorIndex] is in
 * `0 until` [PresenceColors.COUNT], the same for one [id] on every device.
 */
@Serializable
data class PresenceViewer(
    val id: String,
    val displayName: String,
    val colorIndex: Int,
    val guest: Boolean = false,
)

/** Presence's timing (A28). */
object PresenceTiming {
    /** The client repeats its presence this often while the window is visible. */
    const val HEARTBEAT_SECONDS: Int = 25

    /** The server forgets a viewer it hasn't heard from for this long. */
    const val EXPIRY_SECONDS: Int = 60

    /** At most one presence message per socket in this interval (the client paces; the server conflates). */
    const val MIN_INTERVAL_MILLIS: Long = 1_000
}

/** The presence colours (A28): a stable index per viewer id, so one person has one colour for everyone. */
object PresenceColors {
    const val COUNT: Int = 8

    /** FNV-1a over [id]'s UTF-8 bytes, modulo [COUNT]: the same on every platform. */
    fun indexOf(id: String): Int {
        var hash = 0x811c9dc5.toInt()
        for (byte in id.encodeToByteArray()) {
            hash = hash xor (byte.toInt() and 0xff)
            hash *= 0x01000193
        }
        return ((hash.toLong() and 0xffffffffL) % COUNT).toInt()
    }
}

/**
 * How a link holder without an account is named in presence and history (A25, A28): "Visitor", or "Lukas (visitor)" if
 * they typed a name. ("Guest" is someone with an account, guest-accounts.md; decided 2026-11-30.)
 */
fun linkGuestName(typedName: String?): String = typedName?.trim()?.takeIf { it.isNotEmpty() }?.let { "$it (visitor)" } ?: "Visitor"

/** Whether [name] is an anonymous link holder's ([linkGuestName] of null); servers before 2026-11-30 sent "Guest (link)". */
fun isAnonymousLinkGuestName(name: String): Boolean = name == linkGuestName(null) || name == "Guest (link)"

/** The name a link holder typed, from their shown name ("Lukas (visitor)", or "Lukas (guest)" from an older server). */
fun typedLinkGuestName(name: String): String = name.removeSuffix(" (visitor)").removeSuffix(" (guest)")

/** A change of the socket owner's own per-user state ([SocketServerMessage.me]); exactly one field is set. */
@Serializable
data class SocketMe(
    /** The new version of the user's hidden set (`GET /api/v1/me/hidden`). */
    val hiddenChanged: Long? = null,
    /** The user's new inbox version (notifications-api.md §8): fetch `GET /api/v1/me/inbox?since=` and merge. */
    val inboxChanged: Long? = null,
)

/**
 * An access change the socket's owner must react to (A21). [status] is [SocketAccessStatus.LOST] or
 * [SocketAccessStatus.CHANGED]; [pageId] null means the whole workspace.
 *
 * [targetWorkspaceId] (move-across-workspaces.md §2.8): with [SocketAccessStatus.LOST] on a page, the page moved to
 * that workspace; set **only** for a signed-in principal who can view it there now (everyone else gets the plain
 * `lost`). The status stays `lost`, so clients that don't know the field drop the subscription as before.
 */
@Serializable
data class SocketAccess(val workspaceId: String, val pageId: String? = null, val status: String, val targetWorkspaceId: String? = null)

/** A workspace whose metadata changed ([SocketServerMessage.workspace]). */
@Serializable
data class SocketWorkspace(val workspaceId: String)

/** Values of [SocketAccess.status]. */
object SocketAccessStatus {
    /** The page (or workspace) is no longer visible; its subscription was dropped. Close the editor on it. */
    const val LOST: String = "lost"

    /** The level on the open page changed (still visible); fetch the feed for the new level. */
    const val CHANGED: String = "changed"
}

/** Values of [SocketServerMessage.session]. */
object SocketSessionStatus {
    const val REVOKED: String = "revoked"
}

/** Values of [SocketServerMessage.error]. */
object SocketErrors {
    /** An `open` beyond [SocketLimits.MAX_OPEN_PAGES]. */
    const val TOO_MANY_OPEN_PAGES: String = "tooManyOpenPages"

    /** A `subscribe` with more than [SocketLimits.MAX_SUBSCRIBE_IDS] ids. */
    const val TOO_MANY_WORKSPACES: String = "tooManyWorkspaces"

    /** A frame that isn't one [SocketClientMessage] with exactly one field. */
    const val INVALID_MESSAGE: String = "invalidMessage"
}

/** The socket's limits (A27, A35). */
object SocketLimits {
    /** Page subscriptions per socket. */
    const val MAX_OPEN_PAGES: Int = 8

    /** Workspace ids per `subscribe`. */
    const val MAX_SUBSCRIBE_IDS: Int = 100

    /** Inbound messages per [MESSAGE_WINDOW_SECONDS]; more closes the socket. */
    const val MESSAGE_BURST: Int = 20
    const val MESSAGE_WINDOW_SECONDS: Int = 10

    /**
     * RTC R4: presence messages that carry a caret get their own budget of this many per [CARET_WINDOW_MILLIS] (the
     * client sends at most 10 per second) before they count against [MESSAGE_BURST], so caret updates never close the
     * socket while a flood of them still does.
     */
    const val CARET_BURST: Int = 30
    const val CARET_WINDOW_MILLIS: Long = 2_000
}
