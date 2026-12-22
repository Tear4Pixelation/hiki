package io.hiki.core.access

import io.hiki.core.model.PageId
import io.hiki.core.model.TypeId
import kotlinx.serialization.Serializable
import kotlin.jvm.JvmInline

/**
 * The permission model's vocabulary (docs/accounts.md A13). Pure, common code: the server's writer, the client's
 * pre-checks and the UI's stubs all use the same definitions.
 */

/** A user account (docs/accounts.md A1). Text form is a lowercase UUID. */
@Serializable
@JvmInline
value class UserId(val value: String) {
    override fun toString(): String = value
}

/** A share link (docs/accounts.md A24). */
@Serializable
@JvmInline
value class LinkId(val value: String) {
    override fun toString(): String = value
}

/** An organization (docs/accounts.md A8). */
@Serializable
@JvmInline
value class OrgId(val value: String) {
    override fun toString(): String = value
}

/**
 * An AI agent acting for one user through MCP (docs/accounts.md 17, M9.4). Text form is a lowercase UUID. Its access
 * is its own grants capped at its owner's current access ([resolveAgentAccess]).
 */
@Serializable
@JvmInline
value class AgentId(val value: String) {
    override fun toString(): String = value
}

/** A group of users (docs/accounts.md §7a GR1): an organization group or a workspace group, a subject like a person. */
@Serializable
@JvmInline
value class GroupId(val value: String) {
    override fun toString(): String = value
}

/**
 * The access a principal has on a page, ordered: every level includes the ones before it. [Comment] is reserved until
 * comments exist (docs/accounts.md G2); nothing grants it today except the Commenter role's baseline.
 */
enum class AccessLevel {
    None,
    View,
    Comment,
    Edit,

    /** Edit, and change the page's access (share). */
    Full,
    ;

    fun atLeast(level: AccessLevel): Boolean = this >= level
}

/** The access a principal has on a type's definition (docs/accounts.md A16). */
enum class SchemaLevel {
    None,
    View,
    Edit,
    ;

    fun atLeast(level: SchemaLevel): Boolean = this >= level
}

/**
 * What a subject **without workspace access** may do with a page's property values (docs/accounts.md A16 "Property
 * access per share", decided by the user 2026-11-21). Carried by each page entry next to its level and inherited with
 * it. Ordered: every value includes the ones before it.
 *
 * - [Hidden]: type names (type chips) and tags are visible, no property value (the server never sends them);
 * - [Read]: values visible, every value write refused;
 * - [Edit]: value writes as a page editor; only meaningful at level Edit (at View it acts as [Read]); Full implies it.
 *
 * Workspace members are never affected: their values follow their level. Whatever this says, a non-member never adds,
 * removes or moves a page's types and never creates own (ad-hoc) properties; tags count as values for editing (Edit)
 * but stay visible with [Hidden]. [wireName] is persisted (`access_entries.property_access`) and on the wire.
 */
@Serializable
enum class PropertyAccess(val wireName: String) {
    @kotlinx.serialization.SerialName("hidden")
    Hidden("hidden"),

    @kotlinx.serialization.SerialName("read")
    Read("read"),

    @kotlinx.serialization.SerialName("edit")
    Edit("edit"),
    ;

    fun atLeast(other: PropertyAccess): Boolean = this >= other

    companion object {
        /** The value a wire or storage name names; null for null or an unknown name (then the subject's default applies). */
        fun ofWire(name: String?): PropertyAccess? = entries.firstOrNull { it.wireName == name }
    }
}

/** Who an access entry or type grant is for (docs/accounts.md A13). A principal holds one or more subjects. */
@Serializable
sealed interface Subject {
    @Serializable
    @kotlinx.serialization.SerialName("user")
    data class User(val userId: UserId) : Subject

    /** A share link (A24). Its candidates are capped at [AccessLevel.Edit]: a link can't carry Full. */
    @Serializable
    @kotlinx.serialization.SerialName("link")
    data class Link(val linkId: LinkId) : Subject

    /** "Everyone in <organization>" (organization role Member or above). */
    @Serializable
    @kotlinx.serialization.SerialName("orgMembers")
    data class OrgMembers(val orgId: OrgId) : Subject

    /**
     * The workspace members' baseline. An entry for it is a **cap** on the role baseline for a subtree, not a grant
     * (proposed (24)); a type grant to it is a grant ("the team edits every Task").
     */
    @Serializable
    @kotlinx.serialization.SerialName("workspaceMembers")
    data object WorkspaceMembers : Subject

    /**
     * Everyone in a group (§7a GR2): held by the group's members in the workspaces where the group is usable (its own
     * workspace, or the owning organization's workspaces for an organization group).
     */
    @Serializable
    @kotlinx.serialization.SerialName("group")
    data class Group(val groupId: GroupId) : Subject

    /**
     * One agent (accounts.md 17, M9.4). Its candidates are capped at [AccessLevel.Edit] (agents never get Full), and its
     * resolved level is further capped at its owner's ([resolveAgentAccess]). Only its owner adds or raises its entries
     * ([authorizeAgentGrant]); anyone with Full on the page may lower or remove them.
     */
    @Serializable
    @kotlinx.serialization.SerialName("agent")
    data class Agent(val agentId: AgentId) : Subject

