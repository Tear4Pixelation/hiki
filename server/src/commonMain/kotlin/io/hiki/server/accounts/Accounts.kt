package io.hiki.server.accounts

import io.hiki.core.access.UserId
import io.hiki.core.model.newUuidV7
import io.hiki.core.sql.SqlRow
import io.hiki.server.crypto.Argon2Cost
import io.hiki.server.notifications.InAppNotifier
import io.hiki.server.crypto.hmacSha256
import io.hiki.server.crypto.secureRandomBytes
import io.hiki.server.crypto.sha256
import io.hiki.server.crypto.toHex
import io.ktor.http.Url
import io.ktor.http.hostWithPortIfSpecified
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.concurrent.atomics.AtomicBoolean
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.io.encoding.Base64
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/**
 * Hosted mode's identity settings (accounts.md A36). [publicOrigin] is `HIKI_PUBLIC_ORIGIN`; [trustedProxies] is
 * `HIKI_TRUSTED_PROXIES` (A4, A35); [passwordCost] is A1's Argon2id cost (tests lower it).
 */
data class AccountsConfig(
    val publicOrigin: String,
    val trustedProxies: Set<String> = emptySet(),
    val passwordCost: Argon2Cost = Argon2Cost.DEFAULT,
    /** Shown on pages and in authenticator apps ("Hiki <name>"), and in `/health`. Default: the origin's host. */
    val serverName: String = Url(publicOrigin).hostWithPortIfSpecified,
) {
    /** Cookies get `Secure` and the `__Host-` prefix only over https (A3); http needs `HIKI_ALLOW_INSECURE=1` (A35). */
    val secureCookies: Boolean get() = publicOrigin.startsWith("https://")
}

/**
 * Lifetimes and limits of A2–A6, in one place. "Proposed" values from accounts.md are used as written.
 */
/** How long audit events are kept (A34). */
val AUDIT_RETENTION: kotlin.time.Duration = 365.days

object AccountLimits {
    /** A3 (8): browser sessions idle out after 7 days, end after 30; server admins' browser sessions idle out after 12 h. */
    val BROWSER_IDLE = 7.days
    val BROWSER_ABSOLUTE = 30.days
    val ADMIN_BROWSER_IDLE = 12.hours

    /** A3 (8): app sessions idle out after 90 days, have no absolute end, rotate every 7 days with a 60 s grace. */
    val APP_IDLE = 90.days
    val APP_ROTATE_AFTER = 7.days
    val ROTATION_GRACE = 60.seconds

    /** "No absolute end", stored as this far in the future. */
    val NO_END = (100 * 365).days

    /** A31 (55): dangerous actions need a password entry within the last 10 minutes. */
    val RECENT_AUTH = 10.minutes

    /** A2: the second step of a sign-in must follow within 5 minutes and 5 attempts. */
    val CHALLENGE_LIFETIME = 5.minutes
    const val CHALLENGE_ATTEMPTS = 5

    /** A36: the one-time code the browser hands the app is valid for 60 s, once. */
    val APP_CODE_LIFETIME = 60.seconds

    /**
     * A5: invites default to 7 days, at most 30. A6: reset links last 24 h. Setup links of accounts an admin created last
     * 7 days (security review 2026-11-28 L7; they used to last until used); the first admin's link lasts until used
     * (A12: a new one is printed at every start while it's needed).
     */
    val INVITE_DEFAULT = 7.days
    val INVITE_MAX = 30.days
    val RESET_LINK = 24.hours
    val SETUP_LINK = 7.days

    /** A2: ten recovery codes of 16 base32 characters (80 bits). */
    const val RECOVERY_CODES = 10

    /** A3: validated sessions are cached this long; `last_seen_at` is written at most this often per session. */
    val SESSION_CACHE_TTL = 60.seconds
    const val SESSION_CACHE_SIZE = 1_000
}

/** Server settings in `server_settings` that the identity code reads (A5, A2, A31). Values are "true"/"false" or names. */
object AccountSettings {
    const val SIGNUP_OPEN = "signup.open"
    const val SIGNUP_APPROVAL = "signup.approval"
    const val ADMINS_MAY_INVITE = "invites.orgAndWorkspaceAdmins"

    /** Stored, not enforced yet (A2: "Require 2FA for: nobody | admins | everyone", later). */
    const val REQUIRE_TWO_FACTOR = "twoFactor.requiredFor"

