package io.hiki.app.sharing

import io.hiki.core.accounts.AccessChangeResponse
import io.hiki.core.accounts.AccessCommandBody
import io.hiki.core.accounts.AccessCommandKinds
import io.hiki.core.accounts.AddAgentRefusals
import io.hiki.core.accounts.EntrySourceRef
import io.hiki.core.accounts.ShareAgentsRow
import io.hiki.core.accounts.AccessCommandsRequest
import io.hiki.core.accounts.AccessExplanationResponse
import io.hiki.core.accounts.AccessPreviewResponse
import io.hiki.core.accounts.CreateLinkRequest
import io.hiki.core.accounts.LinkAddressResponse
import io.hiki.core.accounts.LinkSessionNameRequest
import io.hiki.core.accounts.LinkSessionResponse
import io.hiki.core.accounts.LinkSummary
import io.hiki.core.accounts.PeopleResponse
import io.hiki.core.accounts.ShareDialogResponse
import io.hiki.core.accounts.SharedWithMeResponse
import io.hiki.core.accounts.SubjectKinds
import io.hiki.core.accounts.SubjectRef
import io.hiki.core.accounts.TypeShareDialogResponse
import io.hiki.core.accounts.UpdateLinkRequest
import io.hiki.core.accounts.ViewAsResponse
import io.hiki.core.sync.SyncApi
import io.hiki.storage.accounts.AccountApiResult
import io.hiki.storage.accounts.AccountHttpApi
import io.ktor.http.HttpMethod
import io.ktor.http.encodeURLParameter
import io.ktor.http.encodeURLPathPart
import kotlinx.coroutines.sync.withLock

/**
 * The real [ShareBackend] (M8.5): the server's share API (docs/accounts.md §11.3, ui-share.md §6) for one workspace,
 * through the account's [AccountHttpApi] (its app session, or the web app's cookie). [onSignedOut] runs when the
 * server says the session ended (the account backend's signed-out flow takes over).
 *
 * Every path is built from ids the screens got from the server; nothing is sent "as" another principal (View as is a
 * read the server bounds to the caller's visibility).
 */
