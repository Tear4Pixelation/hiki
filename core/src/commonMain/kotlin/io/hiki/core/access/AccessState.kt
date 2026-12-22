package io.hiki.core.access

import io.hiki.core.databases.SavedViewId
import io.hiki.core.databases.blockClosureReferences
import io.hiki.core.databases.savedViewReferences
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyValue
import io.hiki.core.model.TypeId
import io.hiki.core.model.embeddedTypeIds
import io.hiki.core.operations.StateSnapshot

/**
 * A workspace's access lists and type grants (docs/accounts.md A13): the `access_entries` and `type_grants` tables as
 * an immutable value. The server's writer holds the current one and replaces it with [applying] for each access
 * command; tests and the UI's stubs (accounts.md §12, "Share dialog: an in-memory ACL per page") use it directly.
 *
 * Example:
 * ```
 * var access = AccessState.EMPTY
 * access = access.applying(AccessCommand.SetEntry(projects, Subject.User(ana), AccessLevel.Edit))   // grant
 * access = access.applying(AccessCommand.SetEntry(secret, Subject.User(ana), AccessLevel.None))     // restrict a subpage
 * access = access.applying(AccessCommand.SetEntry(secret, Subject.User(ana), null))                 // back to inherited
 * ```
 */
data class AccessState(
    /** Explicit entries by page, then subject. A page without entries inherits everything. */
    val entries: Map<PageId, Map<Subject, AccessLevel>> = emptyMap(),
    /** Type grants by type, then subject. */
    val typeGrants: Map<TypeId, Map<Subject, TypeGrant>> = emptyMap(),
    /**
     * The workspace's stored members and their roles (`access_members`, A9). Implicit admins (the owner, organization
     * admins) are not listed; the server's principal resolution adds them.
     */
    val members: Map<UserId, WorkspaceRole> = emptyMap(),
    /** Groups' workspace roles here (`access_group_members`, §7a GR1). */
    val groupRoles: Map<GroupId, WorkspaceRole> = emptyMap(),
    /** Users blocked in this workspace (`access_blocks`, §7a GR13). Organization blocks live in `accounts.db`. */
    val blocked: Set<UserId> = emptySet(),
    /**
     * People (`User(u)`) and groups (`Group(g)`) given "May add agents" here (`access_agent_adders`, accounts.md 17,
     * M9.3): independent of roles (someone with no role may hold it). Admins have it implicitly and are never stored;
     * [resolveMembership] rule 7 decides who it counts for.
     */
    val mayAddAgents: Set<Subject> = emptySet(),
    /**
     * Agents' role-like workspace-level grants here (`access_agent_grants`, accounts.md 17, M9.4): View or Edit on every
     * page, capped like their other grants ([resolveAgentAccess]).
     */
    val agentGrants: Map<AgentId, AccessLevel> = emptyMap(),
    /**
     * The explicit property access of entries (`access_entries.property_access`, A16 "Property access per share"), by
     * page, then subject: only entries that store one; an entry without one uses its subject's default
     * ([defaultPropertyAccess]). A key here always has an entry in [entries].
     */
    val propertyAccess: Map<PageId, Map<Subject, PropertyAccess>> = emptyMap(),
    /**
     * Page-level "May add agents" (`access_entries.may_add_agents`, accounts.md 17, decided 2026-11-30), by page: the
     * people and groups whose own entry there carries the flag. A key here always has an entry above None in [entries].
     * It counts on the page and below as the entry does ([mayAddAgentsOnPage]).
     */
    val pageAgentAdders: Map<PageId, Set<Subject>> = emptyMap(),
) {
    /** The page's own entries. */
    fun entriesOf(pageId: PageId): Map<Subject, AccessLevel> = entries[pageId].orEmpty()

    /** The explicit property access stored with [subject]'s entry on [pageId]; null: none (the default applies). */
    fun propertyAccessOf(pageId: PageId, subject: Subject): PropertyAccess? = propertyAccess[pageId]?.get(subject)

    /** True if [subject]'s own entry on [pageId] carries the page-level "May add agents". */
    fun mayAddAgentsOf(pageId: PageId, subject: Subject): Boolean = pageAgentAdders[pageId]?.contains(subject) == true

    /**
     * The flag [command]'s entry stores once applied ([AccessCommand.SetEntry.mayAddAgents]): off for a removed entry,
     * an entry of No access or a subject that can't hold it; else the command's value, or (null) the own entry's now.
     */
    fun pageAgentFlagAfter(command: AccessCommand.SetEntry): Boolean = when {
        command.level == null || command.level == AccessLevel.None || !command.subject.mayHoldAgentFlag() -> false
        else -> command.mayAddAgents ?: mayAddAgentsOf(command.pageId, command.subject)
    }

    private fun withoutSubjectAgentFlags(subject: Subject): Map<PageId, Set<Subject>> =
        pageAgentAdders.mapValues { (_, subjects) -> subjects - subject }.filterValues { it.isNotEmpty() }

    private fun withoutSubjectPropertyAccess(subject: Subject): Map<PageId, Map<Subject, PropertyAccess>> =
        propertyAccess.mapValues { (_, pageValues) -> pageValues - subject }.filterValues { it.isNotEmpty() }

    /**
     * This state with [command] applied, without any authorization (that is [AccessPolicy.authorize]'s job):
     * `SetEntry` with a level writes the entry, with null removes it (inherit); `SetTypeGrant` with both facets None
     * removes the grant. Pure: the receiver is unchanged.
     */
    fun applying(command: AccessCommand): AccessState = when (command) {
        is AccessCommand.SetEntry -> {
            val pageEntries = entriesOf(command.pageId).toMutableMap()
            if (command.level == null) pageEntries.remove(command.subject) else pageEntries[command.subject] = command.level
            val pageValues = propertyAccess[command.pageId].orEmpty().toMutableMap()
            val explicit = command.propertyAccess?.takeIf { command.subject.carriesPropertyAccess }
            if (command.level == null || explicit == null) pageValues.remove(command.subject) else pageValues[command.subject] = explicit
            val adders = pageAgentAdders[command.pageId].orEmpty().let { if (pageAgentFlagAfter(command)) it + command.subject else it - command.subject }
            copy(
                entries = if (pageEntries.isEmpty()) entries - command.pageId else entries + (command.pageId to pageEntries.toMap()),
                propertyAccess = if (pageValues.isEmpty()) propertyAccess - command.pageId else propertyAccess + (command.pageId to pageValues.toMap()),
                pageAgentAdders = if (adders.isEmpty()) pageAgentAdders - command.pageId else pageAgentAdders + (command.pageId to adders),
            )
        }
        is AccessCommand.SetTypeGrant -> {
            val grants = typeGrants[command.typeId].orEmpty().toMutableMap()
            if (command.schema == SchemaLevel.None && command.pages == AccessLevel.None) {
                grants.remove(command.subject)
            } else {
                grants[command.subject] = TypeGrant(command.typeId, command.subject, command.schema, command.pages)
            }
            copy(typeGrants = if (grants.isEmpty()) typeGrants - command.typeId else typeGrants + (command.typeId to grants.toMap()))
        }
        is AccessCommand.SetMember -> copy(members = members + (command.userId to command.role))
        // "Remove from workspace" takes their workspace-level flag too (M9.3); their page entries stay.
        is AccessCommand.RemoveMember -> copy(members = members - command.userId, mayAddAgents = mayAddAgents - Subject.User(command.userId))
        is AccessCommand.RemoveUserAccess -> {
            val subject = Subject.User(command.userId)
            copy(
                entries = entries.mapValues { (_, pageEntries) -> pageEntries - subject }.filterValues { it.isNotEmpty() },
                typeGrants = typeGrants.mapValues { (_, grants) -> grants - subject }.filterValues { it.isNotEmpty() },
                members = members - command.userId,
                mayAddAgents = mayAddAgents - subject,
                propertyAccess = withoutSubjectPropertyAccess(subject),
                pageAgentAdders = withoutSubjectAgentFlags(subject),
            )
        }
        is AccessCommand.SetGroupRole ->
            copy(groupRoles = if (command.role == null) groupRoles - command.groupId else groupRoles + (command.groupId to command.role))
        is AccessCommand.RemoveGroupAccess -> {
            val subject = Subject.Group(command.groupId)
            copy(
                entries = entries.mapValues { (_, pageEntries) -> pageEntries - subject }.filterValues { it.isNotEmpty() },
                typeGrants = typeGrants.mapValues { (_, grants) -> grants - subject }.filterValues { it.isNotEmpty() },
                groupRoles = groupRoles - command.groupId,
                mayAddAgents = mayAddAgents - subject,
                propertyAccess = withoutSubjectPropertyAccess(subject),
                pageAgentAdders = withoutSubjectAgentFlags(subject),
            )
        }
        is AccessCommand.Block -> copy(blocked = blocked + command.userId)
        is AccessCommand.Unblock -> copy(blocked = blocked - command.userId)
        is AccessCommand.SetMayAddAgents -> when {
            !command.subject.mayHoldAgentFlag() -> this
            command.allowed -> copy(mayAddAgents = mayAddAgents + command.subject)
            else -> copy(mayAddAgents = mayAddAgents - command.subject)
        }
        is AccessCommand.SetAgentGrant -> {
            val level = command.level?.takeIf { it > AccessLevel.None }?.let { minOf(it, AGENT_MAX_LEVEL) }
            copy(agentGrants = if (level == null) agentGrants - command.agentId else agentGrants + (command.agentId to level))
        }
        is AccessCommand.RemoveAgentAccess -> {
            val subject = Subject.Agent(command.agentId)
            copy(
                entries = entries.mapValues { (_, pageEntries) -> pageEntries - subject }.filterValues { it.isNotEmpty() },
                typeGrants = typeGrants.mapValues { (_, grants) -> grants - subject }.filterValues { it.isNotEmpty() },
                agentGrants = agentGrants - command.agentId,
            )
        }
    }

    /** This state after a page's purge: its entries are deleted with it (A13, "Trash"). */
    fun purging(pageIds: Collection<PageId>): AccessState {
        val purged = pageIds.toSet()
        return copy(entries = entries - purged, propertyAccess = propertyAccess - purged, pageAgentAdders = pageAgentAdders - purged)
    }

    companion object {
        val EMPTY: AccessState = AccessState()

        fun of(
            entries: Collection<AccessEntry>,
            typeGrants: Collection<TypeGrant> = emptyList(),
            members: Map<UserId, WorkspaceRole> = emptyMap(),
        ): AccessState = AccessState(
            entries.groupBy { it.pageId }.mapValues { (_, pageEntries) -> pageEntries.associate { it.subject to it.level } },
            typeGrants.groupBy { it.typeId }.mapValues { (_, grants) -> grants.associateBy { it.subject } },
            members,
            propertyAccess = entries.filter { it.propertyAccess != null }.groupBy { it.pageId }
                .mapValues { (_, pageEntries) -> pageEntries.associate { it.subject to it.propertyAccess!! } },
            pageAgentAdders = entries.filter { it.mayAddAgents && it.level > AccessLevel.None && it.subject.mayHoldAgentFlag() }.groupBy { it.pageId }
                .mapValues { (_, pageEntries) -> pageEntries.map { it.subject }.toSet() },
        )
    }
}

