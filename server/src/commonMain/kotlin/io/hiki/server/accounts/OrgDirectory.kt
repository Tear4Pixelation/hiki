package io.hiki.server.accounts

import io.hiki.core.access.OrgId
import io.hiki.core.access.OrgRole
import io.hiki.core.access.UserId
import io.hiki.core.accounts.OrgSettingsBody
import io.hiki.core.model.newUuidV7
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Instant

/** A live organization (A8). Its settings are `organizations.settings_json`. */
data class Organization(val id: OrgId, val name: String, val createdAt: Instant, val settings: OrgSettingsBody)

/** One person in an organization with their role (guests included: they are tracked from their grants, A8). */
data class OrgMembership(val user: User, val role: OrgRole, val addedAt: Instant)

/** A template share (A26): the shared types of one workspace and who may fetch them. */
data class TemplateShare(
    val id: String,
    val workspaceId: String,
    val typeIds: List<String>,
    /** `signedIn` or `organization` (core `TemplateAudiences`). */
    val audience: String,
    val createdBy: UserId,
    val createdAt: Instant,
)

/**
 * Every organization role of the server in memory (A37: small): what the workspaces' principal directories read on the
 * sync threads, which never query (A14 `PrincipalFacts` come from memory). Replaced as a whole after every change.
 */
class OrgRoster internal constructor(
    private val roles: Map<OrgId, Map<UserId, OrgRole>>,
    private val names: Map<OrgId, String>,
    /** The server's organization (accounts.md item 14): the oldest live one; null before setup. */
    val serverOrganizationId: OrgId? = null,
) {
    /** [userId]'s role in [orgId], or null (not in it, or the organization was deleted). */
    fun roleOf(orgId: OrgId, userId: UserId): OrgRole? = roles[orgId]?.get(userId)

    /** The Owners and Admins of [orgId]: the implicit Admins of its workspaces (A30). */
    fun administratorsOf(orgId: OrgId): Set<UserId> = roles[orgId].orEmpty().filterValues { it.administers }.keys

    /** Every organization of [userId] with their role. */
    fun organizationsOf(userId: UserId): Map<OrgId, OrgRole> =
        roles.mapNotNull { (orgId, members) -> members[userId]?.let { orgId to it } }.toMap()

    /** The name of live [orgId], or null. */
    fun nameOf(orgId: OrgId): String? = names[orgId]

    companion object {
        val EMPTY: OrgRoster = OrgRoster(emptyMap(), emptyMap())
    }
}

/**
 * `accounts.db`'s organizations (A8, A11, A32; M8.6): `organizations`, `org_members`, the organization side of the
 * workspace registry, template shares and the organization's audit events. Like [WorkspaceDirectory] it never opens a
 * workspace file: the server's `Organizations` service combines it with the workspaces (who is an implicit admin, the
 * re-evaluation of open workspaces after a role change, A11 `OrgRolesChanged`).
 *
 * Every change writes its audit event (A34) with the organization's id, so its admins see it in their audit log.
 */
@OptIn(ExperimentalAtomicApi::class)
class OrgDirectory internal constructor(private val accounts: Accounts) {
    private val database get() = accounts.database
    private val clock get() = accounts.clock
    private val roster = AtomicReference<OrgRoster?>(null)

    /** The roles in memory; [OrgRoster.EMPTY] before the first [ensureLoaded] (callers on suspend paths load first). */
    fun current(): OrgRoster = roster.load() ?: OrgRoster.EMPTY

    /** [userId]'s role in [orgId] from memory (see [current]). */
    fun roleOf(orgId: OrgId, userId: UserId): OrgRole? = current().roleOf(orgId, userId)

    /** Loads the roster once (every suspend entry point that resolves principals calls it). */
    suspend fun ensureLoaded(): OrgRoster = roster.load() ?: reloadRoster()