    /** People's minimum password length, one of [PasswordPolicy.MIN_LENGTH_CHOICES] (default 8; 2026-12-01). */
    const val PASSWORD_MIN_LENGTH = "password.minLength"
}

/**
 * The identity backend of hosted mode (accounts.md A1–A7, A12, A36; milestone M8.4a): one `accounts.db`, the password
 * hasher, the per-network limits, and the services the routes and the admin panel use:
 *
 * - [sessions]: browser and app sessions, rotation with reuse detection, revocation, lists (A3);
 * - [signIn]: the password step, the second step, re-authentication, password changes (A1, A2, A4);
 * - [enrolment]: the setup link and first run, invites, open sign-up, reset links (A5, A6, A12);
 * - [twoFactor]: optional TOTP with recovery codes (A2);
 * - [appSignIn]: `/login/app` with PKCE and the token exchange (A36);
 * - [admin]: the user, session, invite and setting queries and actions of `/admin` (A31) and the CLI (A6).
 *
 * Local mode (the desktop's in-process server, a server without `HIKI_PUBLIC_ORIGIN`) never creates this.
 */
@OptIn(ExperimentalAtomicApi::class)
class Accounts internal constructor(
    val database: AccountsDatabase,
    val config: AccountsConfig,
    internal val clock: Clock,
    serverSecret: ByteArray,
    val hasher: PasswordHasher = PasswordHasher(config.passwordCost),
) : AutoCloseable {
    internal val keys = DerivedKeys(serverSecret)
    internal val loginLimiter = AttemptLimiter.forLogins(clock)
    internal val signupLimiter = AttemptLimiter.forSignups(clock)
    /** The Inbox's late-bound parts: page access and titles from the workspaces, socket pushes (notifications-api.md). */
    val inboxHooks = io.hiki.server.notifications.InboxHooks()

    /** Following and muting (notifications-api.md §6). */
    val subscriptions = io.hiki.server.notifications.SubscriptionStore(database, clock)

    /** The notifier seam (A6, notifications-api.md §1): every producer calls it after its commit. */
    val notifier: InAppNotifier = InAppNotifier(database, clock, inboxHooks, subscriptions)

    /** The Inbox's reads and state changes (notifications-api.md §8). */
    val inbox = io.hiki.server.notifications.InboxService(database, clock, inboxHooks)
    val sessions = SessionService(this)
    val signIn = SignInService(this)
    val enrolment = EnrolmentService(this)
    val twoFactor = TwoFactorService(this)
    val appSignIn = AppSignInService(this)
    val admin = AccountAdmin(this)

    /** The workspace registry's `accounts.db` side (A9, A11): registry rows and `workspace_index` (M8.4b). */
    val workspaces = WorkspaceDirectory(this)

    /** Organizations, their members and roles, settings, template shares (A8, A26, A32; M8.6). */
    val organizations = OrgDirectory(this)

    /** Share links: conditions, sealed tokens, kept links, anonymous link sessions (A24, A25; M8.5). */
    val links = ShareLinks(this)

    /** Groups, their members and managers, organization blocks (accounts.md §7a; M8.7). */
    val groups = GroupDirectory(this)

    /** The one entry point of group membership writes, with its actor rule for SSO and SCIM (§7a GR9; M8.7 GR-M7). */
    val groupService = GroupService(this)

    /** Invite links of organizations and workspaces and their uses (accounts.md §7a GR6; M8.7 GR-M5). */
    val inviteLinks = InviteLinkDirectory(this)

    /** The user's own hidden and seen state (accounts.md §7a GR5; M8.7 GR-M6). */
    val consent = ConsentDirectory(this)

    /** The user's own preferences that follow the account (ui-settings.md §8.2: the font theme now). */
    val preferences = PreferenceDirectory(this)

    /** The user's own words, turned-off rules and languages of the spell checker (ui-settings.md §8.2a). */
    val spelling = SpellingDirectory(this)

    /** Personal agents and their keys (accounts.md 17; M9.4). */
    val agents = AgentDirectory(this)

    /** OAuth for the MCP endpoint: clients, consents (connections), codes and tokens (M9.8, accounts.md "MCP" → "OAuth"). */
    val oauth = OAuthService(this)

    /** Guest accounts (docs/guest-accounts.md): the in-memory set the access core caps, invites, expiry, conversion. */
    val guests = GuestAccounts(this)

    /** The durable job table (docs/scheduler.md §3.1); the runner is the module's ([io.hiki.server.scheduler.JobRunner]). */
    val jobs = io.hiki.server.scheduler.ScheduledJobs(database, clock)

    /** Reminders (docs/scheduler.md §2): scheduled on commit, fired by the runner into the Inbox. */
    val reminders = io.hiki.server.scheduler.Reminders(this)

    /** Link opens per ISO week (docs/scheduler.md §4.1): no identity, 13 weeks. */
    val linkUsage = io.hiki.server.checks.LinkUsage(database, clock)

    /** The daily checks (docs/scheduler.md §4): findings, Inbox items, actions. */
    val checks = io.hiki.server.checks.ScheduledChecks(this)

    /** The workspace a first admin's setup registers as their personal workspace (A12); null in tests without one. */
    internal var migratedWorkspaceId: String? = null

    /** True if this data directory ran in local mode before (it had `server-token`): setup says the workspace is kept (A12). */
    internal var upgradedFromLocal: Boolean = false

    /** The server image (ui-login.md "Server image"), in the data directory; set by [startHostedAccounts], null in service tests. */
    var serverIcon: ServerIconStore? = null

    /** Called after the first server admin exists (A12: stop accepting `server-token`, rename it). */
    internal var onFirstAdmin: suspend () -> Unit = {}

    /** True until the first server admin exists (A12): every API answers 503 `setupRequired`, `/login` explains. */
    suspend fun isSetupRequired(): Boolean {
        // Once an admin exists it stays so (the last admin can't be removed, A31): no query per request after that.
        if (setupDone.load()) return false
        val required = database.transaction { activeAdminCount() == 0L }
        if (!required) setupDone.store(true)
        return required
    }

    @OptIn(ExperimentalAtomicApi::class)
    private val setupDone = AtomicBoolean(false)

    suspend fun user(userId: UserId): User? = database.transaction { userById(userId) }

    /**
     * The **person's** account named [username] (sharing, members, groups, invites): the admin account (M9.7) is never
     * found here, so it can't be added to anything that reaches content. [accountByUsername] finds any account.
     */
    suspend fun userByUsername(username: String): User? = accountByUsername(username)?.takeIf { !it.isAdminAccount }

    /** Any account named [username], the admin account included (the CLI's reset link and 2FA reset). */
    suspend fun accountByUsername(username: String): User? {
        val normalized = Usernames.normalize(username) ?: return null
        return database.transaction { userByUsername(normalized) }
    }

    /** The admin account (M9.7), or null while the server has none. */
    suspend fun adminAccount(): User? = database.transaction { adminAccount() }

    /**
     * The user who owns [workspaceId] (`workspaces.owner_kind = 'user'`), or null: after A12's migration, the first admin
     * owns the server's one workspace. **Seam (M8.3):** hosted mode's [io.hiki.server.AccountPrincipals] resolves them
     * as the workspace's Admin.
     */
    suspend fun workspaceOwner(workspaceId: String): UserId? = database.transaction {
        queryOne("SELECT owner_id FROM workspaces WHERE id = ? AND owner_kind = 'user' AND deleted_at IS NULL", workspaceId) { UserId(it.text(0)) }
    }

    /** Removes what has run out: second-step challenges, app codes and requests, and sessions that ended more than 90 days ago. */
    suspend fun maintenance() {
        val now = clock.now().toEpochMilliseconds()
        val longAgo = (clock.now() - 90.days).toEpochMilliseconds()
        database.transaction {
            execute("DELETE FROM login_challenges WHERE expires_at <= ?", now)
            execute("DELETE FROM app_codes WHERE expires_at <= ?", now)
            // Anyone may open `/login/app` (rate limited per network): unanswered requests must not pile up (deploy.md S10).
            execute("DELETE FROM app_requests WHERE expires_at <= ?", now)
            val ended = "SELECT id FROM sessions WHERE COALESCE(revoked_at, MIN(expires_at, idle_expires_at)) < ?"
            execute("DELETE FROM retired_session_secrets WHERE session_id IN ($ended)", longAgo)
            execute("DELETE FROM sessions WHERE id IN ($ended)", longAgo)
            // Anonymous link sessions leave sooner: anyone can make them (security review 2026-11-28 L1).
            val linkCutoff = (clock.now() - LinkLimits.ENDED_SESSION_RETENTION).toEpochMilliseconds()
            val endedLink = "SELECT id FROM sessions WHERE kind = '${SessionKind.Link.name}' AND COALESCE(revoked_at, MIN(expires_at, idle_expires_at)) < ?"
            execute("DELETE FROM link_unlocks WHERE session_id IN ($endedLink)", linkCutoff)
            execute("DELETE FROM retired_session_secrets WHERE session_id IN ($endedLink)", linkCutoff)
            execute("DELETE FROM sessions WHERE id IN ($endedLink)", linkCutoff)
            // M9.8: run-out OAuth requests, codes and tokens; expired client documents, unused registrations.
            with(oauth) { maintenance(clock.now()) }
            // A34: the audit log is kept for one year.
            execute("DELETE FROM audit_events WHERE at < ?", (clock.now() - AUDIT_RETENTION).toEpochMilliseconds())
        }
        // Revoked share links are kept 30 days for Restore (A24 "Revoked links").
        links.purgeRevoked()
        // docs/scheduler.md §4.1: link opens are kept 13 weeks, and go with their link.
        linkUsage.prune()
        // The Inbox's retention (notifications-api.md §7): its own transactions, so the sockets hear of what went.
        notifier.maintenance()
    }

    override fun close() = database.close()

    /** Forgets cached state read from `accounts.db` (a whole-server restore replaced it, A33). */
    internal suspend fun forgetCachedState() {
        sessions.evictAll()
        organizations.reloadRoster()
        groups.reload()
        agents.evictAll()
        guests.reload()
        setupDone.store(false)
        serverIcon?.reload()
    }

    companion object {
        /** Opens `accounts.db` in [dataDirectory] (A11). [serverSecret] is `server-secret.key` (A2, A18). */
        fun open(dataDirectory: String, config: AccountsConfig, serverSecret: ByteArray, clock: Clock = Clock.System): Accounts =
            Accounts(AccountsDatabase.open(dataDirectory), config, clock, serverSecret)
    }
}

