package io.hiki.server.accounts

import io.hiki.core.access.OrgId
import io.hiki.core.access.OrgRole
import io.hiki.server.ServerSecurity
import io.ktor.server.application.ApplicationCall

/**
 * **Who is looking at `/admin`** (M9.7, accounts.md item 19, ui-admin-merged.md "Common rules": two kinds of viewer,
 * never both). The admin pages ask [AdminViewers.of] once per request and show the sections of that kind; there is no
 * scope switcher.
 */
sealed interface AdminViewer {
    /** The browser session behind the viewer, or null for [Nobody] without one. */
    val session: AuthenticatedSession?

    /**
     * **The admin account** (from its `/admin`-scoped cookie): the server's sections (accounts, Owners, sign-up,
     * sessions, backups, storage, security, audit, logs, about). Never content.
     */
    data class AdminAccount(override val session: AuthenticatedSession) : AdminViewer

    /**
     * A person's account that still holds the server role from before M9.7 (no admin account exists yet). It sees the
     * server's sections as before, with the warning that the server has no admin account; its first visit to `/admin`
     * goes to the transition card ([AdminTransition.PATH]) unless it chose "Not now". [organizationRole] is its role in
     * the server's organization (normally Owner), or null.
     */
    data class TransitionalServerAdmin(override val session: AuthenticatedSession, val organizationRole: OrgRole?) : AdminViewer

    /** An Owner or Admin of the server's organization with their own account: the organization's sections. */
    data class OrganizationAdministrator(override val session: AuthenticatedSession, val orgId: OrgId, val role: OrgRole) : AdminViewer {
        val isOwner: Boolean get() = role == OrgRole.Owner
    }

    /**
     * Anyone else: signed out ([session] null: the sign-in card), or a Member, guest or blocked person (the generic
     * "nothing here" card).
     */
    data class Nobody(override val session: AuthenticatedSession?) : AdminViewer
}

/** Resolves the [AdminViewer] of a request to the admin area (M9.7). */
object AdminViewers {
    /**
     * The viewer of [call]: the admin account's cookie first (only read under `/admin`), else a person's session. A
     * person blocked from the organization is [AdminViewer.Nobody].
     */
    suspend fun of(call: ApplicationCall, security: ServerSecurity): AdminViewer {
        val accounts = security.accounts ?: return AdminViewer.Nobody(null)
        security.adminSession(call)?.let { return AdminViewer.AdminAccount(it) }
        val person = security.personSession(call) ?: return AdminViewer.Nobody(null)
        return of(accounts, person)
    }

    /** The viewer for an already known [session] (the admin account's or a person's). */
    suspend fun of(accounts: Accounts, session: AuthenticatedSession): AdminViewer {
        if (session.user.isAdminAccount) return AdminViewer.AdminAccount(session)
        val role = organizationRoleOf(accounts, session)
        if (session.user.isTransitionalServerAdmin) return AdminViewer.TransitionalServerAdmin(session, role?.second)
        if (role != null && role.second.administers) return AdminViewer.OrganizationAdministrator(session, role.first, role.second)
        return AdminViewer.Nobody(session)
    }

    /** True if [viewer] runs the server: the admin account, or (transitionally) a person holding the server role. */
    fun isServerAdministrator(viewer: AdminViewer): Boolean =
        viewer is AdminViewer.AdminAccount || viewer is AdminViewer.TransitionalServerAdmin

    private suspend fun organizationRoleOf(accounts: Accounts, session: AuthenticatedSession): Pair<OrgId, OrgRole>? {
        val roster = accounts.organizations.ensureLoaded()
        val orgId = roster.serverOrganizationId ?: return null
        val role = roster.roleOf(orgId, session.userId) ?: return null
        if (accounts.groups.ensureLoaded().isOrgBlocked(orgId, session.userId)) return null
        return orgId to role
    }
}
