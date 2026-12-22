package io.hiki.core.canvas

import io.hiki.core.databases.canonical
import io.hiki.core.model.BlockId
import io.hiki.core.model.isValidUuid
import io.hiki.core.ordering.FractionalIndex
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonContentPolymorphicSerializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonPrimitive

/**
 * How a page's body is laid out (docs/canvas.md §2.1, OPS_VERSION 26): a column of blocks, or a plane of items. Stored
 * in `pages.layout` (NULL = [Document]) and set only by `page.create` in C1 (conversion is C5).
 */
@Serializable
enum class PageLayout {
    @SerialName("document") Document,
    @SerialName("canvas") Canvas,
}

/** What the head block of a canvas item draws (docs/canvas.md §2.2). Embed, page card and image come from the block's kind. */
@Serializable
enum class ItemKind {
    @SerialName("text") Text,
    @SerialName("frame") Frame,
    @SerialName("connector") Connector,
}

/** The five callout hues plus grey (decided 3/11); stored by name, drawn per theme. */
@Serializable
enum class ItemColor {
    @SerialName("blue") Blue,
    @SerialName("green") Green,
    @SerialName("purple") Purple,
    @SerialName("amber") Amber,
    @SerialName("red") Red,
    @SerialName("grey") Grey,
}

/** An item's position: relative to its frame's top-left, else to the plane. One LWW field (§2.5). */
@Serializable
data class CanvasAt(val frame: BlockId? = null, val x: Double, val y: Double)

/** dp at 100 %; [h] null: fits the content. */
@Serializable
data class CanvasSize(val w: Double, val h: Double? = null)

@Serializable
enum class ConnectorRoute {
    @SerialName("straight") Straight,
    @SerialName("elbow") Elbow,
    @SerialName("curved") Curved,
}

@Serializable
enum class ConnectorHeads {
    @SerialName("none") None,
    @SerialName("end") End,
    @SerialName("both") Both,
}

@Serializable
enum class ConnectorSide {
    @SerialName("auto") Auto,
    @SerialName("top") Top,
    @SerialName("right") Right,
    @SerialName("bottom") Bottom,
    @SerialName("left") Left,
}

/** One end of a connector (C2; the model is in place since C1 so that C1 clients keep C2 rows intact). */
@Serializable
sealed interface ConnectorEnd {
    @Serializable @SerialName("item")
    data class OnItem(val item: BlockId, val side: ConnectorSide = ConnectorSide.Auto, val t: Double = 0.5) : ConnectorEnd

    @Serializable @SerialName("point")
    data class Free(val x: Double, val y: Double) : ConnectorEnd
}

@Serializable
data class CanvasConnector(
    val from: ConnectorEnd,
    val to: ConnectorEnd,
    val route: ConnectorRoute = ConnectorRoute.Elbow,
    val heads: ConnectorHeads = ConnectorHeads.End,
    val dash: Boolean = false,
    /**
     * Where an elbow's middle segment sits between its two stubs (C3 follow-up, within OPS 26): 0 at the start's stub,
     * 1 at the end's, 0.5 halfway (the default, omitted); dragged with the middle handle, -1..2.
     */
    val mid: Double = 0.5,
)

/** `blocks.canvas`: where a block sits on its canvas page (docs/canvas.md §2.3). */
@Serializable(with = CanvasPlacementSerializer::class)
sealed interface CanvasPlacement {
    /** The head of an item: carries the item's geometry. */
    @Serializable
    data class Item(
        val kind: ItemKind,
        val at: CanvasAt,
        val size: CanvasSize? = null,
        val z: FractionalIndex,
        val group: String? = null,
        val color: ItemColor? = null,
        val style: Map<String, String> = emptyMap(),
        val connector: CanvasConnector? = null,
    ) : CanvasPlacement

    /** A later block of a multi-block text card: `{"in": "<headId>"}`. */
    @Serializable
    data class Member(@SerialName("in") val head: BlockId) : CanvasPlacement
}