/** Keys derived from `server-secret.key` for one purpose each (HMAC-SHA256 as a KDF), so no two uses share a key. */
internal class DerivedKeys(serverSecret: ByteArray) {
    /** XChaCha20-Poly1305 key of TOTP secrets at rest (A2). */
    val totpSecrets: ByteArray = hmacSha256(serverSecret, "hiki/totp-secrets/v1".encodeToByteArray())

    /** HMAC key of pre-session form tokens (CSRF on `/login`, `/setup`, `/invite`, `/signup`, `/reset`). */
    val formTokens: ByteArray = hmacSha256(serverSecret, "hiki/form-tokens/v1".encodeToByteArray())

    /** XChaCha20-Poly1305 key of share link tokens kept sealed beside their hash (G-SH1). */
    val linkTokens: ByteArray = linkTokenKey(serverSecret)

    /** HMAC key of the pending-link cookie of a signed-out holder (A25 step 2). */
    val pendingLinks: ByteArray = pendingLinkKey(serverSecret)

    /** HMAC key of the MCP endpoint's handles (M9.5): cursors, page versions, `create_page` request ids. */
    val mcpHandles: ByteArray = hmacSha256(serverSecret, "hiki/mcp-handles/v1".encodeToByteArray())

    /** HMAC key of the known-device cookie that skips an account's sign-in delay (security review 2026-11-28 O2). */
    val knownDevices: ByteArray = hmacSha256(serverSecret, "hiki/known-devices/v1".encodeToByteArray())