class HttpShareBackend(
    override val workspaceId: String,
    private val api: AccountHttpApi,
    private val onSignedOut: suspend () -> Unit = {},
) : ShareBackend {
    private val base: String get() = SyncApi.workspacePath(workspaceId.encodeURLPathPart())

    private suspend fun <Value> answer(result: AccountApiResult<Value>): ShareCall<Value> = when (result) {
        is AccountApiResult.Success -> ShareCall.Ok(result.value)
        is AccountApiResult.SessionEnded -> {
            onSignedOut()
            ShareCall.SignedOut
        }
        is AccountApiResult.Refused -> when {
            result.status == 404 -> ShareCall.NotFound
            result.status == 429 -> ShareCall.RateLimited(result.retryAfterSeconds ?: 60)
            else -> ShareCall.Refused(result.error ?: "notPossible", result.reason)
        }
        is AccountApiResult.Unreachable -> ShareCall.Offline
    }

    private fun <Value> ShareCall<Value>.ignoringValue(): ShareCall<Unit> = when (this) {
        is ShareCall.Ok -> ShareCall.Ok(Unit)
        is ShareCall.Refused -> this
        ShareCall.NotFound -> ShareCall.NotFound
        ShareCall.Offline -> ShareCall.Offline
        ShareCall.SignedOut -> ShareCall.SignedOut
        is ShareCall.RateLimited -> this
    }

    override suspend fun shareDialog(pageId: String): ShareCall<ShareDialogResponse> =
        answer(api.getJson("$base/pages/${pageId.encodeURLPathPart()}/share", ShareDialogResponse.serializer()))

    override suspend fun people(query: String): ShareCall<PeopleResponse> {
        if (query.isBlank()) return ShareCall.Ok(PeopleResponse(emptyList()))
        return answer(api.getJson("$base/people?query=${query.trim().removePrefix("@").encodeURLParameter()}", PeopleResponse.serializer()))
    }

    override suspend fun userNames(userIds: Collection<String>): ShareCall<io.hiki.core.accounts.UserNamesResponse> {
        if (userIds.isEmpty()) return ShareCall.Ok(io.hiki.core.accounts.UserNamesResponse())
        val ids = userIds.take(io.hiki.core.accounts.UserNamesResponse.MAX_IDS).joinToString(",") { it.encodeURLParameter() }
        return answer(api.getJson("$base/names?ids=$ids", io.hiki.core.accounts.UserNamesResponse.serializer()))
    }

    override suspend fun explain(pageId: String, subject: SubjectRef?): ShareCall<AccessExplanationResponse> {
        val parameter = when (subject?.kind) {
            null -> "me"
            SubjectKinds.ORG_MEMBERS -> "orgMembers"
            else -> "${subject.kind}:${subject.id.orEmpty()}"
        }
        return answer(api.getJson("$base/pages/${pageId.encodeURLPathPart()}/access/explain?subject=${parameter.encodeURLParameter()}", AccessExplanationResponse.serializer()))
    }

    override suspend fun preview(commands: List<AccessCommandBody>): ShareCall<AccessPreviewResponse> = answer(
        api.sendJson(HttpMethod.Post, "$base/access/preview-commands", AccessCommandsRequest.serializer(), AccessCommandsRequest(commands), AccessPreviewResponse.serializer()),
    )

    override suspend fun apply(commands: List<AccessCommandBody>): ShareCall<Unit> = answer(
        api.sendJson(HttpMethod.Post, "$base/access/commands", AccessCommandsRequest.serializer(), AccessCommandsRequest(commands), AccessChangeResponse.serializer()),
    ).ignoringValue()

    override suspend fun createLink(request: CreateLinkRequest): ShareCall<LinkAddressResponse> = answer(
        api.sendJson(HttpMethod.Post, "$base/links", CreateLinkRequest.serializer(), request, LinkAddressResponse.serializer()),
    )

    override suspend fun updateLink(linkId: String, request: UpdateLinkRequest): ShareCall<LinkSummary> = answer(
        api.sendJson(HttpMethod.Patch, "$base/links/${linkId.encodeURLPathPart()}", UpdateLinkRequest.serializer(), request, LinkSummary.serializer()),
    )

    override suspend fun resetLink(linkId: String): ShareCall<LinkAddressResponse> = answer(
        api.sendJson<Unit, LinkAddressResponse>(HttpMethod.Post, "$base/links/${linkId.encodeURLPathPart()}/reset", null, null, LinkAddressResponse.serializer()),
    )

    override suspend fun revokeLink(linkId: String): ShareCall<Unit> = answer(
        api.sendJson<Unit, AccessChangeResponse>(HttpMethod.Delete, "$base/links/${linkId.encodeURLPathPart()}", null, null, AccessChangeResponse.serializer()),
    ).ignoringValue()

    override suspend fun restoreLink(linkId: String): ShareCall<LinkSummary> = answer(
        api.sendJson<Unit, LinkSummary>(HttpMethod.Post, "$base/links/${linkId.encodeURLPathPart()}/restore", null, null, LinkSummary.serializer()),
    )

    override suspend fun linkAddress(linkId: String): ShareCall<LinkAddressResponse> =
        answer(api.getJson("$base/links/${linkId.encodeURLPathPart()}/address", LinkAddressResponse.serializer()))

    override suspend fun viewAs(pageId: String, subject: String): ShareCall<ViewAsResponse> {
        return answer(
            api.getJson("$base/access/preview?pageId=${pageId.encodeURLParameter()}&subject=${subject.encodeURLParameter()}", ViewAsResponse.serializer()),
        )
    }

    override suspend fun typeShareDialog(typeId: String): ShareCall<TypeShareDialogResponse> =
        answer(api.getJson("$base/types/${typeId.encodeURLPathPart()}/share", TypeShareDialogResponse.serializer()))

    override suspend fun workspaceLinks(): ShareCall<io.hiki.core.accounts.WorkspaceLinksResponse> =
        answer(api.getJson("$base/links/overview", io.hiki.core.accounts.WorkspaceLinksResponse.serializer()))

    override suspend fun templateTargets(): ShareCall<io.hiki.core.accounts.TemplateTargetsResponse> =
        answer(api.getJson(TEMPLATE_TARGETS_PATH, io.hiki.core.accounts.TemplateTargetsResponse.serializer()))

    override suspend fun importTypeTemplate(typeId: String, request: io.hiki.core.accounts.TemplateImportRequest): ShareCall<io.hiki.core.accounts.TemplateImportResponse> = answer(
        api.sendJson(
            HttpMethod.Post, "$base/types/${typeId.encodeURLPathPart()}/template/import",
            io.hiki.core.accounts.TemplateImportRequest.serializer(), request, io.hiki.core.accounts.TemplateImportResponse.serializer(),
        ),
    )

    // ---- M9.4 agents (ui-agents.md §3; core `AgentWire.kt`) ----
    // The share dialog's answer carries the page's agents, its Agents row, the caller's own agents and why they can't
    // add any; entries go through the access commands with the `agent` / `agents` subjects. There is no explain route
    // for agents: an agent row's why comes from the row itself.

    /** The caller's agents API on the same server (New agent, and the key counts of Add agent's menu). */
    private val accountAgents = io.hiki.app.agents.HttpAgentsBackend(api, onSignedOut)

    /** `GET …/pages/{pageId}/share` mapped onto the agents parts; the menu's key counts from the account's agents. */
    override suspend fun pageAgents(pageId: String): ShareCall<PageAgents> {
        val response = when (val call = shareDialog(pageId)) {
            is ShareCall.Ok -> call.value
            else -> return call.ignoringValue().asFailure()
        }
        val mine = if (response.myAgents.isEmpty()) null else accountAgents.agents().valueOrNull()?.agents
        return ShareCall.Ok(pageAgentsOf(response, mine))
    }

    override suspend fun setAgentLevel(pageId: String, agentId: String, level: String?): ShareCall<Unit> =
        apply(listOf(AccessCommandBody(AccessCommandKinds.SET_ENTRY, SubjectRef(SubjectKinds.AGENT, agentId), pageId = pageId, level = level)))

    override suspend fun setAgentsRow(pageId: String, level: String?): ShareCall<Unit> =
        apply(listOf(AccessCommandBody(AccessCommandKinds.SET_ENTRY, SubjectRef(SubjectKinds.AGENTS), pageId = pageId, level = level)))

    /** Built from the agent's row of the share dialog (its own why fields); [ShareCall.NotFound] when it has none here. */
    override suspend fun explainAgent(pageId: String, agentId: String): ShareCall<AgentExplanation> {
        val response = when (val call = shareDialog(pageId)) {
            is ShareCall.Ok -> call.value
            else -> return call.ignoringValue().asFailure()
        }
        return agentExplanationOf(response, agentId)?.let { ShareCall.Ok(it) } ?: ShareCall.NotFound
    }

    override suspend fun createAgent(name: String): ShareCall<io.hiki.app.agents.CreatedAgent> = accountAgents.createAgent(name)

    override suspend fun createGuestInvite(request: io.hiki.core.accounts.CreateGuestInviteRequest): ShareCall<io.hiki.core.accounts.GuestInviteCreated> = answer(
        api.sendJson(
            HttpMethod.Post, "${SyncApi.PREFIX}/guest-invites",
            io.hiki.core.accounts.CreateGuestInviteRequest.serializer(), request, io.hiki.core.accounts.GuestInviteCreated.serializer(),
        ),
    )

    private fun <Value> ShareCall<Unit>.asFailure(): ShareCall<Value> = when (this) {
        is ShareCall.Ok -> ShareCall.NotFound
        is ShareCall.Refused -> this
        ShareCall.NotFound -> ShareCall.NotFound
        ShareCall.Offline -> ShareCall.Offline
        ShareCall.SignedOut -> ShareCall.SignedOut
        is ShareCall.RateLimited -> this
    }
}