internal object CanvasPlacementSerializer : JsonContentPolymorphicSerializer<CanvasPlacement>(CanvasPlacement::class) {
    override fun selectDeserializer(element: JsonElement): DeserializationStrategy<CanvasPlacement> {
        val fields = element as? JsonObject ?: throw SerializationException("a placement is an object")
        return if ("in" in fields) CanvasPlacement.Member.serializer() else CanvasPlacement.Item.serializer()
    }
}

/** One field of a placement: what a `canvas.set` writes (per-field last writer wins, §2.4). */
@Serializable
sealed interface CanvasField {
    /** The whole placement: create, turn into a member, remove from the plane (null). */
    @Serializable @SerialName("placement") data object Placement : CanvasField
    @Serializable @SerialName("at") data object At : CanvasField
    @Serializable @SerialName("size") data object Size : CanvasField
    @Serializable @SerialName("z") data object Z : CanvasField
    @Serializable @SerialName("group") data object Group : CanvasField
    @Serializable @SerialName("color") data object Color : CanvasField
    @Serializable @SerialName("style") data class Style(val key: String) : CanvasField
    @Serializable @SerialName("connectorFrom") data object ConnectorFrom : CanvasField
    @Serializable @SerialName("connectorTo") data object ConnectorTo : CanvasField
    @Serializable @SerialName("connectorRoute") data object ConnectorRoute : CanvasField

    /** C2 (within OPS 26): arrowheads and the dashed line, each its own field so concurrent style edits compose. */
    @Serializable @SerialName("connectorHeads") data object ConnectorHeads : CanvasField
    @Serializable @SerialName("connectorDash") data object ConnectorDash : CanvasField
    @Serializable @SerialName("connectorMid") data object ConnectorMid : CanvasField
}

/** Geometry fields: their undo is skipped silently when someone else changed them since (decided 8, §2.8). */
val CanvasField.isGeometry: Boolean get() = this == CanvasField.At || this == CanvasField.Size || this == CanvasField.Z || this == CanvasField.ConnectorMid

/** Fields whose value may be null. */
val CanvasField.acceptsNull: Boolean
    get() = this == CanvasField.Placement || this == CanvasField.Size || this == CanvasField.Group || this == CanvasField.Color ||
        this is CanvasField.Style

object CanvasLimits {
    const val MAX_COORDINATE: Double = 1_000_000.0
    const val MIN_SIZE: Double = 24.0
    const val MAX_SIZE: Double = 10_000.0
    const val MAX_PLACEMENT_LENGTH: Int = 4 * 1024
    const val MAX_STYLE_VALUE_LENGTH: Int = 32
    const val MAX_GROUP_LENGTH: Int = 64

    /** Style keys a placement may carry (§2.7: "style keys from a fixed list"). */
    val STYLE_KEYS: Set<String> = setOf("textAlign", "fontScale")

    /** §2.7: items (placed heads other than connectors), blocks and connectors of one canvas page. */
    const val MAX_ITEMS: Int = 5_000
    const val MAX_BLOCKS: Int = 20_000
    const val MAX_CONNECTORS: Int = 2_000
}

/** How full a canvas page is (§2.7): its live blocks, placed item heads (connectors apart) and connectors. */
data class CanvasCounts(val blocks: Int, val items: Int, val connectors: Int) {
    /** What is over its limit and grew since [before] (an operation may shrink an over-full canvas, never grow it). */
    fun exceededSince(before: CanvasCounts?): String? = when {
        blocks > CanvasLimits.MAX_BLOCKS && blocks > (before?.blocks ?: 0) -> "a canvas holds at most ${CanvasLimits.MAX_BLOCKS} blocks"
        items > CanvasLimits.MAX_ITEMS && items > (before?.items ?: 0) -> "a canvas holds at most ${CanvasLimits.MAX_ITEMS} items"
        connectors > CanvasLimits.MAX_CONNECTORS && connectors > (before?.connectors ?: 0) ->
            "a canvas holds at most ${CanvasLimits.MAX_CONNECTORS} arrows"
        else -> null
    }

