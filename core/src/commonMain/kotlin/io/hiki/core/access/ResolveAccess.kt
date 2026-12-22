package io.hiki.core.access

import io.hiki.core.databases.SavedViewId
import io.hiki.core.model.PageId
import io.hiki.core.model.TypeId
import io.hiki.core.operations.OperationLimits

/**
 * The access state [resolveAccess] reads (docs/accounts.md A14): the page tree, the access lists, live type memberships
 * and type grants. The server keeps it in memory (A37); tests and the UI's stubs build it from a state
 * ([StateAccessTree]). Plain (not suspending) lookups: resolution runs over memory only.
 *
 * The members after [descriptionOf] are the inputs of the schema closure (A16), which decides what guests and link
 * holders see of the schema; they extend A14's interface.
 */
interface AccessTree {
    /** False once purged (and for ids that never existed). A trashed page exists. */
    fun exists(pageId: PageId): Boolean

    /** The real parent, trashed or not; null at the top level. */
    fun parent(pageId: PageId): PageId?

    /** The page's own explicit entries. */
    fun entries(pageId: PageId): Map<Subject, AccessLevel>

    /**
     * The property access stored with [subject]'s own entry on [pageId] (A16 "Property access per share"); null when
     * the entry stores none (its subject's default applies, [defaultPropertyAccess]) or there is no entry.
     */
    fun propertyAccessOf(pageId: PageId, subject: Subject): PropertyAccess? = null

    /**
     * True if [subject]'s own entry on [pageId] carries the page-level "May add agents" (accounts.md 17, decided
     * 2026-11-30; [AccessState.pageAgentAdders]). False without one, and on devices (the server never sends it).
     */
    fun mayAddAgentsOf(pageId: PageId, subject: Subject): Boolean = false

    /** Agent [agentId]'s workspace-level grant here (`AccessState.agentGrants`, M9.4); null: none. */
    fun agentGrantOf(agentId: AgentId): AccessLevel? = null

    /** The types with a live top-level membership on the page. */
    fun liveTypesOf(pageId: PageId): Set<TypeId>

    /** The type's grants, by subject. */
    fun typeGrants(typeId: TypeId): Map<Subject, TypeGrant>

    /** The type a type description page describes (properties.md T1); null for an ordinary page. */
    fun descriptionOf(pageId: PageId): TypeId?

    /** Every existing page, description pages included (for [resolveAll]). */
    fun pageIds(): Collection<PageId>

    /** Every type that has at least one grant (closure rule 2). */
    fun typesWithGrants(): Collection<TypeId>

    /**
     * Types the page's own content names by id: the types of the database blocks' fields (`FieldRef.Property`,
     * closure rule 3) and the types of live embedded instances among its values (rule 4: values can't be drawn
     * without their type).
     */
    fun typesNamedOn(pageId: PageId): Set<TypeId>

    /** The saved views the page's live database blocks show (A16: guests see those). */
    fun savedViewsShownOn(pageId: PageId): Set<SavedViewId>

    /** The types a saved view's fields name by id (closure rule 3). */
    fun typesNamedBy(savedViewId: SavedViewId): Set<TypeId>

    /** The types [typeId]'s live properties' value types name: `instance(U)`, `list(instance(U))`, `Type` (rule 4). */
    fun valueTypesOf(typeId: TypeId): Set<TypeId>

    /**
     * Every type of the workspace, deleted ones included (their rows still exist and are delivered as tombstones): the
     * type scopes the row feed may deliver (A15, A18). Members see all of them, guests their schema closure.
     */
    fun typeIds(): Collection<TypeId>

    /** Every saved view of the workspace, deleted ones included: the saved-view scopes of the feed (A15, A16). */
    fun savedViewIds(): Collection<SavedViewId>
}

