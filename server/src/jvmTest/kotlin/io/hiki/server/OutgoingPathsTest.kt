package io.hiki.server

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The architecture test of the top rule of sync (accounts.md A18, A35): **a device never receives data its principal
 * may not view**, so every byte of workspace data leaves the server through one choke point, [DeviceGate].
 *
 * It reads the server's sources and fails when a response, a socket message or a stream write appears anywhere except
 * where it is listed below with the reason it can't carry workspace data or is made by the gate. A new route or socket
 * message therefore fails this test until it goes through [DeviceGate] (`respondOutgoing`, `respondError`, a gate-made
 * [Outgoing]) or is added here with a reason a reviewer can check.
 */
class OutgoingPathsTest {
    private val sources = File("src/commonMain/kotlin/io/hiki/server")

    /** A permitted way bytes leave: [file], the line as it starts (trimmed), and why it's safe. */
    private class Permitted(val file: String, val lineStart: String, val reason: String)

    private val permitted = listOf(
        // Gate-made bytes.
        Permitted("HikiModule.kt", "respondOutgoing(DeviceGate.errorBody(error, workspaceId), status)", "errors: constants, made by the gate"),
        Permitted("HikiModule.kt", "respondOutgoing(DeviceGate.upgradeRequiredBody(ROW_FEED_OPS_VERSION), HttpStatusCode.UpgradeRequired)", "426: the error plus the server's release, constants made by the gate"),
        Permitted("HikiModule.kt", "respondBytes(outgoing.bytes, contentType, status)", "writes an Outgoing, made by the gate (JSON, or a file's bytes the gate admitted for a page, docs/images.md)"),
        Permitted("HikiModule.kt", "respondOutgoing(service.gateFor(", "push results through the gate"),
        Permitted("HikiModule.kt", "respond(FeedResponseBody(", "the feed: FeedWriter emits only gate-made lines"),
        Permitted("HikiModule.kt", "for (chunk in chunks) channel.writeFully(chunk)", "the feed's chunks, concatenated gate-made lines"),
        Permitted("SyncSocket.kt", "is Outbound.Message -> session.send(Frame.Text(item.outgoing.text))", "socket messages: Outgoing made by the gate (nudges, access, opened, errors)"),
        Permitted("SyncSocket.kt", "item.outgoing?.let { session.send(Frame.Text(it.text)) }", "the session-revoked message before closing, made by the gate (none when a restore closes the socket)"),
        // No workspace data.
        Permitted(
            "HikiModule.kt",
            "call.respondText(healthBody(security, webApp, downloads), ContentType.Application.Json)",
            "health: status, platform, mode, versions and release date, setup state, the server's name, the web build hash and the app downloads present (healthBody); no workspace data",
        ),
        Permitted(
            "HikiModule.kt",
            "respondText(HikiJson.server.encodeToString(SyncHealth.serializer(), service.health())",
            "TEMPORARY admin dashboard data (counts, no content), for the token (local) or the workspace's owner (hosted); M8.8 moves it behind admin roles",
        ),
        Permitted("HikiModule.kt", "internal suspend fun ApplicationCall.respondSyncHealth(", "the helper's declaration"),
        Permitted("HikiModule.kt", "call.respondSyncHealth(service)", "sync health of local mode's workspace, for the access token's owner"),
        Permitted(
            "WorkspaceRoutes.kt",
            "respondText(text, ContentType.Application.Json, status)",
            "workspace directory JSON (io.hiki.core.accounts types): names, roles, ids and counts the caller may see, never rows",
        ),
        Permitted("WorkspaceRoutes.kt", "if (request.headers[HttpHeaders.IfNoneMatch] == tag) return respondText(\"\", status = HttpStatusCode.NotModified)", "an empty 304"),
        Permitted(
            "IterationRoutes.kt",
            "respondOutgoing(outgoing)",
            "iterations (docs/iterations.md §15): an Outgoing made by the caller's gate (DeviceGate.iterationBody: null unless the gate admits the page), already redacted by IterationReads",
        ),
        Permitted("IterationRoutes.kt", "if (request.headers[HttpHeaders.IfNoneMatch] == tag) return@withIterationReader respondText(\"\", status = HttpStatusCode.NotModified)", "an empty 304"),
        Permitted(
            "WorkspaceRoutes.kt",
            "respondBytes(png, ContentType.Image.PNG)",
            "a workspace icon for a member: a PNG the server re-encoded (normalizeImage), never upload bytes or rows",
        ),
        Permitted(
            "FaviconService.kt",
            "call.respondBytes(answer.image.bytes, ContentType.parse(answer.image.format.mediaType))",
            "a web site's favicon for a signed-in user (docs/links.md §3): fetched bytes of a sniffed image format, fixed type, nosniff, sandboxed CSP; never rows",
        ),
        Permitted(
            "DebugAccessRoutes.kt",
            "call.respondText(HikiJson.server.encodeToString(DebugAccessResponse.serializer(), response)",
            "TEMPORARY local-mode debug API: applied/refused and the refusal reason, no rows; behind the owner's access token",
        ),
        Permitted(
            "DebugAccessRoutes.kt",
            "call.respondText(HikiJson.server.encodeToString(DebugVisibility.serializer(), body)",
            "TEMPORARY local-mode debug API: a principal's own scope ids and levels, for the owner (an Admin who sees all)",
        ),
        Permitted("LoginRoutes.kt", "call.respondHtml(", "the login page (static text)"),
        Permitted("LoginRoutes.kt", "return@post call.respondHtml(", "the login page (static text)"),
        Permitted("LoginRoutes.kt", "LoginOutcome.WrongToken -> call.respondHtml(", "the login page (static text)"),
        Permitted("LoginRoutes.kt", "call.respondText(\"\", status = HttpStatusCode.SeeOther)", "an empty redirect"),
        Permitted("LoginRoutes.kt", "return@get call.respondText(\"\", status = HttpStatusCode.SeeOther)", "an empty redirect"),
        Permitted("LoginRoutes.kt", "if (webApp != null && index != null) call.respondWebAppFile(webApp, index)", "the web app's index.html (the public app)"),
        Permitted("LoginRoutes.kt", "private suspend fun io.ktor.server.application.ApplicationCall.respondHtml(", "the helper's declaration"),
        Permitted("LoginRoutes.kt", "respondText(html, ContentType.Text.Html", "the login page helper"),
        Permitted("WebAppRoutes.kt", "return@get call.respondText(\"\", status = HttpStatusCode.Found)", "an empty redirect"),
        Permitted("WebAppRoutes.kt", "call.respondWebAppFile(webApp, file)", "the web app bundle (public files, no data)"),
        Permitted("WebAppRoutes.kt", "internal suspend fun ApplicationCall.respondWebAppFile(", "the helper's declaration"),
        Permitted("WebAppRoutes.kt", "respond(FileContent(file))", "the web app bundle"),
        Permitted("SpellingRoutes.kt", "call.respondSpellingFile(", "the web app's spelling engine and languages (public files of the release, fixed names), no data"),
        Permitted("SpellingRoutes.kt", "private suspend fun ApplicationCall.respondSpellingFile(", "the helper's declaration"),
        Permitted("SpellingRoutes.kt", "respond(FileContent(file, WebAppFiles.contentTypeOf(name)))", "the same files; SpellingFiles.resolve finds nothing outside spelling/"),
        Permitted("AppDownloads.kt", "call.respond(FileContent(file, kind.contentType))", "the public app files (APK, desktop archive) the admin put into downloads/; no data"),
        Permitted("WebAppRoutes.kt", "channel.writeFully(chunk, 0, read)", "the web app bundle's bytes"),
        // Declarations.
        Permitted("HikiModule.kt", "internal suspend fun ApplicationCall.respondOutgoing(", "the helper's declaration"),
        // Identity (M8.4a, accounts.md A1-A7, A36): pages and JSON about accounts and sessions, never workspace data.
        Permitted("Security.kt", "call.respondSessionEnded(authentication.lookup)", "401 sessionRevoked: the session's own end reason (SessionEndedBody)"),
        Permitted("Security.kt", "call.respondAnotherAccount()", "401 sessionRevoked, reason anotherAccount (G-W1): a constant SessionEndedBody, nothing of the session's user"),
        Permitted("AuthResponses.kt", "internal suspend fun ApplicationCall.respondAnotherAccount(", "the helper's declaration"),
        Permitted("Security.kt", "call.respondAdminAccountOnly()", "401 sessionRevoked, reason adminAccountOnly (M9.7): a constant SessionEndedBody for the admin account's session outside /admin"),
        Permitted("SyncSocket.kt", "send(Frame.Text(DeviceGate.socketSessionRevoked().text))", "G-W1: the gate's session-revoked message to a socket pinned to another user, before closing"),
        Permitted("AuthResponses.kt", "internal suspend fun ApplicationCall.respondAuthPage(", "the helper's declaration"),
        Permitted("OAuthCors.kt", "call.respond(HttpStatusCode.NoContent)", "M9.8: a CORS preflight on the OAuth client endpoints: headers only, no body"),
        Permitted("AuthResponses.kt", "respondText(page.html, ContentType.Text.Html", "identity pages: AuthHtml, made only by AuthPages"),
        Permitted("AuthResponses.kt", "internal suspend fun <Body> ApplicationCall.respondAuthJson(", "the helper's declaration"),
        Permitted("AuthResponses.kt", "respondText(authJson.encodeToString(serializer, body)", "identity JSON: @Serializable account and session types of the accounts package"),
        Permitted("AuthResponses.kt", "internal suspend fun ApplicationCall.respondSeeOther(", "the helper's declaration"),
        Permitted("AuthResponses.kt", "respondText(\"\", status = HttpStatusCode.SeeOther)", "an empty redirect"),
        Permitted("AuthResponses.kt", "internal suspend fun ApplicationCall.respondSessionEnded(", "the helper's declaration"),
        Permitted("AuthResponses.kt", "respondAuthJson(", "SessionEndedBody, through the identity JSON helper"),
        Permitted("AccountRoutes.kt", "if (webApp != null && index != null) call.respondWebAppFile(webApp, index)", "the web app's index.html (the public app), as in LoginRoutes"),
        // The served identity pages' static files and the server image (ui-login.md "Delivery", "Server image").
        Permitted("AuthResponses.kt", "respondBytes(asset.bytes, asset.contentType, status)", "the pages' stylesheet, one script and fonts: build-time constants (AuthAssets), no data"),
        Permitted("AuthResponses.kt", "respondBytes(png, ContentType.Image.PNG)", "the server image: our own re-encoded 256 × 256 PNG of the server's icon, public by design"),
        Permitted("AuthResponses.kt", "respondText(\"\", status = HttpStatusCode.NotModified)", "an empty 304 for the server image"),
        // The server admin panel (M8.8, A31): metadata pages and, for a re-authenticated server admin, a backup's .tar.
        Permitted("AdminResponses.kt", "internal suspend fun ApplicationCall.respondAdminPage(", "the helper's declaration"),
        Permitted(
            "AdminResponses.kt", "respondText(AdminFrame.render(frame, document)",
            "admin pages: AdminFrame from names, ids, counts, sizes and times (A30: never page titles or text; AdminLeakTest)",
        ),
        Permitted("AdminResponses.kt", "internal suspend fun ApplicationCall.respondBackupArchive(", "the helper's declaration"),
        Permitted("AdminResponses.kt", "respond(BackupArchiveBody(backups, backup))", "A33's download: the whole server's backup, to a server admin after re-authentication, audited"),
        Permitted("AdminResponses.kt", "backups.writeArchive(backup) { bytes, length -> channel.writeFully(bytes, 0, length) }", "the backup's .tar bytes (as above)"),
        // M8.5: the link gate and link sessions (links/LinkGateRoutes.kt).
        Permitted(
            "LinkGateRoutes.kt", "return@get call.respondText(\"<!doctype html><title>Hiki</title>\", ContentType.Text.Html)",
            "the app shell's constant placeholder when the server has no web app (tests); the web app's index.html otherwise",
        ),
        Permitted(
            "LinkGateRoutes.kt", "respondText(linkJson.encodeToString(serializer, body), ContentType.Application.Json)",
            "respondLinkJson: LinkSessionResponse / SharedWithMeResponse / AccessChangeResponse, built from accounts.db (link ids, " +
                "workspace names, the link's root page id and level) for the link's own holder; never titles or text",
        ),
        // M9.4: the agents API (workspaces/AgentApiRoutes.kt) answers through respondWorkspaceJson / respondAgentChange.
        Permitted("AgentApiRoutes.kt", "is AgentChange.Done -> call.respondText(\"\", status = HttpStatusCode.NoContent)", "an empty 204 after deleting the caller's own agent"),
        Permitted("AgentApiRoutes.kt", "call.respondText(\"\", status = HttpStatusCode.NoContent)", "M9.8: an empty 204 after disconnecting one of the caller's own agent's OAuth connections"),
        // M9.5: the MCP endpoint (mcp/McpRoutes.kt) answers agents, never devices: JSON-RPC built by McpDispatcher from
        // McpTools' results, which read only what the agent's AccessPolicy lets it read (McpPlaces; McpLeakTest).
        Permitted("McpRoutes.kt", "respondText(METHOD_NOT_ALLOWED_BODY, ContentType.Application.Json, HttpStatusCode.MethodNotAllowed)", "a constant 405"),
        Permitted("McpRoutes.kt", "respondText(\"\", ContentType.Application.Json, status)", "an empty 202 (a notification) or 404"),
        Permitted("McpRoutes.kt", "respondText(Json.encodeToString(JsonObject.serializer(), body)", "a JSON-RPC answer to an authenticated agent (McpDispatcher, McpTools)"),
        // The publish API (publish/PublishRoutes.kt, docs/publish.md §2); its other answers go through publishHelperCall.
        Permitted("PublishRoutes.kt", "is PublishOutcome.Ok -> respondText(\"\", status = HttpStatusCode.NoContent)", "an empty 204 after a workspace Admin's publishing switch"),
        Permitted(
            "PublishRoutes.kt", "is PublishOutcome.Ok -> respondText(outcome.value, ContentType.Application.Json)",
            "a version's stored bundle (what was published to the public site at that version), only for a signed-in user who " +
                "may manage the site (PublishService.model: Full on its root, or the workspace's Admin for a workspace site)",
        ),
        // docs/publish.md §11.3: Caddy's on-demand TLS ask (local only); custom hosts are served by PublicSites.
        Permitted("CustomHostSites.kt", "if (allowed) call.respondText(\"ok\", ContentType.Text.Plain)", "a constant 200 for a Ready address's TLS ask"),
        Permitted("CustomHostSites.kt", "call.respondText(proof, ContentType.Text.Plain)", "the HTTPS probe's HMAC of host and nonce on a Ready address, no content"),
    )

