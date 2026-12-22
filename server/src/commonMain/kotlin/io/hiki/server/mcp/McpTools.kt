package io.hiki.server.mcp

import io.hiki.core.access.AgentId
import io.hiki.core.accounts.OAuthScopes
import io.hiki.core.model.DeviceId
import io.hiki.core.model.OperationId
import io.hiki.core.model.derivedUuid
import io.hiki.core.operations.Change
import io.hiki.core.operations.Operation
import io.hiki.core.operations.OperationLimits
import io.hiki.core.operations.RejectionReason
import io.hiki.core.sync.PushResult
import io.hiki.server.DosLimits
import io.hiki.server.Principal
import io.hiki.server.accounts.Accounts
import io.hiki.server.accounts.Actor
import io.hiki.server.crypto.sha256
import io.hiki.server.crypto.toHex
import io.hiki.server.workspaces.AgentService
import io.hiki.server.workspaces.StorageQuotas
import io.hiki.server.workspaces.Workspaces
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import io.hiki.server.MonotonicClock

/**
 * **The MCP tools of one server** (M9.5, docs/accounts.md "MCP"; research/mcp-practices.md §4–§7). An agent's call:
 *
 * 1. The arguments are read strictly ([McpArguments]; `-32602` for an unknown name or a wrong JSON type).
 * 2. Its rate limit (`DosLimits`: reads and writes per agent a minute); refused as an `isError` result with `retry_after`.
 * 3. The tool runs within [CALL_TIMEOUT], resolving the agent's access per call ([McpPlaces]): its own grants and the
 *    Agents rows, capped at its owner's access and at Edit. A page it can't read reads exactly like a missing page.
 * 4. Writes are ordinary operations pushed through the workspace's writer as the agent's principal (`a:<agentId>`), so
 *    `WriterAuthorizer` checks every change like any client's (the owner cap included) and the log names the agent as
 *    their author. No hard deletes: blocks go to their page's history, pages are never deleted.
 *    Images (`upload_image`, `read_image`, [McpFileTools]) go through the workspace's file store with the same checks as
 *    the file routes.
 * 5. One audit event per call ([audit]): agent, owner, key, tool, target, outcome, latency, a hash of the arguments
 *    and the client's name. Never the key, never content.
 *
 * Holds no state per agent beyond [writeLocks] (bounded): the endpoint is stateless.
 */
