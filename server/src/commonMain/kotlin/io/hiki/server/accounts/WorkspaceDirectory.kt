package io.hiki.server.accounts

import io.hiki.core.access.OrgAccess
import io.hiki.core.access.OrgId
import io.hiki.core.access.UserId
import io.hiki.core.access.WorkspaceRole
import io.hiki.core.sync.wireName
import io.hiki.core.sync.workspaceRoleOfWire
import kotlin.time.Instant

/** A row of `accounts.db`'s workspace registry (A11): what spans workspaces. Settings and access live in the file. */
data class RegisteredWorkspace(
    val id: String,
    val name: String,
    /** `user` (a personal workspace) or `org` (an organization workspace, M8.6). */
    val ownerKind: String,
    val ownerId: String,
    val createdAt: Instant,
    /** Organization workspaces: who the directory lists it to (A9); null for personal workspaces. */
    val orgAccess: OrgAccess? = null,
    /** The role of members joining an Open organization workspace (A9 `joinRole`, Editor by default). */
    val joinRole: WorkspaceRole = WorkspaceRole.Editor,
    /** Set while it is in the trash (A9: 30 days); only the trash listings return such rows. */
    val deletedAt: Instant? = null,
) {
    /** The owning organization of an organization workspace, or null. */
    val organizationId: OrgId? get() = if (ownerKind == "org") OrgId(ownerId) else null
}

/** A workspace as one user sees it in "my workspaces" (`workspace_index`, a rebuildable cache, A11). */
data class ListedWorkspace(val workspace: RegisteredWorkspace, val relation: String)

/**
 * `accounts.db`'s side of the workspace registry (A9, A11): the `workspaces` rows (name, owner, deleted) and
 * `workspace_index(user_id, workspace_id, relation)`, the cache behind "my workspaces" and the first, cheap check of
 * proposal (93) ("a hosted user not listed for a workspace gets 404"). It never opens a workspace file: the file is
 * the authority for members and grants, and the server's `WorkspaceRegistry` reconciles this cache from it (after
 * every access command, and at startup) in A11's write order (authority first, then the cache).
 */
class WorkspaceDirectory internal constructor(private val accounts: Accounts) {
    private val database get() = accounts.database

    /** The registry row of [workspaceId], or null if there is none or it was deleted. */
    suspend fun registered(workspaceId: String): RegisteredWorkspace? = database.transaction { registeredRow(workspaceId) }

    /** Every live registered workspace (startup reconciliation). */
    suspend fun allRegistered(): List<RegisteredWorkspace> = database.transaction {
        query("$SELECT_WORKSPACE WHERE deleted_at IS NULL ORDER BY created_at", readRow = ::readWorkspace)
    }

    /** The live workspaces [userId] owns as their personal workspaces. */
    suspend fun ownedBy(userId: UserId): List<RegisteredWorkspace> = database.transaction {
        query("$SELECT_WORKSPACE WHERE owner_kind = 'user' AND owner_id = ? AND deleted_at IS NULL ORDER BY created_at", userId.value, readRow = ::readWorkspace)
    }

    /** The live workspaces of organization [orgId], by name. */
    suspend fun ofOrganization(orgId: OrgId): List<RegisteredWorkspace> = database.transaction {
        query("$SELECT_WORKSPACE WHERE owner_kind = 'org' AND owner_id = ? AND deleted_at IS NULL ORDER BY name COLLATE NOCASE", orgId.value, readRow = ::readWorkspace)
    }

    /** The workspaces of organization [orgId] in the trash (A9: soft delete), newest first. */
    suspend fun trashedOfOrganization(orgId: OrgId): List<RegisteredWorkspace> = database.transaction {
        query("$SELECT_WORKSPACE WHERE owner_kind = 'org' AND owner_id = ? AND deleted_at IS NOT NULL ORDER BY deleted_at DESC", orgId.value, readRow = ::readWorkspace)
    }

    /**
     * Registers a new organization workspace of [orgId] named [name] with [access] (A9). Nobody is listed yet: the
     * caller reconciles `workspace_index` from the file (implicit admins, members), A11's order.
     */
    suspend fun registerOrganization(workspaceId: String, name: String, orgId: OrgId, access: OrgAccess) {
        val now = accounts.clock.now().toEpochMilliseconds()
        database.transaction {
            execute(
                "INSERT OR IGNORE INTO workspaces(id, name, owner_kind, owner_id, created_at, org_access) VALUES (?, ?, 'org', ?, ?, ?)",
                workspaceId, name, orgId.value, now, access.wireName,
            )
        }
    }

