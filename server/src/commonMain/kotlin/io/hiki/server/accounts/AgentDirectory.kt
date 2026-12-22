package io.hiki.server.accounts

import io.hiki.core.access.AgentId
import io.hiki.core.access.UserId
import io.hiki.core.accounts.AgentKeyExpiries
import io.hiki.core.accounts.AgentKeyStatuses
import io.hiki.core.accounts.AgentLimits
import io.hiki.core.model.newUuidV7
import io.hiki.server.constantTimeEquals
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/** One live agent (`agents`, not deleted) whose owner is an active account. */
data class AgentRecord(val id: AgentId, val ownerUserId: UserId, val name: String, val createdAt: Instant)

/** One key of an agent (`agent_keys`); its secret is never kept, only its hash. */
data class AgentKeyRecord(
    val id: String,
    val agentId: AgentId,
    val name: String,
    val createdAt: Instant,
    val expiresAt: Instant?,
    val lastUsedAt: Instant?,
    val revokedAt: Instant?,
) {
    fun status(now: Instant): String = when {
        revokedAt != null -> AgentKeyStatuses.REVOKED
        expiresAt != null && now >= expiresAt -> AgentKeyStatuses.EXPIRED
        else -> AgentKeyStatuses.ACTIVE
    }
}

/** The live agents in memory (resolution reads it on the sync service's threads: never a query). */
class AgentRoster internal constructor(private val agents: Map<AgentId, AgentRecord>) {
    fun agent(agentId: AgentId): AgentRecord? = agents[agentId]

    fun agentsOf(ownerUserId: UserId): List<AgentRecord> = agents.values.filter { it.ownerUserId == ownerUserId }

    val all: Collection<AgentRecord> get() = agents.values

    companion object {
        val EMPTY = AgentRoster(emptyMap())
    }
}

/** A presented agent key that works now: the agent, its owner, the key. */
data class AuthenticatedAgent(val agentId: AgentId, val ownerUserId: UserId, val keyId: String)

/** What [AgentDirectory.create] and [AgentDirectory.createKey] answer: the key's record and its secret, **once**. */
class IssuedAgentKey(val key: AgentKeyRecord, val secret: String) {
    override fun toString(): String = "IssuedAgentKey(${key.id})"
}

/** A refused agent action: [code] is the API's reason (`invalidName`, `invalidExpiry`, `tooManyAgents`, `tooManyKeys`). */
sealed interface AgentChange<out Value> {
    data class Done<Value>(val value: Value) : AgentChange<Value>

    data object NotFound : AgentChange<Nothing>

    data class Refused(val code: String) : AgentChange<Nothing>
}

/**
 * `accounts.db`'s agents (docs/accounts.md 17, M9.4): `agents`, `agent_keys`, `agent_workspaces`. Personal agents: every
 * agent has one owner; keys (`hiki_agent_<secret>`) are stored as [hashSecret] only, returned exactly once and never
 * logged; a key has an optional expiry, a last use (written at most once a minute) and a revocation. Like
 * [GroupDirectory] it never opens a workspace file: the server's `AgentService` removes an agent's grants in its
 * workspaces ([onAgentsDeleted]). Every change writes its audit event (A34) without the secret.
 *
 * **Lookup cost:** a working key is cached for [AccountLimits.SESSION_CACHE_TTL] (at most [CACHE_SIZE] keys); revoking
 * a key, deleting an agent and disabling or deleting its owner evict at once.
 */
@OptIn(ExperimentalAtomicApi::class)
class AgentDirectory internal constructor(private val accounts: Accounts) {
    private val database get() = accounts.database
    private val clock get() = accounts.clock
    private val roster = AtomicReference<AgentRoster?>(null)

    private class CachedKey(val agent: AuthenticatedAgent, val expiresAt: Instant?, val cachedAt: Instant)

    private val cacheMutex = Mutex()
    private val cache = LinkedHashMap<String, CachedKey>()

