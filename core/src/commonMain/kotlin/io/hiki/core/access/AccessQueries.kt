package io.hiki.core.access

import io.hiki.core.databases.SavedViewId
import io.hiki.core.model.PageId
import io.hiki.core.model.TypeId
import io.hiki.core.operations.OperationLimits

/*
 * The UI-facing permission queries of M8.1 (docs/accounts.md "UI-facing API"): pure functions that answer exactly what
 * the share dialog, the access explanations, the what-if warnings, "View as" and the reach overviews show. The server
 * serves them through its JSON API (M8.3–M8.5) and the UI's stubs call them directly (accounts.md §12).
 */

// ---------------------------------------------------------------------------------------------------------------------
// Inheritance: where each subject's level on a page comes from
// ---------------------------------------------------------------------------------------------------------------------

/** Where an entry that applies to a page is written. */
data class EntrySource(
    /** The page that holds the entry: the page itself, or the nearest ancestor with an entry for the subject. */
    val pageId: PageId,
    /** True if [pageId] is an ancestor ("via Projects"), false for the page's own entry. */
    val inherited: Boolean,
)

/**
 * The nearest explicit entry of one subject for a page (A13: "the nearest explicit entry per subject wins"), with the
 * property access stored on it ([propertyAccess] null: none, the subject's default applies; A16, 2026-11-21) and its
 * page-level "May add agents" ([mayAddAgents], accounts.md 17, 2026-11-30).
 */
data class EffectiveEntry(
    val subject: Subject,
    val level: AccessLevel,
    val source: EntrySource,
    val propertyAccess: PropertyAccess? = null,
    val mayAddAgents: Boolean = false,
)

/**
 * For every subject with an entry on [pageId] or one of its ancestors, the nearest one: the page's own entries, then
 * the inherited ones, nearest first. Raw levels: a link's Full can't exist (refused at write time) and the members' cap
 * is reported as written. Empty for a missing page, and for a corrupt chain longer than
 * [OperationLimits.MAX_TREE_DEPTH] ancestors.
 *
 * Example: Projects has `Ana → Edit`, its subpage Plan has `Ben → View`:
 * `effectiveEntries(plan, tree)` = `[Ben View (own), Ana Edit (via Projects)]`.
 */
fun effectiveEntries(pageId: PageId, tree: AccessTree): List<EffectiveEntry> {
    if (!tree.exists(pageId)) return emptyList()
    val result = LinkedHashMap<Subject, EffectiveEntry>()
    var current: PageId? = pageId
    var ancestors = -1
    while (current != null) {
        if (ancestors >= OperationLimits.MAX_TREE_DEPTH) return emptyList()
        for ((subject, level) in tree.entries(current)) {
            if (subject !in result) {
                result[subject] = EffectiveEntry(
                    subject, level, EntrySource(current, inherited = current != pageId), tree.propertyAccessOf(current, subject),
                    mayAddAgents = level > AccessLevel.None && subject.mayHoldAgentFlag() && tree.mayAddAgentsOf(current, subject),
                )
            }
        }
        val parent = tree.parent(current)
        current = if (parent != null && tree.exists(parent)) parent else null
        ancestors++
    }
    return result.values.toList()
}

// ---------------------------------------------------------------------------------------------------------------------
// "Why do I (or they) have this level?"
// ---------------------------------------------------------------------------------------------------------------------

/** One reason that contributes a candidate level (A14 step 4), or decides the result outright. */
sealed interface AccessReason {
    val level: AccessLevel

    /** Disabled user or revoked session: nothing. */
    data object Inactive : AccessReason {
        override val level: AccessLevel get() = AccessLevel.None
    }

    /** The page doesn't exist (or was purged); reads like a hidden page. */
    data object Missing : AccessReason {
        override val level: AccessLevel get() = AccessLevel.None
    }

    /** Workspace Admins get Full everywhere and can't be restricted. */
    data object WorkspaceAdmin : AccessReason {
        override val level: AccessLevel get() = AccessLevel.Full
    }

    /** A type description page follows its type's schema level. */
    data class DescriptionPage(val typeId: TypeId, val schema: SchemaLevel, override val level: AccessLevel) : AccessReason

