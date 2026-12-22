package io.hiki.core.move

import io.hiki.core.access.AccessCommand
import io.hiki.core.access.AccessEntry
import io.hiki.core.access.AccessLevel
import io.hiki.core.access.AccessPolicy
import io.hiki.core.access.AccessTree
import io.hiki.core.access.AgentId
import io.hiki.core.access.CommandRefusalReason
import io.hiki.core.access.CommandVerdict
import io.hiki.core.access.GroupId
import io.hiki.core.access.LinkId
import io.hiki.core.access.PrincipalFacts
import io.hiki.core.access.PropertyAccess
import io.hiki.core.access.Subject
import io.hiki.core.access.UserId
import io.hiki.core.access.authorize
import io.hiki.core.access.authorizeAgentGrant
import io.hiki.core.accounts.MoveAgentReasons
import io.hiki.core.accounts.MoveConflictKinds
import io.hiki.core.accounts.MoveResolutions
import io.hiki.core.model.PageId

/*
 * Moving and copying pages to another workspace, the access part (docs/move-across-workspaces.md §4, decisions of
 * 2026-11-24). Pure: the server gives it the target's tree and facts, and applies what it returns.
 *
 * The rule (§4.1): carrying an entry is the same as setting it in the target. The moved pages are placed under the
 * destination with no entries; then each entry, page by page top-down, is authorized for the mover against the state
 * built so far, exactly like `AccessPolicy.authorize(SetEntry)`. An agent entry is authorized like its owner adding it
 * (`authorizeAgentGrant` with the owner's policy in the target) and is refused outright when "Agents allowed" is off
 * there. An entry that wouldn't pass is a conflict the mover resolves (remove) before anything moves.
 */

/** One page placed in the target: its id **there** and its parent there (null for the top level). */
data class PlacedPage(val pageId: PageId, val parentId: PageId?)

/**
 * What the planner needs to know about the target beyond its tree, as the server computes it for the mover.
 *
 * - [personal]: the target is a personal workspace (no members: the members cap is dropped silently there).
 * - [userAllowed]: false for a server guest when the target is a shared workspace whose organization doesn't allow guests.
 * - [groupUsable]: the group exists in the target (server groups everywhere; workspace groups only in their own workspace).
 * - [groupMembers]: the group's members (decision 5: shared with each person), null when they can't be listed.
 * - [linkAllowed]: the link's audience is allowed in the target and the mover may create links there.
 * - [agentOwner]: the agent's owner, null for an unknown agent (the entry is dropped as inert).
 * - [ownerFacts]: a person's facts in the target (for an agent's owner).
 * - [ownerMayAddAgents]: the person may add agents in the target.
 */
class MoveTargetFacts(
    val personal: Boolean,
    val userAllowed: (UserId) -> Boolean,
    val groupUsable: (GroupId) -> Boolean,
    val groupMembers: (GroupId) -> List<UserId>?,
    val linkAllowed: (LinkId) -> Boolean,
    val agentOwner: (AgentId) -> UserId?,
    val ownerFacts: (UserId) -> PrincipalFacts,
    val ownerMayAddAgents: (UserId) -> Boolean,
)

/** A conflict before resolution: every moved page that carries [subject] the same way is folded into one. */
data class PlannedConflict(
    val kind: String,
    val subject: Subject,
    val level: AccessLevel,
    val reason: String? = null,
    val pageIds: List<PageId>,
    val resolutions: List<String> = listOf(MoveResolutions.REMOVE),
    val memberCount: Int? = null,
)

/**
 * The access plan: [carried] are applied as the mover (`applyAccessCommands`, authorized again in the writer), [agents]
 * pre-authorized after this plan's owner checks, [conflicts] still need a choice, [removed] are the entries the choices
 * dropped (the undo restores them), [silentlyDropped] are entries that mean nothing in the target (the members cap in
 * a personal workspace; an agent of an unknown owner).
 */
data class MoveAccessPlan(
    val carried: List<AccessCommand.SetEntry>,
    val agents: List<AccessCommand.SetEntry>,
    val conflicts: List<PlannedConflict>,
    val removed: List<AccessEntry>,
    val silentlyDropped: List<AccessEntry>,
    val expandedGroups: Set<GroupId>,
) {
    val unresolved: Boolean get() = conflicts.isNotEmpty()
}

/**
 * Plans the entries of the moved pages in the target.
 *
 * [target] is the target's tree **without** the moved pages; [placed] the moved pages top-down (parents first) with
 * their ids there; [entries] the explicit entries to carry, keyed by the ids there. [mover] is the mover's facts in the
 * target. [choices] maps a conflict's subject to a [MoveResolutions] value; an entry with a choice of `remove` is
 * dropped, a workspace group with `shareWithEach` is replaced by one entry per member at its level.
 *
 * Example: a page shared with Ana (Edit) moved into a workspace where the mover is an Editor who may not share →
 * one `cannotShare` conflict for Ana; with `choices = {User(ana): remove}` → `removed = [Ana's entry]`.
 */
