package io.hiki.core.operations

import io.hiki.core.model.BlockId
import io.hiki.core.model.DeviceId
import io.hiki.core.model.OperationId
import io.hiki.core.model.PageId
import io.hiki.core.operations.OperationFixtures.Companion.position
import io.hiki.core.operations.OperationFixtures.Companion.uuid
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Instant

class SerializationTest {
    private val pageId = PageId(uuid(1))
    private val parentId = PageId(uuid(2))
    private val blockId = BlockId(uuid(3))

    /**
     * Golden JSON per kind. These strings are the wire format: a failing test here means the format changed, which
     * must never happen for an existing kind (docs/operations.md §1.4).
     */
    private val golden: Map<String, Pair<Change, String>> = mapOf(
        "page.create" to (
            Change.PageCreate(pageId, parentId, position("a0"), "Notes") to
                """{"kind":"page.create","pageId":"${uuid(1)}","parentId":"${uuid(2)}","position":"a0","title":"Notes"}"""
            ),
        "page.rename" to (
            Change.PageRename(pageId, "Renamed") to
                """{"kind":"page.rename","pageId":"${uuid(1)}","title":"Renamed"}"""
            ),
        "page.titleDelta" to (
            Change.PageTitleDelta(
                pageId,
                io.hiki.core.text.TextDelta(
                    seed = 1,
                    inserts = listOf(
                        io.hiki.core.text.TextInsert(
                            io.hiki.core.text.CharId(DeviceId(uuid(11)), 7),
                            originLeft = io.hiki.core.text.CharId(DeviceId("seed"), 4294967296),
                            text = "Ab",
                        ),
                    ),
                ),
            ) to
                """{"kind":"page.titleDelta","pageId":"${uuid(1)}","delta":{"seed":1,"inserts":[{"id":{"replica":"${uuid(11)}","clock":7},""" +
                """"originLeft":{"replica":"seed","clock":4294967296},"originRight":null,"text":"Ab"}],"deletes":[]}}"""
            ),
        "page.move" to (
            Change.PageMove(pageId, null, position("a1")) to
                """{"kind":"page.move","pageId":"${uuid(1)}","parentId":null,"position":"a1"}"""
            ),
        "page.delete" to (
            Change.PageDelete(pageId) to """{"kind":"page.delete","pageId":"${uuid(1)}"}"""
            ),
        "page.restore" to (
            Change.PageRestore(pageId, null, position("a2")) to
                """{"kind":"page.restore","pageId":"${uuid(1)}","parentId":null,"position":"a2"}"""
            ),
        "page.purge" to (
            Change.PagePurge(pageId) to """{"kind":"page.purge","pageId":"${uuid(1)}"}"""
            ),
        "block.create" to (
            Change.BlockCreate(blockId, pageId, position("a0"), "Hello\nworld") to
                """{"kind":"block.create","blockId":"${uuid(3)}","pageId":"${uuid(1)}","position":"a0","text":"Hello\nworld"}"""
            ),
        "block.editText" to (
            Change.BlockEditText(blockId, "Hi", baseTextVersion = 42) to
                """{"kind":"block.editText","blockId":"${uuid(3)}","text":"Hi","baseTextVersion":42}"""
            ),
        "block.textDelta" to (
            Change.BlockTextDelta(
                blockId,
                io.hiki.core.text.TextDelta(
                    seed = 2,
                    inserts = listOf(
                        io.hiki.core.text.TextInsert(
                            io.hiki.core.text.CharId(DeviceId(uuid(11)), 5),
                            originLeft = io.hiki.core.text.CharId(DeviceId("seed"), 8589934592),
                            text = "hi",
                        ),
                    ),
                    deletes = listOf(io.hiki.core.text.TextDeleteRange(DeviceId("seed"), 8589934593, 1)),
                ),
            ) to
                """{"kind":"block.textDelta","blockId":"${uuid(3)}","delta":{"seed":2,"inserts":[{"id":{"replica":"${uuid(11)}","clock":5},""" +
                """"originLeft":{"replica":"seed","clock":8589934592},"originRight":null,"text":"hi"}],""" +
                """"deletes":[{"replica":"seed","clock":8589934593,"length":1}]}}"""
            ),
        "block.reseed" to (
            Change.BlockReseed(blockId, 41) to
                """{"kind":"block.reseed","blockId":"${uuid(3)}","atTextVersion":41}"""
            ),
        "block.split" to (
            Change.BlockSplit(blockId, BlockId(uuid(4)), position("a0V"), after = "seed@8589934593") to
                """{"kind":"block.split","blockId":"${uuid(3)}","newBlockId":"${uuid(4)}","position":"a0V","after":"seed@8589934593"}"""
            ),
        "block.merge" to (
            Change.BlockMerge(BlockId(uuid(4)), into = blockId) to
                """{"kind":"block.merge","blockId":"${uuid(4)}","into":"${uuid(3)}"}"""
            ),
        "block.move" to (
            Change.BlockMove(blockId, pageId, position("a0V")) to
                """{"kind":"block.move","blockId":"${uuid(3)}","pageId":"${uuid(1)}","position":"a0V"}"""
            ),
        "block.delete" to (
            Change.BlockDelete(blockId) to """{"kind":"block.delete","blockId":"${uuid(3)}"}"""
            ),
        "block.restore" to (
            Change.BlockRestore(blockId) to """{"kind":"block.restore","blockId":"${uuid(3)}"}"""
            ),
    ) + PropertyGoldenJson.golden + DatabaseGoldenJson.golden + CommentGoldenJson.golden + CanvasGoldenJson.golden +
        IterationGoldenJson.golden

