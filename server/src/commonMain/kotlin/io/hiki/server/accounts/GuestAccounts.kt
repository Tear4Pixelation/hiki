package io.hiki.server.accounts

import io.hiki.core.access.OrgRole
import io.hiki.core.access.UserId
import io.hiki.core.accounts.GuestLimits
import io.hiki.core.accounts.GuestRefusals
import io.hiki.core.accounts.OrgSettingsBody
import kotlinx.serialization.json.Json
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/**
 * **Who may invite guests** (docs/guest-accounts.md Q2, decided 2026-11-30). The one place this is decided:
 * - the admin account, always;
 * - the server organization's Owners and Admins while "Owners and Admins may invite new people" is on, with or without a
 *   page share and without a limit (their rights as before);
 * - any other organization member (and an Owner or Admin while that setting is off) only **from a page they can share**:
 *   the invite carries that page share, the organization's "Members may invite guests" is on, and they sponsor fewer
 *   than its "guests per member" (active guest accounts plus open guest invites they made);
 * - nobody else (organization guests, guest accounts, people outside the organization, disabled accounts).
 *
 * The page share itself (Full there, guests allowed) is checked by the invite ([io.hiki.server.workspaces.GuestInvites]).
 */
object GuestInvitePolicy {
    /**
     * Null if [user] (organization role [orgRole]; "may invite new people" is [adminsMayInvite]; the organization's
     * [settings]; [sponsored] guests now) may create a guest invite, carrying a page share if [carriesShare]; otherwise
     * the [GuestRefusals] code.
     */
    fun refusal(user: User, orgRole: OrgRole?, adminsMayInvite: Boolean, settings: OrgSettingsBody?, sponsored: Int, carriesShare: Boolean): String? = when {
        user.status != UserStatus.Active -> GuestRefusals.MAY_NOT_INVITE
        user.isAdminAccount -> null
        user.isGuestAccount -> GuestRefusals.MAY_NOT_INVITE
        orgRole?.administers == true && adminsMayInvite -> null
        orgRole?.isMember != true || settings == null -> GuestRefusals.MAY_NOT_INVITE
        !settings.membersMayInviteGuests -> GuestRefusals.MEMBERS_MAY_NOT_INVITE
        !carriesShare -> GuestRefusals.SHARE_REQUIRED
        sponsored >= settings.guestsPerMember -> GuestRefusals.GUEST_LIMIT_REACHED
        else -> null
    }

    /** Does [refusal] need the sponsored count (members only)? Saves the query for everyone else. */
    fun countsSponsored(user: User, orgRole: OrgRole?, adminsMayInvite: Boolean): Boolean =
        !user.isAdminAccount && !user.isGuestAccount && !(orgRole?.administers == true && adminsMayInvite) && orgRole?.isMember == true
}

/**
 * Guest accounts (docs/guest-accounts.md): the in-memory set of guest account ids that hosted workspaces' principals
 * read on every resolution ([current]; never a query on the writer), remove-after dates and the daily expiry, and
 * Make member. Every change writes its audit event in its transaction.
 */
@OptIn(ExperimentalAtomicApi::class)
class GuestAccounts internal constructor(private val accounts: Accounts) {
    private val database get() = accounts.database
    private val clock get() = accounts.clock
    private val roster = AtomicReference<Set<UserId>?>(null)

    /**
     * True if guest account [userId] may have agents, keys and OAuth connections now (Q7: one of its page shares
     * somewhere carries "May add agents"). Set by the server's module (it reads the workspaces); members always may.
     */
    var mayHaveAgents: suspend (userId: UserId) -> Boolean = { false }

    /** True unless [userId] is a guest account without a flagged page share ([mayHaveAgents]). */
    suspend fun agentsAllowedFor(userId: UserId): Boolean = !isGuest(userId) || mayHaveAgents(userId)

