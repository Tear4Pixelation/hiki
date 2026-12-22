package io.hiki.core.model

import io.hiki.core.databases.StoredCode
import io.hiki.core.ordering.FractionalIndex
import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonClassDiscriminator

/**
 * What a page stores in one node of its property tree (docs/properties.md §1.3). Every value keeps its **own** kind;
 * a value whose kind does not match its property's declared [ValueType] makes the page incomplete, and its content
 * is still there. Container kinds ([Group], [ListValue], [Instance]) are headers: their contents are child rows.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@JsonClassDiscriminator("kind")
sealed interface PropertyValue {
    val valueKind: ValueKind

    @Serializable
    @SerialName("text")
    data class Text(val text: String) : PropertyValue {
        override val valueKind: ValueKind get() = ValueKind.Text
    }

    /** A decimal number kept as text, so no precision is lost (docs/properties.md §1.3, proposed). */
    @Serializable
    @SerialName("number")
    data class Number(val number: String) : PropertyValue {
        override val valueKind: ValueKind get() = ValueKind.Number
    }

    @Serializable
    @SerialName("checkbox")
    data class Checkbox(val checked: Boolean) : PropertyValue {
        override val valueKind: ValueKind get() = ValueKind.Checkbox
    }

    /** `YYYY-MM-DD`. */
    @Serializable
    @SerialName("date")
    data class Date(val date: String) : PropertyValue {
        override val valueKind: ValueKind get() = ValueKind.Date
    }

    /** A UTC instant in canonical ISO-8601 form (`2026-11-14T10:00:00Z`). */
    @Serializable
    @SerialName("dateTime")
    data class DateTime(val dateTime: String) : PropertyValue {
        override val valueKind: ValueKind get() = ValueKind.DateTime
    }

    /** One of the property's choices, by id (relabelling a choice changes no value). */
    @Serializable
    @SerialName("select")
    data class Select(val choiceId: ChoiceId) : PropertyValue {
        override val valueKind: ValueKind get() = ValueKind.Select
    }

    /**
     * A tag (VISION §4, G21; docs/properties.md §1.10): the tag's text as stored on pages (`normalizeTag`: trimmed, no
     * leading `#`), e.g. `Subject.subjectTag = physics`. Matches a page's tags ignoring case.
     */
    @Serializable
    @SerialName("tag")
    data class Tag(val tag: String) : PropertyValue {
        override val valueKind: ValueKind get() = ValueKind.Tag
    }

    /** Explicitly empty (Option B): not the same as a missing value. */
    @Serializable
    @SerialName("empty")
    data object Empty : PropertyValue {
        override val valueKind: ValueKind get() = ValueKind.Empty
    }

    /** An untyped group; its fields are child rows. */
    @Serializable
    @SerialName("group")
    data object Group : PropertyValue {
        override val valueKind: ValueKind get() = ValueKind.Group
    }

    /** A list; its elements are child rows with element segments, ordered by position. */
    @Serializable
    @SerialName("list")
    data object ListValue : PropertyValue {
        override val valueKind: ValueKind get() = ValueKind.List
    }

    /** An embedded instance of a type; its properties are child rows. */
    @Serializable
    @SerialName("instance")
    data class Instance(val typeId: TypeId) : PropertyValue {
        override val valueKind: ValueKind get() = ValueKind.Instance
    }
}

/** The kind of a [PropertyValue], for reports (completeness, conversion previews). */
enum class ValueKind { Text, Number, Checkbox, Date, DateTime, Select, Empty, Group, List, Instance, Tag }

val PropertyValue.isContainer: Boolean
    get() = this is PropertyValue.Group || this is PropertyValue.ListValue || this is PropertyValue.Instance

/**
 * One choice of a select property. Its place in [ValueType.Select.choices] is its order (`property.moveChoice`).
 *
 * [color] and [icon] (OPS_VERSION 17, docs/properties.md §1.11, ui-select.md) are absent unless set, so a choice
 * without them has exactly its old JSON. [color] is a preset name (`ChoiceColors.PRESETS`, the app derives a light
 * and a dark tonal pair from it) or a custom seed colour `#rrggbb`; null is the neutral default. [icon] is an emoji
 * or a Material Symbols name (`isValidChoiceIcon`); null is none. A whole-list retype never changes them for choices
 * that stay (`keepChoiceStyles`): they change only through `property.setChoiceColor` / `property.setChoiceIcon`.
 */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