/** What the server knows about a principal in one workspace (docs/accounts.md A14). */
data class PrincipalFacts(
    /** `User(u)`; `OrgMembers(o)` if an organization member; `WorkspaceMembers` if a member; `Link(l)` per active link. */
    val subjects: Set<Subject>,
    /** Direct, or Admin implicitly (owner user, organization Owner or Admin); null for guests and link holders. */
    val workspaceRole: WorkspaceRole?,
    val settings: WorkspaceSettings = WorkspaceSettings(),
    /** False: a disabled user or a revoked session. Such a principal gets nothing. */
    val active: Boolean = true,
    /**
     * Non-null when the user is blocked here (§7a GR13): by the owning organization or by this workspace. Checked
     * before anything else, Admin included: a blocked principal gets nothing, through any subject.
     */
    val blocked: BlockedBy? = null,
    /**
     * Non-null for an **agent** principal (accounts.md 17, M9.4): its subjects are `Agent(id)` only, it has no role, and
     * every level is capped at its owner's ([resolveAgentAccess]). Built with [agentPrincipalFacts].
     */
    val agent: AgentFacts? = null,
    /**
     * The property access each held `Link(id)` gives where its entry stores none: its audience's default
     * ([defaultLinkPropertyAccess], A16, decided by the user 2026-11-21). The server fills it from the link roster; a
     * link missing here gives [PropertyAccess.Hidden] (fail closed).
     */
    val linkPropertyDefaults: Map<LinkId, PropertyAccess> = emptyMap(),
    /**
     * The highest page level this principal ever gets, or null: no cap. Guest accounts (guest-accounts.md §6, ★Q5)
     * carry [AccessLevel.Edit], so no grant, group, role baseline or type grant gives them Full (no sharing onward,
     * links, publishing or Delete forever); the server also never gives them a role above Editor.
     */
    val levelCap: AccessLevel? = null,
) {
    val isMember: Boolean get() = workspaceRole != null

    /** Steps 0 and 1 of GR13's rule passed: active and not blocked. Everything else in resolution needs it. */
    val resolvable: Boolean get() = active && blocked == null
}

/** Every page's level for one principal; pages not listed are [AccessLevel.None]. */
class AccessMap(private val levels: Map<PageId, AccessLevel>) {
    fun levelOf(pageId: PageId): AccessLevel = levels[pageId] ?: AccessLevel.None

    /** The pages the principal can at least view. */
    val visiblePages: Set<PageId> by lazy { levels.filterValues { it >= AccessLevel.View }.keys }

    val asMap: Map<PageId, AccessLevel> get() = levels

    override fun equals(other: Any?): Boolean =
        other is AccessMap && levels.filterValues { it != AccessLevel.None } == other.levels.filterValues { it != AccessLevel.None }

    override fun hashCode(): Int = levels.filterValues { it != AccessLevel.None }.hashCode()

    override fun toString(): String = "AccessMap($levels)"
}

/**
 * One page's level for [facts] (docs/accounts.md A14):
 *
 * 1. inactive or missing → None; **blocked (§7a GR13) → None**, before every other step; a type description page →
 *    its type's schema level as View or Edit (A16);
 * 2. workspace Admin → Full (never capped);
 * 3. per subject, the nearest explicit entry on the page or its ancestors (at most [OperationLimits.MAX_TREE_DEPTH]
 *    ancestors; a longer or cyclic chain, only possible in corrupt input, gives None);
 * 4. **a person-level restriction** (the nearest `User(u)` entry is None, GR13 step 4, decided 2026-11-17) → None:
 *    it beats the person's groups, the members baseline, `OrgMembers`, type grants and links on the subtree;
 * 5. candidates: the role baseline capped by the nearest `WorkspaceMembers` entry; every other subject's nearest
 *    entry (groups included); every subject's type grant `pages` facet for the page's live types. Link candidates are
 *    capped at Edit;
 * 6. the highest candidate, or None.
 */