    /**
     * [GuestInvitePolicy] for [userId] now (the server organization's roster, settings and "may invite new people", the
     * guests they sponsor): null if they may create a guest invite (carrying a page share if [carriesShare]), else the
     * [GuestRefusals] code. [onLimit] hears the organization's guests per member.
     */
    suspend fun inviteRefusal(userId: UserId, carriesShare: Boolean, onLimit: (Int) -> Unit = {}): String? {
        val user = accounts.user(userId) ?: return GuestRefusals.MAY_NOT_INVITE
        val roster = accounts.organizations.ensureLoaded()
        val orgId = roster.serverOrganizationId
        val role = orgId?.let { roster.roleOf(it, userId) }
        val settings = orgId?.let { accounts.organizations.organization(it)?.settings }
        settings?.let { onLimit(it.guestsPerMember) }
        val adminsMayInvite = accounts.admin.adminsMayInvite()
        val sponsored = if (GuestInvitePolicy.countsSponsored(user, role, adminsMayInvite)) sponsoredBy(userId) else 0
        return GuestInvitePolicy.refusal(user, role, adminsMayInvite, settings, sponsored, carriesShare)
    }

    /** `GET /api/v1/me`'s `mayInviteGuests`: may [userId] invite a guest at all (members: from a page they can share)? */
    suspend fun mayInvite(userId: UserId): Boolean = inviteRefusal(userId, carriesShare = true) == null

    /**
     * How many guests [userId] sponsors now (Q2's limit): active guest accounts they invited plus their open (unused,
     * unrevoked, unexpired) guest invites.
     */
    suspend fun sponsoredBy(userId: UserId): Int {
        val now = clock.now()
        return database.transaction {
            val active = count(
                "SELECT COUNT(*) FROM users WHERE invited_by = ? AND account_type = ? AND status = ?",
                userId.value, AccountType.Guest.wireName, UserStatus.Active.name,
            )
            val open = query(
                """SELECT payload_json FROM one_time_links WHERE kind = ? AND created_by = ? AND used_at IS NULL AND revoked_at IS NULL
                   AND (expires_at IS NULL OR expires_at > ?)""",
                OneTimeLinkKind.Invite.code, userId.value, now.millis(),
            ) { it.text(0) }.count { payload -> runCatching { payloadJson.decodeFromString(InvitePayload.serializer(), payload).guest }.getOrDefault(false) }
            (active + open).toInt()
        }
    }

    /** `GET /api/v1/me` (and the app token answer): the account with its guest facts (guest-accounts.md §10). */
    suspend fun meOf(user: User): io.hiki.core.accounts.MeResponse {
        val twoFactor = accounts.twoFactor.status(user.id)
        var guestsPerMember: Int? = null
        val guestRefusal = inviteRefusal(user.id, carriesShare = true) { guestsPerMember = it }
        // guest-accounts.md §13: the People page's Invite for the organization's Owners and Admins.
        val administers = accounts.organizations.ensureLoaded().let { roster -> roster.serverOrganizationId?.let { roster.roleOf(it, user.id) } }?.administers == true
        val peopleRefusal = GuestRefusals.ADMIN_INVITES_OFF.takeIf { administers && !accounts.admin.adminsMayInvite() }
        return io.hiki.core.accounts.MeResponse(
            user.id.value, user.username, user.displayName, user.serverRole.name, user.createdAt.toEpochMilliseconds(),
            user.passwordChangedAt?.toEpochMilliseconds(), twoFactor.enabled, twoFactor.recoveryCodesLeft,
            accountType = user.accountType.wireName,
            removeAfter = user.removeAfter?.toEpochMilliseconds(),
            invitedBy = user.invitedBy?.let { accounts.user(it) }?.shownName,
            mayInviteGuests = guestRefusal == null,
            guestInviteRefusal = guestRefusal,
            guestsPerMember = guestsPerMember.takeIf { guestRefusal == GuestRefusals.GUEST_LIMIT_REACHED },
            peopleInviteRefusal = peopleRefusal,
            mayHaveAgents = !user.isGuestAccount || mayHaveAgents(user.id),
        )
    }

    /** The active and disabled guest accounts now (deleted ones are gone); empty until [ensureLoaded]. */
    fun current(): Set<UserId> = roster.load() ?: emptySet()

    suspend fun ensureLoaded(): Set<UserId> = roster.load() ?: reload()

