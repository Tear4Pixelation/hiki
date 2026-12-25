package io.hiki.server.notifications

import io.hiki.core.access.AgentId
import io.hiki.core.access.UserId
import io.hiki.core.notifications.NotificationActor
import io.hiki.core.notifications.NotificationEvent
import io.hiki.core.notifications.NotificationKind
import io.hiki.core.model.newUuidV7
import io.hiki.server.AGENT_PREFIX
import io.hiki.server.DeviceGate
import io.hiki.server.LocalPrincipals
import io.hiki.server.accounts.AccountsDatabase
import io.hiki.server.notifications.InboxStore.deleteWithTombstones
import io.hiki.server.notifications.InboxStore.nextVersion
import io.hiki.server.notifications.InboxStore.placeholders
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes

/**
 * Whose inbox an item is in: a person's, or an MCP agent's own (notifications-api.md §10). [key] is what
 * `notifications.user_id` holds: the user id, or `agent:<agentId>` (user ids are UUIDs, so the two never meet).
 */
sealed interface InboxRecipient {
    val key: String

    /** The workspace principal whose access decides what the recipient may see (§4, §5). */
    val principalKey: String

    /** The person whose workspace blocks apply (the agent's owner). */
    val personId: UserId

    data class Person(val userId: UserId) : InboxRecipient {
        override val key: String get() = userId.value
        override val principalKey: String get() = LocalPrincipals.userKey(userId.value)
        override val personId: UserId get() = userId
    }

    data class Agent(val agentId: AgentId, val ownerUserId: UserId) : InboxRecipient {
        override val key: String get() = AGENT_KEY_PREFIX + agentId.value
        override val principalKey: String get() = AGENT_PREFIX + agentId.value
        override val personId: UserId get() = ownerUserId
    }

    companion object {
        const val AGENT_KEY_PREFIX = "agent:"
    }
}

/**
 * What the inbox needs from the workspaces (notifications-api.md §4, §5): for one recipient, which of a workspace's
 * pages they can View **now** (from the workspace file's access snapshot; an agent capped at its owner), with titles.
 * Hosted mode wires the workspace registry in ([io.hiki.server.workspaces.WorkspaceInboxPages]); tests use a fake.
 */
fun interface InboxPages {
    /**
     * The pages of [pageIds] that [viewer] can View in [workspaceId] (trashed ones included, marked; others are absent),
     * with the viewer's gate there; null when the workspace shows the viewer nothing now (blocked, or not openable).
     */
    suspend fun resolve(viewer: InboxRecipient, workspaceId: String, pageIds: Set<String>): InboxWorkspacePages?
}

/**
 * What [InboxPages.resolve] found in one workspace: the viewer's [gate] at the access snapshot the [pages] were read
 * from. The inbox's answers to a device leave through it ([DeviceGate.inboxDelta], [DeviceGate.inboxQueryPage]).
 */
class InboxWorkspacePages(val gate: DeviceGate, val pages: Map<String, InboxPage>)

/** A page as the viewer sees it: [path] = its visible ancestors' titles, root first; [trashed]: it or an ancestor is in the trash. */
class InboxPage(val title: String, val path: List<String> = emptyList(), val trashed: Boolean = false, val icon: String? = null)

/** What the inbox needs to show an item about a file (docs/files.md §5), like [InboxPages] for pages. */
fun interface InboxFiles {
    /**
     * Those of [fileIds] in [workspaceId] that are still unused and that [viewer] may delete now, with their current
     * names; null when the workspace shows the viewer nothing now.
     */
    suspend fun resolve(viewer: InboxRecipient, workspaceId: String, fileIds: Set<String>): InboxWorkspaceFiles?
}

/** What [InboxFiles.resolve] found: the viewer's [gate] there, and the files' [names] by id. */
class InboxWorkspaceFiles(val gate: DeviceGate, val names: Map<String, String>)

/** The late-bound parts of the inbox: set once by the module (the workspaces and the sockets exist after `Accounts`). */
class InboxHooks {
    @kotlin.concurrent.Volatile
    var pages: InboxPages? = null

    @kotlin.concurrent.Volatile
    var files: InboxFiles? = null

