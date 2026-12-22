package io.hiki.server.accounts

import io.hiki.core.access.UserId
import kotlinx.serialization.Serializable
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * A server-level role (accounts.md A30). Since M9.7 (accounts.md item 19) only the **admin account** holds [Admin];
 * a person's account holds it only transitionally (a server set up before M9.7, until its admin account exists).
 */
enum class ServerRole { Admin, User }

/**
 * What an account is (M9.7, accounts.md item 19). [Person]: a person's own account (workspaces, organization roles,
 * the app). [Admin]: **the admin account** that runs the server: no personal workspace, no organization membership,
 * never content; it signs in only to `/admin`, with its own cookie scoped to `/admin`. A server has at most one.
 */
enum class AccountKind(val wireName: String) {
    Person("person"),
    Admin("admin"),
    ;

    companion object {
        fun ofWire(value: String): AccountKind = entries.firstOrNull { it.wireName == value } ?: Person
    }
}

/**
 * Whether an account is a guest account (docs/guest-accounts.md §1, `users.account_type`): [Guest] came from a guest
 * invite: never an organization member by itself, no personal workspace, no workspace creation, capped at Can edit /
 * Editor. [Member] is every other account (people's accounts from before, the admin account).
 */
enum class AccountType(val wireName: String) {
    Member(io.hiki.core.accounts.AccountTypes.MEMBER),
    Guest(io.hiki.core.accounts.AccountTypes.GUEST),
    ;

    companion object {
        fun ofWire(value: String?): AccountType = entries.firstOrNull { it.wireName == value } ?: Member
    }
}

/**
 * An account's state (A1). [Pending]: signed up while sign-up needs approval (A5), can't sign in until an admin
 * approves. [Disabled]: by a server admin; can't sign in, every session revoked. [Deleted]: a tombstone that keeps the
 * id and the username reserved; no credentials, no sessions.
 */
enum class UserStatus { Active, Pending, Disabled, Deleted }

/** What a session is for (A3). [Link] sessions belong to M8.5; the table and the kind exist now. */
enum class SessionKind { Browser, App, Link }

/** An account (A1). Never carries credentials. */
data class User(
    val id: UserId,
    /** Unique, normalized ([Usernames.normalize]): what people type to sign in and to share with you. */
    val username: String,
    val displayName: String,
    val serverRole: ServerRole,
    val status: UserStatus,
    val createdAt: Instant,
    val passwordChangedAt: Instant?,
    val lastLoginAt: Instant?,
    /** M9.7: a person's account or the admin account. */
    val kind: AccountKind = AccountKind.Person,
    /** Guest accounts (guest-accounts.md §10): fixed at sign-up, changed only by Make member. */
    val accountType: AccountType = AccountType.Member,
    /** A guest account's remove-after date: the daily job disables it then (★Q6); null: none. */
    val removeAfter: Instant? = null,
    /** Who made the invite this account came from; null for older accounts and other ways in. */
    val invitedBy: UserId? = null,
) {
    /** True for a guest account (guest-accounts.md): see [AccountType.Guest]. */
    val isGuestAccount: Boolean get() = accountType == AccountType.Guest

    /** True for the admin account (M9.7): it runs the server and never reaches content, the app, sync or MCP. */
    val isAdminAccount: Boolean get() = kind == AccountKind.Admin

    /** True for a person's account that still holds the server role from before M9.7 (until the admin account exists). */
    val isTransitionalServerAdmin: Boolean get() = kind == AccountKind.Person && serverRole == ServerRole.Admin

    /** The name other people see for this account ([ShownNames.of]): "Name (deleted)" once it is a tombstone. */
    val shownName: String get() = ShownNames.of(displayName, status)
}

/**
 * The name an account is shown under to other people (guest-accounts.md §8, replacing G17's "Deleted user"): its
 * display name, and for a deleted account (a tombstone keeps its display name) "Name (deleted)", so what it wrote
 * (comments, inbox items, member lists, conflict copies) stays under the author's name. Any account type.
 */
object ShownNames {
    const val DELETED_SUFFIX = " (deleted)"

    /**
     * What "Also erase the name" (★Q11) leaves as the display name of a deleted account: it is shown as is (no
     * "(deleted)" suffix), and nothing else keeps the old name but the audit log's ids.
     */
    const val ERASED_NAME = "Former user"

    fun of(displayName: String, status: UserStatus): String = when {
        status != UserStatus.Deleted -> displayName
        displayName == ERASED_NAME -> ERASED_NAME
        else -> displayName + DELETED_SUFFIX
    }