    /**
     * The Inbox (`notifications/InboxRoutes.kt`, notifications-api.md §8): `respondInbox` writes only an [Outgoing] the
     * gate made (`DeviceGate.inboxDelta` / `inboxQueryPage`, which drop every item whose page the user's gate in its
     * workspace doesn't admit, and `inboxChanged`, the user's own counter). The user's reminders (docs/scheduler.md
     * §2.6) likewise: `respondReminder` writes only a gate-made [Outgoing] (`DeviceGate.reminders` / `reminderItem` /
     * `valueReminder`, which drop a reminder whose page the user's gate in its workspace doesn't admit) or the generic
     * 404. Their call sites and `respondOutgoing` are permitted anywhere in the `notifications` package.
     */
    private val inboxHelperCall = Regex("""\b(respondInbox|respondReminder|respondOutgoing)\(""")

    /**
     * The publish API (`publish/PublishRoutes.kt`, docs/publish.md §2), signed-in users inside a workspace they were let
     * in to (`withWorkspace`): `respondOutcome` writes an `io.hiki.core.publish` answer (availability, the caller's role,
     * the sites whose root the caller can see: names, slugs, versions, ids; a slug's availability; which formulas the
     * site can't render) through the workspace helper `respondWorkspaceJson`, or a refusal (`respondPublishRefusal`:
     * constants through `respondError` / `respondRefusal`). Permitted anywhere in the `publish` package except the
     * public site's file ([publicSiteFile]), which has its own rule.
     */
    // docs/publish.md §11.4: `respondGrant` (`AddressRoutes.kt`) writes the organization's address list
    // (`GrantChangeResponse`: hosts, states, the granted workspace's name, the sites' names and URLs) to the
    // organization's Owners and Admins only, through `respondWorkspaceJson`, or constant refusals.
    private val publishHelperCall = Regex("""\b(respondWorkspaceJson|respondRefusal|respondOutcome|respondPublishRefusal|respondGrant)\(""")

