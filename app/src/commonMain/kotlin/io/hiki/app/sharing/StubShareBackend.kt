package io.hiki.app.sharing

import io.hiki.core.access.AccessCommand
import io.hiki.core.access.AccessExplanation
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.AccessMap
import io.hiki.core.access.AccessPolicy
import io.hiki.core.access.AccessReason
import io.hiki.core.access.AccessState
import io.hiki.core.access.AccessTree
import io.hiki.core.access.CommandVerdict
import io.hiki.core.access.EffectiveEntry
import io.hiki.core.access.LinkId
import io.hiki.core.access.OrgId
import io.hiki.core.access.PrincipalFacts
import io.hiki.core.access.SchemaLevel
import io.hiki.core.access.Subject
import io.hiki.core.access.TypeGrant
import io.hiki.core.access.UserId
import io.hiki.core.access.WorkspaceRole
import io.hiki.core.access.WorkspaceSettings
import io.hiki.core.access.authorize
import io.hiki.core.access.carriesPropertyAccess
import io.hiki.core.access.effectiveEntries
import io.hiki.core.access.explainAccess
import io.hiki.core.access.reachOf
import io.hiki.core.access.resolveAll
import io.hiki.core.access.shareDialog
import io.hiki.core.access.viewAs
import io.hiki.core.accounts.AccessCommandBody
import io.hiki.core.accounts.AccessCommandKinds
import io.hiki.core.accounts.AccessExplanationResponse
import io.hiki.core.accounts.AccessImpactRow
import io.hiki.core.accounts.AccessPreviewResponse
import io.hiki.core.accounts.AccessReasonKinds
import io.hiki.core.accounts.AccessReasonRow
import io.hiki.core.accounts.AccessUnchangedRow
import io.hiki.core.accounts.CreateLinkRequest
import io.hiki.core.accounts.EntrySourceRef
import io.hiki.core.accounts.EveryoneSummary
import io.hiki.core.accounts.KeptLinkSummary
import io.hiki.core.accounts.LinkAddressResponse
import io.hiki.core.accounts.LinkAudiences
import io.hiki.core.accounts.LinkRules
import io.hiki.core.accounts.LinkSessionResponse
import io.hiki.core.accounts.LinkStatuses
import io.hiki.core.accounts.LinkSummary
import io.hiki.core.accounts.LinkTargetKinds
import io.hiki.core.accounts.LinkTargetRef
import io.hiki.core.accounts.PageLevelRow
import io.hiki.core.accounts.PeopleResponse
import io.hiki.core.accounts.PersonKinds
import io.hiki.core.accounts.PersonSummary
import io.hiki.core.accounts.ShareDialogResponse
import io.hiki.core.accounts.ShareMembersRow
import io.hiki.core.accounts.ShareSubjectRow
import io.hiki.core.accounts.ShareTypeRow
import io.hiki.core.accounts.ShareYouRow
import io.hiki.core.accounts.SharedTypeRef
import io.hiki.core.accounts.SharedWithMeResponse
import io.hiki.core.accounts.SubjectKinds
import io.hiki.core.accounts.SubjectRef
import io.hiki.core.accounts.TypeDependencyRow
import io.hiki.core.accounts.TypeShareDialogResponse
import io.hiki.core.accounts.TypeShareRow
import io.hiki.core.accounts.UpdateLinkRequest
import io.hiki.core.accounts.ViewAsResponse
import io.hiki.core.databases.SavedViewId
import io.hiki.core.model.PageId
import io.hiki.core.model.TypeId

/*
 * TEMPORARY (M8.5, until the server's share API is in): an in-memory share backend for tests, previews and the app's
 * debug entry point (accounts.md §12: "an in-memory ACL per page resolved with core's real resolveAccess"). Every level
 * here comes from core's `resolveAccess`/`shareDialog`/`explainAccess`/`viewAs`/`reachOf`, so the screens are exercised
 * against the real rules; the people, pages and tokens are the approved mockup's (Protiki/share/share.html). Remove it
 * (and its debug entry) once `HttpShareBackend` serves the same calls.
 */

/** One person of the TEMPORARY stub world. [orgAdmin]: an owner or admin of the organization (Admin implicitly). */
data class StubPerson(
    val userId: String,
    val name: String,
    val username: String,
    /** [PersonKinds]: `member`, `orgMember`, `guest` or `user` (outside). */
    val kind: String,
    val role: WorkspaceRole? = null,
    val orgAdmin: Boolean = false,
)

/** One page of the TEMPORARY stub world: [liveTypes] are its type memberships (for the schema note). */
data class StubPage(
    val pageId: String,
    val title: String,
    val parentId: String? = null,
    /** Type memberships (type grants reach these pages). */
    val liveTypes: Set<String> = emptySet(),
    /** Types the page's content uses (its database blocks): the schema note's "Guests see the types this page uses". */
    val namedTypes: Set<String> = emptySet(),
)

/** One type of the TEMPORARY stub world. */
data class StubType(val typeId: String, val name: String, val pageCount: Int, val dependsOn: List<TypeDependencyRow> = emptyList())

/** A link of the TEMPORARY stub world. */
private data class StubLink(
    val linkId: String,
    val target: LinkTargetRef,
    var audience: String,
    var level: String,
    var hasPassword: Boolean,
    var expiresAt: Long?,
    val createdBy: String,
    val createdAt: Long,
    var lastUsedAt: Long?,
    var token: String,
    var status: String = LinkStatuses.ACTIVE,
    var showPreview: Boolean = false,
    val templateOptions: io.hiki.core.accounts.TemplateOptions? = null,
    /**
     * Property access on its own page, written with its entry; null: none stored, the audience's default applies
     * (`defaultLinkPropertyAccess`: Anyone and Signed-in users hidden, Members and Admins read; A16, 2026-11-21), as on the server.
     */
    var propertyAccess: io.hiki.core.access.PropertyAccess? = null,
    /** When it was revoked (the workspace links list's Revoked section). */
    var revokedAt: Long? = null,
)

/** The TEMPORARY stub's [AccessTree]: the stub pages and an [AccessState]. */
private class StubAccessTree(private val pages: Map<PageId, StubPage>, val access: AccessState) : AccessTree {
    override fun exists(pageId: PageId): Boolean = pageId in pages
    override fun parent(pageId: PageId): PageId? = pages[pageId]?.parentId?.let(::PageId)
    override fun entries(pageId: PageId): Map<Subject, AccessLevel> = access.entriesOf(pageId)
    override fun propertyAccessOf(pageId: PageId, subject: Subject): io.hiki.core.access.PropertyAccess? = access.propertyAccessOf(pageId, subject)
    override fun mayAddAgentsOf(pageId: PageId, subject: Subject): Boolean = access.mayAddAgentsOf(pageId, subject)
    override fun liveTypesOf(pageId: PageId): Set<TypeId> = pages[pageId]?.liveTypes.orEmpty().map(::TypeId).toSet()
    override fun typeGrants(typeId: TypeId): Map<Subject, TypeGrant> = access.typeGrants[typeId].orEmpty()
    override fun descriptionOf(pageId: PageId): TypeId? = null
    override fun pageIds(): Collection<PageId> = pages.keys
    override fun typesWithGrants(): Collection<TypeId> = access.typeGrants.keys
    override fun typesNamedOn(pageId: PageId): Set<TypeId> = pages[pageId]?.namedTypes.orEmpty().map(::TypeId).toSet()
    override fun savedViewsShownOn(pageId: PageId): Set<SavedViewId> = emptySet()
    override fun typesNamedBy(savedViewId: SavedViewId): Set<TypeId> = emptySet()
    override fun valueTypesOf(typeId: TypeId): Set<TypeId> = emptySet()
    override fun typeIds(): Collection<TypeId> = pages.values.flatMap { it.liveTypes }.toSet().map(::TypeId)
    override fun savedViewIds(): Collection<SavedViewId> = emptyList()
}

/**
 * TEMPORARY: the share API of one workspace held in memory (see the file comment). [callerId] is who calls (the
 * mockup's callers: `u-jan` an organization admin, `u-mira` an editor, `u-anna` a guest); change it to see the dialog
 * as someone else. [offline] makes every call answer [ShareCall.Offline]. [publicLinksAllowed] false refuses the
 * Anyone audience ("Public links are off for this server"). [maxLifetimeDays] is the server's longest link lifetime
 * (null: none): reported in the link rules and enforced as the server does (`expiryTooLate`, also for no expiry).
 *
 * Example (a test): `val backend = StubShareBackend(); val dialog = backend.shareDialog(StubShareBackend.BUDGET).valueOrNull()!!`.
 */
