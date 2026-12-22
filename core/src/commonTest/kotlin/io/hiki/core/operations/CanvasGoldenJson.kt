package io.hiki.core.operations

import io.hiki.core.canvas.CanvasField
import io.hiki.core.model.BlockId
import io.hiki.core.operations.OperationFixtures.Companion.uuid

/**
 * Golden JSON of `canvas.set` (docs/canvas.md §2.4, OPS_VERSION 26). These strings are the wire format: a failing test
 * means the format changed, which must never happen for a released kind.
 */
object CanvasGoldenJson {
    private val blockId = BlockId(uuid(3))

    /**
     * The whole placement of an arrow: both kinds of end, its route and the C2 fields (arrowheads, dashed line, the
     * elbow's middle) inside the connector.
     */
    private const val ARROW_PLACEMENT =
        """{"kind":"connector","at":{"x":0.0,"y":0.0},"z":"a1","connector":{"from":{"type":"item","item":"01a2a000-0000-7000-8000-000000000005",""" +
            """"side":"right","t":0.5},"to":{"type":"point","x":320.0,"y":-40.5},"route":"curved","heads":"both","dash":true,"mid":0.25}}"""

    val golden: Map<String, Pair<Change, String>> = mapOf(
        "canvas.set" to (
            Change.CanvasSet(blockId, CanvasField.Placement, HikiJson.server.parseToJsonElement(ARROW_PLACEMENT)) to
                """{"kind":"canvas.set","blockId":"${uuid(3)}","field":{"type":"placement"},"value":$ARROW_PLACEMENT}"""
            ),
    )

    /**
     * One `canvas.set` per field of a placement, and the null values the clearable ones take: each must encode to its
     * string, decode strictly to itself, and pass `validateCanvasValue`. Together with [golden] they name every
     * [CanvasField].
     */
    val fieldVariants: List<Pair<Change, String>> = listOf(
        Change.CanvasSet(blockId, CanvasField.Placement, HikiJson.server.parseToJsonElement("""{"in":"01a2a000-0000-7000-8000-000000000004"}""")) to
            """{"kind":"canvas.set","blockId":"${uuid(3)}","field":{"type":"placement"},"value":{"in":"01a2a000-0000-7000-8000-000000000004"}}""",
        Change.CanvasSet(blockId, CanvasField.Placement, null) to
            """{"kind":"canvas.set","blockId":"${uuid(3)}","field":{"type":"placement"},"value":null}""",
        Change.CanvasSet(blockId, CanvasField.At, HikiJson.server.parseToJsonElement("""{"frame":"01a2a000-0000-7000-8000-000000000006","x":120.5,"y":-40.0}""")) to
            """{"kind":"canvas.set","blockId":"${uuid(3)}","field":{"type":"at"},"value":{"frame":"01a2a000-0000-7000-8000-000000000006","x":120.5,"y":-40.0}}""",
        Change.CanvasSet(blockId, CanvasField.Size, HikiJson.server.parseToJsonElement("""{"w":240.0,"h":96.0}""")) to
            """{"kind":"canvas.set","blockId":"${uuid(3)}","field":{"type":"size"},"value":{"w":240.0,"h":96.0}}""",
        Change.CanvasSet(blockId, CanvasField.Size, null) to
            """{"kind":"canvas.set","blockId":"${uuid(3)}","field":{"type":"size"},"value":null}""",
        Change.CanvasSet(blockId, CanvasField.Z, HikiJson.server.parseToJsonElement("\"a2\"")) to
            """{"kind":"canvas.set","blockId":"${uuid(3)}","field":{"type":"z"},"value":"a2"}""",
        Change.CanvasSet(blockId, CanvasField.Group, HikiJson.server.parseToJsonElement("\"g1\"")) to
            """{"kind":"canvas.set","blockId":"${uuid(3)}","field":{"type":"group"},"value":"g1"}""",
        Change.CanvasSet(blockId, CanvasField.Group, null) to
            """{"kind":"canvas.set","blockId":"${uuid(3)}","field":{"type":"group"},"value":null}""",
        Change.CanvasSet(blockId, CanvasField.Color, HikiJson.server.parseToJsonElement("\"amber\"")) to
            """{"kind":"canvas.set","blockId":"${uuid(3)}","field":{"type":"color"},"value":"amber"}""",
        Change.CanvasSet(blockId, CanvasField.Style("textAlign"), HikiJson.server.parseToJsonElement("\"center\"")) to
            """{"kind":"canvas.set","blockId":"${uuid(3)}","field":{"type":"style","key":"textAlign"},"value":"center"}""",
        Change.CanvasSet(blockId, CanvasField.Style("fontScale"), null) to
            """{"kind":"canvas.set","blockId":"${uuid(3)}","field":{"type":"style","key":"fontScale"},"value":null}""",
        Change.CanvasSet(blockId, CanvasField.ConnectorFrom, HikiJson.server.parseToJsonElement("""{"type":"item","item":"01a2a000-0000-7000-8000-000000000005","side":"left","t":0.25}""")) to
            """{"kind":"canvas.set","blockId":"${uuid(3)}","field":{"type":"connectorFrom"},"value":{"type":"item","item":"01a2a000-0000-7000-8000-000000000005","side":"left","t":0.25}}""",
        Change.CanvasSet(blockId, CanvasField.ConnectorTo, HikiJson.server.parseToJsonElement("""{"type":"point","x":10.0,"y":20.0}""")) to
            """{"kind":"canvas.set","blockId":"${uuid(3)}","field":{"type":"connectorTo"},"value":{"type":"point","x":10.0,"y":20.0}}""",
        Change.CanvasSet(blockId, CanvasField.ConnectorRoute, HikiJson.server.parseToJsonElement("\"elbow\"")) to
            """{"kind":"canvas.set","blockId":"${uuid(3)}","field":{"type":"connectorRoute"},"value":"elbow"}""",
        Change.CanvasSet(blockId, CanvasField.ConnectorHeads, HikiJson.server.parseToJsonElement("\"none\"")) to
            """{"kind":"canvas.set","blockId":"${uuid(3)}","field":{"type":"connectorHeads"},"value":"none"}""",
        Change.CanvasSet(blockId, CanvasField.ConnectorDash, HikiJson.server.parseToJsonElement("false")) to
            """{"kind":"canvas.set","blockId":"${uuid(3)}","field":{"type":"connectorDash"},"value":false}""",
        Change.CanvasSet(blockId, CanvasField.ConnectorMid, HikiJson.server.parseToJsonElement("0.75")) to
            """{"kind":"canvas.set","blockId":"${uuid(3)}","field":{"type":"connectorMid"},"value":0.75}""",
    )
}