    /** A person's inbox changed to version: the module sends `{"me":{"inboxChanged":…}}` to their sockets. */
    @kotlin.concurrent.Volatile
    var changed: (suspend (UserId, Long) -> Unit)? = null

    /** [versions] by recipient key; agents have no sockets (their MCP calls see the count instead, §10). */
    internal suspend fun announce(versions: Map<String, Long>) {
        val callback = changed ?: return
        for ((key, version) in versions) {
            if (!key.startsWith(InboxRecipient.AGENT_KEY_PREFIX)) callback(UserId(key), version)
        }
    }
}

/**
 * Notifications land in `notifications` (accounts.md A6, notifications-api.md §3, §4, §10). The only [Notifier].
 *
 * **Delivery filter** (§4), applied to every event, the first write and every update alike: dropped when the recipient
 * is the actor (or the owner of an Agent actor; an agent recipient: when it is the actor itself), is not an active
 * person account (an agent: deleted, or its owner isn't active), can't View the page now, or muted the page or thread
 * (not for direct mentions). Agents receive CommentReply and ThreadResolved only (v1). **Upsert** (§3) by
 * `(recipient, sourceKey)`: a fresh event resets read and archived and moves the item's time; a non-fresh one updates
 * the content (and kind) only; a fresh event of a weaker comment kind never replaces a stronger one.
 */