data class SelectChoice(
    val id: ChoiceId,
    val label: String,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val color: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val icon: String? = null,
)

/** What a property declares its values to be (docs/properties.md §1.2). */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@JsonClassDiscriminator("kind")
sealed interface ValueType {
    @Serializable
    @SerialName("text")
    data object Text : ValueType

    @Serializable
    @SerialName("number")
    data object Number : ValueType

    @Serializable
    @SerialName("checkbox")
    data object Checkbox : ValueType

    @Serializable
    @SerialName("date")
    data object Date : ValueType

    @Serializable
    @SerialName("dateTime")
    data object DateTime : ValueType

    @Serializable
    @SerialName("select")
    data class Select(val choices: List<SelectChoice>) : ValueType

    /**
     * A tag picked from the workspace's tags (VISION §4 "`Tag` property type", G21; docs/properties.md §1.10), e.g.
     * `Subject.subjectTag: Tag`, so a database can group by "the Subject whose subjectTag is in tags".
     */
    @Serializable
    @SerialName("tag")
    data object Tag : ValueType

    /** A list of any value type; lists nest. */
    @Serializable
    @SerialName("list")
    data class ListOf(val element: ValueType) : ValueType

    /** An embedded instance of [typeId] (`deadline: Deadline`). Not a link: links come later as their own kind. */
    @Serializable
    @SerialName("type")
    data class TypeRef(val typeId: TypeId) : ValueType

    /** An untyped group with any contents. */
    @Serializable
    @SerialName("group")
    data object Group : ValueType

    /**
     * A computed property (docs/databases.md D5): its value is calculated by [PropertyDefinition.formula], never
     * stored. Never shareable, never "may be empty", no default; only as a property's own type (not in a list).
     */
    @Serializable
    @SerialName("computed")
    data object Computed : ValueType
}

/** The types this value type embeds directly (through lists), for the embedding cycle check. */
fun ValueType.embeddedTypeIds(): Set<TypeId> = when (this) {
    is ValueType.TypeRef -> setOf(typeId)
    is ValueType.ListOf -> element.embeddedTypeIds()
    else -> emptySet()
}

/**
 * The value type's **share key** (docs/properties.md §1.4): two shareable properties share one value only if they have
 * the same name *and* the same share key (user decision 2026-11-14: "sharing needs the same name and the same value
 * type"). Equal value types have equal keys; a select's key covers its choice ids (not their labels, which no value
 * stores), as a 64-bit hash so the key stays short. Characters: letters, digits, `(`, `)`, `#`, `-`; never `:`.
 */
val ValueType.shareKey: String
    get() = when (this) {
        ValueType.Text -> "text"
        ValueType.Number -> "number"
        ValueType.Checkbox -> "checkbox"
        ValueType.Date -> "date"
        ValueType.DateTime -> "dateTime"
        ValueType.Group -> "group"
        ValueType.Computed -> "computed"
        ValueType.Tag -> "tag"
        is ValueType.Select -> "select#" + fnv1a64Hex(choices.map { it.id.value }.sorted().joinToString(","))
        is ValueType.ListOf -> "list(" + element.shareKey + ")"
        is ValueType.TypeRef -> "type(" + typeId.value + ")"
    }

/** FNV-1a, 64 bit, over the UTF-8 bytes of [text], as 16 lowercase hex digits. Identical on every platform. */
internal fun fnv1a64Hex(text: String): String {
    var hash = 0xcbf29ce484222325UL
    for (byte in text.encodeToByteArray()) {
        hash = hash xor byte.toUByte().toULong()
        hash *= 0x100000001b3UL
    }
    return hash.toString(16).padStart(16, '0')
}

/** One step of a [ValuePath] (docs/properties.md §1.4). */
sealed interface PathSegment {
    /** The wire and storage form: a two-character prefix and the id or name. */
    val wire: String

    /** A non-shareable declared property, keyed by id so renaming the property touches no value. */
    data class Property(val propertyId: PropertyId) : PathSegment {
        override val wire: String get() = PROPERTY_PREFIX + propertyId.value
    }

    /** An ad-hoc property (the page's own), keyed by its name. */
    data class Name(val name: String) : PathSegment {
        override val wire: String get() = NAME_PREFIX + name
    }

