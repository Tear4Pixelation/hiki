package io.hiki.core.lang

import io.hiki.core.model.ChoiceId
import io.hiki.core.model.PageId
import io.hiki.core.model.PropertyId
import io.hiki.core.model.TypeId
import io.hiki.core.model.ValuePath
import kotlin.math.abs
import kotlin.math.floor
import kotlin.time.Instant

/**
 * An item (docs/databases.md D2.4): a page implementing [typeId] ([path] root), an embedded instance of [typeId] at
 * [path], or a container inside one (a Group value, [typeId] null). `this` of a formula is the page (or instance) it
 * runs on. Items order by page id, then path (D3.2: a fixed evaluation order on every device).
 */
data class ItemRef(val pageId: PageId, val path: ValuePath = ValuePath.ROOT, val typeId: TypeId? = null)

/** Values in evaluation. A select value is its choice; it compares with text by label (D3.2 "Selects"). */
sealed interface LangValue {
    data object Empty : LangValue
    data class Number(val value: Double) : LangValue
    data class Text(val value: String) : LangValue
    data class Checkbox(val value: Boolean) : LangValue

    /** `YYYY-MM-DD`. */
    data class Date(val value: String) : LangValue

    /** An ISO-8601 instant, as stored (properties.md §1.2). */
    data class DateTime(val value: String) : LangValue
    data class Choice(val choiceId: ChoiceId, val label: String) : LangValue
    data class ListValue(val values: List<LangValue>) : LangValue
    data class Items(val items: List<ItemRef>) : LangValue

    /** One page, instance or group container (`this`, `it`, a type-valued property's value). */
    data class Item(val ref: ItemRef) : LangValue
}

/** Empty: nothing, `""`, an empty list (D3.2). */
val LangValue.isEmpty: Boolean
    get() = when (this) {
        LangValue.Empty -> true
        is LangValue.Text -> value.isEmpty()
        is LangValue.ListValue -> values.isEmpty()
        is LangValue.Items -> items.isEmpty()
        else -> false
    }

/**
 * The data a formula reads (D3.5): implemented by the D4 index snapshot. Pure and non-suspending: evaluation never
 * touches storage. [field] reads a property of a page, instance or group container: a value, a [LangValue.Item] for a
 * Group or type-valued property, a list for a list property, [LangValue.Empty] when missing.
 */
interface FormulaData {
    /** Live items of [types] not in the trash, ordered by page id, then path. */
    fun items(types: Set<TypeId>): List<ItemRef>

    /** Every live page not in the trash, as an item without a type, ordered by page id (`pages()`). */
    fun allPages(): List<ItemRef>

    /** The live subpages of [pageId], as items of [typeId] (null: every subpage, as a page without a type). */
    fun children(pageId: PageId, typeId: TypeId?): List<ItemRef>

    /** A live page by id, as an item without a type; null if there is none. */
    fun page(pageId: PageId): ItemRef?

    fun field(container: ItemRef, propertyId: PropertyId): LangValue

    /** The title of the item's page (an instance's title is its page's, proposed 11). */
    fun title(item: ItemRef): String

    /** The tags of the item's page. */
    fun tags(item: ItemRef): List<String>

    /**
     * The pages tagged [tag], ignoring case, if the data keeps a tag index (D4.2); null otherwise. Only a shortcut for
     * `x in it.tags()` (D5.3 hoisting): the result must be what reading every page's [tags] gives.
     */
    fun pagesTagged(tag: String): Set<PageId>? = null

    /** The device's local date, `YYYY-MM-DD` (proposed 14). */
    val today: String
}

/** The display of a value (ui-code-field.md `format`): numbers to at most 2 decimals, Yes / No, “text”, "3 pages". */
fun formatValue(value: LangValue, titleOf: (ItemRef) -> String = { it.pageId.value }): String = when (value) {
    LangValue.Empty -> "Empty"
    is LangValue.Number -> formatNumber(value.value)
    is LangValue.Checkbox -> if (value.value) "Yes" else "No"
    is LangValue.Text -> if (value.value.isEmpty()) "Empty" else "“${value.value}”"
    is LangValue.Date -> value.value
    is LangValue.DateTime -> value.value
    is LangValue.Choice -> value.label
    is LangValue.ListValue -> if (value.values.isEmpty()) "Empty list" else value.values.joinToString(", ") { formatValue(it, titleOf) }
    is LangValue.Items -> "${value.items.size} page${if (value.items.size == 1) "" else "s"}"
    is LangValue.Item -> titleOf(value.ref)
}

/**
 * A number with at most [maxDecimals] decimals, rounded half away from zero, without exponent for ordinary
 * magnitudes. The same text on every platform (`Double.toString` differs between JVM and wasm).
 */
fun formatNumber(number: Double, maxDecimals: Int = 2): String {
    if (number.isNaN() || number.isInfinite()) return "Empty"
    val digits = maxDecimals.coerceIn(0, 6)
    var factor = 1L
    repeat(digits) { factor *= 10 }
    val magnitude = abs(number)
    if (magnitude * factor >= 9.0e15) return number.toLong().toString()
    val scaled = floor(magnitude * factor + 0.5).toLong()
    if (scaled == 0L) return "0"
    val whole = scaled / factor
    var fraction = (scaled % factor).toString().padStart(digits, '0').trimEnd('0')
    if (digits == 0) fraction = ""
    val sign = if (number < 0) "-" else ""
    return if (fraction.isEmpty()) "$sign$whole" else "$sign$whole.$fraction"
}

/** Rounds half away from zero to [digits] decimals (`round(x, digits)`), identically on every platform. */
internal fun roundNumber(number: Double, digits: Int): Double {
    var factor = 1.0
    repeat(digits.coerceIn(0, 12)) { factor *= 10.0 }
    val magnitude = floor(abs(number) * factor + 0.5) / factor
    return if (number < 0) -magnitude else magnitude
}

/** Days since 1970-01-01 of a `YYYY-MM-DD` date (proleptic Gregorian); null if it isn't one. */
internal fun epochDayOf(date: String): Long? {
    if (!isIsoDate(date)) return null
    val year = date.substring(0, 4).toLong()
    val month = date.substring(5, 7).toLong()
    val day = date.substring(8, 10).toLong()
    val adjustedYear = if (month <= 2) year - 1 else year
    val era = (if (adjustedYear >= 0) adjustedYear else adjustedYear - 399) / 400
    val yearOfEra = adjustedYear - era * 400
    val dayOfYear = (153 * (if (month > 2) month - 3 else month + 9) + 2) / 5 + day - 1
    val dayOfEra = yearOfEra * 365 + yearOfEra / 4 - yearOfEra / 100 + dayOfYear
    return era * 146097 + dayOfEra - 719468
}

/** Milliseconds since the epoch of a date (midnight UTC) or date-time; null if unreadable. */
internal fun instantMillis(value: LangValue): Long? = when (value) {
    is LangValue.Date -> epochDayOf(value.value)?.let { it * 86_400_000L }
    is LangValue.DateTime -> runCatching { Instant.parse(value.value).toEpochMilliseconds() }.getOrNull()
    else -> null
}
