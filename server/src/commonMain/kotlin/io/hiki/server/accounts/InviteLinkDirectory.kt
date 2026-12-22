package io.hiki.server.accounts

import io.hiki.core.access.GroupId
import io.hiki.core.access.GroupScope
import io.hiki.core.access.OrgId
import io.hiki.core.access.OrgRole
import io.hiki.core.access.UserId
import io.hiki.core.accounts.GroupMemberSources
import io.hiki.core.accounts.InviteLinkLimits
import io.hiki.core.accounts.InviteLinkStatuses
import io.hiki.core.model.newUuidV7
import io.hiki.core.sql.SqlRow
import io.hiki.server.crypto.XChaCha20Poly1305
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Instant

/**
 * What an invite link gives (§7a GR6), as stored in `invite_links.payload_json`. Workspace links: [role] (null: "No
 * role"; always null in a personal workspace, M9.2), [groups] of the workspace, [alsoJoinOrg], [mayAddAgents] (M9.3).
 * Organization links: [orgRole] (`member` or `admin`), [groups] of the
 * organization, [workspaces] with their roles.
 */
@Serializable
data class InvitePayloadOfLink(
    val role: String? = null,
    val orgRole: String? = null,
    val groups: List<String> = emptyList(),
    val workspaces: List<InviteWorkspacePart> = emptyList(),
    val alsoJoinOrg: Boolean = false,
    /** The expiry option chosen (`1d`, `7d`, `30d`, `date`; `InviteLinkLifetimes`), for the link's page; null if not given. */
    val lifetime: String? = null,
    /** Workspace links of a shared workspace (M9.3): people who join also get "May add agents" there. */
    val mayAddAgents: Boolean = false,
    /**
     * Workspace links (Member | Guest, 2026-12-01): `member` or `guest` (`InviteLinkAccounts`). **Stored links without
     * it** (made before) keep today's behaviour: the workspace, plus the organization when [alsoJoinOrg]; they read as
     * `member`. A `guest` link's new accounts are guest accounts (no personal workspace, invited by the link's creator,
     * so each counts against the creator's guests per member), removed [removeAfterDays] after joining.
     */
    val account: String? = null,
    val removeAfterDays: Int? = null,
) {
    /** True for a Guest link (its new accounts are guest accounts). */
    val makesGuests: Boolean get() = account == io.hiki.core.accounts.InviteLinkAccounts.GUEST
}

/** One workspace an organization link adds people to. */
@Serializable
data class InviteWorkspacePart(val workspaceId: String, val role: String)

/** One `invite_links` row. */
data class StoredInviteLink(
    val id: String,
    val scope: GroupScope,
    val payload: InvitePayloadOfLink,
    val maxUses: Int,
    val useCount: Int,
    val allowNewAccounts: Boolean,
    val expiresAt: Instant,
    val createdBy: UserId,
    val createdAt: Instant,
    val revokedAt: Instant?,
) {
    /** [InviteLinkStatuses]: revoked first, then used up, then expired. */
    fun statusAt(now: Instant): String = when {
        revokedAt != null -> InviteLinkStatuses.REVOKED
        useCount >= maxUses -> InviteLinkStatuses.USED_UP
        expiresAt <= now -> InviteLinkStatuses.EXPIRED
        else -> InviteLinkStatuses.ACTIVE
    }
}

/** One `invite_link_uses` row: who joined and whether the join is done ([state] `reserved`, `applied`). */
data class InviteLinkUse(val linkId: String, val userId: UserId, val usedAt: Instant, val newAccount: Boolean, val state: String)

/**
 * What a use writes into `accounts.db` in the same transaction as the counter (GR6 step 3), decided by the caller from
 * the link's payload and its creator's rights now: the organization role (never lowering one: [orgRole] is set only when
 * it raises the user's role), the groups to join (`source = invite`), and the workspaces the user joins on their own act
 * (`user_seen`, so they are never "New", G-GR4).
 */
data class InviteAccountsParts(val orgId: OrgId?, val orgRole: OrgRole?, val groups: List<GroupId>, val seenWorkspaces: List<String>)

/**
 * `accounts.db`'s invite links (§7a GR6): `invite_links` and `invite_link_uses`. Tokens are random 256-bit strings; the
 * database keeps their SHA-256 for lookup and the token sealed under the server key (as share links, G-SH1) so the
 * scope's admins can copy the address again. Every change is audited (`inviteLink.created`, `.changed`, `.reset`,
 * `.revoked`, `.used`), with ids only; the token is never in an event or a log line.
 */
class InviteLinkDirectory internal constructor(private val accounts: Accounts) {
    private val database get() = accounts.database
    private val clock get() = accounts.clock
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    // ---- Tokens ----