    /** Sets live organization workspace [workspaceId]'s directory access and join role; false if there is no such workspace. */
    suspend fun setOrgAccess(workspaceId: String, access: OrgAccess, joinRole: WorkspaceRole): Boolean = database.transaction {
        val row = registeredRow(workspaceId) ?: return@transaction false
        if (row.ownerKind != "org") return@transaction false
        execute("UPDATE workspaces SET org_access = ?, join_role = ? WHERE id = ?", access.wireName, joinRole.wireName, workspaceId)
        true
    }

    /** Moves live [workspaceId] to the trash (A9, soft delete); false if there is none. */
    suspend fun moveToTrash(workspaceId: String): Boolean = database.transaction {
        if (registeredRow(workspaceId) == null) return@transaction false
        execute("UPDATE workspaces SET deleted_at = ? WHERE id = ?", accounts.clock.now().toEpochMilliseconds(), workspaceId)
        true
    }

    /** Restores [workspaceId] from the trash; false if it isn't there. */
    suspend fun restoreFromTrash(workspaceId: String): Boolean = database.transaction {
        val trashed = count("SELECT COUNT(*) FROM workspaces WHERE id = ? AND deleted_at IS NOT NULL", workspaceId) > 0
        if (trashed) execute("UPDATE workspaces SET deleted_at = NULL WHERE id = ?", workspaceId)
        trashed
    }

    /** The registry row of [workspaceId] in the trash, or null. */
    suspend fun trashed(workspaceId: String): RegisteredWorkspace? = database.transaction {
        queryOne("$SELECT_WORKSPACE WHERE id = ? AND deleted_at IS NOT NULL", workspaceId, readRow = ::readWorkspace)
    }

    /** `workspace_index` relations of every user listed for workspaces of organization [orgId] (guest tracking, A8). */
    suspend fun relationsInOrganization(orgId: OrgId): List<Triple<UserId, String, String>> = database.transaction {
        query(
            """SELECT workspace_index.user_id, workspace_index.workspace_id, workspace_index.relation FROM workspace_index
               JOIN workspaces ON workspaces.id = workspace_index.workspace_id
               WHERE workspaces.owner_kind = 'org' AND workspaces.owner_id = ? AND workspaces.deleted_at IS NULL""",
            orgId.value,
        ) { row -> Triple(UserId(row.text(0)), row.text(1), row.text(2)) }
    }

    /**
     * Registers a new personal workspace of [ownerId] (A9) and lists it for them. The workspace file must exist first
     * (A11: the authority before the cache).
     */
    suspend fun registerPersonal(workspaceId: String, name: String, ownerId: UserId) {
        val now = accounts.clock.now().toEpochMilliseconds()
        database.transaction {
            execute(
                "INSERT OR IGNORE INTO workspaces(id, name, owner_kind, owner_id, created_at) VALUES (?, ?, 'user', ?, ?)",
                workspaceId, name, ownerId.value, now,
            )
            execute("INSERT OR REPLACE INTO workspace_index(user_id, workspace_id, relation) VALUES (?, ?, ?)", ownerId.value, workspaceId, MEMBER)
        }
    }

    /** Renames live [workspaceId] (Workspace settings → General); false if there is no such live workspace. */
    suspend fun rename(workspaceId: String, name: String): Boolean = database.transaction {
        if (registeredRow(workspaceId) == null) return@transaction false
        execute("UPDATE workspaces SET name = ? WHERE id = ? AND deleted_at IS NULL", name, workspaceId)
        true
    }

    /**
     * Live [workspaceId]'s own storage quota in bytes (A35, `workspaces.quota_bytes`, set by a server admin; 0: no
     * quota), or null: the server default applies.
     */
    suspend fun quotaOf(workspaceId: String): Long? = database.transaction {
        queryOne("SELECT quota_bytes FROM workspaces WHERE id = ? AND deleted_at IS NULL", workspaceId) { row -> if (row.isNull(0)) null else row.long(0) }
    }

    /** Every workspace's own quota (those without one are missing), for the admin panel. */
    suspend fun quotas(): Map<String, Long> = database.transaction {
        query("SELECT id, quota_bytes FROM workspaces WHERE quota_bytes IS NOT NULL") { row -> row.text(0) to row.long(1) }.toMap()
    }

