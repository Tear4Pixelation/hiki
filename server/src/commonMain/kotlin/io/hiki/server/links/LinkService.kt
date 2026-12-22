package io.hiki.server.links

import io.hiki.core.access.AccessCommand
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.AccessPolicy
import io.hiki.core.access.LinkId
import io.hiki.core.access.SchemaLevel
import io.hiki.core.access.Subject
import io.hiki.core.access.UserId
import io.hiki.core.accounts.LinkAudiences
import io.hiki.core.accounts.LinkStatuses
import io.hiki.core.accounts.LinkTargetKinds
import io.hiki.core.accounts.LinkTargetRef
import io.hiki.core.accounts.TemplateOptions
import io.hiki.core.model.PageId
import io.hiki.core.model.TypeId
import io.hiki.core.model.isValidUuid
import io.hiki.server.AccessCommandResult
import io.hiki.server.AccountPrincipals
import io.hiki.server.accounts.Accounts
import io.hiki.server.accounts.Actor
import io.hiki.server.accounts.LinkChange
import io.hiki.server.accounts.LinkLimits
import io.hiki.server.accounts.LinkRoster
import io.hiki.server.accounts.LinkState
import io.hiki.server.accounts.ShareLink
import io.hiki.server.accounts.ShareLinks
import io.hiki.server.workspaces.OpenWorkspace
import io.hiki.server.workspaces.Workspaces
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Instant

/** Why a link action was refused; the API answers [error] with [reason] (the share dialog words it). */
data class LinkRefusal(val status: Int, val error: String, val reason: String? = null) {
    companion object {
        val NOT_FOUND = LinkRefusal(404, "notFound")
        fun readOnly(reason: String) = LinkRefusal(403, "readOnly", reason)
        fun notPossible(reason: String) = LinkRefusal(409, "notPossible", reason)
        fun invalid(error: String) = LinkRefusal(400, error)
    }
}

/** [LinkService.overview]: each link with whether the caller may manage it; [seesAll] for workspace Admins. */
data class WorkspaceLinks(val links: List<Pair<ShareLink, Boolean>>, val seesAll: Boolean)

/** The answer of a link action. */
sealed interface LinkResult<out Value> {
    data class Done<Value>(val value: Value) : LinkResult<Value>

    data class Refused(val refusal: LinkRefusal) : LinkResult<Nothing>
}

/**
 * **Share links on the server** (docs/accounts.md A24–A25, ui-share.md §1.7; M8.5): the workspace side of
 * [ShareLinks]. Every action is authorized against the workspace's current access state for the actor:
 *
 * - a **page** link needs Full on its target page (A24 "Who may create which link"); a **type** link (its pages or its
 *   template) needs workspace Admin;
 * - **Anyone** only where the server and the organization allow public links, and never for a guest; **Members of the
 *   organization** only in organization workspaces;
 * - at most [LinkLimits.MAX_LINKS_PER_PAGE] live links per target; a password of at least 8 characters; an expiry in
 *   the future and within the server's longest link lifetime;
 * - the level is written as the access entry `Link(id) → View | Edit` on the target page (a type grant's pages facet
 *   for a type's pages) through the workspace's writer, between the `pending` and `active` states of the `links` row
 *   (A11's write order). A template link has no level.
 *
 * Every change of a link's conditions reaches the workspace at once ([watch]): a fresh access snapshot (so feeds,
 * open pages and sockets re-check what each principal sees), `workspace_index` rebuilt (kept links make guests), and
 * the ended anonymous sessions' sockets closed (through the sessions' revocation flow). Expiry is the same event at
 * the link's expiry time ([runExpiryScheduler]).
 */
class LinkService(private val accounts: Accounts, private val workspaces: Workspaces) {
    private val links: ShareLinks get() = accounts.links
    private val clock get() = accounts.clock
    private val wake = Channel<Unit>(Channel.CONFLATED)

    /** The workspace's organization (null: personal). */
    private fun organizationOf(open: OpenWorkspace) = (open.principals as? AccountPrincipals)?.organization

