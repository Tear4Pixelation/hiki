package io.hiki.core.databases

import io.hiki.core.ordering.FractionalIndex
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlin.jvm.JvmInline

/** A view slot of one database block (a UUID scoped to the block; a pasted copy may reuse ids). */
@Serializable
@JvmInline
value class ViewSlotId(val value: String) {
    override fun toString(): String = value

    companion object {
        fun generate(): ViewSlotId = ViewSlotId(io.hiki.core.model.newUuidV7())
    }
}

/** A saved view (D11, [io.hiki.core.model.SavedView]): blocks refer to it by id. */
@Serializable
@JvmInline
value class SavedViewId(val value: String) {
    override fun toString(): String = value

    companion object {
        fun generate(): SavedViewId = SavedViewId(io.hiki.core.model.newUuidV7())
    }
}

/**
 * A database block's configuration (docs/databases.md D1.2), stored as the block's text: a `hiki-database` fenced
 * block with canonical JSON ([renderDatabaseBlock]). Views are keyed for per-field last-writer-wins and ordered by
 * position, then id; removed views stay as tombstones.
 */
@Serializable
data class DatabaseConfig(
    val version: Int = 1,
    val height: BlockHeight = BlockHeight.Fit,
    val views: Map<ViewSlotId, ViewSlot> = emptyMap(),
)

@Serializable
sealed interface BlockHeight {
    /** Up to half the screen, then scroll (default). */
    @Serializable @SerialName("fit")
    data object Fit : BlockHeight

    /** The drag handle's height, [MIN_HEIGHT]..[MAX_HEIGHT] dp. */
    @Serializable @SerialName("fixed")
    data class Fixed(val px: Int) : BlockHeight

    /** Never scroll. */
    @Serializable @SerialName("all")
    data object All : BlockHeight

    companion object {
        const val MIN_HEIGHT: Int = 120
        const val MAX_HEIGHT: Int = 4000
    }
}

@Serializable
sealed interface ViewSlot {
    val position: FractionalIndex
    val deleted: Boolean

    /** A view that lives in this block only. */
    @Serializable @SerialName("local")
    data class Local(override val position: FractionalIndex, override val deleted: Boolean = false, val view: ViewConfig) : ViewSlot

    /** A reference to a saved view (D11), shown with `this` bound to this block's page. */
    @Serializable @SerialName("saved")
    data class Saved(override val position: FractionalIndex, override val deleted: Boolean = false, val savedViewId: SavedViewId) : ViewSlot
}

@Serializable
enum class ViewKind {
    @SerialName("table") Table,
    @SerialName("board") Board,
}

/** One row per page, or one row per item (instance) (VISION: per-view toggle). */
@Serializable
enum class RowMode {
    @SerialName("perPage") PerPage,
    @SerialName("perInstance") PerInstance,
}

@Serializable
data class ViewConfig(
    /** 1..200 chars, no control characters. */
    val name: String,
    val kind: ViewKind = ViewKind.Table,
    /** D2: sources, conditions, group and sort as code; empty for a new block that has no sources yet (G1). */
    val query: StoredCode = StoredCode.EMPTY,
    /** [FieldKey]s; the title is always the first column and implicit. Absent = hidden. */
    val columns: Map<FieldKey, ColumnConfig> = emptyMap(),
    val rowMode: RowMode = RowMode.PerPage,
    val showIncomplete: Boolean = false,
    val footer: Boolean = false,
    val groupFooter: Boolean = false,
    /** D6: absent = "Calculate" (none). */
    val footerCells: Map<FieldKey, FooterCell> = emptyMap(),
    val groupHeader: GroupHeaderConfig = GroupHeaderConfig.Preview,
    /**
     * A board's own column order (ui-select.md "Board", OPS_VERSION 17): the grouping select's choice ids in column
     * order. Null = in sync: the columns follow the choice order (every board made before 17). Choices it doesn't list
     * follow, in choice order; unknown ids are ignored. Omitted from the JSON while null. Kept apart from the planned
     * `BoardOptions` (database-views design) on purpose, see ui-select.md "Model".
     */
    val boardColumnOrder: List<io.hiki.core.model.ChoiceId>? = null,
    /**
     * A board's own options (ui-databases.md "View kinds", OPS_VERSION 18): its columns, card size and empty columns.
     * Null on a table, and on a board from before 18 (a legacy board: its query's group is its columns, see
     * [effectiveBoard]); the server converts those at once (`planBoardAdoptions`). Kept when the kind changes, so
     * Board → Table → Board restores it. Omitted from the JSON while null.
     */
    val board: BoardOptions? = null,
)

