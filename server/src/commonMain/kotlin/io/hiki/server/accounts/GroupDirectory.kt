package io.hiki.server.accounts

import io.hiki.core.access.GroupId
import io.hiki.core.access.GroupLimits
import io.hiki.core.access.GroupNames
import io.hiki.core.access.GroupRecord
import io.hiki.core.access.GroupScope
import io.hiki.core.access.OrgId
import io.hiki.core.access.SsoGroupLink
import io.hiki.core.access.UserId
import io.hiki.core.access.WorkspaceOwner
import io.hiki.core.access.groupUsableIn
import io.hiki.core.accounts.GroupMemberSources
import io.hiki.core.model.newUuidV7
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Instant

/** A group as stored (§7a GR1): the rules' [record] plus who created it and when. */
data class StoredGroup(val record: GroupRecord, val createdBy: UserId?, val createdAt: Instant) {
    val id: GroupId get() = record.id
    val scope: GroupScope get() = record.scope
}

/** One `group_members` row. */
data class GroupMemberRow(val userId: UserId, val source: String, val addedBy: UserId?, val addedAt: Instant)

/** One `org_blocks` row (GR13). */
data class OrgBlockRow(val userId: UserId, val blockedBy: UserId?, val blockedAt: Instant, val note: String?)

/**
 * Every group, its members and managers, and every organization block of the server **in memory** (§7a GR2
 * `GroupRoster`, as [OrgRoster]): what the workspaces' principal directories read on the sync threads, which never query.
 * Replaced as a whole after every change, before the workspaces hear of it (`GroupsChanged`, GR2: "the roster is updated
 * before the event is sent").
 */
class GroupRoster internal constructor(
    private val groups: Map<GroupId, StoredGroup>,
    private val members: Map<GroupId, Set<UserId>>,
    private val managers: Map<GroupId, Set<UserId>>,
    private val orgBlocks: Map<OrgId, Set<UserId>>,
) {
    private val groupsByUser: Map<UserId, Set<GroupId>> by lazy {
        val byUser = HashMap<UserId, MutableSet<GroupId>>()
        for ((groupId, users) in members) for (userId in users) byUser.getOrPut(userId) { LinkedHashSet() } += groupId
        byUser
    }

    fun group(groupId: GroupId): StoredGroup? = groups[groupId]

    /** Every group of [scope], by name. */
    fun groupsIn(scope: GroupScope): List<StoredGroup> = groups.values.filter { it.scope == scope }.sortedBy { it.record.name.lowercase() }

    /** Every group of the server (the admin pages; organization groups by organization). */
    fun all(): Collection<StoredGroup> = groups.values

    fun membersOf(groupId: GroupId): Set<UserId> = members[groupId].orEmpty()

    fun managersOf(groupId: GroupId): Set<UserId> = managers[groupId].orEmpty()

    fun isManager(groupId: GroupId, userId: UserId): Boolean = userId in managers[groupId].orEmpty()

    /** Every group [userId] is a member of, any scope. */
    fun groupsOf(userId: UserId): Set<GroupId> = groupsByUser[userId].orEmpty()

    /**
     * [userId]'s groups that are usable in [workspaceId] owned by [owner] (core `groupUsableIn`): the workspace's own
     * groups, the owning organization's groups in an organization workspace, and in a personal workspace the groups of
     * [personalOrgGroups] (the server's organization while personal sharing is on; `AccountPrincipals.personalOrgGroups`).
     * Never another organization's.
     */
    fun usableGroupsOf(userId: UserId, owner: WorkspaceOwner, workspaceId: String, personalOrgGroups: OrgId? = null): Set<GroupId> =
        groupsOf(userId).filterTo(LinkedHashSet()) { groupId -> groups[groupId]?.let { groupUsableIn(it.scope, owner, workspaceId, personalOrgGroups) } == true }

    /** Every group usable in [workspaceId] owned by [owner] (see [usableGroupsOf] for [personalOrgGroups]). */
    fun usableIn(owner: WorkspaceOwner, workspaceId: String, personalOrgGroups: OrgId? = null): List<StoredGroup> =
        groups.values.filter { groupUsableIn(it.scope, owner, workspaceId, personalOrgGroups) }.sortedBy { it.record.name.lowercase() }

    /** True if [userId] is blocked from organization [orgId] (`org_blocks`, GR13). */
    fun isOrgBlocked(orgId: OrgId, userId: UserId): Boolean = userId in orgBlocks[orgId].orEmpty()

    fun orgBlocked(orgId: OrgId): Set<UserId> = orgBlocks[orgId].orEmpty()

    companion object {
        val EMPTY: GroupRoster = GroupRoster(emptyMap(), emptyMap(), emptyMap(), emptyMap())
    }
}