    /** The link rules the link editor shows for [open] and [actorKey] (allowed audiences and why the others aren't). */
    fun rulesFor(open: OpenWorkspace, actorKey: String): io.hiki.core.accounts.LinkRules {
        val roster = links.current()
        val orgId = organizationOf(open)
        val isGuest = open.service.visibilityOf(actorKey).role == null
        val allowed = ArrayList<String>()
        val reasons = LinkedHashMap<String, String>()
        when {
            isGuest -> reasons[LinkAudiences.ANYONE] = "guestsNever"
            !roster.rules.allowPublicLinks -> reasons[LinkAudiences.ANYONE] = "publicLinksOffServer"
            !roster.publicLinksAllowed(orgId) -> reasons[LinkAudiences.ANYONE] = "publicLinksOffOrganization"
            else -> allowed += LinkAudiences.ANYONE
        }
        allowed += LinkAudiences.SIGNED_IN
        if (orgId != null) allowed += LinkAudiences.ORG_MEMBERS else reasons[LinkAudiences.ORG_MEMBERS] = "personalWorkspace"
        allowed += LinkAudiences.ADMINS
        return io.hiki.core.accounts.LinkRules(
            allowed = LinkAudiences.all.filter { it in allowed },
            reasons = reasons,
            // Decided (ui-share.md question 8): Members of the organization in organization workspaces, Signed-in users in personal ones.
            defaultAudience = if (orgId != null) LinkAudiences.ORG_MEMBERS else LinkAudiences.SIGNED_IN,
            maxLinksPerPage = LinkLimits.MAX_LINKS_PER_PAGE,
            maxLifetimeDays = roster.rules.maxLifetimeDays,
        )
    }

    private fun policyOf(open: OpenWorkspace, actorKey: String): AccessPolicy {
        val tree = open.service.accessSnapshot.tree
        return AccessPolicy(open.principals.factsOf(actorKey, tree.access, tree.settings), tree)
    }

    /**
     * May [actorKey] manage links of [target] in [open]? Null if yes, else the refusal: a hidden target reads not
     * found; a visible page without Full is `readOnly` + `needsFullAccess`; a type target without Admin `readOnly` +
     * `needsWorkspaceAdmin`.
     */
    fun mayManage(open: OpenWorkspace, actorKey: String, target: LinkTargetRef): LinkRefusal? {
        if (!isValidUuid(target.id)) return LinkRefusal.NOT_FOUND
        val policy = policyOf(open, actorKey)
        return when (target.kind) {
            LinkTargetKinds.PAGE -> {
                val pageId = PageId(target.id)
                when {
                    !policy.canView(pageId) -> LinkRefusal.NOT_FOUND
                    policy.tree.descriptionOf(pageId) != null -> LinkRefusal.notPossible("descriptionPage")
                    !policy.canShare(pageId) -> LinkRefusal.readOnly("needsFullAccess")
                    else -> null
                }
            }
            LinkTargetKinds.TYPE_PAGES, LinkTargetKinds.TYPE_TEMPLATE -> when {
                !policy.canViewSchema(TypeId(target.id)) -> LinkRefusal.NOT_FOUND
                !policy.canAdministerWorkspace -> LinkRefusal.readOnly("needsWorkspaceAdmin")
                else -> null
            }
            else -> LinkRefusal.invalid("invalidTarget")
        }
    }

    /** The audience check of create and change (see the class). */
    private fun audienceRefusal(open: OpenWorkspace, actorKey: String, audience: String): LinkRefusal? {
        if (audience !in LinkAudiences.all) return LinkRefusal.invalid("invalidAudience")
        val rules = rulesFor(open, actorKey)
        return if (audience in rules.allowed) null else LinkRefusal.readOnly(rules.reasons[audience] ?: "audienceNotAllowed")
    }