    /**
     * A **shareable** declared property, keyed by its name and its value type's [shareKey]: every shareable property
     * with the same name and the same value type reads the same value (docs/properties.md §1.4). Wire form
     * `s:<shareKey>:<name>`; the key never contains `:`, the name may.
     */
    data class Shared(val name: String, val shareKey: String) : PathSegment {
        override val wire: String get() = SHARED_PREFIX + shareKey + ":" + name
    }

    /** One element of a list. */
    data class Element(val elementId: ElementId) : PathSegment {
        override val wire: String get() = ELEMENT_PREFIX + elementId.value
    }

    companion object {
        const val PROPERTY_PREFIX: String = "p:"
        const val NAME_PREFIX: String = "n:"
        const val SHARED_PREFIX: String = "s:"
        const val ELEMENT_PREFIX: String = "e:"

        /** Parses a segment's wire form; throws [IllegalArgumentException] for an unknown prefix. */
        fun parse(wire: String): PathSegment = when {
            wire.startsWith(PROPERTY_PREFIX) -> Property(PropertyId(wire.substring(PROPERTY_PREFIX.length)))
            wire.startsWith(NAME_PREFIX) -> Name(wire.substring(NAME_PREFIX.length))
            wire.startsWith(SHARED_PREFIX) -> {
                val rest = wire.substring(SHARED_PREFIX.length)
                val separator = rest.indexOf(':')
                require(separator >= 0) { "shared segment without a share key" }
                Shared(name = rest.substring(separator + 1), shareKey = rest.substring(0, separator))
            }
            wire.startsWith(ELEMENT_PREFIX) -> Element(ElementId(wire.substring(ELEMENT_PREFIX.length)))
            else -> throw IllegalArgumentException("unknown path segment prefix")
        }
    }
}

/** The display name of a property segment: the name of a [PathSegment.Name] or [PathSegment.Shared], else null. */
val PathSegment.propertyName: String?
    get() = when (this) {
        is PathSegment.Name -> name
        is PathSegment.Shared -> name
        else -> null
    }

/**
 * Where a value lives inside its page: segments from the page root down to the node. Serialized as a JSON array of
 * segment wire forms (`["p:…", "e:…", "n:city"]`). The [ROOT] path (no segments) is the page itself; it never names a
 * stored row.
 */
@Serializable(with = ValuePathSerializer::class)
data class ValuePath(val segments: List<PathSegment>) {
    val isRoot: Boolean get() = segments.isEmpty()

    val depth: Int get() = segments.size

    // Derived once per instance (the query index and completeness read them for every row, docs/databases.md D4.4).
    // Not part of equality; a race only computes the same value twice.
    private var parentCache: ValuePath? = null
    private var storageKeyCache: String? = null

    /** The path of the containing node, [ROOT] for a top-level property; null for [ROOT] itself. */
    val parent: ValuePath?
        get() = if (segments.isEmpty()) null else parentCache ?: ValuePath(segments.dropLast(1)).also { parentCache = it }

    val last: PathSegment? get() = segments.lastOrNull()

    fun child(segment: PathSegment): ValuePath = ValuePath(segments + segment).also { child ->
        child.parentCache = this
        child.storageKeyCache = if (segments.isEmpty()) segment.wire else storageKey + STORAGE_SEPARATOR + segment.wire
    }

    /** True if this path is [other] or one of its ancestors. */
    fun isPrefixOf(other: ValuePath): Boolean =
        other.segments.size >= segments.size && other.segments.subList(0, segments.size) == segments

    /** [other] (which this path is a prefix of) re-rooted under [newPrefix]. */
    fun replacePrefixOf(other: ValuePath, newPrefix: ValuePath): ValuePath {
        require(isPrefixOf(other)) { "not a prefix" }
        return ValuePath(newPrefix.segments + other.segments.drop(segments.size))
    }

    /** Segments joined by U+001F, which no name can contain (no control characters). Sorts parents before children. */
    val storageKey: String
        get() = storageKeyCache ?: segments.joinToString(STORAGE_SEPARATOR.toString()) { it.wire }.also { storageKeyCache = it }

    override fun toString(): String = segments.joinToString("/") { it.wire }

    companion object {
        const val STORAGE_SEPARATOR: Char = '\u001F'
        val ROOT: ValuePath = ValuePath(emptyList())

        fun of(vararg segments: PathSegment): ValuePath = ValuePath(segments.toList())

        fun fromStorageKey(key: String): ValuePath =
            if (key.isEmpty()) ROOT else ValuePath(key.split(STORAGE_SEPARATOR).map(PathSegment::parse))
    }
}