    /**
     * Called after agents were deleted (by their owner, or with their owner's account): removes their grants in every
     * workspace listed for them, then forgets those rows. Set by the server; tests without workspaces leave it empty.
     */
    var onAgentsDeleted: suspend (List<Pair<AgentId, List<String>>>) -> Unit = {}

    /** The roster in memory; [AgentRoster.EMPTY] before the first [ensureLoaded]. */
    fun current(): AgentRoster = roster.load() ?: AgentRoster.EMPTY

    suspend fun ensureLoaded(): AgentRoster = roster.load() ?: reload()

    /** Reads every live agent of an active owner again (after a change; after a restore, A33). */
    suspend fun reload(): AgentRoster {
        val loaded = database.transaction {
            query(
                """SELECT agents.id, agents.owner_user_id, agents.name, agents.created_at FROM agents
                   JOIN users ON users.id = agents.owner_user_id WHERE agents.deleted_at IS NULL AND users.status = 'Active'""",
            ) { AgentRecord(AgentId(it.text(0)), UserId(it.text(1)), it.text(2), instantOf(it.long(3))) }
        }
        val next = AgentRoster(loaded.associateBy { it.id })
        roster.store(next)
        return next
    }

    // ---- Agents ----

    /** The owner's live agents, oldest first. */
    suspend fun agentsOf(ownerUserId: UserId): List<AgentRecord> = database.transaction {
        query(
            "SELECT id, owner_user_id, name, created_at FROM agents WHERE owner_user_id = ? AND deleted_at IS NULL ORDER BY created_at, id",
            ownerUserId.value,
        ) { AgentRecord(AgentId(it.text(0)), UserId(it.text(1)), it.text(2), instantOf(it.long(3))) }
    }

    /** [agentId] if it is a live agent of [ownerUserId]; null otherwise (someone else's agent reads as missing). */
    suspend fun agentOf(ownerUserId: UserId, agentId: AgentId): AgentRecord? = database.transaction {
        ownedAgent(ownerUserId, agentId)
    }

    private fun AccountsSql.ownedAgent(ownerUserId: UserId, agentId: AgentId): AgentRecord? = queryOne(
        "SELECT id, owner_user_id, name, created_at FROM agents WHERE id = ? AND owner_user_id = ? AND deleted_at IS NULL",
        agentId.value, ownerUserId.value,
    ) { AgentRecord(AgentId(it.text(0)), UserId(it.text(1)), it.text(2), instantOf(it.long(3))) }

    /**
     * A new agent named [name] for [owner] with its first key ([keyName], [keyExpiry]): the key's secret is in the
     * answer once. `invalidName`, `invalidExpiry`, `tooManyAgents`.
     */
    suspend fun create(owner: UserId, name: String, keyName: String?, keyExpiry: String, actor: Actor): AgentChange<Pair<AgentRecord, IssuedAgentKey>> {
        val agentName = normalizeName(name) ?: return AgentChange.Refused("invalidName")
        val firstKeyName = normalizeName(keyName ?: DEFAULT_KEY_NAME) ?: return AgentChange.Refused("invalidName")
        val expiresAfter = expiryOf(keyExpiry) ?: return AgentChange.Refused("invalidExpiry")
        val now = clock.now()
        val result = database.transaction {
            val user = userById(owner)?.takeIf { it.status == UserStatus.Active } ?: return@transaction AgentChange.NotFound
            val count = queryOne("SELECT COUNT(*) FROM agents WHERE owner_user_id = ? AND deleted_at IS NULL", owner.value) { it.long(0) } ?: 0L
            if (count >= AgentLimits.MAX_AGENTS_PER_USER) return@transaction AgentChange.Refused("tooManyAgents")
            val agent = AgentRecord(AgentId(newUuidV7()), user.id, agentName, now)
            execute("INSERT INTO agents(id, owner_user_id, name, created_at) VALUES (?, ?, ?, ?)", agent.id.value, owner.value, agentName, now.millis())
            audit(actor, "agent.created", now, "agent", agent.id.value)
            val key = insertKey(agent.id, firstKeyName, expiresAfter.takeIf { it != NO_EXPIRY }?.let { now + it }, now)
            audit(actor, "agentKey.created", now, "agentKey", key.key.id, detail = mapOf("agentId" to agent.id.value, "expiry" to keyExpiry))
            AgentChange.Done(agent to key)
        }
        if (result is AgentChange.Done) reload()
        return result
    }