    /**
     * The published sites (`publish/PublicSiteRoutes.kt`, docs/publish.md §3) are anonymous by design: they serve only
     * what `accounts.db` and the blob store hold for a live publication (its stored pages, images, search index and
     * sitemap) and constants (the reader's stylesheet, the math font, robots.txt, the status pages). A stored file is
     * public by construction (publishing wrote it for the public; unpublishing removes the pointer), so every write in
     * this file is permitted; [publicSiteCodeCannotReachWorkspaces] keeps the file away from workspaces, gates and
     * sessions, so it has nothing else to serve.
     */
    private val publicSiteFile = "PublicSiteRoutes.kt"

    /**
     * M9.5: the MCP endpoint's helpers (`respondMcp`, `methodNotAllowed`), permitted anywhere in the `mcp` package: its
     * answers go to agents only, through [io.hiki.server.mcp.McpDispatcher].
     */
    private val mcpHelperCall = Regex("""\b(respondMcp|methodNotAllowed)\(""")

    /**
     * M8.5's link gate helpers: the identity pages (the gate's password page and the generic 404, `AuthPages`), the
     * redirects (no token in any of them), the app shell file and the link-session JSON ([permitted] above). Their call
     * sites are permitted anywhere in the `links` package.
     */
    private val linkHelperCall = Regex("""\b(respondAuthPage|respondNotFoundPage|respondSeeOther|respondLinkJson|respondWebAppFile)\(""")

