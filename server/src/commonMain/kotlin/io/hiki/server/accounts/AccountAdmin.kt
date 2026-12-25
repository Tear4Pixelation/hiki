package io.hiki.server.accounts

import io.hiki.core.notifications.NotificationKeys
import io.hiki.core.notifications.NotificationKind
import io.hiki.server.notifications.accountEvent
import io.hiki.core.access.UserId
import kotlinx.serialization.json.Json
import kotlin.time.Duration
import kotlin.time.Instant

/** The admin panel's user filter chips (ui-admin.md "Users"). */
enum class UserFilter { All, Admins, NoTwoFactor, Disabled, Pending, Guests }

/**
 * One row of `/admin/users` (A31, ui-admin.md; accounts.md "UI-facing API": `AccountSummary`). Counts only; no titles.
 */
data class AccountSummary(
    val user: User,
    val twoFactor: Boolean,
    /** Live sessions. */
    val sessions: Int,
    /** Workspaces in `workspace_index` (member or guest); the per-workspace reach comes with M8.8's `adminReachOf`. */
    val workspaces: Int,
    val organizations: Int,
    /** The server-admin switch is disabled for the last active admin (A31). */
    val isLastAdmin: Boolean,
    /**
     * M9.7: the only active Owner of the server's organization. Disable, Delete and Remove Owner are disabled for it
     * ("Make someone else Owner first", [AuthRefusal.LastOwner]).
     */
    val isLastOwner: Boolean = false,
)

/** `/admin/users/{id}` (ui-admin.md "User detail"). */
data class AccountDetail(
    val summary: AccountSummary,
    val recoveryCodesLeft: Int,
    /** False for an account created by an admin whose setup link hasn't been used yet (it can't sign in). */
    val hasPassword: Boolean,
    val sessions: List<SessionSummary>,
)

/** One open invite (ui-admin.md "Invites & sign-up"): fixed username or any, what it joins, who made it, expiry. */
data class InviteSummary(
    val id: String,
    val fixedUsername: String?,
    val payload: InvitePayload,
    val createdBy: User?,
    val createdAt: Instant,
    val expiresAt: Instant?,
)

/** Open sign-up (A5): [open] off by default; [approval] makes new accounts wait for an admin (proposed (12)). */
data class SignupSettings(val open: Boolean, val approval: Boolean)

/** Who must use 2FA (A2): stored now, enforced later; the panel tags it "Later". */
enum class TwoFactorRequirement { Nobody, Admins, Everyone }

/** The identity part of `/admin/settings` and setup step 3 (ui-login.md §1). */
data class IdentitySettings(
    /** Shown on sign-in pages, in authenticator apps and in `/health`. */
    val serverName: String,
    val signup: SignupSettings,
    /** A5: organization and workspace admins may invite new users (default on). */
    val adminsMayInvite: Boolean,
    val requireTwoFactor: TwoFactorRequirement,
    /** A33: daily backups (default on). Stored here; M8.8 runs them. */
    val dailyBackups: Boolean,
    /** People's minimum password length (2026-12-01); the admin account's is [PasswordPolicy.minLengthFor]. */
    val passwordMinLength: Int = PasswordPolicy.DEFAULT_MIN_LENGTH,
)

/** An admin action's outcome. */
sealed interface AdminResult<out Value> {
    data class Done<Value>(val value: Value) : AdminResult<Value>

    /** [AuthRefusal.LastAdmin], [AuthRefusal.NotYourself], [AuthRefusal.NotFound], or field refusals for account creation. */
    data class Failed(val refusals: FieldRefusals) : AdminResult<Nothing> {
        constructor(refusal: AuthRefusal) : this(FieldRefusals(mapOf("form" to refusal)))
    }
}

/**
 * The user, session, invite and setting queries and actions of the server admin panel (A31, ui-admin.md: People and
 * Security areas) and of the server CLI (A6). Every action writes an audit event (A34) in its transaction.
 *
 * **Re-authentication** for the dangerous actions (make or remove an admin, reset 2FA, create a reset link, delete a
 * user, change the 2FA requirement or open sign-up) is the route's job: it checks [SessionService.hasRecentAuth] and
 * sends the browser to `/reauth?next=…` first (A31 (55)). The CLI is trusted (it runs on the data directory).
 *
 * **The last active server admin** can't be demoted, disabled or deleted ([AuthRefusal.LastAdmin]); nobody can disable
 * or delete their own account here ([AuthRefusal.NotYourself]).
 *
 * **M9.7 (accounts.md item 19):** the admin account is the server's administrator: it can't be demoted, disabled or
 * deleted ([AuthRefusal.LastAdmin]), and once it exists no person's account gets the server role
 * ([AuthRefusal.NotPossible]). The organization's last active Owner can't be disabled or deleted
 * ([AuthRefusal.LastOwner]). The server's name is its organization's, set by Owners: the admin account can't change it.
 */