    /**
     * [expiresAt] checked against now and the server's longest link lifetime. [permanent]: the link would end up with no
     * expiry (created without one, or `clearExpiry`), which a set longest lifetime refuses too (security review
     * 2026-11-28 A3: only the UI limited it).
     */
    private fun expiryRefusal(expiresAt: Instant?, permanent: Boolean): LinkRefusal? {
        val maxDays = links.current().rules.maxLifetimeDays
        if (expiresAt == null) return if (permanent && maxDays != null) LinkRefusal.invalid("expiryTooLate") else null
        val now = clock.now()
        if (expiresAt <= now) return LinkRefusal.invalid("expiryInPast")
        if (maxDays != null && expiresAt > now + maxDays.days + 1.hours) return LinkRefusal.invalid("expiryTooLate")
        return null
    }

    private fun passwordRefusal(password: String?): LinkRefusal? = when {
        password == null -> null
        password.length < LinkLimits.MIN_PASSWORD_LENGTH -> LinkRefusal.invalid("passwordTooShort")
        password.length > LinkLimits.MAX_PASSWORD_LENGTH -> LinkRefusal.invalid("passwordTooLong")
        else -> null
    }

    private fun parseLevel(level: String): AccessLevel? = when (level) {
        "view" -> AccessLevel.View
        // Comment: signed-in holders comment; anonymous ones only read (docs/comments.md §5).
        "comment" -> AccessLevel.Comment
        "edit" -> AccessLevel.Edit
        else -> null
    }

    /**
     * Creates a link (ui-share.md §1.7 "Create link"): answers the link and its token (the address is built by the
     * route). See the class for every check.
     */
    suspend fun create(
        open: OpenWorkspace,
        actorKey: String,
        actor: Actor.Person,
        target: LinkTargetRef,
        audience: String,
        level: String,
        password: String?,
        expiresAt: Instant?,
        showPreview: Boolean,
        templateOptions: TemplateOptions?,
        propertyAccess: String? = null,
    ): LinkResult<Pair<ShareLink, String>> {
        val chosenAccess = parsePropertyAccess(propertyAccess) ?: return LinkResult.Refused(LinkRefusal.invalid("invalidPropertyAccess"))
        mayManage(open, actorKey, target)?.let { return LinkResult.Refused(it) }
        audienceRefusal(open, actorKey, audience)?.let { return LinkResult.Refused(it) }
        passwordRefusal(password)?.let { return LinkResult.Refused(it) }
        expiryRefusal(expiresAt, permanent = expiresAt == null)?.let { return LinkResult.Refused(it) }
        val accessLevel = if (target.kind == LinkTargetKinds.TYPE_TEMPLATE) AccessLevel.View else parseLevel(level)
            ?: return LinkResult.Refused(LinkRefusal.invalid("invalidLevel"))
        val live = links.ofWorkspace(open.id).count { it.target == target && it.state == LinkState.Active }
        if (live >= LinkLimits.MAX_LINKS_PER_PAGE) return LinkResult.Refused(LinkRefusal.notPossible("tooManyLinks"))
        val passwordHash = password?.let { accounts.hasher.hash(it) }
        val (linkId, token) = links.createPending(
            open.id, target, audience, passwordHash, expiresAt,
            showPreview = showPreview && audience == LinkAudiences.ANYONE,
            templateOptions = templateOptions.takeIf { target.kind == LinkTargetKinds.TYPE_TEMPLATE },
            createdBy = actor.userId,
        )
        val command = levelCommand(target, linkId, accessLevel, chosenAccess.value)
        if (command != null) {
            when (val result = workspaces.applyAccessCommand(open, actorKey, command)) {
                AccessCommandResult.Applied -> Unit
                is AccessCommandResult.Refused -> {
                    links.discardPending(linkId)
                    return LinkResult.Refused(refusalOf(result.reason))
                }
            }
        }
        links.activate(linkId, actor)
        val link = links.current().link(linkId) ?: return LinkResult.Refused(LinkRefusal.NOT_FOUND)
        return LinkResult.Done(link to token)
    }

    /** A parsed optional property access: [value] null when none was sent; the whole result null for an unknown name. */
    private class ChosenAccess(val value: io.hiki.core.access.PropertyAccess?)

    private fun parsePropertyAccess(name: String?): ChosenAccess? =
        if (name == null) ChosenAccess(null) else io.hiki.core.access.PropertyAccess.ofWire(name)?.let { ChosenAccess(it) }