/**
 * `accounts.db`'s groups and organization blocks (§7a GR1, GR8, GR13): `groups`, `group_members`, `group_managers`,
 * `org_blocks`. Like [OrgDirectory] it never opens a workspace file: the server's `Groups` service combines it with the
 * workspaces (`GroupsChanged`: refresh, purge, `workspace_index`). Every change writes its audit event (A34) with the
 * organization's id when there is one, and reloads the roster before returning.
 */
@OptIn(ExperimentalAtomicApi::class)
class GroupDirectory internal constructor(private val accounts: Accounts) {
    private val database get() = accounts.database
    private val clock get() = accounts.clock
    private val roster = AtomicReference<GroupRoster?>(null)

    /** The roster in memory; [GroupRoster.EMPTY] before the first [ensureLoaded]. */
    fun current(): GroupRoster = roster.load() ?: GroupRoster.EMPTY

    suspend fun ensureLoaded(): GroupRoster = roster.load() ?: reload()

    /** Reads every group, membership, manager and organization block again (after a change; after a restore, A33). */
    suspend fun reload(): GroupRoster {
        val loaded = database.transaction {
            val groups = query("$SELECT_GROUP ORDER BY name_key", readRow = ::readGroup).filterNotNull().associateBy { it.id }
            val members = HashMap<GroupId, MutableSet<UserId>>()
            query(
                """SELECT group_members.group_id, group_members.user_id FROM group_members
                   JOIN users ON users.id = group_members.user_id WHERE users.status = 'Active'""",
            ) { GroupId(it.text(0)) to UserId(it.text(1)) }
                .forEach { (groupId, userId) -> if (groupId in groups) members.getOrPut(groupId) { LinkedHashSet() } += userId }
            val managers = HashMap<GroupId, MutableSet<UserId>>()
            query("SELECT group_id, user_id FROM group_managers") { GroupId(it.text(0)) to UserId(it.text(1)) }
                .forEach { (groupId, userId) -> if (groupId in groups) managers.getOrPut(groupId) { LinkedHashSet() } += userId }
            val blocks = HashMap<OrgId, MutableSet<UserId>>()
            query("SELECT org_id, user_id FROM org_blocks") { OrgId(it.text(0)) to UserId(it.text(1)) }
                .forEach { (orgId, userId) -> blocks.getOrPut(orgId) { LinkedHashSet() } += userId }
            GroupRoster(groups, members, managers, blocks)
        }
        roster.store(loaded)
        return loaded
    }

    // ---- Groups ----

    /** The answer of [create] and [rename]. */
    sealed interface NameResult {
        data class Done(val group: StoredGroup) : NameResult
        data object Taken : NameResult
        data object Invalid : NameResult
        data object TooMany : NameResult
    }