    /** Reads every live organization's roles again (after a change, and after a whole-server restore, A33). */
    suspend fun reloadRoster(): OrgRoster {
        val loaded = database.transaction {
            val names = query("SELECT id, name FROM organizations WHERE deleted_at IS NULL") { OrgId(it.text(0)) to it.text(1) }.toMap()
            val roles = HashMap<OrgId, HashMap<UserId, OrgRole>>()
            query(
                """SELECT org_members.org_id, org_members.user_id, org_members.role FROM org_members
                   JOIN organizations ON organizations.id = org_members.org_id
                   JOIN users ON users.id = org_members.user_id
                   WHERE organizations.deleted_at IS NULL AND users.status = 'Active'""",
            ) { row -> Triple(OrgId(row.text(0)), UserId(row.text(1)), OrgRole.ofWire(row.text(2))) }
                .forEach { (orgId, userId, role) -> if (role != null) roles.getOrPut(orgId) { HashMap() }[userId] = role }
            OrgRoster(roles, names, serverOrganizationIdOrNull())
        }
        roster.store(loaded)
        return loaded
    }

    // ---- Organizations ----

    /** Live [orgId], or null (unknown or deleted). */
    suspend fun organization(orgId: OrgId): Organization? = database.transaction { organizationRow(orgId) }

    /** Every live organization, by name. */
    suspend fun all(): List<Organization> = database.transaction {
        query("$SELECT_ORGANIZATION WHERE deleted_at IS NULL ORDER BY name COLLATE NOCASE", readRow = ::readOrganization)
    }

    // ---- The server's organization (accounts.md item 14) ----

    /**
     * **The** organization of this server (accounts.md item 14: one server is one organization): the oldest live one,
     * or null before setup. Everything that needs "the server's organization" asks here (or [serverOrganizationId]).
     */
    suspend fun serverOrganization(): Organization? = database.transaction { serverOrganizationIdOrNull()?.let { organizationRow(it) } }

    /** The id of [serverOrganization] from memory (see [current]). */
    fun serverOrganizationId(): OrgId? = current().serverOrganizationId

    /**
     * Startup (item 14, "no migration"): a set-up server without an organization gets one named [name] now, its server
     * admins its Owners and every other account a Member (audited `org.created`). Answers how many live organizations
     * there are afterwards: more than one exists only in development data, and then the oldest is the server's.
     */
    suspend fun ensureServerOrganization(name: String): Int {
        val now = clock.now()
        val count = database.transaction {
            val live = count("SELECT COUNT(*) FROM organizations WHERE deleted_at IS NULL")
            if (live > 0L || count("SELECT COUNT(*) FROM users WHERE status != 'Deleted' AND kind = 'person'") == 0L) return@transaction live.toInt()
            createServerOrganization(name, now)
            1
        }
        reloadRoster()
        return count
    }

    /**
     * Renames live [orgId]; false if there is none. Audited `org.renamed`. Renaming the server's organization renames
     * the server too (M9.7: one value, owned by its Owners).
     */
    suspend fun rename(orgId: OrgId, name: String, actor: Actor, ipCoarse: String? = null): Boolean {
        val now = clock.now()
        val done = database.transaction {
            if (organizationRow(orgId) == null) return@transaction false
            execute("UPDATE organizations SET name = ? WHERE id = ?", name, orgId.value)
            audit(actor, "org.renamed", now, "org", orgId.value, ipCoarse, orgId = orgId.value)
            // M9.7 (accounts.md item 19): the server's name and its organization's name are one value, set by its Owners.
            if (orgId == serverOrganizationIdOrNull() && setting(AccountAdmin.SERVER_NAME) != name) {
                setSetting(AccountAdmin.SERVER_NAME, name)
                audit(actor, "settings.changed", now, "setting", AccountAdmin.SERVER_NAME, detail = mapOf("value" to name))
            }
            true
        }
        if (done) reloadRoster()
        return done
    }