fun planMoveAccess(
    target: AccessTree,
    placed: List<PlacedPage>,
    entries: List<AccessEntry>,
    mover: PrincipalFacts,
    facts: MoveTargetFacts,
    choices: Map<Subject, String> = emptyMap(),
): MoveAccessPlan {
    val tree = PlacedTree(target, placed)
    val byPage = entries.groupBy { it.pageId }
    val carried = ArrayList<AccessCommand.SetEntry>()
    val agents = ArrayList<AccessCommand.SetEntry>()
    val removed = ArrayList<AccessEntry>()
    val dropped = ArrayList<AccessEntry>()
    val expanded = LinkedHashSet<GroupId>()
    val conflicts = LinkedHashMap<Pair<String, Subject>, PlannedConflict>()

    fun conflict(kind: String, entry: AccessEntry, reason: String? = null, resolutions: List<String> = listOf(MoveResolutions.REMOVE), memberCount: Int? = null) {
        val key = kind to entry.subject
        val existing = conflicts[key]
        conflicts[key] = existing?.copy(pageIds = existing.pageIds + entry.pageId, level = maxOf(existing.level, entry.level))
            ?: PlannedConflict(kind, entry.subject, entry.level, reason, listOf(entry.pageId), resolutions, memberCount)
    }

    fun asMover(entry: AccessEntry): Boolean {
        // The page-level "May add agents" goes along with its entry (accounts.md 17, 2026-11-30).
        val command = AccessCommand.SetEntry(entry.pageId, entry.subject, entry.level, entry.propertyAccess, mayAddAgents = entry.mayAddAgents)
        val verdict = AccessPolicy(mover, tree).authorize(command)
        if (verdict != CommandVerdict.Allowed) return false
        tree.set(entry)
        carried += command
        return true
    }

    for (page in placed) {
        for (entry in byPage[page.pageId].orEmpty().sortedBy(::carryOrder)) {
            val choice = choices[entry.subject]
            if (choice == MoveResolutions.REMOVE) {
                removed += entry
                continue
            }
            when (val subject = entry.subject) {
                is Subject.User -> when {
                    !facts.userAllowed(subject.userId) -> conflict(MoveConflictKinds.GUESTS_OFF, entry)
                    !asMover(entry) -> conflict(MoveConflictKinds.CANNOT_SHARE, entry)
                }
                is Subject.Group -> if (facts.groupUsable(subject.groupId)) {
                    if (!asMover(entry)) conflict(MoveConflictKinds.CANNOT_SHARE, entry)
                } else {
                    // Decision 5: share with each member. Reveal less: if any member can't be shared with, the only
                    // way out is Remove, and no member is named.
                    val members = facts.groupMembers(subject.groupId)
                    val expandable = members != null && members.all { member ->
                        facts.userAllowed(member) && AccessPolicy(mover, tree).authorize(
                            AccessCommand.SetEntry(entry.pageId, Subject.User(member), entry.level, entry.propertyAccess, mayAddAgents = entry.mayAddAgents),
                        ) == CommandVerdict.Allowed
                    }
                    if (choice == MoveResolutions.SHARE_WITH_EACH && expandable) {
                        expanded += subject.groupId
                        for (member in members.orEmpty()) {
                            // A member's own entry on the page wins over the group's.
                            if (byPage[page.pageId].orEmpty().any { it.subject == Subject.User(member) }) continue
                            asMover(AccessEntry(entry.pageId, Subject.User(member), entry.level, entry.propertyAccess, entry.mayAddAgents))
                        }
                    } else {
                        val resolutions = if (expandable) listOf(MoveResolutions.SHARE_WITH_EACH, MoveResolutions.REMOVE) else listOf(MoveResolutions.REMOVE)
                        conflict(MoveConflictKinds.WORKSPACE_GROUP, entry, resolutions = resolutions, memberCount = members?.size)
                    }
                }
                is Subject.OrgMembers -> if (!asMover(entry)) conflict(MoveConflictKinds.CANNOT_SHARE, entry)
                Subject.WorkspaceMembers -> when {
                    facts.personal -> dropped += entry
                    !asMover(entry) -> conflict(MoveConflictKinds.MEMBERS_CAP, entry)
                }
                is Subject.Link -> when {
                    !facts.linkAllowed(subject.linkId) -> conflict(MoveConflictKinds.LINK, entry)
                    !asMover(entry) -> conflict(MoveConflictKinds.LINK, entry)
                }
                Subject.Agents -> if (!asMover(entry)) conflict(MoveConflictKinds.AGENTS_ROW, entry)
                is Subject.Agent -> {
                    val reason = agentReason(entry, subject, tree, facts)
                    when {
                        reason == null -> {
                            tree.set(entry)
                            agents += AccessCommand.SetEntry(entry.pageId, subject, entry.level)
                        }
                        reason == DROP -> dropped += entry
                        else -> conflict(MoveConflictKinds.AGENT, entry, reason)
                    }
                }
            }
        }
    }
    return MoveAccessPlan(carried, agents, conflicts.values.toList(), removed, dropped, expanded)
}