    /** Creates a group named [name] in [scope]; audited `group.created`. */
    suspend fun create(scope: GroupScope, name: String, description: String?, actor: Actor, orgId: OrgId?): NameResult {
        val normalized = GroupNames.normalized(name) ?: return NameResult.Invalid
        val describedAs = description?.trim()?.takeIf { it.isNotEmpty() }
        if (describedAs != null && describedAs.length > GroupNames.MAX_DESCRIPTION_LENGTH) return NameResult.Invalid
        val now = clock.now()
        val group = StoredGroup(GroupRecord(GroupId(newUuidV7()), scope, normalized, describedAs), (actor as? Actor.Person)?.userId, now)
        val result = database.transaction {
            if (count("SELECT COUNT(*) FROM groups WHERE scope_kind = ? AND scope_id = ?", scope.kindName, scope.scopeId) >= GroupLimits.MAX_GROUPS_PER_SCOPE) {
                return@transaction NameResult.TooMany
            }
            if (nameTaken(scope, normalized, null)) return@transaction NameResult.Taken
            execute(
                "INSERT INTO groups(id, scope_kind, scope_id, name, name_key, description, created_by, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                group.id.value, scope.kindName, scope.scopeId, normalized, GroupNames.key(normalized), describedAs, group.createdBy?.value, now.millis(),
            )
            audit(actor, "group.created", now, "group", group.id.value, detail = mapOf("scope" to scope.kindName), orgId = orgId?.value, workspaceId = workspaceOf(scope))
            NameResult.Done(group)
        }
        if (result is NameResult.Done) reload()
        return result
    }

    /** Renames and/or describes [groupId]; audited `group.renamed` (ids only, never the name). */
    suspend fun update(groupId: GroupId, name: String?, description: String?, clearDescription: Boolean, actor: Actor, orgId: OrgId?): NameResult {
        val current = current().group(groupId) ?: return NameResult.Invalid
        val normalized = name?.let { GroupNames.normalized(it) ?: return NameResult.Invalid }
        val describedAs = description?.trim()?.takeIf { it.isNotEmpty() }
        if (describedAs != null && describedAs.length > GroupNames.MAX_DESCRIPTION_LENGTH) return NameResult.Invalid
        val now = clock.now()
        val result = database.transaction {
            if (normalized != null && nameTaken(current.scope, normalized, groupId)) return@transaction NameResult.Taken
            if (normalized != null) execute("UPDATE groups SET name = ?, name_key = ? WHERE id = ?", normalized, GroupNames.key(normalized), groupId.value)
            if (clearDescription) execute("UPDATE groups SET description = NULL WHERE id = ?", groupId.value)
            else if (describedAs != null) execute("UPDATE groups SET description = ? WHERE id = ?", describedAs, groupId.value)
            audit(actor, "group.renamed", now, "group", groupId.value, orgId = orgId?.value, workspaceId = workspaceOf(current.scope))
            NameResult.Done(current)
        }
        reload()
        return (result as? NameResult.Done)?.let { NameResult.Done(current().group(groupId) ?: it.group) } ?: result
    }

    /**
     * Deletes [groupId]'s row, members and managers (GR2: after every workspace dropped its entries, grants and role).
     * Audited `group.deleted` with the number of entries removed per workspace ([removedPerWorkspace]).
     */
    suspend fun delete(groupId: GroupId, actor: Actor, orgId: OrgId?, removedPerWorkspace: Map<String, Int>) {
        val scope = current().group(groupId)?.scope ?: return
        val now = clock.now()
        database.transaction {
            execute("DELETE FROM group_members WHERE group_id = ?", groupId.value)
            execute("DELETE FROM group_managers WHERE group_id = ?", groupId.value)
            execute("DELETE FROM groups WHERE id = ?", groupId.value)
            audit(
                actor, "group.deleted", now, "group", groupId.value,
                detail = mapOf("workspaces" to removedPerWorkspace.size.toString(), "entries" to removedPerWorkspace.values.sum().toString()),
                orgId = orgId?.value, workspaceId = workspaceOf(scope),
            )
        }
        reload()
    }