object ValuePathSerializer : KSerializer<ValuePath> {
    private val delegate = ListSerializer(String.serializer())

    @OptIn(ExperimentalSerializationApi::class)
    override val descriptor: SerialDescriptor = SerialDescriptor("io.hiki.core.model.ValuePath", delegate.descriptor)

    override fun serialize(encoder: Encoder, value: ValuePath) {
        encoder.encodeSerializableValue(delegate, value.segments.map { it.wire })
    }

    override fun deserialize(decoder: Decoder): ValuePath {
        val wires = decoder.decodeSerializableValue(delegate)
        return try {
            ValuePath(wires.map(PathSegment::parse))
        } catch (failure: IllegalArgumentException) {
            throw SerializationException("invalid value path: ${failure.message}")
        }
    }
}

/** A global type: a named collection of properties (docs/properties.md §1.1). */
@Serializable
@SerialName("type")
data class TypeDefinition(
    val id: TypeId,
    val name: String,
    override val deleted: Boolean = false,
    /** A Material Symbols name (`menu_book`) shown on chips, segment headers and instance rows; null = the default. */
    val icon: String? = null,
) : Row {
    override val entityKind: EntityKind get() = EntityKind.Type
    override val entityId: String get() = id.value
}

/** A property defined inside the type [typeId] (docs/properties.md §1.1, §1.2), at its top level or inside a Group property (§1.8). */
@OptIn(ExperimentalSerializationApi::class)
@Serializable
@SerialName("property")
data class PropertyDefinition(
    val id: PropertyId,
    val typeId: TypeId,
    val name: String,
    val valueType: ValueType,
    /** Option B: whether an explicitly empty value counts as implemented. */
    val mayBeEmpty: Boolean = false,
    /**
     * Same-named properties of two of a page's types share one value only if both are shareable and their value types
     * are equal (VISION.md §3, user decision 2026-11-14).
     */
    val shareable: Boolean = false,
    /** Used when the type is added to a page; null = no default. */
    val defaultValue: PropertyValue? = null,
    /** Order among the type's properties. */
    val position: FractionalIndex,
    override val deleted: Boolean = false,
    /** Shown in the collapsed view of every page of the type ("All “Book” pages", ui-properties.md B1). */
    val preview: Boolean = false,
    /**
     * The Group property of the same type this property is a **subproperty** of (`ka.num`: `num`'s parent is `ka`), or
     * null for a top-level property (docs/properties.md §1.8). Set at creation (`property.createChild`), never changed.
     * Its value lives inside the parent's value: at the parent's slot + [slotSegment]. It applies only while the parent
     * is live and declares `group`; otherwise it is dormant (kept, but neither shown, required, filled nor previewed).
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val parentId: PropertyId? = null,
    /** The name the collapsed preview shows instead of the property's name ("KA number"); null = the name. */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val previewName: String? = null,
    /**
     * The subproperty that received this property's values when it was converted to Group with "Move them into a
     * subproperty" (`property.setNestedInto`, docs/properties.md §1.9); null otherwise. A value of that subproperty's
     * kind written later at this group's slot by a device that had not seen the conversion goes into it
     * ([io.hiki.core.operations.valueSetTarget]).
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val nestedInto: PropertyId? = null,
    /**
     * A computed property's formula (docs/databases.md D5.1), the text as written (D12: plain text); null = no formula
     * yet. Set by `property.setFormula`, which is accepted on any property (proposed 25): ignored while the property
     * declares another value type (a retype away from Computed clears it, `planRetype`).
     */
    @EncodeDefault(EncodeDefault.Mode.NEVER)
    val formula: StoredCode? = null,
) : Row {
    override val entityKind: EntityKind get() = EntityKind.Property
    override val entityId: String get() = id.value

    /** True for a top-level property of its type, false for a subproperty of a Group property. */
    val isTopLevel: Boolean get() = parentId == null

    /**
     * Whether an explicitly empty value counts as implemented: [mayBeEmpty], except for a Group property, which is a
     * container and never empty itself (VISION.md §3, "Groups are containers", docs/properties.md §1.9). A Group's
     * stored flag is ignored (kept, so a retype back to another type brings it back).
     */
    val allowsEmpty: Boolean get() = mayBeEmpty && valueType != ValueType.Group && valueType != ValueType.Computed

    /** True for a computed property (docs/databases.md D5): read-only, never stored, never missing. */
    val isComputed: Boolean get() = valueType == ValueType.Computed

    /**
     * Whether the property shares its value by name: [shareable], except for a computed property, which stores nothing
     * (D5.1; a flag reaching it by a race is kept and ignored, like [allowsEmpty]).
     */
    val isShareable: Boolean get() = shareable && valueType != ValueType.Computed

    /** True for a property declaring `group`: always present on its type's pages, only its subproperties can be missing. */
    val isGroup: Boolean get() = valueType == ValueType.Group

    /** Where this property's value lives inside a container (docs/properties.md §1.4). */
    val slotSegment: PathSegment
        get() = slotSegmentFor(valueType)

    /** Where this property's value would live if it declared [declaredType] (a retype moves shareable values). */
    fun slotSegmentFor(declaredType: ValueType): PathSegment =
        if (shareable && declaredType != ValueType.Computed) PathSegment.Shared(name, declaredType.shareKey) else PathSegment.Property(id)
}