    /** HMAC key of a custom address's HTTPS probe answer (docs/publish.md §11.3): proves this server answered. */
    val addressProbes: ByteArray = hmacSha256(serverSecret, "hiki/address-probes/v1".encodeToByteArray())
}

internal val base64Url = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)

/** A new secret: 32 CSPRNG bytes, base64url without padding (43 characters). Session secrets, tokens, codes. */
internal fun newSecret(): String = base64Url.encode(secureRandomBytes(32))

/** How secrets are stored: SHA-256, lowercase hex (high-entropy secrets need no salt or slow hash). */
internal fun hashSecret(secret: String): String = sha256(secret.encodeToByteArray()).toHex()

internal fun Instant.millis(): Long = toEpochMilliseconds()

internal fun instantOf(millis: Long): Instant = Instant.fromEpochMilliseconds(millis)

internal fun instantOrNull(millis: Long?): Instant? = millis?.let(::instantOf)

// ---- Shared SQL on users and credentials ----

internal const val USER_COLUMNS =
    "id, username, display_name, server_role, status, created_at, password_changed_at, last_login_at, kind, account_type, remove_after, invited_by"

/** How many columns [USER_COLUMNS] reads (queries that select more read theirs from this index on). */
internal const val USER_COLUMN_COUNT: Int = 12

