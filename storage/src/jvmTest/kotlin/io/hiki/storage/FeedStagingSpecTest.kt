package io.hiki.storage

import io.hiki.core.canvas.PageLayout
import io.hiki.core.model.Block
import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import io.hiki.core.model.Page
import io.hiki.core.model.PageId
import io.hiki.core.model.TypeId
import io.hiki.core.operations.HikiJson
import io.hiki.core.ordering.FractionalIndex
import io.hiki.core.sql.RowSql
import io.hiki.core.sql.SqlValue
import io.hiki.core.sync.FeedLine
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.time.Instant

/**
 * docs/web-load-perf.md P1: the worker stages a page or block line exactly as the Kotlin path would (decode the line,
 * then [RowSql]'s arguments), or hands it back. Also writes `build/feed-rows-fixture.json`, the cases
 * tools/web-perf/feed_rows_test.mjs checks storage/web-worker/feed-rows.js against.
 */
class FeedStagingSpecTest {
    private val pages = listOf(
        Page(PageId("p1"), null, FractionalIndex("a0"), "Plain"),
        Page(PageId("p2"), PageId("p1"), FractionalIndex("a1V"), "Ünïcode \"quoted\" \\ title\nline", titleVersion = 7, titleState = "AAEC"),
        Page(PageId("p3"), null, FractionalIndex("Zz"), "Canvas", layout = PageLayout.Canvas, deleted = false),
        Page(PageId("p4"), null, FractionalIndex("a2"), "Type description", descriptionOf = TypeId("t1")),
        Page(PageId("p5"), null, FractionalIndex("a3"), "Trashed", deleted = true, deletedAt = Instant.parse("2026-12-01T10:15:30.123Z")),
        Page(PageId("p6"), null, FractionalIndex("a4"), "Deleted without a time", deleted = true),
    )
    private val blocks = listOf(
        Block(BlockId("b1"), PageId("p1"), FractionalIndex("a0"), "Text"),
        Block(BlockId("b2"), PageId("p1"), FractionalIndex("a1"), "", textVersion = 12, textDeviceId = DeviceId("d1"), textState = "AQID", reseededAt = 9),
        Block(BlockId("b3"), PageId("p3"), FractionalIndex("a2"), "On canvas", canvas = "{\"at\":{\"x\":1.0,\"y\":2.0}}", deleted = true),
        Block(BlockId("b4"), PageId("p1"), FractionalIndex("a3"), "Huge version", textVersion = 9_007_199_254_740_993),
    )

    /** What the Kotlin path stores for [lineText]: decoded with the client's JSON, then RowSql's arguments. */
    private fun kotlinArguments(lineText: String): List<SqlValue> {
        val line = HikiJson.client.decodeFromString(FeedLine.serializer(), lineText)
        return when (val row = line.row) {
            is Page -> RowSql.pageArguments(row)
            is Block -> RowSql.blockArguments(row)
            else -> error("not a page or block")
        }
    }

    private fun lineOf(page: Page): String = "{\"page\":" + HikiJson.server.encodeToString(Page.serializer(), page) + "}"

    private fun lineOf(block: Block): String = "{\"block\":" + HikiJson.server.encodeToString(Block.serializer(), block) + "}"

    @Test
    fun everyMappedLineStagesWhatTheKotlinPathStores() {
        val cases = ArrayList<JsonObject>()
        val lines = pages.map(::lineOf) + blocks.map(::lineOf) + listOf(
            // Decoded as FeedLine too, with the other fields null (the server never writes these, the rules allow them).
            "{\"page\":{\"id\":\"p7\",\"parentId\":null,\"position\":\"a5\",\"title\":\"Explicit nulls\",\"deleted\":false},\"block\":null}",
        )
        var mapped = 0
        for (text in lines) {
            val parsed = HikiJson.client.parseToJsonElement(text).jsonObject
            val arguments = FeedStagingSpec.arguments(parsed)
            if (arguments != null) {
                assertEquals(kotlinArguments(text), arguments.second, text)
                mapped++
            }
            cases += buildJsonObject {
                put("line", text)
                put("expected", arguments?.let { JsonArray(listOf(JsonPrimitive(it.first.field), JsonArray(it.second.map(::jsonOf)))) } ?: JsonNull)
            }
        }
        // The trashed page (deletedAt) and the version beyond 2^53 (JavaScript can't hold it exactly) go back to Kotlin.
        assertNull(FeedStagingSpec.arguments(HikiJson.client.parseToJsonElement(lineOf(pages[4])).jsonObject))
        assertEquals(lines.size - 2, mapped)
        val notRows = listOf(
            "{\"access\":{\"workspaceId\":\"w\",\"replace\":true}}",
            "{\"level\":{\"scope\":{\"kind\":\"page\",\"id\":\"p1\"},\"level\":\"edit\"}}",
            "{\"type\":{\"id\":\"t1\",\"name\":\"Task\"}}",
            "{\"page\":{\"id\":\"p8\",\"position\":\"a0\",\"title\":\"Two kinds\"},\"block\":{\"id\":\"b9\"}}",
            "{\"page\":{\"id\":\"p9\",\"position\":\"a0\"}}",
            "{\"page\":{\"id\":\"p10\",\"position\":\"a0\",\"title\":\"Odd layout\",\"layout\":\"board\"}}",
            "{\"block\":{\"id\":\"b10\",\"pageId\":\"p1\",\"position\":\"a0\",\"text\":\"x\",\"textVersion\":1.5}}",
            "{\"block\":{\"id\":\"b11\",\"pageId\":\"p1\",\"position\":\"a0\",\"text\":\"x\",\"deleted\":\"yes\"}}",
        )
        for (text in notRows) {
            assertNull(FeedStagingSpec.arguments(HikiJson.client.parseToJsonElement(text).jsonObject), text)
            cases += buildJsonObject {
                put("line", text)
                put("expected", JsonNull)
            }
        }
        val fixture = buildJsonObject {
            put("spec", FeedStagingSpec.toJson())
            put("cases", JsonArray(cases))
        }
        File("build").mkdirs()
        File("build/feed-rows-fixture.json").writeText(fixture.toString())
    }

    @Test
    fun theSpecNamesEveryColumnOfItsInsert() {
        for (kind in FeedStagingSpec.kinds) {
            val values = kind.insertSql.substringAfterLast("VALUES")
            assertEquals(kind.columns.size, values.count { it == '?' }, kind.field)
        }
    }

    private fun jsonOf(value: SqlValue): JsonElement = when (value) {
        is SqlValue.Text -> JsonPrimitive(value.value)
        is SqlValue.Integer -> JsonPrimitive(value.value)
        SqlValue.Null -> JsonNull
        is SqlValue.Blob -> error("no blobs in pages or blocks")
    }
}