    /**
     * [link]'s property access on its own target (A16 "Property access per share", 2026-11-21): its entry's stored value,
     * else its audience's default (Anyone, Signed-in users → `hidden`; Members, Admins of <organization> → `read`; decided by the user
     * 2026-11-21). Type links: `read`.
     */
    fun propertyAccessOf(link: ShareLink, tree: io.hiki.core.access.AccessTree?): io.hiki.core.access.PropertyAccess {
        if (link.target.kind != LinkTargetKinds.PAGE || tree == null) return io.hiki.core.access.PropertyAccess.Read
        return tree.propertyAccessOf(PageId(link.target.id), Subject.Link(link.id))
            ?: io.hiki.core.access.defaultLinkPropertyAccess(link.audience)
    }

    /**
     * True when [link]'s own entry stores a property access (set explicitly in the link editor or its level menu); false:
     * it follows the audience's default ([io.hiki.core.access.defaultLinkPropertyAccess], A16, 2026-11-21).
     */
    fun propertyAccessExplicit(link: ShareLink, tree: io.hiki.core.access.AccessTree?): Boolean =
        link.target.kind == LinkTargetKinds.PAGE && tree?.propertyAccessOf(PageId(link.target.id), Subject.Link(link.id)) != null

    /** The access command that writes [linkId]'s [level] (and page links' [propertyAccess]) on its [target] (null for a template link). */
    private fun levelCommand(target: LinkTargetRef, linkId: LinkId, level: AccessLevel?, propertyAccess: io.hiki.core.access.PropertyAccess? = null): AccessCommand? = when (target.kind) {
        LinkTargetKinds.PAGE -> AccessCommand.SetEntry(PageId(target.id), Subject.Link(linkId), level, propertyAccess)
        LinkTargetKinds.TYPE_PAGES -> AccessCommand.SetTypeGrant(TypeId(target.id), Subject.Link(linkId), SchemaLevel.None, level ?: AccessLevel.None)
        else -> null
    }

    private fun refusalOf(reason: io.hiki.core.access.CommandRefusalReason): LinkRefusal = when (reason.refusal) {
        io.hiki.core.access.Refusal.NotFound -> LinkRefusal.NOT_FOUND
        io.hiki.core.access.Refusal.ReadOnly -> LinkRefusal.readOnly(reason.name.replaceFirstChar { it.lowercase() })
        else -> LinkRefusal.notPossible(reason.name.replaceFirstChar { it.lowercase() })
    }

    /**
     * [linkId] of [open] if [actorKey] may manage it, else the refusal (a link of another workspace, or one whose target
     * the actor can't see, reads not found).
     */
    fun manageable(open: OpenWorkspace, actorKey: String, linkId: LinkId): LinkResult<ShareLink> {
        val link = links.current().link(linkId)?.takeIf { it.workspaceId == open.id && it.state != LinkState.Pending }
            ?: return LinkResult.Refused(LinkRefusal.NOT_FOUND)
        // Someone who may not manage a link learns nothing about it, not even that it exists (ui-share.md §1.9: no links
        // for callers without Full): every refusal about an existing link reads not found.
        if (mayManage(open, actorKey, link.target) != null) return LinkResult.Refused(LinkRefusal.NOT_FOUND)
        return LinkResult.Done(link)
    }

