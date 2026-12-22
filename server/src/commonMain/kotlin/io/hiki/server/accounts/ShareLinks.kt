package io.hiki.server.accounts

import io.hiki.core.access.LinkId
import io.hiki.core.access.OrgId
import io.hiki.core.access.OrgRole
import io.hiki.core.access.UserId
import io.hiki.core.accounts.LinkAudiences
import io.hiki.core.accounts.LinkStatuses
import io.hiki.core.accounts.LinkTargetKinds
import io.hiki.core.accounts.LinkTargetRef
import io.hiki.core.accounts.TemplateOptions
import io.hiki.core.model.newUuidV7
import io.hiki.core.sql.SqlRow
import io.hiki.server.crypto.XChaCha20Poly1305
import io.hiki.server.crypto.hmacSha256
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlin.concurrent.atomics.AtomicReference
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/*
 * Share links in `accounts.db` (docs/accounts.md A24, A25; M8.5): the **conditions** of every link (audience, password,
 * expiry, status, the token's hash and its sealed copy), kept links, the per-link unlock delay and anonymous link
 * sessions. The **level** of a link lives only in its workspace file, as the access entry `Link(id) → View | Edit` on its
 * target page (or a type grant), so access is resolved from one place and these conditions only decide whether the link
 * subject contributes at all (A13).
 *
 * The write order (A11) is: the `links` row as `pending`, then the workspace entry, then `active`. A crash in between
 * leaves a pending row that contributes nothing and is removed at the next start.
 */

/** A link's stored status (A24 `LinkStatus`). Expiry and switched-off audiences are judged at resolve time, not stored. */
enum class LinkState(val storageName: String) {
    Pending("pending"),
    Active("active"),
    Revoked("revoked"),
    ;

    companion object {
        fun of(name: String): LinkState = entries.firstOrNull { it.storageName == name } ?: Revoked
    }
}

/** `links.options_json`: the preview switch of Anyone links (A25 proposed (48)) and a template link's options (G-SH5). */
@Serializable
internal data class StoredLinkOptions(val showPreview: Boolean = false, val template: TemplateOptions? = null)

/**
 * One link's conditions as the server holds them in memory. Never carries the token or the password hash: only that a
 * password exists ([hasPassword]) and whether a sealed copy of the token exists ([hasAddress], G-SH1).
 */
data class ShareLink(
    val id: LinkId,
    val workspaceId: String,
    val target: LinkTargetRef,
    val audience: String,
    val hasPassword: Boolean,
    val expiresAt: Instant?,
    val state: LinkState,
    val createdBy: UserId,
    val createdAt: Instant,
    val revokedAt: Instant?,
    val lastUsedAt: Instant?,
    val showPreview: Boolean,
    val templateOptions: TemplateOptions?,
    val hasAddress: Boolean,
)

/** The server's own link rules (ui-admin.md Access rules: "Allow public links", "Longest link lifetime"). */
data class LinkServerRules(val allowPublicLinks: Boolean = true, val maxLifetimeDays: Int? = null)

/**
 * Every link of the server in memory (A37: small), plus who kept which link and the server admins (the `admins`
 * audience of personal workspaces): what the workspaces' principal directories read on the sync threads, which never
 * query. Replaced as a whole after every change.
 */
class LinkRoster internal constructor(
    val links: Map<LinkId, ShareLink>,
    private val kept: Map<UserId, Map<LinkId, Instant>>,
    private val serverAdmins: Set<UserId>,
    val rules: LinkServerRules,
    private val orgPublicLinks: Map<OrgId, Boolean>,
    /** The owning organization of every organization workspace (personal workspaces are absent). */
    private val workspaceOrganizations: Map<String, OrgId>,
) {
    /** The organization owning [workspaceId], or null for a personal workspace. */
    fun organizationOf(workspaceId: String): OrgId? = workspaceOrganizations[workspaceId]

    /** [linkId]'s conditions, or null (unknown or deleted). */
    fun link(linkId: LinkId): ShareLink? = links[linkId]

    /** The links of [workspaceId] (any state). */
    fun ofWorkspace(workspaceId: String): List<ShareLink> = links.values.filter { it.workspaceId == workspaceId }

    /** The links [userId] kept (A25 (45)), with when. */
    fun keptBy(userId: UserId): Map<LinkId, Instant> = kept[userId].orEmpty()

    /** Users who kept a link of [workspaceId] (the workspace's guests through links, `workspace_index`). */
    fun keepersIn(workspaceId: String): Set<UserId> =
        kept.filterValues { links -> links.keys.any { this.links[it]?.workspaceId == workspaceId } }.keys

    /** Whether public (Anyone) links are allowed in a workspace of [orgId] (null: personal): the server and the organization. */
    fun publicLinksAllowed(orgId: OrgId?): Boolean = rules.allowPublicLinks && (orgId == null || orgPublicLinks[orgId] != false)

    /**
     * The link's status now (A24): `active`, `revoked` (also a pending row), `expired`, or `off` (its audience is no longer
     * allowed: public links switched off for the server or the organization; Members of an organization in a personal
     * workspace).
     */
    fun statusOf(link: ShareLink, now: Instant): String = statusOf(link, organizationOf(link.workspaceId), now)

    private fun statusOf(link: ShareLink, orgId: OrgId?, now: Instant): String = when {
        link.state != LinkState.Active -> LinkStatuses.REVOKED
        link.expiresAt != null && now >= link.expiresAt -> LinkStatuses.EXPIRED
        link.audience == LinkAudiences.ANYONE && !publicLinksAllowed(orgId) -> LinkStatuses.OFF
        link.audience == LinkAudiences.ORG_MEMBERS && orgId == null -> LinkStatuses.OFF
        link.audience !in LinkAudiences.all -> LinkStatuses.OFF
        else -> LinkStatuses.ACTIVE
    }

    /**
     * True if [linkId] is a link of [workspaceId] whose conditions hold now (A13: "a link whose conditions fail
     * contributes nothing at resolve time"). The holder's audience is checked separately ([audienceMet]).
     */
    fun contributes(linkId: LinkId, workspaceId: String, now: Instant): Boolean {
        val link = links[linkId] ?: return false
        return link.workspaceId == workspaceId && statusOf(link, now) == LinkStatuses.ACTIVE
    }

    /**
     * Whether a signed-in [userId] (with [orgRole] in the link's workspace's organization) is in [link]'s audience
     * (A24): Anyone and Signed-in users always; Members of the organization; Admins: its Owners and Admins, or the
     * server's admins for a personal workspace. Anonymous holders meet only Anyone.
     */
    fun audienceMet(link: ShareLink, userId: UserId?, orgRole: OrgRole?): Boolean = audienceMet(link, userId, organizationOf(link.workspaceId), orgRole)

    private fun audienceMet(link: ShareLink, userId: UserId?, orgId: OrgId?, orgRole: OrgRole?): Boolean = when (link.audience) {
        LinkAudiences.ANYONE -> true
        LinkAudiences.SIGNED_IN -> userId != null
        LinkAudiences.ORG_MEMBERS -> userId != null && orgId != null && orgRole?.isMember == true
        LinkAudiences.ADMINS -> userId != null && (if (orgId != null) orgRole?.administers == true else userId in serverAdmins)
        else -> false
    }

    /** The links [userId] kept in [workspaceId] that contribute now and whose audience they meet: their extra subjects. */
    fun activeKeptLinks(userId: UserId, workspaceId: String, orgRole: OrgRole?, now: Instant): Set<LinkId> =
        keptBy(userId).keys.filterTo(LinkedHashSet()) { linkId ->
            val link = links[linkId]
            link != null && contributes(linkId, workspaceId, now) && audienceMet(link, userId, orgRole)
        }

    /** The earliest expiry after [now] among active links (the expiry scheduler waits for it), or null. */
    fun nextExpiryAfter(now: Instant): Instant? =
        links.values.filter { it.state == LinkState.Active }.mapNotNull { it.expiresAt }.filter { it > now }.minOrNull()

    companion object {
        val EMPTY: LinkRoster = LinkRoster(emptyMap(), emptyMap(), emptySet(), LinkServerRules(), emptyMap(), emptyMap())
    }
}