    /**
     * A new agent named [name] for [owner] **without a key** (M9.8: the OAuth consent's "new agent named after the
     * client"; it acts through its connection). `invalidName`, `tooManyAgents`.
     */
    suspend fun createWithoutKey(owner: UserId, name: String, actor: Actor): AgentChange<AgentRecord> {
        val agentName = normalizeName(name) ?: return AgentChange.Refused("invalidName")
        val now = clock.now()
        val result = database.transaction {
            val user = userById(owner)?.takeIf { it.status == UserStatus.Active && !it.isAdminAccount } ?: return@transaction AgentChange.NotFound
            val count = queryOne("SELECT COUNT(*) FROM agents WHERE owner_user_id = ? AND deleted_at IS NULL", owner.value) { it.long(0) } ?: 0L
            if (count >= AgentLimits.MAX_AGENTS_PER_USER) return@transaction AgentChange.Refused("tooManyAgents")
            val agent = AgentRecord(AgentId(newUuidV7()), user.id, agentName, now)
            execute("INSERT INTO agents(id, owner_user_id, name, created_at) VALUES (?, ?, ?, ?)", agent.id.value, owner.value, agentName, now.millis())
            audit(actor, "agent.created", now, "agent", agent.id.value, detail = mapOf("via" to "oauth"))
            AgentChange.Done(agent)
        }
        if (result is AgentChange.Done) reload()
        return result
    }

    /** Renames the owner's agent. */
    suspend fun rename(owner: UserId, agentId: AgentId, name: String, actor: Actor): AgentChange<AgentRecord> {
        val agentName = normalizeName(name) ?: return AgentChange.Refused("invalidName")
        val now = clock.now()
        val result = database.transaction {
            ownedAgent(owner, agentId) ?: return@transaction AgentChange.NotFound
            execute("UPDATE agents SET name = ? WHERE id = ?", agentName, agentId.value)
            audit(actor, "agent.renamed", now, "agent", agentId.value)
            AgentChange.Done(ownedAgent(owner, agentId)!!)
        }
        if (result is AgentChange.Done) reload()
        return result
    }

    /** §10 "May read my inbox" (notifications-api.md): the owner's switch, off by default; audited, ids only. */
    suspend fun setMayReadInbox(owner: UserId, agentId: AgentId, allowed: Boolean, actor: Actor): AgentChange<AgentRecord> {
        val now = clock.now()
        return database.transaction {
            val agent = ownedAgent(owner, agentId) ?: return@transaction AgentChange.NotFound
            execute("UPDATE agents SET may_read_inbox = ? WHERE id = ?", if (allowed) 1 else 0, agentId.value)
            audit(actor, if (allowed) "agent.inboxAllowed" else "agent.inboxDisallowed", now, "agent", agentId.value)
            AgentChange.Done(agent)
        }
    }

    /** True if [agentId] (live) may read its owner's inbox (§10). */
    suspend fun mayReadInbox(agentId: AgentId): Boolean = database.transaction {
        count("SELECT COUNT(*) FROM agents WHERE id = ? AND deleted_at IS NULL AND may_read_inbox = 1", agentId.value) > 0
    }

