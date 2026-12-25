package io.hiki.server.access

import io.hiki.core.accounts.LinkAudiences
import io.hiki.core.accounts.LinkTargetRef
import io.hiki.core.checks.CheckActions
import io.hiki.core.checks.CheckFacts
import io.hiki.core.checks.CheckNames
import io.hiki.core.checks.ChecksApi
import io.hiki.core.model.BlockId
import io.hiki.core.model.PageId
import io.hiki.core.reminders.DateLink
import io.hiki.core.reminders.RemindersApi
import io.hiki.core.reminders.RemindersResponse
import io.hiki.core.sync.SocketAccessStatus
import io.hiki.core.sync.SyncApi
import io.hiki.server.DEBUG_ACCESS_PATH
import io.hiki.server.TestDevice
import io.hiki.server.accounts.Actor
import io.hiki.server.accounts.Browser
import io.hiki.server.accounts.browser
import io.hiki.server.createBlock
import io.hiki.server.createPage
import io.ktor.client.request.forms.FormDataContent
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * **A member of workspace A receives nothing of workspace B, and the reverse**, through any route, socket message or
 * error (A35 suites 1 and 2, extended to workspaces in M8.4b). Two workspaces full of canaries ([HostedCanaryFixture]).
 */
class WorkspaceIsolationLeakTest {
    /** How a route is judged when called with another workspace's ids. */
    private enum class Category {
        /** `/api/v1/w/{workspaceId}/…`: 404 for anyone not listed for the workspace, 401 without a session. */
        Workspace,

        /** `/api/v1/workspaces`: the caller's own list. */
        WorkspaceList,

        /** Hosted mode's absent single-workspace sync paths and the removed ones: 404 / 426, never data. */
        Legacy,

        /** The debug access API: 404 in hosted mode for everyone. */
        Debug,

        /** Identity, account and served pages (M8.4a): about the caller's own account and session, never workspace data. */
        Identity,

        /** `WS /api/v1/sync`: tested by the socket tests below. */
        Socket,

        /**
         * The server admin panel (M8.8, A31): server admins only (they see every workspace's name and id by design, A30,
         * but never page titles or text: `AdminLeakTest`); everyone else 404, a signed-out GET the sign-in page.
         */
        Admin,

        /**
         * M8.6: an organization's API (`/api/v1/orgs/{orgId}/…`; its admin pages are in [Admin] since M9.7): 404 for
         * anyone who isn't in the organization (Felix here), 401 / the sign-in page signed out. Template bundles
         * (`/api/v1/templates/{shareId}`): 404 unless in the share's audience. `OrganizationLeakTest` has the canaries.
         */
        Organization,

        /**
         * M8.5: the link gate (`/s/…`), link sessions and kept links. A token or link id that isn't the caller's reads
         * exactly like an unknown one (the generic 404 page, or 401 for the JSON routes without a link session);
         * `LinkLeakTest` has the canaries for real link holders.
         */
        Link,

        /**
         * M9.5: the MCP endpoint (`/mcp`). An agent key is its only credential: a user session or no credential is 401
         * for POST; GET and DELETE are 405 for everyone. `McpLeakTest` has the canaries for agents.
         */
        Mcp,

        /**
         * Moves across workspaces, the routes outside `/w/{id}` (move-api.md): the workspace dropdown, the undo and link
         * forwarding. 401 signed out; with another workspace's ids or someone else's move: 404, hidden and missing alike.
         * `MoveLeakTest` has the canaries.
         */
        Move,

        /**
         * Publishing outside `/w/{id}` (docs/publish.md §2.3, §3). The published sites (`/p/…`, `/robots.txt`, the
         * reader's stylesheet and math font) are anonymous by design: they serve only stored files of live publications
         * (public by construction) and constants, never open a workspace and answer everyone alike; with no such site
         * here, 404. The slug check and the math check answer signed-in users only, about a public address's
         * availability and which formulas a site can render: no workspace in the path or the answer.
         */
        Published,
    }