    /**
     * The admin panel's helpers ([io.hiki.server.admin.respondAdminPage] and the identity helpers for 404/403 pages and
     * redirects): their call sites are permitted anywhere in the `admin` package, whose pages are built from metadata only
     * ([adminCodeCannotReadContent]).
     */
    private val adminHelperCall = Regex("""\b(respondAdminPage|respondBackupArchive|respondPage|respondRefusal|respondAuthPage|respondNotFoundPage|respondSeeOther|respondAuthAsset)\(""")

    /**
     * Identity pages and their files, by why they carry no workspace data (ui-login.md, accounts.md A35). Every page is
     * built by `AuthPages` from account, session and server-setting values only; `identityCodeCannotReachWorkspaceData`
     * keeps the package away from workspaces.
     */
    @Suppress("unused")
    private val identityPageReasons = mapOf(
        "/login, /login/2fa, /reauth" to "the server's name and image, the account's display name and username",
        "/setup/{token}, /setup/server, /setup/done" to "server settings (name, sign-up, backups), the public origin, the admin's username; the migrated workspace is mentioned without its name or size",
        "/invite/{token}, /signup, /welcome" to "the inviter's display name, the link's expiry, the new account's own names",
        "/join/{token}, /join/{token}/signup" to "an invite link's scope, groups and workspaces by name, the inviter's display name, the viewer's own account (JoinPages)",
        "/reset/{token}" to "the account's names and the creator's display name",
        "/account, /account/password, /account/2fa, /account/recovery-codes" to "the user's own credentials summary, sessions (device names, coarse times), the TOTP key and codes of this enrolment",
        "/login/app, /login/app/done, /app-callback" to "the app's device name and callback kind, the account's names",
        "/_hiki/…" to "build-time constants: the stylesheet, the script, the app's fonts",
        "/server-icon, /api/v1/health icon" to "the server image (re-encoded PNG) and its hash",
    )