    /**
     * Deletes the owner's agent: every key stops working at once, and [onAgentsDeleted] removes its grants in every
     * workspace (ui-agents.md §4 "Delete agent").
     */
    suspend fun delete(owner: UserId, agentId: AgentId, actor: Actor): AgentChange<Unit> {
        val now = clock.now()
        val deleted = database.transaction {
            ownedAgent(owner, agentId) ?: return@transaction null
            deleteInTransaction(listOf(agentId), actor, now)
        } ?: return AgentChange.NotFound
        afterDeletion(deleted)
        return AgentChange.Done(Unit)
    }

    /**
     * Deletes every agent of [ownerUserId] in the caller's transaction (their account is being deleted): their keys
     * stop and their grants go. Answers what [afterOwnerDeleted] needs.
     */
    internal fun AccountsSql.deleteAgentsOfOwner(ownerUserId: UserId, actor: Actor, now: Instant): List<Pair<AgentId, List<String>>> {
        val ids = query("SELECT id FROM agents WHERE owner_user_id = ? AND deleted_at IS NULL", ownerUserId.value) { AgentId(it.text(0)) }
        return if (ids.isEmpty()) emptyList() else deleteInTransaction(ids, actor, now)
    }

    /**
     * Revokes every working key of [ownerUserId]'s agents in the caller's transaction (their account is being disabled;
     * guest accounts decision of 2026-11-30, for every account: keys end, they don't pause). The agents and their grants
     * stay; once enabled again the owner creates new keys. One `agentKey.revoked` per key (detail `by=accountDisabled`).
     * The caller then calls [afterOwnerChanged], which forgets the cached keys.
     */
    internal fun AccountsSql.revokeKeysOfOwner(ownerUserId: UserId, actor: Actor, now: Instant): Int {
        val keys = query(
            """SELECT agent_keys.id, agent_keys.agent_id FROM agent_keys JOIN agents ON agents.id = agent_keys.agent_id
               WHERE agents.owner_user_id = ? AND agent_keys.revoked_at IS NULL""",
            ownerUserId.value,
        ) { row -> row.text(0) to row.text(1) }
        for ((keyId, agentId) in keys) {
            execute("UPDATE agent_keys SET revoked_at = ? WHERE id = ? AND revoked_at IS NULL", now.millis(), keyId)
            audit(actor, "agentKey.revoked", now, "agentKey", keyId, detail = mapOf("agentId" to agentId, "by" to "accountDisabled"))
        }
        return keys.size
    }

    /** After an owner's account was deleted or disabled: forget cached keys, reload, clean up deleted agents' grants. */
    suspend fun afterOwnerChanged(ownerUserId: UserId, deleted: List<Pair<AgentId, List<String>>> = emptyList()) {
        cacheMutex.withLock { cache.entries.removeAll { it.value.agent.ownerUserId == ownerUserId } }
        if (deleted.isNotEmpty()) afterDeletion(deleted) else reload()
    }

    private fun AccountsSql.deleteInTransaction(agentIds: List<AgentId>, actor: Actor, now: Instant): List<Pair<AgentId, List<String>>> =
        agentIds.map { agentId ->
            execute("UPDATE agents SET deleted_at = ? WHERE id = ?", now.millis(), agentId.value)
            execute("UPDATE agent_keys SET revoked_at = ? WHERE agent_id = ? AND revoked_at IS NULL", now.millis(), agentId.value)
            // M9.8: its OAuth connections end with it (their tokens stop at once).
            with(accounts.oauth) { revokeConnectionsOfAgents(listOf(agentId), now) }
            audit(actor, "agent.deleted", now, "agent", agentId.value)
            agentId to query("SELECT workspace_id FROM agent_workspaces WHERE agent_id = ?", agentId.value) { it.text(0) }
        }

    private suspend fun afterDeletion(deleted: List<Pair<AgentId, List<String>>>) {
        val ids = deleted.map { it.first }.toSet()
        cacheMutex.withLock { cache.entries.removeAll { it.value.agent.agentId in ids } }
        reload()
        onAgentsDeleted(deleted)
        database.transaction { for (agentId in ids) execute("DELETE FROM agent_workspaces WHERE agent_id = ?", agentId.value) }
    }