    private fun seal(linkId: String, token: String): String =
        base64Url.encode(XChaCha20Poly1305.seal(accounts.keys.linkTokens, token.encodeToByteArray(), (SEAL_CONTEXT + linkId).encodeToByteArray()))

    private fun unseal(linkId: String, sealed: String): String? = runCatching {
        XChaCha20Poly1305.open(accounts.keys.linkTokens, base64Url.decode(sealed), (SEAL_CONTEXT + linkId).encodeToByteArray())?.decodeToString()
    }.getOrNull()

    /** The link [token] names (any state), or null. Shapes that can't be a token never touch the database. */
    suspend fun byToken(token: String): StoredInviteLink? {
        if (!isTokenShaped(token)) return null
        val hash = hashSecret(token)
        return database.transaction { queryOne("SELECT $COLUMNS FROM invite_links WHERE token_hash = ?", hash, readRow = ::readLink) }
    }

    /** The current token of [linkId] (null once revoked, or sealed under another server key). */
    suspend fun addressToken(linkId: String): String? {
        val sealed = database.transaction {
            queryOne("SELECT token_sealed FROM invite_links WHERE id = ? AND revoked_at IS NULL", linkId) { it.text(0) }
        } ?: return null
        return unseal(linkId, sealed)
    }

    // ---- Reading ----

    suspend fun link(linkId: String): StoredInviteLink? = database.transaction { queryOne("SELECT $COLUMNS FROM invite_links WHERE id = ?", linkId, readRow = ::readLink) }

    /** Every link of [scope] that isn't revoked, newest first. */
    suspend fun linksOf(scope: GroupScope): List<StoredInviteLink> = database.transaction {
        query("SELECT $COLUMNS FROM invite_links WHERE scope_kind = ? AND scope_id = ? AND revoked_at IS NULL ORDER BY created_at DESC", scope.kindName, scope.scopeId, readRow = ::readLink)
            .filterNotNull()
    }

    /** The links of [scope] that work now (not revoked, not used up, not expired). */
    private fun AccountsSql.activeCount(scope: GroupScope, now: Instant, except: String? = null): Long = count(
        """SELECT COUNT(*) FROM invite_links WHERE scope_kind = ? AND scope_id = ? AND revoked_at IS NULL AND expires_at > ?
           AND use_count < max_uses AND id != ?""",
        scope.kindName, scope.scopeId, now.millis(), except ?: "",
    )

    suspend fun activeCount(scope: GroupScope): Long = database.transaction { activeCount(scope, clock.now()) }

    /** Who used [linkId], first use first. */
    suspend fun usesOf(linkId: String): List<InviteLinkUse> = database.transaction {
        query("SELECT link_id, user_id, used_at, new_account, state FROM invite_link_uses WHERE link_id = ? ORDER BY used_at", linkId, readRow = ::readUse)
    }

    /** Every use still `reserved` (a crash between the `accounts.db` and the workspace parts): the startup check re-applies them. */
    suspend fun reservedUses(): List<InviteLinkUse> = database.transaction {
        query("SELECT link_id, user_id, used_at, new_account, state FROM invite_link_uses WHERE state = 'reserved' ORDER BY used_at", readRow = ::readUse)
    }

    // ---- Creating and changing ----

    /** The answer of [create]. */
    sealed interface CreateResult {
        data class Done(val link: StoredInviteLink, val token: String) : CreateResult
        data object TooMany : CreateResult
    }

    /** Creates a link of [scope]; at most [InviteLinkLimits.MAX_ACTIVE_PER_SCOPE] active per scope. Audited `inviteLink.created`. */
    suspend fun create(
        scope: GroupScope,
        payload: InvitePayloadOfLink,
        maxUses: Int,
        expiresAt: Instant,
        allowNewAccounts: Boolean,
        actor: Actor.Person,
        orgId: OrgId?,
    ): CreateResult {
        val now = clock.now()
        val linkId = newUuidV7()
        val token = newSecret()
        return database.transaction {
            if (activeCount(scope, now) >= InviteLinkLimits.MAX_ACTIVE_PER_SCOPE) return@transaction CreateResult.TooMany
            execute(
                """INSERT INTO invite_links(id, scope_kind, scope_id, token_hash, token_sealed, payload_json, max_uses, use_count,
                   allow_new_accounts, expires_at, created_by, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, 0, ?, ?, ?, ?)""",
                linkId, scope.kindName, scope.scopeId, hashSecret(token), seal(linkId, token), json.encodeToString(InvitePayloadOfLink.serializer(), payload),
                maxUses, allowNewAccounts, expiresAt.millis(), actor.userId.value, now.millis(),
            )
            audit(
                actor, "inviteLink.created", now, "inviteLink", linkId, orgId = orgId?.value, workspaceId = workspaceOf(scope),
                detail = mapOf("scope" to scope.kindName, "maxUses" to maxUses.toString(), "groups" to payload.groups.size.toString(), "newAccounts" to allowNewAccounts.toString()),
            )
            CreateResult.Done(queryOne("SELECT $COLUMNS FROM invite_links WHERE id = ?", linkId, readRow = ::readLink)!!, token)
        }
    }