fun resolveAccess(facts: PrincipalFacts, pageId: PageId, tree: AccessTree): AccessLevel {
    if (!facts.active || !tree.exists(pageId)) return AccessLevel.None
    if (facts.blocked != null) return AccessLevel.None
    facts.agent?.let { return resolveAgentAccess(facts, it, pageId, tree) }
    tree.descriptionOf(pageId)?.let { typeId ->
        return descriptionPageLevel(resolveSchemaLazily(facts, typeId, tree) { schemaClosure(facts, tree, resolveAll(facts, tree)) })
    }
    if (facts.workspaceRole == WorkspaceRole.Admin) return facts.capped(AccessLevel.Full)
    val nearest = HashMap<Subject, AccessLevel>()
    var current: PageId? = pageId
    var ancestors = -1
    while (current != null) {
        if (ancestors >= OperationLimits.MAX_TREE_DEPTH) return AccessLevel.None // `current` would be one too many
        for ((subject, level) in tree.entries(current)) {
            if (isRelevant(subject, facts) && subject !in nearest) nearest[subject] = level
        }
        val parent = tree.parent(current)
        current = if (parent != null && tree.exists(parent)) parent else null
        ancestors++
    }
    return facts.capped(combine(facts, nearest, tree.liveTypesOf(pageId), tree))
}

/** [level] at most [PrincipalFacts.levelCap]. */
private fun PrincipalFacts.capped(level: AccessLevel): AccessLevel = levelCap?.let { if (level > it) it else level } ?: level

/** Every page's level at once, top-down (docs/accounts.md A14): O(pages × subjects). Equal to [resolveAccess] pointwise. */
fun resolveAll(facts: PrincipalFacts, tree: AccessTree): AccessMap {
    if (!facts.resolvable) return AccessMap(emptyMap())
    facts.agent?.let { return resolveAgentAll(facts, it, tree) }
    val pages = tree.pageIds().filter { tree.exists(it) }
    val levels = HashMap<PageId, AccessLevel>(pages.size * 2)
    val descriptionPages = ArrayList<Pair<PageId, TypeId>>()
    val inheritance = NearestEntries(facts, tree)
    for (pageId in pages) {
        val typeId = tree.descriptionOf(pageId)
        if (typeId != null) {
            descriptionPages.add(pageId to typeId)
            continue
        }
        levels[pageId] = when {
            facts.workspaceRole == WorkspaceRole.Admin -> facts.capped(AccessLevel.Full)
            else -> inheritance.of(pageId)?.let { facts.capped(combine(facts, it, tree.liveTypesOf(pageId), tree)) } ?: AccessLevel.None
        }
    }
    if (descriptionPages.isNotEmpty()) {
        val ordinary = AccessMap(levels.toMap())
        val closure by lazy { schemaClosure(facts, tree, ordinary) }
        for ((pageId, typeId) in descriptionPages) {
            levels[pageId] = descriptionPageLevel(resolveSchemaLazily(facts, typeId, tree) { closure })
        }
    }
    return AccessMap(levels)
}

/**
 * The principal's level on [typeId]'s definition (docs/accounts.md A16): Edit for roles with
 * [WorkspaceCapability.EditSchema] and schema-Edit type grants; View for every member and for the schema closure of a
 * guest's [visible] pages; else None (or a grant's View).
 */
fun resolveSchema(facts: PrincipalFacts, typeId: TypeId, tree: AccessTree, visible: AccessMap): SchemaLevel =
    resolveSchemaLazily(facts, typeId, tree) { schemaClosure(facts, tree, visible) }