    // ---- Keys ----

    /** The agent's keys (the owner's agent only), working ones first, newest first. */
    suspend fun keysOf(owner: UserId, agentId: AgentId): List<AgentKeyRecord>? {
        val now = clock.now()
        return database.transaction {
            ownedAgent(owner, agentId) ?: return@transaction null
            keysOf(agentId)
        }?.sortedWith(compareBy<AgentKeyRecord>({ it.status(now) != AgentKeyStatuses.ACTIVE }, { -it.createdAt.millis() }))
    }

    private fun AccountsSql.keysOf(agentId: AgentId): List<AgentKeyRecord> = query(
        "SELECT id, agent_id, name, created_at, expires_at, last_used_at, revoked_at FROM agent_keys WHERE agent_id = ?",
        agentId.value,
        readRow = ::readKey,
    )

    /** Every agent's keys of [owner] at once (the account list's counts and last use). */
    suspend fun keysOfOwner(owner: UserId): Map<AgentId, List<AgentKeyRecord>> = database.transaction {
        query(
            """SELECT agent_keys.id, agent_keys.agent_id, agent_keys.name, agent_keys.created_at, agent_keys.expires_at,
               agent_keys.last_used_at, agent_keys.revoked_at FROM agent_keys JOIN agents ON agents.id = agent_keys.agent_id
               WHERE agents.owner_user_id = ? AND agents.deleted_at IS NULL""",
            owner.value,
            readRow = ::readKey,
        ).groupBy { it.agentId }
    }

    /** A new key for the owner's agent; its secret is in the answer once. `invalidName`, `invalidExpiry`, `tooManyKeys`. */
    suspend fun createKey(owner: UserId, agentId: AgentId, name: String, expiry: String, actor: Actor): AgentChange<IssuedAgentKey> {
        val keyName = normalizeName(name) ?: return AgentChange.Refused("invalidName")
        val expiresAfter = expiryOf(expiry) ?: return AgentChange.Refused("invalidExpiry")
        val now = clock.now()
        return database.transaction {
            ownedAgent(owner, agentId) ?: return@transaction AgentChange.NotFound
            val working = keysOf(agentId).count { it.status(now) == AgentKeyStatuses.ACTIVE }
            if (working >= AgentLimits.MAX_KEYS_PER_AGENT) return@transaction AgentChange.Refused("tooManyKeys")
            val key = insertKey(agentId, keyName, expiresAfter.takeIf { it != NO_EXPIRY }?.let { now + it }, now)
            audit(actor, "agentKey.created", now, "agentKey", key.key.id, detail = mapOf("agentId" to agentId.value, "expiry" to expiry))
            AgentChange.Done(key)
        }
    }

    /** Revokes one key of the owner's agent (it stops at once). Revoking a revoked key answers it unchanged. */
    suspend fun revokeKey(owner: UserId, agentId: AgentId, keyId: String, actor: Actor): AgentChange<AgentKeyRecord> {
        val now = clock.now()
        val result = database.transaction {
            ownedAgent(owner, agentId) ?: return@transaction AgentChange.NotFound
            val key = keysOf(agentId).firstOrNull { it.id == keyId } ?: return@transaction AgentChange.NotFound
            if (key.revokedAt != null) return@transaction AgentChange.Done(key)
            execute("UPDATE agent_keys SET revoked_at = ? WHERE id = ?", now.millis(), keyId)
            audit(actor, "agentKey.revoked", now, "agentKey", keyId, detail = mapOf("agentId" to agentId.value))
            AgentChange.Done(key.copy(revokedAt = now))
        }
        if (result is AgentChange.Done) cacheMutex.withLock { cache.entries.removeAll { it.value.agent.keyId == keyId } }
        return result
    }