    /** The member's role baseline, possibly capped by a `WorkspaceMembers` entry at [cap]'s page. */
    data class RoleBaseline(val role: WorkspaceRole, val baseline: AccessLevel, val cap: EffectiveEntry?, override val level: AccessLevel) : AccessReason

    /** An explicit entry for one of the principal's subjects ([cappedForLink]: a link's level shown at most Edit). */
    data class Entry(val entry: EffectiveEntry, val cappedForLink: Boolean, override val level: AccessLevel) : AccessReason

    /** A type grant's pages facet, through one of the page's live types. */
    data class TypeGrantPages(val typeId: TypeId, val subject: Subject, override val level: AccessLevel) : AccessReason

    /** The corrupt-chain rule: more than [OperationLimits.MAX_TREE_DEPTH] ancestors or a cycle. */
    data object CorruptTree : AccessReason {
        override val level: AccessLevel get() = AccessLevel.None
    }

    /** Blocked here (§7a GR13): nothing, whatever else they hold. Shown only to admins (the Why view). */
    data class Blocked(val by: BlockedBy) : AccessReason {
        override val level: AccessLevel get() = AccessLevel.None
    }

    /**
     * A person-level "No access" ([entry] is `User(u) → None`, GR13 step 4): it beats every other route of the person
     * on the subtree ("Restricts Ben here and in subpages, even through groups").
     */
    data class PersonRestricted(val entry: EffectiveEntry) : AccessReason {
        override val level: AccessLevel get() = AccessLevel.None
    }

    /** An entry for one of the principal's groups ("Can edit via Engineering", §7a GR2 `ViaGroup`). */
    data class ViaGroup(val groupId: GroupId, val entry: EffectiveEntry, override val level: AccessLevel) : AccessReason

    /** An agent principal's level (M9.4): its own grants, the Agents row, and its owner's cap ([explainAgentAccess]). */
    data class Agent(val explanation: AgentExplanation) : AccessReason {
        override val level: AccessLevel get() = explanation.level
    }
}

/**
 * Why a principal has [level] on a page: every [reasons] candidate, and the [decisive] one (the highest; null when
 * nothing grants anything). [level] always equals [resolveAccess].
 */
data class AccessExplanation(val level: AccessLevel, val reasons: List<AccessReason>, val decisive: AccessReason?)

/**
 * Explains [facts]' level on [pageId] (A14) for the share dialog's tooltips and the "Why can't I edit?" hint.
 *
 * Example: a Viewer with an inherited `User → Edit` grant on Projects and a members cap `View` on Plan:
 * `explainAccess(viewer, plan, tree)` = level Edit, reasons `[RoleBaseline(Viewer, View, cap View via Plan),
 * Entry(Ana Edit via Projects)]`, decisive the entry.
 */
fun explainAccess(facts: PrincipalFacts, pageId: PageId, tree: AccessTree): AccessExplanation {
    fun only(reason: AccessReason) = AccessExplanation(reason.level, listOf(reason), reason.takeIf { it.level > AccessLevel.None })
    if (!facts.active) return only(AccessReason.Inactive)
    facts.blocked?.let { return only(AccessReason.Blocked(it)) }
    if (!tree.exists(pageId)) return only(AccessReason.Missing)
    facts.agent?.let { return only(AccessReason.Agent(explainAgentAccess(facts, it, pageId, tree))) }
    tree.descriptionOf(pageId)?.let { typeId ->
        val schema = resolveSchemaLazily(facts, typeId, tree) { schemaClosure(facts, tree, resolveAll(facts, tree)) }
        return only(AccessReason.DescriptionPage(typeId, schema, descriptionPageLevel(schema)))
    }
    if (facts.workspaceRole == WorkspaceRole.Admin) return only(AccessReason.WorkspaceAdmin)
    if (resolveAccess(facts, pageId, tree) == AccessLevel.None && chainIsCorrupt(pageId, tree)) return only(AccessReason.CorruptTree)
    val entries = effectiveEntries(pageId, tree).associateBy { it.subject }
    for (subject in facts.subjects) {
        val entry = entries[subject] ?: continue
        if (subject is Subject.User && entry.level == AccessLevel.None) return only(AccessReason.PersonRestricted(entry))
    }
    val reasons = ArrayList<AccessReason>()
    val role = facts.workspaceRole
    if (role != null) {
        val baseline = roleBaseline(role, facts.settings)
        val cap = entries[Subject.WorkspaceMembers]
        reasons += AccessReason.RoleBaseline(role, baseline, cap, if (cap != null && cap.level < baseline) cap.level else baseline)
    }
    for (subject in facts.subjects) {
        if (subject == Subject.WorkspaceMembers) continue
        val entry = entries[subject] ?: continue
        val capped = capFor(subject, entry.level)
        reasons += if (subject is Subject.Group) {
            AccessReason.ViaGroup(subject.groupId, entry, capped)
        } else {
            AccessReason.Entry(entry, cappedForLink = capped != entry.level, level = capped)
        }
    }
    for (typeId in tree.liveTypesOf(pageId)) {
        val grants = tree.typeGrants(typeId)
        for (subject in facts.subjects) {
            val grant = grants[subject] ?: continue
            if (grant.pages > AccessLevel.None) reasons += AccessReason.TypeGrantPages(typeId, subject, capFor(subject, grant.pages))
        }
    }
    val decisive = reasons.filter { it.level > AccessLevel.None }.maxByOrNull { it.level }
    return AccessExplanation(decisive?.level ?: AccessLevel.None, reasons, decisive)
}