/** The page [pageId] implements the type [typeId] (nominal, declared). One row per pair. */
@Serializable
@SerialName("membership")
data class TypeMembership(
    val pageId: PageId,
    val typeId: TypeId,
    override val deleted: Boolean = false,
    /**
     * Order among the page's types ("in the order the types were added", ui-properties.md); null for memberships
     * written before positions existed, which come first, by type name.
     */
    val position: FractionalIndex? = null,
) : Row {
    override val entityKind: EntityKind get() = EntityKind.Membership
    override val entityId: String get() = entityIdOf(pageId, typeId)

    companion object {
        fun entityIdOf(pageId: PageId, typeId: TypeId): String = "${pageId.value}:${typeId.value}"
    }
}

/** A row's state before a bulk change wrote it; a row that did not exist is remembered as a deleted [PropertyValue.Empty]. */
@Serializable
data class BulkPrevious(val value: PropertyValue, val deleted: Boolean)

/** One node of a page's property tree (docs/properties.md §1.1, §1.3). */
@Serializable
@SerialName("value")
data class PropertyValueRow(
    val pageId: PageId,
    val path: ValuePath,
    val value: PropertyValue,
    /** Order among the list's elements; set only for element paths. */
    val position: FractionalIndex? = null,
    /** The row's own count of accepted content writes (row-local since OPS_VERSION 14, as a block's text version); 0 if never confirmed. */
    val version: Long = 0,
    /** Device that made the last accepted content write; null if never confirmed. */
    val deviceId: DeviceId? = null,
    override val deleted: Boolean = false,
    /** `operationId#changeIndex` of the bulk change that last wrote this row and the state before it (§2.3). */
    val bulkMark: String? = null,
    val bulkPrevious: BulkPrevious? = null,
    /**
     * For an own (`n:`) property: the value type the user chose for it ("pages: Number"), so an empty own property
     * keeps its kind, and an own select its choices. Null for typed slots and for own values added without one.
     * Not part of a bulk change's remembered state: set only by `value.declare`.
     */
    val declaredType: ValueType? = null,
) : Row {
    override val entityKind: EntityKind get() = EntityKind.Value
    override val entityId: String get() = entityIdOf(pageId, path)

    /** The property this row is the value of, if its last segment names one by id. */
    val propertyId: PropertyId? get() = (path.last as? PathSegment.Property)?.propertyId

    /** The type of the instance this row holds, if it is an instance header. */
    val instanceTypeId: TypeId? get() = (value as? PropertyValue.Instance)?.typeId

    companion object {
        fun entityIdOf(pageId: PageId, path: ValuePath): String = "${pageId.value}:${path.storageKey}"
    }
}

/**
 * One page's preview choice for one of its properties, top-level or nested (ui-properties.md B2, "Only this page"; §1.8): [show] true
 * shows it in the collapsed view, false hides it, null means no override (the page follows its type). One row per page
 * and path, last writer wins; a row with [show] null counts as deleted. An override whose path no longer names a
 * property is ignored, not an error.
 */
@Serializable
@SerialName("preview")
data class PagePreviewOverride(
    val pageId: PageId,
    val path: ValuePath,
    val show: Boolean? = null,
) : Row {
    override val entityKind: EntityKind get() = EntityKind.Preview
    override val entityId: String get() = entityIdOf(pageId, path)
    override val deleted: Boolean get() = show == null

    companion object {
        fun entityIdOf(pageId: PageId, path: ValuePath): String = "${pageId.value}:${path.storageKey}"
    }
}
