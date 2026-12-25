package io.hiki.server.notifications

import io.hiki.core.access.UserId
import io.hiki.core.comments.CommentLinks
import io.hiki.core.notifications.InboxApi
import io.hiki.core.notifications.InboxDelta
import io.hiki.core.notifications.InboxMatching
import io.hiki.core.notifications.InboxQueryPage
import io.hiki.core.notifications.InboxReadRequest
import io.hiki.core.notifications.InboxWireActor
import io.hiki.core.notifications.InboxWireItem
import io.hiki.core.notifications.NotificationActor
import io.hiki.core.notifications.NotificationKind
import io.hiki.server.DeviceGate
import io.hiki.server.Outgoing
import io.hiki.server.accounts.AccountsDatabase
import io.hiki.server.accounts.AccountsSql
import io.hiki.server.crypto.sha256
import io.hiki.server.crypto.toHex
import io.hiki.server.notifications.InboxStore.currentVersion
import io.hiki.server.notifications.InboxStore.nextVersion
import io.hiki.server.notifications.InboxStore.placeholders
import kotlin.time.Clock

/**
 * The Inbox's reads and the user's state changes (notifications-api.md §5, §7, §8). Every read resolves access per
 * item against the current snapshot: an item whose page the user can't View now, whose workspace is gone or whose page
 * is in the trash is left out (it comes back with access); account items always show. Names and titles are resolved
 * here, never stored. State changes are idempotent (a device replays them after being offline).
 */