    /** Link settings (ui-share.md §1.7): audience, level, password, expiry, preview; each applied at once. */
    suspend fun update(
        open: OpenWorkspace,
        actorKey: String,
        actor: Actor.Person,
        linkId: LinkId,
        audience: String?,
        level: String?,
        password: String?,
        removePassword: Boolean,
        expiresAt: Instant?,
        clearExpiry: Boolean,
        showPreview: Boolean?,
        propertyAccess: String? = null,
    ): LinkResult<ShareLink> {
        val chosenAccess = parsePropertyAccess(propertyAccess) ?: return LinkResult.Refused(LinkRefusal.invalid("invalidPropertyAccess"))
        val link = when (val found = manageable(open, actorKey, linkId)) {
            is LinkResult.Done -> found.value
            is LinkResult.Refused -> return found
        }
        if (link.state != LinkState.Active) return LinkResult.Refused(LinkRefusal.notPossible("linkRevoked"))
        if (audience != null) audienceRefusal(open, actorKey, audience)?.let { return LinkResult.Refused(it) }
        passwordRefusal(password)?.let { return LinkResult.Refused(it) }
        expiryRefusal(expiresAt, permanent = clearExpiry && expiresAt == null)?.let { return LinkResult.Refused(it) }
        val pageTarget = link.target.kind == LinkTargetKinds.PAGE
        if ((level != null || (chosenAccess.value != null && pageTarget)) && link.target.kind != LinkTargetKinds.TYPE_TEMPLATE) {
            val tree = open.service.accessSnapshot.tree
            val accessLevel = if (level != null) {
                parseLevel(level) ?: return LinkResult.Refused(LinkRefusal.invalid("invalidLevel"))
            } else {
                tree.entries(PageId(link.target.id))[Subject.Link(linkId)] ?: AccessLevel.View
            }
            // A level change keeps the stored property access; a property access change keeps the level.
            val keptAccess = chosenAccess.value ?: if (pageTarget) tree.access.propertyAccessOf(PageId(link.target.id), Subject.Link(linkId)) else null
            val command = levelCommand(link.target, linkId, accessLevel, keptAccess)
            if (command != null) {
                val result = workspaces.applyAccessCommand(open, actorKey, command)
                if (result is AccessCommandResult.Refused) return LinkResult.Refused(refusalOf(result.reason))
            }
        }
        val changes = ShareLinks.Changes(
            audience = audience,
            passwordHash = password?.let { accounts.hasher.hash(it) },
            removePassword = removePassword,
            expiresAt = expiresAt,
            clearExpiry = clearExpiry,
            showPreview = showPreview?.takeIf { (audience ?: link.audience) == LinkAudiences.ANYONE } ?: if (audience != null && audience != LinkAudiences.ANYONE) false else null,
        )
        val updated = links.update(linkId, changes, actor) ?: return LinkResult.Refused(LinkRefusal.NOT_FOUND)
        return LinkResult.Done(updated)
    }

    /** Reset link: a new address (answers the new token). */
    suspend fun reset(open: OpenWorkspace, actorKey: String, actor: Actor.Person, linkId: LinkId): LinkResult<Pair<ShareLink, String>> {
        when (val found = manageable(open, actorKey, linkId)) {
            is LinkResult.Refused -> return found
            is LinkResult.Done -> if (found.value.state != LinkState.Active) return LinkResult.Refused(LinkRefusal.notPossible("linkRevoked"))
        }
        val token = links.reset(linkId, actor) ?: return LinkResult.Refused(LinkRefusal.NOT_FOUND)
        val link = links.current().link(linkId) ?: return LinkResult.Refused(LinkRefusal.NOT_FOUND)
        return LinkResult.Done(link to token)
    }

    /**
     * Revoke: at once, for everyone (A25); anonymous sessions end and their sockets close. Besides those who may manage
     * the link, its creator may always revoke it (ui-share.md §7: a creator who lost Full on the page since sees it
     * read-only, with Revoke only): revoking only takes access away.
     */
    suspend fun revoke(open: OpenWorkspace, actorKey: String, actor: Actor.Person, linkId: LinkId): LinkResult<Unit> {
        val ownLink = links.current().link(linkId)?.takeIf { it.workspaceId == open.id && it.state != LinkState.Pending && it.createdBy == actor.userId }
        if (ownLink == null) {
            when (val found = manageable(open, actorKey, linkId)) {
                is LinkResult.Refused -> return found
                is LinkResult.Done -> Unit
            }
        }
        if (!links.revoke(linkId, actor)) return LinkResult.Refused(LinkRefusal.notPossible("linkRevoked"))
        return LinkResult.Done(Unit)
    }