private fun chainIsCorrupt(pageId: PageId, tree: AccessTree): Boolean {
    var current: PageId? = pageId
    var ancestors = -1
    while (current != null) {
        if (ancestors >= OperationLimits.MAX_TREE_DEPTH) return true
        val parent = tree.parent(current)
        current = if (parent != null && tree.exists(parent)) parent else null
        ancestors++
    }
    return false
}

// ---------------------------------------------------------------------------------------------------------------------
// The share dialog
// ---------------------------------------------------------------------------------------------------------------------

/** One row of the share dialog's "who has access" list. */
sealed interface ShareRow {
    /** Whether the dialog's viewer may change this row here, and if not, why (disable the control and say so). */
    val editable: CommandVerdict

    /** A subject's nearest entry: own ("Ana — Can edit") or inherited ("Ana — Can edit, via Projects"). */
    data class Person(val entry: EffectiveEntry, override val editable: CommandVerdict) : ShareRow

    /**
     * The workspace members row: everyone with a role gets their baseline, capped at [cap] if set ("Workspace
     * members — Can view, via Handbook"). Admins are never capped.
     */
    data class Members(val cap: EffectiveEntry?, override val editable: CommandVerdict) : ShareRow

    /**
     * Access through a type share ("Everyone in Reading club — Can view, via the type Book"): changed in the type
     * share dialog by workspace Admins, never here.
     */
    data class TypeShare(val grant: TypeGrant, override val editable: CommandVerdict) : ShareRow

    /**
     * A group's nearest entry (§7a GR4, ui-groups.md §2): "Engineering · Ontic — Can edit", with its size and, for
     * callers who may see them (GR7), its [members] to expand; null for callers who may not (guests): never an empty
     * list in their place.
     */
    data class Group(val entry: EffectiveEntry, val memberCount: Int, val members: List<UserId>?, override val editable: CommandVerdict) : ShareRow

    /**
     * An agent's nearest entry (accounts.md 17, ui-agents.md §3 "Jan’s agent · via Projects"). [editable] is the generic
     * rule (Full holders lower or remove it); its owner may also change it ([authorizeAgentGrant]).
     */
    data class Agent(val entry: EffectiveEntry, override val editable: CommandVerdict) : ShareRow

    /** The page's Agents row (a cap like [Members]): [cap] null reads "no cap" (each agent's own grants count). */
    data class AgentsRow(val cap: EffectiveEntry?, override val editable: CommandVerdict) : ShareRow
}

/** What the share dialog may show of one group (the server's roster, bounded by GR7 for the dialog's viewer). */
data class GroupRowInfo(val memberCount: Int, val members: List<UserId>?)

/**
 * Everything the share dialog shows for one page (docs/accounts.md A26), for a viewer who may see the page.
 * "Who can see this page" is the union of the rows (A13).
 */