internal fun readUser(row: SqlRow, offset: Int = 0): User = User(
    id = UserId(row.text(offset)),
    username = row.text(offset + 1),
    displayName = row.text(offset + 2),
    serverRole = ServerRole.valueOf(row.text(offset + 3)),
    status = UserStatus.valueOf(row.text(offset + 4)),
    createdAt = instantOf(row.long(offset + 5)),
    passwordChangedAt = instantOrNull(row.longOrNull(offset + 6)),
    lastLoginAt = instantOrNull(row.longOrNull(offset + 7)),
    kind = AccountKind.ofWire(row.text(offset + 8)),
    accountType = AccountType.ofWire(row.text(offset + 9)),
    removeAfter = instantOrNull(row.longOrNull(offset + 10)),
    invitedBy = row.textOrNull(offset + 11)?.let(::UserId),
)

internal fun AccountsSql.userById(userId: UserId): User? =
    queryOne("SELECT $USER_COLUMNS FROM users WHERE id = ?", userId.value) { readUser(it) }

internal fun AccountsSql.userByUsername(normalizedUsername: String): User? =
    queryOne("SELECT $USER_COLUMNS FROM users WHERE username = ?", normalizedUsername) { readUser(it) }

internal fun AccountsSql.usernameTaken(normalizedUsername: String): Boolean =
    count("SELECT COUNT(*) FROM users WHERE username = ?", normalizedUsername) > 0

internal fun AccountsSql.activeAdminCount(): Long =
    count("SELECT COUNT(*) FROM users WHERE server_role = ? AND status = ?", ServerRole.Admin.name, UserStatus.Active.name)