class StubShareBackend(
    pages: List<StubPage> = defaultPages(),
    people: List<StubPerson> = defaultPeople(),
    types: List<StubType> = defaultTypes(),
    override val workspaceId: String = "ontic-labs",
    val workspaceName: String = "Ontic Labs",
    /** The organization's name; null makes it a personal workspace (no "Everyone in", no Members audience). */
    val organizationName: String? = "Ontic",
    var callerId: String = JAN,
    var offline: Boolean = false,
    var publicLinksAllowed: Boolean = true,
    var guestsAllowed: Boolean = true,
    var maxLifetimeDays: Int? = null,
    private val now: () -> Long = { NOW },
    private val serverHost: String = "example.invalid",
    /** TEMPORARY (M9.6): the stub world's agents, keys and grants (shared with a stub Account → Agents). */
    val agentDirectory: io.hiki.app.agents.StubAgentDirectory = io.hiki.app.agents.StubAgentDirectory(callerId = callerId, now = now),
    /** Seeds the Agents row and the agents' grants (M9.6); off for measurements against the pre-agents share reference. */
    private val seedAgents: Boolean = true,
) : ShareBackend {
    private val pagesById: MutableMap<PageId, StubPage> = pages.associateBy { PageId(it.pageId) }.toMutableMap()
    private val peopleById: Map<String, StubPerson> = people.associateBy { it.userId }
    private val typesById: Map<String, StubType> = types.associateBy { it.typeId }
    private var access: AccessState = AccessState(members = people.filter { it.role != null && !it.orgAdmin }.associate { UserId(it.userId) to it.role!! })
    private val links = mutableListOf<StubLink>()
    private val setBy = mutableMapOf<Pair<PageId, Subject>, Pair<String, Long>>()
    private var nextLink = 1

    /** TEMPORARY (M9.6): the Agents row entries by page id (declared before `init`, which seeds them). */
    private val agentsRowEntries = mutableMapOf<String, StubAgentsRowEntry>()

    /** Every command the stub applied, in order (tests assert on it). */
    val appliedCommands: MutableList<List<AccessCommandBody>> = mutableListOf()

    private val orgId = OrgId("ontic")

    init {
        if (pagesById.containsKey(PageId(PROJECTS)) && pagesById.containsKey(PageId(BUDGET))) seedMockup()
    }

    /** The mockup's state: Ben can edit via Projects, Anna can view Budget, an Anyone link on Budget, a members link on Projects. */
    private fun seedMockup() {
        access = access
            .applying(AccessCommand.SetEntry(PageId(PROJECTS), Subject.User(UserId(BEN)), AccessLevel.Edit))
            .applying(AccessCommand.SetEntry(PageId(BUDGET), Subject.User(UserId(ANNA)), AccessLevel.View))
        setBy[PageId(PROJECTS) to Subject.User(UserId(BEN))] = "Jan" to OCTOBER_3
        setBy[PageId(BUDGET) to Subject.User(UserId(ANNA))] = "Jan" to NOVEMBER_12
        addLink(StubLink("l1", LinkTargetRef(LinkTargetKinds.PAGE, BUDGET), LinkAudiences.ANYONE, WireLevels.VIEW, true, DECEMBER_1, JAN, NOVEMBER_12, NOW - 2 * HOUR, "k7Qm2xV9pLwR"))
        // M9.6: the Agents row allows editing from Projects; Mira's Research helper reads Budget, Jan's Claude the Release plan.
        if (organizationName != null && seedAgents) {
            agentsRowEntries[PROJECTS] = StubAgentsRowEntry(WireLevels.EDIT, "Mira Kovač", NOVEMBER_12 - 8 * DAY)
            putAgentGrant(BUDGET, io.hiki.app.agents.StubAgentDirectory.HELPER, WireLevels.VIEW, "Mira Kovač", NOVEMBER_12)
            if (pagesById.containsKey(PageId("p-release"))) putAgentGrant("p-release", io.hiki.app.agents.StubAgentDirectory.CLAUDE, WireLevels.VIEW, "Jan", NOVEMBER_12)
        }
        // A personal workspace has no organization audience (M9.2).
        if (organizationName != null) addLink(StubLink("l2", LinkTargetRef(LinkTargetKinds.PAGE, PROJECTS), LinkAudiences.ORG_MEMBERS, WireLevels.EDIT, false, null, JAN, OCTOBER_3, NOW - DAY, "Hc3tB8nZq1aE"))
        if (typesById.containsKey(BUDGET_LINE)) {
            access = access
                .applying(AccessCommand.SetTypeGrant(TypeId(BUDGET_LINE), Subject.User(UserId(ANNA)), SchemaLevel.View, AccessLevel.View))
                .applying(AccessCommand.SetTypeGrant(TypeId(BUDGET_LINE), Subject.User(UserId(BEN)), SchemaLevel.Edit, AccessLevel.Edit))
            addLink(StubLink("l3", LinkTargetRef(LinkTargetKinds.TYPE_PAGES, BUDGET_LINE), LinkAudiences.ANYONE, WireLevels.VIEW, false, DECEMBER_1, JAN, NOVEMBER_12, null, "Tq4mX8wLp2Rb"))
        }
    }

    private fun addLink(link: StubLink) {
        links += link
        writeLinkEntry(link)
    }

    /** A page link's entry: its level and property access (both kept when only one changes, as the server does). */
    private fun writeLinkEntry(link: StubLink) {
        if (link.target.kind == LinkTargetKinds.PAGE) access = access.applying(AccessCommand.SetEntry(PageId(link.target.id), Subject.Link(LinkId(link.linkId)), levelOfWire(link.level), link.propertyAccess))
    }

    /** As the server's share dialog (A16): an entry's stored property access, else its subject's default; null for subjects without one. */
    private fun propertyAccessWire(entry: EffectiveEntry?, orgMember: Boolean): String? {
        if (entry == null || !entry.subject.carriesPropertyAccess) return null
        return (entry.propertyAccess ?: io.hiki.core.access.defaultPropertyAccess(entry.subject, orgMember)).wireName
    }

    /** A member of the workspace's organization (member, organization member outside the workspace, admin). */
    private fun isOrgMember(person: StubPerson?): Boolean =
        organizationName != null && person != null && (person.kind == PersonKinds.MEMBER || person.kind == PersonKinds.ORG_MEMBER || person.orgAdmin)

    /** Adds or replaces pages (the debug entry point mirrors the app's page tree). */
    fun putPages(newPages: List<StubPage>) {
        newPages.forEach { pagesById[PageId(it.pageId)] = it }
    }

    // -----------------------------------------------------------------------------------------------------------------
    // Principals

    private fun tree(): StubAccessTree = StubAccessTree(pagesById, access)

    private fun factsOf(userId: String): PrincipalFacts {
        val person = peopleById[userId]
        val subjects = mutableSetOf<Subject>(Subject.User(UserId(userId)))
        val role = when {
            person == null -> null
            person.orgAdmin -> WorkspaceRole.Admin
            else -> access.members[UserId(userId)]
        }
        if (organizationName != null && (person?.kind == PersonKinds.MEMBER || person?.kind == PersonKinds.ORG_MEMBER || person?.orgAdmin == true)) subjects += Subject.OrgMembers(orgId)
        if (role != null) subjects += Subject.WorkspaceMembers
        for (group in stubGroups) if (userId in group.memberIds) subjects += Subject.Group(io.hiki.core.access.GroupId(group.id))
        return PrincipalFacts(subjects, role, WorkspaceSettings())
    }

    /**
     * TEMPORARY (until the stub is retired; the server's groups are real since M8.7): one group of the stub's
     * organization, "Engineering", holding Ben, so the dialog's group rows, picker and expand have something to show.
     */
    private class StubGroup(val id: String, val name: String, val memberIds: List<String>)

    private val stubGroups = listOf(StubGroup(ENGINEERING, "Engineering", listOf(BEN)))

    /** Engineering is the server's group, so a personal page shares with it too (M9.2: "Engineering · Ontic"). */
    private fun groupScopeRef(): io.hiki.core.accounts.GroupScopeRef = io.hiki.core.accounts.GroupScopeRef("org", orgId.value, organizationName ?: SERVER_ORGANIZATION)

    private fun linkFacts(linkId: String): PrincipalFacts = PrincipalFacts(
        setOf(Subject.Link(LinkId(linkId))), null,
        linkPropertyDefaults = mapOf(LinkId(linkId) to io.hiki.core.access.defaultLinkPropertyAccess(links.firstOrNull { it.linkId == linkId }?.audience)),
    )

    private fun callerPolicy(): AccessPolicy = AccessPolicy(factsOf(callerId), tree())

    private fun <Value> call(block: () -> ShareCall<Value>): ShareCall<Value> = if (offline) ShareCall.Offline else block()

    private fun personName(subject: Subject): String = when (subject) {
        is Subject.User -> peopleById[subject.userId.value]?.name ?: subject.userId.value
        is Subject.OrgMembers -> "Everyone in ${organizationName ?: "the organization"}"
        Subject.WorkspaceMembers -> "Everyone in $workspaceName"
        is Subject.Link -> links.firstOrNull { it.linkId == subject.linkId.value }?.let { audienceLong(it.audience, organizationName) } ?: "A link"
        is Subject.Group -> stubGroups.firstOrNull { it.id == subject.groupId.value }?.name ?: subject.groupId.value
        // TEMPORARY (M9.6): the stub keeps agents in its agent directory, not in core's entries.
        is Subject.Agent -> agentDirectory.agentsById[subject.agentId.value]?.name ?: subject.agentId.value
        Subject.Agents -> "Agents"
    }

    private fun sourceRef(entry: EffectiveEntry?, policy: AccessPolicy): EntrySourceRef? = entry?.let {
        EntrySourceRef(it.source.inherited, it.source.pageId.value.takeIf { pageId -> policy.canView(PageId(pageId)) })
    }

    /** The nearest entry for [subject] strictly above [pageId] (what an own entry overrides: "changed here"). */
    private fun inheritedEntry(pageId: PageId, subject: Subject): EffectiveEntry? {
        val parent = pagesById[pageId]?.parentId ?: return null
        return effectiveEntries(PageId(parent), tree()).firstOrNull { it.subject == subject }?.let { it.copy(source = it.source.copy(inherited = true)) }
    }

    private fun verdictText(verdict: CommandVerdict): String? = (verdict as? CommandVerdict.Refused)?.reason?.name?.replaceFirstChar { it.lowercase() }

    // -----------------------------------------------------------------------------------------------------------------
    // ShareBackend

    override suspend fun shareDialog(pageId: String): ShareCall<ShareDialogResponse> = call {
        val policy = callerPolicy()
        val page = PageId(pageId)
        val model = shareDialog(page, policy) ?: return@call ShareCall.NotFound
        val caller = peopleById[callerId]
        val you = ShareYouRow(
            userId = callerId,
            name = caller?.name ?: callerId,
            username = caller?.username ?: callerId,
            level = model.yourAccess.level.wire(),
            reason = youReason(model.yourAccess, caller),
            roleName = factsOf(callerId).workspaceRole?.name,
            organizationName = organizationName,
            guest = caller?.kind == PersonKinds.GUEST || caller?.kind == PersonKinds.USER,
        )
        val capEntry = model.members.cap
        val capChangedHere = capEntry != null && !capEntry.source.inherited && inheritedEntry(page, Subject.WorkspaceMembers) != null
        val inheritedCap = if (capChangedHere) inheritedEntry(page, Subject.WorkspaceMembers) else null
        val members = ShareMembersRow(
            workspaceName = workspaceName,
            memberCount = peopleById.values.count { it.kind == PersonKinds.MEMBER },
            cap = capEntry?.level?.wire(),
            source = sourceRef(capEntry, policy),
            changedHere = capChangedHere,
            inheritedCap = inheritedCap?.level?.wire(),
            inheritedSource = sourceRef(inheritedCap, policy),
            editorsMayShare = true,
            editable = verdictText(model.members.editable),
        )
        val peopleRows = model.people
            .filter { it.entry.subject !is Subject.Link }
            .map { row ->
                val subject = row.entry.subject
                val person = (subject as? Subject.User)?.let { peopleById[it.userId.value] }
                val overridden = if (!row.entry.source.inherited) inheritedEntry(page, subject) else null
                val guest = person != null && person.kind != PersonKinds.MEMBER && !person.orgAdmin
                val orgMember = subject is Subject.OrgMembers || isOrgMember(person)
                ShareSubjectRow(
                    subject = subject.toRef(),
                    name = personName(subject),
                    username = person?.username,
                    guest = guest,
                    propertyAccess = propertyAccessWire(row.entry, orgMember),
                    inheritedPropertyAccess = propertyAccessWire(overridden, orgMember),
                    outsideWorkspace = guest || subject is Subject.OrgMembers,
                    fromOrganization = guest && orgMember,
                    memberCount = if (subject is Subject.OrgMembers) peopleById.values.count { it.kind == PersonKinds.MEMBER || it.kind == PersonKinds.ORG_MEMBER } else null,
                    level = row.entry.level.wire(),
                    source = sourceRef(row.entry, policy)!!,
                    changedHere = overridden != null,
                    inheritedLevel = overridden?.level?.wire(),
                    inheritedSource = sourceRef(overridden, policy),
                    editable = verdictText(row.editable),
                    // Page-level "May add agents" (accounts.md 17): people only here; org admins have it anyway.
                    mayAddAgents = row.entry.mayAddAgents.takeIf { subject is Subject.User },
                    inheritedMayAddAgents = overridden?.mayAddAgents,
                    mayAddAgentsInWorkspace = model.canShare && (person?.orgAdmin == true || person?.userId in workspaceAgentAdders),
                )
            }
            // Members before guests (§1.4), then own entries before inherited ones.
            .sortedWith(compareBy({ it.guest }, { it.source.inherited && !it.changedHere }))
            .plus(groupRows(model, page, policy))
        val typeRows = model.typeShares.map { share ->
            ShareTypeRow(share.grant.subject.toRef(), personName(share.grant.subject), share.grant.typeId.value, typesById[share.grant.typeId.value]?.name ?: share.grant.typeId.value, share.grant.pages.wire())
        }
        ShareCall.Ok(
            ShareDialogResponse(
                workspaceId = workspaceId,
                pageId = pageId,
                canShare = model.canShare,
                you = you,
                adminsLabel = if (organizationName != null) "Admins via $organizationName" else "Owner",
                organizationName = organizationName,
                workspaceKind = if (organizationName == null) io.hiki.core.accounts.WorkspaceKinds.PERSONAL else io.hiki.core.accounts.WorkspaceKinds.SHARED,
                mayAddAgents = callerMayAddAgents(),
                members = members,
                people = peopleRows,
                typeShares = typeRows,
                links = if (model.canShare) linksOn(page, policy) else emptyList(),
                linkRules = if (model.canShare) linkRules(caller) else null,
                typesSharedAlong = (model.typesSharedAlong.map { it.value } + pagesById[page]?.namedTypes.orEmpty()).distinct()
                    .map { SharedTypeRef(it, typesById[it]?.name ?: it) },
                guestsAllowed = guestsAllowed,
                subtreePages = subtreeOf(page).count { policy.canView(it) },
                canSetAgentFlags = model.canShare,
                // Guest invites (guest-accounts.md Q2): as the server, only with the share right and guests allowed.
                mayInviteGuests = model.canShare && guestsAllowed && guestInviteRefusal == null,
                guestInviteRefusal = guestInviteRefusal.takeIf { model.canShare && guestsAllowed },
                guestsPerMember = 20.takeIf { guestInviteRefusal == io.hiki.core.accounts.GuestRefusals.GUEST_LIMIT_REACHED },
            ),
        )
    }

    /**
     * TEMPORARY (guest-accounts.md Q2): why the caller may not invite guests here (null: they may, with the share right),
     * and the invites created, newest last.
     */
    var guestInviteRefusal: String? = null
    val guestInvites: MutableList<io.hiki.core.accounts.CreateGuestInviteRequest> = mutableListOf()

    /** TEMPORARY: people allowed to add agents in the whole workspace (the rows' static "May add agents"). */
    val workspaceAgentAdders: MutableSet<String> = mutableSetOf()

    override suspend fun createGuestInvite(request: io.hiki.core.accounts.CreateGuestInviteRequest): ShareCall<io.hiki.core.accounts.GuestInviteCreated> = call {
        guestInviteRefusal?.let { return@call ShareCall.Refused(if (it == io.hiki.core.accounts.GuestRefusals.GUEST_LIMIT_REACHED) "notPossible" else "readOnly", it) }
        val share = request.share
        if (share != null) {
            if (!callerPolicy().canShare(PageId(share.pageId))) return@call ShareCall.Refused("readOnly", "needsFullAccess")
            if (!guestsAllowed) return@call ShareCall.Refused("readOnly", "guestsNotAllowed")
            if (share.level == WireLevels.FULL) return@call ShareCall.Refused("invalidLevel", null)
        }
        val username = request.username?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (username != null && peopleById.values.any { it.username == username }) return@call ShareCall.Refused("usernameTaken", null)
        guestInvites += request
        val id = "gi-stub-${guestInvites.size}"
        ShareCall.Ok(
            io.hiki.core.accounts.GuestInviteCreated(
                id, "https://ontic.example/invite/${newToken()}", now() + request.expiresInDays * 86_400_000L,
                request.removeAfter, username, share,
            ),
        )
    }

    /** The group rows (ui-groups.md §2.2): members only for member callers (GR7). */
    private fun groupRows(model: io.hiki.core.access.ShareDialogModel, page: PageId, policy: AccessPolicy): List<ShareSubjectRow> {
        val callerIsMember = policy.facts.workspaceRole != null
        return model.groups.mapNotNull { row ->
            val subject = row.entry.subject as? Subject.Group ?: return@mapNotNull null
            val group = stubGroups.firstOrNull { it.id == subject.groupId.value } ?: return@mapNotNull null
            val overridden = if (!row.entry.source.inherited) inheritedEntry(page, subject) else null
            ShareSubjectRow(
                subject = subject.toRef(),
                name = group.name,
                memberCount = group.memberIds.size,
                level = row.entry.level.wire(),
                source = sourceRef(row.entry, policy)!!,
                changedHere = overridden != null,
                inheritedLevel = overridden?.level?.wire(),
                inheritedSource = sourceRef(overridden, policy),
                editable = verdictText(row.editable),
                propertyAccess = propertyAccessWire(row.entry, orgMember = organizationName != null),
                inheritedPropertyAccess = propertyAccessWire(overridden, orgMember = organizationName != null),
                // A group with a workspace role makes its members members: property access limits nobody then.
                outsideWorkspace = subject.groupId !in access.groupRoles,
                groupScope = groupScopeRef(),
                groupMembers = if (callerIsMember) group.memberIds.mapNotNull { peopleById[it] }.map { PersonSummary(it.userId, it.username, it.name, it.kind) } else null,
            )
        }
    }

    private fun youReason(explanation: AccessExplanation, caller: StubPerson?): String = when (val decisive = explanation.decisive) {
        AccessReason.WorkspaceAdmin -> if (caller?.orgAdmin == true) "orgAdmin" else "admin"
        is AccessReason.RoleBaseline -> "role"
        is AccessReason.TypeGrantPages -> "typeShare"
        is AccessReason.Entry -> if (decisive.entry.subject is Subject.Link) "link" else "entry"
        else -> "entry"
    }

    private fun subtreeOf(pageId: PageId): List<PageId> {
        val result = mutableListOf(pageId)
        var index = 0
        while (index < result.size) {
            val current = result[index++]
            result += pagesById.values.filter { it.parentId == current.value }.map { PageId(it.pageId) }
        }
        return result
    }

    private fun ancestorsOf(pageId: PageId): List<PageId> = generateSequence(pagesById[pageId]?.parentId?.let(::PageId)) { pagesById[it]?.parentId?.let(::PageId) }.toList()

    private fun linksOn(pageId: PageId, policy: AccessPolicy): List<LinkSummary> {
        val chain = listOf(pageId) + ancestorsOf(pageId)
        return links.filter { it.status == LinkStatuses.ACTIVE && it.target.kind == LinkTargetKinds.PAGE && PageId(it.target.id) in chain }
            .sortedBy { chain.indexOf(PageId(it.target.id)) }
            .map { link ->
                val inherited = link.target.id != pageId.value
                val here = effectiveEntries(pageId, tree()).firstOrNull { it.subject == Subject.Link(LinkId(link.linkId)) }
                summaryOf(link, policy).copy(
                    inherited = inherited,
                    levelHere = if (inherited) here?.level?.wire() else null,
                    propertyAccessHere = if (inherited) here?.let { (it.propertyAccess ?: io.hiki.core.access.defaultLinkPropertyAccess(link.audience)).wireName } else null,
                    excludedHere = inherited && here?.level == AccessLevel.None && !here.source.inherited,
                )
            }
    }

    private fun summaryOf(link: StubLink, policy: AccessPolicy? = null): LinkSummary = LinkSummary(
        linkId = link.linkId,
        workspaceId = workspaceId,
        target = link.target,
        audience = link.audience,
        level = link.level,
        hasPassword = link.hasPassword,
        expiresAt = link.expiresAt,
        createdBy = link.createdBy,
        createdByName = peopleById[link.createdBy]?.name,
        createdAt = link.createdAt,
        lastUsedAt = link.lastUsedAt,
        showPreview = link.showPreview,
        status = link.status,
        propertyAccess = (link.propertyAccess ?: io.hiki.core.access.defaultLinkPropertyAccess(link.audience)).wireName,
        propertyAccessExplicit = link.propertyAccess != null && link.target.kind == LinkTargetKinds.PAGE,
        setOn = link.target.id.takeIf { policy == null || link.target.kind != LinkTargetKinds.PAGE || policy.canView(PageId(it)) },
        templateOptions = link.templateOptions,
        revokedAt = link.revokedAt,
    )

    private fun linkRules(caller: StubPerson?): LinkRules {
        val reasons = mutableMapOf<String, String>()
        if (!publicLinksAllowed) reasons[LinkAudiences.ANYONE] = "publicLinksOff"
        if (organizationName == null) reasons[LinkAudiences.ORG_MEMBERS] = "personalWorkspace"
        if (caller?.kind == PersonKinds.GUEST) reasons[LinkAudiences.ANYONE] = "guestsNever"
        return LinkRules(
            allowed = LinkAudiences.all.filter { it !in reasons },
            reasons = reasons,
            defaultAudience = if (organizationName != null) LinkAudiences.ORG_MEMBERS else LinkAudiences.SIGNED_IN,
            maxLinksPerPage = MAX_LINKS,
            maxLifetimeDays = maxLifetimeDays,
        )
    }

    override suspend fun people(query: String): ShareCall<PeopleResponse> = call {
        val text = query.trim().removePrefix("@").lowercase()
        if (text.isEmpty()) return@call ShareCall.Ok(PeopleResponse(emptyList(), null, guestsAllowed))
        val prefixMatches = peopleById.values.filter { person ->
            person.userId != callerId && person.kind != PersonKinds.USER &&
                (person.username.startsWith(text) || person.name.lowercase().split(' ').any { it.startsWith(text) })
        }
        val exact = peopleById.values.filter { it.kind == PersonKinds.USER && it.username == text }
        val everyone = organizationName?.takeIf { name -> "everyone".startsWith(text) || name.lowercase().startsWith(text) }
            ?.let { EveryoneSummary(orgId.value, it, peopleById.values.count { person -> person.kind == PersonKinds.MEMBER || person.kind == PersonKinds.ORG_MEMBER }) }
        ShareCall.Ok(
            PeopleResponse(
                people = (prefixMatches + exact).map { PersonSummary(it.userId, it.username, it.name, it.kind, it.role?.name ?: if (it.orgAdmin) "Admin" else null) },
                everyone = everyone,
                guestsAllowed = guestsAllowed,
                groups = if (factsOf(callerId).workspaceRole == null) emptyList() else stubGroups.filter { group -> group.name.lowercase().split(' ').any { it.startsWith(text) } }
                    .map { io.hiki.core.accounts.GroupSummary(it.id, it.name, groupScopeRef(), memberCount = it.memberIds.size) },
            ),
        )
    }

    override suspend fun explain(pageId: String, subject: SubjectRef?): ShareCall<AccessExplanationResponse> = call {
        val page = PageId(pageId)
        val policy = callerPolicy()
        if (!policy.canView(page)) return@call ShareCall.NotFound
        val ref = subject ?: SubjectRef(SubjectKinds.USER, callerId)
        val tree = tree()
        when (ref.kind) {
            SubjectKinds.WORKSPACE_MEMBERS -> {
                val cap = effectiveEntries(page, tree).firstOrNull { it.subject == Subject.WorkspaceMembers }
                val capLevel = cap?.level
                fun capped(level: AccessLevel) = if (capLevel != null && capLevel < level) capLevel else level
                val reasons = listOf(
                    AccessReasonRow(AccessReasonKinds.ROLE, AccessLevel.Full.wire(), roleName = "Admin"),
                    AccessReasonRow(AccessReasonKinds.ROLE, capped(AccessLevel.Full).wire(), roleName = "Editor", cap = capLevel?.wire(), capSource = sourceRef(cap, policy)),
                    AccessReasonRow(AccessReasonKinds.ROLE, capped(AccessLevel.View).wire(), roleName = "Viewer", cap = capLevel?.wire(), capSource = sourceRef(cap, policy)),
                )
                ShareCall.Ok(AccessExplanationResponse(ref, "Everyone in $workspaceName", capLevel?.wire() ?: AccessLevel.Full.wire(), reasons))
            }
            SubjectKinds.LINK -> {
                val link = links.firstOrNull { it.linkId == ref.id } ?: return@call ShareCall.NotFound
                val explanation = explainAccess(linkFacts(link.linkId), page, tree)
                val reasons = explanation.reasons.map { reasonRow(it, it == explanation.decisive, policy) }
                    .map { it.copy(kind = AccessReasonKinds.LINK, audience = link.audience, hasPassword = link.hasPassword, expiresAt = link.expiresAt) }
                ShareCall.Ok(AccessExplanationResponse(ref, audienceLong(link.audience, organizationName), explanation.level.wire(), reasons))
            }
            SubjectKinds.USER -> {
                val userId = ref.id ?: return@call ShareCall.NotFound
                val person = peopleById[userId] ?: return@call ShareCall.NotFound
                val facts = factsOf(userId)
                val explanation = explainAccess(facts, page, tree)
                val reasons = explanation.reasons.map { reasonRow(it, it == explanation.decisive, policy, person) }.toMutableList()
                if (!facts.isMember) {
                    val reach = reachOf(facts, tree).levels.visiblePages.count { policy.canView(it) }
                    reasons += AccessReasonRow(AccessReasonKinds.GUEST_REACH, AccessLevel.None.wire(), pagesVisible = reach, subjectName = person.name)
                }
                ShareCall.Ok(AccessExplanationResponse(ref, person.name, explanation.level.wire(), reasons))
            }
            SubjectKinds.ORG_MEMBERS -> {
                val entry = effectiveEntries(page, tree).firstOrNull { it.subject is Subject.OrgMembers } ?: return@call ShareCall.NotFound
                val row = AccessReasonRow(AccessReasonKinds.ENTRY, entry.level.wire(), decides = true, source = sourceRef(entry, policy), setByName = setBy[entry.source.pageId to entry.subject]?.first, setAt = setBy[entry.source.pageId to entry.subject]?.second)
                ShareCall.Ok(AccessExplanationResponse(ref, personName(entry.subject), entry.level.wire(), listOf(row)))
            }
            else -> ShareCall.NotFound
        }
    }

    private fun reasonRow(reason: AccessReason, decides: Boolean, policy: AccessPolicy, person: StubPerson? = null): AccessReasonRow = when (reason) {
        AccessReason.WorkspaceAdmin -> AccessReasonRow(if (person?.orgAdmin == true) AccessReasonKinds.ORG_ADMIN else AccessReasonKinds.ADMIN, reason.level.wire(), decides)
        is AccessReason.RoleBaseline -> AccessReasonRow(
            AccessReasonKinds.ROLE, reason.level.wire(), decides, roleName = reason.role.name, cap = reason.cap?.level?.wire(), capSource = sourceRef(reason.cap, policy),
        )
        is AccessReason.Entry -> AccessReasonRow(
            AccessReasonKinds.ENTRY, reason.level.wire(), decides, source = sourceRef(reason.entry, policy),
            setByName = setBy[reason.entry.source.pageId to reason.entry.subject]?.first, setAt = setBy[reason.entry.source.pageId to reason.entry.subject]?.second,
            subjectName = personName(reason.entry.subject),
        )
        is AccessReason.TypeGrantPages -> AccessReasonRow(AccessReasonKinds.TYPE_SHARE, reason.level.wire(), decides, typeName = typesById[reason.typeId.value]?.name ?: reason.typeId.value)
        is AccessReason.DescriptionPage -> AccessReasonRow(AccessReasonKinds.DESCRIPTION_PAGE, reason.level.wire(), decides)
        else -> AccessReasonRow(AccessReasonKinds.NONE, AccessLevel.None.wire(), decides)
    }

    private fun commandOf(body: AccessCommandBody): AccessCommand? {
        val subject = body.subject.toSubject() ?: return null
        return when (body.kind) {
            AccessCommandKinds.SET_ENTRY -> {
                val pageId = PageId(body.pageId ?: return null)
                val level = body.level?.let(::levelOfWire)
                // As the server: missing keeps an existing entry's stored value; removing the entry removes it.
                val propertyAccess = when (val name = body.propertyAccess) {
                    null -> if (level == null) null else access.propertyAccessOf(pageId, subject)
                    else -> io.hiki.core.access.PropertyAccess.ofWire(name) ?: return null
                }
                // As the server (accounts.md 17): missing keeps the flag the subject has here, own or inherited.
                val mayAddAgents = body.mayAddAgents ?: if (level != null && level > AccessLevel.None && (subject is Subject.User || subject is Subject.Group)) {
                    effectiveEntries(pageId, tree()).firstOrNull { it.subject == subject }?.mayAddAgents ?: false
                } else {
                    null
                }
                AccessCommand.SetEntry(pageId, subject, level, propertyAccess, mayAddAgents)
            }
            AccessCommandKinds.SET_TYPE_GRANT -> AccessCommand.SetTypeGrant(
                TypeId(body.typeId ?: return null), subject, SchemaLevel.entries.firstOrNull { it.name.lowercase() == body.schema } ?: SchemaLevel.None, levelOfWire(body.pages),
            )
            else -> null
        }
    }

    override suspend fun preview(commands: List<AccessCommandBody>): ShareCall<AccessPreviewResponse> = call {
        val parsed = commands.map { commandOf(it) ?: return@call ShareCall.Refused("invalidCommand", null) }
        val before = tree()
        var state = access
        var refusal: String? = null
        for (command in parsed) {
            val verdict = AccessPolicy(factsOf(callerId), StubAccessTree(pagesById, state)).authorize(command)
            if (verdict is CommandVerdict.Refused && refusal == null) refusal = verdictText(verdict)
            state = state.applying(command)
        }
        val after = StubAccessTree(pagesById, state)
        val pageId = parsed.filterIsInstance<AccessCommand.SetEntry>().lastOrNull()?.pageId
        val callerBefore = resolveAll(factsOf(callerId), before)
        val callerAfter = resolveAll(factsOf(callerId), after)
        val counted = callerBefore.visiblePages + callerAfter.visiblePages
        fun impact(userId: String, you: Boolean): AccessImpactRow {
            val facts = factsOf(userId)
            val levelsBefore = resolveAll(facts, before)
            val levelsAfter = resolveAll(facts, after)
            var gained = 0
            var lost = 0
            var changed = 0
            for (page in counted) {
                val was = levelsBefore.levelOf(page)
                val now = levelsAfter.levelOf(page)
                when {
                    was == now -> Unit
                    was < AccessLevel.View && now >= AccessLevel.View -> gained++
                    was >= AccessLevel.View && now < AccessLevel.View -> lost++
                    else -> changed++
                }
            }
            return AccessImpactRow(
                Subject.User(UserId(userId)).toRef(), peopleById[userId]?.name ?: userId, you,
                pageId?.let { levelsBefore.levelOf(it).wire() }, pageId?.let { levelsAfter.levelOf(it).wire() }, gained, lost, changed,
            )
        }
        val you = impact(callerId, you = true)
        val others = peopleById.values.filter { it.userId != callerId && it.kind != PersonKinds.USER }.map { impact(it.userId, you = false) }
        val changes = others.filter { it.before != it.after || it.pagesLost + it.pagesChanged + it.pagesGained > 0 }
        val unchanged = others.filter { it !in changes && levelOfWire(it.before) > AccessLevel.None && peopleById[it.subject.id]?.orgAdmin != true }
            .mapNotNull { row ->
                val userId = row.subject.id ?: return@mapNotNull null
                val explanation = explainAccess(factsOf(userId), pageId ?: return@mapNotNull null, after)
                val decisive = explanation.decisive as? AccessReason.Entry ?: return@mapNotNull null
                AccessUnchangedRow(row.subject, row.name, explanation.level.wire(), AccessReasonKinds.ENTRY, sourceRef(decisive.entry, callerPolicy()))
            }
        val youExplanation = pageId?.let { explainAccess(factsOf(callerId), it, before) }
        val lowers = levelOfWire(you.after) < levelOfWire(you.before) || you.pagesLost > 0
        ShareCall.Ok(
            AccessPreviewResponse(
                refusal = refusal,
                you = you,
                changes = changes,
                unchanged = unchanged,
                lowersOwnAccess = lowers,
                losesOwnShareRight = you.before == WireLevels.FULL && you.after != WireLevels.FULL,
                ownAccessFromRole = youExplanation?.decisive is AccessReason.RoleBaseline,
                subtreePages = pageId?.let { page -> subtreeOf(page).count { callerBefore.levelOf(it) >= AccessLevel.View } } ?: 1,
            ),
        )
    }

    override suspend fun apply(commands: List<AccessCommandBody>): ShareCall<Unit> = call {
        val parsed = commands.map { commandOf(it) ?: return@call ShareCall.Refused("invalidCommand", null) }
        var state = access
        for (command in parsed) {
            // G-SH3: each command is authorized against the state after the ones before it.
            val verdict = AccessPolicy(factsOf(callerId), StubAccessTree(pagesById, state)).authorize(command)
            if (verdict is CommandVerdict.Refused) return@call ShareCall.Refused(if (verdict.reason.refusal.name == "NotFound") "notFound" else "readOnly", verdictText(verdict))
            if (command is AccessCommand.SetEntry && command.subject is Subject.User && levelOfWire(command.level?.wire()) > AccessLevel.None) {
                val person = peopleById[(command.subject as Subject.User).userId.value]
                if (person != null && person.kind == PersonKinds.USER && !guestsAllowed) return@call ShareCall.Refused("notPossible", "guestsNotAllowed")
            }
            state = state.applying(command)
            if (command is AccessCommand.SetEntry) setBy[command.pageId to command.subject] = (peopleById[callerId]?.name ?: callerId) to now()
        }
        access = state
        appliedCommands += commands
        ShareCall.Ok(Unit)
    }

    override suspend fun createLink(request: CreateLinkRequest): ShareCall<LinkAddressResponse> = call {
        val policy = callerPolicy()
        val target = request.target
        if (target.kind == LinkTargetKinds.PAGE) {
            if (!policy.canView(PageId(target.id))) return@call ShareCall.NotFound
            if (!policy.canShare(PageId(target.id))) return@call ShareCall.Refused("readOnly", "needsFullAccess")
            if (links.count { it.status == LinkStatuses.ACTIVE && it.target == target } >= MAX_LINKS) return@call ShareCall.Refused("notPossible", "tooManyLinks")
        } else if (!policy.canAdministerWorkspace) {
            return@call ShareCall.Refused("readOnly", "needsWorkspaceAdmin")
        }
        if (request.audience !in linkRules(peopleById[callerId]).allowed) return@call ShareCall.Refused("readOnly", "audienceNotAllowed")
        if (request.level == WireLevels.FULL) return@call ShareCall.Refused("invalidLevel", "linkCannotHaveFull")
        if (request.password != null && request.password!!.length < 8) return@call ShareCall.Refused("invalidPassword", "passwordTooShort")
        if (tooLate(request.expiresAt)) return@call ShareCall.Refused("invalid", "expiryTooLate")
        val link = StubLink(
            linkId = "l-stub-${nextLink++}",
            target = target,
            audience = request.audience,
            level = request.level,
            hasPassword = request.password != null,
            expiresAt = request.expiresAt,
            createdBy = callerId,
            createdAt = now(),
            lastUsedAt = null,
            token = newToken(),
            showPreview = request.showPreview,
            templateOptions = request.templateOptions,
            propertyAccess = io.hiki.core.access.PropertyAccess.ofWire(request.propertyAccess),
        )
        addLink(link)
        ShareCall.Ok(LinkAddressResponse(summaryOf(link), addressOf(link)))
    }

    private fun addressOf(link: StubLink): String = "https://$serverHost/s/${link.token}"

    private fun newToken(): String {
        val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"
        return (1..12).map { alphabet[kotlin.random.Random.nextInt(alphabet.length)] }.joinToString("")
    }

    private fun manageable(linkId: String): StubLink? {
        val link = links.firstOrNull { it.linkId == linkId } ?: return null
        val policy = callerPolicy()
        return if (link.target.kind == LinkTargetKinds.PAGE) link.takeIf { policy.canShare(PageId(it.target.id)) } else link.takeIf { policy.canAdministerWorkspace }
    }

    override suspend fun updateLink(linkId: String, request: UpdateLinkRequest): ShareCall<LinkSummary> = call {
        val link = manageable(linkId) ?: return@call ShareCall.NotFound
        if ((request.expiresAt != null || request.clearExpiry) && tooLate(request.expiresAt)) return@call ShareCall.Refused("invalid", "expiryTooLate")
        request.audience?.let { audience ->
            if (audience !in linkRules(peopleById[callerId]).allowed) return@call ShareCall.Refused("readOnly", "audienceNotAllowed")
            link.audience = audience
        }
        request.level?.let { level ->
            if (level == WireLevels.FULL) return@call ShareCall.Refused("invalidLevel", "linkCannotHaveFull")
            link.level = level
        }
        request.propertyAccess?.let { name ->
            link.propertyAccess = io.hiki.core.access.PropertyAccess.ofWire(name) ?: return@call ShareCall.Refused("invalid", "invalidPropertyAccess")
        }
        if (request.level != null || request.propertyAccess != null) writeLinkEntry(link)
        request.password?.let { password ->
            if (password.length < 8) return@call ShareCall.Refused("invalidPassword", "passwordTooShort")
            link.hasPassword = true
        }
        if (request.removePassword) link.hasPassword = false
        request.expiresAt?.let { link.expiresAt = it }
        if (request.clearExpiry) link.expiresAt = null
        request.showPreview?.let { link.showPreview = it }
        ShareCall.Ok(summaryOf(link, callerPolicy()))
    }

    /** The server's A3 check: past [maxLifetimeDays] from now (no expiry counts as later). */
    private fun tooLate(expiresAt: Long?): Boolean {
        val days = maxLifetimeDays ?: return false
        return expiresAt == null || expiresAt > now() + days * 86_400_000L + 3_600_000L
    }

    override suspend fun resetLink(linkId: String): ShareCall<LinkAddressResponse> = call {
        val link = manageable(linkId) ?: return@call ShareCall.NotFound
        link.token = newToken()
        ShareCall.Ok(LinkAddressResponse(summaryOf(link, callerPolicy()), addressOf(link)))
    }

    override suspend fun revokeLink(linkId: String): ShareCall<Unit> = call {
        // As the server: its creator may always revoke it, those who may manage it too (ui-share.md §7).
        val link = links.firstOrNull { it.linkId == linkId && it.createdBy == callerId } ?: manageable(linkId) ?: return@call ShareCall.NotFound
        if (link.status == LinkStatuses.REVOKED) return@call ShareCall.Refused("notPossible", "linkRevoked")
        link.status = LinkStatuses.REVOKED
        link.revokedAt = kotlin.time.Clock.System.now().toEpochMilliseconds()
        if (link.target.kind == LinkTargetKinds.PAGE) access = access.applying(AccessCommand.SetEntry(PageId(link.target.id), Subject.Link(LinkId(linkId)), null))
        ShareCall.Ok(Unit)
    }

    override suspend fun restoreLink(linkId: String): ShareCall<LinkSummary> = call {
        val link = manageable(linkId) ?: return@call ShareCall.NotFound
        link.status = LinkStatuses.ACTIVE
        link.revokedAt = null
        writeLinkEntry(link)
        ShareCall.Ok(summaryOf(link, callerPolicy()))
    }

    /** As the server's `GET …/links/overview` (ui-share.md §7): Admins every link, others their own; own first, newest first. */
    override suspend fun workspaceLinks(): ShareCall<io.hiki.core.accounts.WorkspaceLinksResponse> = call {
        val caller = peopleById[callerId]
        if (caller == null || caller.kind != PersonKinds.MEMBER) return@call ShareCall.Refused("readOnly", "needsWorkspaceMember")
        val policy = callerPolicy()
        val seesAll = policy.canAdministerWorkspace
        val listed = links
            .filter { seesAll || it.createdBy == callerId }
            .sortedWith(compareBy<StubLink> { it.createdBy != callerId }.thenByDescending { it.createdAt })
        val summaries = listed.map { link ->
            val title = when (link.target.kind) {
                LinkTargetKinds.PAGE -> pagesById[PageId(link.target.id)]?.takeIf { policy.canView(PageId(link.target.id)) }?.title
                else -> typesById[link.target.id]?.name
            }
            summaryOf(link, policy).copy(targetTitle = title, mayManage = manageable(link.linkId) != null)
        }
        ShareCall.Ok(io.hiki.core.accounts.WorkspaceLinksResponse(summaries, seesAll, callerId))
    }

    override suspend fun linkAddress(linkId: String): ShareCall<LinkAddressResponse> = call {
        val link = manageable(linkId) ?: return@call ShareCall.NotFound
        ShareCall.Ok(LinkAddressResponse(summaryOf(link, callerPolicy()), addressOf(link)))
    }

    override suspend fun viewAs(pageId: String, subject: String): ShareCall<ViewAsResponse> = call {
        val policy = callerPolicy()
        val kind = subject.substringBefore(':')
        val id = subject.substringAfter(':')
        val (facts, name) = when (kind) {
            "user" -> (peopleById[id] ?: return@call ShareCall.NotFound).let { factsOf(id) to it.name }
            "link" -> (links.firstOrNull { it.linkId == id } ?: return@call ShareCall.NotFound).let { linkFacts(id) to "anyone with the link" }
            // G-GR3: the group as the only extra subject.
            "group" -> (stubGroups.firstOrNull { it.id == id } ?: return@call ShareCall.NotFound).let { group ->
                PrincipalFacts(setOf(Subject.Group(io.hiki.core.access.GroupId(group.id))), null) to group.name
            }
            "role" -> {
                val role = WorkspaceRole.entries.firstOrNull { it.name.lowercase() == id } ?: return@call ShareCall.NotFound
                PrincipalFacts(setOf(Subject.WorkspaceMembers, Subject.OrgMembers(orgId)), role) to "a ${role.name.lowercase()} in $workspaceName"
            }
            else -> return@call ShareCall.NotFound
        }
        val levels: AccessMap = viewAs(facts, policy)
        val visible = levels.visiblePages
        val roots = visible.filter { page -> pagesById[page]?.parentId?.let { PageId(it) !in visible } ?: true }
        val schema = reachOf(facts, tree()).schemaTypes
        ShareCall.Ok(
            ViewAsResponse(
                subject = subject,
                name = name,
                levels = visible.map { PageLevelRow(it.value, levels.levelOf(it).wire()) },
                roots = roots.map { it.value },
                schemaTypes = schema?.map { it.value },
            ),
        )
    }

    override suspend fun typeShareDialog(typeId: String): ShareCall<TypeShareDialogResponse> = call {
        val type = typesById[typeId] ?: StubType(typeId, "Type", 0) // the debug entry shares the app's own types
        val policy = callerPolicy()
        val caller = peopleById[callerId]
        val grants = access.typeGrants[TypeId(typeId)].orEmpty().values.map { grant ->
            val person = (grant.subject as? Subject.User)?.let { peopleById[it.userId.value] }
            TypeShareRow(grant.subject.toRef(), personName(grant.subject), person?.username, person != null && person.kind != PersonKinds.MEMBER, grant.pages.wire(), grant.schema == SchemaLevel.Edit)
        }
        val typeLinks = links.filter { it.status == LinkStatuses.ACTIVE && it.target.id == typeId }
        ShareCall.Ok(
            TypeShareDialogResponse(
                workspaceId = workspaceId,
                typeId = typeId,
                name = type.name,
                pageCount = type.pageCount,
                canShare = policy.canAdministerWorkspace,
                adminName = peopleById.values.firstOrNull { it.orgAdmin }?.let { firstName(it.name) },
                workspaceName = workspaceName,
                you = ShareYouRow(callerId, caller?.name ?: callerId, caller?.username ?: callerId, if (policy.canAdministerWorkspace) WireLevels.FULL else WireLevels.VIEW, if (caller?.orgAdmin == true) (if (organizationName == null) "owner" else "orgAdmin") else "role", factsOf(callerId).workspaceRole?.name, organizationName, caller?.kind == PersonKinds.GUEST),
                grants = grants,
                links = typeLinks.filter { it.target.kind == LinkTargetKinds.TYPE_PAGES }.map { summaryOf(it) },
                templateLinks = typeLinks.filter { it.target.kind == LinkTargetKinds.TYPE_TEMPLATE }.map { summaryOf(it) },
                linkRules = if (policy.canAdministerWorkspace) linkRules(caller) else null,
                propertyCount = 8,
                formulaCount = 2,
                hasDescription = true,
                savedViews = listOf("Table", "By category", "This quarter"),
                dependsOn = type.dependsOn,
                guestsAllowed = guestsAllowed,
                // "By category" needs the first Type it uses; "This quarter" uses a type outside the template.
                templateSavedViews = listOf(
                    io.hiki.core.accounts.TemplateSavedViewRow("Table"),
                    io.hiki.core.accounts.TemplateSavedViewRow("By category", needs = type.dependsOn.take(1).map { it.typeId }),
                    io.hiki.core.accounts.TemplateSavedViewRow("This quarter", usesOtherTypes = true),
                ),
            ),
        )
    }

    /** Add to workspace's targets: this workspace and a personal one (Admins only, as the server's schema rule). */
    override suspend fun templateTargets(): ShareCall<io.hiki.core.accounts.TemplateTargetsResponse> = call { ShareCall.Ok(io.hiki.core.accounts.TemplateTargetsResponse(stubTemplateTargets())) }

    private fun stubTemplateTargets(): List<io.hiki.core.accounts.TemplateTarget> {
        val mine = listOf(io.hiki.core.accounts.TemplateTarget(workspaceId, workspaceName, organizationName = organizationName), io.hiki.core.accounts.TemplateTarget("personal", "Personal", personal = true))
        return if (callerPolicy().canAdministerWorkspace) mine else mine.drop(1)
    }

    /** The copy: "Budget line 2" in this workspace (the name exists), the plain name elsewhere. */
    override suspend fun importTypeTemplate(typeId: String, request: io.hiki.core.accounts.TemplateImportRequest): ShareCall<io.hiki.core.accounts.TemplateImportResponse> = call {
        if (!callerPolicy().canAdministerWorkspace) return@call ShareCall.Refused("readOnly", "needsWorkspaceAdmin")
        val target = stubTemplateTargets().firstOrNull { it.workspaceId == request.workspaceId } ?: return@call ShareCall.NotFound
        val name = (typesById[typeId]?.name ?: "Type").let { if (target.workspaceId == workspaceId) "$it 2" else it }
        ShareCall.Ok(io.hiki.core.accounts.TemplateImportResponse(target.workspaceId, target.name, listOf(io.hiki.core.accounts.ImportedType("copy-of-$typeId", name))))
    }

    // -----------------------------------------------------------------------------------------------------------------
    // TEMPORARY agents (M9.6, ui-agents.md §3; until M9.4's `Subject.Agent` and `Subject.Agents` exist in core): the
    // grants live in [agentDirectory], the Agents row here; an agent's level is min(its nearest grant, its owner's
    // level capped at Edit, the nearest Agents row), as accounts.md "Decided 2026-11-19" 17 says.

    /** One Agents row entry: its level, who set it and when. */
    private data class StubAgentsRowEntry(val level: String, val setByName: String, val setAt: Long)


    /** People (besides Admins and a personal workspace's owner) who may add their agents here: Mira, as in the mockup. */
    val agentAdders: MutableSet<String> = mutableSetOf(MIRA)

    /** "Ontic Labs › Projects": the workspace and the page's ancestors (an agent's "Where it has access"). */
    private fun pathOf(pageId: PageId): String = (listOf(workspaceName) + ancestorsOf(pageId).reversed().map { pagesById[it]?.title ?: "" }).joinToString(" › ")

    private fun putAgentGrant(pageId: String, agentId: String, level: String?, setByName: String, setAt: Long) {
        val page = PageId(pageId)
        val grant = level?.let {
            io.hiki.app.agents.StubAgentGrant(agentId, workspaceId, workspaceName, pageId, pagesById[page]?.title ?: pageId, null, pathOf(page), subtreeOf(page).size - 1, it, setByName, setAt)
        }
        agentDirectory.putGrant(workspaceId, pageId, agentId, grant)
    }

    /** The page and its ancestors, nearest first. */
    private fun chainOf(pageId: String): List<String> = listOf(pageId) + ancestorsOf(PageId(pageId)).map { it.value }

    /** The Agents row of [pageId] (null in a personal workspace: none there). Without any entry, agents may edit. */
    private fun agentsRowOn(pageId: String): AgentsRowState? {
        if (organizationName == null) return null
        val nearest = chainOf(pageId).firstOrNull { it in agentsRowEntries } ?: return AgentsRowState(WireLevels.EDIT, setHere = false)
        val entry = agentsRowEntries.getValue(nearest)
        val here = nearest == pageId
        return AgentsRowState(
            level = entry.level,
            viaPageId = if (here) null else nearest,
            changedHere = here && chainOf(pageId).drop(1).any { it in agentsRowEntries },
            setByName = entry.setByName,
            setAt = entry.setAt,
        )
    }

    /** An agent's nearest grant on [pageId] or above, else its workspace-level grant. */
    private fun nearestAgentGrant(pageId: String, agentId: String): io.hiki.app.agents.StubAgentGrant? =
        chainOf(pageId).firstNotNullOfOrNull { agentDirectory.grantOn(workspaceId, it, agentId) } ?: agentDirectory.grantOn(workspaceId, null, agentId)

    private fun ownerLevelOn(ownerUserId: String, pageId: String): AccessLevel = AccessPolicy(factsOf(ownerUserId), tree()).level(PageId(pageId))

    /** May the caller add their own agents here: a personal workspace's owner, Admins, and those given May add agents. */
    private fun callerMayAddAgents(): Boolean {
        if (organizationName == null) return callerId == JAN
        val person = peopleById[callerId]
        return person?.orgAdmin == true || factsOf(callerId).workspaceRole == WorkspaceRole.Admin || callerId in agentAdders
    }

    private fun agentRowsOn(pageId: String): List<PageAgentRow> {
        val rowLevel = agentsRowOn(pageId)?.level?.let(::levelOfWire) ?: AccessLevel.Edit
        return agentDirectory.agentsById.values.mapNotNull { agent ->
            val grant = nearestAgentGrant(pageId, agent.agentId) ?: return@mapNotNull null
            if (grant.level == WireLevels.NONE) return@mapNotNull null
            val effective = minOf(levelOfWire(grant.level), minOf(ownerLevelOn(agent.ownerUserId, pageId), AccessLevel.Edit), rowLevel)
            PageAgentRow(
                agentId = agent.agentId,
                name = agent.name,
                ownerUserId = agent.ownerUserId,
                ownerName = agent.ownerName,
                yours = agent.ownerUserId == callerId,
                level = effective.wire(),
                grantLevel = grant.level,
                viaPageId = grant.pageId?.takeIf { it != pageId },
                agentsOff = rowLevel == AccessLevel.None,
            )
        }
    }

    override suspend fun pageAgents(pageId: String): ShareCall<PageAgents> = call {
        agentDirectory.callerId = callerId
        if (!callerPolicy().canView(PageId(pageId))) return@call ShareCall.NotFound
        val row = agentsRowOn(pageId)
        val rows = agentRowsOn(pageId)
        val blocked = when {
            !callerMayAddAgents() -> AgentBlocks.NO_PERMISSION
            row?.level == WireLevels.NONE -> AgentBlocks.AGENTS_OFF
            else -> null
        }
        val mine = agentDirectory.myAgents().map { agent ->
            val summary = agentDirectory.summaryOf(agent)
            MyAgent(agent.agentId, agent.name, summary.keyCount, agent.lastUsedAt, here = rows.any { it.agentId == agent.agentId })
        }
        ShareCall.Ok(PageAgents(rows, row, mine, blocked, agentDirectory.mcpUrl))
    }

    override suspend fun setAgentLevel(pageId: String, agentId: String, level: String?): ShareCall<Unit> = call {
        agentDirectory.callerId = callerId
        if (!callerPolicy().canShare(PageId(pageId))) return@call ShareCall.Refused("readOnly", "needsFullAccess")
        if (level == WireLevels.FULL) return@call ShareCall.Refused("invalidLevel", "agentsNeverFull")
        if (level != null && level !in listOf(WireLevels.EDIT, WireLevels.VIEW, WireLevels.NONE)) return@call ShareCall.Refused("invalidLevel", null)
        val agent = agentDirectory.agentsById[agentId] ?: return@call ShareCall.NotFound
        val reaching = nearestAgentGrant(pageId, agentId)
        val adding = level != null && level != WireLevels.NONE && (reaching == null || reaching.level == WireLevels.NONE)
        if (adding) {
            if (agent.ownerUserId != callerId) return@call ShareCall.Refused("readOnly", "notYourAgent")
            if (!callerMayAddAgents()) return@call ShareCall.Refused("readOnly", "mayNotAddAgents")
            if (agentsRowOn(pageId)?.level == WireLevels.NONE) return@call ShareCall.Refused("notPossible", "agentsOff")
        }
        putAgentGrant(pageId, agentId, level, peopleById[callerId]?.name ?: callerId, now())
        ShareCall.Ok(Unit)
    }

    override suspend fun setAgentsRow(pageId: String, level: String?): ShareCall<Unit> = call {
        if (organizationName == null) return@call ShareCall.Refused("notPossible", "personalWorkspace")
        if (!callerPolicy().canShare(PageId(pageId))) return@call ShareCall.Refused("readOnly", "needsFullAccess")
        if (level != null && level !in listOf(WireLevels.EDIT, WireLevels.VIEW, WireLevels.NONE)) return@call ShareCall.Refused("invalidLevel", "agentsNeverFull")
        if (level == null) agentsRowEntries.remove(pageId) else agentsRowEntries[pageId] = StubAgentsRowEntry(level, peopleById[callerId]?.name ?: callerId, now())
        ShareCall.Ok(Unit)
    }

    override suspend fun explainAgent(pageId: String, agentId: String): ShareCall<AgentExplanation> = call {
        val agent = agentDirectory.agentsById[agentId] ?: return@call ShareCall.NotFound
        val grant = nearestAgentGrant(pageId, agentId) ?: return@call ShareCall.NotFound
        val row = agentRowsOn(pageId).firstOrNull { it.agentId == agentId }
        ShareCall.Ok(
            AgentExplanation(
                level = row?.level ?: WireLevels.NONE,
                grantLevel = grant.level,
                grantViaPageId = grant.pageId?.takeIf { it != pageId },
                grantSetByName = grant.setByName,
                grantSetAt = grant.setAt,
                ownerName = agent.ownerName,
                ownerIsYou = agent.ownerUserId == callerId,
                ownerLevel = ownerLevelOn(agent.ownerUserId, pageId).wire(),
                agentsRow = agentsRowOn(pageId),
            ),
        )
    }

    override suspend fun createAgent(name: String): ShareCall<io.hiki.app.agents.CreatedAgent> {
        agentDirectory.callerId = callerId
        agentDirectory.offline = offline
        return agentDirectory.createAgent(name)
    }


    companion object {
        /** The server's one organization, named in a personal workspace's group rows (M9.1). */
        const val SERVER_ORGANIZATION: String = "Ontic"

        const val JAN: String = "u-jan"
        const val MIRA: String = "u-mira"
        const val BEN: String = "u-ben"

        /** TEMPORARY stub group (see `stubGroups`). */
        const val ENGINEERING: String = "g-engineering"
        const val ANNA: String = "u-anna"
        const val SAM: String = "u-sam"
        const val PROJECTS: String = "p-projects"
        const val BUDGET: String = "p-budget"
        const val Q3_FORECAST: String = "p-q3"
        const val VENDORS: String = "p-vendors"
        const val BUDGET_LINE: String = "t-budget-line"
        const val VENDOR: String = "t-vendor"
        const val MAX_LINKS: Int = 10
        private const val HOUR: Long = 3_600_000L
        private const val DAY: Long = 24 * HOUR

        /** 2026-11-17 10:00 UTC, the mockup's "now". */
        const val NOW: Long = 1_794_909_600_000L
        private const val OCTOBER_3: Long = 1_791_021_600_000L
        private const val NOVEMBER_12: Long = 1_794_477_600_000L
        private const val DECEMBER_1: Long = 1_796_119_200_000L

        /** The mockup's people (Protiki/share/share.html `PEOPLE`). */
        fun defaultPeople(): List<StubPerson> = listOf(
            StubPerson(JAN, "Jan", "jan", PersonKinds.MEMBER, WorkspaceRole.Admin, orgAdmin = true),
            StubPerson(MIRA, "Mira Kovač", "mira.k", PersonKinds.MEMBER, WorkspaceRole.Editor),
            StubPerson("u-tomas", "Tomás Ruiz", "tomas", PersonKinds.MEMBER, WorkspaceRole.Editor),
            StubPerson("u-lea", "Lea Brandt", "lea", PersonKinds.MEMBER, WorkspaceRole.Editor),
            StubPerson(BEN, "Ben Hartmann", "ben.h", PersonKinds.MEMBER, WorkspaceRole.Viewer),
            StubPerson("u-noah", "Noah Fischer", "noah.f", PersonKinds.MEMBER, WorkspaceRole.Viewer),
            StubPerson(ANNA, "Anna Novak", "anna.n", PersonKinds.GUEST),
            StubPerson(SAM, "Sam Reed", "sam.reed", PersonKinds.USER),
        )

        /** The mockup's tree (`TREE`). */
        fun defaultPages(): List<StubPage> = listOf(
            StubPage("p-start", "Start"),
            StubPage(PROJECTS, "Projects"),
            StubPage(BUDGET, "Budget", PROJECTS, namedTypes = setOf(BUDGET_LINE, VENDOR)),
            StubPage(Q3_FORECAST, "Q3 forecast", BUDGET),
            StubPage(VENDORS, "Vendors", BUDGET),
            StubPage("p-roadmap", "Roadmap", PROJECTS),
            StubPage("p-hiring", "Hiring plan", PROJECTS),
            StubPage("p-design", "Design"),
            StubPage("p-release", "Release plan"),
            StubPage("p-handbook", "Team handbook"),
        )

        /** The mockup's types. */
        fun defaultTypes(): List<StubType> = listOf(
            StubType(BUDGET_LINE, "Budget line", 24, listOf(TypeDependencyRow(VENDOR, "Vendor", "Used by the property Supplier"), TypeDependencyRow("t-project", "Project", "Used by the property Project"))),
            StubType(VENDOR, "Vendor", 9),
            StubType("t-project", "Project", 5),
        )
    }
}