    /**
     * Replaces [orgId]'s settings; each changed switch is one `org.settingChanged` event. False if there is none. The
     * checks' settings (docs/scheduler.md §4.4) change only with [checksToo] (the Checks page): a client that doesn't
     * know them sends their defaults, which must not reset them.
     */
    suspend fun updateSettings(orgId: OrgId, requested: OrgSettingsBody, actor: Actor, ipCoarse: String? = null, checksToo: Boolean = false): Boolean {
        val now = clock.now()
        val updated = database.transaction {
            val before = organizationRow(orgId)?.settings ?: return@transaction false
            val settings = if (checksToo) requested else requested.copy(checks = before.checks)
            execute("UPDATE organizations SET settings_json = ? WHERE id = ?", settingsJson.encodeToString(OrgSettingsBody.serializer(), settings), orgId.value)
            val changes = listOf(
                "allowGuests" to (before.allowGuests to settings.allowGuests),
                "allowPublicLinks" to (before.allowPublicLinks to settings.allowPublicLinks),
                "membersMayCreateWorkspaces" to (before.membersMayCreateWorkspaces to settings.membersMayCreateWorkspaces),
                "require2fa" to (before.require2fa to settings.require2fa),
                "membersMayCreateGroups" to (before.membersMayCreateGroups to settings.membersMayCreateGroups),
                "allowPublishing" to (before.allowPublishing to settings.allowPublishing),
                "membersMayInviteGuests" to (before.membersMayInviteGuests to settings.membersMayInviteGuests),
                "guestsPerMember" to (before.guestsPerMember to settings.guestsPerMember),
                "checks" to (before.checks to settings.checks),
            )
            for ((key, values) in changes) if (values.first != values.second) {
                audit(actor, "org.settingChanged", now, "org", orgId.value, ipCoarse, mapOf("key" to key, "value" to values.second.toString()), orgId = orgId.value)
            }
            true
        }
        // M8.5 (A24): "Allow public links" switched off deactivates the organization's Anyone links at once (and back on).
        if (updated) accounts.links.organizationChanged(orgId)
        return updated
    }

    // ---- Members and roles ----

    /** How many active, unblocked Owners [orgId] has (M9.7's last-Owner rule). */
    suspend fun activeOwnerCount(orgId: OrgId): Int = database.transaction { activeOwnersOf(orgId).size }

    /** Everyone in [orgId] (guests included) with their role, Owners first, then by name. */
    suspend fun members(orgId: OrgId): List<OrgMembership> = database.transaction {
        query(
            """SELECT $USER_COLUMNS_OF_USERS, org_members.role, org_members.added_at FROM org_members
               JOIN users ON users.id = org_members.user_id WHERE org_members.org_id = ? AND users.status != 'Deleted'""",
            orgId.value,
        ) { row -> OrgRole.ofWire(row.text(USER_COLUMN_COUNT))?.let { OrgMembership(readUser(row), it, instantOf(row.long(USER_COLUMN_COUNT + 1))) } }
            .filterNotNull()
            .sortedWith(compareBy({ it.role.ordinal }, { it.user.displayName.lowercase() }))
    }

    /** Gives [userId] [role] in [orgId] (adds them if they weren't in it). Audited `org.memberAdded` / `org.roleChanged`. */
    suspend fun setRole(orgId: OrgId, userId: UserId, role: OrgRole, actor: Actor, ipCoarse: String? = null) {
        val now = clock.now()
        // guest-accounts.md §9: a guest account that joins the organization (Make member, Make Owner, an
        // invite's "also add to the organization") becomes a member's account in the same transaction.
        var converted = false
        database.transaction {
            if (role.isMember) converted = with(accounts.guests) { convertToMember(userId, actor, now, orgId.value) }
            val before = queryOne("SELECT role FROM org_members WHERE org_id = ? AND user_id = ?", orgId.value, userId.value) { it.text(0) }
            if (before == null) {
                execute(
                    "INSERT INTO org_members(org_id, user_id, role, added_by, added_at) VALUES (?, ?, ?, ?, ?)",
                    orgId.value, userId.value, role.wireName, actorUser(actor), now.millis(),
                )
                audit(actor, "org.memberAdded", now, "user", userId.value, ipCoarse, mapOf("role" to role.wireName), orgId = orgId.value)
            } else if (before != role.wireName) {
                execute("UPDATE org_members SET role = ? WHERE org_id = ? AND user_id = ?", role.wireName, orgId.value, userId.value)
                audit(actor, "org.roleChanged", now, "user", userId.value, ipCoarse, mapOf("from" to before, "to" to role.wireName), orgId = orgId.value)
            }
        }
        reloadRoster()
        if (converted) accounts.guests.afterChange(userId)
    }