    /**
     * The identity helpers ([io.hiki.server.accounts.respondAuthPage] and friends): their call sites are permitted
     * anywhere in the `accounts` package, whose sources can't reach workspace data ([identityCodeCannotReachWorkspaceData]):
     * the helpers only take `AuthHtml` (built by `AuthPages` from account and session values) or `@Serializable` identity
     * types, and empty redirects. M9.8: `respondOAuthError` (OAuthRoutes) writes an RFC 6749 error (`error`,
     * `error_description`: constants) through `respondAuthJson`. Account preferences (`PreferenceRoutes.kt`, ui-settings.md
     * §8.2): the caller's own [io.hiki.core.accounts.PreferencesResponse] (allowlisted keys from `user_preferences`, read by
     * their own user id) and [io.hiki.core.accounts.SpellingResponse] (§8.2a, likewise) through `respondAuthJson`, refusals through `respondError`.
     */
    private val identityHelperCall = Regex("""\b(respondAuthPage|respondNotFoundPage|respondAuthJson|respondSeeOther|respondSessionEnded|respondAnotherAccount|respondAdminAccountOnly|respondAuthAsset|respondAuthAssetMissing|respondServerIcon|respondNotModified|respondOAuthError)\(""")

    /**
     * The workspace directory helpers of `workspaces/WorkspaceRoutes.kt` (M8.4b): `respondWorkspaceJson` takes only the
     * `@Serializable` types of `io.hiki.core.accounts` (workspace lists, members, guests' counts, people, refusals), built
     * from `accounts.db` and the workspace's access state for a caller [io.hiki.server.workspaces.Workspaces.open] let in;
     * `respondRefusal`/`respondCommandRefusal` send constants; `respondSyncHealth` is owner-only. Their call sites are
     * permitted anywhere in the `workspaces` package. M8.7 (groups, accounts.md §7a): `respondApplied` and
     * `respondGroupRole` (`GroupRoutes.kt`) write only `AccessChangeResponse` through `respondWorkspaceJson`, or a
     * refusal through `respondOrgFailure` / `respondCommandRefusal`; group lists, details, reach, blocks and member pages
     * go through `respondOrg` with the `io.hiki.core.accounts` group types, disclosed by GR7 in `Groups`. GR-M5 (invite
     * links, §7a GR6): `InviteLinkRoutes.kt` answers the scope's admins with the `io.hiki.core.accounts` invite-link types
     * through `respondOrg` / `respondWorkspaceJson` (names, ids, counts, the link's own address; never rows), and serves
     * the join page through the identity helpers `respondAuthPage` (an `AuthHtml` made only by `JoinPages` from the
     * scope's, groups' and inviter's names and the viewer's own account) and `respondSeeOther` (an empty redirect to `/`
     * or `/login?next=/join/continue`, never a token). M8.10: `GET …/storage` writes [io.hiki.core.accounts.WorkspaceStorage]
     * (usage, quota, the limit switch) through `respondWorkspaceJson` to the workspace's Admins and server admins only
     * (`WorkspaceStorageLeakTest`). M9.4: `respondAgentChange` / `respondAgentFailure` (`AgentApiRoutes.kt`) write the
     * caller's own agents and keys (`io.hiki.core.accounts` agent types) through `respondWorkspaceJson`, or refusals.
     * Template links (`TemplateRoutes.kt`): `respondImport` writes [io.hiki.core.accounts.TemplateImportResponse] (the
     * caller's own target workspace and the ids and names of the types just created there, never source ids) through
     * `respondWorkspaceJson`, or a constant refusal through `respondError` / `respondRefusal`.
     */
    private val workspaceHelperCall = Regex("""\b(respondWorkspaceJson|respondRefusal|respondCommandRefusal|respondSyncHealth|respondImageRefusal|respondWorkspaceIcon|respondOrg|respondOrgFailure|respondShareRefusal|respondAnswer|respondLinkResult|respondApplied|respondGroupRole|respondAuthPage|respondNotFoundPage|respondSeeOther|respondAgentChange|respondAgentFailure|respondImport)\(""")