    /** [of] for a `users.status` column value; an unknown value counts as not deleted. */
    fun of(displayName: String, status: String): String =
        of(displayName, if (status == UserStatus.Deleted.name) UserStatus.Deleted else UserStatus.Active)
}

/**
 * Why an identity action was refused, with a stable [code] (JSON API, apps, tests) and the [message] the HTML pages
 * show (plain English, written for the person in front of the form; `{wait}` is replaced by a rounded wait time such
 * as "2 minutes"). Designed from what the login, setup, account and admin screens must say; the login UI spec
 * (`docs/ui-login.md`) may reword messages but should keep one message per code.
 *
 * **No enumeration (A4):** [WrongCredentials] is the one answer for an unknown username, a wrong password, an account
 * without a password, and an account in its per-account delay. Only someone who typed the right password can learn
 * [AccountDisabled] or [AccountPending].
 */
enum class AuthRefusal(val code: String, val message: String) {
    /** Sign-in: unknown user, wrong password, or the account is waiting out its delay after repeated failures. 401. */
    WrongCredentials("wrongCredentials", "Wrong username or password."),

    /** Sign-in with the right password to a disabled account. 403. */
    AccountDisabled("accountDisabled", "This account is disabled. Ask your server admin."),

    /** Sign-in with the right password while sign-up approval is pending (A5). 403. */
    AccountPending("accountPending", "Your account is waiting for a server admin to approve it."),

    /** Second step: neither a current authenticator code nor an unused recovery code; also a replayed code. 401. */
    WrongCode("wrongCode", "That code is not correct. Enter the current code from your authenticator app, or a recovery code."),

    /** Second step after 5 minutes or 5 wrong codes: the password step must be repeated. 401. */
    ChallengeExpired("challengeExpired", "The sign-in took too long or had too many wrong codes. Sign in again."),

    /** Re-authentication, password change: the current password is wrong (or the account is in its delay). 401. */
    WrongPassword("wrongPassword", "That password is not correct."),

    /** Per-network limit (A4: 10 attempts a minute, 100 an hour); carries `Retry-After`. 429. */
    RateLimited("rateLimited", "Too many attempts from your network. Try again in {wait}."),

    /** Sign-up: 5 new accounts an hour per network (A5). 429. */
    SignupLimit("signupLimit", "Too many accounts were created from your network. Try again in {wait}."),

    /** More than 20 password checks waiting (A1, A4). 503. Try again after a few seconds. */
    Busy("busy", "The server is busy. Try again in a few seconds."),

    /** A setup, invite or reset link that is unknown, used, revoked or expired (one message for all). 404. */
    LinkInvalid("linkInvalid", "This link is not valid any more. It may have been used already, revoked, or have expired. Ask for a new one."),

    /** Setup, invite, sign-up: someone has this username (allowed to say, A4). 409. */
    UsernameTaken("usernameTaken", "That username is taken."),
    UsernameInvalid("usernameInvalid", "Use 3 to 32 characters: lowercase letters a–z, digits, dots, dashes or underscores."),
    DisplayNameInvalid("displayNameInvalid", "Enter a name of 1 to 64 characters."),
    PasswordTooShort("passwordTooShort", "This password is too short."),
    PasswordTooLong("passwordTooLong", "Use at most 256 characters."),
    PasswordTooCommon("passwordTooCommon", "This password is too common. Choose one that's harder to guess."),
    PasswordIsUsername("passwordIsUsername", "Your password can't be your username."),
    PasswordsDiffer("passwordsDiffer", "The two passwords don't match."),

    /** `/signup` while open sign-up is off (A5). Shown as the generic 404. */
    SignupClosed("notFound", "This page doesn't exist."),

    /** Admin actions that would leave the server without an active admin (A31). 409. */
    LastAdmin("lastAdmin", "The last server admin can't be demoted, disabled or deleted. Make someone else an admin first."),

    /**
     * M9.7 (accounts.md item 19): the organization's last Owner can't be removed as Owner, demoted, disabled, deleted or
     * blocked; there is no state without an Owner. 409.
     */
    LastOwner("lastOwner", "Make someone else Owner first."),

    /**
     * M9.7: the admin account used where only a person's account works (the app, its sign-in, the API, sync): it only
     * administers the server. 401 on the API; a page that links to `/admin` in the browser.
     */
    AdminAccountOnly("adminAccountOnly", "This account only administers the server. Sign in with your own account for pages."),

    /** An admin can't disable or delete their own account from the panel. 409. */
    NotYourself("notYourself", "You can't do this to your own account."),