    /** Undo of Revoke. */
    suspend fun restore(open: OpenWorkspace, actorKey: String, actor: Actor.Person, linkId: LinkId): LinkResult<ShareLink> {
        when (val found = manageable(open, actorKey, linkId)) {
            is LinkResult.Refused -> return found
            is LinkResult.Done -> Unit
        }
        val link = links.restore(linkId, actor) ?: return LinkResult.Refused(LinkRefusal.notPossible("linkActive"))
        return LinkResult.Done(link)
    }

    /** "Copy link" any time (G-SH1): the token of an active link, for those who may manage it. */
    suspend fun address(open: OpenWorkspace, actorKey: String, linkId: LinkId): LinkResult<Pair<ShareLink, String>> {
        val link = when (val found = manageable(open, actorKey, linkId)) {
            is LinkResult.Done -> found.value
            is LinkResult.Refused -> return found
        }
        val token = links.addressToken(linkId) ?: return LinkResult.Refused(LinkRefusal.notPossible("noAddress"))
        return LinkResult.Done(link to token)
    }

    /**
     * The workspace's links (ui-share.md §7, accounts.md A24 "The workspace's links"): a workspace Admin gets every page,
     * type and template link of [open], an Editor or Viewer only the links they created, each with whether they may
     * manage it now; revoked links while [io.hiki.server.accounts.LinkLimits.REVOKED_RETENTION] lasts. The caller's own
     * links first, then the others, each newest first. Anyone who isn't a member (guests included) gets 404: the list is
     * the workspace's, and they aren't in it.
     */
    fun overview(open: OpenWorkspace, actorKey: String, actor: Actor.Person): LinkResult<WorkspaceLinks> {
        // Not a member (a guest, or no one here): 404, so the answer never tells that the workspace exists.
        if (open.service.visibilityOf(actorKey).role == null) return LinkResult.Refused(LinkRefusal.NOT_FOUND)
        val seesAll = policyOf(open, actorKey).canAdministerWorkspace
        val keptSince = clock.now() - io.hiki.server.accounts.LinkLimits.REVOKED_RETENTION
        val listed = links.current().ofWorkspace(open.id)
            .filter { it.state == LinkState.Active || (it.state == LinkState.Revoked && (it.revokedAt ?: clock.now()) > keptSince) }
            .filter { seesAll || it.createdBy == actor.userId }
            .sortedWith(compareBy<ShareLink> { it.createdBy != actor.userId }.thenByDescending { it.createdAt }.thenByDescending { it.id.value })
        return LinkResult.Done(WorkspaceLinks(listed.map { it to (mayManage(open, actorKey, it.target) == null) }, seesAll))
    }

    /** The status of [link] now ([LinkStatuses]). */
    fun statusOf(link: ShareLink): String = links.current().statusOf(link, clock.now())

    // ---- Reacting to changes ----

    /**
     * Applies every [LinkChange] to the workspaces (see the class) and wakes the expiry scheduler. Runs for the
     * server's lifetime in [scope].
     */
    fun watch(scope: CoroutineScope) {
        scope.launch {
            links.changes.collect { change ->
                try {
                    workspaceChanged(change.workspaceId)
                } catch (failure: Exception) {
                    // A closed or busy workspace reads the roster when it opens; nothing is lost.
                }
                wake.trySend(Unit)
            }
        }
        scope.launch { runExpiryScheduler() }
    }

    /**
     * One workspace after a link change: re-evaluate its principals (if it is open: a closed one reads the roster when it
     * opens) and rebuild `workspace_index` in any case (a kept link makes its holder a guest, who must find the workspace
     * in their list even if nobody had it open).
     */
    suspend fun workspaceChanged(workspaceId: String) {
        val wasOpen = workspaceId in workspaces.registry.openWorkspaceIds()
        workspaces.registry.withWorkspace(workspaceId) { open ->
            if (wasOpen) open.service.refreshPrincipals()
            workspaces.reconcile(open)
        }
    }