    // ---- Administration (M9.7, ui-admin-merged.md §1, §3) ----

    /** Every live agent of [owners] (all live agents when null), oldest first. */
    suspend fun agentsOfOwners(owners: Set<UserId>?): List<AgentRecord> = database.transaction {
        query("SELECT id, owner_user_id, name, created_at FROM agents WHERE deleted_at IS NULL ORDER BY created_at") { row ->
            AgentRecord(AgentId(row.text(0)), UserId(row.text(1)), row.text(2), instantOf(row.long(3)))
        }.filter { owners == null || it.ownerUserId in owners }
    }

    /** Every key of the live agents [agentIds], by agent. */
    suspend fun keysOfAgents(agentIds: Set<AgentId>): Map<AgentId, List<AgentKeyRecord>> = database.transaction {
        query(
            """SELECT agent_keys.id, agent_keys.agent_id, agent_keys.name, agent_keys.created_at, agent_keys.expires_at,
               agent_keys.last_used_at, agent_keys.revoked_at FROM agent_keys JOIN agents ON agents.id = agent_keys.agent_id
               WHERE agents.deleted_at IS NULL""",
            readRow = ::readKey,
        ).filter { it.agentId in agentIds }.groupBy { it.agentId }
    }

    /** Which key [AgentDirectory.revokeKeysAsAdministrator] revokes: one agent's, one person's, or every key on the server. */
    sealed interface KeyScope {
        data class OfAgent(val agentId: AgentId) : KeyScope
        data class OfOwner(val ownerUserId: UserId) : KeyScope
        data object All : KeyScope
    }

    /**
     * Revokes every live key in [scope] at once (an Owner's or Admin's "Revoke keys" / "Revoke all keys", the admin
     * account's "Revoke all agent keys"; the caller checks who may). Agents and their grants stay; their owners create
     * new keys. One audit event per revoked key (`agentKey.revoked`, detail `by=administrator`) and one summary event
     * `agentKeys.revokedAll` with the scope and the count. Returns how many keys stopped.
     */
    suspend fun revokeKeysAsAdministrator(scope: KeyScope, actor: Actor, orgId: String? = null): Int {
        val now = clock.now()
        val revoked = database.transaction {
            val (condition, arguments) = when (scope) {
                is KeyScope.OfAgent -> " AND agents.id = ?" to arrayOf<Any?>(scope.agentId.value)
                is KeyScope.OfOwner -> " AND agents.owner_user_id = ?" to arrayOf<Any?>(scope.ownerUserId.value)
                KeyScope.All -> "" to emptyArray<Any?>()
            }
            val keys = query(
                """SELECT agent_keys.id, agent_keys.agent_id FROM agent_keys JOIN agents ON agents.id = agent_keys.agent_id
                   WHERE agents.deleted_at IS NULL AND agent_keys.revoked_at IS NULL$condition""",
                *arguments,
            ) { row -> row.text(0) to row.text(1) }
            for ((keyId, agentId) in keys) {
                execute("UPDATE agent_keys SET revoked_at = ? WHERE id = ? AND revoked_at IS NULL", now.millis(), keyId)
                audit(actor, "agentKey.revoked", now, "agentKey", keyId, detail = mapOf("agentId" to agentId, "by" to "administrator"), orgId = orgId)
            }
            val (targetKind, targetId) = when (scope) {
                is KeyScope.OfAgent -> "agent" to scope.agentId.value
                is KeyScope.OfOwner -> "user" to scope.ownerUserId.value
                KeyScope.All -> "server" to null
            }
            // M9.8: OAuth connections are credentials of the same agents: they stop too (connect again to continue).
            val connections = query(
                """SELECT oauth_connections.agent_id FROM oauth_connections JOIN agents ON agents.id = oauth_connections.agent_id
                   WHERE agents.deleted_at IS NULL AND oauth_connections.revoked_at IS NULL$condition""",
                *arguments,
            ) { row -> AgentId(row.text(0)) }.toSet()
            with(accounts.oauth) { revokeConnectionsOfAgents(connections, now) }
            audit(
                actor, "agentKeys.revokedAll", now, targetKind, targetId,
                detail = mapOf("count" to keys.size.toString(), "connectionAgents" to connections.size.toString()), orgId = orgId,
            )
            keys.map { it.first }.toSet()
        }
        if (revoked.isNotEmpty()) cacheMutex.withLock { cache.entries.removeAll { it.value.agent.keyId in revoked } }
        return revoked.size
    }

