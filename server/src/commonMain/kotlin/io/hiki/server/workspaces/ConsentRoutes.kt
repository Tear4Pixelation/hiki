package io.hiki.server.workspaces

import io.hiki.core.access.UserId
import io.hiki.core.accounts.AccessChangeResponse
import io.hiki.core.accounts.ConsentRefusals
import io.hiki.core.accounts.HiddenPage
import io.hiki.core.accounts.HiddenResponse
import io.hiki.core.accounts.HiddenWorkspace
import io.hiki.core.model.PageId
import io.hiki.core.model.isValidUuid
import io.hiki.core.sync.FeedScope
import io.hiki.core.sync.SyncErrors
import io.hiki.core.sync.feedVisibility
import io.hiki.server.LocalPrincipals
import io.hiki.server.Principal
import io.hiki.server.accounts.Accounts
import io.hiki.server.accounts.ConsentDirectory
import io.hiki.server.accounts.HiddenSet
import io.hiki.server.hikiPrincipal
import io.hiki.server.respondError
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentType
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put

/**
 * **The user's own consent state** (docs/accounts.md §7a GR5; ui-groups.md §5): Hide and Show of workspaces and of pages
 * shared with them as a guest, and "seen" for the New mark. It is the user's private choice: never audited, never in a
 * workspace file or anyone else's view, and it never grants or revokes anything.
 *
 * - **A hidden workspace** stays reachable (GR5: the server doesn't refuse it; a link or a direct open still works);
 *   `GET /workspaces` flags it `hidden`, the user's sockets get no nudges for it, and Show brings it back.
 * - **A hidden page** (only where the user is a guest) is **subtracted** from their feed (`feedVisibility(facts, tree,
 *   hidden)`): the workspace re-evaluates at once (a fresh snapshot: the page and what is reached only under it are
 *   purged from their devices; Show backfills it).
 * - Every change raises the set's version and sends `{"me":{"hiddenChanged":<version>}}` to the user's sockets.
 */
class Consent(private val workspaces: Workspaces, private val accounts: Accounts) {
    private val directory: ConsentDirectory get() = accounts.consent

    /** `GET /api/v1/me/hidden`. */
    suspend fun hidden(userId: UserId): HiddenResponse = responseOf(userId, directory.ensureLoaded()[userId] ?: HiddenSet.EMPTY)

    private suspend fun responseOf(userId: UserId, set: HiddenSet): HiddenResponse {
        val workspacesHidden = set.workspaces.map { (workspaceId, at) ->
            val name = accounts.workspaces.registered(workspaceId)?.name?.takeIf { accounts.workspaces.isListed(userId, workspaceId) }
            HiddenWorkspace(workspaceId, name, at.toEpochMilliseconds())
        }.sortedBy { it.name?.lowercase() ?: "" }
        val pages = set.pages.flatMap { (workspaceId, pages) -> pages.map { (pageId, at) -> HiddenPage(workspaceId, pageId, at.toEpochMilliseconds()) } }
        return HiddenResponse(workspacesHidden, pages, set.version)
    }

    /**
     * `PUT`/`DELETE /api/v1/me/hidden/workspaces/{id}`: a workspace the user reaches (listed for them), never their own
     * personal workspace (`ownWorkspace`). Showing needs no relation (a workspace they no longer reach leaves the list).
     */
    suspend fun setWorkspaceHidden(userId: UserId, workspaceId: String, hidden: Boolean): OrgResult<HiddenResponse> {
        if (hidden) {
            val registered = accounts.workspaces.registered(workspaceId) ?: return OrgResult.NotFound
            if (!accounts.workspaces.isListed(userId, workspaceId)) return OrgResult.NotFound
            if (registered.ownerKind == "user" && registered.ownerId == userId.value) return OrgResult.NotPossible(ConsentRefusals.OWN_WORKSPACE)
        } else if (!directory.hiddenOf(userId).hidesWorkspace(workspaceId)) {
            return OrgResult.Done(hidden(userId))
        }
        val before = directory.hiddenOf(userId).version
        val set = directory.setWorkspaceHidden(userId, workspaceId, hidden)
        if (set.version != before) workspaces.onHiddenChanged(LocalPrincipals.userKey(userId.value), set.version, workspaceId.takeIf { hidden })
        return OrgResult.Done(responseOf(userId, set))
    }