    /** Reads the set again (after a sign-up, a conversion, a deletion, a restore). */
    suspend fun reload(): Set<UserId> {
        val ids = database.transaction {
            query("SELECT id FROM users WHERE account_type = ? AND status != 'Deleted'", AccountType.Guest.wireName) { UserId(it.text(0)) }.toSet()
        }
        roster.store(ids)
        return ids
    }

    /** True if [userId] is a guest account (reads the set, loading it once). */
    suspend fun isGuest(userId: UserId): Boolean = userId in ensureLoaded()

    /**
     * A remove-after date as given by a form or the API, or null for none: at the start of a later day, at most
     * [GuestLimits.MAX_REMOVE_AFTER_DAYS] ahead. Returns [INVALID] for anything else.
     */
    fun validRemoveAfter(millis: Long?): Instant? {
        if (millis == null) return null
        val at = Instant.fromEpochMilliseconds(millis)
        val now = clock.now()
        return if (at <= now || at > now + GuestLimits.MAX_REMOVE_AFTER_DAYS.days) INVALID else at
    }

    /**
     * Sets or clears (null) a guest account's remove-after date (the admin account's account page, §7). Guest accounts
     * only ([AuthRefusal.NotFound] otherwise). Audited `account.removeAfterSet`.
     */
    suspend fun setRemoveAfter(userId: UserId, removeAfter: Instant?, actor: Actor): AdminResult<User> {
        val now = clock.now()
        return database.transaction {
            val user = userById(userId)?.takeIf { it.isGuestAccount && it.status != UserStatus.Deleted } ?: return@transaction AdminResult.Failed(AuthRefusal.NotFound)
            execute("UPDATE users SET remove_after = ? WHERE id = ?", removeAfter?.millis(), userId.value)
            audit(actor, "account.removeAfterSet", now, "user", user.id.value, detail = mapOf("removeAfter" to (removeAfter?.millis()?.toString() ?: "none")))
            AdminResult.Done(userById(userId)!!)
        }
    }

    /**
     * Turns guest account [userId] into a member's account in the caller's transaction (§9: `account_type = member`,
     * remove-after cleared; the organization role is the caller's step). False if it isn't a guest account. Audited
     * `account.madeMember`.
     */
    internal fun AccountsSql.convertToMember(userId: UserId, actor: Actor, now: Instant, orgId: String?): Boolean {
        val changed = update(
            "UPDATE users SET account_type = ?, remove_after = NULL WHERE id = ? AND account_type = ? AND status != 'Deleted'",
            AccountType.Member.wireName, userId.value, AccountType.Guest.wireName,
        )
        if (changed == 0L) return false
        audit(actor, "account.madeMember", now, "user", userId.value, orgId = orgId)
        return true
    }

    /** [convertToMember] in its own transaction; then the set and the account's cached sessions are refreshed. */
    suspend fun makeMember(userId: UserId, actor: Actor, orgId: String?): Boolean {
        val now = clock.now()
        val converted = database.transaction { convertToMember(userId, actor, now, orgId) }
        if (converted) afterChange(userId)
        return converted
    }

    /** After a guest account changed type or went: the set, and its sessions read the account fresh. */
    internal suspend fun afterChange(userId: UserId) {
        reload()
        accounts.sessions.evictUser(userId)
    }

    /** Active guest accounts whose remove-after date is within [GuestLimits.DUE_SOON_DAYS] (the admin Overview, §7). */
    suspend fun dueForRemoval(): List<User> {
        val now = clock.now()
        return database.transaction {
            query(
                "SELECT $USER_COLUMNS FROM users WHERE account_type = ? AND status = ? AND remove_after IS NOT NULL AND remove_after <= ? ORDER BY remove_after",
                AccountType.Guest.wireName, UserStatus.Active.name, (now + GuestLimits.DUE_SOON_DAYS.days).millis(),
            ) { readUser(it) }
        }
    }