    /**
     * Changes [linkId]'s limits (null leaves one). Raising either reopens a used-up or expired link; reopening counts
     * against the 20 active links ([TooMany]). Audited `inviteLink.changed` with the fields' names.
     */
    suspend fun updateLimits(linkId: String, maxUses: Int?, expiresAt: Instant?, actor: Actor.Person, orgId: OrgId?, lifetime: String? = null): UpdateResult {
        val now = clock.now()
        return database.transaction {
            val before = queryOne("SELECT $COLUMNS FROM invite_links WHERE id = ? AND revoked_at IS NULL", linkId, readRow = ::readLink) ?: return@transaction UpdateResult.NotFound
            val after = before.copy(maxUses = maxUses ?: before.maxUses, expiresAt = expiresAt ?: before.expiresAt)
            val reopens = before.statusAt(now) != InviteLinkStatuses.ACTIVE && after.statusAt(now) == InviteLinkStatuses.ACTIVE
            if (reopens && activeCount(before.scope, now, except = linkId) >= InviteLinkLimits.MAX_ACTIVE_PER_SCOPE) return@transaction UpdateResult.TooMany
            val changed = ArrayList<String>()
            if (after.maxUses != before.maxUses) {
                execute("UPDATE invite_links SET max_uses = ? WHERE id = ?", after.maxUses, linkId)
                changed += "maxUses"
            }
            if (after.expiresAt != before.expiresAt) {
                execute("UPDATE invite_links SET expires_at = ? WHERE id = ?", after.expiresAt.millis(), linkId)
                changed += "expiry"
            }
            if (lifetime != null && lifetime != before.payload.lifetime) {
                execute("UPDATE invite_links SET payload_json = ? WHERE id = ?", json.encodeToString(InvitePayloadOfLink.serializer(), before.payload.copy(lifetime = lifetime)), linkId)
            }
            if (changed.isNotEmpty()) {
                audit(actor, "inviteLink.changed", now, "inviteLink", linkId, orgId = orgId?.value, workspaceId = workspaceOf(before.scope), detail = mapOf("fields" to changed.joinToString(",")))
            }
            UpdateResult.Done(queryOne("SELECT $COLUMNS FROM invite_links WHERE id = ?", linkId, readRow = ::readLink)!!)
        }
    }

    /** The answer of [updateLimits] and [restore]. */
    sealed interface UpdateResult {
        data class Done(val link: StoredInviteLink) : UpdateResult
        data object NotFound : UpdateResult
        data object TooMany : UpdateResult
    }

    /** Reset: a new token for the same link; the count and who joined stay (GR6). Audited `inviteLink.reset`. */
    suspend fun reset(linkId: String, actor: Actor.Person, orgId: OrgId?): String? {
        val token = newSecret()
        val now = clock.now()
        return database.transaction {
            val scope = queryOne("SELECT $COLUMNS FROM invite_links WHERE id = ? AND revoked_at IS NULL", linkId, readRow = ::readLink)?.scope ?: return@transaction null
            execute("UPDATE invite_links SET token_hash = ?, token_sealed = ? WHERE id = ?", hashSecret(token), seal(linkId, token), linkId)
            audit(actor, "inviteLink.reset", now, "inviteLink", linkId, orgId = orgId?.value, workspaceId = workspaceOf(scope))
            token
        }
    }

    /** Revoke: no new uses from now on; people who joined stay. Audited `inviteLink.revoked`. False if it was revoked already. */
    suspend fun revoke(linkId: String, actor: Actor.Person, orgId: OrgId?): Boolean {
        val now = clock.now()
        return database.transaction {
            val scope = queryOne("SELECT $COLUMNS FROM invite_links WHERE id = ? AND revoked_at IS NULL", linkId, readRow = ::readLink)?.scope ?: return@transaction false
            execute("UPDATE invite_links SET revoked_at = ?, revoked_by = ? WHERE id = ?", now.millis(), actor.userId.value, linkId)
            audit(actor, "inviteLink.revoked", now, "inviteLink", linkId, orgId = orgId?.value, workspaceId = workspaceOf(scope))
            true
        }
    }