/** Where an entry is set, as the agents models say it: null here, else the page ([HIDDEN_PARENT_PAGE] when hidden). */
private fun viaPageOf(source: EntrySourceRef?): String? = if (source?.inherited == true) source.pageId ?: HIDDEN_PARENT_PAGE else null

/** The page's Agents row: [ShareAgentsRow.level] null is no cap anywhere, which reads Can edit. */
internal fun agentsRowStateOf(row: ShareAgentsRow): AgentsRowState = AgentsRowState(
    level = row.level ?: WireLevels.EDIT,
    viaPageId = viaPageOf(row.source),
    changedHere = row.changedHere,
    setHere = row.level != null && row.source?.inherited == false,
)

/** Add agent's refusal (core `AddAgentRefusals`) as the dialog's [AgentBlocks]. */
internal fun addAgentBlockOf(refusal: String?): String? = when (refusal) {
    null -> null
    AddAgentRefusals.AGENTS_OFF_HERE -> AgentBlocks.AGENTS_OFF
    else -> AgentBlocks.NO_PERMISSION
}

/**
 * The agents parts of a share dialog's answer: agent rows (an own No access entry hides its row, as Remove on an
 * inherited agent does), the Agents row (none in a personal workspace), the caller's agents for Add agent ([mine]: the
 * account's list for key counts and last use; null leaves them unknown) and why the caller can't add any here.
 */
