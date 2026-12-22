package io.hiki.app.accounts

// Settings → Server and Settings → Members (hiki/docs/ui-settings.md): what the server says about itself (`/health`)
// and the open workspace's members (`/api/v1/w/{id}/members`, M8.4b). Additive to [AccountBackend]: every member has a
// default, so other implementations keep compiling.

/** How a server runs, from `/health` `mode` and the registry's kind. */
enum class ServerMode(val label: String) {
    /** A server with accounts (`hosted`). */
    Hosted("Hosted, with accounts"),

    /** A server without accounts (`local`), e.g. on the home network. */
    Local("Local mode, no accounts"),

    /** The desktop's built-in server ("This computer only"). */
    Embedded("Built into this app"),
}

/**
 * The server's own facts for Settings → Server: [name] (hosted mode), [version] ("0.8.0-dev"), [mode], and the server
 * image as PNG bytes ([iconPng], null: initials). [reachable] false: the server didn't answer (the rest is then what the
 * device knows).
 */
data class ServerInfo(
    val serverKey: String,
    val name: String?,
    val version: String?,
    val mode: ServerMode?,
    val iconPng: ByteArray?,
    val reachable: Boolean,
) {
    override fun equals(other: Any?): Boolean = other is ServerInfo && other.serverKey == serverKey && other.name == name &&
        other.version == version && other.mode == mode && other.reachable == reachable && other.iconPng.contentEqualsNullable(iconPng)

    override fun hashCode(): Int = listOf(serverKey, name, version, mode, reachable, iconPng?.contentHashCode()).hashCode()
}

private fun ByteArray?.contentEqualsNullable(other: ByteArray?): Boolean = if (this == null) other == null else other != null && contentEquals(other)

/** A workspace role of the members API (`commenter` is reserved, A13, and not offered). */
enum class MemberRole(val wire: String, val label: String, val description: String) {
    Admin("admin", "Admin", "Members, roles and workspace settings"),
    Editor("editor", "Editor", "Create and edit pages"),
    Viewer("viewer", "Viewer", "Read pages"),
    ;

    companion object {
        fun ofWire(wire: String): MemberRole? = entries.firstOrNull { it.wire == wire }
    }
}

/** One member of a workspace: [role] as on the wire; [isOwner] for the owner, whose role can't change (409 `ownerRole`). */
data class WorkspaceMember(
    val userId: String,
    val username: String,
    val name: String,
    val role: String,
    val isOwner: Boolean,
    /** Last activity of any of their sessions (Admins only; null otherwise). */
    val lastActiveAt: Long?,
    /** When they were added (null for the owner and for unknown): "Editor since 3 October". */
    val addedAt: Long? = null,
    /**
     * The organization they are an implicit Admin through ("Admin via Ontic", A30; M8.6): an Owner or Admin of the
     * organization that owns the workspace. Their role can't be changed here (409 `orgAdminRole`). Null otherwise.
     */
    val viaOrganization: String? = null,
    /**
     * True for a guest of the organization added to this organization workspace with [role] (2026-11-17: someone
     * outside the organization joins its workspaces as a guest); tagged "Guest".
     */
    val isOrganizationGuest: Boolean = false,
)

/** A guest: page grants without membership (Admins only); [pagesVisible] and [pagesEditable] count what they reach. */
data class WorkspaceGuest(val userId: String, val username: String, val name: String, val pagesVisible: Int, val pagesEditable: Int)

/**
 * The members of a workspace, its guests (Admins only), and whether the signed-in user may change them (Admins).
 * Organization workspaces (2026-11-17): [organizationName]; someone outside the organization joins as a guest
 * (making them a member is the organization's People → Make member, 2026-12-01); [guestsAllowed] false when the
 * organization's "Allow guests" is off.
 */
data class WorkspaceMembers(
    val members: List<WorkspaceMember>,
    val canAdminister: Boolean,
    val guests: List<WorkspaceGuest> = emptyList(),
    val organizationName: String? = null,
    val guestsAllowed: Boolean = true,
)