    /** The members of [groupId] with their rows (the group's page), by when they were added. */
    suspend fun memberRows(groupId: GroupId): List<GroupMemberRow> = database.transaction {
        query("SELECT user_id, source, added_by, added_at FROM group_members WHERE group_id = ? ORDER BY added_at", groupId.value) { row ->
            GroupMemberRow(UserId(row.text(0)), row.text(1), if (row.isNull(2)) null else UserId(row.text(2)), instantOf(row.long(3)))
        }
    }

    /** Adds [userId] to [groupId] (no-op if already in it). False when the group is full. Audited `group.memberAdded`. */
    suspend fun addMember(groupId: GroupId, userId: UserId, source: String, sourceId: String?, actor: Actor, orgId: OrgId?): Boolean {
        val scope = current().group(groupId)?.scope ?: return false
        val now = clock.now()
        val added = database.transaction {
            if (count("SELECT COUNT(*) FROM group_members WHERE group_id = ? AND user_id = ?", groupId.value, userId.value) > 0) return@transaction true
            if (count("SELECT COUNT(*) FROM group_members WHERE group_id = ?", groupId.value) >= GroupLimits.MAX_MEMBERS) return@transaction false
            execute(
                "INSERT INTO group_members(group_id, user_id, source, source_id, added_by, added_at) VALUES (?, ?, ?, ?, ?, ?)",
                groupId.value, userId.value, source, sourceId, actorUser(actor), now.millis(),
            )
            audit(actor, "group.memberAdded", now, "user", userId.value, detail = mapOf("group" to groupId.value, "source" to source), orgId = orgId?.value, workspaceId = workspaceOf(scope))
            true
        }
        reload()
        return added
    }

    /** Removes [userId] from [groupId]; audited `group.memberRemoved` with [reason] (`manual`, `orgLeft`, `sso`, `invite`). */
    suspend fun removeMember(groupId: GroupId, userId: UserId, reason: String, actor: Actor, orgId: OrgId?): Boolean {
        val scope = current().group(groupId)?.scope ?: return false
        val now = clock.now()
        val removed = database.transaction {
            val changed = update("DELETE FROM group_members WHERE group_id = ? AND user_id = ?", groupId.value, userId.value) > 0
            if (changed) audit(actor, "group.memberRemoved", now, "user", userId.value, detail = mapOf("group" to groupId.value, "reason" to reason), orgId = orgId?.value, workspaceId = workspaceOf(scope))
            changed
        }
        if (removed) reload()
        return removed
    }

    /**
     * GR-3: someone who left (or was removed from) organization [orgId] leaves its groups, in one transaction, each
     * audited `group.memberRemoved` with `reason: orgLeft`. Returns the groups they left.
     */
    suspend fun removeFromOrgGroups(orgId: OrgId, userId: UserId, actor: Actor): Set<GroupId> {
        val now = clock.now()
        var managedRemoved = false
        val left = database.transaction {
            val groupIds = query(
                """SELECT group_members.group_id FROM group_members JOIN groups ON groups.id = group_members.group_id
                   WHERE groups.scope_kind = 'org' AND groups.scope_id = ? AND group_members.user_id = ?""",
                orgId.value, userId.value,
            ) { GroupId(it.text(0)) }
            for (groupId in groupIds) {
                execute("DELETE FROM group_members WHERE group_id = ? AND user_id = ?", groupId.value, userId.value)
                execute("DELETE FROM group_managers WHERE group_id = ? AND user_id = ?", groupId.value, userId.value)
                audit(actor, "group.memberRemoved", now, "user", userId.value, detail = mapOf("group" to groupId.value, "reason" to "orgLeft"), orgId = orgId.value)
            }
            // Manager rows go too, also for groups they managed without being a member (security review 2026-11-28 A2).
            val managed = query(
                """SELECT group_managers.group_id FROM group_managers JOIN groups ON groups.id = group_managers.group_id
                   WHERE groups.scope_kind = 'org' AND groups.scope_id = ? AND group_managers.user_id = ?""",
                orgId.value, userId.value,
            ) { GroupId(it.text(0)) }
            for (groupId in managed) {
                execute("DELETE FROM group_managers WHERE group_id = ? AND user_id = ?", groupId.value, userId.value)
                audit(actor, "group.managerRemoved", now, "user", userId.value, detail = mapOf("group" to groupId.value, "reason" to "orgLeft"), orgId = orgId.value)
            }
            managedRemoved = managed.isNotEmpty()
            groupIds.toSet()
        }
        if (left.isNotEmpty() || managedRemoved) reload()
        return left
    }