    /**
     * The page's **Agents** row (accounts.md 17, ui-agents.md §3): like [WorkspaceMembers], an entry for it is a **cap**,
     * not a grant, inherited down the subtree: every agent's level here is at most it (Edit, View, or None: "No agents
     * here or in subpages"). No entry: no cap beyond the agents' own grants.
     */
    @Serializable
    @kotlinx.serialization.SerialName("agents")
    data object Agents : Subject
}

/**
 * One explicit entry of a page's access list: one per (page, subject). `level = None` is an explicit restriction.
 * [propertyAccess] null means the subject's default ([defaultPropertyAccess]); it only matters for principals without
 * workspace access (A16 "Property access per share"). [mayAddAgents]: the entry's page-level "May add agents" (accounts.md
 * 17, decided 2026-11-30; people and groups only, inherited like the entry: [mayAddAgentsOnPage]).
 */
data class AccessEntry(
    val pageId: PageId,
    val subject: Subject,
    val level: AccessLevel,
    val propertyAccess: PropertyAccess? = null,
    val mayAddAgents: Boolean = false,
)

/**
 * A grant on a type (proposed (26)): [schema] on the type's definition, and [pages] on every page with a live top-level
 * membership of the type (not inherited by those pages' subpages).
 */
data class TypeGrant(val typeId: TypeId, val subject: Subject, val schema: SchemaLevel, val pages: AccessLevel)

/** A member's role in a workspace (docs/accounts.md A9). [Commenter] is reserved. */
enum class WorkspaceRole { Admin, Editor, Commenter, Viewer }

/**
 * The workspace settings the permission core reads (docs/accounts.md A9). The other settings of A9 (`orgAccess`,
 * `joinRole`, `linkAudiences`) are the server's and are added there; they don't change page or schema levels.
 */
data class WorkspaceSettings(
    /** Editors' baseline is Full (may change page access) instead of Edit. */
    val editorsMayShare: Boolean = true,
    /** Editors may change types and properties (A16). */
    val editorsMayEditSchema: Boolean = true,
    /**
     * "Agents allowed" (move-across-workspaces.md decision 4, 2026-11-24; Admins, default on): off, no agent has any
     * access here, whatever pages, Agents rows or workspace-level grants say. A cap above every entry, enforced in
     * [agentPrincipalFacts], [resolveAgentAccess], [resolveAgentAll], [agentHas] and [authorizeAgentGrant].
     */
    val agentsAllowed: Boolean = true,
)

/** What a workspace-wide need asks for (docs/accounts.md A19). */
enum class WorkspaceCapability {
    /** Create a page at the top level of the tree (role Admin or Editor). */
    CreateTopLevel,

    /** Create types, and edit every type's definition (role Admin, or Editor with `editorsMayEditSchema`). */
    EditSchema,

    /** Create and edit saved views (role Admin or Editor). */
    EditSavedViews,
}

/** The baseline level a workspace role gives on every page (docs/accounts.md A9's capability table). */
fun roleBaseline(role: WorkspaceRole?, settings: WorkspaceSettings): AccessLevel = when (role) {
    null -> AccessLevel.None
    WorkspaceRole.Admin -> AccessLevel.Full
    WorkspaceRole.Editor -> if (settings.editorsMayShare) AccessLevel.Full else AccessLevel.Edit
    WorkspaceRole.Commenter -> AccessLevel.Comment
    WorkspaceRole.Viewer -> AccessLevel.View
}

/** Whether [role] has [capability] in a workspace with [settings] (docs/accounts.md A9). */
fun roleHas(role: WorkspaceRole?, capability: WorkspaceCapability, settings: WorkspaceSettings): Boolean = when (capability) {
    WorkspaceCapability.CreateTopLevel, WorkspaceCapability.EditSavedViews ->
        role == WorkspaceRole.Admin || role == WorkspaceRole.Editor
    WorkspaceCapability.EditSchema ->
        role == WorkspaceRole.Admin || (role == WorkspaceRole.Editor && settings.editorsMayEditSchema)
}

/** The highest level a [subject]'s candidates may reach: links and agents can't carry Full (A13, accounts.md 17). */
internal fun capFor(subject: Subject, level: AccessLevel): AccessLevel =
    if (subject.atMostEdit && level > AccessLevel.Edit) AccessLevel.Edit else level

/** True for subjects whose entries are at most [AccessLevel.Edit]: links (A13), agents and the Agents row (17). */
val Subject.atMostEdit: Boolean get() = this is Subject.Link || this is Subject.Agent || this == Subject.Agents

/**
 * True for subjects whose entries carry a [PropertyAccess] (A16, 2026-11-21): people, links, organizations and groups.
 * The members' and Agents rows are caps and agents follow their owner; a value sent for them is not stored.
 */
val Subject.carriesPropertyAccess: Boolean
    get() = this is Subject.User || this is Subject.Link || this is Subject.OrgMembers || this is Subject.Group
