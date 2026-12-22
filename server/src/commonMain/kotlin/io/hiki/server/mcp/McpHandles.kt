package io.hiki.server.mcp

import io.hiki.core.access.AgentId
import io.hiki.core.model.PageId
import io.hiki.server.crypto.constantTimeEquals
import io.hiki.server.crypto.hmacSha256
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant

/**
 * The handles the MCP endpoint mints (research/mcp-practices.md §4 "state-handle hijacking"), all keyed with
 * `server-secret.key` (`DerivedKeys.mcpHandles`) and holding no server state:
 *
 * - **Cursors** (`search`, `read_page`): a small JSON payload, base64url, and an HMAC over it, bound to the agent and
 *   the tool, valid for [CURSOR_LIFETIME]. Another agent's cursor, an altered one or an old one is refused.
 * - **Page versions**: opaque (`v` + 16 characters); equal while the page's rows are unchanged. The server sequence
 *   behind one never leaves the server (A18).
 * - **`create_page` request ids**: the page id a request id stands for, derived per agent, so a retry finds the page it
 *   already created, across restarts, with no table.
 */
@OptIn(ExperimentalEncodingApi::class)
class McpHandles(private val key: ByteArray, private val clock: Clock) {
    private val base64Url = Base64.UrlSafe.withPadding(Base64.PaddingOption.ABSENT_OPTIONAL)

    /** A cursor of [tool] for [agentId] carrying [fields]. */
    fun cursor(agentId: AgentId, tool: String, fields: Map<String, String>): String {
        val payload = JsonObject(
            (fields + mapOf(AGENT_FIELD to agentId.value, TOOL_FIELD to tool, ISSUED_FIELD to clock.now().epochSeconds.toString()))
                .mapValues { JsonPrimitive(it.value) },
        )
        val encoded = base64Url.encode(Json.encodeToString(JsonObject.serializer(), payload).encodeToByteArray())
        return encoded + "." + signature("cursor|$encoded")
    }

    /** The fields of [cursor] if it is genuine, [agentId]'s, [tool]'s and recent; null otherwise. */
    fun openCursor(cursor: String, agentId: AgentId, tool: String): Map<String, String>? {
        if (cursor.length > MAX_CURSOR_LENGTH) return null
        val encoded = cursor.substringBefore('.', missingDelimiterValue = "")
        val signature = cursor.substringAfter('.', missingDelimiterValue = "")
        if (encoded.isEmpty() || signature.isEmpty()) return null
        if (!constantTimeEquals(signature.encodeToByteArray(), signature("cursor|$encoded").encodeToByteArray())) return null
        val fields = try {
            val payload = Json.parseToJsonElement(base64Url.decode(encoded).decodeToString()) as? JsonObject ?: return null
            payload.mapValues { (it.value as? JsonPrimitive)?.content ?: return null }
        } catch (failure: IllegalArgumentException) {
            return null
        } catch (failure: SerializationException) {
            return null
        }
        if (fields[AGENT_FIELD] != agentId.value || fields[TOOL_FIELD] != tool) return null
        val issued = fields[ISSUED_FIELD]?.toLongOrNull()?.let(Instant::fromEpochSeconds) ?: return null
        val age = clock.now() - issued
        if (age.isNegative() || age > CURSOR_LIFETIME) return null
        return fields - setOf(AGENT_FIELD, TOOL_FIELD, ISSUED_FIELD)
    }

    /** The opaque version of page [pageId] in [workspaceId] whose rows were last written at [sequence]. */
    fun version(workspaceId: String, pageId: PageId, sequence: Long): String =
        "v" + signature("version|$workspaceId|${pageId.value}|$sequence").take(VERSION_LENGTH)

    /** The page id `create_page` gives agent [agentId]'s request [requestId]: a UUID (version 8) from an HMAC. */
    fun requestPageId(agentId: AgentId, requestId: String): PageId {
        val bytes = hmacSha256(key, "request|${agentId.value}|$requestId".encodeToByteArray())
        val hex = bytes.take(16).joinToString("") { (it.toInt() and 0xff).toString(16).padStart(2, '0') }.toCharArray()
        hex[12] = '8'
        hex[16] = "89ab"[hex[16].digitToInt(16) and 0x3]
        val digits = hex.concatToString()
        return PageId(digits.substring(0, 8) + "-" + digits.substring(8, 12) + "-" + digits.substring(12, 16) + "-" + digits.substring(16, 20) + "-" + digits.substring(20, 32))
    }

    private fun signature(message: String): String = base64Url.encode(hmacSha256(key, message.encodeToByteArray()).copyOf(SIGNATURE_BYTES))

    companion object {
        val CURSOR_LIFETIME: Duration = 1.hours
        private const val MAX_CURSOR_LENGTH = 2_048
        private const val SIGNATURE_BYTES = 18
        private const val VERSION_LENGTH = 16
        private const val AGENT_FIELD = "a"
        private const val TOOL_FIELD = "t"
        private const val ISSUED_FIELD = "i"
    }
}