/**
 * TEMPORARY (M8.5, until the server's link-session API is in): the link holder's side held in memory. [session] null
 * means "not a link session" (the normal app starts). [kept] are the signed-in user's kept links.
 */
class StubLinkSessionBackend(
    var session: LinkSessionResponse? = null,
    kept: List<KeptLinkSummary> = listOf(KeptLinkSummary("l2", "ontic-labs", "Ontic Labs", StubShareBackend.BUDGET, WireLevels.EDIT, StubShareBackend.NOW - 86_400_000L)),
    var offline: Boolean = false,
) : LinkSessionBackend {
    private val keptLinks = kept.toMutableList()

    /** The names set with [setDisplayName], in order. */
    val names: MutableList<String> = mutableListOf()

    override suspend fun linkSession(): ShareCall<LinkSessionResponse> = when {
        offline -> ShareCall.Offline
        else -> session?.let { ShareCall.Ok(it) } ?: ShareCall.NotFound
    }

    override suspend fun setDisplayName(name: String): ShareCall<Unit> {
        if (offline) return ShareCall.Offline
        val trimmed = name.trim()
        if (trimmed.isEmpty() || trimmed.length > 40) return ShareCall.Refused("invalidName", "nameLength")
        names += trimmed
        session = session?.copy(displayName = trimmed)
        return ShareCall.Ok(Unit)
    }

    override suspend fun sharedWithMe(): ShareCall<SharedWithMeResponse> = if (offline) ShareCall.Offline else ShareCall.Ok(SharedWithMeResponse(keptLinks.toList()))

    override suspend fun forgetKeptLink(linkId: String): ShareCall<Unit> {
        if (offline) return ShareCall.Offline
        return if (keptLinks.removeAll { it.linkId == linkId }) ShareCall.Ok(Unit) else ShareCall.NotFound
    }

    companion object {
        /** The mockup's anonymous holder of an Anyone link on Budget (Can view). */
        fun anonymousViewSession(): LinkSessionResponse =
            LinkSessionResponse("link", "l1", "ontic-labs", "Ontic Labs", StubShareBackend.BUDGET, LinkTargetRef(LinkTargetKinds.PAGE, StubShareBackend.BUDGET), WireLevels.VIEW)
    }
}