    /**
     * Sets [workspaceId]'s own quota ([bytes]; null: back to the server default), audited `workspace.quotaChanged` (A34:
     * sizes only). False if there is no such live workspace.
     */
    suspend fun setQuota(workspaceId: String, bytes: Long?, actor: Actor): Boolean = database.transaction {
        val before = queryOne("SELECT quota_bytes FROM workspaces WHERE id = ? AND deleted_at IS NULL", workspaceId) { row ->
            if (row.isNull(0)) "default" else row.long(0).toString()
        } ?: return@transaction false
        execute("UPDATE workspaces SET quota_bytes = ? WHERE id = ?", bytes, workspaceId)
        audit(
            actor, "workspace.quotaChanged", accounts.clock.now(), "workspace", workspaceId,
            detail = mapOf("from" to before, "to" to (bytes?.toString() ?: "default")), workspaceId = workspaceId,
        )
        true
    }

    /** True if `workspace_index` lists [userId] for [workspaceId] (member or guest) and the workspace is live. */
    suspend fun isListed(userId: UserId, workspaceId: String): Boolean = database.transaction {
        count(
            """SELECT COUNT(*) FROM workspace_index JOIN workspaces ON workspaces.id = workspace_index.workspace_id
               WHERE workspace_index.user_id = ? AND workspace_index.workspace_id = ? AND workspaces.deleted_at IS NULL""",
            userId.value, workspaceId,
        ) > 0
    }

    /** "My workspaces": every live workspace `workspace_index` lists for [userId], with the relation. */
    suspend fun listedFor(userId: UserId): List<ListedWorkspace> = database.transaction {
        query(
            """SELECT workspaces.id, workspaces.name, workspaces.owner_kind, workspaces.owner_id, workspaces.created_at,
                      workspaces.org_access, workspaces.join_role, workspaces.deleted_at, workspace_index.relation
               FROM workspace_index JOIN workspaces ON workspaces.id = workspace_index.workspace_id
               WHERE workspace_index.user_id = ? AND workspaces.deleted_at IS NULL""",
            userId.value,
        ) { row -> ListedWorkspace(readWorkspace(row), row.text(8)) }
    }

    /**
     * Replaces [workspaceId]'s rows of `workspace_index` with [relations] (user → `member` | `guest`): the cache
     * rebuilt from the workspace file (A11 "startup rebuilds it when it disagrees"). Returns true if anything changed.
     */
    suspend fun reconcile(workspaceId: String, relations: Map<UserId, String>): Boolean = database.transaction {
        val current = query("SELECT user_id, relation FROM workspace_index WHERE workspace_id = ?", workspaceId) { row ->
            UserId(row.text(0)) to row.text(1)
        }.toMap()
        if (current == relations) return@transaction false
        for ((userId, _) in current) if (userId !in relations) {
            execute("DELETE FROM workspace_index WHERE user_id = ? AND workspace_id = ?", userId.value, workspaceId)
        }
        for ((userId, relation) in relations) if (current[userId] != relation) {
            execute("INSERT OR REPLACE INTO workspace_index(user_id, workspace_id, relation) VALUES (?, ?, ?)", userId.value, workspaceId, relation)
        }
        true
    }

    /** The newest `last_seen_at` of any session of each of [userIds] (the members screen's "last active", Admins only). */
    suspend fun lastActive(userIds: Collection<UserId>): Map<UserId, Instant> = database.transaction {
        userIds.mapNotNull { userId ->
            queryOne("SELECT MAX(last_seen_at) FROM sessions WHERE user_id = ?", userId.value) { row ->
                if (row.isNull(0)) null else Instant.fromEpochMilliseconds(row.long(0))
            }?.let { userId to it }
        }.toMap()
    }

    private fun AccountsSql.registeredRow(workspaceId: String): RegisteredWorkspace? =
        queryOne("$SELECT_WORKSPACE WHERE id = ? AND deleted_at IS NULL", workspaceId, readRow = ::readWorkspace)

    private fun readWorkspace(row: io.hiki.core.sql.SqlRow): RegisteredWorkspace = RegisteredWorkspace(
        row.text(0), row.text(1), row.text(2), row.text(3), Instant.fromEpochMilliseconds(row.long(4)),
        orgAccess = if (row.text(2) == "org") OrgAccess.ofWire(if (row.isNull(5)) null else row.text(5)) ?: OrgAccess.DEFAULT else null,
        joinRole = (if (row.isNull(6)) null else workspaceRoleOfWire(row.text(6))) ?: WorkspaceRole.Editor,
        deletedAt = if (row.isNull(7)) null else Instant.fromEpochMilliseconds(row.long(7)),
    )

    companion object {
        /** `workspace_index.relation` of members (personal owners included). */
        const val MEMBER: String = "member"

        /** `workspace_index.relation` of guests: page or type grants without membership (A8). */
        const val GUEST: String = "guest"

        private const val SELECT_WORKSPACE = "SELECT id, name, owner_kind, owner_id, created_at, org_access, join_role, deleted_at FROM workspaces"
    }
}