    /**
     * Expiry is immediate (A24 "checked at every resolve"): requests check it on every call, and at each link's expiry
     * this ends its anonymous sessions (closing their sockets) and re-evaluates its workspace, so kept-link holders'
     * feeds and open pages lose it at once too. Wakes on every link change; sleeps at most an hour.
     */
    private suspend fun runExpiryScheduler() {
        var handledUpTo: Instant = clock.now()
        while (kotlin.coroutines.coroutineContext.isActive) {
            val now = clock.now()
            val roster = links.current()
            val expired = roster.links.values.filter { link ->
                link.state == LinkState.Active && link.expiresAt != null && link.expiresAt > handledUpTo && link.expiresAt <= now
            }
            handledUpTo = now
            for (link in expired) {
                val ended = links.endSessionsOf(listOf(link.id))
                links.announce(LinkChange(link.workspaceId, link.id, ended))
            }
            val next = roster.nextExpiryAfter(now)
            val wait = (next?.let { it - now } ?: 1.hours).coerceIn(10.milliseconds, 1.hours)
            withTimeoutOrNull(wait) { wake.receive() }
        }
    }

    /** A25's limits on anonymous holders' pushes: 120 operations a minute per session and 1,000 per link. */
    val pushLimiter: AnonymousPushLimiter = AnonymousPushLimiter(accounts.clock)

    /** Re-runs the expiry check now (tests advance their clock, then call this). */
    internal fun wake() {
        wake.trySend(Unit)
    }

    /** Organization settings changed (Allow public links): every link of its workspaces is re-judged. */
    suspend fun organizationSettingsChanged(workspaceIds: Collection<String>) {
        links.reload()
        for (workspaceId in workspaceIds) {
            val ended = links.endAnonymousSessionsWhereOff(workspaceId)
            links.announce(LinkChange(workspaceId, null, ended))
        }
    }

    /** The links of [workspaceId] that [actorKey] may manage, for the admin overviews (server admins: all). */
    fun roster(): LinkRoster = links.current()

    /** Names of a link's creator, for lists. */
    suspend fun creatorName(userId: UserId): String? = accounts.user(userId)?.displayName

}


/**
 * The anonymous holders' write limits (A25 "Rate limits", A35): token buckets of operations, [perSession] a minute per
 * link session and [perLink] a minute per link (every holder of one public link together). In memory; at most
 * [maxKeys] buckets (the fullest, least likely to matter, are dropped first).
 */
class AnonymousPushLimiter(
    private val clock: kotlin.time.Clock,
    private val perSession: Int = 120,
    private val perLink: Int = 1_000,
    private val maxKeys: Int = 20_000,
) {
    private class Bucket(var tokens: Double, var refilledAt: Instant)

    private val mutex = kotlinx.coroutines.sync.Mutex()
    private val buckets = HashMap<String, Bucket>()

    /**
     * Takes [operations] from the session's and the link's buckets; null if allowed, else how long until they would
     * fit (`Retry-After`). Nothing is taken when refused.
     */
    suspend fun tryTake(sessionId: String, linkId: String, operations: Int): kotlin.time.Duration? = mutex.withLock {
        val now = clock.now()
        val session = refreshed("s:$sessionId", perSession, now)
        val link = refreshed("l:$linkId", perLink, now)
        val needed = operations.toDouble()
        if (session.tokens >= needed && link.tokens >= needed) {
            session.tokens -= needed
            link.tokens -= needed
            return@withLock null
        }
        val sessionWait = if (session.tokens >= needed) 0.0 else (needed - session.tokens) * 60.0 / perSession
        val linkWait = if (link.tokens >= needed) 0.0 else (needed - link.tokens) * 60.0 / perLink
        maxOf(sessionWait, linkWait, 1.0).let { kotlin.time.Duration.parse("${it.toLong().coerceAtLeast(1)}s") }
    }

    private fun refreshed(key: String, capacity: Int, now: Instant): Bucket {
        val bucket = buckets.getOrPut(key) {
            if (buckets.size >= maxKeys) buckets.entries.maxByOrNull { it.value.tokens }?.key?.let(buckets::remove)
            Bucket(capacity.toDouble(), now)
        }
        val refill = (now - bucket.refilledAt).inWholeMilliseconds / 60_000.0 * capacity
        bucket.tokens = minOf(capacity.toDouble(), bucket.tokens + refill)
        bucket.refilledAt = now
        return bucket
    }
}