    private val operation = Operation(
        operationId = OperationId(uuid(10)),
        deviceId = DeviceId(uuid(11)),
        deviceSequence = 7,
        createdAt = Instant.parse("2026-11-13T10:00:00Z"),
        changes = golden.values.map { it.first },
    )

    @Test
    fun everyKnownKindHasAGoldenFile() {
        assertEquals(ChangeSerializer.knownKindNames, golden.keys)
    }

    @Test
    fun goldenJsonPerKind() {
        for ((kind, entry) in golden) {
            val (change, json) = entry
            assertEquals(kind, change.kind)
            assertEquals(json, HikiJson.client.encodeToString(Change.serializer(), change), "encoding of $kind")
            assertEquals(change, HikiJson.server.decodeFromString(Change.serializer(), json), "strict decoding of $kind")
            assertEquals(change, HikiJson.client.decodeFromString(Change.serializer(), json), "lenient decoding of $kind")
        }
    }

    /**
     * `canvas.set` per field (docs/canvas.md §2.4): each variant is its wire string, decodes strictly to itself and holds
     * a value the applier accepts; with the golden placement they name every [io.hiki.core.canvas.CanvasField].
     */
    @Test
    fun canvasSetGoldenVariantsCoverEveryField() {
        val all = CanvasGoldenJson.golden.values.toList() + CanvasGoldenJson.fieldVariants
        for ((change, json) in all) {
            val set = assertIs<Change.CanvasSet>(change)
            assertEquals(json, HikiJson.client.encodeToString(Change.serializer(), change), "encoding of ${set.field}")
            assertEquals(change, HikiJson.server.decodeFromString(Change.serializer(), json), "strict decoding of ${set.field}")
            io.hiki.core.canvas.validateCanvasValue(set.field, set.value)
        }
        val fieldDescriptor = io.hiki.core.canvas.CanvasField.serializer().descriptor.getElementDescriptor(1)
        val everyField = (0 until fieldDescriptor.elementsCount).map { fieldDescriptor.getElementName(it) }.toSet()
        val covered = all.map { (change, _) -> serialNameOf((change as Change.CanvasSet).field) }.toSet()
        assertEquals(everyField, covered)
        // The golden placement carries the C2 fields inside its connector.
        val arrow = io.hiki.core.canvas.CanvasJson.parse((CanvasGoldenJson.golden.getValue("canvas.set").first as Change.CanvasSet).value.toString())
        val connector = assertIs<io.hiki.core.canvas.CanvasPlacement.Item>(arrow).connector!!
        assertEquals(io.hiki.core.canvas.ConnectorHeads.Both, connector.heads)
        assertTrue(connector.dash)
        assertEquals(0.25, connector.mid)
        assertEquals(io.hiki.core.canvas.ConnectorRoute.Curved, connector.route)
    }