data class ShareDialogModel(
    val pageId: PageId,
    /** The viewer's own level and its explanation (the dialog's header: "You have full access"). */
    val yourAccess: AccessExplanation,
    /** False: the dialog is read-only for the viewer (every row's [ShareRow.editable] says why). */
    val canShare: Boolean,
    val members: ShareRow.Members,
    /** People, organizations and links: own entries first, then inherited, nearest first. */
    val people: List<ShareRow.Person>,
    val typeShares: List<ShareRow.TypeShare>,
    /** "People you share with also see the definitions of the types these pages use" (A16): the page's live types. */
    val typesSharedAlong: Set<TypeId>,
    /** Groups (§7a GR4): own entries first, then inherited; sizes and members from [shareDialog]'s `groupInfo`. */
    val groups: List<ShareRow.Group> = emptyList(),
    /** Agents with an entry here or above (M9.4): own entries first, then inherited. */
    val agents: List<ShareRow.Agent> = emptyList(),
    /** The Agents row (M9.4). */
    val agentsRow: ShareRow.AgentsRow = ShareRow.AgentsRow(null, CommandVerdict.Allowed),
)

/**
 * The share dialog for [pageId] as [policy]'s principal sees it; null if the page is hidden or missing (the dialog
 * can't open: "Unavailable page").
 *
 * Example:
 * ```
 * val dialog = shareDialog(page, policy) ?: return showUnavailable()
 * for (row in dialog.people) render(row.entry.subject, row.entry.level, row.entry.source, enabled = row.editable == CommandVerdict.Allowed)
 * ```
 * Changing a row is `AccessCommand.SetEntry(page, subject, newLevel)` on this page, even for inherited rows (it adds
 * an override here); preview it first with [previewCommand].
 */
fun shareDialog(pageId: PageId, policy: AccessPolicy, groupInfo: (GroupId) -> GroupRowInfo? = { null }): ShareDialogModel? {
    if (!policy.canView(pageId)) return null
    val tree = policy.tree
    val entries = effectiveEntries(pageId, tree)
    val membersCap = entries.firstOrNull { it.subject == Subject.WorkspaceMembers }
    val agentsCap = entries.firstOrNull { it.subject == Subject.Agents }
    val ordered = entries.filter { it.subject != Subject.WorkspaceMembers && it.subject != Subject.Agents }.sortedBy { if (it.source.inherited) 1 else 0 }
    val agents = ordered.filter { it.subject is Subject.Agent }.map { ShareRow.Agent(it, policy.authorize(AccessCommand.SetEntry(pageId, it.subject, it.level))) }
    val people = ordered.filter { it.subject !is Subject.Group && it.subject !is Subject.Agent }
        .map { ShareRow.Person(it, policy.authorize(AccessCommand.SetEntry(pageId, it.subject, it.level))) }
    val groups = ordered.mapNotNull { entry ->
        val subject = entry.subject as? Subject.Group ?: return@mapNotNull null
        val info = groupInfo(subject.groupId)
        ShareRow.Group(entry, info?.memberCount ?: 0, info?.members, policy.authorize(AccessCommand.SetEntry(pageId, subject, entry.level)))
    }
    val typeGrantVerdict = if (policy.canAdministerWorkspace) CommandVerdict.Allowed else CommandVerdict.Refused(CommandRefusalReason.NeedsWorkspaceAdmin)
    val typeShares = tree.liveTypesOf(pageId).flatMap { typeId ->
        tree.typeGrants(typeId).values.filter { it.pages > AccessLevel.None }.map { ShareRow.TypeShare(it, typeGrantVerdict) }
    }
    return ShareDialogModel(
        pageId = pageId,
        yourAccess = explainAccess(policy.facts, pageId, tree),
        canShare = policy.canShare(pageId),
        members = ShareRow.Members(membersCap, policy.authorize(AccessCommand.SetEntry(pageId, Subject.WorkspaceMembers, membersCap?.level))),
        people = people,
        typeShares = typeShares,
        typesSharedAlong = tree.liveTypesOf(pageId),
        groups = groups,
        agents = agents,
        agentsRow = ShareRow.AgentsRow(agentsCap, policy.authorize(AccessCommand.SetEntry(pageId, Subject.Agents, agentsCap?.level))),
    )
}

// ---------------------------------------------------------------------------------------------------------------------
// "What if": the consequences of an access command before it is sent
// ---------------------------------------------------------------------------------------------------------------------