    /** These counts after adding [blocks], [items] and [connectors]. */
    fun plus(blocks: Int = 0, items: Int = 0, connectors: Int = 0): CanvasCounts =
        CanvasCounts(this.blocks + blocks, this.items + items, this.connectors + connectors)

    companion object {
        fun of(pageBlocks: List<io.hiki.core.model.Block>): CanvasCounts {
            var blocks = 0
            var items = 0
            var connectors = 0
            for (block in pageBlocks) {
                if (block.deleted) continue
                blocks++
                val placement = CanvasJson.parse(block.canvas) as? CanvasPlacement.Item ?: continue
                if (placement.kind == ItemKind.Connector) connectors++ else items++
            }
            return CanvasCounts(blocks, items, connectors)
        }
    }
}

/** Reading placements is lenient (a newer writer's fields are kept in the row, ignored here). */
private val lenientJson = Json {
    ignoreUnknownKeys = true
    encodeDefaults = false
    explicitNulls = false
    classDiscriminator = "type"
}

/** Validation is strict, like `database.set` (an unknown field is `malformed`). */
private val strictJson = Json {
    ignoreUnknownKeys = false
    encodeDefaults = false
    explicitNulls = false
    classDiscriminator = "type"
}

object CanvasJson {
    /** The placement stored in `blocks.canvas`, or null when absent or unreadable by this build. */
    fun parse(stored: String?): CanvasPlacement? {
        if (stored.isNullOrEmpty()) return null
        return try {
            lenientJson.decodeFromString(CanvasPlacement.serializer(), stored)
        } catch (unreadable: IllegalArgumentException) {
            null
        }
    }

    /** Canonical JSON of [placement] (sorted keys), as stored. */
    fun encode(placement: CanvasPlacement): String = element(CanvasPlacement.serializer(), placement).toString()

    fun <T> element(serializer: KSerializer<T>, value: T): JsonElement = canonical(lenientJson.encodeToJsonElement(serializer, value))

    fun <T> decodeStrict(serializer: KSerializer<T>, value: JsonElement): T = strictJson.decodeFromJsonElement(serializer, value)

    fun <T> decode(serializer: KSerializer<T>, value: JsonElement): T = lenientJson.decodeFromJsonElement(serializer, value)

    /** The value of a `canvas.set` writing [placement] as the whole placement. */
    fun placementValue(placement: CanvasPlacement?): JsonElement? = placement?.let { element(CanvasPlacement.serializer(), it) }
}

/** Thrown by [validateCanvasValue]; the applier turns it into `malformed`. */
class InvalidCanvasValue(message: String) : IllegalArgumentException(message)

/** What a field holds in a stored placement. */
sealed interface CanvasFieldState {
    /** The field doesn't exist there (a geometry field of a member, of a block without placement). */
    data object Absent : CanvasFieldState

    /** [value] canonical JSON; null = not set. */
    data class Present(val value: JsonElement?) : CanvasFieldState
}