    /**
     * Every route this server has, by method and path template, with its category. **A new route fails
     * [everyRouteIsListed] until it is added here** (A35 suite 1: "a new route without a test fails the suite").
     */
    private val knownRoutes: Map<String, Category> = buildMap {
        for (route in listOf(
            "GET /api/v1/health",
            // docs/update-flow.md §4.4: the public app files from the data directory's downloads/, no data.
            "GET /download/android", "GET /download/desktop-linux",
            "GET /", "GET /login", "POST /login", "GET /login/2fa", "POST /login/2fa", "POST /logout", "GET /reauth", "POST /reauth",
            "GET /login/app", "POST /login/app/confirm",
            "GET /setup/{token}", "POST /setup/{token}", "GET /setup/server", "POST /setup/server",
            "GET /invite/{token}", "POST /invite/{token}", "GET /signup", "POST /signup", "GET /reset/{token}", "POST /reset/{token}",
            "GET /account", "GET /account/password", "POST /account/password", "GET /account/2fa", "POST /account/2fa",
            "POST /account/2fa/disable", "POST /account/recovery-codes", "GET /account/sessions", "POST /account/sessions/{id}/revoke",
            "POST /account/sessions/revoke-others", "GET /account/delete", "POST /account/delete",
            "POST /api/v1/auth/app/token", "POST /api/v1/session/rotate", "POST /api/v1/session/logout", "GET /api/v1/session",
            "GET /api/v1/me", "GET /api/v1/sessions", "DELETE /api/v1/sessions/{id}", "POST /api/v1/sessions/revoke-others",
            // The real served pages: their static files, the server-wide image (not a workspace's), and the result pages.
            "GET /_hiki/{file}", "GET /_hiki/fonts/{file}", "GET /server-icon", "POST /admin/server-icon", "DELETE /admin/server-icon",
            "GET /login/app/done", "GET /app-callback", "GET /setup/done", "GET /welcome",
            // M9.7: the admin account's served pages (sign-in, transition, setup step 2, its 2FA); no workspace data.
            "GET /admin/login", "POST /admin/login", "POST /admin/logout", "GET /admin/account/no-workspaces",
            "GET /admin/account/transition", "POST /admin/account/transition", "POST /admin/account/transition/later",
            "GET /admin/account/ready", "GET /admin/account/2fa", "POST /admin/account/2fa", "GET /admin/account/reauth",
            "POST /admin/account/reauth", "GET /admin/account/owner", "POST /admin/account/owner",
            // M8.7 GR-M6: the caller's own hidden and seen state (another workspace's ids: 404, never its data).
            "GET /api/v1/me/hidden", "PUT /api/v1/me/hidden/workspaces/{workspaceId}", "DELETE /api/v1/me/hidden/workspaces/{workspaceId}",
            "PUT /api/v1/me/hidden/pages/{workspaceId}/{pageId}", "DELETE /api/v1/me/hidden/pages/{workspaceId}/{pageId}",
            "POST /api/v1/me/seen/workspaces/{workspaceId}", "POST /api/v1/me/seen/pages/{workspaceId}/{pageId}",
            // Account preferences (ui-settings.md §8.2): the caller's own allowlisted keys, never a workspace's
            // (PreferencesLeakTest: other users, agents, link sessions and guests).
            "GET /api/v1/me/preferences", "PATCH /api/v1/me/preferences",
            // The caller's own words, rules and languages of the spell checker (§8.2a; AccountSpellingTest).
            "GET /api/v1/me/spelling", "PATCH /api/v1/me/spelling",
            // M9.4: the caller's own agents and keys (someone else's agent: 404), and an agent key's own access.
            "GET /api/v1/account/agents", "POST /api/v1/account/agents", "PATCH /api/v1/account/agents/{agentId}",
            "DELETE /api/v1/account/agents/{agentId}", "GET /api/v1/account/agents/{agentId}/keys", "POST /api/v1/account/agents/{agentId}/keys",
            "DELETE /api/v1/account/agents/{agentId}/keys/{keyId}", "GET /api/v1/account/agents/{agentId}/access", "GET /api/v1/agent/access",
            // M9.8: the agent's OAuth connections (someone else's agent: 404), and the OAuth authorization server (the
            // discovery documents, the consent page and its post, the token, registration and revocation endpoints):
            // accounts, clients and tokens only, never workspace data (OAuthFlowTest, OAuthClientsTest).
            "GET /api/v1/account/agents/{agentId}/connections", "DELETE /api/v1/account/agents/{agentId}/connections/{connectionId}",
            "GET /.well-known/oauth-protected-resource/mcp", "GET /.well-known/oauth-protected-resource", "GET /.well-known/oauth-authorization-server",
            "GET /oauth/authorize", "POST /oauth/authorize", "POST /oauth/token", "POST /oauth/register", "POST /oauth/revoke",
            // A26: the caller's own workspaces where they may create types (names only).
            "GET /api/v1/templates/targets",
            // docs/links.md §3: a web site's favicon for a signed-in user (no workspace in the path or the answer; link
            // holders and agents are refused by their allowlists, anyone else 401/404). Account-level, like the identity routes.
            "GET /api/v1/favicon",
            // notifications-api.md §8: the caller's own Inbox, follows and thread mutes (items only of pages their gate in
            // the item's workspace admits: DeviceGate.inboxDelta; InboxServerTest), and their own agent's "May read my inbox".
            "GET /api/v1/me/inbox", "GET /api/v1/me/inbox/query", "POST /api/v1/me/inbox/read", "POST /api/v1/me/inbox/read-all",
            "POST /api/v1/me/inbox/unread", "POST /api/v1/me/inbox/archive", "POST /api/v1/me/inbox/unarchive",
            "POST /api/v1/me/follows", "POST /api/v1/me/thread-mutes", "PUT /api/v1/account/agents/{agentId}/inbox-access",
            // guest-accounts.md §10.1: guest invites (the share's workspace: 404 unless listed for the inviter) and a
            // guest account deleting itself (members: 409).
            "POST /api/v1/guest-invites", "DELETE /api/v1/guest-invites/{id}", "DELETE /api/v1/account",
            // docs/scheduler.md §2.6, §4.3: the caller's own reminders (only on pages they can View now, through
            // DeviceGate.reminders; anyone else's id or a lost page: 404) and an action on a check finding (its creator
            // while they may still manage the link, or the organization's Owners and Admins; else 404).
            // remindersAndCheckFindingsAnswerOnlyForPagesTheCallerSeesNow has the canaries.
            "GET /api/v1/me/reminders", "POST /api/v1/me/reminders/snooze", "POST /api/v1/me/reminders/done",
            "POST /api/v1/me/reminders/undone", "POST /api/v1/me/reminders/value", "POST /api/v1/me/checks/action",
        )) put(route, Category.Identity)
        put("GET ${SyncApi.WORKSPACES_PATH}", Category.WorkspaceList)
        put("POST ${SyncApi.WORKSPACES_PATH}", Category.WorkspaceList)
        for (route in listOf(
            "POST /operations", "GET /feed", "GET /sync/health", "GET /members", "POST /members", "PATCH /members/{userId}",
            "DELETE /members/{userId}", "PUT /pages/{pageId}/access/{userId}", "DELETE /pages/{pageId}/access/{userId}", "GET /people", "GET /names",
            "GET ", "PATCH ", "GET /icon", "PUT /icon", "DELETE /icon",
            // M8.6
            "PATCH /settings", "POST /leave", "GET /types/{typeId}/grants", "PUT /types/{typeId}/grants", "GET /templates",
            "POST /templates", "DELETE /templates/{shareId}", "POST /join",
            // M8.5: the share dialog, View as, share links.
            "GET /pages/{pageId}/share", "GET /pages/{pageId}/access/explain", "POST /access/preview-commands", "POST /access/commands",
            "GET /access/preview", "GET /types/{typeId}/share", "GET /links", "POST /links", "PATCH /links/{linkId}",
            "POST /links/{linkId}/reset", "DELETE /links/{linkId}", "POST /links/{linkId}/restore", "GET /links/{linkId}/address",
            // ui-share.md §7: the workspace links overview (its Admins all, others their own).
            "GET /links/overview",
            // M8.7: groups, a group's workspace role, the member page, blocks (accounts.md §7a).
            "GET /groups", "POST /groups", "PUT /members/groups/{groupId}", "DELETE /members/groups/{groupId}", "GET /members/{userId}",
            "GET /blocks", "GET /blocks/{userId}/preview", "PUT /blocks/{userId}", "DELETE /blocks/{userId}",
            // M8.7 GR-M5: the workspace's invite links (its Admins).
            "GET /invite-links", "POST /invite-links",
            // M8.10: usage and quota, for those who see all of the workspace (its Admins, server admins).
            "GET /storage",
            // Images in pages (docs/images.md §6): a page of the workspace names the file; PageFilesTest has the access cases.
            "PUT /files/{fileId}", "GET /files/{fileId}", "GET /files/{fileId}/info", "PUT /files/{fileId}/pending", "PUT /files/{fileId}/variants/{width}",
            // Files of any type (docs/files.md §6): only files the caller may see, others 404; FilesTest has the rights.
            "GET /files", "POST /files/names", "POST /files/{fileId}/rename", "POST /files/{fileId}/keep", "DELETE /files/{fileId}",
            // Iterations (docs/iterations.md §15): a page the caller can view in this workspace; IterationSyncTest, McpIterationsTest.
            "GET /pages/{pageId}/iterations", "GET /pages/{pageId}/iterations/{iterationId}", "GET /pages/{pageId}/iterations/{iterationId}/diff",
            // M8.7 follow-ups for Members & Groups: previews, a group or a guest removed from this workspace.
            "GET /members/groups/{groupId}/preview", "GET /members/{userId}/preview", "DELETE /groups/{groupId}", "DELETE /guests/{userId}",
            // M9.2, M9.3: one Add and its Undo (with previews), the "May add agents" switches and permission, Who has access.
            "POST /members/add", "POST /members/set", "POST /members/add/preview", "POST /members/set/preview",
            "PUT /members/{userId}/may-add-agents", "PUT /members/groups/{groupId}/may-add-agents", "GET /agents/permission",
            "GET /access/holders", "GET /access/holders/users/{userId}/pages", "GET /access/holders/groups/{groupId}/pages",
            // M9.4: a workspace-level agent grant, a member's agents.
            "PUT /agents/{agentId}/workspace-grant", "GET /members/{userId}/agents",
            // A26: the type share dialog's Add to workspace (the source's Admins; TemplateLinkTest).
            "POST /types/{typeId}/template/import",
            // Moves across workspaces (move-api.md; MoveLeakTest has the canaries): the destination list, preview and
            // commit (the source must be listed for the caller before any body is read), "Agents allowed".
            "GET /moves/destinations", "POST /moves/preview", "POST /moves", "GET /settings/agents", "PUT /settings/agents",
            // docs/publish.md §2: a page's publish state, publishing, the workspace switch, a site's versions (PublishApiTest).
            "GET /publish", "POST /publish", "PUT /publish/settings", "GET /publish/sites/{publicationId}/versions/{versionId}/model",
            "DELETE /publish/sites/{publicationId}/versions/{versionId}", "POST /publish/sites/{publicationId}/versions/{versionId}/restore",
            "PATCH /publish/sites/{publicationId}", "POST /publish/sites/{publicationId}/live", "POST /publish/sites/{publicationId}/unpublish",
            // docs/publish.md §11: the path check, moving a site, a page's address (PublishAddressesTest).
            "GET /publish/path-check", "PUT /publish/sites/{publicationId}/address", "PUT /publish/sites/{publicationId}/pages/{pageId}/address",
        )) {
            val (method, suffix) = route.split(' ', limit = 2)
            put("$method ${SyncApi.WORKSPACE_PREFIX}/{workspaceId}$suffix", Category.Workspace)
        }
        for (route in listOf("POST ${SyncApi.OPERATIONS_PATH}", "GET ${SyncApi.OPERATIONS_PATH}", "GET ${SyncApi.FEED_PATH}", "GET ${SyncApi.REMOVED_SNAPSHOT_PATH}")) {
            put(route, Category.Legacy)
        }
        for (route in listOf("GET /api/v1/move-targets", "POST /api/v1/moves/{moveId}/undo", "GET /api/v1/pages/{pageId}/location")) put(route, Category.Move)
        for (route in listOf(
            "GET /robots.txt", "GET /p/{...}", "GET /_hiki/site/hiki-site.{file}", "GET /_hiki/site/fonts/latinmodern-math.{file}",
            "GET /api/v1/publish/slug", "POST /api/v1/publish/math-check",
        )) put(route, Category.Published)
        put("GET $DEBUG_ACCESS_PATH", Category.Debug)
        put("POST $DEBUG_ACCESS_PATH", Category.Debug)
        put("GET ${SyncApi.SYNC_SOCKET_PATH}", Category.Socket)
        for (method in listOf("POST", "GET", "DELETE")) put("$method ${io.hiki.server.AgentRoutes.MCP_PATH}", Category.Mcp)
        for (route in listOf(
            "GET /s/{token}", "POST /s/{token}/unlock", "GET /s/l/{...}", "GET /api/v1/link-session", "PATCH /api/v1/link-session",
            "GET /api/v1/shared-with-me", "DELETE /api/v1/links/{linkId}/keep",
            // M8.7 GR-M5: the join page of invite links (an unknown token: the generic 404).
            "GET /join/{token}", "POST /join/{token}", "GET /join/{token}/signup", "POST /join/{token}/signup",
        )) put(route, Category.Link)
        for (route in listOf(
            "GET /admin", "GET /admin/{area}", "GET /admin/users/{id}", "GET /admin/assets/{file}",
            "POST /admin/settings", "POST /admin/reauth", "POST /admin/users", "POST /admin/users/{id}/name",
            "POST /admin/users/{id}/disable", "POST /admin/users/{id}/enable", "POST /admin/users/{id}/delete", "POST /admin/users/{id}/reset-link",
            "POST /admin/users/{id}/reset-2fa", "POST /admin/users/{id}/sessions/revoke", "POST /admin/sessions/{id}/revoke", "POST /admin/invites", "POST /admin/account-invites",
            "POST /admin/invites/{id}/revoke", "POST /admin/signups/{id}/approve", "POST /admin/signups/{id}/reject", "POST /admin/backups",
            "POST /admin/workspaces/{workspaceId}/backup", "POST /admin/workspaces/{workspaceId}/quota", "POST /admin/backups/{id}/download", "POST /admin/backups/{id}/restore", "POST /admin/backups/{id}/delete",
            "POST /admin/backups/upload", "POST /admin/server/name", "POST /admin/server/image", "POST /admin/server/image/remove",
            // M9.7 (ui-admin-merged.md): one admin area. The paths below are the organization's Owners' and Admins' (before,
            // `/admin/o/{orgId}/…`, which now redirects for them), the admin account's or both; everyone else gets 404.
            "POST /admin/owners", "POST /admin/owners/{userId}/remove", "POST /admin/users/{id}/agent-keys/revoke", "POST /admin/agent-keys/revoke-all",
            "GET /admin/o/{orgId}", "GET /admin/o/{orgId}/{...}", "POST /admin/members/{userId}/role",
            "POST /admin/members/{userId}/remove", "POST /admin/guests/{userId}/remove", "POST /admin/workspaces",
            "POST /admin/workspaces/{workspaceId}/access", "POST /admin/workspaces/{workspaceId}/rename",
            "POST /admin/workspaces/{workspaceId}/trash", "POST /admin/workspaces/{workspaceId}/restore",
            "POST /admin/links/{linkId}/revoke", "POST /admin/links/{linkId}/restore", "POST /admin/links/revoke-public",
            "POST /admin/agents/{agentId}/revoke", "POST /admin/agents/people/{userId}/revoke", "POST /admin/notices/moved/dismiss",
            "GET /admin/groups/{groupId}", "GET /admin/invite-links/{linkId}", "POST /admin/groups",
            "POST /admin/groups/{groupId}/members", "POST /admin/groups/{groupId}/managers",
            "POST /admin/groups/{groupId}/members/{userId}/remove", "POST /admin/groups/{groupId}/managers/{userId}/remove",
            "POST /admin/groups/{groupId}/rename", "POST /admin/groups/{groupId}/delete", "POST /admin/groups/{groupId}/promote",
            "POST /admin/invite-links", "POST /admin/invite-links/{linkId}/limits", "POST /admin/invite-links/{linkId}/reset",
            "POST /admin/invite-links/{linkId}/revoke", "POST /admin/invite-links/{linkId}/restore",
            "POST /admin/invite-links/{linkId}/joined/{userId}/remove", "POST /admin/blocks/{userId}",
            "POST /admin/blocks/{userId}/unblock", "POST /admin/workspaces/{workspaceId}/blocks/{userId}/unblock",
            // guest-accounts.md §7, §9: remove-after, deleting expired guests (the admin account), Make member (Owners, Admins).
            "POST /admin/users/{id}/remove-after", "POST /admin/guests/delete-expired", "POST /admin/guests/{userId}/make-member",
            // docs/scheduler.md §4.3: Organization › Checks (its Owners and Admins: findings of the organization's and
            // personal workspaces' links, as Share links) and the admin account's Scheduled jobs (Run now, system jobs only).
            "POST /admin/checks/action", "POST /admin/checks/run", "POST /admin/checks/settings", "POST /admin/jobs/run",
            // docs/publish.md §11.3–§11.4: Publishing › Addresses (the admin account: add, check, remove) and the
            // organization's grant pages (its Owners and Admins; PublishAddressesTest).
            "POST /admin/addresses", "POST /admin/addresses/{id}/check", "POST /admin/addresses/{id}/remove",
            // The app's "Manage addresses": a redirect by viewer (Settings › Addresses, Switch account, sign-in), no content.
            "GET /admin/publishing/addresses",
            "GET /admin/publishing/addresses/{addressId}", "POST /admin/publishing/addresses/{addressId}/grant",
            "POST /admin/publishing/addresses/{addressId}/withdraw",
        )) put(route, Category.Admin)
        for (route in listOf(
            "GET /api/v1/orgs", "GET /api/v1/orgs/{orgId}", "PATCH /api/v1/orgs/{orgId}",
            "GET /api/v1/orgs/{orgId}/members", "POST /api/v1/orgs/{orgId}/members", "PATCH /api/v1/orgs/{orgId}/members/{userId}",
            "DELETE /api/v1/orgs/{orgId}/members/{userId}", "GET /api/v1/orgs/{orgId}/guests", "DELETE /api/v1/orgs/{orgId}/guests/{userId}",
            "POST /api/v1/orgs/{orgId}/guests/{userId}/make-member",
            // docs/publish.md §11.4: custom addresses and their grants (Owners and Admins; PublishAddressesTest).
            "GET /api/v1/orgs/{orgId}/publish/addresses", "PUT /api/v1/orgs/{orgId}/publish/addresses/{addressId}/grant",
            "DELETE /api/v1/orgs/{orgId}/publish/addresses/{addressId}/grant",
            "GET /api/v1/orgs/{orgId}/workspaces", "GET /api/v1/templates/{shareId}",
            // A26: a template link's preview and import (404 unless the caller holds the link; TemplateLinkTest).
            "GET /api/v1/templates/{linkId}/preview", "POST /api/v1/templates/{linkId}/import",
            // M9.7: Owners make and remove Owners; the agents overview and key revocation (Owners and Admins).
            "POST /api/v1/orgs/{orgId}/owners/{userId}", "DELETE /api/v1/orgs/{orgId}/owners/{userId}", "GET /api/v1/orgs/{orgId}/agents",
            "POST /api/v1/orgs/{orgId}/agents/{agentId}/revoke-keys", "POST /api/v1/orgs/{orgId}/members/{userId}/revoke-agent-keys",
            // M8.7: organization groups and blocks, and a group's own routes (404 for anyone outside its scope).
            "GET /api/v1/orgs/{orgId}/groups", "POST /api/v1/orgs/{orgId}/groups", "GET /api/v1/orgs/{orgId}/blocks",
            "GET /api/v1/orgs/{orgId}/blocks/{userId}/preview", "PUT /api/v1/orgs/{orgId}/blocks/{userId}", "DELETE /api/v1/orgs/{orgId}/blocks/{userId}",
            "GET /api/v1/groups/{groupId}", "PATCH /api/v1/groups/{groupId}", "DELETE /api/v1/groups/{groupId}",
            "POST /api/v1/groups/{groupId}/members", "DELETE /api/v1/groups/{groupId}/members/{userId}",
            "POST /api/v1/groups/{groupId}/managers", "DELETE /api/v1/groups/{groupId}/managers/{userId}",
            "GET /api/v1/groups/{groupId}/access", "POST /api/v1/groups/{groupId}/promote", "GET /api/v1/groups/{groupId}/preview",
            // M8.7 GR-M5: organization invite links and a link's own routes (404 for anyone who doesn't administer its scope).
            "GET /api/v1/orgs/{orgId}/invite-links", "POST /api/v1/orgs/{orgId}/invite-links",
            "GET /api/v1/invite-links/{linkId}", "PATCH /api/v1/invite-links/{linkId}", "DELETE /api/v1/invite-links/{linkId}",
            "POST /api/v1/invite-links/{linkId}/reset", "POST /api/v1/invite-links/{linkId}/restore", "GET /api/v1/invite-links/{linkId}/address",
            "DELETE /api/v1/invite-links/{linkId}/joined/{userId}",
        )) put(route, Category.Organization)
    }