/** An [AccessTree] with one access command applied on top of [base], for what-if questions. */
class CommandOverlayTree(private val base: AccessTree, private val command: AccessCommand) : AccessTree by base {
    override fun entries(pageId: PageId): Map<Subject, AccessLevel> {
        val own = base.entries(pageId)
        if (command is AccessCommand.RemoveGroupAccess) return own - Subject.Group(command.groupId)
        if (command is AccessCommand.RemoveUserAccess) return own - Subject.User(command.userId)
        if (command is AccessCommand.RemoveAgentAccess) return own - Subject.Agent(command.agentId)
        if (command !is AccessCommand.SetEntry || command.pageId != pageId) return own
        return if (command.level == null) own - command.subject else own + (command.subject to command.level)
    }

    override fun propertyAccessOf(pageId: PageId, subject: Subject): PropertyAccess? = when {
        command is AccessCommand.RemoveGroupAccess && subject == Subject.Group(command.groupId) -> null
        command is AccessCommand.RemoveUserAccess && subject == Subject.User(command.userId) -> null
        command is AccessCommand.SetEntry && command.pageId == pageId && command.subject == subject ->
            if (command.level == null) null else command.propertyAccess
        else -> base.propertyAccessOf(pageId, subject)
    }

    override fun mayAddAgentsOf(pageId: PageId, subject: Subject): Boolean = when {
        command is AccessCommand.RemoveGroupAccess && subject == Subject.Group(command.groupId) -> false
        command is AccessCommand.RemoveUserAccess && subject == Subject.User(command.userId) -> false
        command is AccessCommand.SetEntry && command.pageId == pageId && command.subject == subject -> when {
            command.level == null || command.level == AccessLevel.None || !subject.mayHoldAgentFlag() -> false
            else -> command.mayAddAgents ?: base.mayAddAgentsOf(pageId, subject)
        }
        else -> base.mayAddAgentsOf(pageId, subject)
    }

    override fun typeGrants(typeId: TypeId): Map<Subject, TypeGrant> {
        val grants = base.typeGrants(typeId)
        if (command is AccessCommand.RemoveGroupAccess) return grants - Subject.Group(command.groupId)
        if (command is AccessCommand.RemoveUserAccess) return grants - Subject.User(command.userId)
        if (command is AccessCommand.RemoveAgentAccess) return grants - Subject.Agent(command.agentId)
        if (command !is AccessCommand.SetTypeGrant || command.typeId != typeId) return grants
        return if (command.schema == SchemaLevel.None && command.pages == AccessLevel.None) {
            grants - command.subject
        } else {
            grants + (command.subject to TypeGrant(typeId, command.subject, command.schema, command.pages))
        }
    }

    override fun agentGrantOf(agentId: AgentId): AccessLevel? = when {
        command is AccessCommand.SetAgentGrant && command.agentId == agentId -> command.level?.takeIf { it > AccessLevel.None }?.let { minOf(it, AGENT_MAX_LEVEL) }
        command is AccessCommand.RemoveAgentAccess && command.agentId == agentId -> null
        else -> base.agentGrantOf(agentId)
    }

    override fun typesWithGrants(): Collection<TypeId> =
        if (command is AccessCommand.SetTypeGrant) (base.typesWithGrants() + command.typeId).distinct() else base.typesWithGrants()
}

/** How one principal's access changes under a command. */
data class PrincipalImpact(
    val facts: PrincipalFacts,
    /** The level on the command's page (for a type grant: null) before and after. */
    val pageBefore: AccessLevel?,
    val pageAfter: AccessLevel?,
    /** Pages that become visible, that stop being visible, and that stay visible at another level. */
    val pagesGained: Int,
    val pagesLost: Int,
    val pagesChanged: Int,
) {
    val changesAnything: Boolean get() = pageBefore != pageAfter || pagesGained + pagesLost + pagesChanged > 0
}