    /**
     * Images in pages (`files/FileRoutes.kt`, docs/images.md §6): file bytes and [io.hiki.core.files.FileInfo] leave only
     * as an [Outgoing] made by the caller's own gate (`DeviceGate.fileBytes` / `fileInfo`, null unless the gate admits
     * the page the request names, after the route checked that a block of that page references the file), and the 201 /
     * 204 answers as `DeviceGate.emptyBody()`. `respondFileInfo` and `respondInert` take the gate and the page and write
     * nothing else; their call sites and `respondOutgoing` are permitted anywhere in the `files` package. Without a page
     * the gate decides from its own visibility over the file's facts (docs/files.md §4: `fileUse`, `fileList`, `fileEntry`,
     * `fileNames`); `respondFileEntry` only calls those.
     */
    private val fileHelperCall = Regex("""\b(respondOutgoing|respondFileInfo|respondFileEntry|respondInert)\(""")

    /** Calls that write to a client; `respondError` is always gate-made, so its call sites need no listing. */
    private val writing = Regex("""\b(respond(?!Error\()[A-Za-z]*\(|writeFully\(|send\(Frame)""")

    @Test
    fun everyByteToADeviceGoesThroughTheGate() {
        assertTrue(sources.isDirectory, "run from the server module (sources at ${sources.absolutePath})")
        val unexpected = ArrayList<String>()
        val used = HashSet<Permitted>()
        for (file in sources.walkTopDown().filter { it.isFile && it.extension == "kt" }) {
            file.readLines().forEachIndexed { index, rawLine ->
                val line = rawLine.trim()
                if (line.startsWith("//") || line.startsWith("*") || line.startsWith("/*")) return@forEachIndexed
                if (!writing.containsMatchIn(line)) return@forEachIndexed
                val match = permitted.firstOrNull { it.file == file.name && line.startsWith(it.lineStart) }
                if (match != null) {
                    used += match
                    return@forEachIndexed
                }
                val identityCallOnly = file.parentFile.name == "accounts" && !writing.containsMatchIn(identityHelperCall.replace(line, ""))
                val workspaceCallOnly = file.parentFile.name == "workspaces" && !writing.containsMatchIn(workspaceHelperCall.replace(line, ""))
                val adminCallOnly = file.parentFile.name == "admin" && !writing.containsMatchIn(adminHelperCall.replace(line, ""))
                val linkCallOnly = file.parentFile.name == "links" && !writing.containsMatchIn(linkHelperCall.replace(line, ""))
                val mcpCallOnly = file.parentFile.name == "mcp" && !writing.containsMatchIn(mcpHelperCall.replace(line, ""))
                val fileCallOnly = file.parentFile.name == "files" && !writing.containsMatchIn(fileHelperCall.replace(line, ""))
                val inboxCallOnly = file.parentFile.name == "notifications" && !writing.containsMatchIn(inboxHelperCall.replace(line, ""))
                val publicSite = file.parentFile.name == "publish" && file.name == publicSiteFile
                val publishCallOnly = file.parentFile.name == "publish" && !publicSite && !writing.containsMatchIn(publishHelperCall.replace(line, ""))
                val permittedByPackage = identityCallOnly || workspaceCallOnly || adminCallOnly || linkCallOnly || mcpCallOnly || fileCallOnly ||
                    inboxCallOnly || publicSite || publishCallOnly
                if (!permittedByPackage) unexpected += "${file.name}:${index + 1}: $line"
            }
        }
        if (unexpected.isNotEmpty()) {
            fail("Bytes leave the server without DeviceGate (route them through it, or list them here with a reason):\n" + unexpected.joinToString("\n"))
        }
        val stale = permitted.filter { it !in used }
        assertTrue(stale.isEmpty(), "permitted paths that no longer exist: ${stale.map { "${it.file}: ${it.lineStart}" }}")
    }