internal fun pageAgentsOf(response: ShareDialogResponse, mine: List<io.hiki.app.agents.AgentSummary>?): PageAgents {
    val agentsOff = response.agentsRow?.level == WireLevels.NONE
    return PageAgents(
        agents = response.agents.filter { it.level != WireLevels.NONE }.map { row ->
            PageAgentRow(
                agentId = row.agentId,
                name = row.name,
                ownerUserId = row.ownerUserId,
                ownerName = row.ownerName,
                yours = row.yours,
                level = row.effectiveLevel,
                grantLevel = row.level,
                viaPageId = viaPageOf(row.source),
                agentsOff = agentsOff || (row.cappedByAgentsRow && row.effectiveLevel == WireLevels.NONE),
                editable = row.editable == null,
            )
        },
        agentsRow = response.agentsRow?.let(::agentsRowStateOf),
        mine = response.myAgents.map { choice ->
            val summary = mine?.firstOrNull { it.agentId == choice.agentId }
            MyAgent(choice.agentId, choice.name, summary?.keyCount, summary?.lastUsedAt, here = choice.here)
        },
        addBlocked = addAgentBlockOf(response.addAgentRefusal),
        mcpUrl = "",
    )
}

/** An agent row's why from its own fields (no explain route for agents); null when [agentId] has no row here. */
internal fun agentExplanationOf(response: ShareDialogResponse, agentId: String): AgentExplanation? {
    val row = response.agents.firstOrNull { it.agentId == agentId } ?: return null
    return AgentExplanation(
        level = row.effectiveLevel,
        grantLevel = row.level,
        grantViaPageId = viaPageOf(row.source),
        grantSetByName = null,
        grantSetAt = null,
        ownerName = row.ownerName,
        ownerIsYou = row.yours,
        ownerLevel = row.ownerLevel,
        agentsRow = response.agentsRow?.let(::agentsRowStateOf),
    )
}