    /** Adds or removes a per-group manager; audited `group.managerAdded` / `group.managerRemoved`. */
    suspend fun setManager(groupId: GroupId, userId: UserId, manager: Boolean, actor: Actor, orgId: OrgId?) {
        val scope = current().group(groupId)?.scope ?: return
        val now = clock.now()
        database.transaction {
            if (manager) {
                if (update(
                        "INSERT OR IGNORE INTO group_managers(group_id, user_id, added_by, added_at) VALUES (?, ?, ?, ?)",
                        groupId.value, userId.value, actorUser(actor), now.millis(),
                    ) > 0
                ) {
                    audit(actor, "group.managerAdded", now, "user", userId.value, detail = mapOf("group" to groupId.value), orgId = orgId?.value, workspaceId = workspaceOf(scope))
                }
            } else if (update("DELETE FROM group_managers WHERE group_id = ? AND user_id = ?", groupId.value, userId.value) > 0) {
                audit(actor, "group.managerRemoved", now, "user", userId.value, detail = mapOf("group" to groupId.value), orgId = orgId?.value, workspaceId = workspaceOf(scope))
            }
        }
        reload()
    }

    /** The answer of [promote]. */
    sealed interface PromoteResult {
        /** Promoted; [removed] are the members who weren't organization members (GR-3), each audited. */
        data class Done(val removed: Set<UserId>) : PromoteResult
        data object Taken : PromoteResult
        data object NotFound : PromoteResult
    }

    /**
     * Promotes workspace group [groupId] to an organization group of [orgId] (GR2): one transaction changes the scope,
     * removes members who aren't organization members ([isOrgMember]; each audited `group.memberRemoved`) and records
     * `promoted_from`; the id stays. A name clash with an organization group is [PromoteResult.Taken].
     */
    suspend fun promote(groupId: GroupId, orgId: OrgId, isOrgMember: (UserId) -> Boolean, actor: Actor): PromoteResult {
        val group = current().group(groupId) ?: return PromoteResult.NotFound
        val workspaceId = (group.scope as? GroupScope.Workspace)?.workspaceId ?: return PromoteResult.NotFound
        val target = GroupScope.Org(orgId)
        val now = clock.now()
        val result = database.transaction {
            if (nameTaken(target, group.record.name, groupId)) return@transaction PromoteResult.Taken
            val members = query("SELECT user_id FROM group_members WHERE group_id = ?", groupId.value) { UserId(it.text(0)) }
            val removed = members.filterNot(isOrgMember).toSet()
            for (userId in removed) {
                execute("DELETE FROM group_members WHERE group_id = ? AND user_id = ?", groupId.value, userId.value)
                audit(actor, "group.memberRemoved", now, "user", userId.value, detail = mapOf("group" to groupId.value, "reason" to "promoted"), orgId = orgId.value)
            }
            execute("UPDATE groups SET scope_kind = 'org', scope_id = ?, promoted_from = ? WHERE id = ?", orgId.value, workspaceId, groupId.value)
            audit(actor, "group.promoted", now, "group", groupId.value, detail = mapOf("promotedFrom" to workspaceId), orgId = orgId.value, workspaceId = workspaceId)
            PromoteResult.Done(removed)
        }
        reload()
        return result
    }

    // ---- Organization blocks (GR13) ----