class AccountAdmin internal constructor(private val accounts: Accounts) {
    private val database get() = accounts.database
    private val clock get() = accounts.clock
    private val json = Json { ignoreUnknownKeys = true }

    // ---- Users ----

    /** `/admin/users`: [filter] and a case-insensitive [search] over username and display name, newest first. */
    suspend fun listUsers(filter: UserFilter = UserFilter.All, search: String? = null): List<AccountSummary> = database.transaction {
        val condition = when (filter) {
            UserFilter.All -> "status != 'Deleted'"
            UserFilter.Admins -> "server_role = 'Admin' AND status != 'Deleted'"
            UserFilter.NoTwoFactor -> "status = 'Active' AND id NOT IN (SELECT user_id FROM credentials WHERE kind = 'totp')"
            UserFilter.Disabled -> "status = 'Disabled'"
            UserFilter.Pending -> "status = 'Pending'"
            // guest-accounts.md §7: the Guests chip lists guest accounts (organization guests are the People page's).
            UserFilter.Guests -> "account_type = 'guest' AND status != 'Deleted'"
        }
        val pattern = search?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }?.let { "%" + it.replace("%", "").replace("_", "") + "%" }
        val users = if (pattern == null) {
            query("SELECT $USER_COLUMNS FROM users WHERE $condition ORDER BY created_at DESC") { readUser(it) }
        } else {
            query(
                "SELECT $USER_COLUMNS FROM users WHERE $condition AND (username LIKE ? OR lower(display_name) LIKE ?) ORDER BY created_at DESC",
                pattern, pattern,
            ) { readUser(it) }
        }
        val admins = activeAdminCount()
        users.map { summaryOf(it, admins) }
    }

    private fun AccountsSql.summaryOf(user: User, activeAdmins: Long): AccountSummary {
        val now = clock.now().millis()
        return AccountSummary(
            user = user,
            twoFactor = hasTotp(user.id),
            sessions = count(
                "SELECT COUNT(*) FROM sessions WHERE user_id = ? AND revoked_at IS NULL AND expires_at > ? AND idle_expires_at > ?",
                user.id.value, now, now,
            ).toInt(),
            workspaces = count("SELECT COUNT(*) FROM workspace_index WHERE user_id = ?", user.id.value).toInt(),
            organizations = count("SELECT COUNT(*) FROM org_members WHERE user_id = ?", user.id.value).toInt(),
            isLastAdmin = user.serverRole == ServerRole.Admin && user.status == UserStatus.Active && activeAdmins <= 1,
            isLastOwner = isLastServerOwner(user.id),
        )
    }

    /** `/admin/users/{id}`, or null for an unknown or deleted id. */
    suspend fun userDetail(userId: UserId): AccountDetail? {
        val detail = database.transaction {
            val user = userById(userId)?.takeIf { it.status != UserStatus.Deleted } ?: return@transaction null
            val status = with(accounts.twoFactor) { statusIn(userId) }
            Triple(summaryOf(user, activeAdminCount()), status.recoveryCodesLeft, passwordHashOf(userId) != null)
        } ?: return null
        val sessions = accounts.sessions.listFor(userId, currentSessionId = null)
        return AccountDetail(detail.first, detail.second, detail.third, sessions)
    }

    /** Admins without 2FA: the Overview warning (A2: a warning, never a block). */
    suspend fun adminsWithoutTwoFactor(): List<User> = listUsers(UserFilter.NoTwoFactor).map { it.user }.filter { it.serverRole == ServerRole.Admin }

    /**
     * "Create account" (A5): an account with no password and a setup link (`/setup/…`, valid until used) to hand over out
     * of band. [role] Admin makes a server admin (a dangerous action: re-auth first).
     */
    suspend fun createAccount(username: String, displayName: String, role: ServerRole, actor: Actor): AdminResult<Pair<User, IssuedLink>> {
        val problems = LinkedHashMap<String, AuthRefusal>()
        val normalized = Usernames.normalize(username)
        if (normalized == null) problems["username"] = AuthRefusal.UsernameInvalid
        val name = DisplayNames.normalize(displayName)
        if (name == null) problems["displayName"] = AuthRefusal.DisplayNameInvalid
        if (problems.isNotEmpty()) return AdminResult.Failed(FieldRefusals(problems))
        val now = clock.now()
        val result = database.transaction {
            // M9.7: people's accounts never hold the server role once the admin account exists.
            if (role == ServerRole.Admin && adminAccountExists()) return@transaction AdminResult.Failed(AuthRefusal.NotPossible)
            if (usernameTaken(normalized!!)) return@transaction AdminResult.Failed(FieldRefusals(mapOf("username" to AuthRefusal.UsernameTaken)))
            val user = insertUser(normalized, name!!, role, UserStatus.Active, now)
            joinServerOrganization(user, now, accounts.config.serverName)
            val link = with(accounts.enrolment) { issueLink(OneTimeLinkKind.Setup, user.id, null, actor.userIdOrNull(), lifetime = AccountLimits.SETUP_LINK, now = now) }
            audit(actor, "account.created", now, "user", user.id.value, detail = mapOf("role" to role.name))
            AdminResult.Done(user to link)
        }
        accounts.organizations.reloadRoster()
        return result
    }

    /** Make or remove a server admin (re-auth first). The last active admin can't be demoted. */
    suspend fun setServerRole(userId: UserId, role: ServerRole, actor: Actor): AdminResult<User> {
        val now = clock.now()
        val result = database.transaction {
            val user = userById(userId)?.takeIf { it.status != UserStatus.Deleted } ?: return@transaction AdminResult.Failed(AuthRefusal.NotFound)
            if (user.serverRole == role) return@transaction AdminResult.Done(user)
            // M9.7: the admin account keeps the role; people get it only while the server has no admin account.
            if (user.isAdminAccount) return@transaction AdminResult.Failed(AuthRefusal.LastAdmin)
            if (role == ServerRole.Admin && adminAccountExists()) return@transaction AdminResult.Failed(AuthRefusal.NotPossible)
            if (role == ServerRole.User && isLastAdmin(user)) return@transaction AdminResult.Failed(AuthRefusal.LastAdmin)
            execute("UPDATE users SET server_role = ? WHERE id = ?", role.name, userId.value)
            audit(actor, "user.roleChanged", now, "user", userId.value, detail = mapOf("role" to role.name))
            AdminResult.Done(userById(userId)!!)
        }
        accounts.sessions.evictUser(userId)
        return result
    }

    /** "Display name → Change" on the user detail page (M8.8): 1–64 characters, audited as `user.renamed`. */
    suspend fun setDisplayName(userId: UserId, displayName: String, actor: Actor): AdminResult<User> {
        val name = DisplayNames.normalize(displayName) ?: return AdminResult.Failed(FieldRefusals(mapOf("displayName" to AuthRefusal.DisplayNameInvalid)))
        val now = clock.now()
        val result = database.transaction {
            val user = userById(userId)?.takeIf { it.status != UserStatus.Deleted } ?: return@transaction AdminResult.Failed(AuthRefusal.NotFound)
            if (user.displayName == name) return@transaction AdminResult.Done(user)
            execute("UPDATE users SET display_name = ? WHERE id = ?", name, userId.value)
            audit(actor, "user.renamed", now, "user", userId.value)
            AdminResult.Done(userById(userId)!!)
        }
        accounts.sessions.evictUser(userId)
        return result
    }

    private fun AccountsSql.isLastAdmin(user: User) =
        user.isAdminAccount || (user.serverRole == ServerRole.Admin && user.status == UserStatus.Active && activeAdminCount() <= 1)

    /** Disable (signs the account out everywhere) or enable an account. Not yourself, not the last admin. */
    suspend fun setDisabled(userId: UserId, disabled: Boolean, actor: Actor): AdminResult<User> {
        if (disabled && actor.userIdOrNull() == userId) return AdminResult.Failed(AuthRefusal.NotYourself)
        val now = clock.now()
        var revoked = emptyList<String>()
        val result = database.transaction {
            val user = userById(userId)?.takeIf { it.status == UserStatus.Active || it.status == UserStatus.Disabled }
                ?: return@transaction AdminResult.Failed(AuthRefusal.NotFound)
            if (disabled && isLastAdmin(user)) return@transaction AdminResult.Failed(AuthRefusal.LastAdmin)
            if (disabled && isLastServerOwner(user.id)) return@transaction AdminResult.Failed(AuthRefusal.LastOwner)
            val status = if (disabled) UserStatus.Disabled else UserStatus.Active
            if (user.status == status) return@transaction AdminResult.Done(user)
            execute("UPDATE users SET status = ? WHERE id = ?", status.name, userId.value)
            // guest-accounts.md Q2: enabling starts a guest account's 30 days without access afresh.
            if (!disabled) execute("UPDATE users SET no_access_since = NULL WHERE id = ?", userId.value)
            audit(actor, if (disabled) "user.disabled" else "user.enabled", now, "user", userId.value)
            if (disabled) revoked = with(accounts.sessions) { revokeAllInTransaction(userId, SessionEndReason.Disabled, actor, null, null, now) }
            // M9.8: a disabled owner's OAuth connections end (a connection is made again by consenting); since the guest
            // accounts decision of 2026-11-30 their agent keys end too, for every account (they no longer pause).
            if (disabled) with(accounts.oauth) { revokeConnectionsOfOwner(userId, actor, now) }
            if (disabled) with(accounts.agents) { revokeKeysOfOwner(userId, actor, now) }
            AdminResult.Done(userById(userId)!!)
        }
        accounts.sessions.evict(revoked.toSet())
        accounts.sessions.evictUser(userId)
        // M9.4: a disabled owner's agents stop at once; their keys are revoked above (new keys once enabled again).
        accounts.agents.afterOwnerChanged(userId)
        return result
    }

    /**
     * Removes a deleted account's page entries, type grants and workspace memberships in [workspaceIds] (guest-accounts.md
     * ★Q8, every account): set by the server's module (the identity code can't reach workspaces); a no-op in service
     * tests. Runs after the tombstone is written.
     */
    var onAccountDeleted: suspend (userId: UserId, workspaceIds: List<String>) -> Unit = { _, _ -> }

    /**
     * Delete an account (re-auth first): a tombstone keeps the id and the username reserved; credentials, sessions and
     * open links of the account go, and (★Q8) its page shares and workspace memberships everywhere. Not yourself, not
     * the last admin. Personal workspaces are handled by M8.8 (retention or transfer first, A31).
     *
     * [eraseName] (★Q11, "Also erase the name"): the display name becomes [ShownNames.ERASED_NAME]. [bySelf]: a guest
     * account deleting itself (★Q9, `DELETE /api/v1/account`; the route checked the re-auth); members can't
     * ([AuthRefusal.NotPossible]).
     */
    suspend fun deleteUser(userId: UserId, actor: Actor, eraseName: Boolean = false, bySelf: Boolean = false): AdminResult<Unit> {
        if (!bySelf && actor.userIdOrNull() == userId) return AdminResult.Failed(AuthRefusal.NotYourself)
        val now = clock.now()
        var revoked = emptyList<String>()
        var deletedAgents = emptyList<Pair<io.hiki.core.access.AgentId, List<String>>>()
        var workspaceIds = emptyList<String>()
        var wasGuest = false
        val result = database.transaction {
            val user = userById(userId)?.takeIf { it.status != UserStatus.Deleted } ?: return@transaction AdminResult.Failed(AuthRefusal.NotFound)
            if (bySelf && !user.isGuestAccount) return@transaction AdminResult.Failed(AuthRefusal.NotPossible)
            if (isLastAdmin(user)) return@transaction AdminResult.Failed(AuthRefusal.LastAdmin)
            if (isLastServerOwner(user.id)) return@transaction AdminResult.Failed(AuthRefusal.LastOwner)
            wasGuest = user.isGuestAccount
            workspaceIds = query("SELECT workspace_id FROM workspace_index WHERE user_id = ?", userId.value) { it.text(0) }
            revoked = with(accounts.sessions) { revokeAllInTransaction(userId, SessionEndReason.Disabled, actor, null, null, now) }
            execute("DELETE FROM credentials WHERE user_id = ?", userId.value)
            execute("UPDATE one_time_links SET revoked_at = ? WHERE user_id = ? AND used_at IS NULL AND revoked_at IS NULL", now.millis(), userId.value)
            execute("UPDATE users SET status = ?, server_role = ?, remove_after = NULL WHERE id = ?", UserStatus.Deleted.name, ServerRole.User.name, userId.value)
            with(accounts.spelling) { deleteSpelling(userId) }
            if (eraseName) execute("UPDATE users SET display_name = ? WHERE id = ?", ShownNames.ERASED_NAME, userId.value)
            // M9.8 / Q7: OAuth connections and keys end with the account (the agents go below).
            with(accounts.oauth) { revokeConnectionsOfOwner(userId, actor, now) }
            deletedAgents = with(accounts.agents) { deleteAgentsOfOwner(userId, actor, now) }
            val detail = LinkedHashMap<String, String>()
            if (bySelf) detail["by"] = "self"
            if (eraseName) detail["nameErased"] = "true"
            if (wasGuest) detail["accountType"] = AccountType.Guest.wireName
            audit(actor, "user.deleted", now, "user", userId.value, detail = detail)
            AdminResult.Done(Unit)
        }
        accounts.sessions.evict(revoked.toSet())
        accounts.sessions.evictUser(userId)
        if (result is AdminResult.Done) {
            // M9.4: their agents go with the account (keys stop, grants in every workspace are removed).
            accounts.agents.afterOwnerChanged(userId, deletedAgents)
            if (wasGuest) accounts.guests.reload()
            // docs/scheduler.md §2.7: their reminders end with the account.
            accounts.reminders.ownerRemoved(userId)
            // ★Q8: the deleted account's shares and memberships leave every workspace it was listed in.
            onAccountDeleted(userId, workspaceIds)
        }
        return result
    }

    /**
     * "Create reset link" (A6 (13), re-auth first): `/reset/…`, 24 hours, single use; earlier unused reset links of the
     * account stop working. Shown once to the admin, who passes it on out of band. The account is notified in the app.
     */
    suspend fun createResetLink(userId: UserId, actor: Actor): AdminResult<IssuedLink> {
        val now = clock.now()
        val result = database.transaction {
            val user = userById(userId)?.takeIf { it.status == UserStatus.Active } ?: return@transaction AdminResult.Failed(AuthRefusal.NotFound)
            execute(
                "UPDATE one_time_links SET revoked_at = ? WHERE kind = ? AND user_id = ? AND used_at IS NULL AND revoked_at IS NULL",
                now.millis(), OneTimeLinkKind.Reset.code, user.id.value,
            )
            val link = with(accounts.enrolment) {
                issueLink(OneTimeLinkKind.Reset, user.id, null, actor.userIdOrNull(), AccountLimits.RESET_LINK, now)
            }
            audit(actor, "resetLink.created", now, "user", user.id.value, detail = mapOf("linkId" to link.id))
            AdminResult.Done(link)
        }
        if (result is AdminResult.Done) {
            val at = accounts.clock.now().millis()
            accounts.notifier.notify(userId, accountEvent(NotificationKind.ResetLinkCreated, NotificationKeys.reset(at), at))
        }
        return result
    }

    /** "Reset 2FA" (A2, re-auth first): the authenticator and recovery codes are removed and every session ends. */
    suspend fun resetTwoFactor(userId: UserId, actor: Actor): AdminResult<Unit> {
        val now = clock.now()
        var revoked = emptyList<String>()
        val result = database.transaction {
            userById(userId)?.takeIf { it.status != UserStatus.Deleted } ?: return@transaction AdminResult.Failed(AuthRefusal.NotFound)
            with(accounts.twoFactor) { deleteSecondFactors(userId) }
            audit(actor, "twoFactor.reset", now, "user", userId.value)
            revoked = with(accounts.sessions) { revokeAllInTransaction(userId, SessionEndReason.RevokedByAdmin, actor, null, null, now) }
            AdminResult.Done(Unit)
        }
        accounts.sessions.evict(revoked.toSet())
        return result
    }

    // ---- Invites and sign-up ----

    /**
     * "Invite" (A5): optional fixed username, what it joins (applied from M8.6), expiry (default 7 days, at most 30).
     * The link is shown once.
     */
    suspend fun createInvite(payload: InvitePayload, lifetime: Duration = AccountLimits.INVITE_DEFAULT, actor: Actor): AdminResult<IssuedLink> {
        val fixed = payload.username?.let { Usernames.normalize(it) ?: return AdminResult.Failed(FieldRefusals(mapOf("username" to AuthRefusal.UsernameInvalid))) }
        // guest-accounts.md §2: a guest invite joins nothing by itself (people share with the guest afterwards, or the
        // invite's one page share does, ★Q3); a member invite carries no remove-after date or page share.
        val stored = if (payload.guest) {
            payload.copy(username = fixed, orgId = null, orgRole = null, workspaceId = null, workspaceRole = null)
        } else {
            payload.copy(username = fixed, removeAfter = null, share = null)
        }
        val now = clock.now()
        return database.transaction {
            if (fixed != null && usernameTaken(fixed)) return@transaction AdminResult.Failed(FieldRefusals(mapOf("username" to AuthRefusal.UsernameTaken)))
            val clamped = lifetime.coerceIn(Duration.ZERO, AccountLimits.INVITE_MAX).takeIf { it > Duration.ZERO } ?: AccountLimits.INVITE_DEFAULT
            val link = with(accounts.enrolment) {
                issueLink(OneTimeLinkKind.Invite, null, stored, actor.userIdOrNull(), clamped, now)
            }
            val detail = LinkedHashMap<String, String>()
            fixed?.let { detail["username"] = it }
            if (stored.guest) {
                detail["guest"] = "true"
                stored.removeAfter?.let { detail["removeAfter"] = it.toString() }
                stored.share?.let { detail["sharePage"] = it.pageId; detail["shareWorkspace"] = it.workspaceId }
            }
            audit(actor, "invite.created", now, "oneTimeLink", link.id, detail = detail)
            AdminResult.Done(link)
        }
    }

    /**
     * Revokes [inviteId] if [creator] made it (the app's guest invites, `DELETE /api/v1/guest-invites/{id}`); false if
     * it isn't theirs, or was used or revoked already.
     */
    suspend fun revokeOwnInvite(inviteId: String, creator: UserId, actor: Actor): Boolean {
        val now = clock.now()
        return database.transaction {
            val changed = update(
                "UPDATE one_time_links SET revoked_at = ? WHERE id = ? AND kind = ? AND created_by = ? AND used_at IS NULL AND revoked_at IS NULL",
                now.millis(), inviteId, OneTimeLinkKind.Invite.code, creator.value,
            )
            if (changed > 0) audit(actor, "invite.revoked", now, "oneTimeLink", inviteId)
            changed > 0
        }
    }

    /** Open invites, newest first. */
    suspend fun listInvites(): List<InviteSummary> {
        val now = clock.now().millis()
        return database.transaction {
            query(
                """SELECT id, payload_json, created_by, created_at, expires_at FROM one_time_links WHERE kind = ? AND used_at IS NULL
                   AND revoked_at IS NULL AND (expires_at IS NULL OR expires_at > ?) ORDER BY created_at DESC""",
                OneTimeLinkKind.Invite.code, now,
            ) { row -> InviteRow(row.text(0), row.text(1), row.textOrNull(2)?.let(::UserId), instantOf(row.long(3)), instantOrNull(row.longOrNull(4))) }
                .map { invite ->
                    val payload = json.decodeFromString(InvitePayload.serializer(), invite.payloadJson)
                    InviteSummary(invite.id, payload.username, payload, invite.createdBy?.let { userById(it) }, invite.createdAt, invite.expiresAt)
                }
        }
    }

    private class InviteRow(val id: String, val payloadJson: String, val createdBy: UserId?, val createdAt: Instant, val expiresAt: Instant?)

    /** "Revoke invite": false if it doesn't exist or was used or revoked already. */
    suspend fun revokeInvite(inviteId: String, actor: Actor): Boolean {
        val now = clock.now()
        return database.transaction {
            val changed = update(
                "UPDATE one_time_links SET revoked_at = ? WHERE id = ? AND kind = ? AND used_at IS NULL AND revoked_at IS NULL",
                now.millis(), inviteId, OneTimeLinkKind.Invite.code,
            )
            if (changed > 0) audit(actor, "invite.revoked", now, "oneTimeLink", inviteId)
            changed > 0
        }
    }

    /** Accounts waiting for approval (A5 (12)), oldest first. */
    suspend fun pendingSignups(): List<User> = database.transaction {
        query("SELECT $USER_COLUMNS FROM users WHERE status = ? ORDER BY created_at", UserStatus.Pending.name) { readUser(it) }
    }

    /** Approve: the account becomes active and can sign in. */
    suspend fun approveSignup(userId: UserId, actor: Actor): AdminResult<User> {
        val now = clock.now()
        val result = database.transaction {
            val changed = update("UPDATE users SET status = ? WHERE id = ? AND status = ?", UserStatus.Active.name, userId.value, UserStatus.Pending.name)
            if (changed == 0L) return@transaction AdminResult.Failed(AuthRefusal.NotFound)
            audit(actor, "signup.approved", now, "user", userId.value)
            AdminResult.Done(userById(userId)!!)
        }
        // Item 14: the account joined the organization at sign-up; it counts from now on (the roster holds active ones).
        if (result is AdminResult.Done) accounts.organizations.reloadRoster()
        return result
    }

    /** Reject: the pending account is removed entirely, and its username is free again. */
    suspend fun rejectSignup(userId: UserId, actor: Actor): AdminResult<Unit> {
        val now = clock.now()
        return database.transaction {
            if (userById(userId)?.status != UserStatus.Pending) return@transaction AdminResult.Failed(AuthRefusal.NotFound)
            execute("DELETE FROM credentials WHERE user_id = ?", userId.value)
            // Item 14: the pending account was already the organization's (it joined at sign-up).
            execute("DELETE FROM org_members WHERE user_id = ?", userId.value)
            execute("DELETE FROM users WHERE id = ?", userId.value)
            audit(actor, "signup.rejected", now, "user", userId.value)
            AdminResult.Done(Unit)
        }
    }

    // ---- Sessions ----

    /**
     * `/admin/sessions`: every live session, [kind] filtering (chips All, Browser, App, Link), grouped by user by the page;
     * at most [MAX_LISTED_SESSIONS] (people's first, security review 2026-11-28 L1: anonymous link sessions are unbounded).
     */
    suspend fun listSessions(kind: SessionKind? = null): List<SessionSummary> {
        val now = clock.now().millis()
        return database.transaction {
            query(
                """SELECT s.id, s.kind, s.device_name, s.created_at, s.last_seen_at, s.last_seen_ip, s.user_id, u.username, s.link_id
                   FROM sessions s LEFT JOIN users u ON u.id = s.user_id
                   WHERE s.revoked_at IS NULL AND s.expires_at > ? AND s.idle_expires_at > ? AND (? IS NULL OR s.kind = ?)
                   ORDER BY u.username IS NULL, u.username, s.last_seen_at DESC LIMIT $MAX_LISTED_SESSIONS""",
                now, now, kind?.name, kind?.name,
            ) { row ->
                SessionSummary(
                    sessionId = row.text(0), kind = SessionKind.valueOf(row.text(1)), deviceName = row.text(2), createdAt = row.long(3),
                    lastSeenAt = row.long(4), ipPrefix = row.textOrNull(5), userId = row.textOrNull(6), username = row.textOrNull(7),
                    linkId = row.textOrNull(8),
                )
            }
        }
    }

    /** "Revoke" one session. */
    suspend fun revokeSession(sessionId: String, actor: Actor) =
        accounts.sessions.revoke(sessionId, SessionEndReason.RevokedByAdmin, actor)

    /** "Revoke all of a user" / "Sign out everywhere". */
    suspend fun revokeAllSessionsOf(userId: UserId, actor: Actor): Int =
        accounts.sessions.revokeAllOf(userId, SessionEndReason.RevokedByAdmin, actor)

    // ---- Settings ----

    /** The server's display name: the setting, else [AccountsConfig.serverName] (the origin's host). */
    suspend fun serverName(): String = database.transaction { setting(SERVER_NAME) } ?: accounts.config.serverName

    /** The name setup step 3 (or an admin) gave the server, or null before (the pages then say "New Hiki server"). */
    suspend fun serverNameSetting(): String? = database.transaction { setting(SERVER_NAME) }

    suspend fun signupSettings(): SignupSettings = database.transaction {
        SignupSettings(open = setting(AccountSettings.SIGNUP_OPEN) == "true", approval = setting(AccountSettings.SIGNUP_APPROVAL) == "true")
    }

    /** A5: organization and workspace admins may invite new users (default on); invite links' "can create an account" (§7a GR6). */
    suspend fun adminsMayInvite(): Boolean = database.transaction { setting(AccountSettings.ADMINS_MAY_INVITE) != "false" }

    /** People's minimum password length (members and guest accounts): [PasswordPolicy.DEFAULT_MIN_LENGTH] unless an admin chose another. */
    suspend fun passwordMinLength(): Int = database.transaction { PasswordPolicy.minLengthOf(setting(AccountSettings.PASSWORD_MIN_LENGTH)) }

    /** The minimum for [user]'s next password: the people's minimum, or the admin account's floor. */
    suspend fun passwordMinLengthFor(user: User?): Int = PasswordPolicy.minLengthFor(user?.isAdminAccount == true, passwordMinLength())

    suspend fun identitySettings(): IdentitySettings = database.transaction {
        IdentitySettings(
            serverName = setting(SERVER_NAME) ?: accounts.config.serverName,
            signup = SignupSettings(setting(AccountSettings.SIGNUP_OPEN) == "true", setting(AccountSettings.SIGNUP_APPROVAL) == "true"),
            adminsMayInvite = setting(AccountSettings.ADMINS_MAY_INVITE) != "false",
            requireTwoFactor = setting(AccountSettings.REQUIRE_TWO_FACTOR)?.let { name -> TwoFactorRequirement.entries.firstOrNull { it.name == name } }
                ?: TwoFactorRequirement.Nobody,
            dailyBackups = setting(DAILY_BACKUPS) != "false",
            passwordMinLength = PasswordPolicy.minLengthOf(setting(AccountSettings.PASSWORD_MIN_LENGTH)),
        )
    }

    /**
     * Changes identity settings (`/admin/settings`, setup step 3). Null fields stay. Open sign-up and the 2FA requirement
     * are dangerous (re-auth first, ui-admin.md). [serverName] must be 1–64 characters.
     */
    suspend fun updateSettings(
        actor: Actor,
        serverName: String? = null,
        signupOpen: Boolean? = null,
        signupApproval: Boolean? = null,
        adminsMayInvite: Boolean? = null,
        requireTwoFactor: TwoFactorRequirement? = null,
        dailyBackups: Boolean? = null,
        passwordMinLength: Int? = null,
    ): AdminResult<IdentitySettings> {
        if (passwordMinLength != null && passwordMinLength !in PasswordPolicy.MIN_LENGTH_CHOICES) {
            return AdminResult.Failed(FieldRefusals(mapOf("passwordMinLength" to AuthRefusal.NotPossible)))
        }
        val name = serverName?.let { DisplayNames.normalize(it) ?: return AdminResult.Failed(FieldRefusals(mapOf("serverName" to AuthRefusal.DisplayNameInvalid))) }
        val now = clock.now()
        val refused = database.transaction {
            // M9.7 (accounts.md item 19): Owners set the server's name; the admin account sees it read-only.
            if (name != null && actor is Actor.Person && userById(actor.userId)?.isAdminAccount == true) return@transaction true
            val changes = listOfNotNull(
                name?.let { SERVER_NAME to it },
                signupOpen?.let { AccountSettings.SIGNUP_OPEN to it.toString() },
                signupApproval?.let { AccountSettings.SIGNUP_APPROVAL to it.toString() },
                adminsMayInvite?.let { AccountSettings.ADMINS_MAY_INVITE to it.toString() },
                requireTwoFactor?.let { AccountSettings.REQUIRE_TWO_FACTOR to it.name },
                dailyBackups?.let { DAILY_BACKUPS to it.toString() },
                passwordMinLength?.let { AccountSettings.PASSWORD_MIN_LENGTH to it.toString() },
            )
            for ((key, value) in changes) {
                setSetting(key, value)
                audit(actor, "settings.changed", now, "setting", key, detail = mapOf("value" to value))
            }
            // Item 14: the server's organization goes by the server's name (setup step 3 names both).
            val orgId = serverOrganizationIdOrNull()
            if (name != null && orgId != null && count("SELECT COUNT(*) FROM organizations WHERE id = ? AND name != ?", orgId.value, name) > 0) {
                execute("UPDATE organizations SET name = ? WHERE id = ?", name, orgId.value)
                audit(actor, "org.renamed", now, "org", orgId.value, orgId = orgId.value)
            }
            false
        }
        if (refused) return AdminResult.Failed(FieldRefusals(mapOf("serverName" to AuthRefusal.NotPossible)))
        if (name != null) accounts.organizations.reloadRoster()
        return AdminResult.Done(identitySettings())
    }

    // ---- Audit ----

    /** The latest audit events (A34; M8.8's `/admin/audit` adds filters), newest first. */
    suspend fun auditEvents(limit: Int = 100, actionPrefix: String? = null): List<AuditEvent> = database.transaction {
        query(
            """SELECT at, actor_kind, actor_user_id, action, target_kind, target_id, ip_coarse, detail_json FROM audit_events
               WHERE (? IS NULL OR action LIKE ?) ORDER BY id DESC LIMIT ?""",
            actionPrefix, actionPrefix?.let { "$it%" }, limit.coerceIn(1, 1_000),
        ) { row ->
            AuditEvent(instantOf(row.long(0)), row.text(1), row.textOrNull(2), row.text(3), row.textOrNull(4), row.textOrNull(5), row.textOrNull(6), row.text(7))
        }
    }

    private fun Actor.userIdOrNull(): UserId? = (this as? Actor.Person)?.userId

    companion object {
        const val MAX_LISTED_SESSIONS = 2_000
        const val SERVER_NAME = "server.name"
        const val DAILY_BACKUPS = "backups.daily"
    }
}