/** The what-if answer for a command: who gains or loses what, and whether the actor locks themselves out. */
data class AccessChangePreview(
    val command: AccessCommand,
    /** Whether the actor may send it at all. */
    val verdict: CommandVerdict,
    val actor: PrincipalImpact,
    /** The impact on each principal the caller asked about (those holding the command's subject). */
    val affected: List<PrincipalImpact>,
) {
    /** Ask first: "You will no longer be able to edit this page" (A13: "lowering oneself asks first"). */
    val lowersOwnAccess: Boolean
        get() = actor.pageBefore != null && actor.pageAfter != null && actor.pageAfter < actor.pageBefore || actor.pagesLost > 0

    /** The actor would lose the right to undo this in the dialog (Full on the page). */
    val losesOwnShareRight: Boolean
        get() = actor.pageBefore == AccessLevel.Full && actor.pageAfter != AccessLevel.Full
}

/**
 * What [command] would change, before it is sent (the share dialog's "what changes if I lower someone's level"): for
 * the [actor] and for each of [affected] (the server supplies the facts of the principals that hold the command's
 * subject; the UI's stubs pass fake ones), the level on the command's page before and after, and how many pages they
 * gain, lose or see at another level. Pure: nothing is applied.
 *
 * Example:
 * ```
 * val preview = previewCommand(AccessCommand.SetEntry(projects, Subject.User(ana), AccessLevel.View), actorFacts, tree, listOf(anaFacts))
 * if (preview.lowersOwnAccess) confirm("You will lose edit access to Projects")
 * say("Ana: Can edit → Can view on ${preview.affected[0].pagesChanged} pages")
 * ```
 * Counts include only pages the [actor] can see before or after, so a preview never reveals hidden pages.
 */
fun previewCommand(
    command: AccessCommand,
    actor: PrincipalFacts,
    tree: AccessTree,
    affected: Collection<PrincipalFacts> = emptyList(),
): AccessChangePreview {
    val after = CommandOverlayTree(tree, command)
    val actorBefore = resolveAll(actor, tree)
    val actorAfter = resolveAll(actor, after)
    val actorVisible = actorBefore.visiblePages + actorAfter.visiblePages
    fun impact(facts: PrincipalFacts, before: AccessMap, afterMap: AccessMap): PrincipalImpact {
        var gained = 0
        var lost = 0
        var changed = 0
        for (pageId in actorVisible) {
            val levelBefore = before.levelOf(pageId)
            val levelAfter = afterMap.levelOf(pageId)
            when {
                levelBefore == levelAfter -> Unit
                levelBefore < AccessLevel.View && levelAfter >= AccessLevel.View -> gained++
                levelBefore >= AccessLevel.View && levelAfter < AccessLevel.View -> lost++
                else -> changed++
            }
        }
        val pageId = (command as? AccessCommand.SetEntry)?.pageId
        return PrincipalImpact(facts, pageId?.let(before::levelOf), pageId?.let(afterMap::levelOf), gained, lost, changed)
    }
    return AccessChangePreview(
        command = command,
        verdict = AccessPolicy(actor, tree).authorize(command),
        actor = impact(actor, actorBefore, actorAfter),
        affected = affected.map { impact(it, resolveAll(it, tree), resolveAll(it, after)) },
    )
}

/**
 * What changing [member]'s workspace role to [newRole] would do (the members screen's "what a role change would do",
 * A9, M8.4): how many pages they gain, lose, or keep at another level. [newRole] null previews removing the member
 * (they keep only what their own page grants give them, as a guest). The returned impact's `facts` are the member's
 * facts after the change; `pageBefore`/`pageAfter` are null (a role is not about one page).
 *
 * When [actor] is given, only pages the actor can see count, so the preview never reveals hidden pages (workspace
 * Admins, the only ones who may change roles, see everything anyway). Pure: nothing is applied.
 *
 * Example:
 * ```
 * val impact = previewRoleChange(anaFacts, WorkspaceRole.Viewer, tree, actor = myFacts)
 * say("Ana: ${impact.pagesChanged} pages become view-only, ${impact.pagesLost} pages no longer visible")
 * ```
 */
