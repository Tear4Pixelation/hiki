package io.hiki.core.model

import kotlinx.serialization.Serializable
import kotlin.jvm.JvmInline
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

/** Identifier of a page. Text form is a lowercase UUIDv7. */
@Serializable
@JvmInline
value class PageId(val value: String) {
    override fun toString(): String = value

    companion object {
        fun generate(): PageId = PageId(newUuidV7())
    }
}

/** Identifier of a block. Text form is a lowercase UUIDv7. */
@Serializable
@JvmInline
value class BlockId(val value: String) {
    override fun toString(): String = value

    companion object {
        fun generate(): BlockId = BlockId(newUuidV7())
    }
}

/** Stable random identifier of one client install (docs/operations.md §1.1). */
@Serializable
@JvmInline
value class DeviceId(val value: String) {
    override fun toString(): String = value

    companion object {
        fun generate(): DeviceId = DeviceId(newUuidV7())
    }
}

/** Globally unique identifier of an operation; the idempotency key (docs/operations.md §1.1). */
@Serializable
@JvmInline
value class OperationId(val value: String) {
    override fun toString(): String = value

    companion object {
        fun generate(): OperationId = OperationId(newUuidV7())
    }
}

/** Identifier of a type (docs/properties.md §1.1). Text form is a lowercase UUID. */
@Serializable
@JvmInline
value class TypeId(val value: String) {
    override fun toString(): String = value

    companion object {
        fun generate(): TypeId = TypeId(newUuidV7())
    }
}

/** Identifier of a property definition inside a type (docs/properties.md §1.1). */
@Serializable
@JvmInline
value class PropertyId(val value: String) {
    override fun toString(): String = value

    companion object {
        fun generate(): PropertyId = PropertyId(newUuidV7())
    }
}

/** Identifier of one element of a list value (docs/properties.md §1.4). */
@Serializable
@JvmInline
value class ElementId(val value: String) {
    override fun toString(): String = value

    companion object {
        fun generate(): ElementId = ElementId(newUuidV7())
    }
}

/** Identifier of one choice of a select property (docs/properties.md §1.2). */
@Serializable
@JvmInline
value class ChoiceId(val value: String) {
    override fun toString(): String = value

    companion object {
        fun generate(): ChoiceId = ChoiceId(newUuidV7())
    }
}

/** UUIDv7: time-ordered, generated on the client, so it works offline without clashes. */
@OptIn(ExperimentalUuidApi::class)
fun newUuidV7(): String = IdSource.override?.invoke() ?: Uuid.generateV7().toString()

/**
 * Where [newUuidV7] takes its ids. [override] is null in the apps and the server (UUIDv7). A test that must repeat
 * exactly sets a seeded source for one run and resets it afterwards (the editor fuzz: CRDT tie-breaks compare device
 * ids, so with random ids a seed repeated its actions but not its outcome, and a failure could not be replayed). The
 * source must be thread-safe and return lowercase UUIDs that sort in generation order, as UUIDv7 does.
 */
object IdSource {
    @kotlin.concurrent.Volatile
    var override: (() -> String)? = null
}

private val uuidPattern = Regex("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$")

fun isValidUuid(text: String): Boolean = uuidPattern.matches(text)

/**
 * A UUID derived from [seed], identical on every replica and platform: two FNV-1a 64-bit hashes, with the version
 * nibble set to 8 (RFC 9562 "custom") and the RFC variant bits. For rows that two devices may create independently and
 * must create as the same row (a type's description page, ui-types.md T1), or that every replica must name alike when
 * a change creates them at apply time (copied blocks).
 */
fun derivedUuid(seed: String): String {
    val hex = (fnv1a64Hex("hiki.a|$seed") + fnv1a64Hex("hiki.b|$seed")).toCharArray()
    hex[12] = '8'
    hex[16] = "89ab"[hex[16].digitToInt(16) and 0x3]
    val digits = hex.concatToString()
    return digits.substring(0, 8) + "-" + digits.substring(8, 12) + "-" + digits.substring(12, 16) + "-" +
        digits.substring(16, 20) + "-" + digits.substring(20, 32)
}

/**
 * The id of [typeId]'s hidden description page (ui-types.md T1). Derived, so two devices that both write the first
 * description of a type offline create the same page, and their blocks end up on one page.
 */
fun descriptionPageIdOf(typeId: TypeId): PageId = PageId(derivedUuid("typeDescription:" + typeId.value))

/** The id of the copy of block [sourceBlockId] that `page.copyBlocks` writes onto [targetPageId]. */
fun copiedBlockIdOf(targetPageId: PageId, sourceBlockId: BlockId): BlockId =
    BlockId(derivedUuid("copiedBlock:" + targetPageId.value + ":" + sourceBlockId.value))
