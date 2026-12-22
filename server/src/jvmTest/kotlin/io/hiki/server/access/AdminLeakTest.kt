package io.hiki.server.access

import io.hiki.server.AdminPanelKey
import io.hiki.server.accounts.Actor
import io.hiki.server.admin.Area
import io.hiki.server.admin.backups.BackupKind
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * **A30: the admin account never sees page titles or text**, here as a leak test over two workspaces full of canaries
 * ([HostedCanaryFixture]): the first admin (the server admin, the admin account's sections since M9.7) walks every page
 * of its sections, every dialog and every account's page, and no canary of A or B appears, although the panel lists both
 * workspaces by name, id and size. The Owners' and Admins' pages (titles of share links, Who has access) are 404 for it
 * (ui-admin-merged.md: one admin area, the account decides the sections). (Its own workspace's pages it reads in the
 * app, not here.)
 */
class AdminLeakTest {
    @Test
    fun theAdminPanelShowsMetadataButNoContent() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val panel = fixture.builder.application.attributes[AdminPanelKey]
        val backup = panel.backups.backUp(BackupKind.Manual, Actor.System)
        val users = listOf(fixture.adminId, fixture.felixId, fixture.mariaId, fixture.ginaId)
        val paths = buildList {
            add("/admin")
            for (area in Area.entries) add(area.path)
            for (userId in users) {
                add("/admin/users/${userId.value}")
                add("/admin/users/${userId.value}?dialog=revoke-agent-keys")
                add("${Area.Owners.path}?dialog=make-owner&user=${userId.value}")
                add("${Area.Owners.path}?dialog=remove-owner&user=${userId.value}")
            }
            for (dialog in listOf("restore", "download", "delete-backup")) add("${Area.Backups.path}?dialog=$dialog&backup=${backup.id}")
            add("${Area.Users.path}?dialog=invite")
            add("${Area.Owners.path}?dialog=make-owner")
            add("${Area.Security.path}?dialog=revoke-all-agents")
        }
        val problems = ArrayList<String>()
        for (path in paths) {
            val response = fixture.adminAccount.get(path)
            if (response.status != HttpStatusCode.OK) problems += "$path → ${response.status}"
            // The audit log (and the server log's audit lines) names the page of a page-access change by id (2026-11-17:
            // ids, never titles): the fixture's
            // share with Gina in A, a shared workspace of the organization since M9.2.
            val auditedPage = fixture.canaryWorkspace.shared.value
            val leaks = fixture.leaks(fixture.adminAccount.lastBody, { false }, mayHaveWorkspaceB = false)
                .filterNot { (path.startsWith(Area.Audit.path) || path.startsWith(Area.Logs.path)) && it.startsWith(auditedPage) }
            if (leaks.isNotEmpty()) problems += "$path shows content: $leaks"
        }
        // The workspaces are listed (metadata is what the panel is for).
        fixture.adminAccount.get(Area.Storage.path)
        assertTrue(fixture.workspaceA in fixture.adminAccount.lastBody && fixture.workspaceB in fixture.adminAccount.lastBody)
        // The Owners' and Admins' pages aren't the admin account's: 404, whatever the query.
        for (path in listOf("/admin/people", "/admin/links", "/admin/access?user=${fixture.ginaId.value}", "/admin/agents", "/admin/workspaces", "/admin/groups", "/admin/settings")) {
            assertEquals(HttpStatusCode.NotFound, fixture.adminAccount.get(path).status, path)
        }
        // Felix, owner of B but no server admin, gets nothing.
        for (path in paths.take(5)) assertEquals(HttpStatusCode.NotFound, fixture.felix.get(path).status, path)
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }
}