    suspend fun orgBlocks(orgId: OrgId): List<OrgBlockRow> = database.transaction {
        query("SELECT user_id, blocked_by, blocked_at, note FROM org_blocks WHERE org_id = ? ORDER BY blocked_at", orgId.value) { row ->
            OrgBlockRow(UserId(row.text(0)), UserId(row.text(1)), instantOf(row.long(2)), if (row.isNull(3)) null else row.text(3))
        }
    }

    /**
     * Blocks [userId] from [orgId]; [endsAdminRole] (an Admin blocked by an Owner) makes them a Member in the same
     * transaction (audited `org.roleChanged`, reason `blocked`). Audited `org.blocked` with the note's length only.
     */
    suspend fun blockInOrg(orgId: OrgId, userId: UserId, note: String?, endsAdminRole: Boolean, actor: Actor) {
        val now = clock.now()
        database.transaction {
            execute(
                "INSERT OR REPLACE INTO org_blocks(org_id, user_id, blocked_by, blocked_at, note) VALUES (?, ?, ?, ?, ?)",
                orgId.value, userId.value, actorUser(actor) ?: "system", now.millis(), note,
            )
            if (endsAdminRole && update("UPDATE org_members SET role = 'member' WHERE org_id = ? AND user_id = ? AND role = 'admin'", orgId.value, userId.value) > 0) {
                audit(actor, "org.roleChanged", now, "user", userId.value, detail = mapOf("from" to "admin", "to" to "member", "reason" to "blocked"), orgId = orgId.value)
            }
            audit(actor, "org.blocked", now, "user", userId.value, detail = mapOf("noteLength" to (note?.length ?: 0).toString()), orgId = orgId.value)
        }
        reload()
        accounts.organizations.reloadRoster()
    }

    /** Lifts [userId]'s block in [orgId]; false if there was none. Audited `org.unblocked`. */
    suspend fun unblockInOrg(orgId: OrgId, userId: UserId, actor: Actor): Boolean {
        val now = clock.now()
        val removed = database.transaction {
            val changed = update("DELETE FROM org_blocks WHERE org_id = ? AND user_id = ?", orgId.value, userId.value) > 0
            if (changed) audit(actor, "org.unblocked", now, "user", userId.value, orgId = orgId.value)
            changed
        }
        if (removed) reload()
        return removed
    }

    // ---- Rows ----

    private fun AccountsSql.nameTaken(scope: GroupScope, name: String, except: GroupId?): Boolean = count(
        "SELECT COUNT(*) FROM groups WHERE scope_kind = ? AND scope_id = ? AND name_key = ? AND id != ?",
        scope.kindName, scope.scopeId, GroupNames.key(name), except?.value ?: "",
    ) > 0

    private fun readGroup(row: io.hiki.core.sql.SqlRow): StoredGroup? {
        val scope = GroupScope.of(row.text(1), row.text(2)) ?: return null
        val sso = if (row.isNull(7)) null else SsoGroupLink(row.text(7), row.text(8), row.text(9), row.longOrNull(10))
        return StoredGroup(
            GroupRecord(GroupId(row.text(0)), scope, row.text(3), if (row.isNull(4)) null else row.text(4), sso, if (row.isNull(11)) null else row.text(11)),
            if (row.isNull(5)) null else UserId(row.text(5)),
            instantOf(row.long(6)),
        )
    }

    private fun workspaceOf(scope: GroupScope): String? = (scope as? GroupScope.Workspace)?.workspaceId

    private fun actorUser(actor: Actor): String? = (actor as? Actor.Person)?.userId?.value

    companion object {
        private const val SELECT_GROUP =
            "SELECT id, scope_kind, scope_id, name, description, created_by, created_at, sso_provider_id, sso_external_id, sso_via, sso_synced_at, promoted_from FROM groups"

        /** The manual source (`group_members.source`). */
        const val MANUAL: String = GroupMemberSources.MANUAL
    }
}