private const val DROP = "drop"

/** Null when the agent's entry may be carried; [DROP] when it means nothing there; else a [MoveAgentReasons] value. */
private fun agentReason(entry: AccessEntry, subject: Subject.Agent, tree: PlacedTree, facts: MoveTargetFacts): String? {
    // An explicit "no access" for an agent only ever restricts: carry it whatever the target says.
    if (entry.level == AccessLevel.None) return null
    val owner = facts.agentOwner(subject.agentId) ?: return DROP
    val ownerFacts = facts.ownerFacts(owner)
    if (!ownerFacts.settings.agentsAllowed) return MoveAgentReasons.AGENTS_OFF
    val ownerPolicy = AccessPolicy(ownerFacts, tree)
    if (ownerPolicy.level(entry.pageId) == AccessLevel.None) return MoveAgentReasons.OWNER_NO_ACCESS
    val command = AccessCommand.SetEntry(entry.pageId, subject, entry.level)
    return when (val verdict = authorizeAgentGrant(command, ownerPolicy, facts.ownerMayAddAgents(owner))) {
        CommandVerdict.Allowed -> null
        is CommandVerdict.Refused -> when (verdict.reason) {
            CommandRefusalReason.MayNotAddAgents -> MoveAgentReasons.OWNER_MAY_NOT_ADD
            CommandRefusalReason.AgentsOffHere -> MoveAgentReasons.AGENTS_ROW_NONE
            CommandRefusalReason.AgentAboveOwner -> MoveAgentReasons.ABOVE_OWNER
            else -> MoveAgentReasons.OWNER_NO_ACCESS
        }
    }
}

/**
 * The order entries of one page are carried in: grants to people, groups, organizations and links first (the mover's
 * own entry among them), then the Agents row and agents (an agent's owner's entry is in place by then), then the
 * members cap and restrictions (applied earlier, they could take away the mover's own right to share the rest).
 */
private fun carryOrder(entry: AccessEntry): Int = when {
    entry.level == AccessLevel.None -> 3
    entry.subject == Subject.WorkspaceMembers -> 3
    entry.subject is Subject.Agent || entry.subject == Subject.Agents -> 2
    else -> if (entry.level == AccessLevel.Full) 0 else 1
}

/**
 * The target's tree with the moved pages placed under the destination: no type memberships, no description pages,
 * and the entries carried so far ([set]).
 */
internal class PlacedTree(private val base: AccessTree, placed: List<PlacedPage>) : AccessTree by base {
    private val parents: Map<PageId, PageId?> = placed.associate { it.pageId to it.parentId }
    private val added = HashMap<PageId, MutableMap<Subject, AccessLevel>>()
    private val addedPropertyAccess = HashMap<PageId, MutableMap<Subject, PropertyAccess>>()
    private val addedAgentFlags = HashMap<PageId, MutableSet<Subject>>()

    fun set(entry: AccessEntry) {
        added.getOrPut(entry.pageId) { LinkedHashMap() }[entry.subject] = entry.level
        entry.propertyAccess?.let { addedPropertyAccess.getOrPut(entry.pageId) { LinkedHashMap() }[entry.subject] = it }
        if (entry.mayAddAgents && entry.level > AccessLevel.None) addedAgentFlags.getOrPut(entry.pageId) { LinkedHashSet() } += entry.subject
    }

    override fun exists(pageId: PageId): Boolean = pageId in parents || base.exists(pageId)

    override fun parent(pageId: PageId): PageId? = if (pageId in parents) parents[pageId] else base.parent(pageId)

    override fun entries(pageId: PageId): Map<Subject, AccessLevel> =
        if (pageId in parents) added[pageId].orEmpty() else base.entries(pageId)

    override fun propertyAccessOf(pageId: PageId, subject: Subject): PropertyAccess? =
        if (pageId in parents) addedPropertyAccess[pageId]?.get(subject) else base.propertyAccessOf(pageId, subject)

    override fun mayAddAgentsOf(pageId: PageId, subject: Subject): Boolean =
        if (pageId in parents) addedAgentFlags[pageId]?.contains(subject) == true else base.mayAddAgentsOf(pageId, subject)

    override fun liveTypesOf(pageId: PageId) = if (pageId in parents) emptySet() else base.liveTypesOf(pageId)

    override fun descriptionOf(pageId: PageId) = if (pageId in parents) null else base.descriptionOf(pageId)

    override fun typesNamedOn(pageId: PageId) = if (pageId in parents) emptySet() else base.typesNamedOn(pageId)

    override fun savedViewsShownOn(pageId: PageId) = if (pageId in parents) emptySet() else base.savedViewsShownOn(pageId)

    override fun pageIds(): Collection<PageId> = base.pageIds() + parents.keys.filter { !base.exists(it) }
}