    /** Undo of [revoke] (the snackbar's Undo): the same token works again. Audited `inviteLink.restored`. */
    suspend fun restore(linkId: String, actor: Actor.Person, orgId: OrgId?): UpdateResult {
        val now = clock.now()
        return database.transaction {
            val link = queryOne("SELECT $COLUMNS FROM invite_links WHERE id = ? AND revoked_at IS NOT NULL", linkId, readRow = ::readLink) ?: return@transaction UpdateResult.NotFound
            if (link.copy(revokedAt = null).statusAt(now) == InviteLinkStatuses.ACTIVE && activeCount(link.scope, now) >= InviteLinkLimits.MAX_ACTIVE_PER_SCOPE) {
                return@transaction UpdateResult.TooMany
            }
            execute("UPDATE invite_links SET revoked_at = NULL, revoked_by = NULL WHERE id = ?", linkId)
            audit(actor, "inviteLink.restored", now, "inviteLink", linkId, orgId = orgId?.value, workspaceId = workspaceOf(link.scope))
            UpdateResult.Done(link.copy(revokedAt = null))
        }
    }

    // ---- Using a link (GR6, race-safe) ----

    /** The answer of [reserveUse]. */
    sealed interface UseResult {
        /** One use is spent and the `accounts.db` parts are written; the row is `reserved` until [markApplied]. */
        data object Reserved : UseResult

        /** This user already joined through this link (the primary key): no use is spent. */
        data object AlreadyJoined : UseResult

        /** Revoked, expired or used up: nothing was written. */
        data object NoLongerWorks : UseResult
    }

    /**
     * GR6's use in one `accounts.db` transaction: (1) `INSERT … 'reserved'` (a second use by the same user is a no-op:
     * [UseResult.AlreadyJoined]); (2) `UPDATE … SET use_count = use_count + 1 WHERE … AND use_count < max_uses`, the only
     * counter (SQLite serializes writers, so concurrent uses can't overrun it); no row changed → the reservation goes
     * again and [UseResult.NoLongerWorks]; (3) the `accounts.db` [parts]. Blocked users never get here (the caller
     * refuses them first, so no use is spent). [countUse] false: (2) was already done, in the transaction that created
     * the account ([Enrolment.signUpThroughInviteLink], security review L2).
     */
    suspend fun reserveUse(link: StoredInviteLink, userId: UserId, newAccount: Boolean, parts: InviteAccountsParts, actor: Actor, countUse: Boolean = true): UseResult {
        val now = clock.now()
        val result = database.transaction {
            val inserted = update(
                "INSERT OR IGNORE INTO invite_link_uses(link_id, user_id, used_at, new_account, state) VALUES (?, ?, ?, ?, 'reserved')",
                link.id, userId.value, now.millis(), newAccount,
            )
            if (inserted == 0L) return@transaction UseResult.AlreadyJoined
            if (countUse && !spendUse(link.id, now)) {
                execute("DELETE FROM invite_link_uses WHERE link_id = ? AND user_id = ?", link.id, userId.value)
                return@transaction UseResult.NoLongerWorks
            }
            writeAccountsParts(link, userId, parts, actor, now)
            audit(
                actor, "inviteLink.used", now, "inviteLink", link.id, orgId = parts.orgId?.value, workspaceId = workspaceOf(link.scope),
                detail = mapOf("userId" to userId.value, "newAccount" to newAccount.toString()),
            )
            UseResult.Reserved
        }
        if (result == UseResult.Reserved) {
            accounts.organizations.reloadRoster()
            accounts.groups.reload()
        }
        return result
    }

    /** GR6's counter, the only one: one use of [linkId] if it still works (SQLite serializes writers, no overrun). */
    internal fun AccountsSql.spendUse(linkId: String, now: Instant): Boolean = update(
        "UPDATE invite_links SET use_count = use_count + 1 WHERE id = ? AND revoked_at IS NULL AND expires_at > ? AND use_count < max_uses",
        linkId, now.millis(),
    ) > 0L