/**
 * An [AccessTree] over a whole workspace state held in memory ([StateSnapshot]) and its [AccessState]: what the server
 * builds its in-memory access state from (A37), and what tests and the UI's stubs resolve against. Indexes once on
 * construction; build a new one after the state changes.
 *
 * Definitions it settles for the server to copy:
 * - a page **exists** while its row exists (trashed or not); purged pages have no row;
 * - a **live type** of a page: a membership row not deleted, of a type that exists and isn't deleted
 *   ([AccessDisclosure.DELETED_TYPES_COUNT], G23);
 * - **types named on a page**: the field types of its live database blocks' live slots
 *   ([AccessDisclosure.CLOSURE_COUNTS_DELETED_SLOTS], G25), and, only if
 *   [AccessDisclosure.CLOSURE_INCLUDES_EMBEDDED_INSTANCE_TYPES] (G22), the types of live embedded instances among its
 *   live values;
 * - **saved views shown on a page**: the saved slots of its live database blocks (live slots, as above);
 * - **value types of a type**: what its live properties' value types embed.
 */
class StateAccessTree(private val state: StateSnapshot, val access: AccessState) : AccessTree {
    private val liveTypes: Map<PageId, Set<TypeId>>
    private val namedTypes: Map<PageId, Set<TypeId>>
    private val shownSavedViews: Map<PageId, Set<SavedViewId>>
    private val typesBySavedView: Map<SavedViewId, Set<TypeId>>
    private val valueTypes: Map<TypeId, Set<TypeId>>