    /** [field]'s wire name (its `type`). */
    private fun serialNameOf(field: io.hiki.core.canvas.CanvasField): String {
        val encoded = HikiJson.server.encodeToJsonElement(io.hiki.core.canvas.CanvasField.serializer(), field) as kotlinx.serialization.json.JsonObject
        return (encoded.getValue("type") as JsonPrimitive).content
    }

    @Test
    fun goldenEnvelope() {
        val json = HikiJson.client.encodeToString(Operation.serializer(), operation.copy(changes = listOf(Change.PageDelete(pageId))))
        assertEquals(
            """{"formatVersion":1,"operationId":"${uuid(10)}","deviceId":"${uuid(11)}","deviceSequence":7,""" +
                """"createdAt":"2026-11-13T10:00:00Z","changes":[{"kind":"page.delete","pageId":"${uuid(1)}"}]}""",
            json,
        )
    }

    @Test
    fun operationRoundTrip() {
        for (json in listOf(HikiJson.client, HikiJson.server)) {
            val encoded = json.encodeToString(Operation.serializer(), operation)
            assertEquals(operation, json.decodeFromString(Operation.serializer(), encoded))
        }
    }

    @Test
    fun confirmedOperationRoundTrip() {
        val confirmed = ConfirmedOperation(5, Instant.parse("2026-11-13T10:00:05.123Z"), authorId = null, operation = operation)
        val encoded = HikiJson.server.encodeToString(ConfirmedOperation.serializer(), confirmed)
        assertEquals(confirmed, HikiJson.server.decodeFromString(ConfirmedOperation.serializer(), encoded))
    }

    @Test
    fun unknownKindIsPreservedExactly() {
        val unknownChange = """{"kind":"type.define","typeId":"t1","fields":[{"name":"due","type":"date"}],"flag":true}"""
        val json = """{"formatVersion":1,"operationId":"${uuid(10)}","deviceId":"${uuid(11)}","deviceSequence":1,""" +
            """"createdAt":"2026-11-13T10:00:00Z","changes":[$unknownChange,{"kind":"page.delete","pageId":"${uuid(1)}"}]}"""
        for (format in listOf(HikiJson.client, HikiJson.server)) {
            val decoded = format.decodeFromString(Operation.serializer(), json)
            val unknown = assertIs<Change.Unknown>(decoded.changes[0])
            assertEquals("type.define", unknown.kind)
            assertEquals(JsonPrimitive(true), unknown.rawJson["flag"])
            assertTrue(decoded.hasUnknownChanges)
            assertEquals(json, format.encodeToString(Operation.serializer(), decoded))
        }
    }

    @Test
    fun serverRejectsUnknownFieldsClientIgnoresThem() {
        val json = """{"kind":"page.rename","pageId":"${uuid(1)}","title":"T","color":"red"}"""
        assertFailsWith<SerializationException> { HikiJson.server.decodeFromString(Change.serializer(), json) }
        assertEquals(Change.PageRename(pageId, "T"), HikiJson.client.decodeFromString(Change.serializer(), json))
    }

    @Test
    fun missingKindIsAnError() {
        assertFailsWith<SerializationException> {
            HikiJson.client.decodeFromString(Change.serializer(), """{"pageId":"${uuid(1)}"}""")
        }
        assertFailsWith<SerializationException> { HikiJson.client.decodeFromString(Change.serializer(), "[1]") }
    }

    @Test
    fun invalidPositionFailsDecoding() {
        val json = """{"kind":"page.move","pageId":"${uuid(1)}","parentId":null,"position":"a00"}"""
        assertFailsWith<IllegalArgumentException> { HikiJson.server.decodeFromString(Change.serializer(), json) }
    }
}