    /**
     * Disabled guest accounts whose remove-after date passed, or that had no access for [GuestLimits.NO_ACCESS_DAYS]
     * days ([expireWithoutAccess]): the Overview's "Delete N expired guests" (§7).
     */
    suspend fun expired(): List<User> {
        val now = clock.now()
        return database.transaction {
            query(
                """SELECT $USER_COLUMNS FROM users WHERE account_type = ? AND status = ? AND
                   ((remove_after IS NOT NULL AND remove_after <= ?) OR (no_access_since IS NOT NULL AND no_access_since <= ?))
                   ORDER BY COALESCE(remove_after, no_access_since)""",
                AccountType.Guest.wireName, UserStatus.Disabled.name, now.millis(), (now - GuestLimits.NO_ACCESS_DAYS.days).millis(),
            ) { readUser(it) }
        }
    }

    /** When guest account [userId] was first seen with no access left, or null (it has access, or isn't a guest account). */
    suspend fun noAccessSince(userId: UserId): Instant? = database.transaction {
        queryOne("SELECT no_access_since FROM users WHERE id = ?", userId.value) { it.longOrNull(0) }?.let(Instant::fromEpochMilliseconds)
    }

    /**
     * The daily job (★Q6, Alternative A): every active guest account whose remove-after date has come is **disabled**
     * (sessions end, agent keys and OAuth connections are revoked, shares stay inert), audited `account.expired`
     * (actor `system`). Returns the ids it disabled. Idempotent: a disabled account isn't touched again.
     */
    suspend fun expireDue(): List<UserId> {
        val now = clock.now()
        val due = database.transaction {
            query(
                "SELECT id FROM users WHERE account_type = ? AND status = ? AND remove_after IS NOT NULL AND remove_after <= ?",
                AccountType.Guest.wireName, UserStatus.Active.name, now.millis(),
            ) { UserId(it.text(0)) }
        }
        val disabled = ArrayList<UserId>()
        for (userId in due) {
            if (accounts.admin.setDisabled(userId, disabled = true, actor = Actor.System) !is AdminResult.Done) continue
            database.transaction { audit(Actor.System, "account.expired", clock.now(), "user", userId.value) }
            disabled += userId
        }
        return disabled
    }

    /**
     * Q2 (decided 2026-11-30), hourly beside [expireDue]: an active guest account with **no access left** ([hasAccess]
     * false: no workspace lists it, so nothing is shared with it directly, through a group or a role) is marked with the
     * time it was first seen so (`users.no_access_since`); one with access again is unmarked; one marked for
     * [GuestLimits.NO_ACCESS_DAYS] days is **disabled** (as [expireDue]: sessions, agent keys and OAuth connections end)
     * and listed as due for removal ([expired]), audited `account.noAccessExpired` (actor `system`). Idempotent: a
     * disabled account isn't touched again. Returns the ids it disabled.
     */
    suspend fun expireWithoutAccess(hasAccess: suspend (UserId) -> Boolean = { accounts.workspaces.listedFor(it).isNotEmpty() }): List<UserId> {
        val now = clock.now()
        val active = database.transaction {
            query(
                "SELECT id, no_access_since FROM users WHERE account_type = ? AND status = ?",
                AccountType.Guest.wireName, UserStatus.Active.name,
            ) { UserId(it.text(0)) to it.longOrNull(1) }
        }
        val disabled = ArrayList<UserId>()
        for ((userId, since) in active) {
            if (hasAccess(userId)) {
                if (since != null) database.transaction { execute("UPDATE users SET no_access_since = NULL WHERE id = ?", userId.value) }
                continue
            }
            if (since == null) {
                database.transaction { execute("UPDATE users SET no_access_since = ? WHERE id = ? AND no_access_since IS NULL", now.millis(), userId.value) }
                continue
            }
            if (now < Instant.fromEpochMilliseconds(since) + GuestLimits.NO_ACCESS_DAYS.days) continue
            if (accounts.admin.setDisabled(userId, disabled = true, actor = Actor.System) !is AdminResult.Done) continue
            database.transaction {
                audit(Actor.System, "account.noAccessExpired", clock.now(), "user", userId.value, detail = mapOf("noAccessSince" to since.toString()))
            }
            disabled += userId
        }
        return disabled
    }

    companion object {
        /** [validRemoveAfter]'s answer for a date that isn't allowed (distinct from null, "none"). */
        val INVALID: Instant = Instant.DISTANT_PAST

        private val payloadJson = Json { ignoreUnknownKeys = true }
    }
}