/**
 * A board's options (ui-databases.md "Kind options in the view row"). [columns]: the select property whose choices are
 * the columns (a [FieldKey] of a `FieldRef.Property`), null until chosen. The query's group is a second level: the
 * swimlanes. Defaults are left out of the JSON, so `BoardOptions()` is `{}`.
 */
@Serializable
data class BoardOptions(
    val columns: FieldKey? = null,
    val cardSize: CardSize = CardSize.Medium,
    val emptyColumns: EmptyColumns = EmptyColumns.Show,
)

/** A board's card size: Small (title only), Medium (title and card properties, the default), Large (one property per line). */
@Serializable
enum class CardSize {
    @SerialName("small") Small,
    @SerialName("medium") Medium,
    @SerialName("large") Large,
}

/** Shown: every choice plus "No value" (the default); Hidden: only columns with cards in at least one lane. */
@Serializable
enum class EmptyColumns {
    @SerialName("show") Show,
    @SerialName("hide") Hide,
}

/** [choices] in [order] (a board's own column order, null = in sync): the ones it lists first, then the rest in choice order. */
fun <Choice> orderedByBoard(choices: List<Choice>, idOf: (Choice) -> io.hiki.core.model.ChoiceId, order: List<io.hiki.core.model.ChoiceId>?): List<Choice> {
    if (order.isNullOrEmpty()) return choices
    val rank = order.withIndex().associate { (index, id) -> id to index }
    val (listed, rest) = choices.partition { idOf(it) in rank }
    return listed.sortedBy { rank.getValue(idOf(it)) } + rest
}

/** [width] in dp, [MIN_WIDTH]..[MAX_WIDTH]. */
@Serializable
data class ColumnConfig(val position: FractionalIndex, val width: Int) {
    companion object {
        const val MIN_WIDTH: Int = 48
        const val MAX_WIDTH: Int = 1200
    }
}

/** D6 footer presets (the mockup's `aggPresets`). */
@Serializable
enum class AggregateKind {
    @SerialName("count") Count,
    @SerialName("countEmpty") CountEmpty,
    @SerialName("sum") Sum,
    @SerialName("average") Average,
    @SerialName("min") Min,
    @SerialName("max") Max,
    @SerialName("earliest") Earliest,
    @SerialName("latest") Latest,
}

@Serializable
sealed interface FooterCell {
    @Serializable @SerialName("preset")
    data class Preset(val kind: AggregateKind, val splitBy: FieldRef? = null) : FooterCell

    /** A formula over `rows` (D6.2); [label] 0..60 chars. */
    @Serializable @SerialName("custom")
    data class Custom(val label: String, val formula: StoredCode) : FooterCell
}

@Serializable
sealed interface GroupHeaderConfig {
    /** The group page's preview properties (proposed 28). */
    @Serializable @SerialName("preview")
    data object Preview : GroupHeaderConfig

    @Serializable @SerialName("none")
    data object None : GroupHeaderConfig

    @Serializable @SerialName("fields")
    data class Fields(val fields: List<FieldRef>) : GroupHeaderConfig
}

/** Limits of D1.3 (validation: `malformed`). */
object DatabaseLimits {
    const val MAX_CONFIG_LENGTH: Int = 64 * 1024
    const val MAX_SLOTS: Int = 32
    const val MAX_COLUMNS: Int = 200
    const val MAX_FOOTER_CELLS: Int = 200
    const val MAX_CODE_LENGTH: Int = 10_000
    const val MAX_NAME_LENGTH: Int = 200
    const val MAX_FOOTER_LABEL_LENGTH: Int = 60
    const val MAX_GROUP_HEADER_FIELDS: Int = 50
}

/** The fence's info string. */
const val DATABASE_INFO_STRING: String = "hiki-database"

private const val FENCE = "```"
private const val OPENING = FENCE + DATABASE_INFO_STRING + "\n"
private const val CLOSING = "\n" + FENCE

