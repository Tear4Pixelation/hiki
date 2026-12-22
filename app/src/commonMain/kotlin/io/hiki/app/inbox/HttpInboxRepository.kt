package io.hiki.app.inbox

import io.hiki.core.notifications.InboxApi
import io.hiki.core.notifications.InboxDelta
import io.hiki.core.notifications.InboxIdsRequest
import io.hiki.core.notifications.InboxMatching
import io.hiki.core.notifications.InboxQueryPage
import io.hiki.core.notifications.InboxReadRequest
import io.hiki.core.notifications.InboxWireActor
import io.hiki.core.notifications.InboxWireItem
import io.hiki.core.notifications.NotificationKind
import io.hiki.core.notifications.PageFollowRequest
import io.hiki.core.notifications.ThreadMuteRequest
import io.ktor.http.encodeURLParameter
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.time.Clock

/** How a server call ended, as the inbox needs it. */
sealed interface InboxAnswer<out Value> {
    data class Done<Value>(val value: Value) : InboxAnswer<Value>

    /** Offline, the server failed, or the session ended: keep it and try again later. */
    data object Unavailable : InboxAnswer<Nothing>

    /** The server refused it: drop it (a replay would be refused again). */
    data object Refused : InboxAnswer<Nothing>
}

/** The Inbox's endpoints for one account (notifications-api.md §8). */
interface InboxRemote {
    suspend fun delta(since: Long, accessHash: String?): InboxAnswer<InboxDelta>

    /** `GET /query` with [query] already encoded (`unread&q=…`). */
    suspend fun query(query: String): InboxAnswer<InboxQueryPage>

    suspend fun send(action: PendingInboxAction): InboxAnswer<Unit>
}

/**
 * The real [InboxRepository] of one signed-in account: the local set ([InboxLocalStore]) merged with the server's
 * deltas, filtered on the device ([InboxSearch]). State changes apply here at once, queue in the store and replay in
 * order ([flush]); a delta arriving meanwhile is merged, then the queued changes are applied over it again so the list
 * never flickers back. The store is per account and is cleared on sign-out ([forget]).
 */