    /** Removes [userId] from [orgId] (any role). Audited `org.memberRemoved`. */
    suspend fun remove(orgId: OrgId, userId: UserId, actor: Actor, ipCoarse: String? = null) {
        val now = clock.now()
        database.transaction {
            val before = queryOne("SELECT role FROM org_members WHERE org_id = ? AND user_id = ?", orgId.value, userId.value) { it.text(0) } ?: return@transaction
            execute("DELETE FROM org_members WHERE org_id = ? AND user_id = ?", orgId.value, userId.value)
            audit(actor, "org.memberRemoved", now, "user", userId.value, ipCoarse, mapOf("role" to before), orgId = orgId.value)
        }
        reloadRoster()
    }

    /**
     * Guests are tracked, not invited (A8 proposed (15)): makes the `guest` rows of [orgId] exactly [guests] minus its
     * Owners, Admins and Members. Returns true if anything changed (the roster is reloaded then).
     */
    suspend fun syncGuests(orgId: OrgId, guests: Set<UserId>): Boolean {
        val now = clock.now()
        val changed = database.transaction {
            if (organizationRow(orgId) == null) return@transaction false
            val rows = query("SELECT user_id, role FROM org_members WHERE org_id = ?", orgId.value) { UserId(it.text(0)) to it.text(1) }.toMap()
            var changed = false
            for ((userId, role) in rows) if (role == OrgRole.Guest.wireName && userId !in guests) {
                execute("DELETE FROM org_members WHERE org_id = ? AND user_id = ?", orgId.value, userId.value)
                changed = true
            }
            for (userId in guests) if (userId !in rows) {
                execute(
                    "INSERT INTO org_members(org_id, user_id, role, added_by, added_at) VALUES (?, ?, ?, NULL, ?)",
                    orgId.value, userId.value, OrgRole.Guest.wireName, now.millis(),
                )
                changed = true
            }
            changed
        }
        if (changed) reloadRoster()
        return changed
    }

    /**
     * A30: an organization admin's first feed of a workspace where they aren't a direct member is audited once
     * (`org.adminAccess`). True if this call wrote the event.
     */
    suspend fun auditAdminAccess(userId: UserId, orgId: OrgId, workspaceId: String): Boolean {
        val key = "${userId.value}/$workspaceId"
        if (key in auditedAdminAccess.load()) return false
        val now = clock.now()
        val written = database.transaction {
            val seen = count(
                "SELECT COUNT(*) FROM audit_events WHERE actor_user_id = ? AND action = 'org.adminAccess' AND workspace_id = ?",
                userId.value, workspaceId,
            ) > 0
            if (!seen) {
                audit(Actor.Person(userId, null), "org.adminAccess", now, "workspace", workspaceId, orgId = orgId.value, workspaceId = workspaceId)
            }
            !seen
        }
        while (true) {
            val current = auditedAdminAccess.load()
            if (auditedAdminAccess.compareAndSet(current, current + key)) break
        }
        return written
    }

    private val auditedAdminAccess = AtomicReference<Set<String>>(emptySet())