    /** `Outgoing(…)` as a constructor call (not `respondOutgoing(`, not a parameter type). */
    private val constructor = Regex("""(?<![A-Za-z])Outgoing\(""")

    @Test
    fun onlyTheGateMakesOutgoingBytes() {
        val makers = sources.walkTopDown().filter { it.isFile && it.extension == "kt" && it.name != "DeviceGate.kt" }
            .flatMap { file -> file.readLines().mapIndexedNotNull { index, line -> if (constructor.containsMatchIn(line)) "${file.name}:${index + 1}" else null } }
            .toList()
        assertTrue(makers.isEmpty(), "Outgoing is constructed outside DeviceGate: $makers")
    }

    /** The identity code (accounts package) never touches a workspace: no sync service, gate, feed or content JSON. */
    @Test
    fun identityCodeCannotReachWorkspaceData() {
        val forbidden = listOf("SyncService", "DeviceGate", "FeedWriter", "streamFeed", "HikiJson", "Outgoing", "SERVER_DATABASE_FILE")
        val offenders = File(sources, "accounts").walkTopDown().filter { it.isFile && it.extension == "kt" }.flatMap { file ->
            file.readLines().mapIndexedNotNull { index, line ->
                val code = line.trim()
                if (code.startsWith("*") || code.startsWith("//") || code.startsWith("/*")) return@mapIndexedNotNull null
                forbidden.firstOrNull { it in code }?.let { "${file.name}:${index + 1}: $it" }
            }
        }.toList()
        assertTrue(File(sources, "accounts").isDirectory)
        assertTrue(offenders.isEmpty(), "identity code references workspace machinery: $offenders")
    }