/**
 * The real [LinkSessionBackend] (M8.5, A25): the scoped web app's start and the anonymous holder's name, and the
 * signed-in user's kept links, on the server of [api]. [linkId] is the `/s/l/<linkId>` of the address, for a signed-in
 * holder (an anonymous session knows its link itself).
 */
class HttpLinkSessionBackend(private val api: AccountHttpApi, private val linkId: String? = null) : LinkSessionBackend {
    private suspend fun <Value> answer(result: AccountApiResult<Value>): ShareCall<Value> = when (result) {
        is AccountApiResult.Success -> ShareCall.Ok(result.value)
        is AccountApiResult.SessionEnded -> ShareCall.SignedOut
        is AccountApiResult.Refused -> when (result.status) {
            404 -> ShareCall.NotFound
            429 -> ShareCall.RateLimited(result.retryAfterSeconds ?: 60)
            else -> ShareCall.Refused(result.error ?: "notPossible", result.reason)
        }
        is AccountApiResult.Unreachable -> ShareCall.Offline
    }

    override suspend fun linkSession(): ShareCall<LinkSessionResponse> {
        val query = linkId?.let { "?linkId=${it.encodeURLParameter()}" }.orEmpty()
        return answer(api.getJson("${SyncApi.PREFIX}/link-session$query", LinkSessionResponse.serializer()))
    }

    override suspend fun setDisplayName(name: String): ShareCall<Unit> = when (
        val result = answer(api.sendJson(HttpMethod.Patch, "${SyncApi.PREFIX}/link-session", LinkSessionNameRequest.serializer(), LinkSessionNameRequest(name), LinkSessionResponse.serializer()))
    ) {
        is ShareCall.Ok -> ShareCall.Ok(Unit)
        is ShareCall.Refused -> result
        ShareCall.NotFound -> ShareCall.NotFound
        ShareCall.Offline -> ShareCall.Offline
        ShareCall.SignedOut -> ShareCall.SignedOut
        is ShareCall.RateLimited -> result
    }

    override suspend fun sharedWithMe(): ShareCall<SharedWithMeResponse> =
        answer(api.getJson("${SyncApi.PREFIX}/shared-with-me", SharedWithMeResponse.serializer()))

    override suspend fun forgetKeptLink(linkId: String): ShareCall<Unit> = when (
        val result = answer(api.sendJson<Unit, AccessChangeResponse>(HttpMethod.Delete, "${SyncApi.PREFIX}/links/${linkId.encodeURLPathPart()}/keep", null, null, AccessChangeResponse.serializer()))
    ) {
        is ShareCall.Ok -> ShareCall.Ok(Unit)
        is ShareCall.Refused -> result
        ShareCall.NotFound -> ShareCall.NotFound
        ShareCall.Offline -> ShareCall.Offline
        ShareCall.SignedOut -> ShareCall.SignedOut
        is ShareCall.RateLimited -> result
    }
}

/**
 * A [ShareBackend] resolved on first use by [resolver] (the account backend's `shareBackend` is suspend): every call
 * waits for it and answers [ShareCall.NotFound] when there is none (a server without accounts).
 */
class LazyShareBackend(override val workspaceId: String, private val resolver: suspend () -> ShareBackend?) : ShareBackend {
    private val mutex = kotlinx.coroutines.sync.Mutex()
    private var resolved: ShareBackend? = null
    private var tried = false

    /** The real backend, or null when this workspace's server has no accounts (Share is hidden there). */
    suspend fun resolve(): ShareBackend? = mutex.withLock {
        if (!tried) {
            resolved = resolver()
            tried = resolved != null
        }
        resolved
    }

    private suspend inline fun <Value> on(call: (ShareBackend) -> ShareCall<Value>): ShareCall<Value> =
        resolve()?.let(call) ?: ShareCall.NotFound