/** [resolveSchema] with the guest's schema [closure] computed only when needed (and by the caller, once). */
internal fun resolveSchemaLazily(facts: PrincipalFacts, typeId: TypeId, tree: AccessTree, closure: () -> Set<TypeId>): SchemaLevel {
    if (!facts.resolvable) return SchemaLevel.None
    // Agents: Edit only through their Edit workspace-level grant, capped at the owner's; else View for their closure only.
    facts.agent?.let { return agentSchemaLevel(facts, it, typeId, tree, closure) }
    if (roleHas(facts.workspaceRole, WorkspaceCapability.EditSchema, facts.settings)) return SchemaLevel.Edit
    val grants = tree.typeGrants(typeId)
    var granted = SchemaLevel.None
    for (subject in facts.subjects) {
        val grant = grants[subject] ?: continue
        val schema = if (subject is Subject.Link && !AccessDisclosure.LINKS_MAY_EDIT_SCHEMA) minOf(grant.schema, SchemaLevel.View) else grant.schema
        if (schema > granted) granted = schema
    }
    if (granted == SchemaLevel.Edit) return SchemaLevel.Edit
    if (facts.isMember) return SchemaLevel.View
    if (typeId in closure()) return SchemaLevel.View
    return granted
}

/**
 * The schema closure of a guest or link holder (docs/accounts.md A16): the types they may see the definitions of.
 *
 * 1. types with a live membership on a visible page;
 * 2. types they hold a type grant for (either facet);
 * 3. the types named by database blocks and the saved views they show on visible pages, and by instances in visible
 *    pages' values;
 * 4. closed over property value types (`instance(U)`, `list(instance(U))`, `Type`-valued properties).
 *
 * Members see the whole schema; this is not used for them. Description pages are not "visible pages" here: their
 * access follows the closure, not the other way round.
 */
fun schemaClosure(facts: PrincipalFacts, tree: AccessTree, visible: AccessMap): Set<TypeId> {
    if (!facts.resolvable) return emptySet()
    val closure = LinkedHashSet<TypeId>()
    val pending = ArrayDeque<TypeId>()
    fun add(typeId: TypeId) {
        if (closure.add(typeId)) pending.addLast(typeId)
    }
    for (pageId in visible.visiblePages) {
        if (tree.descriptionOf(pageId) != null) continue
        tree.liveTypesOf(pageId).forEach(::add)
        tree.typesNamedOn(pageId).forEach(::add)
        for (savedViewId in tree.savedViewsShownOn(pageId)) tree.typesNamedBy(savedViewId).forEach(::add)
    }
    // Agents hold no type grants (M9.4): rule 2 doesn't apply to them.
    for (typeId in if (facts.agent == null) tree.typesWithGrants() else emptyList()) {
        val grants = tree.typeGrants(typeId)
        val granted = facts.subjects.any { subject ->
            val grant = grants[subject]
            grant != null && (grant.schema > SchemaLevel.None || grant.pages > AccessLevel.None)
        }
        if (granted) add(typeId)
    }
    while (pending.isNotEmpty()) tree.valueTypesOf(pending.removeFirst()).forEach(::add)
    return closure
}

/**
 * The saved views a principal may see (docs/accounts.md A16): members all of them (null), others those shown by a
 * database block on a page they can see.
 */
fun visibleSavedViews(facts: PrincipalFacts, tree: AccessTree, visible: AccessMap): Set<SavedViewId>? {
    if (!facts.resolvable) return emptySet()
    if (facts.isMember) return null
    val shown = LinkedHashSet<SavedViewId>()
    for (pageId in visible.visiblePages) {
        if (tree.descriptionOf(pageId) == null) shown += tree.savedViewsShownOn(pageId)
    }
    return shown
}

/** A description page's level follows its type's schema level (A14 step 1): Edit stays Edit; nobody shares it. */
internal fun descriptionPageLevel(schema: SchemaLevel): AccessLevel = when (schema) {
    SchemaLevel.None -> AccessLevel.None
    SchemaLevel.View -> AccessLevel.View
    SchemaLevel.Edit -> AccessLevel.Edit
}

/** Entries that can change the result: the principal's subjects, the members' cap, and for agents the Agents row's cap. */
private fun isRelevant(subject: Subject, facts: PrincipalFacts): Boolean =
    subject in facts.subjects || (subject == Subject.WorkspaceMembers && facts.isMember) || (subject == Subject.Agents && facts.agent != null)