internal class McpTools(
    internal val accounts: Accounts,
    workspaces: Workspaces,
    internal val agentService: AgentService,
    internal val dosLimits: DosLimits?,
    internal val quotas: StorageQuotas?,
    internal val handles: McpHandles,
    internal val clock: Clock,
    private val audit: suspend (Actor.Agent, String, String?, String?, Map<String, String>) -> Unit,
) {
    internal val places = McpPlaces(accounts, workspaces)
    private val readTools = McpReadTools(this)
    internal val writeTools = McpWriteTools(this)
    private val fileTools = McpFileTools(this)
    private val databaseTools = McpDatabaseTools(this)
    internal val commentTools = McpCommentTools(this)
    internal val typeTools = McpTypeTools(this)
    internal val iterationTools = McpIterationTools(this)
    private val inboxTools = McpInboxTools(accounts, clock)

    /** One mutex per agent and workspace: an agent's operations get their device sequence one at a time. */
    private val writeLocks = HashMap<String, Mutex>()
    private val writeLocksGuard = Mutex()

    /** The [McpToolHost] of one request by [agent]. */
    fun host(agent: Principal.Agent): McpToolHost = object : McpToolHost {
        override fun tools(): List<JsonObject> = McpToolCatalog.allTools

        override suspend fun sessionStarted() = inboxTools.sessionStarted(agent)

        override suspend fun admitProtocolRequest(): Long? =
            dosLimits?.takeMcpRead(agentKey(agent))?.let { it.inWholeSeconds.coerceAtLeast(1) }

        override suspend fun callTool(name: String, arguments: JsonObject, context: McpCallContext): JsonObject =
            call(agent, name, arguments, context)
    }

    private suspend fun call(agent: Principal.Agent, name: String, arguments: JsonObject, context: McpCallContext): JsonObject {
        if (name !in McpToolCatalog.argumentNames) {
            throw McpProtocolException(McpErrorCodes.INVALID_PARAMS, "Unknown tool: ${name.take(64)}. Call tools/list for the tools.")
        }
        val reader = McpArguments(name, arguments)
        val started = MonotonicClock.now()
        val target = McpTarget()
        val isWrite = name in McpToolCatalog.WRITE_TOOLS
        // M9.8: a token with `hiki:read` only never writes: the spec's 403 `insufficient_scope`, so the client can step up.
        if (isWrite && agent.readOnly) {
            throw McpInsufficientScopeException(
                OAuthScopes.WRITE,
                "Insufficient scope: $name makes changes, and this connection may only read. Connect again and allow it to make changes ($SCOPE_WRITE_HINT).",
            )
        }
        val wait = if (isWrite) dosLimits?.takeMcpWrite(agentKey(agent)) else dosLimits?.takeMcpRead(agentKey(agent))
        val result = if (wait != null) {
            val seconds = wait.inWholeSeconds.coerceAtLeast(1)
            McpResults.error("Too many ${if (isWrite) "writes" else "requests"}: wait $seconds seconds, then try again (retry_after: $seconds).")
        } else {
            try {
                withTimeoutOrNull(CALL_TIMEOUT) { run(agent, name, reader, target) }
                    ?: McpResults.error(
                        "The call took longer than ${CALL_TIMEOUT.inWholeSeconds} seconds and was stopped." +
                            if (isWrite) " The change may still have been applied: read the page before trying again." else " Try a narrower request.",
                    )
            } catch (failure: CancellationException) {
                throw failure
            } catch (failure: McpProtocolException) {
                throw failure
            } catch (failure: Exception) {
                // Never the arguments or content in the log: the failure's class only.
                target.outcome = "failed"
                McpResults.error("Something went wrong on the server (${failure::class.simpleName}). Try again later.")
            }
        }
        // notifications-api.md §10: a count of the agent's unread inbox items, on a session's first result and on changes.
        val answered = if (McpResults.isError(result)) result else try {
            inboxTools.withNotice(agent, name, result)
        } catch (failure: CancellationException) {
            throw failure
        } catch (failure: Exception) {
            result
        }
        val outcome = when {
            wait != null -> "rateLimited"
            target.outcome != null -> target.outcome!!
            McpResults.isError(result) -> "refused"
            else -> "ok"
        }
        val detail = linkedMapOf(
            "tool" to name,
            "agentId" to agent.agentId.value,
            "keyId" to agent.keyId,
            "outcome" to outcome,
            "latencyMs" to MonotonicClock.since(started).inWholeMilliseconds.toString(),
            "argumentsHash" to sha256(Json.encodeToString(JsonObject.serializer(), arguments).encodeToByteArray()).toHex().take(16),
            "era" to context.protocolVersion,
        )
        context.clientName?.let { detail["client"] = it.filter { character -> !character.isISOControl() }.take(64) }
        target.pageId?.let { detail["pageId"] = it }
        audit(Actor.Agent(agent.agentId, agent.ownerUserId, agent.keyId), name, target.workspaceId, target.pageId, detail)
        return answered
    }

    private suspend fun run(agent: Principal.Agent, name: String, arguments: McpArguments, target: McpTarget): JsonObject = when (name) {
        McpToolCatalog.GET_ACCESS -> readTools.getAccess(agent)
        McpToolCatalog.SEARCH -> readTools.search(agent, arguments, target)
        McpToolCatalog.READ_PAGE -> readTools.readPage(agent, arguments, target)
        McpToolCatalog.CREATE_PAGE -> writeTools.createPage(agent, arguments, target)
        McpToolCatalog.APPEND_TO_PAGE -> writeTools.appendToPage(agent, arguments, target)
        McpToolCatalog.UPDATE_PAGE -> writeTools.updatePage(agent, arguments, target)
        McpToolCatalog.SET_PROPERTIES -> writeTools.setProperties(agent, arguments, target)
        McpToolCatalog.GET_DATABASE -> databaseTools.getDatabase(agent, arguments, target)
        McpToolCatalog.QUERY_DATABASE -> databaseTools.queryDatabase(agent, arguments, target)
        McpToolCatalog.READ_DATABASE_ROWS -> databaseTools.readDatabaseRows(agent, arguments, target)
        McpToolCatalog.GET_FORMULA_DOCS -> databaseTools.formulaDocs()
        McpToolCatalog.UPDATE_DATABASE_VIEW -> databaseTools.updateDatabaseView(agent, arguments, target)
        McpToolCatalog.LIST_COMMENTS -> commentTools.listComments(agent, arguments, target)
        McpToolCatalog.ADD_COMMENT -> commentTools.addComment(agent, arguments, target)
        McpToolCatalog.REPLY_COMMENT -> commentTools.replyComment(agent, arguments, target)
        McpToolCatalog.READ_INBOX -> inboxTools.readInbox(agent, arguments)
        McpToolCatalog.MARK_INBOX_READ -> inboxTools.markInboxRead(agent, arguments)
        McpToolCatalog.LIST_TYPES -> typeTools.listTypes(agent, arguments, target)
        McpToolCatalog.SET_PAGE_TYPES -> typeTools.setPageTypes(agent, arguments, target)
        McpToolCatalog.CREATE_TYPE -> typeTools.createType(agent, arguments, target)
        McpToolCatalog.ADD_TO_TYPE -> typeTools.addToType(agent, arguments, target)
        McpToolCatalog.LIST_ITERATIONS -> iterationTools.listIterations(agent, arguments, target)
        McpToolCatalog.READ_ITERATION -> iterationTools.readIteration(agent, arguments, target)
        McpToolCatalog.DIFF_ITERATIONS -> iterationTools.diffIterations(agent, arguments, target)
        McpToolCatalog.SAVE_ITERATION -> iterationTools.saveIteration(agent, arguments, target)
        McpToolCatalog.RESTORE_ITERATION -> iterationTools.restoreIteration(agent, arguments, target)
        McpToolCatalog.UPLOAD_IMAGE -> fileTools.uploadImage(agent, arguments, target)
        McpToolCatalog.READ_IMAGE -> fileTools.readImage(agent, arguments, target)
        else -> throw McpProtocolException(McpErrorCodes.INVALID_PARAMS, "Unknown tool: $name")
    }

    /** What [push] did. */
    sealed interface Pushed {
        data object Applied : Pushed

        /** Refused: [message] is the tool's answer; [partly] if earlier operations of a long write went in. */
        data class Refused(val message: String, val partly: Boolean) : Pushed
    }

    /**
     * Pushes [changes] as the agent's operations (at most [OperationLimits.MAX_CHANGES_PER_OPERATION] changes each)
     * through [place]'s writer, as its principal: authorized by `WriterAuthorizer` like any client's.
     */
    suspend fun push(agent: Principal.Agent, place: McpPlace, changes: List<Change>): Pushed {
        if (changes.isEmpty()) return Pushed.Applied
        // M9.8, defence in depth: a read-only token's agent never reaches the writer (its tools are refused before this).
        if (agent.readOnly) return Pushed.Refused(rejectionMessage(RejectionReason.ReadOnly), partly = false)
        val service = place.service
        val deviceId = deviceOf(agent.agentId)
        return writeLock("${agent.agentId.value}|${place.workspaceId}").withLock {
            var nextSequence = service.lastDeviceSequence(deviceId) + 1
            val createdAt = Instant.fromEpochMilliseconds(clock.now().toEpochMilliseconds())
            for ((index, chunk) in changes.chunked(OperationLimits.MAX_CHANGES_PER_OPERATION).withIndex()) {
                var attempts = 0
                while (true) {
                    val operation = Operation(operationId = OperationId.generate(), deviceId = deviceId, deviceSequence = nextSequence, createdAt = createdAt, changes = chunk)
                    if (quotas != null && !quotas.admitsPush(service, listOf(operation))) {
                        return@withLock Pushed.Refused("The workspace is over its storage quota; nothing more can be written there. Its admins can free space or raise the quota.", partly = index > 0)
                    }
                    when (val result = service.push(listOf(operation), agent.principalKey).single()) {
                        PushResult.Accepted, PushResult.Duplicate -> {
                            nextSequence++
                            break
                        }
                        is PushResult.OutOfOrder -> {
                            if (++attempts > MAX_SEQUENCE_RETRIES) return@withLock Pushed.Refused("The write couldn't be ordered; try again.", partly = index > 0)
                            nextSequence = result.expectedDeviceSequence
                        }
                        is PushResult.Rejected -> return@withLock Pushed.Refused(rejectionMessage(result.reason), partly = index > 0)
                    }
                }
            }
            Pushed.Applied
        }
    }

    private suspend fun writeLock(key: String): Mutex = writeLocksGuard.withLock {
        if (writeLocks.size > MAX_IDLE_LOCKS) writeLocks.entries.removeAll { !it.value.isLocked }
        writeLocks.getOrPut(key) { Mutex() }
    }

    companion object {
        /** research/mcp-practices.md §7: about 30 s per call. */
        val CALL_TIMEOUT: Duration = 30.seconds
        private const val MAX_SEQUENCE_RETRIES = 3
        private const val MAX_IDLE_LOCKS = 1_000
        private const val SCOPE_WRITE_HINT = "scope hiki:write"

        fun agentKey(agent: Principal.Agent): String = "a:${agent.agentId.value}"

        /** The device an agent's operations come from in every workspace (derived: the same after a restart). */
        fun deviceOf(agentId: AgentId): DeviceId = DeviceId(derivedUuid("hiki-mcp-agent-device|${agentId.value}"))

        /** How a writer refusal reads to the model (A19: hidden and missing read the same). */
        fun rejectionMessage(reason: RejectionReason): String = when (reason) {
            RejectionReason.NotFound ->
                "Not found, or you don't have access to it. Use get_access to see the pages you can reach."
            RejectionReason.ReadOnly ->
                "You can read this but not change it: your access here is view only (an agent gets at most its owner's access, " +
                    "and a page's Agents setting can limit it further). Ask your owner for edit access."
            else -> "Hiki refused the change (${reason.name}). Read the page again and retry with its current content."
        }
    }
}