    /**
     * True if session [sessionId] entered its password within [AccountLimits.RECENT_AUTH] (A31's `recentAuthAt`), for
     * the JSON API's dangerous organization actions (A32 "answer `reauthRequired`"). App sessions never have one.
     */
    suspend fun sessionHasRecentAuth(sessionId: String): Boolean {
        val recent = database.transaction {
            queryOne("SELECT recent_auth_at FROM sessions WHERE id = ? AND revoked_at IS NULL", sessionId) { it.longOrNull(0) }
        } ?: return false
        return clock.now() - instantOf(recent) <= AccountLimits.RECENT_AUTH
    }

    /** Writes an organization-level audit event (workspace access changes, template shares, joins). */
    suspend fun audit(orgId: OrgId?, actor: Actor, action: String, targetKind: String?, targetId: String?, workspaceId: String? = null, detail: Map<String, String> = emptyMap(), ipCoarse: String? = null) {
        val now = clock.now()
        database.transaction { audit(actor, action, now, targetKind, targetId, ipCoarse, detail, orgId = orgId?.value, workspaceId = workspaceId) }
    }

    /** The newest [limit] audit events of [orgId], older than event id [before] if given, newest first. */
    suspend fun auditEvents(orgId: OrgId, limit: Int = 100, before: Long? = null): List<Pair<Long, AuditEvent>> = database.transaction {
        query(
            """SELECT id, at, actor_kind, actor_user_id, action, target_kind, target_id, ip_coarse, detail_json FROM audit_events
               WHERE org_id = ? AND (? IS NULL OR id < ?) ORDER BY id DESC LIMIT ?""",
            orgId.value, before, before, limit,
        ) { row ->
            row.long(0) to AuditEvent(
                instantOf(row.long(1)), row.text(2), if (row.isNull(3)) null else row.text(3), row.text(4),
                if (row.isNull(5)) null else row.text(5), if (row.isNull(6)) null else row.text(6), if (row.isNull(7)) null else row.text(7), row.text(8),
            )
        }
    }

    // ---- Template shares (A26) ----

    /** Records a template share of [typeIds] in [workspaceId]; audited `template.shared`. */
    suspend fun createTemplateShare(workspaceId: String, orgId: OrgId?, typeIds: List<String>, audience: String, actor: Actor.Person): TemplateShare {
        val now = clock.now()
        val share = TemplateShare(newUuidV7(), workspaceId, typeIds, audience, actor.userId, now)
        database.transaction {
            execute(
                "INSERT INTO template_shares(id, workspace_id, type_ids_json, audience, created_by, created_at) VALUES (?, ?, ?, ?, ?, ?)",
                share.id, workspaceId, typeIdsJson.encodeToString(ListSerializer(String.serializer()), typeIds), audience, actor.userId.value, now.millis(),
            )
            audit(actor, "template.shared", now, "template", share.id, detail = mapOf("types" to typeIds.size.toString(), "audience" to audience), orgId = orgId?.value, workspaceId = workspaceId)
        }
        return share
    }

    /** The active template share [shareId] of a live workspace, or null. */
    suspend fun templateShare(shareId: String): TemplateShare? = database.transaction {
        queryOne(
            """$SELECT_SHARE JOIN workspaces ON workspaces.id = template_shares.workspace_id
               WHERE template_shares.id = ? AND template_shares.revoked_at IS NULL AND workspaces.deleted_at IS NULL""",
            shareId, readRow = ::readShare,
        )
    }

    /** The active template shares of [workspaceId], newest first. */
    suspend fun templateShares(workspaceId: String): List<TemplateShare> = database.transaction {
        query("$SELECT_SHARE WHERE workspace_id = ? AND revoked_at IS NULL ORDER BY created_at DESC", workspaceId, readRow = ::readShare)
    }