    @Test
    fun everyRouteIsListed() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val routes = routesOf(fixture.builder.application)
        val unknown = routes.filter { it !in knownRoutes }
        assertTrue(unknown.isEmpty(), "routes without an isolation category (add them to knownRoutes with a test): $unknown")
        val stale = knownRoutes.keys - routes.toSet()
        assertTrue(stale.isEmpty(), "listed routes the server doesn't have (the enumeration must see every route): $stale")
    }

    /**
     * Suite 1: every route is called by a principal of the other side with the first side's ids (workspace, pages, users,
     * sessions): 404 or 401, never the other workspace's data, ids or canaries. Felix (owner of B) on A, the admin
     * (owner of A) on B, Gina (a guest of A) on A's hidden pages, and an anonymous client.
     */
    @Test
    fun everyRouteCalledWithTheOtherWorkspacesIdsAnswersWithoutItsData() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        // Felix stands for someone outside the organization (item 14: an account that isn't a member is a guest).
        fixture.makeGuest(fixture.felixId)
        assertTrue(fixture.workspaceA !in fixture.felix.workspaceIds() && fixture.workspaceB !in fixture.admin.workspaceIds())
        // Both workspaces have an icon, so the icon routes have something to leak: A's goes to A's guest Gina too (the
        // user, 2026-11-17), B's to no one outside B.
        val iconHashes = HashMap<String, String>()
        for ((owner, workspaceId) in listOf(fixture.admin to fixture.workspaceA, fixture.felix to fixture.workspaceB)) {
            val uploaded = owner.request(HttpMethod.Put, SyncApi.workspaceIconPath(workspaceId)) {
                contentType(ContentType.Image.PNG)
                setBody(testIconUpload(if (workspaceId == fixture.workspaceA) 0x336699 else 0x996633))
            }
            assertEquals(HttpStatusCode.OK, uploaded.status, owner.lastBody)
            iconHashes[workspaceId] = Json.parseToJsonElement(owner.lastBody).jsonObject["icon"]!!.jsonObject["hash"]!!.jsonPrimitive.content
        }
        // Signing out ends the caller's own session: those routes run last.
        val endsOwnSession = setOf("POST /logout", "POST /api/v1/session/logout")
        val routes = routesOf(fixture.builder.application).filter { knownRoutes[it] != Category.Socket }.sortedBy { it in endsOwnSession }
        val adminSession = fixture.admin.sessionId()
        val felixSession = fixture.felix.sessionId()
        val anonymous = browser("192.0.2.98")

        class Attempt(val caller: Browser, val name: String, val workspaceId: String, val pageId: PageId, val userId: String, val sessionId: String, val mayHaveA: (io.hiki.core.sync.FeedScope) -> Boolean, val mayHaveB: Boolean, val otherWorkspaceId: String)
        val ginaOracle = fixture.oracleFor(fixture.ginaId)
        val attempts = listOf(
            Attempt(fixture.felix, "felix on A", fixture.workspaceA, fixture.canaryWorkspace.hidden, fixture.adminId.value, adminSession, { false }, true, fixture.workspaceA),
            Attempt(fixture.admin, "admin on B", fixture.workspaceB, fixture.workspaceBPage, fixture.felixId.value, felixSession, { true }, false, fixture.workspaceB),
            Attempt(anonymous, "anonymous on A", fixture.workspaceA, fixture.canaryWorkspace.shared, fixture.adminId.value, adminSession, { false }, false, fixture.workspaceA),
        )
        val problems = ArrayList<String>()
        for (attempt in attempts) {
            for (route in routes) {
                val category = knownRoutes.getValue(route)
                val (method, template) = route.split(' ', limit = 2)
                val path = template
                    .replace("{workspaceId}", attempt.workspaceId)
                    .replace("{pageId}", attempt.pageId.value)
                    .replace("{userId}", attempt.userId).replace("{fileId}", "0123456789abcdef0123456789abcdef").replace("{width}", "320")
                    .replace("{publicationId}", PUBLICATION_ID).replace("{versionId}", VERSION_ID)
                    .replace("{id}", attempt.sessionId)
                    .replace("{token}", "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA")
                    .replace("{orgId}", fixture.orgId).replace("{area}", "members").replace("{groupId}", fixture.orgGroupId)
                    .replace("{typeId}", fixture.canaryWorkspace.shared.value).replace("{iterationId}", "0190f0f0-0000-7000-8000-00000000beef").replace("{shareId}", "0190f0f0-0000-7000-8000-00000000cafe")
                val response = attempt.caller.call(HttpMethod.parse(method), path)
                val body = attempt.caller.lastBody
                val leaks = fixture.leaks(body, attempt.mayHaveA, mayHaveWorkspaceB = attempt.mayHaveB)
                if (leaks.isNotEmpty()) problems += "${attempt.name} $route → canaries $leaks"
                if (attempt.otherWorkspaceId in body) problems += "${attempt.name} $route → the other workspace's id in: ${body.take(300)}"
                if (iconHashes.getValue(attempt.otherWorkspaceId) in body) problems += "${attempt.name} $route → the other workspace's icon hash in: ${body.take(300)}"
                val expected = when (category) {
                    Category.Workspace -> if (attempt.caller === anonymous) setOf(HttpStatusCode.Unauthorized) else setOf(HttpStatusCode.NotFound)
                    Category.Legacy -> setOf(HttpStatusCode.NotFound, HttpStatusCode.UpgradeRequired, HttpStatusCode.Unauthorized)
                    Category.Debug -> setOf(HttpStatusCode.NotFound)
                    // The admin (a server admin) may use the panel; Felix and an anonymous client may not.
                    Category.Admin -> when {
                        attempt.caller === fixture.admin -> null
                        attempt.caller === anonymous && method == "GET" && !template.startsWith("/admin/assets/") -> setOf(HttpStatusCode.SeeOther)
                        else -> setOf(HttpStatusCode.NotFound)
                    }
                    // The organization is the admin's: Felix (taken out of it here) gets 404 everywhere except his own list.
                    Category.Organization -> when {
                        attempt.caller === fixture.admin -> null
                        attempt.caller === anonymous -> when {
                            template.startsWith("/api/") -> setOf(HttpStatusCode.Unauthorized)
                            method == "GET" -> setOf(HttpStatusCode.SeeOther)
                            else -> setOf(HttpStatusCode.NotFound)
                        }
                        route == "GET /api/v1/orgs" -> setOf(HttpStatusCode.OK)
                        else -> setOf(HttpStatusCode.NotFound)
                    }
                    // M8.5: a fake token or a link id that isn't theirs: the generic 404 page; JSON without a link: 401.
                    Category.Link -> when {
                        route == "GET /api/v1/shared-with-me" -> if (attempt.caller === anonymous) setOf(HttpStatusCode.Unauthorized) else setOf(HttpStatusCode.OK)
                        route == "DELETE /api/v1/links/{linkId}/keep" -> if (attempt.caller === anonymous) setOf(HttpStatusCode.Unauthorized) else setOf(HttpStatusCode.NotFound)
                        template.startsWith("/api/") -> setOf(HttpStatusCode.Unauthorized)
                        route == "POST /s/{token}/unlock" -> setOf(HttpStatusCode.NotFound, HttpStatusCode.Forbidden)
                        // The join forms check their form token first (403), then the link (404).
                        route == "POST /join/{token}/signup" || route == "POST /join/{token}" -> setOf(HttpStatusCode.NotFound, HttpStatusCode.Forbidden)
                        else -> setOf(HttpStatusCode.NotFound)
                    }
                    Category.Mcp -> if (method == "POST") setOf(HttpStatusCode.Unauthorized) else setOf(HttpStatusCode.MethodNotAllowed)
                    // No `from` (or another workspace's), someone else's move, a page of the other workspace: 404.
                    Category.Move -> if (attempt.caller === anonymous) setOf(HttpStatusCode.Unauthorized) else setOf(HttpStatusCode.NotFound)
                    // Everyone alike on the public site; the two checks for signed-in users only.
                    Category.Published -> when {
                        route == "GET /robots.txt" -> setOf(HttpStatusCode.OK)
                        // `/p/<slug>` (one segment) always redirects to `/p/<slug>/`, before any lookup.
                        route == "GET /p/{...}" -> setOf(HttpStatusCode.MovedPermanently)
                        !template.startsWith("/api/") -> setOf(HttpStatusCode.NotFound)
                        attempt.caller === anonymous -> setOf(HttpStatusCode.Unauthorized, HttpStatusCode.NotFound)
                        else -> setOf(HttpStatusCode.OK, HttpStatusCode.BadRequest)
                    }
                    else -> null
                }
                if (expected != null && response.status !in expected) problems += "${attempt.name} $route → ${response.status} (expected $expected): ${body.take(200)}"
                if (route.startsWith("DELETE /api/v1/sessions/") && response.status.value < 300) problems += "${attempt.name} revoked another user's session"
            }
        }
        // A guest of A calling A's routes with hidden ids: 404 except her own feed, which is filtered.
        for (route in routes.filter { knownRoutes[it] == Category.Workspace }) {
            val (method, template) = route.split(' ', limit = 2)
            val path = template.replace("{workspaceId}", fixture.workspaceA).replace("{pageId}", fixture.canaryWorkspace.hidden.value)
                .replace("{userId}", fixture.adminId.value).replace("{groupId}", fixture.orgGroupId).replace("{fileId}", "0123456789abcdef0123456789abcdef").replace("{width}", "320")
                .replace("{publicationId}", PUBLICATION_ID).replace("{versionId}", VERSION_ID)
            val response = fixture.gina.call(HttpMethod.parse(method), path)
            val leaks = fixture.leaks(fixture.gina.lastBody, ginaOracle)
            if (leaks.isNotEmpty()) problems += "gina $route → canaries $leaks"
            // Her own feed (filtered), A's metadata and A's icon (members and guests alike since 2026-11-17).
            val ownToRead = setOf(
                "GET ${SyncApi.WORKSPACE_PREFIX}/{workspaceId}/feed", "GET ${SyncApi.WORKSPACE_PREFIX}/{workspaceId}",
                "GET ${SyncApi.WORKSPACE_PREFIX}/{workspaceId}/icon",
                // M8.5: the links she may manage (none: an empty list).
                "GET ${SyncApi.WORKSPACE_PREFIX}/{workspaceId}/links",
                // M9.3: whether she may add agents here (no: nothing about anyone else).
                "GET ${SyncApi.WORKSPACE_PREFIX}/{workspaceId}/agents/permission",
                // docs/publish.md §2: the publish state without a page: availability, her role (read-only) and the sites
                // whose root she can see (none here).
                "GET ${SyncApi.WORKSPACE_PREFIX}/{workspaceId}/publish",
                // guest-accounts.md §8: names of people she has a reason to know here (no ids asked: none).
                "GET ${SyncApi.WORKSPACE_PREFIX}/{workspaceId}/names",
                // docs/files.md §4: the files her pages show (none here).
                "GET ${SyncApi.WORKSPACE_PREFIX}/{workspaceId}/files",
            )
            // Uploading without a page is for Editors: she is told so, about her own role only.
            val refusedUpload = route.startsWith("PUT ") && (route.endsWith("/files/{fileId}") || route.endsWith("/files/{fileId}/pending"))
            if (refusedUpload && response.status == HttpStatusCode.Forbidden && "readOnly" in fixture.gina.lastBody) continue
            val allowed = if (route in ownToRead) setOf(HttpStatusCode.BadRequest, HttpStatusCode.OK) else setOf(HttpStatusCode.NotFound, HttpStatusCode.BadRequest, HttpStatusCode.UnsupportedMediaType)
            if (response.status !in allowed) problems += "gina $route → ${response.status}: ${fixture.gina.lastBody.take(200)}"
            if (route == "GET ${SyncApi.WORKSPACE_PREFIX}/{workspaceId}/icon" && response.status != HttpStatusCode.OK) problems += "gina doesn't get the icon of A, where she has a page"
            if (iconHashes.getValue(fixture.workspaceB) in fixture.gina.lastBody) problems += "gina $route → B's icon hash"
        }
        // The same guest with B's ids (a workspace where she has nothing): 404 on every workspace route, never B's icon,
        // id or canaries.
        for (route in routes.filter { knownRoutes[it] == Category.Workspace }) {
            val (method, template) = route.split(' ', limit = 2)
            val path = template.replace("{workspaceId}", fixture.workspaceB).replace("{pageId}", fixture.workspaceBPage.value)
                .replace("{userId}", fixture.felixId.value).replace("{groupId}", fixture.orgGroupId).replace("{fileId}", "0123456789abcdef0123456789abcdef").replace("{width}", "320")
                .replace("{publicationId}", PUBLICATION_ID).replace("{versionId}", VERSION_ID)
            val response = fixture.gina.call(HttpMethod.parse(method), path)
            val body = fixture.gina.lastBody
            if (response.status != HttpStatusCode.NotFound) problems += "gina on B $route → ${response.status}: ${body.take(200)}"
            val leaks = fixture.leaks(body, ginaOracle, mayHaveWorkspaceB = false)
            if (leaks.isNotEmpty()) problems += "gina on B $route → canaries $leaks"
            if (fixture.workspaceB in body || iconHashes.getValue(fixture.workspaceB) in body) problems += "gina on B $route → B's id or icon hash: ${body.take(200)}"
        }
        assertTrue(fixture.workspaceB !in fixture.gina.workspaceIds(), "B isn't in a guest of A's list")
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
    }

    /**
     * docs/scheduler.md §2.6, §4.3 (security fix 2026-12-05): reminders and check findings answer only about pages the
     * caller can View now. Maria, given Full on B's page, sets a reminder there (a canary in its block) and has a link
     * finding. Callers outside B (the admin, Gina) get nothing of either, by id or by listing; once Felix takes Maria's
     * access away, she gets nothing of B either: no excerpt, no ids, and no Snooze, Done, Not done, value reminder or
     * check action (all 404, the link untouched).
     */
    @Test
    fun remindersAndCheckFindingsAnswerOnlyForPagesTheCallerSeesNow() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val workspaceB = fixture.workspaceB
        val pageB = fixture.workspaceBPage
        val now = fixture.accounts.clock.now()
        assertEquals(HttpStatusCode.OK, fixture.felix.setPageEntry(workspaceB, pageB, fixture.mariaId.value, "\"full\""), fixture.felix.lastBody)
        val mariaTag = fixture.maria.remindersList().tag
        val canary = "CANARY${fixture.workspaceBCanaries.size}xWORKSPACEBZ".also { fixture.workspaceBCanaries += it }
        val pushed = fixture.maria.push(workspaceB, TestDevice(), createBlock(BlockId.generate(), pageB, "$canary ${reminderChip(mariaTag, now + 1.hours)}"))
        assertEquals(HttpStatusCode.OK, pushed.status, fixture.maria.lastBody)
        withTimeout(5.seconds) { while (fixture.maria.remindersList().items.isEmpty()) delay(20) }
        val reminderId = fixture.maria.remindersList().items.single().id
        assertTrue(canary in fixture.maria.lastBody, "the control: Maria sees her reminder's excerpt while she sees the page")
        val (linkId, _) = fixture.accounts.links.createPending(workspaceB, LinkTargetRef("page", pageB.value), LinkAudiences.ANYONE, null, null, false, null, fixture.mariaId)
        fixture.accounts.links.activate(linkId, Actor.Person(fixture.mariaId, null))
        fixture.accounts.links.reload()
        // An open finding about her link, as the daily check leaves it.
        val facts = Json.encodeToString(CheckFacts.serializer(), CheckFacts(CheckNames.LINKS_UNUSED, linkId.value, audience = LinkAudiences.ANYONE, creatorId = fixture.mariaId.value))
        fixture.accounts.database.transaction {
            execute(
                "INSERT INTO check_findings(check_name, subject_id, org_id, workspace_id, found_at, detail_json, state, kept_until, kept_by, never_ask) VALUES (?, ?, NULL, ?, ?, ?, 'open', NULL, NULL, 0)",
                CheckNames.LINKS_UNUSED, linkId.value, workspaceB, now.toEpochMilliseconds(), facts,
            )
        }
        fun action(name: String) = """{"check":"${CheckNames.LINKS_UNUSED}","subjectId":"${linkId.value}","action":"$name"}"""
        assertEquals(HttpStatusCode.NoContent, fixture.maria.json(HttpMethod.Post, ChecksApi.ACTION_PATH, action(CheckActions.KEEP)).status, fixture.maria.lastBody)

        val until = (now + 3.hours).toEpochMilliseconds()
        val valueBody = """{"workspaceId":"$workspaceB","pageId":"${pageB.value}","valueId":"${pageB.value}:due","on":true,"url":"${DateLink.parseUrl(reminderUrl(now + 2.hours))!!.url()}"}"""
        val problems = ArrayList<String>()
        suspend fun expectNothingOfB(caller: Browser, name: String) {
            caller.remindersList()
            val listed = caller.lastBody
            if (reminderId in listed || workspaceB in listed || canary in listed) problems += "$name: the reminders list names B's reminder: ${listed.take(300)}"
            val calls = listOf(
                RemindersApi.DONE_PATH to """{"id":"$reminderId"}""",
                RemindersApi.UNDONE_PATH to """{"id":"$reminderId"}""",
                RemindersApi.SNOOZE_PATH to """{"id":"$reminderId","until":$until}""",
                RemindersApi.VALUE_PATH to valueBody,
                ChecksApi.ACTION_PATH to action(CheckActions.REVOKE),
                ChecksApi.ACTION_PATH to action(CheckActions.EXTEND),
            )
            for ((path, body) in calls) {
                val status = caller.json(HttpMethod.Post, path, body).status
                val answer = caller.lastBody
                if (status != HttpStatusCode.NotFound) problems += "$name: POST $path → $status: ${answer.take(200)}"
                if (workspaceB in answer || canary in answer || pageB.value in answer) problems += "$name: POST $path → B's data: ${answer.take(200)}"
            }
        }
        expectNothingOfB(fixture.admin, "admin (outside B)")
        expectNothingOfB(fixture.gina, "gina (outside B)")
        // Felix takes Maria's access to his page away: she is outside B now.
        assertEquals(HttpStatusCode.OK, fixture.felix.setPageEntry(workspaceB, pageB, fixture.mariaId.value, "null"), fixture.felix.lastBody)
        assertTrue(workspaceB !in fixture.maria.workspaceIds())
        expectNothingOfB(fixture.maria, "maria after losing B")
        assertTrue(problems.isEmpty(), problems.joinToString("\n"))
        assertEquals(io.hiki.server.accounts.LinkState.Active, fixture.accounts.links.current().link(linkId)?.state, "the link is untouched")
        assertEquals("upcoming", fixture.accounts.jobs.get(reminderId)?.subjectState, "the reminder is untouched")
    }

    private val reminderJson = Json { ignoreUnknownKeys = true }

    private suspend fun Browser.remindersList(): RemindersResponse {
        assertEquals(HttpStatusCode.OK, get(RemindersApi.PATH).status, lastBody)
        return reminderJson.decodeFromString(RemindersResponse.serializer(), lastBody)
    }

    /** A UTC time [at] as a reminder chip's `hiki:date` URL for [tag] (null: a plain date). */
    private fun reminderUrl(at: kotlin.time.Instant, tag: String? = null): String {
        val text = at.toString()
        return DateLink(text.substring(0, 4).toInt(), text.substring(5, 7).toInt(), text.substring(8, 10).toInt(), text.substring(11, 13).toInt(), text.substring(14, 16).toInt(), 0, "UTC", tag).url()
    }

    /** A reminder chip's Markdown at [at] for [tag]. */
    private fun reminderChip(tag: String, at: kotlin.time.Instant): String {
        val link = DateLink.parseUrl(reminderUrl(at, tag))!!
        return DateLink.markdown("${link.isoDate} ${at.toString().substring(11, 16)}", link)
    }

    /** Sets (or with `null`, removes) [userId]'s entry on [pageId] through the access commands API; [levelJson] is JSON. */
    private suspend fun Browser.setPageEntry(workspaceId: String, pageId: PageId, userId: String, levelJson: String): HttpStatusCode = json(
        HttpMethod.Post, "${SyncApi.WORKSPACE_PREFIX}/$workspaceId/access/commands",
        """{"commands":[{"kind":"setEntry","pageId":"${pageId.value}","subject":{"kind":"user","id":"$userId"},"level":$levelJson}]}""",
    ).status

    /**
     * One socket following two workspaces the principal belongs to: each commit nudges exactly its own workspace, never
     * the other one (the per-workspace nudge of A27).
     */
    @Test
    fun aSocketFollowingTwoWorkspacesIsNudgedForEachSeparately() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        val membersPath = SyncApi.workspaceMembersPath(fixture.workspaceA)
        assertEquals(HttpStatusCode.OK, fixture.admin.json(HttpMethod.Post, membersPath, """{"username":"felix","role":"viewer"}""").status)
        val nudgeA = """{"feed":{"workspaceId":"${fixture.workspaceA}"}}"""
        val nudgeB = """{"feed":{"workspaceId":"${fixture.workspaceB}"}}"""
        socketAs(fixture.felix) {
            send(Frame.Text("""{"subscribe":{"workspaces":["${fixture.workspaceA}","${fixture.workspaceB}"]}}"""))
            assertEquals(setOf(nudgeA, nudgeB), textsWithin(800.milliseconds).toSet(), "one nudge per followed workspace")
            assertEquals(HttpStatusCode.OK, fixture.felix.push(fixture.workspaceB, TestDevice(), createPage(PageId.generate(), "In B")).status)
            assertEquals(listOf(nudgeB), textsWithin(600.milliseconds), "a commit in B nudges B only")
            assertEquals(HttpStatusCode.OK, fixture.admin.push(fixture.workspaceA, TestDevice(), createPage(PageId.generate(), "In A")).status)
            assertEquals(listOf(nudgeA), textsWithin(600.milliseconds), "a commit in A nudges A only")
        }
    }

    /**
     * The socket carries nothing across workspaces: a subscription to the other workspace is left out silently (no nudge,
     * no error), a push there nudges nobody here, and opening its page reads exactly like opening a page that doesn't exist.
     */
    @Test
    fun theSocketNeverCrossesWorkspaces() = testApplication {
        val fixture = HostedCanaryFixture.build(this)
        socketAs(fixture.admin) {
            send(Frame.Text("""{"subscribe":{"workspaces":["${fixture.workspaceA}","${fixture.workspaceB}"]}}"""))
            val first = textsWithin(800.milliseconds)
            assertEquals(listOf("""{"feed":{"workspaceId":"${fixture.workspaceA}"}}"""), first, "one nudge, for A only")
            assertEquals(HttpStatusCode.OK, fixture.felix.push(fixture.workspaceB, TestDevice(), createPage(PageId.generate(), "CANARY99xWORKSPACEBZ")).status)
            fixture.workspaceBCanaries += "CANARY99xWORKSPACEBZ"
            assertEquals(emptyList(), textsWithin(600.milliseconds), "B's commit nudges nobody in A")
            send(Frame.Text("""{"open":{"workspaceId":"${fixture.workspaceB}","pageId":"${fixture.workspaceBPage.value}"}}"""))
            val existing = nextText()!!
            val missingPage = PageId.generate().value
            send(Frame.Text("""{"open":{"workspaceId":"${fixture.workspaceB}","pageId":"$missingPage"}}"""))
            val missing = nextText()!!
            val missingWorkspace = "0190f0f0-0000-7000-8000-00000000dead"
            send(Frame.Text("""{"open":{"workspaceId":"$missingWorkspace","pageId":"$missingPage"}}"""))
            val unknown = nextText()!!
            assertTrue(SocketAccessStatus.LOST in existing, existing)
            assertEquals(existing.replace(fixture.workspaceBPage.value, "P"), missing.replace(missingPage, "P"), "an existing page of B reads like a missing one")
            assertEquals(missing.replace(fixture.workspaceB, "W"), unknown.replace(missingWorkspace, "W"), "B reads like a workspace that doesn't exist")
            for (text in first + existing + missing + unknown) assertEquals(emptyList(), fixture.leaks(text, { true }))
        }
        socketAs(fixture.felix) {
            send(Frame.Text("""{"subscribe":{"workspaces":["${fixture.workspaceA}","${fixture.workspaceB}"]}}"""))
            assertEquals(listOf("""{"feed":{"workspaceId":"${fixture.workspaceB}"}}"""), textsWithin(800.milliseconds), "one nudge, for B only")
            assertEquals(HttpStatusCode.OK, fixture.admin.push(fixture.workspaceA, TestDevice(), createPage(PageId.generate(), "Admin's page")).status)
            assertEquals(emptyList(), textsWithin(600.milliseconds), "A's commit nudges nobody in B")
            send(Frame.Text("""{"open":{"workspaceId":"${fixture.workspaceA}","pageId":"${fixture.canaryWorkspace.shared.value}"}}"""))
            val refused = nextText()!!
            assertEquals("""{"access":{"workspaceId":"${fixture.workspaceA}","pageId":"${fixture.canaryWorkspace.shared.value}","status":"lost"}}""", refused)
        }
        // A guest of A: nudges for A, pages she may see open, hidden ones read as missing.
        socketAs(fixture.gina) {
            send(Frame.Text("""{"subscribe":{"workspaces":["${fixture.workspaceA}","${fixture.workspaceB}"]}}"""))
            assertEquals(listOf("""{"feed":{"workspaceId":"${fixture.workspaceA}"}}"""), textsWithin(800.milliseconds))
            send(Frame.Text("""{"open":{"workspaceId":"${fixture.workspaceA}","pageId":"${fixture.canaryWorkspace.shared.value}"}}"""))
            assertEquals("""{"opened":{"workspaceId":"${fixture.workspaceA}","pageId":"${fixture.canaryWorkspace.shared.value}"}}""", nextText())
            send(Frame.Text("""{"open":{"workspaceId":"${fixture.workspaceA}","pageId":"${fixture.canaryWorkspace.hidden.value}"}}"""))
            assertEquals("""{"access":{"workspaceId":"${fixture.workspaceA}","pageId":"${fixture.canaryWorkspace.hidden.value}","status":"lost"}}""", nextText())
        }
    }
}