class InboxService internal constructor(
    private val database: AccountsDatabase,
    private val clock: Clock,
    private val hooks: InboxHooks,
) {
    /**
     * `GET /api/v1/me/inbox?since=&accessHash=`: what changed after [since], or the whole set (capped) when [since] is
     * 0, older than the kept tombstones, or [accessHash] differs from the access the user has now.
     */
    suspend fun delta(userId: UserId, since: Long, accessHash: String?): InboxDelta = deltaOf(userId, since, accessHash).first

    /** [delta] as the bytes for the user's device: every item through the gate of its workspace ([DeviceGate.inboxDelta]). */
    internal suspend fun deltaOutgoing(userId: UserId, since: Long, accessHash: String?): Outgoing {
        val (delta, gates) = deltaOf(userId, since, accessHash)
        return DeviceGate.inboxDelta(delta, gates)
    }

    /** [delta] and the user's gates of the workspaces it resolved pages in. */
    private suspend fun deltaOf(userId: UserId, since: Long, accessHash: String?): Pair<InboxDelta, Map<String, DeviceGate>> {
        val recipient = InboxRecipient.Person(userId)
        val user = recipient.key
        val (version, floor, rows) = database.transaction {
            val (version, floor) = currentVersion(user)
            Triple(version, floor, query("SELECT ${InboxStore.COLUMNS} FROM notifications WHERE user_id = ?", user, readRow = InboxStore::readRow))
        }
        val resolution = resolve(recipient, rows)
        val shown = rows.filter { resolution.shows(it) }
        val unread = shown.filter { it.unread }
        val unreadMentions = unread.count { NotificationKind.fromWire(it.kind)?.isMention == true }
        val full = since <= 0 || since < floor || since > version || accessHash != resolution.accessHash
        if (full) {
            val newestFirst = shown.sortedWith(NEWEST_FIRST)
            val kept = if (newestFirst.size <= InboxApi.CAP) newestFirst else {
                val unreadIds = unread.mapTo(HashSet()) { it.id }
                val room = (InboxApi.CAP - unreadIds.size).coerceAtLeast(0)
                val others = newestFirst.filter { it.id !in unreadIds }.take(room).mapTo(HashSet()) { it.id }
                newestFirst.filter { it.id in unreadIds || it.id in others }
            }
            return InboxDelta(
                items = kept.map { resolution.wire(it) }, version = version, accessHash = resolution.accessHash, full = true,
                capped = kept.size < newestFirst.size, unread = unread.size, unreadMentions = unreadMentions,
            ) to resolution.gates
        }
        val changed = rows.filter { it.version > since }
        val tombstones = database.transaction {
            query("SELECT id FROM notification_tombstones WHERE user_id = ? AND version > ?", user, since) { it.text(0) }
        }
        return InboxDelta(
            items = changed.filter { resolution.shows(it) }.sortedWith(NEWEST_FIRST).map { resolution.wire(it) },
            removed = tombstones + changed.filterNot { resolution.shows(it) }.map { it.id },
            version = version, accessHash = resolution.accessHash, full = false,
            unread = unread.size, unreadMentions = unreadMentions,
        ) to resolution.gates
    }

    /**
     * `GET /api/v1/me/inbox/query`: [query]'s matches, newest first, after [cursor] (`<at>:<id>` of the last item of
     * the previous page). The same rules as the device's search ([io.hiki.core.notifications.InboxMatching]).
     */
    suspend fun query(userId: UserId, query: InboxServerQuery, cursor: String?, limit: Int): InboxQueryPage =
        query(InboxRecipient.Person(userId), query, cursor, limit)

    /** [query] as the bytes for the user's device: every item through the gate of its workspace ([DeviceGate.inboxQueryPage]). */
    internal suspend fun queryOutgoing(userId: UserId, query: InboxServerQuery, cursor: String?, limit: Int): Outgoing {
        val recipient = InboxRecipient.Person(userId)
        val (page, gates) = queryOf(recipient, query, cursor, limit, recipient, accountItems = true)
        return DeviceGate.inboxQueryPage(page, gates)
    }

    /**
     * [query] over [recipient]'s items as [viewer] sees them (§10: an agent reading its owner's inbox sees only the
     * pages it can reach itself, and no account items when [accountItems] is false).
     */
    suspend fun query(
        recipient: InboxRecipient,
        query: InboxServerQuery,
        cursor: String?,
        limit: Int,
        viewer: InboxRecipient = recipient,
        accountItems: Boolean = true,
    ): InboxQueryPage = queryOf(recipient, query, cursor, limit, viewer, accountItems).first

    /** [query] and [viewer]'s gates of the workspaces it resolved pages in (the newest snapshot of each). */
    private suspend fun queryOf(
        recipient: InboxRecipient,
        query: InboxServerQuery,
        cursor: String?,
        limit: Int,
        viewer: InboxRecipient,
        accountItems: Boolean,
    ): Pair<InboxQueryPage, Map<String, DeviceGate>> {
        val gates = HashMap<String, DeviceGate>()
        val pageSize = limit.coerceIn(1, InboxApi.MAX_QUERY_LIMIT)
        val words = InboxMatching.words(query.words)
        var after = parseCursor(cursor)
        val found = ArrayList<InboxWireItem>()
        while (found.size <= pageSize) {
            val batch = database.transaction { candidates(recipient.key, query, after, SCAN_BATCH) }
            if (batch.isEmpty()) break
            val resolution = resolve(viewer, batch, accountItems)
            gates.putAll(resolution.gates)
            for (row in batch) {
                if (!resolution.shows(row)) continue
                val item = resolution.wire(row)
                if (query.actorIds.isNotEmpty() && item.actor?.id !in query.actorIds) continue
                if (query.pageIds.isNotEmpty() && item.pageId !in query.pageIds) continue
                if (!InboxMatching.matches(words, listOf(item.excerpt, item.quote, item.pageTitle, item.actor?.name, item.workspaceName))) continue
                found += item
                if (found.size > pageSize) break
            }
            if (batch.size < SCAN_BATCH) break
            after = batch.last().let { it.createdAt to it.id }
        }
        val page = found.take(pageSize)
        val nextCursor = if (found.size > pageSize) page.last().let { "${it.at}:${it.id}" } else null
        return InboxQueryPage(page, nextCursor) to gates
    }

    /**
     * `POST /read`: [request]'s ids and every item of the same threads, or a page's thread (a null thread: the page's
     * MentionInPage items). Returns the user's version.
     */
    suspend fun markRead(userId: UserId, request: InboxReadRequest): Long = markRead(InboxRecipient.Person(userId), request)

    /** [markRead] for any recipient (an agent marks its own items read through MCP, §10). */
    suspend fun markRead(recipient: InboxRecipient, request: InboxReadRequest): Long {
        val user = recipient.key
        val now = clock.now().toEpochMilliseconds()
        return change(recipient.key) {
            val ids = LinkedHashSet<String>()
            for (chunk in request.ids.take(InboxApi.MAX_IDS).chunked(InboxStore.CHUNK)) {
                ids += chunk
                val threads = query(
                    "SELECT workspace_id, thread_id FROM notifications WHERE user_id = ? AND thread_id IS NOT NULL AND id IN (${placeholders(chunk.size)})",
                    user, *chunk.toTypedArray(),
                ) { it.textOrNull(0) to it.text(1) }.toSet()
                for ((workspaceId, threadId) in threads) {
                    ids += query(
                        "SELECT id FROM notifications WHERE user_id = ? AND workspace_id IS ? AND thread_id = ?", user, workspaceId, threadId,
                    ) { it.text(0) }
                }
            }
            val workspaceId = request.workspaceId
            val pageId = request.pageId
            if (workspaceId != null && pageId != null) {
                ids += if (request.threadId != null) {
                    query("SELECT id FROM notifications WHERE user_id = ? AND workspace_id = ? AND thread_id = ?", user, workspaceId, request.threadId) { it.text(0) }
                } else {
                    query(
                        "SELECT id FROM notifications WHERE user_id = ? AND workspace_id = ? AND page_id = ? AND kind = ?",
                        user, workspaceId, pageId, NotificationKind.MentionInPage.name,
                    ) { it.text(0) }
                }
            }
            updateEach(user, ids, "read_at IS NULL", "read_at = ?", now)
        }
    }

    /** `POST /read-all`: exactly [ids] (what the device showed under its filters). */
    suspend fun markAllRead(userId: UserId, ids: List<String>): Long {
        val now = clock.now().toEpochMilliseconds()
        return change(userId.value) { updateEach(userId.value, ids, "read_at IS NULL", "read_at = ?", now) }
    }

    /** `POST /unread`. */
    suspend fun markUnread(userId: UserId, ids: List<String>): Long =
        change(userId.value) { updateEach(userId.value, ids, "read_at IS NOT NULL", "read_at = NULL") }

    /** `POST /archive`: archived implies read. */
    suspend fun archive(userId: UserId, ids: List<String>): Long {
        val now = clock.now().toEpochMilliseconds()
        return change(userId.value) { updateEach(userId.value, ids, "archived_at IS NULL", "archived_at = ?, read_at = COALESCE(read_at, ?)", now, now) }
    }

    /** Archives the user's item of [sourceKey], if any (a reminder snoozed or done, docs/scheduler.md §2.6). */
    suspend fun archiveSource(userId: UserId, sourceKey: String): Long {
        val now = clock.now().toEpochMilliseconds()
        return change(userId.value) {
            val ids = query("SELECT id FROM notifications WHERE user_id = ? AND source_key = ? AND archived_at IS NULL", userId.value, sourceKey) { it.text(0) }
            if (ids.isEmpty()) ids else updateEach(userId.value, ids, "archived_at IS NULL", "archived_at = ?, read_at = COALESCE(read_at, ?)", now, now)
        }
    }

    /** Brings the user's archived item of [sourceKey] back into the inbox, if any (a reminder marked not done). */
    suspend fun unarchiveSource(userId: UserId, sourceKey: String): Long = change(userId.value) {
        val ids = query("SELECT id FROM notifications WHERE user_id = ? AND source_key = ? AND archived_at IS NOT NULL", userId.value, sourceKey) { it.text(0) }
        if (ids.isEmpty()) ids else updateEach(userId.value, ids, "archived_at IS NOT NULL", "archived_at = NULL")
    }

    /** `POST /unarchive`: back in the inbox, read. */
    suspend fun unarchive(userId: UserId, ids: List<String>): Long =
        change(userId.value) { updateEach(userId.value, ids, "archived_at IS NOT NULL", "archived_at = NULL") }

    /**
     * Runs [update] (which returns the ids it must stamp, or the ids it changed) in one transaction: when it changed
     * anything, the rows get the user's next version and the user's sockets hear of it. Returns the version.
     */
    private suspend fun change(recipientKey: String, update: AccountsSql.() -> List<String>): Long {
        var changed = false
        val version = database.transaction {
            val ids = update()
            if (ids.isEmpty()) return@transaction currentVersion(recipientKey).first
            changed = true
            val version = nextVersion(recipientKey)
            for (chunk in ids.chunked(InboxStore.CHUNK)) {
                execute("UPDATE notifications SET version = ? WHERE user_id = ? AND id IN (${placeholders(chunk.size)})", version, recipientKey, *chunk.toTypedArray())
            }
            version
        }
        if (changed) hooks.announce(mapOf(recipientKey to version))
        return version
    }

    /**
     * The unread items [recipient] may see now, counted by kind (§10's notice on MCP results): read-time access applies,
     * so the count never includes an item the recipient couldn't open.
     */
    suspend fun unreadByKind(recipient: InboxRecipient): Map<NotificationKind, Int> {
        val rows = database.transaction {
            query("SELECT ${InboxStore.COLUMNS} FROM notifications WHERE user_id = ? AND read_at IS NULL AND archived_at IS NULL", recipient.key, readRow = InboxStore::readRow)
        }
        if (rows.isEmpty()) return emptyMap()
        val resolution = resolve(recipient, rows)
        return rows.filter { resolution.shows(it) }.mapNotNull { NotificationKind.fromWire(it.kind) }.groupingBy { it }.eachCount()
    }

    /** The cheap pre-check of [unreadByKind]: the stored unread count and the recipient's version, no access resolution. */
    suspend fun storedUnread(recipient: InboxRecipient): Pair<Long, Long> = database.transaction {
        count("SELECT COUNT(*) FROM notifications WHERE user_id = ? AND read_at IS NULL AND archived_at IS NULL", recipient.key) to currentVersion(recipient.key).first
    }

    /** Sets [assignment] on the user's rows of [ids] that match [condition]; returns the ids it changed. */
    private fun AccountsSql.updateEach(user: String, ids: Collection<String>, condition: String, assignment: String, vararg values: Any?): List<String> {
        val changed = ArrayList<String>()
        for (chunk in ids.distinct().take(InboxApi.MAX_IDS).chunked(InboxStore.CHUNK)) {
            val list = placeholders(chunk.size)
            changed += query("SELECT id FROM notifications WHERE user_id = ? AND $condition AND id IN ($list)", user, *chunk.toTypedArray()) { it.text(0) }
            execute("UPDATE notifications SET $assignment WHERE user_id = ? AND $condition AND id IN ($list)", *values, user, *chunk.toTypedArray())
        }
        return changed
    }

    private fun AccountsSql.candidates(user: String, query: InboxServerQuery, after: Pair<Long, String>?, limit: Int): List<StoredNotification> {
        val conditions = arrayListOf("user_id = ?")
        val arguments = arrayListOf<Any?>(user)
        conditions += if (query.archived) "archived_at IS NOT NULL" else "archived_at IS NULL"
        if (query.unread && !query.archived) conditions += "read_at IS NULL"
        if (query.mentions) {
            conditions += "kind IN (?, ?)"
            arguments += NotificationKind.MentionInComment.name
            arguments += NotificationKind.MentionInPage.name
        }
        if (query.reminders) {
            conditions += "kind = ?"
            arguments += NotificationKind.Reminder.name
        }
        if (query.since != null) {
            conditions += "created_at > ?"
            arguments += query.since
        }
        if (query.workspaceId != null) {
            // "This workspace" keeps the items without a page (account items, invitations), as on the device.
            conditions += "(workspace_id = ? OR page_id IS NULL)"
            arguments += query.workspaceId
        }
        if (after != null) {
            conditions += "(created_at < ? OR (created_at = ? AND id < ?))"
            arguments += after.first
            arguments += after.first
            arguments += after.second
        }
        return query(
            "SELECT ${InboxStore.COLUMNS} FROM notifications WHERE ${conditions.joinToString(" AND ")} ORDER BY created_at DESC, id DESC LIMIT $limit",
            *arguments.toTypedArray(), readRow = InboxStore::readRow,
        )
    }

    private fun parseCursor(cursor: String?): Pair<Long, String>? {
        val separator = cursor?.indexOf(':') ?: return null
        if (separator <= 0) return null
        val at = cursor.substring(0, separator).toLongOrNull() ?: return null
        return at to cursor.substring(separator + 1)
    }

    /** Access (as [viewer] sees it), titles and names for [rows], one resolution per workspace and actor. */
    private suspend fun resolve(viewer: InboxRecipient, rows: List<StoredNotification>, accountItems: Boolean = true): Resolution {
        val byWorkspace = HashMap<String, MutableSet<String>>()
        for (row in rows) {
            val workspaceId = row.workspaceId ?: continue
            row.pageId?.let { byWorkspace.getOrPut(workspaceId, ::HashSet) += it }
            // Pages the excerpt links to: their titles are filled in with the viewer's own access (CommentLinks.forViewer).
            row.event?.excerpt?.let { excerpt -> CommentLinks.targetsIn(excerpt).forEach { byWorkspace.getOrPut(workspaceId, ::HashSet) += it.value } }
        }
        val workspaceIds = rows.mapNotNullTo(HashSet()) { it.workspaceId }
        val people = HashSet<String>()
        val agents = HashSet<String>()
        for (row in rows) {
            when (val actor = row.event?.actor) {
                is NotificationActor.Person -> people += actor.userId
                is NotificationActor.Agent -> { agents += actor.agentId; people += actor.ownerUserId }
                else -> Unit
            }
        }
        val names = database.transaction {
            val workspaceNames = workspaceIds.chunked(InboxStore.CHUNK).flatMap { chunk ->
                query("SELECT id, name FROM workspaces WHERE deleted_at IS NULL AND id IN (${placeholders(chunk.size)})", *chunk.toTypedArray()) { it.text(0) to it.text(1) }
            }.toMap()
            val personNames = people.chunked(InboxStore.CHUNK).flatMap { chunk ->
                // A deleted author keeps their name, marked (ShownNames): "Name (deleted)".
                query("SELECT id, display_name, status FROM users WHERE id IN (${placeholders(chunk.size)})", *chunk.toTypedArray()) {
                    it.text(0) to io.hiki.server.accounts.ShownNames.of(it.text(1), it.text(2))
                }
            }.toMap()
            val agentNames = agents.chunked(InboxStore.CHUNK).flatMap { chunk ->
                query("SELECT id, name FROM agents WHERE id IN (${placeholders(chunk.size)})", *chunk.toTypedArray()) { it.text(0) to it.text(1) }
            }.toMap()
            Names(workspaceNames, personNames, agentNames)
        }
        val pages = HashMap<String, InboxPage>()
        val gates = HashMap<String, DeviceGate>()
        val resolver = hooks.pages
        for ((workspaceId, pageIds) in byWorkspace) {
            if (resolver == null || workspaceId !in names.workspaces) continue
            val found = resolver.resolve(viewer, workspaceId, pageIds.toSet()) ?: continue
            gates[workspaceId] = found.gate
            for ((pageId, page) in found.pages) {
                if (!page.trashed) pages[pageKey(workspaceId, pageId)] = page
            }
        }
        val files = HashMap<String, String>()
        for ((workspaceId, ofWorkspace) in rows.filter { it.fileId != null && it.workspaceId in names.workspaces }.groupBy { it.workspaceId!! }) {
            val found = hooks.files?.resolve(viewer, workspaceId, ofWorkspace.mapTo(HashSet()) { it.fileId!! }) ?: continue
            if (workspaceId !in gates) gates[workspaceId] = found.gate
            for ((fileId, name) in found.names) files[pageKey(workspaceId, fileId)] = name
        }
        return Resolution(pages, files, names, accountItems, gates)
    }

    private class Names(val workspaces: Map<String, String>, val people: Map<String, String>, val agents: Map<String, String>)

    private inner class Resolution(
        private val pages: Map<String, InboxPage>,
        /** The current names of the unused files the viewer may still delete ([InboxFiles]). */
        private val files: Map<String, String>,
        private val names: Names,
        private val accountItems: Boolean,
        /** The viewer's gate in each workspace whose pages were resolved, at the snapshot [pages] were read from. */
        val gates: Map<String, DeviceGate>,
    ) {
        /** A hash of which pages of the user's items they can View now (§8), and which files' items hold: a change makes the next answer full. */
        val accessHash: String = sha256((pages.keys.sorted() + files.entries.map { (key, name) -> "$key $name" }.sorted()).joinToString("\n").encodeToByteArray()).toHex().take(16)

        fun shows(row: StoredNotification): Boolean {
            if (row.event == null) return false
            val workspaceId = row.workspaceId ?: return accountItems
            if (workspaceId !in names.workspaces) return false
            if (NotificationKind.fromWire(row.kind) == NotificationKind.FileCheck) return row.fileId?.let { pageKey(workspaceId, it) in files } == true
            val pageId = row.pageId ?: return accountItems
            return pageKey(workspaceId, pageId) in pages
        }

        fun wire(row: StoredNotification): InboxWireItem {
            val event = row.event!!
            val page = row.workspaceId?.let { workspaceId -> row.pageId?.let { pages[pageKey(workspaceId, it)] } }
            return InboxWireItem(
                id = row.id, kind = row.kind, sourceKey = row.sourceKey ?: "legacy:${row.id}", at = row.createdAt,
                readAt = row.readAt, archivedAt = row.archivedAt, actor = actorOf(event.actor),
                workspaceId = row.workspaceId, workspaceName = row.workspaceId?.let { names.workspaces[it] },
                pageId = row.pageId, pageTitle = page?.title?.ifBlank { UNTITLED }, pageIcon = page?.icon, pagePath = page?.path.orEmpty(),
                target = event.target, excerpt = event.excerpt?.let { excerptFor(row.workspaceId, it) }, quote = event.quote, version = row.version, reminder = event.reminder,
                check = row.fileId?.let { fileId -> event.check?.copy(subjectName = files[pageKey(row.workspaceId!!, fileId)]) } ?: event.check,
            )
        }

        /**
         * [excerpt] with each page link titled as this viewer may see it: the current title of a page they can see, no
         * text (`[](hiki:page/<id>)`, shown as "No access") for one they can't.
         */
        private fun excerptFor(workspaceId: String?, excerpt: String): String {
            if (workspaceId == null) return excerpt
            return CommentLinks.forViewer(excerpt, { linked -> pages[pageKey(workspaceId, linked.value)]?.title })
        }

        private fun actorOf(actor: NotificationActor?): InboxWireActor? = when (actor) {
            null -> null
            is NotificationActor.Person -> InboxWireActor(InboxWireActor.PERSON, actor.userId, names.people[actor.userId] ?: FORMER_USER)
            is NotificationActor.Agent -> InboxWireActor(
                InboxWireActor.AGENT, actor.agentId, names.agents[actor.agentId] ?: FORMER_AGENT, ownerName = names.people[actor.ownerUserId],
            )
            is NotificationActor.LinkHolder -> InboxWireActor(InboxWireActor.LINK, actor.linkId, actor.displayName)
        }
    }

    companion object {
        private const val SCAN_BATCH = 500
        private const val UNTITLED = "Untitled"
        private const val FORMER_USER = "Former user"
        private const val FORMER_AGENT = "Removed agent"
        private val NEWEST_FIRST = compareByDescending<StoredNotification> { it.createdAt }.thenByDescending { it.id }

        /** The file a [NotificationKind.FileCheck] item is about. */
        private val StoredNotification.fileId: String?
            get() = event?.check?.takeIf { kind == NotificationKind.FileCheck.name && workspaceId != null }?.subjectId?.substringAfter('/')

        private fun pageKey(workspaceId: String, pageId: String): String = "$workspaceId/$pageId"
    }
}

/** `/query`'s filters (see [io.hiki.core.notifications.InboxMatching] and the device's `InboxQuery`). */
data class InboxServerQuery(
    val words: String = "",
    val actorIds: Set<String> = emptySet(),
    val pageIds: Set<String> = emptySet(),
    val workspaceId: String? = null,
    val unread: Boolean = false,
    val mentions: Boolean = false,
    /** docs/scheduler.md Q3: the Inbox's Reminders filter. */
    val reminders: Boolean = false,
    val archived: Boolean = false,
    /** Only items newer than this (epoch ms): MCP's `since`. */
    val since: Long? = null,
)