/**
 * Strict JSON for configs: unknown fields make a config unreadable, so an older client never rewrites (and so drops)
 * fields a newer one added (**proposed** 51); defaults are left out, so equal configs give equal text.
 */
@OptIn(ExperimentalSerializationApi::class)
internal val DatabaseJson: Json = Json {
    ignoreUnknownKeys = false
    encodeDefaults = false
    explicitNulls = false
    classDiscriminator = "type"
}

/** Whether [text] is a database block (by its first line), readable or not. */
fun isDatabaseBlockText(text: String): Boolean = text.startsWith(FENCE + DATABASE_INFO_STRING) &&
    text.substring(FENCE.length + DATABASE_INFO_STRING.length).let { it.isEmpty() || it[0] == '\n' || it.substringBefore('\n').isBlank() }

/** The config of a database block's [text]; null if it isn't one or can't be read (D1.4). */
fun parseDatabaseBlock(text: String): DatabaseConfig? {
    if (!isDatabaseBlockText(text) || text.length > DatabaseLimits.MAX_CONFIG_LENGTH + OPENING.length + CLOSING.length) return null
    val bodyStart = text.indexOf('\n')
    if (bodyStart < 0) return null
    val closing = text.lastIndexOf('\n')
    if (closing <= bodyStart || text.substring(closing + 1).trimEnd() != FENCE) return null
    val body = text.substring(bodyStart + 1, closing)
    val config = runCatching { DatabaseJson.decodeFromString(DatabaseConfig.serializer(), body) }.getOrNull() ?: return null
    return config.takeIf { it.version == 1 && validateConfig(it) == null }
}

/** The block text of [config]: the fence, its canonical JSON (keys sorted, no whitespace, defaults left out), the fence. */
fun renderDatabaseBlock(config: DatabaseConfig): String = OPENING + canonicalJson(config) + CLOSING

/** [config] as canonical JSON. */
fun canonicalJson(config: DatabaseConfig): String = canonical(DatabaseJson.encodeToJsonElement(DatabaseConfig.serializer(), config)).toString()

/** [value] encoded with [serializer], canonical. */
internal fun <T> canonicalElement(serializer: KSerializer<T>, value: T): JsonElement = canonical(DatabaseJson.encodeToJsonElement(serializer, value))

/** Objects with their keys sorted, recursively. */
internal fun canonical(element: JsonElement): JsonElement = when (element) {
    is JsonObject -> JsonObject(element.entries.sortedBy { it.key }.associateTo(LinkedHashMap()) { (key, value) -> key to canonical(value) })
    is JsonArray -> JsonArray(element.map(::canonical))
    else -> element
}

/** The live slots of [config] in display order (position, then id); tombstones left out. */
fun liveSlots(config: DatabaseConfig): List<Pair<ViewSlotId, ViewSlot>> =
    config.views.entries.filter { !it.value.deleted }.sortedWith(compareBy({ it.value.position }, { it.key.value })).map { it.key to it.value }

/** The first problem with [config] against D1.3's limits; null if it is fine. */
fun validateConfig(config: DatabaseConfig): String? {
    if (config.version != 1) return "unknown config version ${config.version}"
    if (config.views.size > DatabaseLimits.MAX_SLOTS) return "more than ${DatabaseLimits.MAX_SLOTS} view slots"
    validateHeight(config.height)?.let { return it }
    for ((slotId, slot) in config.views) {
        if (!io.hiki.core.model.isValidUuid(slotId.value)) return "slot id is not a UUID"
        validateSlot(slot)?.let { return it }
    }
    return null
}

internal fun validateHeight(height: BlockHeight): String? =
    if (height is BlockHeight.Fixed && height.px !in BlockHeight.MIN_HEIGHT..BlockHeight.MAX_HEIGHT) "height out of range" else null

internal fun validateSlot(slot: ViewSlot): String? {
    validatePosition(slot.position)?.let { return it }
    return when (slot) {
        is ViewSlot.Local -> validateView(slot.view)
        is ViewSlot.Saved -> if (io.hiki.core.model.isValidUuid(slot.savedViewId.value)) null else "saved view id is not a UUID"
    }
}

internal fun validatePosition(position: FractionalIndex): String? =
    if (position.key.isEmpty() || position.key.length > io.hiki.core.operations.OperationLimits.MAX_POSITION_LENGTH) "bad position" else null