fun previewRoleChange(member: PrincipalFacts, newRole: WorkspaceRole?, tree: AccessTree, actor: PrincipalFacts? = null): PrincipalImpact {
    val changed = if (newRole == null) {
        member.copy(subjects = member.subjects - Subject.WorkspaceMembers, workspaceRole = null)
    } else {
        member.copy(subjects = member.subjects + Subject.WorkspaceMembers, workspaceRole = newRole)
    }
    val before = resolveAll(member, tree)
    val after = resolveAll(changed, tree)
    val counted = actor?.let { resolveAll(it, tree).visiblePages } ?: (before.visiblePages + after.visiblePages)
    var gained = 0
    var lost = 0
    var levelChanged = 0
    for (pageId in counted) {
        val levelBefore = before.levelOf(pageId)
        val levelAfter = after.levelOf(pageId)
        when {
            levelBefore == levelAfter -> Unit
            levelBefore < AccessLevel.View && levelAfter >= AccessLevel.View -> gained++
            levelBefore >= AccessLevel.View && levelAfter < AccessLevel.View -> lost++
            else -> levelChanged++
        }
    }
    return PrincipalImpact(changed, null, null, gained, lost, levelChanged)
}

// ---------------------------------------------------------------------------------------------------------------------
// "View as" and reach
// ---------------------------------------------------------------------------------------------------------------------

/**
 * What [subject] would see, within what [caller] can see (A23, "View as"): the subject's levels restricted to the
 * caller's visible pages, so the owner can preview a guest's view before sharing without learning anything new.
 *
 * Example: `viewAs(PrincipalFacts(setOf(Subject.Link(link)), null), ownerPolicy).visiblePages` → the pages to render.
 */
fun viewAs(subject: PrincipalFacts, caller: AccessPolicy): AccessMap {
    val callerVisible = caller.accessMap.visiblePages
    val subjectLevels = resolveAll(subject, caller.tree)
    return AccessMap(callerVisible.associateWith { subjectLevels.levelOf(it) }.filterValues { it > AccessLevel.None })
}

/**
 * The facts of a **synthetic member** with [role] (ui-share.md gap G-SH6: View as "a viewer in Ontic Labs"): the members'
 * baseline at that role, plus `OrgMembers(organization)` in an organization workspace, and **no subject of its own**
 * (no `User`, no links, no type grants to a person). Every real member with [role] holds these subjects and more, and
 * resolution is a union over subjects, so the synthetic member never sees more than any real member with that role
 * (tested over random trees in `AccessQueriesTest`).
 *
 * Example: `viewAs(syntheticMemberFacts(WorkspaceRole.Viewer, orgId, settings), callerPolicy)`.
 */
fun syntheticMemberFacts(role: WorkspaceRole, organization: OrgId?, settings: WorkspaceSettings): PrincipalFacts {
    val subjects = LinkedHashSet<Subject>()
    subjects += Subject.WorkspaceMembers
    if (organization != null) subjects += Subject.OrgMembers(organization)
    return PrincipalFacts(subjects, role, settings)
}

/** Everything one principal can reach in one workspace ("everything this person can reach", the admin overviews). */
data class AccessReach(
    val levels: AccessMap,
    /** How many pages at each level (None excluded). */
    val countsByLevel: Map<AccessLevel, Int>,
    /**
     * Visible pages whose parent isn't visible: where their tree starts for them ("Shared with me", the detached roots
     * of A15). Top-level visible pages are included.
     */
    val roots: Set<PageId>,
    /** Types whose definitions they see; null = all (members). */
    val schemaTypes: Set<TypeId>?,
    /** Saved views they see; null = all (members). */
    val savedViews: Set<SavedViewId>?,
)

/**
 * Everything [facts]' principal can reach in [tree]'s workspace: per level counts, the roots of what they see, the
 * schema closure and saved views. One [resolveAll], O(pages × subjects).
 *
 * Example: the member list's "Guest — 12 pages (3 editable)" is `reach.countsByLevel` summed and its Edit/Full part.
 */
fun reachOf(facts: PrincipalFacts, tree: AccessTree): AccessReach {
    val levels = resolveAll(facts, tree)
    val visible = levels.visiblePages
    val counts = levels.asMap.values.filter { it > AccessLevel.None }.groupingBy { it }.eachCount()
    val roots = visible.filterTo(LinkedHashSet()) { pageId ->
        tree.descriptionOf(pageId) == null && tree.parent(pageId).let { parent -> parent == null || parent !in visible }
    }
    return AccessReach(
        levels = levels,
        countsByLevel = counts,
        roots = roots,
        schemaTypes = if (facts.isMember || !facts.resolvable) (if (facts.resolvable) null else emptySet()) else schemaClosure(facts, tree, levels),
        savedViews = visibleSavedViews(facts, tree, levels),
    )
}