internal fun AccountsSql.insertUser(
    username: String,
    displayName: String,
    role: ServerRole,
    status: UserStatus,
    now: Instant,
    kind: AccountKind = AccountKind.Person,
    accountType: AccountType = AccountType.Member,
    removeAfter: Instant? = null,
    invitedBy: UserId? = null,
): User {
    val user = User(
        UserId(newUuidV7()), username, displayName, role, status, now, passwordChangedAt = null, lastLoginAt = null, kind = kind,
        accountType = accountType, removeAfter = removeAfter, invitedBy = invitedBy,
    )
    execute(
        """INSERT INTO users(id, username, display_name, server_role, status, created_at, kind, account_type, remove_after, invited_by)
           VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
        user.id.value, username, displayName, role.name, status.name, now.millis(), kind.wireName, accountType.wireName,
        removeAfter?.millis(), invitedBy?.value,
    )
    return user
}

/** The admin account (M9.7, accounts.md item 19), or null while the server has none (before setup, or in transition). */
internal fun AccountsSql.adminAccount(): User? =
    queryOne("SELECT $USER_COLUMNS FROM users WHERE kind = ? AND status != 'Deleted' ORDER BY created_at LIMIT 1", AccountKind.Admin.wireName) { readUser(it) }

internal fun AccountsSql.adminAccountExists(): Boolean =
    count("SELECT COUNT(*) FROM users WHERE kind = ? AND status != 'Deleted'", AccountKind.Admin.wireName) > 0

/**
 * Moves the server role off every person's account (M9.7: people never hold it once the admin account exists). Their
 * memberships, organization roles and workspaces stay. Audited `user.roleChanged` per account; returns their ids.
 */
internal fun AccountsSql.retireTransitionalServerAdmins(actor: Actor, now: Instant): List<UserId> {
    val holders = query(
        "SELECT id FROM users WHERE kind = ? AND server_role = ?", AccountKind.Person.wireName, ServerRole.Admin.name,
    ) { UserId(it.text(0)) }
    for (holder in holders) {
        execute("UPDATE users SET server_role = ? WHERE id = ?", ServerRole.User.name, holder.value)
        audit(actor, "user.roleChanged", now, "user", holder.value, detail = mapOf("role" to ServerRole.User.name, "reason" to "adminAccount"))
    }
    return holders
}

/** Credential kinds (A7): `password` (PHC), `totp`, `totp_pending` (enrolment not confirmed), `recovery` (one per code). */
internal object CredentialKind {
    const val PASSWORD = "password"
    const val TOTP = "totp"
    const val TOTP_PENDING = "totp_pending"
    const val RECOVERY = "recovery"
}

internal fun AccountsSql.passwordHashOf(userId: UserId): String? =
    queryOne("SELECT data FROM credentials WHERE user_id = ? AND kind = ?", userId.value, CredentialKind.PASSWORD) { it.text(0) }

/** Replaces the user's password credential with [phc] and records the change. */
internal fun AccountsSql.setPassword(userId: UserId, phc: String, now: Instant) {
    execute("DELETE FROM credentials WHERE user_id = ? AND kind = ?", userId.value, CredentialKind.PASSWORD)
    execute(
        "INSERT INTO credentials(id, user_id, kind, data, created_at) VALUES (?, ?, ?, ?, ?)",
        newUuidV7(), userId.value, CredentialKind.PASSWORD, phc, now.millis(),
    )
    execute(
        "UPDATE users SET password_changed_at = ?, failed_logins = 0, next_attempt_at = NULL WHERE id = ?",
        now.millis(), userId.value,
    )
    // An account with a password has no use for its setup link any more (security review 2026-11-28 L7: an unused one
    // survived a password set through a reset link).
    execute(
        "UPDATE one_time_links SET revoked_at = ? WHERE kind = ? AND user_id = ? AND used_at IS NULL AND revoked_at IS NULL",
        now.millis(), OneTimeLinkKind.Setup.code, userId.value,
    )
}

internal fun AccountsSql.hasTotp(userId: UserId): Boolean =
    count("SELECT COUNT(*) FROM credentials WHERE user_id = ? AND kind = ?", userId.value, CredentialKind.TOTP) > 0

// ---- Audit (A34) ----

/**
 * Writes an audit event in the caller's transaction (A34: every action writes its event before its response).
 * [detail] never holds secrets, passwords, page titles or text.
 */
internal fun AccountsSql.audit(
    actor: Actor,
    action: String,
    now: Instant,
    targetKind: String? = null,
    targetId: String? = null,
    ipCoarse: String? = null,
    detail: Map<String, String> = emptyMap(),
    /** The organization the event belongs to (its admins' audit log, A34); null for server-level events. */
    orgId: String? = null,
    /** The workspace the event is about, when it is about one. */
    workspaceId: String? = null,
) {
    val (actorKind, actorUser, actorSession) = when (actor) {
        is Actor.Person -> Triple("user", actor.userId.value, actor.sessionId)
        Actor.Cli -> Triple("cli", null, null)
        Actor.System -> Triple("system", null, null)
        is Actor.Agent -> Triple("agent", actor.ownerUserId.value, null)
    }
    val detailJson = Json.encodeToString(JsonObject.serializer(), JsonObject(detail.mapValues { JsonPrimitive(it.value) }))
    execute(
        """INSERT INTO audit_events(at, actor_user_id, actor_session_id, actor_kind, ip_coarse, action, target_kind,
           target_id, detail_json, org_id, workspace_id) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
        now.millis(), actorUser, actorSession, actorKind, ipCoarse, action, targetKind, targetId, detailJson, orgId, workspaceId,
    )
    // A34: also on stdout (after the commit, by AccountsDatabase.transaction). The same fields as the row, never more.
    val line = linkedMapOf<String, kotlinx.serialization.json.JsonElement>(
        "audit" to JsonPrimitive(action), "at" to JsonPrimitive(now.toString()), "actorKind" to JsonPrimitive(actorKind),
    )
    actorUser?.let { line["actorUserId"] = JsonPrimitive(it) }
    targetKind?.let { line["targetKind"] = JsonPrimitive(it) }
    targetId?.let { line["targetId"] = JsonPrimitive(it) }
    orgId?.let { line["orgId"] = JsonPrimitive(it) }
    workspaceId?.let { line["workspaceId"] = JsonPrimitive(it) }
    ipCoarse?.let { line["ip"] = JsonPrimitive(it) }
    if (detail.isNotEmpty()) line["detail"] = JsonObject(detail.mapValues { JsonPrimitive(it.value) })
    auditLines += Json.encodeToString(JsonObject.serializer(), JsonObject(line))
}

/** One audit event as the admin panel's audit page reads it (M8.8 builds the page; the rows exist from M8.4a). */
data class AuditEvent(
    val at: Instant,
    val actorKind: String,
    val actorUserId: String?,
    val action: String,
    val targetKind: String?,
    val targetId: String?,
    val ipCoarse: String?,
    val detailJson: String,
)