/** Something about [linkId] of [workspaceId] changed; [endedSessions] are anonymous sessions that ended with it. */
data class LinkChange(val workspaceId: String, val linkId: LinkId?, val endedSessions: Set<String> = emptySet())

/** An anonymous link session (A25 step 4): bound to one link, with the visitor's optional name (G-SH4). */
data class LinkSession(
    val sessionId: String,
    val linkId: LinkId,
    val displayName: String?,
    val csrfToken: String,
    val createdAt: Instant,
    val expiresAt: Instant,
    val idleExpiresAt: Instant,
)

/** The answer of [ShareLinks.authenticateSession]. */
sealed interface LinkSessionLookup {
    data class Valid(val session: LinkSession) : LinkSessionLookup

    /** Revoked, expired, or its link no longer works: the same for the holder ("This link no longer works"). */
    data object Ended : LinkSessionLookup

    data object Unknown : LinkSessionLookup
}

/** Limits of share links (A24, A25, A35). */
object LinkLimits {
    /** A24 proposed (44). */
    const val MAX_LINKS_PER_PAGE: Int = 10

    /** Link passwords: at least 8 characters (ui-share.md "Smaller proposals"), at most 200. */
    const val MIN_PASSWORD_LENGTH: Int = 8
    const val MAX_PASSWORD_LENGTH: Int = 200

    /** Anonymous link sessions: idle 24 hours, 7 days at most (nothing is kept on the visitor's device, A25 (46)). */
    val SESSION_IDLE: Duration = 24.hours
    val SESSION_ABSOLUTE: Duration = 7.days

    /** Live anonymous sessions per link; a new one ends the least recently seen beyond it (security review 2026-11-28 L1). */
    const val MAX_SESSIONS_PER_LINK: Int = 5_000

    /** Ended anonymous link sessions are deleted after this (people's sessions after 90 days; L1). */
    val ENDED_SESSION_RETENTION: Duration = 1.days

    /**
     * Revoked links stay this long for Restore (the workspace links list and the admin panel), then [ShareLinks.purgeRevoked]
     * deletes them (accounts.md A24 "Revoked links", decided 2026-12-02).
     */
    val REVOKED_RETENTION: Duration = 30.days

    /** The pending-link cookie of a signed-out holder (A25 step 2). */
    val PENDING_LIFETIME: Duration = 10.minutes

    /** The anonymous holder's display name (G-SH4). */
    const val MAX_DISPLAY_NAME: Int = 40

    /** `last_used_at` is written at most this often per link. */
    val LAST_USED_RESOLUTION: Duration = 60.seconds

    /** Token: 32 random bytes, base64url without padding. */
    const val TOKEN_LENGTH: Int = 43
}

/** Server settings of links (`server_settings`). */
object LinkSettings {
    const val ALLOW_PUBLIC_LINKS: String = "links.allowPublic"
    const val MAX_LIFETIME_DAYS: String = "links.maxLifetimeDays"
}

/**
 * `accounts.db`'s share links (A24, A25; M8.5). Never opens a workspace file: the server's `LinkService` combines it
 * with the workspaces (the level entry, the re-evaluation of open workspaces after a change, closing sockets).
 *
 * Tokens: 32 random bytes in `https://<host>/s/<token>`; stored as the SHA-256 (`token_hash`, the lookup) and **sealed**
 * under a key derived from the server key (`token_sealed`, XChaCha20-Poly1305 bound to the link id; gap G-SH1), so a
 * Full holder can copy the address any time. Neither ever reaches a log or an audit event.
 */