    init {
        val liveTypeIds = state.types.values.filter { !it.deleted || AccessDisclosure.DELETED_TYPES_COUNT }.map { it.id }.toSet()
        liveTypes = state.memberships.values
            .filter { !it.deleted && it.typeId in liveTypeIds }
            .groupBy { it.pageId }
            .mapValues { (_, memberships) -> memberships.map { it.typeId }.toSet() }
        val named = HashMap<PageId, MutableSet<TypeId>>()
        val shown = HashMap<PageId, MutableSet<SavedViewId>>()
        for (block in state.blocks.values) {
            if (block.deleted) continue
            val references = blockClosureReferences(block.text)
            if (references.isEmpty) continue
            named.getOrPut(block.pageId) { LinkedHashSet() } += references.typeIds
            shown.getOrPut(block.pageId) { LinkedHashSet() } += references.savedViewIds
        }
        if (AccessDisclosure.CLOSURE_INCLUDES_EMBEDDED_INSTANCE_TYPES) {
            for (value in state.values.values) {
                val instance = value.value as? PropertyValue.Instance ?: continue
                if (!value.deleted) named.getOrPut(value.pageId) { LinkedHashSet() } += instance.typeId
            }
        }
        namedTypes = named
        shownSavedViews = shown
        typesBySavedView = state.savedViews.mapValues { (_, savedView) -> savedViewReferences(savedView.config).typeIds }
        valueTypes = state.properties.values
            .filter { !it.deleted }
            .groupBy { it.typeId }
            .mapValues { (_, properties) -> properties.flatMap { it.valueType.embeddedTypeIds() }.toSet() }
    }

