package io.hiki.server.accounts

import io.hiki.core.access.UserId
import io.hiki.core.model.newUuidV7
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/** Kinds of `one_time_links` (A5, A6, A12). Share links are `links` (A24), not these. */
enum class OneTimeLinkKind(val code: String) {
    /** First admin (no user) or "set your password" for an account an admin created (user set): the first admin's until used, an account's 7 days. */
    Setup("setup"),

    /** Join the server (A5): optional fixed username, optional organization/workspace to join (applied from M8.6). */
    Invite("invite"),

    /** A new password for one account (A6), 24 hours. */
    Reset("reset"),
}

/** What an invite carries (A5). The organization and workspace parts are stored now and applied once M8.6 builds them. */
@Serializable
data class InvitePayload(
    val username: String? = null,
    val orgId: String? = null,
    val orgRole: String? = null,
    val workspaceId: String? = null,
    val workspaceRole: String? = null,
    /**
     * A guest invite (docs/guest-accounts.md §2): the account is created with `account_type = guest`, joins no
     * organization and gets no personal workspace. Guest invites never carry [orgId] / [workspaceId].
     */
    val guest: Boolean = false,
    /** A guest account's remove-after date (epoch ms, ★Q6); null: none. */
    val removeAfter: Long? = null,
    /** The one page share a guest invite may carry (★Q3), applied with the inviter's rights at sign-up. */
    val share: io.hiki.core.accounts.GuestInviteShare? = null,
)

/** A freshly created one-time link: [token] is in the URL (`/setup/…`, `/invite/…`, `/reset/…`) and shown once. */
data class IssuedLink(val id: String, val token: String, val path: String, val expiresAt: Instant?)

/** What `/setup/{token}` shows before the form is filled. */
data class SetupView(
    /**
     * True for a link that creates **the admin account** (M9.7: new server setup step 1, or the transition's CLI link
     * `hiki-server admin setup-link`); false for "set your password" of an account an admin created.
     */
    val firstAdmin: Boolean,
    /** The account being set up (not first admin): username fixed, display name editable. */
    val account: User?,
    /** True on a server upgraded from M7 (A12): "This server already holds a workspace. It becomes your personal workspace." */
    val hasMigratedWorkspace: Boolean,
    /**
     * M9.7: true when the admin account is created on a server that already has people (the transition of a server set
     * up before M9.7): two steps, no "your own account" step. False for a new server's setup (three steps).
     */
    val transition: Boolean = false,
)

/** What `/invite/{token}` shows: who invited, a fixed username, what it joins, and when it expires. */
data class InviteView(val invitedBy: User?, val fixedUsername: String?, val payload: InvitePayload, val expiresAt: Instant?)

/** What `/reset/{token}` shows: whose password ("who" chip), who created the link, when it expires. */
data class ResetView(val account: User, val createdBy: User?, val expiresAt: Instant?)

/** The outcome of setup, an invite or sign-up. */
sealed interface EnrolmentResult {
    /** The account exists and is signed in in this browser ([session]); next: the optional 2FA offer. */
    data class Created(val user: User, val session: NewSession) : EnrolmentResult

    /** Sign-up in approval mode (A5 (12)): the account waits for a server admin; no session. */
    data class PendingApproval(val user: User) : EnrolmentResult

    /**
     * By field (`username`, `displayName`, `password`, `confirm`) or `form`: [AuthRefusal.LinkInvalid] (the link was
     * used, revoked or expired meanwhile), [AuthRefusal.RateLimited]/[AuthRefusal.SignupLimit] (with [retryAfter]),
     * [AuthRefusal.Busy], [AuthRefusal.SignupClosed].
     */
    data class Failed(val refusals: FieldRefusals, val retryAfter: Duration? = null) : EnrolmentResult
}

/** The outcome of `POST /reset/{token}`. */
sealed interface ResetResult {
    /** The password is set, every session of the account was signed out; sign in with the new password (2FA unchanged). */
    data class Done(val user: User) : ResetResult

    data class Failed(val refusals: FieldRefusals, val retryAfter: Duration? = null) : ResetResult
}

/**
 * Accounts coming into being and getting their password back without email (A5, A6, A12): the setup link and first run,
 * account setup links an admin creates, invites, open sign-up, and admin-issued reset links. Wherever a new password is
 * set, a repeat of it (`confirmation`, form field `confirm`) is required (the user, 2026-11-16): a missing or different
 * repeat is [AuthRefusal.PasswordsDiffer] on `confirm`.
 *
 * Links are one-time tokens (32 random bytes) in URL paths, stored as SHA-256, consumed by one conditional `UPDATE` so two concurrent posts can't
 * both use a link. Every form post first takes a token from the per-network bucket (A4).
 */