    /** Revokes [shareId] of [workspaceId]; false if it isn't an active share of it. Audited `template.revoked`. */
    suspend fun revokeTemplateShare(workspaceId: String, shareId: String, orgId: OrgId?, actor: Actor): Boolean {
        val now = clock.now()
        return database.transaction {
            val found = count("SELECT COUNT(*) FROM template_shares WHERE id = ? AND workspace_id = ? AND revoked_at IS NULL", shareId, workspaceId) > 0
            if (found) {
                execute("UPDATE template_shares SET revoked_at = ? WHERE id = ?", now.millis(), shareId)
                audit(actor, "template.revoked", now, "template", shareId, orgId = orgId?.value, workspaceId = workspaceId)
            }
            found
        }
    }

    // ---- Rows ----

    private fun AccountsSql.organizationRow(orgId: OrgId): Organization? =
        queryOne("$SELECT_ORGANIZATION WHERE id = ? AND deleted_at IS NULL", orgId.value, readRow = ::readOrganization)

    private fun readOrganization(row: io.hiki.core.sql.SqlRow): Organization = Organization(
        OrgId(row.text(0)), row.text(1), instantOf(row.long(2)),
        runCatching { settingsJson.decodeFromString(OrgSettingsBody.serializer(), row.text(3)) }.getOrDefault(OrgSettingsBody()),
    )

    private fun readShare(row: io.hiki.core.sql.SqlRow): TemplateShare = TemplateShare(
        row.text(0), row.text(1),
        runCatching { typeIdsJson.decodeFromString(ListSerializer(String.serializer()), row.text(2)) }.getOrDefault(emptyList()),
        row.text(3), UserId(row.text(4)), instantOf(row.long(5)),
    )

    private fun actorUser(actor: Actor): String? = (actor as? Actor.Person)?.userId?.value

    companion object {
        private val USER_COLUMNS_OF_USERS: String = USER_COLUMNS.split(", ").joinToString(", ") { "users.$it" }
        private const val SELECT_ORGANIZATION = "SELECT id, name, created_at, settings_json FROM organizations"
        private const val SELECT_SHARE =
            "SELECT template_shares.id, template_shares.workspace_id, template_shares.type_ids_json, template_shares.audience, template_shares.created_by, template_shares.created_at FROM template_shares"
        internal val settingsJson = Json { ignoreUnknownKeys = true; encodeDefaults = true }
        private val typeIdsJson = Json
    }
}

/** The id of the server's organization (item 14): the oldest live one; only development data has more than one. */
internal fun AccountsSql.serverOrganizationIdOrNull(): OrgId? =
    queryOne("SELECT id FROM organizations WHERE deleted_at IS NULL ORDER BY created_at, id LIMIT 1") { OrgId(it.text(0)) }

/**
 * Creates the server's organization named [name] in the caller's transaction: [owner] (setup step 2, M9.7), else the
 * active people holding the server role (a server set up before M9.7) become its Owners, every other person's account
 * (not deleted) a Member; the admin account never joins. Audited `org.created` by the system.
 */
internal fun AccountsSql.createServerOrganization(name: String, now: Instant, owner: UserId? = null): OrgId {
    val orgId = OrgId(newUuidV7())
    execute(
        "INSERT INTO organizations(id, name, created_at, settings_json) VALUES (?, ?, ?, ?)",
        orgId.value, name, now.millis(), OrgDirectory.settingsJson.encodeToString(OrgSettingsBody.serializer(), OrgSettingsBody()),
    )
    // M9.7: people's accounts only; the admin account is never a member.
    val accounts = query("SELECT id, server_role, status FROM users WHERE status != 'Deleted' AND kind = 'person'") { row ->
        val userId = UserId(row.text(0))
        val isOwner = if (owner != null) userId == owner else row.text(1) == ServerRole.Admin.name && row.text(2) == UserStatus.Active.name
        userId to if (isOwner) OrgRole.Owner else OrgRole.Member
    }
    for ((userId, role) in accounts) {
        execute(
            "INSERT INTO org_members(org_id, user_id, role, added_by, added_at) VALUES (?, ?, ?, NULL, ?)",
            orgId.value, userId.value, role.wireName, now.millis(),
        )
    }
    audit(Actor.System, "org.created", now, "org", orgId.value, detail = mapOf("members" to accounts.size.toString()), orgId = orgId.value)
    return orgId
}