    override fun exists(pageId: PageId): Boolean = pageId in state.pages

    override fun parent(pageId: PageId): PageId? = state.pages[pageId]?.parentId

    override fun entries(pageId: PageId): Map<Subject, AccessLevel> = access.entriesOf(pageId)

    override fun propertyAccessOf(pageId: PageId, subject: Subject): PropertyAccess? = access.propertyAccessOf(pageId, subject)

    override fun mayAddAgentsOf(pageId: PageId, subject: Subject): Boolean = access.mayAddAgentsOf(pageId, subject)

    override fun agentGrantOf(agentId: AgentId): AccessLevel? = access.agentGrants[agentId]

    override fun liveTypesOf(pageId: PageId): Set<TypeId> = liveTypes[pageId].orEmpty()

    override fun typeGrants(typeId: TypeId): Map<Subject, TypeGrant> =
        if (isLiveType(typeId)) access.typeGrants[typeId].orEmpty() else emptyMap()

    private fun isLiveType(typeId: TypeId): Boolean {
        val type = state.types[typeId] ?: return false
        return !type.deleted || AccessDisclosure.DELETED_TYPES_COUNT
    }

    override fun descriptionOf(pageId: PageId): TypeId? = state.pages[pageId]?.descriptionOf

    override fun pageIds(): Collection<PageId> = state.pages.keys

    override fun typesWithGrants(): Collection<TypeId> = access.typeGrants.keys.filter(::isLiveType)

    override fun typesNamedOn(pageId: PageId): Set<TypeId> = namedTypes[pageId].orEmpty()

    override fun savedViewsShownOn(pageId: PageId): Set<SavedViewId> = shownSavedViews[pageId].orEmpty()

    override fun typesNamedBy(savedViewId: SavedViewId): Set<TypeId> = typesBySavedView[savedViewId].orEmpty()

    override fun valueTypesOf(typeId: TypeId): Set<TypeId> = valueTypes[typeId].orEmpty()

    override fun typeIds(): Collection<TypeId> = state.types.keys

    override fun savedViewIds(): Collection<SavedViewId> = state.savedViews.keys

    /** The same workspace with other access lists (what-if questions, "View as"). */
    fun withAccess(other: AccessState): StateAccessTree = StateAccessTree(state, other)
}