    private fun AccountsSql.insertKey(agentId: AgentId, name: String, expiresAt: Instant?, now: Instant): IssuedAgentKey {
        val secret = AgentLimits.KEY_PREFIX + newSecret()
        val key = AgentKeyRecord(newUuidV7(), agentId, name, now, expiresAt, null, null)
        execute(
            "INSERT INTO agent_keys(id, agent_id, name, secret_hash, created_at, expires_at) VALUES (?, ?, ?, ?, ?, ?)",
            key.id, agentId.value, name, hashSecret(secret), now.millis(), expiresAt?.millis(),
        )
        return IssuedAgentKey(key, secret)
    }

    /**
     * The agent a presented bearer [secret] (`hiki_agent_…`) stands for, or null: an unknown, revoked or expired key, a
     * deleted agent, or an owner who isn't active. Looked up by its hash (compared again in constant time); refreshes
     * `last_used_at` at most once a minute (a cached key is not looked up at all within the cache's minute).
     */
    suspend fun authenticate(secret: String): AuthenticatedAgent? {
        if (!secret.startsWith(AgentLimits.KEY_PREFIX) || secret.length > MAX_SECRET_LENGTH) return null
        val secretHash = hashSecret(secret)
        val now = clock.now()
        cacheMutex.withLock {
            val cached = cache[secretHash]
            if (cached != null) {
                val fresh = now - cached.cachedAt < AccountLimits.SESSION_CACHE_TTL
                if (fresh && (cached.expiresAt == null || now < cached.expiresAt)) {
                    cache.remove(secretHash)
                    cache[secretHash] = cached
                    return cached.agent
                }
                cache.remove(secretHash)
            }
        }
        val found = database.transaction {
            val row = queryOne(
                """SELECT agent_keys.id, agent_keys.agent_id, agent_keys.secret_hash, agent_keys.expires_at, agent_keys.last_used_at,
                   agent_keys.revoked_at, agents.owner_user_id, agents.deleted_at, users.status
                   FROM agent_keys JOIN agents ON agents.id = agent_keys.agent_id JOIN users ON users.id = agents.owner_user_id
                   WHERE agent_keys.secret_hash = ?""",
                secretHash,
            ) { row ->
                KeyRow(
                    keyId = row.text(0), agentId = AgentId(row.text(1)), storedHash = row.text(2), expiresAt = instantOrNull(row.longOrNull(3)),
                    lastUsedAt = instantOrNull(row.longOrNull(4)), revoked = row.longOrNull(5) != null, ownerUserId = UserId(row.text(6)),
                    agentDeleted = row.longOrNull(7) != null, ownerActive = row.text(8) == UserStatus.Active.name,
                )
            } ?: return@transaction null
            if (!constantTimeEquals(row.storedHash, secretHash)) return@transaction null
            if (row.revoked || row.agentDeleted || !row.ownerActive) return@transaction null
            if (row.expiresAt != null && now >= row.expiresAt) return@transaction null
            if (row.lastUsedAt == null || now - row.lastUsedAt >= LAST_USED_GRANULARITY) {
                execute("UPDATE agent_keys SET last_used_at = ? WHERE id = ?", now.millis(), row.keyId)
            }
            CachedKey(AuthenticatedAgent(row.agentId, row.ownerUserId, row.keyId), row.expiresAt, now)
        } ?: return null
        cacheMutex.withLock {
            cache[secretHash] = found
            while (cache.size > CACHE_SIZE) cache.remove(cache.keys.first())
        }
        return found.agent
    }