    private fun AccountsSql.writeAccountsParts(link: StoredInviteLink, userId: UserId, parts: InviteAccountsParts, actor: Actor, now: Instant) {
        val orgId = parts.orgId
        if (orgId != null && parts.orgRole != null) {
            val before = queryOne("SELECT role FROM org_members WHERE org_id = ? AND user_id = ?", orgId.value, userId.value) { it.text(0) }
            if (before == null) {
                execute(
                    "INSERT INTO org_members(org_id, user_id, role, added_by, added_at) VALUES (?, ?, ?, ?, ?)",
                    orgId.value, userId.value, parts.orgRole.wireName, link.createdBy.value, now.millis(),
                )
                audit(actor, "org.memberAdded", now, "user", userId.value, detail = mapOf("role" to parts.orgRole.wireName, "via" to "inviteLink"), orgId = orgId.value)
            } else if (raises(OrgRole.ofWire(before), parts.orgRole)) {
                execute("UPDATE org_members SET role = ? WHERE org_id = ? AND user_id = ?", parts.orgRole.wireName, orgId.value, userId.value)
                audit(actor, "org.roleChanged", now, "user", userId.value, detail = mapOf("from" to before, "to" to parts.orgRole.wireName, "via" to "inviteLink"), orgId = orgId.value)
            }
        }
        for (groupId in parts.groups) {
            val added = update(
                "INSERT OR IGNORE INTO group_members(group_id, user_id, source, source_id, added_by, added_at) SELECT ?, ?, ?, ?, ?, ? WHERE EXISTS (SELECT 1 FROM groups WHERE id = ?)",
                groupId.value, userId.value, GroupMemberSources.INVITE, link.id, link.createdBy.value, now.millis(), groupId.value,
            )
            if (added > 0) {
                audit(actor, "group.memberAdded", now, "user", userId.value, detail = mapOf("group" to groupId.value, "source" to GroupMemberSources.INVITE), orgId = orgId?.value, workspaceId = workspaceOf(link.scope))
            }
        }
        for (workspaceId in parts.seenWorkspaces) {
            execute("INSERT OR IGNORE INTO user_seen(user_id, kind, workspace_id, page_id, seen_at) VALUES (?, 'workspace', ?, '', ?)", userId.value, workspaceId, now.millis())
        }
    }

    /** True if [after] is a higher organization role than [before] (a Guest or no role is the lowest; Owner the highest). */
    private fun raises(before: OrgRole?, after: OrgRole): Boolean = before == null || after.ordinal < before.ordinal

    /** The use's workspace parts are done (or dropped and audited): the row becomes `applied`. */
    suspend fun markApplied(linkId: String, userId: UserId, droppedParts: List<String>) {
        database.transaction {
            execute(
                "UPDATE invite_link_uses SET state = ?, applied_json = ? WHERE link_id = ? AND user_id = ?",
                if (droppedParts.isEmpty()) "applied" else "partDropped", if (droppedParts.isEmpty()) null else droppedParts.joinToString(","), linkId, userId.value,
            )
        }
    }

    /** "Who joined" → Remove: the groups this link added [userId] to (the use itself isn't given back). */
    suspend fun groupsAddedBy(linkId: String, userId: UserId): List<GroupId> = database.transaction {
        query("SELECT group_id FROM group_members WHERE user_id = ? AND source = ? AND source_id = ?", userId.value, GroupMemberSources.INVITE, linkId) { GroupId(it.text(0)) }
    }

    // ---- Rows ----

    private fun readLink(row: SqlRow): StoredInviteLink? {
        val scope = GroupScope.of(row.text(1), row.text(2)) ?: return null
        val payload = runCatching { json.decodeFromString(InvitePayloadOfLink.serializer(), row.text(3)) }.getOrNull() ?: return null
        return StoredInviteLink(
            id = row.text(0), scope = scope, payload = payload, maxUses = row.long(4).toInt(), useCount = row.long(5).toInt(),
            allowNewAccounts = row.long(6) != 0L, expiresAt = instantOf(row.long(7)), createdBy = UserId(row.text(8)),
            createdAt = instantOf(row.long(9)), revokedAt = row.longOrNull(10)?.let(::instantOf),
        )
    }

    private fun readUse(row: SqlRow): InviteLinkUse =
        InviteLinkUse(row.text(0), UserId(row.text(1)), instantOf(row.long(2)), row.long(3) != 0L, row.text(4))

    private fun workspaceOf(scope: GroupScope): String? = (scope as? GroupScope.Workspace)?.workspaceId

    companion object {
        private const val COLUMNS =
            "id, scope_kind, scope_id, payload_json, max_uses, use_count, allow_new_accounts, expires_at, created_by, created_at, revoked_at"

        /** Associated data of the sealed token, so an invite link's seal never opens as a share link's (same key). */
        private const val SEAL_CONTEXT = "invite-link:"

        /** The shape of a token ([newSecret]: 43 base64url characters). */
        fun isTokenShaped(token: String): Boolean = token.length == TOKEN_LENGTH && token.all { it.isLetterOrDigit() || it == '-' || it == '_' }

        const val TOKEN_LENGTH: Int = 43
    }
}