internal fun validateName(name: String): String? = when {
    name.isEmpty() || name.length > DatabaseLimits.MAX_NAME_LENGTH -> "a view name needs 1..${DatabaseLimits.MAX_NAME_LENGTH} characters"
    name.any { it.isISOControl() } -> "a view name contains control characters"
    else -> null
}

internal fun validateCode(code: StoredCode): String? = when {
    code.text.length > DatabaseLimits.MAX_CODE_LENGTH -> "code longer than ${DatabaseLimits.MAX_CODE_LENGTH}"
    code.text.any { it.isISOControl() && it != '\n' && it != '\t' } -> "code contains control characters"
    code.v < 1 -> "bad language version"
    else -> null
}

internal fun validateKey(key: FieldKey): String? = if (parseFieldKey(key) == null) "malformed field key" else null

internal fun validateColumn(column: ColumnConfig): String? =
    validatePosition(column.position) ?: if (column.width !in ColumnConfig.MIN_WIDTH..ColumnConfig.MAX_WIDTH) "column width out of range" else null

internal fun validateFooterCell(cell: FooterCell): String? = when (cell) {
    is FooterCell.Preset -> cell.splitBy?.let { validateFieldRef(it) }
    is FooterCell.Custom -> when {
        cell.label.length > DatabaseLimits.MAX_FOOTER_LABEL_LENGTH || cell.label.any { it.isISOControl() } -> "bad footer label"
        else -> validateCode(cell.formula)
    }
}

internal fun validateFieldRef(field: FieldRef): String? = if (parseFieldKey(field.fieldKey) != field) "malformed field" else null

internal fun validateGroupHeader(header: GroupHeaderConfig): String? = when (header) {
    is GroupHeaderConfig.Fields -> if (header.fields.size > DatabaseLimits.MAX_GROUP_HEADER_FIELDS) "too many header fields" else header.fields.firstNotNullOfOrNull(::validateFieldRef)
    else -> null
}

internal fun validateView(view: ViewConfig): String? {
    validateName(view.name)?.let { return it }
    validateCode(view.query)?.let { return it }
    if (view.columns.size > DatabaseLimits.MAX_COLUMNS) return "more than ${DatabaseLimits.MAX_COLUMNS} columns"
    if (view.footerCells.size > DatabaseLimits.MAX_FOOTER_CELLS) return "more than ${DatabaseLimits.MAX_FOOTER_CELLS} footer cells"
    for ((key, column) in view.columns) (validateKey(key) ?: validateColumn(column))?.let { return it }
    for ((key, cell) in view.footerCells) (validateKey(key) ?: validateFooterCell(cell))?.let { return it }
    view.boardColumnOrder?.let { order -> validateBoardColumnOrder(order)?.let { return it } }
    view.board?.let { board -> validateBoardOptions(board)?.let { return it } }
    return validateGroupHeader(view.groupHeader)
}

/** A board's options: its columns, when set, a property's well-formed field key. */
internal fun validateBoardOptions(board: BoardOptions): String? {
    val columns = board.columns ?: return null
    return if (parseFieldKey(columns) !is FieldRef.Property) "board columns are not a property" else null
}

/** A board's column order: at most as many ids as a select has choices, each a UUID, none twice. */
internal fun validateBoardColumnOrder(order: List<io.hiki.core.model.ChoiceId>): String? = when {
    order.size > io.hiki.core.properties.PropertyLimits.MAX_CHOICES -> "more than ${io.hiki.core.properties.PropertyLimits.MAX_CHOICES} board columns"
    order.toSet().size != order.size -> "a board column twice"
    order.any { !io.hiki.core.model.isValidUuid(it.value) } -> "a board column is not a choice id"
    else -> null
}

/** The serializer of a board column order's field value (an empty list = in sync). */
internal val boardColumnOrderSerializer: KSerializer<List<io.hiki.core.model.ChoiceId>> =
    kotlinx.serialization.builtins.ListSerializer(io.hiki.core.model.ChoiceId.serializer())

/** Kept for symmetry with other value serializers used by [DatabaseField] values. */
internal val booleanSerializer: KSerializer<Boolean> = Boolean.serializer()
internal val stringSerializer: KSerializer<String> = String.serializer()