    /**
     * `PUT`/`DELETE /api/v1/me/hidden/pages/{workspaceId}/{pageId}`: only a page the user sees as a **guest** (no role in
     * that workspace: members find shared pages in their tree, §5.4, `notAGuestPage`); a page they can't see is 404. The
     * workspace re-evaluates in order, so the subtraction (or the backfill) reaches their devices at once.
     */
    suspend fun setPageHidden(userId: UserId, workspaceId: String, pageId: PageId, hidden: Boolean): OrgResult<HiddenResponse> {
        directory.ensureLoaded()
        val alreadyHidden = pageId.value in directory.hiddenOf(userId).pagesIn(workspaceId)
        if (!hidden && !alreadyHidden) return OrgResult.Done(hidden(userId))
        if (hidden && !alreadyHidden) {
            val key = LocalPrincipals.userKey(userId.value)
            val check = workspaces.registry.withWorkspace(workspaceId) { open ->
                val tree = open.service.accessSnapshot.tree
                val facts = open.principals.factsOf(key, tree.access, tree.settings)
                val visible = feedVisibility(facts, tree)
                when {
                    !visible.admits(FeedScope.page(pageId)) -> OrgResult.NotFound
                    visible.role != null -> OrgResult.NotPossible(ConsentRefusals.NOT_A_GUEST_PAGE)
                    else -> null
                }
            }
            when (check) {
                is WorkspaceUse.Done -> check.value?.let { return it }
                else -> return OrgResult.NotFound
            }
        }
        val set = directory.setPageHidden(userId, workspaceId, pageId.value, hidden)
        // A fresh snapshot: the user's feed drops (or gets back) the page, devices are nudged, open pages get `lost`.
        workspaces.registry.withWorkspace(workspaceId) { open -> open.service.refreshPrincipals() }
        workspaces.onHiddenChanged(LocalPrincipals.userKey(userId.value), set.version, null)
        return OrgResult.Done(responseOf(userId, set))
    }

    /** `POST /api/v1/me/seen/workspaces/{id}`: opening it, Got it (a workspace the user doesn't reach is 404). */
    suspend fun seenWorkspace(userId: UserId, workspaceId: String): OrgResult<Unit> {
        if (!accounts.workspaces.isListed(userId, workspaceId)) return OrgResult.NotFound
        directory.markSeen(userId, ConsentDirectory.KIND_WORKSPACE, workspaceId)
        return OrgResult.Done(Unit)
    }

    /** `POST /api/v1/me/seen/pages/{workspaceId}/{pageId}`: a page shared with the user, opened or Got it. */
    suspend fun seenPage(userId: UserId, workspaceId: String, pageId: PageId): OrgResult<Unit> {
        val key = LocalPrincipals.userKey(userId.value)
        val visible = workspaces.registry.withWorkspace(workspaceId) { open -> open.service.visibilityOf(key).admits(FeedScope.page(pageId)) }
        if ((visible as? WorkspaceUse.Done)?.value != true) return OrgResult.NotFound
        directory.markSeen(userId, ConsentDirectory.KIND_PAGE, workspaceId, pageId.value)
        return OrgResult.Done(Unit)
    }
}

/**
 * The consent routes (hosted mode, signed-in users only; link sessions and the local token get 404):
 *
 * | Route | Answers |
 * |---|---|
 * | `GET /api/v1/me/hidden` | `HiddenResponse` |
 * | `PUT`/`DELETE /api/v1/me/hidden/workspaces/{workspaceId}` | `HiddenResponse`; 404 unknown or not reached; 409 `ownWorkspace` |
 * | `PUT`/`DELETE /api/v1/me/hidden/pages/{workspaceId}/{pageId}` | `HiddenResponse`; 404 not visible; 409 `notAGuestPage` |
 * | `POST /api/v1/me/seen/workspaces/{workspaceId}`, `POST /api/v1/me/seen/pages/{workspaceId}/{pageId}` | `{applied}`; 404 |
 */