/** The current value of [field] in the block's stored placement [stored]. */
fun canvasFieldState(stored: String?, field: CanvasField): CanvasFieldState {
    val placement = CanvasJson.parse(stored)
    if (field == CanvasField.Placement) return CanvasFieldState.Present(placement?.let(CanvasJson::placementValue))
    val item = placement as? CanvasPlacement.Item ?: return CanvasFieldState.Absent
    return when (field) {
        CanvasField.Placement -> error("handled above")
        CanvasField.At -> CanvasFieldState.Present(CanvasJson.element(CanvasAt.serializer(), item.at))
        CanvasField.Size -> CanvasFieldState.Present(item.size?.let { CanvasJson.element(CanvasSize.serializer(), it) })
        CanvasField.Z -> CanvasFieldState.Present(JsonPrimitive(item.z.key))
        CanvasField.Group -> CanvasFieldState.Present(item.group?.let(::JsonPrimitive))
        CanvasField.Color -> CanvasFieldState.Present(item.color?.let { CanvasJson.element(ItemColor.serializer(), it) })
        is CanvasField.Style -> CanvasFieldState.Present(item.style[field.key]?.let(::JsonPrimitive))
        CanvasField.ConnectorFrom -> item.connector?.let { CanvasFieldState.Present(CanvasJson.element(ConnectorEnd.serializer(), it.from)) }
            ?: CanvasFieldState.Absent
        CanvasField.ConnectorTo -> item.connector?.let { CanvasFieldState.Present(CanvasJson.element(ConnectorEnd.serializer(), it.to)) }
            ?: CanvasFieldState.Absent
        CanvasField.ConnectorRoute -> item.connector?.let { CanvasFieldState.Present(CanvasJson.element(ConnectorRoute.serializer(), it.route)) }
            ?: CanvasFieldState.Absent
        CanvasField.ConnectorHeads -> item.connector?.let { CanvasFieldState.Present(CanvasJson.element(ConnectorHeads.serializer(), it.heads)) }
            ?: CanvasFieldState.Absent
        CanvasField.ConnectorDash -> item.connector?.let { CanvasFieldState.Present(JsonPrimitive(it.dash)) } ?: CanvasFieldState.Absent
        CanvasField.ConnectorMid -> item.connector?.let { CanvasFieldState.Present(JsonPrimitive(it.mid)) } ?: CanvasFieldState.Absent
    }
}

/**
 * The stored placement after writing [value] (already validated) into [field] of [stored]; the same string when
 * nothing changes, and [stored] unchanged when the field is absent there (an accepted no-op, §2.4). Null: no placement.
 */
fun withCanvasField(stored: String?, field: CanvasField, value: JsonElement?): String? {
    if (field == CanvasField.Placement) {
        return value?.takeUnless { it is JsonNull }?.let { CanvasJson.encode(CanvasJson.decode(CanvasPlacement.serializer(), it)) }
    }
    val item = CanvasJson.parse(stored) as? CanvasPlacement.Item ?: return stored
    val present = value?.takeUnless { it is JsonNull }
    val changed: CanvasPlacement.Item = when (field) {
        CanvasField.Placement -> error("handled above")
        CanvasField.At -> item.copy(at = CanvasJson.decode(CanvasAt.serializer(), present ?: return stored))
        CanvasField.Size -> item.copy(size = present?.let { CanvasJson.decode(CanvasSize.serializer(), it) })
        CanvasField.Z -> item.copy(z = FractionalIndex(present?.jsonPrimitive?.contentOrNull ?: return stored))
        CanvasField.Group -> item.copy(group = present?.jsonPrimitive?.contentOrNull)
        CanvasField.Color -> item.copy(color = present?.let { CanvasJson.decode(ItemColor.serializer(), it) })
        is CanvasField.Style -> {
            val text = present?.jsonPrimitive?.contentOrNull
            item.copy(style = if (text == null) item.style - field.key else item.style + (field.key to text))
        }
        CanvasField.ConnectorFrom -> item.copy(
            connector = item.connector?.copy(from = CanvasJson.decode(ConnectorEnd.serializer(), present ?: return stored)) ?: return stored,
        )
        CanvasField.ConnectorTo -> item.copy(
            connector = item.connector?.copy(to = CanvasJson.decode(ConnectorEnd.serializer(), present ?: return stored)) ?: return stored,
        )
        CanvasField.ConnectorRoute -> item.copy(
            connector = item.connector?.copy(route = CanvasJson.decode(ConnectorRoute.serializer(), present ?: return stored)) ?: return stored,
        )
        CanvasField.ConnectorHeads -> item.copy(
            connector = item.connector?.copy(heads = CanvasJson.decode(ConnectorHeads.serializer(), present ?: return stored)) ?: return stored,
        )
        CanvasField.ConnectorDash -> item.copy(
            connector = item.connector?.copy(dash = present?.jsonPrimitive?.booleanOrNull ?: return stored) ?: return stored,
        )
        CanvasField.ConnectorMid -> item.copy(
            connector = item.connector?.copy(mid = present?.jsonPrimitive?.doubleOrNull ?: return stored) ?: return stored,
        )
    }
    return CanvasJson.encode(changed)
}

