package io.hiki.storage

import io.hiki.core.sql.SqlValue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * A workspace's first feed staged by the database itself (docs/web-load-perf.md P1): on the web the SQLite worker
 * fetches the feed, parses its lines and writes the page and block rows to the staging tables, so the main thread
 * (the UI's only thread) decodes none of them. Every other line (the header, levels, removals, rows of other kinds,
 * and any page or block the [FeedStagingSpec] can't map exactly) comes back as its JSON text, in order, and
 * [SyncClient] handles it as before. Null where the platform has no such worker (desktop, Android, tests).
 */
interface FeedStager {
    /**
     * Fetches [request] and stages its page and block rows (after emptying the staging tables), or null when the
     * server answered anything but 200 (the caller then requests the feed itself, for its usual error handling).
     * Throws [SyncTransportException.Network] when the stream fails.
     */
    suspend fun stageFeed(request: FeedHttpRequest): StagedFeed?
}

/** The feed's GET: its full URL and headers, as the transport would send them. */
class FeedHttpRequest(val url: String, val headers: Map<String, String>)

/** What [FeedStager.stageFeed] did: [stagedRows] rows staged, the feed's other [lines] (JSON text, in order). */
class StagedFeed(val stagedRows: Long, val lines: List<String>)

/**
 * Which feed row kinds the worker stages and how a row's JSON fields become the staging table's columns. The same
 * rules as [io.hiki.core.sql.RowSql.pageArguments] and [io.hiki.core.sql.RowSql.blockArguments] for the JSON the
 * server writes (FeedStagingSpecTest checks them against each other); a value the rules can't map exactly (a trashed
 * page's `deletedAt`, an unknown layout, a missing required field) makes the whole line go back to Kotlin.
 *
 * Column rules: `text` a string (required), `textOrNull` a string or absent/null, `bool` true/false (absent: false),
 * `int` an integer below 2^53 (absent: 0), `intOrNull` such an integer or absent/null, `nullOnly` absent/null only, `canvasLayout`
 * "canvas" stays "canvas", absent or "document" is null.
 */
object FeedStagingSpec {
    class Column(val field: String, val rule: String)

    class Kind(val field: String, val insertSql: String, val columns: List<Column>)

    val kinds: List<Kind> = listOf(
        Kind(
            "page",
            ClientSql.INSERT_STAGED_PAGE,
            listOf(
                Column("id", "text"), Column("parentId", "textOrNull"), Column("position", "text"), Column("title", "text"),
                Column("deleted", "bool"), Column("deletedAt", "nullOnly"), Column("descriptionOf", "textOrNull"),
                Column("titleVersion", "int"), Column("titleState", "textOrNull"), Column("layout", "canvasLayout"),
            ),
        ),
        Kind(
            "block",
            ClientSql.INSERT_STAGED_BLOCK,
            listOf(
                Column("id", "text"), Column("pageId", "text"), Column("position", "text"), Column("text", "text"),
                Column("textVersion", "int"), Column("textDeviceId", "textOrNull"), Column("deleted", "bool"),
                Column("textState", "textOrNull"), Column("reseededAt", "intOrNull"), Column("canvas", "textOrNull"),
            ),
        ),
    )

    /** The spec as JSON for the worker: `{clear: [sql], kinds: {field: {insert, columns: [[field, rule]]}}}`. */
    fun toJson(): JsonObject = buildJsonObject {
        put("clear", buildJsonArray { ClientSql.CLEAR_STAGED_TABLES.forEach { add(JsonPrimitive(it)) } })
        put(
            "kinds",
            buildJsonObject {
                for (kind in kinds) {
                    put(
                        kind.field,
                        buildJsonObject {
                            put("insert", kind.insertSql)
                            put("columns", JsonArray(kind.columns.map { JsonArray(listOf(JsonPrimitive(it.field), JsonPrimitive(it.rule))) }))
                        },
                    )
                }
            },
        )
    }

    /**
     * The staging insert's arguments for a feed [line] (one parsed NDJSON line), or null when the worker hands the line
     * back (not a page or block, or a value the rules can't map). The Kotlin twin of `feed-rows.js`'s `rowArguments`.
     */
    fun arguments(line: JsonObject): Pair<Kind, List<SqlValue>>? {
        val present = line.entries.filter { it.value !is JsonNull }
        if (present.size != 1) return null
        val kind = kinds.firstOrNull { it.field == present[0].key } ?: return null
        val row = present[0].value as? JsonObject ?: return null
        val values = kind.columns.map { column -> value(row[column.field], column.rule) ?: return null }
        return kind to values
    }

    private fun value(element: JsonElement?, rule: String): SqlValue? {
        val absent = element == null || element is JsonNull
        val primitive = element as? JsonPrimitive
        return when (rule) {
            "text" -> if (primitive != null && primitive.isString) SqlValue.Text(primitive.content) else null
            "textOrNull" -> if (absent) SqlValue.Null else if (primitive != null && primitive.isString) SqlValue.Text(primitive.content) else null
            "bool" -> if (absent) SqlValue.Integer(0) else primitive?.takeIf { !it.isString }?.booleanOrNull?.let { SqlValue.Integer(if (it) 1 else 0) }
            "int" -> if (absent) SqlValue.Integer(0) else safeInteger(primitive)?.let { SqlValue.Integer(it) }
            "intOrNull" -> if (absent) SqlValue.Null else safeInteger(primitive)?.let { SqlValue.Integer(it) }
            "nullOnly" -> if (absent) SqlValue.Null else null
            "canvasLayout" -> when {
                absent -> SqlValue.Null
                primitive != null && primitive.isString && primitive.content == "document" -> SqlValue.Null
                primitive != null && primitive.isString && primitive.content == "canvas" -> SqlValue.Text("canvas")
                else -> null
            }
            else -> null
        }
    }

    /** An integer JavaScript holds exactly (|n| < 2^53, `Number.isSafeInteger`): beyond, the worker hands the line back. */
    private fun safeInteger(primitive: JsonPrimitive?): Long? =
        primitive?.takeIf { !it.isString }?.longOrNull?.takeIf { it in -MAX_SAFE_INTEGER..MAX_SAFE_INTEGER }

    private const val MAX_SAFE_INTEGER = 9_007_199_254_740_991L
}