class InAppNotifier internal constructor(
    private val database: AccountsDatabase,
    private val clock: Clock,
    private val hooks: InboxHooks,
    private val subscriptions: Subscriptions,
) : Notifier {
    /**
     * New items one actor may put into one recipient's inbox a minute (security review 2026-11-28 S7); beyond it they
     * are dropped. Updates of existing items (`fresh = false`) don't count.
     */
    private val perActorAndRecipient = io.hiki.server.accounts.AttemptLimiter(
        clock, listOf(FRESH_PER_ACTOR_AND_RECIPIENT_PER_MINUTE to 1.minutes), maxKeys = 20_000,
    )

    private suspend fun withinRate(recipient: InboxRecipient, event: NotificationEvent): Boolean {
        if (!event.fresh) return true
        val actorKey = when (val actor = event.actor) {
            is NotificationActor.Person -> "u:" + actor.userId
            is NotificationActor.Agent -> "a:" + actor.agentId
            is NotificationActor.LinkHolder -> "l:" + actor.linkId
            null -> return true
        }
        return perActorAndRecipient.tryAcquire(actorKey + ">" + recipient.key) == null
    }

    override suspend fun notify(recipientId: UserId, event: NotificationEvent) {
        val recipient = InboxRecipient.Person(recipientId)
        if (delivers(recipient, event) && withinRate(recipient, event)) write(recipient, event)
    }

    override suspend fun notifyAgent(agentId: AgentId, event: NotificationEvent) {
        if (event.kind !in AGENT_KINDS) return
        val owner = database.transaction {
            queryOne(
                """SELECT a.owner_user_id FROM agents a JOIN users u ON u.id = a.owner_user_id
                  WHERE a.id = ? AND a.deleted_at IS NULL AND u.kind = 'person' AND u.status = 'Active'""",
                agentId.value,
            ) { UserId(it.text(0)) }
        } ?: return
        val recipient = InboxRecipient.Agent(agentId, owner)
        if (delivers(recipient, event) && withinRate(recipient, event)) write(recipient, event)
    }

    private suspend fun write(recipient: InboxRecipient, event: NotificationEvent) {
        val stored = event.copy(excerpt = NotificationEvent.clip(event.excerpt), quote = NotificationEvent.clip(event.quote))
        val payload = InboxStore.json.encodeToString(NotificationEvent.serializer(), stored)
        val threadId = event.target?.threadId
        val key = recipient.key
        val version = database.transaction {
            val existingKind = queryOne(
                "SELECT kind FROM notifications WHERE user_id = ? AND source_key = ?", key, event.sourceKey,
            ) { it.text(0) }
            if (existingKind == null) {
                val version = nextVersion(key)
                execute(
                    """INSERT INTO notifications(id, user_id, kind, payload_json, created_at, read_at, source_key, workspace_id,
                      page_id, thread_id, archived_at, version) VALUES (?, ?, ?, ?, ?, NULL, ?, ?, ?, ?, NULL, ?)""",
                    newUuidV7(), key, event.kind.name, payload, event.at, event.sourceKey, event.workspaceId, event.pageId, threadId, version,
                )
                return@transaction version
            }
            val oldPriority = NotificationKind.fromWire(existingKind)?.let(::priorityOf) ?: 0
            val newPriority = priorityOf(event.kind)
            if (event.fresh && newPriority < oldPriority) return@transaction null
            val version = nextVersion(key)
            if (event.fresh || newPriority > oldPriority) {
                execute(
                    """UPDATE notifications SET kind = ?, payload_json = ?, created_at = ?, read_at = NULL, archived_at = NULL,
                      workspace_id = ?, page_id = ?, thread_id = ?, version = ? WHERE user_id = ? AND source_key = ?""",
                    event.kind.name, payload, event.at, event.workspaceId, event.pageId, threadId, version, key, event.sourceKey,
                )
            } else {
                execute(
                    """UPDATE notifications SET kind = ?, payload_json = ?, workspace_id = ?, page_id = ?, thread_id = ?, version = ?
                      WHERE user_id = ? AND source_key = ?""",
                    event.kind.name, payload, event.workspaceId, event.pageId, threadId, version, key, event.sourceKey,
                )
            }
            version
        } ?: return
        hooks.announce(mapOf(key to version))
    }

    override suspend fun rekey(oldKey: String, newKey: String) {
        if (oldKey == newKey) return
        val now = clock.now().toEpochMilliseconds()
        val newMentionId = newKey.takeIf { it.startsWith(PAGE_MENTION_PREFIX) }?.removePrefix(PAGE_MENTION_PREFIX)?.substringAfter(':')
        val versions = database.transaction {
            val rows = query("SELECT id, user_id, payload_json FROM notifications WHERE source_key = ?", oldKey) { Triple(it.text(0), it.text(1), it.text(2)) }
            val changed = HashMap<String, Long>()
            for ((id, userId, payload) in rows) {
                val taken = queryOne("SELECT id FROM notifications WHERE user_id = ? AND source_key = ?", userId, newKey) { it.text(0) }
                if (taken != null) {
                    changed += deleteWithTombstones("id = ?", now, id)
                    continue
                }
                val event = runCatching { InboxStore.json.decodeFromString(NotificationEvent.serializer(), payload) }.getOrNull()
                val renamed = event?.copy(
                    sourceKey = newKey,
                    target = if (newMentionId != null) event.target?.copy(mentionId = newMentionId) else event.target,
                )
                val version = changed[userId] ?: nextVersion(userId).also { changed[userId] = it }
                execute(
                    "UPDATE notifications SET source_key = ?, payload_json = ?, version = ? WHERE id = ?",
                    newKey, renamed?.let { InboxStore.json.encodeToString(NotificationEvent.serializer(), it) } ?: payload, version, id,
                )
            }
            changed
        }
        hooks.announce(versions)
    }

    override suspend fun retract(recipientId: UserId?, sourceKey: String) {
        val now = clock.now().toEpochMilliseconds()
        val versions = database.transaction {
            if (recipientId == null) deleteWithTombstones("source_key = ?", now, sourceKey)
            else deleteWithTombstones("user_id = ? AND source_key = ?", now, recipientId.value, sourceKey)
        }
        hooks.announce(versions)
    }

    /**
     * Pages purged for real (§3, "a page is permanently deleted"): every item of them goes, for every recipient, and
     * so do their follow rows. A page in the trash is only hidden at read time.
     */
    suspend fun pagesPurged(workspaceId: String, pageIds: Collection<String>) {
        if (pageIds.isEmpty()) return
        val now = clock.now().toEpochMilliseconds()
        val versions = HashMap<String, Long>()
        for (chunk in pageIds.distinct().chunked(InboxStore.CHUNK)) {
            database.transaction {
                versions += deleteWithTombstones("workspace_id = ? AND page_id IN (${placeholders(chunk.size)})", now, workspaceId, *chunk.toTypedArray())
                execute("DELETE FROM page_follows WHERE workspace_id = ? AND page_id IN (${placeholders(chunk.size)})", workspaceId, *chunk.toTypedArray())
            }
        }
        hooks.announce(versions)
    }

    /**
     * One-time data rekey (security fix S6 follow-up): items stored before source keys became workspace-scoped carry
     * `comment:<id>`, `resolved:<id>`, `pagemention:<id>` or `shared:<id>`; they become `<kind>:<workspace>:<id>` with the
     * workspace of the row itself, so a later edit, removal or resolve finds them. A row without a workspace is left
     * alone and counted; if the new key is already taken for the same recipient both rows stay untouched. Guarded by a
     * server setting, so it runs once; rows it cannot rekey are not retried. Logs one summary line.
     */
    suspend fun rekeyLegacyKeys() {
        val summary = database.transaction {
            if (setting(LEGACY_REKEY_MARKER) != null) return@transaction null
            val rows = query(
                "SELECT id, user_id, workspace_id, source_key, payload_json FROM notifications WHERE ${LEGACY_KEY_PREFIXES.joinToString(" OR ") { "source_key LIKE '$it:%'" }}",
            ) { listOf(it.text(0), it.text(1), it.textOrNull(2).orEmpty(), it.text(3), it.text(4)) }
            var rekeyed = 0
            var skipped = 0
            val versions = HashMap<String, Long>()
            for ((id, userId, workspaceId, sourceKey, payload) in rows) {
                val prefix = sourceKey.substringBefore(':')
                val rest = sourceKey.substringAfter(':')
                if (prefix !in LEGACY_KEY_PREFIXES || ':' in rest) continue // already workspace-scoped
                if (workspaceId.isBlank()) {
                    skipped++
                    continue
                }
                val newKey = "$prefix:$workspaceId:$rest"
                val taken = queryOne("SELECT id FROM notifications WHERE user_id = ? AND source_key = ?", userId, newKey) { it.text(0) }
                if (taken != null) {
                    println("notifications: legacy key $sourceKey of $userId left as is, $newKey already exists")
                    skipped++
                    continue
                }
                val event = runCatching { InboxStore.json.decodeFromString(NotificationEvent.serializer(), payload) }.getOrNull()
                val version = versions[userId] ?: nextVersion(userId).also { versions[userId] = it }
                execute(
                    "UPDATE notifications SET source_key = ?, payload_json = ?, version = ? WHERE id = ?",
                    newKey, event?.let { InboxStore.json.encodeToString(NotificationEvent.serializer(), it.copy(sourceKey = newKey)) } ?: payload, version, id,
                )
                rekeyed++
            }
            setSetting(LEGACY_REKEY_MARKER, "done")
            Triple(rekeyed, skipped, versions)
        } ?: return
        println("notifications: legacy source keys rekeyed ${summary.first}, skipped ${summary.second}")
        hooks.announce(summary.third)
    }

    /**
     * Retention (§7, §8), run with the accounts' hourly maintenance: archived items 90 days after archiving, read
     * items 180 days and unread items 365 days after their time; deleted agents' inboxes; tombstones after 30 days
     * (raising the recipient's floor).
     */
    suspend fun maintenance() {
        rekeyLegacyKeys()
        val now = clock.now()
        val nowMillis = now.toEpochMilliseconds()
        val versions = database.transaction {
            val gone = HashMap<String, Long>()
            gone += deleteWithTombstones("archived_at IS NOT NULL AND archived_at < ?", nowMillis, (now - ARCHIVED_RETENTION).toEpochMilliseconds())
            gone += deleteWithTombstones("archived_at IS NULL AND read_at IS NOT NULL AND created_at < ?", nowMillis, (now - READ_RETENTION).toEpochMilliseconds())
            gone += deleteWithTombstones("archived_at IS NULL AND read_at IS NULL AND created_at < ?", nowMillis, (now - UNREAD_RETENTION).toEpochMilliseconds())
            val agentKey = "'${InboxRecipient.AGENT_KEY_PREFIX}' || a.id"
            execute(
                """DELETE FROM notifications WHERE user_id LIKE '${InboxRecipient.AGENT_KEY_PREFIX}%'
                  AND user_id NOT IN (SELECT $agentKey FROM agents a WHERE a.deleted_at IS NULL)""",
            )
            execute(
                """DELETE FROM inbox_versions WHERE user_id LIKE '${InboxRecipient.AGENT_KEY_PREFIX}%'
                  AND user_id NOT IN (SELECT $agentKey FROM agents a WHERE a.deleted_at IS NULL)""",
            )
            val tombstoneCutoff = (now - InboxStore.TOMBSTONE_DAYS.days).toEpochMilliseconds()
            execute(
                """UPDATE inbox_versions SET floor = MAX(floor, (SELECT MAX(version) FROM notification_tombstones t
                  WHERE t.user_id = inbox_versions.user_id AND t.at < ?))
                  WHERE user_id IN (SELECT user_id FROM notification_tombstones WHERE at < ?)""",
                tombstoneCutoff, tombstoneCutoff,
            )
            execute("DELETE FROM notification_tombstones WHERE at < ?", tombstoneCutoff)
            gone
        }
        hooks.announce(versions)
    }

    private suspend fun delivers(recipient: InboxRecipient, event: NotificationEvent): Boolean {
        val actor = event.actor
        when (recipient) {
            is InboxRecipient.Person -> {
                val self = recipient.userId.value
                if (actor is NotificationActor.Person && actor.userId == self) return false
                if (actor is NotificationActor.Agent && actor.ownerUserId == self) return false
                val isPerson = database.transaction {
                    count("SELECT COUNT(*) FROM users WHERE id = ? AND kind = 'person' AND status = 'Active'", self) > 0
                }
                if (!isPerson) return false
            }
            is InboxRecipient.Agent -> if (actor is NotificationActor.Agent && actor.agentId == recipient.agentId.value) return false
        }
        val workspaceId = event.workspaceId
        val pageId = event.pageId
        if (event.kind == NotificationKind.FileCheck) {
            val fileId = event.check?.subjectId?.substringAfter('/') ?: return false
            return workspaceId != null && hooks.files?.resolve(recipient, workspaceId, setOf(fileId))?.names?.containsKey(fileId) == true
        }
        if (workspaceId == null || pageId == null) return recipient is InboxRecipient.Person
        val pages = hooks.pages ?: return false
        if (pages.resolve(recipient, workspaceId, setOf(pageId))?.pages?.containsKey(pageId) != true) return false
        // docs/scheduler.md §2.5: mutes don't apply to reminders (you asked for it).
        if (recipient is InboxRecipient.Person && !event.kind.isMention && event.kind != NotificationKind.Reminder && !event.kind.isCheck &&
            subscriptions.isMuted(recipient.userId, workspaceId, pageId, event.target?.threadId)
        ) return false
        return true
    }

    companion object {
        const val FRESH_PER_ACTOR_AND_RECIPIENT_PER_MINUTE = 30
        val ARCHIVED_RETENTION = 90.days

        /**
         * The prefix of page-mention keys ([io.hiki.core.notifications.NotificationKeys.pageMention]), before the
         * workspace id: `pagemention:<workspace>:<mention>`.
         */
        private const val LEGACY_REKEY_MARKER = "notifications.keysRekeyedS6"
        private val LEGACY_KEY_PREFIXES = listOf("comment", "resolved", "pagemention", "shared")

        private val PAGE_MENTION_PREFIX = io.hiki.core.notifications.NotificationKeys.pageMention("", "").dropLast(1)
        val READ_RETENTION = 180.days
        val UNREAD_RETENTION = 365.days

        /** What an agent's own inbox receives in v1 (§10); its mentions come later. */
        val AGENT_KINDS: Set<NotificationKind> = setOf(NotificationKind.CommentReply, NotificationKind.ThreadResolved)

        /** §3: MentionInComment > CommentReply > CommentOnFollowedPage (they share `comment:<id>`); others never meet. */
        internal fun priorityOf(kind: NotificationKind): Int = when (kind) {
            NotificationKind.MentionInComment -> 3
            NotificationKind.CommentReply -> 2
            NotificationKind.CommentOnFollowedPage -> 1
            else -> 0
        }
    }
}