class HttpInboxRepository(
    private val accountKey: String,
    private val remote: InboxRemote,
    private val store: InboxLocalStore,
    private val scope: CoroutineScope,
    private val clock: Clock = Clock.System,
    /** Other people for `@` suggestions (members of the account's workspaces); the inbox's own actors come first. */
    private val directory: suspend (prefix: String) -> List<InboxPerson> = { emptyList() },
) : InboxRepository {
    private val lock = Mutex()
    private var stored: StoredInbox = store.load(accountKey) ?: StoredInbox()
    private val mutableState = MutableStateFlow(stateOf(stored, loaded = stored.version > 0 || stored.items.isNotEmpty()))
    override val state: StateFlow<InboxState> = mutableState.asStateFlow()
    private var syncJob: Job? = null

    /** Starts the first sync (and the replay of anything queued from an earlier run). */
    fun start() {
        syncJob = scope.launch { refresh() }
    }

    override suspend fun refresh() {
        flush()
        val since: Long
        val accessHash: String?
        lock.withLock {
            since = stored.version
            accessHash = stored.accessHash
        }
        val delta = (remote.delta(since, accessHash) as? InboxAnswer.Done)?.value
        lock.withLock {
            if (delta != null) {
                val merged = if (delta.full) delta.items else merge(stored.items, delta)
                stored = stored.copy(version = delta.version, accessHash = delta.accessHash, capped = if (delta.full) delta.capped else stored.capped, items = capped(merged))
                store.save(accountKey, stored)
            }
            publish(loaded = true)
        }
    }

    override suspend fun markRead(ids: Collection<String>) = act(PendingInboxAction(InboxApi.READ_PATH, read = InboxReadRequest(ids = ids.toList()), at = now()))

    override suspend fun markUnread(ids: Collection<String>) = act(PendingInboxAction(InboxApi.UNREAD_PATH, ids = InboxIdsRequest(ids.toList())))

    override suspend fun markThreadRead(workspaceId: String, pageId: String, threadId: String?) =
        act(PendingInboxAction(InboxApi.READ_PATH, read = InboxReadRequest(workspaceId = workspaceId, pageId = pageId, threadId = threadId), at = now()))

    override suspend fun markAllRead(ids: Collection<String>) = act(PendingInboxAction(InboxApi.READ_ALL_PATH, ids = InboxIdsRequest(ids.toList()), at = now()))

    override suspend fun archive(ids: Collection<String>) = act(PendingInboxAction(InboxApi.ARCHIVE_PATH, ids = InboxIdsRequest(ids.toList()), at = now()))

    override suspend fun unarchive(ids: Collection<String>) = act(PendingInboxAction(InboxApi.UNARCHIVE_PATH, ids = InboxIdsRequest(ids.toList())))

    override suspend fun muteThread(workspaceId: String, pageId: String, threadId: String) =
        act(PendingInboxAction(InboxApi.THREAD_MUTES_PATH, mute = ThreadMuteRequest(workspaceId, threadId, muted = true)))

    override suspend fun setThreadMuted(workspaceId: String, pageId: String, threadId: String, muted: Boolean) =
        act(PendingInboxAction(InboxApi.THREAD_MUTES_PATH, mute = ThreadMuteRequest(workspaceId, threadId, muted = muted)))

    override suspend fun setPageFollow(workspaceId: String, pageId: String, follow: Boolean) =
        act(PendingInboxAction(InboxApi.FOLLOWS_PATH, follow = PageFollowRequest(workspaceId, pageId, if (follow) "follow" else "mute")))

    override suspend fun queryServer(query: InboxQuery, cursor: String?): InboxQueryResult {
        val parameters = buildList {
            if (query.unread) add("unread")
            if (query.mentions) add("mentions")
            if (query.reminders) add("reminders")
            if (query.archived) add("archived")
            query.workspaceId?.let { add("workspace=${encode(it)}") }
            query.actorIds.forEach { add("actor=${encode(it)}") }
            query.pageIds.forEach { add("page=${encode(it)}") }
            if (query.words.isNotBlank()) add("q=${encode(query.words)}")
            cursor?.let { add("before=${encode(it)}") }
        }.joinToString("&")
        return when (val answer = remote.query(parameters)) {
            is InboxAnswer.Done -> InboxQueryResult.Page(answer.value.items.mapNotNull(::itemOf), answer.value.nextCursor)
            else -> InboxQueryResult.Offline
        }
    }

    override suspend fun people(prefix: String): List<InboxPerson> {
        val words = InboxMatching.words(prefix)
        val fromInbox = state.value.items.mapNotNull { it.actor }.distinctBy { it.id }
            .filter { InboxMatching.matches(words, listOf(it.name)) }
            .map { InboxPerson(it.id, it.name, it.avatarUrl, it.isAgent, it.ownerName) }
        val known = fromInbox.mapTo(HashSet()) { it.userId }
        return fromInbox + directory(prefix).filter { it.userId !in known }
    }

    /** Sign-out: the account's inbox leaves this device. */
    fun forget() {
        syncJob?.cancel()
        store.clear(accountKey)
        stored = StoredInbox()
        mutableState.value = InboxState()
    }

    /**
     * Access lost on this device's socket (notifications-api.md §8 "faster still"): the page's items (or, with a null
     * [pageId], the workspace's) leave at once, before any fetch; the next delta confirms it.
     */
    suspend fun dropAccess(workspaceId: String, pageId: String?) = lock.withLock {
        stored = stored.copy(items = stored.items.filterNot { it.workspaceId == workspaceId && (pageId == null || it.pageId == pageId) })
        store.save(accountKey, stored)
        publish(loaded = true)
    }

    /** Sends the queued changes in order; stops at the first one that can't reach the server (kept for later). */
    suspend fun flush() {
        while (true) {
            val next = lock.withLock { stored.pending.firstOrNull() } ?: return
            if (remote.send(next) is InboxAnswer.Unavailable) return
            lock.withLock {
                stored = stored.copy(pending = stored.pending.drop(1))
                store.save(accountKey, stored)
            }
        }
    }

    private suspend fun act(action: PendingInboxAction) {
        lock.withLock {
            stored = stored.copy(pending = stored.pending + action)
            store.save(accountKey, stored)
            publish(loaded = true)
        }
        flush()
    }

    private fun publish(loaded: Boolean) {
        mutableState.value = stateOf(stored, loaded)
    }

    private fun stateOf(inbox: StoredInbox, loaded: Boolean): InboxState {
        val items = inbox.pending.fold(inbox.items) { items, action -> applyLocally(items, action) }
        return InboxState(items.sortedWith(NEWEST_FIRST).mapNotNull(::itemOf), loaded, inbox.capped)
    }

    private fun now(): Long = clock.now().toEpochMilliseconds()

    companion object {
        private val NEWEST_FIRST = compareByDescending<InboxWireItem> { it.at }.thenByDescending { it.id }

        /** [delta] merged into [items]: removed ids go, changed items replace theirs. */
        internal fun merge(items: List<InboxWireItem>, delta: InboxDelta): List<InboxWireItem> {
            val byId = LinkedHashMap<String, InboxWireItem>()
            for (item in items) byId[item.id] = item
            for (id in delta.removed) byId.remove(id)
            for (item in delta.items) byId[item.id] = item
            return byId.values.toList()
        }

        /** The device's cap ([InboxApi.CAP]): every unread item, then the newest of the rest. */
        internal fun capped(items: List<InboxWireItem>): List<InboxWireItem> {
            if (items.size <= InboxApi.CAP) return items
            val newestFirst = items.sortedWith(NEWEST_FIRST)
            val unread = newestFirst.filter { it.readAt == null && it.archivedAt == null }
            val room = (InboxApi.CAP - unread.size).coerceAtLeast(0)
            val kept = unread.mapTo(HashSet()) { it.id } + newestFirst.filter { it.readAt != null || it.archivedAt != null }.take(room).map { it.id }
            return newestFirst.filter { it.id in kept }
        }

        /** What [action] does to the list before the server confirms it (the same rules as the server's). */
        internal fun applyLocally(items: List<InboxWireItem>, action: PendingInboxAction): List<InboxWireItem> {
            val ids = action.ids?.ids?.toSet().orEmpty()
            return when (action.path) {
                InboxApi.READ_PATH -> {
                    val request = action.read ?: return items
                    val chosen = request.ids.toSet()
                    val threads = items.filter { it.id in chosen }.mapNotNull { item -> item.target?.threadId?.let { item.workspaceId to it } }.toSet()
                    items.map { item ->
                        val threadId = item.target?.threadId
                        val matches = item.id in chosen ||
                            (threadId != null && (item.workspaceId to threadId) in threads) ||
                            (request.workspaceId != null && item.workspaceId == request.workspaceId && (
                                if (request.threadId != null) threadId == request.threadId
                                else item.pageId == request.pageId && item.kind == NotificationKind.MentionInPage.name
                                ))
                        if (matches && item.readAt == null) item.copy(readAt = action.at) else item
                    }
                }
                InboxApi.READ_ALL_PATH -> items.map { if (it.id in ids && it.readAt == null) it.copy(readAt = action.at) else it }
                InboxApi.UNREAD_PATH -> items.map { if (it.id in ids) it.copy(readAt = null) else it }
                InboxApi.ARCHIVE_PATH -> items.map { if (it.id in ids && it.archivedAt == null) it.copy(archivedAt = action.at, readAt = it.readAt ?: action.at) else it }
                InboxApi.UNARCHIVE_PATH -> items.map { if (it.id in ids) it.copy(archivedAt = null) else it }
                else -> items
            }
        }

        /** The list's item of a wire item; null for a kind this app doesn't know (a newer server). */
        internal fun itemOf(wire: InboxWireItem): InboxItem? {
            val kind = NotificationKind.fromWire(wire.kind) ?: return null
            return InboxItem(
                id = wire.id, kind = kind, sourceKey = wire.sourceKey, at = wire.at, readAt = wire.readAt, archivedAt = wire.archivedAt,
                actor = wire.actor?.let { InboxActor(it.id, it.name, it.avatarUrl, it.kind == InboxWireActor.AGENT, it.ownerName) },
                workspaceId = wire.workspaceId, workspaceName = wire.workspaceName, pageId = wire.pageId, pageTitle = wire.pageTitle,
                pageIcon = wire.pageIcon, target = wire.target, excerpt = wire.excerpt, quote = wire.quote, reminder = wire.reminder, check = wire.check,
            )
        }

        private fun encode(value: String): String = value.encodeURLParameter()
    }
}