class EnrolmentService internal constructor(private val accounts: Accounts) {
    private val database get() = accounts.database

    /**
     * Applies an accepted invite's organization and workspace part (M8.6: [InvitePayload.orgId] / `orgRole`,
     * `workspaceId` / `workspaceRole`) for the new user, after their account exists. Set by the server's module (the
     * identity code can't reach workspaces); a no-op until then and in service tests.
     */
    var onInviteAccepted: suspend (user: UserId, payload: InvitePayload, invitedBy: UserId?) -> Unit = { _, _, _ -> }

    /**
     * Applies a guest invite's page share ([InvitePayload.share], ★Q3) for the new guest account with the inviter's
     * rights now (set by the server's module; refused quietly if the inviter lost them). A no-op in service tests.
     */
    var onGuestShareAccepted: suspend (user: UserId, share: io.hiki.core.accounts.GuestInviteShare, invitedBy: UserId) -> Unit = { _, _, _ -> }
    private val clock get() = accounts.clock
    private val json = Json { ignoreUnknownKeys = true }

    // ---- One-time links ----

    internal fun AccountsSql.issueLink(
        kind: OneTimeLinkKind,
        userId: UserId?,
        payload: InvitePayload?,
        createdBy: UserId?,
        lifetime: Duration?,
        now: Instant,
    ): IssuedLink {
        val token = newSecret()
        val id = newUuidV7()
        val expiresAt = lifetime?.let { now + it }
        execute(
            """INSERT INTO one_time_links(token_hash, id, kind, user_id, payload_json, created_by, created_at, expires_at)
               VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
            hashSecret(token), id, kind.code, userId?.value,
            json.encodeToString(InvitePayload.serializer(), payload ?: InvitePayload()), createdBy?.value, now.millis(), expiresAt?.millis(),
        )
        return IssuedLink(id, token, "/${kind.code}/$token", expiresAt)
    }

    private class LinkRow(val id: String, val userId: UserId?, val payload: InvitePayload, val createdBy: UserId?, val expiresAt: Instant?)

    /** The unused, unrevoked, unexpired link of [kind] for [token], or null. */
    private fun AccountsSql.validLink(kind: OneTimeLinkKind, token: String, now: Instant): LinkRow? = queryOne(
        """SELECT id, user_id, payload_json, created_by, expires_at FROM one_time_links WHERE token_hash = ? AND kind = ?
           AND used_at IS NULL AND revoked_at IS NULL AND (expires_at IS NULL OR expires_at > ?)""",
        hashSecret(token), kind.code, now.millis(),
    ) { row ->
        LinkRow(
            row.text(0), row.textOrNull(1)?.let(::UserId), json.decodeFromString(InvitePayload.serializer(), row.text(2)),
            row.textOrNull(3)?.let(::UserId), instantOrNull(row.longOrNull(4)),
        )
    }

    /** Uses the link once; false if someone else used it first (or it ran out meanwhile). */
    private fun AccountsSql.consume(kind: OneTimeLinkKind, token: String, now: Instant): Boolean = update(
        """UPDATE one_time_links SET used_at = ? WHERE token_hash = ? AND kind = ? AND used_at IS NULL AND revoked_at IS NULL
           AND (expires_at IS NULL OR expires_at > ?)""",
        now.millis(), hashSecret(token), kind.code, now.millis(),
    ) == 1L

    // ---- Setup (A12) ----

    /**
     * A new setup link for **the admin account** (A12; M9.7, accounts.md item 19): new servers' setup step 1, and the
     * transition's `hiki-server admin setup-link` on a server whose people still hold the server role. Earlier unused
     * links stop working ("used or replaced"). Refused (null) once the admin account exists.
     */
    suspend fun newFirstAdminSetupLink(actor: Actor): IssuedLink? {
        val now = clock.now()
        return database.transaction {
            if (adminAccountExists()) return@transaction null
            execute(
                "UPDATE one_time_links SET revoked_at = ? WHERE kind = ? AND user_id IS NULL AND used_at IS NULL AND revoked_at IS NULL",
                now.millis(), OneTimeLinkKind.Setup.code,
            )
            val link = issueLink(OneTimeLinkKind.Setup, userId = null, payload = null, createdBy = null, lifetime = null, now = now)
            audit(actor, "setupLink.created", now, "oneTimeLink", link.id)
            link
        }
    }

    /** `GET /setup/{token}`: what to show, or null for the "This setup link doesn't work" page. */
    suspend fun setupView(token: String): SetupView? {
        val now = clock.now()
        return database.transaction {
            val link = validLink(OneTimeLinkKind.Setup, token, now) ?: return@transaction null
            val account = link.userId?.let { userById(it) }
            if (link.userId != null && account?.status != UserStatus.Active) return@transaction null
            if (link.userId != null && passwordHashOf(link.userId) != null) return@transaction null
            val transition = link.userId == null && count("SELECT COUNT(*) FROM users WHERE kind = 'person' AND status != 'Deleted'") > 0
            if (link.userId == null && adminAccountExists()) return@transaction null
            SetupView(
                firstAdmin = link.userId == null, account = account,
                hasMigratedWorkspace = link.userId == null && !transition && accounts.upgradedFromLocal, transition = transition,
            )
        }
    }

    /**
     * `POST /setup/{token}` (A12): a link without an account creates **the admin account** (M9.7: username and password;
     * [displayName] may be blank, "Admin" then), or an account an admin created sets its password (username fixed;
     * [username] is ignored). Then this browser is signed in (and counts as a fresh password entry): the admin account's
     * session goes into the `/admin` cookie ([NewSession.adminAccount]). Creating the admin account moves the server role
     * off every person's account (the transition) and, on a fresh server, `server-token` stops working (A12 (22)); the
     * migrated workspace waits for the first person's own account (setup step 2, [createFirstOwner]).
     */
    suspend fun completeSetup(
        token: String,
        username: String?,
        displayName: String,
        password: String,
        confirmation: String,
        client: ClientAddress,
        deviceName: String,
    ): EnrolmentResult {
        accounts.loginLimiter.tryAcquire(client.limitKey)?.let { return failed("form", AuthRefusal.RateLimited, it) }
        val now = clock.now()
        val view = setupView(token) ?: return failed("form", AuthRefusal.LinkInvalid)
        val fixedUsername = view.account?.username
        val effectiveName = if (view.firstAdmin && displayName.isBlank()) ADMIN_ACCOUNT_NAME else displayName
        val minLength = PasswordPolicy.minLengthFor(view.firstAdmin || view.account?.isAdminAccount == true, accounts.admin.passwordMinLength())
        val problems = validate(fixedUsername ?: username.orEmpty(), effectiveName, password, confirmation, minLength)
        if (problems.isNotEmpty()) return EnrolmentResult.Failed(FieldRefusals.of(problems, minLength))
        val normalizedUsername = fixedUsername ?: Usernames.normalize(username.orEmpty())!!
        val phc = hashOrNull(password) ?: return failed("form", AuthRefusal.Busy)
        val normalizedName = DisplayNames.normalize(effectiveName)!!
        val result = database.transaction {
            val link = validLink(OneTimeLinkKind.Setup, token, now) ?: return@transaction failed("form", AuthRefusal.LinkInvalid)
            val user = if (link.userId == null) {
                if (adminAccountExists()) return@transaction failed("form", AuthRefusal.LinkInvalid)
                if (usernameTaken(normalizedUsername)) return@transaction failed("username", AuthRefusal.UsernameTaken)
                if (!consume(OneTimeLinkKind.Setup, token, now)) return@transaction failed("form", AuthRefusal.LinkInvalid)
                execute(
                    "UPDATE one_time_links SET revoked_at = ? WHERE kind = ? AND user_id IS NULL AND used_at IS NULL AND revoked_at IS NULL",
                    now.millis(), OneTimeLinkKind.Setup.code,
                )
                insertAdminAccount(normalizedUsername, normalizedName, Actor.System, now)
            } else {
                // An account that already has a password is past setup (security review 2026-11-28 L7).
                if (passwordHashOf(link.userId) != null) return@transaction failed("form", AuthRefusal.LinkInvalid)
                if (!consume(OneTimeLinkKind.Setup, token, now)) return@transaction failed("form", AuthRefusal.LinkInvalid)
                execute("UPDATE users SET display_name = ? WHERE id = ?", normalizedName, link.userId.value)
                userById(link.userId) ?: return@transaction failed("form", AuthRefusal.LinkInvalid)
            }
            setPassword(user.id, phc, now)
            val session = with(accounts.sessions) { insertSession(SessionKind.Browser, user, deviceName, client, recentAuth = true) }
            audit(Actor.Person(user.id, session.sessionId), "account.setupCompleted", now, "user", user.id.value, client.coarse,
                mapOf("firstAdmin" to (link.userId == null).toString()))
            EnrolmentResult.Created(userById(user.id)!!, session)
        }
        if (result is EnrolmentResult.Created) afterAdminAccountChange()
        if (result is EnrolmentResult.Created && view.firstAdmin) accounts.onFirstAdmin()
        return result
    }

    // ---- The admin account (M9.7, accounts.md item 19) ----

    /**
     * Inserts **the admin account** (kind admin, the server role) in the caller's transaction and moves the server role
     * off every person's account (their memberships, Owner roles and workspaces stay). If the server's organization has
     * no active Owner then, those people become its Owners: the organization is never left without one. The caller
     * sets the password and opens the session.
     */
    private fun AccountsSql.insertAdminAccount(username: String, displayName: String, actor: Actor, now: Instant): User {
        val admin = insertUser(username, displayName, ServerRole.Admin, UserStatus.Active, now, kind = AccountKind.Admin)
        audit(actor, "adminAccount.created", now, "user", admin.id.value)
        val retired = retireTransitionalServerAdmins(actor, now)
        val orgId = serverOrganizationIdOrNull()
        if (orgId != null && activeOwnersOf(orgId).isEmpty()) {
            for (person in retired) {
                val user = userById(person)?.takeIf { it.status == UserStatus.Active } ?: continue
                becomeServerOrganizationOwner(user, now, accounts.config.serverName)
            }
        }
        return admin
    }

    /** Every person's cached session reads its role fresh, and the roster sees new Owners. */
    private suspend fun afterAdminAccountChange() {
        accounts.sessions.evictAll()
        accounts.organizations.reloadRoster()
    }

    /**
     * The transition on `/admin` (M9.7, ui-admin-merged.md §4): [person], a person's account that still holds the server
     * role, creates the admin account (username, password and its repeat). On success the admin account is signed in in
     * this browser ([EnrolmentResult.Created] with an admin-cookie session) and [person] no longer holds the server role
     * (it keeps its membership, Owner role and workspaces). [AuthRefusal.NotFound] if [person] holds no server role or
     * the admin account exists already.
     */
    suspend fun createAdminAccount(
        person: AuthenticatedSession,
        username: String,
        password: String,
        confirmation: String,
        client: ClientAddress,
        deviceName: String,
    ): EnrolmentResult {
        accounts.loginLimiter.tryAcquire(client.limitKey)?.let { return failed("form", AuthRefusal.RateLimited, it) }
        if (!person.user.isTransitionalServerAdmin) return failed("form", AuthRefusal.NotFound)
        val minLength = PasswordPolicy.minLengthFor(adminAccount = true, accounts.admin.passwordMinLength())
        val problems = validate(username, ADMIN_ACCOUNT_NAME, password, confirmation, minLength)
        if (problems.isNotEmpty()) return EnrolmentResult.Failed(FieldRefusals.of(problems, minLength))
        val normalizedUsername = Usernames.normalize(username)!!
        val phc = hashOrNull(password) ?: return failed("form", AuthRefusal.Busy)
        val now = clock.now()
        val actor = Actor.Person(person.userId, person.sessionId)
        val result = database.transaction {
            val current = userById(person.userId)
            if (current?.isTransitionalServerAdmin != true || adminAccountExists()) return@transaction failed("form", AuthRefusal.NotFound)
            if (usernameTaken(normalizedUsername)) return@transaction failed("username", AuthRefusal.UsernameTaken)
            // An unused CLI setup link would create a second one: it stops working now.
            execute(
                "UPDATE one_time_links SET revoked_at = ? WHERE kind = ? AND user_id IS NULL AND used_at IS NULL AND revoked_at IS NULL",
                now.millis(), OneTimeLinkKind.Setup.code,
            )
            val admin = insertAdminAccount(normalizedUsername, ADMIN_ACCOUNT_NAME, actor, now)
            setPassword(admin.id, phc, now)
            val session = with(accounts.sessions) { insertSession(SessionKind.Browser, admin, deviceName, client, recentAuth = true) }
            EnrolmentResult.Created(userById(admin.id)!!, session)
        }
        if (result is EnrolmentResult.Created) afterAdminAccountChange()
        return result
    }

    /** True while the server's organization has no active Owner (a new server between setup steps 1 and 2). */
    suspend fun needsFirstOwner(): Boolean = database.transaction {
        val orgId = serverOrganizationIdOrNull()
        orgId == null || activeOwnersOf(orgId).isEmpty()
    }

    /**
     * New server setup step 2 (M9.7, ui-admin-merged.md §5; **no skip**): the admin account ([admin]) creates the first
     * person's own account (display name, username, password), which becomes the Owner of the server's organization
     * (created now). The migrated workspace of an M7 server becomes its personal workspace (A12 (21)). The new account is
     * signed in in this browser too ([EnrolmentResult.Created], a person's session; the admin cookie stays).
     * [AuthRefusal.NotFound] unless [admin] is the admin account and the organization has no active Owner yet.
     */
    suspend fun createFirstOwner(
        admin: AuthenticatedSession,
        username: String,
        displayName: String,
        password: String,
        confirmation: String,
        client: ClientAddress,
        deviceName: String,
    ): EnrolmentResult {
        accounts.loginLimiter.tryAcquire(client.limitKey)?.let { return failed("form", AuthRefusal.RateLimited, it) }
        if (!admin.user.isAdminAccount) return failed("form", AuthRefusal.NotFound)
        val minLength = accounts.admin.passwordMinLength()
        val problems = validate(username, displayName, password, confirmation, minLength)
        if (problems.isNotEmpty()) return EnrolmentResult.Failed(FieldRefusals.of(problems, minLength))
        val normalizedUsername = Usernames.normalize(username)!!
        val phc = hashOrNull(password) ?: return failed("form", AuthRefusal.Busy)
        val now = clock.now()
        val result = database.transaction {
            val orgId = serverOrganizationIdOrNull()
            if (orgId != null && activeOwnersOf(orgId).isNotEmpty()) return@transaction failed("form", AuthRefusal.NotFound)
            if (usernameTaken(normalizedUsername)) return@transaction failed("username", AuthRefusal.UsernameTaken)
            val person = insertUser(normalizedUsername, DisplayNames.normalize(displayName)!!, ServerRole.User, UserStatus.Active, now)
            becomeServerOrganizationOwner(person, now, accounts.config.serverName)
            accounts.migratedWorkspaceId?.let { workspaceId -> registerPersonalWorkspace(workspaceId, person.id, now) }
            setPassword(person.id, phc, now)
            val session = with(accounts.sessions) { insertSession(SessionKind.Browser, person, deviceName, client, recentAuth = true) }
            audit(Actor.Person(admin.userId, admin.sessionId), "account.created", now, "user", person.id.value, client.coarse, mapOf("firstOwner" to "true"))
            EnrolmentResult.Created(userById(person.id)!!, session)
        }
        if (result is EnrolmentResult.Created) accounts.organizations.reloadRoster()
        return result
    }

    /** A12 (21): the workspace that was this server's only one becomes [ownerId]'s personal workspace, same id. */
    private fun AccountsSql.registerPersonalWorkspace(workspaceId: String, ownerId: UserId, now: Instant) {
        execute(
            "INSERT OR IGNORE INTO workspaces(id, name, owner_kind, owner_id, created_at) VALUES (?, ?, ?, ?, ?)",
            workspaceId, MIGRATED_WORKSPACE_NAME, "user", ownerId.value, now.millis(),
        )
        execute("INSERT OR IGNORE INTO workspace_index(user_id, workspace_id, relation) VALUES (?, ?, ?)", ownerId.value, workspaceId, "member")
    }

    // ---- Invites (A5) ----

    /** `GET /invite/{token}`: what to show, or null for the invalid-link page. */
    suspend fun inviteView(token: String): InviteView? {
        val now = clock.now()
        return database.transaction {
            val link = validLink(OneTimeLinkKind.Invite, token, now) ?: return@transaction null
            InviteView(link.createdBy?.let { userById(it) }, link.payload.username, link.payload, link.expiresAt)
        }
    }

    /** `POST /invite/{token}` (A5): a new account (role User), signed in; a fixed username in the invite wins over [username]. */
    suspend fun acceptInvite(
        token: String,
        username: String,
        displayName: String,
        password: String,
        confirmation: String,
        client: ClientAddress,
        deviceName: String,
    ): EnrolmentResult {
        accounts.loginLimiter.tryAcquire(client.limitKey)?.let { return failed("form", AuthRefusal.RateLimited, it) }
        val now = clock.now()
        val view = inviteView(token) ?: return failed("form", AuthRefusal.LinkInvalid)
        val chosen = view.fixedUsername ?: username
        val minLength = accounts.admin.passwordMinLength()
        val problems = validate(chosen, displayName, password, confirmation, minLength)
        if (problems.isNotEmpty()) return EnrolmentResult.Failed(FieldRefusals.of(problems, minLength))
        val normalizedUsername = Usernames.normalize(chosen)!!
        if (database.transaction { usernameTaken(normalizedUsername) }) return failed("username", AuthRefusal.UsernameTaken)
        val phc = hashOrNull(password) ?: return failed("form", AuthRefusal.Busy)
        val result = database.transaction {
            val link = validLink(OneTimeLinkKind.Invite, token, now) ?: return@transaction failed("form", AuthRefusal.LinkInvalid)
            if (usernameTaken(normalizedUsername)) return@transaction failed("username", AuthRefusal.UsernameTaken)
            if (!consume(OneTimeLinkKind.Invite, token, now)) return@transaction failed("form", AuthRefusal.LinkInvalid)
            val guest = link.payload.guest
            // guest-accounts.md §3: a guest account joins no organization and gets no personal workspace (ever).
            val removeAfter = link.payload.removeAfter?.let(::instantOf)?.takeIf { guest && it > now }
            val user = insertUser(
                normalizedUsername, DisplayNames.normalize(displayName)!!, ServerRole.User, UserStatus.Active, now,
                accountType = if (guest) AccountType.Guest else AccountType.Member, removeAfter = removeAfter, invitedBy = link.createdBy,
            )
            if (!guest) joinServerOrganization(user, now, accounts.config.serverName)
            setPassword(user.id, phc, now)
            val session = with(accounts.sessions) { insertSession(SessionKind.Browser, user, deviceName, client, recentAuth = true) }
            audit(Actor.Person(user.id, session.sessionId), "invite.used", now, "oneTimeLink", link.id, client.coarse,
                mapOf("userId" to user.id.value) + (link.createdBy?.let { mapOf("invitedBy" to it.value) } ?: emptyMap()))
            if (guest) {
                audit(Actor.Person(user.id, session.sessionId), "account.signedUp", now, "user", user.id.value, client.coarse,
                    mapOf("status" to UserStatus.Active.name, "as" to "guest", "via" to "invite"))
            }
            EnrolmentResult.Created(userById(user.id)!!, session)
        }
        if (result is EnrolmentResult.Created) {
            accounts.organizations.reloadRoster()
            if (result.user.isGuestAccount) accounts.guests.reload()
        }
        if (result is EnrolmentResult.Created && !result.user.isGuestAccount && (view.payload.orgId != null || view.payload.workspaceId != null)) {
            onInviteAccepted(result.user.id, view.payload, view.invitedBy?.id)
        }
        val share = view.payload.share
        val inviter = view.invitedBy?.id
        if (result is EnrolmentResult.Created && result.user.isGuestAccount && share != null && inviter != null) {
            onGuestShareAccepted(result.user.id, share, inviter)
        }
        return result
    }

    // ---- Open sign-up (A5) ----

    /** True if `/signup` is open (off by default, A5); when false the page is the generic 404. */
    suspend fun isSignupOpen(): Boolean = accounts.admin.signupSettings().open

    /**
     * `POST /signup` (A5): with open sign-up on, a new account; in approval mode it waits ([EnrolmentResult.PendingApproval]).
     * At most 5 new accounts an hour per network ([AuthRefusal.SignupLimit]).
     */
    suspend fun signUp(
        username: String,
        displayName: String,
        password: String,
        confirmation: String,
        client: ClientAddress,
        deviceName: String,
    ): EnrolmentResult {
        val settings = accounts.admin.signupSettings()
        if (!settings.open) return failed("form", AuthRefusal.SignupClosed)
        accounts.loginLimiter.tryAcquire(client.limitKey)?.let { return failed("form", AuthRefusal.RateLimited, it) }
        val minLength = accounts.admin.passwordMinLength()
        val problems = validate(username, displayName, password, confirmation, minLength)
        if (problems.isNotEmpty()) return EnrolmentResult.Failed(FieldRefusals.of(problems, minLength))
        val normalizedUsername = Usernames.normalize(username)!!
        if (database.transaction { usernameTaken(normalizedUsername) }) return failed("username", AuthRefusal.UsernameTaken)
        accounts.signupLimiter.tryAcquire(client.limitKey)?.let { return failed("form", AuthRefusal.SignupLimit, it) }
        val phc = hashOrNull(password) ?: return failed("form", AuthRefusal.Busy)
        val now = clock.now()
        val result = database.transaction {
            if (usernameTaken(normalizedUsername)) return@transaction failed("username", AuthRefusal.UsernameTaken)
            val status = if (settings.approval) UserStatus.Pending else UserStatus.Active
            val user = insertUser(normalizedUsername, DisplayNames.normalize(displayName)!!, ServerRole.User, status, now)
            joinServerOrganization(user, now, accounts.config.serverName)
            setPassword(user.id, phc, now)
            audit(Actor.Person(user.id, null), "account.signedUp", now, "user", user.id.value, client.coarse, mapOf("status" to status.name))
            if (status == UserStatus.Pending) {
                EnrolmentResult.PendingApproval(user)
            } else {
                val session = with(accounts.sessions) { insertSession(SessionKind.Browser, user, deviceName, client, recentAuth = true) }
                EnrolmentResult.Created(userById(user.id)!!, session)
            }
        }
        accounts.organizations.reloadRoster()
        return result
    }

    /**
     * A new account from an invite link that allows new accounts (§7a GR6, ui-groups.md §4.2 "Create an account"): the
     * caller checked the link works, allows new accounts and the server lets organization and workspace admins invite new
     * users. Open sign-up and approval don't apply (the link's creator invited them); A5's limits do (5 accounts an hour
     * per network). Audited `account.signedUp` with `via: inviteLink`. One use of the link is counted in the same
     * transaction (a used-up link refuses with [AuthRefusal.LinkInvalid]); the caller then joins with `useSpent`.
     */
    suspend fun signUpThroughInviteLink(
        linkId: String,
        username: String,
        displayName: String,
        password: String,
        confirmation: String,
        client: ClientAddress,
        deviceName: String,
    ): EnrolmentResult {
        accounts.loginLimiter.tryAcquire(client.limitKey)?.let { return failed("form", AuthRefusal.RateLimited, it) }
        val minLength = accounts.admin.passwordMinLength()
        val problems = validate(username, displayName, password, confirmation, minLength)
        if (problems.isNotEmpty()) return EnrolmentResult.Failed(FieldRefusals.of(problems, minLength))
        val normalizedUsername = Usernames.normalize(username)!!
        if (database.transaction { usernameTaken(normalizedUsername) }) return failed("username", AuthRefusal.UsernameTaken)
        accounts.signupLimiter.tryAcquire(client.limitKey)?.let { return failed("form", AuthRefusal.SignupLimit, it) }
        val phc = hashOrNull(password) ?: return failed("form", AuthRefusal.Busy)
        val now = clock.now()
        // A Guest link (Member | Guest, 2026-12-01): a guest account invited by the link's creator (so it counts against
        // their guests per member), no organization, no personal workspace, removed after the link's days.
        val link = accounts.inviteLinks.link(linkId) ?: return failed("form", AuthRefusal.LinkInvalid)
        val guest = link.payload.makesGuests
        val result = database.transaction {
            if (usernameTaken(normalizedUsername)) return@transaction failed("username", AuthRefusal.UsernameTaken)
            // Security review L2: the use is spent with the account, so racing sign-ups can't overrun max_uses.
            if (!with(accounts.inviteLinks) { spendUse(linkId, now) }) return@transaction failed("form", AuthRefusal.LinkInvalid)
            val user = if (guest) {
                insertUser(
                    normalizedUsername, DisplayNames.normalize(displayName)!!, ServerRole.User, UserStatus.Active, now,
                    accountType = AccountType.Guest, removeAfter = link.payload.removeAfterDays?.let { now + it.days }, invitedBy = link.createdBy,
                )
            } else {
                insertUser(normalizedUsername, DisplayNames.normalize(displayName)!!, ServerRole.User, UserStatus.Active, now).also { joinServerOrganization(it, now, accounts.config.serverName) }
            }
            setPassword(user.id, phc, now)
            val detail = mapOf("status" to UserStatus.Active.name, "via" to "inviteLink", "link" to linkId) + (if (guest) mapOf("as" to "guest") else emptyMap())
            audit(Actor.Person(user.id, null), "account.signedUp", now, "user", user.id.value, client.coarse, detail)
            val session = with(accounts.sessions) { insertSession(SessionKind.Browser, user, deviceName, client, recentAuth = true) }
            EnrolmentResult.Created(userById(user.id)!!, session)
        }
        accounts.organizations.reloadRoster()
        if (guest && result is EnrolmentResult.Created) accounts.guests.reload()
        return result
    }

    // ---- Reset links (A6) ----

    /** `GET /reset/{token}`: whose password and who made the link, or null for the invalid-link page. */
    suspend fun resetView(token: String): ResetView? {
        val now = clock.now()
        return database.transaction {
            val link = validLink(OneTimeLinkKind.Reset, token, now) ?: return@transaction null
            val account = link.userId?.let { userById(it) }?.takeIf { it.status == UserStatus.Active } ?: return@transaction null
            ResetView(account, link.createdBy?.let { userById(it) }, link.expiresAt)
        }
    }

    /**
     * `POST /reset/{token}` (A6 (13)): sets a new password, signs the account out everywhere ([SessionEndReason.PasswordChanged]),
     * and clears its delay. TOTP stays as it is (resetting it is a separate admin action). The user then signs in.
     */
    suspend fun completeReset(token: String, password: String, confirmation: String, client: ClientAddress): ResetResult {
        accounts.loginLimiter.tryAcquire(client.limitKey)?.let { return ResetResult.Failed(FieldRefusals(mapOf("form" to AuthRefusal.RateLimited)), it) }
        val now = clock.now()
        val view = resetView(token) ?: return ResetResult.Failed(FieldRefusals(mapOf("form" to AuthRefusal.LinkInvalid)))
        val problems = LinkedHashMap<String, AuthRefusal>()
        val minLength = accounts.admin.passwordMinLengthFor(view.account)
        PasswordPolicy.check(password, view.account.username, minLength)?.let { problems["password"] = it }
        if (confirmation != password) problems["confirm"] = AuthRefusal.PasswordsDiffer
        if (problems.isNotEmpty()) return ResetResult.Failed(FieldRefusals.of(problems, minLength))
        val phc = hashOrNull(password) ?: return ResetResult.Failed(FieldRefusals(mapOf("form" to AuthRefusal.Busy)))
        val (result, revoked) = database.transaction {
            val link = validLink(OneTimeLinkKind.Reset, token, now)
            if (link?.userId == null || !consume(OneTimeLinkKind.Reset, token, now)) {
                return@transaction ResetResult.Failed(FieldRefusals(mapOf("form" to AuthRefusal.LinkInvalid))) to emptyList()
            }
            setPassword(link.userId, phc, now)
            audit(Actor.Person(link.userId, null), "password.reset", now, "user", link.userId.value, client.coarse, mapOf("linkId" to link.id))
            val revoked = with(accounts.sessions) {
                revokeAllInTransaction(link.userId, SessionEndReason.PasswordChanged, Actor.Person(link.userId, null), null, null, now)
            }
            // Security review 2026-11-28 O3: a reset ends the account's OAuth connections too.
            with(accounts.oauth) { revokeConnectionsOfOwner(link.userId, Actor.Person(link.userId, null), now) }
            ResetResult.Done(userById(link.userId)!!) to revoked
        }
        accounts.sessions.evict(revoked.toSet())
        return result
    }

    // ---- Shared ----

    /** [minLength]: the password's minimum ([PasswordPolicy.minLengthFor]: the admin account's or people's). */
    private fun validate(username: String, displayName: String, password: String, confirmation: String, minLength: Int): Map<String, AuthRefusal> {
        val problems = LinkedHashMap<String, AuthRefusal>()
        val normalized = Usernames.normalize(username)
        if (normalized == null) problems["username"] = AuthRefusal.UsernameInvalid
        if (DisplayNames.normalize(displayName) == null) problems["displayName"] = AuthRefusal.DisplayNameInvalid
        PasswordPolicy.check(password, normalized, minLength)?.let { problems["password"] = it }
        if (confirmation != password) problems["confirm"] = AuthRefusal.PasswordsDiffer
        return problems
    }

    private suspend fun hashOrNull(password: String): String? = try {
        accounts.hasher.hash(password)
    } catch (busy: HasherBusyException) {
        null
    }

    private fun failed(field: String, refusal: AuthRefusal, retryAfter: Duration? = null) =
        EnrolmentResult.Failed(FieldRefusals(mapOf(field to refusal)), retryAfter)

    companion object {
        /** The registry name of the workspace an M7 server held (A12); the workspace's own settings keep its real name. */
        const val MIGRATED_WORKSPACE_NAME = "Personal"

        /** The admin account's display name (M9.7): its forms ask only for a username and a password. */
        const val ADMIN_ACCOUNT_NAME = "Admin"
    }
}