/** Ids of a publication and a version that don't exist (the publish routes' path parameters). */
private const val PUBLICATION_ID = "0190f0f0-0000-7000-8000-00000000beef"
private const val VERSION_ID = "0190f0f0-0000-7000-8000-00000000f00d"

/** A prepared icon upload (deploy.md D1) of one opaque RGB [color], as the apps send it. */
internal fun testIconUpload(color: Int): ByteArray = io.hiki.core.accounts.IconUploadFormat.encode(IntArray(256 * 256) { color or (0xFF shl 24) })

/** This browser's session id (`GET /api/v1/session`). */
internal suspend fun Browser.sessionId(): String {
    assertEquals(HttpStatusCode.OK, request(HttpMethod.Get, "${SyncApi.PREFIX}/session").status, lastBody)
    return Json.parseToJsonElement(lastBody).jsonObject["sessionId"]!!.jsonPrimitive.content
}

/** Calls [path] with [method]: JSON `{}` for API writes, an empty form (no CSRF token) for page posts. */
internal suspend fun Browser.call(method: HttpMethod, path: String) = when {
    method == HttpMethod.Get -> get(path)
    path.startsWith(SyncApi.PREFIX) -> request(method, path) {
        contentType(ContentType.Application.Json)
        setBody("{}")
    }
    else -> request(method, path) { setBody(FormDataContent(Parameters.Empty)) }
}