/** Validates a `canvas.set` value on its own (shape, ranges, ids); references are checked by the applier. */
fun validateCanvasValue(field: CanvasField, value: JsonElement?) {
    val present = value?.takeUnless { it is JsonNull }
    if (present == null) {
        if (!field.acceptsNull) throw InvalidCanvasValue("canvas.set of this field needs a value")
        return
    }
    fun <T> strict(serializer: KSerializer<T>): T = try {
        CanvasJson.decodeStrict(serializer, present)
    } catch (bad: SerializationException) {
        throw InvalidCanvasValue(bad.message ?: "bad canvas value")
    } catch (bad: IllegalArgumentException) {
        throw InvalidCanvasValue(bad.message ?: "bad canvas value")
    }
    when (field) {
        CanvasField.Placement -> {
            if (present.toString().length > CanvasLimits.MAX_PLACEMENT_LENGTH) throw InvalidCanvasValue("placement longer than ${CanvasLimits.MAX_PLACEMENT_LENGTH}")
            when (val placement = strict(CanvasPlacement.serializer())) {
                is CanvasPlacement.Member -> requireUuid(placement.head.value, "in")
                is CanvasPlacement.Item -> validateItem(placement)
            }
        }
        CanvasField.At -> validateAt(strict(CanvasAt.serializer()))
        CanvasField.Size -> validateSize(strict(CanvasSize.serializer()))
        CanvasField.Z -> {
            val key = (present as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw InvalidCanvasValue("z is a string")
            validateZ(key)
        }
        CanvasField.Group -> {
            val group = (present as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw InvalidCanvasValue("group is a string")
            validateGroup(group)
        }
        CanvasField.Color -> strict(ItemColor.serializer())
        is CanvasField.Style -> {
            if (field.key !in CanvasLimits.STYLE_KEYS) throw InvalidCanvasValue("unknown style key ${field.key}")
            val text = (present as? JsonPrimitive)?.takeIf { it.isString }?.content ?: throw InvalidCanvasValue("a style value is a string")
            if (text.length > CanvasLimits.MAX_STYLE_VALUE_LENGTH) throw InvalidCanvasValue("style value too long")
        }
        CanvasField.ConnectorFrom, CanvasField.ConnectorTo -> validateEnd(strict(ConnectorEnd.serializer()))
        CanvasField.ConnectorRoute -> strict(ConnectorRoute.serializer())
        CanvasField.ConnectorHeads -> strict(ConnectorHeads.serializer())
        CanvasField.ConnectorDash -> if ((present as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull == null) throw InvalidCanvasValue("dash is true or false")
        CanvasField.ConnectorMid -> {
            val mid = (present as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull ?: throw InvalidCanvasValue("mid is a number")
            validateMid(mid)
        }
    }
}

private fun validateItem(item: CanvasPlacement.Item) {
    validateAt(item.at)
    item.size?.let(::validateSize)
    validateZ(item.z.key)
    item.group?.let(::validateGroup)
    for ((key, text) in item.style) {
        if (key !in CanvasLimits.STYLE_KEYS) throw InvalidCanvasValue("unknown style key $key")
        if (text.length > CanvasLimits.MAX_STYLE_VALUE_LENGTH) throw InvalidCanvasValue("style value too long")
    }
    if (item.kind == ItemKind.Connector) {
        val connector = item.connector ?: throw InvalidCanvasValue("a connector needs its ends")
        validateEnd(connector.from)
        validateEnd(connector.to)
        validateMid(connector.mid)
        if (item.color != null) throw InvalidCanvasValue("a connector has no colour")
    } else if (item.connector != null) {
        throw InvalidCanvasValue("only a connector has ends")
    }
}

private fun validateMid(mid: Double) {
    if (!mid.isFinite() || mid < -1.0 || mid > 2.0) throw InvalidCanvasValue("mid outside -1..2")
}

private fun validateAt(at: CanvasAt) {
    at.frame?.let { requireUuid(it.value, "at.frame") }
    requireCoordinate(at.x, "at.x")
    requireCoordinate(at.y, "at.y")
}

private fun validateSize(size: CanvasSize) {
    requireSize(size.w, "size.w")
    size.h?.let { requireSize(it, "size.h") }
}

private fun validateZ(key: String) {
    if (key.isEmpty() || key.length > 64) throw InvalidCanvasValue("z is not a fractional index")
    try {
        FractionalIndex(key)
    } catch (bad: IllegalArgumentException) {
        throw InvalidCanvasValue("z is not a fractional index")
    }
}

private fun validateGroup(group: String) {
    if (group.isEmpty() || group.length > CanvasLimits.MAX_GROUP_LENGTH) throw InvalidCanvasValue("bad group id")
}

private fun validateEnd(end: ConnectorEnd) {
    when (end) {
        is ConnectorEnd.OnItem -> {
            requireUuid(end.item.value, "end.item")
            if (!end.t.isFinite() || end.t < 0.0 || end.t > 1.0) throw InvalidCanvasValue("end.t outside 0..1")
        }
        is ConnectorEnd.Free -> {
            requireCoordinate(end.x, "end.x")
            requireCoordinate(end.y, "end.y")
        }
    }
}

private fun requireUuid(text: String, field: String) {
    if (!isValidUuid(text)) throw InvalidCanvasValue("$field is not a UUID")
}

private fun requireCoordinate(value: Double, field: String) {
    if (!value.isFinite() || value < -CanvasLimits.MAX_COORDINATE || value > CanvasLimits.MAX_COORDINATE) {
        throw InvalidCanvasValue("$field outside ±${CanvasLimits.MAX_COORDINATE}")
    }
}

/**
 * [stored] with every block id it names replaced through [copiedIds] (`page.copyBlocks`, duplicate, paste; §2.4). A
 * frame that wasn't copied is dropped (the item lands on the plane at the same relative coordinates); a member whose
 * head wasn't copied loses its placement (it shows in the "Unplaced" lane). Null when nothing is left.
 */
fun remapPlacement(stored: String, copiedIds: Map<BlockId, BlockId>): String? {
    val placement = CanvasJson.parse(stored) ?: return null
    val remapped: CanvasPlacement = when (placement) {
        is CanvasPlacement.Member -> CanvasPlacement.Member(copiedIds[placement.head] ?: return null)
        is CanvasPlacement.Item -> placement.copy(
            at = placement.at.copy(frame = placement.at.frame?.let { copiedIds[it] }),
            connector = placement.connector?.let { connector ->
                connector.copy(from = remapEnd(connector.from, copiedIds), to = remapEnd(connector.to, copiedIds))
            },
        )
    }
    return CanvasJson.encode(remapped)
}

private fun remapEnd(end: ConnectorEnd, copiedIds: Map<BlockId, BlockId>): ConnectorEnd = when (end) {
    is ConnectorEnd.OnItem -> copiedIds[end.item]?.let { end.copy(item = it) } ?: end
    is ConnectorEnd.Free -> end
}

private fun requireSize(value: Double, field: String) {
    if (!value.isFinite() || value < CanvasLimits.MIN_SIZE || value > CanvasLimits.MAX_SIZE) {
        throw InvalidCanvasValue("$field outside ${CanvasLimits.MIN_SIZE}..${CanvasLimits.MAX_SIZE}")
    }
}