@OptIn(ExperimentalAtomicApi::class)
class ShareLinks internal constructor(private val accounts: Accounts) {
    private val database get() = accounts.database
    private val clock get() = accounts.clock
    private val roster = AtomicReference<LinkRoster?>(null)
    private val changeFlow = MutableSharedFlow<LinkChange>(extraBufferCapacity = 256)
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = false }

    private class CachedSession(val session: LinkSession, val cachedAt: Instant)

    private val cacheMutex = Mutex()
    private val sessionCache = LinkedHashMap<String, CachedSession>()

    /**
     * Every change of a link's conditions (create, settings, reset, revoke, restore, expiry, a server or organization
     * setting): the server re-evaluates the workspace's principals, closes the ended sessions' sockets and rebuilds
     * `workspace_index`.
     */
    val changes: SharedFlow<LinkChange> = changeFlow.asSharedFlow()

    /** The links in memory; [LinkRoster.EMPTY] before the first [ensureLoaded]. */
    fun current(): LinkRoster = roster.load() ?: LinkRoster.EMPTY

    suspend fun ensureLoaded(): LinkRoster = roster.load() ?: reload()

    /** Reads every link, kept link, server admin and organization link switch again. */
    suspend fun reload(): LinkRoster {
        val loaded = database.transaction {
            val links = query("SELECT $LINK_COLUMNS FROM links WHERE status != 'pending'") { readLink(it) }.associateBy { it.id }
            val kept = HashMap<UserId, HashMap<LinkId, Instant>>()
            query("SELECT user_id, link_id, at FROM kept_links") { Triple(UserId(it.text(0)), LinkId(it.text(1)), instantOf(it.long(2))) }
                .forEach { (userId, linkId, at) -> kept.getOrPut(userId) { HashMap() }[linkId] = at }
            val admins = query("SELECT id FROM users WHERE server_role = 'Admin' AND status = 'Active'") { UserId(it.text(0)) }.toSet()
            val orgSwitches = query("SELECT id, settings_json FROM organizations WHERE deleted_at IS NULL") { row ->
                val settings = runCatching { Json { ignoreUnknownKeys = true }.decodeFromString(io.hiki.core.accounts.OrgSettingsBody.serializer(), row.text(1)) }.getOrNull()
                OrgId(row.text(0)) to (settings?.allowPublicLinks ?: true)
            }.toMap()
            val organizations = query("SELECT id, owner_id FROM workspaces WHERE owner_kind != 'user'") { it.text(0) to OrgId(it.text(1)) }.toMap()
            LinkRoster(links, kept, admins, rulesIn(this), orgSwitches, organizations)
        }
        roster.store(loaded)
        return loaded
    }

    /** Announces [change] after the roster was reloaded (the server's `LinkService` reacts). */
    suspend fun announce(change: LinkChange) {
        reload()
        changeFlow.emit(change)
    }

    /** The server's link rules now. */
    suspend fun rules(): LinkServerRules = database.transaction { rulesIn(this) }

    private fun rulesIn(sql: AccountsSql): LinkServerRules = LinkServerRules(
        allowPublicLinks = sql.setting(LinkSettings.ALLOW_PUBLIC_LINKS)?.toBooleanStrictOrNull() ?: true,
        maxLifetimeDays = sql.setting(LinkSettings.MAX_LIFETIME_DAYS)?.toIntOrNull()?.takeIf { it > 0 },
    )

    /** Changes a server link rule (the admin panel's Access rules), audited `settings.changed`; announces every workspace. */
    suspend fun setRule(key: String, value: String?, actor: Actor) {
        require(key == LinkSettings.ALLOW_PUBLIC_LINKS || key == LinkSettings.MAX_LIFETIME_DAYS)
        val workspaceIds = database.transaction {
            val before = setting(key)
            if (value == null) execute("DELETE FROM server_settings WHERE key = ?", key) else setSetting(key, value)
            audit(actor, "settings.changed", clock.now(), "setting", key, detail = mapOf("from" to (before ?: ""), "to" to (value ?: "")))
            query("SELECT DISTINCT workspace_id FROM links WHERE status = 'active'") { it.text(0) }
        }
        reload()
        for (workspaceId in workspaceIds) changeFlow.emit(LinkChange(workspaceId, null, endAnonymousSessionsWhereOff(workspaceId)))
    }

    // ---- Tokens ----

    private val tokenKey: ByteArray get() = accounts.keys.linkTokens

    private fun seal(linkId: LinkId, token: String): String =
        base64Url.encode(XChaCha20Poly1305.seal(tokenKey, token.encodeToByteArray(), linkId.value.encodeToByteArray()))

    private fun unseal(linkId: LinkId, sealed: String): String? = runCatching {
        XChaCha20Poly1305.open(tokenKey, base64Url.decode(sealed), linkId.value.encodeToByteArray())?.decodeToString()
    }.getOrNull()

    /** The link a presented [token] names (any state), or null. Shapes that can't be a token never touch the database. */
    suspend fun byToken(token: String): ShareLink? {
        if (token.length != LinkLimits.TOKEN_LENGTH || token.any { !(it.isLetterOrDigit() || it == '-' || it == '_') }) return null
        val hash = hashSecret(token)
        return database.transaction { queryOne("SELECT $LINK_COLUMNS FROM links WHERE token_hash = ?", hash) { readLink(it) } }
    }

    /** The current address token of [linkId] (G-SH1), or null (revoked, pending, or sealed under another server key). */
    suspend fun addressToken(linkId: LinkId): String? {
        val sealed = database.transaction {
            queryOne("SELECT token_sealed FROM links WHERE id = ? AND status = 'active'", linkId.value) { it.textOrNull(0) }
        } ?: return null
        return unseal(linkId, sealed)
    }

    // ---- Create, change, reset, revoke ----

    /** A new link and its token, stored `pending` (A11 write order): [activate] it once its level entry is written. */
    suspend fun createPending(
        workspaceId: String,
        target: LinkTargetRef,
        audience: String,
        passwordHash: String?,
        expiresAt: Instant?,
        showPreview: Boolean,
        templateOptions: TemplateOptions?,
        createdBy: UserId,
    ): Pair<LinkId, String> {
        val linkId = LinkId(newUuidV7())
        val token = newSecret()
        val now = clock.now()
        val options = json.encodeToString(StoredLinkOptions.serializer(), StoredLinkOptions(showPreview, templateOptions))
        database.transaction {
            execute(
                """INSERT INTO links(id, workspace_id, target_kind, target_id, options_json, audience, password_hash, expires_at,
                   token_hash, token_sealed, status, created_by, created_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 'pending', ?, ?)""",
                linkId.value, workspaceId, target.kind, target.id, options, audience, passwordHash, expiresAt?.millis(),
                hashSecret(token), seal(linkId, token), createdBy.value, now.millis(),
            )
        }
        return linkId to token
    }

    /** Marks a pending link active and audits `link.created` (the token is never in the event). */
    suspend fun activate(linkId: LinkId, actor: Actor) {
        val workspaceId = database.transaction {
            execute("UPDATE links SET status = 'active' WHERE id = ? AND status = 'pending'", linkId.value)
            val row = queryOne("SELECT workspace_id, audience, target_kind FROM links WHERE id = ?", linkId.value) { Triple(it.text(0), it.text(1), it.text(2)) }
            audit(actor, "link.created", clock.now(), "link", linkId.value, orgId = row?.first?.let { current().organizationOf(it) }?.value, workspaceId = row?.first,
                detail = mapOf("audience" to (row?.second ?: ""), "target" to (row?.third ?: "")))
            row?.first
        } ?: return
        announce(LinkChange(workspaceId, linkId))
    }

    /** Removes a pending link whose level entry couldn't be written (and stale pending rows at startup). */
    suspend fun discardPending(linkId: LinkId? = null) {
        database.transaction {
            if (linkId != null) execute("DELETE FROM links WHERE id = ? AND status = 'pending'", linkId.value)
            else execute("DELETE FROM links WHERE status = 'pending'")
        }
    }

    /** What [update] changes; null fields stay. */
    data class Changes(
        val audience: String? = null,
        val passwordHash: String? = null,
        val removePassword: Boolean = false,
        val expiresAt: Instant? = null,
        val clearExpiry: Boolean = false,
        val showPreview: Boolean? = null,
    )

    /**
     * Changes [linkId]'s conditions. A narrower audience, a new or removed password, or an earlier expiry ends its
     * anonymous sessions and drops kept links that no longer qualify (A25 "Revocation is immediate"); audited
     * `link.changed` with the changed fields' names (never the password).
     */
    suspend fun update(linkId: LinkId, changes: Changes, actor: Actor): ShareLink? {
        val now = clock.now()
        val (link, ended) = database.transaction {
            val before = queryOne("SELECT $LINK_COLUMNS FROM links WHERE id = ? AND status = 'active'", linkId.value) { readLink(it) }
                ?: return@transaction null to emptySet<String>()
            val changed = ArrayList<String>()
            var ends = false
            if (changes.audience != null && changes.audience != before.audience) {
                execute("UPDATE links SET audience = ? WHERE id = ?", changes.audience, linkId.value)
                changed += "audience"
                ends = ends || narrows(before.audience, changes.audience)
            }
            if (changes.passwordHash != null) {
                execute("UPDATE links SET password_hash = ?, failed_unlocks = 0, next_unlock_at = NULL WHERE id = ?", changes.passwordHash, linkId.value)
                execute("DELETE FROM link_unlocks WHERE link_id = ?", linkId.value)
                changed += "password"
                ends = true
            } else if (changes.removePassword && before.hasPassword) {
                execute("UPDATE links SET password_hash = NULL WHERE id = ?", linkId.value)
                changed += "password"
            }
            if (changes.clearExpiry && before.expiresAt != null) {
                execute("UPDATE links SET expires_at = NULL WHERE id = ?", linkId.value)
                changed += "expiry"
            } else if (changes.expiresAt != null && changes.expiresAt != before.expiresAt) {
                execute("UPDATE links SET expires_at = ? WHERE id = ?", changes.expiresAt.millis(), linkId.value)
                changed += "expiry"
                ends = ends || (before.expiresAt == null || changes.expiresAt < before.expiresAt)
            }
            if (changes.showPreview != null && changes.showPreview != before.showPreview) {
                val options = StoredLinkOptions(changes.showPreview, before.templateOptions)
                execute("UPDATE links SET options_json = ? WHERE id = ?", json.encodeToString(StoredLinkOptions.serializer(), options), linkId.value)
                changed += "preview"
            }
            val ended = if (ends) endSessionsInTransaction(linkId, now) else emptySet()
            if (changes.passwordHash != null) execute("DELETE FROM kept_links WHERE link_id = ?", linkId.value)
            if (changed.isNotEmpty()) {
                audit(actor, "link.changed", now, "link", linkId.value, orgId = current().organizationOf(before.workspaceId)?.value, workspaceId = before.workspaceId, detail = mapOf("fields" to changed.joinToString(",")))
            }
            queryOne("SELECT $LINK_COLUMNS FROM links WHERE id = ?", linkId.value) { readLink(it) } to ended
        }
        if (link != null) {
            evictSessions(ended)
            announce(LinkChange(link.workspaceId, linkId, ended))
        }
        return link
    }

    /** A narrower audience: from Anyone to anything, from Signed-in users to Members or Admins, from Members to Admins. */
    private fun narrows(before: String, after: String): Boolean {
        val order = listOf(LinkAudiences.ANYONE, LinkAudiences.SIGNED_IN, LinkAudiences.ORG_MEMBERS, LinkAudiences.ADMINS)
        return order.indexOf(after) > order.indexOf(before)
    }

    /**
     * Reset link: a new token for the same link (the old address dies, the grant stays); its anonymous sessions and their
     * password unlocks end (security review 2026-11-28 L4). Signed-in people who kept the page keep it in "Shared with me"
     * (the user, 2026-11-30: only people who aren't signed in need the new address).
     */
    suspend fun reset(linkId: LinkId, actor: Actor): String? {
        val token = newSecret()
        val now = clock.now()
        val (workspaceId, ended) = database.transaction {
            val workspaceId = queryOne("SELECT workspace_id FROM links WHERE id = ? AND status = 'active'", linkId.value) { it.text(0) }
                ?: return@transaction null to emptySet<String>()
            execute("UPDATE links SET token_hash = ?, token_sealed = ? WHERE id = ?", hashSecret(token), seal(linkId, token), linkId.value)
            val ended = endSessionsInTransaction(linkId, now)
            audit(actor, "link.reset", now, "link", linkId.value, orgId = current().organizationOf(workspaceId)?.value, workspaceId = workspaceId)
            workspaceId to ended
        }
        if (workspaceId == null) return null
        evictSessions(ended)
        announce(LinkChange(workspaceId, linkId, ended))
        return token
    }

    /** Revoke: stops working at once (A25); its anonymous sessions end and their sockets close. True if it was active. */
    suspend fun revoke(linkId: LinkId, actor: Actor, ipCoarse: String? = null): Boolean {
        val now = clock.now()
        val (workspaceId, ended) = database.transaction {
            val workspaceId = queryOne("SELECT workspace_id FROM links WHERE id = ? AND status = 'active'", linkId.value) { it.text(0) }
                ?: return@transaction null to emptySet<String>()
            execute("UPDATE links SET status = 'revoked', revoked_at = ? WHERE id = ?", now.millis(), linkId.value)
            val ended = endSessionsInTransaction(linkId, now)
            audit(actor, "link.revoked", now, "link", linkId.value, ipCoarse, orgId = current().organizationOf(workspaceId)?.value, workspaceId = workspaceId)
            workspaceId to ended
        }
        if (workspaceId == null) return false
        evictSessions(ended)
        announce(LinkChange(workspaceId, linkId, ended))
        return true
    }

    /** Undo of Revoke: active again; its ended sessions stay ended (holders open the address again). */
    suspend fun restore(linkId: LinkId, actor: Actor): ShareLink? {
        val link = database.transaction {
            val updated = update("UPDATE links SET status = 'active', revoked_at = NULL WHERE id = ? AND status = 'revoked'", linkId.value)
            if (updated == 0L) return@transaction null
            val link = queryOne("SELECT $LINK_COLUMNS FROM links WHERE id = ?", linkId.value) { readLink(it) }
            audit(actor, "link.restored", clock.now(), "link", linkId.value, orgId = link?.workspaceId?.let { current().organizationOf(it) }?.value, workspaceId = link?.workspaceId)
            link
        } ?: return null
        announce(LinkChange(link.workspaceId, linkId))
        return link
    }

    /**
     * A move across workspaces (move-across-workspaces.md §2.4 step 4): [linkIds] of pages that left [fromWorkspaceId]
     * now name [toWorkspaceId] (and, for a page that got a new id there, its new id from [newTargetIds]). Same token,
     * same URL; open sessions re-resolve on their next request. Returns the links actually re-pointed.
     */
    suspend fun repoint(linkIds: Collection<LinkId>, fromWorkspaceId: String, toWorkspaceId: String, newTargetIds: Map<String, String> = emptyMap()): Set<LinkId> {
        if (linkIds.isEmpty()) return emptySet()
        val moved = database.transaction {
            linkIds.filter { linkId ->
                val target = queryOne("SELECT target_id FROM links WHERE id = ? AND workspace_id = ?", linkId.value, fromWorkspaceId) { it.text(0) }
                    ?: return@filter false
                update(
                    "UPDATE links SET workspace_id = ?, target_id = ? WHERE id = ? AND workspace_id = ?",
                    toWorkspaceId, newTargetIds[target] ?: target, linkId.value, fromWorkspaceId,
                ) > 0
            }.toSet()
        }
        if (moved.isNotEmpty()) {
            reload()
            announce(LinkChange(fromWorkspaceId, null))
            announce(LinkChange(toWorkspaceId, null))
        }
        return moved
    }

    /**
     * Deletes the links revoked more than [LinkLimits.REVOKED_RETENTION] ago, with their kept-link and unlock rows (their
     * sessions ended at the revoke). Their `Link(id)` access entries stay in the workspace and resolve to nothing, as a
     * purged page's links do. Runs in [Accounts.maintenance]; returns how many went.
     */
    suspend fun purgeRevoked(): Int {
        val cutoff = (clock.now() - LinkLimits.REVOKED_RETENTION).millis()
        val purged = database.transaction {
            val rows = query("SELECT id, workspace_id FROM links WHERE status = 'revoked' AND revoked_at IS NOT NULL AND revoked_at < ?", cutoff) {
                LinkId(it.text(0)) to it.text(1)
            }
            for ((linkId, _) in rows) {
                execute("DELETE FROM kept_links WHERE link_id = ?", linkId.value)
                execute("DELETE FROM link_unlocks WHERE link_id = ?", linkId.value)
                execute("DELETE FROM links WHERE id = ?", linkId.value)
            }
            rows
        }
        for (workspaceId in purged.map { it.second }.distinct()) announce(LinkChange(workspaceId, null))
        return purged.size
    }

    /** Deletes the links of purged pages (A24 "page.purge deletes its links"). */
    suspend fun deleteForTargets(workspaceId: String, targetIds: Collection<String>) {
        if (targetIds.isEmpty()) return
        val now = clock.now()
        val ended = database.transaction {
            val ids = targetIds.flatMap { targetId ->
                query("SELECT id FROM links WHERE workspace_id = ? AND target_id = ?", workspaceId, targetId) { LinkId(it.text(0)) }
            }
            val ended = ids.flatMap { endSessionsInTransaction(it, now) }.toSet()
            for (linkId in ids) {
                execute("DELETE FROM kept_links WHERE link_id = ?", linkId.value)
                execute("DELETE FROM link_unlocks WHERE link_id = ?", linkId.value)
                execute("DELETE FROM links WHERE id = ?", linkId.value)
            }
            ended
        }
        evictSessions(ended)
        announce(LinkChange(workspaceId, null, ended))
    }

    /** Records that [linkId] was opened (the dialog's "last used 2 hours ago"), at most once a minute. */
    suspend fun recordUse(linkId: LinkId) {
        val now = clock.now()
        val link = current().link(linkId)
        if (link?.lastUsedAt != null && now - link.lastUsedAt < LinkLimits.LAST_USED_RESOLUTION) return
        database.transaction { execute("UPDATE links SET last_used_at = ? WHERE id = ?", now.millis(), linkId.value) }
        reload()
    }

    // ---- Password: the per-link delay (A4's per-link throttle) ----

    /** The stored password hash of active [linkId], or null. Read only to check an unlock. */
    suspend fun passwordHashOf(linkId: LinkId): String? = database.transaction {
        queryOne("SELECT password_hash FROM links WHERE id = ? AND status = 'active'", linkId.value) { it.textOrNull(0) }
    }

    /** When [linkId] may be tried again, or null now (the per-link delay after failures, A4 (10)'s schedule). */
    suspend fun unlockWaitUntil(linkId: LinkId): Instant? = database.transaction {
        queryOne("SELECT next_unlock_at FROM links WHERE id = ?", linkId.value) { it.longOrNull(0) }?.let(::instantOf)?.takeIf { it > clock.now() }
    }

    /** A wrong password: counts the failure and schedules the delay. */
    suspend fun recordUnlockFailure(linkId: LinkId) {
        val now = clock.now()
        database.transaction {
            val failures = (queryOne("SELECT failed_unlocks FROM links WHERE id = ?", linkId.value) { it.long(0) } ?: 0L) + 1
            val next = AccountDelay.after(failures.toInt())?.let { now + it }
            execute("UPDATE links SET failed_unlocks = ?, next_unlock_at = ? WHERE id = ?", failures, next?.millis(), linkId.value)
        }
    }

    /** A right password: the delay starts over; [sessionId] (anonymous or a user's browser session) has unlocked it. */
    suspend fun recordUnlock(linkId: LinkId, sessionId: String) {
        val now = clock.now()
        database.transaction {
            execute("UPDATE links SET failed_unlocks = 0, next_unlock_at = NULL WHERE id = ?", linkId.value)
            execute("INSERT OR REPLACE INTO link_unlocks(session_id, link_id, at) VALUES (?, ?, ?)", sessionId, linkId.value, now.millis())
        }
    }

    /** True if [sessionId] unlocked [linkId] since its password was last set. */
    suspend fun isUnlocked(sessionId: String, linkId: LinkId): Boolean = database.transaction {
        count("SELECT COUNT(*) FROM link_unlocks WHERE session_id = ? AND link_id = ?", sessionId, linkId.value) > 0
    }

    // ---- Kept links (A25 (45)) ----

    /** [userId] keeps [linkId]: one of their subjects while it works ("Shared with me"). */
    suspend fun keep(userId: UserId, linkId: LinkId): Boolean {
        val added = database.transaction {
            if (count("SELECT COUNT(*) FROM kept_links WHERE user_id = ? AND link_id = ?", userId.value, linkId.value) > 0) return@transaction false
            execute("INSERT INTO kept_links(user_id, link_id, at) VALUES (?, ?, ?)", userId.value, linkId.value, clock.now().millis())
            true
        }
        if (added) {
            val workspaceId = current().link(linkId)?.workspaceId
            if (workspaceId != null) announce(LinkChange(workspaceId, linkId)) else reload()
        }
        return added
    }

    /** "Remove from Shared with me". True if it was kept. */
    suspend fun forget(userId: UserId, linkId: LinkId): Boolean {
        val removed = database.transaction { update("DELETE FROM kept_links WHERE user_id = ? AND link_id = ?", userId.value, linkId.value) > 0 }
        if (removed) {
            val workspaceId = current().link(linkId)?.workspaceId
            if (workspaceId != null) announce(LinkChange(workspaceId, linkId)) else reload()
        }
        return removed
    }

    // ---- Anonymous link sessions (A25 step 4) ----

    /** A new anonymous session bound to [linkId]: the cookie's secret goes to the browser once. */
    suspend fun startSession(linkId: LinkId, client: ClientAddress): Pair<LinkSession, String> {
        val now = clock.now()
        val secret = newSecret()
        val session = LinkSession(
            sessionId = newUuidV7(), linkId = linkId, displayName = null, csrfToken = newSecret(), createdAt = now,
            expiresAt = now + LinkLimits.SESSION_ABSOLUTE, idleExpiresAt = now + LinkLimits.SESSION_IDLE,
        )
        val pushedOut = database.transaction {
            execute(
                """INSERT INTO sessions(id, secret_hash, kind, user_id, link_id, device_name, created_at, last_seen_at, last_seen_ip,
                   expires_at, idle_expires_at, csrf_token) VALUES (?, ?, ?, NULL, ?, ?, ?, ?, ?, ?, ?, ?)""",
                session.sessionId, hashSecret(secret), SessionKind.Link.name, linkId.value, "Link", now.millis(), now.millis(),
                client.coarse, session.expiresAt.millis(), session.idleExpiresAt.millis(), session.csrfToken,
            )
            // At most MAX_SESSIONS_PER_LINK live anonymous sessions per link: the least recently seen end (security
            // review 2026-11-28 L1: every visit made one, without a cap).
            val live = "SELECT id FROM sessions WHERE link_id = ? AND kind = ? AND revoked_at IS NULL AND expires_at > ? AND idle_expires_at > ?"
            val oldest = query(
                "$live ORDER BY last_seen_at DESC, id DESC LIMIT -1 OFFSET ?",
                linkId.value, SessionKind.Link.name, now.millis(), now.millis(), LinkLimits.MAX_SESSIONS_PER_LINK,
            ) { it.text(0) }.toSet()
            for (id in oldest) {
                execute("UPDATE sessions SET revoked_at = ?, revoked_reason = ? WHERE id = ?", now.millis(), SessionEndReason.RevokedByAdmin.code, id)
                execute("DELETE FROM link_unlocks WHERE session_id = ?", id)
            }
            oldest
        }
        if (pushedOut.isNotEmpty()) evictSessions(pushedOut)
        return session to secret
    }

    /**
     * The anonymous session of a presented cookie [secret], if it is live **and its link still works** (status, expiry,
     * audience switch; the password unlock if the link has one). Validated rows are cached for a minute; revocations
     * evict at once ([evictSessions]), and the link's conditions are read from memory on every call.
     */
    suspend fun authenticateSession(secret: String): LinkSessionLookup {
        if (secret.isEmpty() || secret.length > 128) return LinkSessionLookup.Unknown
        val secretHash = hashSecret(secret)
        val now = clock.now()
        val cached = cacheMutex.withLock {
            sessionCache[secretHash]?.takeIf { now - it.cachedAt < AccountLimits.SESSION_CACHE_TTL && now < it.session.expiresAt && now < it.session.idleExpiresAt }
        }
        val session = cached?.session ?: run {
            val loaded = database.transaction { loadSession(secretHash, now) }
            when (loaded) {
                is LinkSessionLookup.Valid -> loaded.session.also { valid ->
                    cacheMutex.withLock {
                        sessionCache[secretHash] = CachedSession(valid, now)
                        while (sessionCache.size > AccountLimits.SESSION_CACHE_SIZE) sessionCache.remove(sessionCache.keys.first())
                    }
                }
                else -> return loaded
            }
        }
        val roster = current()
        val link = roster.link(session.linkId) ?: return LinkSessionLookup.Ended
        if (!roster.contributes(link.id, link.workspaceId, now)) return LinkSessionLookup.Ended
        if (link.audience != LinkAudiences.ANYONE) return LinkSessionLookup.Ended
        return LinkSessionLookup.Valid(session)
    }

    private fun AccountsSql.loadSession(secretHash: String, now: Instant): LinkSessionLookup {
        val row = queryOne(
            """SELECT sessions.id, sessions.link_id, sessions.display_name, sessions.csrf_token, sessions.created_at, sessions.expires_at,
               sessions.idle_expires_at, sessions.revoked_at, sessions.last_seen_at, links.password_hash IS NOT NULL
               FROM sessions JOIN links ON links.id = sessions.link_id WHERE sessions.secret_hash = ? AND sessions.kind = ?""",
            secretHash, SessionKind.Link.name,
        ) { row ->
            Triple(
                LinkSession(
                    sessionId = row.text(0), linkId = LinkId(row.text(1)), displayName = row.textOrNull(2), csrfToken = row.text(3),
                    createdAt = instantOf(row.long(4)), expiresAt = instantOf(row.long(5)), idleExpiresAt = instantOf(row.long(6)),
                ),
                row.longOrNull(7) to row.long(8),
                row.long(9) != 0L,
            )
        } ?: return LinkSessionLookup.Unknown
        val (session, revokedAndSeen, hasPassword) = row
        val (revokedAt, lastSeen) = revokedAndSeen
        if (revokedAt != null || now >= session.expiresAt || now >= session.idleExpiresAt) return LinkSessionLookup.Ended
        if (hasPassword && count("SELECT COUNT(*) FROM link_unlocks WHERE session_id = ? AND link_id = ?", session.sessionId, session.linkId.value) == 0L) {
            return LinkSessionLookup.Ended
        }
        if (now.millis() - lastSeen >= AccountLimits.SESSION_CACHE_TTL.inWholeMilliseconds) {
            val idle = minOf(now + LinkLimits.SESSION_IDLE, session.expiresAt)
            execute("UPDATE sessions SET last_seen_at = ?, idle_expires_at = ? WHERE id = ?", now.millis(), idle.millis(), session.sessionId)
            return LinkSessionLookup.Valid(session.copy(idleExpiresAt = idle))
        }
        return LinkSessionLookup.Valid(session)
    }

    /** True if anonymous session [sessionId] is live and its link works now (the socket's 60 s backstop). */
    suspend fun isLive(sessionId: String): Boolean {
        val now = clock.now()
        val linkId = database.transaction {
            queryOne(
                "SELECT link_id FROM sessions WHERE id = ? AND kind = ? AND revoked_at IS NULL AND expires_at > ? AND idle_expires_at > ?",
                sessionId, SessionKind.Link.name, now.millis(), now.millis(),
            ) { it.text(0) }
        } ?: return false
        val roster = current()
        val link = roster.link(LinkId(linkId)) ?: return false
        return roster.contributes(link.id, link.workspaceId, now) && link.audience == LinkAudiences.ANYONE
    }

    /** G-SH4: the anonymous holder's name, 1–40 characters, kept in the session only. */
    suspend fun setDisplayName(sessionId: String, name: String) {
        database.transaction { execute("UPDATE sessions SET display_name = ? WHERE id = ? AND kind = ?", name, sessionId, SessionKind.Link.name) }
        cacheMutex.withLock { sessionCache.entries.removeAll { it.value.session.sessionId == sessionId } }
    }

    /** G-SH4, A28: the name anonymous session [sessionId]'s holder typed, or null ("Visitor"); for presence. */
    suspend fun sessionDisplayName(sessionId: String): String? = database.transaction {
        queryOne("SELECT display_name FROM sessions WHERE id = ? AND kind = ?", sessionId, SessionKind.Link.name) { it.textOrNull(0) }
    }

    /** Ends one anonymous session (Sign out of a link session, the holder closing it). */
    suspend fun endSession(sessionId: String) {
        val now = clock.now()
        database.transaction {
            execute("UPDATE sessions SET revoked_at = ?, revoked_reason = ? WHERE id = ? AND kind = ? AND revoked_at IS NULL",
                now.millis(), SessionEndReason.RevokedByUser.code, sessionId, SessionKind.Link.name)
        }
        evictSessions(setOf(sessionId))
    }

    private fun AccountsSql.endSessionsInTransaction(linkId: LinkId, now: Instant): Set<String> {
        val ids = query("SELECT id FROM sessions WHERE link_id = ? AND kind = ? AND revoked_at IS NULL", linkId.value, SessionKind.Link.name) { it.text(0) }.toSet()
        if (ids.isNotEmpty()) {
            execute("UPDATE sessions SET revoked_at = ?, revoked_reason = ? WHERE link_id = ? AND kind = ? AND revoked_at IS NULL",
                now.millis(), SessionEndReason.RevokedByAdmin.code, linkId.value, SessionKind.Link.name)
        }
        // Unlocks go with the sessions, also when none is live any more (security review 2026-11-28 L4).
        execute("DELETE FROM link_unlocks WHERE link_id = ?", linkId.value)
        return ids
    }

    /** Ends the anonymous sessions of [workspaceId]'s links that no longer contribute (a switched-off audience). */
    suspend fun endAnonymousSessionsWhereOff(workspaceId: String): Set<String> {
        val now = clock.now()
        val roster = current()
        val off = roster.ofWorkspace(workspaceId).filter { link ->
            link.state == LinkState.Active && roster.statusOf(link, now) != LinkStatuses.ACTIVE
        }
        if (off.isEmpty()) return emptySet()
        val ended = database.transaction { off.flatMap { endSessionsInTransaction(it.id, now) }.toSet() }
        evictSessions(ended)
        return ended
    }

    /**
     * An organization's link switch changed (A24): reload, end the anonymous sessions of its workspaces' links that no
     * longer work, and announce each workspace (the server re-evaluates them).
     */
    suspend fun organizationChanged(orgId: OrgId) {
        val workspaceIds = database.transaction { query("SELECT id FROM workspaces WHERE owner_kind != 'user' AND owner_id = ?", orgId.value) { it.text(0) } }
        reload()
        for (workspaceId in workspaceIds) changeFlow.emit(LinkChange(workspaceId, null, endAnonymousSessionsWhereOff(workspaceId)))
    }

    /**
     * The admin panel's "Revoke all public" (ui-admin.md Share links): every active Anyone link of [workspaceIds] (null:
     * the whole server) is revoked as [revoke] does. Returns how many.
     */
    suspend fun revokeAllPublic(actor: Actor, workspaceIds: Set<String>?, ipCoarse: String? = null): Int {
        val targets = current().links.values.filter { link ->
            link.state == LinkState.Active && link.audience == LinkAudiences.ANYONE && (workspaceIds == null || link.workspaceId in workspaceIds)
        }
        var count = 0
        for (link in targets) if (revoke(link.id, actor, ipCoarse)) count++
        return count
    }

    /** Ends the anonymous sessions of links that stopped contributing for a reason outside the link (expiry, org switch). */
    suspend fun endSessionsOf(linkIds: Collection<LinkId>): Set<String> {
        if (linkIds.isEmpty()) return emptySet()
        val now = clock.now()
        val ended = database.transaction { linkIds.flatMap { endSessionsInTransaction(it, now) }.toSet() }
        evictSessions(ended)
        return ended
    }

    /** Drops cached sessions and tells the socket registry to close their sockets (the sessions' revocation flow). */
    private suspend fun evictSessions(sessionIds: Set<String>) {
        if (sessionIds.isEmpty()) return
        cacheMutex.withLock { sessionCache.entries.removeAll { it.value.session.sessionId in sessionIds } }
        accounts.sessions.evict(sessionIds)
    }

    // ---- Lists ----

    /** Every link of [workspaceId] that isn't pending (the share dialogs filter by target). */
    fun ofWorkspace(workspaceId: String): List<ShareLink> = current().ofWorkspace(workspaceId).filter { it.state != LinkState.Pending }

    /** Every link of the server, newest first (the admin panel). */
    fun all(): List<ShareLink> = current().links.values.sortedByDescending { it.createdAt }

    private fun readLink(row: SqlRow): ShareLink {
        val options = runCatching { json.decodeFromString(StoredLinkOptions.serializer(), row.text(4)) }.getOrDefault(StoredLinkOptions())
        return ShareLink(
            id = LinkId(row.text(0)),
            workspaceId = row.text(1),
            target = LinkTargetRef(row.text(2), row.text(3)),
            audience = row.text(5),
            hasPassword = !row.isNull(6),
            expiresAt = row.longOrNull(7)?.let(::instantOf),
            state = LinkState.of(row.text(8)),
            createdBy = UserId(row.text(9)),
            createdAt = instantOf(row.long(10)),
            revokedAt = row.longOrNull(11)?.let(::instantOf),
            lastUsedAt = row.longOrNull(12)?.let(::instantOf),
            showPreview = options.showPreview,
            templateOptions = options.template,
            hasAddress = !row.isNull(13),
        )
    }

    private companion object {
        /** Never the token's hash or the password hash: only whether a password and a sealed address exist. */
        const val LINK_COLUMNS = "id, workspace_id, target_kind, target_id, options_json, audience, password_hash, expires_at, " +
            "status, created_by, created_at, revoked_at, last_used_at, token_sealed"
    }
}

/** True for the target kinds a link may have. */
fun isLinkTargetKind(kind: String): Boolean = kind == LinkTargetKinds.PAGE || kind == LinkTargetKinds.TYPE_PAGES || kind == LinkTargetKinds.TYPE_TEMPLATE

/** The XChaCha20-Poly1305 key of sealed link tokens (G-SH1) and the HMAC key of the pending-link cookie (A25 step 2). */
internal fun linkTokenKey(serverSecret: ByteArray): ByteArray = hmacSha256(serverSecret, "hiki/link-tokens/v1".encodeToByteArray())

internal fun pendingLinkKey(serverSecret: ByteArray): ByteArray = hmacSha256(serverSecret, "hiki/pending-links/v1".encodeToByteArray())