    private class KeyRow(
        val keyId: String,
        val agentId: AgentId,
        val storedHash: String,
        val expiresAt: Instant?,
        val lastUsedAt: Instant?,
        val revoked: Boolean,
        val ownerUserId: UserId,
        val agentDeleted: Boolean,
        val ownerActive: Boolean,
    )

    // ---- Where agents were granted something (a cache of the workspace files) ----

    /** Records that [agentId] got a grant in [workspaceId] (idempotent). */
    suspend fun recordWorkspace(agentId: AgentId, workspaceId: String) = database.transaction {
        execute("INSERT OR IGNORE INTO agent_workspaces(agent_id, workspace_id) SELECT id, ? FROM agents WHERE id = ? AND deleted_at IS NULL", workspaceId, agentId.value)
    }

    /** The workspaces where [agentId] was granted something (it may hold nothing there any more). */
    suspend fun workspacesOf(agentId: AgentId): List<String> = database.transaction {
        query("SELECT workspace_id FROM agent_workspaces WHERE agent_id = ? ORDER BY workspace_id", agentId.value) { it.text(0) }
    }

    /** Forgets that [agentId] holds anything in [workspaceId] (its last grant there went). */
    suspend fun forgetWorkspace(agentId: AgentId, workspaceId: String) = database.transaction {
        execute("DELETE FROM agent_workspaces WHERE agent_id = ? AND workspace_id = ?", agentId.value, workspaceId)
    }

    /** Writes an agent audit event (grants and the Agents row in workspaces, A34): ids and levels only. */
    suspend fun audit(actor: Actor, action: String, targetKind: String, targetId: String, workspaceId: String?, orgId: String?, detail: Map<String, String>) {
        val now = clock.now()
        database.transaction { audit(actor, action, now, targetKind, targetId, detail = detail, orgId = orgId, workspaceId = workspaceId) }
    }

    /** Forgets every cached key (a whole-server restore replaced `accounts.db`, A33). */
    internal suspend fun evictAll() {
        cacheMutex.withLock { cache.clear() }
        roster.store(null)
    }

    private fun readKey(row: io.hiki.core.sql.SqlRow) = AgentKeyRecord(
        id = row.text(0), agentId = AgentId(row.text(1)), name = row.text(2), createdAt = instantOf(row.long(3)),
        expiresAt = instantOrNull(row.longOrNull(4)), lastUsedAt = instantOrNull(row.longOrNull(5)), revokedAt = instantOrNull(row.longOrNull(6)),
    )

    companion object {
        private const val DEFAULT_KEY_NAME = "Default"
        private const val CACHE_SIZE = 1_000
        private const val MAX_SECRET_LENGTH = 128
        private val LAST_USED_GRANULARITY = 1.minutes
        private val NO_EXPIRY = kotlin.time.Duration.INFINITE

        /** A trimmed name of 1–[AgentLimits.MAX_NAME_LENGTH] characters without control characters, or null. */
        fun normalizeName(name: String): String? {
            val trimmed = name.trim()
            if (trimmed.isEmpty() || trimmed.length > AgentLimits.MAX_NAME_LENGTH) return null
            if (trimmed.any { it.isISOControl() }) return null
            return trimmed
        }

        /** How long a key of [expiry] lives ([NO_EXPIRY] for never), or null for an unknown value. */
        private fun expiryOf(expiry: String): kotlin.time.Duration? = when (expiry) {
            AgentKeyExpiries.NEVER -> NO_EXPIRY
            AgentKeyExpiries.DAYS_30 -> 30.days
            AgentKeyExpiries.DAYS_90 -> 90.days
            else -> null
        }
    }
}