/** What a call touched, for its audit event. */
internal class McpTarget {
    var workspaceId: String? = null
    var pageId: String? = null
    var outcome: String? = null
}

/** `CallToolResult`s. */
internal object McpResults {
    fun text(markdown: String): JsonObject = buildJsonObject {
        putJsonArray("content") { addJsonObject { put("type", "text"); put("text", markdown) } }
        put("isError", false)
    }

    /** A write's result: Markdown for the model and the same facts as `structuredContent` (and as JSON text, per the spec). */
    fun structured(markdown: String, structured: JsonObject): JsonObject = buildJsonObject {
        putJsonArray("content") {
            addJsonObject { put("type", "text"); put("text", markdown) }
            addJsonObject { put("type", "text"); put("text", Json.encodeToString(JsonObject.serializer(), structured)) }
        }
        put("structuredContent", structured)
        put("isError", false)
    }

    /** A business failure the model can act on: [message] says what to do. */
    fun error(message: String): JsonObject = buildJsonObject {
        putJsonArray("content") { addJsonObject { put("type", "text"); put("text", message) } }
        put("isError", true)
    }

    fun isError(result: JsonObject): Boolean = (result["isError"] as? kotlinx.serialization.json.JsonPrimitive)?.content == "true"

    /** The one answer for a page that doesn't exist, is in the trash, or isn't the agent's to read. */
    fun pageNotFound(input: String): JsonObject =
        error("Page ${input.take(80)} not found, or you don't have access to it. Find pages with search, or see where you have access with get_access.")

    val busy: JsonObject = error("That workspace is busy (a restore or maintenance is running). Try again in a minute.")
}