    /** A dangerous action without a password entry in the last 10 minutes (A31's `recentAuthAt`). 403. */
    ReauthRequired("reauthRequired", "Confirm it's you to continue."),

    /** Second factor: enrolment confirmed without a pending secret, recovery codes without 2FA, etc. 409. */
    NotPossible("notPossible", "This isn't possible right now. Reload the page and try again."),

    /** App sign-in: a malformed `/login/app` request (challenge, redirect or device). 400. */
    InvalidAppRequest("invalidAppRequest", "This sign-in request from the app is not valid. Start signing in again from the app."),

    /** Token exchange: wrong, used or expired code, wrong verifier or redirect (one answer for all). 400. */
    InvalidGrant("invalidGrant", "The sign-in could not be completed. Start signing in again from the app."),

    /** A form posted without its CSRF token, or with an old one. 403. */
    FormExpired("formExpired", "This form has expired. Reload the page and try again."),

    /** Anything this caller may not see (A4: 404, never 403). */
    NotFound("notFound", "This page doesn't exist."),
    ;

    /** [message] with `{wait}` filled in. */
    fun messageWith(wait: Duration?): String = message.replace("{wait}", wait?.let(::describeWait) ?: "a moment")
}

/** "1 minute", "5 minutes", "1 hour" or "30 seconds": a wait rounded up to what a person reads. */
fun describeWait(wait: Duration): String {
    val seconds = wait.inWholeSeconds.coerceAtLeast(1)
    return when {
        seconds < 60 -> if (seconds == 1L) "1 second" else "$seconds seconds"
        seconds < 3600 -> ((seconds + 59) / 60).let { if (it == 1L) "1 minute" else "$it minutes" }
        else -> ((seconds + 3599) / 3600).let { if (it == 1L) "1 hour" else "$it hours" }
    }
}

/** A refusal with its wait (for [AuthRefusal.RateLimited], [AuthRefusal.SignupLimit]: the `Retry-After`). */
data class Refused(val refusal: AuthRefusal, val retryAfter: Duration? = null) {
    val message: String get() = refusal.messageWith(retryAfter)
}

/** A form's refusals by field name (`username`, `displayName`, `password`, `confirm`, or `form` for the whole form). */
data class FieldRefusals(
    val byField: Map<String, AuthRefusal>,
    /** The minimum a refused new password had to meet ([AuthRefusal.PasswordTooShort]'s message names it), if one was checked. */
    val passwordMinLength: Int? = null,
) {
    val isEmpty: Boolean get() = byField.isEmpty()

    companion object {
        /** [byField], naming [minLength] only when the new password was refused as too short. */
        fun of(byField: Map<String, AuthRefusal>, minLength: Int): FieldRefusals =
            FieldRefusals(byField, minLength.takeIf { byField["password"] == AuthRefusal.PasswordTooShort })
    }
}

/** Who did something, for the audit log (A34) and the last-admin and not-yourself rules. */
sealed interface Actor {
    /** A signed-in user acting through a session. */
    data class Person(val userId: UserId, val sessionId: String?) : Actor

    /** The server CLI on the data directory (A6), actor kind `cli`. */
    data object Cli : Actor

    /** The server itself (expiry, theft detection), actor kind `system`. */
    data object System : Actor

    /**
     * An agent acting through one of its keys (M9.5, the MCP endpoint), actor kind `agent`: the event's user is its
     * owner, the agent and key ids go into the detail. Never the key itself.
     */
    data class Agent(val agentId: io.hiki.core.access.AgentId, val ownerUserId: UserId, val keyId: String) : Actor
}

/** The caller's network address (A4): [limitKey] groups for rate limits (IPv4 address, IPv6 /64), [coarse] is stored (/24, /48). */
data class ClientAddress(val limitKey: String, val coarse: String) {
    companion object {
        val UNKNOWN = ClientAddress("unknown", "unknown")
    }
}

/** A session as the account screens and the admin panel list it (A3, A31 `SessionSummary`). Never carries the secret. */
@Serializable
data class SessionSummary(
    val sessionId: String,
    val kind: SessionKind,
    /** "Firefox on Linux" (coarse, from the User-Agent) or the app's own name. */
    val deviceName: String,
    /** Epoch milliseconds. */
    val createdAt: Long,
    val lastSeenAt: Long,
    /** Coarse address (/24 or /48), or null. */
    val ipPrefix: String?,
    /** True for the session making the request (the UI marks it "This device" and doesn't offer revoke). */
    val current: Boolean = false,
    /** Admin lists: whose session (null for an anonymous link session). */
    val userId: String? = null,
    val username: String? = null,
    val linkId: String? = null,
)