internal fun Route.consentRoutes(consent: Consent) {
    get(ME_HIDDEN_PATH) {
        val user = call.consentUser() ?: return@get
        call.respondWorkspaceJson(HiddenResponse.serializer(), consent.hidden(user))
    }
    for (hide in listOf(true, false)) {
        val workspaceRoute: suspend ApplicationCall.() -> Unit = {
            val user = consentUser()?.takeIf { !hide || jsonBody() }
            val workspaceId = parameters["workspaceId"]?.takeIf(::isValidUuid)
            if (user != null) {
                if (workspaceId == null) respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                else respondOrg(HiddenResponse.serializer(), consent.setWorkspaceHidden(user, workspaceId, hide))
            }
        }
        val pageRoute: suspend ApplicationCall.() -> Unit = {
            val user = consentUser()?.takeIf { !hide || jsonBody() }
            val workspaceId = parameters["workspaceId"]?.takeIf(::isValidUuid)
            val pageId = parameters["pageId"]?.takeIf(::isValidUuid)?.let(::PageId)
            if (user != null) {
                if (workspaceId == null || pageId == null) respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
                else respondOrg(HiddenResponse.serializer(), consent.setPageHidden(user, workspaceId, pageId, hide))
            }
        }
        if (hide) {
            put("$ME_HIDDEN_PATH/workspaces/{workspaceId}") { call.workspaceRoute() }
            put("$ME_HIDDEN_PATH/pages/{workspaceId}/{pageId}") { call.pageRoute() }
        } else {
            delete("$ME_HIDDEN_PATH/workspaces/{workspaceId}") { call.workspaceRoute() }
            delete("$ME_HIDDEN_PATH/pages/{workspaceId}/{pageId}") { call.pageRoute() }
        }
    }
    post("$ME_SEEN_PATH/workspaces/{workspaceId}") {
        val user = call.consentUser() ?: return@post
        if (!call.jsonBody()) return@post
        val workspaceId = call.parameters["workspaceId"]?.takeIf(::isValidUuid) ?: return@post call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        call.answerSeen(consent.seenWorkspace(user, workspaceId))
    }
    post("$ME_SEEN_PATH/pages/{workspaceId}/{pageId}") {
        val user = call.consentUser() ?: return@post
        if (!call.jsonBody()) return@post
        val workspaceId = call.parameters["workspaceId"]?.takeIf(::isValidUuid)
        val pageId = call.parameters["pageId"]?.takeIf(::isValidUuid)?.let(::PageId)
        if (workspaceId == null || pageId == null) return@post call.respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
        call.answerSeen(consent.seenPage(user, workspaceId, pageId))
    }
}

/** `/api/v1/me/hidden`. */
const val ME_HIDDEN_PATH: String = "/api/v1/me/hidden"

/** `/api/v1/me/seen`. */
const val ME_SEEN_PATH: String = "/api/v1/me/seen"

private suspend fun ApplicationCall.consentUser(): UserId? {
    val user = (hikiPrincipal as? Principal.User)?.userId
    if (user == null) respondError(HttpStatusCode.NotFound, SyncErrors.NOT_FOUND)
    return user
}

/**
 * True for a JSON request (`PUT`/`POST` with `Content-Type: application/json`, a body of `{}`); else 415 `jsonRequired`:
 * a cross-site form can't send JSON (A35 suite 8), so these writes can't be forged by a form.
 */
internal suspend fun ApplicationCall.jsonBody(): Boolean {
    if (request.contentType().match(io.ktor.http.ContentType.Application.Json)) return true
    respondError(HttpStatusCode.UnsupportedMediaType, "jsonRequired")
    return false
}

private suspend fun ApplicationCall.answerSeen(result: OrgResult<Unit>) {
    if (result is OrgResult.Done) respondWorkspaceJson(AccessChangeResponse.serializer(), AccessChangeResponse()) else respondOrgFailure(result)
}