    override suspend fun shareDialog(pageId: String) = on { it.shareDialog(pageId) }
    override suspend fun people(query: String) = on { it.people(query) }
    override suspend fun explain(pageId: String, subject: SubjectRef?) = on { it.explain(pageId, subject) }
    override suspend fun preview(commands: List<AccessCommandBody>) = on { it.preview(commands) }
    override suspend fun apply(commands: List<AccessCommandBody>) = on { it.apply(commands) }
    override suspend fun createLink(request: CreateLinkRequest) = on { it.createLink(request) }
    override suspend fun updateLink(linkId: String, request: UpdateLinkRequest) = on { it.updateLink(linkId, request) }
    override suspend fun resetLink(linkId: String) = on { it.resetLink(linkId) }
    override suspend fun revokeLink(linkId: String) = on { it.revokeLink(linkId) }
    override suspend fun restoreLink(linkId: String) = on { it.restoreLink(linkId) }
    override suspend fun linkAddress(linkId: String) = on { it.linkAddress(linkId) }
    override suspend fun viewAs(pageId: String, subject: String) = on { it.viewAs(pageId, subject) }
    override suspend fun typeShareDialog(typeId: String) = on { it.typeShareDialog(typeId) }
    override suspend fun workspaceLinks() = on { it.workspaceLinks() }
    override suspend fun templateTargets() = on { it.templateTargets() }
    override suspend fun importTypeTemplate(typeId: String, request: io.hiki.core.accounts.TemplateImportRequest) = on { it.importTypeTemplate(typeId, request) }
    override suspend fun pageAgents(pageId: String) = on { it.pageAgents(pageId) }
    override suspend fun setAgentLevel(pageId: String, agentId: String, level: String?) = on { it.setAgentLevel(pageId, agentId, level) }
    override suspend fun setAgentsRow(pageId: String, level: String?) = on { it.setAgentsRow(pageId, level) }
    override suspend fun explainAgent(pageId: String, agentId: String) = on { it.explainAgent(pageId, agentId) }
    override suspend fun createAgent(name: String) = on { it.createAgent(name) }
    override suspend fun createGuestInvite(request: io.hiki.core.accounts.CreateGuestInviteRequest) = on { it.createGuestInvite(request) }
}

/**
 * The real [ShellSharing] of a workspace on a hosted server (M8.5): the share API through [accountBackend] for
 * [accountKey], the Share button from the device's own `AccessPolicy` (offline-first: no server call to decide), and
 * Copy through [copy] (the platform clipboard). Servers without accounts (the built-in one, local-mode servers) get no
 * Share button: [capabilities] answers null there.
 */
class HostedShellSharing(
    internal val accountBackend: io.hiki.app.accounts.HikiAccountBackend,
    internal val accountKey: String,
    workspaceId: String,
    override val workspaceName: String,
    override val serverName: String,
    private val sync: io.hiki.app.sync.SessionSync?,
    private val copy: (String) -> Unit,
    /** The open session's gatherer (`HikiSession.publishGatherer`): the Publish tab (docs/publish.md); null hides it. */
    publishGatherer: io.hiki.app.publish.PublishGatherer? = null,
) : ShellSharing {
    private val lazy = LazyShareBackend(workspaceId) { accountBackend.shareBackend(accountKey, workspaceId) }
    override val backend: ShareBackend get() = lazy

    override val publishBackend: io.hiki.app.publish.PublishBackend? = publishGatherer?.let { gatherer ->
        io.hiki.app.publish.LazyPublishBackend(workspaceId) { accountBackend.publishBackend(accountKey, workspaceId, gatherer) }
    }

    override suspend fun capabilities(pageId: String): io.hiki.core.access.PageCapabilities? {
        if (lazy.resolve() == null) return null
        return sync?.accessPolicy()?.capabilitiesOn(io.hiki.core.model.PageId(pageId))
    }

    override fun copyText(text: String) = copy(text)

    override fun inviteCommands(): InviteCommands? = accountBackend.inviteCommands(accountKey)
}