    /**
     * The admin panel (A30: server admins never see page titles or text) reads workspaces only through counts: no gate, no
     * feed, no content JSON, no SQL on content tables. Backups copy databases as files (`VACUUM INTO`) and never read them.
     */
    @Test
    fun adminCodeCannotReadContent() {
        val forbidden = listOf("DeviceGate", "FeedWriter", "streamFeed", "HikiJson", "feedOf", "FROM pages", "FROM blocks", "FROM properties", "FROM operations", "Outgoing(")
        val offenders = File(sources, "admin").walkTopDown().filter { it.isFile && it.extension == "kt" }.flatMap { file ->
            file.readLines().mapIndexedNotNull { index, line ->
                val code = line.trim()
                if (code.startsWith("*") || code.startsWith("//") || code.startsWith("/*")) return@mapIndexedNotNull null
                forbidden.firstOrNull { it in code }?.let { "${file.name}:${index + 1}: $it" }
            }
        }.toList()
        assertTrue(File(sources, "admin").isDirectory)
        assertTrue(offenders.isEmpty(), "admin code references content machinery: $offenders")
    }

    /**
     * The public site's file ([publicSiteFile]) never reaches a workspace, a gate or a session: no sync service, no
     * workspace registry or opening, no principal, no content JSON. It reads `accounts.db`'s publish tables and the
     * blob store only (a missing blob is generated again by the `restore` callback the module passes in).
     */
    @Test
    fun publicSiteCodeCannotReachWorkspaces() {
        val forbidden = listOf(
            "SyncService", "DeviceGate", "FeedWriter", "streamFeed", "HikiJson", "Outgoing", "Workspaces", "OpenWorkspace", "withWorkspace",
            "registry", "visibilityOf", "hikiPrincipal", "Principal", "sessions",
        )
        val file = File(sources, "publish/$publicSiteFile")
        assertTrue(file.isFile, "the public site's routes are at ${file.path}")
        val offenders = file.readLines().mapIndexedNotNull { index, line ->
            val code = line.trim()
            if (code.startsWith("*") || code.startsWith("//") || code.startsWith("/*")) return@mapIndexedNotNull null
            forbidden.firstOrNull { it in code }?.let { "${file.name}:${index + 1}: $it" }
        }
        assertTrue(offenders.isEmpty(), "the public site references workspace or session machinery: $offenders")
    }

    @Test
    fun theFeedWriterCannotEncodeRowsItself() {
        val writer = File(sources, "FeedWriter.kt").readText()
        assertTrue("encodeToString" !in writer && "HikiJson" !in writer, "FeedWriter must emit only lines made by the gate")
    }
}