/**
 * Every account that joins the server is a member of its organization (item 14): [user], just inserted, becomes a
 * Member in the caller's transaction. On a server without an organization yet, the first server admin's account (setup)
 * creates it with them as its Owner, named after the server name setting, else [fallbackName] (the host). Accounts that
 * are created before any admin exists wait for that (the organization takes every account in when it is created).
 */
internal fun AccountsSql.joinServerOrganization(user: User, now: Instant, fallbackName: String) {
    // M9.7: the admin account has no organization membership.
    if (user.isAdminAccount) return
    val orgId = serverOrganizationIdOrNull()
    if (orgId == null) {
        if (user.serverRole == ServerRole.Admin && user.status == UserStatus.Active) {
            createServerOrganization(setting(AccountAdmin.SERVER_NAME) ?: fallbackName, now)
        }
        return
    }
    execute(
        "INSERT OR IGNORE INTO org_members(org_id, user_id, role, added_by, added_at) VALUES (?, ?, ?, NULL, ?)",
        orgId.value, user.id.value, OrgRole.Member.wireName, now.millis(),
    )
}

/**
 * M9.7 setup step 2 (ui-admin-merged.md §5): [user], the first person's own account, becomes the Owner of the server's
 * organization, which is created now if the server has none (named after the server name setting, else
 * [fallbackName]). Audited `org.created` or `org.roleChanged`/`org.memberAdded`.
 */
internal fun AccountsSql.becomeServerOrganizationOwner(user: User, now: Instant, fallbackName: String): OrgId {
    val existing = serverOrganizationIdOrNull()
        ?: return createServerOrganization(setting(AccountAdmin.SERVER_NAME) ?: fallbackName, now, owner = user.id)
    val before = queryOne("SELECT role FROM org_members WHERE org_id = ? AND user_id = ?", existing.value, user.id.value) { it.text(0) }
    if (before == null) {
        execute(
            "INSERT INTO org_members(org_id, user_id, role, added_by, added_at) VALUES (?, ?, ?, NULL, ?)",
            existing.value, user.id.value, OrgRole.Owner.wireName, now.millis(),
        )
        audit(Actor.System, "org.memberAdded", now, "user", user.id.value, detail = mapOf("role" to OrgRole.Owner.wireName), orgId = existing.value)
    } else if (before != OrgRole.Owner.wireName) {
        execute("UPDATE org_members SET role = ? WHERE org_id = ? AND user_id = ?", OrgRole.Owner.wireName, existing.value, user.id.value)
        audit(Actor.System, "org.roleChanged", now, "user", user.id.value, detail = mapOf("from" to before, "to" to OrgRole.Owner.wireName), orgId = existing.value)
    }
    return existing
}

/** The active Owners of [orgId] (M9.7's last-Owner rule counts these: a disabled Owner manages nothing). */
internal fun AccountsSql.activeOwnersOf(orgId: OrgId): Set<UserId> = query(
    """SELECT org_members.user_id FROM org_members JOIN users ON users.id = org_members.user_id
       WHERE org_members.org_id = ? AND org_members.role = ? AND users.status = 'Active'
       AND org_members.user_id NOT IN (SELECT user_id FROM org_blocks WHERE org_id = ?)""",
    orgId.value, OrgRole.Owner.wireName, orgId.value,
) { UserId(it.text(0)) }.toSet()

/**
 * True if [userId] is the only active Owner of the server's organization (M9.7, accounts.md item 19): removing,
 * demoting, disabling, deleting or blocking them would leave it without an Owner, so it is refused ("Make someone else
 * Owner first").
 */
internal fun AccountsSql.isLastServerOwner(userId: UserId): Boolean {
    val orgId = serverOrganizationIdOrNull() ?: return false
    val owners = activeOwnersOf(orgId)
    return userId in owners && owners.size <= 1
}