/** The nearest relevant entry per subject for one page, walking up; null for a corrupt chain (too deep or cyclic). */
internal fun nearestEntriesOf(facts: PrincipalFacts, pageId: PageId, tree: AccessTree): Map<Subject, AccessLevel>? {
    val nearest = HashMap<Subject, AccessLevel>()
    var current: PageId? = pageId
    var ancestors = -1
    while (current != null) {
        if (ancestors >= OperationLimits.MAX_TREE_DEPTH) return null
        for ((subject, level) in tree.entries(current)) {
            if (isRelevant(subject, facts) && subject !in nearest) nearest[subject] = level
        }
        val parent = tree.parent(current)
        current = if (parent != null && tree.exists(parent)) parent else null
        ancestors++
    }
    return nearest
}

/** True if a person-level restriction applies: one of the principal's `User` subjects' nearest entry is None (step 4). */
internal fun personRestricted(facts: PrincipalFacts, nearest: Map<Subject, AccessLevel>): Boolean {
    for (subject in facts.subjects) {
        if (subject is Subject.User && nearest[subject] == AccessLevel.None) return true
    }
    return false
}

/** Steps 4 to 6 of [resolveAccess], from the nearest entry per subject. */
private fun combine(facts: PrincipalFacts, nearest: Map<Subject, AccessLevel>, liveTypes: Set<TypeId>, tree: AccessTree): AccessLevel {
    if (personRestricted(facts, nearest)) return AccessLevel.None
    var result = AccessLevel.None
    if (facts.isMember) {
        val baseline = roleBaseline(facts.workspaceRole, facts.settings)
        val cap = nearest[Subject.WorkspaceMembers]
        result = if (cap != null && cap < baseline) cap else baseline
    }
    for ((subject, level) in nearest) {
        if (subject == Subject.WorkspaceMembers) continue
        val capped = capFor(subject, level)
        if (capped > result) result = capped
    }
    for (typeId in liveTypes) {
        val grants = tree.typeGrants(typeId)
        if (grants.isEmpty()) continue
        for (subject in facts.subjects) {
            val grant = grants[subject] ?: continue
            val capped = capFor(subject, grant.pages)
            if (capped > result) result = capped
        }
    }
    return result
}

/**
 * The nearest relevant entry per subject for every page, memoized top-down. Null for a page whose chain has more than
 * [OperationLimits.MAX_TREE_DEPTH] ancestors or runs into a cycle (corrupt input: None, as in [resolveAccess]).
 */
internal class NearestEntries(private val facts: PrincipalFacts, private val tree: AccessTree) {
    private class Inherited(val levels: Map<Subject, AccessLevel>, val ancestors: Int)

    private val memo = HashMap<PageId, Inherited?>()
    private val top = Inherited(emptyMap(), -1)

    fun of(pageId: PageId): Map<Subject, AccessLevel>? {
        if (!memo.containsKey(pageId)) fill(pageId)
        return memo[pageId]?.levels
    }

    private fun fill(pageId: PageId) {
        val path = ArrayList<PageId>()
        val onPath = HashSet<PageId>()
        var base: Inherited? = top
        var current: PageId? = pageId
        while (current != null) {
            if (memo.containsKey(current)) {
                base = memo[current]
                break
            }
            if (!onPath.add(current)) {
                base = null // a cycle: every page on the path leads into it
                break
            }
            path.add(current)
            val parent = tree.parent(current)
            current = if (parent != null && tree.exists(parent)) parent else null
        }
        for (index in path.indices.reversed()) {
            val page = path[index]
            val inherited = base
            val own = if (inherited == null || inherited.ancestors + 1 > OperationLimits.MAX_TREE_DEPTH) {
                null
            } else {
                val entries = tree.entries(page).filterKeys { isRelevant(it, facts) }
                Inherited(if (entries.isEmpty()) inherited.levels else inherited.levels + entries, inherited.ancestors + 1)
            }
            memo[page] = own
            base = own
        }
    }
}
